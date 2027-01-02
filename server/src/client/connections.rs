//! 연결 프로파일. 지금은 이 계정의 Tether 에 소켓으로 접속하는 `local` 하나뿐이다.
use crate::cli::{bad, flag, opt, Res};
use crate::util::*;
use serde::{Deserialize, Serialize};
use serde_json::{json, Map, Value};
use std::path::PathBuf;

#[derive(Serialize, Deserialize, Clone, Default)]
pub struct Connection {
    pub name: String,
    pub kind: String,
    /// 열면 바로 들어갈 워크스페이스 폴더
    #[serde(default)]
    pub workspace: Option<String>,
    /// 새 세션의 프로파일(별명 또는 ID)과 thinking
    #[serde(default)]
    pub profile: Option<String>,
    #[serde(default)]
    pub thinking: Option<String>,
    /// 더 새로운 버전이 쓴 항목을 지우지 않는다
    #[serde(flatten)]
    pub rest: Map<String, Value>,
}

#[derive(Serialize, Deserialize)]
pub struct Book {
    pub schema: i64,
    #[serde(default)]
    pub last: Option<String>,
    pub connections: Vec<Connection>,
    #[serde(flatten)]
    pub rest: Map<String, Value>,
}

fn path() -> PathBuf {
    let base = match std::env::var_os("TETHER_HOME").filter(|v| !v.is_empty()) {
        Some(h) => PathBuf::from(h).join("config"),
        None => std::env::var_os("XDG_CONFIG_HOME").filter(|v| !v.is_empty()).map(Into::into).unwrap_or_else(|| home_dir().join(".config")).join("tether"),
    };
    base.join("connections.json")
}

pub fn load() -> Res<Book> {
    let p = path();
    let b: Book = match std::fs::read(&p) {
        Ok(b) => match serde_json::from_slice(&b) {
            Ok(b) => b,
            Err(e) => return bad(format!("연결 파일을 읽을 수 없습니다 ({}): {e}", p.display())),
        },
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => Book { schema: 1, last: None, connections: vec![], rest: Map::new() },
        Err(e) => return bad(format!("{}: {e}", p.display())),
    };
    if b.schema != 1 {
        return bad(format!("더 새로운 버전의 연결 파일입니다: {}", p.display()));
    }
    Ok(b)
}

/// 여러 터미널에서 함께 고쳐도 잃지 않게 잠그고 다시 읽어 바꾼다
pub fn edit<T>(f: impl FnOnce(&mut Book) -> Res<T>) -> Res<T> {
    let p = path();
    if let Some(d) = p.parent() {
        std::fs::create_dir_all(d)?;
    }
    let _guard = flock(&p.with_extension("lock"), true)?;
    let mut b = load()?;
    let r = f(&mut b)?;
    atomic_write(&p, &serde_json::to_vec_pretty(&b)?, 0o600)?;
    Ok(r)
}

impl Book {
    pub fn find(&self, name: &str) -> Option<usize> {
        self.connections.iter().position(|c| c.name.to_lowercase() == name.to_lowercase())
    }
    /// 이름을 확인하고 넣거나(at 이 None) 바꾼다
    pub fn put(&mut self, at: Option<usize>, mut c: Connection) -> Res<()> {
        c.name = c.name.trim().to_string();
        if c.name.is_empty() || c.name.chars().count() > 60 || c.name.starts_with('-') || c.name.chars().any(char::is_control) {
            return bad("연결 이름은 1~60자이고 - 로 시작할 수 없습니다");
        }
        if self.find(&c.name).is_some_and(|i| Some(i) != at) {
            return bad(format!("같은 이름의 연결이 있습니다: {}", c.name));
        }
        if let Some(w) = &c.workspace {
            c.workspace = Some(absolute(w)?);
        }
        match at {
            Some(i) => {
                if self.last.as_deref() == Some(&self.connections[i].name) {
                    self.last = Some(c.name.clone());
                }
                self.connections[i] = c;
            }
            None => self.connections.push(c),
        }
        Ok(())
    }
    pub fn remove(&mut self, i: usize) {
        let c = self.connections.remove(i);
        if self.last == Some(c.name) {
            self.last = None;
        }
    }
}

/// `~` 와 상대 경로를 지금 폴더 기준의 절대 경로로 바꾼다
pub fn absolute(p: &str) -> Res<String> {
    let q = if p == "~" || p.starts_with("~/") { expand_path(p).map_err(|e| crate::cli::CliError::Other(e.message))? } else { std::path::absolute(p)? };
    let q = std::fs::canonicalize(&q).unwrap_or(q);
    match q.to_str() {
        Some(s) => Ok(s.into()),
        None => bad("UTF-8 이 아닌 경로는 쓸 수 없습니다"),
    }
}

pub const HELP: &str = "사용법: tether connections <명령>
  list [--json]
  add 이름 [--workspace 폴더] [--profile 별명] [--thinking ID]
  set 이름 [--name 새이름] [--workspace 폴더] [--profile 별명] [--thinking ID]   빈 값('')이면 지움
  remove 이름";

pub fn command(mut a: Vec<String>) -> Res<()> {
    let js = flag(&mut a, "--json");
    if a.iter().any(|x| x == "--help" || x == "-h" || x == "help") {
        println!("{HELP}");
        return Ok(());
    }
    let (ws, pr, th, nn) = (opt(&mut a, "--workspace")?, opt(&mut a, "--profile")?, opt(&mut a, "--thinking")?, opt(&mut a, "--name")?);
    let some = |v: String| (!v.is_empty()).then_some(v);
    let missing = |n: &str| bad(format!("없는 연결입니다: {n}"));
    match a.iter().map(String::as_str).collect::<Vec<_>>().as_slice() {
        [] | ["list"] => {
            let b = load()?;
            if js {
                println!("{}", json!({"last": b.last, "connections": b.connections}));
            } else {
                for c in &b.connections {
                    println!("{}", line(c));
                }
            }
            Ok(())
        }
        ["add", n] => edit(|b| {
            b.put(None, Connection { name: n.to_string(), kind: "local".into(), workspace: ws.and_then(some), profile: pr.and_then(some), thinking: th.and_then(some), rest: Map::new() })
        }),
        ["set", n] => edit(|b| {
            let Some(i) = b.find(n) else { return missing(n) };
            let mut c = b.connections[i].clone();
            if let Some(x) = nn {
                c.name = x;
            }
            if let Some(x) = ws {
                c.workspace = some(x);
            }
            if let Some(x) = pr {
                c.profile = some(x);
            }
            if let Some(x) = th {
                c.thinking = some(x);
            }
            b.put(Some(i), c)
        }),
        ["remove", n] => edit(|b| {
            let Some(i) = b.find(n) else { return missing(n) };
            b.remove(i);
            Ok(())
        }),
        _ => bad(format!("알 수 없는 명령입니다\n{HELP}")),
    }
}

pub fn line(c: &Connection) -> String {
    let mut v = vec![if c.kind == "local" { "로컬".to_string() } else { c.kind.clone() }];
    v.extend(c.workspace.clone());
    v.extend(c.profile.clone());
    v.extend(c.thinking.clone());
    format!("{}  ({})", super::ui::one(&c.name, 60), super::ui::one(&v.join(" · "), 200))
}
