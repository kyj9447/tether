//! 서버 상태: 메모리, GPU, 지속 실행 방식.
use serde_json::{json, Value};
use std::time::Duration;

pub fn memory() -> (Option<u64>, Option<u64>) {
    let s = std::fs::read_to_string("/proc/meminfo").unwrap_or_default();
    let g = |k: &str| s.lines().find_map(|l| l.strip_prefix(k)).and_then(|r| r.split_whitespace().next()?.parse::<u64>().ok()).map(|k| k * 1024);
    (g("MemTotal:"), g("MemAvailable:"))
}

pub async fn output(cmd: &str, args: &[&str], limit: Duration) -> Option<String> {
    let mut c = tokio::process::Command::new(cmd);
    c.args(args);
    collect(c, limit).await
}
async fn collect(mut c: tokio::process::Command, limit: Duration) -> Option<String> {
    c.stdin(std::process::Stdio::null()).stderr(std::process::Stdio::null()).kill_on_drop(true);
    c.env("GIT_OPTIONAL_LOCKS", "0");
    let o = tokio::time::timeout(limit, c.output()).await.ok()?.ok()?;
    o.status.success().then(|| String::from_utf8_lossy(&o.stdout).into_owned())
}

fn read(p: impl AsRef<std::path::Path>) -> Option<String> {
    std::fs::read_to_string(p).ok().map(|s| s.trim().to_string()).filter(|s| !s.is_empty())
}
fn cpu_name() -> Option<String> {
    let s = read("/proc/cpuinfo")?;
    let pick = |k: &str| s.lines().find(|l| l.starts_with(k)).and_then(|l| l.split_once(':')).map(|x| x.1.trim().to_string());
    pick("model name").or_else(|| pick("Hardware"))
}

/// GPU 마다 {name, integrated, total, used, shared_total, shared_used, percent}.
/// shared 는 내장 GPU 가 시스템 메모리에서 빌려 쓰는 몫(UMA)이다.
pub async fn gpus() -> Vec<Value> {
    let mut v = vec![];
    let q = ["--query-gpu=name,memory.total,memory.used,utilization.gpu", "--format=csv,noheader,nounits"];
    if let Some(s) = output("nvidia-smi", &q, Duration::from_secs(3)).await {
        for l in s.lines() {
            let p: Vec<&str> = l.split(',').map(str::trim).collect();
            if p.len() == 4 {
                let mib = |s: &str| s.parse::<u64>().ok().map(|n| n << 20);
                v.push(json!({"name": p[0], "integrated": false, "total": mib(p[1]), "used": mib(p[2]), "shared_total": null, "shared_used": null, "percent": p[3].parse::<f64>().ok()}));
            }
        }
    }
    for d in amd() {
        let num = |f: &str| read(d.join(f)).and_then(|s| s.parse::<u64>().ok());
        let Some(t) = num("mem_info_vram_total") else {
            continue;
        };
        let shared = num("mem_info_gtt_total");
        // 전용 메모리보다 빌려 쓰는 메모리가 훨씬 크면 내장 GPU 다
        let integrated = t < 16 << 30 && shared.is_some_and(|s| s > t * 2) && cpu_name().is_some_and(|n| n.contains("AMD"));
        let own = cpu_name().and_then(|n| n.split_once(" w/ ").map(|x| format!("AMD {}", x.1))).filter(|_| integrated);
        let name = read(d.join("product_name")).or(own).unwrap_or_else(|| "AMD GPU".into());
        v.push(json!({"name": name, "integrated": integrated, "total": t, "used": num("mem_info_vram_used"), "shared_total": shared, "shared_used": num("mem_info_gtt_used"),
                      "percent": num("gpu_busy_percent")}));
    }
    v
}
/// amdgpu 장치 폴더
fn amd() -> Vec<std::path::PathBuf> {
    let mut v: Vec<_> = std::fs::read_dir("/sys/class/drm")
        .into_iter()
        .flatten()
        .flatten()
        .filter(|e| e.file_name().to_str().is_some_and(|n| n.starts_with("card") && !n.contains('-')))
        .map(|e| e.path().join("device"))
        .filter(|d| d.join("mem_info_vram_total").exists())
        .collect();
    v.sort();
    v
}

/// AMD NPU: {name, percent}. 없으면 null
pub fn npu() -> Value {
    let Some(d) = std::fs::read_dir("/sys/class/accel")
        .into_iter()
        .flatten()
        .flatten()
        .map(|e| e.path().join("device"))
        .find(|d| read(d.join("vendor")).as_deref() == Some("0x1022"))
    else {
        return Value::Null;
    };
    let name = read(d.join("vbnv")).map_or_else(|| "AMD NPU".into(), |n| format!("AMD {n}"));
    json!({"name": name, "percent": amd().iter().find_map(|d| npu_percent(&std::fs::read(d.join("gpu_metrics")).ok()?))})
}
/// gpu_metrics v3.0 의 열별 NPU 사용률 평균
fn npu_percent(b: &[u8]) -> Option<f64> {
    (b.len() >= 62 && b[2] == 3 && b[3] == 0).then_some(())?;
    let v: Vec<u16> = b[46..62].chunks(2).map(|c| u16::from_le_bytes([c[0], c[1]])).collect();
    v.iter().all(|n| *n <= 100).then(|| v.iter().map(|n| *n as f64).sum::<f64>() / v.len() as f64)
}

/// GPU 와 NPU 를 함께 쓰면 컴퓨터가 멈출 수 있는 칩(Strix Halo)인가
pub fn gpu_npu_conflict() -> bool {
    std::fs::read_dir("/sys/class/kfd/kfd/topology/nodes")
        .into_iter()
        .flatten()
        .flatten()
        .any(|e| read(e.path().join("properties")).is_some_and(|s| s.lines().any(|l| l == "gfx_target_version 110501")))
}

/// 외장 GPU 메모리: (전체, 남은 것). 외장 GPU 가 없으면 None
pub async fn vram() -> Option<(u64, u64)> {
    let g = gpus().await;
    let v: Vec<(u64, u64)> = g.iter().filter(|g| g["integrated"] == false).filter_map(|g| Some((g["total"].as_u64()?, g["used"].as_u64()?))).collect();
    (!v.is_empty()).then(|| (v.iter().map(|x| x.0).sum(), v.iter().map(|x| x.0.saturating_sub(x.1)).sum()))
}

/// 새 모델을 올릴 수 있는 메모리. 내장 GPU 는 시스템 메모리를 함께 쓴다.
pub async fn free_for_models() -> u64 {
    // 시험에서 메모리가 모자라거나 풀리는 상황을 만든다
    if let Some(f) = std::env::var_os("TETHER_TEST_FREE").filter(|_| crate::adapters::testing()) {
        return std::fs::read_to_string(f).ok().and_then(|s| s.trim().parse().ok()).unwrap_or(u64::MAX);
    }
    let ram = memory().1.unwrap_or(0).saturating_sub(2 << 30);
    let own: u64 =
        gpus().await.iter().filter(|g| g["integrated"] == false).filter_map(|g| Some(g["total"].as_u64()?.saturating_sub(g["used"].as_u64()?))).sum();
    ram + own
}

pub fn disk(paths: &crate::util::Paths) -> Value {
    use std::os::unix::ffi::OsStrExt;
    let mut p = paths.share();
    while !p.exists() && p.pop() {}
    let Ok(c) = std::ffi::CString::new(p.as_os_str().as_bytes()) else {
        return Value::Null;
    };
    let mut s: libc::statvfs = unsafe { std::mem::zeroed() };
    if unsafe { libc::statvfs(c.as_ptr(), &mut s) } != 0 {
        return Value::Null;
    }
    json!({"path": p, "total": s.f_blocks as u64 * s.f_frsize as u64, "free": s.f_bavail as u64 * s.f_frsize as u64})
}

/// 바뀌지 않는 서버 정보
pub async fn host(paths: &crate::util::Paths) -> Value {
    let os = read("/etc/os-release").and_then(|s| s.lines().find_map(|l| l.strip_prefix("PRETTY_NAME=")).map(|n| n.trim_matches('"').to_string()));
    json!({"hostname": read("/proc/sys/kernel/hostname"), "os": os, "kernel": read("/proc/sys/kernel/osrelease"), "arch": std::env::consts::ARCH,
           "cpu": cpu_name(), "threads": std::thread::available_parallelism().map(|n| n.get()).ok(), "memory": memory().0,
           "gpus": gpus().await, "npu": npu(), "disk": disk(paths)})
}

pub fn persistence() -> (&'static str, Vec<String>) {
    if std::env::var_os("TETHER_SYSTEMD").is_none() {
        return ("background", vec!["백그라운드로 실행 중입니다. 서버를 재부팅하면 다음 접속 때 다시 시작됩니다".into()]);
    }
    let uid = unsafe { libc::getuid() };
    let user = std::fs::read_to_string("/etc/passwd")
        .unwrap_or_default()
        .lines()
        .find_map(|l| {
            let f: Vec<&str> = l.split(':').collect();
            (f.get(2)?.parse::<u32>().ok()? == uid).then(|| f[0].to_string())
        })
        .or_else(|| std::env::var("USER").ok())
        .unwrap_or_default();
    if !user.is_empty() && std::path::Path::new("/var/lib/systemd/linger").join(&user).exists() {
        ("systemd-linger", vec![])
    } else {
        ("systemd", vec!["linger 가 꺼져 있어 모든 로그인이 끝나면 작업이 멈출 수 있습니다. README 의 서버 사전 준비를 확인하세요".into()])
    }
}

/// {branch, dirty} 또는 저장소가 아니면 null
pub async fn git(path: &str) -> Value {
    // 저장소 설정(fsmonitor, filter 등)이 명령을 실행할 수 있다. 그 설정은 에이전트가 바꿀 수 있으므로 아무 데도 쓰지 못하게 하고 부른다
    let a = ["-c", "core.fsmonitor=false", "-C", path, "status", "--porcelain=v2", "--branch"];
    let mut c = tokio::process::Command::new("git");
    c.args(a);
    if crate::sandbox::confine(&mut c, &[], false).is_err() {
        return Value::Null;
    }
    match collect(c, Duration::from_secs(3)).await {
        Some(s) => json!({
            "branch": s.lines().find_map(|l| l.strip_prefix("# branch.head ")).unwrap_or(""),
            "dirty": s.lines().any(|l| !l.starts_with('#')),
        }),
        None => Value::Null,
    }
}
