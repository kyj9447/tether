//! 설정 문서: 해석, 검사, 차이 계산, 메모리 추정.
use crate::adapters::{self, Adapter};
use serde::Deserialize;
use serde_json::{json, Map, Value};
use std::collections::{HashMap, HashSet};
use std::path::Path;

#[derive(Deserialize, Clone, Debug)]
pub struct Config {
    pub schema: i64,
    #[serde(default)]
    pub default_catalog_id: Option<String>,
    pub backends: Vec<Backend>,
    pub catalog: Vec<CatalogEntry>,
}

#[derive(Deserialize, Clone, Debug)]
pub struct Backend {
    pub id: String,
    pub name: String,
    pub adapter: String,
    #[serde(default)]
    pub settings: Map<String, Value>,
}

#[derive(Deserialize, Clone, Debug)]
pub struct CatalogEntry {
    pub id: String,
    pub name: String,
    pub backend_id: String,
    pub model: String,
    #[serde(default)]
    pub capabilities: Capabilities,
    pub default_effort: String,
    pub efforts: Vec<Effort>,
    #[serde(default)]
    pub sampling: Sampling,
    #[serde(default)]
    pub instructions: String,
}

#[derive(Deserialize, Clone, Debug)]
pub struct Capabilities {
    #[serde(default = "yes")]
    pub tools: bool,
    #[serde(default)]
    pub reasoning: bool,
}
impl Default for Capabilities {
    fn default() -> Self {
        Self { tools: true, reasoning: false }
    }
}
fn yes() -> bool {
    true
}

#[derive(Deserialize, Clone, Debug)]
pub struct Effort {
    pub id: String,
    pub context_limit: u64,
    pub max_output_tokens: u64,
    pub compact_at: u64,
    #[serde(default)]
    pub params: Map<String, Value>,
}

#[derive(Deserialize, Clone, Debug, Default)]
pub struct Sampling {
    pub temperature: Option<f64>,
    pub top_p: Option<f64>,
}

pub fn default_document() -> Value {
    if !adapters::testing() {
        return json!({"schema": 1, "default_catalog_id": null, "backends": [], "catalog": []});
    }
    json!({
      "schema": 1,
      "default_catalog_id": "mock-chat",
      "backends": [
        {"id":"mock","name":"가짜 모델","adapter":"mock","settings":{"scenario":"echo","token_delay_ms":20}}
      ],
      "catalog": [
        {"id":"mock-chat","name":"가짜 모델","description":"모델 없이 화면과 연결을 시험합니다","backend_id":"mock","model":"mock",
         "order":0,"hidden":false,"capabilities":{"tools":true,"images":false,"reasoning":true},
         "default_effort":"low",
         "efforts":[{"id":"low","label":"낮음","context_limit":32768,"max_output_tokens":8192,"compact_at":24576,"params":{}}],
         "sampling":{"temperature":null,"top_p":null},"instructions":""}
      ]
    })
}

impl Backend {
    pub fn adapter(&self) -> Option<&'static Adapter> {
        adapters::find(&self.adapter)
    }
    pub fn resolved(&self) -> Map<String, Value> {
        self.adapter().map(|a| a.resolved(&self.settings)).unwrap_or_default()
    }
    pub fn managed(&self) -> bool {
        self.adapter().is_some_and(|a| a.managed)
    }
    /// 재시작해야 바뀌는 설정만 모은 값. 실행 중인 엔진과 비교한다.
    pub fn launch_key(&self) -> Value {
        let r = self.resolved();
        let m: Map<String, Value> = self
            .adapter()
            .map(|a| a.fields.iter().filter(|f| f.restart).map(|f| (f.key.to_string(), r[f.key].clone())).collect())
            .unwrap_or_default();
        json!({"adapter": self.adapter, "settings": m})
    }
}

impl Config {
    pub fn backend(&self, id: &str) -> Option<&Backend> {
        self.backends.iter().find(|b| b.id == id)
    }
    pub fn entry(&self, id: &str) -> Option<&CatalogEntry> {
        self.catalog.iter().find(|c| c.id == id)
    }
}

pub struct Issues(pub Vec<Value>);
impl Issues {
    fn push(&mut self, sev: &str, path: String, code: &str, msg: impl Into<String>) {
        self.0.push(json!({"path": path, "severity": sev, "code": code, "message": msg.into()}));
    }
    fn err(&mut self, path: String, code: &str, msg: impl Into<String>) {
        self.push("error", path, code, msg)
    }
    fn warn(&mut self, path: String, code: &str, msg: impl Into<String>) {
        self.push("warning", path, code, msg)
    }
    pub fn ok(&self) -> bool {
        !self.0.iter().any(|i| i["severity"] == "error")
    }
}

/// 검사에 필요한 서버 상태
pub struct Env {
    pub secrets: HashSet<String>,
    /// 실행 중인 관리형 백엔드가 쓰는 포트
    pub own_ports: HashSet<u16>,
    pub memory_total: Option<u64>,
    /// 설치된 엔진
    pub engines: HashSet<&'static str>,
}

pub fn parse(doc: &Value) -> Result<Config, Value> {
    serde_path_to_error::deserialize::<_, Config>(doc.clone()).map_err(|e| {
        let mut ptr = String::new();
        for s in e.path().iter() {
            use serde_path_to_error::Segment::*;
            match s {
                Seq { index } => ptr.push_str(&format!("/{index}")),
                Map { key } => ptr.push_str(&format!("/{}", ptr_escape(key))),
                _ => {}
            }
        }
        // serde 의 문구는 값을 담을 수 있으므로 싣지 않는다 (비밀값을 잘못 넣은 경우 대비)
        let m = e.inner().to_string();
        let msg = if let Some(k) = m.strip_prefix("missing field `").and_then(|r| r.split('`').next()) {
            ptr.push_str(&format!("/{}", ptr_escape(k)));
            "필수 항목이 없습니다"
        } else {
            "값의 형식이 잘못됐습니다"
        };
        json!([{"path": ptr, "severity": "error", "code": "malformed", "message": msg}])
    })
}

fn ptr_escape(s: &str) -> String {
    s.replace('~', "~0").replace('/', "~1")
}

fn valid_id(s: &str) -> bool {
    !s.is_empty()
        && s.len() <= 64
        && s.as_bytes()[0].is_ascii_alphanumeric()
        && s.bytes().all(|b| b.is_ascii_alphanumeric() || b"._-".contains(&b))
}

fn check_ids<'a>(ids: impl Iterator<Item = &'a str>, base: &str, is: &mut Issues) {
    let mut seen = HashSet::new();
    for (i, id) in ids.enumerate() {
        if !valid_id(id) {
            is.err(format!("{base}/{i}/id"), "bad_id", "ID 는 영문·숫자로 시작하고 영문·숫자·점·밑줄·하이픈만 쓸 수 있습니다 (64자 이하)");
        }
        if !seen.insert(id) {
            is.err(format!("{base}/{i}/id"), "duplicate_id", format!("ID 가 중복됐습니다: {id}"));
        }
    }
}

pub fn int(m: &Map<String, Value>, k: &str) -> i64 {
    m.get(k).and_then(Value::as_i64).unwrap_or(0)
}
pub fn text<'a>(m: &'a Map<String, Value>, k: &str) -> &'a str {
    m.get(k).and_then(Value::as_str).unwrap_or("")
}

pub fn fill(s: &str, port: u16, r: &Map<String, Value>) -> String {
    s.replace("{port}", &port.to_string())
        .replace("{slots}", &int(r, "slots").to_string())
        .replace("{context_per_slot}", &int(r, "context_per_slot").to_string())
}

fn check_url(u: &str, path: String, is: &mut Issues) {
    let filled = u.replace("{port}", "1");
    match reqwest::Url::parse(&filled) {
        Ok(x) if matches!(x.scheme(), "http" | "https") && x.has_host() => {
            if !x.username().is_empty() || x.password().is_some() {
                is.err(path, "url_credentials", "주소에 계정이나 암호를 넣지 마세요. 비밀값을 쓰세요");
            } else if x.query().is_some() || x.fragment().is_some() {
                is.err(path, "url_invalid", "주소에 ? 나 # 를 쓸 수 없습니다");
            } else if x.scheme() == "http" && !is_loopback(&x) {
                is.warn(path, "url_plain_http", "다른 컴퓨터로 암호화되지 않은 요청을 보냅니다");
            }
        }
        _ => is.err(path, "url_invalid", "http:// 또는 https:// 주소가 필요합니다"),
    }
}

fn is_loopback(u: &reqwest::Url) -> bool {
    let h = u.host_str().unwrap_or("").trim_matches(['[', ']']);
    h == "localhost" || h.parse::<std::net::IpAddr>().is_ok_and(|i| i.is_loopback())
}

fn check_exec(p: &str, path: String, is: &mut Issues) {
    use std::os::unix::fs::PermissionsExt;
    if !p.starts_with('/') {
        return is.err(path, "path_not_absolute", "절대 경로가 필요합니다");
    }
    match std::fs::metadata(p) {
        Ok(m) if m.is_file() && m.permissions().mode() & 0o111 != 0 => {}
        Ok(_) => is.err(path, "not_executable", "실행할 수 있는 파일이 아닙니다"),
        Err(_) => is.err(path, "file_missing", format!("파일을 찾을 수 없습니다: {p}")),
    }
}

fn check_backend(i: usize, b: &Backend, env: &Env, is: &mut Issues, ports: &mut HashMap<i64, usize>) {
    let base = format!("/backends/{i}");
    let Some(a) = b.adapter() else {
        return is.err(format!("{base}/adapter"), "unknown_adapter", "알 수 없는 어댑터입니다");
    };
    let s = format!("{base}/settings");
    for k in b.settings.keys() {
        if a.field(k).is_none() {
            is.warn(format!("{s}/{}", ptr_escape(k)), "unknown_field", "이 어댑터가 쓰지 않는 설정입니다");
        }
    }
    let before = is.0.len();
    for f in &a.fields {
        let p = format!("{s}/{}", f.key);
        let v = b.settings.get(f.key).unwrap_or(&Value::Null);
        let blank = v.is_null() || (f.required && (v.as_str() == Some("") || v.as_array().is_some_and(|x| x.is_empty())));
        if blank {
            if f.required {
                is.err(p, "required", format!("{} 항목이 필요합니다", f.label));
            }
            continue;
        }
        let ok = match f.kind {
            "int" => v.is_i64(),
            "float" => v.is_number(),
            "bool" => v.is_boolean(),
            "string_list" => v.as_array().is_some_and(|x| x.iter().all(|y| y.as_str().is_some_and(|z| !z.contains('\0')))),
            "string_map" => v.as_object().is_some_and(|x| {
                x.iter().all(|(k, y)| !k.is_empty() && !k.contains(['=', '\0']) && y.as_str().is_some_and(|z| !z.contains('\0')))
            }),
            _ => v.as_str().is_some_and(|z| !z.contains('\0')),
        };
        if !ok {
            is.err(p, "type", format!("{} 값의 형식이 잘못됐습니다", f.label));
            continue;
        }
        if let Some(n) = v.as_f64() {
            if f.min.is_some_and(|m| n < m) || f.max.is_some_and(|m| n > m) {
                is.err(p, "range", format!("{} 값은 {} 이상 {} 이하여야 합니다", f.label, f.min.unwrap_or(0.0), f.max.unwrap_or(0.0)));
                continue;
            }
        }
        if f.kind == "enum" && !f.options.iter().any(|o| Some(o.0) == v.as_str()) {
            is.err(p, "enum", format!("{} 에 쓸 수 없는 값입니다", f.label));
            continue;
        }
        // 이름 자리에 실제 비밀값을 넣었을 수 있으므로 메시지에 값을 싣지 않는다
        if f.kind == "secret" && v.as_str() != Some("") && !env.secrets.contains(v.as_str().unwrap_or("")) {
            is.err(p, "secret_missing", "등록되지 않은 비밀값입니다. 먼저 비밀값을 저장하세요");
        }
    }
    if is.0[before..].iter().any(|x| matches!(x["code"].as_str(), Some("required" | "type" | "range" | "enum"))) {
        return;
    }
    let r = b.resolved();
    match a.id {
        "openai" => check_url(text(&r, "base_url"), format!("{s}/base_url"), is),
        "llama_cpp" | "halogen" | "snowllm" => {
            // 파일이나 엔진이 없어졌다고 다른 설정까지 못 바꾸게 하지는 않는다. 실행할 때 분명히 실패한다
            let p = match a.id {
                "llama_cpp" => text(&r, "model_path").into(),
                "halogen" => Path::new(text(&r, "model_dir")).join(text(&r, "checkpoint")),
                _ => std::path::PathBuf::from(text(&r, "model_dir")),
            };
            if !p.is_absolute() {
                is.err(format!("{s}/{}", a.fields[0].key), "path_not_absolute", "절대 경로가 필요합니다");
            } else if !p.exists() {
                is.warn(format!("{s}/{}", a.fields[0].key), "file_missing", format!("모델 파일을 찾을 수 없습니다: {}", p.display()));
            }
            if !env.engines.contains(a.id) {
                is.warn(format!("{base}/adapter"), "engine_missing", format!("{} 엔진이 설치되어 있지 않습니다", a.name));
            }
            let reserved = ["--host", "--port", "-m", "--model", "-np", "--parallel", "-c", "--ctx-size", "--dir", "--max-num-seqs", "--max-model-len", "--api-key"];
            for (j, x) in strings(&r, "extra_args").iter().enumerate() {
                let flag = x.split('=').next().unwrap_or("");
                if reserved.contains(&flag) {
                    is.err(format!("{s}/extra_args/{j}"), "reserved_arg", format!("{flag} 는 전용 설정을 쓰세요"));
                }
            }
        }
        "command" => {
            check_exec(strings(&r, "argv").first().map(|s| s.as_str()).unwrap_or(""), format!("{s}/argv/0"), is);
            let w = text(&r, "working_dir");
            if !w.is_empty() && !(w.starts_with('/') && Path::new(w).is_dir()) {
                is.err(format!("{s}/working_dir"), "file_missing", "작업 폴더를 찾을 수 없습니다");
            }
            check_url(text(&r, "base_url"), format!("{s}/base_url"), is);
            check_url(text(&r, "health_url"), format!("{s}/health_url"), is);
        }
        _ => {}
    }
    let port = int(&r, "port");
    if port > 0 {
        let p = format!("{s}/port");
        if let Some(o) = ports.insert(port, i) {
            is.err(p, "port_conflict", format!("다른 백엔드(/backends/{o})와 포트가 같습니다"));
        } else if !env.own_ports.contains(&(port as u16)) && std::net::TcpListener::bind(("127.0.0.1", port as u16)).is_err() {
            is.warn(p, "port_in_use", "지금 다른 프로그램이 이 포트를 쓰고 있습니다");
        }
    }
}

pub fn strings(m: &Map<String, Value>, k: &str) -> Vec<String> {
    m.get(k).and_then(Value::as_array).map(|a| a.iter().filter_map(|x| x.as_str().map(String::from)).collect()).unwrap_or_default()
}

/// 요청 본문에서 서버가 직접 채우는 항목. effort.params 로 바꿀 수 없다.
pub const RESERVED_PARAMS: [&str; 10] = [
    "model", "input", "messages", "instructions", "tools", "tool_choice", "stream", "stream_options", "max_output_tokens", "max_tokens",
];

pub fn validate(c: &Config, env: &Env) -> Issues {
    let mut is = Issues(vec![]);
    if c.schema != 1 {
        is.err("/schema".into(), "schema", "지원하지 않는 설정 버전입니다");
    }
    check_ids(c.backends.iter().map(|b| b.id.as_str()), "/backends", &mut is);
    check_ids(c.catalog.iter().map(|b| b.id.as_str()), "/catalog", &mut is);
    let mut ports = HashMap::new();
    for (i, b) in c.backends.iter().enumerate() {
        if b.name.trim().is_empty() {
            is.err(format!("/backends/{i}/name"), "required", "이름이 필요합니다");
        }
        check_backend(i, b, env, &mut is, &mut ports);
    }
    match &c.default_catalog_id {
        Some(d) if c.entry(d).is_none() => is.err("/default_catalog_id".into(), "dangling_ref", "기본 모델이 카탈로그에 없습니다"),
        None if !c.catalog.is_empty() => is.warn("/default_catalog_id".into(), "no_default", "기본 모델이 지정되지 않았습니다"),
        _ => {}
    }
    for (i, e) in c.catalog.iter().enumerate() {
        let p = format!("/catalog/{i}");
        if e.name.trim().is_empty() {
            is.err(format!("{p}/name"), "required", "이름이 필요합니다");
        }
        if e.model.trim().is_empty() {
            is.err(format!("{p}/model"), "required", "모델 이름이 필요합니다");
        }
        let b = c.backend(&e.backend_id);
        if b.is_none() {
            is.err(format!("{p}/backend_id"), "dangling_ref", "백엔드가 없습니다");
        }
        for (k, v, max) in [("temperature", e.sampling.temperature, 2.0), ("top_p", e.sampling.top_p, 1.0)] {
            if v.is_some_and(|x| !(0.0..=max).contains(&x)) {
                is.err(format!("{p}/sampling/{k}"), "range", format!("0 이상 {max} 이하여야 합니다"));
            }
        }
        if e.efforts.is_empty() {
            is.err(format!("{p}/efforts"), "required", "effort 가 하나 이상 필요합니다");
        } else if !e.efforts.iter().any(|x| x.id == e.default_effort) {
            is.err(format!("{p}/default_effort"), "dangling_ref", "기본 effort 가 목록에 없습니다");
        }
        check_ids(e.efforts.iter().map(|x| x.id.as_str()), &format!("{p}/efforts"), &mut is);
        let slot = b.filter(|b| b.managed()).map(|b| int(&b.resolved(), "context_per_slot") as u64);
        for (j, x) in e.efforts.iter().enumerate() {
            let q = format!("{p}/efforts/{j}");
            if x.context_limit < 1024 {
                is.err(format!("{q}/context_limit"), "range", "컨텍스트는 1024 이상이어야 합니다");
            }
            if slot.is_some_and(|s| x.context_limit > s) {
                is.err(format!("{q}/context_limit"), "context_exceeds_slot", format!("백엔드의 슬롯당 컨텍스트({})보다 큽니다", slot.unwrap_or(0)));
            }
            if x.max_output_tokens == 0 || x.max_output_tokens >= x.context_limit {
                is.err(format!("{q}/max_output_tokens"), "range", "최대 출력은 1 이상이고 컨텍스트보다 작아야 합니다");
            }
            if x.compact_at == 0 || x.compact_at >= x.context_limit {
                is.err(format!("{q}/compact_at"), "range", "자동 압축 기준은 1 이상이고 컨텍스트보다 작아야 합니다");
            } else if x.compact_at < 4096 {
                is.warn(format!("{q}/compact_at"), "compact_small", "압축 기준이 작아 대화가 자주 압축됩니다");
            } else if x.compact_at.saturating_add(x.max_output_tokens) > x.context_limit {
                is.warn(format!("{q}/compact_at"), "compact_tight", "압축 기준과 최대 출력의 합이 컨텍스트보다 커서 출력이 줄어들 수 있습니다");
            }
            for k in x.params.keys().filter(|k| RESERVED_PARAMS.contains(&k.as_str())) {
                is.err(format!("{q}/params/{}", ptr_escape(k)), "reserved_param", "서버가 직접 채우는 항목이라 바꿀 수 없습니다");
            }
        }
    }
    for m in memory(c) {
        if let (Some(e), Some(t)) = (m["estimated_bytes"].as_u64(), env.memory_total) {
            if e > t {
                let i = c.backends.iter().position(|b| Some(b.id.as_str()) == m["backend_id"].as_str()).unwrap_or(0);
                is.warn(
                    format!("/backends/{i}/settings/context_per_slot"),
                    "memory_exceeded",
                    format!("예상 메모리({:.1} GiB)가 전체 메모리({:.1} GiB)보다 큽니다", gib(e), gib(t)),
                );
            }
        }
    }
    is
}

fn gib(b: u64) -> f64 {
    b as f64 / (1u64 << 30) as f64
}

// ---------------------------------------------------------------- 메모리 추정

fn cache_bytes(t: &str) -> f64 {
    match t {
        "f32" => 4.0,
        "f16" | "bf16" => 2.0,
        "q8_0" => 34.0 / 32.0,
        "q5_1" => 24.0 / 32.0,
        "q5_0" => 22.0 / 32.0,
        "q4_1" => 20.0 / 32.0,
        _ => 18.0 / 32.0,
    }
}

pub fn memory(c: &Config) -> Vec<Value> {
    c.backends
        .iter()
        .filter(|b| b.managed())
        .map(|b| {
            let (n, why) = estimate(b);
            json!({"backend_id": b.id, "estimated_bytes": n, "basis": why})
        })
        .collect()
}

fn estimate(b: &Backend) -> (Option<u64>, String) {
    let r = b.resolved();
    match b.adapter.as_str() {
        "llama_cpp" => {}
        "halogen" | "snowllm" => {
            let n = match text(&r, "model_dir") {
                "" => 0,
                d => crate::hub::used(Path::new(d)),
            };
            return ((n > 0).then_some(n), "모델 파일 크기만 반영했습니다 (컨텍스트 제외)".into());
        }
        _ => return (None, "사용자 지정 명령은 메모리를 추정할 수 없습니다".into()),
    }
    let path = text(&r, "model_path");
    let Ok(files) = crate::gguf::parts(Path::new(path)) else {
        return (None, "모델 파일을 읽을 수 없습니다".into());
    };
    let size: u64 = files.iter().filter_map(|f| std::fs::metadata(f).ok()).map(|m| m.len()).sum();
    let Some(per_token) = crate::gguf::info(Path::new(path)).and_then(|i| i.kv_per_token) else {
        return (Some(size), "모델 파일 크기만 반영했습니다 (KV 캐시 정보 없음)".into());
    };
    let ctx = (int(&r, "slots") as f64) * (int(&r, "context_per_slot") as f64);
    let kv = ctx * per_token as f64 * (cache_bytes(text(&r, "cache_type_k")) + cache_bytes(text(&r, "cache_type_v")));
    (Some(size + kv as u64), format!("모델 파일 {:.1} GiB + KV 캐시 최대 {:.1} GiB (연산 버퍼 제외)", gib(size), gib(kv as u64)))
}

// ---------------------------------------------------------------- 차이

/// 바뀐 위치의 JSON pointer. id 가 있는 배열은 id 로 맞춘다. 위치는 새 문서 기준이며,
/// 삭제된 항목만 이전 문서의 위치다.
pub fn diff(old: &Value, new: &Value, ptr: &str, out: &mut Vec<String>) {
    match (old, new) {
        (Value::Object(a), Value::Object(b)) => {
            for (k, v) in b {
                let p = format!("{ptr}/{}", ptr_escape(k));
                match a.get(k) {
                    Some(o) => diff(o, v, &p, out),
                    None => out.push(p),
                }
            }
            for k in a.keys().filter(|k| !b.contains_key(*k)) {
                out.push(format!("{ptr}/{}", ptr_escape(k)));
            }
        }
        (Value::Array(a), Value::Array(b)) if a.iter().chain(b).all(|x| x["id"].is_string()) && !(a.is_empty() && b.is_empty()) => {
            for (i, v) in b.iter().enumerate() {
                match a.iter().find(|x| x["id"] == v["id"]) {
                    Some(o) => diff(o, v, &format!("{ptr}/{i}"), out),
                    None => out.push(format!("{ptr}/{i}")),
                }
            }
            for (i, v) in a.iter().enumerate() {
                if !b.iter().any(|x| x["id"] == v["id"]) {
                    out.push(format!("{ptr}/{i}"));
                }
            }
        }
        _ if old != new => out.push(ptr.to_string()),
        _ => {}
    }
}

/// running: 실행 중인 관리형 백엔드 id. active: 백엔드별 진행 중 턴 수.
pub fn plan(old: &Value, new_doc: &Value, new: &Config, running: &HashMap<String, Value>, active: &HashMap<String, usize>) -> Value {
    let mut changed = vec![];
    diff(old, new_doc, "", &mut changed);
    let mut immediate: Vec<String> = vec![];
    let mut restart: Vec<(String, Vec<String>)> = vec![];
    for (id, launched) in running {
        let pos = new.backends.iter().position(|b| &b.id == id);
        match pos {
            Some(i) if &new.backends[i].launch_key() != launched => {
                let b = &new.backends[i];
                let key = b.launch_key();
                let mut ps: Vec<String> = key["settings"]
                    .as_object()
                    .into_iter()
                    .flatten()
                    .filter(|(k, v)| launched["settings"].get(k.as_str()) != Some(v))
                    .map(|(k, _)| format!("/backends/{i}/settings/{k}"))
                    .collect();
                if key["adapter"] != launched["adapter"] {
                    ps = vec![format!("/backends/{i}/adapter")];
                }
                restart.push((id.clone(), ps));
            }
            None => {
                let i = old["backends"].as_array().and_then(|a| a.iter().position(|b| b["id"] == **id)).unwrap_or(0);
                restart.push((id.clone(), vec![format!("/backends/{i}")]));
            }
            _ => {}
        }
    }
    restart.sort();
    for p in changed {
        if !restart.iter().any(|(_, ps)| ps.iter().any(|q| p == *q || p.starts_with(&format!("{q}/")))) {
            immediate.push(p);
        }
    }
    let turns: usize = restart.iter().map(|(id, _)| active.get(id).copied().unwrap_or(0)).sum();
    json!({
        "immediate": immediate,
        "restart_required": restart.iter().map(|(id, p)| json!({"backend_id": id, "pointers": p})).collect::<Vec<_>>(),
        "affected_turns": turns,
        "memory": memory(new),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn env() -> Env {
        Env { secrets: ["k".to_string()].into(), own_ports: HashSet::new(), memory_total: Some(1000), engines: HashSet::new() }
    }
    fn codes(doc: &Value) -> Vec<(String, String)> {
        let c = parse(doc).unwrap();
        validate(&c, &env()).0.iter().map(|i| (i["path"].as_str().unwrap().into(), i["code"].as_str().unwrap().into())).collect()
    }
    fn has(doc: &Value, p: &str, c: &str) {
        let v = codes(doc);
        assert!(v.contains(&(p.into(), c.into())), "{p} {c} 없음: {v:?}");
    }

    #[test]
    fn default_is_valid() {
        assert!(codes(&default_document()).is_empty());
    }

    #[test]
    fn rules() {
        let mut d = default_document();
        d["backends"][0]["id"] = json!("나쁜 id");
        has(&d, "/backends/0/id", "bad_id");
        has(&d, "/catalog/0/backend_id", "dangling_ref");
        let mut d = default_document();
        let b = d["backends"][0].clone();
        d["backends"].as_array_mut().unwrap().push(b);
        has(&d, "/backends/1/id", "duplicate_id");
        let mut d = default_document();
        d["catalog"][0]["efforts"][0]["max_output_tokens"] = json!(32768);
        d["catalog"][0]["efforts"][0]["compact_at"] = json!(40000);
        has(&d, "/catalog/0/efforts/0/max_output_tokens", "range");
        has(&d, "/catalog/0/efforts/0/compact_at", "range");
        let mut d = default_document();
        d["backends"].as_array_mut().unwrap().extend([
            json!({"id":"a","name":"a","adapter":"openai","settings":{"base_url":"ftp://x","auth_secret":"sk-real-value"}}),
            json!({"id":"c1","name":"c","adapter":"command","settings":{"argv":["/bin/sh"],"port":45123,"context_per_slot":4096}}),
            json!({"id":"c2","name":"c","adapter":"command","settings":{"argv":["/no/such"],"port":45123}}),
            json!({"id":"l","name":"l","adapter":"llama_cpp","settings":{"model_path":"/no.gguf","extra_args":["--host","0.0.0.0"]}}),
        ]);
        d["catalog"][0]["backend_id"] = json!("c1");
        has(&d, "/backends/1/settings/base_url", "url_invalid");
        has(&d, "/backends/1/settings/auth_secret", "secret_missing");
        has(&d, "/backends/3/settings/port", "port_conflict");
        has(&d, "/backends/3/settings/argv/0", "file_missing");
        has(&d, "/backends/4/settings/model_path", "file_missing");
        has(&d, "/backends/4/adapter", "engine_missing");
        has(&d, "/backends/4/settings/extra_args/0", "reserved_arg");
        has(&d, "/catalog/0/efforts/0/context_limit", "context_exceeds_slot");
        let is = validate(&parse(&d).unwrap(), &env());
        assert!(!format!("{:?}", is.0).contains("sk-real-value"), "비밀값이 메시지에 노출됨");
    }

    #[test]
    fn malformed_pointer() {
        let mut d = default_document();
        d["catalog"][0]["efforts"][0]["context_limit"] = json!("많이");
        assert_eq!(parse(&d).unwrap_err()[0]["path"], "/catalog/0/efforts/0/context_limit");
        let mut d = default_document();
        d["backends"][0].as_object_mut().unwrap().remove("adapter");
        assert_eq!(parse(&d).unwrap_err()[0]["path"], "/backends/0/adapter");
    }

    #[test]
    fn diff_matches_by_id() {
        let old = json!({"backends":[{"id":"a","v":1},{"id":"b","v":1}]});
        let new = json!({"backends":[{"id":"b","v":2},{"id":"c","v":1}]});
        let mut o = vec![];
        diff(&old, &new, "", &mut o);
        assert_eq!(o, ["/backends/0/v", "/backends/1", "/backends/0"]);
    }

    #[test]
    fn plan_only_restarts_running() {
        let mk = |ctx: i64, auto: bool| json!({"schema":1,"backends":[{"id":"c","name":"c","adapter":"command",
            "settings":{"argv":["/bin/sh"],"context_per_slot":ctx,"auto_start":auto}}],"catalog":[]});
        let (a, b) = (mk(4096, false), mk(8192, true));
        let cb = parse(&b).unwrap();
        let p = plan(&a, &b, &cb, &HashMap::new(), &HashMap::new());
        assert_eq!(p["restart_required"], json!([]));
        assert_eq!(p["immediate"].as_array().unwrap().len(), 2);
        let running = HashMap::from([("c".to_string(), parse(&a).unwrap().backends[0].launch_key())]);
        let p = plan(&a, &b, &cb, &running, &HashMap::from([("c".to_string(), 2)]));
        assert_eq!(p["restart_required"], json!([{"backend_id":"c","pointers":["/backends/0/settings/context_per_slot"]}]));
        assert_eq!(p["immediate"], json!(["/backends/0/settings/auto_start"]));
        assert_eq!(p["affected_turns"], 2);
    }
}
