//! 서버 설정: 백엔드 → 모델 → 프로파일, 작업 진행, 상태, 워크스페이스 설정
use super::ui::{one, In, Ui};
use super::{items, text, Link};
use crate::util::*;
use serde_json::{json, Value};
use std::time::Duration;

fn size(v: &Value) -> String {
    match v.as_f64() {
        Some(b) if b >= 1e9 => format!("{:.1}GB", b / 1e9),
        Some(b) => format!("{:.0}MB", b / 1e6),
        None => "?".into(),
    }
}
fn gib(v: &Value) -> String {
    v.as_f64().map_or("?".into(), |b| format!("{:.1}GiB", b / (1u64 << 30) as f64))
}
fn pct(v: &Value) -> String {
    v.as_f64().map_or("?".into(), |b| format!("{b:.0}%"))
}

async fn get(ui: &mut Ui, l: &mut Link, m: &str, p: Value) -> Option<Value> {
    let r = l.call(m, p).await;
    ui.ok(r)
}
async fn rows(ui: &mut Ui, l: &mut Link, m: &str, p: Value) -> Option<Vec<Value>> {
    Some(items(&get(ui, l, m, p).await?["items"]).cloned().collect())
}

pub async fn menu(ui: &mut Ui, l: &mut Link) {
    loop {
        ui.head("서버 설정");
        ui.list(&["백엔드", "모델", "프로파일", "작업 진행", "서버 상태"].map(String::from));
        ui.dim("번호 · b 뒤로");
        let Some(s) = ui.line("설정> ", "").await else { return };
        match s.as_str() {
            "1" => backends(ui, l).await,
            "2" => models(ui, l).await,
            "3" => profiles(ui, l).await,
            "4" => jobs(ui, l).await,
            "5" => monitor(ui, l).await,
            "b" | "q" => return,
            "" => continue,
            _ => {
                ui.out("번호를 확인하세요");
                Some(())
            }
        };
    }
}

async fn backends(ui: &mut Ui, l: &mut Link) -> Option<()> {
    loop {
        let all = rows(ui, l, "engine.list", json!({})).await?;
        let (can, no): (Vec<Value>, Vec<Value>) = all.into_iter().partition(|e| e["supported"] == true || e["installed"].is_object());
        ui.head("백엔드");
        let rs: Vec<String> = can
            .iter()
            .map(|e| {
                let st = match e["installed"]["version"].as_str() {
                    Some(v) => format!("[설치됨 {}]", one(v, 30)),
                    None => String::new(),
                };
                format!("{}  {}  {st}", one(text(e, "name"), 40), one(text(e, "description"), 100))
            })
            .collect();
        ui.list(&rs);
        for e in &no {
            ui.dim(&format!("  ✗ {}: {}", one(text(e, "name"), 40), one(text(e, "reason"), 200)));
        }
        ui.dim("번호 설치·업데이트 · d 번호 삭제 · b 뒤로");
        let s = ui.line("백엔드> ", "").await?;
        if s == "b" || s.is_empty() {
            return Some(());
        }
        let Some((c, i)) = ui.parse(&s, can.len()) else { continue };
        let e = &can[i];
        let name = one(text(e, "name"), 40);
        match c {
            '\0' => {
                ui.out(format!("{} · {} · 필요 공간 {}GiB", one(text(e, "source"), 80), one(text(e, "license"), 80), e["need_gib"]));
                for k in ["reason", "warning"] {
                    if let Some(w) = e[k].as_str() {
                        ui.out(format!("주의: {}", one(w, 300)));
                    }
                }
                let vs: Vec<String> = items(&e["variants"]).filter_map(Value::as_str).map(String::from).collect();
                let rec = text(e, "recommended").to_string();
                let v = if vs.len() > 1 { ui.line(&format!("종류 ({}): ", vs.join(", ")), &rec).await? } else { rec.clone() };
                let v = if v.is_empty() { rec } else { v };
                if ui.yes(&format!("{name} 설치")).await {
                    if let Some(j) = get(ui, l, "engine.install", json!({"id": e["id"], "variant": v})).await {
                        watch(ui, l, text(&j["job"], "id")).await;
                    }
                }
            }
            'd' if e["installed"].is_object() => {
                if ui.yes(&format!("{name} 삭제")).await {
                    get(ui, l, "engine.remove", json!({"id": e["id"]})).await;
                }
            }
            _ => ui.out("없는 명령입니다"),
        }
    }
}

async fn models(ui: &mut Ui, l: &mut Link) -> Option<()> {
    loop {
        let ms = rows(ui, l, "model.list", json!({})).await?;
        ui.head("모델");
        let rs: Vec<String> = ms.iter().map(|m| format!("{}  {}  {}{}", one(text(m, "name"), 80), text(m, "engine"), size(&m["bytes"]), if m["ready"] == true { "" } else { "  [준비 안 됨]" })).collect();
        ui.list(&rs);
        ui.dim("n 설치 · d 번호 삭제 · b 뒤로");
        let s = ui.line("모델> ", "").await?;
        match s.as_str() {
            "b" | "" => return Some(()),
            "n" => {
                install_model(ui, l).await;
                continue;
            }
            _ => {}
        }
        match ui.parse(&s, ms.len()) {
            Some(('d', i)) => {
                if ui.yes(&format!("{} 의 파일과 프로파일 삭제", one(text(&ms[i], "name"), 80))).await {
                    get(ui, l, "model.remove", json!({"key": ms[i]["key"], "force": false})).await;
                }
            }
            Some(_) => ui.out("없는 명령입니다"),
            None => {}
        }
    }
}

async fn install_model(ui: &mut Ui, l: &mut Link) -> Option<()> {
    let es: Vec<Value> = rows(ui, l, "engine.list", json!({})).await?.into_iter().filter(|e| e["supported"] == true || e["installed"].is_object()).collect();
    ui.head("어느 백엔드로 실행할까요");
    ui.list(&es.iter().map(|e| format!("{}  {}{}", one(text(e, "name"), 40), one(text(e, "description"), 100), if e["installed"].is_object() { "" } else { "  (함께 설치)" })).collect::<Vec<_>>());
    let s = ui.line("백엔드 번호: ", "").await?;
    let (_, i) = ui.parse(&s, es.len())?;
    let engine = es[i]["id"].clone();
    let mut query = ui.line("검색어 (비우면 추천): ", "").await?;
    let mut cursor = Value::Null;
    let mut ms: Vec<Value> = vec![];
    let mut seen = 0;
    loop {
        // 좋은 후보가 위로 밀려나지 않게 조금씩 보여 준다
        if seen == ms.len() {
            let v = get(ui, l, "model.search", json!({"engine": engine, "query": query, "cursor": cursor})).await?;
            ms.extend(items(&v["items"]).cloned());
            cursor = v["next_cursor"].clone();
            for w in items(&v["warnings"]).filter_map(Value::as_str) {
                ui.dim(&one(w, 200));
            }
        }
        if seen == 0 {
            ui.head("찾은 모델");
        }
        let end = (seen + 15).min(ms.len());
        for (i, m) in ms.iter().enumerate().take(end).skip(seen) {
            let n = m["downloads"].as_i64().map(|n| format!(" · 받음 {n}")).unwrap_or_default();
            let flags = [("official", " · 공식"), ("gated", " · 동의 필요")].iter().filter(|x| m[x.0] == true).map(|x| x.1).collect::<String>();
            let n = m["summary"].as_str().map_or(n, |s| format!(" · {}", one(s, 60)));
            ui.out(format!("  {}. {}  {} · {}{n}{flags}", i + 1, one(text(m, "name"), 90), one(text(m, "author"), 40), text(m, "source")));
        }
        seen = end;
        let more = seen < ms.len() || !cursor.is_null();
        ui.dim(&format!("번호 고르기 · /검색어 다시 찾기{} · b 취소", if more { " · m 더 보기" } else { "" }));
        loop {
            let s = ui.line("모델> ", "").await?;
            match s.as_str() {
                "b" => return None,
                "m" if more => break,
                _ if s.starts_with('/') => {
                    query = s[1..].trim().into();
                    (cursor, seen) = (Value::Null, 0);
                    ms.clear();
                    break;
                }
                _ => {}
            }
            if let Some((_, i)) = ui.parse(&s, seen) {
                return pick_size(ui, l, &engine, &ms[i]).await;
            }
        }
    }
}

async fn pick_size(ui: &mut Ui, l: &mut Link, engine: &Value, m: &Value) -> Option<()> {
    let f = get(ui, l, "model.files", json!({"engine": engine, "source": m["source"], "id": m["id"]})).await?;
    let vs: Vec<Value> = items(&f["variants"]).cloned().collect();
    ui.head(&one(text(m, "name"), 100));
    if let Some(x) = f["license"].as_str() {
        ui.out(format!("라이선스: {}", one(x, 80)));
    }
    ui.list(
        &vs.iter()
            .map(|v| {
                let fit = match text(v, "fit") {
                    "busy" => " · 지금은 메모리 부족",
                    "slow" => " · 디스크를 함께 써서 느림",
                    _ => "",
                };
                format!("{}  {}{fit}{}{}", one(text(v, "label"), 60), size(&v["bytes"]), if v["recommended"] == true { " · 추천" } else { "" }, if v["installed"] == true { " · 설치됨" } else { "" })
            })
            .collect::<Vec<_>>(),
    );
    if vs.is_empty() {
        ui.out("이 서버에 맞는 크기가 없습니다");
        return None;
    }
    let rec = vs.iter().position(|v| v["recommended"] == true).map_or(String::new(), |i| (i + 1).to_string());
    let s = ui.line("크기 번호: ", &rec).await?;
    let (_, i) = ui.parse(if s.is_empty() { &rec } else { &s }, vs.len())?;
    let mut want = json!({"engine": engine, "source": m["source"], "id": m["id"], "variant": vs[i]["id"]});
    if engine == "sdcpp" {
        media_setup(ui, l, &f, &vs[i], &mut want).await?;
    }
    let j = get(ui, l, "model.install", want).await?;
    watch(ui, l, text(&j["job"], "id")).await;
    Some(())
}

/// 이미지·영상 모델의 계열과 함께 쓸 부품을 정한다
async fn media_setup(ui: &mut Ui, l: &mut Link, f: &Value, v: &Value, want: &mut Value) -> Option<()> {
    let (mut f, mut parts) = (f.clone(), v["parts"].clone());
    let free = items(&f["families"]).next().is_some();
    loop {
        let ps: Vec<Value> = items(&f["parts"]).cloned().collect();
        ui.head("구성");
        if free {
            ui.out(format!("계열: {}", f["summary"].as_str().map_or("고르세요".into(), |s| format!("{} ({})", family(&f), one(s, 60)))));
        }
        ui.list(
            &ps.iter()
                .map(|p| {
                    let now = match parts.get(text(p, "role")) {
                        None => format!("{} {}", one(text(p, "path"), 90), size(&p["bytes"])),
                        Some(Value::Null) => "모델에 든 것".into(),
                        Some(x) => format!("{} (바꿈)", one(text(x, "path"), 90)),
                    };
                    format!("{}: {now}", text(p, "label"))
                })
                .collect::<Vec<_>>(),
        );
        ui.dim(&format!("Enter 설치 · 번호 부품 바꾸기 · r 번호 기본으로{} · b 취소", if free { " · f 계열 바꾸기" } else { "" }));
        let s = ui.line("구성> ", "").await?;
        match s.as_str() {
            "b" => return None,
            "" if f["family"].is_null() => ui.out("계열을 먼저 고르세요"),
            "" => {
                (want["family"], want["parts"]) = (f["family"].clone(), parts);
                return Some(());
            }
            "f" if free => {
                let all: Vec<Value> = items(&f["families"]).cloned().collect();
                ui.list(&all.iter().map(|x| format!("{}  {}", text(x, "name"), text(x, "summary"))).collect::<Vec<_>>());
                let s = ui.line("계열 번호: ", "").await?;
                if let Some((_, i)) = ui.parse(&s, all.len()) {
                    if let Some(n) = get(ui, l, "model.files", json!({"engine": "sdcpp", "source": want["source"], "id": want["id"], "family": all[i]["id"]})).await {
                        (f, parts) = (n, json!({}));
                    }
                }
            }
            _ => match ui.parse(&s, ps.len()) {
                Some(('r', i)) => {
                    parts.as_object_mut()?.remove(text(&ps[i], "role"));
                }
                Some(('\0', i)) => {
                    let own = ps[i]["optional"] == true && ui.yes("모델에 든 것을 쓸까요?").await;
                    let to = if own { Some(Value::Null) } else { pick_file(ui, l, "part", text(&ps[i], "id")).await };
                    if let Some(x) = to {
                        parts[text(&ps[i], "role")] = x;
                    }
                }
                _ => {}
            },
        }
    }
}
fn family(f: &Value) -> String {
    one(text(find(&f["families"], &f["family"]), "name"), 60)
}

/// Hugging Face 에서 부품이나 LoRA 파일 하나를 고른다: {"id", "path"}
async fn pick_file(ui: &mut Ui, l: &mut Link, kind: &str, first: &str) -> Option<Value> {
    let mut q = ui.line("검색어: ", first).await?;
    loop {
        let v = get(ui, l, "model.search", json!({"engine": "sdcpp", "query": q, "kind": kind})).await?;
        let ms: Vec<Value> = items(&v["items"]).take(20).cloned().collect();
        ui.list(&ms.iter().map(|m| format!("{}{}", one(text(m, "id"), 100), m["summary"].as_str().map(|s| format!("  {}", one(s, 60))).unwrap_or_default())).collect::<Vec<_>>());
        ui.dim("번호 고르기 · /검색어 다시 찾기 · b 취소");
        let s = ui.line("저장소> ", "").await?;
        if let Some(x) = s.strip_prefix('/') {
            q = x.trim().into();
            continue;
        }
        if s == "b" || s.is_empty() {
            return None;
        }
        let Some((_, i)) = ui.parse(&s, ms.len()) else { continue };
        let Some(f) = get(ui, l, "model.files", json!({"engine": "sdcpp", "id": ms[i]["id"], "kind": kind})).await else { continue };
        let fs: Vec<&Value> = items(&f["variants"]).collect();
        ui.list(&fs.iter().map(|x| format!("{}  {}{}", one(text(x, "label"), 100), size(&x["bytes"]), if x["installed"] == true { " · 받음" } else { "" })).collect::<Vec<_>>());
        let s = ui.line("파일 번호: ", "").await?;
        if let Some((_, n)) = ui.parse(&s, fs.len()) {
            return Some(json!({"id": ms[i]["id"], "path": fs[n]["id"]}));
        }
    }
}

/// 프로파일에 더할 LoRA 와 강도. 받은 것을 지울 수도 있다.
async fn loras(ui: &mut Ui, l: &mut Link, now: &Value) -> Option<Value> {
    let mut on: Vec<Value> = items(now).cloned().collect();
    loop {
        let all = rows(ui, l, "lora.list", json!({})).await?;
        on.retain(|x| all.iter().any(|a| a["id"] == x["id"]));
        ui.head("LoRA");
        ui.list(
            &all.iter()
                .map(|a| {
                    let s = on.iter().find(|x| x["id"] == a["id"]).map_or("사용 안 함".into(), |x| format!("강도 {}", x["strength"]));
                    format!("{}  {s}{}", one(text(a, "name"), 80), ["family", "trigger"].iter().filter_map(|k| a[*k].as_str().filter(|s| !s.is_empty())).map(|s| format!(" · {}", one(s, 60))).collect::<String>())
                })
                .collect::<Vec<_>>(),
        );
        ui.dim("번호 강도 정하기 (0 이면 사용 안 함) · a 새로 받기 · d 번호 파일 삭제 · Enter 마침");
        let s = ui.line("LoRA> ", "").await?;
        match s.as_str() {
            "" | "b" => return Some(json!(on)),
            "a" => {
                if let Some(f) = pick_file(ui, l, "lora", "").await {
                    if let Some(j) = get(ui, l, "lora.install", f).await {
                        watch(ui, l, text(&j["job"], "id")).await;
                    }
                }
            }
            _ => match ui.parse(&s, all.len()) {
                Some(('\0', i)) => {
                    let Some(n) = ui.line("강도 (-2 ~ 2): ", "0.8").await.and_then(|s| s.parse::<f64>().ok()).filter(|n| (-2.0..=2.0).contains(n)) else {
                        ui.out("값을 확인하세요");
                        continue;
                    };
                    on.retain(|x| x["id"] != all[i]["id"]);
                    if n != 0.0 {
                        on.push(json!({"id": all[i]["id"], "strength": n}));
                    }
                }
                Some(('d', i)) if ui.yes(&format!("'{}' 삭제", one(text(&all[i], "name"), 60))).await => {
                    get(ui, l, "lora.remove", json!({"id": all[i]["id"]})).await;
                }
                _ => {}
            },
        }
    }
}

fn job_line(j: &Value) -> String {
    let st = match text(j, "state") {
        "queued" => "대기",
        "running" => "진행 중",
        "done" => "완료",
        "failed" => "실패",
        "cancelled" => "취소됨",
        x => x,
    };
    let (d, t) = (j["done"].as_f64().unwrap_or(0.0), j["total"].as_f64().unwrap_or(0.0));
    let p = if text(j, "state") == "running" && t > 0.0 { format!(" {:.0}%", (d / t * 100.0).min(100.0)) } else { String::new() };
    let e = j["error"].as_str().map(|e| format!(" · {}", one(e, 300))).unwrap_or_default();
    format!("{}  [{st}{p}] {}{e}", one(text(j, "title"), 80), one(text(j, "step"), 80))
}

/// 끝날 때까지 진행을 보여 준다. 나가도 서버가 계속한다.
async fn watch(ui: &mut Ui, l: &mut Link, id: &str) {
    ui.dim("Enter 로 나가도 서버에서 계속됩니다");
    let mut shown = (String::new(), -100.0);
    loop {
        let Some(js) = rows(ui, l, "job.list", json!({})).await else { return };
        let Some(j) = js.iter().find(|j| j["id"] == *id) else { return };
        let p = match j["total"].as_f64() {
            Some(t) if t > 0.0 => j["done"].as_f64().unwrap_or(0.0) / t * 100.0,
            _ => 0.0,
        };
        let key = format!("{}{}", text(j, "state"), text(j, "step"));
        let end = ["done", "failed", "cancelled"].contains(&text(j, "state"));
        if end || key != shown.0 || p >= shown.1 + 5.0 {
            ui.out(job_line(j));
            shown = (key, p);
        }
        if end {
            if ui.tty {
                ui.dim("Enter 로 돌아가기");
                ui.ask("", "").await;
            }
            return;
        }
        if ui.tty {
            tokio::select! {
                i = ui.ask("", "") => {
                    if !matches!(i, In::Line(ref s) if !s.trim().is_empty()) {
                        return;
                    }
                }
                _ = tokio::time::sleep(Duration::from_secs(1)) => {}
            }
        } else {
            tokio::time::sleep(Duration::from_secs(1)).await;
        }
    }
}

async fn jobs(ui: &mut Ui, l: &mut Link) -> Option<()> {
    loop {
        let js = rows(ui, l, "job.list", json!({})).await?;
        ui.head("작업 진행");
        ui.list(&js.iter().map(job_line).collect::<Vec<_>>());
        ui.dim("번호 지켜보기 · c 번호 취소 · r 번호 다시 시도 · b 뒤로");
        let s = ui.line("작업> ", "").await?;
        if s == "b" || s.is_empty() {
            return Some(());
        }
        match ui.parse(&s, js.len()) {
            Some(('\0', i)) => watch(ui, l, text(&js[i], "id")).await,
            Some((c @ ('c' | 'r'), i)) => {
                get(ui, l, if c == 'c' { "job.cancel" } else { "job.retry" }, json!({"id": js[i]["id"]})).await;
            }
            Some(_) => ui.out("없는 명령입니다"),
            None => {}
        }
    }
}

async fn monitor(ui: &mut Ui, l: &mut Link) -> Option<()> {
    let m = get(ui, l, "system.monitor", json!({})).await?;
    let s = get(ui, l, "system.status", json!({})).await?;
    ui.head("서버 상태");
    let mem = &m["memory"];
    ui.out(format!("CPU {}", pct(&m["cpu"])));
    let used = mem["total"].as_f64().zip(mem["available"].as_f64()).map(|(t, a)| json!(t - a)).unwrap_or(Value::Null);
    ui.out(format!("메모리 {} / {} (Tether {})", gib(&used), gib(&mem["total"]), gib(&mem["tether"])));
    for g in items(&m["gpus"]) {
        ui.out(format!("GPU {} {} · 전용 {} / {} · 공유 {} / {}", one(text(g, "name"), 60), pct(&g["percent"]), gib(&g["used"]), gib(&g["total"]), gib(&g["shared_used"]), gib(&g["shared_total"])));
    }
    if m["npu"].is_object() {
        ui.out(format!("NPU {} {}", one(text(&m["npu"], "name"), 60), pct(&m["npu"]["percent"])));
    }
    ui.out(format!("저장 공간 남음 {} / {}", gib(&m["disk"]["free"]), gib(&m["disk"]["total"])));
    for i in items(&m["instances"]).filter(|i| text(i, "state") != "stopped") {
        let x = &i["memory"];
        ui.out(format!("모델 {} · {} · 모델 {} · KV {} · 기타 {}", one(text(i, "name"), 60), text(i, "state"), gib(&x["model"]), gib(&x["kv"]), gib(&x["other"])));
    }
    ui.out(format!("진행 중인 작업 {}", s["active_turns"]));
    for w in items(&s["warnings"]).filter_map(Value::as_str) {
        ui.out(format!("주의: {}", one(w, 300)));
    }
    Some(())
}

fn find<'a>(a: &'a Value, id: &Value) -> &'a Value {
    items(a).find(|x| x["id"] == *id).unwrap_or(&Value::Null)
}
fn plain(v: &Value) -> String {
    match v {
        Value::Null => String::new(),
        Value::String(s) => s.clone(),
        Value::Bool(b) => if *b { "on" } else { "off" }.into(),
        Value::Array(a) => a.iter().map(plain).collect::<Vec<_>>().join(" "),
        v => v.to_string(),
    }
}

async fn profiles(ui: &mut Ui, l: &mut Link) -> Option<()> {
    loop {
        let c = get(ui, l, "config.get", json!({})).await?;
        let d = &c["document"];
        let ps: Vec<Value> = items(&d["profiles"]).cloned().collect();
        ui.head("프로파일");
        ui.list(&ps.iter().map(|p| format!("{}  {}{}", one(text(p, "name"), 60), one(text(find(&d["models"], &p["model_id"]), "name"), 60), if p["id"] == d["default_profile_id"] { "  [기본]" } else { "" })).collect::<Vec<_>>());
        ui.dim("번호 수정 · a 번호 복사해 추가 · f 번호 기본으로 · d 번호 삭제 · b 뒤로");
        let s = ui.line("프로파일> ", "").await?;
        if s == "b" || s.is_empty() {
            return Some(());
        }
        let Some((cmd, i)) = ui.parse(&s, ps.len()) else { continue };
        let mut doc = d.clone();
        match cmd {
            '\0' => {
                profile(ui, l, text(&ps[i], "id")).await;
                continue;
            }
            'a' => {
                let n = ui.line("별명: ", &format!("{} 2", text(&ps[i], "name"))).await?;
                let mut p = ps[i].clone();
                p["id"] = json!(new_id("p").replace('_', "-"));
                p["name"] = json!(n);
                doc["profiles"].as_array_mut()?.push(p);
            }
            'f' => doc["default_profile_id"] = ps[i]["id"].clone(),
            'd' => {
                if !ui.yes(&format!("프로파일 '{}' 삭제", one(text(&ps[i], "name"), 60))).await {
                    continue;
                }
                doc["profiles"].as_array_mut()?.remove(i);
                crate::models::unpin(&mut doc);
                if doc["default_profile_id"] == ps[i]["id"] {
                    let next = items(&doc["profiles"]).find(|p| p["thinking"].is_array()).map_or(Value::Null, |p| p["id"].clone());
                    doc["default_profile_id"] = next;
                }
            }
            _ => {
                ui.out("없는 명령입니다");
                continue;
            }
        }
        apply(ui, l, &c["revision"], doc).await;
    }
}

async fn apply(ui: &mut Ui, l: &mut Link, base: &Value, doc: Value) -> Option<()> {
    let r = get(ui, l, "config.apply", json!({"base_revision": base, "document": doc, "restart": "next_start"})).await?;
    ui.dim(if items(&r["plan"]["restart_required"]).next().is_some() { "[저장됨. 켜져 있는 모델에는 다음에 켤 때 적용]" } else { "[저장됨]" });
    Some(())
}

async fn profile(ui: &mut Ui, l: &mut Link, id: &str) -> Option<()> {
    let ads = get(ui, l, "adapter.list", json!({})).await?;
    loop {
        let c = get(ui, l, "config.get", json!({})).await?;
        let mut doc = c["document"].clone();
        let at = items(&doc["profiles"]).position(|p| p["id"] == *id)?;
        let p = doc["profiles"][at].clone();
        let model = find(&doc["models"], &p["model_id"]).clone();
        let ad = find(&ads["adapters"], &model["engine"]).clone();
        // (이름, JSON 위치, 형식, 선택지, 기본값)
        let mut fs: Vec<(String, String, String, Vec<String>, Value)> = vec![("별명".into(), "/name".into(), "string".into(), vec![], Value::Null)];
        if p["thinking"].is_array() {
            let all: Vec<String> = items(&model["thinking"]).map(|t| text(t, "id").into()).collect();
            let on: Vec<String> = items(&p["thinking"]).filter_map(Value::as_str).map(String::from).collect();
            fs.push(("허용 thinking".into(), "/thinking".into(), "string_list".into(), all, Value::Null));
            fs.push(("기본 thinking".into(), "/default_thinking".into(), "enum".into(), on, Value::Null));
            fs.push(("최대 출력 토큰".into(), "/max_output_tokens".into(), "int".into(), vec![], Value::Null));
            fs.push(("자동 압축 시점 (토큰)".into(), "/compact_at".into(), "int".into(), vec![], Value::Null));
            fs.push(("추가 지시".into(), "/instructions".into(), "string".into(), vec![], Value::Null));
        }
        // 이미지·영상 작업마다 쓸 프로파일: (별명, id)
        let (auto, off) = ("자동", "사용 안 함");
        let mut pins: Vec<(String, Value)> = vec![(auto.into(), Value::Null), (off.into(), json!("off"))];
        if p["thinking"].is_array() {
            for t in items(&ads["adapters"]).flat_map(|a| items(&a["tasks"])) {
                let fit: Vec<&Value> = items(&doc["profiles"]).filter(|q| items(&t["models"]).any(|m| *m == find(&doc["models"], &q["model_id"])["model"])).collect();
                if fit.is_empty() {
                    continue;
                }
                let names = fit.iter().map(|q| text(q, "name").to_string());
                fs.push((one(text(t, "label"), 60), format!("/media/{}", text(t, "id")), "media".into(), std::iter::once(auto.to_string()).chain(names).chain([off.to_string()]).collect(), json!(auto)));
                pins.extend(fit.iter().map(|q| (text(q, "name").to_string(), q["id"].clone())));
            }
        }
        for f in items(&ad["fields"]).filter(|f| f["type"] != "fixed" && (items(&f["models"]).count() == 0 || items(&f["models"]).any(|m| *m == model["model"]))) {
            let o = items(&f["options"]).filter_map(|o| o["value"].as_str()).map(String::from).collect();
            fs.push((one(text(f, "label"), 60), format!("/settings/{}", text(f, "key")), text(f, "type").into(), o, f["default"].clone()));
        }
        ui.head(&format!("프로파일 › {}", one(text(&p, "name"), 60)));
        ui.list(
            &fs.iter()
                .map(|f| {
                    let v = p.pointer(&f.1).filter(|v| !v.is_null());
                    if f.2 == "media" {
                        return format!("{}: {}", f.0, one(v.and_then(|v| pins.iter().find(|x| x.1 == *v)).map_or(auto, |x| &x.0), 100));
                    }
                    if f.2 == "loras" {
                        return format!("{}: {}개", f.0, v.map_or(0, |v| items(v).count()));
                    }
                    format!("{}: {}{}", f.0, one(&plain(v.unwrap_or(&f.4)), 100), if v.is_none() && !f.4.is_null() { " (기본값)" } else { "" })
                })
                .collect::<Vec<_>>(),
        );
        let media = ad["media"] == true;
        ui.dim(if media { "번호 바꾸기 · t 시험 실행 · b 뒤로" } else { "번호 바꾸기 · b 뒤로" });
        let s = ui.line("항목> ", "").await?;
        if s == "b" || s.is_empty() {
            return Some(());
        }
        if s == "t" && media {
            if let Some(j) = get(ui, l, "media.trial", json!({"id": id})).await {
                watch(ui, l, text(&j["job"], "id")).await;
                let js = rows(ui, l, "job.list", json!({})).await?;
                if let Some(p) = js.iter().find(|x| x["id"] == j["job"]["id"]).and_then(|x| x["result"]["path"].as_str()) {
                    ui.out(format!("결과: {}", one(p, 300)));
                }
            }
            continue;
        }
        let Some((_, i)) = ui.parse(&s, fs.len()) else { continue };
        if fs[i].2 == "loras" {
            let now = p["settings"]["loras"].clone();
            let Some(v) = loras(ui, l, &now).await else { continue };
            // 파일을 지우면 서버가 설정도 바꾸므로 다시 읽어 쓴다
            let c = get(ui, l, "config.get", json!({})).await?;
            let mut doc = c["document"].clone();
            let at = items(&doc["profiles"]).position(|p| p["id"] == *id)?;
            if v != now {
                doc["profiles"][at]["settings"]["loras"] = v;
                apply(ui, l, &c["revision"], doc).await;
            }
            continue;
        }
        let (label, ptr, ty, opts, def) = &fs[i];
        let list = ty == "string_list";
        let mut now = plain(p.pointer(ptr).filter(|v| !v.is_null()).unwrap_or(def));
        if ty == "media" {
            now = p.pointer(ptr).and_then(|v| pins.iter().find(|x| x.1 == *v)).map_or(auto.into(), |x| x.0.clone());
            ui.list(opts);
        } else if !opts.is_empty() {
            ui.dim(&format!("{}{}", opts.join(", "), if list { " (띄어 써서 여러 개)" } else { "" }));
        }
        let Some(s) = ui.line(&format!("{label}: "), &now).await else { continue };
        let v = match ty.as_str() {
            "int" => s.parse::<i64>().map(|n| json!(n)).ok(),
            "float" => s.parse::<f64>().map(|n| json!(n)).ok(),
            "bool" => match s.as_str() {
                "on" | "true" | "1" => Some(json!(true)),
                "off" | "false" | "0" => Some(json!(false)),
                _ => None,
            },
            "enum" => opts.contains(&s).then(|| json!(s)),
            "media" => {
                let s = ui.parse(&s, opts.len()).map_or(s, |(_, i)| opts[i].clone());
                opts.contains(&s).then(|| pins.iter().find(|x| x.0 == s).map_or(Value::Null, |x| x.1.clone()))
            }
            "string_list" => Some(json!(s.split_whitespace().collect::<Vec<_>>())),
            "string_map" => serde_json::from_str(&s).ok(),
            _ => Some(json!(s)),
        };
        let Some(v) = v else {
            ui.out("값을 확인하세요");
            continue;
        };
        let (dir, key) = ptr.rsplit_once('/')?;
        if dir == "/media" && !doc["profiles"][at]["media"].is_object() {
            doc["profiles"][at]["media"] = json!({});
        }
        let slot = doc["profiles"][at].pointer_mut(dir)?;
        if v.is_null() {
            slot.as_object_mut()?.remove(key);
        } else {
            slot[key] = v;
        }
        // 허용 목록에서 빠진 기본값은 목록의 첫 값으로 옮긴다
        let p = &mut doc["profiles"][at];
        if ptr == "/thinking" && !items(&p["thinking"]).any(|t| *t == p["default_thinking"]) {
            p["default_thinking"] = p["thinking"][0].clone();
        }
        apply(ui, l, &c["revision"], doc).await;
    }
}

const POLICY: [(&str, &str); 3] = [("full", "모두 자동 승인"), ("auto_edit", "파일 수정은 자동 승인"), ("ask", "매번 묻기")];

pub async fn policy(ui: &mut Ui, now: &str) -> Option<&'static str> {
    ui.out("승인 방식");
    ui.list(&POLICY.map(|p| p.1.to_string()));
    let at = POLICY.iter().position(|p| p.0 == now).unwrap_or(2);
    loop {
        let s = ui.line("번호: ", &(at + 1).to_string()).await?;
        if s.is_empty() {
            return Some(POLICY[at].0);
        }
        if let Some((_, i)) = ui.parse(&s, 3) {
            return Some(POLICY[i].0);
        }
    }
}

pub async fn workspace(ui: &mut Ui, l: &mut Link, id: &str) {
    loop {
        let Some(ps) = rows(ui, l, "project.list", json!({})).await else { return };
        let Some(p) = ps.iter().find(|p| p["id"] == *id) else { return };
        let pol = POLICY.iter().find(|x| p["approval_policy"] == x.0).map_or("?", |x| x.1);
        let paths = items(&p["write_paths"]).map(plain).collect::<Vec<_>>();
        ui.head(&format!("워크스페이스 › {}", one(text(p, "name"), 40)));
        ui.list(&[
            format!("이름: {}", one(text(p, "name"), 40)),
            format!("승인 방식: {pol}"),
            format!("추가 쓰기 폴더: {}", one(&paths.join(", "), 200)),
            format!("사용자 서비스 접근: {} (켜면 워크스페이스 밖 쓰기를 막지 못함)", plain(&p["user_services"])),
            format!("지시: {}", one(text(p, "instructions"), 100)),
        ]);
        ui.dim("번호 바꾸기 · b 뒤로");
        let Some(s) = ui.line("항목> ", "").await else { return };
        if s == "b" || s.is_empty() {
            return;
        }
        let Some((_, i)) = ui.parse(&s, 5) else { continue };
        let set = match i {
            0 => ui.line("이름: ", text(p, "name")).await.map(|s| json!({"name": s})),
            1 => policy(ui, text(p, "approval_policy")).await.map(|s| json!({"approval_policy": s})),
            2 => {
                ui.dim("쉼표로 나눔. 비우면 없음");
                ui.line("폴더: ", &paths.join(", ")).await.map(|s| json!({"write_paths": s.split(',').map(str::trim).filter(|s| !s.is_empty()).collect::<Vec<_>>()}))
            }
            3 => {
                let on = p["user_services"] != true;
                (!on || ui.yes("켤까요?").await).then(|| json!({"user_services": on}))
            }
            _ => ui.line("지시: ", text(p, "instructions")).await.map(|s| json!({"instructions": s})),
        };
        if let Some(mut x) = set {
            x["id"] = json!(id);
            get(ui, l, "project.update", x).await;
        }
    }
}
