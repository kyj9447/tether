//! 통합 시험 도구: 격리된 TETHER_HOME, bridge 클라이언트, 가짜 HTTP 서버.
#![allow(dead_code)]
use serde_json::{json, Value};
use std::collections::VecDeque;
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{TcpListener, TcpStream};
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::{mpsc, Arc, Mutex};
use std::time::{Duration, Instant};

pub const BIN: &str = env!("CARGO_BIN_EXE_tether");

pub struct Home {
    pub dir: PathBuf,
}

impl Home {
    pub fn new() -> Self {
        let id = uuid();
        let dir = std::env::temp_dir().join(format!("tt-{id}"));
        std::fs::create_dir_all(dir.join("proj")).unwrap();
        Self { dir }
    }
    pub fn cmd(&self, args: &[&str]) -> Command {
        let mut c = Command::new(BIN);
        c.args(args).env("TETHER_HOME", &self.dir).env("HOME", &self.dir).env("TETHER_TEST_ADAPTERS", "1").env("TETHER_TEST_BUSY_MS", "1000");
        if self.dir.join("free").exists() {
            c.env("TETHER_TEST_FREE", self.dir.join("free"));
        }
        c
    }
    pub fn state(&self, f: &str) -> PathBuf {
        self.dir.join("state").join(f)
    }
    pub fn proj(&self) -> PathBuf {
        self.dir.join("proj")
    }
    pub fn pid(&self) -> Option<i32> {
        let s = std::fs::read_to_string(self.state("daemon.lock")).ok()?;
        s.split(' ').next()?.parse().ok()
    }
    pub fn kill9(&self) {
        let p = self.pid().unwrap();
        assert!(Command::new("kill").args(["-9", &p.to_string()]).status().unwrap().success());
        wait(5, "데몬 종료", || !alive(p));
    }
    pub fn client(&self) -> Client {
        let mut c = Client::raw(self);
        c.hello();
        c
    }
}
impl Drop for Home {
    fn drop(&mut self) {
        let _ = self.cmd(&["cli", "--no-start", "shutdown", "--force"]).stdout(Stdio::null()).stderr(Stdio::null()).status();
        if let Some(p) = self.pid() {
            let t = Instant::now();
            while alive(p) && t.elapsed().as_secs() < 5 {
                std::thread::sleep(Duration::from_millis(20));
            }
        }
        if std::thread::panicking() {
            eprintln!("--- daemon.log\n{}", std::fs::read_to_string(self.state("daemon.log")).unwrap_or_default());
        }
        let _ = std::fs::remove_dir_all(&self.dir);
    }
}

pub fn uuid() -> String {
    std::fs::read_to_string("/proc/sys/kernel/random/uuid").unwrap().trim()[..13].to_string()
}

/// 좀비는 죽은 것으로 본다
pub fn alive(pid: i32) -> bool {
    std::fs::read_to_string(format!("/proc/{pid}/stat")).is_ok_and(|s| !s[s.rfind(')').unwrap()..].starts_with(") Z"))
}

pub fn wait(secs: u64, what: &str, mut f: impl FnMut() -> bool) {
    let t = Instant::now();
    while !f() {
        assert!(t.elapsed().as_secs() < secs, "시간 초과: {what}");
        std::thread::sleep(Duration::from_millis(20));
    }
}

pub struct Client {
    pub child: Child,
    stdin: Option<std::process::ChildStdin>,
    rx: mpsc::Receiver<Value>,
    id: i64,
    pub notes: VecDeque<Value>,
}

impl Client {
    pub fn raw(h: &Home) -> Self {
        let mut child = h.cmd(&["bridge"]).stdin(Stdio::piped()).stdout(Stdio::piped()).spawn().unwrap();
        let out = child.stdout.take().unwrap();
        let (tx, rx) = mpsc::channel();
        std::thread::spawn(move || {
            for l in BufReader::new(out).lines() {
                let Ok(l) = l else { return };
                // stdout 에 프로토콜이 아닌 것이 섞이면 여기서 실패한다
                let v = serde_json::from_str(&l).unwrap_or_else(|_| panic!("JSON 이 아닌 출력: {l}"));
                if tx.send(v).is_err() {
                    return;
                }
            }
        });
        Self { stdin: child.stdin.take(), child, rx, id: 0, notes: VecDeque::new() }
    }
    pub fn hello(&mut self) -> Value {
        self.ok("system.hello", json!({"client": "test", "client_version": "0", "protocol": 1}))
    }
    pub fn send_raw(&mut self, s: &str) {
        self.stdin.as_mut().unwrap().write_all(s.as_bytes()).unwrap();
    }
    pub fn recv(&mut self, secs: u64) -> Option<Value> {
        self.rx.recv_timeout(Duration::from_secs(secs)).ok()
    }
    pub fn call(&mut self, m: &str, p: Value) -> Result<Value, Value> {
        self.id += 1;
        let l = json!({"jsonrpc": "2.0", "id": self.id, "method": m, "params": p}).to_string();
        self.send_raw(&format!("{l}\n"));
        loop {
            let v = self.recv(60).unwrap_or_else(|| panic!("응답 없음: {m}"));
            if v["id"] == self.id {
                return if v["error"].is_null() { Ok(v["result"].clone()) } else { Err(v["error"].clone()) };
            }
            assert!(v["method"].is_string(), "예상 밖의 응답: {v}");
            self.notes.push_back(v);
        }
    }
    pub fn ok(&mut self, m: &str, p: Value) -> Value {
        self.call(m, p).unwrap_or_else(|e| panic!("{m} 실패: {e}"))
    }
    pub fn err(&mut self, m: &str, p: Value) -> String {
        match self.call(m, p) {
            Ok(v) => panic!("{m} 가 성공함: {v}"),
            Err(e) => e["data"]["kind"].as_str().unwrap().to_string(),
        }
    }
    pub fn event(&mut self) -> Value {
        loop {
            let v = match self.notes.pop_front() {
                Some(v) => v,
                None => self.recv(60).expect("이벤트 없음"),
            };
            if v["method"] == "event" {
                return v["params"].clone();
            }
        }
    }
    pub fn until(&mut self, kind: &str) -> Vec<Value> {
        let mut v = vec![];
        loop {
            let e = self.event();
            let k = e["type"] == kind;
            v.push(e);
            if k {
                return v;
            }
        }
    }
    pub fn setup(&mut self, h: &Home) -> (String, String) {
        let p = self.ok("project.create", json!({"name": "시험", "path": h.proj(), "create_dir": false}));
        let pid = p["id"].as_str().unwrap().to_string();
        let t = self.ok("thread.create", json!({"project_id": pid, "title": null}));
        (pid, t["id"].as_str().unwrap().to_string())
    }
    pub fn apply(&mut self, doc: Value) -> Value {
        let r = self.ok("config.get", json!({}))["revision"].clone();
        self.ok("config.apply", json!({"base_revision": r, "document": doc, "restart": "next_start"}))
    }
    /// 가짜 모델 설정을 바꾼다
    pub fn mock(&mut self, set: Value) {
        let mut d = self.ok("config.get", json!({}))["document"].clone();
        for (k, v) in set.as_object().unwrap() {
            d["models"][0]["settings"][k] = v.clone();
        }
        self.apply(d);
    }
    pub fn turn(&mut self, t: &str, client: &str, text: &str) -> Value {
        self.ok("turn.start", json!({"thread_id": t, "client_id": client, "text": text, "profile_id": "mock-chat", "thinking": "low"}))["turn_id"].clone()
    }
    pub fn subscribe(&mut self, t: &str, after: i64) {
        self.ok("events.subscribe", json!({"thread_id": t, "after_seq": after}));
    }
    /// 연결을 거칠게 끊는다
    pub fn cut(mut self) {
        let _ = self.child.kill();
        let _ = self.child.wait();
    }
}
impl Drop for Client {
    fn drop(&mut self) {
        self.stdin = None;
        let _ = self.child.kill();
        let _ = self.child.wait();
    }
}

/// seq 가 1부터 빈틈·중복 없이 이어지는지
pub fn assert_gapless(ev: &[Value], first: i64) {
    for (i, e) in ev.iter().enumerate() {
        assert_eq!(e["seq"].as_i64().unwrap(), first + i as i64, "seq 불연속: {e}");
    }
}
pub fn text_of(ev: &[Value], kind: &str) -> String {
    ev.iter().filter(|e| e["type"] == kind).filter_map(|e| e["data"]["text"].as_str()).collect()
}
pub fn find<'a>(ev: &'a [Value], kind: &str) -> &'a Value {
    ev.iter().find(|e| e["type"] == kind).unwrap_or_else(|| panic!("{kind} 없음"))
}

// ---------------------------------------------------------------- 가짜 HTTP 서버

pub struct Req {
    pub path: String,
    pub auth: Option<String>,
    pub body: Value,
}
type Handler = dyn Fn(usize, &Req, &mut TcpStream) + Send + Sync;

pub struct Fake {
    pub port: u16,
    pub reqs: Arc<Mutex<Vec<Req>>>,
}

impl Fake {
    /// f(POST 순번, 요청, 소켓). 응답 머리말부터 직접 쓴다.
    pub fn start(f: impl Fn(usize, &Req, &mut TcpStream) + Send + Sync + 'static) -> Self {
        let l = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = l.local_addr().unwrap().port();
        let reqs: Arc<Mutex<Vec<Req>>> = Arc::default();
        let f: Arc<Handler> = Arc::new(f);
        let r2 = reqs.clone();
        std::thread::spawn(move || {
            for s in l.incoming() {
                let (Ok(s), f, reqs) = (s, f.clone(), r2.clone()) else {
                    return;
                };
                std::thread::spawn(move || serve(s, f, reqs));
            }
        });
        Self { port, reqs }
    }
}

fn serve(mut s: TcpStream, f: Arc<Handler>, reqs: Arc<Mutex<Vec<Req>>>) {
    let mut r = BufReader::new(s.try_clone().unwrap());
    let mut l = String::new();
    if r.read_line(&mut l).unwrap_or(0) == 0 {
        return;
    }
    let get = l.starts_with("GET");
    let path = l.split(' ').nth(1).unwrap_or("").to_string();
    let (mut n, mut auth) = (0, None);
    loop {
        l.clear();
        r.read_line(&mut l).unwrap();
        let t = l.trim();
        if t.is_empty() {
            break;
        }
        let (k, v) = t.split_once(':').unwrap();
        match k.to_lowercase().as_str() {
            "content-length" => n = v.trim().parse().unwrap(),
            "authorization" => auth = Some(v.trim().to_string()),
            _ => {}
        }
    }
    let mut b = vec![0; n];
    r.read_exact(&mut b).unwrap();
    if get {
        // 주소에 /get401, /get403 이 있으면 모델 목록 조회를 그 상태로 거절한다
        let code = path.split("/get").nth(1).and_then(|x| x.get(..3)).unwrap_or("404");
        let _ = s.write_all(format!("HTTP/1.1 {code} X\r\ncontent-length: 0\r\nconnection: close\r\n\r\n").as_bytes());
        return;
    }
    let q = Req { path, auth, body: serde_json::from_slice(&b).unwrap() };
    let i = reqs.lock().unwrap().len();
    f(i, &q, &mut s);
    reqs.lock().unwrap().push(q);
    let _ = s.shutdown(std::net::Shutdown::Write);
}

pub fn sse_head(s: &mut TcpStream) {
    s.write_all(b"HTTP/1.1 200 OK\r\ncontent-type: text/event-stream\r\nconnection: close\r\n\r\n").unwrap();
}
/// Responses 형식 프레임
pub fn frame(s: &mut TcpStream, v: Value) {
    let _ = s.write_all(format!("event: {}\ndata: {v}\n\n", v["type"].as_str().unwrap()).as_bytes());
    let _ = s.flush();
}
pub fn data(s: &mut TcpStream, v: &str) {
    let _ = s.write_all(format!("data: {v}\n\n").as_bytes());
    let _ = s.flush();
}

pub fn openai_doc(port: u16, api: &str, secret: Option<&str>) -> Value {
    json!({"schema": 2, "default_profile_id": "mock-chat",
        "models": [{"id": "gw", "name": "gw", "engine": "openai", "model": "test-model", "thinking": [{"id": "low"}],
            "settings": {"base_url": format!("http://127.0.0.1:{port}/v1"), "api": api, "auth_secret": secret, "idle_timeout_ms": 3000}}],
        "profiles": [{"id": "mock-chat", "name": "m", "model_id": "gw", "settings": {}, "thinking": ["low"], "default_thinking": "low", "max_output_tokens": 4096, "compact_at": 24576}]})
}

pub fn exists(p: &Path) -> bool {
    p.symlink_metadata().is_ok()
}

/// responses 형식의 완료 프레임
pub fn completed(output: Value) -> Value {
    json!({"type": "response.completed", "response": {"output": output, "usage": {"input_tokens": 11, "output_tokens": 7}}})
}
pub fn fcall(id: &str, name: &str, args: &str) -> Value {
    json!({"type": "function_call", "id": format!("fc_{id}"), "call_id": id, "name": name, "arguments": args})
}
