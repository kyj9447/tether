//! 서버 상태 화면에 쓰는 측정값. 알 수 없는 값은 null 로 두고 추정한 값은 추정이라고 밝힌다.
use crate::app::App;
use crate::backend::Inst;
use crate::config::{self, text, Backend};
use crate::util::*;
use serde_json::{json, Value};
use std::collections::{HashMap, HashSet};
use std::sync::Mutex;
use std::time::{Duration, Instant};

/// (잰 때, 일한 시간, 전체 시간)
static CPU: Mutex<Option<(Instant, u64, u64)>> = Mutex::new(None);

fn cpu_ticks() -> Option<(u64, u64)> {
    let s = std::fs::read_to_string("/proc/stat").ok()?;
    let v: Vec<u64> = s.lines().next()?.split_whitespace().skip(1).take(8).filter_map(|x| x.parse().ok()).collect();
    let all: u64 = v.iter().sum();
    Some((all - v.get(3)? - v.get(4).unwrap_or(&0), all))
}

/// 지난번에 잰 뒤의 평균. 처음이거나 오래됐으면 짧게 다시 잰다.
async fn cpu() -> Option<f64> {
    let old = *CPU.lock().unwrap_or_else(|e| e.into_inner());
    let (_, b0, a0) = match old.filter(|o| (Duration::from_millis(300)..Duration::from_secs(15)).contains(&o.0.elapsed())) {
        Some(o) => o,
        None => {
            let (b, a) = cpu_ticks()?;
            tokio::time::sleep(Duration::from_millis(300)).await;
            (Instant::now(), b, a)
        }
    };
    let (b, a) = cpu_ticks()?;
    *CPU.lock().unwrap_or_else(|e| e.into_inner()) = Some((Instant::now(), b, a));
    (a > a0).then(|| (b.saturating_sub(b0) as f64 * 1000.0 / (a - a0) as f64).round() / 10.0)
}

/// 컨테이너로 도는 엔진의 프로세스. podman 은 conmon 아래에서 돈다.
fn container_root(name: &str) -> Option<i32> {
    std::fs::read_dir("/proc").ok()?.flatten().find_map(|e| {
        let pid: i32 = e.file_name().to_str()?.parse().ok()?;
        let c = std::fs::read(e.path().join("cmdline")).ok()?;
        let mut a = c.split(|b| *b == 0);
        a.next().is_some_and(|x| x.ends_with(b"conmon")).then_some(())?;
        a.any(|x| x == name.as_bytes()).then_some(pid)
    })
}

/// NVIDIA 드라이버는 fdinfo 에 사용량을 적지 않아 따로 묻는다: (pid, 바이트)
fn nvidia() -> Vec<(i32, u64)> {
    type Cache = Option<(Instant, Vec<(i32, u64)>)>;
    static C: Mutex<Cache> = Mutex::new(None);
    if !std::path::Path::new("/proc/driver/nvidia").exists() {
        return vec![];
    }
    let mut c = C.lock().unwrap_or_else(|e| e.into_inner());
    if let Some((_, v)) = c.as_ref().filter(|(at, _)| at.elapsed() < Duration::from_secs(1)) {
        return v.clone();
    }
    let o = std::process::Command::new("nvidia-smi").args(["--query-compute-apps=pid,used_memory", "--format=csv,noheader,nounits"]).output();
    let text = o.map(|o| String::from_utf8_lossy(&o.stdout).into_owned()).unwrap_or_default();
    let v = compute_apps(&text);
    *c = Some((Instant::now(), v.clone()));
    v
}
fn compute_apps(s: &str) -> Vec<(i32, u64)> {
    s.lines().filter_map(|l| l.split_once(',')).filter_map(|(p, m)| Some((p.trim().parse().ok()?, m.trim().parse::<u64>().ok()? << 20))).collect()
}

/// 프로세스들이 쓰는 메모리: (시스템, GPU). 읽을 수 없으면 None.
/// files 면 GPU 를 쓰지 않을 때 파일 사상(CPU 로 도는 모델)도 센다
fn used(pids: &[i32], files: bool) -> Option<(u64, u64)> {
    let (mut ram, mut file, mut gpu, mut any, mut blocked) = (0, 0, 0, false, false);
    let mut clients = HashSet::new();
    for p in pids {
        let Ok(s) = std::fs::read_to_string(format!("/proc/{p}/status")) else {
            continue;
        };
        let g = |k: &str| s.lines().find_map(|l| l.strip_prefix(k)).and_then(|l| l.split_whitespace().next()?.parse::<u64>().ok()).unwrap_or(0) * 1024;
        ram += g("RssAnon:") + g("RssShmem:");
        file += g("RssFile:");
        any = true;
        let Ok(d) = std::fs::read_dir(format!("/proc/{p}/fdinfo")) else {
            blocked = true;
            continue;
        };
        for f in d.flatten() {
            let Ok(t) = std::fs::read_to_string(f.path()) else {
                continue;
            };
            let v = |k: &str| t.lines().find_map(|l| l.strip_prefix(k)).map(str::trim);
            // 같은 연결을 여러 번 열어도 한 번만 센다
            let Some(id) = v("drm-client-id:") else {
                continue;
            };
            if !clients.insert(format!("{id}{}", v("drm-pdev:").unwrap_or(""))) {
                continue;
            }
            for k in ["drm-memory-vram:", "drm-memory-gtt:"] {
                gpu += v(k).and_then(|x| x.split_whitespace().next()?.parse::<u64>().ok()).unwrap_or(0) * 1024;
            }
        }
    }
    gpu += nvidia().iter().filter(|(p, _)| pids.contains(p)).map(|x| x.1).sum::<u64>();
    (any && !blocked).then_some((ram + if files && gpu == 0 { file } else { 0 }, gpu))
}

/// 모델·KV·그 밖으로 나눈 메모리
fn split(app: &App, b: &Backend, i: &Inst) -> Value {
    let (weights, kv) = config::need(b);
    let r = b.resolved();
    let root = match b.adapter.as_str() {
        "halogen" => container_root(&crate::engine::container(&app.paths, &b.id)),
        _ => i.status().pid,
    };
    let real = root.map(crate::proc::family).and_then(|p| used(&p, b.adapter == "llama_cpp" || text(&r, "device") == "cpu"));
    // NPU 가 쓰는 메모리는 커널이 알려 주지 않는다. GPU 엔진인데 GPU 값이 없으면 잰 값을 믿을 수 없다
    let real = real.filter(|(_, gpu)| b.adapter != "flm" && (*gpu > 0 || text(&r, "device") == "cpu" || b.adapter == "llama_cpp"));
    let (w, k) = (i.sizes().0.or(weights), i.sizes().1.or(kv));
    match real.map(|(a, b)| a + b) {
        Some(total) => {
            let m = w.unwrap_or(0).min(total);
            let c = k.unwrap_or(0).min(total - m);
            json!({"total": total, "model": w.map(|_| m), "kv": k.map(|_| c), "other": total - m - c, "measured": true, "split_measured": i.sizes().0.is_some()})
        }
        None => {
            json!({"total": w.map(|w| w + k.unwrap_or(0)), "model": w, "kv": k, "other": null, "measured": false, "split_measured": false})
        }
    }
}

pub async fn read(app: &std::sync::Arc<App>) -> Value {
    let (cpu, gpus) = tokio::join!(cpu(), crate::sys::gpus());
    let a = app.clone();
    let (items, own, media) = tokio::task::spawn_blocking(move || {
        let c = a.config();
        let active: HashMap<String, usize> = a.active_by_backend();
        let mut items = vec![];
        for id in a.backends.running().into_keys() {
            let (Some(i), Some(b)) = (a.backends.get(&id), c.cfg.backend(&id)) else {
                continue;
            };
            let model = c.cfg.model(&b.model_id).map_or("", |m| &m.name);
            let names: Vec<&str> = c.cfg.catalog.iter().filter(|e| e.backend_id == id).map(|e| e.name.as_str()).collect();
            items.push(json!({"id": id, "name": b.name, "profiles": names, "model": model, "engine": crate::engine::name(&b.adapter), "device": device(b),
                              "state": i.status().state, "active_turns": active.get(&id).copied().unwrap_or(0), "memory": split(&a, b, &i)}));
        }
        items.sort_by(|x, y| x["id"].as_str().cmp(&y["id"].as_str()));
        let own = used(&[std::process::id() as i32], false).map(|u| u.0);
        let media = a.media_pid().map(|p| json!({"memory": used(&crate::proc::family(p), false).map(|u| u.0 + u.1)}));
        (items, own, media)
    })
    .await
    .unwrap_or_default();
    let (total, available) = crate::sys::memory();
    let sum: u64 = items.iter().filter_map(|i| i["memory"]["total"].as_u64()).sum::<u64>()
        + own.unwrap_or(0)
        + media.as_ref().and_then(|m| m["memory"].as_u64()).unwrap_or(0);
    json!({"at": now_ms(), "cpu": cpu, "memory": {"total": total, "available": available, "tether": sum, "daemon": own},
           "gpus": gpus, "npu": crate::sys::npu(), "disk": crate::sys::disk(&app.paths), "instances": items, "media": media})
}

fn device(b: &Backend) -> &'static str {
    match (b.adapter.as_str(), text(&b.resolved(), "device")) {
        ("flm", _) => "npu",
        (_, "cpu") => "cpu",
        ("llama_cpp", "auto" | "") => "auto",
        _ => "gpu",
    }
}
