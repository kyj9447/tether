//! 엔진 제공자. 목록은 고정이고, 설치·제거는 내장 스크립트(engines/*.sh)가 한다.
use crate::app::App;
use crate::hub;
use crate::jobs::Ctx;
use crate::util::*;
use serde_json::{json, Value};
use std::collections::HashMap;
use std::path::PathBuf;
use std::process::Stdio;
use std::sync::{Arc, Mutex, OnceLock};
use std::time::Duration;
use tokio::io::{AsyncBufReadExt, AsyncReadExt, BufReader};

const LIB: &str = include_str!("../engines/lib.sh");

pub struct Engine {
    pub id: &'static str,
    pub homepage: &'static str,
    pub source: &'static str,
    pub license: &'static str,
    /// 설치에 필요한 디스크 (GiB)
    need_gib: u64,
    script: &'static str,
}

pub const ENGINES: [Engine; 6] = [
    Engine {
        id: "llama_cpp",
        homepage: "https://github.com/ggml-org/llama.cpp",
        source: "GitHub 공식 릴리스",
        license: "MIT",
        need_gib: 2,
        script: include_str!("../engines/llama_cpp.sh"),
    },
    Engine {
        id: "halogen",
        homepage: "https://github.com/peonist-ai/halogen-flash-server",
        source: "공식 컨테이너 이미지 (ghcr.io)",
        license: "halogen EULA (무료, 소스 비공개)",
        need_gib: 15,
        script: include_str!("../engines/halogen.sh"),
    },
    Engine {
        id: "snowllm",
        homepage: "https://github.com/SnowLLM/SnowLLM",
        source: "PyPI, AMD ROCm 패키지",
        license: "Apache-2.0 (커널은 소스 비공개)",
        need_gib: 20,
        script: include_str!("../engines/snowllm.sh"),
    },
    Engine {
        id: "strata",
        homepage: "https://github.com/Niko1221/Strata",
        source: "GitHub 공식 릴리스",
        license: "MIT",
        need_gib: 3,
        script: include_str!("../engines/strata.sh"),
    },
    Engine {
        id: "flm",
        homepage: "https://github.com/ROCm/FastFlowLM",
        source: "GitHub 공식 릴리스",
        license: "MIT (NPU 커널은 소스 비공개)",
        need_gib: 1,
        script: include_str!("../engines/flm.sh"),
    },
    Engine {
        id: "sdcpp",
        homepage: "https://github.com/leejet/stable-diffusion.cpp",
        source: "GitHub 공식 릴리스",
        license: "MIT",
        need_gib: 3,
        script: include_str!("../engines/sdcpp.sh"),
    },
];

pub fn find(id: &str) -> RpcResult<&'static Engine> {
    ENGINES.iter().find(|e| e.id == id).ok_or_else(|| RpcError::not_found("없는 엔진입니다"))
}
pub fn name(id: &str) -> &'static str {
    crate::adapters::find(id).map_or("엔진", |a| a.name)
}
pub fn dir(paths: &Paths, id: &str) -> PathBuf {
    paths.share().join("engines").join(id)
}
/// 이미지·영상 엔진과 함께 쓰는 도구를 두는 곳. 엔진을 바꿔도 남는다.
pub fn tools(paths: &Paths) -> PathBuf {
    dir(paths, "sdcpp").join("tools")
}
/// 설치된 버전과 종류
pub fn installed(paths: &Paths, id: &str) -> Option<(String, String)> {
    let d = dir(paths, id);
    let v: Value = serde_json::from_slice(&std::fs::read(d.join("engine.json")).ok()?).ok()?;
    d.join("current").exists().then_some(())?;
    Some((v["version"].as_str()?.into(), v["variant"].as_str()?.into()))
}

fn command(paths: &Paths, e: &Engine, args: &[&str]) -> tokio::process::Command {
    let mut c = tokio::process::Command::new("/bin/sh");
    c.arg("-c").arg(format!("{LIB}\n{}", e.script)).arg(format!("engine-{}", e.id)).args(args);
    c.env("DIR", dir(paths, e.id)).env_remove("TETHER_HOME").env_remove("TETHER_SYSTEMD").current_dir(home_dir()).stdin(Stdio::null());
    c
}

/// 멈춘 엔진이 남긴 것을 치운다 (컨테이너)
pub async fn reap(paths: &Paths, id: &str, name: &str) {
    if let Ok(e) = find(id) {
        let mut c = command(paths, e, &["reap", name]);
        let _ = tokio::time::timeout(Duration::from_secs(30), c.stdout(Stdio::null()).stderr(Stdio::null()).kill_on_drop(true).status()).await;
    }
}

struct Probe {
    supported: bool,
    reason: Option<String>,
    /// 서버 관리자가 미리 해 둘 일이 남아 있다 (README 의 서버 사전 준비)
    prepare: bool,
    warning: Option<String>,
    variants: Vec<String>,
    recommended: String,
}

const NO_FILES: &str = "이 서버에 맞는 파일이 아직 공개되지 않았습니다";
impl Probe {
    /// 받을 파일이 있는 실행 방식만 남긴다. 하나도 없으면 설치할 수 있는 백엔드로 보이지 않게 한다.
    fn keep(&mut self, ok: impl Fn(&str) -> bool) {
        // 실행 방식을 고르지 않는 엔진도 있다
        let any = if self.variants.is_empty() { ok(&self.recommended) } else { self.variants.iter().any(|k| ok(k)) };
        if !any {
            (self.supported, self.prepare, self.reason) = (false, false, Some(NO_FILES.into()));
            return;
        }
        self.variants.retain(|k| ok(k));
        if let Some(k) = self.variants.first().filter(|_| !ok(&self.recommended)) {
            self.recommended = k.clone();
        }
    }
}

async fn probe(paths: &Paths, e: &Engine) -> Probe {
    let mut c = command(paths, e, &["probe"]);
    let r = tokio::time::timeout(Duration::from_secs(20), c.stderr(Stdio::null()).kill_on_drop(true).output()).await;
    let text = r.ok().and_then(Result::ok).map(|o| String::from_utf8_lossy(&o.stdout).into_owned()).unwrap_or_default();
    let get = |k: &str| text.lines().filter_map(|l| l.split_once('=')).filter(|x| x.0 == k).map(|x| x.1.to_string()).collect::<Vec<_>>();
    let one = |k: &str| get(k).pop();
    let supported = one("supported").as_deref() == Some("1");
    Probe {
        reason: one("reason").or_else(|| (!supported).then(|| "서버 환경을 확인하지 못했습니다".into())),
        supported,
        prepare: one("prepare").is_some(),
        warning: one("warning"),
        variants: get("variant"),
        recommended: one("recommended").unwrap_or_default(),
    }
}

/// 최신 버전은 한 시간 동안 기억한다
/// 설치할 수 있는 버전들. 새것부터이고, 릴리스로 배포하는 엔진은 파일 목록도 들어 있다.
async fn releases(id: &str, kinds: &[String]) -> anyhow::Result<Arc<Vec<Value>>> {
    type Known = HashMap<String, (i64, Arc<Vec<Value>>)>;
    static C: OnceLock<Mutex<Known>> = OnceLock::new();
    let c = C.get_or_init(Default::default);
    // 한 시간 동안 다시 묻지 않는다. 빠진 파일이 있으면 5분
    if let Some((until, v)) = c.lock().unwrap_or_else(|e| e.into_inner()).get(id) {
        if now_ms() < *until && kinds.iter().all(|k| pick(v, id, k).is_some()) || now_ms() < *until - 3_300_000 {
            return Ok(v.clone());
        }
    }
    let http = hub::client()?;
    let only = |v: &str| json!({"tag_name": v});
    let mut all = vec![match id {
        "llama_cpp" => {
            let base = hub::env("TETHER_LLAMA_URL").unwrap_or_else(|| "https://github.com/ggml-org/llama.cpp".into());
            let tag = hub::text(&http, &format!("{base}/releases/latest/download/nightly-tag.txt"), None).await?.trim().to_string();
            anyhow::ensure!(version(&tag), "최신 버전을 알 수 없습니다");
            hub::json(&http, &format!("{}/releases/tags/{tag}", api(id)), None).await?
        }
        "flm" | "sdcpp" | "strata" => hub::json(&http, &format!("{}/releases/latest", api(id)), None).await?,
        "halogen" => {
            let repo = "peonist-ai/halogen-flash-server";
            let t = hub::json(&http, &format!("https://ghcr.io/token?scope=repository:{repo}:pull"), None).await?;
            let tags = hub::json(&http, &format!("https://ghcr.io/v2/{repo}/tags/list?n=1000"), t["token"].as_str()).await?;
            let num = |s: &str| -> Option<Vec<u32>> { s.split('.').map(|x| x.parse().ok()).collect::<Option<Vec<u32>>>().filter(|v| v.len() == 3) };
            only(tags["tags"].as_array().into_iter().flatten().filter_map(Value::as_str).filter_map(|s| Some((num(s)?, s))).max().map_or("", |b| b.1))
        }
        // PyPI 의 대표 버전은 개발판을 제외한 최신 정식판이다
        _ => only(hub::json(&http, "https://pypi.org/pypi/snowllm/json", None).await?["info"]["version"].as_str().unwrap_or("")),
    }];
    anyhow::ensure!(all[0]["tag_name"].as_str().is_some_and(version), "최신 버전을 알 수 없습니다");
    // 릴리스는 파일보다 먼저 공개된다. 파일이 다 올라오기 전이면 그 앞의 것을 쓴다
    if kinds.iter().any(|k| pick(&all, id, k).is_none()) {
        let more = match hub::json(&http, &format!("{}/releases?per_page=20", api(id)), None).await {
            Err(e) if kinds.iter().all(|k| pick(&all, id, k).is_none()) => return Err(e),
            m => m.unwrap_or_default(),
        };
        let pre = all[0]["prerelease"] == true;
        all.extend(more.as_array().into_iter().flatten().filter(|r| r["draft"] != true && (r["prerelease"] == true) == pre && r["tag_name"].as_str().is_some_and(version)).cloned());
    }
    let all = Arc::new(all);
    c.lock().unwrap_or_else(|e| e.into_inner()).insert(id.into(), (now_ms() + 3_600_000, all.clone()));
    Ok(all)
}
/// 그 실행 방식의 파일이 모두 있는 가장 새로운 버전
fn pick(all: &[Value], id: &str, kind: &str) -> Option<String> {
    all.iter().find(|r| assets(r, id, kind).is_some()).and_then(|r| r["tag_name"].as_str()).map(String::from)
}
fn version(v: &str) -> bool {
    !v.is_empty() && v.len() < 40 && v.bytes().all(|b| b.is_ascii_alphanumeric() || b".-".contains(&b)) && !v.starts_with(['.', '-'])
}

/// 릴리스에서 이 서버가 받을 파일: (저장할 이름, 파일). 하나라도 없거나 아직 올라오는 중이면 None.
fn assets<'a>(rel: &'a Value, id: &str, kind: &str) -> Option<Vec<(String, &'a Value)>> {
    if !matches!(id, "llama_cpp" | "flm" | "sdcpp" | "strata") {
        return Some(vec![]);
    }
    let tag = rel["tag_name"].as_str().unwrap_or("");
    let arch = if std::env::consts::ARCH == "aarch64" { "arm64" } else { "x64" };
    let main = match kind {
        "cpu" => format!("llama-{tag}-bin-ubuntu-{arch}.tar.gz"),
        k => format!("llama-{tag}-bin-ubuntu-{k}-{arch}.tar.gz"),
    };
    // 실제 파일 이름이 조건에 맞는지
    let is = |want: &str, n: &str| match id {
        // 이름에 든 판 표시가 태그와 조금 다르다
        "sdcpp" => n.contains("-bin-Linux-") && n.ends_with(&if kind == "cpu" { "-x86_64.zip".into() } else { format!("-x86_64-{kind}.zip") }),
        "strata" => n == "install.sh",
        "flm" => n == format!("fastflowlm_{}_linux.tar.gz", tag.trim_start_matches('v')),
        _ => n == want,
    };
    let mut names = vec![main.clone()];
    if id == "llama_cpp" && kind.starts_with("cuda") {
        names.push(format!("cudart-{main}"));
    }
    let up = |a: &&Value| a["state"].as_str().is_none_or(|s| s == "uploaded");
    names.into_iter().map(|n| rel["assets"].as_array()?.iter().filter(up).find(|a| a["name"].as_str().is_some_and(|x| is(&n, x))).map(|a| (n, a))).collect()
}

pub async fn list(app: &App) -> Value {
    let cfg = app.config();
    let one = |e: &'static Engine| {
        let models = cfg.cfg.models.iter().filter(|b| b.engine == e.id).count();
        async move {
            let mut p = probe(&app.paths, e).await;
            let inst = installed(&app.paths, e.id);
            let all = tokio::time::timeout(Duration::from_secs(6), releases(e.id, if p.variants.is_empty() { std::slice::from_ref(&p.recommended) } else { &p.variants })).await.ok().and_then(Result::ok);
            if let Some(all) = all.as_ref().filter(|_| p.supported) {
                p.keep(|k| pick(all, e.id, k).is_some());
            }
            let kind = inst.as_ref().map_or(&p.recommended, |i| &i.1);
            let latest = all.and_then(|a| pick(&a, e.id, kind));
            json!({"id": e.id, "name": name(e.id), "description": crate::adapters::find(e.id).map_or("", |a| a.description),
                   "homepage": e.homepage, "source": e.source, "license": e.license, "need_gib": e.need_gib,
                   "supported": p.supported, "reason": p.reason, "prepare": p.prepare, "warning": p.warning, "media": crate::adapters::find(e.id).is_some_and(|a| a.media), "variants": p.variants, "recommended": p.recommended,
                   "installed": inst.map(|(v, k)| json!({"version": v, "variant": k})),
                   "latest": latest, "models": models})
        }
    };
    json!({"items": futures_util::future::join_all(ENGINES.iter().map(one)).await})
}

/// 설치 또는 최신 버전으로 업데이트. 작업(job) 안에서 돈다.
pub async fn install(app: &App, ctx: &Ctx, id: &str, variant: Option<&str>) -> anyhow::Result<()> {
    let e = find(id).map_err(|e| anyhow::anyhow!(e.message))?;
    ctx.step(format!("{} 설치 준비", name(id)));
    let p = probe(&app.paths, e).await;
    anyhow::ensure!(p.supported, "{}{}", p.reason.unwrap_or_default(), if p.prepare { " (README 의 서버 사전 준비 참고)" } else { "" });
    let had = installed(&app.paths, id);
    let kind = variant.map(String::from).or(had.as_ref().map(|h| h.1.clone())).filter(|k| p.variants.contains(k)).unwrap_or(p.recommended);
    let all = releases(id, std::slice::from_ref(&kind)).await.map_err(|e| anyhow::anyhow!("최신 버전을 확인하지 못했습니다: {}", hub::why(&e)))?;
    let version = pick(&all, id, &kind).ok_or_else(|| anyhow::anyhow!(NO_FILES))?;
    if had.as_ref() == Some(&(version.clone(), kind.clone())) {
        return Ok(());
    }
    let d = dir(&app.paths, id);
    std::fs::create_dir_all(&d)?;
    hub::need_space(&d, e.need_gib << 30)?;
    let mut files = vec![];
    if matches!(id, "llama_cpp" | "flm" | "sdcpp" | "strata") {
        files = release_files(app, ctx, id, &version, &kind).await?;
    }
    // 바꾸는 동안 이 엔진을 쓰지 않게 한다. 진행 중인 작업이 있으면 끝날 때까지 기다린다
    let _guard = app.hold_engine(ctx, e.id).await?;
    ctx.step(format!("{} {version} 설치", name(id)));
    let mut args = vec!["install", &version, &kind];
    args.extend(files.iter().map(|f| f.to_str().unwrap_or("")));
    run_script(app, ctx, command(&app.paths, e, &args)).await?;
    atomic_write(&d.join("engine.json"), json!({"version": version, "variant": kind}).to_string().as_bytes(), 0o600)?;
    let _ = std::fs::remove_dir_all(d.join("download"));
    Ok(())
}

/// 영상 변환에 쓰는 ffmpeg 을 받는다. imageio-ffmpeg 이 PyPI 에 올리는 정적 실행 파일이다.
pub async fn ffmpeg(app: &App, ctx: &Ctx) -> anyhow::Result<()> {
    if tools(&app.paths).join("ffmpeg").is_file() {
        return Ok(());
    }
    ctx.step("ffmpeg 내려받기".into());
    let http = hub::client()?;
    let url = hub::env("TETHER_PYPI_URL").unwrap_or_else(|| "https://pypi.org".into());
    let r = hub::json(&http, &format!("{url}/pypi/imageio-ffmpeg/json"), None).await?;
    let f = r["urls"].as_array().into_iter().flatten().find(|f| f["filename"].as_str().is_some_and(|n| n.contains("manylinux") && n.ends_with("_x86_64.whl")));
    let f = f.ok_or_else(|| anyhow::anyhow!("이 서버에 맞는 ffmpeg 이 없습니다"))?;
    let to = dir(&app.paths, "sdcpp").join("download").join("ffmpeg.whl");
    let file = hub::File {
        url: f["url"].as_str().unwrap_or("").into(),
        path: to.clone(),
        size: f["size"].as_u64().unwrap_or(0),
        sha256: Some(f["digests"]["sha256"].as_str().ok_or_else(|| anyhow::anyhow!("ffmpeg 의 해시가 없어 확인할 수 없습니다"))?.into()),
    };
    hub::download(&http, ctx, &[file], None).await?;
    let e = find("sdcpp").map_err(|e| anyhow::anyhow!(e.message))?;
    run_script(app, ctx, command(&app.paths, e, &["ffmpeg", to.to_str().unwrap_or("")])).await?;
    let _ = std::fs::remove_file(to);
    Ok(())
}

fn api(id: &str) -> String {
    let (k, repo) = match id {
        "llama_cpp" => ("TETHER_LLAMA_API", "ggml-org/llama.cpp"),
        "flm" => ("TETHER_FLM_API", "ROCm/FastFlowLM"),
        "strata" => ("TETHER_STRATA_API", "Niko1221/Strata"),
        _ => ("TETHER_SD_API", "leejet/stable-diffusion.cpp"),
    };
    hub::env(k).unwrap_or_else(|| format!("https://api.github.com/repos/{repo}"))
}

/// GitHub 릴리스에서 이 서버에 맞는 파일을 받는다
async fn release_files(app: &App, ctx: &Ctx, id: &str, tag: &str, kind: &str) -> anyhow::Result<Vec<PathBuf>> {
    let api = api(id);
    let http = hub::client()?;
    let rel = hub::json(&http, &format!("{api}/releases/tags/{tag}"), None).await?;
    let to = dir(&app.paths, id).join("download");
    let mut out = vec![];
    for (n, a) in assets(&rel, id, kind).ok_or_else(|| anyhow::anyhow!(NO_FILES))? {
        let sha = a["digest"].as_str().and_then(|d| d.strip_prefix("sha256:")).ok_or_else(|| anyhow::anyhow!("릴리스에 해시가 없어 확인할 수 없습니다"))?;
        let f = hub::File {
            url: a["browser_download_url"].as_str().unwrap_or("").into(),
            path: to.join(&n),
            size: a["size"].as_u64().unwrap_or(0),
            sha256: Some(sha.into()),
        };
        out.push(f);
    }
    ctx.step(format!("{} {tag} 내려받기", name(id)));
    hub::download(&http, ctx, &out, None).await?;
    Ok(out.into_iter().map(|f| f.path).collect())
}

/// 스크립트를 실행하며 기록을 작업에 남긴다. 취소하면 자식까지 끝낸다.
pub async fn run_script(app: &App, ctx: &Ctx, mut c: tokio::process::Command) -> anyhow::Result<()> {
    c.stdout(Stdio::null()).stderr(Stdio::piped());
    unsafe {
        c.pre_exec(|| if libc::setsid() < 0 { Err(std::io::Error::last_os_error()) } else { Ok(()) });
    }
    let mut child = c.spawn()?;
    let pid = child.id().unwrap_or(0) as i32;
    crate::proc::record(&app.store, pid, "engine-script");
    let err = child.stderr.take();
    let mut tail = String::new();
    let read = async {
        let Some(e) = err else { return };
        let mut r = BufReader::new(e);
        let mut b = vec![];
        loop {
            b.clear();
            match (&mut r).take(8192).read_until(b'\n', &mut b).await {
                Ok(0) | Err(_) => return,
                Ok(_) => {}
            }
            let s = String::from_utf8_lossy(&b);
            // 진행 표시는 \r 로 덮어쓴다
            if let Some(l) = s.split('\r').map(str::trim).rfind(|l| !l.is_empty()) {
                ctx.log(l);
                tail = clip(l, 400).to_string();
            }
        }
    };
    let st = tokio::select! {
        x = async { read.await; child.wait().await } => Some(x),
        _ = ctx.cancelled() => None,
    };
    if st.is_none() {
        crate::proc::kill_tree(pid, Duration::from_secs(5)).await;
        let _ = child.wait().await;
    }
    let _ = app.store.remove_process(pid);
    match st {
        None => anyhow::bail!("취소했습니다"),
        Some(s) => anyhow::ensure!(s?.success(), "{}", if tail.is_empty() { "설치 스크립트가 실패했습니다".into() } else { tail }),
    }
    Ok(())
}

pub async fn remove(app: &App, id: &str) -> RpcResult {
    let e = find(id)?;
    if installed(&app.paths, id).is_none() && !dir(&app.paths, id).exists() {
        return Err(RpcError::not_found("설치되지 않은 엔진입니다"));
    }
    if let Some(b) = app.config().cfg.models.iter().find(|b| b.engine == id) {
        return Err(RpcError::conflict(format!("이 엔진을 쓰는 모델이 있습니다: {}. 모델을 먼저 지우세요", b.name)));
    }
    if app.jobs.engine_busy(id) {
        return Err(RpcError::busy("이 엔진을 쓰는 설치 작업이 진행 중입니다"));
    }
    let o = command(&app.paths, e, &["remove"]).output().await.map_err(|e| RpcError::internal(e.to_string()))?;
    if !o.status.success() {
        return Err(RpcError::internal(format!("엔진을 지우지 못했습니다: {}", clip(&String::from_utf8_lossy(&o.stderr), 400))));
    }
    Ok(json!({}))
}

/// 실행할 인자와 환경 변수
pub type Launch = (Vec<String>, Vec<(String, String)>);

/// 엔진을 실행하는 방법. 셸을 거치지 않는다.
pub fn launch(paths: &Paths, b: &crate::config::Backend, r: &serde_json::Map<String, Value>, port: u16) -> Result<Launch, String> {
    use crate::config::{int, strings, text};
    let (version, kind) = installed(paths, &b.adapter).ok_or_else(|| format!("{} 엔진이 설치되어 있지 않습니다", name(&b.adapter)))?;
    let cur = dir(paths, &b.adapter).join("current").canonicalize().map_err(|e| format!("엔진 폴더를 읽을 수 없습니다: {e}"))?;
    let (slots, ctx) = (int(r, "slots"), int(r, "context_per_slot"));
    let total = slots.saturating_mul(ctx).to_string();
    let (slots, ctx, port) = (slots.to_string(), ctx.to_string(), port.to_string());
    let own = |v: &[&str]| v.iter().map(|s| s.to_string()).collect::<Vec<_>>();
    Ok(match b.adapter.as_str() {
        "llama_cpp" => {
            let exe = cur.join("llama-server");
            let mut v = own(&[
                &exe.to_string_lossy(),
                "-m",
                text(r, "model_path"),
                "--host",
                "127.0.0.1",
                "--port",
                &port,
                "-np",
                &slots,
                "-c",
                &total,
                "--cache-type-k",
                text(r, "cache_type_k"),
                "--cache-type-v",
                text(r, "cache_type_v"),
                "--jinja",
                "--no-webui",
                "-lv",
                "4",
            ]);
            if text(r, "device") == "cpu" {
                v.extend(own(&["--device", "none", "-ngl", "0"]));
            } else if text(r, "device") == "gpu" {
                v.extend(own(&["-ngl", "999"]));
            } else if int(r, "gpu_layers") >= 0 {
                v.extend(["-ngl".into(), int(r, "gpu_layers").to_string()]);
            }
            if !text(r, "mmproj").is_empty() {
                v.extend(own(&["--mmproj", text(r, "mmproj")]));
                if text(r, "device") == "cpu" {
                    v.push("--no-mmproj-offload".into());
                }
            }
            v.extend(strings(r, "extra_args"));
            (v, vec![])
        }
        "flm" => {
            let exe = cur.join("flm");
            let v = own(&[&exe.to_string_lossy(), "serve", text(r, "tag"), "--host", "127.0.0.1", "--port", &port, "--ctx-len", &ctx, "--cors", "0"]);
            (v, vec![("FLM_MODEL_PATH".into(), text(r, "model_dir").into()), ("FLM_DISABLE_UPDATE_CHECK".into(), "1".into())])
        }
        "halogen" => {
            let image = std::fs::read_to_string(cur.join("image")).map_err(|e| e.to_string())?;
            let groups: &[&str] = if kind == "docker" { &["--group-add", "video", "--group-add", "render"] } else { &["--group-add", "keep-groups"] };
            let mut v = own(&[
                &kind,
                "run",
                "--rm",
                "--name",
                &container(paths, &b.id),
                "--pull=never",
                "-p",
                &format!("127.0.0.1:{port}:8731"),
                "--device",
                "/dev/kfd",
                "--device",
                "/dev/dri",
                "--ipc=host",
                "--ulimit",
                "memlock=-1:-1",
            ]);
            v.extend(own(groups));
            for e in [
                format!("HALOGEN_CHECKPOINT=/models/{}", text(r, "checkpoint")),
                format!("HALOGEN_CTX={ctx}"),
                format!("HALOGEN_KV_SLOTS={slots}"),
                format!("HALOGEN_KV_POOL_POSITIONS={total}"),
            ] {
                v.extend(["-e".to_string(), e]);
            }
            v.extend(own(&["--mount", &format!("type=bind,src={},dst=/models,ro", text(r, "model_dir"))]));
            // 다른 자리의 파일을 재사용한 모델은 링크가 가리키는 폴더도 보여야 한다
            for d in link_targets(std::path::Path::new(text(r, "model_dir"))) {
                v.extend(own(&["--mount", &format!("type=bind,src={d},dst={d},ro")]));
            }
            v.push(image.trim().into());
            (v, vec![])
        }
        "snowllm" => {
            let exe = cur.join("bin/snowllm");
            let mut v = own(&[
                &exe.to_string_lossy(),
                text(r, "recipe"),
                "--dir",
                text(r, "model_dir"),
                "--host",
                "127.0.0.1",
                "--port",
                &port,
                "--max-num-seqs",
                &slots,
                "--max-model-len",
                &total,
            ]);
            v.extend(strings(r, "extra_args"));
            (v, snow_env(paths))
        }
        "strata" => {
            let d = text(r, "model_dir");
            let v = own(&[&cur.join("run").to_string_lossy(), d, text(r, "family"), text(r, "variant"), &ctx, &slots, &port]);
            (v, strata_env(paths, Some(std::path::Path::new(d))))
        }
        _ => return Err(format!("알 수 없는 엔진입니다 ({version})")),
    })
}

fn link_targets(dir: &std::path::Path) -> std::collections::BTreeSet<String> {
    let mut out = std::collections::BTreeSet::new();
    for e in std::fs::read_dir(dir).into_iter().flatten().flatten() {
        match e.file_type() {
            Ok(t) if t.is_symlink() => {
                out.extend(e.path().canonicalize().ok().and_then(|p| Some(p.parent()?.to_str()?.to_string())).filter(|p| !p.contains(',')))
            }
            Ok(t) if t.is_dir() => out.extend(link_targets(&e.path())),
            _ => {}
        }
    }
    out
}

/// SnowLLM 의 설정은 전용 폴더에 두고 사용 통계 전송은 끈다
pub fn snow_env(paths: &Paths) -> Vec<(String, String)> {
    let cfg = dir(paths, "snowllm").join("config");
    vec![("SNOWLLM_NO_USAGE_STATS".into(), "1".into()), ("DO_NOT_TRACK".into(), "1".into()), ("XDG_CONFIG_HOME".into(), cfg.to_string_lossy().into_owned())]
}

/// Strata 가 쓰는 폴더를 모두 Tether 안으로 모은다. 대화 캐시는 모델 폴더에 두어 모델과 함께 지운다
pub fn strata_env(paths: &Paths, model: Option<&std::path::Path>) -> Vec<(String, String)> {
    let d = dir(paths, "strata");
    let cur = d.join("current").canonicalize().unwrap_or_else(|_| d.join("current"));
    let home = d.join("home");
    let state = model.map_or(home.clone(), |m| m.join("state"));
    [
        ("STRATA_DATA_DIR", cur.join("data")),
        ("STRATA_BIN_DIR", cur.join("bin")),
        ("STRATA_COMPONENTS_DIR", d.join("components")),
        ("STRATA_HOME", home.clone()),
        ("XDG_DATA_HOME", home.clone()),
        ("XDG_CONFIG_HOME", home.clone()),
        ("XDG_CACHE_HOME", home),
        ("XDG_STATE_HOME", state),
    ]
    .map(|(k, v)| (k.to_string(), v.to_string_lossy().into_owned()))
    .to_vec()
}

/// 같은 컴퓨터의 다른 계정·다른 설치와 겹치지 않는 컨테이너 이름
pub fn container(paths: &Paths, backend: &str) -> String {
    let h = ring::digest::digest(&ring::digest::SHA256, paths.state.to_string_lossy().as_bytes());
    format!("tether-{}-{backend}", h.as_ref()[..4].iter().map(|b| format!("{b:02x}")).collect::<String>())
}
