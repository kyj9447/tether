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

fn key(p: &Paths, engine: &str, source: &str, id: &str, variant: &str, family: Option<&str>) -> String {
    let all = manifests(p);
    if let Some(m) =
        all.iter().find(|m| m["engine"] == engine && m["id"] == id && m["variant"] == variant && (family.is_none() || m["family"].is_null() || m["family"] == json!(family)) && m["source"].as_str().unwrap_or("huggingface") == source)
    {
        return m["key"].as_str().unwrap_or("").into();
    }
    let base = match engine {
        "snowllm" | "flm" => variant.to_string(),
        "strata" => format!("{id}-{variant}"),
        "sdcpp" if hub::valid_path(variant) && crate::media::weights(variant) => {
            std::path::Path::new(variant).file_stem().unwrap_or_default().to_string_lossy().into_owned()
        }
        "sdcpp" => format!("{}-{variant}", id.rsplit('/').next().unwrap_or(id).trim_end_matches("-GGUF")),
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

fn thinking(f: &Fetched) -> Vec<Value> {
    let one = |id: &str, label: &str, params: Value| json!({"id": id, "label": label, "params": params});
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

pub async fn install(app: &Arc<App>, ctx: &Ctx, engine: &str, source: &str, id: &str, variant: &str, params: &Value) -> anyhow::Result<()> {
    let setup = match engine {
        "sdcpp" => Some(hub::setup(app, id, variant, params["family"].as_str(), params.get("parts").filter(|v| !v.is_null())).map_err(anyhow::Error::msg)?),
        _ => None,
    };
    if engine::installed(&app.paths, engine).is_none() {
        engine::install(app, ctx, engine, None).await?;
    }
    let k = key(&app.paths, engine, source, id, variant, setup.as_ref().map(|s| s.family.id));
    let dir = root(&app.paths).join(&k);
    std::fs::create_dir_all(&dir)?;
    let mark = |ready: bool, name: &str, bytes: u64| {
        let mut v = json!({"key": k, "engine": engine, "source": source, "id": id, "variant": variant, "name": name, "bytes": bytes, "ready": ready});
        if let Some(s) = &setup {
            (v["family"], v["parts"]) = (json!(s.family.id), s.parts.clone());
        }
        atomic_write(&dir.join("tether.json"), v.to_string().as_bytes(), 0o600)
    };
    // 받다가 멈춰도 목록에 보여 이어받거나 지울 수 있게 먼저 남긴다
    mark(false, id.rsplit('/').next().unwrap_or(id), 0)?;
    let f = hub::fetch_model(app, ctx, engine, source, id, variant, setup.as_ref(), &dir).await?;
    ctx.step("모델 등록".into());
    register(app, engine, &k, &f).await?;
    mark(true, &f.name, f.bytes)?;
    Ok(())
}

async fn register(app: &Arc<App>, engine: &str, key: &str, f: &Fetched) -> anyhow::Result<()> {
    let ctx = match engine {
        // Strata 는 실행할 때마다 남은 메모리에 맞춰 모델을 나눠 올린다
        "strata" => f.context.unwrap_or(32768).min(32768),
        _ => context(f, hub::budget().await.0),
    };
    // 이미지·영상 모델은 도구로만 쓰므로 thinking 이 없다
    let media = crate::adapters::find(engine).is_some_and(|a| a.media);
    let levels = if media { vec![] } else { thinking(f) };
    for _ in 0..5 {
        let cur = app.config();
        let mut doc = cur.doc.clone();
        let bad = || anyhow::anyhow!("설정이 올바르지 않습니다");
        // 다시 받은 것이면 사용자가 바꾼 이름과 프로파일을 그대로 둔다
        if cur.cfg.model(key).is_none() {
            doc["models"].as_array_mut().ok_or_else(bad)?.push(json!({
                "id": key, "name": f.name, "engine": engine, "model": f.model.as_deref().unwrap_or(key), "settings": f.settings,
                "tools": f.tools, "vision": f.vision, "thinking": levels, "max_context": f.context, "kv": f.kv, "weights": f.weights,
            }));
        }
        if !cur.cfg.profiles.iter().any(|c| c.model_id == key) {
            let p = if media { media_profile(&cur.cfg, key, &f.name) } else { new_profile(&cur.cfg, key, &f.name, &levels, ctx) };
            if doc["default_profile_id"].is_null() && !media {
                doc["default_profile_id"] = p["id"].clone();
            }
            doc["profiles"].as_array_mut().ok_or_else(bad)?.push(p);
        }
        match app.apply(Some(cur.revision), doc, false, false, Some(format!("모델 추가: {}", f.name))).await {
            Ok(_) => return Ok(()),
            Err(e) if e.kind == "conflict" => continue, // 그 사이 앱이 설정을 바꿨다
            Err(e) => anyhow::bail!("모델을 등록하지 못했습니다: {}{}", e.message, e.issues.map(|i| format!(" {i}")).unwrap_or_default()),
        }
    }
    anyhow::bail!("설정이 계속 바뀌어 모델을 등록하지 못했습니다")
}

fn alias(cfg: &crate::config::Config, name: &str) -> String {
    (1..).map(|n| if n == 1 { name.to_string() } else { format!("{name} {n}") }).find(|n| cfg.by_alias(n).is_none()).unwrap_or_default()
}
fn media_profile(cfg: &crate::config::Config, model: &str, name: &str) -> Value {
    json!({"id": if cfg.entry(model).is_none() { model.to_string() } else { new_id("profile") }, "model_id": model, "name": alias(cfg, name),
           "order": cfg.profiles.len(), "hidden": false, "settings": {}})
}

/// 모델을 받으면 바로 쓸 수 있게 만드는 첫 프로파일
fn new_profile(cfg: &crate::config::Config, model: &str, name: &str, levels: &[Value], ctx: u64) -> Value {
    let out = (ctx / 4).min(16384);
    json!({
        "id": if cfg.entry(model).is_none() { model.to_string() } else { new_id("profile") }, "model_id": model, "name": alias(cfg, name),
        "order": cfg.profiles.len(), "hidden": false, "settings": {"context_per_slot": ctx},
        "thinking": levels.iter().map(|l| l["id"].clone()).collect::<Vec<_>>(), "default_thinking": levels.last().map(|l| l["id"].clone()),
        "max_output_tokens": out, "compact_at": ctx - out - ctx / 16,
        "sampling": {"temperature": null, "top_p": null}, "instructions": "",
    })
}

pub fn list(app: &App) -> Value {
    let c = app.config();
    let items: Vec<Value> = manifests(&app.paths)
        .into_iter()
        .map(|mut m| {
            let k = m["key"].as_str().unwrap_or("").to_string();
            m["profiles"] = json!(c.cfg.profiles.iter().filter(|e| e.model_id == k).map(|e| &e.id).collect::<Vec<_>>());
            m
        })
        .collect();
    json!({"items": items})
}

/// 엔진을 멈추고 설정에서 뺀 뒤 파일을 지운다
pub async fn remove(app: &Arc<App>, key: &str, force: bool) -> RpcResult {
    let m = manifests(&app.paths).into_iter().find(|m| m["key"] == key).ok_or_else(|| RpcError::not_found("모델을 찾을 수 없습니다"))?;
    let same = |p: &Value| ["engine", "id", "variant"].iter().all(|k| p[k] == m[k]) && (p["family"].is_null() || p["family"] == m["family"]);
    if app.jobs.list()["items"].as_array().is_some_and(|a| a.iter().any(|j| j["kind"] == "model" && same(&j["params"]) && matches!(j["state"].as_str(), Some("queued" | "running"))))
    {
        return Err(RpcError::busy("이 모델을 받는 중입니다. 먼저 취소하세요"));
    }
    // 이 모델을 쓰는 실행 항목 전부
    let users = |c: &crate::config::Config| c.backends.iter().filter(|b| b.model_id == key).map(|b| b.id.clone()).collect::<Vec<_>>();
    let ids = users(&app.config().cfg);
    let active = app.active_by_backend();
    if ids.iter().any(|i| active.get(i).copied().unwrap_or(0) > 0) {
        if !force {
            return Err(RpcError::busy("이 모델을 쓰는 작업이 진행 중입니다"));
        }
        for i in &ids {
            app.stop_turns_on(i, crate::app::BY_USER).await;
        }
    }
    loop {
        let cur = app.config();
        if cur.cfg.model(key).is_none() {
            break;
        }
        let mut doc = cur.doc.clone();
        drop_models(&mut doc, |b| b["id"] == key);
        match app.apply(Some(cur.revision), doc, false, false, Some(format!("모델 삭제: {}", m["name"].as_str().unwrap_or(key)))).await {
            Err(e) if e.kind == "conflict" => {}
            r => {
                r?;
            }
        }
    }
    for i in &ids {
        app.backends.stop(i).await;
    }
    let d = root(&app.paths).join(key);
    // 기록에 적힌 이름이 폴더 밖을 가리킬 수 없게 한다
    if key.is_empty() || key.contains('/') || key.starts_with('.') {
        return Err(RpcError::internal("모델 폴더 이름이 올바르지 않습니다"));
    }
    let paths = app.paths.clone();
    tokio::task::spawn_blocking(move || std::fs::remove_dir_all(d).inspect(|_| crate::blobs::prune(&paths)))
        .await
        .map_err(|_| RpcError::internal("내부 오류가 발생했습니다"))?
        .map_err(|e| RpcError::internal(format!("파일을 지우지 못했습니다: {e}")))?;
    Ok(json!({}))
}

/// 없어진 이미지·영상 프로파일을 가리키는 선택을 자동으로 되돌린다
pub fn unpin(doc: &mut Value) {
    let ids: Vec<Value> = doc["profiles"].as_array().into_iter().flatten().map(|p| p["id"].clone()).collect();
    for p in doc["profiles"].as_array_mut().into_iter().flatten() {
        if let Some(m) = p.get_mut("media").and_then(Value::as_object_mut) {
            m.retain(|_, v| v == "off" || ids.contains(v));
        }
    }
}

/// 조건에 맞는 모델과 그 프로파일을 뺀다. 바뀌었으면 true
pub fn drop_models(doc: &mut Value, gone: impl Fn(&Value) -> bool) -> bool {
    let arr = |v: &Value| v.as_array().cloned().unwrap_or_default();
    let (models, profiles) = (arr(&doc["models"]), arr(&doc["profiles"]));
    let keep: Vec<Value> = models.iter().filter(|b| !gone(b)).cloned().collect();
    let left: Vec<Value> = profiles.iter().filter(|c| keep.iter().any(|b| b["id"] == c["model_id"])).cloned().collect();
    if keep.len() == models.len() && left.len() == profiles.len() {
        return false;
    }
    if !left.iter().any(|c| c["id"] == doc["default_profile_id"]) {
        doc["default_profile_id"] = left.first().map_or(Value::Null, |c| c["id"].clone());
    }
    doc["models"] = json!(keep);
    doc["profiles"] = json!(left);
    unpin(doc);
    true
}

#[cfg(test)]
mod tests {
    use super::*;

    fn fetched(kv: Option<u64>, context: Option<u64>, weights: u64) -> Fetched {
        Fetched {
            name: "M".into(),
            model: None,
            settings: json!({}),
            efforts: vec!["off", "on"],
            template: true,
            tools: true,
            vision: false,
            kv,
            context,
            weights,
            bytes: weights,
        }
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
    fn first_profile_is_valid() {
        let empty = crate::config::parse(&json!({"schema": 2, "models": [], "profiles": []})).unwrap();
        let levels = thinking(&fetched(None, None, 1));
        for c in [4096u64, 8192, 65536] {
            let p = new_profile(&empty, "m", "M", &levels, c);
            let n = |k: &str| p[k].as_u64().unwrap();
            assert!(n("max_output_tokens") < c && n("compact_at") + n("max_output_tokens") <= c && n("compact_at") > 0);
            assert_eq!((&p["thinking"], &p["default_thinking"]), (&json!(["off", "on"]), &json!("on")));
        }
    }

    #[test]
    fn dropping_keeps_references_valid() {
        let mut d = json!({"schema": 2, "default_profile_id": "a", "models": [{"id": "x", "engine": "openai"}, {"id": "y", "engine": "llama_cpp"}],
            "profiles": [{"id": "a", "model_id": "x"}, {"id": "b", "model_id": "y"}]});
        assert!(drop_models(&mut d, |b| b["engine"] == "openai"));
        assert_eq!((d["default_profile_id"].as_str(), d["profiles"].as_array().unwrap().len()), (Some("b"), 1));
        assert!(!drop_models(&mut d, |b| b["engine"] == "openai"));
        assert!(drop_models(&mut d, |_| true));
        assert!(d["default_profile_id"].is_null());
        let mut d = json!({"profiles": [{"id": "a"}, {"id": "b", "media": {"image": "gone", "edit": "a", "video": "off"}}]});
        unpin(&mut d);
        assert_eq!(d, json!({"profiles": [{"id": "a"}, {"id": "b", "media": {"edit": "a", "video": "off"}}]}));
    }
}
