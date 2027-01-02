//! 턴 하나의 실행: 모델 호출 → 도구 실행 → 반복. 연결된 클라이언트가 없어도 계속된다.
use crate::app::{App, Parent, Running, BY_RESTART, BY_SHUTDOWN, NO_ROOM};
use crate::config::{Backend, CatalogEntry, Effort};
use crate::model::{self, *};
use crate::tools;
use crate::util::*;
use serde_json::{json, Map, Value};
use std::path::PathBuf;
use std::sync::atomic::Ordering;
use std::sync::Arc;
use std::time::Duration;
use tokio::sync::mpsc;

const MAX_STEPS: usize = 500;
const MAX_REPEAT: usize = 8;
const FLUSH: Duration = Duration::from_millis(80);
const MAX_TEXT: usize = 2 << 20;

const BASE_PROMPT: &str = "You are Tether, a coding agent working inside the user's project on their own Linux machine. \
Complete the request end to end: inspect files with the tools before changing them, make focused edits, and run commands to verify the result. \
Call one tool at a time. File tools only reach files inside the project. Shell commands can read everything but write only inside the project and $TMPDIR; the home directory, /tmp and other places are read-only, and Unix sockets (docker, systemctl --user, ssh-agent) are unavailable. \
If a command fails because of that, do it inside the project instead (a virtual environment, a local prefix, $TMPDIR; the 'fork' start method for Python multiprocessing) or tell the user what you could not do. Never try to get around the restriction. \
Avoid destructive commands that were not requested. \
If a tool call is denied by the user, do not retry it; explain or choose another approach. \
Report results truthfully, including failures. Reply in the language the user writes in, in concise Markdown.";

/// 워크스페이스 설정에서 사용자 서비스 접근을 켰을 때
const SERVICES: &str = "\n\nThe user enabled service access for this project: `systemctl --user`, `journalctl --user` and other Unix sockets do work in shell commands, and ~/.config/systemd/user is writable. \
Use this only to manage the services the request needs, never to write elsewhere or to touch the `tether` service.";

const COMPACT_PROMPT: &str = "Summarize the conversation between a user and a coding agent so that the agent can continue the work without the original. \
Keep: the user's goals and constraints, decisions made, files changed and how, commands run and their important results, unresolved problems, and the next steps. \
Do not invent anything. Write in the language the user used. Output only the summary.";

const SUMMARY_MARK: &str = "[이전 대화 요약]";
/// 답도 도구 호출도 없이 생각만 하고 끝냈을 때
const NUDGE: &str =
    "You stopped after thinking, without an answer or a tool call. If work remains, do it now with the tools. Otherwise write the final answer.";
const REQUEST_MARK: &str = "\n\n[현재 요청 원문]\n";
const PROGRESS_MARK: &str = "\n\n[지금까지 한 일]\n";
/// 마지막에 오는 글이 새 요청처럼 보이면 모델이 처음부터 다시 한다. 이어서 하라는 말로 끝낸다.
const CONTINUE: &str =
    "\n\n[Continue]\nThe request above is already in progress, not new. Everything listed under the progress section is done: do not repeat it. \
Use the results recorded there and do only what remains. If nothing remains, give the final answer now.";

/// 작업 중에 사용자가 끼워 넣은 지시
const STEER_MARK: &str = "[The user added this while you were working. Take it into account and continue.]\n";

enum Stop {
    Interrupted,
    Failed(String),
}
type Step<T> = Result<T, Stop>;

fn fail<T>(m: impl Into<String>) -> Step<T> {
    Err(Stop::Failed(m.into()))
}
impl From<RpcError> for Stop {
    fn from(e: RpcError) -> Self {
        Stop::Failed(e.message)
    }
}
impl From<rusqlite::Error> for Stop {
    fn from(e: rusqlite::Error) -> Self {
        Stop::Failed(format!("저장소 오류: {e}"))
    }
}

struct Seg {
    kind: &'static str,
    id: String,
    full: String,
    pending: String,
}

struct Call {
    id: String,
    name: String,
    args: String,
}

#[derive(Default)]
struct Reply {
    text: String,
    /// 마지막으로 이어서 나온 생각
    reasoning: String,
    calls: Vec<Call>,
    usage: Option<(u64, u64)>,
}

pub struct Agent {
    app: Arc<App>,
    thread: String,
    project: String,
    run: Running,
    entry: CatalogEntry,
    effort: Effort,
    backend: Backend,
    used: (u64, u64),
    has_usage: bool,
    /// 실제 토큰 수 / 추정치
    ratio: f64,
    /// 이 작업에서 모델이 본 영상
    viewed: std::sync::Mutex<std::collections::HashSet<String>>,
}

impl Agent {
    pub fn new(app: Arc<App>, thread: String, project: String, run: Running, entry: CatalogEntry, effort: Effort, backend: Backend) -> Self {
        Self { app, thread, project, run, entry, effort, backend, used: (0, 0), has_usage: false, ratio: 1.0, viewed: Default::default() }
    }

    pub async fn run(mut self) {
        use futures_util::FutureExt;
        // 패닉이 나도 대화가 running 으로 남지 않게 한다
        let r = std::panic::AssertUnwindSafe(self.turn()).catch_unwind().await.unwrap_or_else(|_| fail("내부 오류가 발생했습니다"));
        let usage = if self.has_usage { json!({"input_tokens": self.used.0, "output_tokens": self.used.1}) } else { Value::Null };
        let (status, error) = match r {
            Ok(()) => ("completed", None),
            Err(Stop::Failed(e)) => ("failed", Some(e)),
            Err(Stop::Interrupted) => match self.run.reason.load(Ordering::SeqCst) {
                BY_SHUTDOWN => ("failed", Some("데몬 재시작".into())),
                BY_RESTART => ("interrupted", Some("설정을 적용하느라 중단했습니다".into())),
                _ => ("interrupted", None),
            },
        };
        self.app.finish_turn(&self.thread, &self.run.turn_id, status, error, usage);
    }

    fn event(&self, kind: &str, data: Value) {
        self.app.event(&self.thread, &self.run.turn_id, kind, data);
    }

    async fn or_cancel<T>(&self, f: impl std::future::Future<Output = T>) -> Step<T> {
        tokio::select! {
            biased;
            _ = self.run.cancel.cancelled() => Err(Stop::Interrupted),
            r = f => Ok(r),
        }
    }

    async fn turn(&mut self) -> Step<()> {
        let mut last = (String::new(), 0usize);
        let mut nudged = false;
        for _ in 0..MAX_STEPS {
            let p = self.app.store.project(&self.project)?.ok_or_else(|| Stop::Failed("워크스페이스가 없습니다".into()))?;
            let root = PathBuf::from(&p.path);
            if !root.is_dir() {
                return fail("워크스페이스 폴더를 찾을 수 없습니다");
            }
            crate::sandbox::check(&self.app.paths, &root).map_err(Stop::Failed)?;
            let mut instructions = self.instructions(&p.instructions, &root);
            if !p.write_paths.is_empty() {
                instructions.push_str(&format!("\n\nShell commands may also write in: {}", p.write_paths.join(", ")));
            }
            if p.user_services {
                instructions.push_str(SERVICES);
            }
            if let Some(seq) = self.app.store.take_steers(&self.thread, &self.run.turn_id, |t| model::user(&format!("{STEER_MARK}{t}")))? {
                self.app.announce(&self.thread, seq);
            }
            // 서브에이전트나 이미지 생성에 자리를 내주고 내려갔을 수 있으므로 매번 확인한다
            self.ready().await?;
            let tools = if self.entry.capabilities.tools { tools::definitions(&self.extras()) } else { vec![] };
            let fixed = estimate_tokens(instructions.len() + tools.iter().map(|t| t.to_string().len()).sum::<usize>());
            let input = self.compact_if_needed(fixed).await?;
            let est = fixed + input.iter().map(item_tokens).sum::<u64>();
            let room = self.effort.context_limit.saturating_sub(self.scaled(est));
            if room < 256 {
                return fail("세션이 이 프로파일의 컨텍스트 한도를 넘었습니다. 새 세션을 시작하거나 한도를 늘리세요");
            }
            let input = self.attach(input).await;
            let req = self.request(instructions, input, tools, self.effort.max_output_tokens.min(room), Purpose::Turn);
            let reply = self.call_model(&req).await?;
            if let Some((i, _)) = reply.usage {
                if i > 0 && est > 0 {
                    self.ratio = (i as f64 / est as f64).clamp(0.3, 2.0);
                }
            }
            if reply.calls.is_empty() {
                if reply.text.trim().is_empty() {
                    // 작은 모델은 생각을 닫지 않고 그 안에 답을 쓰고 끝내기도 한다. 한 일을 버리지 않고 그 글을 답으로 삼는다
                    let t = reply.reasoning.trim();
                    if t.is_empty() {
                        return fail("모델이 빈 응답을 보냈습니다");
                    }
                    // 할 일을 생각만 하고 멈췄을 수 있으므로 한 번은 이어서 하게 한다
                    if !std::mem::replace(&mut nudged, true) {
                        self.app.store.push_history(&self.thread, &model::assistant(clip(t, 16384)))?;
                        self.app.store.push_history(&self.thread, &model::user(&format!("{STEER_MARK}{NUDGE}")))?;
                        continue;
                    }
                    self.app.store.push_history(&self.thread, &model::assistant(t))?;
                    self.close(&mut Some(Seg { kind: "message", id: new_id("it"), full: t.into(), pending: t.into() }));
                }
                // 마지막 답을 쓰는 동안 끼어든 지시가 있으면 이어서 한다
                if self.app.store.steering(&self.thread)? {
                    continue;
                }
                return Ok(());
            }
            for c in reply.calls {
                let key = format!("{} {}", c.name, c.args);
                last = if last.0 == key { (key, last.1 + 1) } else { (key, 1) };
                if last.1 > MAX_REPEAT {
                    return fail("모델이 같은 도구 호출을 반복해 멈췄습니다");
                }
                self.tool(&root, c).await?;
            }
        }
        fail(format!("도구 호출이 {MAX_STEPS}번을 넘어 멈췄습니다"))
    }

    /// 모델을 올린다. 다른 작업이 메모리를 쓰고 있으면 끝날 때까지 기다린다.
    async fn ready(&self) -> Step<()> {
        let mut told = false;
        loop {
            match self.or_cancel(self.app.ensure_ready(&self.backend)).await? {
                Err(e) if e.kind == NO_ROOM => {
                    self.waiting(&mut told, "memory");
                    self.or_cancel(tokio::time::sleep(Duration::from_secs(1))).await?;
                }
                r => {
                    self.resumed(told);
                    return Ok(r?);
                }
            }
        }
    }
    /// 슬롯이 빌 때까지 기다린다
    async fn seat<'a>(&self, app: &'a App) -> Step<crate::gate::Seat<'a>> {
        let mut seat = app.gate.join(&self.backend.id);
        let slots = || app.slots(&self.backend);
        if tokio::time::timeout(Duration::from_millis(500), self.or_cancel(seat.wait(slots))).await.map_or(Ok(false), |r| r.map(|_| true))? {
            return Ok(seat);
        }
        let mut told = false;
        self.waiting(&mut told, "slot");
        self.or_cancel(seat.wait(slots)).await?;
        self.resumed(told);
        Ok(seat)
    }
    /// 왜 멈춰 있는지 화면에 알린다
    fn waiting(&self, told: &mut bool, reason: &str) {
        if !std::mem::replace(told, true) {
            self.event("turn.waiting", json!({"reason": reason}));
        }
    }
    fn resumed(&self, told: bool) {
        if told {
            self.event("turn.waiting", json!({"reason": null}));
        }
    }

    fn scaled(&self, est: u64) -> u64 {
        (est as f64 * self.ratio) as u64
    }

    fn instructions(&self, project: &str, root: &std::path::Path) -> String {
        let mut s = format!("{BASE_PROMPT}\n\nProject root: {}", root.display());
        if self.run.parent.is_some() {
            s.push_str("\n\nYou are a subagent started by another agent. Nobody can answer questions, so decide yourself. Your last message is returned to that agent as the result: make it a complete, self-contained report.");
        }
        for (t, x) in [("Model instructions", self.entry.instructions.as_str()), ("Project instructions", project)] {
            if !x.trim().is_empty() {
                s.push_str(&format!("\n\n# {t}\n{x}"));
            }
        }
        // 관례에 따라 프로젝트의 AGENTS.md 를 지침으로 쓴다 (링크로 밖을 읽지 않게 resolve 로 확인)
        if let Ok(p) = tools::resolve(root, "AGENTS.md") {
            if p.metadata().is_ok_and(|m| m.is_file() && m.len() < 1 << 20) {
                if let Ok(t) = std::fs::read_to_string(p) {
                    s.push_str(&format!("\n\n# AGENTS.md\n{}", clip(&t, 32768)));
                }
            }
        }
        s
    }

    fn request(&self, instructions: String, input: Vec<Value>, tools: Vec<Value>, max: u64, purpose: Purpose) -> ModelRequest {
        ModelRequest {
            model: self.entry.model.clone(),
            instructions,
            input,
            tools,
            effort: self.effort.id.clone(),
            reasoning: self.entry.capabilities.reasoning,
            max_output_tokens: max,
            sampling: self.entry.sampling.clone(),
            params: self.effort.params.clone(),
            purpose,
        }
    }

    // ------------------------------------------------------------ 모델 호출

    fn flush(&self, s: &mut Option<Seg>) {
        if let Some(s) = s {
            let mut p = std::mem::take(&mut s.pending);
            while !p.is_empty() {
                let rest = p.split_off(clip(&p, 65536).len());
                self.event(&format!("{}.delta", s.kind), json!({"item_id": s.id, "text": p}));
                p = rest;
            }
        }
    }
    fn close(&self, s: &mut Option<Seg>) {
        self.flush(s);
        if let Some(s) = s.take() {
            let text = if s.kind == "message" { without_thought(&s.full) } else { &s.full };
            self.event(&format!("{}.completed", s.kind), json!({"item_id": s.id, "text": text}));
        }
    }

    async fn call_model(&mut self, req: &ModelRequest) -> Step<Reply> {
        let (began, mut told) = (std::time::Instant::now(), false);
        let app = self.app.clone();
        for attempt in 0.. {
            let seat = self.seat(&app).await?;
            let ep = self.app.endpoint(&self.backend)?;
            let mut reply = Reply::default();
            let r = self.stream(&ep, req, &mut reply).await;
            drop(seat);
            if let Some((i, o)) = reply.usage {
                self.used.0 += i;
                self.used.1 += o;
                self.has_usage = true;
            }
            // 실패하거나 중단돼도 이미 보여 준 본문은 기록에 남긴다
            if !reply.text.is_empty() {
                self.app.store.push_history(&self.thread, &model::assistant(&reply.text))?;
            }
            let r = r?;
            if !matches!(&r, Err(e) if e.busy) {
                self.resumed(std::mem::take(&mut told));
            }
            match r {
                Ok(Finish::Stop) => return Ok(reply),
                Ok(Finish::Length) => return fail("최대 출력 토큰에 도달해 응답이 잘렸습니다"),
                // 엔진이 바쁘다고 하면 점점 뜸하게, 정한 시간까지 다시 물어본다
                Err(e) if e.busy && reply.text.is_empty() && began.elapsed() < busy_limit() => {
                    self.waiting(&mut told, "busy");
                    self.or_cancel(tokio::time::sleep(Duration::from_millis(500 << attempt.min(5)))).await?;
                }
                Err(e) if e.retryable && !e.busy && attempt < 2 && reply.text.is_empty() => {
                    self.or_cancel(tokio::time::sleep(Duration::from_millis(500 << attempt))).await?;
                }
                Err(e) => return fail(e.message),
            }
        }
        unreachable!()
    }

    async fn stream(&self, ep: &Endpoint, req: &ModelRequest, reply: &mut Reply) -> Step<Result<Finish, ModelError>> {
        let (tx, mut rx) = mpsc::channel(256);
        let fut = model::run(ep, req, tx);
        tokio::pin!(fut);
        let mut tick = tokio::time::interval(FLUSH);
        tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        let (mut result, mut open, mut seg) = (None, true, None::<Seg>);
        let r = loop {
            tokio::select! {
                biased;
                _ = self.run.cancel.cancelled() => break Err(Stop::Interrupted),
                _ = tick.tick() => self.flush(&mut seg),
                e = rx.recv(), if open => match e {
                    None => open = false,
                    Some(ModelEvent::ToolCall { call_id, name, arguments }) => reply.calls.push(Call { id: call_id, name, args: arguments }),
                    Some(ModelEvent::Usage { input, output }) => reply.usage = Some((input, output)),
                    Some(e) => {
                        let (kind, t) = match e {
                            ModelEvent::Text(t) => ("message", t),
                            ModelEvent::Reasoning(t) => ("reasoning", t),
                            _ => unreachable!(),
                        };
                        if t.is_empty() {
                            continue;
                        }
                        if seg.as_ref().is_some_and(|s| s.kind != kind) {
                            self.close(&mut seg);
                            reply.reasoning.clear();
                        }
                        let s = seg.get_or_insert_with(|| Seg { kind, id: new_id("it"), full: String::new(), pending: String::new() });
                        s.full.push_str(&t);
                        s.pending.push_str(&t);
                        if kind == "message" {
                            reply.text.push_str(&t);
                        } else {
                            reply.reasoning.push_str(&t);
                        }
                        if s.full.len() > MAX_TEXT {
                            break fail("모델 출력이 너무 깁니다");
                        }
                    }
                },
                r = &mut fut, if result.is_none() => result = Some(r),
            }
            if !open {
                if let Some(r) = result.take() {
                    break Ok(r);
                }
            }
        };
        self.close(&mut seg);
        reply.text = without_thought(&reply.text).to_string();
        r
    }

    // ------------------------------------------------------------ 도구

    fn is_approved(&self, name: &str) -> bool {
        self.run.approved.lock().unwrap_or_else(|e| e.into_inner()).contains(name)
    }

    fn viewed(&self, p: &str) -> bool {
        self.viewed.lock().unwrap_or_else(|e| e.into_inner()).contains(p)
    }
    fn saw(&self, p: &str) {
        self.viewed.lock().unwrap_or_else(|e| e.into_inner()).insert(p.into());
    }

    async fn tool(&self, root: &std::path::Path, c: Call) -> Step<()> {
        let item = new_id("it");
        let parsed: Option<Value> = if c.args.trim().is_empty() { Some(json!({})) } else { serde_json::from_str(&c.args).ok().filter(Value::is_object) };
        let args = parsed.clone().unwrap_or_else(|| json!({"_raw": clip(&c.args, 4096)}));
        let sent = parsed.as_ref().map(Value::to_string).unwrap_or_else(|| "{}".into());
        self.app.store.push_history(&self.thread, &model::call(&c.id, &c.name, &sent))?;
        let summary = tools::summary(&c.name, &args);
        self.event("tool.started", json!({"item_id": item, "name": c.name, "arguments": args, "summary": summary}));
        let finish = |r: tools::ToolResult, for_model: Option<String>| -> Step<()> {
            self.app.store.push_history(&self.thread, &model::call_output(&c.id, for_model.as_deref().unwrap_or(&r.output)))?;
            self.event(
                "tool.completed",
                json!({"item_id": item, "ok": r.ok, "exit_code": r.exit_code, "output": r.output, "truncated": r.truncated, "diff": r.diff, "files": r.files}),
            );
            Ok(())
        };
        if parsed.is_none() {
            return finish(tools::ToolResult::fail("도구 인자가 올바른 JSON 객체가 아닙니다"), None);
        }
        // 작은 모델은 영상을 보지 않고 장면을 지어내므로, 몇 분을 쓰기 전에 한 장면을 먼저 보여 준다
        if self.entry.capabilities.vision {
            let look = crate::media::must_look(&self.app, &self.entry.id, root, &c.name, &args).filter(|p| !self.viewed(p));
            if let Some(p) = &look {
                if self.picture(p).await.is_ok() {
                    self.saw(p);
                    let say = "Not started yet. One frame of the source video is attached below. Write `scene` to match what it really shows, then call this tool again.";
                    finish(tools::ToolResult::done(say.into(), false), None)?;
                    self.app.store.push_history(&self.thread, &model::image(p))?;
                    return Ok(());
                }
            }
        }
        // 정책은 실행 중에 바뀔 수 있으므로 매번 읽는다
        let (policy, extra, services) = self.app.store.project(&self.project)?.map(|p| (p.approval_policy, p.write_paths, p.user_services)).unwrap_or_default();
        if tools::needs_approval(&policy, &c.name) && !self.is_approved(&c.name) {
            let id = new_id("ap");
            let mut rx = self.app.open_approval(&id, &self.thread, &self.run.turn_id, self.run.parent.clone())?;
            let (r2, n2, a2) = (root.to_path_buf(), c.name.clone(), args.clone());
            let diff = tokio::task::spawn_blocking(move || tools::preview_diff(&r2, &n2, &a2)).await.unwrap_or(None);
            let mut ask = json!({"approval_id": id, "item_id": item, "name": c.name, "summary": summary, "arguments": args, "diff": diff});
            self.event("approval.requested", ask.clone());
            if let Some(p) = &self.run.parent {
                ask["item_id"] = json!(p.item);
                ask["subagent"] = json!(self.thread);
                self.app.event(&p.thread, &p.turn, "approval.requested", ask);
            }
            self.app.changed(self.run.parent.as_ref().map_or(&self.thread, |p| &p.thread));
            self.run.parked.store(true, Ordering::SeqCst);
            let d = tokio::select! {
                d = &mut rx => d.unwrap_or_else(|_| "deny".into()),
                _ = self.run.cancel.cancelled() => {
                    let _ = self.app.resolve_approval(&id, "deny", Some("interrupted"));
                    finish(tools::ToolResult::fail("사용자가 중단했습니다"), None)?;
                    return Err(Stop::Interrupted);
                }
            };
            self.run.parked.store(false, Ordering::SeqCst);
            match d.as_str() {
                "approve" => {}
                "approve_for_turn" => {
                    self.run.approved.lock().unwrap_or_else(|e| e.into_inner()).insert(c.name.clone());
                }
                _ => return finish(tools::ToolResult::fail("사용자가 실행을 거부했습니다"), None),
            }
        }
        let cap = (self.effort.context_limit as usize / 4 * 3).clamp(4096, 32768);
        let emit = |t: &str| self.event("tool.output", json!({"item_id": item, "text": self.app.secrets.redact(t)}));
        let mut seen = None;
        let mut r = match c.name.as_str() {
            "subagent" if self.run.parent.is_none() => self.subagent(&item, &args, cap).await,
            n if crate::media::task_of(n).is_some() => {
                self.run.parked.store(true, Ordering::SeqCst);
                let r = crate::media::run(&self.app, &self.entry.id, root, &c.name, &args, &self.run.cancel, &emit).await;
                self.run.parked.store(false, Ordering::SeqCst);
                r.unwrap_or_else(tools::ToolResult::fail)
            }
            "view_image" if self.entry.capabilities.vision => match self.look(root, &args).await {
                Ok(p) => {
                    let r = tools::ToolResult {
                        files: vec![json!({"path": p, "kind": if crate::media::is_video(&p) { "video" } else { "image" }})],
                        ..tools::ToolResult::done("The image is attached below.".into(), false)
                    };
                    self.saw(&p);
                    seen = Some(p);
                    r
                }
                Err(e) => tools::ToolResult::fail(e),
            },
            _ => {
                let ctx = tools::Ctx {
                    root,
                    store: &self.app.store,
                    stop: &self.run.cancel,
                    cap,
                    emit: &emit,
                    paths: &self.app.paths,
                    thread: &self.thread,
                    extra: &extra,
                    services,
                };
                tools::execute(&ctx, &c.name, &args).await
            }
        };
        r.output = self.app.secrets.redact(&r.output);
        let mut m = r.exit_code.map(|n| format!("exit code: {n}\n{}", r.output));
        if let Some(m) = m.as_mut().filter(|_| !services && no_bus(&r.output)) {
            m.push_str("\n(Note: `systemctl --user` is off for this project. Only the user can turn it on, in the app: workspace settings > '사용자 서비스 접근'. If the request needs it, tell the user that.)");
        } else if let Some(m) = m.as_mut().filter(|_| !r.ok && blocked(&r.output)) {
            m.push_str("\n(Note: commands can write only inside the project and $TMPDIR, and cannot use Unix sockets. If that is the cause, work inside those places instead.)");
        }
        finish(r, m)?;
        if let Some(p) = seen {
            self.app.store.push_history(&self.thread, &model::image(&p))?;
        }
        if self.run.cancel.is_cancelled() {
            Err(Stop::Interrupted)
        } else {
            Ok(())
        }
    }

    /// 지금 쓸 수 있는 추가 도구. 설정은 실행 중에도 바뀔 수 있다.
    fn extras(&self) -> tools::Extras {
        let c = self.app.config();
        let shown = |id: &str| c.doc["profiles"].as_array().is_some_and(|a| a.iter().any(|p| p["id"] == id && p["hidden"] != true));
        let agents = c.cfg.catalog.iter().filter(|e| (shown(&e.id) || e.id == self.entry.id) && c.cfg.instance(&e.id).is_some_and(|b| !b.media()));
        tools::Extras {
            view: self.entry.capabilities.vision,
            media: crate::media::available(&self.app, &self.entry.id),
            ffmpeg: crate::media::ffmpeg(&self.app).is_some(),
            agents: self.run.parent.is_none().then(|| agents.map(|e| (e.name.clone(), e.efforts.iter().map(|x| x.id.clone()).collect())).collect()),
        }
    }

    /// 볼 이미지를 확인하고 실제 경로를 돌려준다
    async fn look(&self, root: &std::path::Path, a: &Value) -> Result<String, String> {
        let p = tools::resolve(root, a["path"].as_str().ok_or("path 가 필요합니다")?)?;
        let p = p.to_str().ok_or("경로가 UTF-8 이 아닙니다")?.to_string();
        self.picture(&p).await.map(|_| p)
    }
    /// 모델에 보낼 크기로 줄인 JPEG
    async fn picture(&self, path: &str) -> Result<String, String> {
        let _g = self.app.preview_lock.lock().await;
        use base64::Engine;
        if crate::media::is_video(path) {
            let b = crate::media::frame(&self.app, path).await?;
            return Ok(format!("data:image/jpeg;base64,{}", base64::engine::general_purpose::STANDARD.encode(b)));
        }
        let (dir, p) = (self.app.paths.state.join("previews"), path.to_string());
        let r = tokio::task::spawn_blocking(move || {
            let v = crate::files::preview(&dir, &p, 1024).map_err(|e| e.message)?;
            std::fs::read(v["preview_path"].as_str().unwrap_or("")).map_err(|e| e.to_string())
        });
        let b = r.await.map_err(|_| "이미지를 읽을 수 없습니다".to_string())??;
        Ok(format!("data:image/jpeg;base64,{}", base64::engine::general_purpose::STANDARD.encode(b)))
    }
    /// 대화 기록의 이미지 경로를 그림으로 바꾼다. 오래된 것과 볼 수 없는 것은 글로 둔다.
    async fn attach(&self, mut input: Vec<Value>) -> Vec<Value> {
        let mut left = if self.entry.capabilities.vision { 4 } else { 0 };
        for i in input.iter_mut().rev().filter(|i| model::is_image(i)) {
            let path = i["content"].as_array().into_iter().flatten().find_map(|c| c["path"].as_str()).unwrap_or("").to_string();
            let url = if left > 0 { self.picture(&path).await.ok() } else { None };
            left -= url.is_some() as i32;
            let text = message_text(i);
            *i = match url {
                Some(u) => {
                    json!({"type":"message","role":"user","content":[{"type":"input_text","text":text},{"type":"input_image","image_url":u}]})
                }
                None => model::user(&format!("{text} (not attached)")),
            };
        }
        input
    }

    /// 다른 에이전트에게 일을 맡기고 마지막 답을 돌려받는다
    async fn subagent(&self, item: &str, a: &Value, cap: usize) -> tools::ToolResult {
        self.run.parked.store(true, Ordering::SeqCst);
        let r = self.delegate(item, a, cap).await;
        self.run.parked.store(false, Ordering::SeqCst);
        r.unwrap_or_else(tools::ToolResult::fail)
    }
    async fn delegate(&self, item: &str, a: &Value, cap: usize) -> Result<tools::ToolResult, String> {
        let task = a["task"].as_str().filter(|s| !s.trim().is_empty()).ok_or("task 가 필요합니다")?;
        let c = self.app.config();
        let entry = match a["profile"].as_str().filter(|s| !s.trim().is_empty()) {
            Some(n) => c.cfg.by_alias(n).ok_or_else(|| {
                let all: Vec<_> = self.extras().agents.unwrap_or_default().into_iter().map(|x| x.0).collect();
                format!("'{n}' 프로파일이 없습니다. 쓸 수 있는 프로파일: {}", all.join(", "))
            })?,
            None => &self.entry,
        };
        let same = if entry.id == self.entry.id { &self.effort.id } else { &entry.default_effort };
        let thinking = a["thinking"].as_str().filter(|t| !t.is_empty()).unwrap_or(same);
        if !entry.efforts.iter().any(|e| e.id == thinking) {
            return Err(format!("이 프로파일이 허용하는 thinking: {}", entry.efforts.iter().map(|e| e.id.as_str()).collect::<Vec<_>>().join(", ")));
        }
        let title: String = task.trim().lines().next().unwrap_or("").chars().take(40).collect();
        let th = self.app.store.create_thread(&self.project, Some(&title), Some(&self.thread)).map_err(|e| e.to_string())?;
        let child = th["id"].as_str().unwrap_or("").to_string();
        let parent = Parent { thread: self.thread.clone(), turn: self.run.turn_id.clone(), item: item.into(), approved: self.run.approved.clone() };
        let mut rx = self.app.watch_seq(&child);
        let ask = crate::store::Queued { client_id: item.into(), text: task.into(), profile_id: entry.id.clone(), thinking: thinking.to_string() };
        self.app.start_turn_for(Some(parent), &child, &ask, false).map_err(|e| e.message)?;
        self.event("subagent.started", json!({"item_id": item, "thread_id": child, "profile_id": entry.id, "profile": entry.name, "thinking": thinking}));
        let run = self.app.running_turn(&child);
        let (mut cur, mut answer, mut stopped) = (0, String::new(), false);
        loop {
            rx.borrow_and_update();
            let evs = self.app.store.events_after(&child, cur).map_err(|e| e.to_string())?;
            let more = !evs.is_empty();
            for e in evs {
                cur = e.seq;
                let d = || serde_json::from_str::<Value>(&e.data).unwrap_or(Value::Null);
                match e.kind.as_str() {
                    "tool.started" => self.event("tool.output", json!({"item_id": item, "text": format!("{}\n", d()["summary"].as_str().unwrap_or(""))})),
                    "message.completed" => answer = d()["text"].as_str().unwrap_or("").into(),
                    "turn.completed" => {
                        self.app.forget_thread(&child);
                        let d = d();
                        let text = clip_middle(&answer, cap);
                        let short = text.len() < answer.len();
                        return Ok(match d["status"].as_str() {
                            Some("completed") => tools::ToolResult::done(text, short),
                            Some("interrupted") => tools::ToolResult::fail(format!("서브에이전트가 중단됐습니다\n{text}")),
                            _ => tools::ToolResult::fail(format!("서브에이전트가 실패했습니다: {}\n{text}", d["error"].as_str().unwrap_or(""))),
                        });
                    }
                    _ => {}
                }
            }
            if more {
                continue;
            }
            tokio::select! {
                r = rx.changed() => if r.is_err() { return Err("서브에이전트의 상태를 알 수 없습니다".into()) },
                _ = self.run.cancel.cancelled(), if !stopped => {
                    stopped = true;
                    if let Some(r) = &run {
                        r.stop(self.run.reason.load(Ordering::SeqCst));
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------ 컨텍스트 압축

    async fn compact_if_needed(&mut self, fixed: u64) -> Step<Vec<Value>> {
        let items = model::normalize(self.app.store.history(&self.thread)?);
        let size = |v: &[Value]| v.iter().map(item_tokens).sum::<u64>();
        let before = self.scaled(fixed + size(&items));
        let limit = self.effort.compact_at.min(self.effort.context_limit.saturating_sub(256));
        // 지침·도구 정의가 대부분이면 압축해도 줄지 않는다
        if before <= limit || items.len() < 2 || self.scaled(size(&items)) < limit / 3 {
            return Ok(items);
        }
        // 최근 항목은 기준의 1/4 까지 원문을 유지한다. 도구 호출과 결과는 갈라놓지 않는다.
        let keep = ((limit / 4) as f64 / self.ratio) as u64;
        let (mut cut, mut acc) = (items.len(), 0);
        for (i, it) in items.iter().enumerate().rev() {
            acc += item_tokens(it);
            if acc > keep {
                break;
            }
            if it["type"] != "function_call_output" {
                cut = i;
            }
        }
        let (old, tail) = items.split_at(cut.max(1));
        let ratio = self.ratio;
        let bytes = |t: u64| (t as f64 / ratio) as usize * 3;
        // 생각을 끌 수 없는 모델은 생각에 한도를 다 쓰고 요약을 못 남길 수 있어 여유를 준다
        let spare = if self.entry.no_thinking.is_some() { 0 } else { (self.effort.context_limit / 4).min(4096) };
        let out = self.effort.max_output_tokens.min(limit / 8 + spare).max(256);
        let summary = self.summarize(old, bytes(self.effort.context_limit.saturating_sub(out + 1024)), out).await?;
        let clean = [REQUEST_MARK, PROGRESS_MARK, CONTINUE].iter().fold(summary, |s, m| s.replace(m, "\n"));
        let summary = clip_middle(&clean, bytes(limit / 8).max(1024));
        // 진행 중인 요청의 원문은 요약에만 맡기지 않는다
        let asked = pending_request(old, tail);
        let text = match asked {
            Some(u) => format!("{SUMMARY_MARK}{REQUEST_MARK}{}{PROGRESS_MARK}{summary}{CONTINUE}", clip_middle(&u, bytes(limit / 8).max(1024))),
            None => format!("{SUMMARY_MARK}\n{summary}"),
        };
        let mut new = vec![model::user(&text)];
        new.extend_from_slice(tail);
        self.app.store.replace_history(&self.thread, &new)?;
        let after = self.scaled(fixed + size(&new));
        self.event("context.compacted", json!({"before_tokens": before, "after_tokens": after}));
        Ok(new)
    }

    async fn summarize(&mut self, old: &[Value], cap: usize, out: u64) -> Step<String> {
        let per = (cap / old.len().max(1)).max(2000);
        let mut t = String::new();
        for i in old {
            let (who, x) = match i["type"].as_str() {
                Some("function_call") => ("도구 호출", format!("{} {}", i["name"].as_str().unwrap_or(""), i["arguments"].as_str().unwrap_or(""))),
                Some("function_call_output") => ("도구 결과", i["output"].as_str().unwrap_or("").to_string()),
                _ => (if i["role"] == "user" { "사용자" } else { "에이전트" }, message_text(i)),
            };
            t.push_str(&format!("## {who}\n{}\n\n", clip_middle(&x, per)));
        }
        let t = clip_middle(&t, cap);
        let mut req = self.request(COMPACT_PROMPT.into(), vec![model::user(&t)], vec![], out, Purpose::Compact);
        if let Some(p) = &self.entry.no_thinking {
            (req.effort, req.params) = ("off".into(), p.clone());
        }
        let app = self.app.clone();
        let seat = self.seat(&app).await?;
        let ep = self.app.endpoint(&self.backend)?;
        let r = self.or_cancel(collect(&ep, &req)).await?;
        drop(seat);
        match r {
            Ok((s, u)) if !s.trim().is_empty() => {
                self.used.0 += u.0;
                self.used.1 += u.1;
                Ok(s)
            }
            other => {
                // 요약 모델이 실패해도 작업은 이어 간다: 앞뒤 원문을 줄여서 남긴다
                let why = other.err().map_or("본문이 비어 있음".into(), |e| self.app.secrets.redact(&e.message).to_string());
                log(format!("요약 실패, 원문을 줄여 대신합니다: {why}"));
                Ok(format!("(자동 요약 실패. 원문 일부)\n{}", clip_middle(&t, (out as usize * 3).max(2000))))
            }
        }
    }
}

/// 엔진이 바쁘다고 할 때 기다려 보는 시간
fn busy_limit() -> Duration {
    let t = std::env::var("TETHER_TEST_BUSY_MS").ok().filter(|_| crate::adapters::testing()).and_then(|v| v.parse().ok());
    Duration::from_millis(t.unwrap_or(180_000))
}

/// 사용자 systemd 에 연결하지 못했는가
fn no_bus(out: &str) -> bool {
    let o = out.to_lowercase();
    o.contains("failed to connect to") && (o.contains("bus") || o.contains("systemd"))
}

/// 쓰기 제한에 걸렸을 법한 오류인가
fn blocked(out: &str) -> bool {
    let o = out.to_lowercase();
    ["permission denied", "permissionerror", "eacces", "operation not permitted"].iter().any(|k| o.contains(k))
}

/// 요약할 부분에 있는 진행 중인 요청과, 그 뒤에 끼워 넣은 지시. 원문이 남는 부분에 요청이 있으면 None
fn pending_request(old: &[Value], tail: &[Value]) -> Option<String> {
    let asks = |v: &[Value]| v.iter().filter(|i| i["role"] == "user" && !model::is_image(i)).map(message_text).collect::<Vec<_>>();
    let base = |t: &String| !t.starts_with(STEER_MARK);
    if asks(tail).iter().any(base) {
        return None;
    }
    let old = asks(old);
    let at = old.iter().rposition(base)?;
    let first = request_in(&old[at]);
    let all: Vec<String> = first.into_iter().chain(old[at + 1..].iter().cloned()).collect();
    (!all.is_empty()).then(|| all.join("\n\n"))
}

/// 사용자의 글에서 요청 원문을 꺼낸다. 직전 압축이 만든 글이면 그 안에 보존한 원문을 이어받는다.
fn request_in(text: &str) -> Option<String> {
    if !text.starts_with(SUMMARY_MARK) {
        return Some(text.to_string());
    }
    let r = text.split_once(REQUEST_MARK)?.1;
    Some(r.split_once(PROGRESS_MARK).map_or(r, |x| x.0).to_string())
}

/// 엔진이 생각을 본문으로 흘리면 한 줄짜리 `</think>` 앞까지가 생각이다. 코드 블록 안의 것은 건드리지 않는다.
fn without_thought(s: &str) -> &str {
    let (mut at, mut fenced, mut cut) = (0, false, 0);
    for l in s.split_inclusive('\n') {
        at += l.len();
        match l.trim() {
            x if x.starts_with("```") => fenced = !fenced,
            "</think>" if !fenced => cut = at,
            _ => {}
        }
    }
    let rest = s[cut..].trim_start();
    if cut == 0 || rest.is_empty() {
        s
    } else {
        rest
    }
}

/// 스트림을 끝까지 모아 본문만 돌려준다. 길이 한도로 끝나도 본문은 쓸 수 있다.
pub async fn collect(ep: &Endpoint, req: &ModelRequest) -> Result<(String, (u64, u64)), ModelError> {
    let (tx, mut rx) = mpsc::channel(256);
    let gather = async {
        let (mut s, mut u) = (String::new(), (0, 0));
        while let Some(e) = rx.recv().await {
            match e {
                ModelEvent::Text(t) if s.len() < MAX_TEXT => s.push_str(&t),
                ModelEvent::Usage { input, output } => u = (input, output),
                _ => {}
            }
        }
        (s, u)
    };
    let (r, x) = tokio::join!(model::run(ep, req, tx), gather);
    r.map(|_| (without_thought(&x.0).to_string(), x.1))
}

pub fn test_request(entry: &CatalogEntry, e: &Effort) -> ModelRequest {
    ModelRequest {
        model: entry.model.clone(),
        instructions: "You are a connection test. Follow the user's instruction exactly.".into(),
        input: vec![model::user("Reply with the single word OK.")],
        tools: vec![],
        effort: e.id.clone(),
        reasoning: entry.capabilities.reasoning,
        max_output_tokens: e.max_output_tokens.min(1024),
        sampling: entry.sampling.clone(),
        params: Map::clone(&e.params),
        purpose: Purpose::Test,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn leaked_thought_is_removed() {
        assert_eq!(without_thought("초안\n</think>\n\n답\n둘째 줄"), "답\n둘째 줄");
        for s in ["답", "", "본문의 `</think>` 는 글자", "```\n</think>\n```\n답", "생각만\n</think>\n"] {
            assert_eq!(without_thought(s), s);
        }
    }

    #[test]
    fn request_survives_repeated_compaction() {
        let ask = "세 파일을 읽어줘\n\n둘째 문단";
        let once = format!("{SUMMARY_MARK}{REQUEST_MARK}{ask}{PROGRESS_MARK}하나 읽음{CONTINUE}");
        assert_eq!(request_in(ask).as_deref(), Some(ask));
        assert_eq!(request_in(&once).as_deref(), Some(ask));
        // 0.2.1 까지의 형식: 원문이 맨 뒤에 있었다
        assert_eq!(request_in(&format!("{SUMMARY_MARK}\n요약{REQUEST_MARK}{ask}")).as_deref(), Some(ask));
        assert_eq!(request_in(&format!("{SUMMARY_MARK}\n요약만")), None);
        assert!(once.trim_end().ends_with("final answer now."));
    }

    #[test]
    fn steered_text_does_not_replace_the_request() {
        let u = |t: &str| model::user(t);
        let steer = u(&format!("{STEER_MARK}탭으로"));
        let old = [u("처음"), model::assistant("답"), u("고쳐 줘"), steer.clone()];
        let got = pending_request(&old, std::slice::from_ref(&steer)).unwrap();
        assert!(got.starts_with("고쳐 줘\n\n") && got.ends_with("탭으로"), "{got}");
        assert_eq!(pending_request(&old, &[u("새 요청")]), None);
        // 다시 압축해도 둘 다 남는다
        let again = u(&format!("{SUMMARY_MARK}{REQUEST_MARK}{got}{PROGRESS_MARK}함{CONTINUE}"));
        assert_eq!(pending_request(&[again], &[]).unwrap(), got);
    }
}
