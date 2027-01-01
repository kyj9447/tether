//! 모델 제공자. Hugging Face 하나로 고정하고, 엔진이 실행할 수 있는 것만 찾아 준다.
//! halogen 은 공식 저장소의 정해진 파일만, SnowLLM 은 설치된 패키지에 든 레시피만 지원한다.
use crate::app::App;
use crate::engine;
use crate::jobs::Ctx;
use futures_util::StreamExt;
use serde_json::{json, Value};
use std::path::{Path, PathBuf};
use std::time::Duration;
use tokio::io::AsyncWriteExt;

pub const TOKEN: &str = "hf_token";
const GIB: u64 = 1 << 30;

pub fn env(k: &str) -> Option<String> {
    std::env::var(k).ok().filter(|v| !v.is_empty())
}
fn base() -> String {
    env("TETHER_HF_URL").unwrap_or_else(|| "https://huggingface.co".into())
}

// ---------------------------------------------------------------- HTTP

pub fn client() -> anyhow::Result<reqwest::Client> {
    Ok(reqwest::Client::builder()
        .user_agent("tether")
        .connect_timeout(Duration::from_secs(15))
        .read_timeout(Duration::from_secs(60))
        .build()?)
}

/// 사용자에게 보일 실패 이유. 주소의 서명 등 불필요한 것을 싣지 않는다.
pub fn why(e: &anyhow::Error) -> String {
    match e.downcast_ref::<reqwest::Error>() {
        Some(r) => match r.status().map(|s| s.as_u16()) {
            Some(401 | 403) => "접근 권한이 없습니다. 이용 동의가 필요한 모델이면 Hugging Face 에서 동의한 뒤 토큰을 등록하세요".into(),
            Some(404) => "찾을 수 없습니다".into(),
            Some(429) => "요청이 너무 많아 잠시 거절됐습니다. 조금 뒤에 다시 시도하세요".into(),
            Some(n) => format!("서버가 HTTP {n} 로 응답했습니다"),
            None if r.is_timeout() => "응답 시간이 초과됐습니다".into(),
            None => "연결할 수 없습니다. 서버의 인터넷 연결을 확인하세요".into(),
        },
        None => format!("{e:#}"),
    }
}

async fn get(http: &reqwest::Client, url: &str, token: Option<&str>) -> anyhow::Result<reqwest::Response> {
    let mut r = http.get(url).timeout(Duration::from_secs(40));
    if let Some(t) = token {
        r = r.bearer_auth(t);
    }
    Ok(r.send().await?.error_for_status()?)
}
async fn limited(r: reqwest::Response) -> anyhow::Result<Vec<u8>> {
    let mut out = vec![];
    let mut s = r.bytes_stream();
    while let Some(b) = s.next().await {
        out.extend_from_slice(&b?);
        anyhow::ensure!(out.len() <= 32 << 20, "응답이 너무 큽니다");
    }
    Ok(out)
}
pub async fn text(http: &reqwest::Client, url: &str, token: Option<&str>) -> anyhow::Result<String> {
    Ok(String::from_utf8(limited(get(http, url, token).await?).await?)?)
}
pub async fn json(http: &reqwest::Client, url: &str, token: Option<&str>) -> anyhow::Result<Value> {
    Ok(serde_json::from_slice(&limited(get(http, url, token).await?).await?)?)
}

pub fn need_space(dir: &Path, bytes: u64) -> anyhow::Result<()> {
    let c = std::ffi::CString::new(dir.to_string_lossy().as_bytes())?;
    let mut s: libc::statvfs = unsafe { std::mem::zeroed() };
    if unsafe { libc::statvfs(c.as_ptr(), &mut s) } == 0 {
        let free = s.f_bavail as u64 * s.f_frsize as u64;
        anyhow::ensure!(free > bytes + GIB, "디스크 공간이 부족합니다 (필요 {:.1} GiB, 남음 {:.1} GiB)", (bytes + GIB) as f64 / GIB as f64, free as f64 / GIB as f64);
    }
    Ok(())
}

// ---------------------------------------------------------------- 내려받기

pub struct File {
    pub url: String,
    pub path: PathBuf,
    pub size: u64,
    pub sha256: Option<String>,
}

/// 끊기면 이어받고, 다 받은 뒤 크기와 해시를 확인해 제자리에 놓는다.
pub async fn download(http: &reqwest::Client, ctx: &Ctx, files: &[File], token: Option<&str>) -> anyhow::Result<()> {
    let total: u64 = files.iter().map(|f| f.size).sum();
    let mut before = 0;
    ctx.progress(0, total);
    for f in files {
        if std::fs::metadata(&f.path).is_ok_and(|m| m.len() == f.size) {
            before += f.size; // 제자리에 있는 것은 이미 확인을 거쳤다
            continue;
        }
        if let Some(d) = f.path.parent() {
            std::fs::create_dir_all(d)?;
        }
        let mut name = f.path.clone().into_os_string();
        name.push(".part");
        let part = PathBuf::from(name);
        let mut fails = 0;
        loop {
            let had = std::fs::metadata(&part).map_or(0, |m| m.len());
            match fetch(http, ctx, f, &part, before, total, token).await {
                Ok(()) => break,
                Err(e) => {
                    anyhow::ensure!(!ctx.is_cancelled(), "취소했습니다");
                    let fatal = e.downcast_ref::<reqwest::Error>().and_then(|r| r.status()).is_some_and(|s| s.is_client_error() && s != 429 && s != 408);
                    // 조금이라도 진전이 있었으면 다시 센다
                    fails = if std::fs::metadata(&part).map_or(0, |m| m.len()) > had { 1 } else { fails + 1 };
                    if fatal || fails > 6 || e.downcast_ref::<std::io::Error>().is_some() {
                        return Err(e);
                    }
                    ctx.log(&format!("다시 시도합니다: {}", why(&e)));
                    tokio::select! {
                        _ = tokio::time::sleep(Duration::from_secs(1 << fails)) => {}
                        _ = ctx.cancelled() => anyhow::bail!("취소했습니다"),
                    }
                }
            }
        }
        if let Some(want) = &f.sha256 {
            let (p, c) = (part.clone(), ctx.token());
            let got = tokio::task::spawn_blocking(move || sha256(&p, &c)).await??;
            if got != want.to_lowercase() {
                let _ = std::fs::remove_file(&part);
                anyhow::bail!("받은 파일의 해시가 다릅니다: {}", f.path.file_name().unwrap_or_default().to_string_lossy());
            }
        }
        std::fs::rename(&part, &f.path)?;
        before += f.size;
        ctx.progress(before, total);
    }
    Ok(())
}

async fn fetch(http: &reqwest::Client, ctx: &Ctx, f: &File, part: &Path, before: u64, total: u64, token: Option<&str>) -> anyhow::Result<()> {
    let mut have = std::fs::metadata(part).map_or(0, |m| m.len());
    if have > f.size {
        std::fs::remove_file(part)?;
        have = 0;
    }
    if have == f.size && f.size > 0 {
        return Ok(());
    }
    let mut r = http.get(&f.url);
    if let Some(t) = token {
        r = r.bearer_auth(t); // 다른 호스트로 넘어갈 때는 reqwest 가 뺀다
    }
    if have > 0 {
        r = r.header(reqwest::header::RANGE, format!("bytes={have}-"));
    }
    let r = tokio::select! {
        r = r.send() => r?.error_for_status()?,
        _ = ctx.cancelled() => anyhow::bail!("취소했습니다"),
    };
    let append = have > 0 && r.status().as_u16() == 206;
    if !append {
        have = 0;
    }
    let mut out = tokio::fs::OpenOptions::new().create(true).write(true).append(append).truncate(!append).open(part).await?;
    let mut s = r.bytes_stream();
    let res = loop {
        let b = tokio::select! {
            b = s.next() => b,
            _ = ctx.cancelled() => break Err(anyhow::anyhow!("취소했습니다")),
        };
        match b {
            Some(Ok(b)) => {
                have += b.len() as u64;
                if have > f.size {
                    break Err(anyhow::anyhow!("파일이 목록보다 큽니다"));
                }
                out.write_all(&b).await?;
                ctx.progress(before + have, total);
            }
            Some(Err(e)) => break Err(e.into()),
            None if have == f.size => break Ok(()),
            None => break Err(anyhow::anyhow!("연결이 도중에 끊겼습니다")),
        }
    };
    out.flush().await?;
    res
}

fn sha256(p: &Path, c: &tokio_util::sync::CancellationToken) -> anyhow::Result<String> {
    use std::io::Read;
    let mut f = std::fs::File::open(p)?;
    let mut h = ring::digest::Context::new(&ring::digest::SHA256);
    let mut b = vec![0; 1 << 20];
    loop {
        anyhow::ensure!(!c.is_cancelled(), "취소했습니다");
        match f.read(&mut b)? {
            0 => break,
            n => h.update(&b[..n]),
        }
    }
    Ok(h.finish().as_ref().iter().map(|b| format!("{b:02x}")).collect())
}

// ---------------------------------------------------------------- 메모리 판단

/// (지금 쓸 수 있는 양, 다른 프로그램을 멈추면 쓸 수 있는 양)
pub async fn budget() -> (u64, u64) {
    let (total, avail) = crate::sys::memory();
    let g = crate::sys::gpus().await;
    let sum = |k: &str| g.iter().filter_map(|x| x[k].as_u64()).sum::<u64>();
    let (vram, used) = (sum("total"), sum("used"));
    (vram.saturating_sub(used).max(avail.unwrap_or(0) / 10 * 9), vram.max(total.unwrap_or(0) / 100 * 85))
}
fn fit(bytes: u64, b: (u64, u64)) -> &'static str {
    let need = bytes + bytes / 20 + GIB * 3 / 2;
    match () {
        _ if need <= b.0 => "ok",
        _ if need <= b.1 => "busy",
        _ => "no",
    }
}

// ---------------------------------------------------------------- halogen

struct Hgn {
    repo: &'static str,
    name: &'static str,
    label: &'static str,
    checkpoint: &'static str,
    more: &'static [&'static str],
    /// 디스크에서만 읽어 메모리에 올리지 않는 파일
    on_disk: &'static str,
    /// 컨텍스트 한 칸이 쓰는 메모리 (KiB)
    kv_kib: u64,
    efforts: &'static [&'static str],
}
const HGN: [Hgn; 4] = [
    Hgn {
        repo: "peonist-ai/halogen-qwen3.8-27b-ht4",
        name: "Qwen3.8-27B",
        label: "4비트",
        checkpoint: "qwen38-27b-ht4.hgn",
        more: &[],
        on_disk: "",
        kv_kib: 73,
        efforts: &["off", "on"],
    },
    Hgn {
        repo: "peonist-ai/halogen-qwen4-35b-a3b-ht4",
        name: "Qwen4-35B-A3B",
        label: "4비트",
        checkpoint: "qwen4-35b-a3b-ht4.hgn",
        more: &["qwen4-35b-a3b-ht4-ngram.hgn", "qwen4-35b-a3b-drafter-v2.hgn"],
        on_disk: "qwen4-35b-a3b-ht4-ngram.hgn",
        kv_kib: 25,
        efforts: &["off", "low", "high", "xhigh"],
    },
    Hgn {
        repo: "peonist-ai/halogen-qwen4-35b-a3b-ht5",
        name: "Qwen4-35B-A3B",
        label: "5비트",
        checkpoint: "qwen4-35b-a3b-ht5.hgn",
        more: &["qwen4-35b-a3b-ht4-ngram.hgn", "qwen4-35b-a3b-drafter-v2.hgn", "qwen4-35b-a3b-dflash2-ht5-mixed.hgn"],
        on_disk: "qwen4-35b-a3b-ht4-ngram.hgn",
        kv_kib: 25,
        efforts: &["off", "low", "high", "xhigh"],
    },
    Hgn {
        repo: "peonist-ai/halogen-qwen3.8-flash-next",
        name: "Qwen3.8-Flash-Next",
        label: "4비트 v2",
        checkpoint: "qwen38-flash-next-v2.hgn",
        more: &["qwen38-flash-next-ngram.hgn", "qwen38-flash-next-drafter-r2-ht4.hgn"],
        on_disk: "qwen38-flash-next-ngram.hgn",
        kv_kib: 30,
        efforts: &["off", "on"],
    },
];

// ---------------------------------------------------------------- 검색

fn matches(q: &str, hay: &str) -> bool {
    let h = hay.to_lowercase();
    q.to_lowercase().split_whitespace().all(|w| h.contains(w))
}

pub async fn search(app: &App, engine: &str, q: &str, cursor: Option<&str>) -> anyhow::Result<Value> {
    match engine {
        "llama_cpp" => search_gguf(app, q, cursor).await,
        "halogen" => Ok(json!({"next_cursor": null, "items": HGN.iter().filter(|h| matches(q, &format!("{} {}", h.repo, h.name))).map(|h| json!({
            "id": h.repo, "name": format!("{} ({})", h.name, h.label), "author": "peonist-ai", "official": true, "tools": true,
        })).collect::<Vec<_>>()})),
        "snowllm" => {
            let mut items: Vec<Value> = vec![];
            for r in recipes(app).await? {
                let m = r["model"].as_str().unwrap_or("");
                if matches(q, &format!("{m} {}", r["family"].as_str().unwrap_or(""))) && !items.iter().any(|i| i["id"] == m) {
                    items.push(json!({"id": m, "name": m, "author": r["repo"].as_str().and_then(|x| x.split('/').next()), "official": true, "tools": true}));
                }
            }
            Ok(json!({"items": items, "next_cursor": null}))
        }
        _ => anyhow::bail!("없는 엔진입니다"),
    }
}

/// 대화에 쓸 수 없는 GGUF (임베딩, 음성, 그림 등)
const NOT_CHAT: [&str; 22] = [
    "bert", "nomic-bert", "nomic-bert-moe", "jina-bert-v2", "jina-bert-v3", "modern-bert", "neo-bert", "eurobert", "gemma-embedding", "t5", "t5encoder",
    "clip", "whisper", "wavtokenizer-dec", "flux", "sd1", "sd3", "sdxl", "wan", "qwen_image", "ltxv", "lumina2",
];

async fn search_gguf(app: &App, q: &str, cursor: Option<&str>) -> anyhow::Result<Value> {
    let mut u = reqwest::Url::parse(&format!("{}/api/models", base()))?;
    {
        let mut p = u.query_pairs_mut();
        p.append_pair("filter", "gguf").append_pair("sort", "downloads").append_pair("limit", "30");
        if !q.trim().is_empty() {
            p.append_pair("search", q.trim());
        }
        for x in ["gguf", "downloads", "likes", "gated", "pipeline_tag", "lastModified"] {
            p.append_pair("expand[]", x);
        }
        if let Some(c) = cursor {
            p.append_pair("cursor", c);
        }
    }
    let r = get(&client()?, u.as_str(), app.secrets.get(TOKEN).as_deref()).await?;
    let next = r.headers().get("link").and_then(|l| l.to_str().ok()).and_then(next_cursor);
    let v: Value = serde_json::from_slice(&limited(r).await?)?;
    let items: Vec<Value> = v
        .as_array()
        .into_iter()
        .flatten()
        .filter(|m| {
            let tag = m["pipeline_tag"].as_str();
            let arch = m["gguf"]["architecture"].as_str().unwrap_or("");
            matches!(tag, None | Some("text-generation" | "image-text-to-text" | "any-to-any" | "text2text-generation")) && !NOT_CHAT.contains(&arch)
        })
        .map(|m| {
            let id = m["id"].as_str().unwrap_or("");
            let (author, name) = id.split_once('/').unwrap_or(("", id));
            json!({"id": id, "name": name, "author": author, "downloads": m["downloads"], "likes": m["likes"], "updated_at": m["lastModified"],
                   "gated": gated(m), "official": false, "tools": m["gguf"]["chat_template"].as_str().map(|t| t.contains("tools"))})
        })
        .collect();
    Ok(json!({"items": items, "next_cursor": next}))
}

fn gated(m: &Value) -> bool {
    !matches!(m["gated"], Value::Null | Value::Bool(false))
}

/// `<https://…cursor=abc>; rel="next"`
fn next_cursor(link: &str) -> Option<String> {
    let u = link.split(',').find(|p| p.contains("rel=\"next\""))?.split(['<', '>']).nth(1)?;
    reqwest::Url::parse(u).ok()?.query_pairs().find(|p| p.0 == "cursor").map(|p| p.1.into_owned())
}

// ---------------------------------------------------------------- 파일 고르기

pub fn valid_repo(s: &str) -> bool {
    let ok = |p: &str| !p.is_empty() && p != "." && p != ".." && p.bytes().all(|b| b.is_ascii_alphanumeric() || b"._-".contains(&b));
    s.len() <= 200 && s.split_once('/').is_some_and(|(a, b)| ok(a) && ok(b))
}
fn valid_path(p: &str) -> bool {
    !p.is_empty() && p.len() < 500 && !p.contains(['\\', '\0']) && p.split('/').all(|x| !x.is_empty() && x != "." && x != "..")
}

pub struct Remote {
    pub path: String,
    pub size: u64,
    pub sha256: Option<String>,
}
struct Repo {
    sha: String,
    license: Option<String>,
    gated: bool,
    template: String,
    context: Option<u64>,
    files: Vec<Remote>,
}

async fn repo(app: &App, id: &str) -> anyhow::Result<Repo> {
    anyhow::ensure!(valid_repo(id), "모델 저장소 이름이 올바르지 않습니다");
    let v = json(&client()?, &format!("{}/api/models/{id}?blobs=true", base()), app.secrets.get(TOKEN).as_deref()).await?;
    let sha = v["sha"].as_str().unwrap_or("").to_string();
    anyhow::ensure!(sha.len() == 40 && sha.bytes().all(|b| b.is_ascii_hexdigit()), "저장소 정보를 읽을 수 없습니다");
    Ok(Repo {
        sha,
        license: v["cardData"]["license"].as_str().map(String::from),
        gated: gated(&v),
        template: v["gguf"]["chat_template"].as_str().unwrap_or("").into(),
        context: v["gguf"]["context_length"].as_u64(),
        files: v["siblings"]
            .as_array()
            .into_iter()
            .flatten()
            .filter_map(|s| {
                let path = s["rfilename"].as_str().filter(|p| valid_path(p))?.to_string();
                Some(Remote { path, size: s["size"].as_u64()?, sha256: s["lfs"]["sha256"].as_str().map(String::from) })
            })
            .collect(),
    })
}

/// 같은 양자화의 조각을 묶는다. (id, 이름, 파일들)
fn group(files: &[Remote]) -> Vec<(String, String, Vec<&Remote>)> {
    let split = regex::Regex::new(r"^(.*)-(\d{5})-of-(\d{5})$").expect("정규식");
    let quant = regex::Regex::new(r"(?i)(?:UD-)?(?:IQ\d\w*|Q\d\w*|TQ\d\w*|BF16|F16|F32|MXFP4\w*)").expect("정규식");
    // 본체가 아닌 것: 그림 변환기, 초안 모델, 양자화 자료
    let extra = regex::Regex::new(r"(?i)(^|[/_.-])(mmproj|imatrix|mtp|draft|drafter|dspark|dflash\d*|eagle\d*|vocab|lora|adapter)([/_.-]|$)").expect("정규식");
    let never = regex::Regex::new(r"(?i)(^|[/_.-])(mmproj|imatrix)([/_.-]|$)").expect("정규식");
    let gg: Vec<&Remote> = files.iter().filter(|f| f.path.to_lowercase().ends_with(".gguf") && !never.is_match(&f.path)).collect();
    let main: Vec<&Remote> = gg.iter().copied().filter(|f| !extra.is_match(&f.path)).collect();
    let mut out: Vec<(String, String, Vec<&Remote>, usize)> = vec![];
    for f in if main.is_empty() { gg } else { main } {
        let stem = &f.path[..f.path.len() - 5];
        let (id, n) = match split.captures(stem) {
            Some(c) => (c[1].to_string(), c[3].parse().unwrap_or(0)),
            None => (stem.to_string(), 1),
        };
        match out.iter_mut().find(|x| x.0 == id) {
            Some(x) => x.2.push(f),
            None => {
                let base = id.rsplit('/').next().unwrap_or(&id);
                let label = quant.find_iter(base).last().map(|m| m.as_str().to_string()).unwrap_or_else(|| base.into());
                out.push((id, label, vec![f], n));
            }
        }
    }
    out.retain(|x| x.2.len() == x.3); // 조각이 모자란 것은 실행할 수 없다
    out.iter_mut().for_each(|x| x.2.sort_by(|a, b| a.path.cmp(&b.path)));
    out.sort_by_key(|x| x.2.iter().map(|f| f.size).sum::<u64>());
    out.into_iter().map(|x| (x.0, x.1, x.2)).collect()
}

const PREFER: [&str; 9] = ["Q4_K_M", "UD-Q4_K_M", "UD-Q4_K_XL", "Q4_K_XL", "Q4_K_S", "UD-Q4_K_S", "Q4_0", "Q5_K_M", "Q8_0"];

pub async fn variants(app: &App, engine: &str, id: &str) -> anyhow::Result<Value> {
    let b = budget().await;
    let have: Vec<(String, String)> = crate::models::manifests(&app.paths).into_iter().map(|m| (m["id"].as_str().unwrap_or("").into(), m["variant"].as_str().unwrap_or("").into())).collect();
    let var = |vid: &str, label: &str, bytes: u64, memory: u64| {
        json!({"id": vid, "label": label, "bytes": bytes, "fit": fit(memory, b), "installed": have.contains(&(id.into(), vid.into())), "recommended": false})
    };
    let (mut list, meta) = match engine {
        "llama_cpp" => {
            let r = repo(app, id).await?;
            let l: Vec<Value> = group(&r.files)
                .iter()
                .map(|(vid, label, f)| {
                    let n = f.iter().map(|x| x.size).sum();
                    var(vid, label, n, n)
                })
                .collect();
            let t = (!r.template.is_empty()).then(|| r.template.contains("tools"));
            (l, json!({"url": format!("https://huggingface.co/{id}"), "license": r.license, "gated": r.gated, "context": r.context, "tools": t}))
        }
        "halogen" => {
            let h = HGN.iter().find(|h| h.repo == id).ok_or_else(|| anyhow::anyhow!("halogen 이 지원하지 않는 모델입니다"))?;
            let r = repo(app, id).await?;
            let f = hgn_files(h, &r)?;
            let n: u64 = f.iter().map(|x| x.size).sum();
            let ram = f.iter().filter(|x| x.path != h.on_disk).map(|x| x.size).sum::<u64>() + 6 * GIB;
            (vec![var(h.checkpoint, h.label, n, ram)], json!({"url": format!("https://huggingface.co/{id}"), "license": r.license, "gated": r.gated, "context": 262_144, "tools": true}))
        }
        "snowllm" => {
            let l: Vec<Value> = recipes(app)
                .await?
                .iter()
                .filter(|r| r["model"] == id)
                .map(|r| {
                    let n = r["bytes"].as_u64().unwrap_or(0);
                    let spec = r["spec"].as_str().filter(|s| !matches!(*s, "" | "none")).map(|s| format!(" · {s}")).unwrap_or_default();
                    var(r["id"].as_str().unwrap_or(""), &format!("{}{spec}", r["precision"].as_str().unwrap_or("")), n, n)
                })
                .collect();
            let src = recipes(app).await?.into_iter().find(|r| r["model"] == id).and_then(|r| r["repo"].as_str().map(String::from));
            (l, json!({"url": src.map(|s| format!("https://huggingface.co/{s}")), "license": null, "gated": false, "context": null, "tools": true}))
        }
        _ => anyhow::bail!("없는 엔진입니다"),
    };
    anyhow::ensure!(!list.is_empty(), "이 엔진으로 실행할 수 있는 파일이 없습니다");
    let ok = |v: &Value| v["fit"] == "ok";
    let best = PREFER
        .iter()
        .find_map(|p| list.iter().position(|v| ok(v) && v["label"].as_str().is_some_and(|l| l.split(" · ").next().unwrap_or("").eq_ignore_ascii_case(p))))
        .or_else(|| list.iter().rposition(ok));
    if let Some(i) = best {
        list[i]["recommended"] = json!(true);
    }
    let mut out = json!({"engine": engine, "id": id, "variants": list});
    for (k, v) in meta.as_object().into_iter().flatten() {
        out[k.as_str()] = v.clone();
    }
    Ok(out)
}

fn hgn_files<'a>(h: &Hgn, r: &'a Repo) -> anyhow::Result<Vec<&'a Remote>> {
    let mut v = vec![];
    for n in std::iter::once(&h.checkpoint).chain(h.more) {
        v.push(r.files.iter().find(|f| f.path == *n).ok_or_else(|| anyhow::anyhow!("저장소에 필요한 파일이 없습니다: {n}"))?);
    }
    v.extend(r.files.iter().filter(|f| f.path.starts_with("tokenizer/")));
    Ok(v)
}

/// 설치된 SnowLLM 이 지원하는 모델. 모델·정밀도마다 추측 디코딩이 가장 좋은 것 하나만 고른다.
async fn recipes(app: &App) -> anyhow::Result<Vec<Value>> {
    anyhow::ensure!(engine::installed(&app.paths, "snowllm").is_some(), "SnowLLM 은 엔진을 먼저 설치해야 지원 모델을 볼 수 있습니다");
    let exe = engine::dir(&app.paths, "snowllm").join("current/bin/snowllm");
    let mut c = tokio::process::Command::new(exe);
    c.args(["recipes", "--bundle", "--json"]).envs(engine::snow_env(&app.paths)).stdin(std::process::Stdio::null()).kill_on_drop(true);
    let o = tokio::time::timeout(Duration::from_secs(20), c.output()).await??;
    anyhow::ensure!(o.status.success(), "SnowLLM 의 모델 목록을 읽을 수 없습니다");
    Ok(best_recipes(serde_json::from_slice(&o.stdout)?))
}

fn best_recipes(all: Vec<Value>) -> Vec<Value> {
    let rank = |r: &Value| {
        let s = r["spec"].as_str().unwrap_or("").to_lowercase();
        let kind = if s.contains("adaptive") { 4 } else if s.contains("dspark") { 3 } else if s.contains("mtp") { 2 } else { u8::from(s.is_empty() || s == "none") };
        // 새 이름(콜론)을 쓰는 쪽을 우선한다
        (kind, r["id"].as_str().unwrap_or("").contains(':'))
    };
    let mut out: Vec<Value> = vec![];
    for r in all {
        let known = r["bytes"].as_u64().unwrap_or(0) > 0 && r["id"].is_string() && r["model"].is_string();
        if !known || r["model"].as_str().is_some_and(|m| m.starts_with("MinerU")) {
            continue; // 문서 해석 전용
        }
        match out.iter_mut().find(|o| o["model"] == r["model"] && o["precision"] == r["precision"]) {
            Some(o) if rank(&r) > rank(o) => *o = r,
            Some(_) => {}
            None => out.push(r),
        }
    }
    out
}

// ---------------------------------------------------------------- 모델 받기

/// 받은 모델을 등록하는 데 필요한 것
pub struct Fetched {
    pub name: String,
    /// 요청에 적을 모델 이름을 엔진이 확인하면 그 이름
    pub model: Option<String>,
    pub settings: Value,
    pub efforts: Vec<&'static str>,
    pub template: bool,
    pub tools: bool,
    /// 컨텍스트 한 칸의 크기와 모델이 지원하는 최대
    pub kv: Option<u64>,
    pub context: Option<u64>,
    pub weights: u64,
    pub bytes: u64,
}

pub async fn fetch_model(app: &App, ctx: &Ctx, engine: &str, id: &str, variant: &str, dir: &Path) -> anyhow::Result<Fetched> {
    let token = app.secrets.get(TOKEN);
    let http = client()?;
    if engine == "snowllm" {
        return fetch_snow(app, ctx, id, variant, dir, token).await;
    }
    let r = repo(app, id).await?;
    let short = id.rsplit('/').next().unwrap_or(id);
    let h = HGN.iter().find(|h| h.repo == id && engine == "halogen");
    let files: Vec<&Remote> = match (engine, h) {
        ("halogen", Some(h)) => hgn_files(h, &r)?,
        ("llama_cpp", _) => group(&r.files).into_iter().find(|g| g.0 == variant).ok_or_else(|| anyhow::anyhow!("저장소에서 파일을 찾을 수 없습니다"))?.2,
        _ => anyhow::bail!("이 엔진이 지원하지 않는 모델입니다"),
    };
    let todo: Vec<File> = files
        .iter()
        .map(|f| {
            let mut u = reqwest::Url::parse(&base())?;
            u.path_segments_mut().map_err(|_| anyhow::anyhow!("주소 오류"))?.pop_if_empty().extend(id.split('/')).extend(["resolve", &r.sha]).extend(f.path.split('/'));
            Ok(File { url: u.into(), path: dir.join(&f.path), size: f.size, sha256: f.sha256.clone() })
        })
        .collect::<anyhow::Result<_>>()?;
    let bytes: u64 = todo.iter().map(|f| f.size).sum();
    let have: u64 = todo.iter().map(|f| std::fs::metadata(&f.path).or_else(|_| std::fs::metadata(format!("{}.part", f.path.display()))).map_or(0, |m| m.len().min(f.size))).sum();
    std::fs::create_dir_all(dir)?;
    need_space(dir, bytes - have)?;
    ctx.step(format!("{short} 내려받기"));
    download(&http, ctx, &todo, token.as_deref()).await?;
    let d = dir.to_string_lossy();
    Ok(match h {
        Some(h) => Fetched {
            name: format!("{} {}", h.name, h.label),
            model: None,
            settings: json!({"model_dir": d, "checkpoint": h.checkpoint}),
            efforts: h.efforts.to_vec(),
            template: false,
            tools: true,
            kv: Some(h.kv_kib * 1024),
            context: Some(262_144),
            weights: files.iter().filter(|f| f.path != h.on_disk).map(|f| f.size).sum::<u64>() + 6 * GIB,
            bytes,
        },
        None => {
            let first = dir.join(&files[0].path);
            let info = crate::gguf::info(&first).ok_or_else(|| anyhow::anyhow!("받은 GGUF 파일을 읽을 수 없습니다"))?;
            let t = &r.template;
            let label = group(&r.files).into_iter().find(|g| g.0 == variant).map(|g| g.1).unwrap_or_default();
            Fetched {
                name: format!("{} {label}", short.trim_end_matches("-GGUF").trim_end_matches("-gguf")),
                model: None,
                settings: json!({"model_path": first.to_string_lossy()}),
                efforts: match () {
                    _ if t.contains("enable_thinking") => vec!["off", "on"],
                    _ if t.contains("reasoning_effort") => vec!["low", "medium", "high"],
                    _ => vec![],
                },
                template: true,
                tools: t.is_empty() || t.contains("tools"),
                kv: info.kv_per_token.map(|n| n * 4), // K 와 V, f16
                context: info.context.or(r.context),
                weights: bytes,
                bytes,
            }
        }
    })
}

async fn fetch_snow(app: &App, ctx: &Ctx, id: &str, variant: &str, dir: &Path, token: Option<String>) -> anyhow::Result<Fetched> {
    let r = recipes(app).await?.into_iter().find(|r| r["id"] == variant && r["model"] == id);
    let r = r.ok_or_else(|| anyhow::anyhow!("설치된 SnowLLM 이 지원하지 않는 모델입니다"))?;
    let bytes = r["bytes"].as_u64().unwrap_or(0);
    std::fs::create_dir_all(dir)?;
    need_space(dir, bytes.saturating_sub(used(dir)))?;
    ctx.step(format!("{id} 내려받기"));
    let recipe = format!("b/{variant}");
    // 초안 모델까지 짝을 맞춰 받고 해시를 확인하는 공식 명령을 쓴다. 끊기면 이어받는다
    let mut c = tokio::process::Command::new(engine::dir(&app.paths, "snowllm").join("current/bin/snowllm"));
    c.args(["pull", &recipe, "--dir"]).arg(dir).arg("--yes").envs(engine::snow_env(&app.paths)).current_dir(dir).stdin(std::process::Stdio::null());
    if let Some(t) = token {
        c.env("HF_TOKEN", t);
    }
    // 파일 크기만큼 자리를 미리 잡고 받으므로 디스크 사용량으로는 진행을 알 수 없다
    let progress = engine::dir(&app.paths, "snowllm").join("progress.json");
    let _ = std::fs::remove_file(&progress);
    c.env("SNOWLLM_DOWNLOAD_PROGRESS", &progress);
    let watch = async {
        let mut checking = false;
        loop {
            tokio::time::sleep(Duration::from_secs(1)).await;
            let v: Option<serde_json::Value> = std::fs::read(&progress).ok().and_then(|b| serde_json::from_slice(&b).ok());
            let Some(v) = v else { continue };
            if !checking && v["phase"] == "checking" {
                checking = true;
                ctx.step("받은 파일을 확인하는 중".into());
            }
            if let (Some(d), Some(t)) = (v["done_bytes"].as_u64(), v["total_bytes"].as_u64()) {
                ctx.progress(d.min(t), t);
            }
        }
    };
    let r2 = tokio::select! {
        r = engine::run_script(app, ctx, c) => r,
        _ = watch => Ok(()),
    };
    let _ = std::fs::remove_file(&progress);
    r2?;
    ctx.progress(bytes, bytes);
    Ok(Fetched {
        name: format!("{id} {}", r["precision"].as_str().unwrap_or("")),
        model: Some(r["serve_as"].as_str().unwrap_or(id).into()),
        settings: json!({"model_dir": dir.to_string_lossy(), "recipe": recipe}),
        efforts: if id.starts_with("Qwen") { vec!["off", "on"] } else { vec![] },
        template: true,
        tools: true,
        // 레시피에는 기본값만 있고 상한이 없다. 실제 사용량은 모델마다 다르므로 넉넉히 잡는다
        kv: Some(200 << 10),
        context: None,
        weights: bytes,
        bytes,
    })
}

/// 실제로 쓴 디스크 양
pub fn used(d: &Path) -> u64 {
    use std::os::unix::fs::MetadataExt;
    std::fs::read_dir(d)
        .into_iter()
        .flatten()
        .flatten()
        .map(|e| match e.metadata() {
            Ok(m) if m.is_dir() => used(&e.path()),
            Ok(m) => m.blocks() * 512,
            Err(_) => 0,
        })
        .sum()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn f(p: &str, size: u64) -> Remote {
        Remote { path: p.into(), size, sha256: None }
    }

    #[test]
    fn groups_quants_and_skips_side_files() {
        let v = [
            f("README.md", 1),
            f("M-Q8_0.gguf", 80),
            f("M-UD-Q4_K_XL.gguf", 45),
            f("BF16/M-BF16-00002-of-00002.gguf", 70),
            f("BF16/M-BF16-00001-of-00002.gguf", 90),
            f("Q2_K/M-Q2_K-00001-of-00002.gguf", 9), // 조각이 모자람
            f("mmproj-F16.gguf", 5),
            f("MTP/mtp-M-Q8_0.gguf", 5),
            f("M-DSpark-Q8_0.gguf", 5),
        ];
        let g = group(&v);
        assert_eq!(g.iter().map(|x| (x.0.as_str(), x.1.as_str())).collect::<Vec<_>>(), [("M-UD-Q4_K_XL", "UD-Q4_K_XL"), ("M-Q8_0", "Q8_0"), ("BF16/M-BF16", "BF16")]);
        assert_eq!(g[2].2[0].path, "BF16/M-BF16-00001-of-00002.gguf");
        // 이름에 MTP 가 든 본체만 있는 저장소
        assert_eq!(group(&[f("X-MTP-Q4_0.gguf", 5), f("mmproj-X.gguf", 1)]).len(), 1);
    }

    #[test]
    fn names_and_paths() {
        assert!(valid_repo("unsloth/Qwen3.5-0.8B-GGUF"));
        for bad in ["a", "../x", "a/..", "a/b/c", "a/b?x", ""] {
            assert!(!valid_repo(bad), "{bad}");
        }
        for bad in ["../x", "a//b", "/a", "a/../b", "a\\b"] {
            assert!(!valid_path(bad), "{bad}");
        }
        assert_eq!(next_cursor("<https://huggingface.co/api/models?limit=3&cursor=ab%3D%3D>; rel=\"next\"").as_deref(), Some("ab=="));
        assert_eq!(next_cursor("<https://x/?cursor=a>; rel=\"prev\""), None);
    }

    #[test]
    fn one_recipe_per_precision() {
        let r = |id: &str, p: &str, spec: &str, bytes: u64| json!({"id": id, "model": "M", "precision": p, "spec": spec, "bytes": bytes});
        let v = best_recipes(vec![r("m-old", "Q4", "MTP k=2", 9), r("m:q4", "Q4", "none", 9), r("m:q4:mtp-adaptive", "Q4", "mtp-adaptive", 9), r("m:q8", "Q8", "none", 9), r("m:0", "Q2", "none", 0)]);
        assert_eq!(v.iter().map(|x| x["id"].as_str().unwrap()).collect::<Vec<_>>(), ["m:q4:mtp-adaptive", "m:q8"]);
    }

    #[test]
    fn memory_verdict() {
        assert_eq!(fit(10 * GIB, (20 * GIB, 100 * GIB)), "ok");
        assert_eq!(fit(20 * GIB, (20 * GIB, 100 * GIB)), "busy");
        assert_eq!(fit(100 * GIB, (20 * GIB, 100 * GIB)), "no");
    }
}
