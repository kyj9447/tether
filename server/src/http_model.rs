//! OpenAI 호환 HTTP 호출. Responses 와 Chat Completions 의 SSE 스트림을 같은 이벤트로 바꾼다.
use crate::model::*;
use crate::util::clip;
use futures_util::StreamExt;
use reqwest::header::{ACCEPT, AUTHORIZATION, CONTENT_TYPE};
use serde_json::{json, Value};
use std::collections::{BTreeMap, HashSet};

const MAX_FRAME: usize = 16 * 1024 * 1024;
const EFFORTS: [&str; 7] = ["none", "minimal", "low", "medium", "high", "xhigh", "max"];

/// 줄 단위 SSE 해석기. 청크가 문자나 줄 중간에서 끊겨도 된다.
#[derive(Default)]
pub struct Sse {
    buf: Vec<u8>,
    event: String,
    data: Vec<String>,
}
impl Sse {
    pub fn push(&mut self, chunk: &[u8]) -> Result<Vec<(String, String)>, String> {
        self.buf.extend_from_slice(chunk);
        let mut out = vec![];
        let mut start = 0;
        while let Some(n) = self.buf[start..].iter().position(|b| *b == b'\n') {
            let mut line = &self.buf[start..start + n];
            start += n + 1;
            if let [r @ .., b'\r'] = line {
                line = r;
            }
            let line = std::str::from_utf8(line).map_err(|_| "UTF-8 이 아닌 스트림입니다")?;
            if line.is_empty() {
                if !self.data.is_empty() || !self.event.is_empty() {
                    out.push((std::mem::take(&mut self.event), std::mem::take(&mut self.data).join("\n")));
                }
            } else if let Some((k, v)) = line.split_once(':') {
                let v = v.strip_prefix(' ').unwrap_or(v);
                match k {
                    "event" => self.event = v.into(),
                    "data" => self.data.push(v.into()),
                    _ => {} // 주석, id, retry
                }
            } else if !matches!(line, "event" | "data" | "id" | "retry") {
                return Err("잘못된 SSE 줄입니다".into());
            }
        }
        self.buf.drain(..start);
        if self.buf.len() + self.data.iter().map(String::len).sum::<usize>() > MAX_FRAME {
            return Err("SSE 프레임이 너무 큽니다".into());
        }
        Ok(out)
    }
}

pub fn client(ep: &HttpEndpoint) -> Result<reqwest::Client, ModelError> {
    reqwest::Client::builder()
        .no_proxy()
        // 인증 헤더가 다른 곳으로 새지 않게 리다이렉트를 따르지 않는다
        .redirect(reqwest::redirect::Policy::none())
        .connect_timeout(ep.connect_timeout)
        .read_timeout(ep.idle_timeout)
        .build()
        .map_err(|e| ModelError::fatal(format!("HTTP 클라이언트 오류: {e}")))
}

pub fn describe(e: &reqwest::Error) -> String {
    if e.is_connect() {
        "백엔드에 연결할 수 없습니다".into()
    } else if e.is_timeout() {
        "백엔드 응답 시간이 초과됐습니다".into()
    } else {
        "백엔드와 통신하지 못했습니다".into()
    }
}

fn responses_body(r: &ModelRequest) -> Value {
    let mut b = json!({"model": r.model, "instructions": r.instructions, "input": r.input, "stream": true, "max_output_tokens": r.max_output_tokens});
    if !r.tools.is_empty() {
        b["tools"] = json!(r.tools);
        b["tool_choice"] = json!("auto");
    }
    if r.reasoning && EFFORTS.contains(&r.effort.as_str()) {
        b["reasoning"] = json!({"effort": r.effort});
    }
    b
}

fn chat_body(r: &ModelRequest) -> Value {
    let mut msgs = vec![];
    if !r.instructions.is_empty() {
        msgs.push(json!({"role": "system", "content": r.instructions}));
    }
    for i in &r.input {
        match i["type"].as_str() {
            Some("function_call") => {
                let tc = json!({"id": i["call_id"], "type": "function", "function": {"name": i["name"], "arguments": i["arguments"]}});
                match msgs.last_mut() {
                    // 같은 응답의 본문과 도구 호출은 한 메시지다
                    Some(m) if m["role"] == "assistant" && m["tool_calls"].is_null() => m["tool_calls"] = json!([tc]),
                    _ => msgs.push(json!({"role": "assistant", "content": null, "tool_calls": [tc]})),
                }
            }
            Some("function_call_output") => msgs.push(json!({"role": "tool", "tool_call_id": i["call_id"], "content": i["output"]})),
            _ if is_image(i) => {
                let parts = i["content"].as_array().into_iter().flatten().filter_map(|c| match c["type"].as_str() {
                    Some("input_image") => c["image_url"].as_str().map(|u| json!({"type": "image_url", "image_url": {"url": u}})),
                    _ => Some(json!({"type": "text", "text": c["text"]})),
                });
                msgs.push(json!({"role": i["role"], "content": parts.collect::<Vec<_>>()}))
            }
            _ => msgs.push(json!({"role": i["role"], "content": message_text(i)})),
        }
    }
    let mut b = json!({"model": r.model, "messages": msgs, "stream": true, "stream_options": {"include_usage": true}, "max_tokens": r.max_output_tokens});
    if !r.tools.is_empty() {
        b["tools"] = r
            .tools
            .iter()
            .map(|t| json!({"type": "function", "function": {"name": t["name"], "description": t["description"], "parameters": t["parameters"]}}))
            .collect();
        b["tool_choice"] = json!("auto");
    }
    if r.reasoning && EFFORTS.contains(&r.effort.as_str()) {
        b["reasoning_effort"] = json!(r.effort);
    }
    b
}

pub fn body(chat: bool, r: &ModelRequest) -> Value {
    let mut b = if chat { chat_body(r) } else { responses_body(r) };
    if let Some(t) = r.sampling.temperature {
        b["temperature"] = json!(t);
    }
    if let Some(t) = r.sampling.top_p {
        b["top_p"] = json!(t);
    }
    for (k, v) in &r.params {
        if crate::config::RESERVED_PARAMS.contains(&k.as_str()) {
            continue;
        }
        if v.is_null() {
            b.as_object_mut().map(|o| o.remove(k)); // null 은 기본 항목을 빼라는 뜻
        } else {
            b[k.as_str()] = v.clone();
        }
    }
    b
}

fn error_text(v: &Value) -> String {
    for p in ["/response/error/message", "/error/message", "/message", "/error", "/detail"] {
        if let Some(s) = v.pointer(p).and_then(Value::as_str) {
            return clip(s, 1000).to_string();
        }
    }
    "알 수 없는 오류".into()
}

pub async fn run(ep: &HttpEndpoint, req: &ModelRequest, tx: Tx) -> Result<Finish, ModelError> {
    let url = format!("{}/{}", ep.base_url.trim_end_matches('/'), if ep.chat { "chat/completions" } else { "responses" });
    let mut rb = client(ep)?.post(&url).header(CONTENT_TYPE, "application/json").header(ACCEPT, "text/event-stream").body(body(ep.chat, req).to_string());
    if let Some(a) = &ep.auth {
        rb = rb.header(AUTHORIZATION, format!("Bearer {a}"));
    }
    // read_timeout 은 응답 머리말을 기다리는 시간에도 적용된다
    let resp = rb.send().await.map_err(|e| if e.is_connect() { ModelError::retry(describe(&e)) } else { ModelError::fatal(describe(&e)) })?;
    let status = resp.status();
    let mut stream = resp.bytes_stream();
    if !status.is_success() {
        let mut b = vec![];
        while let Some(Ok(c)) = stream.next().await {
            b.extend_from_slice(&c);
            if b.len() > 16384 {
                break;
            }
        }
        let detail = serde_json::from_slice(&b).map(|v| error_text(&v)).unwrap_or_else(|_| clip(&String::from_utf8_lossy(&b), 500).to_string());
        let m = match status.as_u16() {
            401 | 403 => format!("백엔드 인증에 실패했습니다 (HTTP {status}): {detail}"),
            _ => format!("백엔드 오류 (HTTP {status}): {detail}"),
        };
        return Err(match status.as_u16() {
            429 | 503 => ModelError::busy(m),
            502 | 504 => ModelError::retry(m),
            _ => ModelError::fatal(m),
        });
    }
    let mut sse = Sse::default();
    let mut p: Box<dyn Protocol> = if ep.chat { Box::<Chat>::default() } else { Box::<Responses>::default() };
    while let Some(chunk) = stream.next().await {
        let chunk = match chunk {
            Ok(c) => c,
            Err(e) if e.is_timeout() => return Err(ModelError::fatal(describe(&e))),
            Err(_) => break, // 본문 도중 끊김: 아래에서 완료 여부로 판단
        };
        for (event, data) in sse.push(&chunk).map_err(ModelError::fatal)? {
            if event == "ping" || data.is_empty() {
                continue;
            }
            let mut out = vec![];
            let fin = p.frame(&event, &data, &mut out)?;
            for e in out {
                tx.send(e).await.map_err(|_| ModelError::fatal("중단됨"))?;
            }
            if let Some(f) = fin {
                return Ok(f);
            }
        }
    }
    let mut out = vec![];
    match p.eof(&mut out) {
        Some(f) => {
            for e in out {
                let _ = tx.send(e).await;
            }
            Ok(f)
        }
        None => Err(ModelError::fatal("모델 스트림이 중간에 끊겼습니다")),
    }
}

trait Protocol: Send {
    fn frame(&mut self, event: &str, data: &str, out: &mut Vec<ModelEvent>) -> Result<Option<Finish>, ModelError>;
    /// 스트림이 끝났을 때 이미 완료된 상태였으면 Some
    fn eof(&mut self, out: &mut Vec<ModelEvent>) -> Option<Finish>;
}

fn parse(data: &str) -> Result<Value, ModelError> {
    match serde_json::from_str::<Value>(data) {
        Ok(v) if v.is_object() => Ok(v),
        _ => Err(ModelError::fatal("모델이 잘못된 스트림 데이터를 보냈습니다")),
    }
}

fn usage(u: &Value, a: &str, b: &str, out: &mut Vec<ModelEvent>) {
    if let (Some(i), Some(o)) = (u[a].as_u64(), u[b].as_u64()) {
        out.push(ModelEvent::Usage { input: i, output: o });
    }
}

#[derive(Default)]
struct Responses {
    /// delta 로 이미 본문을 보낸 output 항목
    streamed: HashSet<String>,
    calls: HashSet<String>,
    any_text: bool,
}

impl Responses {
    fn item(&mut self, key: String, it: &Value, out: &mut Vec<ModelEvent>) -> Result<(), ModelError> {
        match it["type"].as_str() {
            Some("function_call") => {
                let name = it["name"].as_str().unwrap_or("").to_string();
                let args = it["arguments"].as_str().unwrap_or("").to_string();
                let id = it["call_id"].as_str().or(it["id"].as_str()).unwrap_or("").to_string();
                if name.is_empty() || id.is_empty() {
                    return Err(ModelError::fatal("모델의 도구 호출 형식이 잘못됐습니다"));
                }
                if self.calls.insert(id.clone()) {
                    out.push(ModelEvent::ToolCall { call_id: id, name, arguments: args });
                }
            }
            Some("message") if self.streamed.insert(key) => {
                let t = message_text(it);
                if !t.is_empty() {
                    self.any_text = true;
                    out.push(ModelEvent::Text(t));
                }
            }
            _ => {}
        }
        Ok(())
    }
}

impl Protocol for Responses {
    fn frame(&mut self, event: &str, data: &str, out: &mut Vec<ModelEvent>) -> Result<Option<Finish>, ModelError> {
        if data.trim() == "[DONE]" {
            return Ok(None);
        }
        let v = parse(data)?;
        let key = format!("{}", v["output_index"]);
        let delta = || v["delta"].as_str().unwrap_or("").to_string();
        match v["type"].as_str().unwrap_or(event) {
            "response.output_text.delta" | "response.refusal.delta" => {
                self.streamed.insert(key);
                self.any_text = true;
                out.push(ModelEvent::Text(delta()));
            }
            "response.reasoning_text.delta" | "response.reasoning_summary_text.delta" => {
                out.push(ModelEvent::Reasoning(delta()));
            }
            "response.output_item.done" => self.item(key, &v["item"], out)?,
            t @ ("response.completed" | "response.incomplete") => {
                let r = &v["response"];
                for (i, it) in r["output"].as_array().into_iter().flatten().enumerate() {
                    if it["type"] == "message" && self.any_text {
                        continue; // 이미 흘려보낸 본문
                    }
                    self.item(format!("final-{i}"), it, out)?;
                }
                usage(&r["usage"], "input_tokens", "output_tokens", out);
                if t == "response.completed" {
                    return Ok(Some(Finish::Stop));
                }
                return match r["incomplete_details"]["reason"].as_str() {
                    None | Some("max_output_tokens") => Ok(Some(Finish::Length)),
                    Some(x) => Err(ModelError::fatal(format!("모델 응답이 완료되지 않았습니다: {}", clip(x, 200)))),
                };
            }
            "response.failed" | "error" => return Err(ModelError::fatal(format!("모델 오류: {}", error_text(&v)))),
            _ => {}
        }
        Ok(None)
    }
    fn eof(&mut self, _: &mut Vec<ModelEvent>) -> Option<Finish> {
        None
    }
}

#[derive(Default)]
struct Chat {
    calls: BTreeMap<u64, (String, String, String)>,
    finish: Option<Finish>,
}

impl Chat {
    fn flush(&mut self, out: &mut Vec<ModelEvent>) {
        for (_, (id, name, arguments)) in std::mem::take(&mut self.calls) {
            let call_id = if id.is_empty() { format!("call_{}", uuid::Uuid::new_v4().simple()) } else { id };
            out.push(ModelEvent::ToolCall { call_id, name, arguments });
        }
    }
}

impl Protocol for Chat {
    fn frame(&mut self, _: &str, data: &str, out: &mut Vec<ModelEvent>) -> Result<Option<Finish>, ModelError> {
        if data.trim() == "[DONE]" {
            self.flush(out);
            return Ok(Some(self.finish.take().unwrap_or(Finish::Stop)));
        }
        let v = parse(data)?;
        if !v["error"].is_null() {
            return Err(ModelError::fatal(format!("모델 오류: {}", error_text(&v))));
        }
        usage(&v["usage"], "prompt_tokens", "completion_tokens", out);
        let c = &v["choices"][0];
        let d = &c["delta"];
        for k in ["reasoning_content", "reasoning"] {
            if let Some(s) = d[k].as_str().filter(|s| !s.is_empty()) {
                out.push(ModelEvent::Reasoning(s.into()));
                break;
            }
        }
        if let Some(s) = d["content"].as_str().filter(|s| !s.is_empty()) {
            out.push(ModelEvent::Text(s.into()));
        }
        for (n, t) in d["tool_calls"].as_array().into_iter().flatten().enumerate() {
            let e = self.calls.entry(t["index"].as_u64().unwrap_or(n as u64)).or_default();
            if let Some(s) = t["id"].as_str().filter(|s| !s.is_empty()) {
                e.0 = s.into();
            }
            if let Some(s) = t["function"]["name"].as_str() {
                e.1.push_str(s);
            }
            if let Some(s) = t["function"]["arguments"].as_str() {
                e.2.push_str(s);
            }
        }
        if let Some(f) = c["finish_reason"].as_str() {
            self.finish = Some(if f == "length" { Finish::Length } else { Finish::Stop });
        }
        Ok(None)
    }
    fn eof(&mut self, out: &mut Vec<ModelEvent>) -> Option<Finish> {
        let f = self.finish.take()?; // [DONE] 없이 끝내는 서버
        self.flush(out);
        Some(f)
    }
}

/// 연결 시험. 404 등도 서버가 응답했다는 뜻이므로 상태 코드만 돌려준다.
pub async fn ping(ep: &HttpEndpoint) -> Result<u16, String> {
    let c = client(ep).map_err(|e| e.message)?;
    let mut rb = c.get(format!("{}/models", ep.base_url.trim_end_matches('/'))).timeout(ep.connect_timeout * 2);
    if let Some(a) = &ep.auth {
        rb = rb.header(AUTHORIZATION, format!("Bearer {a}"));
    }
    rb.send().await.map(|r| r.status().as_u16()).map_err(|e| describe(&e))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sse_split_anywhere() {
        let raw = "event: ping\ndata: {}\n\n: 주석\r\nevent: a\r\ndata: {\"가\":\r\ndata: 1}\r\n\r\n".as_bytes();
        for n in 1..raw.len() {
            let mut s = Sse::default();
            let mut v = vec![];
            for c in raw.chunks(n) {
                v.extend(s.push(c).unwrap());
            }
            assert_eq!(v, [("ping".to_string(), "{}".to_string()), ("a".into(), "{\"가\":\n1}".into())]);
        }
        assert!(Sse::default().push(b"garbage line\n").is_err());
    }

    fn req() -> ModelRequest {
        ModelRequest {
            model: "m".into(),
            instructions: "i".into(),
            input: vec![user("u"), assistant("a"), call("c1", "shell", "{}"), call_output("c1", "o"), call("c2", "shell", "{}"), call_output("c2", "o")],
            tools: vec![json!({"type":"function","name":"shell","description":"d","parameters":{}})],
            effort: "low".into(),
            reasoning: true,
            max_output_tokens: 10,
            sampling: Default::default(),
            params: serde_json::from_value(json!({"model":"바꾸기 금지","reasoning":{"effort":"high"}})).unwrap(),
            purpose: Purpose::Turn,
        }
    }

    #[test]
    fn responses_body_only_uses_forwarded_fields() {
        let b = body(false, &req());
        let allowed = ["model", "instructions", "input", "tools", "tool_choice", "stream", "text", "reasoning", "max_output_tokens"];
        for k in b.as_object().unwrap().keys() {
            assert!(allowed.contains(&k.as_str()), "{k}");
        }
        assert_eq!(b["model"], "m");
        assert_eq!(b["reasoning"]["effort"], "high");
        assert_eq!(b["input"][3], json!({"type":"function_call_output","call_id":"c1","output":"o"}));
    }

    #[test]
    fn chat_body_pairs_calls() {
        let b = body(true, &req());
        let roles: Vec<_> = b["messages"].as_array().unwrap().iter().map(|m| m["role"].as_str().unwrap()).collect();
        assert_eq!(roles, ["system", "user", "assistant", "tool", "assistant", "tool"]);
        assert_eq!(b["messages"][2]["content"], "a");
        assert_eq!(b["messages"][2]["tool_calls"][0]["id"], "c1");
    }
}
