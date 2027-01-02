//! 세션 대화. 나가도 작업은 서버에서 계속되고, 다시 열면 그 상태에서 이어진다.
use super::ui::{clean, one, paint, width, In, Ui};
use super::{items, text, why, Connection, Go, Link};
use crate::cli::{bad, Res};
use crate::util::*;
use serde_json::{json, Value};
use std::collections::HashSet;
use unicode_width::UnicodeWidthChar;

const HELP: &str = "작업 중에 보낸 글은 대기열에 들어가 차례로 처리됩니다
  /steer [번호]      대기 중인 글을 지금 작업에 끼워 넣기
  /drop [번호]       대기 중인 글 지우기
  /queue             대기열 보기
  /stop              작업 중단
  /profile [별명]    프로파일 보기, 바꾸기
  /thinking [ID]     thinking 보기, 바꾸기
  /title 이름        세션 이름 바꾸기
  /new               같은 워크스페이스에서 새 세션
  /back              세션 목록으로 (Ctrl+D). 작업은 계속됨
  /quit              끝내기. 작업은 계속됨";

/// 이벤트를 화면 줄로 바꾼다
struct View {
    color: bool,
    out: Vec<String>,
    /// 아직 줄이 끝나지 않은 글
    part: String,
    thinking: bool,
    fence: bool,
    streamed: HashSet<String>,
    shown: usize,
    queue: Vec<(String, String, bool)>,
    approvals: Vec<Value>,
    running: bool,
    since: i64,
    last: i64,
    /// 이전 기록을 다시 만드는 중이면 작업이 시작된 줄 번호들
    history: Option<Vec<usize>>,
    mine: HashSet<String>,
}

impl View {
    fn say(&mut self, code: &str, s: &str) {
        let s = clean(s);
        for l in s.trim_end_matches('\n').split('\n') {
            let l = if code.is_empty() { l.to_string() } else { paint(self.color, code, l) };
            self.out.push(l);
        }
    }
    /// 완성된 줄과, 화면 폭을 넘은 부분을 내보낸다. 코드 블록은 줄이 끝날 때까지 기다린다.
    fn stream(&mut self, t: &str, end: bool) {
        self.part += &clean(t);
        let w = width() - 1;
        loop {
            if let Some(i) = self.part.find('\n') {
                let l: String = self.part.drain(..=i).collect();
                self.push(l.trim_end_matches('\n').to_string());
                continue;
            }
            if self.fence || self.part.trim_start().starts_with('`') {
                break;
            }
            let (mut n, mut cut, mut over) = (0, 0, false);
            for (i, c) in self.part.char_indices() {
                n += c.width().unwrap_or(0);
                if n > w {
                    over = true;
                    if cut == 0 {
                        cut = i;
                    }
                    break;
                }
                if c == ' ' {
                    cut = i + 1;
                }
            }
            if !over || cut == 0 {
                break;
            }
            let l: String = self.part.drain(..cut).collect();
            self.push(l.trim_end().to_string());
        }
        if end && !self.part.is_empty() {
            let l = std::mem::take(&mut self.part);
            self.push(l);
        }
        if end {
            self.fence = false;
        }
    }
    fn push(&mut self, l: String) {
        if !self.thinking && l.trim_start().starts_with("```") {
            self.fence = !self.fence;
        }
        let l = if self.thinking { paint(self.color, "2", &l) } else { l };
        self.out.push(l);
    }
    fn flush(&mut self) {
        self.stream("", true);
    }
    fn diff(&mut self, d: &str) {
        let d = clean(d);
        let n = d.lines().count();
        for l in d.lines().take(60) {
            let c = match l.as_bytes().first() {
                Some(b'+') => "32",
                Some(b'-') => "31",
                _ => "2",
            };
            let l = paint(self.color, c, &format!("    {l}"));
            self.out.push(l);
        }
        if n > 60 {
            self.say("2", &format!("    … {}줄 더", n - 60));
        }
    }
    fn approval(&mut self, d: &Value) {
        let who = d["subagent"].as_object().map_or("", |_| "서브에이전트: ");
        self.say("1", &format!("승인 필요 › {who}{}", text(d, "summary")));
        if let Some(x) = d["diff"].as_str() {
            self.diff(x);
        } else if let Some(x) = d["arguments"]["command"].as_str().filter(|x| clean(x).trim() != clean(text(d, "summary")).trim()) {
            self.say("", &format!("    {}", x.replace('\n', "\n    ")));
        }
        self.say("2", "y 허용 · a 이번 작업 동안 허용 · n 거부");
    }

    fn event(&mut self, e: &Value) {
        let d = &e["data"];
        let t = text(d, "text");
        let id = text(d, "item_id").to_string();
        let cid = text(d, "client_id");
        self.last = e["seq"].as_i64().unwrap_or(self.last);
        let live = self.history.is_none();
        let kind = text(e, "type");
        if !kind.ends_with(".delta") && !self.part.is_empty() && !kind.ends_with("completed") {
            self.flush();
        }
        match kind {
            "turn.started" => {
                let queued = self.queue.iter().any(|q| q.0 == cid);
                self.queue.retain(|q| q.0 != cid);
                self.running = true;
                self.since = e["at"].as_i64().unwrap_or(0);
                if let Some(h) = &mut self.history {
                    h.push(self.out.len());
                }
                if !live || queued || !self.mine.contains(cid) {
                    self.say("1", &format!("› {t}"));
                }
            }
            "queue.added" => {
                self.queue.push((cid.into(), t.into(), false));
                if live {
                    self.say("2", &format!("[대기 {}] {}", self.queue.len(), one(t, 80)));
                }
            }
            "queue.steered" => {
                for q in self.queue.iter_mut().filter(|q| q.0 == cid) {
                    q.2 = true;
                }
            }
            "queue.removed" => self.queue.retain(|q| q.0 != cid),
            "turn.steered" => {
                self.queue.retain(|q| q.0 != cid);
                self.say("1", &format!("› (끼워 넣음) {t}"));
            }
            "turn.waiting" if live => match d["reason"].as_str() {
                Some("slot") => self.say("2", "[모델 차례 대기 중]"),
                Some("memory") => self.say("2", "[메모리 대기 중]"),
                Some(_) => self.say("2", "[모델 서버가 바빠 대기 중]"),
                None => {}
            },
            "message.delta" => {
                if self.thinking {
                    self.flush();
                    self.thinking = false;
                }
                self.streamed.insert(id);
                self.stream(t, false);
            }
            "message.completed" => {
                let seen = self.streamed.remove(&id);
                if self.thinking {
                    self.flush();
                    self.thinking = false;
                }
                self.stream(if seen { "" } else { t }, true);
            }
            "reasoning.delta" if live => {
                if !self.thinking {
                    self.flush();
                    self.thinking = true;
                }
                self.stream(t, false);
            }
            "reasoning.completed" if self.thinking => {
                self.flush();
                self.thinking = false;
            }
            "tool.started" => {
                self.shown = 0;
                self.say("", &format!("• {}", one(text(d, "summary"), 200)));
            }
            "tool.output" if live => {
                for l in clean(t).lines() {
                    self.shown += 1;
                    match self.shown {
                        1..=20 => self.say("2", &format!("    {l}")),
                        21 => self.say("2", "    …"),
                        _ => {}
                    }
                }
            }
            "tool.completed" => {
                if let Some(x) = d["diff"].as_str() {
                    self.diff(x);
                }
                if d["ok"] != true {
                    let o = clean(text(d, "output"));
                    let n = o.lines().count();
                    self.say("31", "  실패");
                    if self.shown == 0 {
                        for l in o.lines().skip(n.saturating_sub(8)) {
                            self.say("2", &format!("    {l}"));
                        }
                    }
                }
                for f in items(&d["files"]) {
                    self.say("", &format!("    {}: {}", if f["kind"] == "video" { "영상" } else { "그림" }, text(f, "path")));
                }
            }
            "subagent.started" => self.say("2", &format!("    서브에이전트 · {} · {}", text(d, "profile"), text(d, "thinking"))),
            "approval.requested" => {
                self.approvals.push(d.clone());
                if live {
                    self.approval(&d.clone());
                }
            }
            "approval.resolved" => {
                let n = self.approvals.len();
                self.approvals.retain(|a| a["approval_id"] != d["approval_id"]);
                if live && n != self.approvals.len() {
                    self.say("2", if d["decision"] == "deny" { "[거부됨]" } else { "[허용됨]" });
                }
            }
            "context.compacted" => self.say("2", &format!("[컨텍스트 압축 {} → {}]", d["before_tokens"], d["after_tokens"])),
            "turn.completed" => {
                self.flush();
                self.thinking = false;
                self.running = false;
                self.approvals.clear();
                self.streamed.clear();
                let s = ((e["at"].as_i64().unwrap_or(0) - self.since).max(0) + 500) / 1000;
                let u = match (d["usage"]["input_tokens"].as_i64(), d["usage"]["output_tokens"].as_i64()) {
                    (Some(i), Some(o)) => format!(" · 입력 {i} · 출력 {o}"),
                    _ => String::new(),
                };
                match text(d, "status") {
                    "completed" => self.say("2", &format!("— 완료 · {s}초{u}")),
                    "interrupted" => self.say("2", "— 중단됨"),
                    _ => self.say("31", &format!("— 실패: {}", d["error"].as_str().unwrap_or("알 수 없는 오류"))),
                }
            }
            _ => {}
        }
    }
}

/// 대화에 쓸 수 있는 프로파일과 thinking 목록
struct Profiles {
    list: Vec<Value>,
    labels: Value,
    default: Option<String>,
}
impl Profiles {
    async fn load(l: &mut Link) -> Res<Self> {
        let mut c = l.call("config.get", json!({})).await?["document"].take();
        // 이미지·영상 모델의 프로파일에는 thinking 이 없다
        let mut list: Vec<Value> = items(&c["profiles"]).filter(|p| p["thinking"].is_array()).cloned().collect();
        list.sort_by_key(|p| p["order"].as_i64().unwrap_or(0));
        Ok(Self { list, labels: c["models"].take(), default: c["default_profile_id"].as_str().map(String::from) })
    }
    fn find(&self, n: &str) -> Option<&Value> {
        self.list.iter().find(|p| p["id"] == *n || text(p, "name").to_lowercase() == n.to_lowercase())
    }
    fn pick(&self, n: &str) -> Option<&Value> {
        self.find(n).or_else(|| n.parse::<usize>().ok().and_then(|i| self.list.get(i.wrapping_sub(1))))
    }
    fn levels(&self, p: &Value) -> Vec<(String, String)> {
        let m = items(&self.labels).find(|m| m["id"] == p["model_id"]);
        items(&p["thinking"])
            .filter_map(Value::as_str)
            .map(|t| {
                let label = m.and_then(|m| items(&m["thinking"]).find(|x| x["id"] == *t)).map_or(t, |x| text(x, "label"));
                (t.to_string(), one(label, 40))
            })
            .collect()
    }
    /// 이 프로파일에서 쓸 수 있는 첫 후보. 없으면 프로파일의 기본값
    fn level(&self, p: &Value, want: &[Option<&str>]) -> String {
        let ok = self.levels(p);
        want.iter().flatten().find(|w| ok.iter().any(|x| x.0 == **w)).map(|s| s.to_string()).unwrap_or_else(|| text(p, "default_thinking").into())
    }
}

pub async fn run(ui: &mut Ui, l: &mut Link, c: &Connection, project: &Value, thread: Option<Value>) -> Res<Go> {
    let mut thread = thread;
    loop {
        match one_session(ui, l, c, project, thread.take()).await? {
            Some(g) => return Ok(g),
            None => l.sub = None, // /new
        }
    }
}

async fn one_session(ui: &mut Ui, l: &mut Link, c: &Connection, project: &Value, thread: Option<Value>) -> Res<Option<Go>> {
    let mut ps = Profiles::load(l).await?;
    if ps.list.is_empty() {
        return bad("대화할 모델이 없습니다. 워크스페이스 화면의 s(서버 설정)에서 설치하세요");
    }
    let t = thread.as_ref();
    let missing = c.profile.as_deref().filter(|n| t.is_none() && ps.find(n).is_none());
    if let Some(n) = missing {
        ui.out(format!("연결에 정한 프로파일이 없어 다른 것을 씁니다: {}", one(n, 60)));
    }
    let cand = [t.and_then(|t| t["profile_id"].as_str()), c.profile.as_deref(), project["default_profile_id"].as_str(), ps.default.as_deref()];
    let p = cand.iter().flatten().find_map(|n| ps.find(n)).unwrap_or(&ps.list[0]).clone();
    let mut think = ps.level(&p, &[t.and_then(|t| t["thinking"].as_str()), c.thinking.as_deref(), project["default_thinking"].as_str()]);
    let mut prof = text(&p, "id").to_string();

    let mut v = View {
        color: ui.tty,
        out: vec![],
        part: String::new(),
        thinking: false,
        fence: false,
        streamed: HashSet::new(),
        shown: 0,
        queue: vec![],
        approvals: vec![],
        running: false,
        since: 0,
        last: 0,
        history: None,
        mine: HashSet::new(),
    };
    // 빈 세션이 쌓이지 않게 첫 글을 보낼 때 만든다
    let mut tid = t.map(|t| text(t, "id").to_string());
    ui.head(&format!("{} · {} · {}", one(t.map_or("새 세션", |t| text(t, "title")), 60), one(text(&p, "name"), 60), think));
    ui.dim("/help 명령 보기 · Ctrl+D 나가기 (작업은 계속)");
    if let Some(id) = &tid {
        let last = l.call("events.subscribe", json!({"thread_id": id, "after_seq": 0})).await?["last_seq"].as_i64().unwrap_or(0);
        v.history = Some(vec![]);
        while v.last < last {
            let n = l.c.next().await?;
            if n["method"] == "event" && n["params"]["thread_id"] == **id {
                v.event(&n["params"]);
            }
        }
        // 마지막 세 작업만 보여 준다
        let marks = v.history.take().unwrap_or_default();
        if marks.len() > 3 {
            let cut = marks[marks.len() - 3];
            v.out.drain(..cut);
            v.out.insert(0, paint(ui.tty, "2", &format!("… 이전 작업 {}개", marks.len() - 3)));
        }
        if v.running {
            v.say("2", "[작업 중인 세션에 이어졌습니다]");
        }
        for a in v.approvals.clone() {
            v.approval(&a);
        }
        for (i, q) in v.queue.clone().iter().enumerate() {
            v.say("2", &format!("[대기 {}] {}", i + 1, one(&q.1, 80)));
        }
        l.sub = Some((id.clone(), v.last));
    }
    let mut stops = 0;
    loop {
        for s in v.out.drain(..) {
            ui.out(s);
        }
        let input = tokio::select! {
            i = ui.ask("› ", "") => i,
            n = l.c.next() => {
                match n {
                    Ok(n) => {
                        let e = &n["params"];
                        // 다시 이은 뒤 같은 이벤트가 겹쳐 와도 한 번만 처리한다
                        if n["method"] == "event" && tid.as_deref() == e["thread_id"].as_str() && e["seq"].as_i64() > Some(v.last) {
                            v.event(e);
                            l.sub = tid.clone().map(|t| (t, v.last));
                        }
                    }
                    Err(_) => {
                        ui.dim("[연결이 끊겨 다시 잇는 중]");
                        l.reopen().await?;
                        ui.dim("[다시 연결됨]");
                    }
                }
                continue;
            }
        };
        let s = match input {
            In::Line(s) => s.trim().to_string(),
            In::End => return Ok(Some(leave(ui, &v, Go::Back))),
            In::Stop if stops > 0 => return Ok(Some(leave(ui, &v, Go::Back))),
            In::Stop => {
                stops += 1;
                ui.dim(if v.running { "한 번 더 누르면 나갑니다 (작업은 계속). 중단은 /stop" } else { "한 번 더 누르면 나갑니다" });
                continue;
            }
        };
        stops = 0;
        if s.is_empty() {
            continue;
        }
        if let Some(a) = v.approvals.first() {
            let d = match s.as_str() {
                "y" | "Y" | "ㅛ" => "approve",
                "a" | "A" | "ㅁ" => "approve_for_turn",
                "n" | "N" | "ㅜ" => "deny",
                _ => "",
            };
            if !d.is_empty() {
                let r = l.call("approval.respond", json!({"approval_id": a["approval_id"], "decision": d})).await;
                if ui.ok(r).is_none() {
                    // 다른 기기에서 먼저 답했거나 이미 끝난 요청
                    v.approvals.remove(0);
                }
                continue;
            }
        }
        // /home/… 처럼 경로로 시작하는 글은 그대로 보낸다
        let (cmd, arg) = s.split_once(char::is_whitespace).unwrap_or((&s, ""));
        let arg = arg.trim();
        if cmd.starts_with('/') && cmd.len() > 1 && !cmd[1..].contains('/') {
            let id = json!(tid);
            match cmd {
                "/help" => ui.out(HELP),
                "/quit" | "/q" => return Ok(Some(leave(ui, &v, Go::Quit))),
                "/back" => return Ok(Some(leave(ui, &v, Go::Back))),
                "/new" => {
                    leave(ui, &v, Go::Back);
                    return Ok(None);
                }
                "/stop" if v.running => {
                    let r = l.call("turn.interrupt", json!({"thread_id": id})).await;
                    ui.ok(r);
                }
                "/stop" => ui.out("진행 중인 작업이 없습니다"),
                "/queue" if v.queue.is_empty() => ui.out("대기 중인 글이 없습니다"),
                "/queue" => {
                    let rows: Vec<String> = v.queue.iter().map(|q| format!("{}{}", if q.2 { "(끼워 넣는 중) " } else { "" }, one(&q.1, 100))).collect();
                    ui.list(&rows);
                }
                "/steer" | "/drop" => {
                    let n = if arg.is_empty() { 1 } else { arg.parse::<usize>().unwrap_or(0) };
                    match v.queue.get(n.wrapping_sub(1)).cloned() {
                        Some(q) => {
                            let m = if cmd == "/steer" { "queue.steer" } else { "queue.remove" };
                            let r = l.call(m, json!({"thread_id": id, "client_id": q.0})).await;
                            if ui.ok(r).is_some() {
                                // 이벤트가 오기 전에 다음 명령을 쳐도 번호가 맞게 바로 반영한다
                                if cmd == "/drop" {
                                    v.queue.retain(|x| x.0 != q.0);
                                }
                                for x in v.queue.iter_mut().filter(|x| x.0 == q.0) {
                                    x.2 = true;
                                }
                                ui.dim(if cmd == "/steer" { "[다음 모델 호출 때 끼워 넣음]" } else { "[지움]" });
                            }
                        }
                        None => ui.out("대기열의 번호를 확인하세요 (/queue)"),
                    }
                }
                "/title" if !arg.is_empty() && tid.is_some() => {
                    let r = l.call("thread.update", json!({"id": id, "title": arg})).await;
                    ui.ok(r);
                }
                "/title" => ui.out("첫 글을 보낸 뒤 /title 이름"),
                "/profile" | "/thinking" => {
                    ps = Profiles::load(l).await?;
                    let cur = ps.find(&prof).cloned();
                    if cmd == "/profile" {
                        if arg.is_empty() {
                            let rows: Vec<String> = ps.list.iter().map(|p| format!("{}{}", one(text(p, "name"), 60), if p["id"] == *prof { "  ← 지금" } else { "" })).collect();
                            ui.list(&rows);
                            ui.dim("/profile 번호 또는 별명");
                        } else if let Some(p) = ps.pick(arg) {
                            prof = text(p, "id").into();
                            think = ps.level(p, &[Some(&think)]);
                            ui.dim(&format!("[다음 글부터 {} · {think}]", one(text(p, "name"), 60)));
                        } else {
                            ui.out("없는 프로파일입니다 (/profile)");
                        }
                    } else if let Some(p) = cur {
                        let ls = ps.levels(&p);
                        if arg.is_empty() {
                            let rows: Vec<String> = ls.iter().map(|(i, n)| format!("{n} ({i}){}", if *i == think { "  ← 지금" } else { "" })).collect();
                            ui.list(&rows);
                            ui.dim("/thinking 번호 또는 ID");
                        } else if let Some(x) = ls.iter().find(|x| x.0 == arg).or_else(|| arg.parse::<usize>().ok().and_then(|i| ls.get(i.wrapping_sub(1)))) {
                            think = x.0.clone();
                            ui.dim(&format!("[다음 글부터 {think}]"));
                        } else {
                            ui.out("없는 thinking 입니다 (/thinking)");
                        }
                    } else {
                        ui.out("지금 프로파일이 삭제됐습니다. /profile 로 고르세요");
                    }
                }
                _ => ui.out("없는 명령입니다 (/help)"),
            }
            continue;
        }
        if tid.is_none() {
            let r = l.call("thread.create", json!({"project_id": project["id"], "title": null})).await;
            let Some(t) = ui.ok(r) else { continue };
            let id = text(&t, "id").to_string();
            l.call("events.subscribe", json!({"thread_id": id, "after_seq": 0})).await?;
            l.sub = Some((id.clone(), 0));
            tid = Some(id);
        }
        let cid = new_id("cli");
        v.mine.insert(cid.clone());
        let r = l.call("turn.start", json!({"thread_id": tid, "client_id": cid, "text": s, "profile_id": prof, "thinking": think, "queue": true})).await;
        if let Err(e) = r {
            let m = ui.paint("31", &format!("보내지 못했습니다: {}", why(&e)));
            ui.out(m);
        }
    }
}

fn leave(ui: &mut Ui, v: &View, g: Go) -> Go {
    if v.running {
        ui.dim(if v.approvals.is_empty() { "[작업은 서버에서 계속됩니다]" } else { "[작업은 서버에서 승인을 기다립니다]" });
    }
    g
}

#[cfg(test)]
mod tests {
    use super::*;

    fn view() -> View {
        View {
            color: false,
            out: vec![],
            part: String::new(),
            thinking: false,
            fence: false,
            streamed: HashSet::new(),
            shown: 0,
            queue: vec![],
            approvals: vec![],
            running: false,
            since: 0,
            last: 0,
            history: None,
            mine: HashSet::new(),
        }
    }

    #[test]
    fn control_characters_never_reach_the_terminal() {
        let mut v = view();
        let bad = "\u{1b}]52;c;eA==\u{7}가\u{9b}31m\r나\u{202e}";
        for (k, d) in [
            ("message.delta", json!({"item_id": "a", "text": bad})),
            ("message.completed", json!({"item_id": "a", "text": bad})),
            ("tool.started", json!({"item_id": "b", "summary": bad})),
            ("tool.output", json!({"item_id": "b", "text": bad})),
            ("tool.completed", json!({"item_id": "b", "ok": false, "output": bad, "diff": bad, "files": [{"path": bad, "kind": "image"}]})),
            ("approval.requested", json!({"approval_id": "x", "summary": bad, "arguments": {"command": format!("{bad}\nrm")}})),
            ("turn.completed", json!({"status": "failed", "error": bad})),
        ] {
            v.event(&json!({"seq": 1, "at": 0, "type": k, "data": d}));
        }
        let s = v.out.join("\n");
        assert!(s.contains("가31m나") && s.contains("rm"), "{s}");
        assert!(!s.chars().any(|c| (c.is_control() && c != '\n') || c == '\u{202e}'), "{s:?}");
    }

    #[test]
    fn streamed_text_is_kept_whole() {
        let mut v = view();
        let t = format!("{}\n```\n{}\n```\n끝", "가나다 라마 ".repeat(40), "x".repeat(300));
        for c in t.chars() {
            v.event(&json!({"seq": 1, "type": "message.delta", "data": {"item_id": "a", "text": c.to_string()}}));
        }
        v.event(&json!({"seq": 2, "type": "message.completed", "data": {"item_id": "a", "text": t}}));
        let flat = |s: &str| s.split_whitespace().collect::<String>();
        assert_eq!(flat(&v.out.join("\n")), flat(&t));
        assert!(v.out.contains(&"x".repeat(300)), "코드 줄은 나누지 않는다");
    }
}
