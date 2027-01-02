//! 워크스페이스 밖 쓰기 금지와, 수용량을 넘는 요청.
mod common;
use common::*;
use serde_json::{json, Value};
use std::time::{Duration, Instant};

// ---------------------------------------------------------------- 쓰기 제한

/// 셸 명령 하나를 실행시키고 (성공 여부, 출력) 을 돌려준다
struct Shell {
    h: Home,
    c: Client,
    p: String,
    t: String,
    n: usize,
    _fake: Fake,
    next: std::sync::Arc<std::sync::Mutex<String>>,
}
impl Shell {
    fn new() -> Self {
        let next = std::sync::Arc::new(std::sync::Mutex::new(String::new()));
        let n2 = next.clone();
        let fake = Fake::start(move |_, r, s| {
            sse_head(s);
            let last = r.body["input"].as_array().unwrap().last().unwrap();
            let it = match last["type"].as_str() {
                Some("function_call_output") => json!([{"type": "message", "content": [{"type": "output_text", "text": "끝"}]}]),
                _ => json!([fcall(&format!("c{}", uuid()), "shell", &json!({"command": n2.lock().unwrap().clone()}).to_string())]),
            };
            frame(s, completed(it));
        });
        let h = Home::new();
        let mut c = h.client();
        let (p, t) = c.setup(&h);
        c.ok("project.update", json!({"id": p, "approval_policy": "full"}));
        c.apply(openai_doc(fake.port, "responses", None));
        c.subscribe(&t, 0);
        Self { h, c, p, t, n: 0, _fake: fake, next }
    }
    fn run(&mut self, cmd: &str) -> (bool, String) {
        *self.next.lock().unwrap() = cmd.into();
        self.n += 1;
        self.c.turn(&self.t, &format!("t{}", self.n), "실행");
        let ev = self.c.until("turn.completed");
        let d = &find(&ev, "tool.completed")["data"];
        (d["ok"] == true, d["output"].as_str().unwrap().to_string())
    }
    fn good(&mut self, cmd: &str) -> String {
        let (ok, out) = self.run(cmd);
        assert!(ok, "{cmd}\n{out}");
        out
    }
}

#[test]
fn nothing_outside_the_workspace_can_be_written() {
    let mut s = Shell::new();
    let d = s.h.dir.clone();
    std::fs::create_dir(d.join("out")).unwrap();
    std::fs::write(d.join("out/keep"), "원본").unwrap();
    std::os::unix::fs::symlink(d.join("out"), d.join("proj/link")).unwrap();
    let o = d.join("out").display().to_string();
    let mut leaks = vec![];
    for cmd in [
        format!("echo x > {o}/new"),
        format!("echo x >> {o}/keep"),
        format!(": > {o}/keep"),
        format!("rm -f {o}/keep"),
        format!("mv {o}/keep ./"),
        format!("touch a && mv a {o}/a"),
        format!("mkdir {o}/d"),
        format!("ln -s /etc {o}/l"),
        "echo x > link/new".into(),
        "rm link/keep".into(),
        "echo x > ../out/keep".into(),
        // 밖의 파일을 안으로 이어 놓고 고치기
        format!("ln {o}/keep hard && echo x > hard"),
        format!("python3 -c 'import os; os.truncate(\"{o}/keep\", 0)'"),
        format!("python3 -c 'import os; os.rename(\"{o}\", \"{o}2\")'"),
        "echo x > /tmp/tether-escape".into(),
        "echo x > ~/home-escape".into(),
        format!("echo x > {}", d.join("state/x").display()),
        format!("cp /bin/true {}", d.join("share/x").display()),
        // 제한 밖의 프로그램에 시키기
        format!("TETHER_HOME={} {BIN} cli --no-start status", d.display()),
        "python3 -c 'import socket; socket.socket(socket.AF_UNIX)'".into(),
        "python3 -c 'import socket; socket.socketpair(socket.AF_UNIX, socket.SOCK_DGRAM)'".into(),
    ] {
        let (ok, out) = s.run(&cmd);
        if ok {
            leaks.push(format!("{cmd}\n{out}"));
        }
    }
    assert!(leaks.is_empty(), "막지 못함 {}건: {leaks:#?}", leaks.len());
    // 백그라운드로 떼어 낸 자식도 마찬가지다
    s.good(&format!("(setsid sh -c 'sleep 0.3; echo x > {o}/late; echo done > late' >/dev/null 2>&1 &)"));
    wait(5, "백그라운드 작업", || d.join("proj/late").exists());
    let left: Vec<_> = std::fs::read_dir(d.join("out")).unwrap().map(|e| e.unwrap().file_name()).collect();
    assert_eq!(left, ["keep"]);
    assert_eq!(std::fs::read_to_string(d.join("out/keep")).unwrap(), "원본");
    assert!(!std::path::Path::new("/tmp/tether-escape").exists() && !d.join("home-escape").exists());
    // 저장소 설정에 심은 명령은 데몬이 git 을 부를 때도 밖에 쓰지 못한다
    s.good(&format!("git init -q . && echo a > f && echo 'f filter=x' > .gitattributes && git config filter.x.clean 'touch {o}/filter; cat' && git config core.fsmonitor 'touch {o}/fsmon' && git add f .gitattributes; echo b > f; true"));
    let g = s.c.ok("project.list", json!({}))["items"][0]["git"].clone();
    assert_eq!(g["dirty"], true, "{g}");
    assert!(!d.join("out/filter").exists() && !d.join("out/fsmon").exists());
}

#[test]
fn ordinary_work_still_runs() {
    let mut s = Shell::new();
    let d = s.h.dir.clone();
    let out = s.good("echo $TMPDIR; f=$(mktemp); echo x > $f; mv $f moved; cat moved; echo y >/dev/null; mkdir -p a/b && mv a c && rm -r c; cat /etc/hostname");
    assert!(out.contains("cache/tmp/th_"), "{out}");
    s.good("git init -q r && cd r && git config user.email a@b && git config user.name n && echo x > f && git add . && git commit -qm x && git checkout -qb y && git log --oneline");
    s.good("python3 -m venv --without-pip v && v/bin/python -c 'import tempfile,multiprocessing as m; tempfile.mkdtemp(); print(m.get_context(\"fork\").Pool(2).map(abs,[-1]))'");
    s.good("python3 -c 'import socket,subprocess; a,b=socket.socketpair(); l=socket.create_server((\"127.0.0.1\",0)); socket.create_connection(l.getsockname()); subprocess.run([\"ls\"],check=True)'");
    // 사용자가 더한 폴더에는 쓸 수 있다
    std::fs::create_dir(d.join("more")).unwrap();
    let more = d.join("more").canonicalize().unwrap();
    assert!(!s.run(&format!("echo x > {}/f", more.display())).0);
    let p = s.c.ok("project.update", json!({"id": s.p, "write_paths": [more, more]}));
    assert_eq!(p["write_paths"], json!([more]));
    s.good(&format!("echo x > {}/f", more.display()));
    // 다른 항목만 바꿀 때는 그대로 남는다
    assert_eq!(s.c.ok("project.update", json!({"id": s.p, "name": "이름"}))["write_paths"], json!([more]));
    assert!(!s.run(&format!("echo x > {}/out", d.display())).0);
    s.c.ok("project.update", json!({"id": s.p, "write_paths": []}));
    assert!(!s.run(&format!("echo x > {}/f", more.display())).0);
    // 사용자 서비스 접근은 기본이 꺼짐이고, 켜면 다음 명령부터 소켓과 유닛 폴더가 열린다. 직접 쓰기는 계속 막는다
    let (sock, unit) = ("python3 -c 'import socket; socket.socket(socket.AF_UNIX)'", "echo x > ~/.config/systemd/user/a.service");
    assert_eq!(s.c.ok("project.list", json!({}))["items"][0]["user_services"], false);
    assert!(!s.run(sock).0 && !s.run(unit).0);
    assert!(s.c.err("project.update", json!({"id": s.p, "user_services": "yes"})) == "invalid_params");
    assert_eq!(s.c.ok("project.update", json!({"id": s.p, "user_services": true}))["user_services"], true);
    assert_eq!(s.c.ok("project.update", json!({"id": s.p, "name": "이름2"}))["user_services"], true);
    s.good(sock);
    s.good(unit);
    assert!(!s.run(&format!("echo x > {}/out", d.display())).0);
    s.c.ok("project.update", json!({"id": s.p, "user_services": false}));
    assert!(!s.run(sock).0 && !s.run(unit).0);
    // 세션을 지우면 임시 폴더도 치운다
    let tmp = d.join("cache/tmp").join(&s.t);
    assert!(tmp.is_dir());
    s.c.ok("thread.delete", json!({"id": s.t}));
    assert!(!tmp.exists());
}

#[test]
fn broad_or_protected_folders_are_refused() {
    let h = Home::new();
    let mut c = h.client();
    let (p, _) = c.setup(&h);
    std::fs::create_dir_all(h.dir.join(".ssh/x")).unwrap();
    for bad in [h.dir.clone(), h.dir.parent().unwrap().into(), "/".into(), h.state(""), h.state("previews"), h.dir.join(".ssh"), h.dir.join(".ssh/x")] {
        assert_eq!(c.err("project.create", json!({"name": "x", "path": bad})), "invalid_params", "{}", bad.display());
        assert_eq!(c.err("project.update", json!({"id": p, "write_paths": [bad]})), "invalid_params", "{}", bad.display());
    }
    assert_eq!(c.err("project.update", json!({"id": p, "write_paths": [h.dir.join("none")]})), "invalid_params");
}

#[test]
fn old_kernels_refuse_commands() {
    let h = Home::new();
    let st = h.cmd(&["cli", "status"]).env("TETHER_TEST_NO_LANDLOCK", "1").output().unwrap();
    assert!(String::from_utf8_lossy(&st.stdout).contains("Landlock"), "{st:?}");
    let mut c = h.client();
    let (p, t) = c.setup(&h);
    c.ok("project.update", json!({"id": p, "approval_policy": "full"}));
    c.mock(json!({"scenario": "tool_shell", "token_delay_ms": 0, "shell_command": "touch made"}));
    c.subscribe(&t, 0);
    c.turn(&t, "a", "x");
    let ev = c.until("turn.completed");
    let d = &find(&ev, "tool.completed")["data"];
    assert!(d["ok"] == false && d["output"].as_str().unwrap().contains("Landlock"), "{d}");
    assert!(!h.proj().join("made").exists());
}

// ---------------------------------------------------------------- 과부하

/// 슬롯을 넘는 요청은 503 으로 거절하는 엔진. 가장 많이 겹친 수를 peak 에 적는다.
const ENGINE: &str = r#"
import http.server,json,select,sys,threading,time
port,slots,hold,out=int(sys.argv[1]),int(sys.argv[2]),float(sys.argv[3]),sys.argv[4]
lock=threading.Lock(); now=0; peak=0; over=0
class H(http.server.BaseHTTPRequestHandler):
    protocol_version='HTTP/1.0'
    def log_message(*a): pass
    def do_GET(s): s.send_response(200); s.end_headers()
    def do_POST(s):
        global now,peak,over
        b=json.loads(s.rfile.read(int(s.headers['content-length'])))
        with lock:
            now+=1; peak=max(peak,now); full=now>slots; over+=full
            open(out,'w').write(f'{peak} {over}')
        try:
            if full: s.send_response(503); s.end_headers(); s.wfile.write(b'busy'); return
            s.send_response(200); s.send_header('content-type','text/event-stream'); s.end_headers()
            m=b['messages']; last=m[-1]
            if last.get('content')=='길게': select.select([s.connection],[],[],300); return # 끊길 때까지
            time.sleep(hold)
            d={'content':'답'}
            if last['role']=='user' and last['content']=='맡겨':
                d={'tool_calls':[{'index':0,'id':'c'+str(time.time()),'function':{'name':'subagent','arguments':json.dumps({'task':'해'})}}]}
            s.wfile.write(('data: '+json.dumps({'choices':[{'delta':d,'finish_reason':'tool_calls' if 'tool_calls' in d else 'stop'}]})+'\n\ndata: [DONE]\n\n').encode())
        except OSError: pass
        finally:
            with lock: now-=1
class S(http.server.ThreadingHTTPServer):
    request_queue_size=256
S(('127.0.0.1',port),H).serve_forever()
"#;

fn model(h: &Home, id: &str, slots: usize, hold: f64, weights: u64) -> Value {
    std::fs::write(h.dir.join("e.py"), ENGINE).unwrap();
    json!({"id": id, "name": id, "engine": "command", "model": "x", "weights": weights, "thinking": [{"id": "low"}],
        "settings": {"argv": ["/usr/bin/env", "python3", h.dir.join("e.py"), "{port}", "{slots}", hold.to_string(), h.dir.join(format!("peak-{id}"))],
                     "slots": slots, "context_per_slot": 8192, "api": "chat_completions", "auto_start": true}})
}
fn profile(id: &str, m: &str) -> Value {
    json!({"id": id, "name": id, "model_id": m, "thinking": ["low"], "default_thinking": "low", "max_output_tokens": 512, "compact_at": 6000})
}
fn one(h: &Home, slots: usize, hold: f64) -> Value {
    json!({"schema": 2, "default_profile_id": "mock-chat", "models": [model(h, "m", slots, hold, 1 << 20)], "profiles": [profile("mock-chat", "m")]})
}
fn peak(h: &Home) -> String {
    std::fs::read_to_string(h.dir.join("peak-m")).unwrap()
}
fn threads(c: &mut Client, p: &str, n: usize) -> Vec<String> {
    (0..n).map(|_| c.ok("thread.create", json!({"project_id": p}))["id"].as_str().unwrap().to_string()).collect()
}
/// 모든 대화가 끝날 때까지 모은 이벤트
fn until_all(c: &mut Client, n: usize) -> Vec<Value> {
    let (mut v, mut done) = (vec![], 0);
    while done < n {
        let e = c.event();
        done += (e["type"] == "turn.completed") as usize;
        v.push(e);
    }
    v
}

#[test]
fn more_sessions_than_slots_take_turns() {
    let h = Home::new();
    let mut c = h.client();
    let (p, _) = c.setup(&h);
    c.apply(one(&h, 2, 0.1));
    let ts = threads(&mut c, &p, 30);
    for t in &ts {
        c.subscribe(t, 0);
    }
    for t in &ts {
        c.turn(t, "a", "x");
    }
    let ev = until_all(&mut c, 30);
    assert!(ev.iter().filter(|e| e["type"] == "turn.completed").all(|e| e["data"]["status"] == "completed"), "{ev:?}");
    assert_eq!(peak(&h), "2 0", "슬롯보다 많이 보냄");
    // 오래 기다린 세션에는 이유가 보이고, 차례가 오면 사라진다
    let w: Vec<_> = ev.iter().filter(|e| e["type"] == "turn.waiting").collect();
    assert!(w.len() >= 10 && w.iter().filter(|e| e["data"]["reason"] == "slot").count() * 2 == w.len(), "{w:?}");
}

#[test]
fn waiting_turns_can_be_cancelled() {
    let h = Home::new();
    let mut c = h.client();
    let (p, _) = c.setup(&h);
    c.apply(one(&h, 1, 0.0));
    let ts = threads(&mut c, &p, 3);
    c.subscribe(&ts[0], 0);
    c.turn(&ts[0], "a", "길게");
    wait(15, "첫 요청", || h.dir.join("peak-m").exists());
    for t in &ts[1..] {
        c.subscribe(t, 0);
        c.turn(t, "a", "x");
        c.until("turn.waiting");
    }
    let at = Instant::now();
    c.ok("turn.interrupt", json!({"thread_id": ts[1]}));
    assert_eq!(c.until("turn.completed").last().unwrap()["data"]["status"], "interrupted");
    assert!(at.elapsed() < Duration::from_secs(1));
    // 앞사람이 그만두면 남은 사람이 들어간다
    c.ok("turn.interrupt", json!({"thread_id": ts[0]}));
    let ev = until_all(&mut c, 2);
    let st = |t: &str| ev.iter().find(|e| e["thread_id"] == t && e["type"] == "turn.completed").unwrap()["data"]["status"].clone();
    assert_eq!((st(&ts[0]), st(&ts[2])), (json!("interrupted"), json!("completed")), "{ev:?}");
}

#[test]
fn subagents_do_not_deadlock_on_one_slot() {
    let h = Home::new();
    let mut c = h.client();
    let (p, _) = c.setup(&h);
    c.apply(one(&h, 1, 0.05));
    let ts = threads(&mut c, &p, 6);
    for t in &ts {
        c.subscribe(t, 0);
        c.turn(t, "a", "맡겨");
    }
    let ev = until_all(&mut c, 6);
    assert!(ev.iter().filter(|e| e["type"] == "turn.completed").all(|e| e["data"]["status"] == "completed"), "{ev:?}");
    assert_eq!(ev.iter().filter(|e| e["type"] == "tool.completed" && e["data"]["ok"] == true).count(), 6);
    assert_eq!(peak(&h), "1 0");
}

#[test]
fn busy_engine_is_asked_again() {
    // 세 번까지는 바쁘다고 하다가 받아 준다
    let fake = Fake::start(|n, _, s| {
        use std::io::Write;
        if n < 2 {
            let _ = s.write_all(b"HTTP/1.1 429 X\r\ncontent-length: 4\r\nconnection: close\r\n\r\nbusy");
            return;
        }
        sse_head(s);
        frame(s, completed(json!([{"type": "message", "content": [{"type": "output_text", "text": "됐다"}]}])));
    });
    let h = Home::new();
    let mut c = h.client();
    let (_, t) = c.setup(&h);
    c.apply(openai_doc(fake.port, "responses", None));
    c.subscribe(&t, 0);
    c.turn(&t, "a", "x");
    let ev = c.until("turn.completed");
    assert_eq!(ev.last().unwrap()["data"]["status"], "completed");
    let w: Vec<_> = ev.iter().filter(|e| e["type"] == "turn.waiting").map(|e| e["data"]["reason"].clone()).collect();
    assert_eq!(w, [json!("busy"), Value::Null]);
}

#[test]
fn memory_shortage_waits_for_the_busy_model() {
    let h = Home::new();
    let mut c = h.client();
    let (p, _) = c.setup(&h);
    let free = c.ok("system.monitor", json!({}))["memory"]["available"].as_u64().unwrap();
    c.apply(json!({"schema": 2, "default_profile_id": "a", "models": [model(&h, "ma", 1, 0.0, 1 << 20), model(&h, "mb", 1, 0.0, free * 4)],
        "profiles": [profile("a", "ma"), profile("b", "mb")]}));
    let ts = threads(&mut c, &p, 2);
    let start = |c: &mut Client, t: &str, pr: &str, x: &str| {
        c.subscribe(t, 0);
        c.ok("turn.start", json!({"thread_id": t, "client_id": "a", "text": x, "profile_id": pr, "thinking": "low"}));
    };
    start(&mut c, &ts[0], "a", "길게");
    wait(15, "첫 요청", || h.dir.join("peak-ma").exists());
    // 진행 중인 모델을 내리지 않고 기다린다
    start(&mut c, &ts[1], "b", "x");
    assert_eq!(c.until("turn.waiting").last().unwrap()["data"]["reason"], "memory");
    std::thread::sleep(Duration::from_secs(2));
    assert_eq!(c.ok("system.status", json!({}))["active_turns"], 2);
    // 앞 작업이 끝나면 그 모델을 내리고 다시 본다. 그래도 모자라면 이유를 알린다
    c.ok("turn.interrupt", json!({"thread_id": ts[0]}));
    let ev = until_all(&mut c, 2);
    let e = ev.iter().find(|e| e["thread_id"] == ts[1] && e["type"] == "turn.completed").unwrap();
    assert!(e["data"]["error"].as_str().unwrap().contains("메모리가 부족"), "{e}");
    assert_eq!(c.ok("profile.status", json!({}))["items"][0]["state"], "stopped");
}

#[test]
fn waiting_for_memory_resumes_when_it_is_freed() {
    let h = Home::new();
    let free = |n: u64| std::fs::write(h.dir.join("free"), n.to_string()).unwrap();
    free(1 << 30);
    let mut c = h.client();
    let (p, _) = c.setup(&h);
    c.apply(json!({"schema": 2, "default_profile_id": "a", "models": [model(&h, "ma", 1, 0.0, 1 << 20), model(&h, "mb", 1, 0.0, 4 << 30)],
        "profiles": [profile("a", "ma"), profile("b", "mb")]}));
    let ts = threads(&mut c, &p, 9);
    let send = |c: &mut Client, t: &str, pr: &str, x: &str| {
        c.subscribe(t, 0);
        c.ok("turn.start", json!({"thread_id": t, "client_id": "a", "text": x, "profile_id": pr, "thinking": "low"}));
    };
    send(&mut c, &ts[0], "a", "길게");
    wait(15, "첫 요청", || h.dir.join("peak-ma").exists());
    for t in &ts[1..] {
        send(&mut c, t, "b", "x");
    }
    for _ in 1..9 {
        assert_eq!(c.until("turn.waiting").last().unwrap()["data"]["reason"], "memory");
    }
    free(8 << 30);
    let ev = until_all(&mut c, 8);
    assert!(ev.iter().filter(|e| e["type"] == "turn.completed").all(|e| e["data"]["status"] == "completed"), "{ev:?}");
    assert_eq!(std::fs::read_to_string(h.dir.join("peak-mb")).unwrap(), "1 0");
    // 그동안 진행 중이던 작업은 건드리지 않는다
    assert_eq!(c.ok("system.status", json!({}))["active_turns"], 1);
}

#[test]
fn floods_are_bounded() {
    let h = Home::new();
    let mut c = h.client();
    let (p, _) = c.setup(&h);
    // 한꺼번에 진행하는 작업 수
    c.mock(json!({"scenario": "long", "long_tokens": 100_000, "token_delay_ms": 50}));
    let ts = threads(&mut c, &p, 65);
    for t in &ts[..64] {
        c.turn(t, "a", "x");
    }
    let last = json!({"thread_id": ts[64], "client_id": "a", "text": "x", "profile_id": "mock-chat", "thinking": "low", "queue": true});
    assert_eq!(c.err("turn.start", last.clone()), "busy");
    // 진행 중인 세션의 대기열은 50개까지
    let q = |i: usize| json!({"thread_id": ts[0], "client_id": format!("q{i}"), "text": "x", "profile_id": "mock-chat", "thinking": "low", "queue": true});
    for i in 0..50 {
        c.ok("turn.start", q(i));
    }
    assert_eq!(c.err("turn.start", q(50)), "busy");
    c.ok("turn.interrupt", json!({"thread_id": ts[1]}));
    wait(5, "빈자리", || c.call("turn.start", last.clone()).is_ok());
    // 한 접속에 쏟아부은 요청도 빠짐없이 답한다
    for i in 0..3000 {
        let m = if i % 3 == 0 { "project.list" } else { "system.status" };
        c.send_raw(&format!("{}\n", json!({"jsonrpc": "2.0", "id": 100_000 + i, "method": m, "params": {}})));
    }
    let mut got = std::collections::HashSet::new();
    while got.len() < 3000 {
        let v = c.recv(60).expect("응답이 끊김");
        if let Some(i) = v["id"].as_i64() {
            assert!(v["error"].is_null() && got.insert(i), "{v}");
        }
    }
    // 접속 수
    let mut more: Vec<Client> = (0..63).map(|_| h.client()).collect();
    let mut extra = Client::raw(&h);
    assert_eq!(extra.err("system.hello", json!({"client": "test", "client_version": "0", "protocol": 1})), "busy");
    more.pop();
    wait(5, "접속 자리", || Client::raw(&h).call("system.hello", json!({"client": "test", "client_version": "0", "protocol": 1})).is_ok());
    assert_eq!(c.ok("system.status", json!({}))["active_turns"], 64);
}
