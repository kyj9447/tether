//! 도구가 실행하는 명령의 쓰기 제한. 커널의 Landlock 과 seccomp 만 쓰므로 root 권한이나 설치가 필요 없다.
//! 정해 준 폴더 밖에는 쓰지 못하고, 자식 프로세스도 벗어날 수 없다. 읽기와 인터넷은 막지 않는다.
//! 막을 수 없는 커널에서는 조용히 풀지 않고 실행을 거부한다.
use crate::util::*;
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd};
use std::os::unix::ffi::OsStrExt;
use std::os::unix::fs::DirBuilderExt;
use std::path::{Path, PathBuf};

// linux/landlock.h
const WRITE_FILE: u64 = 1 << 1;
const TRUNCATE: u64 = 1 << 14;
/// 지우기, 만들기, 옮기기 (REMOVE_DIR 부터 REFER 까지)
const CHANGE_DIR: u64 = ((1 << 14) - 1) & !((1 << 4) - 1);
const ALL: u64 = WRITE_FILE | TRUNCATE | CHANGE_DIR;
/// 파일 비우기(truncate)까지 막을 수 있는 첫 버전 (커널 6.2)
const MIN_ABI: i64 = 3;

/// 명령에 꼭 필요한 장치. 저장되는 곳이 아니다.
const DEVICES: [&str; 12] = [
    "/dev/null",
    "/dev/zero",
    "/dev/full",
    "/dev/random",
    "/dev/urandom",
    "/dev/tty",
    "/dev/ptmx",
    "/dev/pts",
    "/dev/dri",
    "/dev/kfd",
    "/dev/accel",
    "/dev/nvidia-caps",
];

#[repr(C, packed)]
struct PathBeneath {
    allowed: u64,
    fd: i32,
}

pub const UNSUPPORTED: &str = "이 서버의 커널은 워크스페이스 밖 쓰기를 막을 수 없어 명령을 실행하지 않습니다 (Linux 6.2 이상과 Landlock 필요)";

fn supported() -> bool {
    static S: std::sync::OnceLock<bool> = std::sync::OnceLock::new();
    // 시험에서 막을 수 없는 커널을 흉내 낸다
    let off = || crate::adapters::testing() && std::env::var_os("TETHER_TEST_NO_LANDLOCK").is_some();
    *S.get_or_init(|| !off() && unsafe { libc::syscall(libc::SYS_landlock_create_ruleset, 0usize, 0usize, 1u32) } as i64 >= MIN_ABI)
}
/// 상태 화면에 보여 줄 경고
pub fn warning() -> Option<String> {
    (!supported()).then(|| UNSUPPORTED.to_string())
}

/// 명령 하나가 쓸 수 있는 곳
pub struct Sandbox {
    pub root: PathBuf,
    /// 사용자가 더한 폴더
    pub extra: Vec<PathBuf>,
    pub tmp: PathBuf,
    pub cache: PathBuf,
    /// 사용자가 켠 `systemctl --user` 접근. 켜면 제한 밖에 실행을 시킬 수 있으므로 쓰기 차단을 보장하지 못한다
    pub services: bool,
}

/// 명령이 함께 쓰는 캐시와 세션별 임시 폴더가 있는 곳
fn base(p: &Paths) -> PathBuf {
    if p.isolated {
        p.state.with_file_name("cache")
    } else {
        home_dir().join(".cache/tether")
    }
}
pub fn temp(p: &Paths, thread: &str) -> PathBuf {
    base(p).join("tmp").join(thread)
}

impl Sandbox {
    pub fn new(p: &Paths, root: &Path, thread: &str, extra: &[String], services: bool) -> Result<Self, String> {
        check(p, root)?;
        let real = |p: &Path| p.canonicalize().map_err(|e| format!("폴더를 열 수 없습니다 ({}): {e}", p.display()));
        let (tmp, cache) = (temp(p, thread), base(p).join("tools"));
        for d in [&tmp, &cache] {
            std::fs::DirBuilder::new().recursive(true).mode(0o700).create(d).map_err(|e| format!("폴더를 만들 수 없습니다 ({}): {e}", d.display()))?;
        }
        // 없어진 폴더는 건너뛴다. 등록한 뒤 링크로 바뀌었을 수 있으므로 매번 다시 확인한다
        let extra = extra.iter().filter_map(|e| Path::new(e).canonicalize().ok()).filter(|e| check(p, e).is_ok()).collect();
        Ok(Self { root: real(root)?, extra, tmp: real(&tmp)?, cache: real(&cache)?, services })
    }

    pub fn apply(&self, c: &mut tokio::process::Command) -> Result<(), String> {
        let at = |s: &str| self.cache.join(s);
        c.env("TMPDIR", &self.tmp).env("XDG_CACHE_HOME", &self.cache);
        // 홈 폴더에 받아 두는 도구들. 사용자의 설정 파일은 그대로 읽는다
        for (k, d) in [
            ("PIP_CACHE_DIR", "pip"),
            ("UV_CACHE_DIR", "uv"),
            ("npm_config_cache", "npm"),
            ("YARN_CACHE_FOLDER", "yarn"),
            ("CARGO_HOME", "cargo"),
            ("GOCACHE", "go-build"),
            ("GOMODCACHE", "go-mod"),
            ("GRADLE_USER_HOME", "gradle"),
        ] {
            c.env(k, at(d));
        }
        let mut w: Vec<&Path> = vec![&self.root, &self.tmp, &self.cache];
        w.extend(self.extra.iter().map(PathBuf::as_path));
        let units = home_dir().join(".config/systemd/user");
        if self.services {
            // 데몬이 로그인 세션 밖에서 떴으면 사용자 systemd 의 위치를 모른다
            let run = PathBuf::from(format!("/run/user/{}", unsafe { libc::getuid() }));
            if std::env::var_os("XDG_RUNTIME_DIR").is_none() && run.is_dir() {
                c.env("XDG_RUNTIME_DIR", &run);
            }
            std::fs::create_dir_all(&units).map_err(|e| format!("폴더를 만들 수 없습니다 ({}): {e}", units.display()))?;
            w.push(&units);
        } else {
            // 연결할 수 없는 소켓을 찾다가 헷갈리는 오류를 내지 않게 한다
            for k in ["DBUS_SESSION_BUS_ADDRESS", "XDG_RUNTIME_DIR", "SSH_AUTH_SOCK"] {
                c.env_remove(k);
            }
        }
        confine(c, &w, self.services)
    }
}

/// 지워진 세션의 임시 폴더를 치운다
pub fn sweep(p: &Paths, store: &crate::store::Store) {
    for e in std::fs::read_dir(base(p).join("tmp")).into_iter().flatten().flatten() {
        if store.thread(&e.file_name().to_string_lossy()).is_ok_and(|t| t.is_none()) {
            let _ = std::fs::remove_dir_all(e.path());
        }
    }
}

/// 여기에 쓸 수 있으면 제한을 벗어날 수 있다: Tether 자신, SSH 키, 로그인할 때 실행되는 것
fn protected(p: &Paths) -> Vec<PathBuf> {
    let h = home_dir();
    let mut v = vec![p.state.clone(), p.share()];
    for x in [".ssh", ".config/systemd", ".config/autostart", ".local/bin", ".profile", ".bashrc", ".bash_profile"] {
        v.push(h.join(x));
    }
    v.into_iter().map(|x| x.canonicalize().unwrap_or(x)).collect()
}

/// 쓰기를 허용해도 되는 폴더인가
pub fn check(p: &Paths, dir: &Path) -> Result<(), String> {
    let d = dir.canonicalize().map_err(|_| "폴더를 찾을 수 없습니다".to_string())?;
    match protected(p).iter().find(|x| x.starts_with(&d) || d.starts_with(x)) {
        Some(x) => Err(format!("쓰기를 허용하기에 너무 넓거나 보호된 폴더입니다. 더 안쪽 폴더를 고르세요 (보호: {})", x.display())),
        None => Ok(()),
    }
}

/// 이 명령이 writable 밖에는 쓰지 못하게 한다. sockets 이면 유닉스 소켓은 열어 둔다
pub fn confine(c: &mut tokio::process::Command, writable: &[&Path], sockets: bool) -> Result<(), String> {
    if !supported() {
        return Err(UNSUPPORTED.into());
    }
    let os = |w: &str| format!("쓰기 제한을 준비하지 못해 명령을 실행하지 않습니다 ({w}): {}", std::io::Error::last_os_error());
    let handled = ALL;
    let fd = unsafe { libc::syscall(libc::SYS_landlock_create_ruleset, &handled as *const u64, 8usize, 0u32) };
    if fd < 0 {
        return Err(os("ruleset"));
    }
    let set = unsafe { OwnedFd::from_raw_fd(fd as i32) };
    let allow = |p: &Path, rights: u64| -> Result<(), String> {
        // musl 용 std 는 O_PATH 를 걸러 내 장치를 실제로 열어 버리므로 직접 연다
        let name = std::ffi::CString::new(p.as_os_str().as_bytes()).map_err(|e| e.to_string())?;
        let fd = unsafe { libc::open(name.as_ptr(), libc::O_PATH | libc::O_CLOEXEC) };
        if fd < 0 {
            return Err(os(&p.to_string_lossy()));
        }
        let f = unsafe { OwnedFd::from_raw_fd(fd) };
        let a = PathBeneath { allowed: rights, fd: f.as_raw_fd() };
        match unsafe { libc::syscall(libc::SYS_landlock_add_rule, set.as_raw_fd(), 1u32, &a as *const PathBeneath, 0u32) } {
            0 => Ok(()),
            _ => Err(os(&p.to_string_lossy())),
        }
    };
    for p in writable {
        allow(p, ALL)?;
    }
    for d in DEVICES.iter().map(PathBuf::from).chain(nvidia()).filter(|d| d.exists()) {
        allow(&d, WRITE_FILE | TRUNCATE)?;
    }
    if Path::new("/dev/shm").is_dir() {
        allow(Path::new("/dev/shm"), ALL)?; // 프로세스끼리 쓰는 공유 메모리
    }
    let filter = if sockets { vec![] } else { filter() };
    unsafe {
        // fork 뒤에는 미리 만든 것만 쓴다 (메모리 할당 금지)
        c.pre_exec(move || {
            let prog = libc::sock_fprog { len: filter.len() as u16, filter: filter.as_ptr() as *mut _ };
            let ok = libc::prctl(libc::PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) == 0
                && libc::syscall(libc::SYS_landlock_restrict_self, set.as_raw_fd(), 0u32) == 0
                && (sockets || libc::prctl(libc::PR_SET_SECCOMP, 2, &prog as *const libc::sock_fprog) == 0);
            if ok {
                Ok(())
            } else {
                Err(std::io::Error::last_os_error())
            }
        });
    }
    Ok(())
}

fn nvidia() -> Vec<PathBuf> {
    let rd = std::fs::read_dir("/dev").into_iter().flatten().flatten();
    rd.filter(|e| e.file_name().to_string_lossy().starts_with("nvidia") && e.file_type().is_ok_and(|t| !t.is_dir())).map(|e| e.path()).collect()
}

/// 제한 밖의 프로그램(systemd, Tether 데몬, docker 등)에 대신 시키지 못하게 유닉스 소켓을 막는다.
/// io_uring 은 이 검사를 거치지 않고 소켓을 열 수 있어 함께 막는다. 짝으로 만드는 소켓(stream)은 허용한다.
fn filter() -> Vec<libc::sock_filter> {
    #[cfg(target_arch = "x86_64")]
    const ARCH: u32 = 0xc000_003e;
    #[cfg(target_arch = "aarch64")]
    const ARCH: u32 = 0xc000_00b7;
    const KILL: u32 = 0x8000_0000;
    const ERR: u32 = 0x0005_0000;
    const ALLOW: u32 = 0x7fff_0000;
    let op = |code: u32, jt: u8, jf: u8, k: u32| libc::sock_filter { code: code as u16, jt, jf, k };
    let load = |off: u32| op(0x20, 0, 0, off); // seccomp_data: nr 0, arch 4, args[i] 16+8i
    let eq = |k: u32, jt: u8, jf: u8| op(0x15, jt, jf, k);
    let ret = |k: u32| op(0x06, 0, 0, k);
    let unix = libc::AF_UNIX as u32;
    vec![
        load(4),
        eq(ARCH, 1, 0),
        ret(KILL), // 다른 호출 규약(32비트)으로 검사를 피하지 못하게 한다
        load(0),
        op(0x35, 0, 1, 0x4000_0000), // x32
        ret(ERR | libc::ENOSYS as u32),
        eq(libc::SYS_io_uring_setup as u32, 0, 1),
        ret(ERR | libc::ENOSYS as u32),
        eq(libc::SYS_socket as u32, 0, 3),
        load(16),
        eq(unix, 7, 0),
        ret(ALLOW),
        eq(libc::SYS_socketpair as u32, 0, 6),
        load(16),
        eq(unix, 0, 4),
        load(24),
        op(0x54, 0, 0, 0xf), // type & 0xf
        eq(libc::SOCK_DGRAM as u32, 0, 1),
        ret(ERR | libc::EACCES as u32),
        ret(ALLOW),
    ]
}
