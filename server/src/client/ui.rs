//! 터미널 입출력. 입력은 별도 스레드가 받고, 그동안 나오는 출력은 입력 줄 위에 끼워 넣는다.
use rustyline::{error::ReadlineError, Config, DefaultEditor, ExternalPrinter};
use std::io::{BufRead, IsTerminal, Write};
use tokio::sync::mpsc;

pub enum In {
    Line(String),
    /// Ctrl+C
    Stop,
    /// Ctrl+D 또는 입력 끝
    End,
}

pub struct Ui {
    pub tty: bool,
    req: std::sync::mpsc::Sender<(String, String)>,
    rx: mpsc::UnboundedReceiver<In>,
    waiting: bool,
    ext: Option<Box<dyn FnMut(String) + Send>>,
    term: Option<libc::termios>,
}

impl Ui {
    pub fn new() -> Self {
        let tty = std::io::stdin().is_terminal() && std::io::stdout().is_terminal();
        let (req, req_rx) = std::sync::mpsc::channel::<(String, String)>();
        let (tx, rx) = mpsc::unbounded_channel();
        let mut term = None;
        let mut ext: Option<Box<dyn FnMut(String) + Send>> = None;
        let ed = if tty {
            let mut t = unsafe { std::mem::zeroed::<libc::termios>() };
            if unsafe { libc::tcgetattr(0, &mut t) } == 0 {
                term = Some(t);
            }
            DefaultEditor::with_config(Config::builder().auto_add_history(false).build()).ok()
        } else {
            None
        };
        match ed {
            Some(mut ed) => {
                if let Ok(mut p) = ed.create_external_printer() {
                    ext = Some(Box::new(move |s| {
                        let _ = p.print(s);
                    }));
                }
                std::thread::spawn(move || {
                    while let Ok((prompt, init)) = req_rx.recv() {
                        let r = match ed.readline_with_initial(&prompt, (&init, "")) {
                            Ok(l) => {
                                if !l.trim().is_empty() {
                                    let _ = ed.add_history_entry(&l);
                                }
                                In::Line(l)
                            }
                            Err(ReadlineError::Interrupted) => In::Stop,
                            Err(_) => In::End,
                        };
                        if tx.send(r).is_err() {
                            return;
                        }
                    }
                });
            }
            None => {
                std::thread::spawn(move || {
                    while req_rx.recv().is_ok() {
                        let mut l = String::new();
                        let r = match std::io::stdin().lock().read_line(&mut l) {
                            Ok(n) if n > 0 => In::Line(l.trim_end_matches(['\n', '\r']).into()),
                            _ => In::End,
                        };
                        if tx.send(r).is_err() {
                            return;
                        }
                    }
                });
            }
        }
        Self { tty, req, rx, waiting: false, ext, term }
    }

    /// 한 줄을 받는다. 기다리다 취소돼도 다음 호출이 같은 입력을 이어받는다.
    pub async fn ask(&mut self, prompt: &str, init: &str) -> In {
        if !self.waiting {
            self.waiting = true;
            let _ = self.req.send((prompt.into(), init.into()));
        }
        let r = self.rx.recv().await.unwrap_or(In::End);
        self.waiting = false;
        r
    }
    /// 메뉴용: 취소하면 None
    pub async fn line(&mut self, prompt: &str, init: &str) -> Option<String> {
        match self.ask(prompt, init).await {
            In::Line(l) => Some(l.trim().to_string()),
            _ => None,
        }
    }
    pub async fn yes(&mut self, q: &str) -> bool {
        matches!(self.line(&format!("{q} [y/N] "), "").await.as_deref(), Some("y" | "Y" | "yes" | "ㅛ"))
    }

    pub fn out(&mut self, s: impl AsRef<str>) {
        let s = format!("{}\n", s.as_ref());
        match &mut self.ext {
            Some(p) => p(s),
            None => {
                let mut o = std::io::stdout().lock();
                let _ = o.write_all(s.as_bytes());
                let _ = o.flush();
            }
        }
    }
    pub fn paint(&self, code: &str, s: &str) -> String {
        paint(self.tty, code, s)
    }
    pub fn head(&mut self, s: &str) {
        let s = self.paint("1", s);
        self.out(format!("\n{s}"));
    }
    pub fn dim(&mut self, s: &str) {
        let s = self.paint("2", s);
        self.out(s);
    }
}

impl Drop for Ui {
    /// 입력을 기다리던 중에 끝나도 터미널을 원래대로 돌려놓는다
    fn drop(&mut self) {
        if let Some(t) = &self.term {
            unsafe { libc::tcsetattr(0, libc::TCSANOW, t) };
            if self.waiting {
                print!("\x1b[?2004l\r\n");
                let _ = std::io::stdout().flush();
            }
        }
    }
}

pub fn paint(on: bool, code: &str, s: &str) -> String {
    if on {
        format!("\x1b[{code}m{s}\x1b[0m")
    } else {
        s.into()
    }
}

pub fn width() -> usize {
    let mut w = unsafe { std::mem::zeroed::<libc::winsize>() };
    let ok = unsafe { libc::ioctl(1, libc::TIOCGWINSZ, &mut w) } == 0;
    if ok && w.ws_col >= 20 {
        w.ws_col as usize
    } else {
        100
    }
}

/// 모델과 파일에서 온 글이 터미널을 조작하지 못하게 제어 문자를 없앤다
pub fn clean(s: &str) -> String {
    s.chars().filter(|c| *c == '\n' || *c == '\t' || !(c.is_control() || matches!(*c, '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}'))).collect()
}
/// 목록 한 줄에 넣을 글
pub fn one(s: &str, n: usize) -> String {
    let s = clean(s).split_whitespace().collect::<Vec<_>>().join(" ");
    if s.chars().count() > n {
        format!("{}…", s.chars().take(n).collect::<String>())
    } else {
        s
    }
}
