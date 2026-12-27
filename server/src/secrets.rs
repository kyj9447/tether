//! 비밀값. 0600 파일에만 저장하고 값은 API·로그·이벤트로 내보내지 않는다.
use crate::util::*;
use std::collections::{BTreeMap, HashSet};
use std::path::PathBuf;
use std::sync::RwLock;

pub struct Secrets {
    path: PathBuf,
    map: RwLock<BTreeMap<String, String>>,
}

impl Secrets {
    pub fn load(path: PathBuf) -> anyhow::Result<Self> {
        let map = match std::fs::read(&path) {
            // 해석 오류 문구에 내용이 섞이지 않게 원인은 싣지 않는다
            Ok(b) => serde_json::from_slice(&b).map_err(|_| anyhow::anyhow!("secrets.json 이 손상됐습니다"))?,
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => BTreeMap::new(),
            Err(e) => return Err(e.into()),
        };
        Ok(Self { path, map: RwLock::new(map) })
    }
    pub fn names(&self) -> Vec<String> {
        self.map.read().unwrap_or_else(|e| e.into_inner()).keys().cloned().collect()
    }
    pub fn name_set(&self) -> HashSet<String> {
        self.names().into_iter().collect()
    }
    pub fn get(&self, name: &str) -> Option<String> {
        self.map.read().unwrap_or_else(|e| e.into_inner()).get(name).cloned()
    }
    fn update(&self, f: impl FnOnce(&mut BTreeMap<String, String>)) -> RpcResult<()> {
        let mut m = self.map.write().unwrap_or_else(|e| e.into_inner());
        let mut next = m.clone();
        f(&mut next);
        let b = serde_json::to_vec(&next).map_err(|_| RpcError::internal("비밀값을 저장할 수 없습니다"))?;
        atomic_write(&self.path, &b, 0o600).map_err(|_| RpcError::internal("비밀값을 저장할 수 없습니다"))?;
        *m = next;
        Ok(())
    }
    pub fn set(&self, name: &str, value: &str) -> RpcResult<()> {
        let ok = !name.is_empty() && name.len() <= 64 && name.bytes().all(|b| b.is_ascii_alphanumeric() || b"._-".contains(&b));
        if !ok {
            return Err(RpcError::invalid("비밀값 이름은 영문·숫자·점·밑줄·하이픈만 쓸 수 있습니다 (64자 이하)"));
        }
        // HTTP 헤더에 넣을 수 있는 값만 받는다
        if value.is_empty() || value.len() > 8192 || !value.bytes().all(|b| (0x21..0x7f).contains(&b)) {
            return Err(RpcError::invalid("비밀값은 공백 없는 ASCII 문자여야 합니다"));
        }
        self.update(|m| {
            m.insert(name.into(), value.into());
        })
    }
    pub fn delete(&self, name: &str) -> RpcResult<()> {
        if self.get(name).is_none() {
            return Err(RpcError::not_found("비밀값이 없습니다"));
        }
        self.update(|m| {
            m.remove(name);
        })
    }
    /// 외부에서 온 문자열에 비밀값이 들어 있으면 가린다
    pub fn redact(&self, s: &str) -> String {
        let mut out = s.to_string();
        for v in self.map.read().unwrap_or_else(|e| e.into_inner()).values() {
            if v.len() >= 4 && out.contains(v.as_str()) {
                out = out.replace(v.as_str(), "[비밀값]");
            }
        }
        out
    }
}
