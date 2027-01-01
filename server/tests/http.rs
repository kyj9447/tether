//! 실제 HTTP 로 두 어댑터를 시험한다.
mod common;
use common::*;
use serde_json::{json, Value};
use std::io::Write;
use std::time::Duration;

fn completed(output: Value) -> Value {
    json!({"type": "response.completed", "response": {"output": output, "usage": {"input_tokens": 11, "output_tokens": 7}}})
}
fn fcall(id: &str, name: &str, args: &str) -> Value {
    json!({"type": "function_call", "id": format!("fc_{id}"), "call_id": id, "name": name, "arguments": args})
}
fn begin(fake: &Fake, api: &str) -> (Home, Client, String) {
    let h = Home::new();
    let mut c = h.client();
    let (p, t) = c.setup(&h);
    c.ok("project.update", json!({"id": p, "approval_policy": "full"}));
    c.ok("secret.set", json!({"name": "gw-key", "value": "sk-very-secret-value-123"}));
    c.apply(openai_doc(fake.port, api, Some("gw-key")));
    c.subscribe(&t, 0);
    (h, c, t)
}

#[test]
fn responses_with_pings_and_tool_calls() {
    let fake = Fake::start(|n, _, s| {
        sse_head(s);
        let _ = s.write_all(b"event: ping\ndata: {\"type\":\"ping\"}\n\nevent: ping\ndata: \n\nevent: ping\n\n");
        if n == 0 {
            frame(s, json!({"type": "response.created", "response": {}}));
            frame(s, json!({"type": "response.reasoning_summary_text.delta", "output_index": 0, "delta": "생각"}));
            frame(s, json!({"type": "response.output_text.delta", "output_index": 1, "delta": "볼게요"}));
            frame(
                s,
                json!({"type": "response.output_item.done", "output_index": 1, "item": {"type": "message", "content": [{"type": "output_text", "text": "볼게요"}]}}),
            );
            frame(s, json!({"type": "response.function_call_arguments.delta", "output_index": 2, "delta": "{"}));
            let c = fcall("c1", "shell", "{\"command\":\"echo 도구결과; exit 3\"}");
            frame(s, json!({"type": "response.output_item.done", "output_index": 2, "item": c}));
            frame(s, completed(json!([{"type": "message", "content": [{"type": "output_text", "text": "볼게요"}]}, c])));
        } else {
            // 한글이 청크 중간에서 갈라지는 경우
            let f = format!("data: {}\n\n", json!({"type": "response.output_text.delta", "output_index": 0, "delta": "끝났습니다"}));
            for b in f.as_bytes().chunks(7) {
                s.write_all(b).unwrap();
                s.flush().unwrap();
                std::thread::sleep(Duration::from_millis(1));
            }
            frame(s, completed(json!([])));
        }
    });
    let (h, mut c, t) = begin(&fake, "responses");
    let turn = c.turn(&t, "a", "해줘");
    let ev = c.until("turn.completed");
    let end = ev.last().unwrap();
    assert_eq!(end["turn_id"], turn);
    assert_eq!(end["data"], json!({"status": "completed", "error": null, "usage": {"input_tokens": 22, "output_tokens": 14}}));
    assert_eq!(text_of(&ev, "reasoning.completed"), "생각");
    assert_eq!(
        ev.iter().filter(|e| e["type"] == "message.completed").map(|e| e["data"]["text"].as_str().unwrap()).collect::<Vec<_>>(),
        ["볼게요", "끝났습니다"]
    );
    assert_eq!(ev.iter().filter(|e| e["type"] == "tool.started").count(), 1, "완료 프레임의 호출을 중복 실행함");
    let tc = find(&ev, "tool.completed");
    assert_eq!((tc["data"]["ok"].as_bool(), tc["data"]["exit_code"].as_i64()), (Some(false), Some(3)));

    let r = fake.reqs.lock().unwrap();
    assert_eq!(r.len(), 2);
    assert_eq!((r[0].path.as_str(), r[0].auth.as_deref()), ("/v1/responses", Some("Bearer sk-very-secret-value-123")));
    let allowed = ["model", "instructions", "input", "tools", "tool_choice", "stream", "text", "reasoning", "max_output_tokens"];
    for k in r[1].body.as_object().unwrap().keys() {
        assert!(allowed.contains(&k.as_str()), "게이트웨이가 모르는 필드 {k}");
    }
    let i = r[1].body["input"].as_array().unwrap();
    assert_eq!(i.iter().map(|x| x["type"].as_str().unwrap()).collect::<Vec<_>>(), ["message", "message", "function_call", "function_call_output"]);
    assert_eq!((i[2]["call_id"].as_str(), i[3]["call_id"].as_str()), (Some("c1"), Some("c1")));
    assert!(i[3]["output"].as_str().unwrap().contains("도구결과") && i[3]["output"].as_str().unwrap().contains("exit code: 3"));
    drop(r);
    // 다음 턴도 전체 기록을 보낸다
    c.turn(&t, "b", "또");
    c.until("turn.completed");
    assert_eq!(fake.reqs.lock().unwrap()[2].body["input"].as_array().unwrap().len(), 6);
    drop(h);
}

#[test]
fn chat_completions_stream() {
    let fake = Fake::start(|n, _, s| {
        sse_head(s);
        if n == 0 {
            data(s, r#"{"choices":[{"delta":{"role":"assistant","reasoning_content":"흠"}}]}"#);
            data(s, r#"{"choices":[{"delta":{"content":"읽을게요"}}]}"#);
            // 인자가 조각나서 오고, 병렬 호출이 섞인 경우
            data(s, r#"{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"k1","function":{"name":"write_file","arguments":"{\"path\":\"a.txt\","}}]}}]}"#);
            data(
                s,
                r#"{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\"content\":\"가\"}"}},{"index":1,"id":"k2","function":{"name":"read_file","arguments":"{\"path\":\"a.txt\"}"}}]}}]}"#,
            );
            data(s, r#"{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}"#);
            data(s, r#"{"choices":[],"usage":{"prompt_tokens":5,"completion_tokens":6}}"#);
            data(s, "[DONE]");
        } else {
            data(s, r#"{"choices":[{"delta":{"content":"됐습니다"},"finish_reason":"stop"}]}"#);
        }
    });
    let (h, mut c, t) = begin(&fake, "chat_completions");
    c.turn(&t, "a", "해줘");
    let ev = c.until("turn.completed");
    assert_eq!(ev.last().unwrap()["data"]["status"], "completed", "{:?}", ev.last());
    assert_eq!(std::fs::read_to_string(h.proj().join("a.txt")).unwrap(), "가");
    let r = fake.reqs.lock().unwrap();
    assert_eq!(r[0].path, "/v1/chat/completions");
    let roles: Vec<_> = r[1].body["messages"].as_array().unwrap().iter().map(|m| m["role"].as_str().unwrap()).collect();
    assert_eq!(roles, ["system", "user", "assistant", "tool", "assistant", "tool"]);
    assert_eq!(r[1].body["messages"][5], json!({"role": "tool", "tool_call_id": "k2", "content": "가"}));
}

fn failing(api: &str, f: impl Fn(&mut std::net::TcpStream) + Send + Sync + 'static) -> (Vec<Value>, usize) {
    let fake = Fake::start(move |_, _, s| f(s));
    let (h, mut c, t) = begin(&fake, api);
    c.turn(&t, "a", "x");
    let ev = c.until("turn.completed");
    assert_eq!(ev.last().unwrap()["data"]["status"], "failed", "{:?}", ev.last());
    let n = fake.reqs.lock().unwrap().len();
    drop(h);
    (ev, n)
}
fn error_of(ev: &[Value]) -> &str {
    ev.last().unwrap()["data"]["error"].as_str().unwrap()
}

#[test]
fn stream_failures() {
    // 본문 도중 끊김: 받은 본문은 남기고 다시 시도하지 않는다
    let (ev, n) = failing("responses", |s| {
        sse_head(s);
        frame(s, json!({"type": "response.output_text.delta", "output_index": 0, "delta": "반쯤"}));
    });
    assert!(error_of(&ev).contains("끊겼습니다") && text_of(&ev, "message.completed") == "반쯤" && n == 1);
    // 완료되지 않은 도구 호출은 실행하지 않는다
    let (ev, _) = failing("chat_completions", |s| {
        sse_head(s);
        data(s, r#"{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"k","function":{"name":"shell","arguments":"{\"command\":\"touch bad\"}"}}]}}]}"#);
    });
    assert!(ev.iter().all(|e| e["type"] != "tool.started"));
    let (ev, _) = failing("responses", |s| {
        sse_head(s);
        data(s, "{깨진 json");
    });
    assert!(error_of(&ev).contains("잘못된 스트림"), "{}", error_of(&ev));
    let (ev, _) = failing("responses", |s| {
        sse_head(s);
        let _ = s.write_all(b"<html>oops</html>\n\n");
    });
    assert!(error_of(&ev).contains("SSE"), "{}", error_of(&ev));
    let (ev, _) = failing("responses", |s| {
        sse_head(s);
        frame(s, json!({"type": "response.failed", "response": {"error": {"message": "엔진 과열"}}}));
    });
    assert!(error_of(&ev).contains("엔진 과열"));
    let (ev, _) = failing("responses", |s| {
        sse_head(s);
        frame(s, json!({"type": "response.output_text.delta", "output_index": 0, "delta": "길다"}));
        frame(s, json!({"type": "response.incomplete", "response": {"incomplete_details": {"reason": "max_output_tokens"}}}));
    });
    assert!(error_of(&ev).contains("최대 출력"));
    // 무응답 제한 시간 (설정 3초)
    let (ev, _) = failing("responses", |s| {
        sse_head(s);
        std::thread::sleep(Duration::from_secs(6));
    });
    assert!(error_of(&ev).contains("시간이 초과"), "{}", error_of(&ev));
    // 503 은 다시 시도한다
    let (ev, n) = failing("responses", |s| {
        let _ = s.write_all(b"HTTP/1.1 503 X\r\ncontent-length: 4\r\nconnection: close\r\n\r\nbusy");
    });
    assert!(error_of(&ev).contains("503") && n == 3, "{n}");
}

#[test]
fn malformed_tool_arguments_are_reported_to_model() {
    let fake = Fake::start(|n, _, s| {
        sse_head(s);
        let it = match n {
            0 => json!([fcall("c1", "shell", "{\"command\": ")]),
            1 => json!([fcall("c2", "no_such_tool", "{}")]),
            2 => json!([fcall("c3", "read_file", "{\"path\":\"../../etc/passwd\"}")]),
            _ => json!([{"type": "message", "content": [{"type": "output_text", "text": "포기"}]}]),
        };
        frame(s, completed(it));
    });
    let (_h, mut c, t) = begin(&fake, "responses");
    c.turn(&t, "a", "x");
    let ev = c.until("turn.completed");
    assert_eq!(ev.last().unwrap()["data"]["status"], "completed");
    assert!(ev.iter().filter(|e| e["type"] == "tool.completed").all(|e| e["data"]["ok"] == false));
    let r = fake.reqs.lock().unwrap();
    let i = &r[3].body["input"];
    assert_eq!(i[1]["arguments"], "{}", "깨진 인자를 그대로 되돌려 보내면 엔진이 거부할 수 있다");
    assert!(i[2]["output"].as_str().unwrap().contains("JSON"));
    assert!(i[6]["output"].as_str().unwrap().contains("워크스페이스 폴더 밖"));
}

#[test]
fn repeated_call_is_stopped() {
    let fake = Fake::start(|n, _, s| {
        sse_head(s);
        frame(s, completed(json!([fcall(&format!("c{n}"), "list_files", "{}")])));
    });
    let (_h, mut c, t) = begin(&fake, "responses");
    c.turn(&t, "a", "x");
    let ev = c.until("turn.completed");
    assert!(error_of(&ev).contains("반복"));
}

#[test]
fn interrupt_during_model_stream() {
    let fake = Fake::start(|_, _, s| {
        sse_head(s);
        frame(s, json!({"type": "response.output_text.delta", "output_index": 0, "delta": "시작"}));
        std::thread::sleep(Duration::from_secs(2));
    });
    let (_h, mut c, t) = begin(&fake, "responses");
    c.turn(&t, "a", "x");
    c.until("message.delta");
    let at = std::time::Instant::now();
    c.ok("turn.interrupt", json!({"thread_id": t}));
    let ev = c.until("turn.completed");
    assert_eq!(ev.last().unwrap()["data"]["status"], "interrupted");
    assert!(at.elapsed() < Duration::from_secs(1));
}

#[test]
fn secrets_never_leave_the_server() {
    const KEY: &str = "sk-very-secret-value-123";
    // 백엔드가 키를 오류에 그대로 되돌려 주는 나쁜 경우
    let fake = Fake::start(|_, q, s| {
        let b = json!({"error": {"message": format!("bad key {}", q.auth.clone().unwrap())}}).to_string();
        let _ = s.write_all(format!("HTTP/1.1 401 X\r\ncontent-length: {}\r\nconnection: close\r\n\r\n{b}", b.len()).as_bytes());
    });
    let (h, mut c, t) = begin(&fake, "responses");
    let mut seen = String::new();
    c.turn(&t, "a", "x");
    let ev = c.until("turn.completed");
    assert!(error_of(&ev).contains("[비밀값]"), "{}", error_of(&ev));
    seen += &json!(ev).to_string();
    for (m, p) in [
        ("secret.list", json!({})),
        ("config.get", json!({})),
        ("config.history", json!({"limit": 9})),
        ("profile.status", json!({})),
        ("profile.logs", json!({"id": "mock-chat", "limit": 9})),
        ("profile.test", json!({"id": "mock-chat", "level": "inference"})),
    ] {
        seen += &c.ok(m, p).to_string();
    }
    assert!(seen.contains("gw-key"));
    assert_eq!(c.err("secret.delete", json!({"name": "gw-key"})), "conflict");
    // 이름 자리에 값을 넣은 실수도 되풀이하지 않는다
    let rev = c.ok("config.get", json!({}))["revision"].clone();
    let e = c.call("config.apply", json!({"base_revision": rev, "document": openai_doc(1, "responses", Some(KEY)), "restart": "next_start"})).unwrap_err();
    seen += &e.to_string();
    // 셸 출력에 섞여 나와도 가린다
    let g = c.ok("config.get", json!({}));
    let mut d = g["document"].clone();
    d["models"].as_array_mut().unwrap().push(json!({"id": "mk", "name": "m", "engine": "mock", "model": "mock", "thinking": [{"id": "low"}], "settings": {"scenario": "tool_shell", "token_delay_ms": 0, "shell_command": "cat ../state/secrets.json"}}));
    d["profiles"][0]["model_id"] = json!("mk");
    c.apply(d);
    c.turn(&t, "b", "x");
    seen += &json!(c.until("turn.completed")).to_string();
    assert!(!seen.contains(KEY), "비밀값 노출");
    use std::os::unix::fs::PermissionsExt;
    assert_eq!(std::fs::metadata(h.state("secrets.json")).unwrap().permissions().mode() & 0o777, 0o600);
    // 저장 파일 말고는 어디에도 없어야 한다 (로그, DB)
    for e in std::fs::read_dir(h.dir.join("state")).unwrap().flatten() {
        if e.file_name() != "secrets.json" && e.file_type().unwrap().is_file() {
            let b = std::fs::read(e.path()).unwrap();
            assert!(!b.windows(KEY.len()).any(|w| w == KEY.as_bytes()), "{:?} 에 비밀값이 있음", e.path());
        }
    }
    // 백엔드에서 빼면 지울 수 있다
    let mut d = c.ok("config.get", json!({}))["document"].clone();
    d["models"][0]["settings"]["auth_secret"] = Value::Null;
    c.apply(d);
    c.ok("secret.delete", json!({"name": "gw-key"}));
    assert_eq!(c.ok("secret.list", json!({}))["names"], json!([]));
}

#[test]
fn model_list_forbidden_is_not_an_auth_failure() {
    let fake = Fake::start(|_, _, s| {
        sse_head(s);
        frame(s, json!({"type": "response.output_text.delta", "output_index": 0, "delta": "네"}));
        frame(s, completed(json!([])));
    });
    let (_h, mut c, _t) = begin(&fake, "responses");
    for (code, want, steps) in [(403, true, 3), (401, false, 2)] {
        let mut d = c.ok("config.get", json!({}))["document"].clone();
        d["models"][0]["settings"]["base_url"] = json!(format!("http://127.0.0.1:{}/get{code}/v1", fake.port));
        c.apply(d);
        let r = c.ok("profile.test", json!({"id": "mock-chat", "level": "inference"}));
        assert_eq!((r["ok"].as_bool(), r["steps"].as_array().unwrap().len()), (Some(want), steps), "{code}: {r}");
    }
}

#[test]
fn unreachable_backend_reports_ok_false() {
    let fake = Fake { port: 1, reqs: Default::default() };
    let (_h, mut c, t) = begin(&fake, "responses");
    let r = c.ok("profile.test", json!({"id": "mock-chat", "level": "connect"}));
    assert_eq!((r["ok"].as_bool(), r["steps"][0]["ok"].as_bool(), r["steps"][1]["ok"].as_bool()), (Some(false), Some(true), Some(false)));
    c.turn(&t, "a", "x");
    assert!(error_of(&c.until("turn.completed")).contains("연결할 수 없습니다"));
}

#[test]
fn compaction_inside_a_long_tool_turn() {
    // 도구 결과가 계속 쌓이는 한 턴 안에서 여러 번 압축돼도 기록의 짝이 맞고 요청 원문이 남아야 한다
    let fake = Fake::start(|n, q, s| {
        sse_head(s);
        let text = |t: &str| json!([{"type": "message", "content": [{"type": "output_text", "text": t}]}]);
        let it = if q.body["tools"].is_null() {
            text("요약본")
        } else if n < 25 {
            json!([fcall(&format!("c{n}"), "read_file", &json!({"path": "big.txt", "offset": n + 1, "limit": 100}).to_string())])
        } else {
            text("끝")
        };
        // 사용량을 주지 않는 서버
        frame(s, json!({"type": "response.completed", "response": {"output": it}}));
    });
    let (h, mut c, t) = begin(&fake, "responses");
    std::fs::write(h.proj().join("big.txt"), "가나다라마바사 아자차카타파하 0123456789\n".repeat(300)).unwrap();
    let mut d = openai_doc(fake.port, "responses", Some("gw-key"));
    d["models"][0]["thinking"] = json!([{"id": "off", "params": {"reasoning_effort": "none"}}, {"id": "low"}]);
    d["profiles"][0]["settings"]["context_per_slot"] = json!(12000);
    d["profiles"][0]["max_output_tokens"] = json!(1000);
    d["profiles"][0]["compact_at"] = json!(9000);
    c.apply(d);
    c.turn(&t, "a", "이 요청의 원문은 사라지면 안 된다");
    let ev = c.until("turn.completed");
    assert_eq!(ev.last().unwrap()["data"]["status"], "completed", "{:?}", ev.last());
    assert!(ev.iter().filter(|e| e["type"] == "context.compacted").count() >= 2);
    assert_gapless(&ev, 1);
    for q in fake.reqs.lock().unwrap().iter() {
        let i = q.body["input"].as_array().unwrap();
        assert!(q.body.to_string().len() / 3 < 12000, "컨텍스트 한도를 넘는 요청: {}", q.body.to_string().len());
        if q.body["tools"].is_null() {
            assert_eq!(q.body["reasoning_effort"], "none", "요약에 생각을 켬: {}", q.body);
            continue;
        }
        let first = i[0].to_string();
        assert!(!first.contains("요약본") || (first.find("이 요청의 원문은") < first.find("요약본") && first.contains("do not repeat it")), "{first}");
        assert!(i[0]["role"] == "user" && i.iter().any(|x| x.to_string().contains("이 요청의 원문은")), "요청 원문이 사라짐");
        for (k, x) in i.iter().enumerate() {
            if x["type"] == "function_call" {
                assert_eq!(i[k + 1]["call_id"], x["call_id"], "짝 없는 도구 호출");
            }
            if x["type"] == "function_call_output" {
                assert_eq!(i[k - 1]["call_id"], x["call_id"], "짝 없는 도구 결과");
            }
        }
    }
}
