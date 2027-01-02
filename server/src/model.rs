//! 모델 호출 공통 형식. 대화 기록은 Responses API 의 input 항목 형식으로 다룬다.
use crate::config::Sampling;
use serde_json::{json, Map, Value};
use std::time::Duration;
use tokio::sync::mpsc;

#[derive(Clone)]
pub enum Endpoint {
    Mock(Map<String, Value>),
    Http(HttpEndpoint),
}

#[derive(Clone)]
pub struct HttpEndpoint {
    pub base_url: String,
    pub chat: bool,
    pub auth: Option<String>,
    pub connect_timeout: Duration,
    pub idle_timeout: Duration,
}

#[derive(Clone, Copy, PartialEq)]
pub enum Purpose {
    Turn,
    Compact,
    Test,
}

pub struct ModelRequest {
    pub model: String,
    pub instructions: String,
    pub input: Vec<Value>,
    pub tools: Vec<Value>,
    pub effort: String,
    pub reasoning: bool,
    pub max_output_tokens: u64,
    pub sampling: Sampling,
    pub params: Map<String, Value>,
    pub purpose: Purpose,
}

#[derive(Debug, PartialEq)]
pub enum ModelEvent {
    Text(String),
    Reasoning(String),
    ToolCall { call_id: String, name: String, arguments: String },
    Usage { input: u64, output: u64 },
}

#[derive(Debug, PartialEq)]
pub enum Finish {
    Stop,
    Length,
}

#[derive(Debug)]
pub struct ModelError {
    /// 아무 출력도 받기 전의 일시적 실패라 다시 시도해도 되는가
    pub retryable: bool,
    /// 엔진이 바빠서 거절했다. 더 오래 기다려 볼 만하다
    pub busy: bool,
    pub message: String,
}
impl ModelError {
    pub fn fatal(m: impl Into<String>) -> Self {
        Self { retryable: false, busy: false, message: m.into() }
    }
    pub fn retry(m: impl Into<String>) -> Self {
        Self { retryable: true, busy: false, message: m.into() }
    }
    pub fn busy(m: impl Into<String>) -> Self {
        Self { retryable: true, busy: true, message: m.into() }
    }
}

pub type Tx = mpsc::Sender<ModelEvent>;

pub async fn run(ep: &Endpoint, req: &ModelRequest, tx: Tx) -> Result<Finish, ModelError> {
    match ep {
        Endpoint::Mock(s) => crate::mock::run(s, req, tx).await,
        Endpoint::Http(h) => crate::http_model::run(h, req, tx).await,
    }
}

pub fn user(text: &str) -> Value {
    json!({"type":"message","role":"user","content":[{"type":"input_text","text":text}]})
}
pub fn assistant(text: &str) -> Value {
    json!({"type":"message","role":"assistant","content":[{"type":"output_text","text":text}]})
}
pub fn call(call_id: &str, name: &str, arguments: &str) -> Value {
    json!({"type":"function_call","call_id":call_id,"name":name,"arguments":arguments})
}
pub fn call_output(call_id: &str, output: &str) -> Value {
    json!({"type":"function_call_output","call_id":call_id,"output":output})
}

pub fn is_image(item: &Value) -> bool {
    item["content"].as_array().is_some_and(|a| a.iter().any(|c| c["type"] == "input_image"))
}
/// 대화 기록에는 경로만 남기고 모델에 보낼 때 그림을 붙인다
pub fn image(path: &str) -> Value {
    json!({"type":"message","role":"user","content":[{"type":"input_text","text":format!("[Image: {path}]")},{"type":"input_image","path":path}]})
}

pub fn message_text(item: &Value) -> String {
    match &item["content"] {
        Value::String(s) => s.clone(),
        Value::Array(a) => a.iter().filter_map(|c| c["text"].as_str()).collect::<Vec<_>>().join(""),
        _ => String::new(),
    }
}

/// 토크나이저가 없으므로 바이트 수로 넉넉히 추정한다.
pub fn estimate_tokens(bytes: usize) -> u64 {
    (bytes as u64).div_ceil(3)
}
pub fn item_tokens(item: &Value) -> u64 {
    let n = match item["type"].as_str() {
        Some("function_call") => item["arguments"].as_str().map_or(0, str::len) + item["name"].as_str().map_or(0, str::len),
        Some("function_call_output") => item["output"].as_str().map_or(0, str::len),
        _ => message_text(item).len(),
    };
    estimate_tokens(n) + if is_image(item) { 1500 } else { 8 }
}

/// 중단 등으로 결과가 없는 도구 호출에 결과를 채우고, 짝 없는 결과를 뺀다.
pub fn normalize(items: Vec<Value>) -> Vec<Value> {
    let mut out: Vec<Value> = vec![];
    let mut open: Option<String> = None;
    let close = |out: &mut Vec<Value>, open: &mut Option<String>| {
        if let Some(id) = open.take() {
            out.push(call_output(&id, "실행이 중단되어 결과가 없습니다"));
        }
    };
    for i in items {
        match i["type"].as_str() {
            Some("function_call") => {
                close(&mut out, &mut open);
                open = i["call_id"].as_str().map(String::from);
                out.push(i);
            }
            Some("function_call_output") => {
                if open.is_some() && open.as_deref() == i["call_id"].as_str() {
                    open = None;
                    out.push(i);
                }
            }
            _ => {
                close(&mut out, &mut open);
                out.push(i);
            }
        }
    }
    close(&mut out, &mut open);
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn normalize_fills_missing_outputs() {
        let v = normalize(vec![user("a"), call("1", "x", "{}"), user("b"), call_output("9", "고아"), call("2", "x", "{}"), call_output("2", "ok")]);
        let t: Vec<_> = v.iter().map(|i| i["type"].as_str().unwrap()).collect();
        assert_eq!(t, ["message", "function_call", "function_call_output", "message", "function_call", "function_call_output"]);
        assert_eq!(v[2]["call_id"], "1");
    }
}
