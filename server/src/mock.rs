//! 가짜 모델. 대화 기록만 보고 다음 행동을 정하므로 상태가 없다.
use crate::config::{int, text};
use crate::model::*;
use serde_json::{json, Map, Value};
use std::time::Duration;

struct Out<'a> {
    tx: &'a Tx,
    delay: Duration,
    n: u64,
}
impl Out<'_> {
    async fn send(&mut self, e: ModelEvent) -> Result<(), ModelError> {
        self.n += 1;
        self.tx.send(e).await.map_err(|_| ModelError::fatal("중단됨"))?;
        if !self.delay.is_zero() {
            tokio::time::sleep(self.delay).await;
        }
        Ok(())
    }
    /// 공백 단위로 쪼개 토큰처럼 흘려보낸다
    async fn say(&mut self, s: &str) -> Result<(), ModelError> {
        for w in s.split_inclusive([' ', '\n']) {
            self.send(ModelEvent::Text(w.into())).await?;
        }
        Ok(())
    }
    async fn call(&mut self, name: &str, args: Value) -> Result<(), ModelError> {
        let call_id = format!("call_{}", uuid::Uuid::new_v4().simple());
        self.send(ModelEvent::ToolCall { call_id, name: name.into(), arguments: args.to_string() }).await
    }
}

const MARKDOWN: &str = "# 마크다운 예시\n\n**굵게**, *기울임*, `코드`, [링크](https://example.com)\n\n- 첫째\n- 둘째\n  1. 안쪽 하나\n  2. 안쪽 둘\n\n> 인용문입니다.\n\n```rust\nfn main() {\n    println!(\"안녕하세요\");\n}\n```\n\n| 항목 | 값 |\n|---|---:|\n| 토큰 | 1,024 |\n| 속도 | 35.2 |\n\n---\n끝.\n";

pub async fn run(s: &Map<String, Value>, req: &ModelRequest, tx: Tx) -> Result<Finish, ModelError> {
    let mut o = Out { tx: &tx, delay: Duration::from_millis(int(s, "token_delay_ms").max(0) as u64), n: 0 };
    let input_tokens: u64 = req.input.iter().map(item_tokens).sum::<u64>() + estimate_tokens(req.instructions.len());
    let last_user = req.input.iter().rposition(|i| i["role"] == "user").unwrap_or(0);
    let prompt = req.input.get(last_user).map(message_text).unwrap_or_default();
    // 마지막 사용자 메시지 이후 끝난 도구 호출의 결과
    let results: Vec<&str> =
        req.input[last_user.min(req.input.len())..].iter().filter(|i| i["type"] == "function_call_output").filter_map(|i| i["output"].as_str()).collect();

    // 모델 이름을 시나리오 이름으로 쓰면 백엔드 설정보다 우선한다
    let scenario =
        if crate::adapters::MOCK_SCENARIOS.contains(&req.model.as_str()) { req.model.as_str() } else { text(s, "scenario") };

    match req.purpose {
        Purpose::Compact => {
            o.say(&format!("가짜 요약: 이전 대화 {input_tokens}토큰을 줄였습니다.")).await?;
        }
        Purpose::Test => o.say("OK").await?,
        Purpose::Turn => {
            if req.reasoning {
                for w in ["요청을 ", "살펴보고 ", "있습니다."] {
                    o.send(ModelEvent::Reasoning(w.into())).await?;
                }
            }
            let tools = !req.tools.is_empty();
            match scenario {
                "markdown" => o.say(MARKDOWN).await?,
                "tool_read" if tools => match results.len() {
                    0 => o.call("list_files", json!({"path": "."})).await?,
                    1 => match results[0].lines().map(str::trim).find(|l| !l.is_empty() && !l.ends_with('/') && !l.starts_with('(')) {
                        Some(p) => {
                            o.say("파일을 읽어 보겠습니다.").await?;
                            o.call("read_file", json!({"path": p})).await?
                        }
                        None => o.say("프로젝트에 읽을 파일이 없습니다.").await?,
                    },
                    _ => o.say("파일 목록과 내용을 확인했습니다.").await?,
                },
                "tool_shell" if tools => match results.first() {
                    None => {
                        o.say("명령을 실행하겠습니다.").await?;
                        o.call("shell", json!({"command": text(s, "shell_command")})).await?
                    }
                    Some(r) => o.say(&format!("실행 결과:\n\n```\n{}\n```\n", crate::util::clip(r, 500).trim_end())).await?,
                },
                "tool_edit" if tools => match results.len() {
                    0 => o.call("write_file", json!({"path": "tether-mock.txt", "content": "첫째 줄\n둘째 줄\n셋째 줄\n"})).await?,
                    1 => o.call("edit_file", json!({"path": "tether-mock.txt", "old_string": "둘째 줄", "new_string": "바뀐 줄"})).await?,
                    _ => o.say("파일 쓰기와 편집 시험을 마쳤습니다.").await?,
                },
                "long" => {
                    for i in 1..=int(s, "long_tokens") {
                        let end = if i % 12 == 0 { "\n" } else { " " };
                        o.send(ModelEvent::Text(format!("토큰{i}{end}"))).await?;
                    }
                }
                "think_only" => o.send(ModelEvent::Reasoning("생각에 적은 답".into())).await?,
                "error" => {
                    o.say("처리하던 중 ").await?;
                    return Err(ModelError::fatal("가짜 모델 오류입니다"));
                }
                "disconnect" => {
                    o.say("여기까지 보내다가 연결이 ").await?;
                    return Err(ModelError::fatal("모델 스트림이 중간에 끊겼습니다"));
                }
                _ => o.say(&format!("받은 메시지: {prompt}")).await?,
            }
        }
    }
    let output = o.n;
    let _ = tx.send(ModelEvent::Usage { input: input_tokens, output }).await;
    Ok(Finish::Stop)
}
