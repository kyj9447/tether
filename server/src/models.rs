//! 받은 모델. 폴더 하나에 모델 하나이며, 받고 나면 백엔드와 카탈로그 항목을 자동으로 등록한다.
use crate::app::App;
use crate::engine;
use crate::hub::{self, Fetched};
use crate::jobs::Ctx;
use crate::util::*;
use serde_json::{json, Value};
use std::path::PathBuf;
use std::sync::Arc;

fn root(p: &Paths) -> PathBuf {
    p.share().join("models")
}

/// 모델 폴더에 남긴 기록. "key" 는 폴더 이름이자 백엔드 id 다.
pub fn manifests(p: &Paths) -> Vec<Value> {
    let mut v: Vec<Value> = std::fs::read_dir(root(p))
        .into_iter()
        .flatten()
        .flatten()
        .filter_map(|e| serde_json::from_slice::<Value>(&std::fs::read(e.path().join("tether.json")).ok()?).ok())
        .collect();
    v.sort_by(|a, b| a["key"].as_str().cmp(&b["key"].as_str()));
    v
}

fn key(p: &Paths, engine: &str, id: &str, variant: &str) -> String {
    let all = manifests(p);
    if let Some(m) = all.iter().find(|m| m["engine"] == engine && m["id"] == id && m["variant"] == variant) {
        return m["key"].as_str().unwrap_or("").into();
    }
    let base = match engine {
        "snowllm" => variant.to_string(),
        "halogen" => id.rsplit('/').next().unwrap_or(id).into(),
        _ => variant.rsplit('/').next().unwrap_or(variant).into(),
    };
    let mut s = String::new();
    for c in base.to_lowercase().chars() {
        let c = if c.is_ascii_alphanumeric() || c == '.' { c } else { '-' };
        if !(c == '-' && s.ends_with('-')) {
            s.push(c);
        }
    }
    let s = clip(s.trim_matches(['-', '.']), 48).trim_end_matches(['-', '.']).to_string();
    let s = if s.is_empty() { "model".into() } else { s };
    (1..).map(|n| if n == 1 { s.clone() } else { format!("{s}-{n}") }).find(|k| !root(p).join(k).exists()).unwrap_or(s)
}

/// 메모리에 맞는 가장 큰 컨텍스트
fn context(f: &Fetched, free: u64) -> u64 {
    let max = f.context.unwrap_or(65536);
    let fits = |c: u64| f.kv.is_none_or(|k| f.weights + f.weights / 20 + (1 << 30) + k * c <= free);
    let c = [65536, 49152, 32768, 24576, 16384, 8192].into_iter().find(|c| *c <= max && fits(*c)).unwrap_or(8192);
    c.min(max.max(2048))
}

fn efforts(f: &Fetched, ctx: u64) -> Vec<Value> {
    let out = (ctx / 4).min(16384);
    let one = |id: &str, label: &str, params: Value| {
        json!({"id": id, "label": label, "context_limit": ctx, "max_output_tokens": out, "compact_at": ctx - out - ctx / 16, "params": params})
    };
    if f.efforts.is_empty() {
        return vec![one("default", "기본", json!({}))];
    }
    f.efforts
        .iter()
        .map(|e| {
            let label = match *e {
                "off" => "생각 안 함",
                "on" => "생각",
                "low" => "낮음",
                "medium" => "보통",
                "high" => "높음",
                _ => "매우 높음",
            };
            let p = match (*e, f.template) {
                ("off", true) => json!({"chat_template_kwargs": {"enable_thinking": false}}),
                ("on", true) => json!({"chat_template_kwargs": {"enable_thinking": true}}),
                (x, true) => json!({"chat_template_kwargs": {"reasoning_effort": x}, "reasoning_effort": null}),
                ("off", false) => json!({"reasoning_effort": "none"}),
                ("on", false) => json!({}),
                (x, false) => json!({"reasoning_effort": x}),
            };
            one(e, label, p)
        })
        .collect()
}

pub async fn install(app: &Arc<App>, ctx: &Ctx, engine: &str, id: &str, variant: &str) -> anyhow::Result<()> {
    if engine::installed(&app.paths, engine).is_none() {
        engine::install(app, ctx, engine, None).await?;
    }
    let k = key(&app.paths, engine, id, variant);
    let dir = root(&app.paths).join(&k);
    std::fs::create_dir_all(&dir)?;
    let mark = |ready: bool, name: &str, bytes: u64| {
        let v = json!({"key": k, "engine": engine, "id": id, "variant": variant, "name": name, "bytes": bytes, "ready": ready});
        atomic_write(&dir.join("tether.json"), v.to_string().as_bytes(), 0o600)
    };
    // 받다가 멈춰도 목록에 보여 이어받거나 지울 수 있게 먼저 남긴다
    mark(false, id.rsplit('/').next().unwrap_or(id), 0)?;
    let f = hub::fetch_model(app, ctx, engine, id, variant, &dir).await?;
    ctx.step("모델 등록".into());
    register(app, engine, &k, &f).await?;
    mark(true, &f.name, f.bytes)?;
    Ok(())
}

async fn register(app: &Arc<App>, engine: &str, key: &str, f: &Fetched) -> anyhow::Result<()> {
    let ctx = context(f, hub::budget().await.0);
    let mut settings = f.settings.clone();
    settings["slots"] = json!(1);
    settings["context_per_slot"] = json!(ctx);
    let eff = efforts(f, ctx);
    let default = eff.last().and_then(|e| e["id"].as_str()).unwrap_or("default").to_string();
    for _ in 0..5 {
        let cur = app.config();
        let mut doc = cur.doc.clone();
        // 다시 받은 것이면 사용자가 바꾼 설정을 그대로 둔다
        if cur.cfg.backend(key).is_none() {
            doc["backends"].as_array_mut().ok_or_else(|| anyhow::anyhow!("설정이 올바르지 않습니다"))?.push(json!({"id": key, "name": f.name, "adapter": engine, "settings": settings}));
        }
        if !cur.cfg.catalog.iter().any(|c| c.backend_id == key) {
            let order = cur.cfg.catalog.len();
            let id = if cur.cfg.entry(key).is_none() { key.to_string() } else { new_id("model") };
            doc["catalog"].as_array_mut().ok_or_else(|| anyhow::anyhow!("설정이 올바르지 않습니다"))?.push(json!({
                "id": id, "name": f.name, "description": engine::name(engine), "backend_id": key, "model": f.model.as_deref().unwrap_or(key), "order": order, "hidden": false,
                "capabilities": {"tools": f.tools, "images": false, "reasoning": !f.efforts.is_empty()},
                "default_effort": default, "efforts": eff, "sampling": {"temperature": null, "top_p": null}, "instructions": ""
            }));
            if doc["default_catalog_id"].is_null() {
                doc["default_catalog_id"] = json!(id);
            }
        }
        match app.apply(Some(cur.revision), doc, false, false, Some(format!("모델 추가: {}", f.name))).await {
            Ok(_) => return Ok(()),
            Err(e) if e.kind == "conflict" => continue, // 그 사이 앱이 설정을 바꿨다
            Err(e) => anyhow::bail!("모델을 등록하지 못했습니다: {}{}", e.message, e.issues.map(|i| format!(" {i}")).unwrap_or_default()),
        }
    }
    anyhow::bail!("설정이 계속 바뀌어 모델을 등록하지 못했습니다")
}

pub fn list(app: &App) -> Value {
    let c = app.config();
    let items: Vec<Value> = manifests(&app.paths)
        .into_iter()
        .map(|mut m| {
            let k = m["key"].as_str().unwrap_or("").to_string();
            m["catalog_id"] = json!(c.cfg.catalog.iter().find(|e| e.backend_id == k).map(|e| &e.id));
            m
        })
        .collect();
    json!({"items": items})
}

/// 엔진을 멈추고 설정에서 뺀 뒤 파일을 지운다
pub async fn remove(app: &Arc<App>, key: &str, force: bool) -> RpcResult {
    let m = manifests(&app.paths).into_iter().find(|m| m["key"] == key).ok_or_else(|| RpcError::not_found("모델을 찾을 수 없습니다"))?;
    let params = json!({"engine": m["engine"], "id": m["id"], "variant": m["variant"]});
    if app.jobs.list()["items"].as_array().is_some_and(|a| a.iter().any(|j| j["params"] == params && matches!(j["state"].as_str(), Some("queued" | "running")))) {
        return Err(RpcError::busy("이 모델을 받는 중입니다. 먼저 취소하세요"));
    }
    if app.active_by_backend().get(key).copied().unwrap_or(0) > 0 {
        if !force {
            return Err(RpcError::busy("이 모델을 쓰는 작업이 진행 중입니다"));
        }
        app.stop_turns_on(key, crate::app::BY_USER).await;
    }
    loop {
        let cur = app.config();
        if cur.cfg.backend(key).is_none() {
            break;
        }
        let mut doc = cur.doc.clone();
        drop_backends(&mut doc, |b| b["id"] == key);
        match app.apply(Some(cur.revision), doc, false, false, Some(format!("모델 삭제: {}", m["name"].as_str().unwrap_or(key)))).await {
            Err(e) if e.kind == "conflict" => {}
            r => {
                r?;
            }
        }
    }
    app.backends.stop(key).await;
    let d = root(&app.paths).join(key);
    // 기록에 적힌 이름이 폴더 밖을 가리킬 수 없게 한다
    if key.is_empty() || key.contains('/') || key.starts_with('.') {
        return Err(RpcError::internal("모델 폴더 이름이 올바르지 않습니다"));
    }
    tokio::task::spawn_blocking(move || std::fs::remove_dir_all(d))
        .await
        .map_err(|_| RpcError::internal("내부 오류가 발생했습니다"))?
        .map_err(|e| RpcError::internal(format!("파일을 지우지 못했습니다: {e}")))?;
    Ok(json!({}))
}

/// 조건에 맞는 백엔드와 그것을 쓰는 카탈로그 항목을 뺀다. 바뀌었으면 true
pub fn drop_backends(doc: &mut Value, gone: impl Fn(&Value) -> bool) -> bool {
    let arr = |v: &Value| v.as_array().cloned().unwrap_or_default();
    let (backends, catalog) = (arr(&doc["backends"]), arr(&doc["catalog"]));
    let keep: Vec<Value> = backends.iter().filter(|b| !gone(b)).cloned().collect();
    let cat: Vec<Value> = catalog.iter().filter(|c| keep.iter().any(|b| b["id"] == c["backend_id"])).cloned().collect();
    if keep.len() == backends.len() && cat.len() == catalog.len() {
        return false;
    }
    if !cat.iter().any(|c| c["id"] == doc["default_catalog_id"]) {
        doc["default_catalog_id"] = cat.first().map_or(Value::Null, |c| c["id"].clone());
    }
    doc["backends"] = json!(keep);
    doc["catalog"] = json!(cat);
    true
}

#[cfg(test)]
mod tests {
    use super::*;

    fn fetched(kv: Option<u64>, context: Option<u64>, weights: u64) -> Fetched {
        Fetched { name: "M".into(), model: None, settings: json!({}), efforts: vec!["off", "on"], template: true, tools: true, kv, context, weights, bytes: weights }
    }

    #[test]
    fn context_follows_memory_and_model() {
        let g = 1u64 << 30;
        assert_eq!(context(&fetched(Some(100 << 10), Some(262_144), 10 * g), 60 * g), 65536);
        assert_eq!(context(&fetched(Some(1 << 20), Some(262_144), 10 * g), 45 * g), 32768);
        assert_eq!(context(&fetched(Some(1 << 20), Some(262_144), 90 * g), 45 * g), 8192);
        assert_eq!(context(&fetched(None, Some(4096), g), 45 * g), 4096);
    }

    #[test]
    fn efforts_are_valid() {
        for c in [4096u64, 8192, 65536] {
            for e in efforts(&fetched(None, None, 1), c) {
                let n = |k: &str| e[k].as_u64().unwrap();
                assert!(n("max_output_tokens") < c && n("compact_at") + n("max_output_tokens") <= c && n("compact_at") > 0);
            }
        }
    }

    #[test]
    fn dropping_keeps_references_valid() {
        let mut d = json!({"schema": 1, "default_catalog_id": "a", "backends": [{"id": "x", "adapter": "openai"}, {"id": "y", "adapter": "llama_cpp"}],
            "catalog": [{"id": "a", "backend_id": "x"}, {"id": "b", "backend_id": "y"}]});
        assert!(drop_backends(&mut d, |b| b["adapter"] == "openai"));
        assert_eq!((d["default_catalog_id"].as_str(), d["catalog"].as_array().unwrap().len()), (Some("b"), 1));
        assert!(!drop_backends(&mut d, |b| b["adapter"] == "openai"));
        assert!(drop_backends(&mut d, |_| true));
        assert!(d["default_catalog_id"].is_null());
    }
}
