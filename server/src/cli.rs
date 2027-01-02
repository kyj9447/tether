//! 터미널 클라이언트. 앱과 같은 프로토콜을 쓴다.
use crate::util::*;
use serde_json::{json, Value};
use std::io::Write;
use tokio::io::{AsyncBufReadExt, AsyncRead, AsyncWrite, AsyncWriteExt, BufReader};

const HELP: &str = "사용법: tether cli [--no-start] [--via '명령'] [--json] <명령>
  --via '명령'     소켓 대신 명령의 stdio 로 접속 (예: --via 'ssh host .local/share/tether/current/tether bridge')
  --no-start       데몬이 없으면 시작하지 않고 종료 코드 3

  hello | status
  rpc METHOD [JSON]                      임의 요청
  projects [create NAME PATH [--mkdir] | delete ID | policy ID ask|auto_edit|full]
  threads [PROJECT_ID]
  chat [--project ID|경로] [--thread ID] [--profile 별명|ID] [--thinking ID] [--yes] [메시지]
                                         메시지가 없으면 대화형. --yes 는 모든 승인 요청을 허용
  attach THREAD_ID [--after SEQ]         이어 보기 (Ctrl+C 로 나가도 작업은 계속)
  interrupt THREAD_ID
  config get | validate FILE | apply FILE [--now] [--force] | history | rollback REV [--now]
  secret set NAME (값은 표준 입력) | list | delete NAME
  profiles [start ID | stop ID [--force] | test ID [config|connect|inference] | logs ID]
  shutdown [--force]";

type Rd = BufReader<Box<dyn AsyncRead + Unpin + Send>>;

pub(crate) struct Client {
    r: Rd,
    w: Box<dyn AsyncWrite + Unpin + Send>,
    id: i64,
    /// 응답을 기다리는 동안 도착한 알림
    queued: std::collections::VecDeque<Value>,
    /// 아직 줄이 끝나지 않은 조각. 읽다가 취소돼도 잃지 않게 밖에 둔다
    part: Vec<u8>,
    _child: Option<tokio::process::Child>,
}

pub(crate) enum CliError {
    Rpc(Value),
    Other(String),
    NotRunning,
}
pub(crate) type Res<T> = Result<T, CliError>;
impl<E: std::fmt::Display> From<E> for CliError {
    fn from(e: E) -> Self {
        CliError::Other(format!("{e:#}"))
    }
}
pub(crate) fn bad<T>(m: impl Into<String>) -> Res<T> {
    Err(CliError::Other(m.into()))
}

impl Client {
    pub(crate) async fn open(start: bool, via: Option<&str>) -> Res<Self> {
        let (r, w, child): (Box<dyn AsyncRead + Unpin + Send>, Box<dyn AsyncWrite + Unpin + Send>, _) = match via {
            Some(c) => {
                let mut ch = tokio::process::Command::new("/bin/sh")
                    .args(["-c", c])
                    .stdin(std::process::Stdio::piped())
                    .stdout(std::process::Stdio::piped())
                    .kill_on_drop(true)
                    .spawn()?;
                let (Some(o), Some(i)) = (ch.stdout.take(), ch.stdin.take()) else {
                    return bad("파이프 오류");
                };
                (Box::new(o), Box::new(i), Some(ch))
            }
            None => {
                let Some(s) = crate::daemon::connect(start).await? else {
                    return Err(CliError::NotRunning);
                };
                let (r, w) = s.into_split();
                (Box::new(r), Box::new(w), None)
            }
        };
        Ok(Self { r: BufReader::new(r), w, id: 0, queued: Default::default(), part: vec![], _child: child })
    }
    async fn read(&mut self) -> Res<Value> {
        if self.r.read_until(b'\n', &mut self.part).await? == 0 {
            return bad("연결이 끊겼습니다");
        }
        Ok(serde_json::from_slice(&std::mem::take(&mut self.part))?)
    }
    pub(crate) async fn call(&mut self, method: &str, params: Value) -> Res<Value> {
        self.id += 1;
        let l = format!("{}\n", json!({"jsonrpc": "2.0", "id": self.id, "method": method, "params": params}));
        self.w.write_all(l.as_bytes()).await?;
        self.w.flush().await?;
        loop {
            let mut v = self.read().await?;
            if v["id"] == self.id {
                return if v["error"].is_object() { Err(CliError::Rpc(v["error"].take())) } else { Ok(v["result"].take()) };
            }
            if v["method"].is_string() {
                self.queued.push_back(v);
            }
        }
    }
    pub(crate) async fn next(&mut self) -> Res<Value> {
        match self.queued.pop_front() {
            Some(v) => Ok(v),
            None => self.read().await,
        }
    }
}

pub async fn run(args: Vec<String>) -> i32 {
    exit_code(go(args).await)
}

pub(crate) fn exit_code(r: Res<()>) -> i32 {
    match r {
        Ok(()) => 0,
        Err(CliError::NotRunning) => {
            eprintln!("데몬이 실행 중이 아닙니다");
            3
        }
        Err(CliError::Rpc(e)) => {
            eprintln!("오류 [{}]: {}", e["data"]["kind"].as_str().unwrap_or("?"), e["message"].as_str().unwrap_or(""));
            for i in e["data"]["issues"].as_array().into_iter().flatten() {
                eprintln!("  {} {}: {}", i["severity"].as_str().unwrap_or(""), i["path"].as_str().unwrap_or(""), i["message"].as_str().unwrap_or(""));
            }
            if e["data"]["kind"] == "busy" {
                4
            } else {
                1
            }
        }
        Err(CliError::Other(e)) => {
            eprintln!("오류: {e}");
            1
        }
    }
}

pub(crate) fn flag(a: &mut Vec<String>, n: &str) -> bool {
    match a.iter().position(|x| x == n) {
        Some(i) => {
            a.remove(i);
            true
        }
        None => false,
    }
}
pub(crate) fn opt(a: &mut Vec<String>, n: &str) -> Res<Option<String>> {
    match a.iter().position(|x| x == n) {
        Some(i) if i + 1 < a.len() => {
            a.remove(i);
            Ok(Some(a.remove(i)))
        }
        Some(_) => bad(format!("{n} 의 값이 없습니다")),
        None => Ok(None),
    }
}

fn show(v: &Value) {
    println!("{}", serde_json::to_string_pretty(v).unwrap_or_default());
}

async fn go(mut a: Vec<String>) -> Res<()> {
    let no_start = flag(&mut a, "--no-start");
    let via = opt(&mut a, "--via")?;
    let compact = flag(&mut a, "--json");
    if a.is_empty() || a[0] == "help" || a.iter().any(|x| x == "--help" || x == "-h") {
        println!("{HELP}");
        return Ok(());
    }
    let mut c = Client::open(!no_start, via.as_deref()).await?;
    let hello = c.call("system.hello", json!({"client": "cli", "client_version": VERSION, "protocol": PROTOCOL})).await?;
    let print = |v: &Value| if compact { println!("{v}") } else { show(v) };
    let force = flag(&mut a, "--force");
    let restart = if flag(&mut a, "--now") { "now" } else { "next_start" };
    let sub = a.iter().map(String::as_str).collect::<Vec<_>>();
    let doc = |f: &str| -> Res<Value> { Ok(serde_json::from_slice(&std::fs::read(f)?)?) };
    let v = match sub.as_slice() {
        ["hello"] => hello,
        ["status"] => c.call("system.status", json!({})).await?,
        ["rpc", m] => c.call(m, json!({})).await?,
        ["rpc", m, p] => c.call(m, serde_json::from_str(p)?).await?,
        ["projects"] => c.call("project.list", json!({})).await?,
        ["projects", "create", n, p, rest @ ..] => {
            let p = std::path::absolute(p)?;
            c.call("project.create", json!({"name": n, "path": p, "create_dir": rest == ["--mkdir"]})).await?
        }
        ["projects", "delete", id] => c.call("project.delete", json!({"id": id})).await?,
        ["projects", "policy", id, p] => c.call("project.update", json!({"id": id, "approval_policy": p})).await?,
        ["threads"] => c.call("thread.list", json!({"project_id": null, "archived": null, "limit": 50, "cursor": null})).await?,
        ["threads", p] => c.call("thread.list", json!({"project_id": p, "archived": null, "limit": 50, "cursor": null})).await?,
        ["interrupt", t] => c.call("turn.interrupt", json!({"thread_id": t})).await?,
        ["config", "get"] => c.call("config.get", json!({})).await?,
        ["config", "validate", f] => c.call("config.validate", json!({"document": doc(f)?})).await?,
        ["config", "apply", f] => {
            let mut d = doc(f)?;
            // config get 의 출력을 고친 파일이면 그 revision 을 기준으로 삼는다
            let base = if d["document"].is_object() {
                let r = d["revision"].clone();
                d = d["document"].take();
                r
            } else {
                c.call("config.get", json!({})).await?["revision"].take()
            };
            c.call("config.apply", json!({"base_revision": base, "document": d, "restart": restart, "force": force})).await?
        }
        ["config", "history"] => c.call("config.history", json!({"limit": 50})).await?,
        ["config", "rollback", r] => c.call("config.rollback", json!({"revision": r.parse::<i64>()?, "restart": restart, "force": force})).await?,
        ["secret", "set", n] => {
            let n = n.to_string();
            let mut s = String::new();
            BufReader::new(tokio::io::stdin()).read_line(&mut s).await?;
            c.call("secret.set", json!({"name": n, "value": s.trim_end_matches(['\n', '\r'])})).await?
        }
        ["secret", "list"] => c.call("secret.list", json!({})).await?,
        ["secret", "delete", n] => c.call("secret.delete", json!({"name": n})).await?,
        ["profiles"] => c.call("profile.status", json!({})).await?,
        ["profiles", "start", id] => c.call("profile.start", json!({"id": id})).await?,
        ["profiles", "stop", id] => c.call("profile.stop", json!({"id": id, "force": force})).await?,
        ["profiles", "test", id, l @ ..] => c.call("profile.test", json!({"id": id, "level": l.first().unwrap_or(&"connect")})).await?,
        ["profiles", "logs", id] => {
            let v = c.call("profile.logs", json!({"id": id, "limit": 200})).await?;
            for l in v["lines"].as_array().into_iter().flatten() {
                println!("{}", l.as_str().unwrap_or(""));
            }
            return Ok(());
        }
        ["shutdown"] => c.call("system.shutdown", json!({"force": force})).await?,
        ["chat", ..] => return chat(&mut c, a[1..].to_vec(), compact).await,
        ["attach", ..] => {
            let mut a = a[1..].to_vec();
            let after = opt(&mut a, "--after")?.map(|s| s.parse::<i64>()).transpose()?.unwrap_or(0);
            let yes = flag(&mut a, "--yes");
            let [t] = a.as_slice() else {
                return bad("세션 ID 가 필요합니다");
            };
            let mut lines = BufReader::new(tokio::io::stdin()).lines();
            c.call("events.subscribe", json!({"thread_id": t, "after_seq": after})).await?;
            let idle = find_thread(&mut c, t).await?["state"] == "idle";
            let last = find_thread(&mut c, t).await?["last_seq"].as_i64().unwrap_or(0);
            if idle && last <= after {
                return Ok(());
            }
            return follow(&mut c, &mut lines, compact, yes, |e| e["type"] == "turn.completed" && (!idle || e["seq"].as_i64() >= Some(last))).await.map(|_| ());
        }
        _ => return bad(format!("알 수 없는 명령입니다\n{HELP}")),
    };
    print(&v);
    Ok(())
}

async fn find_thread(c: &mut Client, id: &str) -> Res<Value> {
    // 단건 조회 메서드가 없으므로 빈 갱신으로 현재 값을 받는다
    c.call("thread.update", json!({"id": id})).await
}

type Lines = tokio::io::Lines<BufReader<tokio::io::Stdin>>;

async fn chat(c: &mut Client, mut a: Vec<String>, raw: bool) -> Res<()> {
    let project = opt(&mut a, "--project")?;
    let thread = opt(&mut a, "--thread")?;
    let model = opt(&mut a, "--profile")?;
    let effort = opt(&mut a, "--thinking")?;
    let yes = flag(&mut a, "--yes");
    let text = a.join(" ");
    let mut proj = Value::Null;
    let thread = match thread {
        Some(t) => find_thread(c, &t).await?,
        None => {
            let p = project.unwrap_or_else(|| ".".into());
            let list = c.call("project.list", json!({})).await?;
            let full = std::fs::canonicalize(&p).ok().and_then(|x| x.to_str().map(String::from));
            let found = list["items"].as_array().into_iter().flatten().find(|x| x["id"] == *p || (full.is_some() && x["path"].as_str() == full.as_deref()));
            proj = match (found, full) {
                (Some(x), _) => x.clone(),
                (None, Some(f)) => {
                    let name = std::path::Path::new(&f).file_name().map(|s| s.to_string_lossy().into_owned()).unwrap_or_else(|| f.clone());
                    c.call("project.create", json!({"name": name, "path": f, "create_dir": false})).await?
                }
                _ => return bad("워크스페이스를 찾을 수 없습니다"),
            };
            c.call("thread.create", json!({"project_id": proj["id"], "title": null})).await?
        }
    };
    let tid = thread["id"].as_str().unwrap_or("").to_string();
    let conf = c.call("config.get", json!({})).await?;
    let cat = model
        .or(thread["profile_id"].as_str().map(String::from))
        .or(proj["default_profile_id"].as_str().map(String::from))
        .or(conf["document"]["default_profile_id"].as_str().map(String::from));
    let Some(cat) = cat else {
        return bad("--profile 이 필요합니다");
    };
    let entry = conf["document"]["profiles"].as_array().into_iter().flatten().find(|e| e["id"] == *cat || e["name"] == *cat).cloned().unwrap_or(Value::Null);
    let cat = entry["id"].as_str().map(String::from).unwrap_or(cat); // 별명으로도 고를 수 있다
    let has = |e: &str| entry["thinking"].as_array().into_iter().flatten().any(|x| *x == *e);
    let eff = effort
        .or(thread["thinking"].as_str().filter(|e| has(e)).map(String::from))
        .or(proj["default_thinking"].as_str().filter(|e| has(e)).map(String::from))
        .or(entry["default_thinking"].as_str().map(String::from))
        .unwrap_or_default();
    eprintln!("[세션 {tid} · {cat} · {eff}]");
    c.call("events.subscribe", json!({"thread_id": tid, "after_seq": thread["last_seq"]})).await?;
    let mut lines = BufReader::new(tokio::io::stdin()).lines();
    let once = !text.is_empty();
    let mut next = once.then_some(text);
    loop {
        let t = match next.take() {
            Some(t) => t,
            None => {
                eprint!("> ");
                match lines.next_line().await? {
                    Some(l) if l.trim().is_empty() => continue,
                    Some(l) => l,
                    None => return Ok(()),
                }
            }
        };
        let r = c.call("turn.start", json!({"thread_id": tid, "client_id": new_id("cli"), "text": t, "profile_id": cat, "thinking": eff})).await?;
        let turn = r["turn_id"].clone();
        let st = follow(c, &mut lines, raw, yes, |e| e["type"] == "turn.completed" && e["turn_id"] == turn).await?;
        if once {
            return if st == "completed" { Ok(()) } else { bad(format!("작업이 끝나지 않았습니다: {st}")) };
        }
    }
}

/// 이벤트를 출력하고 승인을 처리한다. Ctrl+C 는 화면만 떠나고 작업은 계속된다.
async fn follow(c: &mut Client, lines: &mut Lines, raw: bool, yes: bool, done: impl Fn(&Value) -> bool) -> Res<String> {
    let mut streamed = false;
    loop {
        let v = tokio::select! {
            v = c.next() => v?,
            _ = tokio::signal::ctrl_c() => {
                eprintln!("\n[화면을 떠납니다. 작업은 서버에서 계속됩니다]");
                return Ok("detached".into());
            }
        };
        if v["method"] != "event" {
            continue;
        }
        let e = &v["params"];
        let d = &e["data"];
        let t = d["text"].as_str().unwrap_or("");
        if raw {
            println!("{e}");
        }
        match e["type"].as_str().unwrap_or("") {
            _ if raw && e["type"] != "approval.requested" => {}
            "message.delta" => {
                print!("{t}");
                streamed = true;
            }
            "message.completed" => println!("{}", if streamed { "" } else { t }),
            "reasoning.delta" => eprint!("\x1b[2m{t}\x1b[0m"),
            "reasoning.completed" => eprintln!(),
            "turn.started" => eprintln!("» {t}"),
            "tool.started" => eprintln!("[도구] {}", d["summary"].as_str().unwrap_or("")),
            "tool.output" => eprint!("{t}"),
            "tool.completed" => {
                if let Some(x) = d["diff"].as_str() {
                    eprintln!("{x}");
                }
                eprintln!("[도구 {}] {}", if d["ok"] == true { "완료" } else { "실패" }, clip(d["output"].as_str().unwrap_or(""), 400));
            }
            "context.compacted" => eprintln!("[컨텍스트 압축 {} → {}]", d["before_tokens"], d["after_tokens"]),
            "approval.requested" => {
                let ans = if yes {
                    "approve"
                } else {
                    if let Some(x) = d["diff"].as_str() {
                        eprintln!("{x}");
                    }
                    eprint!("[승인] {} — y 허용 / a 이번 작업 동안 허용 / n 거부: ", d["summary"].as_str().unwrap_or(""));
                    let _ = std::io::stderr().flush();
                    match lines.next_line().await?.as_deref().map(str::trim) {
                        Some("y") => "approve",
                        Some("a") => "approve_for_turn",
                        _ => "deny",
                    }
                };
                match c.call("approval.respond", json!({"approval_id": d["approval_id"], "decision": ans})).await {
                    Err(CliError::Rpc(e)) if e["data"]["kind"] == "conflict" => {} // 다시 보기 또는 다른 기기에서 처리됨
                    r => {
                        r?;
                    }
                }
            }
            "turn.completed" => {
                let s = d["status"].as_str().unwrap_or("");
                eprintln!("[{s}]{}", d["error"].as_str().map(|e| format!(" {e}")).unwrap_or_default());
                streamed = false;
            }
            _ => {}
        }
        let _ = std::io::stdout().flush();
        if done(e) {
            return Ok(d["status"].as_str().unwrap_or("").to_string());
        }
    }
}
