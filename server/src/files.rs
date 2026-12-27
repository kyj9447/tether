//! 폴더 목록, 모델 파일 찾기, 이미지 미리보기, Codex 카탈로그 가져오기.
use crate::util::*;
use image::{DynamicImage, ImageDecoder, ImageReader};
use serde_json::{json, Value};
use std::hash::{Hash, Hasher};
use std::io::{Read, Seek};
use std::os::unix::fs::OpenOptionsExt;
use std::path::{Path, PathBuf};
use std::time::{Instant, UNIX_EPOCH};

fn io_err(e: std::io::Error) -> RpcError {
    match e.kind() {
        std::io::ErrorKind::NotFound => RpcError::not_found("경로를 찾을 수 없습니다"),
        std::io::ErrorKind::PermissionDenied => RpcError::invalid("읽을 권한이 없습니다"),
        _ => RpcError::invalid(format!("경로를 읽을 수 없습니다: {e}")),
    }
}

fn mtime(m: &std::fs::Metadata) -> i64 {
    m.modified().ok().and_then(|t| t.duration_since(UNIX_EPOCH).ok()).map(|d| d.as_millis() as i64).unwrap_or(0)
}

pub fn list(path: Option<&str>) -> RpcResult {
    const MAX: usize = 5000;
    let dir = match path {
        Some(p) if !p.is_empty() => expand_path(p)?,
        _ => home_dir(),
    };
    let dir = dir.canonicalize().map_err(io_err)?;
    let mut v = vec![];
    let mut truncated = false;
    for e in std::fs::read_dir(&dir).map_err(io_err)?.flatten() {
        if v.len() >= MAX {
            truncated = true;
            break;
        }
        // UTF-8 이 아닌 이름은 JSON 으로 정확히 전달할 수 없어 뺀다
        let (Ok(name), Some(p)) = (e.file_name().into_string(), e.path().to_str().map(String::from)) else { continue };
        let Ok(m) = e.metadata() else { continue };
        let kind = if m.is_symlink() { "link" } else if m.is_dir() { "dir" } else { "file" };
        let mut o = json!({"name": name, "path": p, "kind": kind, "size": if m.is_file() { m.len() } else { 0 }, "modified_at": mtime(&m)});
        if kind == "link" {
            let t = std::fs::metadata(e.path()).ok();
            o["target_kind"] = json!(t.map(|t| if t.is_dir() { "dir" } else { "file" }));
        }
        v.push(o);
    }
    let is_dir = |o: &Value| o["kind"] == "dir" || o["target_kind"] == "dir";
    v.sort_by_cached_key(|o| (!is_dir(o), o["name"].as_str().unwrap_or("").to_lowercase()));
    Ok(json!({"path": dir, "parent": dir.parent(), "entries": v, "truncated": truncated}))
}

pub fn scan(path: &str) -> RpcResult {
    let root = expand_path(path)?;
    if !root.is_dir() {
        return Err(RpcError::not_found("폴더를 찾을 수 없습니다"));
    }
    let start = Instant::now();
    let (mut items, mut seen, mut truncated) = (vec![], 0usize, false);
    let w = ignore::WalkBuilder::new(&root).standard_filters(false).max_depth(Some(8)).follow_links(false).build();
    for e in w.flatten() {
        seen += 1;
        if items.len() >= 1000 || seen > 200_000 || start.elapsed().as_secs() >= 15 {
            truncated = true;
            break;
        }
        let p = e.path();
        let Some(ext) = p.extension().and_then(|x| x.to_str()).map(|s| s.to_lowercase()) else { continue };
        if !["gguf", "safetensors", "hgn"].contains(&ext.as_str()) {
            continue;
        }
        // 모델 저장소는 링크를 자주 쓰므로 파일 링크는 대상의 크기를 본다
        let Ok(m) = std::fs::metadata(p) else { continue };
        if let (true, Some(s)) = (m.is_file(), p.to_str()) {
            items.push(json!({"path": s, "name": e.file_name().to_string_lossy(), "size": m.len(), "format": ext}));
        }
    }
    items.sort_by(|a, b| a["path"].as_str().cmp(&b["path"].as_str()));
    Ok(json!({"items": items, "truncated": truncated}))
}

const MAX_PIXELS: u64 = 50_000_000;
const MAX_ALLOC: u64 = 400 << 20;
const MAX_INPUT: u64 = 100 << 20;

pub fn preview(cache: &Path, path: &str, max_edge: u32) -> RpcResult {
    let src = expand_path(path)?.canonicalize().map_err(io_err)?;
    let mut f = std::fs::OpenOptions::new().read(true).custom_flags(libc::O_NONBLOCK).open(&src).map_err(io_err)?;
    let m = f.metadata().map_err(io_err)?;
    if !m.is_file() {
        return Err(RpcError::invalid("일반 파일이 아닙니다"));
    }
    if m.len() > MAX_INPUT {
        return Err(RpcError::invalid("이미지 파일이 너무 큽니다"));
    }
    let bad = |_| RpcError::invalid("미리볼 수 없는 이미지입니다");
    let mut limits = image::Limits::default();
    limits.max_alloc = Some(MAX_ALLOC);
    limits.max_image_width = Some(30_000);
    limits.max_image_height = Some(30_000);
    let open = |f: std::fs::File| ImageReader::new(std::io::BufReader::new(f)).with_guessed_format().map_err(io_err);
    // 1차: 머리말만 읽어 픽셀 수를 확인한다
    let mut r = open(f.try_clone().map_err(io_err)?)?;
    if r.format().is_none() {
        return Err(RpcError::invalid("지원하지 않는 이미지 형식입니다"));
    }
    r.limits(limits.clone());
    let mut dec = r.into_decoder().map_err(bad)?;
    let (w, h) = dec.dimensions();
    if w as u64 * h as u64 > MAX_PIXELS || dec.total_bytes() > MAX_ALLOC {
        return Err(RpcError::invalid(format!("이미지 해상도가 너무 큽니다 ({w}x{h}, 최대 {}만 픽셀)", MAX_PIXELS / 10_000)));
    }
    let orient = dec.orientation().unwrap_or(image::metadata::Orientation::NoTransforms);
    drop(dec);

    let mut hs = [std::collections::hash_map::DefaultHasher::new(), std::collections::hash_map::DefaultHasher::new()];
    for (i, h) in hs.iter_mut().enumerate() {
        (i, &src, m.len(), mtime(&m), max_edge).hash(h);
    }
    let out = cache.join(format!("{:016x}{:016x}.jpg", hs[0].finish(), hs[1].finish()));
    let (ow, oh) = {
        use image::metadata::Orientation::*;
        if matches!(orient, Rotate90 | Rotate270 | Rotate90FlipH | Rotate270FlipH) { (h, w) } else { (w, h) }
    };
    let reply = |pw: u32, ph: u32| json!({"preview_path": out, "width": pw, "height": ph, "original_width": ow, "original_height": oh, "original_size": m.len()});
    if let Ok((pw, ph)) = image::image_dimensions(&out) {
        return Ok(reply(pw, ph));
    }
    f.rewind().map_err(io_err)?;
    let mut r = open(f)?;
    r.limits(limits);
    let mut img = r.decode().map_err(bad)?;
    if w > max_edge || h > max_edge {
        img = img.thumbnail(max_edge, max_edge);
    }
    img.apply_orientation(orient);
    // JPEG 에는 투명도가 없으므로 흰 바탕에 합친다
    let mut rgba = img.into_rgba8();
    for p in rgba.pixels_mut() {
        let a = p[3] as u32;
        for c in 0..3 {
            p[c] = ((p[c] as u32 * a + 255 * (255 - a)) / 255) as u8;
        }
    }
    let rgb = DynamicImage::ImageRgba8(rgba).into_rgb8();
    let mut buf = vec![];
    image::codecs::jpeg::JpegEncoder::new_with_quality(&mut buf, 82)
        .encode_image(&rgb)
        .map_err(|_| RpcError::internal("미리보기를 만들 수 없습니다"))?;
    prune(cache);
    atomic_write(&out, &buf, 0o600).map_err(|e| RpcError::internal(format!("미리보기를 저장할 수 없습니다: {e}")))?;
    Ok(reply(rgb.width(), rgb.height()))
}

/// 오래된 미리보기부터 지워 300개 아래로 유지
fn prune(cache: &Path) {
    let mut v: Vec<(std::time::SystemTime, PathBuf)> = std::fs::read_dir(cache)
        .into_iter()
        .flatten()
        .flatten()
        .filter_map(|e| Some((e.metadata().ok()?.modified().ok()?, e.path())))
        .collect();
    v.sort();
    for (_, p) in v.iter().take(v.len().saturating_sub(299)) {
        let _ = std::fs::remove_file(p);
    }
}

fn effort_label(id: &str) -> &str {
    match id {
        "none" => "추론 끄기",
        "minimal" => "최소",
        "low" => "낮음",
        "medium" => "보통",
        "high" => "높음",
        "xhigh" => "매우 높음",
        "max" => "최대",
        x => x,
    }
}

pub fn import_codex(path: &str, backend_id: &str) -> RpcResult {
    let p = expand_path(path)?;
    let f = std::fs::OpenOptions::new().read(true).custom_flags(libc::O_NONBLOCK).open(p).map_err(io_err)?;
    if !f.metadata().map_err(io_err)?.is_file() {
        return Err(RpcError::invalid("일반 파일이 아닙니다"));
    }
    let mut b = vec![];
    f.take((8 << 20) + 1).read_to_end(&mut b).map_err(io_err)?;
    let doc: Value = serde_json::from_slice(&b).map_err(|_| RpcError::invalid("Codex 모델 카탈로그(JSON)가 아닙니다"))?;
    let models = doc["models"].as_array().ok_or_else(|| RpcError::invalid("models 배열이 없습니다"))?;
    let (mut entries, mut issues) = (vec![], vec![]);
    let mut ids = std::collections::HashSet::new();
    let mut warn = |i: usize, code: &str, m: &str| {
        issues.push(json!({"path": format!("/entries/{i}"), "severity": "warning", "code": code, "message": m}))
    };
    for (n, m) in models.iter().enumerate() {
        let i = entries.len();
        let Some(slug) = m["slug"].as_str().filter(|s| !s.is_empty()) else {
            warn(i, "no_slug", &format!("{}번째 모델에 slug 가 없어 건너뛰었습니다", n + 1));
            continue;
        };
        let base: String = slug.chars().map(|c| if c.is_ascii_alphanumeric() || "._-".contains(c) { c } else { '-' }).take(56).collect();
        let base = if base.starts_with(|c: char| c.is_ascii_alphanumeric()) { base } else { format!("m{base}") };
        let mut id = base.clone();
        let mut k = 2;
        while !ids.insert(id.clone()) {
            id = format!("{base}-{k}");
            k += 1;
        }
        let ctx = m["context_window"].as_u64().filter(|c| *c >= 1024).unwrap_or_else(|| {
            warn(i, "no_context", "context_window 가 없어 32768 로 정했습니다");
            32768
        });
        let compact = m["auto_compact_token_limit"].as_u64().filter(|c| *c > 0 && *c < ctx).unwrap_or_else(|| {
            warn(i, "no_compact", "자동 압축 기준이 없거나 잘못돼 컨텍스트의 75% 로 정했습니다");
            ctx / 4 * 3
        });
        let levels: Vec<(&str, &str)> = m["supported_reasoning_levels"]
            .as_array()
            .into_iter()
            .flatten()
            .filter_map(|l| Some((l["effort"].as_str().or(l.as_str())?, l["description"].as_str().unwrap_or(""))))
            .collect();
        let reasoning = !levels.is_empty();
        let default = m["default_reasoning_level"].as_str().unwrap_or("");
        let levels = if reasoning { levels } else { vec![(if default.is_empty() { "default" } else { default }, "")] };
        let mut no_limit = false;
        let efforts: Vec<Value> = levels
            .iter()
            .map(|(e, d)| {
                let out = m["output_limits"][e].as_u64().filter(|o| *o > 0 && *o < ctx).unwrap_or_else(|| {
                    no_limit = true;
                    8192.min(ctx / 4)
                });
                json!({"id": e, "label": effort_label(e), "description": d, "context_limit": ctx, "max_output_tokens": out, "compact_at": compact, "params": {}})
            })
            .collect();
        if no_limit {
            warn(i, "no_output_limit", "출력 한도가 없는 effort 는 8192 토큰(또는 컨텍스트의 1/4)으로 정했습니다");
        }
        let instructions = m["base_instructions"].as_str().unwrap_or("");
        if !instructions.is_empty() {
            warn(i, "instructions", "Codex 용 기본 지침을 그대로 가져왔습니다. 내용을 확인하세요");
        }
        let def = if levels.iter().any(|l| l.0 == default) { default } else { levels[0].0 };
        entries.push(json!({
            "id": id, "name": m["display_name"].as_str().unwrap_or(slug), "description": m["description"].as_str().unwrap_or(""),
            "backend_id": backend_id, "model": slug, "order": m["priority"].as_i64().unwrap_or(n as i64),
            "hidden": m["visibility"].as_str().is_some_and(|v| v != "list"),
            "capabilities": {"tools": true, "reasoning": reasoning,
                "images": m["input_modalities"].as_array().is_some_and(|a| a.iter().any(|x| x == "image"))},
            "default_effort": def, "efforts": efforts,
            "sampling": {"temperature": null, "top_p": null}, "instructions": instructions,
        }));
    }
    Ok(json!({"entries": entries, "issues": issues}))
}

#[cfg(test)]
mod tests {
    use super::*;
    fn dir() -> PathBuf {
        let d = std::env::temp_dir().join(format!("tether-f-{}", uuid::Uuid::new_v4()));
        std::fs::create_dir_all(&d).unwrap();
        d
    }
    fn crc(b: &[u8]) -> u32 {
        !b.iter().fold(!0u32, |mut c, x| {
            c ^= *x as u32;
            for _ in 0..8 {
                c = if c & 1 == 1 { 0xEDB88320 ^ (c >> 1) } else { c >> 1 };
            }
            c
        })
    }

    #[test]
    fn preview_scales_and_limits() {
        let d = dir();
        let p = d.join("a.png");
        image::RgbaImage::from_pixel(400, 200, image::Rgba([255, 0, 0, 0])).save(&p).unwrap();
        let r = preview(&d, p.to_str().unwrap(), 100).unwrap();
        assert_eq!((r["width"].as_u64(), r["height"].as_u64(), r["original_width"].as_u64()), (Some(100), Some(50), Some(400)));
        let j = image::open(r["preview_path"].as_str().unwrap()).unwrap().into_rgb8();
        assert!(j.get_pixel(5, 5)[1] > 250, "투명 부분은 흰색이어야 한다");
        assert_eq!(preview(&d, p.to_str().unwrap(), 100).unwrap(), r);
        // 작은 파일이 거대한 크기를 주장하는 경우
        let mut b = std::fs::read(&p).unwrap();
        b[16..20].copy_from_slice(&29_000u32.to_be_bytes());
        b[20..24].copy_from_slice(&29_000u32.to_be_bytes());
        let c = crc(&b[12..29]);
        b[29..33].copy_from_slice(&c.to_be_bytes());
        std::fs::write(d.join("bomb.png"), b).unwrap();
        let e = preview(&d, d.join("bomb.png").to_str().unwrap(), 100).unwrap_err();
        assert!(e.message.contains("해상도"), "{}", e.message);
        std::fs::write(d.join("x.png"), "아님").unwrap();
        assert!(preview(&d, d.join("x.png").to_str().unwrap(), 100).is_err());
        std::fs::remove_dir_all(d).unwrap();
    }

    #[test]
    fn codex_import() {
        let d = dir();
        let p = d.join("m.json");
        std::fs::write(&p, json!({"models":[
            {"slug":"muse/1.5","display_name":"M","default_reasoning_level":"high","visibility":"list",
             "supported_reasoning_levels":[{"effort":"low"},{"effort":"high","description":"높음"}],
             "context_window":327680,"auto_compact_token_limit":49152,"output_limits":{"low":8192}},
            {"display_name":"slug 없음"}]}).to_string()).unwrap();
        let r = import_codex(p.to_str().unwrap(), "gw").unwrap();
        let e = &r["entries"][0];
        assert_eq!((e["id"].as_str(), e["model"].as_str(), e["default_effort"].as_str()), (Some("muse-1.5"), Some("muse/1.5"), Some("high")));
        assert_eq!(e["efforts"][0]["max_output_tokens"], 8192);
        assert_eq!(e["efforts"][1]["compact_at"], 49152);
        assert_eq!(r["entries"].as_array().unwrap().len(), 1);
        // 초안이 실제 설정 검사를 통과하는가
        let mut doc = crate::config::default_document();
        doc["backends"][0]["id"] = json!("gw");
        doc["catalog"] = r["entries"].clone();
        doc["default_catalog_id"] = json!("muse-1.5");
        let c = crate::config::parse(&doc).unwrap();
        let env = crate::config::Env { secrets: Default::default(), own_ports: Default::default(), memory_total: None };
        assert!(crate::config::validate(&c, &env).ok());
        std::fs::remove_dir_all(d).unwrap();
    }
}
