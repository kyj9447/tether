//! 이미지와 영상 모델. 파일 구성과 실행 방법이 정해진 것만 지원하며, 대화 모델이 도구로 부른다.
use crate::app::App;
use crate::tools::{self, ToolResult};
use crate::util::*;
use serde_json::{json, Map, Value};
use std::path::{Path, PathBuf};
use std::time::Duration;
use tokio::io::AsyncReadExt;
use tokio_util::sync::CancellationToken;

pub const VIDEO_EXT: &str = ".webm";

pub struct Preset {
    /// 본체의 저장소. 모델 id 로도 쓴다.
    pub repo: &'static str,
    pub name: &'static str,
    /// (종류, 본체 파일)
    pub variants: &'static [(&'static str, &'static str)],
    /// (저장소, 파일, 실행 옵션)
    pub parts: &'static [(&'static str, &'static str, &'static str)],
    pub image: bool,
    pub edit: bool,
    pub video: bool,
    pub steps: i64,
    args: &'static [&'static str],
    /// 기본 크기
    pub size: (i64, i64),
    pub license: &'static str,
}

pub const PRESETS: [Preset; 3] = [
    Preset {
        repo: "leejet/FLUX.2-klein-4B-GGUF",
        name: "FLUX.2 klein 4B",
        variants: &[("Q4_0", "flux-2-klein-4b-Q4_0.gguf"), ("Q8_0", "flux-2-klein-4b-Q8_0.gguf")],
        parts: &[
            ("unsloth/Qwen3-4B-GGUF", "Qwen3-4B-Q4_K_M.gguf", "--llm"),
            ("black-forest-labs/FLUX.2-small-decoder", "full_encoder_small_decoder.safetensors", "--vae"),
        ],
        image: true,
        edit: true,
        video: false,
        steps: 4,
        args: &["--cfg-scale", "1.0"],
        size: (1024, 1024),
        license: "apache-2.0",
    },
    Preset {
        repo: "leejet/Z-Image-Turbo-GGUF",
        name: "Z-Image-Turbo",
        variants: &[("Q4_0", "z_image_turbo-Q4_0.gguf"), ("Q8_0", "z_image_turbo-Q8_0.gguf")],
        parts: &[
            ("unsloth/Qwen3-4B-Instruct-2507-GGUF", "Qwen3-4B-Instruct-2507-Q4_K_M.gguf", "--llm"),
            ("Comfy-Org/z_image_turbo", "split_files/vae/ae.safetensors", "--vae"),
        ],
        image: true,
        edit: false,
        video: false,
        steps: 8,
        args: &["--cfg-scale", "1.0"],
        size: (1024, 1024),
        license: "apache-2.0",
    },
    Preset {
        repo: "QuantStack/Wan2.2-TI2V-5B-GGUF",
        name: "Wan2.2 TI2V 5B",
        variants: &[("Q4_K_M", "Wan2.2-TI2V-5B-Q4_K_M.gguf"), ("Q8_0", "Wan2.2-TI2V-5B-Q8_0.gguf")],
        parts: &[
            ("QuantStack/Wan2.2-TI2V-5B-GGUF", "VAE/Wan2.2_VAE.safetensors", "--vae"),
            ("city96/umt5-xxl-encoder-gguf", "umt5-xxl-encoder-Q4_K_M.gguf", "--t5xxl"),
        ],
        image: false,
        edit: false,
        video: true,
        steps: 20,
        args: &["--cfg-scale", "5.0", "--sampling-method", "euler", "--flow-shift", "5.0", "--vae-tiling"],
        size: (832, 480),
        license: "apache-2.0",
    },
];

pub fn find(repo: &str) -> Option<&'static Preset> {
    PRESETS.iter().find(|p| p.repo == repo)
}

pub enum Want<'a> {
    Image { refs: &'a [std::path::PathBuf] },
    Video { first: Option<&'a Path>, frames: i64 },
}

pub struct Job<'a> {
    pub prompt: &'a str,
    pub want: Want<'a>,
    pub size: (i64, i64),
    pub seed: i64,
    pub out: &'a Path,
}

/// sd-cli 에 넘길 인자
pub fn args(p: &Preset, settings: &Map<String, Value>, j: &Job) -> Vec<String> {
    let dir = Path::new(crate::config::text(settings, "model_dir"));
    let at = |f: &str| dir.join(f).to_string_lossy().into_owned();
    let mut v: Vec<String> = vec![];
    let mut add = |a: &[&str]| v.extend(a.iter().map(|s| s.to_string()));
    add(&["--diffusion-model", &at(crate::config::text(settings, "checkpoint"))]);
    for (_, f, flag) in p.parts {
        add(&[flag, &at(f)]);
    }
    add(p.args);
    let steps = match crate::config::int(settings, "steps") {
        0 => p.steps,
        n => n,
    };
    // 본체가 16 의 배수만 받는다
    let even = |n: i64| (n.clamp(256, 2048) / 16 * 16).to_string();
    add(&["--steps", &steps.to_string(), "-W", &even(j.size.0), "-H", &even(j.size.1), "--seed", &j.seed.to_string()]);
    add(&["--attn-type", "off,diffusion=flash"]);
    if crate::config::text(settings, "device") == "cpu" {
        add(&["--backend", "cpu"]);
    }
    match &j.want {
        Want::Image { refs } => {
            for r in refs.iter() {
                add(&["-r", &r.to_string_lossy()]);
            }
        }
        Want::Video { first, frames } => {
            // 4n+1 프레임이어야 한다
            add(&["-M", "vid_gen", "--fps", "24", "--video-frames", &(frames.clamp(&5, &121) / 4 * 4 + 1).to_string()]);
            if let Some(f) = first {
                add(&["-i", &f.to_string_lossy()]);
            }
        }
    }
    add(&["-o", &j.out.to_string_lossy(), "-p", j.prompt]);
    v
}

/// 쓸 수 있는 이미지·영상 모델과 프로파일 별명. 보이는 순서가 기본값을 정한다.
pub fn available(app: &App) -> Vec<(&'static Preset, String)> {
    let c = app.config();
    if crate::engine::installed(&app.paths, "sdcpp").is_none() {
        return vec![];
    }
    let hidden = |id: &str| c.doc["profiles"].as_array().is_some_and(|a| a.iter().any(|p| p["id"] == id && p["hidden"] == true));
    c.cfg
        .catalog
        .iter()
        .filter(|e| c.cfg.instance(&e.id).is_some_and(|b| b.media()) && !hidden(&e.id))
        .filter_map(|e| Some((find(&e.model)?, e.name.clone())))
        .collect()
}

/// 이미지나 영상을 만들어 프로젝트에 저장한다
pub async fn run(app: &App, root: &Path, tool: &str, a: &Value, stop: &CancellationToken, emit: &(dyn Fn(&str) + Send + Sync)) -> Result<ToolResult, String> {
    let video = tool == "generate_video";
    let fit = |p: &Preset| match tool {
        "edit_image" => p.edit,
        "generate_video" => p.video,
        _ => p.image,
    };
    let all: Vec<_> = available(app).into_iter().filter(|m| fit(m.0)).collect();
    let (preset, alias) = match a["model"].as_str().filter(|s| !s.is_empty()) {
        Some(n) => all
            .iter()
            .find(|m| m.1.eq_ignore_ascii_case(n.trim()))
            .ok_or_else(|| format!("쓸 수 없는 모델입니다. 가능한 모델: {}", all.iter().map(|m| m.1.as_str()).collect::<Vec<_>>().join(", ")))?,
        None => all.first().ok_or("이 작업을 할 수 있는 모델이 설치되어 있지 않습니다")?,
    };
    let prompt = a["prompt"].as_str().filter(|s| !s.trim().is_empty()).ok_or("prompt 가 필요합니다")?;
    if prompt.contains('\0') || prompt.len() > 20_000 {
        return Err("prompt 가 올바르지 않습니다".into());
    }
    let input = |v: &Value| -> Result<PathBuf, String> {
        let p = tools::resolve(root, v.as_str().ok_or("이미지 경로가 필요합니다")?)?;
        if p.is_file() {
            Ok(p)
        } else {
            Err(format!("이미지가 없습니다: {}", v.as_str().unwrap_or("")))
        }
    };
    let refs = match &a["images"] {
        Value::Array(v) if tool == "edit_image" && (1..=4).contains(&v.len()) => v.iter().map(input).collect::<Result<Vec<_>, _>>()?,
        _ if tool == "edit_image" => return Err("images 에 1~4개의 경로가 필요합니다".into()),
        _ => vec![],
    };
    let first = match &a["image"] {
        v @ Value::String(s) if video && !s.is_empty() => Some(input(v)?),
        _ => None,
    };
    let ext = if video { VIDEO_EXT } else { ".png" };
    let to = target(root, a["path"].as_str().unwrap_or(""), ext)?;

    let _one = tokio::select! {
        g = app.media_lock.lock() => g,
        _ = stop.cancelled() => return Err("사용자가 중단했습니다".into()),
    };
    let mut told = false;
    let c = app.config();
    let b = c.cfg.by_alias(alias).and_then(|e| c.cfg.backend(&e.backend_id)).ok_or("모델이 삭제됐습니다")?;
    loop {
        let r = {
            let _g = app.start_lock.lock().await;
            app.make_room(b).await
        };
        match r {
            // 다른 세션의 모델이 메모리를 쓰고 있으면 끝날 때까지 기다린다
            Err(e) if e.kind == crate::app::NO_ROOM => {
                if !std::mem::replace(&mut told, true) {
                    emit("메모리가 비기를 기다리는 중\n");
                }
                tokio::select! {
                    _ = tokio::time::sleep(Duration::from_secs(1)) => {}
                    _ = stop.cancelled() => return Err("사용자가 중단했습니다".into()),
                }
            }
            r => break r.map_err(|e| e.message)?,
        }
    }
    let r = b.resolved();
    let or = |k: &str, d: i64| match a[k].as_f64().map(|n| n as i64).unwrap_or(0) {
        0 => match crate::config::int(&r, k) {
            0 => d,
            n => n,
        },
        n => n,
    };
    // 고칠 때는 원본의 비율을 지킨다
    let base = refs.first().or(first.as_ref()).and_then(|p| image::image_dimensions(p).ok()).map_or(preset.size, |(w, h)| {
        let (w, h) = (w.max(1) as f64, h.max(1) as f64);
        let k = ((preset.size.0 * preset.size.1) as f64 / (w * h)).sqrt();
        ((w * k).round() as i64, (h * k).round() as i64)
    });
    let dir = app.paths.state.join("media");
    std::fs::create_dir_all(&dir).map_err(|e| e.to_string())?;
    let tmp = dir.join(format!("{}{ext}", new_id("out")));
    let job = Job {
        prompt,
        want: if video {
            Want::Video { first: first.as_deref(), frames: (a["seconds"].as_f64().unwrap_or(2.0).clamp(0.2, 5.0) * 24.0) as i64 }
        } else {
            Want::Image { refs: &refs }
        },
        size: (or("width", base.0), or("height", base.1)),
        seed: a["seed"].as_i64().filter(|n| *n >= 0).unwrap_or_else(|| now_ms() % 1_000_000_007),
        out: &tmp,
    };
    let cur = crate::engine::dir(&app.paths, "sdcpp").join("current").canonicalize().map_err(|_| "이미지 엔진이 설치되어 있지 않습니다")?;
    let started = std::time::Instant::now();
    let done = exec(app, &cur, &args(preset, &r, &job), Duration::from_secs(crate::config::int(&r, "timeout_s").max(10) as u64), stop, emit).await;
    let saved = done.and_then(|_| {
        if !std::fs::metadata(&tmp).is_ok_and(|m| m.len() > 0) {
            return Err("엔진이 결과를 만들지 못했습니다".into());
        }
        // 오래 걸리는 사이 바뀌었을 수 있으므로 자리를 다시 확인한다
        let to = target(root, to.to_str().ok_or("경로가 UTF-8 이 아닙니다")?, ext)?;
        std::fs::create_dir_all(to.parent().ok_or("저장할 폴더가 없습니다")?).map_err(|e| e.to_string())?;
        tools::resolve(root, to.to_str().unwrap_or(""))?;
        std::fs::copy(&tmp, &to).map_err(|e| format!("저장할 수 없습니다: {e}"))?;
        use std::os::unix::fs::PermissionsExt;
        let _ = std::fs::set_permissions(&to, std::fs::Permissions::from_mode(0o644));
        Ok(to)
    });
    let _ = std::fs::remove_file(&tmp);
    let to = saved?;
    let rel = root.canonicalize().ok().and_then(|r| to.strip_prefix(r).ok().map(|p| p.to_string_lossy().into_owned())).unwrap_or_default();
    let mut out = ToolResult::done(
        format!("Saved {rel} ({}x{}, seed {}, {} s, model {alias})", job.size.0 / 16 * 16, job.size.1 / 16 * 16, job.seed, started.elapsed().as_secs()),
        false,
    );
    out.files = vec![json!({"path": to, "kind": if video { "video" } else { "image" }})];
    Ok(out)
}

/// 저장할 자리. 이미 있는 파일은 덮어쓰지 않고 번호를 붙인다.
fn target(root: &Path, want: &str, ext: &str) -> Result<PathBuf, String> {
    let want = if want.is_empty() { format!("generated/{}{ext}", if ext == ".png" { "image" } else { "video" }) } else { want.to_string() };
    let want = if want.to_lowercase().ends_with(ext) { want } else { format!("{want}{ext}") };
    let p = tools::resolve(root, &want)?;
    let stem = p.file_stem().unwrap_or_default().to_string_lossy().into_owned();
    (1..)
        .map(|n| if n == 1 { p.clone() } else { p.with_file_name(format!("{stem}-{n}{ext}")) })
        .find(|p| p.symlink_metadata().is_err())
        .ok_or_else(|| "저장할 이름이 없습니다".into())
}

async fn exec(app: &App, cur: &Path, args: &[String], limit: Duration, stop: &CancellationToken, emit: &(dyn Fn(&str) + Send + Sync)) -> Result<(), String> {
    let (rx, tx) = std::io::pipe().map_err(|e| e.to_string())?;
    let mut c = tokio::process::Command::new(cur.join("sd-cli"));
    c.args(args).current_dir(&app.paths.state).env("LD_LIBRARY_PATH", cur).env_remove("TETHER_HOME").env_remove("TETHER_SYSTEMD");
    c.stdin(std::process::Stdio::null()).stdout(tx.try_clone().map_err(|e| e.to_string())?).stderr(tx);
    unsafe {
        c.pre_exec(|| if libc::setsid() < 0 { Err(std::io::Error::last_os_error()) } else { Ok(()) });
    }
    let mut child = c.spawn().map_err(|e| format!("이미지 엔진을 실행할 수 없습니다: {e}"))?;
    drop(c);
    let pid = child.id().unwrap_or(0) as i32;
    crate::proc::record(&app.store, pid, "media");
    app.set_media_pid(Some(pid));
    let mut rx = tokio::net::unix::pipe::Receiver::from_owned_fd(rx.into()).map_err(|e| e.to_string())?;
    let step = regex::Regex::new(r"\|\s*(\d+)/(\d+)\s*-\s*[\d.]+\s*(?:s/it|it/s)").map_err(|e| e.to_string())?;
    let (mut line, mut buf, mut tail, mut last) = (vec![], vec![0u8; 8192], std::collections::VecDeque::<String>::new(), String::new());
    let deadline = tokio::time::sleep(limit);
    tokio::pin!(deadline);
    let (mut open, mut note) = (true, None::<String>);
    let status = loop {
        tokio::select! {
            r = rx.read(&mut buf), if open => match r {
                Ok(n) if n > 0 => for b in &buf[..n] {
                    if !matches!(b, b'\n' | b'\r') {
                        if line.len() < 4096 { line.push(*b) }
                        continue;
                    }
                    let s = String::from_utf8_lossy(&line).trim().to_string();
                    line.clear();
                    if let Some(m) = step.captures(&s) {
                        let now = format!("{}/{} 단계\n", &m[1], &m[2]);
                        if now != last {
                            emit(&now);
                            last = now;
                        }
                    } else if !s.is_empty() {
                        tail.push_back(s);
                        if tail.len() > 6 { tail.pop_front(); }
                    }
                },
                _ => open = false,
            },
            s = child.wait(), if !open || note.is_some() => break s.map_err(|e| e.to_string())?,
            _ = stop.cancelled(), if note.is_none() => {
                note = Some("사용자가 중단했습니다".into());
                crate::proc::kill_tree(pid, Duration::from_secs(2)).await;
            }
            _ = &mut deadline, if note.is_none() => {
                note = Some(format!("제한 시간 {}초를 넘어 멈췄습니다", limit.as_secs()));
                crate::proc::kill_tree(pid, Duration::from_secs(2)).await;
            }
        }
    };
    app.set_media_pid(None);
    let _ = app.store.remove_process(pid);
    match note {
        Some(n) => Err(n),
        None if status.success() => Ok(()),
        None => Err(format!("이미지 엔진이 실패했습니다 ({status})\n{}", Vec::from(tail).join("\n"))),
    }
}
