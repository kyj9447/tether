//! 엔진 설치와 모델 내려받기처럼 오래 걸리는 작업. 접속과 무관하게 하나씩 차례로 진행하고,
//! 데몬이 다시 시작되면 이어서 한다. 시험 실행은 내려받기를 기다리지 않게 따로 줄을 선다.
use crate::app::App;
use crate::util::*;
use serde_json::{json, Value};
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use tokio::sync::Notify;
use tokio_util::sync::CancellationToken;

const KEEP: usize = 30;
const LOG_LINES: usize = 60;

struct Job {
    /// 앱에 보내는 모습 그대로: id, kind, title, params, state, step, done, total, error, log, created_at
    v: Value,
    cancel: CancellationToken,
}

pub struct Jobs {
    path: std::path::PathBuf,
    list: Mutex<Vec<Job>>,
    /// [설치, 시험 실행]
    wake: [Notify; 2],
}

fn active(v: &Value) -> bool {
    matches!(v["state"].as_str(), Some("queued" | "running"))
}

fn trial(v: &Value) -> bool {
    v["kind"] == "trial"
}

impl Jobs {
    pub fn load(path: std::path::PathBuf) -> Self {
        let v: Vec<Value> = std::fs::read(&path).ok().and_then(|b| serde_json::from_slice(&b).ok()).unwrap_or_default();
        let list = v
            .into_iter()
            .map(|mut v| {
                if active(&v) {
                    v["state"] = json!("queued");
                }
                Job { v, cancel: CancellationToken::new() }
            })
            .collect();
        Self { path, list: Mutex::new(list), wake: [Notify::new(), Notify::new()] }
    }
    fn lock(&self) -> MutexGuard<'_, Vec<Job>> {
        self.list.lock().unwrap_or_else(|e| e.into_inner())
    }
    fn save(&self, l: &[Job]) {
        let v: Vec<&Value> = l.iter().map(|j| &j.v).collect();
        if let Err(e) = atomic_write(&self.path, json!(v).to_string().as_bytes(), 0o600) {
            log(format!("작업 목록을 저장하지 못했습니다: {e}"));
        }
    }
    pub fn list(&self) -> Value {
        json!({"items": self.lock().iter().rev().map(|j| &j.v).collect::<Vec<_>>()})
    }
    pub fn active(&self) -> usize {
        self.lock().iter().filter(|j| active(&j.v)).count()
    }
    pub fn engine_busy(&self, engine: &str) -> bool {
        self.lock().iter().any(|j| active(&j.v) && j.v["params"]["engine"] == engine)
    }
    /// 같은 일이 이미 대기·진행 중이면 그것을 돌려준다
    pub fn add(&self, kind: &str, title: String, params: Value) -> Value {
        let mut l = self.lock();
        if let Some(j) = l.iter().find(|j| active(&j.v) && j.v["kind"] == kind && j.v["params"] == params) {
            return j.v.clone();
        }
        // 같은 일의 지난 실패 기록은 새 시도로 대신한다
        l.retain(|j| active(&j.v) || j.v["kind"] != kind || j.v["params"] != params);
        let v = json!({"id": new_id("jb"), "kind": kind, "title": title, "params": params, "state": "queued", "step": "차례를 기다리는 중",
                       "done": 0, "total": 0, "error": null, "log": [], "created_at": now_ms()});
        l.push(Job { v: v.clone(), cancel: CancellationToken::new() });
        while l.len() > KEEP {
            let Some(i) = l.iter().position(|j| !active(&j.v)) else {
                break;
            };
            l.remove(i);
        }
        self.save(&l);
        drop(l);
        self.wake[usize::from(trial(&v))].notify_one();
        v
    }
    /// 진행 중이면 취소하고, 끝난 것이면 목록에서 지운다
    pub fn cancel(&self, id: &str) -> RpcResult<Option<Value>> {
        let mut l = self.lock();
        let i = l.iter().position(|j| j.v["id"] == id).ok_or_else(|| RpcError::not_found("작업을 찾을 수 없습니다"))?;
        match l[i].v["state"].as_str() {
            Some("running") => {
                l[i].cancel.cancel();
                return Ok(None);
            }
            Some("queued") => {
                l[i].v["state"] = json!("cancelled");
                l[i].v["step"] = json!("취소됨");
            }
            _ => {
                let mut j = l.remove(i);
                j.v["state"] = json!("deleted");
                self.save(&l);
                return Ok(Some(j.v));
            }
        }
        self.save(&l);
        Ok(Some(l[i].v.clone()))
    }
    pub fn retry(&self, id: &str) -> RpcResult {
        let mut l = self.lock();
        let i = l.iter().position(|j| j.v["id"] == id).ok_or_else(|| RpcError::not_found("작업을 찾을 수 없습니다"))?;
        if !matches!(l[i].v["state"].as_str(), Some("failed" | "cancelled")) {
            return Err(RpcError::conflict("다시 시도할 수 있는 상태가 아닙니다"));
        }
        let mut j = l.remove(i);
        j.v["state"] = json!("queued");
        j.v["step"] = json!("차례를 기다리는 중");
        j.v["error"] = Value::Null;
        let v = j.v.clone();
        l.push(Job { v: v.clone(), cancel: CancellationToken::new() });
        self.save(&l);
        drop(l);
        self.wake[usize::from(trial(&v))].notify_one();
        Ok(v)
    }
    fn edit(&self, id: &str, save: bool, f: impl FnOnce(&mut Value)) -> Option<Value> {
        let mut l = self.lock();
        let j = l.iter_mut().find(|j| j.v["id"] == id)?;
        f(&mut j.v);
        let v = j.v.clone();
        if save {
            self.save(&l);
        }
        Some(v)
    }
}

pub fn line(v: &Value) -> String {
    json!({"jsonrpc": "2.0", "method": "job.changed", "params": {"job": v}}).to_string()
}

/// 실행 중인 작업이 자기 상태를 알리는 창구
pub struct Ctx {
    app: Arc<App>,
    id: String,
    cancel: CancellationToken,
    sent: AtomicI64,
}
impl Ctx {
    fn set(&self, save: bool, f: impl FnOnce(&mut Value)) {
        if let Some(v) = self.app.jobs.edit(&self.id, save, f) {
            let _ = self.app.changes.send(line(&v).into());
        }
    }
    pub fn step(&self, s: String) {
        self.set(true, |v| {
            v["step"] = json!(s);
            v["done"] = json!(0);
            v["total"] = json!(0);
        });
    }
    pub fn progress(&self, done: u64, total: u64) {
        let now = now_ms();
        // 끝은 항상 알리고, 그 사이는 초당 두 번까지만
        if done < total && now - self.sent.load(Ordering::Relaxed) < 500 {
            return;
        }
        self.sent.store(now, Ordering::Relaxed);
        self.set(false, |v| {
            v["done"] = json!(done);
            v["total"] = json!(total);
        });
    }
    pub fn log(&self, s: &str) {
        let s = self.app.secrets.redact(clip(s, 400));
        self.app.jobs.edit(&self.id, false, |v| {
            if let Some(a) = v["log"].as_array_mut() {
                a.push(json!(s));
                let n = a.len().saturating_sub(LOG_LINES);
                a.drain(..n);
            }
        });
    }
    pub fn token(&self) -> CancellationToken {
        self.cancel.clone()
    }
    pub fn is_cancelled(&self) -> bool {
        self.cancel.is_cancelled()
    }
    pub async fn cancelled(&self) {
        self.cancel.cancelled().await
    }
}

/// 설치와 시험 실행이 각각 하나씩 돈다
pub async fn run(app: Arc<App>, trials: bool) {
    loop {
        let next = app.jobs.lock().iter().find(|j| j.v["state"] == "queued" && trial(&j.v) == trials).map(|j| (j.v.clone(), j.cancel.clone()));
        let Some((v, cancel)) = next else {
            tokio::select! {
                _ = app.jobs.wake[usize::from(trials)].notified() => continue,
                _ = app.shutdown.cancelled() => return,
            }
        };
        let ctx = Ctx { app: app.clone(), id: v["id"].as_str().unwrap_or("").into(), cancel: cancel.clone(), sent: AtomicI64::new(0) };
        ctx.set(true, |v| {
            v["state"] = json!("running");
            v["error"] = Value::Null;
        });
        let work = async {
            let p = &v["params"];
            let s = |k: &str| p[k].as_str().unwrap_or("");
            match v["kind"].as_str() {
                Some("engine") => crate::engine::install(&app, &ctx, s("engine"), p["variant"].as_str()).await,
                Some("model") => crate::models::install(&app, &ctx, s("engine"), p["source"].as_str().unwrap_or("huggingface"), s("id"), s("variant"), p).await,
                Some("lora") => crate::lora::install(&app, &ctx, s("id"), s("path")).await,
                Some("trial") => {
                    ctx.step("시험 실행 중".into());
                    let say = |x: &str| match x.trim().strip_suffix(" 단계").and_then(|x| x.split_once('/')) {
                        Some((a, b)) => ctx.progress(a.parse().unwrap_or(0), b.parse().unwrap_or(0)),
                        None => ctx.step(x.trim().into()),
                    };
                    match crate::media::trial(&app, s("id"), &ctx.token(), &say).await {
                        Ok(r) => {
                            ctx.set(true, |v| v["result"] = r);
                            Ok(())
                        }
                        Err(e) => Err(anyhow::Error::msg(e)),
                    }
                }
                _ => anyhow::bail!("알 수 없는 작업입니다"),
            }
        };
        tokio::pin!(work);
        let r = tokio::select! {
            r = &mut work => r,
            _ = app.shutdown.cancelled() => {
                // 다음에 이어서 하도록 상태를 남겨 두고 자식만 정리한다
                cancel.cancel();
                let _ = tokio::time::timeout(std::time::Duration::from_secs(8), &mut work).await;
                return;
            }
        };
        let state = match &r {
            Ok(()) => "done",
            Err(_) if cancel.is_cancelled() => "cancelled",
            Err(_) => "failed",
        };
        ctx.set(true, |v| {
            v["state"] = json!(state);
            v["step"] = json!(match state {
                "done" => "완료",
                "cancelled" => "취소됨",
                _ => "실패",
            });
            if let (Err(e), "failed") = (&r, state) {
                v["error"] = json!(app.secrets.redact(clip(&crate::hub::why(e), 1000)));
            }
        });
    }
}
