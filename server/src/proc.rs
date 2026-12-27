//! 프로세스 식별과 종료. PID 는 재사용되므로 항상 시작 시각과 함께 확인한다.
use std::collections::{HashMap, HashSet};
use std::time::Duration;

pub struct Stat {
    pub ppid: i32,
    pub session: i32,
    pub start_time: u64,
    pub state: char,
}

pub fn stat(pid: i32) -> Option<Stat> {
    let s = std::fs::read_to_string(format!("/proc/{pid}/stat")).ok()?;
    let rest = &s[s.rfind(')')? + 2..];
    let f: Vec<&str> = rest.split(' ').collect();
    Some(Stat {
        state: f.first()?.chars().next()?,
        ppid: f.get(1)?.parse().ok()?,
        session: f.get(3)?.parse().ok()?,
        start_time: f.get(19)?.parse().ok()?,
    })
}

pub fn boot_id() -> String {
    std::fs::read_to_string("/proc/sys/kernel/random/boot_id").unwrap_or_default().trim().to_string()
}

/// leader 의 세션에 속하거나 leader 의 자손인 살아 있는 프로세스 (pid, 시작 시각)
fn tree(leader: i32) -> Vec<(i32, u64)> {
    let mut all = HashMap::new();
    if let Ok(rd) = std::fs::read_dir("/proc") {
        for e in rd.flatten() {
            if let Some(pid) = e.file_name().to_str().and_then(|s| s.parse::<i32>().ok()) {
                if let Some(s) = stat(pid) {
                    all.insert(pid, s);
                }
            }
        }
    }
    let mut set: HashSet<i32> = all.iter().filter(|(p, s)| **p == leader || s.session == leader).map(|(p, _)| *p).collect();
    loop {
        let more: Vec<i32> =
            all.iter().filter(|(p, s)| !set.contains(p) && set.contains(&s.ppid)).map(|(p, _)| *p).collect();
        if more.is_empty() {
            break;
        }
        set.extend(more);
    }
    let me = std::process::id() as i32;
    set.into_iter()
        .filter(|p| *p > 1 && *p != me)
        .filter_map(|p| all.get(&p).filter(|s| s.state != 'Z').map(|s| (p, s.start_time)))
        .collect()
}

fn alive(p: &(i32, u64)) -> bool {
    stat(p.0).is_some_and(|s| s.start_time == p.1 && s.state != 'Z')
}

/// 우리가 setsid 로 시작한 leader 와 그 세션·자손을 모두 끝낸다.
/// 호출자는 leader 가 아직 우리 것임을 보장해야 한다 (회수하지 않은 자식이거나 시작 시각 확인).
pub async fn kill_tree(leader: i32, grace: Duration) {
    let mut targets = tree(leader);
    for p in targets.iter().filter(|p| alive(p)) {
        unsafe { libc::kill(p.0, libc::SIGTERM) };
        // 멈춰 있는 프로세스도 종료 신호를 처리하게 한다
        unsafe { libc::kill(p.0, libc::SIGCONT) };
    }
    let end = tokio::time::Instant::now() + grace;
    while tokio::time::Instant::now() < end && targets.iter().any(alive) {
        tokio::time::sleep(Duration::from_millis(30)).await;
    }
    for _ in 0..20 {
        // 종료 중 새로 생긴 자손까지 포함한다
        for t in tree(leader) {
            if !targets.contains(&t) {
                targets.push(t);
            }
        }
        let left: Vec<_> = targets.iter().filter(|p| alive(p)).collect();
        if left.is_empty() {
            return;
        }
        for p in left {
            unsafe { libc::kill(p.0, libc::SIGKILL) };
        }
        tokio::time::sleep(Duration::from_millis(30)).await;
    }
}

/// 비정상 종료한 이전 데몬이 남긴 프로세스를 정리한다. 신원이 다르면 건드리지 않는다.
pub async fn reap_orphans(store: &crate::store::Store) {
    let boot = boot_id();
    for r in store.processes().unwrap_or_default() {
        if r.boot_id == boot && stat(r.pid).is_some_and(|s| s.start_time == r.start_time) {
            crate::util::log(format!("이전 데몬이 남긴 프로세스를 끝냅니다: {} (pid {})", r.label, r.pid));
            kill_tree(r.pid, Duration::from_secs(3)).await;
        }
        let _ = store.remove_process(r.pid);
    }
}

pub fn record(store: &crate::store::Store, pid: i32, label: &str) {
    if let Some(s) = stat(pid) {
        let _ = store.add_process(&crate::store::ProcessRecord {
            pid,
            start_time: s.start_time,
            boot_id: boot_id(),
            label: label.to_string(),
        });
    }
}
