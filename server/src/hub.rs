//! 모델 배포처. Hugging Face 와 ModelScope 로 고정하고, 이 서버에서 실행할 수 있는 것만 찾아 준다.
//! halogen 은 공식 저장소의 정해진 파일만, SnowLLM 은 설치된 패키지에 든 레시피만 지원한다.
use crate::app::App;
use crate::engine;
use crate::jobs::Ctx;
use crate::util::clip;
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
/// 배포처 (id, 이름)
pub const SOURCES: [(&str, &str); 2] = [("huggingface", "Hugging Face"), ("modelscope", "ModelScope")];
fn ms() -> String {
    env("TETHER_MS_URL").unwrap_or_else(|| "https://www.modelscope.cn".into())
}
fn base() -> String {
    env("TETHER_HF_URL").unwrap_or_else(|| "https://huggingface.co".into())
}

// ---------------------------------------------------------------- HTTP

pub fn client() -> anyhow::Result<reqwest::Client> {
    Ok(reqwest::Client::builder().user_agent("tether").connect_timeout(Duration::from_secs(15)).read_timeout(Duration::from_secs(60)).build()?)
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
        anyhow::ensure!(
            free > bytes + GIB,
            "디스크 공간이 부족합니다 (필요 {:.1} GiB, 남음 {:.1} GiB)",
            (bytes + GIB) as f64 / GIB as f64,
            free as f64 / GIB as f64
        );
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

pub fn sha256(p: &Path, c: &tokio_util::sync::CancellationToken) -> anyhow::Result<String> {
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
    let (vram, used) = (sum("total"), sum("used")); // 내장 GPU 의 전용 메모리는 작아서 아래에서 시스템 쪽이 이긴다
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

/// 엔진이 지원하는 모델을 모든 배포처에서 찾는다. 이 서버의 메모리로는 안 되는 것은 뺀다.
pub async fn search(app: &App, engine: &str, q: &str, cursor: Option<&str>, kind: Option<&str>) -> anyhow::Result<Value> {
    if engine == "sdcpp" && (kind.is_some() || !q.trim().is_empty()) {
        return search_media(app, q, cursor, kind).await;
    }
    let b = budget().await;
    let fixed = |items: Vec<Value>| json!({"items": items, "next_cursor": null, "warnings": []});
    Ok(match engine {
        "llama_cpp" => return search_gguf(app, q, cursor, b).await,
        "halogen" => fixed(
            HGN.iter()
                .filter(|h| matches(q, &format!("{} {}", h.repo, h.name)))
                .map(|h| {
                    json!({
                        "id": h.repo, "name": format!("{} ({})", h.name, h.label), "author": "peonist-ai", "official": true, "tools": true, "source": "huggingface",
                    })
                })
                .collect(),
        ),
        "sdcpp" => fixed(presets(q)),
        "flm" => fixed(
            flm_models(app)?
                .into_iter()
                .filter(|m| matches(q, &format!("{} {}", m.tag, m.repo)) && fit(m.memory, b) != "no")
                .map(|m| {
                    json!({
                        "id": m.repo, "name": m.tag, "author": m.repo.split('/').next(), "official": true, "tools": true, "source": "huggingface", "fit": fit(m.memory, b),
                    })
                })
                .collect(),
        ),
        "snowllm" => {
            let mut items: Vec<Value> = vec![];
            for r in recipes(app).await? {
                let m = r["model"].as_str().unwrap_or("");
                let small = fit(r["bytes"].as_u64().unwrap_or(0), b) != "no";
                if small && matches(q, &format!("{m} {}", r["family"].as_str().unwrap_or(""))) && !items.iter().any(|i| i["id"] == m) {
                    items.push(
                        json!({"id": m, "name": m, "author": r["repo"].as_str().and_then(|x| x.split('/').next()), "official": true, "tools": true, "source": "huggingface"}),
                    );
                }
            }
            fixed(items)
        }
        "strata" => {
            let mut items: Vec<Value> = vec![];
            for r in strata_rows(app).await? {
                let (id, name) = (r["family"].as_str().unwrap_or(""), r["family_title"].as_str().unwrap_or(""));
                if strata_fit(&r, b) != "no" && matches(q, &format!("{id} {name}")) && !items.iter().any(|i| i["id"] == id) {
                    items.push(json!({"id": id, "name": name, "author": null, "official": true, "tools": true, "source": "huggingface"}));
                }
            }
            fixed(items)
        }
        _ => anyhow::bail!("없는 엔진입니다"),
    })
}
fn presets(q: &str) -> Vec<Value> {
    let found = crate::media::PRESETS.iter().filter(|p| matches(q, &format!("{} {} {}", p.id, p.name, labels(p))));
    found
        .map(|p| {
            json!({
                "id": p.id, "name": p.name, "author": p.repo.split('/').next(), "official": true, "tools": null, "source": "huggingface",
                "kinds": p.tasks, "summary": format!("추천 · {}", labels(p)),
            })
        })
        .collect()
}

/// Hugging Face 에서 직접 구성할 본체, 부품("part"), LoRA("lora")를 찾는다
async fn search_media(app: &App, q: &str, cursor: Option<&str>, kind: Option<&str>) -> anyhow::Result<Value> {
    let mut u = reqwest::Url::parse(&format!("{}/api/models", base()))?;
    {
        let mut p = u.query_pairs_mut();
        p.append_pair("sort", "downloads").append_pair("limit", "50");
        if kind == Some("lora") {
            p.append_pair("filter", "lora");
        }
        if !q.trim().is_empty() {
            p.append_pair("search", q.trim());
        }
        for x in ["downloads", "likes", "gated", "pipeline_tag", "lastModified", "tags"] {
            p.append_pair("expand[]", x);
        }
        if let Some(c) = cursor {
            p.append_pair("cursor", c);
        }
    }
    let mut items = if kind.is_none() && cursor.is_none() { presets(q) } else { vec![] };
    let r = match get(&client()?, u.as_str(), app.secrets.get(TOKEN).as_deref()).await {
        Ok(r) => r,
        // 추천 모델은 배포처가 응답하지 않아도 보인다
        Err(e) if !items.is_empty() => return Ok(json!({"items": items, "next_cursor": null, "warnings": [why(&e)]})),
        Err(e) => return Err(e),
    };
    let next = r.headers().get("link").and_then(|l| l.to_str().ok()).and_then(next_cursor);
    let v: Value = serde_json::from_slice(&limited(r).await?)?;
    for m in v.as_array().into_iter().flatten() {
        let id = m["id"].as_str().unwrap_or("");
        let tags: Vec<&str> = m["tags"].as_array().into_iter().flatten().filter_map(Value::as_str).collect();
        let family = crate::media::guess(&format!("{id} {}", tags.join(" ")));
        let (lora, makes) = (tags.contains(&"lora"), matches!(m["pipeline_tag"].as_str(), Some("text-to-image" | "image-to-image" | "text-to-video" | "image-to-video" | "video-to-video")));
        let show = match kind {
            None => !lora && !id.to_lowercase().contains("lora") && (makes || family.is_some()) && !crate::media::PRESETS.iter().any(|p| p.repo == id),
            Some("lora") => makes || family.is_some(),
            _ => true,
        };
        if !show || !valid_repo(id) {
            continue;
        }
        let (author, name) = id.split_once('/').unwrap_or(("", id));
        items.push(json!({"id": id, "name": name, "author": author, "downloads": m["downloads"], "likes": m["likes"], "updated_at": m["lastModified"],
                          "gated": gated(m), "official": false, "source": "huggingface", "tools": null, "summary": family.filter(|_| kind != Some("part")).map(|f| format!("{} 계열", f.name))}));
    }
    Ok(json!({"items": items, "next_cursor": next, "warnings": []}))
}

fn labels(p: &crate::media::Preset) -> String {
    let l: Vec<_> = crate::media::TASKS.iter().filter(|t| p.tasks.contains(&t.id)).map(|t| t.label).collect();
    let more = if p.sound && p.tasks.contains(&"video") { "소리 포함" } else { p.edits.0 };
    l.join(", ") + &if more.is_empty() { String::new() } else { format!(" ({more})") }
}

/// 이름에 적힌 가중치 수 (35B, 8x7B, 270M). 배포처의 값은 파일을 잘못 더해 틀릴 때가 있어 이름을 먼저 믿는다
fn named_size(name: &str) -> Option<u64> {
    name.split(|c: char| !c.is_ascii_alphanumeric() && c != '.').find_map(|t| {
        let t = t.to_ascii_lowercase();
        let (n, unit) = t.strip_suffix('b').map(|n| (n, 1e9)).or_else(|| t.strip_suffix('m').map(|n| (n, 1e6)))?;
        let (times, n) = n.split_once('x').unwrap_or(("1", n));
        let digits = |s: &str| s.starts_with(|c: char| c.is_ascii_digit()) && s.chars().all(|c| c.is_ascii_digit() || c == '.');
        (digits(times) && digits(n)).then(|| Some((times.parse::<f64>().ok()? * n.parse::<f64>().ok()? * unit) as u64))?
    })
}

/// 가중치 수로 어림한 크기. 가장 작은 양자화도 안 들어가면 "no", 흔한 4비트가 안 들어가면 "tight"
fn rough(params: Option<u64>, b: (u64, u64)) -> Option<&'static str> {
    let n = params.filter(|n| *n > 0)?;
    Some(match (fit(n / 10 * 3, b), fit(n / 100 * 58, b)) {
        ("no", _) => "no",
        (_, "no") => "tight",
        (_, f) => f,
    })
}

async fn search_gguf(app: &App, q: &str, cursor: Option<&str>, b: (u64, u64)) -> anyhow::Result<Value> {
    // 커서는 배포처마다 따로 나아간다. 빈 값은 더 없다는 뜻이다
    let cur: Option<Value> = cursor.map(serde_json::from_str).transpose().map_err(|_| anyhow::anyhow!("cursor 가 잘못됐습니다"))?;
    let at = |k: &str| cur.as_ref().map(|c| c[k].as_str().map(String::from));
    let (h, m) = (at("h"), at("m"));
    let hf = async {
        match h {
            Some(None) => Ok((vec![], None)),
            c => search_hf(app, q, c.flatten().as_deref()).await,
        }
    };
    let msc = async {
        match m {
            Some(None) => Ok((vec![], None)),
            c => search_ms(q, c.flatten().as_deref()).await,
        }
    };
    let (x, y) = tokio::join!(hf, msc);
    let mut warnings = vec![];
    if let (Err(e), Err(_)) = (&x, &y) {
        anyhow::bail!("{}", why(e));
    }
    let mut part = |r: anyhow::Result<(Vec<Value>, Option<String>)>, i: usize| {
        r.unwrap_or_else(|e| {
            warnings.push(json!(format!("{} 에서 찾지 못했습니다: {}", SOURCES[i].1, why(&e))));
            (vec![], None)
        })
    };
    let ((a, na), (c, nc)) = (part(x, 0), part(y, 1));
    let mut items: Vec<Value> = vec![];
    let (mut a, mut c) = (a.into_iter(), c.into_iter());
    loop {
        // 두 배포처를 번갈아 섞고, 같은 저장소는 먼저 나온 쪽만 보인다
        let two = [a.next(), c.next()];
        if two.iter().all(Option::is_none) {
            break;
        }
        for mut v in two.into_iter().flatten() {
            if let Some(n) = named_size(v["name"].as_str().unwrap_or("")) {
                v["params"] = json!(n);
            }
            let f = rough(v["params"].as_u64(), b);
            let id = v["id"].as_str().unwrap_or("").to_lowercase();
            if f != Some("no") && !items.iter().any(|i| i["id"].as_str().is_some_and(|x| x.to_lowercase() == id)) {
                v["fit"] = json!(f);
                items.push(v);
            }
        }
    }
    let next = (na.is_some() || nc.is_some()).then(|| json!({"h": na, "m": nc}).to_string());
    Ok(json!({"items": items, "next_cursor": next, "warnings": warnings}))
}

async fn search_ms(q: &str, cursor: Option<&str>) -> anyhow::Result<(Vec<Value>, Option<String>)> {
    const SIZE: u64 = 20;
    let page: u64 = cursor.and_then(|c| c.parse().ok()).unwrap_or(1);
    let mut u = reqwest::Url::parse(&format!("{}/openapi/v1/models", ms()))?;
    u.query_pairs_mut()
        .append_pair("filter.library", "gguf")
        .append_pair("sort", "downloads")
        .append_pair("search", q.trim())
        .append_pair("page_size", &SIZE.to_string())
        .append_pair("page_number", &page.to_string());
    let v = json(&client()?, u.as_str(), None).await?;
    let list = v["data"]["models"].as_array().ok_or_else(|| anyhow::anyhow!("응답을 읽을 수 없습니다"))?;
    let items = list
        .iter()
        .filter(|m| {
            let t = m["tasks"].as_array().map(Vec::as_slice).unwrap_or_default();
            let gguf = m["tags"].as_array().is_some_and(|t| t.iter().any(|x| x == "library:gguf"));
            gguf && m["private"] != true
                && (t.is_empty() || t.iter().any(|x| matches!(x.as_str(), Some("text-generation" | "image-text-to-text" | "any-to-any"))))
        })
        .filter_map(|m| {
            let id = m["id"].as_str().filter(|i| valid_repo(i))?;
            let (author, name) = id.split_once('/')?;
            Some(json!({"id": id, "name": name, "author": author, "downloads": m["downloads"], "likes": m["likes"], "updated_at": m["last_modified"],
                        "gated": gated(m), "official": false, "tools": null, "source": "modelscope", "params": m["params"]}))
        })
        .collect();
    Ok((items, (list.len() as u64 == SIZE).then(|| (page + 1).to_string())))
}

/// 대화에 쓸 수 없는 GGUF (임베딩, 음성, 그림 등)
const NOT_CHAT: [&str; 22] = [
    "bert",
    "nomic-bert",
    "nomic-bert-moe",
    "jina-bert-v2",
    "jina-bert-v3",
    "modern-bert",
    "neo-bert",
    "eurobert",
    "gemma-embedding",
    "t5",
    "t5encoder",
    "clip",
    "whisper",
    "wavtokenizer-dec",
    "flux",
    "sd1",
    "sd3",
    "sdxl",
    "wan",
    "qwen_image",
    "ltxv",
    "lumina2",
];

async fn search_hf(app: &App, q: &str, cursor: Option<&str>) -> anyhow::Result<(Vec<Value>, Option<String>)> {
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
                   "gated": gated(m), "official": false, "source": "huggingface", "params": m["gguf"]["total"], "tools": m["gguf"]["chat_template"].as_str().map(|t| t.contains("tools"))})
        })
        .collect();
    Ok((items, next))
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
pub fn valid_path(p: &str) -> bool {
    !p.is_empty() && p.len() < 500 && !p.contains(['\\', '\0']) && p.split('/').all(|x| !x.is_empty() && x != "." && x != "..")
}

pub struct Remote {
    pub path: String,
    pub size: u64,
    pub sha256: Option<String>,
}
struct Repo {
    source: &'static str,
    /// 내려받을 판 (커밋 또는 브랜치)
    sha: String,
    license: Option<String>,
    gated: bool,
    template: String,
    context: Option<u64>,
    /// 저장소 이름과 태그. 이미지·영상 모델의 계열을 짐작하는 데 쓴다
    about: String,
    /// LoRA 를 불러내는 말
    trigger: String,
    files: Vec<Remote>,
}

async fn repo(app: &App, source: &str, id: &str, rev: Option<&str>) -> anyhow::Result<Repo> {
    anyhow::ensure!(valid_repo(id), "모델 저장소 이름이 올바르지 않습니다");
    if source == "modelscope" {
        return repo_ms(id).await;
    }
    let rev = rev.map(|r| format!("/revision/{r}")).unwrap_or_default();
    let v = json(&client()?, &format!("{}/api/models/{id}{rev}?blobs=true", base()), app.secrets.get(TOKEN).as_deref()).await?;
    let sha = v["sha"].as_str().unwrap_or("").to_string();
    anyhow::ensure!(sha.len() == 40 && sha.bytes().all(|b| b.is_ascii_hexdigit()), "저장소 정보를 읽을 수 없습니다");
    Ok(Repo {
        source: "huggingface",
        sha,
        license: v["cardData"]["license"].as_str().map(String::from),
        gated: gated(&v),
        template: v["gguf"]["chat_template"].as_str().unwrap_or("").into(),
        context: v["gguf"]["context_length"].as_u64(),
        trigger: trigger(&v["cardData"]["instance_prompt"]),
        about: format!("{id} {}", v["tags"].as_array().into_iter().flatten().filter_map(Value::as_str).collect::<Vec<_>>().join(" ")),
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

async fn repo_ms(id: &str) -> anyhow::Result<Repo> {
    let http = client()?;
    let v = json(&http, &format!("{}/api/v1/models/{id}/repo/files?Recursive=true&Revision=master", ms()), None).await?;
    let files: Vec<Remote> = v["Data"]["Files"]
        .as_array()
        .ok_or_else(|| anyhow::anyhow!("저장소 정보를 읽을 수 없습니다"))?
        .iter()
        .filter(|f| f["Type"] == "blob")
        .filter_map(|f| {
            let path = f["Path"].as_str().filter(|p| valid_path(p))?.to_string();
            // 판을 고정할 수 없으므로 해시가 있는 것만 받는다
            Some(Remote { path, size: f["Size"].as_u64()?, sha256: Some(f["Sha256"].as_str().filter(|s| s.len() == 64)?.to_string()) })
        })
        .collect();
    let d = json(&http, &format!("{}/api/v1/models/{id}", ms()), None).await.unwrap_or(Value::Null);
    let g = &d["Data"]["ModelInfos"]["gguf"];
    Ok(Repo {
        source: "modelscope",
        sha: "master".into(),
        license: d["Data"]["License"].as_str().filter(|s| !s.is_empty()).map(String::from),
        gated: false,
        template: g["chat_template"].as_str().unwrap_or("").into(),
        context: g["context_length"].as_u64(),
        about: String::new(),
        trigger: String::new(),
        files,
    })
}

fn remote_file(r: &Repo, id: &str, f: &Remote, to: &Path) -> anyhow::Result<File> {
    let mut u = reqwest::Url::parse(&if r.source == "modelscope" { ms() } else { base() })?;
    {
        let mut p = u.path_segments_mut().map_err(|_| anyhow::anyhow!("주소 오류"))?;
        p.pop_if_empty();
        if r.source == "modelscope" {
            p.push("models");
        }
        p.extend(id.split('/')).extend(["resolve", &r.sha]).extend(f.path.split('/'));
    }
    Ok(File { url: u.into(), path: to.join(&f.path), size: f.size, sha256: f.sha256.clone() })
}
fn page(source: &str, id: &str) -> String {
    if source == "modelscope" {
        format!("https://www.modelscope.cn/models/{id}")
    } else {
        format!("https://huggingface.co/{id}")
    }
}

// ---------------------------------------------------------------- FastFlowLM

struct Flm {
    tag: String,
    repo: String,
    rev: Option<String>,
    dir: String,
    files: Vec<String>,
    memory: u64,
    context: u64,
    think: bool,
}

/// 설치된 FastFlowLM 이 지원하는 모델 중 도구를 쓸 수 있는 것
fn flm_models(app: &App) -> anyhow::Result<Vec<Flm>> {
    anyhow::ensure!(engine::installed(&app.paths, "flm").is_some(), "FastFlowLM 은 엔진을 먼저 설치해야 지원 모델을 볼 수 있습니다");
    let v: Value = serde_json::from_slice(&std::fs::read(engine::dir(&app.paths, "flm").join("current/model_list.json"))?)?;
    Ok(parse_flm(&v))
}
fn parse_flm(v: &Value) -> Vec<Flm> {
    let mut out = vec![];
    for (family, sizes) in v["models"].as_object().into_iter().flatten() {
        for (size, m) in sizes.as_object().into_iter().flatten() {
            let npu = m["supported_platforms"].as_array().is_some_and(|a| a.iter().any(|p| p == "aie2p"));
            // 초안 모델만 든 항목은 본체가 따로 있어야 해서 뺀다
            let whole = m["files"].as_array().is_some_and(|f| f.iter().any(|x| x == "tokenizer.json"));
            let url = m["url"].as_str().and_then(|u| u.strip_prefix("https://huggingface.co/"));
            let (Some(url), Some(dir), true) = (url, m["name"].as_str(), npu && whole && m["tools"] == true) else {
                continue;
            };
            let (repo, rev) = url.split_once("/resolve/").map_or((url, None), |(a, b)| (a, Some(b.trim_matches('/').to_string())));
            let ok = |s: &str| s.bytes().all(|b| b.is_ascii_alphanumeric() || b"._-:".contains(&b));
            if !valid_repo(repo) || !rev.iter().all(|r| ok(r)) || !valid_path(dir) || dir.contains('/') || !ok(family) || !ok(size) {
                continue;
            }
            out.push(Flm {
                tag: format!("{family}:{size}"),
                repo: repo.into(),
                rev,
                dir: dir.into(),
                files: m["files"].as_array().into_iter().flatten().filter_map(|f| f.as_str().filter(|p| valid_path(p)).map(String::from)).collect(),
                memory: (m["footprint"].as_f64().unwrap_or(0.0) * 1e9) as u64,
                context: m["default_context_length"].as_u64().unwrap_or(32768),
                think: m["details"]["think"] == true,
            });
        }
    }
    out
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

pub async fn variants(app: &App, engine: &str, source: &str, id: &str, kind: Option<&str>, family: Option<&str>) -> anyhow::Result<Value> {
    if kind.is_some() {
        return loose_files(app, id, kind).await;
    }
    let b = budget().await;
    let have: Vec<(String, String)> = crate::models::manifests(&app.paths)
        .into_iter()
        .filter(|m| m["engine"] == engine)
        .map(|m| (m["id"].as_str().unwrap_or("").into(), m["variant"].as_str().unwrap_or("").into()))
        .collect();
    let var = |vid: &str, label: &str, bytes: u64, memory: u64| json!({"id": vid, "label": label, "bytes": bytes, "fit": fit(memory, b), "installed": have.contains(&(id.into(), vid.into())), "recommended": false});
    let (mut list, meta) = match engine {
        "llama_cpp" => {
            let r = repo(app, source, id, None).await?;
            let eye = projector(&r).map_or(0, |f| f.size); // 함께 받는 그림 변환기
            let l: Vec<Value> = group(&r.files)
                .iter()
                .map(|(vid, label, f)| {
                    let n = f.iter().map(|x| x.size).sum::<u64>() + eye;
                    var(vid, label, n, n)
                })
                .collect();
            let t = (!r.template.is_empty()).then(|| r.template.contains("tools"));
            (l, json!({"url": page(source, id), "license": r.license, "gated": r.gated, "context": r.context, "tools": t, "vision": projector(&r).is_some()}))
        }
        "halogen" => {
            let h = HGN.iter().find(|h| h.repo == id).ok_or_else(|| anyhow::anyhow!("halogen 이 지원하지 않는 모델입니다"))?;
            let r = repo(app, source, id, None).await?;
            let f = hgn_files(h, &r)?;
            let n: u64 = f.iter().map(|x| x.size).sum();
            let ram = f.iter().filter(|x| x.path != h.on_disk).map(|x| x.size).sum::<u64>() + 6 * GIB;
            (
                vec![var(h.checkpoint, h.label, n, ram)],
                json!({"url": format!("https://huggingface.co/{id}"), "license": r.license, "gated": r.gated, "context": 262_144, "tools": true}),
            )
        }
        "sdcpp" => {
            // 추천 모델이 아니면 저장소의 본체 파일을 모두 보이고, 계열은 짐작한 뒤 사용자가 고른다
            let preset = preset(id);
            let custom = if preset.is_none() { Some(repo(app, "huggingface", id, None).await?) } else { None };
            let p = match (&custom, family) {
                (None, _) => preset,
                (_, Some(f)) => Some(crate::media::find(f).ok_or_else(|| anyhow::anyhow!("없는 계열입니다"))?),
                (Some(r), None) => crate::media::guess(&r.about),
            };
            let (mut parts, mut more) = (vec![], 0);
            if let Some(p) = p {
                for ((id, file, flag), f) in p.parts.iter().zip(part_files(app, p).await?) {
                    more += f;
                    parts.push(json!({"role": crate::media::role(flag), "label": crate::media::part_label(flag), "id": id, "path": file, "bytes": f, "optional": p.whole()}));
                }
            }
            let mut l = vec![];
            if let (Some(p), None) = (preset, &custom) {
                let r = repo(app, "huggingface", p.repo, None).await?;
                for (v, file) in p.variants {
                    let n = file_in(&r, file)?.size + more;
                    l.push(var(v, v, n, n));
                }
            }
            for f in custom.iter().flat_map(|r| &r.files).filter(|f| body(f)) {
                l.push(var(&f.path, f.path.trim_end_matches(".safetensors").trim_end_matches(".gguf"), f.size + more, f.size + more));
            }
            let mine = crate::models::manifests(&app.paths);
            for v in &mut l {
                // 같은 파일이라도 계열이 다르면 다른 모델이다
                let m = mine.iter().find(|m| m["engine"] == engine && m["id"] == id && m["variant"] == v["id"] && (preset.is_some() || p.is_some_and(|p| m["family"] == p.id)));
                v["installed"] = json!(m.is_some());
                v["parts"] = m.map_or(json!({}), |m| m["parts"].clone());
            }
            let families: Vec<Value> = crate::media::all().filter(|_| custom.is_some()).map(|p| json!({"id": p.id, "name": p.name, "summary": labels(p)})).collect();
            (
                l,
                json!({"url": page("huggingface", preset.map_or(id, |p| p.repo)), "license": custom.as_ref().map_or(preset.map(|p| p.license.to_string()), |r| r.license.clone()),
                       "gated": custom.as_ref().is_some_and(|r| r.gated), "context": null, "tools": null, "kinds": p.map(|p| p.tasks), "summary": p.map(labels),
                       "family": p.map(|p| p.id), "families": families, "parts": parts}),
            )
        }
        "flm" => {
            let all = flm_models(app)?;
            let mut l = vec![];
            for m in all.iter().filter(|m| m.repo == id) {
                let r = repo(app, "huggingface", id, m.rev.as_deref()).await?;
                let n = flm_files(m, &r)?.iter().map(|f| f.size).sum();
                l.push(var(&m.tag, &m.tag, n, m.memory));
            }
            (
                l,
                json!({"url": page("huggingface", id), "license": null, "gated": false, "context": all.iter().find(|m| m.repo == id).map(|m| m.context), "tools": true}),
            )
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
        "strata" => {
            let rows: Vec<Value> = strata_rows(app).await?.into_iter().filter(|r| r["family"] == id).collect();
            let l = rows
                .iter()
                .map(|r| {
                    let m = r["model"].as_str().unwrap_or("");
                    let mut v = var(m, m, gb(&r["download_gb"]), 0);
                    v["fit"] = json!(strata_fit(r, b));
                    v["recommended"] = r["recommended"].clone();
                    v
                })
                .collect();
            let max = rows.iter().filter_map(|r| r["context"].as_u64()).max();
            (l, json!({"url": "https://github.com/Niko1221/Strata", "license": null, "gated": false, "context": max, "tools": true}))
        }
        _ => anyhow::bail!("없는 엔진입니다"),
    };
    anyhow::ensure!(!list.is_empty(), "이 엔진으로 실행할 수 있는 파일이 없습니다");
    let ok = |v: &Value| v["fit"] == "ok";
    // 직접 구성하는 모델은 파일 이름이 제각각이라 끝만 보고, 모르면 추천하지 않는다
    let free = meta["families"].as_array().is_some_and(|f| !f.is_empty());
    let named = |l: &str, p: &str| if free { l.to_lowercase().ends_with(&p.to_lowercase()) } else { l.split(" · ").next().unwrap_or("").eq_ignore_ascii_case(p) };
    let best = PREFER
        .iter()
        .find_map(|p| list.iter().position(|v| ok(v) && v["label"].as_str().is_some_and(|l| named(l, p))))
        .or_else(|| list.iter().rposition(ok).filter(|_| !free));
    if let Some(i) = best.filter(|_| !list.iter().any(|v| v["recommended"] == true)) {
        list[i]["recommended"] = json!(true);
    }
    // 실행할 수 없는 크기는 보이지 않는다
    let hidden = list.iter().filter(|v| v["fit"] == "no").count();
    list.retain(|v| v["fit"] != "no");
    anyhow::ensure!(!list.is_empty(), "이 서버의 메모리로 실행할 수 있는 크기가 없습니다");
    let mut out = json!({"engine": engine, "source": source, "id": id, "variants": list, "hidden": hidden});
    for (k, v) in meta.as_object().into_iter().flatten() {
        out[k.as_str()] = v.clone();
    }
    Ok(out)
}

fn flm_files<'a>(m: &Flm, r: &'a Repo) -> anyhow::Result<Vec<&'a Remote>> {
    m.files.iter().map(|n| r.files.iter().find(|f| f.path == *n).ok_or_else(|| anyhow::anyhow!("저장소에 필요한 파일이 없습니다: {n}"))).collect()
}

fn file_in<'a>(r: &'a Repo, path: &str) -> anyhow::Result<&'a Remote> {
    r.files.iter().find(|f| f.path == path).ok_or_else(|| anyhow::anyhow!("저장소에 필요한 파일이 없습니다: {path}"))
}
/// 추천 모델
fn preset(id: &str) -> Option<&'static crate::media::Preset> {
    crate::media::PRESETS.iter().find(|p| p.id == id)
}
/// 계열의 기본 부품 크기
async fn part_files(app: &App, p: &crate::media::Preset) -> anyhow::Result<Vec<u64>> {
    let repos = futures_util::future::join_all(p.parts.iter().map(|x| repo(app, "huggingface", x.0, None))).await;
    p.parts.iter().zip(repos).map(|(x, r)| Ok(file_in(&r?, x.1)?.size)).collect()
}
/// 본체로 쓸 수 있는 한 덩어리 파일. 부품과 나눈 조각, diffusers 형식은 뺀다
fn body(f: &Remote) -> bool {
    let p = f.path.to_lowercase();
    // "…-VAE" 는 VAE 까지 든 본체의 이름이기도 하다
    let vae = p.contains("vae") && f.size < GIB;
    let not = ["text_encoder", "clip", "lora", "controlnet", "mmproj", "-of-", "diffusion_pytorch_model", "safety_checker", "embedding", "encoder"];
    crate::media::weights(&p) && !vae && !not.iter().any(|x| p.contains(x)) && p.rsplit('/').next() != Some("model.safetensors")
}
/// 부품이나 LoRA 로 고를 파일들
async fn loose_files(app: &App, id: &str, kind: Option<&str>) -> anyhow::Result<Value> {
    let lora = kind == Some("lora");
    let r = repo(app, "huggingface", id, None).await?;
    let have = crate::lora::list(&app.paths);
    let l: Vec<Value> = r
        .files
        .iter()
        .filter(|f| crate::media::weights(&f.path) && !f.path.contains("-of-") && (!lora || f.path.ends_with(".safetensors")))
        .map(|f| json!({"id": f.path, "label": f.path, "bytes": f.size, "fit": "ok", "recommended": false, "installed": lora && have.iter().any(|m| m["repo"] == id && m["file"] == f.path.as_str())}))
        .collect();
    anyhow::ensure!(!l.is_empty(), "쓸 수 있는 파일이 없습니다");
    let family = crate::media::guess(&r.about);
    Ok(json!({"engine": "sdcpp", "source": "huggingface", "id": id, "variants": l, "hidden": 0, "url": page("huggingface", id), "license": r.license, "gated": r.gated,
              "context": null, "tools": null, "summary": family.map(|f| format!("{} 계열", f.name))}))
}

/// 이미지·영상 모델의 구성: 계열과, 기본값 대신 쓸 부품 {"vae": {"id", "path"}}. null 은 본체에 든 것을 쓴다는 뜻이다.
pub struct Setup {
    pub family: &'static crate::media::Preset,
    pub parts: Value,
}
/// 요청에 없는 것은 전에 받은 구성을 따른다
pub fn setup(app: &App, id: &str, variant: &str, family: Option<&str>, parts: Option<&Value>) -> Result<Setup, String> {
    let old = |k: &str| {
        let m = crate::models::manifests(&app.paths).into_iter().find(|m| m["engine"] == "sdcpp" && m["id"] == id && m["variant"] == variant && family.is_none_or(|f| m["family"] == f || preset(id).is_some()))?;
        Some(m[k].clone())
    };
    let p = match preset(id) {
        Some(p) if p.variants.iter().any(|v| v.0 == variant) => p,
        Some(_) => return Err("없는 종류입니다".into()),
        None => {
            if !valid_repo(id) || !valid_path(variant) || !crate::media::weights(variant) {
                return Err("모델 이름이 올바르지 않습니다".into());
            }
            let f = family.map(String::from).or_else(|| old("family")?.as_str().map(String::from)).ok_or("모델의 계열을 고르세요")?;
            crate::media::find(&f).ok_or("없는 계열입니다")?
        }
    };
    let parts = parts.cloned().or_else(|| old("parts")).filter(|v| !v.is_null()).unwrap_or(json!({}));
    let all = parts.as_object().ok_or("parts 가 올바르지 않습니다")?;
    for (k, v) in all {
        let known = p.parts.iter().any(|x| crate::media::role(x.2) == k);
        let (r, f) = (v["id"].as_str().unwrap_or(""), v["path"].as_str().unwrap_or(""));
        let ok = if v.is_null() { p.whole() } else { valid_repo(r) && valid_path(f) && crate::media::weights(f) };
        if !known || !ok {
            return Err(format!("쓸 수 없는 부품입니다: {}", clip(k, 40)));
        }
    }
    Ok(Setup { family: p, parts })
}

async fn media_files(app: &App, id: &str, s: &Setup, variant: &str, to: &Path) -> anyhow::Result<Vec<File>> {
    let p = s.family;
    let (from, main) = match preset(id) {
        Some(p) => (p.repo, p.variants.iter().find(|v| v.0 == variant).ok_or_else(|| anyhow::anyhow!("없는 종류입니다"))?.1),
        None => (id, variant),
    };
    // (저장소, 파일, 바꾼 부품이면 그 자리)
    let mut want: Vec<(&str, &str, Option<&str>)> = vec![(from, main, None)];
    for x in p.parts {
        let role = crate::media::role(x.2);
        match s.parts.get(role) {
            None => want.push((x.0, x.1, None)),
            Some(Value::Null) => {}
            Some(v) => want.push((v["id"].as_str().unwrap_or(""), v["path"].as_str().unwrap_or(""), Some(role))),
        }
    }
    let repos = futures_util::future::join_all(want.iter().map(|w| repo(app, "huggingface", w.0, None))).await;
    want.iter()
        .zip(repos)
        .map(|((id, n, role), r)| {
            let r = r?;
            let mut f = remote_file(&r, id, file_in(&r, n)?, to)?;
            if let Some(role) = role {
                f.path = to.join("parts").join(role).join(n.rsplit('/').next().unwrap_or(n));
            }
            Ok(f)
        })
        .collect()
}
/// 받은 뒤 부품 폴더를 고른 구성과 똑같이 맞춘다
fn settle_parts(s: &Setup, dir: &Path) -> std::io::Result<()> {
    for x in s.family.parts {
        let role = crate::media::role(x.2);
        let d = dir.join("parts").join(role);
        let Some(v) = s.parts.get(role) else {
            if d.exists() {
                std::fs::remove_dir_all(&d)?;
            }
            continue;
        };
        std::fs::create_dir_all(&d)?;
        let keep = v["path"].as_str().and_then(|p| p.rsplit('/').next());
        for e in std::fs::read_dir(&d)?.flatten() {
            if e.file_name().to_str() != keep {
                std::fs::remove_file(e.path())?;
            }
        }
    }
    Ok(())
}

/// LoRA 파일 하나를 받는다. (크기, 짐작한 계열 이름)
pub async fn fetch_lora(app: &App, ctx: &Ctx, id: &str, file: &str, dir: &Path) -> anyhow::Result<(u64, Option<&'static str>, String)> {
    let r = repo(app, "huggingface", id, None).await?;
    let f = remote_file(&r, id, file_in(&r, file)?, dir)?;
    let name = file.rsplit('/').next().unwrap_or(file);
    let n = get_all(app, ctx, name, &[f], dir, app.secrets.get(TOKEN).as_deref()).await?;
    Ok((n, crate::media::guess(&r.about).map(|f| f.name), r.trigger))
}

/// 배포 페이지에 적힌 말을 지시문에 넣을 수 있게 다듬는다
fn trigger(v: &Value) -> String {
    let s: String = v.as_str().unwrap_or("").chars().filter(|c| !matches!(c, '<' | '>')).collect();
    clip(s.split_whitespace().collect::<Vec<_>>().join(" ").trim_matches(','), 200).to_string()
}

/// 그림을 읽는 모델이면 함께 받을 그림 변환기. 정밀도는 F16 이면 충분하다
fn projector(r: &Repo) -> Option<&Remote> {
    let all: Vec<&Remote> = r.files.iter().filter(|f| f.path.to_lowercase().ends_with(".gguf") && f.path.to_lowercase().contains("mmproj")).collect();
    ["-f16", "_f16", "bf16", "q8_0"].iter().find_map(|k| all.iter().find(|f| f.path.to_lowercase().contains(k))).or(all.first()).copied()
}

fn hgn_files<'a>(h: &Hgn, r: &'a Repo) -> anyhow::Result<Vec<&'a Remote>> {
    let mut v = vec![];
    for n in std::iter::once(&h.checkpoint).chain(h.more) {
        v.push(r.files.iter().find(|f| f.path == *n).ok_or_else(|| anyhow::anyhow!("저장소에 필요한 파일이 없습니다: {n}"))?);
    }
    v.extend(r.files.iter().filter(|f| f.path.starts_with("tokenizer/")));
    Ok(v)
}

fn gb(v: &Value) -> u64 {
    (v.as_f64().unwrap_or(0.0) * 1e9) as u64
}
/// 설치된 Strata 가 지원하는 모델. 이 서버에서 쓸 만한지도 Strata 가 판단한다.
async fn strata_rows(app: &App) -> anyhow::Result<Vec<Value>> {
    anyhow::ensure!(engine::installed(&app.paths, "strata").is_some(), "Strata 는 엔진을 먼저 설치해야 지원 모델을 볼 수 있습니다");
    let mut c = tokio::process::Command::new(engine::dir(&app.paths, "strata").join("current/list"));
    c.envs(engine::strata_env(&app.paths, None)).stdin(std::process::Stdio::null()).kill_on_drop(true);
    let o = tokio::time::timeout(Duration::from_secs(30), c.output()).await??;
    let rows: Vec<Value> = o.stdout.split(|b| *b == b'\n').filter_map(|l| serde_json::from_slice(l).ok()).collect();
    anyhow::ensure!(o.status.success() && !rows.is_empty(), "Strata 의 모델 목록을 읽을 수 없습니다");
    Ok(rows)
}
/// 디스크 공간은 내려받기 전에 따로 확인하므로 메모리 판정만 본다
fn strata_fit(r: &Value, b: (u64, u64)) -> &'static str {
    let v = r["mem_verdict"].as_str().filter(|v| !v.is_empty()).or(r["verdict"].as_str()).unwrap_or("");
    // 메모리의 몇 배를 디스크에서 읽어야 하면 실행은 돼도 쓸 수 없다
    if gb(&r["fit_gb"]) > b.1.saturating_mul(3) {
        return "no";
    }
    match v {
        "fits" if fit(gb(&r["fit_gb"]), b) == "busy" => "busy",
        "fits" => "ok",
        "no" => "no",
        _ => "slow",
    }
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
        let kind = if s.contains("adaptive") {
            4
        } else if s.contains("dspark") {
            3
        } else if s.contains("mtp") {
            2
        } else {
            u8::from(s.is_empty() || s == "none")
        };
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
    pub vision: bool,
    /// 컨텍스트 한 칸의 크기와 모델이 지원하는 최대
    pub kv: Option<u64>,
    pub context: Option<u64>,
    pub weights: u64,
    pub bytes: u64,
}

#[allow(clippy::too_many_arguments)]
pub async fn fetch_model(app: &App, ctx: &Ctx, engine: &str, source: &str, id: &str, variant: &str, setup: Option<&Setup>, dir: &Path) -> anyhow::Result<Fetched> {
    let token = app.secrets.get(TOKEN);
    if engine == "snowllm" {
        return fetch_snow(app, ctx, id, variant, dir, token).await;
    }
    if engine == "strata" {
        return fetch_strata(app, ctx, id, variant, dir, token).await;
    }
    let short = id.rsplit('/').next().unwrap_or(id);
    let d = dir.to_string_lossy();
    if engine == "sdcpp" {
        let s = setup.ok_or_else(|| anyhow::anyhow!("지원하지 않는 이미지·영상 모델입니다"))?;
        let p = s.family;
        if p.fps_used() {
            engine::ffmpeg(app, ctx).await?;
        }
        let bytes = get_all(app, ctx, short, &media_files(app, id, s, variant, dir).await?, dir, token.as_deref()).await?;
        settle_parts(s, dir)?;
        let ready = preset(id).and_then(|p| p.variants.iter().find(|v| v.0 == variant));
        let file = ready.map_or(variant, |v| v.1);
        return Ok(Fetched {
            name: match ready {
                Some(_) => format!("{} {variant}", p.name),
                None => Path::new(variant).file_stem().unwrap_or_default().to_string_lossy().into_owned(),
            },
            model: Some(p.id.into()),
            settings: json!({"model_dir": d, "checkpoint": file}),
            efforts: vec![],
            template: false,
            tools: false,
            vision: false,
            kv: None,
            context: None,
            weights: bytes,
            bytes,
        });
    }
    if engine == "flm" {
        let m = flm_models(app)?
            .into_iter()
            .find(|m| m.tag == variant && m.repo == id)
            .ok_or_else(|| anyhow::anyhow!("설치된 FastFlowLM 이 지원하지 않는 모델입니다"))?;
        let r = repo(app, "huggingface", id, m.rev.as_deref()).await?;
        let to = dir.join("models").join(&m.dir);
        let files = flm_files(&m, &r)?.into_iter().map(|f| remote_file(&r, id, f, &to)).collect::<anyhow::Result<Vec<_>>>()?;
        let bytes = get_all(app, ctx, short, &files, dir, token.as_deref()).await?;
        return Ok(Fetched {
            name: format!("{} NPU", m.tag),
            model: Some(m.tag.clone()),
            settings: json!({"model_dir": d, "tag": m.tag}),
            efforts: if m.think { vec!["off", "on"] } else { vec![] },
            template: true,
            tools: true,
            vision: false,
            kv: None,
            context: Some(m.context),
            weights: m.memory.max(bytes),
            bytes,
        });
    }
    let r = repo(app, source, id, None).await?;
    let h = HGN.iter().find(|h| h.repo == id && engine == "halogen");
    let mut files: Vec<&Remote> = match (engine, h) {
        ("halogen", Some(h)) => hgn_files(h, &r)?,
        ("llama_cpp", _) => group(&r.files).into_iter().find(|g| g.0 == variant).ok_or_else(|| anyhow::anyhow!("저장소에서 파일을 찾을 수 없습니다"))?.2,
        _ => anyhow::bail!("이 엔진이 지원하지 않는 모델입니다"),
    };
    let eye = projector(&r).filter(|_| engine == "llama_cpp");
    files.extend(eye);
    let todo = files.iter().map(|f| remote_file(&r, id, f, dir)).collect::<anyhow::Result<Vec<_>>>()?;
    let bytes = get_all(app, ctx, short, &todo, dir, token.as_deref().filter(|_| source != "modelscope")).await?;
    Ok(match h {
        Some(h) => Fetched {
            name: format!("{} {}", h.name, h.label),
            model: None,
            settings: json!({"model_dir": d, "checkpoint": h.checkpoint}),
            efforts: h.efforts.to_vec(),
            template: false,
            tools: true,
            vision: false,
            kv: Some(h.kv_kib * 1024),
            context: Some(262_144),
            weights: files.iter().filter(|f| f.path != h.on_disk).map(|f| f.size).sum::<u64>() + 6 * GIB,
            bytes,
        },
        None => {
            let first = dir.join(&files[0].path);
            let info = crate::gguf::with_template(&first).ok_or_else(|| anyhow::anyhow!("받은 GGUF 파일을 읽을 수 없습니다"))?;
            let t = if r.template.is_empty() { &info.template } else { &r.template };
            let label = group(&r.files).into_iter().find(|g| g.0 == variant).map(|g| g.1).unwrap_or_default();
            Fetched {
                name: format!("{} {label}", short.trim_end_matches("-GGUF").trim_end_matches("-gguf")),
                model: None,
                settings: match eye {
                    Some(e) => {
                        json!({"model_path": first.to_string_lossy(), "mmproj": dir.join(&e.path).to_string_lossy()})
                    }
                    None => json!({"model_path": first.to_string_lossy()}),
                },
                efforts: match () {
                    _ if t.contains("enable_thinking") => vec!["off", "on"],
                    _ if t.contains("reasoning_effort") => vec!["low", "medium", "high"],
                    _ => vec![],
                },
                template: true,
                tools: t.is_empty() || t.contains("tools"),
                vision: eye.is_some(),
                kv: info.kv_per_token.map(|n| n * 4), // K 와 V, f16
                context: info.context.or(r.context),
                weights: bytes,
                bytes,
            }
        }
    })
}

/// 이미 있는 파일은 재사용하고 나머지만 받는다. 전체 크기를 돌려준다.
async fn get_all(app: &App, ctx: &Ctx, name: &str, files: &[File], dir: &Path, token: Option<&str>) -> anyhow::Result<u64> {
    let bytes: u64 = files.iter().map(|f| f.size).sum();
    std::fs::create_dir_all(dir)?;
    crate::blobs::reuse(&app.paths, ctx, files).await?;
    let have: u64 = files
        .iter()
        .map(|f| std::fs::metadata(&f.path).or_else(|_| std::fs::metadata(format!("{}.part", f.path.display()))).map_or(0, |m| m.len().min(f.size)))
        .sum();
    need_space(dir, bytes - have)?;
    ctx.step(format!("{name} 내려받기"));
    download(&client()?, ctx, files, token).await?;
    crate::blobs::keep(&app.paths, files);
    Ok(bytes)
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
        vision: false,
        // 레시피에는 기본값만 있고 상한이 없다. 실제 사용량은 모델마다 다르므로 넉넉히 잡는다
        kv: Some(200 << 10),
        context: None,
        weights: bytes,
        bytes,
    })
}

/// 계열에 맞는 실행 파일과 모델을 공식 명령으로 받는다. 해시 확인과 이어받기도 그 명령이 한다.
async fn fetch_strata(app: &App, ctx: &Ctx, id: &str, variant: &str, dir: &Path, token: Option<String>) -> anyhow::Result<Fetched> {
    let r = strata_rows(app).await?.into_iter().find(|r| r["family"] == id && r["model"] == variant);
    let r = r.ok_or_else(|| anyhow::anyhow!("설치된 Strata 가 지원하지 않는 모델입니다"))?;
    let bytes = gb(&r["download_gb"]);
    std::fs::create_dir_all(dir)?;
    need_space(dir, bytes.saturating_sub(used(dir)))?;
    need_space(&engine::dir(&app.paths, "strata"), 2 * GIB)?;
    ctx.step("실행 파일 받는 중 (약 0.5GB)".into());
    let log = dir.join("fetch.jsonl");
    let mut c = tokio::process::Command::new("/bin/sh");
    c.args(["-c", "exec \"$@\" >\"$0\""]).arg(&log).arg(engine::dir(&app.paths, "strata").join("current/bin/strata"));
    c.args(["install", "--family", id, "--model", variant, "--context", "32768", "--vision", "no", "--yes", "--no-start", "--output", "jsonl"]);
    c.arg("--data-dir").arg(dir.join("setup")).arg("--models-dir").arg(dir.join("files"));
    c.envs(engine::strata_env(&app.paths, Some(dir))).current_dir(dir).stdin(std::process::Stdio::null());
    if let Some(t) = token {
        c.env("HF_TOKEN", t);
    }
    std::fs::write(&log, "")?;
    let watch = async {
        let (mut at, mut label, mut rest) = (0u64, String::new(), String::new());
        loop {
            tokio::time::sleep(Duration::from_secs(1)).await;
            let Ok(new) = read_from(&log, at) else { continue };
            at += new.len() as u64;
            rest.push_str(&String::from_utf8_lossy(&new));
            let whole = rest.rfind('\n').map_or(0, |i| i + 1);
            let lines: String = rest.drain(..whole).collect();
            let last = lines.lines().filter_map(|l| serde_json::from_str::<Value>(l).ok()).rfind(|v| v["event"] == "progress");
            let Some(v) = last else { continue };
            let name = v["label"].as_str().unwrap_or("");
            if name != label {
                label = name.into();
                ctx.step(format!("{} 내려받기", clip(name, 80)));
            }
            if let (Some(d), Some(t)) = (v["done_bytes"].as_u64(), v["total_bytes"].as_u64()) {
                ctx.progress(d.min(t), t);
            }
        }
    };
    let done = tokio::select! {
        r = engine::run_script(app, ctx, c) => r,
        _ = watch => Ok(()),
    };
    let _ = std::fs::remove_file(&log);
    done?;
    let bytes = used(&dir.join("files"));
    ctx.progress(bytes, bytes);
    Ok(Fetched {
        name: format!("{} {variant}", r["family_title"].as_str().unwrap_or(id)),
        model: None,
        settings: json!({"model_dir": dir.to_string_lossy(), "family": id, "variant": variant}),
        // 이 계열은 생각을 끌 수 없다
        efforts: if id == "glimmer" { vec!["low", "medium", "high"] } else { vec!["off", "low", "medium", "high"] },
        template: false,
        tools: true,
        vision: false,
        // KV 캐시는 Strata 가 모델과 함께 배분하고 따로 알려 주지 않는다
        kv: None,
        context: r["context"].as_u64(),
        weights: gb(&r["fit_gb"]),
        bytes,
    })
}
fn read_from(p: &Path, at: u64) -> std::io::Result<Vec<u8>> {
    use std::io::{Read, Seek};
    let mut f = std::fs::File::open(p)?;
    f.seek(std::io::SeekFrom::Start(at))?;
    let mut v = vec![];
    f.read_to_end(&mut v)?;
    Ok(v)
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
    fn size_in_the_name() {
        for (n, want) in [
            ("Qwen4-35B-A3B-GGUF", Some(35_000_000_000)),
            ("Qwen3.5-0.8B-GGUF", Some(800_000_000)),
            ("Mixtral-8x7B-Instruct-v0.1-GGUF", Some(56_000_000_000)),
            ("gemma-3-270m-it", Some(270_000_000)),
            ("Gemma-4-E4B-it-GGUF", None),
            ("Qwen3.8-Flash-Next-GGUF", None),
            ("b-m-x-GGUF", None),
        ] {
            assert_eq!(named_size(n), want, "{n}");
        }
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
        assert_eq!(
            g.iter().map(|x| (x.0.as_str(), x.1.as_str())).collect::<Vec<_>>(),
            [("M-UD-Q4_K_XL", "UD-Q4_K_XL"), ("M-Q8_0", "Q8_0"), ("BF16/M-BF16", "BF16")]
        );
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
        let v = best_recipes(vec![
            r("m-old", "Q4", "MTP k=2", 9),
            r("m:q4", "Q4", "none", 9),
            r("m:q4:mtp-adaptive", "Q4", "mtp-adaptive", 9),
            r("m:q8", "Q8", "none", 9),
            r("m:0", "Q2", "none", 0),
        ]);
        assert_eq!(v.iter().map(|x| x["id"].as_str().unwrap()).collect::<Vec<_>>(), ["m:q4:mtp-adaptive", "m:q8"]);
    }

    #[test]
    fn memory_verdict() {
        assert_eq!(fit(10 * GIB, (20 * GIB, 100 * GIB)), "ok");
        assert_eq!(fit(20 * GIB, (20 * GIB, 100 * GIB)), "busy");
        assert_eq!(fit(100 * GIB, (20 * GIB, 100 * GIB)), "no");
    }
}
