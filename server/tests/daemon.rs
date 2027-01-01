mod common;
use common::*;
use serde_json::{json, Value};
use std::io::Write;
use std::process::Stdio;
use std::time::Duration;

#[test]
fn hello_is_required_first() {
    let h = Home::new();
    let mut c = Client::raw(&h);
    assert_eq!(c.err("system.status", json!({})), "unsupported_protocol");
    assert_eq!(c.err("system.hello", json!({"client": "t", "client_version": "0", "protocol": 9})), "unsupported_protocol");
    // 서버보다 낮은 앱은 링크와 함께 거절하고, 같거나 높은 앱은 받는다
    let hello = |v: &str| json!({"client": "tether-android", "client_version": v, "protocol": 1});
    let e = c.call("system.hello", hello("0.0.9")).unwrap_err();
    assert_eq!((&e["data"]["kind"], &e["data"]["server_version"]), (&json!("client_outdated"), &json!(env!("CARGO_PKG_VERSION"))));
    assert!(e["data"]["update_url"].as_str().unwrap().starts_with("https://"));
    assert_eq!(c.err("system.status", json!({})), "unsupported_protocol");
    for v in [env!("CARGO_PKG_VERSION"), "99.0.0"] {
        assert_eq!(Client::raw(&h).ok("system.hello", hello(v))["active_turns"], 0);
    }
    let r = c.hello();
    assert_eq!(r["protocol"], 1);
    assert_eq!(c.ok("system.status", json!({}))["update"]["state"], "disabled");
    let id = r["server_id"].clone();
    assert_eq!(c.err("no.such", json!({})), "not_found");
    assert_eq!(c.err("fs.list", json!({"path": 3})), "invalid_params");
    c.send_raw("이건 JSON 이 아님\n");
    assert_eq!(c.recv(5).unwrap()["error"]["code"], -32700);
    c.send_raw("{\"id\":\"글자\",\"method\":\"system.status\"}\n");
    assert_eq!(c.recv(5).unwrap()["error"]["data"]["kind"], "invalid_params");
    // 상태 폴더와 소켓 권한
    use std::os::unix::fs::PermissionsExt;
    let mode = |p: &std::path::Path| std::fs::metadata(p).unwrap().permissions().mode() & 0o777;
    assert_eq!((mode(&h.dir.join("state")), mode(&h.state("daemon.sock")), mode(&h.state("tether.db"))), (0o700, 0o600, 0o600));
    drop(c);
    h.kill9();
    assert_eq!(h.client().hello()["server_id"], id);
}

#[test]
fn oversized_line_is_rejected() {
    let h = Home::new();
    let mut c = h.client();
    let big = "x".repeat(4 * 1024 * 1024 + 10);
    let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| c.send_raw(&big)));
    assert_eq!(c.recv(10).unwrap()["error"]["data"]["kind"], "invalid_params");
    h.client(); // 데몬은 살아 있다
}

#[test]
fn reconnect_mid_stream_has_no_gap_or_duplicate() {
    let h = Home::new();
    let mut c = h.client();
    let (_, t) = c.setup(&h);
    c.mock(json!({"scenario": "long", "long_tokens": 900, "token_delay_ms": 3}));
    c.subscribe(&t, 0);
    c.turn(&t, "a", "길게");
    let mut all: Vec<Value> = vec![];
    let mut cuts = 0;
    // 스트림 도중 여러 번 끊고, 받은 마지막 seq 부터 다시 구독한다
    while cuts < 6 {
        for _ in 0..3 {
            all.push(c.event());
        }
        c.cut();
        cuts += 1;
        c = h.client();
        c.subscribe(&t, all.last().unwrap()["seq"].as_i64().unwrap());
    }
    // 같은 연결에서 다시 구독해도 이어진다
    c.subscribe(&t, all.last().unwrap()["seq"].as_i64().unwrap());
    c.notes.clear();
    c.subscribe(&t, all.last().unwrap()["seq"].as_i64().unwrap());
    all.extend(c.until("turn.completed"));
    assert_gapless(&all, 1);
    let full = text_of(&all, "message.completed");
    assert_eq!(text_of(&all, "message.delta"), full);
    assert!(full.starts_with("토큰1 ") && full.ends_with("토큰900\n"), "{full}");
    assert_eq!(all.last().unwrap()["data"]["status"], "completed");
    // 처음부터 다시 읽어도 같은 내용이다
    let mut d = h.client();
    d.subscribe(&t, 0);
    assert_eq!(d.until("turn.completed"), all);
}

#[test]
fn many_subscribers_during_stream() {
    let h = Home::new();
    let mut c = h.client();
    let (_, t) = c.setup(&h);
    c.mock(json!({"scenario": "long", "long_tokens": 400, "token_delay_ms": 2}));
    c.turn(&t, "a", "x");
    let v: Vec<Vec<Value>> = std::thread::scope(|s| {
        (0..8u64)
            .map(|i| {
                let (h, t) = (&h, &t);
                s.spawn(move || {
                    std::thread::sleep(Duration::from_millis(i * 90));
                    let mut c = h.client();
                    c.subscribe(t, 0);
                    c.until("turn.completed")
                })
            })
            .collect::<Vec<_>>()
            .into_iter()
            .map(|j| j.join().unwrap())
            .collect()
    });
    for e in &v {
        assert_gapless(e, 1);
        assert_eq!(e, &v[0]);
    }
}

#[test]
fn duplicate_client_id_returns_same_turn() {
    let h = Home::new();
    let mut c = h.client();
    let (_, t) = c.setup(&h);
    c.mock(json!({"token_delay_ms": 60}));
    let a = c.turn(&t, "같은-id", "안녕");
    assert_eq!(c.turn(&t, "같은-id", "안녕"), a, "실행 중 재전송");
    assert_eq!(c.err("turn.start", json!({"thread_id": t, "client_id": "다른", "text": "x", "profile_id": "mock-chat", "thinking": "low"})), "busy");
    c.subscribe(&t, 0);
    let ev = c.until("turn.completed");
    assert_eq!(text_of(&ev, "message.completed"), "받은 메시지: 안녕");
    // 끝난 뒤, 데몬이 바뀐 뒤에도 같다. 모델이 설정에서 사라졌어도 재전송은 성공한다
    assert_eq!(c.turn(&t, "같은-id", "안녕"), a);
    h.kill9();
    let mut c = h.client();
    assert_eq!(c.turn(&t, "같은-id", "안녕"), a);
    c.subscribe(&t, 0);
    let again = c.until("turn.completed");
    assert_eq!(again.iter().filter(|e| e["type"] == "turn.started").count(), 1);
    // 완료 이벤트를 본 즉시 다음 턴을 시작할 수 있다
    for i in 0..5 {
        c.mock(json!({"token_delay_ms": 0}));
        c.turn(&t, &format!("n{i}"), "연속");
        c.until("turn.completed");
    }
}

#[test]
fn queued_messages_run_in_order_or_steer() {
    let h = Home::new();
    let mut c = h.client();
    let (_, t) = c.setup(&h);
    c.mock(json!({"token_delay_ms": 40}));
    let go = |c: &mut Client, id: &str, text: &str| {
        c.ok("turn.start", json!({"thread_id": t, "client_id": id, "text": text, "profile_id": "mock-chat", "thinking": "low", "queue": true}))
    };
    let op = |id: &str| json!({"thread_id": t, "client_id": id});
    c.subscribe(&t, 0);
    assert_eq!(go(&mut c, "a", "하나")["queued"], false);
    for (id, x) in [("b", "둘"), ("c", "셋"), ("d", "넷"), ("b", "둘")] {
        assert_eq!(go(&mut c, id, x), json!({"turn_id": null, "queued": true}));
    }
    c.ok("queue.remove", op("c"));
    assert_eq!(c.err("queue.remove", op("c")), "conflict");
    assert_eq!(c.err("queue.steer", op("없음")), "conflict");
    // d 는 지금 답을 마치는 대로 같은 작업에 들어가고, b 는 그다음 작업이 된다
    c.ok("queue.steer", op("d"));
    let ev = c.until("turn.completed");
    assert_eq!(find(&ev, "turn.steered")["data"], json!({"client_id": "d", "text": "넷"}));
    let said = |ev: &[Value]| ev.iter().filter(|e| e["type"] == "message.completed").map(|e| e["data"]["text"].to_string()).collect::<Vec<_>>();
    assert!(said(&ev).len() == 2 && said(&ev)[1].contains("넷"), "{:?}", said(&ev));
    let ev = c.until("turn.completed");
    assert_eq!(find(&ev, "turn.started")["data"]["client_id"], "b");
    // 처리했거나 지운 글을 다시 보내도 실행하지 않는다
    for id in ["c", "d"] {
        assert_eq!(go(&mut c, id, "x")["queued"], true);
    }
    assert_eq!(c.ok("thread.list", json!({"archived": false, "limit": 9, "project_id": null, "cursor": null}))["items"][0]["state"], "idle");

    // 중단하거나 데몬이 죽으면 대기열은 남아서 기다리고, 고르면 바로 시작한다
    c.mock(json!({"scenario": "long", "long_tokens": 3000, "token_delay_ms": 5}));
    go(&mut c, "e", "다섯");
    go(&mut c, "f", "여섯");
    go(&mut c, "g", "일곱");
    c.ok("queue.steer", op("g"));
    c.ok("turn.interrupt", json!({"thread_id": t}));
    let last = c.until("turn.completed").last().unwrap()["seq"].as_i64().unwrap();
    std::thread::sleep(std::time::Duration::from_millis(300));
    assert_eq!(c.ok("events.subscribe", json!({"thread_id": t, "after_seq": last}))["last_seq"], last, "중단한 뒤 저절로 시작함");
    h.kill9();
    let mut c = h.client();
    c.mock(json!({"scenario": "echo", "token_delay_ms": 0}));
    c.subscribe(&t, last);
    c.ok("queue.steer", op("g"));
    let ev = c.until("turn.completed");
    assert_eq!(find(&ev, "turn.started")["data"]["client_id"], "g");
    assert_eq!(find(&c.until("turn.completed"), "turn.started")["data"]["client_id"], "f");
}

#[test]
fn concurrent_duplicate_starts_make_one_turn() {
    let h = Home::new();
    let mut c = h.client();
    let (_, t) = c.setup(&h);
    let ids: Vec<Value> = std::thread::scope(|s| {
        (0..10).map(|_| s.spawn(|| h.client().turn(&t, "dup", "x"))).collect::<Vec<_>>().into_iter().map(|j| j.join().unwrap()).collect()
    });
    assert!(ids.iter().all(|i| i == &ids[0]));
}

#[test]
fn concurrent_bridge_starts_make_one_daemon() {
    let h = Home::new();
    let ids: Vec<Value> = std::thread::scope(|s| {
        (0..20).map(|_| s.spawn(|| Client::raw(&h).hello()["server_id"].clone())).collect::<Vec<_>>().into_iter().map(|j| j.join().unwrap()).collect()
    });
    assert!(ids.iter().all(|i| i == &ids[0]));
    let log = std::fs::read_to_string(h.state("daemon.log")).unwrap();
    assert_eq!(log.matches("데몬 시작").count(), 1, "{log}");
    assert!(!log.contains("이미 실행 중"), "{log}");
}

#[test]
fn daemon_crash_mid_turn_is_closed_as_failed() {
    let h = Home::new();
    let mut c = h.client();
    let (_, t) = c.setup(&h);
    c.mock(json!({"scenario": "long", "long_tokens": 5000, "token_delay_ms": 5}));
    c.subscribe(&t, 0);
    c.turn(&t, "a", "x");
    let mut ev = c.until("message.delta");
    ev.push(c.event());
    h.kill9();
    drop(c);
    let mut c = h.client();
    c.subscribe(&t, 0);
    let ev = c.until("turn.completed");
    assert_gapless(&ev, 1);
    let end = &ev.last().unwrap()["data"];
    assert_eq!((end["status"].as_str(), end["error"].as_str()), (Some("failed"), Some("데몬 재시작")));
    // 이미 보여 준 부분은 완결된 메시지로 남는다
    assert_eq!(text_of(&ev, "message.delta"), text_of(&ev, "message.completed"));
    let l = c.ok("thread.list", json!({"project_id": null, "archived": false, "limit": 10, "cursor": null}));
    assert_eq!(l["items"][0]["state"], "idle");
    c.mock(json!({"scenario": "echo", "token_delay_ms": 0}));
    c.turn(&t, "b", "다시");
    assert_eq!(c.until("turn.completed").last().unwrap()["data"]["status"], "completed");
}

#[test]
fn daemon_crash_during_tool_does_not_rerun_and_reaps() {
    let h = Home::new();
    let mut c = h.client();
    let (p, t) = c.setup(&h);
    c.ok("project.update", json!({"id": p, "approval_policy": "full"}));
    c.mock(json!({"scenario": "tool_shell", "token_delay_ms": 0, "shell_command": "echo x >> ran; echo $$ > pid; exec sleep 300"}));
    c.turn(&t, "a", "x");
    let f = h.proj().join("pid");
    wait(10, "명령 시작", || std::fs::read_to_string(&f).is_ok_and(|s| s.ends_with('\n')));
    let pid: i32 = std::fs::read_to_string(&f).unwrap().trim().parse().unwrap();
    h.kill9();
    assert!(alive(pid), "이 시험은 고아 프로세스를 전제로 한다");
    let mut c = h.client();
    wait(10, "고아 정리", || !alive(pid));
    c.subscribe(&t, 0);
    let ev = c.until("turn.completed");
    assert_eq!(find(&ev, "tool.completed")["data"]["ok"], false);
    std::thread::sleep(Duration::from_millis(500));
    assert_eq!(std::fs::read_to_string(h.proj().join("ran")).unwrap(), "x\n", "도구가 다시 실행됨");
}

#[test]
fn graceful_shutdown_marks_restart() {
    let h = Home::new();
    let mut c = h.client();
    let (_, t) = c.setup(&h);
    c.mock(json!({"scenario": "long", "long_tokens": 5000, "token_delay_ms": 5}));
    c.turn(&t, "a", "x");
    assert_eq!(c.err("system.shutdown", json!({})), "busy");
    c.ok("system.shutdown", json!({"force": true}));
    let pid = h.pid().unwrap();
    wait(10, "종료", || !alive(pid));
    let mut c = h.client();
    c.subscribe(&t, 0);
    assert_eq!(c.until("turn.completed").last().unwrap()["data"]["error"], "데몬 재시작");
}

#[test]
fn interrupt_kills_grandchildren() {
    let h = Home::new();
    let mut c = h.client();
    let (p, t) = c.setup(&h);
    c.ok("project.update", json!({"id": p, "approval_policy": "full"}));
    // 손자, TERM 을 무시하는 자손, setsid 로 세션을 벗어난 자손까지
    let cmd = "echo $$ >> pids; sh -c 'echo $$ >> pids; sleep 300 & echo $! >> pids; wait' & \
               sh -c 'trap \"\" TERM; echo $$ >> pids; while :; do sleep 1; done' & \
               setsid sh -c 'echo $$ >> pids; sleep 300; :' & echo 시작; wait";
    c.mock(json!({"scenario": "tool_shell", "token_delay_ms": 0, "shell_command": cmd}));
    c.subscribe(&t, 0);
    c.turn(&t, "a", "x");
    c.until("tool.output");
    let f = h.proj().join("pids");
    let pids = || std::fs::read_to_string(&f).unwrap_or_default().lines().filter_map(|l| l.parse::<i32>().ok()).collect::<Vec<_>>();
    wait(10, "자손 5개", || pids().len() == 5);
    assert!(pids().iter().all(|p| alive(*p)));
    c.ok("turn.interrupt", json!({"thread_id": t}));
    let ev = c.until("turn.completed");
    assert_eq!(find(&ev, "tool.completed")["data"]["ok"], false);
    assert_eq!(ev.last().unwrap()["data"]["status"], "interrupted");
    for p in pids() {
        assert!(!alive(p), "살아남은 프로세스 {p}");
    }
    c.ok("turn.interrupt", json!({"thread_id": t})); // 쉬는 대화에는 아무 일도 없다
}

#[test]
fn approvals() {
    let h = Home::new();
    let mut c = h.client();
    let (p, t) = c.setup(&h);
    c.mock(json!({"scenario": "tool_shell", "token_delay_ms": 0, "shell_command": "echo ok > made"}));
    c.ok("threads.watch", json!({}));
    c.subscribe(&t, 0);
    let made = h.proj().join("made");
    // 거부
    c.turn(&t, "1", "x");
    let ev = c.until("approval.requested");
    let id = ev.last().unwrap()["data"]["approval_id"].clone();
    let l = c.ok("thread.list", json!({"project_id": p, "archived": false, "limit": 10, "cursor": null}));
    assert_eq!(l["items"][0]["state"], "waiting_approval");
    c.ok("approval.respond", json!({"approval_id": id, "decision": "deny"}));
    assert_eq!(c.err("approval.respond", json!({"approval_id": id, "decision": "approve"})), "conflict");
    assert_eq!(c.err("approval.respond", json!({"approval_id": "없음", "decision": "approve"})), "not_found");
    let ev = c.until("turn.completed");
    assert_eq!(find(&ev, "approval.resolved")["data"]["decision"], "deny");
    assert_eq!(ev.last().unwrap()["data"]["status"], "completed");
    assert!(!made.exists());
    // 승인 대기 중 끊겼다가 다른 연결에서 승인
    c.turn(&t, "2", "x");
    let ev = c.until("approval.requested");
    let id = ev.last().unwrap()["data"]["approval_id"].clone();
    c.cut();
    let mut c = h.client();
    c.ok("approval.respond", json!({"approval_id": id, "decision": "approve"}));
    c.subscribe(&t, ev.last().unwrap()["seq"].as_i64().unwrap());
    c.until("turn.completed");
    assert!(made.exists());
    // 대기 중 중단
    c.turn(&t, "3", "x");
    let ev = c.until("approval.requested");
    let id = ev.last().unwrap()["data"]["approval_id"].clone();
    c.ok("turn.interrupt", json!({"thread_id": t}));
    assert_eq!(c.until("turn.completed").last().unwrap()["data"]["status"], "interrupted");
    assert_eq!(c.err("approval.respond", json!({"approval_id": id, "decision": "approve"})), "conflict");
    // 대기 중 데몬이 죽은 경우
    c.turn(&t, "4", "x");
    let ev = c.until("approval.requested");
    let id = ev.last().unwrap()["data"]["approval_id"].clone();
    h.kill9();
    let mut c = h.client();
    assert_eq!(c.err("approval.respond", json!({"approval_id": id, "decision": "approve"})), "conflict");
    c.subscribe(&t, ev.last().unwrap()["seq"].as_i64().unwrap());
    let ev = c.until("turn.completed");
    assert_eq!(find(&ev, "approval.resolved")["data"]["decision"], "deny");
}

#[test]
fn edit_scenario_with_policies() {
    let h = Home::new();
    let mut c = h.client();
    let (p, t) = c.setup(&h);
    c.mock(json!({"scenario": "tool_edit", "token_delay_ms": 0}));
    c.subscribe(&t, 0);
    c.turn(&t, "1", "x");
    let e = c.until("approval.requested").pop().unwrap();
    assert!(e["data"]["diff"].as_str().unwrap().contains("+둘째 줄"));
    c.ok("approval.respond", json!({"approval_id": e["data"]["approval_id"], "decision": "approve_for_turn"}));
    // 다른 종류의 도구는 다시 묻는다
    let e = c.until("approval.requested").pop().unwrap();
    assert_eq!(e["data"]["name"], "edit_file");
    c.ok("approval.respond", json!({"approval_id": e["data"]["approval_id"], "decision": "approve"}));
    let ev = c.until("turn.completed");
    assert!(find(&ev, "tool.completed")["data"]["diff"].as_str().unwrap().contains("-둘째 줄"));
    assert_eq!(std::fs::read_to_string(h.proj().join("tether-mock.txt")).unwrap(), "첫째 줄\n바뀐 줄\n셋째 줄\n");
    c.ok("project.update", json!({"id": p, "approval_policy": "auto_edit"}));
    c.turn(&t, "2", "x");
    let ev = c.until("turn.completed");
    assert!(ev.iter().all(|e| e["type"] != "approval.requested"));
    c.mock(json!({"scenario": "tool_shell"}));
    c.turn(&t, "3", "x");
    c.until("approval.requested");
    c.ok("turn.interrupt", json!({"thread_id": t}));
}

#[test]
fn every_mock_scenario() {
    let h = Home::new();
    std::fs::write(h.proj().join("a.txt"), "내용").unwrap();
    let mut c = h.client();
    let (p, t) = c.setup(&h);
    c.ok("project.update", json!({"id": p, "approval_policy": "full"}));
    c.subscribe(&t, 0);
    for (s, st) in [
        ("echo", "completed"),
        ("markdown", "completed"),
        ("tool_read", "completed"),
        ("tool_shell", "completed"),
        ("tool_edit", "completed"),
        ("long", "completed"),
        ("error", "failed"),
        ("disconnect", "failed"),
        ("think_only", "completed"),
    ] {
        c.mock(json!({"scenario": s, "token_delay_ms": 0, "shell_command": "echo hi"}));
        c.turn(&t, s, "시험");
        let ev = c.until("turn.completed");
        assert_eq!(ev.last().unwrap()["data"]["status"], st, "{s}");
        assert!(ev.iter().any(|e| e["type"] == "reasoning.completed"));
        if s == "think_only" {
            assert_eq!(text_of(&ev, "message.completed"), "요청을 살펴보고 있습니다.생각에 적은 답");
        }
        if s == "tool_read" {
            assert_eq!(ev.iter().filter(|e| e["type"] == "tool.completed" && e["data"]["ok"] == true).count(), 2);
        }
    }
}

#[test]
fn compaction_keeps_working() {
    let h = Home::new();
    let mut c = h.client();
    let (_, t) = c.setup(&h);
    let mut d = c.ok("config.get", json!({}))["document"].clone();
    d["models"][0]["settings"]["token_delay_ms"] = json!(0);
    d["profiles"][0]["settings"]["context_per_slot"] = json!(8192);
    d["profiles"][0]["max_output_tokens"] = json!(1024);
    d["profiles"][0]["compact_at"] = json!(5000);
    c.apply(d);
    c.subscribe(&t, 0);
    let mut n = 0;
    for i in 0..8 {
        c.turn(&t, &format!("{i}"), &format!("{i}번 {}", "가나다라 ".repeat(200)));
        let ev = c.until("turn.completed");
        assert_eq!(ev.last().unwrap()["data"]["status"], "completed", "{:?}", ev.last());
        for e in ev.iter().filter(|e| e["type"] == "context.compacted") {
            assert!(e["data"]["after_tokens"].as_i64() < e["data"]["before_tokens"].as_i64(), "{e}");
            n += 1;
        }
        // 압축 뒤에도 현재 메시지를 그대로 따라 한다
        assert!(text_of(&ev, "message.completed").contains(&format!("{i}번 가나다라")));
    }
    assert!(n >= 2, "압축 {n}회");
}

#[test]
fn projects_threads_files() {
    let h = Home::new();
    let mut c = h.client();
    let new = h.dir.join("새 폴더/안쪽");
    assert_eq!(c.err("project.create", json!({"name": "n", "path": new, "create_dir": false})), "not_found");
    let p = c.ok("project.create", json!({"name": "n", "path": new, "create_dir": true}));
    assert_eq!((p["approval_policy"].as_str(), p["git"].is_null()), (Some("ask"), true));
    assert_eq!(c.err("project.create", json!({"name": "n", "path": new, "create_dir": true})), "conflict");
    std::process::Command::new("git").args(["init", "-q", "-b", "main"]).current_dir(&new).status().unwrap();
    std::fs::write(new.join("f"), "x").unwrap();
    let l = c.ok("project.list", json!({}));
    assert_eq!(l["items"][0]["git"], json!({"branch": "main", "dirty": true}));
    let u = c.ok("project.update", json!({"id": p["id"], "default_profile_id": "mock-chat", "default_thinking": "low", "instructions": "지침"}));
    assert_eq!(u["default_profile_id"], "mock-chat");
    let u = c.ok("project.update", json!({"id": p["id"], "default_profile_id": null}));
    assert_eq!((u["default_profile_id"].is_null(), u["default_thinking"].as_str()), (true, Some("low")));

    let mut ids = vec![];
    for i in 0..5 {
        ids.push(c.ok("thread.create", json!({"project_id": p["id"], "title": format!("t{i}")}))["id"].clone());
    }
    let (mut seen, mut cur) = (vec![], Value::Null);
    loop {
        let r = c.ok("thread.list", json!({"project_id": p["id"], "archived": false, "limit": 2, "cursor": cur}));
        seen.extend(r["items"].as_array().unwrap().iter().map(|t| t["id"].clone()));
        cur = r["next_cursor"].clone();
        if cur.is_null() {
            break;
        }
    }
    assert_eq!(seen.len(), 5);
    c.ok("threads.watch", json!({}));
    c.ok("thread.update", json!({"id": ids[0], "archived": true}));
    let n = c.notes.pop_front().or_else(|| c.recv(5)).unwrap();
    assert_eq!((n["method"].as_str(), n["params"]["thread"]["archived"].as_bool()), (Some("thread.changed"), Some(true)));
    let r = c.ok("thread.list", json!({"project_id": null, "archived": true, "limit": 9, "cursor": null}));
    assert_eq!(r["items"].as_array().unwrap().len(), 1);
    c.ok("thread.delete", json!({"id": ids[0]}));
    assert_eq!(c.err("events.subscribe", json!({"thread_id": ids[0], "after_seq": 0})), "not_found");
    c.ok("project.delete", json!({"id": p["id"]}));
    assert!(new.join("f").exists(), "프로젝트 삭제가 파일을 지움");

    let r = c.ok("fs.list", json!({}));
    assert_eq!(r["path"].as_str().unwrap(), h.dir.canonicalize().unwrap().to_str().unwrap());
    assert!(r["entries"].as_array().unwrap().iter().any(|e| e["name"] == "proj" && e["kind"] == "dir"));
    let s = c.ok("system.status", json!({}));
    assert!(s["memory"]["total"].as_u64().unwrap() > 0 && s["persistence"] == "background");
}

#[test]
fn config_conflict_rollback_validation() {
    let h = Home::new();
    let mut c = h.client();
    let g = c.ok("config.get", json!({}));
    let (rev, doc) = (g["revision"].as_i64().unwrap(), g["document"].clone());
    let mut d2 = doc.clone();
    d2["models"][0]["name"] = json!("새 이름");
    d2["앱 전용"] = json!({"보존": true});
    let r = c.ok("config.apply", json!({"base_revision": rev, "document": d2, "restart": "next_start"}));
    assert_eq!(r["revision"], rev + 1);
    assert!(r["plan"]["immediate"].as_array().unwrap().contains(&json!("/models/0/name")));
    assert_eq!(c.err("config.apply", json!({"base_revision": rev, "document": doc, "restart": "next_start"})), "conflict");
    assert_eq!(c.ok("config.get", json!({}))["document"], d2, "모르는 필드도 보존한다");
    let mut bad = d2.clone();
    bad["profiles"][0]["model_id"] = json!("없음");
    let v = c.ok("config.validate", json!({"document": bad}));
    assert_eq!((v["ok"].as_bool(), v["issues"][0]["path"].as_str()), (Some(false), Some("/profiles/0/model_id")));
    let e = c.call("config.apply", json!({"base_revision": rev + 1, "document": bad, "restart": "next_start"})).unwrap_err();
    assert_eq!((e["data"]["kind"].as_str(), e["data"]["issues"][0]["code"].as_str()), (Some("validation_failed"), Some("dangling_ref")));
    assert_eq!(c.ok("config.validate", json!({"document": {"schema": 1}}))["ok"], false);
    let r = c.ok("config.rollback", json!({"revision": rev, "restart": "next_start"}));
    assert_eq!(r["revision"], rev + 2);
    assert_eq!(c.ok("config.get", json!({}))["document"], doc);
    assert_eq!(c.err("config.rollback", json!({"revision": 999, "restart": "next_start"})), "not_found");
    let hist = c.ok("config.history", json!({"limit": 10}));
    assert_eq!(hist["items"].as_array().unwrap().iter().map(|i| i["revision"].as_i64().unwrap()).collect::<Vec<_>>(), [rev + 2, rev + 1, rev]);
    h.kill9();
    assert_eq!(h.client().ok("config.get", json!({}))["revision"], rev + 2);
    let a = h.client().ok("adapter.list", json!({}));
    assert_eq!(
        a["adapters"].as_array().unwrap().iter().map(|x| x["id"].as_str().unwrap()).collect::<Vec<_>>(),
        ["llama_cpp", "halogen", "snowllm", "strata", "flm", "sdcpp", "mock", "openai", "command"]
    );
}

const ENGINE: &str = r#"
import sys, os, http.server, time
port = int(sys.argv[1]); time.sleep(0.3)
print("엔진 시작", port, os.environ.get("SLOTS"), flush=True)
class H(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        self.send_response(200 if self.path == "/health" else 404); self.send_header("content-length", "0"); self.end_headers()
    def do_POST(self):
        self.rfile.read(int(self.headers["content-length"]))
        self.send_response(200); self.end_headers()
        n = int(os.environ.get("N", "3"))
        for i in range(n):
            self.wfile.write(('data: {"choices":[{"delta":{"content":"조각%d "}}]}\n\n' % i).encode()); self.wfile.flush(); time.sleep(0.05)
        self.wfile.write(b'data: {"choices":[{"delta":{},"finish_reason":"stop"}]}\n\ndata: [DONE]\n\n')
    def log_message(self, *a): pass
http.server.ThreadingHTTPServer(("127.0.0.1", port), H).serve_forever()
"#;

fn engine_doc(h: &Home, ctx: i64, n: &str, extra: Value) -> Value {
    std::fs::write(h.dir.join("engine.py"), ENGINE).unwrap();
    let py = ["/usr/bin/python3", "/usr/local/bin/python3"].into_iter().find(|p| std::path::Path::new(p).exists()).unwrap();
    let mut s = json!({"argv": [py, h.dir.join("engine.py"), "{port}"], "env": {"N": n, "SLOTS": "{slots}"}, "slots": 2, "context_per_slot": ctx, "api": "chat_completions"});
    for (k, v) in extra.as_object().unwrap() {
        s[k] = v.clone();
    }
    json!({"schema": 2, "default_profile_id": "mock-chat", "models": [{"id": "e", "name": "엔진", "engine": "command", "model": "x", "settings": s, "thinking": [{"id": "low"}]}],
        "profiles": [{"id": "mock-chat", "name": "m", "model_id": "e", "settings": {}, "thinking": ["low"], "default_thinking": "low", "max_output_tokens": 1024, "compact_at": 6000}]})
}
fn state(c: &mut Client) -> Value {
    c.ok("profile.status", json!({}))["items"][0].clone()
}

#[test]
fn managed_backend_lifecycle() {
    let h = Home::new();
    let mut c = h.client();
    let (_, t) = c.setup(&h);
    assert_eq!(c.err("profile.start", json!({"id": "mock-chat"})), "conflict");
    c.apply(engine_doc(&h, 8192, "3", json!({})));
    assert_eq!(state(&mut c)["state"], "stopped");
    // 모델이 꺼져 있어도 설정 시험은 된다
    assert_eq!(c.ok("profile.test", json!({"id": "mock-chat", "level": "config"}))["ok"], true);
    let r = c.ok("profile.test", json!({"id": "mock-chat", "level": "inference"}));
    assert_eq!((r["ok"].as_bool(), r["steps"][1]["name"].as_str(), r["steps"][1]["ok"].as_bool()), (Some(false), Some("connect"), Some(false)));
    let start = json!({"thread_id": t, "client_id": "a", "text": "x", "profile_id": "mock-chat", "thinking": "low"});
    assert_eq!(c.err("turn.start", start.clone()), "backend_unavailable");
    c.ok("profile.start", json!({"id": "mock-chat"}));
    wait(15, "준비", || state(&mut c)["state"] == "ready");
    let pid = state(&mut c)["pid"].as_i64().unwrap() as i32;
    assert!(alive(pid));
    let r = c.ok("profile.test", json!({"id": "mock-chat", "level": "inference"}));
    assert_eq!(r["ok"], true, "{r}");
    assert!(c.ok("profile.logs", json!({"id": "mock-chat", "limit": 50}))["lines"].to_string().contains("엔진 시작"));
    c.subscribe(&t, 0);
    c.ok("turn.start", start);
    assert_eq!(text_of(&c.until("turn.completed"), "message.completed"), "조각0 조각1 조각2 ");

    // 재시작이 필요한 변경: next_start 는 그대로 두고 표시만 한다
    let g = c.ok("config.get", json!({}));
    let d = engine_doc(&h, 16384, "200", json!({}));
    let r = c.ok("config.apply", json!({"base_revision": g["revision"], "document": d, "restart": "next_start"}));
    assert_eq!(r["plan"]["restart_required"][0]["profile_id"], "mock-chat");
    assert_eq!(c.ok("config.get", json!({}))["pending_restart"], json!(["mock-chat"]));
    assert_eq!(state(&mut c)["pid"], pid);
    // now 는 다시 띄운다
    let rev = r["revision"].clone();
    c.ok("config.apply", json!({"base_revision": rev, "document": d, "restart": "now"}));
    assert!(!alive(pid));
    wait(15, "재준비", || state(&mut c)["state"] == "ready");
    assert_eq!(c.ok("config.get", json!({}))["pending_restart"], json!([]));
    // 작업 중이면 busy, force 면 중단하고 진행
    c.turn(&t, "b", "x");
    c.until("message.delta");
    let g = c.ok("config.get", json!({}));
    let d = engine_doc(&h, 8192, "3", json!({}));
    let mut q = json!({"base_revision": g["revision"], "document": d, "restart": "now"});
    assert_eq!(c.err("config.apply", q.clone()), "busy");
    assert_eq!(c.ok("config.get", json!({}))["revision"], g["revision"], "busy 인데 설정이 저장됨");
    assert_eq!(c.err("profile.stop", json!({"id": "mock-chat", "force": false})), "busy");
    q["force"] = json!(true);
    c.ok("config.apply", q);
    assert_eq!(c.until("turn.completed").last().unwrap()["data"]["status"], "interrupted");
    wait(15, "준비", || state(&mut c)["state"] == "ready");

    // 비정상 종료한 데몬이 남긴 엔진은 다음 데몬이 정리한다
    let pid = state(&mut c)["pid"].as_i64().unwrap() as i32;
    h.kill9();
    assert!(alive(pid));
    let mut c = h.client();
    assert!(!alive(pid));
    assert_eq!(state(&mut c)["state"], "stopped");

    // 자동 시작과 유휴 정지
    c.apply(engine_doc(&h, 8192, "3", json!({"auto_start": true, "idle_stop_s": 1})));
    c.subscribe(&t, c_last(&h, &t));
    c.turn(&t, "c", "x");
    assert_eq!(c.until("turn.completed").last().unwrap()["data"]["status"], "completed");
    wait(15, "유휴 정지", || state(&mut c)["state"] == "stopped");
    // 스스로 죽으면 failed
    let mut d = engine_doc(&h, 8192, "3", json!({}));
    d["models"][0]["settings"]["argv"] = json!(["/bin/sh", "-c", "echo 죽음; exit 7"]);
    c.apply(d);
    c.ok("profile.start", json!({"id": "mock-chat"}));
    wait(10, "실패", || state(&mut c)["state"] == "failed");
    assert!(state(&mut c)["error"].as_str().unwrap().contains('7'));
}

fn c_last(h: &Home, t: &str) -> i64 {
    h.client().ok("thread.update", json!({"id": t}))["last_seq"].as_i64().unwrap()
}

#[test]
fn pid_reuse_is_not_killed() {
    // 기록된 pid 의 시작 시각이 다르면 다른 프로세스이므로 건드리지 않는다
    let h = Home::new();
    let mut other = std::process::Command::new("sleep").arg("60").spawn().unwrap();
    h.client();
    h.kill9();
    let boot = std::fs::read_to_string("/proc/sys/kernel/random/boot_id").unwrap();
    let py = format!(
        "import sqlite3;d=sqlite3.connect('{}');d.execute(\"INSERT INTO processes VALUES({},1,'{}','backend:x')\");d.commit()",
        h.state("tether.db").display(),
        other.id(),
        boot.trim()
    );
    assert!(std::process::Command::new("python3").args(["-c", &py]).status().unwrap().success());
    h.client();
    assert!(alive(other.id() as i32), "남의 프로세스를 죽임");
    other.kill().unwrap();
    other.wait().unwrap();
}

#[test]
fn cli_works() {
    let h = Home::new();
    assert_eq!(h.cmd(&["cli", "--no-start", "hello"]).stderr(Stdio::null()).status().unwrap().code(), Some(3));
    let run = |args: &[&str], input: &str| {
        let mut ch = h.cmd(args).current_dir(h.proj()).stdin(Stdio::piped()).stdout(Stdio::piped()).stderr(Stdio::piped()).spawn().unwrap();
        ch.stdin.take().unwrap().write_all(input.as_bytes()).unwrap();
        let o = ch.wait_with_output().unwrap();
        (o.status.code().unwrap(), String::from_utf8(o.stdout).unwrap(), String::from_utf8(o.stderr).unwrap())
    };
    let (rc, out, _) = run(&["cli", "hello", "--json"], "");
    assert!(rc == 0 && out.contains(concat!("\"server_version\":\"", env!("CARGO_PKG_VERSION"), "\"")), "{out}");
    // 도움말 요청이 모델에게 메시지로 가면 안 된다
    let (rc, out, _) = run(&["cli", "chat", "--help"], "");
    assert!(rc == 0 && out.starts_with("사용법"), "{out}");
    let (rc, out, err) = run(&["cli", "chat", "안녕"], "");
    assert_eq!((rc, out.trim()), (0, "받은 메시지: 안녕"), "{err}");
    let mut c = h.client();
    c.mock(json!({"scenario": "tool_shell", "shell_command": "echo 실행됨 > f", "token_delay_ms": 0}));
    let (rc, _, err) = run(&["cli", "chat", "x"], "n\n");
    assert!(rc == 0 && err.contains("[승인]") && !h.proj().join("f").exists(), "{err}");
    let (rc, _, _) = run(&["cli", "chat", "--yes", "x"], "");
    assert!(rc == 0 && h.proj().join("f").exists());
    let t = c.ok("thread.list", json!({"project_id": null, "archived": null, "limit": 1, "cursor": null}))["items"][0]["id"].clone();
    let (rc, out, _) = run(&["cli", "attach", t.as_str().unwrap()], "");
    assert!(rc == 0 && out.contains("실행 결과"), "{out}");
    let via = format!("{} bridge", BIN);
    assert_eq!(run(&["cli", "--via", &via, "status"], "").0, 0);
}

#[test]
fn request_split_across_a_finishing_job() {
    // 느린 요청이 끝나는 순간 반쯤 도착해 있던 다음 요청을 잃지 않아야 한다
    let h = Home::new();
    let mut c = h.client();
    for i in 0..40 {
        let a = 1000 + i * 2;
        let next = json!({"jsonrpc": "2.0", "id": a + 1, "method": "adapter.list", "params": {}}).to_string();
        let (x, y) = next.split_at(20);
        c.send_raw(&format!("{}\n{x}", json!({"jsonrpc": "2.0", "id": a, "method": "fs.list", "params": {}})));
        assert_eq!(c.recv(10).unwrap()["id"], a);
        c.send_raw(&format!("{y}\n"));
        let r = c.recv(10).unwrap();
        assert_eq!((r["id"].as_i64(), r["error"].is_null()), (Some(a + 1), true), "{r}");
    }
}

#[test]
fn bridge_survives_a_dying_daemon() {
    // 접속은 받았지만 응답하기 전에 죽은 데몬: bridge 가 새 데몬으로 다시 붙는다
    let h = Home::new();
    std::fs::create_dir_all(h.dir.join("state")).unwrap();
    let l = std::os::unix::net::UnixListener::bind(h.state("daemon.sock")).unwrap();
    let j = std::thread::spawn(move || {
        use std::io::Read;
        let (mut s, _) = l.accept().unwrap();
        let _ = s.read(&mut [0; 1000]);
    });
    let mut c = h.client();
    assert_eq!(c.ok("config.get", json!({}))["revision"], 1);
    j.join().unwrap();
    // 요청을 한꺼번에 넣고 입력을 닫는 사용법
    let mut p = h.cmd(&["bridge"]).stdin(Stdio::piped()).stdout(Stdio::piped()).spawn().unwrap();
    let two = "{\"id\":1,\"method\":\"system.hello\",\"params\":{\"protocol\":1}}\n{\"id\":2,\"method\":\"system.status\"}\n";
    p.stdin.take().unwrap().write_all(two.as_bytes()).unwrap();
    let o = String::from_utf8(p.wait_with_output().unwrap().stdout).unwrap();
    assert_eq!(o.lines().count(), 2, "{o}");
}
