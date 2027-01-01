//! 같은 파일을 두 번 받지 않기 위한 저장소. 내용의 sha256 을 이름으로 쓴다.
//! 모델 폴더의 파일과 하드링크로 이어져 있어 디스크를 더 쓰지 않는다.
use crate::hub::{sha256, File};
use crate::jobs::Ctx;
use crate::util::*;
use std::os::unix::fs::MetadataExt;
use std::path::{Path, PathBuf};

fn own(p: &Paths) -> PathBuf {
    p.share().join("blobs")
}
/// 관리자가 만들어 두면 같은 컴퓨터의 다른 계정과도 나눠 쓴다
fn shared() -> PathBuf {
    crate::hub::env("TETHER_SHARED_BLOBS").unwrap_or_else(|| "/var/lib/tether/blobs".into()).into()
}

/// 이미 있을 만한 자리. bool 은 내용을 다시 확인해야 하는지다.
fn candidates(p: &Paths, sha: &str, size: u64) -> Vec<(PathBuf, bool)> {
    let mut v = vec![(own(p).join(sha), false), (shared().join(sha), true)];
    let home = home_dir();
    let hf = crate::hub::env("HF_HUB_CACHE")
        .map(PathBuf::from)
        .or_else(|| crate::hub::env("HF_HOME").map(|h| Path::new(&h).join("hub")))
        .unwrap_or_else(|| home.join(".cache/huggingface/hub"));
    for e in std::fs::read_dir(hf).into_iter().flatten().flatten() {
        v.push((e.path().join("blobs").join(sha), true));
    }
    for d in [home.join(".ollama/models/blobs"), "/usr/share/ollama/.ollama/models/blobs".into(), "/var/lib/ollama/.ollama/models/blobs".into()] {
        v.push((d.join(format!("sha256-{sha}")), true));
    }
    // 이 저장소가 생기기 전에 받은 모델. 크기가 같은 것만 확인해 본다
    walk(&p.share().join("models"), 4, &mut |f| v.push((f, true)));
    v.retain(|(f, _)| std::fs::metadata(f).is_ok_and(|m| m.is_file() && m.len() == size) && std::fs::File::open(f).is_ok());
    v
}
fn walk(d: &Path, depth: u32, f: &mut impl FnMut(PathBuf)) {
    for e in std::fs::read_dir(d).into_iter().flatten().flatten() {
        match e.file_type() {
            Ok(t) if t.is_dir() && depth > 0 => walk(&e.path(), depth - 1, f),
            Ok(t) if t.is_file() && e.path().extension().is_none_or(|x| x != "part") => f(e.path()),
            _ => {}
        }
    }
}

/// 이미 있는 파일을 제자리에 잇는다. 아낀 바이트 수를 돌려준다.
pub async fn reuse(p: &Paths, ctx: &Ctx, files: &[File]) -> anyhow::Result<u64> {
    let mut saved = 0;
    for f in files {
        let Some(sha) = f.sha256.as_ref().map(|s| s.to_lowercase()).filter(|s| s.len() == 64 && s.bytes().all(|b| b.is_ascii_hexdigit())) else {
            continue;
        };
        if std::fs::metadata(&f.path).is_ok_and(|m| m.len() == f.size) {
            continue;
        }
        for (src, check) in candidates(p, &sha, f.size) {
            if check {
                ctx.step(format!("이미 있는 파일 확인: {}", f.path.file_name().unwrap_or_default().to_string_lossy()));
                let (s, c) = (src.clone(), ctx.token());
                match tokio::task::spawn_blocking(move || sha256(&s, &c)).await? {
                    Ok(h) if h == sha => {}
                    _ => {
                        anyhow::ensure!(!ctx.is_cancelled(), "취소했습니다");
                        continue;
                    }
                }
            }
            if let Some(d) = f.path.parent() {
                std::fs::create_dir_all(d)?;
            }
            let real = src.canonicalize()?;
            // 다른 디스크나 다른 계정의 파일이면 링크만 걸어 둔다
            if std::fs::hard_link(&real, &f.path).is_err() && std::os::unix::fs::symlink(&real, &f.path).is_err() {
                continue;
            }
            let mut part = f.path.clone().into_os_string();
            part.push(".part");
            let _ = std::fs::remove_file(part);
            ctx.log(&format!("다시 받지 않고 재사용합니다: {}", real.display()));
            saved += f.size;
            break;
        }
    }
    Ok(saved)
}

/// 확인을 마친 파일을 저장소에 올린다. 못 올려도 쓰는 데는 지장이 없다.
pub fn keep(p: &Paths, files: &[File]) {
    for f in files {
        let Some(sha) = f.sha256.as_ref().map(|s| s.to_lowercase()) else {
            continue;
        };
        if std::fs::symlink_metadata(&f.path).is_ok_and(|m| m.is_file()) {
            for d in [own(p), shared()] {
                if d == own(p) {
                    let _ = std::fs::create_dir_all(&d);
                }
                let _ = std::fs::hard_link(&f.path, d.join(&sha));
            }
        }
    }
}

/// 어느 모델도 쓰지 않는 파일을 지운다
pub fn prune(p: &Paths) {
    for e in std::fs::read_dir(own(p)).into_iter().flatten().flatten() {
        // 공용 저장소에만 함께 걸려 있는 것은 다른 계정이 쓸 수 있으므로 내 쪽 이름만 지운다
        let in_shared =
            e.metadata().ok().zip(std::fs::metadata(shared().join(e.file_name())).ok()).is_some_and(|(a, b)| a.ino() == b.ino() && a.dev() == b.dev());
        if e.metadata().is_ok_and(|m| m.is_file() && m.nlink() <= 1 + u64::from(in_shared)) {
            let _ = std::fs::remove_file(e.path());
        }
    }
}
