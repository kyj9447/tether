//! Tether 서버: 로컬 모델 코딩 에이전트. 밖에서는 SSH 로, 같은 계정에서는 소켓으로 접속한다.
mod lora;
mod adapters;
mod agent;
mod app;
mod backend;
mod blobs;
mod cli;
mod client;
mod config;
mod daemon;
mod engine;
mod files;
mod gate;
mod gguf;
mod http_model;
mod hub;
mod jobs;
mod media;
mod mock;
mod model;
mod models;
mod monitor;
mod proc;
mod rpc;
mod sandbox;
mod secrets;
mod store;
mod sys;
mod tools;
mod update;
mod util;

const USAGE: &str = "사용법: tether <명령>
  daemon [--detach]   데몬 실행 (--detach: 없으면 시작하고 바로 돌아옴)
  bridge              stdio 를 데몬 소켓에 연결 (앱이 SSH 로 실행)
  open [연결]         대화형 터미널 클라이언트. 터미널에서 tether 만 쳐도 열린다
  connections [명령]  연결 프로파일 (tether connections help)
  cli <명령>          한 번씩 실행하는 명령 (tether cli help)
  version [--json]    버전";

fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let a: Vec<&str> = args.iter().map(String::as_str).collect();
    // 코어 수만큼 스레드를 만들면 사용자·컨테이너의 스레드 한도에 걸릴 수 있다.
    // 접속마다 뜨는 bridge 와 cli 는 단일 스레드로 충분하다.
    let rt = || tokio::runtime::Builder::new_current_thread().enable_all().build().expect("런타임");
    let daemon_rt = || {
        let n = std::thread::available_parallelism().map_or(4, |n| n.get()).clamp(2, 8);
        tokio::runtime::Builder::new_multi_thread().worker_threads(n).max_blocking_threads(32).enable_all().build().expect("런타임")
    };
    let code = match a.as_slice() {
        ["version", "--json"] => {
            println!(r#"{{"version":"{}","protocol":{},"target":"{}-unknown-linux-musl"}}"#, util::VERSION, util::PROTOCOL, std::env::consts::ARCH);
            0
        }
        ["version"] => {
            println!("tether {}", util::VERSION);
            0
        }
        ["daemon"] => finish(daemon_rt().block_on(daemon::run())),
        ["daemon", "--detach"] => finish(rt().block_on(async { daemon::connect(true).await.map(|_| ()) })),
        ["bridge"] => {
            let r = rt();
            let x = r.block_on(daemon::bridge());
            // stdin 을 읽는 스레드가 남아 있어도 바로 끝낸다
            r.shutdown_background();
            finish(x)
        }
        ["open", rest @ ..] if rest.len() < 2 && rest.iter().all(|x| !x.starts_with('-')) => open(rt(), rest.first().copied()),
        [] if std::io::IsTerminal::is_terminal(&std::io::stdin()) && std::io::IsTerminal::is_terminal(&std::io::stdout()) => open(rt(), None),
        ["connections", ..] => cli::exit_code(client::connections::command(args[1..].to_vec())),
        ["cli", ..] => {
            let r = rt();
            let x = r.block_on(cli::run(args[1..].to_vec()));
            r.shutdown_background();
            x
        }
        _ => {
            eprintln!("{USAGE}");
            2
        }
    };
    std::process::exit(code);
}

fn open(r: tokio::runtime::Runtime, name: Option<&str>) -> i32 {
    let x = r.block_on(client::run(name));
    r.shutdown_background();
    cli::exit_code(x)
}

fn finish(r: anyhow::Result<()>) -> i32 {
    match r {
        Ok(()) => 0,
        Err(e) => {
            eprintln!("tether: {e:#}");
            1
        }
    }
}
