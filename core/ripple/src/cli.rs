//! The `ripple` command.

use anyhow::{Result, anyhow, bail};
use ripple::daemon::{self, socket_path};
use ripple::proto::{self, Frame};
use serde_json::{Value, json};
use std::io::Write;
use std::os::fd::AsRawFd;
use std::time::Duration;
use tokio::io::{AsyncRead, AsyncWrite};

const HELP: &str = "Ripple: your computer's terminal, from your phone.

Usage:
  ripple                      open a terminal attached to a new session
  ripple attach [ID|NAME]     attach to a session (newest if none given)
  ripple new [--name N] [--cwd DIR] [-- COMMAND…]   start a session in the background
  ripple ls                   list sessions
  ripple kill ID|NAME         end a session
  ripple rename ID NEW-NAME   rename a session
  ripple pair                 show a QR code and code to pair a phone (and approve requests)
  ripple devices              paired phones
  ripple forget NAME|ID       unpair a phone
  ripple send FILE…           offer files to your phone (they also land in the shared folder)
  ripple keepgoing [SESSION…] [--message TEXT] [--max N] [--hours H] [--settle SECS]
                              when Claude really finishes, type your words to it so it keeps
                              working (default words: keep polishing, don't be lazy).
                              No SESSION: every session running Claude. Needs no phone.
  ripple monitors             list monitors and what keep-going has sent
  ripple monitor-send ID      send the words now (when Claude is at its prompt)
  ripple monitor-pause ID     pause or (monitor-resume ID) resume sending words
  ripple monitor-stop ID      stop a monitor
  ripple notify TEXT          send a notification to connected phones
  ripple status               addresses, doorbell and connection details
  ripple config [KEY VALUE]   show or change settings
  ripple sleep [--every MIN] [--for MIN]
                              sleep now; --every: wake briefly every MIN minutes to see whether
                              a phone asked it to wake up; --for: wake up for good after MIN minutes
  ripple wake-setup           let the computer check in while asleep, so phones can wake it
  ripple wifi-setup           restart the Wi-Fi driver around sleep, for cards that can hang (MediaTek)
                              from any network (asks for your password once)
  ripple daemon               run the background service in the foreground
  ripple update               install the newest Linux release from GitHub
  ripple reload               move the running service to the installed version; programs keep running
  ripple version

Inside a Ripple session, $RIPPLE_SESSION holds the session id.";

pub fn main() -> i32 {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let rt = tokio::runtime::Builder::new_multi_thread().enable_all().build().expect("runtime");
    let r = rt.block_on(run(args));
    match r {
        Ok(code) => code,
        Err(e) => {
            eprintln!("ripple: {e}");
            1
        }
    }
}

async fn run(args: Vec<String>) -> Result<i32> {
    let cmd = args.first().map(|s| s.as_str()).unwrap_or("");
    let rest: Vec<String> = args.iter().skip(1).cloned().collect();
    // `ripple <command> --help` shows the help; it must never run "--help" as a program in a new session.
    // (`ripple new -- prog --help` still passes --help on to prog.)
    let before_dashdash = rest.iter().take_while(|a| a.as_str() != "--");
    if cmd != "remote" && before_dashdash.into_iter().any(|a| a == "--help" || a == "-h") {
        println!("{HELP}");
        return Ok(0);
    }
    match cmd {
        "" => attach_cmd(vec!["--new".into()]).await,
        "attach" | "a" => attach_cmd(rest).await,
        "daemon" => {
            daemon::run().await?;
            Ok(0)
        }
        "new" => new_cmd(rest).await,
        "ls" | "list" => ls_cmd(rest).await,
        "kill" => {
            let id = resolve_session(rest.first().ok_or_else(|| anyhow!("which session?"))?).await?;
            req(json!({"op": "kill", "id": id})).await?;
            Ok(0)
        }
        "rename" => {
            let id = resolve_session(rest.first().ok_or_else(|| anyhow!("which session?"))?).await?;
            req(json!({"op": "rename", "id": id, "name": rest[1..].join(" ")})).await?;
            Ok(0)
        }
        "keepgoing" | "keep-going" => keepgoing_cmd(rest).await,
        "monitors" => {
            let r = req(json!({"op": "monitor_list"})).await?;
            let list = r["monitors"].as_array().cloned().unwrap_or_default();
            if list.is_empty() { println!("No monitors."); }
            for m in list {
                println!("#{}  {}  {}  sent {}", m["id"], m["action"].as_str().unwrap_or("?"), m["status"].as_str().unwrap_or("?"), m["nudges"].as_u64().unwrap_or(0));
                for s in m["sessions"].as_array().cloned().unwrap_or_default() {
                    println!("      {}: {}", s["name"].as_str().unwrap_or("?"), s["status"].as_str().unwrap_or(""));
                }
                for l in m["log"].as_array().cloned().unwrap_or_default().iter().rev().take(5) {
                    println!("      sent {} to {}: {}", ago(l["t"].as_u64().unwrap_or(0)), l["session"].as_str().unwrap_or("?"), l["text"].as_str().unwrap_or(""));
                }
                if let Some(r) = m["result"]["reason"].as_str() { println!("      ended: {r}"); }
            }
            Ok(0)
        }
        "monitor-send" | "monitor-pause" | "monitor-resume" => {
            let id: u64 = rest.first().and_then(|s| s.parse().ok()).ok_or_else(|| anyhow!("which monitor? (see `ripple monitors`)"))?;
            let body = match cmd { "monitor-send" => json!({"send_now": true}), "monitor-pause" => json!({"paused": true}), _ => json!({"paused": false}) };
            let mut body = body;
            body["op"] = json!("monitor_edit"); body["id"] = json!(id);
            req(body).await?;
            Ok(0)
        }
        "monitor-stop" => {
            let id: u64 = rest.first().and_then(|s| s.parse().ok()).ok_or_else(|| anyhow!("which monitor? (see `ripple monitors`)"))?;
            req(json!({"op": "monitor_cancel", "id": id})).await?;
            Ok(0)
        }
        "pair" => pair_cmd(rest).await,
        "devices" => {
            let r = req(json!({"op": "devices"})).await?;
            let list = r["devices"].as_array().cloned().unwrap_or_default();
            if list.is_empty() {
                println!("No phones paired yet. Run `ripple pair`.");
            }
            for (i, d) in list.iter().enumerate() {
                println!("{}  {}  (last seen {})", i + 1, d["name"].as_str().unwrap_or("?"), ago(d["last_seen"].as_u64().unwrap_or(0)));
            }
            Ok(0)
        }
        "forget" => {
            let r = req(json!({"op": "devices"})).await?;
            let list = r["devices"].as_array().cloned().unwrap_or_default();
            let key = rest.join(" ");
            let pick = list.iter().enumerate().find(|(i, d)| (i + 1).to_string() == key || d["name"].as_str() == Some(&key) || d["fp"].as_str().map(|f| f.starts_with(&key)).unwrap_or(false));
            let (_, d) = pick.ok_or_else(|| anyhow!("no paired phone called {key}"))?;
            req(json!({"op": "forget", "fp": d["fp"]})).await?;
            println!("Forgot {}", d["name"].as_str().unwrap_or("?"));
            Ok(0)
        }
        "send" => {
            if rest.is_empty() {
                bail!("which file?");
            }
            for f in &rest {
                let abs = std::fs::canonicalize(f).map_err(|e| anyhow!("{f}: {e}"))?;
                let r = req(json!({"op": "offer", "path": abs})).await?;
                println!("Offered {} → {}", r["name"].as_str().unwrap_or(""), r["path"].as_str().unwrap_or(""));
            }
            Ok(0)
        }
        "notify" => {
            let sid = std::env::var("RIPPLE_SESSION").ok().and_then(|s| s.parse::<u64>().ok()).unwrap_or(0);
            req(json!({"op": "notify", "text": rest.join(" "), "session": sid, "title": "Ripple"})).await?;
            Ok(0)
        }
        "status" => status_cmd().await,
        "config" => config_cmd(rest).await,
        "wake-setup" => wake_setup(),
        "wifi-setup" => wifi_setup(),
        "sleep" => {
            let mut r = json!({"op": "power", "action": "sleep"});
            let mut it = rest.iter();
            while let Some(a) = it.next() {
                let key = match a.as_str() { "--every" => "checkin_minutes", "--for" => "wake_after_minutes", o => bail!("unknown option {o}") };
                let n: u64 = it.next().ok_or_else(|| anyhow!("{a} needs a number of minutes"))?.parse().map_err(|_| anyhow!("{a} needs a number of minutes"))?;
                r[key] = json!(n);
            }
            let r = req(r).await?;
            for n in r["notes"].as_array().cloned().unwrap_or_default() {
                println!("{}", n.as_str().unwrap_or(""));
            }
            Ok(0)
        }
        "update" => update_cmd(rest).await,
        "reload" => reload_cmd().await,
        "handover-check" => { ripple::daemon::handover::check()?; Ok(0) }
        "version" | "--version" | "-V" => {
            println!("ripple {}", ripple::VERSION);
            Ok(0)
        }
        "remote" => crate::cli::remote::run(rest).await,
        "help" | "--help" | "-h" => {
            println!("{HELP}");
            Ok(0)
        }
        other => bail!("unknown command “{other}”. Try `ripple help`."),
    }
}

fn ago(t: u64) -> String {
    if t == 0 {
        return "never".into();
    }
    let s = ripple::util::now_secs().saturating_sub(t);
    match s {
        0..=59 => "just now".into(),
        60..=3599 => format!("{} min ago", s / 60),
        3600..=86399 => format!("{} h ago", s / 3600),
        _ => format!("{} days ago", s / 86400),
    }
}

/// Connects to the daemon, starting it if needed.
pub async fn connect() -> Result<tokio::net::UnixStream> {
    let path = socket_path();
    if let Ok(s) = tokio::net::UnixStream::connect(&path).await {
        return Ok(s);
    }
    start_daemon()?;
    for _ in 0..60 {
        tokio::time::sleep(Duration::from_millis(100)).await;
        if let Ok(s) = tokio::net::UnixStream::connect(&path).await {
            return Ok(s);
        }
    }
    bail!("couldn't start the Ripple service; see ~/.cache/ripple/daemon.log")
}

fn start_daemon() -> Result<()> {
    use std::os::unix::process::CommandExt;
    // When Ripple is installed as a service, ask the service to start rather than launching a second, unmanaged copy.
    let enabled = std::process::Command::new("systemctl").args(["--user", "is-enabled", "--quiet", "ripple.service"]).stdin(std::process::Stdio::null()).stdout(std::process::Stdio::null()).stderr(std::process::Stdio::null()).status().map(|s| s.success()).unwrap_or(false);
    let default_cfg = ripple::daemon::config_dir() == std::path::PathBuf::from(std::env::var("HOME").unwrap_or_default()).join(".config/ripple");
    if enabled && default_cfg && std::env::var_os("RIPPLE_SOCKET").is_none() && std::env::var_os("INVOCATION_ID").is_none() {
        let started = std::process::Command::new("systemctl").args(["--user", "start", "--no-block", "ripple.service"]).stdin(std::process::Stdio::null()).stdout(std::process::Stdio::null()).stderr(std::process::Stdio::null()).status().map(|s| s.success()).unwrap_or(false);
        if started {
            return Ok(());
        }
    }
    let exe = std::env::current_exe()?;
    let cache = std::path::PathBuf::from(std::env::var("HOME").unwrap_or_default()).join(".cache/ripple");
    std::fs::create_dir_all(&cache)?;
    let log = std::fs::OpenOptions::new().create(true).append(true).open(cache.join("daemon.log"))?;
    let mut c = std::process::Command::new(exe);
    c.arg("daemon").stdin(std::process::Stdio::null()).stdout(log.try_clone()?).stderr(log);
    unsafe {
        c.pre_exec(|| {
            libc::setsid();
            Ok(())
        });
    }
    c.spawn()?;
    Ok(())
}

pub async fn req(v: Value) -> Result<Value> {
    let s = connect().await?;
    let (mut r, mut w) = s.into_split();
    proto::write_json(&mut w, &v).await?;
    proto::check(proto::read_json(&mut r).await?)
}

async fn keepgoing_cmd(rest: Vec<String>) -> Result<i32> {
    let (mut names, mut message, mut max, mut hours, mut settle) = (vec![], String::new(), 20u64, 0f64, 20u64);
    let mut it = rest.into_iter();
    while let Some(a) = it.next() {
        let mut val = |what: &str| it.next().ok_or_else(|| anyhow!("{what} needs a value"));
        match a.as_str() {
            "--message" | "-m" => message = val("--message")?,
            "--max" => max = val("--max")?.parse()?,
            "--hours" => hours = val("--hours")?.parse()?,
            "--settle" => settle = val("--settle")?.parse()?,
            _ => names.push(a),
        }
    }
    let mut ids = vec![];
    if names.is_empty() {
        let r = req(json!({"op": "sessions"})).await?;
        for s in r["sessions"].as_array().cloned().unwrap_or_default() {
            if s["program"].as_str().is_some_and(|p| p.contains("claude")) { ids.push(s["id"].clone()); }
        }
        if ids.is_empty() { bail!("no session is running Claude (see `ripple ls`)"); }
    } else {
        for n in &names { ids.push(json!(resolve_session(n).await?)); }
    }
    let r = req(json!({"op": "monitor_start", "mode": "claude", "condition": "all", "action": "nudge", "sessions": ids,
        "message": message, "max_nudges": max, "until_hours": hours, "settle": settle})).await?;
    println!("Keep-going monitor #{} started for {} session(s). It runs on this computer; stop it with `ripple monitor-stop {}`.", r["id"], ids.len(), r["id"]);
    Ok(0)
}

async fn resolve_session(key: &str) -> Result<u64> {
    let r = req(json!({"op": "sessions"})).await?;
    let list = r["sessions"].as_array().cloned().unwrap_or_default();
    if let Ok(n) = key.parse::<u64>() {
        if list.iter().any(|s| s["id"].as_u64() == Some(n)) {
            return Ok(n);
        }
    }
    list.iter()
        .find(|s| s["name"].as_str().map(|n| n.eq_ignore_ascii_case(key)).unwrap_or(false))
        .and_then(|s| s["id"].as_u64())
        .ok_or_else(|| anyhow!("no session called “{key}” (see `ripple ls`)"))
}

async fn ls_cmd(rest: Vec<String>) -> Result<i32> {
    let r = req(json!({"op": "sessions"})).await?;
    if rest.iter().any(|a| a == "--json") {
        println!("{}", r["sessions"]);
        return Ok(0);
    }
    let list = r["sessions"].as_array().cloned().unwrap_or_default();
    if list.is_empty() {
        println!("No sessions. Start one with `ripple`.");
    }
    for s in list {
        let home = std::env::var("HOME").unwrap_or_default();
        let cwd = s["cwd"].as_str().unwrap_or("").replacen(&home, "~", 1);
        println!(
            "{:>3}  {:<20} {:<12} {:<30} {}",
            s["id"],
            s["name"].as_str().unwrap_or(""),
            s["program"].as_str().unwrap_or(""),
            cwd,
            match s["receivers"].as_u64().unwrap_or(0) { 0 => "detached".to_string(), n => format!("{n} attached") }
        );
    }
    Ok(0)
}

fn flag(rest: &mut Vec<String>, name: &str) -> Option<String> {
    let i = rest.iter().position(|a| a == name)?;
    rest.remove(i);
    if i < rest.len() { Some(rest.remove(i)) } else { None }
}

async fn new_cmd(mut rest: Vec<String>) -> Result<i32> {
    let name = flag(&mut rest, "--name");
    let cwd = flag(&mut rest, "--cwd").or_else(|| std::env::current_dir().ok().map(|p| p.to_string_lossy().to_string()));
    if rest.first().map(|s| s == "--") == Some(true) {
        rest.remove(0);
    }
    let command = if rest.is_empty() { None } else { Some(rest.join(" ")) };
    let r = req(json!({"op": "new", "name": name, "cwd": cwd, "command": command, "cols": 120, "rows": 40})).await?;
    println!("{}", r["id"]);
    Ok(0)
}

pub fn term_size() -> (u16, u16) {
    let mut ws: libc::winsize = unsafe { std::mem::zeroed() };
    let ok = unsafe { libc::ioctl(std::io::stdout().as_raw_fd(), libc::TIOCGWINSZ, &mut ws) } == 0;
    if ok && ws.ws_col > 0 { (ws.ws_col, ws.ws_row) } else { (80, 24) }
}

/// Moves the running service to the installed version. Programs in the terminals keep running.
async fn reload_cmd() -> Result<i32> {
    let (mut r, mut w) = connect().await?.into_split();
    proto::write_json(&mut w, &json!({"op": "update", "reload": true})).await?;
    let done = loop {
        let v = proto::check(proto::read_json(&mut r).await?)?;
        if let Some(s) = v["step"].as_str() { println!("{s}"); continue; }
        break v;
    };
    let to = done["to"].as_str().unwrap_or("?").to_string();
    for _ in 0..100 {
        tokio::time::sleep(std::time::Duration::from_millis(150)).await;
        let Ok(s) = tokio::net::UnixStream::connect(daemon::socket_path()).await else { continue };
        let (mut r, mut w) = s.into_split();
        if proto::write_json(&mut w, &json!({"op": "info"})).await.is_err() { continue }
        let Ok(v) = proto::read_json(&mut r).await else { continue };
        if v["computer"]["version"] == to.as_str() {
            println!("Ripple {to} is running, with {} open sessions.", v["sessions"].as_array().map(|a| a.len()).unwrap_or(0));
            return Ok(0);
        }
    }
    bail!("the service didn't come back as {to}; see: journalctl --user -u ripple")
}

async fn attach_cmd(mut rest: Vec<String>) -> Result<i32> {
    let new = rest.iter().any(|a| a == "--new");
    rest.retain(|a| a != "--new");
    let name = flag(&mut rest, "--name");
    let cwd = flag(&mut rest, "--cwd").or_else(|| std::env::current_dir().ok().map(|p| p.to_string_lossy().to_string()));
    let no_history = rest.iter().any(|a| a == "--no-history");
    rest.retain(|a| a != "--no-history");
    let mut command = None;
    if let Some(i) = rest.iter().position(|a| a == "--") {
        command = Some(rest[i + 1..].join(" "));
        rest.truncate(i);
    }
    let (cols, rows) = term_size();
    let mut request = json!({"op": "attach", "cols": cols, "rows": rows, "history": !no_history});
    if new || command.is_some() {
        request["name"] = json!(name);
        request["cwd"] = json!(cwd);
        request["command"] = json!(command);
    } else {
        let id = match rest.first() {
            Some(k) => resolve_session(k).await?,
            None => {
                let r = req(json!({"op": "sessions"})).await?;
                match r["sessions"].as_array().and_then(|l| l.iter().filter(|s| s["receivers"].as_u64() == Some(0)).last().or(l.last()).cloned()) {
                    Some(s) => s["id"].as_u64().unwrap_or(0),
                    None => {
                        request["cwd"] = json!(cwd);
                        0
                    }
                }
            }
        };
        if id > 0 {
            request["id"] = json!(id);
        }
    }
    let s = connect().await?;
    let (r, w) = s.into_split();
    bridge(r, w, request).await
}

struct RawMode(Option<nix::sys::termios::Termios>);

impl RawMode {
    fn enter() -> Self {
        use nix::sys::termios::*;
        let stdin = std::io::stdin();
        match tcgetattr(&stdin) {
            Ok(orig) => {
                let mut raw = orig.clone();
                cfmakeraw(&mut raw);
                let _ = tcsetattr(&stdin, SetArg::TCSANOW, &raw);
                RawMode(Some(orig))
            }
            Err(_) => RawMode(None),
        }
    }
}

impl Drop for RawMode {
    fn drop(&mut self) {
        if let Some(t) = &self.0 {
            let _ = nix::sys::termios::tcsetattr(&std::io::stdin(), nix::sys::termios::SetArg::TCSANOW, t);
        }
    }
}

/// Connects this terminal to a session: keystrokes go there, its output comes here.
pub async fn bridge<R, W>(mut r: R, mut w: W, request: Value) -> Result<i32>
where
    R: AsyncRead + Unpin + Send + 'static,
    W: AsyncWrite + Unpin + Send + 'static,
{
    proto::write_json(&mut w, &request).await?;
    let first = proto::check(proto::read_json(&mut r).await?)?;
    let sid = first["id"].as_u64().unwrap_or(0);
    // Let the desktop app know which session this window shows.
    if let Ok(f) = std::env::var("RIPPLE_REPORT_FD") {
        if let Ok(fd) = f.parse::<i32>() {
            let line = format!("{sid}\n");
            unsafe {
                libc::write(fd, line.as_ptr() as *const _, line.len());
            }
        }
    }
    let raw = RawMode::enter();
    let (tx, mut rx) = tokio::sync::mpsc::channel::<Frame>(256);
    // Keyboard → session.
    let tx_in = tx.clone();
    // Ask this terminal to tell us when its window gains focus (DECSET 1004). A phone attached to the same
    // session may have made it smaller; coming back to this window re-asserts this window's size so the
    // program fills it again.
    {
        let mut o = std::io::stdout().lock();
        let _ = o.write_all(b"\x1b[?1004h");
        let _ = o.flush();
    }
    std::thread::spawn(move || {
        let mut buf = [0u8; 8192];
        let fd = std::io::stdin().as_raw_fd();
        loop {
            let n = unsafe { libc::read(fd, buf.as_mut_ptr() as *mut _, buf.len()) };
            if n <= 0 {
                break;
            }
            let mut data: Vec<u8> = Vec::with_capacity(n as usize);
            let raw = &buf[..n as usize];
            let mut i = 0;
            let mut focus_in = false;
            while i < raw.len() {
                if raw[i] == 0x1b && i + 2 < raw.len() + 0 && raw[i + 1] == b'[' && (raw[i + 2] == b'I' || raw[i + 2] == b'O') {
                    focus_in |= raw[i + 2] == b'I';
                    i += 3;
                    continue;
                }
                data.push(raw[i]);
                i += 1;
            }
            if focus_in {
                let (c, r) = term_size();
                if tx_in.blocking_send(Frame::Json(json!({"resize": [c, r]}))).is_err() {
                    break;
                }
            }
            if !data.is_empty() && tx_in.blocking_send(Frame::Data(data)).is_err() {
                break;
            }
        }
    });
    // Window size changes.
    let tx_sz = tx.clone();
    tokio::spawn(async move {
        let Ok(mut sig) = tokio::signal::unix::signal(tokio::signal::unix::SignalKind::window_change()) else { return };
        while sig.recv().await.is_some() {
            let (c, r) = term_size();
            if tx_sz.send(Frame::Json(json!({"resize": [c, r]}))).await.is_err() {
                break;
            }
        }
    });
    drop(tx);
    tokio::spawn(async move {
        while let Some(f) = rx.recv().await {
            let ok = match f {
                Frame::Data(d) => proto::write_data(&mut w, &d).await,
                Frame::Json(v) => proto::write_json(&mut w, &v).await,
            };
            if ok.is_err() {
                break;
            }
        }
    });
    let mut out = std::io::stdout().lock();
    let mut code = 0;
    loop {
        match proto::read_frame(&mut r).await {
            Ok(Some(Frame::Data(d))) => {
                out.write_all(&d)?;
                out.flush()?;
            }
            Ok(Some(Frame::Json(v))) => {
                if let Some(c) = v.get("ended") {
                    code = c.as_i64().unwrap_or(0) as i32;
                    break;
                }
            }
            Ok(None) | Err(_) => {
                code = 255;
                break;
            }
        }
    }
    {
        let mut o = std::io::stdout().lock();
        let _ = o.write_all(b"\x1b[?1004l");
        let _ = o.flush();
    }
    drop(raw);
    Ok(code)
}

async fn pair_cmd(rest: Vec<String>) -> Result<i32> {
    let r = req(json!({"op": "pair_code"})).await?;
    if rest.iter().any(|a| a == "--json") {
        println!("{r}");
        return Ok(0);
    }
    println!("{}", r["qr_text"].as_str().unwrap_or(""));
    println!("On your phone: Ripple › Add computer › Scan, or pick “{}” and type", r["computer"]["name"].as_str().unwrap_or(""));
    println!("\n      {}\n", r["code"].as_str().unwrap_or(""));
    println!("The code works once, for 10 minutes. Waiting for your phone… (Ctrl+C to stop)");
    let s = connect().await?;
    let (mut rd, mut wr) = s.into_split();
    proto::write_json(&mut wr, &json!({"op": "watch"})).await?;
    let _ = proto::read_json(&mut rd).await?;
    loop {
        let ev = proto::read_json(&mut rd).await?;
        match ev["event"].as_str() {
            Some("pair_request") => {
                println!("\n{} wants to connect. Its screen should show the code {}.", ev["device"].as_str().unwrap_or("A phone"), ev["compare"].as_str().unwrap_or(""));
                print!("Allow it? [y/N] ");
                std::io::stdout().flush()?;
                let answer = tokio::task::spawn_blocking(|| {
                    let mut s = String::new();
                    std::io::stdin().read_line(&mut s).ok();
                    s
                })
                .await?;
                let allow = answer.trim().eq_ignore_ascii_case("y") || answer.trim().eq_ignore_ascii_case("yes");
                req(json!({"op": "pair_answer", "request": ev["request"], "allow": allow})).await?;
                if allow {
                    println!("Paired.");
                    return Ok(0);
                }
            }
            Some("devices") => {
                println!("\nPaired with your phone.");
                return Ok(0);
            }
            _ => {}
        }
    }
}

async fn status_cmd() -> Result<i32> {
    let r = req(json!({"op": "info"})).await?;
    let c = &r["computer"];
    println!("Ripple {} on {} ({})", ripple::VERSION, c["name"].as_str().unwrap_or(""), c["user"].as_str().unwrap_or(""));
    println!("Identity  {}", c["fp"].as_str().unwrap_or("").get(..16).unwrap_or(""));
    println!("Port      UDP {}", c["port"]);
    println!("Reachable at:");
    for a in c["addrs"].as_array().cloned().unwrap_or_default() {
        println!("  {}", a.as_str().unwrap_or(""));
    }
    let d = &r["doorbell"];
    println!(
        "Doorbell  {}",
        if d["enabled"].as_bool() != Some(true) {
            "off (phones can only connect at home or on addresses above)".to_string()
        } else if d["listening"].as_bool() == Some(true) {
            format!("listening ({})", c["doorbell"]["server"].as_str().unwrap_or(""))
        } else {
            format!("not connected: {}", d["message"].as_str().unwrap_or(""))
        }
    );
    println!(
        "Sleep     {}",
        if c["wake_alarm"].as_bool() == Some(true) {
            "can sleep on a timer and check in while asleep (choose when you put it to sleep)"
        } else {
            "plain sleep only, woken on the home network (run `ripple wake-setup` for timers and check-ins)"
        }
    );
    println!("Shared folder  {}", c["shared_dir"].as_str().unwrap_or(""));
    println!("Sessions  {}", r["sessions"].as_array().map(|a| a.len()).unwrap_or(0));
    Ok(0)
}

async fn config_cmd(rest: Vec<String>) -> Result<i32> {
    if rest.len() >= 2 {
        let key = rest[0].as_str();
        let val = rest[1..].join(" ");
        let v: Value = match key {
            "doorbell_enabled" | "upnp" | "auto_update" | "remote_desktop" | "clipboard_sync" | "follow_phone_look" | "restore_sessions" => json!(matches!(val.as_str(), "on" | "true" | "yes" | "1")),
            "notify_quiet_secs" | "port" | "checkin_minutes" => json!(val.parse::<u64>()?),
            "extra_addresses" => json!(val.split(',').map(|s| s.trim()).collect::<Vec<_>>()),
            _ => json!(val),
        };
        let mut r = json!({"op": "set_config"});
        r[key] = v;
        req(r).await?;
        if key == "port" {
            println!("The new port is used after Ripple restarts (`systemctl --user restart ripple`, or log out and in).");
        }
    }
    let r = req(json!({"op": "config"})).await?;
    let mut c = r["config"].clone();
    c["doorbell"]["key"] = json!("(hidden)");
    println!("{}", serde_json::to_string_pretty(&c)?);
    Ok(0)
}

/// Gives this user permission to set the wake alarm, now and at every boot (a udev rule), so check-in sleep works.
fn wake_setup() -> Result<i32> {
    use ripple::daemon::nap;
    let group = nix::unistd::Group::from_gid(nix::unistd::getgid()).ok().flatten().map(|g| g.name).ok_or_else(|| anyhow!("couldn't look up your group"))?;
    if !group.chars().all(|c| c.is_ascii_alphanumeric() || c == '_' || c == '-') {
        bail!("unexpected group name {group}");
    }
    if !std::path::Path::new(nap::ALARM).exists() {
        bail!("this computer has no wake alarm ({}), so it can't check in while asleep", nap::ALARM);
    }
    let rule_path = "/etc/udev/rules.d/60-ripple-wakealarm.rules";
    let installed = std::fs::read_to_string(rule_path).is_ok_and(|r| r == nap::udev_rule(&group));
    if nap::alarm_ready() && installed {
        println!("Already set up: Ripple can set the wake alarm, so the computer can sleep on a timer or check in while asleep.");
        return Ok(0);
    }
    println!("Ripple needs permission to set the computer's wake alarm (group {group}, file {rule_path}).");
    println!("sudo will ask for your password.");
    let script = format!(
        "printf '%s' \"$1\" > {rule_path} && chgrp {group} {alarm} && chmod g+w {alarm}",
        alarm = nap::ALARM
    );
    let ok = std::process::Command::new("sudo").args(["sh", "-c", &script, "sh", &nap::udev_rule(&group)]).status().map(|s| s.success()).unwrap_or(false);
    if !ok || !nap::alarm_ready() {
        bail!("setup didn't finish; nothing else was changed");
    }
    println!("Done. When you put this computer to sleep from the phone, you can now choose to have it wake up after a set");
    println!("time, or check in every few minutes so Wake works from any network.");
    Ok(0)
}

/// Restarts the Wi-Fi driver around sleep, on computers whose card needs it.
fn wifi_setup() -> Result<i32> {
    use ripple::daemon::wifi;
    let Some(driver) = wifi::driver() else { println!("This computer's Wi-Fi card doesn't need this. Nothing was changed."); return Ok(0) };
    let unit = wifi::unit(&driver);
    if std::fs::read_to_string(wifi::UNIT).is_ok_and(|u| u == unit) { println!("Already set up: the Wi-Fi driver ({driver}) restarts around sleep."); return Ok(0); }
    println!("Wi-Fi cards that use {driver} sometimes don't start again after sleep. This adds a small system service");
    println!("({}) that stops the driver before sleep and starts it again afterwards.", wifi::UNIT);
    println!("Wi-Fi is not interrupted now. sudo will ask for your password.");
    let script = format!("printf '%s' \"$1\" > {u} && systemctl daemon-reload && systemctl enable ripple-wifi-sleep.service", u = wifi::UNIT);
    let ok = std::process::Command::new("sudo").args(["sh", "-c", &script, "sh", &unit]).status().map(|s| s.success()).unwrap_or(false);
    if !ok { bail!("setup didn't finish"); }
    println!("Done. It counts from the next sleep on.");
    Ok(0)
}

async fn update_cmd(rest: Vec<String>) -> Result<i32> {
    let check_only = rest.iter().any(|a| a == "--check");
    let r = tokio::task::spawn_blocking(move || ripple::daemon::update::run(check_only)).await??;
    println!("{r}");
    Ok(0)
}

pub mod remote;
