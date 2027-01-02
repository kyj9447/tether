//! 연결 하나의 JSON-RPC 처리.
use crate::app::*;
use crate::backend;
use crate::config;
use crate::store::{Project, Queued};
use crate::util::*;
use crate::{adapters, agent, engine, files, http_model, hub, jobs, model, models, sys};
use serde_json::{json, Map, Value};
use std::collections::HashMap;
use std::path::Path;
use std::sync::Arc;
use std::time::Instant;
use tokio::io::{AsyncBufReadExt, AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt, BufReader};
use tokio::sync::{broadcast, mpsc};
use tokio::task::{AbortHandle, JoinHandle, JoinSet};

type P = Map<String, Value>;
type Out = mpsc::Sender<Arc<str>>;

pub enum Line {
    Data(Vec<u8>),
    Eof,
    TooLong,
}

/// 도중에 취소돼도 읽은 만큼 b 에 남으므로 select 안에서 이어 부를 수 있다.
pub async fn read_line<R: AsyncRead + Unpin>(r: &mut BufReader<R>, b: &mut Vec<u8>) -> std::io::Result<Line> {
    let room = (MAX_LINE + 1).saturating_sub(b.len()) as u64;
    (&mut *r).take(room).read_until(b'\n', b).await?;
    if b.last() == Some(&b'\n') {
        b.pop();
        Ok(Line::Data(std::mem::take(b)))
    } else if b.len() > MAX_LINE {
        Ok(Line::TooLong)
    } else {
        Ok(Line::Eof) // 끊긴 마지막 줄은 버린다
    }
}

pub async fn serve<R, W>(app: Arc<App>, r: R, mut w: W)
where
    R: AsyncRead + Unpin,
    W: AsyncWrite + Unpin + Send + 'static,
{
    // 느린 클라이언트는 여기서 막히고, 구독은 저장소에서 이어 읽으므로 메모리가 쌓이지 않는다
    let (out, mut rx) = mpsc::channel::<Arc<str>>(64);
    let writer = tokio::spawn(async move {
        while let Some(l) = rx.recv().await {
            if w.write_all(l.as_bytes()).await.is_err() || w.write_all(b"\n").await.is_err() {
                return;
            }
            if rx.is_empty() && w.flush().await.is_err() {
                return;
            }
        }
        let _ = w.shutdown().await;
    });
    let mut c = Conn { app: app.clone(), out: out.clone(), hello: false, subs: HashMap::new(), watch: None };
    let mut jobs = JoinSet::new();
    let mut r = BufReader::new(r);
    let mut partial = vec![];
    loop {
        let line = tokio::select! {
            // 처리 중인 요청이 너무 많으면 끝날 때까지 더 읽지 않는다
            l = read_line(&mut r, &mut partial), if jobs.len() < MAX_JOBS => l,
            _ = out.closed() => break,
            Some(_) = jobs.join_next() => continue,
        };
        let line = match line {
            Ok(Line::Data(b)) => b,
            Ok(Line::TooLong) => {
                let e = RpcError::invalid("요청 한 줄이 4 MiB 를 넘습니다");
                let _ = out.send(reply(Value::Null, Err(e))).await;
                break;
            }
            _ => break,
        };
        if line.iter().all(u8::is_ascii_whitespace) {
            continue;
        }
        c.handle(&line, &mut jobs).await;
    }
    if c.hello {
        app.left();
    }
    // 이미 받은 요청의 응답은 내보내고 닫는다. 턴은 계속 돈다.
    for (_, h) in c.subs.drain() {
        h.abort();
    }
    if let Some(h) = c.watch.take() {
        h.abort();
    }
    drop(c);
    drop(out);
    while jobs.join_next().await.is_some() {}
    let _ = tokio::time::timeout(std::time::Duration::from_secs(10), writer).await;
}

fn reply(id: Value, r: RpcResult) -> Arc<str> {
    let s = match r {
        Ok(v) => json!({"jsonrpc": "2.0", "id": id, "result": v}).to_string(),
        Err(e) => json!({"jsonrpc": "2.0", "id": id, "error": e.to_json()}).to_string(),
    };
    if s.len() >= MAX_LINE {
        return json!({"jsonrpc": "2.0", "id": id, "error": RpcError::internal("응답이 너무 큽니다").to_json()}).to_string().into();
    }
    s.into()
}

/// 한 접속에서 동시에 처리하는 요청 수
const MAX_JOBS: usize = 64;
const MAX_CLIENTS: usize = 64;

struct Conn {
    app: Arc<App>,
    out: Out,
    hello: bool,
    subs: HashMap<String, JoinHandle<()>>,
    watch: Option<AbortHandle>,
}

// ---------------------------------------------------------------- 매개변수

fn s<'a>(p: &'a P, k: &str) -> RpcResult<&'a str> {
    p.get(k).and_then(Value::as_str).ok_or_else(|| RpcError::invalid(format!("{k} 문자열이 필요합니다")))
}
fn opt_s<'a>(p: &'a P, k: &str) -> RpcResult<Option<&'a str>> {
    match p.get(k) {
        None | Some(Value::Null) => Ok(None),
        Some(Value::String(x)) => Ok(Some(x)),
        _ => Err(RpcError::invalid(format!("{k} 는 문자열이어야 합니다"))),
    }
}
fn opt_i(p: &P, k: &str) -> RpcResult<Option<i64>> {
    match p.get(k) {
        None | Some(Value::Null) => Ok(None),
        Some(v) => v.as_i64().map(Some).ok_or_else(|| RpcError::invalid(format!("{k} 는 정수여야 합니다"))),
    }
}
fn i(p: &P, k: &str) -> RpcResult<i64> {
    opt_i(p, k)?.ok_or_else(|| RpcError::invalid(format!("{k} 정수가 필요합니다")))
}
fn opt_b(p: &P, k: &str) -> RpcResult<Option<bool>> {
    match p.get(k) {
        None | Some(Value::Null) => Ok(None),
        Some(Value::Bool(b)) => Ok(Some(*b)),
        _ => Err(RpcError::invalid(format!("{k} 는 true 또는 false 여야 합니다"))),
    }
}
fn restart_now(p: &P) -> RpcResult<bool> {
    match opt_s(p, "restart")? {
        None | Some("next_start") => Ok(false),
        Some("now") => Ok(true),
        _ => Err(RpcError::invalid("restart 는 next_start 또는 now 여야 합니다")),
    }
}
fn name_of<'a>(p: &'a P, k: &str) -> RpcResult<&'a str> {
    let n = s(p, k)?.trim();
    if n.is_empty() || n.chars().count() > 200 {
        return Err(RpcError::invalid(format!("{k} 는 1~200자여야 합니다")));
    }
    Ok(n)
}

impl Conn {
    async fn handle(&mut self, line: &[u8], jobs: &mut JoinSet<()>) {
        let v: Value = match serde_json::from_slice(line) {
            Ok(v) => v,
            Err(_) => {
                let mut e = RpcError::invalid("JSON 을 해석할 수 없습니다").to_json();
                e["code"] = json!(-32700);
                let _ = self.out.send(json!({"jsonrpc": "2.0", "id": null, "error": e}).to_string().into()).await;
                return;
            }
        };
        let id = v["id"].clone();
        if id.is_null() && v["method"].is_string() {
            return; // 앱이 보낸 알림은 정의돼 있지 않다
        }
        let (Some(method), true) = (v["method"].as_str(), id.is_i64()) else {
            let _ = self.out.send(reply(Value::Null, Err(RpcError::invalid("정수 id 와 method 가 필요합니다")))).await;
            return;
        };
        let params = match &v["params"] {
            Value::Null => P::new(),
            Value::Object(o) => o.clone(),
            _ => {
                let _ = self.out.send(reply(id, Err(RpcError::invalid("params 는 객체여야 합니다")))).await;
                return;
            }
        };
        if !self.hello {
            let text = |k: &str| params.get(k).and_then(Value::as_str).unwrap_or("");
            let mut kind = "unsupported_protocol";
            let why = if method != "system.hello" {
                "먼저 system.hello 를 보내야 합니다".to_string()
            } else if params.get("protocol").and_then(Value::as_i64) != Some(PROTOCOL) {
                format!("지원하지 않는 프로토콜입니다. 서버는 {PROTOCOL} 을 씁니다")
            } else if text("client") == "tether-android" && version_lt(text("client_version"), VERSION) {
                kind = "client_outdated";
                format!("앱 {} 이 서버 {VERSION} 보다 낮아 연결할 수 없습니다. 앱을 업데이트하세요: {APP_URL}", text("client_version"))
            } else if self.app.clients() >= MAX_CLIENTS {
                kind = "busy";
                format!("접속이 너무 많습니다 (최대 {MAX_CLIENTS}개). 다른 기기의 연결을 끊고 다시 시도하세요")
            } else {
                self.hello = true;
                self.app.joined();
                let _ = self.out.send(reply(id, Ok(self.hello_result()))).await;
                return;
            };
            // 어느 쪽을 올려야 하는지 앱이 판단할 수 있게 서버의 버전과 앱 주소를 함께 준다
            let mut e = RpcError::new(kind, why).to_json();
            for (k, v) in [("protocol", json!(PROTOCOL)), ("server_version", json!(VERSION)), ("update_url", json!(APP_URL))] {
                e["data"][k] = v;
            }
            let _ = self.out.send(json!({"jsonrpc": "2.0", "id": id, "error": e}).to_string().into()).await;
            return;
        }
        match method {
            // 연결 상태를 바꾸는 것은 순서대로 처리한다
            "system.hello" => {
                let _ = self.out.send(reply(id, Ok(self.hello_result()))).await;
            }
            "events.subscribe" => self.subscribe(id, &params).await,
            "events.unsubscribe" => {
                let r = match s(&params, "thread_id") {
                    Ok(t) => {
                        self.unsubscribe(t).await;
                        Ok(json!({}))
                    }
                    Err(e) => Err(e),
                };
                let _ = self.out.send(reply(id, r)).await;
            }
            "threads.watch" => {
                if self.watch.is_none() {
                    self.watch = Some(tokio::spawn(watch(self.app.clone(), self.app.changes.subscribe(), self.out.clone())).abort_handle());
                }
                let _ = self.out.send(reply(id, Ok(json!({})))).await;
            }
            // 오래 걸릴 수 있는 것은 다른 요청을 막지 않게 따로 처리한다
            m if SLOW.contains(&m) => {
                let (app, out, m) = (self.app.clone(), self.out.clone(), m.to_string());
                jobs.spawn(async move {
                    let r = slow(app, &m, params).await;
                    let _ = out.send(reply(id, r)).await;
                });
            }
            "system.update" => {
                self.app.ask_update();
                let _ = self.out.send(reply(id, Ok(json!({})))).await;
            }
            "system.shutdown" => {
                let r = opt_b(&params, "force").and_then(|f| self.app.close(f == Some(true)));
                let ok = r.is_ok();
                let _ = self.out.send(reply(id, r.map(|_| json!({})))).await;
                if ok {
                    self.app.shutdown.cancel();
                }
            }
            m => {
                let r = fast(&self.app, m, &params);
                let _ = self.out.send(reply(id, r)).await;
            }
        }
    }

    fn hello_result(&self) -> Value {
        json!({"protocol": PROTOCOL, "server_version": VERSION, "server_id": self.app.server_id,
               "active_turns": self.app.active_turns(),
               "capabilities": ["events.replay", "threads.watch", "profiles", "monitor", "subagents", "media", "engine.install", "model.install", "file.preview", "media.setup", "media.trial", "system.shutdown", "system.update"]})
    }

    async fn unsubscribe(&mut self, thread: &str) {
        if let Some(h) = self.subs.remove(thread) {
            h.abort();
            let _ = h.await; // 응답 뒤에 이전 구독의 이벤트가 나가지 않게 한다
        }
    }

    async fn subscribe(&mut self, id: Value, p: &P) {
        let r = (|| {
            let t = s(p, "thread_id")?;
            let after = opt_i(p, "after_seq")?.unwrap_or(0).max(0);
            let last = self.app.store.last_seq(t)?.ok_or_else(|| RpcError::not_found("세션을 찾을 수 없습니다"))?;
            Ok((t.to_string(), after, last))
        })();
        let (thread, after, last) = match r {
            Ok(x) => x,
            Err(e) => {
                let _ = self.out.send(reply(id, Err(e))).await;
                return;
            }
        };
        self.unsubscribe(&thread).await;
        let _ = self.out.send(reply(id, Ok(json!({"last_seq": last})))).await;
        let (app, out, t) = (self.app.clone(), self.out.clone(), thread.clone());
        let h = tokio::spawn(async move {
            // 알림은 깨우는 용도로만 쓰고 내용은 항상 저장소에서 순서대로 읽는다.
            // 읽기 전에 알림 상태를 소비하므로 그 사이의 새 이벤트도 놓치지 않는다.
            let mut rx = app.watch_seq(&t);
            let mut cur = after;
            loop {
                rx.borrow_and_update();
                let evs = match app.store.events_after(&t, cur) {
                    Ok(v) => v,
                    Err(e) => return log(format!("이벤트를 읽지 못했습니다: {e}")),
                };
                if evs.is_empty() {
                    if rx.changed().await.is_err() {
                        return;
                    }
                    continue;
                }
                for e in evs {
                    cur = e.seq;
                    if out.send(e.to_line(&t).into()).await.is_err() {
                        return;
                    }
                }
            }
        });
        self.subs.insert(thread, h);
    }
}

async fn watch(app: Arc<App>, mut rx: broadcast::Receiver<Arc<str>>, out: Out) {
    loop {
        match rx.recv().await {
            Ok(l) => {
                if out.send(l).await.is_err() {
                    return;
                }
            }
            // 밀려서 빠뜨렸으면 최근 대화의 현재 상태를 모두 다시 보낸다
            Err(broadcast::error::RecvError::Lagged(_)) => {
                rx = rx.resubscribe();
                for t in app.store.threads(None, None, None, 200, None).map(|x| x.0).unwrap_or_default() {
                    if out.send(changed_line(&t).into()).await.is_err() {
                        return;
                    }
                }
                for j in app.jobs.list()["items"].as_array().into_iter().flatten() {
                    if out.send(jobs::line(j).into()).await.is_err() {
                        return;
                    }
                }
            }
            Err(_) => return,
        }
    }
}

// ---------------------------------------------------------------- 메서드

fn thread_of(app: &App, id: &str) -> RpcResult {
    app.store.thread(id)?.ok_or_else(|| RpcError::not_found("세션을 찾을 수 없습니다"))
}

fn fast(app: &Arc<App>, m: &str, p: &P) -> RpcResult {
    match m {
        "adapter.list" => Ok(json!({"adapters": adapters::all().iter().map(|a| a.to_json()).collect::<Vec<_>>()})),
        "config.get" => {
            let c = app.config();
            Ok(json!({"revision": c.revision, "document": c.doc, "pending_restart": app.pending_restart()}))
        }
        "config.history" => Ok(json!({"items": app.store.config_history(opt_i(p, "limit")?.unwrap_or(50).clamp(1, 500))?})),
        "secret.set" => {
            app.secrets.set(s(p, "name")?, s(p, "value")?)?;
            Ok(json!({}))
        }
        "secret.list" => Ok(json!({"names": app.secrets.names()})),
        "profile.status" => {
            let c = app.config();
            let active = app.active_by_backend();
            let mut items: Vec<Value> = vec![];
            for e in &c.cfg.catalog {
                let Some(b) = c.cfg.backend(&e.backend_id) else {
                    continue;
                };
                let n = active.get(&b.id).copied().unwrap_or(0);
                let mut x = if b.managed() {
                    let st = app.backends.get(&b.id).map(|i| i.status());
                    backend::status_json(&e.id, &st.unwrap_or(backend::Status { state: "stopped", pid: None, error: None, since: 0 }), n)
                } else {
                    unmanaged_status(b, n)
                };
                x["id"] = json!(e.id);
                // 같은 엔진 프로세스를 함께 쓰는 프로파일은 이 값이 같다
                x["instance"] = json!(b.id);
                items.push(x);
            }
            // 설정에서 지웠지만 아직 도는 엔진도 숨기지 않는다
            for id in app.backends.running().into_keys().filter(|id| c.cfg.backend(id).is_none()) {
                if let Some(x) = app.backends.get(&id) {
                    items.push(backend::status_json(&id, &x.status(), active.get(&id).copied().unwrap_or(0)));
                }
            }
            Ok(json!({"items": items}))
        }
        "profile.logs" => {
            let c = app.config();
            let id = s(p, "id")?;
            let id = c.cfg.entry(id).map_or(id, |e| &e.backend_id);
            if c.cfg.backend(id).is_none() && app.backends.get(id).is_none() {
                return Err(RpcError::not_found("백엔드를 찾을 수 없습니다"));
            }
            let mut lines = app.backends.logs(id, opt_i(p, "limit")?.unwrap_or(200).clamp(1, 2000) as usize);
            // 전송 한도 안에서 최근 줄을 우선한다
            let mut total = 0;
            let keep = lines
                .iter()
                .rev()
                .take_while(|l| {
                    total += l.len() * 2 + 8;
                    total < 3 << 20
                })
                .count();
            lines.drain(..lines.len() - keep);
            Ok(json!({"lines": lines}))
        }
        "job.list" => Ok(app.jobs.list()),
        "job.cancel" => {
            if let Some(j) = app.jobs.cancel(s(p, "id")?)? {
                let _ = app.changes.send(jobs::line(&j).into());
            }
            Ok(json!({}))
        }
        "job.retry" => added(app, app.jobs.retry(s(p, "id")?)?),
        "engine.install" => {
            let e = engine::find(s(p, "id")?)?;
            let v = opt_s(p, "variant")?;
            if v.is_some_and(|v| v.is_empty() || v.len() > 40) {
                return Err(RpcError::invalid("variant 가 잘못됐습니다"));
            }
            added(app, app.jobs.add("engine", format!("{} 엔진 설치", engine::name(e.id)), json!({"engine": e.id, "variant": v})))
        }
        "model.list" => Ok(models::list(app)),
        "model.install" => {
            let e = engine::find(s(p, "engine")?)?;
            let (id, v, src) = (s(p, "id")?, s(p, "variant")?, source(p, e.id)?);
            // SnowLLM 과 Strata 의 모델은 저장소가 아니라 엔진이 정한 이름이다
            let ok = |x: &str| {
                !x.is_empty()
                    && x.len() <= 300
                    && !x.starts_with('-')
                    && !x.contains("..")
                    && x.bytes().all(|b| b.is_ascii_alphanumeric() || b"._-/:+@".contains(&b))
            };
            if e.id == "sdcpp" {
                let (family, parts) = (opt_s(p, "family")?, p.get("parts").filter(|v| !v.is_null()));
                let x = hub::setup(app, id, v, family, parts).map_err(RpcError::invalid)?;
                let title = format!("{} 받기", id.rsplit('/').next().unwrap_or(id));
                let params = json!({"engine": e.id, "source": src, "id": id, "variant": v, "family": x.family.id, "parts": x.parts});
                return added(app, app.jobs.add("model", title, params));
            }
            if !(ok(v) && if matches!(e.id, "snowllm" | "strata") { ok(id) } else { hub::valid_repo(id) }) {
                return Err(RpcError::invalid("모델 이름이 올바르지 않습니다"));
            }
            let title = format!("{} 받기", id.rsplit('/').next().unwrap_or(id));
            added(app, app.jobs.add("model", title, json!({"engine": e.id, "source": src, "id": id, "variant": v})))
        }
        "lora.list" => Ok(json!({"items": crate::lora::list(&app.paths)})),
        "lora.install" => {
            let (id, f) = (s(p, "id")?, s(p, "path")?);
            if !hub::valid_repo(id) || !hub::valid_path(f) || !f.ends_with(".safetensors") {
                return Err(RpcError::invalid("LoRA 이름이 올바르지 않습니다"));
            }
            added(app, app.jobs.add("lora", format!("{} 받기", f.rsplit('/').next().unwrap_or(f)), json!({"id": id, "path": f})))
        }
        "media.trial" => {
            let (id, c) = (s(p, "id")?, app.config());
            if !c.cfg.instance(id).is_some_and(|b| b.media()) {
                return Err(RpcError::not_found("이미지·영상 프로파일을 찾을 수 없습니다"));
            }
            let name = c.cfg.entry(id).map_or(id, |e| &e.name);
            added(app, app.jobs.add("trial", format!("{name} 시험 실행"), json!({"engine": "sdcpp", "id": id})))
        }
        "project.delete" => {
            let id = s(p, "id")?;
            let is_ours = |t: &str| app.store.thread(t).ok().flatten().is_some_and(|x| x["project_id"] == id);
            let ok = app.when_idle(is_ours, || Ok(app.store.delete_project(id)?))?;
            if ok {
                Ok(json!({}))
            } else {
                Err(RpcError::not_found("워크스페이스를 찾을 수 없습니다"))
            }
        }
        "thread.list" => {
            let cursor = match opt_s(p, "cursor")? {
                None => None,
                Some(c) => Some(
                    c.split_once(':').and_then(|(a, b)| Some((a.parse().ok()?, b.to_string()))).ok_or_else(|| RpcError::invalid("cursor 가 잘못됐습니다"))?,
                ),
            };
            let lim = opt_i(p, "limit")?.unwrap_or(50).clamp(1, 200) as usize;
            let (items, next) = app.store.threads(opt_s(p, "project_id")?, opt_s(p, "parent_id")?, opt_b(p, "archived")?, lim, cursor)?;
            Ok(json!({"items": items, "next_cursor": next}))
        }
        "thread.create" => {
            let pid = s(p, "project_id")?;
            app.store.project(pid)?.ok_or_else(|| RpcError::not_found("워크스페이스를 찾을 수 없습니다"))?;
            let title = match opt_s(p, "title")? {
                Some(_) => Some(name_of(p, "title")?),
                None => None,
            };
            let t = app.store.create_thread(pid, title, None)?;
            app.changed(t["id"].as_str().unwrap_or(""));
            Ok(t)
        }
        "thread.update" => {
            let id = s(p, "id")?;
            thread_of(app, id)?;
            let title = match opt_s(p, "title")? {
                Some(_) => Some(name_of(p, "title")?),
                None => None,
            };
            app.store.update_thread(id, title, opt_b(p, "archived")?)?;
            app.changed(id);
            thread_of(app, id)
        }
        "thread.delete" => {
            let id = s(p, "id")?;
            let mut t = thread_of(app, id)?;
            app.when_idle(|x| x == id, || Ok(app.store.delete_thread(id)?))?;
            app.forget_thread(id);
            crate::sandbox::sweep(&app.paths, &app.store);
            // 다른 기기의 목록에서도 사라지도록 보관 상태와 deleted 표시를 함께 알린다
            t["archived"] = json!(true);
            t["deleted"] = json!(true);
            let _ = app.changes.send(changed_line(&t).into());
            Ok(json!({}))
        }
        "turn.start" => {
            let (text, client) = (s(p, "text")?, s(p, "client_id")?);
            if client.is_empty() || client.len() > 200 {
                return Err(RpcError::invalid("client_id 는 1~200자여야 합니다"));
            }
            if text.trim().is_empty() {
                return Err(RpcError::invalid("보낼 내용이 없습니다"));
            }
            if Value::from(text).to_string().len() > 3 << 20 {
                return Err(RpcError::invalid("메시지가 너무 깁니다"));
            }
            let q = Queued { client_id: client.into(), text: text.into(), profile_id: s(p, "profile_id")?.into(), thinking: s(p, "thinking")?.into() };
            app.start_turn(s(p, "thread_id")?, q, p.get("queue").is_some_and(|v| v == true))
        }
        "queue.steer" => {
            app.steer(s(p, "thread_id")?, s(p, "client_id")?)?;
            Ok(json!({}))
        }
        "queue.remove" => {
            app.dequeue(s(p, "thread_id")?, s(p, "client_id")?)?;
            Ok(json!({}))
        }
        "turn.interrupt" => {
            let id = s(p, "thread_id")?;
            thread_of(app, id)?;
            if let Some(r) = app.running_turn(id) {
                r.stop(BY_USER);
            }
            Ok(json!({}))
        }
        "approval.respond" => {
            let d = s(p, "decision")?;
            if !["approve", "approve_for_turn", "deny"].contains(&d) {
                return Err(RpcError::invalid("decision 이 잘못됐습니다"));
            }
            app.resolve_approval(s(p, "approval_id")?, d, None)?;
            Ok(json!({}))
        }
        _ => {
            let mut e = RpcError::not_found("없는 메서드입니다");
            e.message = format!("없는 메서드입니다: {}", clip(m, 100));
            Err(e)
        }
    }
}

/// ModelScope 는 GGUF 모델에만 쓴다
fn source(p: &P, engine: &str) -> RpcResult<&'static str> {
    let want = opt_s(p, "source")?.unwrap_or("huggingface");
    let x = hub::SOURCES.iter().find(|x| x.0 == want && (x.0 == "huggingface" || engine == "llama_cpp"));
    x.map(|x| x.0).ok_or_else(|| RpcError::invalid("이 엔진에 쓸 수 없는 배포처입니다"))
}

fn added(app: &App, job: Value) -> RpcResult {
    let _ = app.changes.send(jobs::line(&job).into());
    Ok(json!({"job": job}))
}

const SLOW: [&str; 21] = [
    "system.status",
    "system.monitor",
    "host.info",
    "profile.start",
    "config.validate",
    "config.apply",
    "config.rollback",
    "secret.delete",
    "profile.stop",
    "profile.test",
    "engine.list",
    "engine.remove",
    "model.search",
    "model.files",
    "model.remove",
    "lora.remove",
    "project.list",
    "project.create",
    "project.update",
    "fs.list",
    "file.preview",
];

async fn blocking(f: impl FnOnce() -> RpcResult + Send + 'static) -> RpcResult {
    tokio::task::spawn_blocking(f).await.unwrap_or_else(|_| Err(RpcError::internal("내부 오류가 발생했습니다")))
}

fn write_paths(app: &App, root: &str, v: &Value) -> RpcResult<Vec<String>> {
    let bad = || RpcError::invalid("write_paths 는 16개까지의 폴더 경로여야 합니다");
    let mut out: Vec<String> = vec![];
    for x in v.as_array().filter(|a| a.len() <= 16).ok_or_else(bad)? {
        let p = expand_path(x.as_str().ok_or_else(bad)?)?;
        let real = p.canonicalize().ok().filter(|r| r.is_dir()).ok_or_else(|| RpcError::invalid(format!("폴더를 찾을 수 없습니다: {}", p.display())))?;
        crate::sandbox::check(&app.paths, &real).map_err(RpcError::invalid)?;
        let real = real.to_str().ok_or_else(|| RpcError::invalid("경로가 UTF-8 이 아닙니다"))?.to_string();
        if !out.contains(&real) && !Path::new(&real).starts_with(root) {
            out.push(real);
        }
    }
    Ok(out)
}

async fn project_json(p: &Project) -> Value {
    json!({"id": p.id, "name": p.name, "path": p.path, "approval_policy": p.approval_policy, "default_profile_id": p.default_profile_id,
           "default_thinking": p.default_thinking, "instructions": p.instructions, "write_paths": p.write_paths, "user_services": p.user_services, "git": sys::git(&p.path).await, "created_at": p.created_at})
}

async fn slow(app: Arc<App>, m: &str, p: P) -> RpcResult {
    match m {
        "system.status" => {
            let (persistence, mut warnings) = sys::persistence();
            warnings.extend(crate::sandbox::warning());
            let (total, available) = sys::memory();
            Ok(json!({"uptime_ms": app.started.elapsed().as_millis() as u64, "active_turns": app.active_turns(), "persistence": persistence,
                      "warnings": warnings, "update": app.update_status(), "memory": {"total": total, "available": available}, "gpus": sys::gpus().await}))
        }
        "config.validate" => {
            let doc = p.get("document").cloned().ok_or_else(|| RpcError::invalid("document 가 필요합니다"))?;
            blocking(move || {
                let cfg = match config::parse(&doc) {
                    Ok(c) => c,
                    Err(i) => {
                        return Ok(json!({"ok": false, "issues": i, "plan": {"immediate": [], "restart_required": [], "affected_turns": 0, "memory": []}}))
                    }
                };
                let is = config::validate(&cfg, &app.validation_env());
                Ok(json!({"ok": is.ok(), "issues": is.0, "plan": app.plan(&doc, &cfg)}))
            })
            .await
        }
        "config.apply" => {
            let doc = p.get("document").cloned().ok_or_else(|| RpcError::invalid("document 가 필요합니다"))?;
            app.apply(Some(i(&p, "base_revision")?), doc, restart_now(&p)?, opt_b(&p, "force")? == Some(true), None).await
        }
        "config.rollback" => {
            let rev = i(&p, "revision")?;
            let d = app.store.config_at(rev)?.ok_or_else(|| RpcError::not_found("해당 revision 이 없습니다"))?;
            let doc = config::upgrade(serde_json::from_str(&d).map_err(|_| RpcError::internal("저장된 설정이 손상됐습니다"))?);
            app.apply(opt_i(&p, "base_revision")?, doc, restart_now(&p)?, opt_b(&p, "force")? == Some(true), Some(format!("버전 {rev} 설정 복원"))).await
        }
        "secret.delete" => {
            let n = s(&p, "name")?;
            let _g = app.config_lock.lock().await;
            let c = app.config();
            if let Some(b) = c.cfg.backends.iter().find(|b| b.settings.get("auth_secret").and_then(Value::as_str) == Some(n)) {
                return Err(RpcError::conflict(format!("백엔드 '{}'에서 쓰고 있는 비밀값입니다", b.name)));
            }
            app.secrets.delete(n)?;
            Ok(json!({}))
        }
        "profile.start" => {
            let c = app.config();
            let b = c.cfg.instance(s(&p, "id")?).ok_or_else(|| RpcError::not_found("프로파일을 찾을 수 없습니다"))?;
            if !b.managed() {
                return Err(RpcError::conflict("서버가 관리하지 않는 백엔드라 시작할 수 없습니다"));
            }
            Ok(json!({"state": app.start_backend(b).await?.status().state}))
        }
        "system.monitor" => Ok(crate::monitor::read(&app).await),
        "host.info" => Ok(sys::host(&app.paths).await),
        "profile.stop" => {
            let c = app.config();
            let id = s(&p, "id")?;
            let id = c.cfg.entry(id).map_or(id, |e| &e.backend_id);
            let known = c.cfg.backend(id);
            if known.is_none() && app.backends.get(id).is_none() {
                return Err(RpcError::not_found("백엔드를 찾을 수 없습니다"));
            }
            if known.is_some_and(|b| !b.managed()) {
                return Err(RpcError::conflict("서버가 관리하지 않는 백엔드라 멈출 수 없습니다"));
            }
            if app.active_by_backend().get(id).copied().unwrap_or(0) > 0 {
                if opt_b(&p, "force")? != Some(true) {
                    return Err(RpcError::busy("이 백엔드를 쓰는 작업이 진행 중입니다"));
                }
                app.stop_turns_on(id, BY_USER).await;
            }
            Ok(json!({"state": app.backends.stop(id).await}))
        }
        "profile.test" => backend_test(app, &p).await,
        "engine.list" => Ok(engine::list(&app).await),
        "engine.remove" => engine::remove(&app, s(&p, "id")?).await,
        "model.search" => {
            let e = engine::find(s(&p, "engine")?)?;
            let q = clip(opt_s(&p, "query")?.unwrap_or("").trim(), 200);
            hub::search(&app, e.id, q, opt_s(&p, "cursor")?, media_kind(&p, e.id)?).await.map_err(|e| RpcError::unavailable(hub::why(&e)))
        }
        "model.files" => {
            let e = engine::find(s(&p, "engine")?)?;
            hub::variants(&app, e.id, source(&p, e.id)?, s(&p, "id")?, media_kind(&p, e.id)?, opt_s(&p, "family")?).await.map_err(|e| RpcError::unavailable(hub::why(&e)))
        }
        "lora.remove" => crate::lora::remove(&app, s(&p, "id")?).await,
        "model.remove" => models::remove(&app, s(&p, "key")?, opt_b(&p, "force")? == Some(true)).await,
        "fs.list" => {
            let path = opt_s(&p, "path")?.map(String::from);
            blocking(move || files::list(path.as_deref())).await
        }
        "file.preview" => {
            let path = s(&p, "path")?.to_string();
            let edge = opt_i(&p, "max_edge")?.unwrap_or(1024).clamp(32, 4096) as u32;
            // 해독 메모리가 겹치지 않게 한 번에 하나씩
            let _g = app.preview_lock.lock().await;
            let dir = app.paths.state.join("previews");
            blocking(move || files::preview(&dir, &path, edge)).await
        }
        "project.list" => {
            let v = app.store.projects()?;
            Ok(json!({"items": futures_util::future::join_all(v.iter().map(project_json)).await}))
        }
        "project.create" => {
            let name = name_of(&p, "name")?.to_string();
            let path = expand_path(s(&p, "path")?)?;
            if opt_b(&p, "create_dir")? == Some(true) && !path.exists() {
                use std::os::unix::fs::DirBuilderExt;
                std::fs::DirBuilder::new().recursive(true).mode(0o755).create(&path).map_err(|e| RpcError::invalid(format!("폴더를 만들 수 없습니다: {e}")))?;
            }
            let real = path.canonicalize().map_err(|_| RpcError::not_found("폴더를 찾을 수 없습니다"))?;
            if !real.is_dir() {
                return Err(RpcError::invalid("폴더가 아닙니다"));
            }
            crate::sandbox::check(&app.paths, &real).map_err(RpcError::invalid)?;
            let real = real.to_str().ok_or_else(|| RpcError::invalid("경로가 UTF-8 이 아닙니다"))?.to_string();
            if let Some(o) = app.store.projects()?.iter().find(|x| x.path == real) {
                return Err(RpcError::conflict(format!("이미 등록된 폴더입니다: {}", o.name)));
            }
            let pr = Project {
                id: new_id("pj"),
                name,
                path: real,
                approval_policy: "ask".into(),
                default_profile_id: None,
                default_thinking: None,
                instructions: String::new(),
                created_at: now_ms(),
                write_paths: vec![],
                user_services: false,
            };
            app.store.save_project(&pr)?;
            Ok(project_json(&pr).await)
        }
        "project.update" => {
            let mut pr = app.store.project(s(&p, "id")?)?.ok_or_else(|| RpcError::not_found("워크스페이스를 찾을 수 없습니다"))?;
            if p.contains_key("name") {
                pr.name = name_of(&p, "name")?.into();
            }
            if let Some(a) = opt_s(&p, "approval_policy")? {
                if !["ask", "auto_edit", "full"].contains(&a) {
                    return Err(RpcError::invalid("approval_policy 가 잘못됐습니다"));
                }
                pr.approval_policy = a.into();
            }
            // null 은 기본값 해제, 생략은 유지
            if p.contains_key("default_profile_id") {
                pr.default_profile_id = opt_s(&p, "default_profile_id")?.map(String::from);
                if pr.default_profile_id.as_deref().is_some_and(|c| app.config().cfg.entry(c).is_none()) {
                    return Err(RpcError::invalid("없는 프로파일입니다"));
                }
            }
            if let Some(w) = p.get("write_paths").filter(|w| !w.is_null()) {
                pr.write_paths = write_paths(&app, &pr.path, w)?;
            }
            if let Some(v) = p.get("user_services").filter(|v| !v.is_null()) {
                pr.user_services = v.as_bool().ok_or_else(|| RpcError::invalid("user_services 는 true 나 false 여야 합니다"))?;
            }
            if p.contains_key("default_thinking") {
                pr.default_thinking = opt_s(&p, "default_thinking")?.map(String::from);
            }
            if let Some(t) = opt_s(&p, "instructions")? {
                if t.len() > 100_000 {
                    return Err(RpcError::invalid("지침이 너무 깁니다"));
                }
                pr.instructions = t.into();
            }
            app.store.save_project(&pr)?;
            Ok(project_json(&pr).await)
        }
        _ => Err(RpcError::internal("처리할 수 없는 메서드입니다")),
    }
}

/// 이미지·영상 엔진에서 본체 말고 찾을 것
fn media_kind<'a>(p: &'a P, engine: &str) -> RpcResult<Option<&'a str>> {
    match opt_s(p, "kind")? {
        None => Ok(None),
        Some(k @ ("part" | "lora")) if engine == "sdcpp" => Ok(Some(k)),
        _ => Err(RpcError::invalid("kind 가 잘못됐습니다")),
    }
}

async fn backend_test(app: Arc<App>, p: &P) -> RpcResult {
    let id = s(p, "id")?;
    let c = app.config();
    let entry = c.cfg.entry(id).ok_or_else(|| RpcError::not_found("프로파일을 찾을 수 없습니다"))?;
    let b = c.cfg.backend(&entry.backend_id).ok_or_else(|| RpcError::not_found("프로파일의 모델이 없습니다"))?;
    let (pi, mi) = (c.cfg.profiles.iter().position(|x| x.id == id), c.cfg.models.iter().position(|m| m.id == entry.model_id));
    let places = [format!("/profiles/{}", pi.unwrap_or(0)), format!("/models/{}", mi.unwrap_or(0))];
    let level = if b.media() { "config" } else { s(p, "level")? };
    if !["config", "connect", "inference"].contains(&level) {
        return Err(RpcError::invalid("level 이 잘못됐습니다"));
    }
    let mut steps = vec![];
    let mut all = true;
    let mut add = |name: &str, ok: bool, detail: String, t: Instant| {
        steps.push(json!({"name": name, "ok": ok, "detail": app.secrets.redact(&detail), "elapsed_ms": t.elapsed().as_millis() as u64}));
        all &= ok;
        ok
    };
    let go = 'run: {
        let t = Instant::now();
        let (a2, c2) = (app.clone(), c.clone());
        let issues =
            tokio::task::spawn_blocking(move || config::validate(&c2.cfg, &a2.validation_env()).0).await.map_err(|_| RpcError::internal("설정 검사 실패"))?;
        let mine: Vec<&Value> = issues
            .iter()
            .filter(|x| {
                let q = x["path"].as_str().unwrap_or("");
                places.iter().any(|pre| q == pre || q.starts_with(&format!("{pre}/")))
            })
            .collect();
        let ok = !mine.iter().any(|x| x["severity"] == "error");
        let d = mine.iter().filter_map(|x| x["message"].as_str()).collect::<Vec<_>>().join("\n");
        if !add("config", ok, if d.is_empty() { "설정에 문제가 없습니다".into() } else { d }, t) || level == "config" {
            break 'run false;
        }
        let t = Instant::now();
        let ep = match app.endpoint(b) {
            Ok(e) => e,
            Err(e) => {
                add("connect", false, e.message, t);
                break 'run false;
            }
        };
        let (ok, d) = match &ep {
            model::Endpoint::Mock(_) => (true, "가짜 모델은 연결이 필요 없습니다".to_string()),
            model::Endpoint::Http(h) => match http_model::ping(h).await {
                // 모델 목록만 막고 추론은 허용하는 게이트웨이가 있다. 키가 맞는지는 추론 시험이 가린다
                Ok(403) => (true, "서버가 응답했습니다 (모델 목록 조회 권한 없음: HTTP 403). 키는 추론 시험으로 확인하세요".into()),
                Ok(401) => (false, "서버에 연결했지만 인증에 실패했습니다".into()),
                Ok(n) if n < 400 => (true, "연결했습니다".into()),
                // /v1/models 가 없는 서버도 많다
                Ok(n) => (true, format!("서버가 응답했습니다 (모델 목록 미지원: HTTP {n})")),
                Err(e) => (false, e),
            },
        };
        add("connect", ok, d, t) && level == "inference"
    };
    if go {
        let t = Instant::now();
        let r = match (entry.efforts.iter().find(|x| x.id == entry.default_effort), app.endpoint(b)) {
            (Some(x), Ok(ep)) => {
                let req = agent::test_request(entry, x);
                match tokio::time::timeout(std::time::Duration::from_secs(300), agent::collect(&ep, &req)).await {
                    Ok(Ok((s, u))) if !s.trim().is_empty() => Ok(format!("응답: {} (입력 {} / 출력 {} 토큰)", clip(s.trim(), 200), u.0, u.1)),
                    Ok(Ok(_)) => Err("모델이 본문 없이 응답했습니다".into()),
                    Ok(Err(e)) => Err(e.message),
                    Err(_) => Err("5분 안에 응답이 끝나지 않았습니다".into()),
                }
            }
            (_, Err(e)) => Err(e.message),
            _ => Err("기본 thinking 이 없습니다".into()),
        };
        let ok = r.is_ok();
        add("inference", ok, r.unwrap_or_else(|e| e), t);
        app.backends.touch(&b.id);
    }
    Ok(json!({"ok": all, "steps": steps}))
}
