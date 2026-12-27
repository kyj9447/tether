//! 공통 도구: 시각, ID, 오류, 경로, 파일 쓰기.
use serde_json::{json, Value};
use std::io::Write;
use std::os::unix::fs::{OpenOptionsExt, PermissionsExt};
use std::path::{Path, PathBuf};

/// 버전이 낮아 거절한 앱에 알려 주는 주소
pub const APP_URL: &str = "https://github.com/kyj9447/tether/releases/latest";

/// `a < b` 인지. 숫자 세 자리만 비교하고, 읽을 수 없으면 false.
pub fn version_lt(a: &str, b: &str) -> bool {
    let p = |v: &str| {
        let n: Vec<u64> = v.split(['-', '+']).next()?.split('.').map(str::parse).collect::<Result<_, _>>().ok()?;
        (n.len() == 3).then_some(n)
    };
    matches!((p(a), p(b)), (Some(a), Some(b)) if a < b)
}

/// 릴리스 스크립트가 TETHER_VERSION 으로 덮어쓸 수 있다
pub const VERSION: &str = match option_env!("TETHER_VERSION") {
    Some(v) => v,
    None => env!("CARGO_PKG_VERSION"),
};
pub const PROTOCOL: i64 = 1;
pub const MAX_LINE: usize = 4 * 1024 * 1024;

pub fn now_ms() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

pub fn new_id(prefix: &str) -> String {
    format!("{prefix}_{}", uuid::Uuid::new_v4().simple())
}

/// RPC 오류. message 는 사용자에게 보이는 한국어다.
#[derive(Debug, Clone)]
pub struct RpcError {
    pub kind: &'static str,
    pub message: String,
    pub issues: Option<Value>,
}

pub type RpcResult<T = Value> = Result<T, RpcError>;

impl RpcError {
    pub fn new(kind: &'static str, message: impl Into<String>) -> Self {
        Self { kind, message: message.into(), issues: None }
    }
    pub fn invalid(m: impl Into<String>) -> Self {
        Self::new("invalid_params", m)
    }
    pub fn not_found(m: impl Into<String>) -> Self {
        Self::new("not_found", m)
    }
    pub fn conflict(m: impl Into<String>) -> Self {
        Self::new("conflict", m)
    }
    pub fn busy(m: impl Into<String>) -> Self {
        Self::new("busy", m)
    }
    pub fn unavailable(m: impl Into<String>) -> Self {
        Self::new("backend_unavailable", m)
    }
    pub fn internal(m: impl Into<String>) -> Self {
        Self::new("internal", m)
    }
    pub fn to_json(&self) -> Value {
        let code = match self.kind {
            "invalid_params" => -32602,
            "internal" => -32603,
            _ => -32000,
        };
        let mut data = json!({"kind": self.kind});
        if let Some(i) = &self.issues {
            data["issues"] = i.clone();
        }
        json!({"code": code, "message": self.message, "data": data})
    }
}

impl From<rusqlite::Error> for RpcError {
    fn from(e: rusqlite::Error) -> Self {
        Self::internal(format!("저장소 오류: {e}"))
    }
}

#[derive(Clone, Debug)]
pub struct Paths {
    pub state: PathBuf,
    /// TETHER_HOME 이 지정된 시험 환경이면 systemd 를 쓰지 않는다.
    pub isolated: bool,
}

pub fn home_dir() -> PathBuf {
    std::env::var_os("HOME").map(PathBuf::from).unwrap_or_else(|| "/".into())
}

impl Paths {
    pub fn from_env() -> Self {
        match std::env::var_os("TETHER_HOME").filter(|v| !v.is_empty()) {
            Some(h) => Self { state: PathBuf::from(h).join("state"), isolated: true },
            None => Self { state: home_dir().join(".local/state/tether"), isolated: false },
        }
    }
    pub fn ensure(&self) -> std::io::Result<()> {
        std::fs::create_dir_all(&self.state)?;
        std::fs::set_permissions(&self.state, std::fs::Permissions::from_mode(0o700))
    }
    /// 설치 스크립트가 실행 파일을 두는 곳
    pub fn share(&self) -> PathBuf {
        match self.isolated {
            true => self.state.with_file_name("share"),
            false => home_dir().join(".local/share/tether"),
        }
    }
    pub fn socket(&self) -> PathBuf {
        self.state.join("daemon.sock")
    }
    pub fn lock(&self) -> PathBuf {
        self.state.join("daemon.lock")
    }
    pub fn start_lock(&self) -> PathBuf {
        self.state.join("start.lock")
    }
    pub fn log(&self) -> PathBuf {
        self.state.join("daemon.log")
    }
}

/// `~` 를 풀고 절대 경로인지 확인한다.
pub fn expand_path(p: &str) -> RpcResult<PathBuf> {
    if p.contains('\0') {
        return Err(RpcError::invalid("경로에 쓸 수 없는 문자가 있습니다"));
    }
    let out = if p == "~" {
        home_dir()
    } else if let Some(r) = p.strip_prefix("~/") {
        home_dir().join(r)
    } else {
        PathBuf::from(p)
    };
    if !out.is_absolute() {
        return Err(RpcError::invalid("절대 경로가 필요합니다"));
    }
    Ok(out)
}

/// 같은 폴더의 임시 파일에 쓰고 이름을 바꾼다.
pub fn atomic_write(path: &Path, data: &[u8], mode: u32) -> std::io::Result<()> {
    let dir = path.parent().unwrap_or(Path::new("/"));
    let tmp = dir.join(format!(".tether-{}.tmp", uuid::Uuid::new_v4().simple()));
    let r = (|| {
        let mut f = std::fs::OpenOptions::new().write(true).create_new(true).mode(mode).open(&tmp)?;
        f.write_all(data)?;
        f.set_permissions(std::fs::Permissions::from_mode(mode))?;
        f.sync_all()?;
        std::fs::rename(&tmp, path)
    })();
    if r.is_err() {
        let _ = std::fs::remove_file(&tmp);
    }
    r
}

pub enum FlockResult {
    Locked(std::fs::File),
    Held,
}

/// 배타 잠금. 자식에게 상속되지 않는다 (std 는 O_CLOEXEC 로 연다).
pub fn flock(path: &Path, wait: bool) -> std::io::Result<FlockResult> {
    use std::os::fd::AsRawFd;
    let f = std::fs::OpenOptions::new().read(true).write(true).create(true).truncate(false).mode(0o600).open(path)?;
    let op = libc::LOCK_EX | if wait { 0 } else { libc::LOCK_NB };
    loop {
        if unsafe { libc::flock(f.as_raw_fd(), op) } == 0 {
            return Ok(FlockResult::Locked(f));
        }
        let e = std::io::Error::last_os_error();
        match e.raw_os_error() {
            Some(libc::EINTR) => continue,
            Some(libc::EWOULDBLOCK) => return Ok(FlockResult::Held),
            _ => return Err(e),
        }
    }
}

/// 최대 n 바이트로 자른다. 문자 경계를 지킨다.
pub fn clip(s: &str, n: usize) -> &str {
    if s.len() <= n {
        return s;
    }
    let mut i = n;
    while !s.is_char_boundary(i) {
        i -= 1;
    }
    &s[..i]
}

/// 가운데를 생략해 최대 n 바이트쯤으로 줄인다.
pub fn clip_middle(s: &str, n: usize) -> String {
    if s.len() <= n {
        return s.to_string();
    }
    let head = clip(s, n / 2);
    let mut start = s.len() - n / 2;
    while !s.is_char_boundary(start) {
        start += 1;
    }
    format!("{head}\n…({} 바이트 생략)…\n{}", start - head.len(), &s[start..])
}

pub fn log(msg: impl AsRef<str>) {
    eprintln!("{} {}", now_ms(), msg.as_ref());
}
