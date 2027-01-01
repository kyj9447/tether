//! 엔진별 설정 항목. 앱의 설정 화면과 서버의 검사가 모두 이 표를 쓴다.
//! 여기 있는 엔진만 쓸 수 있다. 설치와 관리는 engine.rs 와 engines/*.sh 가 한다.
use serde_json::{json, Map, Value};

pub const MOCK_SCENARIOS: [&str; 9] = ["echo", "markdown", "tool_read", "tool_shell", "tool_edit", "long", "error", "disconnect", "think_only"];

#[derive(Clone)]
pub struct Field {
    pub key: &'static str,
    pub label: &'static str,
    pub help: &'static str,
    pub kind: &'static str,
    pub required: bool,
    pub default: Value,
    pub options: Vec<(&'static str, &'static str)>,
    pub min: Option<f64>,
    pub max: Option<f64>,
    pub restart: bool,
    pub group: &'static str,
}

pub struct Adapter {
    pub id: &'static str,
    pub name: &'static str,
    pub managed: bool,
    /// 대화가 아니라 도구로 부르는 이미지·영상 엔진
    pub media: bool,
    pub description: &'static str,
    pub fields: Vec<Field>,
    /// 자동 시험에서만 쓰는 것. 제품에는 보이지 않는다.
    pub test: bool,
}

fn f(key: &'static str, kind: &'static str, label: &'static str, group: &'static str, default: Value, help: &'static str) -> Field {
    Field { key, label, help, kind, required: false, default, options: vec![], min: None, max: None, restart: false, group }
}
impl Field {
    fn req(mut self) -> Self {
        self.required = true;
        self
    }
    fn restart(mut self) -> Self {
        self.restart = true;
        self
    }
    fn range(mut self, a: f64, b: f64) -> Self {
        self.min = Some(a);
        self.max = Some(b);
        self
    }
    fn options(mut self, o: &[(&'static str, &'static str)]) -> Self {
        self.options = o.to_vec();
        self
    }
}

fn connection_fields() -> Vec<Field> {
    vec![
        f("api", "enum", "API 형식", "연결", json!("responses"), "엔진이 지원하는 호출 방식")
            .options(&[("responses", "Responses (/v1/responses)"), ("chat_completions", "Chat Completions (/v1/chat/completions)")]),
        f("auth_secret", "secret", "인증 비밀값", "연결", Value::Null, "Bearer 인증에 쓸 비밀값의 이름. 값 자체는 서버에만 저장됩니다"),
        f("connect_timeout_ms", "int", "연결 제한 시간(ms)", "시간 제한", json!(5000), "").range(100.0, 120_000.0),
        f("idle_timeout_ms", "int", "무응답 제한 시간(ms)", "시간 제한", json!(600_000), "이 시간 동안 아무 데이터도 오지 않으면 실패로 봅니다")
            .range(1000.0, 86_400_000.0),
    ]
}

fn lifecycle_fields() -> Vec<Field> {
    vec![
        f("port", "int", "내부 포트", "실행", json!(0), "엔진이 127.0.0.1 에 여는 포트. 0 이면 자동으로 고릅니다").range(0.0, 65535.0).restart(),
        f("auto_start", "bool", "필요할 때 자동 시작", "실행", json!(true), "대화를 보낼 때 꺼져 있으면 자동으로 시작합니다"),
        f("idle_stop_s", "int", "유휴 자동 정지(초)", "실행", json!(0), "이 시간 동안 쓰지 않으면 정지합니다. 0 이면 끄지 않습니다").range(0.0, 604_800.0),
        f("start_timeout_s", "int", "시작 제한 시간(초)", "시간 제한", json!(600), "모델을 읽어 준비될 때까지 기다리는 시간").range(1.0, 7200.0),
    ]
}

const CACHE_TYPES: &[(&str, &str)] = &[
    ("f32", "f32"),
    ("f16", "f16 (기본)"),
    ("bf16", "bf16"),
    ("q8_0", "q8_0 (약 절반)"),
    ("q5_1", "q5_1"),
    ("q5_0", "q5_0"),
    ("q4_1", "q4_1"),
    ("q4_0", "q4_0 (약 1/4)"),
];

/// 자동 시험용 어댑터를 켰는지. 시험 도구만 이 환경 변수를 준다.
pub fn testing() -> bool {
    cfg!(test) || std::env::var_os("TETHER_TEST_ADAPTERS").is_some()
}

pub fn all() -> &'static [Adapter] {
    static A: std::sync::OnceLock<Vec<Adapter>> = std::sync::OnceLock::new();
    A.get_or_init(|| build().into_iter().filter(|a| !a.test || testing()).collect())
}

pub fn find(id: &str) -> Option<&'static Adapter> {
    all().iter().find(|a| a.id == id)
}

fn slots() -> Field {
    f("slots", "int", "슬롯 수", "컨텍스트", json!(1), "동시에 처리할 요청 수").range(1.0, 256.0).restart()
}
/// 연산 장치. 엔진이 실제로 쓸 수 있는 것만 보여 준다.
fn device(o: &[(&'static str, &'static str)]) -> Field {
    f("device", "enum", "연산 장치", "연산", json!(o[0].0), "모델을 계산할 장치").options(o).restart()
}
const GPU: (&str, &str) = ("gpu", "GPU");
/// 모델에 따라 없을 수도 있는 고정값
fn extra(key: &'static str, label: &'static str) -> Field {
    f(key, "fixed", label, "모델", Value::Null, "모델을 받을 때 정해집니다").restart()
}
fn ctx(default: i64) -> Field {
    f("context_per_slot", "int", "슬롯당 컨텍스트(토큰)", "컨텍스트", json!(default), "요청 하나가 쓸 수 있는 최대 컨텍스트. 슬롯 수만큼 메모리를 예약합니다")
        .range(1024.0, 16_777_216.0)
        .restart()
}
/// 내려받을 때 서버가 채우는 값. 앱은 보여 주기만 한다.
fn fixed(key: &'static str, label: &'static str) -> Field {
    f(key, "fixed", label, "모델", Value::Null, "모델을 받을 때 정해집니다").req().restart()
}

fn engines() -> Vec<Adapter> {
    let engine = |id, name, description, own: Vec<Field>| {
        let mut fields = own;
        fields.extend(lifecycle_fields());
        fields.extend(connection_fields().into_iter().filter(|x| x.key.ends_with("_ms")));
        Adapter { id, name, managed: true, media: false, description, fields, test: false }
    };
    vec![
        engine(
            "llama_cpp",
            "llama.cpp",
            "GGUF 모델을 폭넓게 지원하는 범용 엔진",
            vec![
                fixed("model_path", "모델 파일"),
                extra("mmproj", "그림 변환기"),
                device(&[("auto", "자동 (GPU 우선, 남는 것은 CPU)"), GPU, ("cpu", "CPU 만")]),
                slots(),
                ctx(32768),
                f("gpu_layers", "int", "GPU 레이어 수", "메모리", json!(-1), "-1 이면 엔진이 남은 메모리에 맞추고, 999 면 전부 GPU 에 올립니다")
                    .range(-1.0, 9999.0)
                    .restart(),
                f("cache_type_k", "enum", "KV 캐시 K 형식", "메모리", json!("f16"), "").options(CACHE_TYPES).restart(),
                f("cache_type_v", "enum", "KV 캐시 V 형식", "메모리", json!("f16"), "").options(CACHE_TYPES).restart(),
                f("extra_args", "string_list", "추가 인자", "고급", json!([]), "llama-server 에 그대로 넘길 인자. 셸을 거치지 않습니다").restart(),
            ],
        ),
        engine(
            "halogen",
            "halogen",
            "AMD Strix Halo 전용 고속 엔진",
            vec![fixed("model_dir", "모델 폴더"), fixed("checkpoint", "체크포인트"), device(&[GPU]), slots().range(1.0, 64.0), ctx(65536)],
        ),
        engine(
            "snowllm",
            "SnowLLM",
            "AMD Ryzen 내장 GPU 용 고속 엔진",
            vec![
                fixed("model_dir", "모델 폴더"),
                fixed("recipe", "레시피"),
                device(&[GPU]),
                slots(),
                ctx(65536),
                f("extra_args", "string_list", "추가 인자", "고급", json!([]), "snowllm 에 그대로 넘길 인자. 셸을 거치지 않습니다").restart(),
            ],
        ),
        engine(
            "strata",
            "Strata",
            "메모리보다 큰 모델을 GPU, RAM, 디스크에 나눠 실행하는 엔진",
            vec![
                fixed("model_dir", "모델 폴더"),
                fixed("family", "모델 계열"),
                fixed("variant", "모델 종류"),
                device(&[("auto", "자동 (GPU 우선, 남는 것은 RAM 과 디스크)")]),
                slots().range(1.0, 16.0),
                ctx(32768),
            ],
        ),
        engine(
            "flm",
            "FastFlowLM",
            "AMD NPU(XDNA2) 전용 저전력 엔진",
            vec![fixed("model_dir", "모델 폴더"), fixed("tag", "모델 태그"), device(&[("npu", "NPU")]), ctx(32768)],
        ),
    ]
}

fn media() -> Adapter {
    Adapter {
        id: "sdcpp",
        name: "stable-diffusion.cpp",
        managed: false,
        media: true,
        test: false,
        description: "이미지·영상 생성. 대화하는 모델이 도구로 부릅니다",
        fields: vec![
            fixed("model_dir", "모델 폴더"),
            fixed("checkpoint", "체크포인트"),
            device(&[GPU, ("cpu", "CPU (매우 느림)")]),
            f("width", "int", "기본 가로(px)", "생성", json!(0), "0 이면 모델에 맞는 크기").range(0.0, 2048.0),
            f("height", "int", "기본 세로(px)", "생성", json!(0), "0 이면 모델에 맞는 크기").range(0.0, 2048.0),
            f("steps", "int", "생성 단계", "생성", json!(0), "0 이면 모델의 권장값. 늘리면 느려집니다").range(0.0, 100.0),
            f("timeout_s", "int", "제한 시간(초)", "시간 제한", json!(3600), "").range(10.0, 86_400.0),
        ],
    }
}

fn build() -> Vec<Adapter> {
    let mut v = engines();
    v.push(media());
    v.push(Adapter {
        test: true,
        id: "mock",
        name: "가짜 모델",
        managed: false,
        media: false,
        description: "모델 없이 화면과 도구 흐름을 시험합니다",
        fields: vec![
            f("scenario", "enum", "시나리오", "동작", json!("echo"), "어떤 응답을 흉내 낼지 고릅니다").options(&[
                ("echo", "그대로 따라 하기"),
                ("markdown", "마크다운 예시"),
                ("tool_read", "파일 읽기 도구"),
                ("tool_shell", "셸 도구"),
                ("tool_edit", "파일 편집 도구"),
                ("long", "긴 출력"),
                ("error", "오류"),
                ("disconnect", "스트림 중단"),
                ("think_only", "생각에만 답하기"),
            ]),
            f("token_delay_ms", "int", "토큰 간격(ms)", "동작", json!(20), "").range(0.0, 10_000.0),
            ctx(32768),
            f("long_tokens", "int", "긴 출력 길이(토큰)", "동작", json!(600), "long 시나리오에서 내보낼 조각 수").range(1.0, 1_000_000.0),
            f(
                "shell_command",
                "string",
                "셸 시나리오 명령",
                "동작",
                json!("echo '가짜 모델 셸 시험'; pwd; sleep 1; echo 끝"),
                "tool_shell 시나리오에서 실행을 요청할 명령",
            ),
        ],
    });

    let mut fields = vec![f("base_url", "string", "주소", "연결", Value::Null, "/v1 까지 포함한 주소. 예: http://127.0.0.1:18750/v1").req(), ctx(32768)];
    fields.extend(connection_fields());
    v.push(Adapter {
        test: true,
        id: "openai",
        name: "OpenAI 호환 서버",
        managed: false,
        media: false,
        description: "이미 실행 중인 OpenAI 호환 서버에 연결합니다",
        fields,
    });

    let mut fields = vec![
        f(
            "argv",
            "string_list",
            "실행 명령",
            "실행",
            Value::Null,
            "첫 항목은 실행 파일. {slots} {context_per_slot} {port} 를 쓸 수 있습니다. 셸을 거치지 않습니다",
        )
        .req()
        .restart(),
        f("working_dir", "path", "작업 폴더", "실행", Value::Null, "비우면 홈 폴더").restart(),
        f("env", "string_map", "환경 변수", "고급", json!({}), "비밀값을 넣지 마세요. 설정에 그대로 저장됩니다").restart(),
        f("base_url", "string", "주소", "연결", json!("http://127.0.0.1:{port}/v1"), "/v1 까지 포함한 주소").restart(),
        f("health_url", "string", "준비 확인 주소", "연결", json!("http://127.0.0.1:{port}/health"), "200 을 돌려주면 준비된 것으로 봅니다").restart(),
        slots(),
        ctx(32768),
    ];
    fields.extend(lifecycle_fields());
    fields.iter_mut().filter(|x| x.key == "auto_start").for_each(|x| x.default = json!(false));
    fields.extend(connection_fields());
    v.push(Adapter {
        test: true,
        id: "command",
        name: "사용자 지정 명령",
        managed: true,
        media: false,
        description: "OpenAI 호환 엔진을 원하는 명령으로 시작합니다",
        fields,
    });
    v
}

impl Adapter {
    pub fn field(&self, key: &str) -> Option<&Field> {
        self.fields.iter().find(|x| x.key == key)
    }
    /// 빠진 값을 기본값으로 채운 설정
    pub fn resolved(&self, settings: &Map<String, Value>) -> Map<String, Value> {
        let mut m = Map::new();
        for x in &self.fields {
            let v = settings.get(x.key).filter(|v| !v.is_null()).cloned().unwrap_or_else(|| x.default.clone());
            m.insert(x.key.to_string(), v);
        }
        m
    }
    pub fn to_json(&self) -> Value {
        json!({
            "id": self.id, "name": self.name, "media": self.media, "managed": self.managed, "description": self.description,
            "fields": self.fields.iter().map(|x| json!({
                "key": x.key, "label": x.label, "help": x.help, "type": x.kind, "required": x.required, "default": x.default,
                "options": if x.options.is_empty() { Value::Null } else {
                    x.options.iter().map(|(v, l)| json!({"value": v, "label": l})).collect() },
                "min": num(x.min), "max": num(x.max),
                "apply": if x.restart { "restart" } else { "immediate" }, "group": x.group,
            })).collect::<Vec<_>>(),
        })
    }
}

fn num(v: Option<f64>) -> Value {
    v.map(|x| json!(x as i64)).unwrap_or(Value::Null)
}
