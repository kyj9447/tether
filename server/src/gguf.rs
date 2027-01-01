//! GGUF 머리말에서 KV 캐시 크기 추정에 필요한 값만 읽는다.
use std::collections::HashMap;
use std::io::{self, BufReader, Read, Seek, SeekFrom};
use std::path::{Path, PathBuf};

/// `x-00001-of-00003.gguf` 면 모든 조각을 돌려준다.
pub fn parts(p: &Path) -> io::Result<Vec<PathBuf>> {
    std::fs::metadata(p)?;
    let name = p.file_name().and_then(|s| s.to_str()).unwrap_or("");
    let re = regex::Regex::new(r"^(.*)-(\d{5})-of-(\d{5})\.gguf$").expect("정규식");
    if let Some(c) = re.captures(name) {
        let n: u32 = c[3].parse().unwrap_or(1);
        if n <= 1000 {
            return Ok((1..=n).map(|i| p.with_file_name(format!("{}-{i:05}-of-{}.gguf", &c[1], &c[3]))).collect());
        }
    }
    Ok(vec![p.to_path_buf()])
}

struct Rd {
    r: BufReader<std::fs::File>,
    read: u64,
}
impl Rd {
    fn bytes<const N: usize>(&mut self) -> io::Result<[u8; N]> {
        let mut b = [0; N];
        self.r.read_exact(&mut b)?;
        self.read += N as u64;
        if self.read > 256 << 20 {
            return Err(io::ErrorKind::InvalidData.into());
        }
        Ok(b)
    }
    fn u32(&mut self) -> io::Result<u32> {
        Ok(u32::from_le_bytes(self.bytes()?))
    }
    fn u64(&mut self) -> io::Result<u64> {
        Ok(u64::from_le_bytes(self.bytes()?))
    }
    fn skip(&mut self, n: u64) -> io::Result<()> {
        if n > 1 << 30 {
            return Err(io::ErrorKind::InvalidData.into());
        }
        self.r.seek_relative(n as i64)
    }
    fn string(&mut self) -> io::Result<String> {
        let n = self.u64()?;
        if n > 1 << 16 {
            self.skip(n)?;
            return Ok(String::new());
        }
        let mut b = vec![0; n as usize];
        self.r.read_exact(&mut b)?;
        Ok(String::from_utf8_lossy(&b).into_owned())
    }
    /// 정수와 문자열만 값으로 돌려준다. 배열은 최댓값.
    fn value(&mut self, t: u32) -> io::Result<Val> {
        Ok(match t {
            0 | 1 | 7 => Val::Int(self.bytes::<1>()?[0] as u64),
            2 | 3 => Val::Int(u16::from_le_bytes(self.bytes()?) as u64),
            4 | 5 => Val::Int(self.u32()? as u64),
            6 => {
                self.u32()?;
                Val::Other
            }
            8 => Val::Str(self.string()?),
            9 => {
                let et = self.u32()?;
                let n = self.u64()?;
                if et == 9 || n > 1 << 24 {
                    return Err(io::ErrorKind::InvalidData.into());
                }
                let mut max = None;
                for _ in 0..n {
                    if let Val::Int(i) = self.value(et)? {
                        max = max.max(Some(i));
                    }
                }
                max.map(Val::Int).unwrap_or(Val::Other)
            }
            10 | 11 => Val::Int(self.u64()?),
            12 => {
                self.u64()?;
                Val::Other
            }
            _ => return Err(io::ErrorKind::InvalidData.into()),
        })
    }
}
enum Val {
    Int(u64),
    Str(String),
    Other,
}

pub struct Info {
    /// 토큰 하나가 K (또는 V) 캐시에 쓰는 원소 수. 슬라이딩 창 등을 반영하지 않은 상한이다.
    pub kv_per_token: Option<u64>,
    /// 모델이 지원하는 최대 컨텍스트
    pub context: Option<u64>,
    pub template: String,
}

/// GGUF 가 아니면 None
pub fn info(p: &Path) -> Option<Info> {
    read(p, false)
}
/// 뒤쪽에 있는 대화 양식까지 읽는다. 단어 목록을 지나야 해서 조금 느리다.
pub fn with_template(p: &Path) -> Option<Info> {
    read(p, true)
}
fn read(p: &Path, full: bool) -> Option<Info> {
    let mut f = std::fs::File::open(p).ok()?;
    f.seek(SeekFrom::Start(0)).ok()?;
    let mut r = Rd { r: BufReader::new(f), read: 0 };
    if &r.bytes::<4>().ok()? != b"GGUF" || !(2..=3).contains(&r.u32().ok()?) {
        return None;
    }
    r.u64().ok()?;
    let n = r.u64().ok()?.min(100_000);
    let (mut arch, mut ints, mut template) = (String::new(), HashMap::new(), String::new());
    for _ in 0..n {
        let k = r.string().ok()?;
        let enough = ints.len() > 4 && !arch.is_empty();
        if !full && k.starts_with("tokenizer.") && enough {
            break; // 크기 계산에 필요한 값은 토크나이저 앞에 온다
        }
        let t = r.u32().ok()?;
        let v = match r.value(t) {
            Err(_) if enough => break,
            v => v.ok()?,
        };
        match v {
            Val::Int(i) => {
                ints.insert(k, i);
            }
            Val::Str(s) if k == "general.architecture" => arch = s,
            Val::Str(s) if k == "tokenizer.chat_template" => template = s,
            _ => {}
        }
    }
    let g = |k: &str| ints.get(&format!("{arch}.{k}")).copied();
    let per_token = || {
        // 순환층이 섞인 모델은 몇 층마다 한 층만 KV 캐시를 쓴다
        let layers = g("block_count")?.div_ceil(g("full_attention_interval").unwrap_or(1).max(1));
        let heads = g("attention.head_count")?.max(1);
        let kv = g("attention.head_count_kv").unwrap_or(heads);
        let dim = g("attention.key_length").or_else(|| Some(g("embedding_length")? / heads))?;
        layers.checked_mul(kv)?.checked_mul(dim)
    };
    Some(Info { kv_per_token: per_token(), context: g("context_length"), template })
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn reads_header() {
        let mut b = b"GGUF".to_vec();
        b.extend(3u32.to_le_bytes());
        b.extend(0u64.to_le_bytes());
        b.extend(6u64.to_le_bytes());
        let mut kv = |k: &str, t: u32, v: Vec<u8>| {
            b.extend((k.len() as u64).to_le_bytes());
            b.extend(k.as_bytes());
            b.extend(t.to_le_bytes());
            b.extend(v);
        };
        let mut s = 5u64.to_le_bytes().to_vec();
        s.extend(b"llama");
        kv("general.architecture", 8, s);
        kv("llama.block_count", 4, 10u32.to_le_bytes().to_vec());
        kv("llama.embedding_length", 4, 64u32.to_le_bytes().to_vec());
        kv("llama.attention.head_count", 4, 8u32.to_le_bytes().to_vec());
        kv("llama.attention.head_count_kv", 4, 2u32.to_le_bytes().to_vec());
        kv("llama.context_length", 4, 4096u32.to_le_bytes().to_vec());
        let p = std::env::temp_dir().join(format!("{}.gguf", uuid::Uuid::new_v4()));
        std::fs::write(&p, &b).unwrap();
        let i = info(&p).unwrap();
        assert_eq!((i.kv_per_token, i.context), (Some(10 * 2 * 8), Some(4096)));
        std::fs::write(&p, &b[..40]).unwrap();
        assert!(info(&p).is_none());
        std::fs::remove_file(&p).unwrap();
    }
}
