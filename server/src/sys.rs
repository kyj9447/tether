//! 서버 상태: 메모리, GPU, 지속 실행 방식.
use serde_json::{json, Value};
use std::time::Duration;

pub fn memory() -> (Option<u64>, Option<u64>) {
    let s = std::fs::read_to_string("/proc/meminfo").unwrap_or_default();
    let g = |k: &str| {
        s.lines().find_map(|l| l.strip_prefix(k)).and_then(|r| r.split_whitespace().next()?.parse::<u64>().ok()).map(|k| k * 1024)
    };
    (g("MemTotal:"), g("MemAvailable:"))
}

pub async fn output(cmd: &str, args: &[&str], limit: Duration) -> Option<String> {
    let mut c = tokio::process::Command::new(cmd);
    c.args(args).stdin(std::process::Stdio::null()).stderr(std::process::Stdio::null()).kill_on_drop(true);
    c.env("GIT_OPTIONAL_LOCKS", "0");
    let o = tokio::time::timeout(limit, c.output()).await.ok()?.ok()?;
    o.status.success().then(|| String::from_utf8_lossy(&o.stdout).into_owned())
}

pub async fn gpus() -> Vec<Value> {
    let mut v = vec![];
    let q = ["--query-gpu=name,memory.total,memory.used", "--format=csv,noheader,nounits"];
    if let Some(s) = output("nvidia-smi", &q, Duration::from_secs(3)).await {
        for l in s.lines() {
            let p: Vec<&str> = l.split(',').map(str::trim).collect();
            if p.len() == 3 {
                let mib = |s: &str| s.parse::<u64>().ok().map(|n| n << 20);
                v.push(json!({"name": p[0], "total": mib(p[1]), "used": mib(p[2])}));
            }
        }
    }
    // amdgpu
    for e in std::fs::read_dir("/sys/class/drm").into_iter().flatten().flatten() {
        let n = e.file_name().to_string_lossy().into_owned();
        if !n.starts_with("card") || n.contains('-') {
            continue;
        }
        let d = e.path().join("device");
        let rd = |f: &str| std::fs::read_to_string(d.join(f)).ok().map(|s| s.trim().to_string());
        if let Some(t) = rd("mem_info_vram_total").and_then(|s| s.parse::<u64>().ok()) {
            let name = rd("product_name").filter(|s| !s.is_empty()).unwrap_or_else(|| format!("AMD GPU ({n})"));
            v.push(json!({"name": name, "total": t, "used": rd("mem_info_vram_used").and_then(|s| s.parse::<u64>().ok())}));
        }
    }
    v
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
        ("systemd", vec!["linger 가 꺼져 있어 모든 로그인이 끝나면 작업이 멈출 수 있습니다. 서버에서 loginctl enable-linger 를 실행하세요".into()])
    }
}

/// {branch, dirty} 또는 저장소가 아니면 null
pub async fn git(path: &str) -> Value {
    // 저장소 설정의 fsmonitor 는 임의 명령을 실행할 수 있어 끈다
    let a = ["-c", "core.fsmonitor=false", "-C", path, "status", "--porcelain=v2", "--branch"];
    match output("git", &a, Duration::from_secs(3)).await {
        Some(s) => json!({
            "branch": s.lines().find_map(|l| l.strip_prefix("# branch.head ")).unwrap_or(""),
            "dirty": s.lines().any(|l| !l.starts_with('#')),
        }),
        None => Value::Null,
    }
}
