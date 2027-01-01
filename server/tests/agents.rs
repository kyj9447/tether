//! 서브에이전트, 이미지 도구, 메모리 확보, 상태 측정.
mod common;
use common::*;
use serde_json::{json, Value};
use std::net::TcpStream;
use std::os::unix::fs::PermissionsExt;

fn say(s: &mut TcpStream, text: &str) {
    sse_head(s);
    data(s, &json!({"choices": [{"delta": {"content": text}, "finish_reason": "stop"}]}).to_string());
    data(s, "[DONE]");
}
fn use_tool(s: &mut TcpStream, name: &str, args: Value) {
    sse_head(s);
    data(s, &json!({"choices": [{"delta": {"tool_calls": [{"index": 0, "id": format!("c{}", uuid()), "function": {"name": name, "arguments": args.to_string()}}]}, "finish_reason": "tool_calls"}]}).to_string());
    data(s, "[DONE]");
}
fn messages(r: &Req) -> &Vec<Value> {
    r.body["messages"].as_array().unwrap()
}
fn text(m: &Value) -> String {
    m["content"].as_str().map(String::from).unwrap_or_else(|| m["content"].to_string())
}
fn tools(r: &Req) -> Vec<String> {
    r.body["tools"].as_array().into_iter().flatten().map(|t| t["function"]["name"].as_str().unwrap().to_string()).collect()
}

/// 프로파일 둘(기본 m, 별명 '조수')
fn doc(port: u16, vision: bool) -> Value {
    let mut d = openai_doc(port, "chat_completions", None);
    d["models"][0]["vision"] = json!(vision);
    let mut p = d["profiles"][0].clone();
    p["id"] = json!("helper");
    p["name"] = json!("조수");
    d["profiles"].as_array_mut().unwrap().push(p);
    d
}

/// 부모는 일을 맡기고, 맡은 쪽은 명령을 실행한 뒤 보고한다
fn family(cmd: &'static str) -> Fake {
    Fake::start(move |_, r, s| {
        let (m, last) = (messages(r), messages(r).last().unwrap());
        let child = text(&m[0]).contains("You are a subagent");
        match (child, last["role"].as_str().unwrap()) {
            (false, "user") => use_tool(s, "subagent", json!({"task": "조사해 줘", "profile": "조수"})),
            (true, "user") => use_tool(s, "shell", json!({"command": cmd})),
            (true, _) => say(s, &format!("보고: {}", text(last))),
            (false, _) => say(s, &format!("결론 {}", text(last))),
        }
    })
}

#[test]
fn subagent_reports_back_and_shares_approval() {
    let fake = family("echo 결과값");
    let h = Home::new();
    let mut c = h.client();
    let (p, t) = c.setup(&h);
    c.apply(doc(fake.port, false));
    c.subscribe(&t, 0);
    c.turn(&t, "a", "맡겨 줘");
    // 맡은 쪽의 승인 요청이 부모 대화에 나타나고, 여기서 답할 수 있다
    let ev = c.until("approval.requested");
    let started = find(&ev, "subagent.started");
    let child = started["data"]["thread_id"].as_str().unwrap().to_string();
    assert_eq!((started["data"]["profile"].as_str(), started["data"]["profile_id"].as_str()), (Some("조수"), Some("helper")));
    let ask = ev.last().unwrap();
    assert!(text_of(&ev, "tool.output").contains("명령 실행: echo 결과값"));
    assert_eq!((ask["data"]["name"].as_str(), ask["data"]["subagent"].as_str()), (Some("shell"), Some(child.as_str())));
    assert_eq!(ask["data"]["item_id"], started["data"]["item_id"]);
    assert_eq!(c.ok("thread.list", json!({}))["items"][0]["state"], "waiting_approval");
    c.ok("approval.respond", json!({"approval_id": ask["data"]["approval_id"], "decision": "approve"}));
    let ev = c.until("turn.completed");
    assert_eq!(ev.last().unwrap()["data"]["status"], "completed", "{:?}", ev.last());
    find(&ev, "approval.resolved");
    assert!(text_of(&ev, "message.completed").contains("결론 보고:") && text_of(&ev, "message.completed").contains("결과값"));
    // 목록에는 부모만 나오고, 딸린 대화는 따로 볼 수 있다
    let ids = |v: Value| v["items"].as_array().unwrap().iter().map(|x| x["id"].as_str().unwrap().to_string()).collect::<Vec<_>>();
    assert_eq!(ids(c.ok("thread.list", json!({"project_id": p}))), std::slice::from_ref(&t));
    assert_eq!(ids(c.ok("thread.list", json!({"parent_id": t}))), std::slice::from_ref(&child));
    c.subscribe(&child, 0);
    assert_gapless(&c.until("turn.completed"), 1);
    assert_eq!(c.err("turn.start", json!({"thread_id": child, "client_id": "z", "text": "x", "profile_id": "helper", "thinking": "low"})), "invalid_params");
    // 맡은 쪽은 다시 맡길 수 없다
    let r = fake.reqs.lock().unwrap();
    assert!(tools(&r[0]).contains(&"subagent".into()) && !tools(&r[1]).contains(&"subagent".into()));
    drop(r);
    c.ok("thread.delete", json!({"id": t}));
    assert_eq!(c.err("events.subscribe", json!({"thread_id": child})), "not_found");
}

#[test]
fn interrupt_stops_the_subagent() {
    let fake = family("sleep 300");
    let h = Home::new();
    let mut c = h.client();
    let (p, t) = c.setup(&h);
    c.ok("project.update", json!({"id": p, "approval_policy": "full"}));
    c.apply(doc(fake.port, false));
    c.subscribe(&t, 0);
    c.turn(&t, "a", "맡겨 줘");
    let child = find(&c.until("subagent.started"), "subagent.started")["data"]["thread_id"].clone();
    c.until("tool.output");
    assert_eq!(c.ok("system.status", json!({}))["active_turns"], 1);
    c.ok("turn.interrupt", json!({"thread_id": t}));
    assert_eq!(c.until("turn.completed").last().unwrap()["data"]["status"], "interrupted");
    c.subscribe(child.as_str().unwrap(), 0);
    assert_eq!(c.until("turn.completed").last().unwrap()["data"]["status"], "interrupted");
}

#[test]
fn crash_closes_parent_and_child() {
    let fake = family("echo x");
    let h = Home::new();
    let mut c = h.client();
    let (_, t) = c.setup(&h);
    c.apply(doc(fake.port, false));
    c.subscribe(&t, 0);
    c.turn(&t, "a", "맡겨 줘");
    c.until("approval.requested");
    h.kill9();
    let mut c = h.client();
    c.subscribe(&t, 0);
    let ev = c.until("turn.completed");
    assert_gapless(&ev, 1);
    find(&ev, "approval.resolved");
    assert_eq!(ev.last().unwrap()["data"]["status"], "failed");
    let child = c.ok("thread.list", json!({"parent_id": t}))["items"][0].clone();
    assert_eq!(child["state"], "idle");
}

/// 결과 파일만 만드는 가짜 이미지 엔진
fn media_engine(h: &Home, body: &str) -> Value {
    let cur = h.dir.join("share/engines/sdcpp/current");
    std::fs::create_dir_all(&cur).unwrap();
    std::fs::write(h.dir.join("share/engines/sdcpp/engine.json"), r#"{"version":"t","variant":"cpu"}"#).unwrap();
    let exe = cur.join("sd-cli");
    std::fs::write(
        &exe,
        format!(
            "#!/bin/sh\necho \"$@\" >> {0}/args\nfor a; do [ \"$p\" = -o ] && o=$a; p=$a; done\nprintf '  |==>  | 1/4 - 2.00s/it\\r  |===>  | 4/4 - 2.00s/it\\n'\n{body}\n",
            h.dir.display()
        ),
    )
    .unwrap();
    std::fs::set_permissions(&exe, std::fs::Permissions::from_mode(0o755)).unwrap();
    std::fs::write(h.dir.join("m.gguf"), "x").unwrap();
    json!({"id": "art", "name": "그림", "engine": "sdcpp", "model": "leejet/FLUX.2-klein-4B-GGUF", "settings": {"model_dir": h.dir, "checkpoint": "m.gguf"}})
}

#[test]
fn image_tools() {
    let fake = Fake::start(|_, r, s| {
        let last = messages(r).last().unwrap();
        let said = messages(r).iter().rfind(|m| m["role"] == "user" && m["content"].is_string()).map(text).unwrap();
        match (last["role"].as_str().unwrap(), said.as_str()) {
            ("user", "그려") => use_tool(s, "generate_image", json!({"prompt": "a cat", "path": "art/cat.png", "width": 512, "height": 512})),
            ("user", "고쳐") if last["content"].is_string() => use_tool(s, "edit_image", json!({"prompt": "blue", "images": ["art/cat.png"]})),
            ("user", "봐") if last["content"].is_string() => use_tool(s, "view_image", json!({"path": "art/cat.png"})),
            ("user", "밖") => use_tool(s, "generate_image", json!({"prompt": "x", "path": "../out.png"})),
            _ => say(s, &format!("끝 {}", text(last))),
        }
    });
    let h = Home::new();
    let png = h.dir.join("src.png");
    // 2x1 PNG
    std::fs::write(&png, base64(b"iVBORw0KGgoAAAANSUhEUgAAAAIAAAABCAIAAAB7QOjdAAAAD0lEQVR4nGP4z8DA8J8BAAf/Af8Bf4mnAAAAAElFTkSuQmCC")).unwrap();
    let mut c = h.client();
    let (p, t) = c.setup(&h);
    let mut d = doc(fake.port, true);
    d["models"].as_array_mut().unwrap().push(media_engine(&h, &format!("cp {} \"$o\"", png.display())));
    d["profiles"].as_array_mut().unwrap().push(json!({"id": "art", "model_id": "art", "name": "화가", "settings": {}}));
    let v = c.ok("config.validate", json!({"document": d}));
    assert_eq!(v["ok"], true, "{v}");
    let mut bad = d.clone();
    bad["default_profile_id"] = json!("art");
    assert_eq!(c.ok("config.validate", json!({"document": bad}))["ok"], false, "이미지 프로파일이 기본이 됨");
    c.apply(d);
    assert_eq!(c.err("turn.start", json!({"thread_id": t, "client_id": "q", "text": "x", "profile_id": "art", "thinking": ""})), "invalid_params");
    c.subscribe(&t, 0);
    // 파일을 만드는 도구이므로 승인을 받는다
    c.turn(&t, "a", "그려");
    let ask = c.until("approval.requested").pop().unwrap();
    assert_eq!(ask["data"]["summary"], "이미지 만들기: a cat");
    c.ok("approval.respond", json!({"approval_id": ask["data"]["approval_id"], "decision": "approve"}));
    let ev = c.until("turn.completed");
    let done = find(&ev, "tool.completed");
    assert_eq!(done["data"]["ok"], true, "{done}");
    assert_eq!(done["data"]["files"], json!([{"path": h.proj().canonicalize().unwrap().join("art/cat.png"), "kind": "image"}]));
    assert_eq!(text_of(&ev, "tool.output"), "1/4 단계\n4/4 단계\n");
    assert_eq!(std::fs::metadata(h.proj().join("art/cat.png")).unwrap().permissions().mode() & 0o777, 0o644);
    c.ok("project.update", json!({"id": p, "approval_policy": "full"}));
    c.turn(&t, "b", "고쳐");
    let ev = c.until("turn.completed");
    assert!(find(&ev, "tool.completed")["data"]["files"][0]["path"].as_str().unwrap().ends_with("generated/image.png"), "{ev:?}");
    let args = std::fs::read_to_string(h.dir.join("args")).unwrap();
    assert!(args.contains("-W 512 -H 512") && args.contains("-r ") && args.contains("--steps 4"), "{args}");
    // 볼 수 있는 모델에는 그림을 붙여 보낸다
    c.turn(&t, "c", "봐");
    c.until("turn.completed");
    {
        let r = fake.reqs.lock().unwrap();
        let m = messages(r.last().unwrap()).last().unwrap();
        assert!(m["content"][1]["image_url"]["url"].as_str().unwrap_or("").starts_with("data:image/jpeg;base64,"), "{m}");
        for n in ["generate_image", "edit_image", "view_image", "subagent"] {
            assert!(tools(&r[0]).contains(&n.to_string()), "{n}");
        }
        assert!(!tools(&r[0]).contains(&"generate_video".into()));
    }
    c.turn(&t, "d", "밖");
    assert_eq!(find(&c.until("turn.completed"), "tool.completed")["data"]["ok"], false);
    assert!(!h.dir.join("out.png").exists());
    // 만드는 도중에도 멈출 수 있다
    media_engine(&h, "sleep 300");
    c.turn(&t, "e", "그려");
    c.until("tool.output");
    let m = c.ok("system.monitor", json!({}))["media"].clone();
    assert!(m["memory"].as_u64().is_some_and(|n| n > 0), "{m}");
    c.ok("turn.interrupt", json!({"thread_id": t}));
    assert_eq!(c.until("turn.completed").last().unwrap()["data"]["status"], "interrupted");
    assert!(c.ok("system.monitor", json!({}))["media"].is_null());
    // 볼 수 없는 모델로 바꾸면 그림 대신 글이 간다
    let mut d = c.ok("config.get", json!({}))["document"].clone();
    d["models"][0]["vision"] = json!(false);
    c.apply(d);
    c.turn(&t, "f", "끝");
    c.until("turn.completed");
    wait(5, "요청 기록", || messages(fake.reqs.lock().unwrap().last().unwrap()).last().unwrap()["content"] == "끝");
    let r = fake.reqs.lock().unwrap();
    assert!(
        messages(r.last().unwrap()).iter().all(|m| !m["content"].is_array()) && !tools(r.last().unwrap()).contains(&"view_image".into()),
        "{}",
        r.last().unwrap().body["messages"]
    );
}

fn base64(s: &[u8]) -> Vec<u8> {
    let v = |c: u8| b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".iter().position(|x| *x == c);
    let mut out = vec![];
    for q in s.chunks(4) {
        let n = q.iter().fold(0u32, |a, c| a << 6 | v(*c).unwrap_or(0) as u32);
        out.extend_from_slice(&n.to_be_bytes()[1..1 + q.iter().filter(|c| **c != b'=').count() * 6 / 8]);
    }
    out
}

const ENGINE: &str = "import http.server,sys\nclass H(http.server.BaseHTTPRequestHandler):\n  def do_GET(s):\n    s.send_response(200);s.send_header('content-length','0');s.end_headers()\n  def log_message(*a): pass\nhttp.server.HTTPServer(('127.0.0.1',int(sys.argv[1])),H).serve_forever()\n";

#[test]
fn idle_models_make_room() {
    let h = Home::new();
    std::fs::write(h.dir.join("e.py"), ENGINE).unwrap();
    let mut c = h.client();
    let m = c.ok("system.monitor", json!({}));
    assert!(m["cpu"].as_f64().is_some_and(|n| (0.0..=100.0).contains(&n)) && m["memory"]["daemon"].as_u64().unwrap() > 0 && m["disk"]["free"].is_u64(), "{m}");
    assert!(c.ok("host.info", json!({}))["threads"].as_u64().unwrap() > 0);
    let free = m["memory"]["available"].as_u64().unwrap();
    let model = |id: &str, w: u64| {
        json!({"id": id, "name": id, "engine": "command", "model": "x", "weights": w, "thinking": [{"id": "low"}],
        "settings": {"argv": ["/usr/bin/env", "python3", h.dir.join("e.py"), "{port}"], "slots": 1, "context_per_slot": 8192, "api": "chat_completions"}})
    };
    let prof = |id: &str, m: &str| json!({"id": id, "name": id, "model_id": m, "thinking": ["low"], "default_thinking": "low", "max_output_tokens": 512, "compact_at": 6000});
    // a 와 a2 는 같은 실행 조건이라 하나를 함께 쓴다. 가짜라서 실제 메모리는 줄지 않는다
    c.apply(json!({"schema": 2, "default_profile_id": "a", "models": [model("ma", 1 << 20), model("mb", free * 4)],
        "profiles": [prof("a", "ma"), prof("a2", "ma"), prof("b", "mb")]}));
    c.ok("profile.start", json!({"id": "a2"}));
    let state = |c: &mut Client| {
        c.ok("profile.status", json!({}))["items"]
            .as_array()
            .unwrap()
            .iter()
            .map(|x| (x["state"].as_str().unwrap().to_string(), x["instance"].as_str().unwrap().to_string()))
            .collect::<Vec<_>>()
    };
    wait(15, "준비", || state(&mut c)[0].0 == "ready");
    assert_eq!(state(&mut c)[1], ("ready".into(), "a".into()));
    let i = c.ok("system.monitor", json!({}))["instances"][0].clone();
    assert_eq!((i["profiles"].clone(), i["memory"]["measured"].as_bool()), (json!(["a", "a2"]), Some(false)));
    // 아무리 비워도 안 들어가면 쉬는 것을 내린 뒤 이유를 알린다
    let e = c.call("profile.start", json!({"id": "b"})).unwrap_err();
    assert!(e["message"].as_str().unwrap().contains("메모리가 부족"), "{e}");
    assert_eq!(state(&mut c)[0].0, "stopped");
}
