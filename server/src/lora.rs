//! 이미지·영상 모델에 더하는 LoRA. 폴더 하나에 파일 하나이며, 프로파일에서 골라 강도를 정한다.
use crate::app::App;
use crate::hub;
use crate::jobs::Ctx;
use crate::util::*;
use serde_json::{json, Map, Value};
use std::path::{Path, PathBuf};
use std::sync::Arc;

pub const MOST: usize = 8;

fn root(p: &Paths) -> PathBuf {
    p.share().join("loras")
}
pub fn list(p: &Paths) -> Vec<Value> {
    let mut v: Vec<Value> = std::fs::read_dir(root(p))
        .into_iter()
        .flatten()
        .flatten()
        .filter_map(|e| serde_json::from_slice::<Value>(&std::fs::read(e.path().join("tether.json")).ok()?).ok())
        .collect();
    v.sort_by(|a, b| a["name"].as_str().cmp(&b["name"].as_str()));
    v
}
/// 폴더 이름으로 쓸 수 있는 id
pub fn valid(id: &str) -> bool {
    !id.is_empty() && id.len() <= 80 && !id.starts_with('.') && id.bytes().all(|b| b.is_ascii_alphanumeric() || b"._-".contains(&b))
}

pub async fn install(app: &Arc<App>, ctx: &Ctx, repo: &str, file: &str) -> anyhow::Result<()> {
    let same = list(&app.paths).into_iter().find(|m| m["repo"] == repo && m["file"] == file);
    let id = same.and_then(|m| m["id"].as_str().map(String::from)).unwrap_or_else(|| new_id("lora"));
    let dir = root(&app.paths).join(&id);
    let r = hub::fetch_lora(app, ctx, repo, file, &dir).await;
    let (bytes, family, trigger) = match r {
        Ok(x) => x,
        Err(e) => {
            // 기록이 없는 폴더는 목록에 나오지 않으므로 남기지 않는다
            if !dir.join("tether.json").exists() {
                let _ = std::fs::remove_dir_all(&dir);
            }
            return Err(e);
        }
    };
    let name = Path::new(file).file_stem().unwrap_or_default().to_string_lossy().into_owned();
    let v = json!({"id": id, "repo": repo, "file": file, "name": name, "bytes": bytes, "family": family, "trigger": trigger});
    atomic_write(&dir.join("tether.json"), v.to_string().as_bytes(), 0o600)?;
    Ok(())
}

/// 프로파일에서 뺀 뒤 파일을 지운다
pub async fn remove(app: &Arc<App>, id: &str) -> RpcResult {
    if !valid(id) || !list(&app.paths).iter().any(|m| m["id"] == id) {
        return Err(RpcError::not_found("LoRA 를 찾을 수 없습니다"));
    }
    loop {
        let cur = app.config();
        let mut doc = cur.doc.clone();
        if !drop(&mut doc, id) {
            break;
        }
        match app.apply(Some(cur.revision), doc, false, false, Some("LoRA 삭제".into())).await {
            Err(e) if e.kind == "conflict" => {}
            r => {
                r?;
            }
        }
    }
    let (d, paths) = (root(&app.paths).join(id), app.paths.clone());
    tokio::task::spawn_blocking(move || std::fs::remove_dir_all(d).inspect(|_| crate::blobs::prune(&paths)))
        .await
        .map_err(|_| RpcError::internal("내부 오류가 발생했습니다"))?
        .map_err(|e| RpcError::internal(format!("파일을 지우지 못했습니다: {e}")))?;
    Ok(json!({}))
}
fn drop(doc: &mut Value, id: &str) -> bool {
    let mut changed = false;
    for p in doc["profiles"].as_array_mut().into_iter().flatten() {
        if let Some(a) = p["settings"].get_mut("loras").and_then(Value::as_array_mut) {
            let n = a.len();
            a.retain(|x| x["id"] != id);
            changed |= a.len() != n;
        }
    }
    changed
}

/// 설정 값이 올바른지: [{"id", "strength"}]
pub fn check(v: &Value) -> bool {
    v.as_array().is_some_and(|a| {
        a.len() <= MOST
            && a.iter().enumerate().all(|(i, x)| {
                x["id"].as_str().is_some_and(valid) && x["strength"].as_f64().is_some_and(|n| (-2.0..=2.0).contains(&n)) && !a[..i].iter().any(|y| y["id"] == x["id"])
            })
    })
}

/// 고른 LoRA 를 한 폴더에 이어 놓고 지시문 (앞, 끝)에 붙일 말을 돌려준다.
/// 호출어가 있는 LoRA 는 그 말이 없으면 거의 효과가 없다.
pub fn attach(p: &Paths, settings: &Map<String, Value>, prompt: &str, to: &Path) -> Result<(String, String), String> {
    let want = settings.get("loras").and_then(Value::as_array).cloned().unwrap_or_default();
    let have = list(p);
    let (mut words, mut out) = (String::new(), String::new());
    let low = prompt.to_lowercase();
    for (i, x) in want.iter().enumerate() {
        let n = x["strength"].as_f64().unwrap_or(1.0);
        if n == 0.0 {
            continue;
        }
        let m = have.iter().find(|m| m["id"] == x["id"]).ok_or("프로파일의 LoRA 가 서버에 없습니다")?;
        let file = root(p).join(m["id"].as_str().unwrap_or("")).join(m["file"].as_str().unwrap_or(""));
        std::fs::create_dir_all(to).map_err(|e| e.to_string())?;
        std::os::unix::fs::symlink(&file, to.join(format!("l{i}.safetensors"))).map_err(|e| e.to_string())?;
        out += &format!("<lora:l{i}:{n}>");
        let t = m["trigger"].as_str().unwrap_or("");
        if !t.is_empty() && !low.contains(&t.to_lowercase()) && !words.contains(t) {
            words += &format!("{t}, ");
        }
    }
    Ok((words, out))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn settings_are_checked_and_cleaned() {
        assert!(check(&json!([{"id": "lora_1", "strength": 0.8}, {"id": "lora_2", "strength": -1}])));
        for bad in [json!([{"id": "../x", "strength": 1}]), json!([{"id": "a", "strength": 9}]), json!([{"id": "a"}]), json!("a"), json!([{"id": "a", "strength": 1}, {"id": "a", "strength": 1}])] {
            assert!(!check(&bad), "{bad}");
        }
        let mut d = json!({"profiles": [{"settings": {"loras": [{"id": "a", "strength": 1}, {"id": "b", "strength": 1}]}}, {"settings": {}}]});
        assert!(drop(&mut d, "a") && !drop(&mut d, "a"));
        assert_eq!(d["profiles"][0]["settings"]["loras"][0]["id"], "b");
    }
}
