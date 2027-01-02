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
    // 진행 표시는 승인 요청과 다른 길로 오므로 조금 늦을 수 있다
    let mut shown = text_of(&ev, "tool.output");
    assert_eq!((ask["data"]["name"].as_str(), ask["data"]["subagent"].as_str()), (Some("shell"), Some(child.as_str())));
    assert_eq!(ask["data"]["item_id"], started["data"]["item_id"]);
    assert_eq!(c.ok("thread.list", json!({}))["items"][0]["state"], "waiting_approval");
    c.ok("approval.respond", json!({"approval_id": ask["data"]["approval_id"], "decision": "approve"}));
    let ev = c.until("turn.completed");
    shown += &text_of(&ev, "tool.output");
    assert!(shown.contains("명령 실행: echo 결과값"), "{shown}");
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


/// 받은 인자를 적고 마지막 인자에 결과를 쓰는 가짜 ffmpeg. 입력만 주면 정보를 보인다.
fn fake_ffmpeg(h: &Home) {
    let d = h.dir.join("share/engines/sdcpp/tools");
    std::fs::create_dir_all(&d).unwrap();
    let f = d.join("ffmpeg");
    std::fs::write(
        &f,
        format!(
            "#!/bin/sh\nfor o; do p=$q; q=$o; done\nif [ \"$p\" = -i ]; then\necho 'Duration: 00:00:06.50, start: 0' >&2\necho '  Stream #0:0: Video: h264 (High) (avc1 / 0x31637661), yuv420p(tv, bt709), 640x360 [SAR 1:1 DAR 16:9], 30 fps, 30 tbr' >&2\necho '  Stream #0:1: Audio: aac, 48000 Hz' >&2\nexit 1\nfi\n[ \"$o\" = - ] && {{ echo data; exit; }}\necho \"$@\" >> {}/ff\necho data > \"$o\"\n",
            h.dir.display()
        ),
    )
    .unwrap();
    std::fs::set_permissions(&f, std::fs::Permissions::from_mode(0o755)).unwrap();
}

#[test]
fn media_models_per_profile() {
    let fake = Fake::start(|_, r, s| {
        let last = messages(r).last().unwrap();
        let said = messages(r).iter().rfind(|m| m["role"] == "user" && m["content"].is_string()).map(text).unwrap();
        match (last["role"].as_str().unwrap(), said.as_str()) {
            ("user", "바꿔") => use_tool(s, "edit_video", json!({"prompt": "make it snow", "video": "in.mp4", "images": ["ref.png"], "start": 1, "seconds": 3})),
            ("user", "화풍") => use_tool(s, "edit_video", json!({"prompt": "An oil painting.", "video": "in.mp4", "scene": "a red fox on a wet street at night", "start": 1, "seconds": 3})),
            ("user", "새소리") => use_tool(s, "edit_video", json!({"prompt": "x", "video": "in.mp4", "sound": "new", "seconds": 2})),
            ("user", "영상") => use_tool(s, "generate_video", json!({"prompt": "a cat", "path": "cat.mp4"})),
            ("user", "말해") => use_tool(s, "talking_video", json!({"prompt": "a man", "image": "ref.png", "audio": "in.mp4"})),
            ("user", "키워") => use_tool(s, "upscale_video", json!({"video": "in.mp4"})),
            ("user", "그림") => use_tool(s, "upscale_image", json!({"image": "ref.png", "scale": 3})),
            ("user", "도구") => use_tool(s, "shell", json!({"command": "ffmpeg -version x; command -v ffmpeg"})),
            _ => say(s, &format!("끝 {}", text(last))),
        }
    });
    let h = Home::new();
    let png = base64(b"iVBORw0KGgoAAAANSUhEUgAAAAIAAAABCAIAAAB7QOjdAAAAD0lEQVR4nGP4z8DA8J8BAAf/Af8Bf4mnAAAAAElFTkSuQmCC");
    std::fs::write(h.dir.join("src.png"), &png).unwrap();
    let mut c = h.client();
    let (p, t) = c.setup(&h);
    c.ok("project.update", json!({"id": p, "approval_policy": "full"}));
    std::fs::write(h.proj().join("ref.png"), &png).unwrap();
    std::fs::write(h.proj().join("in.mp4"), "x").unwrap();
    // SeedVR2 는 -o 대신 스크립트 값으로 자리를 받는다
    let base = media_engine(&h, &format!("for a; do case $a in output_path=*) o=${{a#output_path=}};; esac; done\ncp {}/src.png \"$o\"", h.dir.display()));
    let mut d = doc(fake.port, true);
    let add = |d: &mut Value, id: &str, model: &str, settings: Value| {
        let mut m = base.clone();
        (m["id"], m["name"], m["model"]) = (json!(id), json!(id), json!(model));
        d["models"].as_array_mut().unwrap().push(m);
        d["profiles"].as_array_mut().unwrap().push(json!({"id": id, "model_id": id, "name": id.to_uppercase(), "settings": settings}));
    };
    add(&mut d, "wan", "QuantStack/Wan2.2-TI2V-5B-GGUF", json!({}));
    add(&mut d, "h3", "VideoRebirthAI/hyperflow-h3-flash-fl2va", json!({"seconds": 4.0, "steps_flash": "8"}));
    add(&mut d, "ref", "VideoRebirthAI/hyperflow-h3-flash-ref2va", json!({}));
    add(&mut d, "vace", "calcuis/wan-1.3b-gguf", json!({"strength": 1.5}));
    add(&mut d, "s2v", "QuantStack/Wan2.2-S2V-14B-GGUF", json!({}));
    add(&mut d, "seed", "Comfy-Org/SeedVR2", json!({"scale": "4", "window": "9"}));
    // 잘못된 선택은 저장되지 않는다
    for (k, v) in [("video", "ref"), ("v2v", "없음"), ("없는작업", "off")] {
        let mut bad = d.clone();
        bad["profiles"][0]["media"] = json!({k: v});
        assert_eq!(c.ok("config.validate", json!({"document": bad}))["ok"], false, "{k}={v}");
    }
    d["profiles"][0]["media"] = json!({"video": "h3", "upscale": "off"});
    c.apply(d.clone());
    c.subscribe(&t, 0);
    let asked = |c: &mut Client, id: &str, text: &str| {
        let _ = std::fs::remove_file(h.dir.join("args"));
        let _ = std::fs::remove_file(h.dir.join("ff"));
        c.turn(&t, id, text);
        let ev = c.until("turn.completed");
        let r = find(&ev, "tool.completed")["data"].clone();
        let read = |n: &str| std::fs::read_to_string(h.dir.join(n)).unwrap_or_default();
        (r, read("args"), read("ff"))
    };
    // ffmpeg 이 없으면 영상 만들기만 되고 WebM 으로 남는다
    let (r, args, _) = asked(&mut c, "a", "영상");
    assert!(r["ok"] == true && r["files"][0]["path"].as_str().unwrap().ends_with("cat.mp4.webm"), "{r}");
    assert!(args.contains("--sigmas hyperflow-h3-flash-8") && args.contains("--video-frames 90 ") && args.contains("--audio-vae"), "{args}");
    {
        let r = fake.reqs.lock().unwrap();
        let has = tools(&r[0]);
        assert!(has.contains(&"generate_video".into()) && !has.iter().any(|t| t == "edit_video" || t == "upscale_image" || t == "talking_video"), "{has:?}");
    }
    fake_ffmpeg(&h);
    let (r, args, ff) = asked(&mut c, "b", "영상");
    assert!(r["files"][0]["path"].as_str().unwrap().ends_with("/cat.mp4") && r["files"][0]["kind"] == "video", "{r}");
    assert!(args.contains("raw.avi") && ff.contains("libx264") && ff.contains("0:a:0?"), "{ff}");
    // 정하지 않은 작업은 첫 번째 모델이 기본이다
    let (r, args, ff) = asked(&mut c, "c", "바꿔");
    assert_eq!(r["ok"], true, "{r}");
    assert!(args.contains("--ref-video") && args.contains("-r ") && args.contains("The same video as <Video 1>") && args.contains("--video-frames 73 "), "{args}");
    assert!(ff.contains("-ss 1.000 -t 3.000") && ff.contains("source.wav -map 0:v:0 -map 1:a:0?"), "{ff}");
    let (_, _, ff) = asked(&mut c, "d", "새소리");
    assert!(ff.lines().last().unwrap().contains("raw.avi -map 0:v:0 -map 0:a:0?"), "{ff}");
    let (r, args, ff) = asked(&mut c, "e", "말해");
    assert_eq!(r["ok"], true, "{r}");
    assert!(args.contains("--audio ") && args.contains("-i ") && args.contains("--video-frames 81 ") && ff.contains("-ar 16000"), "{args}{ff}");
    // 큰 결과는 나누어 키우고 이어 붙인다
    let (r, args, ff) = asked(&mut c, "f", "키워");
    assert_eq!(r["ok"], true, "{r}");
    let n = args.lines().count();
    assert!(n > 1 && args.contains("factor=4") && args.contains("video=true") && args.contains("window_size=5"), "{args}");
    assert!(ff.contains("-f concat") && ff.matches("select=").count() == n, "{ff}");
    assert!(std::fs::read_dir(h.dir.join("state/media")).map_or(0, |d| d.count()) == 0, "임시 파일이 남음");
    let (r, ..) = asked(&mut c, "g", "그림");
    assert_eq!(r["ok"], false, "끈 작업이 실행됨");
    let (r, ..) = asked(&mut c, "h", "도구");
    assert!(r["output"].as_str().unwrap_or("").contains("tools/ffmpeg") || command_exists("ffmpeg"), "{r}");
    // 다른 모델로 바꾸면 그 모델의 설정을 쓴다
    d["profiles"][0]["media"] = json!({"v2v": "vace"});
    c.apply(d);
    // 윤곽선만 보는 모델은 장면 설명이 있어야 하고, 영상을 한 번 본 뒤에야 만든다
    let (r, args, _) = asked(&mut c, "i0", "바꿔");
    assert!(r["output"].as_str().unwrap().starts_with("Not started yet") && args.is_empty(), "{r}{args}");
    let _ = std::fs::remove_file(h.dir.join("ff"));
    c.turn(&t, "i", "화풍");
    let ev = c.until("turn.completed");
    let done: Vec<&Value> = ev.iter().filter(|e| e["type"] == "tool.completed").map(|e| &e["data"]).collect();
    assert!(done.len() == 2 && done[0]["output"].as_str().unwrap().starts_with("Not started yet") && done[1]["ok"] == true, "{done:?}");
    let read = |n: &str| std::fs::read_to_string(h.dir.join(n)).unwrap_or_default();
    let (args, ff) = (read("args"), read("ff"));
    assert!(args.contains("An oil painting. a red fox on a wet street at night"), "{args}");
    assert!(args.contains("--control-video") && args.contains("--vace-strength 1.5") && args.contains("--video-frames 49 ") && ff.contains("edgedetect"), "{args}{ff}");
    let (r, args, _) = asked(&mut c, "j", "그림");
    assert!(r["ok"] == true && args.contains("factor=3"), "{r}{args}");
    let out = h.proj().join("generated/image.png");
    assert_eq!(image_size(&std::fs::read(out).unwrap()), (6, 3));
}

fn command_exists(n: &str) -> bool {
    std::env::var_os("PATH").is_some_and(|p| std::env::split_paths(&p).any(|d| d.join(n).is_file()))
}
fn image_size(b: &[u8]) -> (u32, u32) {
    let n = |i: usize| u32::from_be_bytes(b[i..i + 4].try_into().unwrap());
    (n(16), n(20))
}
