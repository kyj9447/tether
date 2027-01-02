//! 서버 스스로 하는 정기 업데이트.
//! 릴리스 목록의 서명을 확인하고 파일을 받아 둔 뒤, 방해받을 작업이 없을 때 설치 스크립트에 전환을 맡긴다.
//! 데몬 확인·전환·되돌리기는 앱이 설치할 때와 같은 스크립트가 한다. 버전을 낮추지 않는다.
use crate::app::App;
use crate::util::*;
use base64::Engine;
use futures_util::StreamExt;
use serde_json::{json, Value};
use std::path::PathBuf;
use std::sync::Arc;
use std::time::Duration;
use tokio::io::AsyncWriteExt;

const URL: &str = "https://github.com/kyj9447/tether/releases/latest/download";
const PUB: &str = include_str!("../../installer/release-signing.pub");
const SCRIPT: &str = include_str!("../../installer/bootstrap.sh");
const PERIOD_S: u64 = 6 * 3600;
/// 앱이 계속 붙어 있어도 이만큼 기다렸으면 작업이 없는 틈에 바꾼다
const PATIENCE_MS: i64 = 24 * 3600 * 1000;
/// 전환했는데도 이 버전이 돌고 있다면 실패해 되돌린 것이다. 같은 버전은 이만큼 뒤에 다시 해 본다
const RETRY_MS: i64 = 24 * 3600 * 1000;

struct Release {
    version: String,
    file: String,
    sha256: String,
    size: u64,
}

fn env(k: &str) -> Option<String> {
    std::env::var(k).ok().filter(|v| !v.is_empty())
}

/// 설치 스크립트로 설치된 실행 파일일 때만 켠다. 개발 중인 빌드는 건드리지 않는다.
fn enabled(app: &App) -> bool {
    let installed = std::env::current_exe().and_then(|e| Ok(e.starts_with(app.paths.share().join("versions").canonicalize()?))).unwrap_or(false);
    installed && !app.paths.state.join("no-auto-update").exists()
}

fn set(app: &App, state: &str, version: Option<&str>, error: Option<&str>) {
    app.set_update(json!({"state": state, "version": version, "error": error, "checked_at": now_ms()}));
}

pub async fn run(app: Arc<App>) {
    if !enabled(&app) {
        set(&app, "disabled", None, None);
        return;
    }
    let period = env("TETHER_UPDATE_PERIOD_S").and_then(|v| v.parse().ok()).unwrap_or(PERIOD_S).max(1);
    let mut wait = period.min(120);
    loop {
        tokio::select! {
            _ = tokio::time::sleep(Duration::from_secs(wait)) => {}
            _ = app.update_now.notified() => {}
            _ = app.shutdown.cancelled() => return,
        }
        wait = period;
        if !enabled(&app) {
            continue;
        }
        if let Err(e) = once(&app).await {
            log(format!("업데이트 실패: {e:#}"));
            set(&app, "failed", None, Some(&format!("{e:#}")));
        }
    }
}

async fn once(app: &Arc<App>) -> anyhow::Result<()> {
    set(app, "checking", None, None);
    let base = env("TETHER_UPDATE_URL").unwrap_or_else(|| URL.into());
    let http = reqwest::Client::builder().connect_timeout(Duration::from_secs(15)).read_timeout(Duration::from_secs(60)).build()?;
    let manifest = text(&http, &format!("{base}/manifest.json")).await?;
    let sig = text(&http, &format!("{base}/manifest.json.sig")).await?;
    let Some(r) = choose(&manifest, &sig, &env("TETHER_UPDATE_PUB").unwrap_or_else(|| PUB.into()))? else {
        set(app, "current", None, None);
        return Ok(());
    };
    let mark = app.paths.state.join("update-attempt");
    let last = std::fs::read_to_string(&mark).unwrap_or_default();
    if let Some((v, at)) = last.trim().split_once(' ') {
        if v == r.version && now_ms() - at.parse::<i64>().unwrap_or(0) < RETRY_MS {
            set(app, "failed", Some(&r.version), Some("지난번 전환에 실패해 이전 버전을 유지합니다"));
            return Ok(());
        }
    }
    set(app, "downloading", Some(&r.version), None);
    let file = download(app, &http, &format!("{base}/{}", r.file), &r).await?;
    set(app, "waiting", Some(&r.version), None);
    let since = now_ms();
    // 작업 중에는 바꾸지 않는다. 앱이 붙어 있어도 미루되, 앱이 직접 요청했으면 기다리지 않는다.
    while app.active_turns() > 0 || app.jobs.active() > 0 || (app.clients() > 0 && !app.update_asked() && now_ms() - since < PATIENCE_MS) {
        tokio::select! {
            _ = tokio::time::sleep(Duration::from_secs(1)) => {}
            _ = app.shutdown.cancelled() => return Ok(()),
        }
    }
    atomic_write(&mark, format!("{} {}\n", r.version, now_ms()).as_bytes(), 0o600)?;
    set(app, "installing", Some(&r.version), None);
    log(format!("{} 버전으로 업데이트합니다", r.version));
    switch(app, &r, &file).await?;
    // 정상이면 이 데몬에 종료 신호가 온다. 설치 스크립트가 먼저 끝난 것처럼 보일 수 있어 잠깐 기다린다
    if tokio::time::timeout(Duration::from_secs(5), app.shutdown.cancelled()).await.is_ok() {
        return Ok(());
    }
    anyhow::bail!("전환하지 못했습니다. 기록: {}", app.paths.state.join("update.log").display())
}

async fn text(http: &reqwest::Client, url: &str) -> anyhow::Result<Vec<u8>> {
    let r = http.get(url).timeout(Duration::from_secs(60)).send().await?.error_for_status()?;
    let mut out = vec![];
    let mut s = r.bytes_stream();
    while let Some(b) = s.next().await {
        out.extend_from_slice(&b?);
        anyhow::ensure!(out.len() <= 1 << 20, "배포 목록이 너무 큽니다");
    }
    Ok(out)
}

/// 서명이 맞고 지금보다 높은 버전일 때만 돌려준다.
fn choose(manifest: &[u8], sig: &[u8], key: &str) -> anyhow::Result<Option<Release>> {
    let b64 = |b: &[u8]| base64::engine::general_purpose::STANDARD.decode(b.trim_ascii());
    ring::signature::UnparsedPublicKey::new(&ring::signature::ED25519, b64(key.as_bytes())?)
        .verify(manifest, &b64(sig)?)
        .map_err(|_| anyhow::anyhow!("배포 목록의 서명이 맞지 않습니다"))?;
    let m: Value = serde_json::from_slice(manifest)?;
    let version = m["version"].as_str().unwrap_or("");
    anyhow::ensure!(m["schema"] == 1, "알 수 없는 배포 목록 형식입니다");
    if !version_lt(VERSION, version) {
        return Ok(None);
    }
    let target = format!("{}-unknown-linux-musl", std::env::consts::ARCH);
    let a = m["artifacts"].as_array().into_iter().flatten().find(|a| a["target"] == target.as_str());
    let a = a.ok_or_else(|| anyhow::anyhow!("{target} 용 파일이 없습니다"))?;
    let (file, sha256, size) = (a["file"].as_str().unwrap_or(""), a["sha256"].as_str().unwrap_or(""), a["size"].as_u64().unwrap_or(0));
    anyhow::ensure!(
        !file.is_empty() && !file.contains('/') && sha256.len() == 64 && sha256.bytes().all(|b| b.is_ascii_hexdigit()) && size > 0,
        "배포 목록이 올바르지 않습니다"
    );
    Ok(Some(Release { version: version.into(), file: file.into(), sha256: sha256.to_lowercase(), size }))
}

async fn download(app: &App, http: &reqwest::Client, url: &str, r: &Release) -> anyhow::Result<PathBuf> {
    let dir = app.paths.share().join("incoming");
    std::fs::create_dir_all(&dir)?;
    let path = dir.join(format!("update-{}", &r.sha256[..12]));
    let mut f = tokio::fs::File::create(&path).await?;
    let mut hash = ring::digest::Context::new(&ring::digest::SHA256);
    let mut n = 0u64;
    let mut s = http.get(url).send().await?.error_for_status()?.bytes_stream();
    let got = loop {
        match s.next().await {
            Some(Ok(b)) => {
                n += b.len() as u64;
                if n > r.size {
                    break Err(anyhow::anyhow!("파일이 배포 목록보다 큽니다"));
                }
                hash.update(&b);
                f.write_all(&b).await?;
            }
            Some(Err(e)) => break Err(e.into()),
            None => break Ok(()),
        }
    };
    f.flush().await?;
    let sum: String = hash.finish().as_ref().iter().map(|b| format!("{b:02x}")).collect();
    let r = got.and_then(|_| if n == r.size && sum == r.sha256 { Ok(()) } else { Err(anyhow::anyhow!("받은 파일이 배포 목록과 다릅니다")) });
    if let Err(e) = r {
        let _ = std::fs::remove_file(&path);
        return Err(e);
    }
    Ok(path)
}

/// 이 데몬이 멈춰도 계속 돌 수 있게 떼어 내어 설치 스크립트를 실행한다.
async fn switch(app: &App, r: &Release, file: &std::path::Path) -> anyhow::Result<()> {
    let script = app.paths.state.join("update.sh");
    atomic_write(&script, SCRIPT.as_bytes(), 0o700)?;
    let run = r#"/bin/sh "$1" install --version "$2" --sha256 "$3" --size "$4" --file "$5" >"$6" 2>&1; rc=$?; rm -f "$5"; exit $rc"#;
    // systemd 서비스 안의 자식은 서비스를 멈출 때 함께 죽으므로 별도 유닛으로 띄운다
    let mut c = if std::env::var_os("TETHER_SYSTEMD").is_some() {
        let mut c = tokio::process::Command::new("systemd-run");
        c.args(["--user", "--quiet", "--collect", "--wait", "--unit=tether-update", "/bin/sh"]);
        c
    } else {
        let mut c = tokio::process::Command::new("/bin/sh");
        unsafe {
            c.pre_exec(|| if libc::setsid() < 0 { Err(std::io::Error::last_os_error()) } else { Ok(()) });
        }
        c
    };
    c.args(["-c", run, "tether-update"]).arg(&script).args([&r.version, &r.sha256, &r.size.to_string()]).arg(file).arg(app.paths.state.join("update.log"));
    c.current_dir(home_dir()).stdin(std::process::Stdio::null()).stdout(std::process::Stdio::null()).stderr(std::process::Stdio::null());
    let mut child = c.spawn()?;
    tokio::select! {
        x = child.wait() => { x?; }
        _ = app.shutdown.cancelled() => {}
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use ring::signature::{Ed25519KeyPair, KeyPair};

    #[test]
    fn only_signed_newer_releases() {
        let k = Ed25519KeyPair::from_seed_unchecked(&[7; 32]).unwrap();
        let b = |x: &[u8]| base64::engine::general_purpose::STANDARD.encode(x);
        let key = b(k.public_key().as_ref());
        let m = |v: &str, file: &str| {
            json!({"schema": 1, "version": v, "protocol": 1, "artifacts": [
                {"target": format!("{}-unknown-linux-musl", std::env::consts::ARCH), "file": file, "sha256": "a".repeat(64), "size": 5}]})
            .to_string()
        };
        let pick = |m: &str| choose(m.as_bytes(), b(k.sign(m.as_bytes()).as_ref()).as_bytes(), &key);
        assert_eq!(pick(&m("99.0.0", "t")).unwrap().unwrap().version, "99.0.0");
        assert!(pick(&m(VERSION, "t")).unwrap().is_none());
        assert!(pick(&m("0.0.1", "t")).unwrap().is_none());
        assert!(pick(&m("이상함", "t")).unwrap().is_none());
        assert!(pick(&m("99.0.0", "../t")).is_err());
        // 서명한 뒤 내용이 바뀌었거나 다른 키로 서명한 것
        assert!(choose(m("99.0.0", "t").as_bytes(), b(k.sign(m("98.0.0", "t").as_bytes()).as_ref()).as_bytes(), &key).is_err());
        assert!(choose(m("99.0.0", "t").as_bytes(), b(k.sign(m("99.0.0", "t").as_bytes()).as_ref()).as_bytes(), PUB).is_err());
    }
}
