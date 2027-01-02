//! 설정 문서: 해석, 검사, 차이 계산, 메모리 추정.
use crate::adapters::{self, Adapter};
use serde::Deserialize;
use serde_json::{json, Map, Value};
use std::collections::{HashMap, HashSet};
use std::path::Path;

/// 사용자가 고치는 문서(schema 2)는 모델과 프로파일로 이루어진다. 모델 하나에 프로파일 여러 개가 달린다.
#[derive(Deserialize)]
struct Doc {
    schema: i64,
    #[serde(default)]
    default_profile_id: Option<String>,
    models: Vec<Model>,
    profiles: Vec<Profile>,
}

#[derive(Deserialize, Clone, Debug)]
pub struct Model {
    pub id: String,
    pub name: String,
    pub engine: String,
    /// 엔진에 요청할 때 쓰는 이름
    pub model: String,
    /// 내려받을 때 정해지는 값 (파일 위치 등)
    #[serde(default)]
    pub settings: Map<String, Value>,
    #[serde(default = "yes")]
    pub tools: bool,
    #[serde(default)]
    pub vision: bool,
    #[serde(default)]
    pub thinking: Vec<Thinking>,
    /// 메모리에 올라가는 크기와 컨텍스트 한 칸이 쓰는 크기 (K 와 V 를 f16 으로 둘 때)
    #[serde(default)]
    pub weights: Option<u64>,
    #[serde(default)]
    pub kv: Option<u64>,
}

#[derive(Deserialize, Clone, Debug)]
pub struct Thinking {
    pub id: String,
    #[serde(default)]
    pub params: Map<String, Value>,
}

#[derive(Deserialize, Clone, Debug)]
pub struct Profile {
    pub id: String,
    pub model_id: String,
    /// 별명. 서브에이전트가 이 이름으로 부르므로 겹칠 수 없다.
    pub name: String,
    #[serde(default)]
    pub settings: Map<String, Value>,
    /// 허용한 thinking. 모델이 가진 것 중에서 고른다.
    #[serde(default)]
    pub thinking: Vec<String>,
    #[serde(default)]
    pub default_thinking: String,
    #[serde(default)]
    pub max_output_tokens: u64,
    #[serde(default)]
    pub compact_at: u64,
    #[serde(default)]
    pub sampling: Sampling,
    #[serde(default)]
    pub instructions: String,
    /// 이미지·영상 작업마다 쓸 프로파일. 없으면 자동, off 면 쓰지 않는다.
    #[serde(default)]
    pub media: std::collections::BTreeMap<String, String>,
}

/// 해석한 설정. backends 와 catalog 는 모델과 프로파일에서 계산한 실행용 값이다.
#[derive(Clone, Debug)]
pub struct Config {
    pub schema: i64,
    pub default_profile_id: Option<String>,
    pub models: Vec<Model>,
    pub profiles: Vec<Profile>,
    /// 프로파일마다 하나. 실행 조건이 같은 프로파일끼리는 먼저 나온 것을 함께 쓴다.
    pub backends: Vec<Backend>,
    /// 프로파일과 같은 순서
    pub catalog: Vec<CatalogEntry>,
}

/// 엔진 프로세스 하나의 설정. id 는 프로파일 id 다.
#[derive(Clone, Debug)]
pub struct Backend {
    pub id: String,
    pub model_id: String,
    pub name: String,
    pub adapter: String,
    pub settings: Map<String, Value>,
    pub weights: Option<u64>,
    pub kv: Option<u64>,
}

#[derive(Clone, Debug)]
pub struct CatalogEntry {
    pub id: String,
    pub name: String,
    pub backend_id: String,
    pub model_id: String,
    pub model: String,
    pub capabilities: Capabilities,
    pub default_effort: String,
    pub efforts: Vec<Effort>,
    /// 생각을 끄는 요청 설정. 모델이 지원하면 프로파일의 허용 목록과 상관없이 내부 작업(요약)에 쓴다.
    pub no_thinking: Option<Map<String, Value>>,
    pub sampling: Sampling,
    pub instructions: String,
}

#[derive(Clone, Debug)]
pub struct Capabilities {
    pub tools: bool,
    pub reasoning: bool,
    pub vision: bool,
}
fn yes() -> bool {
    true
}

#[derive(Clone, Debug)]
pub struct Effort {
    pub id: String,
    pub context_limit: u64,
    pub max_output_tokens: u64,
    pub compact_at: u64,
    pub params: Map<String, Value>,
}

#[derive(Deserialize, Clone, Debug, Default)]
pub struct Sampling {
    pub temperature: Option<f64>,
    pub top_p: Option<f64>,
}

pub fn default_document() -> Value {
    if !adapters::testing() {
        return json!({"schema": 2, "default_profile_id": null, "models": [], "profiles": []});
    }
    json!({
      "schema": 2,
      "default_profile_id": "mock-chat",
      "models": [
        {"id":"mock","name":"가짜 모델","engine":"mock","model":"mock","settings":{},
         "tools":true,"vision":false,"thinking":[{"id":"low","label":"낮음","params":{}}]}
      ],
      "profiles": [
        {"id":"mock-chat","model_id":"mock","name":"가짜 모델","order":0,"hidden":false,"settings":{"scenario":"echo","token_delay_ms":20,"context_per_slot":32768},
         "thinking":["low"],"default_thinking":"low","max_output_tokens":8192,"compact_at":24576,
         "sampling":{"temperature":null,"top_p":null},"instructions":""}
      ]
    })
}

/// 예전 문서(schema 1: 백엔드와 카탈로그)를 모델과 프로파일로 옮긴다. 이미 새 문서면 그대로 둔다.
pub fn upgrade(doc: Value) -> Value {
    if doc["schema"] != 1 {
        return doc;
    }
    let arr = |k: &str| doc[k].as_array().cloned().unwrap_or_default();
    let catalog = arr("catalog");
    let mut models = vec![];
    let mut own: HashMap<String, Map<String, Value>> = HashMap::new();
    for b in arr("backends") {
        let id = b["id"].as_str().unwrap_or("").to_string();
        let a = adapters::find(b["adapter"].as_str().unwrap_or(""));
        let (fixed, rest): (Map<_, _>, Map<_, _>) = b["settings"]
            .as_object()
            .cloned()
            .unwrap_or_default()
            .into_iter()
            .partition(|(k, _)| a.and_then(|a| a.field(k)).is_some_and(|f| f.kind == "fixed"));
        own.insert(id.clone(), rest);
        let mine: Vec<&Value> = catalog.iter().filter(|c| c["backend_id"] == *id).collect();
        let mut thinking: Vec<Value> = vec![];
        for e in mine.iter().flat_map(|c| c["efforts"].as_array().into_iter().flatten()) {
            if !thinking.iter().any(|t| t["id"] == e["id"]) {
                thinking
                    .push(json!({"id": e["id"], "label": e["label"].as_str().unwrap_or(""), "params": e["params"].as_object().cloned().unwrap_or_default()}));
            }
        }
        let first = mine.first().copied().cloned().unwrap_or(Value::Null);
        models.push(json!({
            "id": id, "name": b["name"], "engine": b["adapter"], "model": first["model"].as_str().unwrap_or(&id), "settings": fixed,
            "tools": first["capabilities"]["tools"] != false, "vision": false, "thinking": thinking,
        }));
    }
    let mut names = HashSet::new();
    let profiles: Vec<Value> = catalog
        .iter()
        .map(|c| {
            let efforts = c["efforts"].as_array().cloned().unwrap_or_default();
            let num = |k: &str| efforts.iter().filter_map(|e| e[k].as_u64()).collect::<Vec<_>>();
            let base = c["name"].as_str().unwrap_or("").to_string();
            let name =
                (1..).map(|n| if n == 1 { base.clone() } else { format!("{base} {n}") }).find(|n| names.insert(n.to_lowercase())).unwrap_or(base.clone());
            json!({
                "id": c["id"], "model_id": c["backend_id"], "name": name, "order": c["order"].as_i64().unwrap_or(0), "hidden": c["hidden"] == true,
                "settings": own.get(c["backend_id"].as_str().unwrap_or("")).cloned().unwrap_or_default(),
                "thinking": efforts.iter().map(|e| e["id"].clone()).collect::<Vec<_>>(), "default_thinking": c["default_effort"],
                "max_output_tokens": num("max_output_tokens").into_iter().max().unwrap_or(8192),
                "compact_at": num("compact_at").into_iter().min().unwrap_or(24576),
                "sampling": {"temperature": c["sampling"]["temperature"], "top_p": c["sampling"]["top_p"]},
                "instructions": c["instructions"].as_str().unwrap_or(""),
            })
        })
        .collect();
    json!({"schema": 2, "default_profile_id": doc["default_catalog_id"], "models": models, "profiles": profiles})
}

fn build(d: Doc) -> Config {
    let (mut backends, mut catalog): (Vec<Backend>, Vec<CatalogEntry>) = (vec![], vec![]);
    for p in &d.profiles {
        let m = d.models.iter().find(|m| m.id == p.model_id);
        let mut settings = p.settings.clone();
        // 모델 파일의 위치 같은 값은 프로파일이 바꿀 수 없다
        settings.extend(m.map(|m| m.settings.clone()).unwrap_or_default());
        let b = Backend {
            id: p.id.clone(),
            model_id: p.model_id.clone(),
            name: p.name.clone(),
            adapter: m.map(|m| m.engine.clone()).unwrap_or_default(),
            settings,
            weights: m.and_then(|m| m.weights),
            kv: m.and_then(|m| m.kv),
        };
        let context = int(&b.resolved(), "context_per_slot").max(0) as u64;
        // 같은 모델을 같은 조건으로 두 번 메모리에 올리지 않는다
        let shared = backends.iter().find(|o| o.model_id == b.model_id && o.managed() && o.launch_key() == b.launch_key()).map(|o| o.id.clone());
        catalog.push(CatalogEntry {
            id: p.id.clone(),
            name: p.name.clone(),
            backend_id: shared.clone().unwrap_or_else(|| p.id.clone()),
            model_id: p.model_id.clone(),
            model: m.map(|m| m.model.clone()).unwrap_or_default(),
            capabilities: Capabilities {
                tools: m.is_some_and(|m| m.tools),
                vision: m.is_some_and(|m| m.vision),
                reasoning: m.is_some_and(|m| m.thinking.iter().any(|t| t.id != "default")),
            },
            default_effort: p.default_thinking.clone(),
            efforts: m
                .into_iter()
                .flat_map(|m| &m.thinking)
                .filter(|t| p.thinking.contains(&t.id))
                .map(|t| Effort {
                    id: t.id.clone(),
                    context_limit: context,
                    max_output_tokens: p.max_output_tokens,
                    compact_at: p.compact_at,
                    params: t.params.clone(),
                })
                .collect(),
            no_thinking: m.and_then(|m| m.thinking.iter().find(|t| t.id == "off")).map(|t| t.params.clone()),
            sampling: p.sampling.clone(),
            instructions: p.instructions.clone(),
        });
        if shared.is_none() {
            backends.push(b);
        }
    }
    Config { schema: d.schema, default_profile_id: d.default_profile_id, models: d.models, profiles: d.profiles, backends, catalog }
}

impl Backend {
    pub fn adapter(&self) -> Option<&'static Adapter> {
        adapters::find(&self.adapter)
    }
    pub fn resolved(&self) -> Map<String, Value> {
        self.adapter().map(|a| a.resolved(&self.settings)).unwrap_or_default()
    }
    pub fn media(&self) -> bool {
        self.adapter().is_some_and(|a| a.media)
    }
    pub fn managed(&self) -> bool {
        self.adapter().is_some_and(|a| a.managed)
    }
    /// 재시작해야 바뀌는 설정만 모은 값. 실행 중인 엔진과 비교한다.
    pub fn launch_key(&self) -> Value {
        let r = self.resolved();
        let m: Map<String, Value> =
            self.adapter().map(|a| a.fields.iter().filter(|f| f.restart).map(|f| (f.key.to_string(), r[f.key].clone())).collect()).unwrap_or_default();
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
    /// 프로파일이 실제로 쓰는 실행 항목
    pub fn instance(&self, profile: &str) -> Option<&Backend> {
        self.backend(&self.entry(profile)?.backend_id)
    }
    pub fn model(&self, id: &str) -> Option<&Model> {
        self.models.iter().find(|m| m.id == id)
    }
    /// 별명(대소문자 무시) 또는 id
    pub fn by_alias(&self, name: &str) -> Option<&CatalogEntry> {
        let n = name.trim();
        self.entry(n).or_else(|| self.catalog.iter().find(|c| c.name.trim().to_lowercase() == n.to_lowercase()))
    }
    /// 실행 항목 i 의 설정 k 가 문서에서 있는 자리
    fn pointer(&self, b: &Backend, k: &str) -> String {
        let at = |v: Option<usize>| v.unwrap_or(0);
        if self.model(&b.model_id).is_some_and(|m| m.settings.contains_key(k)) || b.adapter().and_then(|a| a.field(k)).is_some_and(|f| f.kind == "fixed") {
            format!("/models/{}/settings/{}", at(self.models.iter().position(|m| m.id == b.model_id)), ptr_escape(k))
        } else {
            format!("/profiles/{}/settings/{}", at(self.profiles.iter().position(|p| p.id == b.id)), ptr_escape(k))
        }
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
    serde_path_to_error::deserialize::<_, Doc>(doc.clone()).map(build).map_err(|e| {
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
    !s.is_empty() && s.len() <= 64 && s.as_bytes()[0].is_ascii_alphanumeric() && s.bytes().all(|b| b.is_ascii_alphanumeric() || b"._-".contains(&b))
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

fn check_backend(c: &Config, b: &Backend, env: &Env, is: &mut Issues, ports: &mut HashMap<i64, String>) {
    // 모델이 없거나 엔진을 모르면 모델 쪽 검사에서 알린다
    let Some(a) = b.adapter() else { return };
    let at = |k: &str| c.pointer(b, k);
    let engine = format!("/models/{}/engine", c.models.iter().position(|m| m.id == b.model_id).unwrap_or(0));
    for k in b.settings.keys() {
        if a.field(k).is_none() {
            is.warn(at(k), "unknown_field", "이 어댑터가 쓰지 않는 설정입니다");
        }
    }
    let before = is.0.len();
    for f in &a.fields {
        let p = at(f.key);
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
            "loras" => crate::lora::check(v),
            "string_list" => v.as_array().is_some_and(|x| x.iter().all(|y| y.as_str().is_some_and(|z| !z.contains('\0')))),
            "string_map" => {
                v.as_object().is_some_and(|x| x.iter().all(|(k, y)| !k.is_empty() && !k.contains(['=', '\0']) && y.as_str().is_some_and(|z| !z.contains('\0'))))
            }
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
        "openai" => check_url(text(&r, "base_url"), at("base_url"), is),
        "llama_cpp" | "halogen" | "snowllm" | "strata" | "flm" | "sdcpp" => {
            // 파일이나 엔진이 없어졌다고 다른 설정까지 못 바꾸게 하지는 않는다. 실행할 때 분명히 실패한다
            let p = match a.id {
                "llama_cpp" => text(&r, "model_path").into(),
                "halogen" | "sdcpp" => Path::new(text(&r, "model_dir")).join(text(&r, "checkpoint")),
                _ => std::path::PathBuf::from(text(&r, "model_dir")),
            };
            if !p.is_absolute() {
                is.err(at(a.fields[0].key), "path_not_absolute", "절대 경로가 필요합니다");
            } else if !p.exists() {
                is.warn(at(a.fields[0].key), "file_missing", format!("모델 파일을 찾을 수 없습니다: {}", p.display()));
            }
            if !env.engines.contains(a.id) {
                is.warn(engine, "engine_missing", format!("{} 엔진이 설치되어 있지 않습니다", a.name));
            }
            let reserved = [
                "--host",
                "--port",
                "-m",
                "--model",
                "-np",
                "--parallel",
                "-c",
                "--ctx-size",
                "--dir",
                "--max-num-seqs",
                "--max-model-len",
                "--api-key",
                "--mmproj",
                "--device",
            ];
            for (j, x) in strings(&r, "extra_args").iter().enumerate() {
                let flag = x.split('=').next().unwrap_or("");
                if reserved.contains(&flag) {
                    is.err(format!("{}/{j}", at("extra_args")), "reserved_arg", format!("{flag} 는 전용 설정을 쓰세요"));
                }
            }
        }
        "command" => {
            check_exec(strings(&r, "argv").first().map(|s| s.as_str()).unwrap_or(""), format!("{}/0", at("argv")), is);
            let w = text(&r, "working_dir");
            if !w.is_empty() && !(w.starts_with('/') && Path::new(w).is_dir()) {
                is.err(at("working_dir"), "file_missing", "작업 폴더를 찾을 수 없습니다");
            }
            check_url(text(&r, "base_url"), at("base_url"), is);
            check_url(text(&r, "health_url"), at("health_url"), is);
        }
        _ => {}
    }
    let port = int(&r, "port");
    if port > 0 {
        let p = at("port");
        if let Some(o) = ports.insert(port, b.name.clone()) {
            is.err(p, "port_conflict", format!("다른 프로파일({o})과 포트가 같습니다"));
        } else if !env.own_ports.contains(&(port as u16)) && std::net::TcpListener::bind(("127.0.0.1", port as u16)).is_err() {
            is.warn(p, "port_in_use", "지금 다른 프로그램이 이 포트를 쓰고 있습니다");
        }
    }
}

pub fn strings(m: &Map<String, Value>, k: &str) -> Vec<String> {
    m.get(k).and_then(Value::as_array).map(|a| a.iter().filter_map(|x| x.as_str().map(String::from)).collect()).unwrap_or_default()
}

/// 요청 본문에서 서버가 직접 채우는 항목. effort.params 로 바꿀 수 없다.
pub const RESERVED_PARAMS: [&str; 10] =
    ["model", "input", "messages", "instructions", "tools", "tool_choice", "stream", "stream_options", "max_output_tokens", "max_tokens"];

pub fn validate(c: &Config, env: &Env) -> Issues {
    let mut is = Issues(vec![]);
    if c.schema != 2 {
        is.err("/schema".into(), "schema", "지원하지 않는 설정 버전입니다");
    }
    check_ids(c.models.iter().map(|b| b.id.as_str()), "/models", &mut is);
    check_ids(c.profiles.iter().map(|b| b.id.as_str()), "/profiles", &mut is);
    for (i, m) in c.models.iter().enumerate() {
        let p = format!("/models/{i}");
        if m.name.trim().is_empty() {
            is.err(format!("{p}/name"), "required", "이름이 필요합니다");
        }
        if m.model.trim().is_empty() {
            is.err(format!("{p}/model"), "required", "모델 이름이 필요합니다");
        }
        if adapters::find(&m.engine).is_none() {
            is.err(format!("{p}/engine"), "unknown_adapter", "알 수 없는 엔진입니다");
        }
        let media = adapters::find(&m.engine).is_some_and(|a| a.media);
        if m.thinking.is_empty() && !media {
            is.err(format!("{p}/thinking"), "required", "thinking 이 하나 이상 필요합니다");
        }
        check_ids(m.thinking.iter().map(|x| x.id.as_str()), &format!("{p}/thinking"), &mut is);
        for (j, t) in m.thinking.iter().enumerate() {
            for k in t.params.keys().filter(|k| RESERVED_PARAMS.contains(&k.as_str())) {
                is.err(format!("{p}/thinking/{j}/params/{}", ptr_escape(k)), "reserved_param", "서버가 직접 채우는 항목이라 바꿀 수 없습니다");
            }
        }
    }
    let mut ports = HashMap::new();
    for b in &c.backends {
        check_backend(c, b, env, &mut is, &mut ports);
    }
    match &c.default_profile_id {
        Some(d) if c.entry(d).is_none() => is.err("/default_profile_id".into(), "dangling_ref", "기본 프로파일이 목록에 없습니다"),
        Some(d) if c.instance(d).is_some_and(|b| b.media()) => {
            is.err("/default_profile_id".into(), "media_profile", "이미지·영상 프로파일로는 대화할 수 없습니다")
        }
        None if c.backends.iter().any(|b| !b.media()) => is.warn("/default_profile_id".into(), "no_default", "기본 프로파일이 지정되지 않았습니다"),
        _ => {}
    }
    let mut names = HashSet::new();
    for (i, (e, x)) in c.profiles.iter().zip(&c.catalog).enumerate() {
        let p = format!("/profiles/{i}");
        let n = e.name.trim();
        if n.is_empty() {
            is.err(format!("{p}/name"), "required", "별명이 필요합니다");
        } else if !names.insert(n.to_lowercase()) {
            is.err(format!("{p}/name"), "duplicate_name", "같은 별명을 쓰는 프로파일이 있습니다");
        }
        for (k, v, max) in [("temperature", e.sampling.temperature, 2.0), ("top_p", e.sampling.top_p, 1.0)] {
            if v.is_some_and(|x| !(0.0..=max).contains(&x)) {
                is.err(format!("{p}/sampling/{k}"), "range", format!("0 이상 {max} 이하여야 합니다"));
            }
        }
        let Some(m) = c.model(&e.model_id) else {
            is.err(format!("{p}/model_id"), "dangling_ref", "모델이 없습니다");
            continue;
        };
        if adapters::find(&m.engine).is_some_and(|a| a.media) {
            continue; // 대화 설정이 없다
        }
        for (k, v) in &e.media {
            let at = format!("{p}/media/{}", ptr_escape(k));
            let Some(t) = crate::media::TASKS.iter().find(|t| t.id == k) else {
                is.err(at, "unknown_task", "없는 작업입니다");
                continue;
            };
            let to = c.catalog.iter().find(|x| x.id == *v).and_then(|x| crate::media::find(&x.model));
            if v != "off" && !to.is_some_and(|m| m.tasks.contains(&t.id)) {
                is.err(at, "dangling_ref", format!("{} 에 쓸 수 없는 프로파일입니다", t.label));
            }
        }
        if e.thinking.is_empty() {
            is.err(format!("{p}/thinking"), "required", "허용할 thinking 을 하나 이상 고르세요");
        } else if !e.thinking.contains(&e.default_thinking) {
            is.err(format!("{p}/default_thinking"), "dangling_ref", "기본 thinking 이 허용 목록에 없습니다");
        }
        for (j, t) in e.thinking.iter().enumerate() {
            if !m.thinking.iter().any(|x| x.id == *t) {
                is.err(format!("{p}/thinking/{j}"), "dangling_ref", "모델이 지원하지 않는 thinking 입니다");
            }
        }
        // 실행 조건을 함께 쓰는 프로파일의 컨텍스트도 같은 값이다
        let Some(limit) = x.efforts.first().map(|x| x.context_limit) else {
            continue;
        };
        if e.max_output_tokens == 0 || e.max_output_tokens >= limit {
            is.err(format!("{p}/max_output_tokens"), "range", format!("최대 출력은 1 이상이고 컨텍스트({limit})보다 작아야 합니다"));
        }
        if e.compact_at == 0 || e.compact_at >= limit {
            is.err(format!("{p}/compact_at"), "range", format!("자동 압축 시점은 1 이상이고 컨텍스트({limit})보다 작아야 합니다"));
        } else if e.compact_at < 4096 {
            is.warn(format!("{p}/compact_at"), "compact_small", "압축 시점이 일러 대화가 자주 압축됩니다");
        } else if e.compact_at.saturating_add(e.max_output_tokens) > limit {
            is.warn(format!("{p}/compact_at"), "compact_tight", "압축 시점과 최대 출력의 합이 컨텍스트보다 커서 출력이 줄어들 수 있습니다");
        }
    }
    for m in memory(c) {
        if let (Some(e), Some(t)) = (m["estimated_bytes"].as_u64(), env.memory_total) {
            if e > t {
                if let Some(b) = m["profile_id"].as_str().and_then(|i| c.backend(i)) {
                    is.warn(
                        c.pointer(b, "context_per_slot"),
                        "memory_exceeded",
                        format!("예상 메모리({:.1} GiB)가 전체 메모리({:.1} GiB)보다 큽니다", gib(e), gib(t)),
                    );
                }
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
            json!({"profile_id": b.id, "estimated_bytes": n, "basis": why})
        })
        .collect()
}

/// 실행하면 쓸 메모리 추정치: (모델, KV 캐시). 모르면 None
pub fn need(b: &Backend) -> (Option<u64>, Option<u64>) {
    let r = b.resolved();
    let path = text(&r, "model_path");
    let weights = b.weights.or_else(|| match b.adapter.as_str() {
        "llama_cpp" => Some(crate::gguf::parts(Path::new(path)).ok()?.iter().filter_map(|f| std::fs::metadata(f).ok()).map(|m| m.len()).sum()),
        "halogen" | "snowllm" | "flm" | "sdcpp" if !text(&r, "model_dir").is_empty() => Some(crate::hub::used(Path::new(text(&r, "model_dir")))),
        _ => None,
    });
    let weights = weights.filter(|n| *n > 0);
    let places = int(&r, "slots").max(1) as f64 * int(&r, "context_per_slot").max(0) as f64;
    let kv = match b.adapter.as_str() {
        "llama_cpp" => {
            b.kv.map(|n| n / 4)
                .or_else(|| crate::gguf::info(Path::new(path))?.kv_per_token)
                .map(|n| (places * n as f64 * (cache_bytes(text(&r, "cache_type_k")) + cache_bytes(text(&r, "cache_type_v")))) as u64)
        }
        "sdcpp" => None,
        _ => b.kv.map(|n| (places * n as f64) as u64),
    };
    (weights, kv)
}

fn estimate(b: &Backend) -> (Option<u64>, String) {
    match need(b) {
        (None, _) => (None, "메모리를 추정할 수 없습니다".into()),
        (Some(w), None) => (Some(w), format!("모델 {:.1} GiB (컨텍스트 제외)", gib(w))),
        (Some(w), Some(k)) => (Some(w + k), format!("모델 {:.1} GiB + KV 캐시 최대 {:.1} GiB (연산 버퍼 제외)", gib(w), gib(k))),
    }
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
        match new.backend(id) {
            Some(b) if &b.launch_key() != launched => {
                let key = b.launch_key();
                let ps = if key["adapter"] != launched["adapter"] {
                    vec![format!("/models/{}/engine", new.models.iter().position(|m| m.id == b.model_id).unwrap_or(0))]
                } else {
                    let all = key["settings"].as_object().into_iter().flatten();
                    all.filter(|(k, v)| launched["settings"].get(k.as_str()) != Some(v)).map(|(k, _)| new.pointer(b, k)).collect()
                };
                restart.push((id.clone(), ps));
            }
            None => {
                let i = old["profiles"].as_array().and_then(|a| a.iter().position(|b| b["id"] == **id)).unwrap_or(0);
                restart.push((id.clone(), vec![format!("/profiles/{i}")]));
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
        "restart_required": restart.iter().map(|(id, p)| json!({"profile_id": id, "pointers": p})).collect::<Vec<_>>(),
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

    fn with(engine: &str, settings: Value, own: Value) -> Value {
        let mut d = default_document();
        let f: Map<String, Value> = settings.as_object().unwrap().clone();
        d["models"].as_array_mut().unwrap().push(json!({"id": "m", "name": "m", "engine": engine, "model": "m", "settings": f, "thinking": [{"id": "on"}]}));
        d["profiles"].as_array_mut().unwrap().push(json!({"id": "p", "model_id": "m", "name": "p", "settings": own, "thinking": ["on"],
            "default_thinking": "on", "max_output_tokens": 1000, "compact_at": 5000}));
        d
    }

    #[test]
    fn rules() {
        let mut d = default_document();
        d["models"][0]["id"] = json!("나쁜 id");
        has(&d, "/models/0/id", "bad_id");
        has(&d, "/profiles/0/model_id", "dangling_ref");
        let mut d = default_document();
        let mut b = d["profiles"][0].clone();
        b["name"] = json!("가짜 모델 ");
        d["profiles"].as_array_mut().unwrap().push(b);
        has(&d, "/profiles/1/id", "duplicate_id");
        has(&d, "/profiles/1/name", "duplicate_name");
        let mut d = default_document();
        d["profiles"][0]["max_output_tokens"] = json!(32768);
        d["profiles"][0]["compact_at"] = json!(40000);
        d["profiles"][0]["thinking"] = json!(["low", "none"]);
        has(&d, "/profiles/0/max_output_tokens", "range");
        has(&d, "/profiles/0/compact_at", "range");
        has(&d, "/profiles/0/thinking/1", "dangling_ref");
        let d = with("openai", json!({"base_url": "ftp://x"}), json!({"auth_secret": "sk-real-value"}));
        has(&d, "/models/1/settings/base_url", "url_invalid");
        has(&d, "/profiles/1/settings/auth_secret", "secret_missing");
        let is = validate(&parse(&d).unwrap(), &env());
        assert!(!format!("{:?}", is.0).contains("sk-real-value"), "비밀값이 메시지에 노출됨");
        let mut d = with("command", json!({"argv": ["/no/such"]}), json!({"port": 45123, "context_per_slot": 8192}));
        has(&d, "/models/1/settings/argv/0", "file_missing");
        let mut q = d["profiles"][1].clone();
        (q["id"], q["name"], q["settings"]["context_per_slot"]) = (json!("q"), json!("q"), json!(9000));
        d["profiles"].as_array_mut().unwrap().push(q);
        has(&d, "/profiles/2/settings/port", "port_conflict");
        let d = with("llama_cpp", json!({"model_path": "/no.gguf"}), json!({"extra_args": ["--host", "0.0.0.0"]}));
        has(&d, "/models/1/settings/model_path", "file_missing");
        has(&d, "/models/1/engine", "engine_missing");
        has(&d, "/profiles/1/settings/extra_args/0", "reserved_arg");
    }

    #[test]
    fn same_conditions_share_one_engine() {
        let mut d = with("command", json!({"argv": ["/bin/sh"]}), json!({"context_per_slot": 8192}));
        let mut q = d["profiles"][1].clone();
        (q["id"], q["name"], q["instructions"]) = (json!("q"), json!("Q 별명"), json!("다른 지시"));
        d["profiles"].as_array_mut().unwrap().push(q);
        let c = parse(&d).unwrap();
        assert_eq!((c.backends.len(), c.by_alias("q 별명").unwrap().backend_id.as_str()), (2, "p"));
        d["profiles"][2]["settings"]["context_per_slot"] = json!(16384);
        let c = parse(&d).unwrap();
        assert_eq!((c.backends.len(), c.entry("q").unwrap().backend_id.as_str()), (3, "q"));
        assert_eq!(c.entry("q").unwrap().efforts[0].context_limit, 16384);
    }

    #[test]
    fn old_document_is_upgraded() {
        let eff = |id: &str, c: u64| json!({"id": id, "label": id, "context_limit": 32768, "max_output_tokens": 4096, "compact_at": c, "params": {"x": id}});
        let cat = |id: &str| {
            json!({"id": id, "name": "같은 이름", "backend_id": "b", "model": "이름", "default_effort": "on", "efforts": [eff("off", 20000), eff("on", 24000)],
            "capabilities": {"tools": false}, "order": 3, "hidden": true})
        };
        let old = json!({"schema": 1, "default_catalog_id": "b", "backends": [{"id": "b", "name": "B", "adapter": "llama_cpp",
            "settings": {"model_path": "/a.gguf", "slots": 2, "context_per_slot": 32768}}], "catalog": [cat("b"), cat("c")]});
        let d = upgrade(old);
        assert!(codes(&d).iter().all(|c| matches!(c.1.as_str(), "file_missing" | "engine_missing")), "{:?}", codes(&d));
        assert_eq!(d["models"][0]["settings"], json!({"model_path": "/a.gguf"}));
        assert_eq!(d["profiles"][0]["settings"], json!({"slots": 2, "context_per_slot": 32768}));
        let c = parse(&d).unwrap();
        assert_eq!((c.default_profile_id.as_deref(), c.profiles[1].name.as_str(), c.backends.len()), (Some("b"), "같은 이름 2", 1));
        assert_eq!((c.catalog[0].model.as_str(), c.catalog[0].capabilities.tools, c.catalog[0].efforts[1].params["x"].as_str()), ("이름", false, Some("on")));
        assert_eq!((c.profiles[0].compact_at, upgrade(d.clone())), (20000, d));
    }

    #[test]
    fn malformed_pointer() {
        let mut d = default_document();
        d["profiles"][0]["compact_at"] = json!("많이");
        assert_eq!(parse(&d).err().unwrap()[0]["path"], "/profiles/0/compact_at");
        let mut d = default_document();
        d["models"][0].as_object_mut().unwrap().remove("engine");
        assert_eq!(parse(&d).err().unwrap()[0]["path"], "/models/0/engine");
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
        let mk = |ctx: i64, auto: bool| with("command", json!({"argv": ["/bin/sh"]}), json!({"context_per_slot": ctx, "auto_start": auto}));
        let (a, b) = (mk(8192, false), mk(16384, true));
        let cb = parse(&b).unwrap();
        let p = plan(&a, &b, &cb, &HashMap::new(), &HashMap::new());
        assert_eq!(p["restart_required"], json!([]));
        assert_eq!(p["immediate"].as_array().unwrap().len(), 2);
        let running = HashMap::from([("p".to_string(), parse(&a).unwrap().backend("p").unwrap().launch_key())]);
        let p = plan(&a, &b, &cb, &running, &HashMap::from([("p".to_string(), 2)]));
        assert_eq!(p["restart_required"], json!([{"profile_id":"p","pointers":["/profiles/1/settings/context_per_slot"]}]));
        assert_eq!(p["immediate"], json!(["/profiles/1/settings/auto_start"]));
        assert_eq!(p["affected_turns"], 2);
    }
}
