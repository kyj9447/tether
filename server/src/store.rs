//! SQLite 저장소. 모든 쓰기는 디스크 동기화 후 돌아온다.
//! 이벤트를 보낸 뒤 전원이 끊겨 seq 가 되감기면 앱이 이벤트를 놓치므로 synchronous=FULL 을 쓴다.
use crate::util::*;
use rusqlite::{params, Connection, OptionalExtension, Row, Transaction};
use serde_json::{json, Value};
use std::path::Path;
use std::sync::{Mutex, MutexGuard};

pub struct Store {
    db: Mutex<Connection>,
}

type R<T> = rusqlite::Result<T>;

const SCHEMA: &str = r#"
CREATE TABLE IF NOT EXISTS meta(key TEXT PRIMARY KEY, value TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS config_revisions(
  revision INTEGER PRIMARY KEY, created_at INTEGER NOT NULL, summary TEXT NOT NULL, document TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS projects(
  id TEXT PRIMARY KEY, name TEXT NOT NULL, path TEXT NOT NULL UNIQUE, approval_policy TEXT NOT NULL,
  default_catalog_id TEXT, default_effort TEXT, instructions TEXT NOT NULL DEFAULT '', created_at INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS threads(
  id TEXT PRIMARY KEY, project_id TEXT NOT NULL REFERENCES projects(id) ON DELETE CASCADE,
  title TEXT NOT NULL, auto_title INTEGER NOT NULL, state TEXT NOT NULL DEFAULT 'idle',
  last_seq INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL,
  catalog_id TEXT, effort TEXT, archived INTEGER NOT NULL DEFAULT 0);
CREATE INDEX IF NOT EXISTS threads_updated ON threads(updated_at DESC, id DESC);
CREATE TABLE IF NOT EXISTS turns(
  id TEXT PRIMARY KEY, thread_id TEXT NOT NULL REFERENCES threads(id) ON DELETE CASCADE,
  client_id TEXT NOT NULL, status TEXT NOT NULL, started_at INTEGER NOT NULL, ended_at INTEGER,
  UNIQUE(thread_id, client_id));
CREATE INDEX IF NOT EXISTS turns_status ON turns(status);
CREATE TABLE IF NOT EXISTS events(
  thread_id TEXT NOT NULL REFERENCES threads(id) ON DELETE CASCADE, seq INTEGER NOT NULL,
  at INTEGER NOT NULL, turn_id TEXT, type TEXT NOT NULL, data TEXT NOT NULL,
  PRIMARY KEY(thread_id, seq)) WITHOUT ROWID;
CREATE TABLE IF NOT EXISTS history(
  id INTEGER PRIMARY KEY AUTOINCREMENT, thread_id TEXT NOT NULL REFERENCES threads(id) ON DELETE CASCADE,
  item TEXT NOT NULL, active INTEGER NOT NULL DEFAULT 1);
CREATE INDEX IF NOT EXISTS history_thread ON history(thread_id, active, id);
CREATE TABLE IF NOT EXISTS approvals(
  id TEXT PRIMARY KEY, thread_id TEXT NOT NULL REFERENCES threads(id) ON DELETE CASCADE,
  turn_id TEXT NOT NULL, decision TEXT);
CREATE TABLE IF NOT EXISTS queue(
  id INTEGER PRIMARY KEY AUTOINCREMENT, thread_id TEXT NOT NULL REFERENCES threads(id) ON DELETE CASCADE,
  client_id TEXT NOT NULL, text TEXT NOT NULL, profile_id TEXT NOT NULL, thinking TEXT NOT NULL,
  state TEXT NOT NULL DEFAULT 'queued', UNIQUE(thread_id, client_id));
CREATE TABLE IF NOT EXISTS processes(
  pid INTEGER PRIMARY KEY, start_time INTEGER NOT NULL, boot_id TEXT NOT NULL, label TEXT NOT NULL);
"#;

/// 진행 중인 작업이 끝나기를 기다리는 글
pub struct Queued {
    pub client_id: String,
    pub text: String,
    pub profile_id: String,
    pub thinking: String,
}

#[derive(Clone, Debug)]
pub struct Project {
    pub id: String,
    pub name: String,
    pub path: String,
    pub approval_policy: String,
    pub default_profile_id: Option<String>,
    pub default_thinking: Option<String>,
    pub instructions: String,
    pub created_at: i64,
    /// 워크스페이스 밖에서 명령이 쓸 수 있는 폴더
    pub write_paths: Vec<String>,
    /// 명령이 `systemctl --user` 같은 로컬 소켓을 쓸 수 있는가
    pub user_services: bool,
}

impl Project {
    fn from_row(r: &Row) -> R<Self> {
        Ok(Self {
            id: r.get(0)?,
            name: r.get(1)?,
            path: r.get(2)?,
            approval_policy: r.get(3)?,
            default_profile_id: r.get(4)?,
            default_thinking: r.get(5)?,
            instructions: r.get(6)?,
            created_at: r.get(7)?,
            write_paths: serde_json::from_str(&r.get::<_, String>(8)?).unwrap_or_default(),
            user_services: r.get(9)?,
        })
    }
}

const PROJECT_COLS: &str = "id,name,path,approval_policy,default_catalog_id,default_effort,instructions,created_at,write_paths,user_services";
const THREAD_COLS: &str = "id,project_id,title,state,last_seq,updated_at,catalog_id,effort,archived,parent_id";

fn thread_json(r: &Row) -> R<Value> {
    Ok(json!({
        "id": r.get::<_, String>(0)?, "project_id": r.get::<_, String>(1)?, "title": r.get::<_, String>(2)?,
        "state": r.get::<_, String>(3)?, "last_seq": r.get::<_, i64>(4)?, "updated_at": r.get::<_, i64>(5)?,
        "profile_id": r.get::<_, Option<String>>(6)?, "thinking": r.get::<_, Option<String>>(7)?,
        "archived": r.get::<_, bool>(8)?, "parent_id": r.get::<_, Option<String>>(9)?,
    }))
}

pub struct Event {
    pub seq: i64,
    pub at: i64,
    pub turn_id: Option<String>,
    pub kind: String,
    pub data: String,
}

impl Event {
    /// 저장된 data 를 다시 해석하지 않고 그대로 이어 붙인다.
    pub fn to_line(&self, thread_id: &str) -> String {
        format!(
            r#"{{"jsonrpc":"2.0","method":"event","params":{{"thread_id":{},"seq":{},"at":{},"turn_id":{},"type":{},"data":{}}}}}"#,
            Value::from(thread_id),
            self.seq,
            self.at,
            self.turn_id.as_deref().map(Value::from).unwrap_or(Value::Null),
            Value::from(self.kind.as_str()),
            self.data
        )
    }
}

fn insert_event(tx: &Transaction, thread: &str, turn: Option<&str>, kind: &str, data: &Value) -> R<i64> {
    let seq: i64 = tx.query_row("SELECT last_seq+1 FROM threads WHERE id=?1", [thread], |r| r.get(0))?;
    let at = now_ms();
    tx.execute("INSERT INTO events(thread_id,seq,at,turn_id,type,data) VALUES(?1,?2,?3,?4,?5,?6)", params![thread, seq, at, turn, kind, data.to_string()])?;
    if kind.ends_with(".delta") || kind == "tool.output" {
        tx.execute("UPDATE threads SET last_seq=?2 WHERE id=?1", params![thread, seq])?;
    } else {
        tx.execute("UPDATE threads SET last_seq=?2, updated_at=?3 WHERE id=?1", params![thread, seq, at])?;
    }
    Ok(seq)
}

pub enum BeginTurn {
    Existing(String),
    Started(i64),
}

pub struct ProcessRecord {
    pub pid: i32,
    pub start_time: u64,
    pub boot_id: String,
    pub label: String,
}

impl Store {
    pub fn open(path: &Path) -> R<Self> {
        let db = Connection::open(path)?;
        db.busy_timeout(std::time::Duration::from_secs(10))?;
        db.pragma_update(None, "journal_mode", "WAL")?;
        db.pragma_update(None, "synchronous", "FULL")?;
        db.pragma_update(None, "foreign_keys", "ON")?;
        let v: i64 = db.query_row("PRAGMA user_version", [], |r| r.get(0))?;
        if v > 1 {
            return Err(rusqlite::Error::InvalidParameterName(format!("더 새로운 버전의 데이터베이스입니다 (schema {v})")));
        }
        db.execute_batch(SCHEMA)?;
        // 서브에이전트의 대화는 부모에 딸린다. 이전 버전도 읽을 수 있게 열만 더한다
        if !db.prepare("SELECT 1 FROM pragma_table_info('threads') WHERE name='parent_id'")?.exists([])? {
            db.execute_batch("ALTER TABLE threads ADD COLUMN parent_id TEXT REFERENCES threads(id) ON DELETE CASCADE")?;
        }
        if !db.prepare("SELECT 1 FROM pragma_table_info('projects') WHERE name='write_paths'")?.exists([])? {
            db.execute_batch("ALTER TABLE projects ADD COLUMN write_paths TEXT NOT NULL DEFAULT '[]'")?;
        }
        if !db.prepare("SELECT 1 FROM pragma_table_info('projects') WHERE name='user_services'")?.exists([])? {
            db.execute_batch("ALTER TABLE projects ADD COLUMN user_services INTEGER NOT NULL DEFAULT 0")?;
        }
        db.execute_batch("CREATE INDEX IF NOT EXISTS threads_parent ON threads(parent_id)")?;
        db.pragma_update(None, "user_version", 1)?;
        Ok(Self { db: Mutex::new(db) })
    }

    fn lock(&self) -> MutexGuard<'_, Connection> {
        self.db.lock().unwrap_or_else(|e| e.into_inner())
    }

    pub fn server_id(&self) -> R<String> {
        let db = self.lock();
        db.execute("INSERT OR IGNORE INTO meta VALUES('server_id',?1)", [new_id("srv")])?;
        db.query_row("SELECT value FROM meta WHERE key='server_id'", [], |r| r.get(0))
    }

    // ---- 설정
    pub fn latest_config(&self) -> R<Option<(i64, String)>> {
        self.lock().query_row("SELECT revision,document FROM config_revisions ORDER BY revision DESC LIMIT 1", [], |r| Ok((r.get(0)?, r.get(1)?))).optional()
    }
    pub fn config_at(&self, rev: i64) -> R<Option<String>> {
        self.lock().query_row("SELECT document FROM config_revisions WHERE revision=?1", [rev], |r| r.get(0)).optional()
    }
    pub fn save_config(&self, summary: &str, doc: &Value) -> R<i64> {
        let db = self.lock();
        db.execute("INSERT INTO config_revisions(created_at,summary,document) VALUES(?1,?2,?3)", params![now_ms(), summary, doc.to_string()])?;
        Ok(db.last_insert_rowid())
    }
    pub fn config_history(&self, limit: i64) -> R<Vec<Value>> {
        let db = self.lock();
        let mut st = db.prepare("SELECT revision,created_at,summary FROM config_revisions ORDER BY revision DESC LIMIT ?1")?;
        let rows =
            st.query_map([limit], |r| Ok(json!({"revision": r.get::<_,i64>(0)?, "created_at": r.get::<_,i64>(1)?, "summary": r.get::<_,String>(2)?})))?;
        rows.collect()
    }

    // ---- 프로젝트
    pub fn projects(&self) -> R<Vec<Project>> {
        let db = self.lock();
        let mut st = db.prepare(&format!("SELECT {PROJECT_COLS} FROM projects ORDER BY created_at, id"))?;
        let rows = st.query_map([], Project::from_row)?;
        rows.collect()
    }
    pub fn project(&self, id: &str) -> R<Option<Project>> {
        self.lock().query_row(&format!("SELECT {PROJECT_COLS} FROM projects WHERE id=?1"), [id], Project::from_row).optional()
    }
    pub fn save_project(&self, p: &Project) -> R<()> {
        self.lock().execute(
            "INSERT INTO projects(id,name,path,approval_policy,default_catalog_id,default_effort,instructions,created_at,write_paths,user_services)
             VALUES(?1,?2,?3,?4,?5,?6,?7,?8,?9,?10)
             ON CONFLICT(id) DO UPDATE SET name=?2, approval_policy=?4, default_catalog_id=?5, default_effort=?6, instructions=?7, write_paths=?9, user_services=?10",
            params![
                p.id,
                p.name,
                p.path,
                p.approval_policy,
                p.default_profile_id,
                p.default_thinking,
                p.instructions,
                p.created_at,
                json!(p.write_paths).to_string(),
                p.user_services
            ],
        )?;
        Ok(())
    }
    /// 지운 대화 ID 를 돌려준다.
    pub fn delete_project(&self, id: &str) -> R<bool> {
        Ok(self.lock().execute("DELETE FROM projects WHERE id=?1", [id])? > 0)
    }

    // ---- 대화
    pub fn thread(&self, id: &str) -> R<Option<Value>> {
        self.lock().query_row(&format!("SELECT {THREAD_COLS} FROM threads WHERE id=?1"), [id], thread_json).optional()
    }
    pub fn last_seq(&self, id: &str) -> R<Option<i64>> {
        self.lock().query_row("SELECT last_seq FROM threads WHERE id=?1", [id], |r| r.get(0)).optional()
    }
    pub fn create_thread(&self, project: &str, title: Option<&str>, parent: Option<&str>) -> R<Value> {
        let id = new_id("th");
        self.lock().execute(
            "INSERT INTO threads(id,project_id,title,auto_title,updated_at,parent_id) VALUES(?1,?2,?3,?4,?5,?6)",
            params![id, project, title.unwrap_or("새 세션"), title.is_none(), now_ms(), parent],
        )?;
        Ok(self.thread(&id)?.unwrap_or(Value::Null))
    }
    pub fn update_thread(&self, id: &str, title: Option<&str>, archived: Option<bool>) -> R<()> {
        let db = self.lock();
        if let Some(t) = title {
            db.execute("UPDATE threads SET title=?2, auto_title=0 WHERE id=?1", params![id, t])?;
        }
        if let Some(a) = archived {
            db.execute("UPDATE threads SET archived=?2 WHERE id=?1", params![id, a])?;
        }
        Ok(())
    }
    pub fn set_thread_state(&self, id: &str, state: &str) -> R<()> {
        self.lock().execute("UPDATE threads SET state=?2 WHERE id=?1", params![id, state])?;
        Ok(())
    }
    pub fn delete_thread(&self, id: &str) -> R<()> {
        self.lock().execute("DELETE FROM threads WHERE id=?1", [id])?;
        Ok(())
    }
    pub fn threads(
        &self,
        project: Option<&str>,
        parent: Option<&str>,
        archived: Option<bool>,
        limit: usize,
        cursor: Option<(i64, String)>,
    ) -> R<(Vec<Value>, Option<String>)> {
        let db = self.lock();
        let (cu, ci) = cursor.unwrap_or((i64::MAX, String::new()));
        let mut st = db.prepare(&format!(
            "SELECT {THREAD_COLS} FROM threads WHERE (?1 IS NULL OR project_id=?1) AND (?2 IS NULL OR archived=?2)
             AND parent_id IS ?6
             AND (updated_at < ?3 OR (updated_at = ?3 AND id < ?4)) ORDER BY updated_at DESC, id DESC LIMIT ?5"
        ))?;
        let mut items: Vec<Value> = st.query_map(params![project, archived, cu, ci, limit as i64 + 1, parent], thread_json)?.collect::<R<_>>()?;
        let next = if items.len() > limit {
            items.truncate(limit);
            items.last().map(|t| format!("{}:{}", t["updated_at"], t["id"].as_str().unwrap_or("")))
        } else {
            None
        };
        Ok((items, next))
    }

    // ---- 턴
    pub fn find_turn(&self, thread: &str, client_id: &str) -> R<Option<String>> {
        self.lock().query_row("SELECT id FROM turns WHERE thread_id=?1 AND client_id=?2", [thread, client_id], |r| r.get(0)).optional()
    }
    #[allow(clippy::too_many_arguments)]
    pub fn begin_turn(&self, thread: &str, turn: &str, client_id: &str, text: &str, profile: &str, thinking: &str, history: &Value) -> R<BeginTurn> {
        let mut db = self.lock();
        let tx = db.transaction()?;
        let old: Option<String> = tx.query_row("SELECT id FROM turns WHERE thread_id=?1 AND client_id=?2", [thread, client_id], |r| r.get(0)).optional()?;
        if let Some(o) = old {
            return Ok(BeginTurn::Existing(o));
        }
        tx.execute("INSERT INTO turns(id,thread_id,client_id,status,started_at) VALUES(?1,?2,?3,'running',?4)", params![turn, thread, client_id, now_ms()])?;
        tx.execute("INSERT INTO history(thread_id,item) VALUES(?1,?2)", params![thread, history.to_string()])?;
        let first = text.lines().find(|l| !l.trim().is_empty()).unwrap_or("새 세션").trim();
        let title: String = first.chars().take(40).collect();
        tx.execute("UPDATE threads SET title=?2, auto_title=0 WHERE id=?1 AND auto_title=1", [thread, &title])?;
        tx.execute("UPDATE queue SET state='done', text='' WHERE thread_id=?1 AND client_id=?2", [thread, client_id])?;
        tx.execute("UPDATE threads SET state='running', catalog_id=?2, effort=?3, archived=0 WHERE id=?1", [thread, profile, thinking])?;
        let seq =
            insert_event(&tx, thread, Some(turn), "turn.started", &json!({"text": text, "profile_id": profile, "thinking": thinking, "client_id": client_id}))?;
        tx.commit()?;
        Ok(BeginTurn::Started(seq))
    }
    pub fn end_turn(&self, thread: &str, turn: &str, status: &str, data: &Value) -> R<i64> {
        let mut db = self.lock();
        let tx = db.transaction()?;
        let seq = insert_event(&tx, thread, Some(turn), "turn.completed", data)?;
        tx.execute("UPDATE turns SET status=?2, ended_at=?3 WHERE id=?1", params![turn, status, now_ms()])?;
        tx.execute("UPDATE threads SET state='idle' WHERE id=?1", [thread])?;
        tx.commit()?;
        Ok(seq)
    }

    // ---- 대기열. 처리한 줄도 남겨 두어 같은 client_id 가 다시 와도 두 번 실행하지 않는다.
    pub fn is_queued(&self, thread: &str, client_id: &str) -> R<bool> {
        Ok(self.lock().query_row("SELECT 1 FROM queue WHERE thread_id=?1 AND client_id=?2", [thread, client_id], |_| Ok(())).optional()?.is_some())
    }
    pub fn queue_len(&self, thread: &str) -> R<i64> {
        self.lock().query_row("SELECT COUNT(*) FROM queue WHERE thread_id=?1 AND state<>'done'", [thread], |r| r.get(0))
    }
    pub fn enqueue(&self, thread: &str, q: &Queued) -> R<i64> {
        let mut db = self.lock();
        let tx = db.transaction()?;
        tx.execute(
            "INSERT INTO queue(thread_id,client_id,text,profile_id,thinking) VALUES(?1,?2,?3,?4,?5)",
            params![thread, q.client_id, q.text, q.profile_id, q.thinking],
        )?;
        let d = json!({"client_id": q.client_id, "text": q.text, "profile_id": q.profile_id, "thinking": q.thinking});
        let seq = insert_event(&tx, thread, None, "queue.added", &d)?;
        tx.commit()?;
        Ok(seq)
    }
    /// 아직 대기 중인 글. client_id 가 없으면 다음 차례. 끼워 넣으려다 못 넣은 것이 먼저다.
    pub fn queued(&self, thread: &str, client_id: Option<&str>) -> R<Option<Queued>> {
        self.lock()
            .query_row(
                "SELECT client_id,text,profile_id,thinking FROM queue WHERE thread_id=?1 AND (?2 IS NULL OR client_id=?2) AND state<>'done' ORDER BY state='steer' DESC, id LIMIT 1",
                params![thread, client_id],
                |r| Ok(Queued { client_id: r.get(0)?, text: r.get(1)?, profile_id: r.get(2)?, thinking: r.get(3)? }),
            )
            .optional()
    }
    /// 대기 중이던 글을 진행 중인 작업에 끼워 넣도록 표시한다. 이미 처리했으면 None
    pub fn steer(&self, thread: &str, client_id: &str) -> R<Option<i64>> {
        self.queue_to(thread, client_id, "state='steer'", "state='queued'", "queue.steered")
    }
    pub fn dequeue(&self, thread: &str, client_id: &str) -> R<Option<i64>> {
        self.queue_to(thread, client_id, "state='done', text=''", "state<>'done'", "queue.removed")
    }
    fn queue_to(&self, thread: &str, client_id: &str, set: &str, when: &str, kind: &str) -> R<Option<i64>> {
        let mut db = self.lock();
        let tx = db.transaction()?;
        if tx.execute(&format!("UPDATE queue SET {set} WHERE thread_id=?1 AND client_id=?2 AND {when}"), [thread, client_id])? == 0 {
            return Ok(None);
        }
        let seq = insert_event(&tx, thread, None, kind, &json!({"client_id": client_id}))?;
        tx.commit()?;
        Ok(Some(seq))
    }
    pub fn steering(&self, thread: &str) -> R<bool> {
        Ok(self.lock().query_row("SELECT 1 FROM queue WHERE thread_id=?1 AND state='steer' LIMIT 1", [thread], |_| Ok(())).optional()?.is_some())
    }
    /// 끼워 넣을 글을 모델의 기록에 더한다. 마지막 이벤트의 seq 를 돌려준다.
    pub fn take_steers(&self, thread: &str, turn: &str, item: impl Fn(&str) -> Value) -> R<Option<i64>> {
        let mut db = self.lock();
        let tx = db.transaction()?;
        let all: Vec<(i64, String, String)> = {
            let mut st = tx.prepare("SELECT id,client_id,text FROM queue WHERE thread_id=?1 AND state='steer' ORDER BY id")?;
            let rows = st.query_map([thread], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)))?;
            rows.collect::<R<_>>()?
        };
        let mut seq = None;
        for (id, client, text) in all {
            tx.execute("INSERT INTO history(thread_id,item) VALUES(?1,?2)", params![thread, item(&text).to_string()])?;
            tx.execute("UPDATE queue SET state='done', text='' WHERE id=?1", [id])?;
            seq = Some(insert_event(&tx, thread, Some(turn), "turn.steered", &json!({"client_id": client, "text": text}))?);
        }
        tx.commit()?;
        Ok(seq)
    }

    /// 이전 데몬이 끝내지 못한 턴 (thread, turn)
    pub fn unfinished_turns(&self) -> R<Vec<(String, String)>> {
        let db = self.lock();
        let mut st = db.prepare("SELECT thread_id,id FROM turns WHERE status='running'")?;
        let rows = st.query_map([], |r| Ok((r.get(0)?, r.get(1)?)))?;
        rows.collect()
    }

    /// 작업이 끝날 때까지 끼워 넣지 못한 글은 대기열로 되돌린다
    pub fn unsteer(&self, thread: &str) -> R<()> {
        self.lock().execute("UPDATE queue SET state='queued' WHERE thread_id=?1 AND state='steer'", [thread])?;
        Ok(())
    }

    // ---- 이벤트
    pub fn append_event(&self, thread: &str, turn: Option<&str>, kind: &str, data: &Value) -> R<i64> {
        let mut db = self.lock();
        let tx = db.transaction()?;
        let seq = insert_event(&tx, thread, turn, kind, data)?;
        tx.commit()?;
        Ok(seq)
    }
    /// after 다음부터 순서대로. 큰 이벤트가 몰려도 메모리를 제한한다.
    pub fn events_after(&self, thread: &str, after: i64) -> R<Vec<Event>> {
        let db = self.lock();
        let mut st = db.prepare_cached("SELECT seq,at,turn_id,type,data FROM events WHERE thread_id=?1 AND seq>?2 ORDER BY seq LIMIT 200")?;
        let mut rows = st.query(params![thread, after])?;
        let (mut out, mut bytes) = (vec![], 0);
        while let Some(r) = rows.next()? {
            let e = Event { seq: r.get(0)?, at: r.get(1)?, turn_id: r.get(2)?, kind: r.get(3)?, data: r.get(4)? };
            bytes += e.data.len();
            out.push(e);
            if bytes > 1 << 20 {
                break;
            }
        }
        Ok(out)
    }
    pub fn turn_events(&self, thread: &str, turn: &str) -> R<Vec<(String, Value)>> {
        let db = self.lock();
        let mut st = db.prepare("SELECT type,data FROM events WHERE thread_id=?1 AND turn_id=?2 ORDER BY seq")?;
        let rows = st.query_map([thread, turn], |r| Ok((r.get::<_, String>(0)?, serde_json::from_str(&r.get::<_, String>(1)?).unwrap_or(Value::Null))))?;
        rows.collect()
    }

    // ---- 모델에 보내는 대화 기록
    pub fn history(&self, thread: &str) -> R<Vec<Value>> {
        let db = self.lock();
        let mut st = db.prepare("SELECT item FROM history WHERE thread_id=?1 AND active=1 ORDER BY id")?;
        let rows = st.query_map([thread], |r| Ok(serde_json::from_str(&r.get::<_, String>(0)?).unwrap_or(Value::Null)))?;
        rows.collect()
    }
    pub fn push_history(&self, thread: &str, item: &Value) -> R<()> {
        self.lock().execute("INSERT INTO history(thread_id,item) VALUES(?1,?2)", params![thread, item.to_string()])?;
        Ok(())
    }
    pub fn replace_history(&self, thread: &str, items: &[Value]) -> R<()> {
        let mut db = self.lock();
        let tx = db.transaction()?;
        tx.execute("UPDATE history SET active=0 WHERE thread_id=?1 AND active=1", [thread])?;
        for i in items {
            tx.execute("INSERT INTO history(thread_id,item) VALUES(?1,?2)", params![thread, i.to_string()])?;
        }
        tx.commit()
    }

    // ---- 승인
    pub fn add_approval(&self, id: &str, thread: &str, turn: &str) -> R<()> {
        self.lock().execute("INSERT INTO approvals(id,thread_id,turn_id) VALUES(?1,?2,?3)", [id, thread, turn])?;
        Ok(())
    }
    pub fn approval_exists(&self, id: &str) -> R<bool> {
        Ok(self.lock().query_row("SELECT 1 FROM approvals WHERE id=?1", [id], |_| Ok(())).optional()?.is_some())
    }
    pub fn resolve_approval(&self, id: &str, decision: &str) -> R<()> {
        self.lock().execute("UPDATE approvals SET decision=?2 WHERE id=?1", [id, decision])?;
        Ok(())
    }

    // ---- 데몬이 시작한 프로세스
    pub fn add_process(&self, p: &ProcessRecord) -> R<()> {
        self.lock().execute("INSERT OR REPLACE INTO processes VALUES(?1,?2,?3,?4)", params![p.pid, p.start_time as i64, p.boot_id, p.label])?;
        Ok(())
    }
    pub fn remove_process(&self, pid: i32) -> R<()> {
        self.lock().execute("DELETE FROM processes WHERE pid=?1", [pid])?;
        Ok(())
    }
    pub fn processes(&self) -> R<Vec<ProcessRecord>> {
        let db = self.lock();
        let mut st = db.prepare("SELECT pid,start_time,boot_id,label FROM processes")?;
        let rows = st.query_map([], |r| Ok(ProcessRecord { pid: r.get(0)?, start_time: r.get::<_, i64>(1)? as u64, boot_id: r.get(2)?, label: r.get(3)? }))?;
        rows.collect()
    }
}
