//! 데몬의 공유 상태: 설정, 턴 목록, 이벤트 알림.
use crate::backend::{self, Manager};
use crate::config::{self, Backend, Config};
use crate::model::{Endpoint, HttpEndpoint};
use crate::secrets::Secrets;
use crate::store::{BeginTurn, Queued, Store};
use crate::util::*;
use serde_json::{json, Value};
use std::collections::{HashMap, HashSet};
use std::sync::atomic::{AtomicBool, AtomicU8, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, RwLock};
use std::time::{Duration, Instant};
use tokio::sync::{broadcast, oneshot, watch};
use tokio_util::sync::CancellationToken;

pub struct Current {
    pub revision: i64,
    pub doc: Value,
    pub cfg: Config,
}

/// 턴을 멈춘 이유
pub const BY_USER: u8 = 1;
pub const BY_SHUTDOWN: u8 = 2;
pub const BY_RESTART: u8 = 3;

/// 한꺼번에 진행하는 세션 수. 넘으면 새 작업을 거절한다.
const MAX_TURNS: usize = 64;
/// 다른 작업이 끝나면 들어갈 수 있다는 뜻
pub const NO_ROOM: &str = "no_room";
fn no_room(m: impl Into<String>) -> RpcError {
    RpcError::new(NO_ROOM, m)
}

#[derive(Clone)]
pub struct Running {
    pub turn_id: String,
    pub backend_id: String,
    pub cancel: CancellationToken,
    pub reason: Arc<AtomicU8>,
    done: watch::Receiver<bool>,
    /// 서브에이전트나 이미지 생성을 기다리는 중이라 모델을 내려도 된다
    pub parked: Arc<AtomicBool>,
    /// 이 작업에서 계속 허용한 도구. 서브에이전트와 함께 쓴다.
    pub approved: Arc<Mutex<HashSet<String>>>,
    pub parent: Option<Parent>,
}

/// 서브에이전트를 부른 쪽
#[derive(Clone)]
pub struct Parent {
    pub thread: String,
    pub turn: String,
    pub item: String,
    pub approved: Arc<Mutex<HashSet<String>>>,
}
impl Running {
    pub fn stop(&self, reason: u8) {
        let _ = self.reason.compare_exchange(0, reason, Ordering::SeqCst, Ordering::SeqCst);
        self.cancel.cancel();
    }
    pub async fn finished(&self) {
        let _ = self.done.clone().wait_for(|d| *d).await;
    }
}

#[derive(Default)]
pub struct Turns {
    pub map: HashMap<String, Running>,
    pub closing: bool,
    /// 설치·업데이트 중이라 쓸 수 없는 엔진
    held: Option<&'static str>,
}

pub struct Pending {
    pub thread_id: String,
    pub turn_id: String,
    pub parent: Option<Parent>,
    pub tx: oneshot::Sender<String>,
}

pub struct App {
    pub paths: Paths,
    pub store: Arc<Store>,
    pub secrets: Arc<Secrets>,
    pub backends: Manager,
    pub jobs: crate::jobs::Jobs,
    pub server_id: String,
    pub started: Instant,
    pub shutdown: CancellationToken,
    current: RwLock<Arc<Current>>,
    /// 설정 변경과 비밀값 삭제를 한 번에 하나씩
    pub config_lock: tokio::sync::Mutex<()>,
    pub preview_lock: tokio::sync::Mutex<()>,
    /// 모델을 올리는 일은 한 번에 하나씩. 남은 메모리를 정확히 보기 위해서다
    pub start_lock: tokio::sync::Mutex<()>,
    /// 모델마다 동시에 보내는 요청 수를 슬롯 수로 제한한다
    pub gate: crate::gate::Gate,
    /// 이미지·영상 생성도 한 번에 하나씩
    pub media_lock: tokio::sync::Mutex<()>,
    turns: Mutex<Turns>,
    approvals: Mutex<HashMap<String, Pending>>,
    seqs: Mutex<HashMap<String, watch::Sender<i64>>>,
    pub changes: broadcast::Sender<Arc<str>>,
    /// hello 를 마친 접속 수
    clients: AtomicUsize,
    /// 앱이 업데이트를 요청했다
    pub update_now: tokio::sync::Notify,
    update_asked: AtomicBool,
    update: Mutex<Value>,
    /// 이미지·영상을 만드는 프로세스
    media_pid: Mutex<Option<i32>>,
}

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

pub fn changed_line(thread: &Value) -> String {
    json!({"jsonrpc": "2.0", "method": "thread.changed", "params": {"thread": thread}}).to_string()
}

impl App {
    pub fn open(paths: Paths) -> anyhow::Result<Arc<Self>> {
        let store = Arc::new(Store::open(&paths.state.join("tether.db"))?);
        let secrets = Arc::new(Secrets::load(paths.state.join("secrets.json"))?);
        let (revision, mut doc) = match store.latest_config()? {
            Some((r, d)) => {
                let old: Value = serde_json::from_str(&d)?;
                // 바꾼 구조는 메모리에만 둔다. 업데이트가 되돌려져도 이전 버전이 저장된 설정을 읽을 수 있다
                (r, config::upgrade(old))
            }
            None => {
                let d = config::default_document();
                (store.save_config("초기 설정", &d)?, d)
            }
        };
        // 이제 지원하지 않는 연결 방식(직접 입력한 서버, 가짜 모델)을 정리한다
        let known = |b: &Value| crate::adapters::find(b["engine"].as_str().unwrap_or("")).is_some();
        let arr = |k: &str| doc[k].as_array().cloned().unwrap_or_default();
        let gone: Vec<Value> = arr("models").into_iter().filter(|b| !known(b)).collect();
        let mut keys: Vec<String> = arr("profiles")
            .iter()
            .filter(|p| gone.iter().any(|m| m["id"] == p["model_id"]))
            .chain(&gone)
            .filter_map(|b| b["settings"]["auth_secret"].as_str().map(String::from))
            .collect();
        if crate::models::drop_models(&mut doc, |b| !known(b)) {
            keys.retain(|k| !doc.to_string().contains(&format!("\"auth_secret\":\"{k}\"")));
            for k in keys {
                let _ = secrets.delete(&k);
            }
        }
        let cfg = config::parse(&doc).map_err(|i| anyhow::anyhow!("저장된 설정을 읽을 수 없습니다: {i}"))?;
        std::fs::create_dir_all(paths.state.join("previews"))?;
        Ok(Arc::new(Self {
            server_id: store.server_id()?,
            backends: Manager::new(paths.clone(), store.clone(), secrets.clone()),
            jobs: crate::jobs::Jobs::load(paths.state.join("jobs.json")),
            paths,
            store,
            secrets,
            started: Instant::now(),
            shutdown: CancellationToken::new(),
            current: RwLock::new(Arc::new(Current { revision, doc, cfg })),
            config_lock: Default::default(),
            preview_lock: Default::default(),
            start_lock: Default::default(),
            gate: Default::default(),
            media_lock: Default::default(),
            turns: Default::default(),
            approvals: Default::default(),
            seqs: Default::default(),
            changes: broadcast::channel(256).0,
            clients: Default::default(),
            update_now: Default::default(),
            update_asked: Default::default(),
            update: Mutex::new(json!({"state": "idle", "version": null, "error": null, "checked_at": null})),
            media_pid: Default::default(),
        }))
    }

    // ------------------------------------------------------------ 접속과 업데이트

    pub fn clients(&self) -> usize {
        self.clients.load(Ordering::Relaxed)
    }
    pub fn joined(&self) {
        self.clients.fetch_add(1, Ordering::Relaxed);
    }
    pub fn left(&self) {
        self.clients.fetch_sub(1, Ordering::Relaxed);
    }
    pub fn ask_update(&self) {
        self.update_asked.store(true, Ordering::Relaxed);
        self.update_now.notify_one();
    }
    pub fn set_media_pid(&self, p: Option<i32>) {
        *lock(&self.media_pid) = p;
    }
    pub fn media_pid(&self) -> Option<i32> {
        *lock(&self.media_pid)
    }
    pub fn update_asked(&self) -> bool {
        self.update_asked.load(Ordering::Relaxed)
    }
    pub fn set_update(&self, v: Value) {
        *lock(&self.update) = v;
    }
    pub fn update_status(&self) -> Value {
        lock(&self.update).clone()
    }

    // ------------------------------------------------------------ 이벤트

    pub fn watch_seq(&self, thread: &str) -> watch::Receiver<i64> {
        lock(&self.seqs).entry(thread.into()).or_insert_with(|| watch::channel(0).0).subscribe()
    }
    pub fn announce(&self, thread: &str, seq: i64) {
        if let Some(s) = lock(&self.seqs).get(thread) {
            s.send_replace(seq);
        }
    }
    /// 저장한 뒤 구독자를 깨운다. 구독자는 저장소에서 읽으므로 누락·중복이 없다.
    pub fn event(&self, thread: &str, turn: &str, kind: &str, mut data: Value) {
        shrink(&mut data);
        match self.store.append_event(thread, Some(turn), kind, &data) {
            Ok(seq) => self.announce(thread, seq),
            Err(e) => log(format!("이벤트를 저장하지 못했습니다: {e}")),
        }
    }
    /// 대화 목록 알림
    pub fn changed(&self, thread: &str) {
        // 서브에이전트의 대화는 목록에 나오지 않는다
        if let Some(t) = self.store.thread(thread).ok().flatten().filter(|t| t["parent_id"].is_null()) {
            let _ = self.changes.send(changed_line(&t).into());
        }
    }

    // ------------------------------------------------------------ 설정

    pub fn config(&self) -> Arc<Current> {
        self.current.read().unwrap_or_else(|e| e.into_inner()).clone()
    }
    pub fn validation_env(&self) -> config::Env {
        config::Env {
            secrets: self.secrets.name_set(),
            own_ports: self.backends.ports(),
            memory_total: crate::sys::memory().0,
            engines: crate::engine::ENGINES.iter().map(|e| e.id).filter(|e| crate::engine::installed(&self.paths, e).is_some()).collect(),
        }
    }
    pub fn plan(&self, doc: &Value, cfg: &Config) -> Value {
        config::plan(&self.config().doc, doc, cfg, &self.backends.running(), &self.active_by_backend())
    }
    pub fn pending_restart(&self) -> Vec<String> {
        let c = self.config();
        let mut v: Vec<String> =
            self.backends.running().into_iter().filter(|(id, l)| c.cfg.backend(id).map(|b| b.launch_key()).as_ref() != Some(l)).map(|(id, _)| id).collect();
        v.sort();
        v
    }

    pub async fn apply(self: &Arc<Self>, base: Option<i64>, doc: Value, now: bool, force: bool, summary: Option<String>) -> RpcResult {
        let _g = self.config_lock.lock().await;
        let cur = self.config();
        if base.is_some_and(|b| b != cur.revision) {
            return Err(RpcError::conflict(format!("다른 곳에서 설정이 바뀌었습니다 (현재 revision {})", cur.revision)));
        }
        let failed = |issues: Value| {
            let mut e = RpcError::new("validation_failed", "설정에 오류가 있습니다");
            e.issues = Some(issues);
            e
        };
        let cfg = config::parse(&doc).map_err(failed)?;
        let env = self.validation_env();
        let (c2, d2) = (cfg.clone(), doc.clone());
        let me = self.clone();
        let (issues, plan) =
            tokio::task::spawn_blocking(move || (config::validate(&c2, &env), me.plan(&d2, &c2))).await.map_err(|_| RpcError::internal("설정 검사 실패"))?;
        if !issues.ok() {
            return Err(failed(json!(issues.0)));
        }
        let restart: Vec<String> =
            plan["restart_required"].as_array().into_iter().flatten().filter_map(|r| r["profile_id"].as_str().map(String::from)).collect();
        if now && !force {
            let a = self.active_by_backend();
            let n: usize = restart.iter().filter_map(|r| a.get(r)).sum();
            if n > 0 {
                return Err(RpcError::busy(format!("진행 중인 작업 {n}개가 영향을 받습니다")));
            }
        }
        let summary = summary.unwrap_or_else(|| summarize(&cur.doc, &doc));
        let revision = self.store.save_config(&summary, &doc)?;
        *self.current.write().unwrap_or_else(|e| e.into_inner()) = Arc::new(Current { revision, doc, cfg });
        if now {
            for id in &restart {
                self.stop_turns_on(id, BY_RESTART).await;
                self.backends.stop(id).await;
                if let Some(b) = self.config().cfg.backend(id).filter(|b| b.managed()) {
                    self.start_backend(b).await?;
                }
            }
        }
        Ok(json!({"revision": revision, "plan": plan}))
    }

    // ------------------------------------------------------------ 백엔드

    pub fn active_by_backend(&self) -> HashMap<String, usize> {
        let mut m = HashMap::new();
        for r in lock(&self.turns).map.values() {
            *m.entry(r.backend_id.clone()).or_insert(0) += 1;
        }
        m
    }
    pub fn active_turns(&self) -> usize {
        lock(&self.turns).map.values().filter(|r| r.parent.is_none()).count()
    }
    /// 이 엔진을 쓰는 작업이 끝나기를 기다렸다가 멈추고, 돌려준 값이 살아 있는 동안 새로 쓰지 못하게 한다
    pub async fn hold_engine(&self, ctx: &crate::jobs::Ctx, engine: &'static str) -> anyhow::Result<Held<'_>> {
        let mut told = false;
        loop {
            let c = self.config();
            let uses =
                |id: &str| self.backends.get(id).is_some_and(|i| i.launch["adapter"] == engine) || c.cfg.backend(id).is_some_and(|b| b.adapter == engine);
            {
                let mut t = lock(&self.turns);
                if !t.map.values().any(|r| uses(&r.backend_id)) {
                    t.held = Some(engine);
                    break;
                }
            }
            if !std::mem::replace(&mut told, true) {
                ctx.step("이 엔진을 쓰는 작업이 끝나기를 기다리는 중".into());
            }
            tokio::select! {
                _ = tokio::time::sleep(Duration::from_secs(1)) => {}
                _ = ctx.cancelled() => anyhow::bail!("취소했습니다"),
            }
        }
        let held = Held(self);
        for (id, l) in self.backends.running() {
            if l["adapter"] == engine {
                self.backends.stop(&id).await;
            }
        }
        Ok(held)
    }
    /// 메모리를 마련하고 시작한다. 이미 실행 중이면 그대로 돌려준다.
    pub async fn start_backend(&self, b: &Backend) -> RpcResult<Arc<backend::Inst>> {
        let _g = self.start_lock.lock().await;
        if !self.backends.get(&b.id).is_some_and(|i| i.running()) {
            self.make_room(b).await?;
        }
        self.spawn_backend(b)
    }
    /// 이 실행 항목이 들어갈 메모리를 마련한다. 모자라면 쉬고 있는 모델을 오래된 것부터 내린다.
    pub async fn make_room(&self, b: &Backend) -> RpcResult<()> {
        let b2 = b.clone();
        let (weights, kv) = tokio::task::spawn_blocking(move || config::need(&b2)).await.unwrap_or_default();
        let npu = |id: &str| self.backends.get(id).is_some_and(|i| i.launch["adapter"] == "flm");
        // 이 칩은 GPU 와 NPU 를 함께 쓰면 컴퓨터가 멈출 수 있다
        let apart = crate::sys::gpu_npu_conflict();
        for id in self.backends.running().into_keys().collect::<Vec<_>>() {
            if let Some(i) = self.backends.get(&id) {
                i.wait(|s| s != "starting").await; // 올라가는 중이면 아직 차지할 메모리를 알 수 없다
            }
        }
        if apart && b.adapter == "flm" && self.media_pid().is_some() {
            return Err(no_room("이미지나 영상을 만드는 동안에는 NPU 모델을 쓸 수 없습니다"));
        }
        loop {
            let mut idle: Vec<(i64, String)> = vec![];
            let mut clash = false;
            let mut others = false;
            {
                let t = lock(&self.turns);
                for id in self.backends.running().into_keys().filter(|id| *id != b.id) {
                    let busy = t.map.values().any(|r| r.backend_id == id && !r.parked.load(Ordering::SeqCst));
                    let other = apart && npu(&id) != (b.adapter == "flm");
                    clash |= other;
                    others |= busy;
                    if other && busy {
                        return Err(no_room("이 서버에서는 GPU 와 NPU 모델을 동시에 쓸 수 없습니다. 진행 중인 작업이 끝난 뒤 다시 시도하세요"));
                    }
                    if !busy {
                        // 함께 쓸 수 없는 것을 먼저 내린다
                        let at = self.backends.get(&id).map_or(0, |i| i.last_used.load(Ordering::Relaxed));
                        idle.push((if other { -1 } else { at }, id));
                    }
                }
            }
            idle.sort();
            let (short, free) = match weights {
                Some(w) => {
                    let free = crate::sys::free_for_models().await;
                    let need = w + kv.unwrap_or(0) + w / 20;
                    // RAM 이 남아도 VRAM 을 쉬는 모델이 잡고 있으면 느려지므로 먼저 비운다
                    let slow = match crate::sys::vram().await.filter(|_| config::text(&b.resolved(), "device") != "cpu") {
                        Some((total, left)) => need.min(total / 10 * 8) > left,
                        None => false,
                    };
                    (need > free || slow, free)
                }
                None => (false, 0),
            };
            if !short && !clash {
                return Ok(());
            }
            let Some((_, id)) = idle.into_iter().next() else {
                let w = weights.unwrap_or(0);
                // Strata 는 모자란 만큼 디스크에서 읽는다
                if w > free && b.adapter != "strata" {
                    let g = |n: u64| n as f64 / (1u64 << 30) as f64;
                    let e = if others { no_room } else { RpcError::unavailable };
                    return Err(e(format!("메모리가 부족해 '{}' 모델을 올릴 수 없습니다 (필요 {:.1} GiB, 사용 가능 {:.1} GiB)", b.name, g(w), g(free))));
                }
                return Ok(()); // 컨텍스트만 모자라면 엔진이 판단하게 둔다
            };
            log(format!("메모리를 마련하려고 쉬고 있는 모델을 내립니다: {id}"));
            self.backends.stop(&id).await;
        }
    }
    fn spawn_backend(&self, b: &Backend) -> RpcResult<Arc<backend::Inst>> {
        let t = lock(&self.turns);
        if t.held == Some(b.adapter.as_str()) {
            return Err(RpcError::busy("엔진을 설치하거나 업데이트하는 중입니다. 끝난 뒤 다시 시도하세요"));
        }
        self.backends.start(b)
    }
    pub async fn stop_turns_on(&self, backend: &str, reason: u8) {
        let v: Vec<Running> = lock(&self.turns).map.values().filter(|r| r.backend_id == backend).cloned().collect();
        for r in &v {
            r.stop(reason);
        }
        for r in &v {
            r.finished().await;
        }
    }
    /// 호출할 주소. 관리형은 실행 중인 엔진의 포트를 쓴다.
    pub fn endpoint(&self, b: &Backend) -> RpcResult<Endpoint> {
        let r = b.resolved();
        if b.adapter == "mock" {
            return Ok(Endpoint::Mock(r));
        }
        let base_url = if b.managed() {
            match self.backends.get(&b.id).filter(|i| i.status().state == "ready") {
                Some(i) => i.base_url(),
                None => return Err(RpcError::unavailable(format!("백엔드가 실행 중이 아닙니다: {}", b.name))),
            }
        } else {
            config::text(&r, "base_url").to_string()
        };
        let auth = match config::text(&r, "auth_secret") {
            "" => None,
            n => Some(self.secrets.get(n).ok_or_else(|| RpcError::unavailable("백엔드의 인증 비밀값이 등록되지 않았습니다"))?),
        };
        Ok(Endpoint::Http(HttpEndpoint {
            base_url,
            // 내장 엔진은 모두 Chat Completions 로 부른다
            chat: config::text(&r, "api") != "responses",
            auth,
            connect_timeout: Duration::from_millis(config::int(&r, "connect_timeout_ms").max(1) as u64),
            idle_timeout: Duration::from_millis(config::int(&r, "idle_timeout_ms").max(1) as u64),
        }))
    }
    /// 이 모델이 동시에 받을 수 있는 요청 수
    pub fn slots(&self, b: &Backend) -> usize {
        // 설정만 바꾸고 아직 다시 시작하지 않았으면 실행 중인 값이 맞다
        let n = match self.backends.get(&b.id).filter(|i| i.running()) {
            Some(i) => i.launch["settings"]["slots"].as_i64().unwrap_or(0),
            None => config::int(&b.resolved(), "slots"),
        };
        match n {
            n if n > 0 => n as usize,
            _ if b.managed() => 1,
            _ => usize::MAX,
        }
    }
    /// 관리형 백엔드가 준비될 때까지 기다린다. auto_start 면 시작한다.
    /// 다른 작업이 자리를 차지하고 있으면 `no_room` 이다. 끝난 뒤 다시 부르면 된다.
    pub async fn ensure_ready(&self, b: &Backend) -> RpcResult<()> {
        if !b.managed() {
            return Ok(());
        }
        let auto = b.resolved()["auto_start"] == true;
        for _ in 0..6 {
            let inst = match self.backends.get(&b.id).filter(|i| i.running()) {
                Some(i) => i,
                None if auto => self.start_backend(b).await?,
                None => break,
            };
            let s = inst.wait(|s| s != "starting" && s != "stopping").await;
            match s.state {
                "ready" => return Ok(()),
                "failed" => return Err(RpcError::unavailable(s.error.unwrap_or_else(|| "백엔드를 시작하지 못했습니다".into()))),
                _ => {}
            }
        }
        Err(RpcError::unavailable(format!("백엔드가 실행 중이 아닙니다: {}", b.name)))
    }
    /// 유휴 정지와, 설정에서 사라진 엔진 정리
    pub async fn housekeeping(self: Arc<Self>) {
        loop {
            tokio::select! {
                _ = tokio::time::sleep(Duration::from_secs(1)) => {}
                _ = self.shutdown.cancelled() => return,
            }
            let c = self.config();
            for id in self.backends.running().into_keys() {
                let Some(i) = self.backends.get(&id).filter(|i| i.status().state == "ready") else {
                    continue;
                };
                let idle = c.cfg.backend(&id).filter(|b| b.managed()).map(|b| config::int(&b.resolved(), "idle_stop_s"));
                let expired = match idle {
                    None => true,
                    Some(0) => false,
                    Some(s) => now_ms() - i.last_used.load(Ordering::Relaxed) > s * 1000,
                };
                // 턴 등록과 겹치지 않게 같은 잠금 안에서 확인하고 정지를 건다
                let stop = {
                    let t = lock(&self.turns);
                    expired && !t.map.values().any(|r| r.backend_id == id)
                };
                if stop {
                    self.backends.stop(&id).await;
                }
            }
        }
    }

    // ------------------------------------------------------------ 턴

    /// queue 면 진행 중인 작업이 있을 때 거절하지 않고 대기열에 넣는다
    pub fn start_turn(self: &Arc<Self>, thread_id: &str, q: Queued, queue: bool) -> RpcResult {
        if self.store.thread(thread_id)?.is_some_and(|t| !t["parent_id"].is_null()) {
            return Err(RpcError::invalid("서브에이전트의 세션에는 직접 보낼 수 없습니다"));
        }
        self.start_turn_for(None, thread_id, &q, queue)
    }
    pub fn start_turn_for(self: &Arc<Self>, parent: Option<Parent>, thread_id: &str, q: &Queued, queue: bool) -> RpcResult {
        self.store.thread(thread_id)?.ok_or_else(|| RpcError::not_found("세션을 찾을 수 없습니다"))?;
        let mut t = lock(&self.turns);
        // 재전송은 다른 어떤 검사보다 먼저 기존 결과를 돌려준다
        if let Some(id) = self.store.find_turn(thread_id, &q.client_id)? {
            return Ok(json!({"turn_id": id, "queued": false}));
        }
        if self.store.is_queued(thread_id, &q.client_id)? {
            return Ok(json!({"turn_id": null, "queued": true}));
        }
        if t.closing {
            return Err(RpcError::busy("서버가 종료되는 중입니다"));
        }
        if !t.map.contains_key(thread_id) {
            return self.launch(&mut t, parent, thread_id, q);
        }
        if !queue {
            return Err(RpcError::busy("이 세션의 작업이 이미 진행 중입니다"));
        }
        self.pick(q)?;
        if self.store.queue_len(thread_id)? >= 50 {
            return Err(RpcError::busy("대기열이 가득 찼습니다"));
        }
        let seq = self.store.enqueue(thread_id, q)?;
        drop(t);
        self.announce(thread_id, seq);
        self.changed(thread_id);
        Ok(json!({"turn_id": null, "queued": true}))
    }
    /// 대기 중인 글을 진행 중인 작업에 끼워 넣는다. 쉬고 있으면 바로 시작한다.
    pub fn steer(self: &Arc<Self>, thread_id: &str, client_id: &str) -> RpcResult<()> {
        let mut t = lock(&self.turns);
        let q = self.store.queued(thread_id, Some(client_id))?.ok_or_else(|| RpcError::conflict("이미 처리된 메시지입니다"))?;
        if !t.map.contains_key(thread_id) {
            if t.closing {
                return Err(RpcError::busy("서버가 종료되는 중입니다"));
            }
            return self.launch(&mut t, None, thread_id, &q).map(|_| ());
        }
        let seq = self.store.steer(thread_id, client_id)?;
        drop(t);
        if let Some(s) = seq {
            self.announce(thread_id, s);
            self.changed(thread_id);
        }
        Ok(())
    }
    pub fn dequeue(&self, thread_id: &str, client_id: &str) -> RpcResult<()> {
        let t = lock(&self.turns);
        let seq = self.store.dequeue(thread_id, client_id)?.ok_or_else(|| RpcError::conflict("이미 처리된 메시지입니다"))?;
        drop(t);
        self.announce(thread_id, seq);
        self.changed(thread_id);
        Ok(())
    }
    /// 대화에 쓸 수 있는 프로파일, thinking, 백엔드인지 확인한다
    fn pick(&self, q: &Queued) -> RpcResult<(config::CatalogEntry, config::Effort, Backend)> {
        let c = self.config();
        let entry = c.cfg.entry(&q.profile_id).ok_or_else(|| RpcError::invalid("이 프로파일은 삭제됐습니다. 다른 프로파일을 고르세요"))?.clone();
        let eff = entry.efforts.iter().find(|e| e.id == q.thinking).ok_or_else(|| RpcError::invalid("이 프로파일이 허용하지 않는 thinking 입니다"))?.clone();
        let b = c.cfg.backend(&entry.backend_id).ok_or_else(|| RpcError::invalid("모델의 백엔드가 없습니다"))?.clone();
        if b.media() {
            return Err(RpcError::invalid("이미지·영상 프로파일로는 대화할 수 없습니다"));
        }
        Ok((entry, eff, b))
    }
    /// 쉬고 있는 세션에서 작업을 시작한다
    fn launch(self: &Arc<Self>, t: &mut Turns, parent: Option<Parent>, thread_id: &str, q: &Queued) -> RpcResult {
        let thread = self.store.thread(thread_id)?.ok_or_else(|| RpcError::not_found("세션을 찾을 수 없습니다"))?;
        let (entry, eff, b) = self.pick(q)?;
        if t.held == Some(b.adapter.as_str()) {
            return Err(RpcError::busy("엔진을 설치하거나 업데이트하는 중입니다. 끝난 뒤 다시 시도하세요"));
        }
        // 서브에이전트는 부모가 이미 세어졌다
        if parent.is_none() && t.map.values().filter(|r| r.parent.is_none()).count() >= MAX_TURNS {
            return Err(RpcError::busy(format!("동시에 진행할 수 있는 작업은 {MAX_TURNS}개입니다. 다른 작업이 끝난 뒤 다시 보내세요")));
        }
        if b.managed() && b.resolved()["auto_start"] != true && !self.backends.get(&b.id).is_some_and(|i| i.running()) {
            return Err(RpcError::unavailable(format!("백엔드가 꺼져 있습니다: {}", b.name)));
        }
        let project = thread["project_id"].as_str().unwrap_or("").to_string();
        let turn_id = new_id("tn");
        let seq = match self.store.begin_turn(thread_id, &turn_id, &q.client_id, &q.text, &q.profile_id, &q.thinking, &crate::model::user(&q.text))? {
            BeginTurn::Existing(id) => return Ok(json!({"turn_id": id, "queued": false})),
            BeginTurn::Started(s) => s,
        };
        let (done_tx, done) = watch::channel(false);
        let run = Running {
            turn_id: turn_id.clone(),
            backend_id: b.id.clone(),
            cancel: CancellationToken::new(),
            reason: Default::default(),
            done,
            parked: Default::default(),
            approved: parent.as_ref().map(|p| p.approved.clone()).unwrap_or_default(),
            parent,
        };
        t.map.insert(thread_id.into(), run.clone());
        self.announce(thread_id, seq);
        self.changed(thread_id);
        let agent = crate::agent::Agent::new(self.clone(), thread_id.into(), project, run, entry, eff, b);
        tokio::spawn(async move {
            agent.run().await;
            let _ = done_tx.send(true);
        });
        Ok(json!({"turn_id": turn_id, "queued": false}))
    }

    /// 완료 이벤트가 보이는 순간 다음 턴을 시작할 수 있도록 같은 잠금 안에서 처리한다.
    /// 잘 끝났으면 대기열의 다음 글을 바로 시작한다. 중단하거나 실패했으면 사용자가 정할 때까지 그대로 둔다.
    pub fn finish_turn(self: &Arc<Self>, thread: &str, turn: &str, status: &str, error: Option<String>, usage: Value) {
        let error = error.map(|e| self.secrets.redact(clip(&e, 4000)));
        let mut t = lock(&self.turns);
        let backend = t.map.get(thread).map(|r| r.backend_id.clone());
        let r = self.store.end_turn(thread, turn, status, &json!({"status": status, "error": error, "usage": usage}));
        t.map.remove(thread);
        if let Some(b) = backend {
            self.backends.touch(&b);
        }
        match r {
            Ok(seq) => self.announce(thread, seq),
            Err(e) => log(format!("턴 마감을 저장하지 못했습니다: {e}")),
        }
        if status == "completed" && !t.closing {
            if let Ok(Some(q)) = self.store.queued(thread, None) {
                if let Err(e) = self.launch(&mut t, None, thread, &q) {
                    log(format!("대기열의 다음 작업을 시작하지 못했습니다: {}", e.message));
                }
            }
        }
        let _ = self.store.unsteer(thread);
        drop(t);
        self.changed(thread);
    }

    pub fn running_turn(&self, thread: &str) -> Option<Running> {
        lock(&self.turns).map.get(thread).cloned()
    }

    /// 실행 중인 대화가 없을 때만 f 를 실행한다 (삭제와 턴 시작이 겹치지 않게)
    pub fn when_idle<T>(&self, threads: impl Fn(&str) -> bool, f: impl FnOnce() -> RpcResult<T>) -> RpcResult<T> {
        let t = lock(&self.turns);
        if t.map.keys().any(|k| threads(k)) {
            return Err(RpcError::busy("작업이 진행 중입니다. 먼저 중단하세요"));
        }
        f()
    }
    pub fn forget_thread(&self, id: &str) {
        lock(&self.seqs).remove(id);
    }

    /// 새 턴을 막고 종료를 준비한다. force 가 아니면 진행 중인 턴이 있을 때 거절한다.
    pub fn close(&self, force: bool) -> RpcResult<()> {
        let mut t = lock(&self.turns);
        if !force && !t.map.is_empty() {
            return Err(RpcError::busy(format!("진행 중인 작업이 {}개 있습니다", t.map.len())));
        }
        t.closing = true;
        Ok(())
    }
    pub async fn drain(&self) {
        let v: Vec<Running> = {
            let mut t = lock(&self.turns);
            t.closing = true;
            t.map.values().cloned().collect()
        };
        for r in &v {
            r.stop(BY_SHUTDOWN);
        }
        for r in &v {
            r.finished().await;
        }
        self.backends.stop_all().await;
    }

    // ------------------------------------------------------------ 승인

    /// 서브에이전트의 요청은 부모 대화에서도 답할 수 있다
    pub fn open_approval(&self, id: &str, thread: &str, turn: &str, parent: Option<Parent>) -> RpcResult<oneshot::Receiver<String>> {
        let (tx, rx) = oneshot::channel();
        self.store.add_approval(id, thread, turn)?;
        self.store.set_thread_state(thread, "waiting_approval")?;
        if let Some(p) = &parent {
            self.store.set_thread_state(&p.thread, "waiting_approval")?;
        }
        lock(&self.approvals).insert(id.into(), Pending { thread_id: thread.into(), turn_id: turn.into(), parent, tx });
        Ok(rx)
    }
    /// 먼저 꺼낸 쪽만 결정할 수 있다. 기록과 이벤트까지 같은 잠금에서 끝낸다.
    pub fn resolve_approval(&self, id: &str, decision: &str, reason: Option<&str>) -> RpcResult<()> {
        let mut m = lock(&self.approvals);
        let Some(p) = m.remove(id) else {
            drop(m);
            return Err(if self.store.approval_exists(id)? {
                RpcError::conflict("이미 처리된 승인입니다")
            } else {
                RpcError::not_found("승인 요청을 찾을 수 없습니다")
            });
        };
        self.store.resolve_approval(id, decision)?;
        self.store.set_thread_state(&p.thread_id, "running")?;
        let mut d = json!({"approval_id": id, "decision": decision});
        if let Some(r) = reason {
            d["reason"] = json!(r);
        }
        if let Some(x) = &p.parent {
            self.store.set_thread_state(&x.thread, "running")?;
            self.event(&x.thread, &x.turn, "approval.resolved", d.clone());
        }
        self.event(&p.thread_id, &p.turn_id, "approval.resolved", d);
        drop(m);
        let _ = p.tx.send(decision.into());
        self.changed(p.parent.as_ref().map_or(&p.thread_id, |x| &x.thread));
        Ok(())
    }

    // ------------------------------------------------------------ 시작 시 복구

    /// 이전 데몬이 끝내지 못한 턴을 마감한다. 도구는 다시 실행하지 않는다.
    pub fn recover(&self) -> RpcResult<()> {
        for (thread, turn) in self.store.unfinished_turns()? {
            let mut segs: Vec<(String, String, String)> = vec![]; // (id, 종류, 본문)
            let mut tools: Vec<String> = vec![];
            let mut approvals: Vec<String> = vec![];
            for (kind, d) in self.store.turn_events(&thread, &turn)? {
                let id = d["item_id"].as_str().unwrap_or("").to_string();
                let t = d["text"].as_str().unwrap_or("");
                match kind.as_str() {
                    "message.delta" | "reasoning.delta" => match segs.iter_mut().find(|s| s.0 == id) {
                        Some(s) => s.2.push_str(t),
                        None => segs.push((id, kind.replace(".delta", ""), t.into())),
                    },
                    "message.completed" | "reasoning.completed" => segs.retain(|s| s.0 != id),
                    "tool.started" => tools.push(id),
                    "tool.completed" => tools.retain(|x| *x != id),
                    "approval.requested" => approvals.extend(d["approval_id"].as_str().map(String::from)),
                    "approval.resolved" => approvals.retain(|a| Some(a.as_str()) != d["approval_id"].as_str()),
                    _ => {}
                }
            }
            for (id, kind, text) in segs {
                if kind == "message" {
                    self.store.push_history(&thread, &crate::model::assistant(&text))?;
                }
                self.event(&thread, &turn, &format!("{kind}.completed"), json!({"item_id": id, "text": text}));
            }
            for a in approvals {
                self.store.resolve_approval(&a, "deny")?;
                self.event(&thread, &turn, "approval.resolved", json!({"approval_id": a, "decision": "deny", "reason": "daemon_restart"}));
            }
            for id in tools {
                self.event(
                    &thread,
                    &turn,
                    "tool.completed",
                    json!({"item_id": id, "ok": false, "exit_code": null, "output": "데몬이 재시작되어 중단됐습니다", "truncated": false, "diff": null}),
                );
            }
            self.store.end_turn(&thread, &turn, "failed", &json!({"status": "failed", "error": "데몬 재시작", "usage": null}))?;
        }
        Ok(())
    }
}

/// 엔진 사용 금지. 버리면 풀린다.
pub struct Held<'a>(&'a App);
impl Drop for Held<'_> {
    fn drop(&mut self) {
        lock(&self.0.turns).held = None;
    }
}

/// 변경 이력에 보일 한 줄. 경로 대신 사람이 붙인 이름으로 적는다.
fn summarize(old: &Value, new: &Value) -> String {
    let mut out = vec![];
    for (key, label) in [("models", "모델"), ("profiles", "프로파일")] {
        let list = |d: &Value| d[key].as_array().cloned().unwrap_or_default();
        let (was, now) = (list(old), list(new));
        let find = |l: &[Value], x: &Value| l.iter().find(|y| y["id"] == x["id"]).cloned();
        let mut add = |x: &Value, what: &str| out.push(format!("{label} {what}: {}", x["name"].as_str().or(x["id"].as_str()).unwrap_or("?")));
        for x in &now {
            match find(&was, x) {
                None => add(x, "추가"),
                Some(o) if o != *x => add(x, "변경"),
                _ => {}
            }
        }
        was.iter().filter(|x| find(&now, x).is_none()).for_each(|x| add(x, "삭제"));
    }
    if old["default_profile_id"] != new["default_profile_id"] {
        out.push("기본 프로파일 변경".into());
    }
    match out.len() {
        0 if old == new => "변경 없음".into(),
        0 => "설정 변경".into(),
        n if n <= 3 => out.join(", "),
        n => format!("{} 외 {}건", out[..3].join(", "), n - 3),
    }
}

/// 이벤트 한 줄이 전송 한도(4 MiB)를 넘지 않게 긴 문자열을 줄인다
pub fn shrink(v: &mut Value) {
    fn walk(v: &mut Value, cap: usize) {
        match v {
            Value::String(s) if s.len() > cap => *s = clip_middle(s, cap),
            Value::Array(a) => a.iter_mut().for_each(|x| walk(x, cap)),
            Value::Object(o) => o.values_mut().for_each(|x| walk(x, cap)),
            _ => {}
        }
    }
    let mut cap = 1 << 20;
    while v.to_string().len() > MAX_LINE - 65536 {
        walk(v, cap);
        if cap < 64 {
            *v = json!({"truncated": true});
            return;
        }
        cap /= 4;
    }
}

pub fn unmanaged_status(b: &Backend, active: usize) -> Value {
    let state = if b.adapter == "mock" { "ready" } else { "unknown" };
    backend::status_json(&b.id, &backend::Status { state, pid: None, error: None, since: 0 }, active)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn history_line_uses_names() {
        let doc = |p: Value, d: &str| json!({"models": [], "profiles": p, "default_profile_id": d});
        let old = doc(json!([{"id": "a", "name": "빠름", "compact_at": 1}, {"id": "b", "name": "긴 글"}]), "a");
        let new = doc(json!([{"id": "a", "name": "빠름", "compact_at": 2}, {"id": "c", "name": "새것"}]), "c");
        assert_eq!(summarize(&old, &new), "프로파일 변경: 빠름, 프로파일 추가: 새것, 프로파일 삭제: 긴 글 외 1건");
        assert_eq!(summarize(&old, &old), "변경 없음");
    }
}
