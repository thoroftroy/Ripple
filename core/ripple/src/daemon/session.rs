//! Persistent terminal sessions. The daemon owns each session's pseudo-terminal, so programs keep
//! running when every window and phone disconnects. A screen model (vt100) remembers what the
//! terminal shows, so anyone attaching later gets the current screen plus recent history.

use anyhow::{Context, Result};
use bytes::Bytes;
use serde_json::{Value, json};
use std::num::NonZeroU16;
use std::os::fd::{AsRawFd, OwnedFd};
use std::os::unix::process::CommandExt;
use std::os::unix::process::ExitStatusExt;
use std::process::{Command, Stdio};
use std::sync::{Arc, Mutex};
use tokio::io::unix::AsyncFd;
use tokio::sync::{broadcast, watch};

pub const HISTORY_LINES: usize = 3000;

#[derive(Default)]
pub struct Cb {
    bell: bool,
    title: Option<String>,
    notes: Vec<String>,
}

impl vt100::Callbacks for Cb {
    fn audible_bell(&mut self, _: &mut vt100::Screen) {
        self.bell = true;
    }
    fn set_window_title(&mut self, _: &mut vt100::Screen, title: &[u8]) {
        self.title = Some(String::from_utf8_lossy(title).to_string());
    }
    fn unhandled_osc(&mut self, _: &mut vt100::Screen, params: &[&[u8]]) {
        let s = |b: &[u8]| String::from_utf8_lossy(b).to_string();
        match params {
            // OSC 9 ; text  (iTerm2-style notification). OSC 9;4 is a progress report, not a message.
            [b"9", rest @ ..] if !rest.is_empty() && rest[0] != b"4" => {
                self.notes.push(rest.iter().map(|p| s(p)).collect::<Vec<_>>().join(";"))
            }
            // OSC 777 ; notify ; title ; body
            [b"777", b"notify", rest @ ..] => self.notes.push(rest.iter().map(|p| s(p)).collect::<Vec<_>>().join(": ")),
            _ => {}
        }
    }
}

struct Inner {
    parser: vt100::Parser<Cb>,
    cols: u16,
    rows: u16,
    title: String,
    last_output: std::time::Instant,
    busy_since: Option<std::time::Instant>,
    quiet_reported: bool,
    last_attention: Option<std::time::Instant>,
    /// Last output that was the program working on its own (not echoing typing or redrawing after a resize).
    last_work: std::time::Instant,
    /// Output until this moment is a reaction to typing or a resize, so it is not "work".
    reactive_until: std::time::Instant,
    /// A command was entered (or the session was started with one) since the last "finished" alert.
    entered: bool,
    /// When a person last pressed a key here, and last did anything at all (also scrolling or moving the mouse), on any window or phone.
    last_key: Option<std::time::Instant>,
    last_touch: Option<std::time::Instant>,
}

/// What an attached window or phone receives, in order.
#[derive(Clone, Debug)]
pub enum Out {
    Data(Bytes),
    /// The terminal's size changed: everything after this is drawn for (columns, rows).
    Size(u16, u16),
}

/// One attached window or phone, for deciding whose size the terminal has.
struct Client {
    id: u64,
    /// A window on this computer (not a phone).
    local: bool,
    size: (u16, u16),
    /// When it was last used, counting up. 0: only looking on, such as the tab a desktop window opens by itself for a session started on a phone.
    used: u64,
    /// The phone chose to see the terminal at the computer's size (more text, smaller), so it never decides the size, not even by typing.
    follow: bool,
}

pub struct Session {
    clients: Mutex<Vec<Client>>,
    /// The size of the computer's window, kept for phones that want to see it that way while no window is open.
    desk: Mutex<(u16, u16)>,
    uses: std::sync::atomic::AtomicU64,
    /// Held while output is read and passed on, so a handover to a new version never loses any of it.
    gate: Mutex<()>,
    pub id: u32,
    pub name: Mutex<String>,
    pub created: u64,
    pub pid: i32,
    pub command: Option<String>,
    master: Arc<AsyncFd<OwnedFd>>,
    inner: Mutex<Inner>,
    write_lock: tokio::sync::Mutex<()>,
    tx: broadcast::Sender<Out>,
    pub ended: watch::Sender<Option<i32>>,
    events: broadcast::Sender<Value>,
}

/// True if this is only what a terminal sends by itself: answers to a program's questions, or news that its window gained or lost focus.
/// Every attached window answers, also the ones nobody is at, so this says nothing about who is using the terminal.
pub fn automatic(mut d: &[u8]) -> bool {
    if d.is_empty() { return false; }
    while !d.is_empty() {
        let n = match d {
            [0x1b, b'[', rest @ ..] => {
                let Some(end) = rest.iter().position(|b| (0x40..=0x7e).contains(b)) else { return false };
                let (args, last) = (&rest[..end], rest[end]);
                let private = matches!(args.first(), Some(b'?' | b'>' | b'='));
                let known = match last {
                    b'c' | b'u' => private,
                    b'n' | b't' => !args.is_empty(),
                    b'R' => args.contains(&b';'),  // also what Shift+F3 sends, which is harmless here
                    b'y' => args.ends_with(b"$"),
                    b'I' | b'O' => args.is_empty(),
                    _ => false,
                };
                if !known { return false; }
                end + 3
            }
            // Text answers (colours, names), up to their end mark.
            [0x1b, b']' | b'P', rest @ ..] => {
                let bel = rest.iter().position(|b| *b == 7).map(|p| p + 1);
                let st = rest.windows(2).position(|w| w == b"\x1b\\").map(|p| p + 2);
                match (bel, st) { (Some(a), Some(b)) => a.min(b) + 2, (Some(a), None) | (None, Some(a)) => a + 2, _ => return false }
            }
            _ => return false,
        };
        d = &d[n..];
    }
    true
}

/// True if this is only the mouse (moving, clicking, scrolling): reports a program asked for, sent as ESC [ < ... M or m, or ESC [ M and three bytes.
fn only_mouse(mut d: &[u8]) -> bool {
    if d.is_empty() { return false; }
    while !d.is_empty() {
        let n = match d {
            [0x1b, b'[', b'<', rest @ ..] => match rest.iter().position(|b| matches!(b, b'M' | b'm')) {
                Some(p) if rest[..p].iter().all(|b| b.is_ascii_digit() || *b == b';') => p + 4,
                _ => return false,
            },
            [0x1b, b'[', b'M', _, _, _, ..] => 6,
            _ => return false,
        };
        d = &d[n..];
    }
    true
}

/// Whether the box at the bottom where Claude is typed to holds text that hasn't been sent. Its suggestions are drawn dim or in the grey of
/// the prompt sign, and don't count. None when there is no such box on the screen.
pub fn unsent(screen: &vt100::Screen) -> Option<bool> {
    let (rows, cols) = screen.size();
    let (rows, cols) = (rows.get(), cols.get());
    let at = |r: u16, c: u16| screen.cell(r, c).map(|x| x.contents()).unwrap_or("");
    let rule = |r: u16| (0..cols).filter(|&c| at(r, c) == "─").count() >= 5;
    // OpenCode: a bar on the left, the words, then a line with the agent and model, and a row that starts with ╹.
    if let Some((foot, bar)) = (0..rows).rev().find_map(|r| (0..cols).find(|&c| !at(r, c).trim().is_empty()).filter(|&c| at(r, c) == "╹").map(|c| (r, c))) {
        let top = (0..foot).rev().find(|&r| at(r, bar) != "┃").map_or(0, |r| r + 1);
        let rows: Vec<String> = (top..foot).map(|r| (bar + 1..cols).map(|c| { let x = at(r, c); if x.is_empty() { " " } else { x } }).collect::<String>().trim().to_string()).collect();
        let words = rows.iter().rposition(|l| !l.is_empty()).map_or(&rows[..0], |last| &rows[..last]);
        return Some(words.iter().any(|l| !l.is_empty() && !l.starts_with("Ask anything")));
    }
    let end = (0..rows).rev().find(|&r| rule(r))?;
    let top = (0..end).rev().find(|&r| rule(r)).map_or(0, |r| r + 1);
    // A message of several lines has the sign on its first line only.
    let (first, sign) = (top..end).find_map(|r| (0..cols.min(4)).find(|&c| matches!(at(r, c), "❯" | ">" | "!")).map(|c| (r, c)))?;
    let grey = screen.cell(first, sign).map(|c| c.fgcolor()).filter(|c| *c != vt100::Color::Default);
    if at(first, sign) == "!" { return Some(true); }
    for r in first..end {
        for c in 0..cols {
            if r == first && c <= sign { continue; }
            let Some(cell) = screen.cell(r, c) else { continue };
            if cell.contents().trim_matches(|x: char| x.is_whitespace() || x == '\u{a0}').is_empty() || cell.dim() { continue; }
            // The first letter of a suggestion is drawn under a block cursor.
            if cell.inverse() && screen.cell(r, c + 1).is_none_or(|n| n.dim() || !n.has_contents()) { continue; }
            if grey.is_some() && Some(cell.fgcolor()) == grey { continue; }
            return Some(true);
        }
    }
    Some(false)
}

fn nz(v: u16) -> NonZeroU16 {
    NonZeroU16::new(v.max(1)).unwrap()
}

pub struct Spawn {
    pub name: String,
    pub cwd: Option<String>,
    pub command: Option<String>,
    pub shell: String,
    pub cols: u16,
    pub rows: u16,
    pub env: Vec<(String, String)>,
    /// When it was first opened; a session brought back after a restart keeps that, so it can still be told apart from a new one.
    pub created: Option<u64>,
}

impl Session {
    pub fn spawn(id: u32, s: Spawn, events: broadcast::Sender<Value>) -> Result<Arc<Session>> {
        let ws = nix::pty::Winsize { ws_row: s.rows.max(2), ws_col: s.cols.max(10), ws_xpixel: 0, ws_ypixel: 0 };
        let pty = nix::pty::openpty(Some(&ws), None).context("couldn't open a terminal")?;
        let home = std::env::var("HOME").unwrap_or_else(|_| "/".into());
        let cwd = s.cwd.clone().filter(|c| std::path::Path::new(c).is_dir()).unwrap_or(home);
        let shell_name = std::path::Path::new(&s.shell).file_name().map(|n| n.to_string_lossy().to_string()).unwrap_or_else(|| "sh".into());
        let mut cmd = Command::new(&s.shell);
        match &s.command {
            Some(c) => {
                cmd.arg("-l").arg("-c").arg(c);
            }
            None => {
                cmd.arg0(format!("-{shell_name}"));
            }
        }
        for (k, v) in &s.env {
            cmd.env(k, v);
        }
        cmd.current_dir(&cwd)
            .env("TERM", "xterm-256color")
            .env("COLORTERM", "truecolor")
            .env("TERM_PROGRAM", "Ripple")
            .env("TERM_PROGRAM_VERSION", crate::VERSION)
            .env("RIPPLE_SESSION", id.to_string())
            .env_remove("TMUX")
            .env_remove("RIPPLE_DAEMON_CHILD")
            .stdin(Stdio::from(pty.slave.try_clone()?))
            .stdout(Stdio::from(pty.slave.try_clone()?))
            .stderr(Stdio::from(pty.slave.try_clone()?));
        unsafe {
            cmd.pre_exec(|| {
                if libc::setsid() < 0 {
                    return Err(std::io::Error::last_os_error());
                }
                if libc::ioctl(0, libc::TIOCSCTTY as _, 0) < 0 {
                    return Err(std::io::Error::last_os_error());
                }
                // Undo signal settings a daemon may have inherited.
                for sig in [libc::SIGINT, libc::SIGQUIT, libc::SIGTSTP, libc::SIGTTIN, libc::SIGTTOU, libc::SIGCHLD, libc::SIGPIPE, libc::SIGHUP] {
                    libc::signal(sig, libc::SIG_DFL);
                }
                Ok(())
            });
        }
        let mut child = cmd.spawn().with_context(|| format!("couldn't start {}", s.shell))?;
        drop(pty.slave);
        let has_command = s.command.is_some();
        let pid = child.id() as i32;
        let wait = move || child.wait().map(|s| s.code().unwrap_or_else(|| 128 + s.signal().unwrap_or(0))).unwrap_or(-1);
        Self::run(id, s.name, s.created.unwrap_or_else(crate::util::now_secs), pid, s.command, has_command, pty.master, (ws.ws_col, ws.ws_row), String::new(), &[], wait, events)
    }

    /// Takes over a session from the version of Ripple that ran before an update. Its program never noticed: same process, same terminal.
    pub fn adopt(v: &Value, events: broadcast::Sender<Value>) -> Result<Arc<Session>> {
        use std::os::fd::FromRawFd;
        let raw = v["fd"].as_i64().context("no terminal in the handover")? as i32;
        if unsafe { libc::fcntl(raw, libc::F_GETFD) } < 0 {
            anyhow::bail!("the terminal was closed during the handover");
        }
        unsafe { libc::fcntl(raw, libc::F_SETFD, libc::FD_CLOEXEC) };
        let master = unsafe { OwnedFd::from_raw_fd(raw) };
        let pid = v["pid"].as_i64().context("no program in the handover")? as i32;
        let text = |k: &str| v[k].as_str().unwrap_or("").to_string();
        use base64::Engine;
        let screen = base64::engine::general_purpose::STANDARD.decode(text("screen")).unwrap_or_default();
        let wait = move || {
            let mut st = 0;
            loop {
                let r = unsafe { libc::waitpid(pid, &mut st, 0) };
                if r == pid { break if libc::WIFEXITED(st) { libc::WEXITSTATUS(st) } else { 128 + libc::WTERMSIG(st) }; }
                if r < 0 && std::io::Error::last_os_error().kind() != std::io::ErrorKind::Interrupted { break -1; }
            }
        };
        let size = (v["cols"].as_u64().unwrap_or(80) as u16, v["rows"].as_u64().unwrap_or(24) as u16);
        Self::run(v["id"].as_u64().unwrap_or(0) as u32, text("name"), v["created"].as_u64().unwrap_or(0), pid, v["command"].as_str().map(String::from),
            v["entered"].as_bool().unwrap_or(false), master, size, text("title"), &screen, wait, events)
    }

    /// Everything a new version needs to carry on with this session. Output stops being read from here on (see [hold]).
    pub fn handover(&self) -> Value {
        use base64::Engine;
        let fd = self.master.get_ref().as_raw_fd();
        unsafe { libc::fcntl(fd, libc::F_SETFD, 0) };
        let mut inner = self.inner.lock().unwrap();
        let screen = base64::engine::general_purpose::STANDARD.encode(Self::snapshot_locked(&mut inner, true));
        json!({"id": self.id, "name": self.display_name(), "created": self.created, "pid": self.pid, "command": self.command, "fd": fd,
            "cols": inner.cols, "rows": inner.rows, "title": inner.title, "entered": inner.entered, "screen": screen})
    }

    /// Stops reading output, after passing on what was already read. What the program writes meanwhile waits in the terminal.
    pub fn hold(&self) -> std::sync::MutexGuard<'_, ()> {
        self.gate.lock().unwrap_or_else(|e| e.into_inner())
    }

    #[allow(clippy::too_many_arguments)]
    fn run(id: u32, name: String, created: u64, pid: i32, command: Option<String>, entered: bool, master: OwnedFd, (cols, rows): (u16, u16), title: String,
        screen: &[u8], wait: impl FnOnce() -> i32 + Send + 'static, events: broadcast::Sender<Value>) -> Result<Arc<Session>> {
        let fd = master.as_raw_fd();
        unsafe {
            let flags = libc::fcntl(fd, libc::F_GETFL);
            libc::fcntl(fd, libc::F_SETFL, flags | libc::O_NONBLOCK);
        }
        let master = Arc::new(AsyncFd::new(master)?);
        let (tx, _) = broadcast::channel(2048);
        let (ended, _) = watch::channel(None);
        let mut parser = vt100::Parser::new_with_callbacks(nz(rows), nz(cols), HISTORY_LINES, Cb::default());
        parser.process(screen);
        let cb = parser.callbacks_mut();
        cb.bell = false;
        cb.notes.clear();
        let sess = Arc::new(Session {
            clients: Mutex::new(vec![]),
            desk: Mutex::new((120, 40)),
            uses: std::sync::atomic::AtomicU64::new(1),
            gate: Mutex::new(()),
            id,
            name: Mutex::new(name),
            created,
            pid,
            command,
            master,
            inner: Mutex::new(Inner {
                parser,
                cols,
                rows,
                title,
                last_output: std::time::Instant::now(),
                busy_since: None,
                quiet_reported: true,
                last_attention: None,
                last_work: std::time::Instant::now(),
                // The shell's own start-up output is not work either.
                reactive_until: std::time::Instant::now() + std::time::Duration::from_secs(3),
                entered,
                last_key: None,
                last_touch: None,
            }),
            write_lock: tokio::sync::Mutex::new(()),
            tx,
            ended,
            events,
        });
        // Reader: PTY → screen model → everyone attached.
        let s2 = sess.clone();
        tokio::spawn(async move {
            let mut buf = vec![0u8; 64 * 1024];
            loop {
                let Ok(mut guard) = s2.master.readable().await else { break };
                // Reading and passing on is one step: a handover either sees the output in the screen model or leaves it in the terminal.
                let (r, answers) = {
                    let _gate = s2.hold();
                    let r = guard.try_io(|fd| {
                        let n = unsafe { libc::read(fd.get_ref().as_raw_fd(), buf.as_mut_ptr() as *mut _, buf.len()) };
                        if n < 0 { Err(std::io::Error::last_os_error()) } else { Ok(n as usize) }
                    });
                    let answers = match &r { Ok(Ok(n)) if *n > 0 => s2.on_output(&buf[..*n]), _ => vec![] };
                    (r, answers)
                };
                match r {
                    Ok(Ok(0)) => break,
                    Ok(Ok(_)) => {
                        if !answers.is_empty() {
                            let _ = s2.write(&answers).await;
                        }
                    }
                    Ok(Err(e)) if e.kind() == std::io::ErrorKind::Interrupted => continue,
                    Ok(Err(_)) => break, // EIO: the program and everything on the terminal exited
                    Err(_would_block) => continue,
                }
            }
            // A signal or a wait error is not a successful command.
            let code = tokio::task::spawn_blocking(wait).await.unwrap_or(-1);
            s2.ended.send_replace(Some(code));
        });
        Ok(sess)
    }

    /// Handles program output; returns answers to terminal queries when nobody is attached to
    /// answer them (programs such as fish wait for an answer before showing a prompt).
    fn on_output(&self, data: &[u8]) -> Vec<u8> {
        let mut attention: Vec<String> = vec![];
        let answers = if self.tx.receiver_count() == 0 { self.answer_queries(data) } else { vec![] };
        {
            let mut inner = self.inner.lock().unwrap();
            inner.parser.process(data);
            let now = std::time::Instant::now();
            // Echoed typing and the redraw after a resize are not the program working: they never start or extend a busy stretch.
            if now >= inner.reactive_until {
                if now.duration_since(inner.last_work).as_secs() >= 3 {
                    inner.busy_since = Some(now);
                }
                inner.last_work = now;
            }
            inner.last_output = now;
            inner.quiet_reported = false;
            let cb = inner.parser.callbacks_mut();
            if let Some(t) = cb.title.take() {
                inner.title = t;
            }
            let cb = inner.parser.callbacks_mut();
            if cb.bell {
                cb.bell = false;
                attention.push(String::new());
            }
            attention.extend(cb.notes.drain(..));
            // Broadcast while holding the lock so attaching clients never miss or duplicate bytes.
            let _ = self.tx.send(Out::Data(Bytes::copy_from_slice(data)));
            if !attention.is_empty() {
                let recent = inner.last_attention.map(|t| now.duration_since(t).as_secs() < 4).unwrap_or(false);
                if recent && attention.iter().all(|a| a.is_empty()) {
                    attention.clear();
                } else {
                    inner.last_attention = Some(now);
                }
            }
        }
        for text in attention {
            let _ = self.events.send(json!({"event": "attention", "session": self.id, "name": self.display_name(), "text": text, "kind": "bell"}));
        }
        answers
    }

    /// Replies a terminal would give to the common queries, like tmux does for detached sessions.
    fn answer_queries(&self, data: &[u8]) -> Vec<u8> {
        let mut out = Vec::new();
        let has = |pat: &[u8]| data.windows(pat.len()).any(|w| w == pat);
        // Primary device attributes: a VT220-class terminal with colour.
        if has(b"\x1b[c") || has(b"\x1b[0c") {
            out.extend_from_slice(b"\x1b[?62;22c");
        }
        // Secondary device attributes.
        if has(b"\x1b[>c") || has(b"\x1b[>0c") {
            out.extend_from_slice(b"\x1b[>1;10;0c");
        }
        // Status report and cursor position.
        if has(b"\x1b[5n") {
            out.extend_from_slice(b"\x1b[0n");
        }
        if has(b"\x1b[6n") {
            let (r, c) = {
                let inner = self.inner.lock().unwrap();
                inner.parser.screen().cursor_position()
            };
            out.extend_from_slice(format!("\x1b[{};{}R", r + 1, c + 1).as_bytes());
        }
        // Background / foreground colour queries (answer with a light terminal's colours).
        if has(b"\x1b]11;?") {
            out.extend_from_slice(b"\x1b]11;rgb:ffff/ffff/ffff\x1b\\");
        }
        if has(b"\x1b]10;?") {
            out.extend_from_slice(b"\x1b]10;rgb:1c1c/1c1c/1c1c\x1b\\");
        }
        out
    }

    /// Called every few seconds: reports a session that was busy for a while and has gone quiet
    /// (a long command finished, or a program is waiting for an answer).
    pub fn check_quiet(&self, quiet_secs: u64, agents: bool) {
        if quiet_secs == 0 {
            return;
        }
        // Claude and OpenCode are told about in words, when they are really finished (see monitor.rs).
        if agents && super::monitor::assistant(&self.foreground().0).is_some() { return; }
        let fire = {
            let mut inner = self.inner.lock().unwrap();
            let now = std::time::Instant::now();
            let quiet = now.duration_since(inner.last_output).as_secs() >= quiet_secs;
            let worked = inner.busy_since.map(|b| inner.last_work.duration_since(b).as_secs() >= 8).unwrap_or(false);
            // Only after something was actually run: an idle shell that redrew its prompt a few times is not "finished".
            if quiet && worked && inner.entered && !inner.quiet_reported {
                inner.quiet_reported = true;
                inner.busy_since = None;
                inner.entered = false;
                true
            } else {
                false
            }
        };
        if fire {
            let _ = self.events.send(json!({"event": "attention", "session": self.id, "name": self.display_name(), "text": "Finished or waiting for you", "kind": "quiet"}));
        }
    }

    /// The screen so far, the size it is drawn for, and everything that follows.
    pub fn subscribe_with_snapshot(&self, history: bool) -> (Vec<u8>, (u16, u16), broadcast::Receiver<Out>) {
        let mut inner = self.inner.lock().unwrap();
        let snap = Self::snapshot_locked(&mut inner, history);
        (snap, (inner.cols, inner.rows), self.tx.subscribe())
    }

    pub fn snapshot(&self, history: bool) -> (Vec<u8>, (u16, u16)) {
        let mut inner = self.inner.lock().unwrap();
        (Self::snapshot_locked(&mut inner, history), (inner.cols, inner.rows))
    }

    fn snapshot_locked(inner: &mut Inner, history: bool) -> Vec<u8> {
        let rows = inner.rows as usize;
        let cols = inner.cols;
        let screen = inner.parser.screen_mut();
        let mut s = String::from("\x1b[0m\x1b[?1049l\x1b[H\x1b[2J\x1b[3J");
        if history && !screen.alternate_screen() {
            let total = screen.scrollback_len();
            if total > 0 {
                let mut k = total;
                while k > 0 {
                    screen.set_scrollback(k);
                    let take = rows.min(k);
                    for row in screen.rows_formatted(0, cols).take(take) {
                        s.push_str(&row);
                        s.push_str("\x1b[0m\r\n");
                    }
                    k -= take;
                }
                screen.set_scrollback(0);
                for _ in 0..rows {
                    s.push_str("\r\n");
                }
            }
        }
        if screen.alternate_screen() {
            s.push_str("\x1b[?1049h");
        }
        s.push_str(&screen.state_formatted());
        s.into_bytes()
    }

    pub async fn write(&self, data: &[u8]) -> Result<()> {
        {
            let mut inner = self.inner.lock().unwrap();
            inner.reactive_until = std::time::Instant::now() + std::time::Duration::from_millis(1500);
            if data.contains(&b'\r') || data.contains(&b'\n') {
                inner.entered = true;
            }
        }
        let _g = self.write_lock.lock().await;
        let mut off = 0;
        while off < data.len() {
            let mut guard = self.master.writable().await?;
            match guard.try_io(|fd| {
                let n = unsafe { libc::write(fd.get_ref().as_raw_fd(), data[off..].as_ptr() as *const _, data.len() - off) };
                if n < 0 { Err(std::io::Error::last_os_error()) } else { Ok(n as usize) }
            }) {
                Ok(Ok(n)) => off += n,
                Ok(Err(e)) if e.kind() == std::io::ErrorKind::Interrupted => {}
                Ok(Err(e)) => return Err(e.into()),
                Err(_) => {}
            }
        }
        Ok(())
    }

    pub fn resize(&self, cols: u16, rows: u16) {
        let cols = cols.clamp(10, 1000);
        let rows = rows.clamp(2, 500);
        let mut inner = self.inner.lock().unwrap();
        if inner.cols == cols && inner.rows == rows {
            return;
        }
        let ws = libc::winsize { ws_row: rows, ws_col: cols, ws_xpixel: 0, ws_ypixel: 0 };
        unsafe {
            libc::ioctl(self.master.get_ref().as_raw_fd(), libc::TIOCSWINSZ, &ws);
        }
        inner.parser.set_size(nz(rows), nz(cols));
        // Full-screen programs and fancy prompts redraw for a moment after a resize.
        inner.reactive_until = std::time::Instant::now() + std::time::Duration::from_millis(2000);
        inner.cols = cols;
        inner.rows = rows;
        // In order with the output: what was sent before this was drawn for the old size, what follows is for the new one.
        let _ = self.tx.send(Out::Size(cols, rows));
    }

    /// Plain text of what the screen shows now (for previews).
    pub fn peek(&self) -> String {
        let inner = self.inner.lock().unwrap();
        inner.parser.screen().contents()
    }

    /// See [unsent].
    pub fn has_draft(&self) -> bool {
        unsent(self.inner.lock().unwrap().parser.screen()).unwrap_or(false)
    }

    /// Someone typed (or used the mouse) here, on whichever window or phone. What terminals send by themselves doesn't count.
    pub fn by_hand(&self, data: &[u8]) {
        if data.is_empty() || automatic(data) { return; }
        let now = Some(std::time::Instant::now());
        let mut inner = self.inner.lock().unwrap();
        inner.last_touch = now;
        if !only_mouse(data) { inner.last_key = now; }
    }

    /// How long ago a person last pressed a key here, and last did anything here.
    pub fn hands_off(&self) -> (std::time::Duration, std::time::Duration) {
        let inner = self.inner.lock().unwrap();
        let ago = |t: Option<std::time::Instant>| t.map_or(std::time::Duration::MAX, |t| t.elapsed());
        (ago(inner.last_key), ago(inner.last_touch))
    }

    fn next_use(&self) -> u64 {
        self.uses.fetch_add(1, std::sync::atomic::Ordering::Relaxed)
    }

    /// Opening a terminal on a phone counts as using it. Windows on the computer also open tabs by themselves (hidden, and 80x24 until they
    /// are first shown), so those only count when nobody else is here, or when typed in.
    pub fn join(&self, id: u64, local: bool, size: (u16, u16), fit: bool, follow: bool) {
        let used = self.next_use();
        let mut clients = self.clients.lock().unwrap();
        let used = if fit || !local || clients.is_empty() { used } else { 0 };
        if local { *self.desk.lock().unwrap() = size; }
        clients.push(Client { id, local, size, used, follow });
    }

    pub fn leave(&self, id: u64) {
        let mut clients = self.clients.lock().unwrap();
        if let Some(c) = clients.iter().find(|c| c.id == id && c.local) { *self.desk.lock().unwrap() = c.size; }
        clients.retain(|c| c.id != id);
    }

    pub fn set_client(&self, id: u64, size: Option<(u16, u16)>, fit: Option<bool>, follow: Option<bool>) {
        let used = self.next_use();
        if let Some(c) = self.clients.lock().unwrap().iter_mut().find(|c| c.id == id) {
            if let Some(s) = size { c.size = s; if c.local { *self.desk.lock().unwrap() = s; } }
            if let Some(f) = follow { c.follow = f; }
            if let Some(f) = fit { c.used = if f { used } else { 0 }; }
        }
    }

    /// This window or phone was just typed in.
    pub fn used(&self, id: u64) {
        let used = self.next_use();
        if let Some(c) = self.clients.lock().unwrap().iter_mut().find(|c| c.id == id) { c.used = used; }
    }

    /// The size the terminal should have, given who is looking at it. A program draws for one size only, so one has to be picked: that of
    /// the window or phone used last (opened on the phone, or typed in). The others show it as it is. With only phones that want the
    /// computer's size, it is the size its window had.
    /// Returns that client's number, whether it is on the computer, and the size.
    pub fn wanted_size(&self) -> Option<(u64, bool, (u16, u16))> {
        let clients = self.clients.lock().unwrap();
        if clients.is_empty() { return None; }
        let desk = *self.desk.lock().unwrap();
        Some(clients.iter().filter(|c| !c.follow).max_by_key(|c| c.used).map(|c| (c.id, c.local, c.size)).unwrap_or((0, true, desk)))
    }

    pub fn apply_size(&self) {
        if let Some((_, _, (c, r))) = self.wanted_size() { self.resize(c, r); }
    }

    pub fn size(&self) -> (u16, u16) {
        let inner = self.inner.lock().unwrap();
        (inner.cols, inner.rows)
    }

    /// Name of the program in the foreground (e.g. "btop"), and its working directory.
    pub fn foreground(&self) -> (String, String) {
        let pgrp = unsafe { libc::tcgetpgrp(self.master.get_ref().as_raw_fd()) };
        let mut pid = if pgrp > 0 { pgrp } else { self.pid };
        // `fish -c prog` (no job control) keeps prog in the shell's process group, so step down
        // from a shell to its newest child to name the program that is really running.
        for _ in 0..4 {
            let comm = std::fs::read_to_string(format!("/proc/{pid}/comm")).unwrap_or_default();
            if !matches!(comm.trim(), "fish" | "bash" | "zsh" | "sh" | "dash" | "mksh" | "ksh" | "tcsh" | "nu") { break; }
            let kids = std::fs::read_to_string(format!("/proc/{pid}/task/{pid}/children")).unwrap_or_default();
            match kids.split_whitespace().filter_map(|k| k.parse::<i32>().ok()).last() {
                Some(child) => pid = child,
                None => break,
            }
        }
        let comm = std::fs::read_to_string(format!("/proc/{pid}/comm")).map(|s| s.trim().to_string()).unwrap_or_default();
        let cwd = std::fs::read_link(format!("/proc/{pid}/cwd"))
            .or_else(|_| std::fs::read_link(format!("/proc/{}/cwd", self.pid)))
            .map(|p| p.to_string_lossy().to_string())
            .unwrap_or_default();
        (comm, cwd)
    }

    pub fn display_name(&self) -> String {
        self.name.lock().unwrap().clone()
    }

    pub fn summary(&self) -> Value {
        let (program, cwd) = self.foreground();
        let (cols, rows, title, idle) = {
            let inner = self.inner.lock().unwrap();
            (inner.cols, inner.rows, inner.title.clone(), inner.last_output.elapsed().as_secs())
        };
        json!({
            "id": self.id, "name": self.display_name(), "title": title, "program": program, "cwd": cwd,
            "cols": cols, "rows": rows, "created": self.created, "idle_secs": idle, "receivers": self.tx.receiver_count(),
        })
    }

    /// Ends everything in this terminal, the way closing a terminal window does. The program in the foreground has a process group of its own,
    /// so signalling only the shell left it running, and as long as it did, the session stayed on the list. Programs put in the background
    /// are told the terminal is gone, but one that chose to outlive it may.
    pub fn kill(&self) {
        let front = unsafe { libc::tcgetpgrp(self.master.get_ref().as_raw_fd()) };
        let all = in_session(self.pid);
        unsafe {
            for &p in all.iter().chain([&self.pid]) {
                libc::kill(p, libc::SIGHUP);
                libc::kill(p, libc::SIGCONT); // a stopped program can't act on it otherwise
            }
        }
        let pid = self.pid;
        // Whoever is attached learns it now, not when the last program has gone.
        self.ended.send_if_modified(|e| if e.is_none() { *e = Some(128 + libc::SIGHUP); true } else { false });
        tokio::spawn(async move {
            tokio::time::sleep(std::time::Duration::from_secs(3)).await;
            // Numbers are used again: only what still belongs to this terminal.
            for p in in_session(pid) {
                unsafe { if p == pid || (front > 0 && libc::getpgid(p) == front) { libc::kill(p, libc::SIGKILL); } }
            }
        });
    }
}

/// The processes of a terminal session (those whose session number is its first program's).
fn in_session(sid: i32) -> Vec<i32> {
    std::fs::read_dir("/proc").into_iter().flatten().flatten().filter_map(|e| e.file_name().to_str()?.parse::<i32>().ok())
        .filter(|&p| unsafe { libc::getsid(p) } == sid).collect()
}

#[cfg(test)]
mod tests {
    use super::{automatic, only_mouse, unsent};

    #[test]
    fn unsent_text_is_told_from_suggestions() {
        let line = "\x1b[38;2;136;136;136m──────────\x1b[m\r\n";
        let see = |inside: &str| {
            let mut p = vt100::Parser::new(std::num::NonZeroU16::new(12).unwrap(), std::num::NonZeroU16::new(60).unwrap(), 0);
            p.process(format!("answer\r\n{line}\x1b[38;2;168;168;168m❯\u{a0}{inside}\r\n{line}  \x1b[38;2;255;193;7m⏵⏵ auto mode on (shift+tab to cycle)").as_bytes());
            unsent(p.screen())
        };
        assert_eq!(see(""), Some(false));
        assert_eq!(see("\x1b[mwait, also"), Some(true));
        assert_eq!(see("\x1b[m\r\n  second line only"), Some(true));
        assert_eq!(see("\x1b[38;2;177;185;249m/clear"), Some(true));
        assert_eq!(see("Try \"fix the tests\""), Some(false));
        assert_eq!(see("\x1b[m\x1b[7mT\x1b[27;2mry this"), Some(false));
        let mut shell = vt100::Parser::new(std::num::NonZeroU16::new(5).unwrap(), std::num::NonZeroU16::new(40).unwrap(), 0);
        shell.process(b"~> ls");
        assert_eq!(unsent(shell.screen()), None);
    }

    #[test]
    fn unsent_text_in_opencode() {
        let see = |inside: &str| {
            let mut p = vt100::Parser::new(std::num::NonZeroU16::new(12).unwrap(), std::num::NonZeroU16::new(60).unwrap(), 0);
            p.process(format!("  ┃  hello\r\n\r\n     answer\r\n\r\n  ┃\r\n  ┃  {inside}\r\n  ┃\r\n  ┃  Build · Model\r\n  ╹▀▀▀▀▀▀▀▀\r\n  ~/p   ctrl+p commands").as_bytes());
            unsent(p.screen())
        };
        assert_eq!(see(""), Some(false));
        assert_eq!(see("Ask anything… \"Fix broken tests\""), Some(false));
        assert_eq!(see("a draft"), Some(true));
    }

    #[test]
    fn the_mouse_is_not_a_key() {
        for m in [&b"\x1b[<35;10;4M"[..], b"\x1b[<0;3;4m\x1b[<65;1;1M", b"\x1b[M abc"[..6].as_ref()] { assert!(only_mouse(m)); }
        for k in [&b"a"[..], b"\x1b[A", b"\x1b[<0;3;4Mx", b""] { assert!(!only_mouse(k)); }
    }

    #[test]
    fn answers_are_not_typing() {
        for a in [&b"\x1b[?65;1;9c"[..], b"\x1b[>1;10;0c", b"\x1b[12;1R", b"\x1b[1;1R", b"\x1b[0n", b"\x1b[?0u", b"\x1b[?2026;2$y", b"\x1b[I", b"\x1b[O",
            b"\x1b]11;rgb:ffff/ffff/ffff\x1b\\", b"\x1b]10;rgb:0/0/0\x07\x1b[?62;22c", b"\x1bP>|VTE(7800)\x1b\\"] {
            assert!(automatic(a), "{:?}", String::from_utf8_lossy(a));
        }
        for t in [&b""[..], b"a", b"\r", b"\x1b", b"\x1b[A", b"\x1bOA", b"\x1b[<0;3;4M", b"\x1b[200~hi\x1b[201~", b"\x1b[?65;1;9cls\r", b"\x1b[97u", b"\x1b]11;rgb", b"\x1b["] {
            assert!(!automatic(t), "{:?}", String::from_utf8_lossy(t));
        }
    }
}
