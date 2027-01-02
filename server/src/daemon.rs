//! 데몬 본체와 시작·접속.
use crate::app::App;
use crate::util::*;
use std::io::{Seek, Write};
use std::os::unix::process::CommandExt;
use std::process::Stdio;
use std::sync::Arc;
use std::time::Duration;
use tokio::net::{UnixListener, UnixStream};

pub async fn run() -> anyhow::Result<()> {
    unsafe { libc::umask(0o077) };
    let paths = Paths::from_env();
    paths.ensure()?;
    // 접속하려는 쪽이 상태를 보려고 잠금을 잠깐 쥘 수 있으므로 조금 기다려 본다
    let mut tries = 0;
    let mut lock = loop {
        match flock(&paths.lock(), false)? {
            FlockResult::Locked(f) => break f,
            FlockResult::Held if tries < 10 => tries += 1,
            FlockResult::Held => anyhow::bail!("데몬이 이미 실행 중입니다"),
        }
        tokio::time::sleep(Duration::from_millis(50)).await;
    };
    lock.set_len(0)?;
    lock.rewind()?;
    writeln!(lock, "{} {}", std::process::id(), VERSION)?;

    let app = App::open(paths.clone())?;
    crate::proc::reap_orphans(&app.store).await;
    app.recover().map_err(|e| anyhow::anyhow!(e.message))?;

    crate::sandbox::sweep(&app.paths, &app.store);

    let sock = paths.socket();
    // 잠금을 가졌으므로 남아 있는 소켓은 죽은 데몬의 것이다
    let _ = std::fs::remove_file(&sock);
    let l = UnixListener::bind(&sock).map_err(|e| anyhow::anyhow!("소켓을 열 수 없습니다 ({}): {e}", sock.display()))?;
    std::fs::set_permissions(&sock, std::os::unix::fs::PermissionsExt::from_mode(0o600))?;
    link_command(&paths);
    log(format!("데몬 시작: 버전 {VERSION}, pid {}", std::process::id()));
    // 지난번에 갑자기 끝났으면 컨테이너가 남아 있을 수 있다
    for b in app.config().cfg.backends.iter().filter(|b| b.adapter == "halogen") {
        crate::engine::reap(&app.paths, "halogen", &crate::engine::container(&app.paths, &b.id)).await;
    }
    tokio::spawn(app.clone().housekeeping());
    tokio::spawn(crate::jobs::run(app.clone(), false));
    tokio::spawn(crate::jobs::run(app.clone(), true));
    tokio::spawn(crate::update::run(app.clone()));

    use tokio::signal::unix::{signal, SignalKind};
    let (mut term, mut int, mut hup) = (signal(SignalKind::terminate())?, signal(SignalKind::interrupt())?, signal(SignalKind::hangup())?);
    let me = unsafe { libc::getuid() };
    // hello 를 보내지 않는 접속까지 센 상한. 파일 핸들이 바닥나지 않게 한다
    let doors = Arc::new(tokio::sync::Semaphore::new(256));
    loop {
        tokio::select! {
            r = l.accept() => match r {
                Ok((s, _)) => match s.peer_cred() {
                    Ok(c) if c.uid() == me => {
                        let Ok(seat) = doors.clone().try_acquire_owned() else {
                            log("접속이 너무 많아 거절했습니다");
                            continue;
                        };
                        let app = app.clone();
                        tokio::spawn(async move {
                            let _seat = seat;
                            let (r, w) = s.into_split();
                            crate::rpc::serve(app, r, w).await;
                        });
                    }
                    _ => log("다른 사용자의 접속을 거부했습니다"),
                },
                Err(e) => {
                    log(format!("접속 수락 실패: {e}"));
                    tokio::time::sleep(Duration::from_millis(100)).await;
                }
            },
            _ = term.recv() => break,
            _ = int.recv() => break,
            _ = hup.recv() => {} // 터미널이나 SSH 가 끊겨도 계속한다
            _ = app.shutdown.cancelled() => break,
        }
    }
    log("데몬을 종료합니다");
    // 새 접속을 먼저 막는다. 정리하는 동안 붙은 클라이언트가 응답 없이 기다리지 않게 한다
    let _ = std::fs::remove_file(&sock);
    drop(l);
    app.shutdown.cancel();
    drain(&app).await;
    // 종료 응답과 마지막 이벤트가 나갈 시간을 준다
    tokio::time::sleep(Duration::from_millis(100)).await;
    drop(lock);
    Ok(())
}

async fn drain(app: &Arc<App>) {
    if tokio::time::timeout(Duration::from_secs(25), app.drain()).await.is_err() {
        log("일부 작업이 제때 끝나지 않았습니다");
    }
}

/// 터미널에서 `tether` 로 부를 수 있게 한다. 같은 이름의 다른 것이 있으면 건드리지 않는다.
fn link_command(paths: &Paths) {
    let to = paths.share().join("current/tether");
    let installed = std::env::current_exe().ok().zip(std::fs::canonicalize(&to).ok()).is_some_and(|(a, b)| a == b);
    if paths.isolated || !installed {
        return;
    }
    let dir = home_dir().join(".local/bin");
    let _ = std::fs::create_dir_all(&dir);
    let _ = std::os::unix::fs::symlink(&to, dir.join("tether"));
}

/// 없으면 시작하고 접속한다. 여러 bridge 가 동시에 불러도 데몬은 하나만 뜬다.
pub async fn connect(start: bool) -> anyhow::Result<Option<UnixStream>> {
    let paths = Paths::from_env();
    if let Ok(s) = UnixStream::connect(paths.socket()).await {
        return Ok(Some(s));
    }
    if !start {
        return Ok(None);
    }
    paths.ensure()?;
    for _ in 0..600 {
        if !installing(&paths) {
            break;
        }
        tokio::time::sleep(Duration::from_millis(100)).await;
        if let Ok(s) = UnixStream::connect(paths.socket()).await {
            return Ok(Some(s));
        }
    }
    let p2 = paths.clone();
    let _guard = tokio::task::spawn_blocking(move || flock(&p2.start_lock(), true)).await??;
    if let Ok(s) = UnixStream::connect(paths.socket()).await {
        return Ok(Some(s));
    }
    // 종료 중인 데몬이 잠금을 놓을 때까지 새 데몬이 뜨지 못하므로 몇 번 다시 시도한다
    let end = tokio::time::Instant::now() + Duration::from_secs(40);
    let mut child: Option<std::process::Child> = None;
    let mut fails = 0;
    loop {
        let held = matches!(flock(&paths.lock(), false)?, FlockResult::Held);
        if !held {
            let exited = match &mut child {
                Some(c) => c.try_wait()?.is_some(),
                None => true,
            };
            if exited {
                fails += 1;
                if fails > 3 {
                    anyhow::bail!("데몬을 시작하지 못했습니다. 로그: {}", paths.log().display());
                }
                child = spawn(&paths)?;
            }
        }
        for _ in 0..20 {
            tokio::time::sleep(Duration::from_millis(50)).await;
            if let Ok(s) = UnixStream::connect(paths.socket()).await {
                return Ok(Some(s));
            }
        }
        if tokio::time::Instant::now() > end {
            anyhow::bail!("데몬이 응답하지 않습니다. 로그: {}", paths.log().display());
        }
    }
}

/// 설치 스크립트가 버전을 바꾸는 중인지. 이때 데몬을 띄우면 이전 버전이 되살아나 전환을 방해한다.
fn installing(paths: &Paths) -> bool {
    if std::env::var_os("TETHER_INSTALLING").is_some() {
        return false; // 설치 스크립트가 부른 것
    }
    let Ok(owner) = std::fs::read_to_string(paths.share().join("install.lock/owner")) else {
        return false;
    };
    let Some((pid, start)) = owner.trim().split_once(' ') else {
        return false;
    };
    let stat = std::fs::read_to_string(format!("/proc/{pid}/stat")).unwrap_or_default();
    stat.rsplit_once(") ").and_then(|(_, r)| r.split(' ').nth(19)) == Some(start)
}

fn spawn(paths: &Paths) -> anyhow::Result<Option<std::process::Child>> {
    if !paths.isolated {
        let unit = std::env::var_os("XDG_CONFIG_HOME").map(Into::into).unwrap_or_else(|| home_dir().join(".config")).join("systemd/user/tether.service");
        if unit.exists() {
            let rt = format!("/run/user/{}", unsafe { libc::getuid() });
            let mut c = std::process::Command::new("systemctl");
            c.args(["--user", "start", "tether.service"]).stdin(Stdio::null()).stdout(Stdio::null()).stderr(Stdio::null());
            if std::env::var_os("XDG_RUNTIME_DIR").is_none() {
                c.env("XDG_RUNTIME_DIR", rt);
            }
            if c.status().is_ok_and(|s| s.success()) {
                return Ok(None);
            }
        }
    }
    use std::os::unix::fs::OpenOptionsExt;
    let big = std::fs::metadata(paths.log()).is_ok_and(|m| m.len() > 5 << 20);
    if big {
        let _ = std::fs::rename(paths.log(), paths.state.join("daemon.log.1"));
    }
    let logf = std::fs::OpenOptions::new().create(true).append(true).mode(0o600).open(paths.log())?;
    let mut c = std::process::Command::new(std::env::current_exe()?);
    c.arg("daemon").current_dir(home_dir()).stdin(Stdio::null()).stdout(logf.try_clone()?).stderr(logf).env_remove("TETHER_SYSTEMD");
    // SSH 세션과 분리한다
    unsafe {
        c.pre_exec(|| if libc::setsid() < 0 { Err(std::io::Error::last_os_error()) } else { Ok(()) });
    }
    Ok(Some(c.spawn()?))
}

/// stdio 와 소켓을 그대로 잇는다. 해석하지 않으므로 앱과 데몬의 버전이 달라도 된다.
pub async fn bridge() -> anyhow::Result<()> {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    let (mut stdin, mut out) = (tokio::io::stdin(), tokio::io::stdout());
    let mut buf = vec![0u8; 65536];
    let mut chunk = vec![0u8; 65536];
    // 첫 응답이 오기 전: 막 죽거나 종료 중인 데몬에 붙었다면 새 데몬에 다시 붙어 같은 요청을 보낸다.
    // 응답이 하나도 없었으므로 처리된 요청(첫 요청은 hello)도 없다.
    let mut sent: Vec<u8> = vec![];
    let mut open = true;
    let mut tries = 0;
    let (mut r, mut w, n) = loop {
        let s = connect(true).await?.ok_or_else(|| anyhow::anyhow!("데몬에 접속할 수 없습니다"))?;
        let (mut r, mut w) = s.into_split();
        let mut alive = w.write_all(&sent).await.is_ok();
        let mut n = 0;
        while alive {
            tokio::select! {
                x = r.read(&mut buf) => {
                    n = x.unwrap_or(0);
                    break;
                }
                x = stdin.read(&mut chunk), if open => match x {
                    Ok(k) if k > 0 => {
                        sent.extend_from_slice(&chunk[..k]);
                        alive = w.write_all(&chunk[..k]).await.is_ok();
                    }
                    _ => {
                        open = false;
                        let _ = w.shutdown().await;
                    }
                },
            }
        }
        tries += 1;
        if n > 0 || !open || tries > 3 || sent.len() > 1 << 20 {
            break (r, w, n);
        }
    };
    if n == 0 {
        return Ok(());
    }
    out.write_all(&buf[..n]).await?;
    out.flush().await?;
    let up = tokio::spawn(async move {
        if open {
            let _ = tokio::io::copy(&mut stdin, &mut w).await;
        }
        // 쓰기 쪽만 닫아 남은 응답은 받는다
        drop(w);
    });
    loop {
        let n = r.read(&mut buf).await.unwrap_or(0);
        if n == 0 || out.write_all(&buf[..n]).await.is_err() || out.flush().await.is_err() {
            break;
        }
    }
    up.abort();
    Ok(())
}
