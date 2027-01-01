//! 관리형 엔진 프로세스. 데몬이 직접 시작한 것만 멈춘다.
use crate::config::{fill, int, strings, text, Backend};
use crate::engine;
use crate::secrets::Secrets;
use crate::store::Store;
use crate::util::*;
use serde_json::{json, Map, Value};
use std::collections::{HashMap, HashSet, VecDeque};
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tokio::io::{AsyncBufReadExt, BufReader};
use tokio::sync::watch;
use tokio_util::sync::CancellationToken;

const MAX_LOG: usize = 2000;

#[derive(Clone, Debug)]
pub struct Status {
    pub state: &'static str,
    pub pid: Option<i32>,
    pub error: Option<String>,
    pub since: i64,
}

type Logs = Arc<Mutex<VecDeque<String>>>;

pub struct Inst {
    pub launch: Value,
    pub port: u16,
    settings: Map<String, Value>,
    st: watch::Sender<Status>,
    logs: Logs,
    stop: CancellationToken,
    pub last_used: AtomicI64,
    /// 엔진이 기록에 남긴 (모델, KV) 메모리
    sizes: Mutex<(Option<u64>, Option<u64>)>,
}

/// llama.cpp 의 시작 기록에서 실제 크기를 읽는다
fn read_sizes(logs: &VecDeque<String>) -> (Option<u64>, Option<u64>) {
    let (mut m, mut k, mut mapped, mut gpu) = (None, None, 0, false);
    for l in logs.iter().rev().take_while(|l| !l.starts_with("--- 시작:")) {
        let Some((head, n)) = l.rsplit_once(" = ").filter(|x| x.1.trim_end().ends_with("MiB")) else {
            continue;
        };
        let Some(n) = n.trim().trim_end_matches("MiB").trim().parse::<f64>().ok().map(|n| (n * 1048576.0) as u64) else {
            continue;
        };
        if let Some(h) = head.trim_end().strip_suffix("model buffer size") {
            if h.contains("_Mapped") {
                mapped += n;
            } else {
                *m.get_or_insert(0) += n;
            }
            gpu |= h.split_whitespace().last().is_some_and(|d| !d.starts_with("CPU"));
        } else if head.trim_end().ends_with("KV buffer size") || head.trim_end().ends_with("RS buffer size") {
            *k.get_or_insert(0) += n;
        }
    }
    // 파일 사상은 GPU 로 옮기면 비우지만, CPU 로만 돌면 그대로 쓴다
    if !gpu && mapped > 0 {
        *m.get_or_insert(0) += mapped;
    }
    (m, k)
}

impl Inst {
    pub fn sizes(&self) -> (Option<u64>, Option<u64>) {
        *self.sizes.lock().unwrap_or_else(|e| e.into_inner())
    }
    pub fn status(&self) -> Status {
        self.st.borrow().clone()
    }
    pub fn running(&self) -> bool {
        matches!(self.st.borrow().state, "starting" | "ready" | "stopping")
    }
    fn set(&self, state: &'static str, pid: Option<i32>, error: Option<String>) {
        self.st.send_replace(Status { state, pid, error, since: now_ms() });
    }
    pub fn base_url(&self) -> String {
        match text(&self.settings, "base_url") {
            "" => format!("http://127.0.0.1:{}/v1", self.port),
            u => fill(u, self.port, &self.settings),
        }
    }
    fn health_url(&self) -> String {
        match text(&self.settings, "health_url") {
            "" => format!("http://127.0.0.1:{}/health", self.port),
            u => fill(u, self.port, &self.settings),
        }
    }
    pub async fn wait(&self, f: impl Fn(&str) -> bool) -> Status {
        let mut rx = self.st.subscribe();
        let r = rx.wait_for(|s| f(s.state)).await.map(|s| s.clone());
        r.unwrap_or_else(|_| self.status())
    }
}

pub struct Manager {
    paths: Paths,
    store: Arc<Store>,
    secrets: Arc<Secrets>,
    insts: Mutex<HashMap<String, Arc<Inst>>>,
}

impl Manager {
    pub fn new(paths: Paths, store: Arc<Store>, secrets: Arc<Secrets>) -> Self {
        Self { paths, store, secrets, insts: Mutex::default() }
    }
    pub fn get(&self, id: &str) -> Option<Arc<Inst>> {
        self.insts.lock().unwrap_or_else(|e| e.into_inner()).get(id).cloned()
    }
    /// 실행 중인 백엔드와 시작 당시 설정
    pub fn running(&self) -> HashMap<String, Value> {
        let m = self.insts.lock().unwrap_or_else(|e| e.into_inner());
        m.iter().filter(|(_, i)| i.running()).map(|(k, i)| (k.clone(), i.launch.clone())).collect()
    }
    pub fn ports(&self) -> HashSet<u16> {
        let m = self.insts.lock().unwrap_or_else(|e| e.into_inner());
        m.values().filter(|i| i.running()).map(|i| i.port).collect()
    }
    pub fn logs(&self, id: &str, limit: usize) -> Vec<String> {
        self.get(id)
            .map(|i| {
                let l = i.logs.lock().unwrap_or_else(|e| e.into_inner());
                l.iter().skip(l.len().saturating_sub(limit)).cloned().collect()
            })
            .unwrap_or_default()
    }

    pub fn start(&self, b: &Backend) -> RpcResult<Arc<Inst>> {
        let mut m = self.insts.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(i) = m.get(&b.id).filter(|i| i.running()) {
            return if i.status().state == "stopping" { Err(RpcError::busy("백엔드가 멈추는 중입니다")) } else { Ok(i.clone()) };
        }
        let settings = b.resolved();
        let port = match int(&settings, "port") {
            0 => std::net::TcpListener::bind("127.0.0.1:0")
                .and_then(|l| l.local_addr())
                .map(|a| a.port())
                .map_err(|e| RpcError::internal(format!("빈 포트를 찾을 수 없습니다: {e}")))?,
            p => {
                let p = p as u16;
                std::net::TcpListener::bind(("127.0.0.1", p)).map_err(|_| RpcError::conflict(format!("포트 {p} 를 다른 프로그램이 쓰고 있습니다")))?;
                p
            }
        };
        let (args, env, reap) = if b.adapter == "command" {
            let env = settings["env"].as_object().into_iter().flatten().map(|(k, v)| (k.clone(), fill(v.as_str().unwrap_or(""), port, &settings))).collect();
            (strings(&settings, "argv").iter().map(|a| fill(a, port, &settings)).collect(), env, None)
        } else {
            let (a, e) = engine::launch(&self.paths, b, &settings, port).map_err(RpcError::unavailable)?;
            (a, e, (b.adapter == "halogen").then(|| (self.paths.clone(), engine::container(&self.paths, &b.id))))
        };
        let logs = m.get(&b.id).map(|i| i.logs.clone()).unwrap_or_default();
        let inst = Arc::new(Inst {
            launch: b.launch_key(),
            port,
            settings,
            st: watch::channel(Status { state: "starting", pid: None, error: None, since: now_ms() }).0,
            logs,
            stop: CancellationToken::new(),
            last_used: AtomicI64::new(now_ms()),
            sizes: Mutex::default(),
        });
        m.insert(b.id.clone(), inst.clone());
        tokio::spawn(supervise(b.id.clone(), inst.clone(), Launch { args, env, reap }, self.store.clone(), self.secrets.clone()));
        Ok(inst)
    }

    /// 완전히 끝날 때까지 기다린다. 실행 중이 아니면 아무 일도 하지 않는다.
    pub async fn stop(&self, id: &str) -> &'static str {
        let Some(i) = self.get(id) else {
            return "stopped";
        };
        i.stop.cancel();
        i.wait(|s| matches!(s, "stopped" | "failed")).await.state
    }
    pub async fn stop_all(&self) {
        let ids: Vec<String> = self.running().into_keys().collect();
        futures_util::future::join_all(ids.iter().map(|i| self.stop(i))).await;
    }
    pub fn touch(&self, id: &str) {
        if let Some(i) = self.get(id) {
            i.last_used.store(now_ms(), Ordering::Relaxed);
        }
    }
}

struct Launch {
    args: Vec<String>,
    env: Vec<(String, String)>,
    /// 끝난 뒤 치울 컨테이너. 실행 명령이 죽어도 컨테이너는 남을 수 있다.
    reap: Option<(Paths, String)>,
}

async fn supervise(id: String, inst: Arc<Inst>, how: Launch, store: Arc<Store>, secrets: Arc<Secrets>) {
    let note = |s: String| {
        let mut l = inst.logs.lock().unwrap_or_else(|e| e.into_inner());
        l.push_back(s);
        while l.len() > MAX_LOG {
            l.pop_front();
        }
    };
    let args = &how.args;
    note(format!("--- 시작: {}", args.join(" ")));
    if let Some((p, n)) = &how.reap {
        engine::reap(p, "halogen", n).await;
    }
    let spawn = || -> std::io::Result<(tokio::process::Child, std::io::PipeReader)> {
        let (rx, tx) = std::io::pipe()?;
        let mut c = tokio::process::Command::new(&args[0]);
        c.args(&args[1..])
            .stdin(std::process::Stdio::null())
            .stdout(tx.try_clone()?)
            .stderr(tx)
            .current_dir(match text(&inst.settings, "working_dir") {
                "" => home_dir(),
                w => w.into(),
            })
            .env_remove("TETHER_HOME")
            .env_remove("TETHER_SYSTEMD");
        c.envs(how.env.iter().map(|(k, v)| (k, v)));
        unsafe {
            c.pre_exec(|| if libc::setsid() < 0 { Err(std::io::Error::last_os_error()) } else { Ok(()) });
        }
        Ok((c.spawn()?, rx))
    };
    let (mut child, rx) = match spawn() {
        Ok(x) => x,
        Err(e) => {
            note(format!("--- 시작 실패: {e}"));
            return inst.set("failed", None, Some(format!("실행할 수 없습니다: {e}")));
        }
    };
    let pid = child.id().unwrap_or(0) as i32;
    crate::proc::record(&store, pid, &format!("backend:{id}"));
    inst.set("starting", Some(pid), None);

    let logs = inst.logs.clone();
    let reader = tokio::spawn(async move {
        let Ok(rx) = tokio::net::unix::pipe::Receiver::from_owned_fd(rx.into()) else {
            return;
        };
        let mut r = BufReader::with_capacity(65536, rx);
        let mut line = vec![];
        loop {
            // 줄바꿈 없는 진행 표시가 끝없이 쌓이지 않게 나눠 읽는다
            let (n, eol) = match r.fill_buf().await {
                Ok([]) | Err(_) => break,
                Ok(b) => match b.iter().position(|c| *c == b'\n') {
                    Some(i) => {
                        line.extend_from_slice(&b[..i]);
                        (i + 1, true)
                    }
                    None => {
                        line.extend_from_slice(b);
                        (b.len(), false)
                    }
                },
            };
            r.consume(n);
            if eol || line.len() > 8192 {
                let s = secrets.redact(String::from_utf8_lossy(&line).trim_end());
                line.clear();
                let mut l = logs.lock().unwrap_or_else(|e| e.into_inner());
                l.push_back(clip(&s, 8192).to_string());
                while l.len() > MAX_LOG {
                    l.pop_front();
                }
            }
        }
    });

    let health = inst.health_url();
    let http = reqwest::Client::builder().no_proxy().timeout(Duration::from_secs(3)).build();
    let ready = async {
        let end = tokio::time::Instant::now() + Duration::from_secs(int(&inst.settings, "start_timeout_s").max(1) as u64);
        loop {
            if let Ok(c) = &http {
                if c.get(&health).send().await.is_ok_and(|r| r.status().as_u16() == 200) {
                    return true;
                }
            }
            if tokio::time::Instant::now() > end {
                return false;
            }
            tokio::time::sleep(Duration::from_millis(250)).await;
        }
    };
    tokio::pin!(ready);
    let mut waiting = true;
    let (state, error) = loop {
        tokio::select! {
            r = child.wait() => {
                let how = r.map(|s| s.to_string()).unwrap_or_else(|e| e.to_string());
                break ("failed", Some(format!("엔진이 스스로 종료됐습니다 ({how}). 로그를 확인하세요")));
            }
            _ = inst.stop.cancelled() => {
                inst.set("stopping", Some(pid), None);
                crate::proc::kill_tree(pid, Duration::from_secs(10)).await;
                let _ = child.wait().await;
                break ("stopped", None);
            }
            ok = &mut ready, if waiting => {
                waiting = false;
                if ok {
                    inst.last_used.store(now_ms(), Ordering::Relaxed);
                    if inst.launch["adapter"] == "llama_cpp" {
                        let s = read_sizes(&inst.logs.lock().unwrap_or_else(|e| e.into_inner()));
                        *inst.sizes.lock().unwrap_or_else(|e| e.into_inner()) = s;
                    }
                    inst.set("ready", Some(pid), None);
                } else {
                    crate::proc::kill_tree(pid, Duration::from_secs(10)).await;
                    let _ = child.wait().await;
                    break ("failed", Some("시작 제한 시간 안에 준비되지 않았습니다".into()));
                }
            }
        }
    };
    if let Some((p, n)) = &how.reap {
        engine::reap(p, "halogen", n).await;
    }
    let _ = tokio::time::timeout(Duration::from_millis(500), reader).await;
    let _ = store.remove_process(pid);
    note(format!("--- 종료: {}", error.as_deref().unwrap_or("정지 요청")));
    inst.set(state, None, error);
}

pub fn status_json(id: &str, s: &Status, active: usize) -> Value {
    json!({"id": id, "state": s.state, "pid": s.pid, "error": s.error, "since": s.since, "active_turns": active})
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn model_and_kv_sizes_from_the_log() {
        let read = |l: &[&str]| {
            let (m, k) = read_sizes(&l.iter().map(|s| s.to_string()).collect());
            (m.map(|n| n >> 20), k.map(|n| n >> 20))
        };
        let gpu = [
            "--- 시작: x",
            "load_tensors:  Vulkan0 model buffer size =  2603.00 MiB",
            "load_tensors:  CPU_Mapped model buffer size =  497.00 MiB",
            "llama_kv_cache:    Vulkan0 KV buffer size =  2048.00 MiB",
            "x:    Vulkan0 RS buffer size =    50.00 MiB",
            "x:    Vulkan0 compute buffer size =   122.11 MiB",
        ];
        assert_eq!(read(&gpu), (Some(2603), Some(2098)));
        let cpu = [
            "load_tensors:  CPU model buffer size =  9999.00 MiB",
            "--- 시작: x",
            "load_tensors:   CPU_Mapped model buffer size =   508.00 MiB",
            "load_tensors:   CPU_REPACK model buffer size =   161.00 MiB",
            "llama_kv_cache:        CPU KV buffer size =   768.00 MiB",
        ];
        assert_eq!(read(&cpu), (Some(669), Some(768)));
        assert_eq!(read(&["--- 시작: x"]), (None, None));
    }
}
