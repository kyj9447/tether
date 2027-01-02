//! 대화형 터미널 클라이언트: 연결 → 워크스페이스 → 세션. 앱과 같은 프로토콜을 쓴다.
mod chat;
pub mod connections;
mod settings;
mod ui;

use crate::cli::{bad, CliError, Client, Res};
use crate::util::*;
use connections::{Book, Connection};
use serde_json::{json, Value};
use std::time::Duration;
use ui::{one, Ui};

/// 끊기면 다시 잇는 접속. 서버가 업데이트로 재시작해도 보던 곳부터 이어진다.
struct Link {
    c: Client,
    /// 보고 있는 세션과 마지막으로 처리한 seq
    sub: Option<(String, i64)>,
}

impl Link {
    async fn open() -> Res<Self> {
        let mut c = Client::open(true, None).await?;
        c.call("system.hello", json!({"client": "tether-cli", "client_version": VERSION, "protocol": PROTOCOL})).await?;
        Ok(Self { c, sub: None })
    }
    async fn reopen(&mut self) -> Res<()> {
        let end = tokio::time::Instant::now() + Duration::from_secs(90);
        loop {
            let r = async {
                let mut l = Link::open().await?;
                if let Some((t, seq)) = &self.sub {
                    l.c.call("events.subscribe", json!({"thread_id": t, "after_seq": seq})).await?;
                }
                Ok::<_, CliError>(l.c)
            };
            match r.await {
                Ok(c) => {
                    self.c = c;
                    return Ok(());
                }
                Err(CliError::Rpc(e)) if e["data"]["kind"] != "busy" => return Err(CliError::Rpc(e)),
                Err(e) if tokio::time::Instant::now() > end => return Err(e),
                Err(_) => tokio::time::sleep(Duration::from_secs(1)).await,
            }
        }
    }
    async fn call(&mut self, m: &str, p: Value) -> Res<Value> {
        match self.c.call(m, p.clone()).await {
            Err(CliError::Other(e)) => {
                self.reopen().await?;
                // 두 번 실행돼도 결과가 같은 것만 다시 보낸다
                let read = [".list", ".get", ".status", ".files", ".search", ".info", ".monitor", ".validate"].iter().any(|x| m.ends_with(x));
                if read || ["turn.start", "events.subscribe"].contains(&m) {
                    return self.c.call(m, p).await;
                }
                bad(format!("{e}. 다시 연결했으니 결과를 확인하세요"))
            }
            r => r,
        }
    }
}

fn why(e: &CliError) -> String {
    match e {
        CliError::Rpc(e) => {
            let mut s = ui::clean(e["message"].as_str().unwrap_or("알 수 없는 오류"));
            for i in items(&e["data"]["issues"]) {
                s += &format!("\n  {}", ui::clean(i["message"].as_str().unwrap_or("")));
            }
            s
        }
        CliError::Other(e) => e.clone(),
        CliError::NotRunning => "데몬이 실행 중이 아닙니다".into(),
    }
}
fn items(v: &Value) -> impl Iterator<Item = &Value> {
    v.as_array().into_iter().flatten()
}
fn text<'a>(v: &'a Value, k: &str) -> &'a str {
    v[k].as_str().unwrap_or("")
}

impl Ui {
    /// 실패하면 이유를 보여 주고 None
    fn ok<T>(&mut self, r: Res<T>) -> Option<T> {
        match r {
            Ok(v) => Some(v),
            Err(e) => {
                let s = self.paint("31", &format!("오류: {}", why(&e)));
                self.out(s);
                None
            }
        }
    }
    fn list<'a>(&mut self, rows: impl IntoIterator<Item = &'a String>) {
        for (i, r) in rows.into_iter().enumerate() {
            self.out(format!("  {}. {r}", i + 1));
        }
    }
    /// "3" 또는 "d 3" 을 (명령, 0부터 센 번호)로 읽는다
    fn parse(&mut self, s: &str, n: usize) -> Option<(char, usize)> {
        let (c, r) = match s.chars().next() {
            Some(c) if c.is_ascii_alphabetic() => (c, s[1..].trim()),
            _ => ('\0', s),
        };
        match r.parse::<usize>() {
            Ok(i) if (1..=n).contains(&i) => Some((c, i - 1)),
            _ => {
                self.out("번호를 확인하세요");
                None
            }
        }
    }
}

enum Go {
    Back,
    Quit,
}

pub async fn run(name: Option<&str>) -> Res<()> {
    let mut ui = Ui::new();
    let mut name = name.map(String::from);
    let mut first = true;
    loop {
        let b = connections::load()?;
        let pick = match name.take() {
            Some(n) => match b.find(&n) {
                Some(i) => Some(i),
                None => return bad(format!("없는 연결입니다: {n}")),
            },
            None if b.connections.is_empty() => {
                ui.head("연결 추가");
                if edit_connection(&mut ui, &b, None).await {
                    Some(0)
                } else {
                    return Ok(());
                }
            }
            // 고를 것이 없으면 바로 들어간다. 뒤로 가면 목록이 나온다
            None if first && b.connections.len() == 1 => Some(0),
            None => match choose(&mut ui, &b).await {
                Some(i) => i,
                None => return Ok(()),
            },
        };
        first = false;
        let Some(i) = pick else { continue };
        let b = connections::load()?;
        let Some(c) = b.connections.get(i).cloned() else { continue };
        if c.kind != "local" {
            ui.out(format!("이 버전에서 열 수 없는 종류의 연결입니다: {}", one(&c.kind, 40)));
            if !ui.tty {
                return bad("연결하지 못했습니다");
            }
            continue;
        }
        connections::edit(|b| {
            b.last = Some(c.name.clone());
            Ok(())
        })?;
        let mut l = Link::open().await?;
        match workspaces(&mut ui, &mut l, &c).await {
            Go::Quit => return Ok(()),
            Go::Back => {}
        }
    }
}

/// None: 끝냄, Some(None): 목록을 다시, Some(Some(i)): 고름
async fn choose(ui: &mut Ui, b: &Book) -> Option<Option<usize>> {
    let last = b.last.as_ref().and_then(|n| b.find(n)).unwrap_or(0);
    ui.head("연결");
    ui.list(&b.connections.iter().map(connections::line).collect::<Vec<_>>());
    ui.dim(&format!("Enter {}번 · n 추가 · e 번호 수정 · d 번호 삭제 · q 끝", last + 1));
    let s = ui.line("연결> ", "").await?;
    match s.as_str() {
        "" => return Some(Some(last)),
        "q" => return None,
        "n" => {
            edit_connection(ui, b, None).await;
            return Some(None);
        }
        _ => {}
    }
    match ui.parse(&s, b.connections.len()) {
        Some(('\0', i)) => return Some(Some(i)),
        Some(('e', i)) => {
            edit_connection(ui, b, Some(i)).await;
        }
        Some(('d', i)) => {
            let n = b.connections[i].name.clone();
            if ui.yes(&format!("연결 '{}' 삭제 (서버의 세션과 파일은 남음)", one(&n, 60))).await {
                let r = connections::edit(|b| {
                    if let Some(i) = b.find(&n) {
                        b.remove(i);
                    }
                    Ok(())
                });
                ui.ok(r);
            }
        }
        Some(_) => ui.out("없는 명령입니다"),
        None => {}
    }
    Some(None)
}

async fn edit_connection(ui: &mut Ui, b: &Book, at: Option<usize>) -> bool {
    let old = at.map(|i| b.connections[i].clone());
    let mut c = old.clone().unwrap_or(Connection { name: if b.connections.is_empty() { "이 서버".into() } else { String::new() }, kind: "local".into(), ..Default::default() });
    let some = |s: String| (!s.is_empty()).then_some(s);
    loop {
        // 터미널이 아니면 미리 채운 값을 고칠 수 없으므로 빈 줄은 그대로 둔다는 뜻이다
        let keep = |ui: &Ui, s: String, was: &str| if !ui.tty && s.is_empty() { was.to_string() } else { s };
        let Some(s) = ui.line("이름: ", &c.name).await else { return false };
        c.name = keep(ui, s, &c.name);
        let w = c.workspace.clone().unwrap_or_default();
        let Some(s) = ui.line("바로 열 워크스페이스 폴더 (선택): ", &w).await else { return false };
        c.workspace = some(keep(ui, s, &w));
        let w = c.profile.clone().unwrap_or_default();
        let Some(s) = ui.line("새 세션의 프로파일 별명 (선택): ", &w).await else { return false };
        c.profile = some(keep(ui, s, &w));
        if c.profile.is_some() {
            let w = c.thinking.clone().unwrap_or_default();
            let Some(s) = ui.line("새 세션의 thinking (선택): ", &w).await else { return false };
            c.thinking = some(keep(ui, s, &w));
        } else {
            c.thinking = None;
        }
        let r = connections::edit(|b| {
            let i = match &old {
                None => None,
                Some(o) => match b.find(&o.name) {
                    Some(i) => Some(i),
                    None => return bad("다른 곳에서 삭제한 연결입니다"),
                },
            };
            b.put(i, c.clone())
        });
        if ui.ok(r).is_some() {
            return true;
        }
        if !ui.tty {
            return false;
        }
    }
}

async fn workspaces(ui: &mut Ui, l: &mut Link, c: &Connection) -> Go {
    // 연결에 정해 둔 폴더가 있으면 바로 들어간다
    if let Some(w) = &c.workspace {
        let r = l.call("project.list", json!({})).await;
        let Some(v) = ui.ok(r) else { return Go::Back };
        let p = match items(&v["items"]).find(|p| p["path"] == **w) {
            Some(p) => Some(p.clone()),
            None => add_workspace(ui, l, Some(w)).await,
        };
        if let Some(p) = p {
            if let Go::Quit = sessions(ui, l, c, p).await {
                return Go::Quit;
            }
        }
    }
    loop {
        let r = l.call("project.list", json!({})).await;
        let Some(v) = ui.ok(r) else { return Go::Back };
        let ps: Vec<Value> = items(&v["items"]).cloned().collect();
        ui.head(&format!("{} › 워크스페이스", one(&c.name, 60)));
        ui.list(&ps.iter().map(|p| format!("{}  {}", one(text(p, "name"), 40), one(text(p, "path"), 200))).collect::<Vec<_>>());
        ui.dim("번호 열기 · n 추가 · e 번호 설정 · d 번호 목록에서 제거 · s 서버 설정 · b 뒤로 · q 끝");
        let Some(s) = ui.line("워크스페이스> ", "").await else { return Go::Back };
        match s.as_str() {
            "" => continue,
            "b" => return Go::Back,
            "q" => return Go::Quit,
            "s" => {
                settings::menu(ui, l).await;
                continue;
            }
            "n" => {
                if let Some(p) = add_workspace(ui, l, None).await {
                    if let Go::Quit = sessions(ui, l, c, p).await {
                        return Go::Quit;
                    }
                }
                continue;
            }
            _ => {}
        }
        match ui.parse(&s, ps.len()) {
            Some(('\0', i)) => {
                if let Go::Quit = sessions(ui, l, c, ps[i].clone()).await {
                    return Go::Quit;
                }
            }
            Some(('e', i)) => settings::workspace(ui, l, text(&ps[i], "id")).await,
            Some(('d', i)) => {
                if ui.yes(&format!("'{}' 의 세션 기록을 모두 삭제 (폴더의 파일은 남음)", one(text(&ps[i], "name"), 40))).await {
                    let r = l.call("project.delete", json!({"id": ps[i]["id"]})).await;
                    ui.ok(r);
                }
            }
            Some(_) => ui.out("없는 명령입니다"),
            None => {}
        }
    }
}

async fn add_workspace(ui: &mut Ui, l: &mut Link, path: Option<&str>) -> Option<Value> {
    let path = match path {
        Some(p) => {
            if !ui.yes(&format!("{} 을(를) 워크스페이스로 추가할까요?", one(p, 200))).await {
                return None;
            }
            p.to_string()
        }
        None => {
            let here = std::env::current_dir().ok().and_then(|p| p.to_str().map(String::from)).unwrap_or_default();
            let s = ui.line("폴더: ", &here).await?;
            let r = connections::absolute(if s.is_empty() { &here } else { &s });
            ui.ok(r)?
        }
    };
    let make = !std::path::Path::new(&path).exists();
    if make && !ui.yes("없는 폴더입니다. 만들까요?").await {
        return None;
    }
    let base = std::path::Path::new(&path).file_name().map(|s| s.to_string_lossy().into_owned()).unwrap_or_else(|| path.clone());
    let name = ui.line("이름: ", &base).await?;
    let policy = settings::policy(ui, "full").await?;
    let r = l.call("project.create", json!({"name": if name.is_empty() { base } else { name }, "path": path, "create_dir": make})).await;
    let p = ui.ok(r)?;
    let r = l.call("project.update", json!({"id": p["id"], "approval_policy": policy})).await;
    // 승인 방식을 못 바꿔도 워크스페이스는 더 조심스러운 기본값으로 만들어져 있다
    Some(ui.ok(r).unwrap_or(p))
}

async fn sessions(ui: &mut Ui, l: &mut Link, c: &Connection, p: Value) -> Go {
    let mut cursor = Value::Null;
    loop {
        let r = l.call("thread.list", json!({"project_id": p["id"], "archived": false, "limit": 20, "cursor": cursor})).await;
        let Some(v) = ui.ok(r) else { return Go::Back };
        let ts: Vec<Value> = items(&v["items"]).cloned().collect();
        ui.head(&format!("{} › {} › 세션", one(&c.name, 60), one(text(&p, "name"), 40)));
        let rows: Vec<String> = ts
            .iter()
            .map(|t| {
                let st = match text(t, "state") {
                    "running" => "  [작업 중]",
                    "waiting_approval" => "  [승인 대기]",
                    _ => "",
                };
                let title = one(text(t, "title"), 70);
                format!("{}{st}  {}", if title.is_empty() { "새 세션".into() } else { title }, ago(t["updated_at"].as_i64().unwrap_or(0)))
            })
            .collect();
        ui.list(&rows);
        let more = !v["next_cursor"].is_null();
        ui.dim(&format!("Enter 새 세션 · 번호 열기 · r 번호 이름 변경 · d 번호 삭제{} · b 뒤로 · q 끝", if more { " · m 더 보기" } else { "" }));
        let Some(s) = ui.line("세션> ", "").await else { return Go::Back };
        let t = match s.as_str() {
            "b" => return Go::Back,
            "q" => return Go::Quit,
            "m" if more => {
                cursor = v["next_cursor"].clone();
                continue;
            }
            "" | "n" => None,
            _ => match ui.parse(&s, ts.len()) {
                Some(('\0', i)) => Some(ts[i].clone()),
                Some(('r', i)) => {
                    if let Some(n) = ui.line("이름: ", text(&ts[i], "title")).await.filter(|n| !n.is_empty()) {
                        let r = l.call("thread.update", json!({"id": ts[i]["id"], "title": n})).await;
                        ui.ok(r);
                    }
                    continue;
                }
                Some(('d', i)) => {
                    if ui.yes(&format!("세션 '{}' 삭제", one(text(&ts[i], "title"), 60))).await {
                        let r = l.call("thread.delete", json!({"id": ts[i]["id"]})).await;
                        ui.ok(r);
                    }
                    continue;
                }
                Some(_) => {
                    ui.out("없는 명령입니다");
                    continue;
                }
                None => continue,
            },
        };
        cursor = Value::Null;
        let r = chat::run(ui, l, c, &p, t).await;
        l.sub = None;
        match ui.ok(r) {
            Some(Go::Quit) => return Go::Quit,
            _ if !ui.tty => return Go::Quit,
            _ => {}
        }
    }
}

fn ago(at: i64) -> String {
    let s = (now_ms() - at).max(0) / 1000;
    match s {
        0..=59 => "방금".into(),
        60..=3599 => format!("{}분 전", s / 60),
        3600..=86399 => format!("{}시간 전", s / 3600),
        _ => format!("{}일 전", s / 86400),
    }
}
