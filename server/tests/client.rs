//! 대화형 터미널 클라이언트: 파이프로 넣은 입력과 진짜 터미널(pty)
mod common;
use common::*;
use serde_json::{json, Value};
use std::io::{Read, Write};
use std::os::fd::{FromRawFd, OwnedFd};
use std::process::{Child, Stdio};
use std::sync::{Arc, Mutex};
use std::time::Instant;

struct Term {
    ch: Child,
    w: Option<std::fs::File>,
    out: Arc<Mutex<Vec<u8>>>,
    at: usize,
}
impl Term {
    fn start(h: &Home, args: &[&str], tty: bool) -> Self {
        let mut c = h.cmd(args);
        c.current_dir(h.proj()).env("TERM", "xterm-256color");
        let (r, w): (std::fs::File, std::fs::File);
        if tty {
            let (mut m, mut s) = (0, 0);
            let size = libc::winsize { ws_row: 40, ws_col: 80, ws_xpixel: 0, ws_ypixel: 0 };
            assert_eq!(unsafe { libc::openpty(&mut m, &mut s, std::ptr::null_mut(), std::ptr::null(), &size) }, 0);
            let s = unsafe { OwnedFd::from_raw_fd(s) };
            unsafe { libc::fcntl(m, libc::F_SETFD, libc::FD_CLOEXEC) };
            c.stdin(s.try_clone().unwrap()).stdout(s.try_clone().unwrap()).stderr(s);
            w = unsafe { std::fs::File::from_raw_fd(m) };
            r = w.try_clone().unwrap();
        } else {
            let (mut a, mut b) = ([0; 2], [0; 2]);
            assert_eq!(unsafe { libc::pipe2(a.as_mut_ptr(), libc::O_CLOEXEC) + libc::pipe2(b.as_mut_ptr(), libc::O_CLOEXEC) }, 0);
            let f = |fd| unsafe { std::fs::File::from_raw_fd(fd) };
            c.stdin(f(a[0]));
            let o = f(b[1]);
            c.stderr(o.try_clone().unwrap()).stdout(o);
            w = f(a[1]);
            r = f(b[0]);
        }
        let ch = c.spawn().unwrap();
        drop(c);
        let out = Arc::new(Mutex::new(vec![]));
        let (o, mut r) = (out.clone(), r);
        std::thread::spawn(move || {
            let mut b = [0; 4096];
            while let Ok(n @ 1..) = r.read(&mut b) {
                o.lock().unwrap().extend_from_slice(&b[..n]);
            }
        });
        Self { ch, w: Some(w), out, at: 0 }
    }
    fn send(&mut self, s: &str) {
        self.w.as_mut().unwrap().write_all(s.as_bytes()).unwrap();
    }
    fn all(&self) -> String {
        String::from_utf8_lossy(&self.out.lock().unwrap()).into_owned()
    }
    /// 앞서 본 곳 다음에 나올 때까지 기다리고, 그 사이의 출력을 돌려준다
    fn see(&mut self, what: &str) -> String {
        let t = Instant::now();
        loop {
            {
                let b = self.out.lock().unwrap();
                if let Some(i) = b[self.at..].windows(what.len()).position(|x| x == what.as_bytes()) {
                    let s = String::from_utf8_lossy(&b[self.at..self.at + i]).into_owned();
                    self.at += i + what.len();
                    return s;
                }
            }
            assert!(t.elapsed().as_secs() < 20, "'{what}' 이(가) 나오지 않음:\n{}", self.all());
            std::thread::sleep(std::time::Duration::from_millis(10));
        }
    }
    fn end(mut self) -> (i32, String) {
        let t = Instant::now();
        loop {
            if let Some(s) = self.ch.try_wait().unwrap() {
                std::thread::sleep(std::time::Duration::from_millis(50));
                return (s.code().unwrap_or(-1), self.all());
            }
            assert!(t.elapsed().as_secs() < 20, "끝나지 않음:\n{}", self.all());
            std::thread::sleep(std::time::Duration::from_millis(10));
        }
    }
}
impl Drop for Term {
    fn drop(&mut self) {
        let _ = self.ch.kill();
        let _ = self.ch.wait();
    }
}

fn run(h: &Home, args: &[&str]) -> (i32, String) {
    let o = h.cmd(args).current_dir(h.proj()).stdin(Stdio::null()).output().unwrap();
    (o.status.code().unwrap(), String::from_utf8_lossy(&[o.stdout, o.stderr].concat()).into_owned())
}
fn threads(c: &mut Client) -> Vec<Value> {
    c.ok("thread.list", json!({"project_id": null, "archived": null, "limit": 50, "cursor": null}))["items"].as_array().unwrap().clone()
}
fn proj(h: &Home) -> String {
    std::fs::canonicalize(h.proj()).unwrap().to_str().unwrap().into()
}

#[test]
fn connection_profiles() {
    let h = Home::new();
    let f = h.dir.join("config/connections.json");
    assert_eq!(run(&h, &["connections"]), (0, String::new()));
    assert!(!f.exists(), "보기만 해서는 파일을 만들지 않는다");
    assert_eq!(run(&h, &["connections", "add", "집", "--workspace", ".", "--profile", "mock-chat"]).0, 0);
    use std::os::unix::fs::PermissionsExt;
    assert_eq!(std::fs::metadata(&f).unwrap().permissions().mode() & 0o777, 0o600);
    let (rc, out) = run(&h, &["connections", "add", "집"]);
    assert!(rc == 1 && out.contains("같은 이름"), "{out}");
    assert_eq!(run(&h, &["connections", "add", "-x"]).0, 1);
    let list = |h: &Home| -> Value { serde_json::from_str(&run(h, &["connections", "list", "--json"]).1).unwrap() };
    assert_eq!(list(&h)["connections"][0], json!({"name": "집", "kind": "local", "workspace": proj(&h), "profile": "mock-chat", "thinking": null}));
    // 모르는 항목과 종류는 지우지 않는다
    let mut v: Value = serde_json::from_slice(&std::fs::read(&f).unwrap()).unwrap();
    v["connections"][0]["new_field"] = json!(7);
    v["connections"].as_array_mut().unwrap().push(json!({"name": "먼 곳", "kind": "future", "host": "x"}));
    std::fs::write(&f, v.to_string()).unwrap();
    assert_eq!(run(&h, &["connections", "set", "집", "--name", "일터", "--profile", ""]).0, 0);
    let l = list(&h);
    assert_eq!((&l["connections"][0]["name"], &l["connections"][0]["new_field"], &l["connections"][0]["profile"]), (&json!("일터"), &json!(7), &Value::Null));
    assert_eq!(l["connections"][1]["host"], "x");
    let (rc, out) = run(&h, &["open", "먼 곳"]);
    assert!(rc == 1 && out.contains("열 수 없는 종류"), "{out}");
    assert_eq!(run(&h, &["open", "없음"]).0, 1);
    assert_eq!(run(&h, &["connections", "remove", "먼 곳"]).0, 0);
    assert_eq!(list(&h)["connections"].as_array().unwrap().len(), 1);
    // 망가진 파일은 덮어쓰지 않는다
    std::fs::write(&f, "{").unwrap();
    assert_eq!(run(&h, &["connections", "add", "y"]).0, 1);
    assert_eq!(std::fs::read_to_string(&f).unwrap(), "{");
    assert!(h.pid().is_none(), "연결을 고치는 동안 데몬을 띄우지 않는다");
}

#[test]
fn first_run_to_chat_and_back() {
    let h = Home::new();
    let mut t = Term::start(&h, &["open"], false);
    // 첫 실행: 연결을 만들고, 정한 폴더를 워크스페이스로 추가한 뒤 대화한다
    t.see("연결 추가");
    t.send("\n.\n\n");
    t.send("y\n\n\n"); // 추가, 이름, 승인 방식(기본: 모두 자동)
    t.see("› 세션");
    t.send("\n");
    t.see("새 세션");
    t.send("/home/a 안녕\n");
    t.see("받은 메시지: /home/a 안녕");
    t.see("— 완료");
    t.send("/없는명령\n/quit\n");
    let (rc, out) = t.end();
    assert!(rc == 0 && out.contains("없는 명령입니다") && !out.contains('\u{1b}'), "{out}");
    let mut c = h.client();
    let p = c.ok("project.list", json!({}))["items"][0].clone();
    assert_eq!((&p["path"], &p["approval_policy"]), (&json!(proj(&h)), &json!("full")));
    assert_eq!(threads(&mut c).len(), 1);
    // 보지도 않고 나가면 빈 세션을 남기지 않는다
    let mut t = Term::start(&h, &["open", "이 서버"], false);
    t.see("› 세션");
    t.send("1\n");
    t.see("받은 메시지: /home/a 안녕"); // 이전 기록
    t.send("/new\n/quit\n");
    assert_eq!(t.end().0, 0);
    assert_eq!(threads(&mut c).len(), 1);
}

#[test]
fn queue_steer_stop_and_resume() {
    let h = Home::new();
    let mut c = h.client();
    c.ok("project.create", json!({"name": "p", "path": proj(&h), "create_dir": false}));
    c.mock(json!({"scenario": "long", "long_tokens": 100000, "token_delay_ms": 5}));
    assert_eq!(run(&h, &["connections", "add", "a", "--workspace", ".", "--profile", "없는것"]).0, 0);
    let mut t = Term::start(&h, &["open", "a"], false);
    t.see("› 세션");
    t.send("\n");
    t.see("연결에 정한 프로파일이 없어");
    t.send("첫째\n");
    wait(10, "시작", || threads(&mut c).first().is_some_and(|t| t["state"] == "running"));
    t.send("둘째\n셋째\n넷째\n");
    t.see("[대기 3] 넷째");
    t.send("/drop 1\n/steer 2\n/queue\n");
    t.see("끼워 넣는 중) 넷째");
    // 나가도 작업은 계속되고, 다시 열면 대기열까지 이어진다
    t.send("/back\n");
    t.see("작업은 서버에서 계속됩니다");
    assert_eq!(t.end().0, 0);
    assert_eq!(threads(&mut c)[0]["state"], "running");
    let mut t = Term::start(&h, &["open", "a"], false);
    t.see("[작업 중]");
    t.send("1\n");
    t.see("작업 중인 세션에 이어졌습니다");
    let mid = t.see("[대기 2]");
    assert!(mid.contains("셋째") && !mid.contains("둘째"), "{mid}");
    t.send("/stop\n");
    t.see("— 중단됨");
    assert_eq!(threads(&mut c)[0]["state"], "idle");
}

#[test]
fn approvals() {
    let h = Home::new();
    let mut c = h.client();
    c.ok("project.create", json!({"name": "p", "path": proj(&h), "create_dir": false}));
    c.mock(json!({"scenario": "tool_shell", "shell_command": "echo 실행됨 > f", "token_delay_ms": 0}));
    run(&h, &["connections", "add", "a", "--workspace", "."]);
    let mut t = Term::start(&h, &["open", "a"], false);
    t.see("› 세션");
    t.send("\n가\n");
    t.see("n 거부");
    // 승인을 기다리는 채로 나갔다가 다시 와서 답한다
    t.send("/quit\n");
    t.see("승인을 기다립니다");
    assert_eq!(t.end().0, 0);
    let mut t = Term::start(&h, &["open", "a"], false);
    t.see("[승인 대기]");
    t.send("1\n");
    t.see("승인 필요 ›");
    t.see("n 거부");
    t.send("n\n");
    t.see("[거부됨]");
    t.see("— 완료");
    assert!(!h.proj().join("f").exists());
    t.send("나\n");
    t.see("n 거부");
    t.send("y\n");
    t.see("[허용됨]");
    t.see("— 완료");
    assert!(h.proj().join("f").exists());
}

#[test]
fn daemon_restart_while_chatting() {
    let h = Home::new();
    let mut c = h.client();
    c.ok("project.create", json!({"name": "p", "path": proj(&h), "create_dir": false}));
    run(&h, &["connections", "add", "a", "--workspace", "."]);
    let mut t = Term::start(&h, &["open", "a"], false);
    t.see("› 세션");
    t.send("\n가\n");
    t.see("— 완료");
    h.kill9();
    t.see("다시 잇는 중");
    t.see("다시 연결됨");
    t.send("나\n");
    let s = t.see("받은 메시지: 나");
    assert!(!s.contains("받은 메시지: 가"), "이미 본 것을 다시 보여 줌: {s}");
}

#[test]
fn real_terminal() {
    let h = Home::new();
    let mut c = h.client();
    c.ok("project.create", json!({"name": "p", "path": proj(&h), "create_dir": false}));
    c.mock(json!({"scenario": "long", "long_tokens": 400, "token_delay_ms": 5}));
    run(&h, &["connections", "add", "a", "--workspace", "."]);
    let mut t = Term::start(&h, &[], true); // 인자 없이
    t.see("세션> "); // 연결이 하나면 바로 들어간다
    t.send("b\r");
    t.see("워크스페이스> ");
    t.send("b\r");
    t.see("연결> ");
    t.send("\r");
    t.see("세션> ");
    t.send("\r");
    t.see("› ");
    t.send("한글\u{7f}글\r"); // 지우기 키
    t.see("— 완료");
    // 작업이 도는 중에 입력하던 글이 출력에 섞이지 않는다
    t.send("둘\r");
    wait(10, "시작", || threads(&mut c)[0]["state"] == "running");
    t.send("쓰던 글");
    t.see("— 완료");
    t.send(" 이어서\r");
    wait(10, "셋째 작업", || threads(&mut c)[0]["state"] == "running");
    t.send("\u{3}");
    t.see("한 번 더 누르면");
    t.send("\u{3}");
    t.see("계속됩니다");
    t.see("세션> ");
    t.send("q\r");
    assert_eq!(t.end().0, 0);
    let id = threads(&mut c)[0]["id"].as_str().unwrap().to_string();
    c.subscribe(&id, 0);
    let mut said = vec![];
    while said.len() < 3 {
        let e = c.event();
        if e["type"] == "turn.started" {
            said.push(e["data"]["text"].as_str().unwrap().to_string());
        }
    }
    assert_eq!(said, ["한글", "둘", "쓰던 글 이어서"]);
}

#[test]
fn settings_screens() {
    let h = Home::new();
    let mut c = h.client();
    let mut t = Term::start(&h, &["open"], false);
    t.see("연결 추가");
    t.send("\n\n\n");
    t.see("› 워크스페이스");
    t.send("s\n5\n");
    t.see("메모리 ");
    t.send("3\na 1\n별명둘\n");
    t.see("[저장됨]");
    t.see("별명둘");
    t.send("2\n");
    t.see("프로파일 › 별명둘");
    t.send("4\n4096\n");
    t.see("[저장됨]");
    t.send("4\nx\n");
    t.see("값을 확인하세요");
    t.send("b\n");
    t.see("번호 복사해 추가");
    let d = c.ok("config.get", json!({}))["document"].clone();
    assert_eq!((&d["profiles"][1]["name"], &d["profiles"][1]["max_output_tokens"]), (&json!("별명둘"), &json!(4096)), "{d}");
    t.send("d 2\ny\n");
    t.see("[저장됨]");
    t.send("b\n1\nb\n2\nb\n4\nb\nb\nq\n");
    assert_eq!(t.end().0, 0);
    assert_eq!(c.ok("config.get", json!({}))["document"]["profiles"].as_array().unwrap().len(), 1);
}
