//! Moves the running service to a newly installed version without stopping anything in the terminals.
//!
//! The service replaces itself in place (exec): same process, same child programs, and the terminals' file descriptors stay open across
//! it. What the new version can't see for itself (screens, names, monitors) is written to an anonymous file whose descriptor it is given.
//! Before that, the new version is started once on the side to read that same state back, so one that doesn't work is never switched to;
//! and if it still fails while taking over, it hands everything back to a kept copy of the old one.

use super::{Daemon, update};
use crate::proto;
use anyhow::{Context, Result, anyhow, bail};
use serde_json::{Value, json};
use std::ffi::CString;
use std::os::fd::RawFd;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use tokio::io::AsyncWrite;

/// Raised when the state changes in a way older versions can't read.
const FORMAT: u64 = 1;
const STATE: &str = "RIPPLE_HANDOVER";
const BACK: &str = "RIPPLE_HANDOVER_BACK";

fn memfd(data: &[u8]) -> Result<RawFd> {
    let fd = unsafe { libc::memfd_create(c"ripple-handover".as_ptr(), 0) };
    if fd < 0 { bail!("couldn't set aside memory for the switch"); }
    let mut at = 0;
    while at < data.len() {
        let n = unsafe { libc::write(fd, data[at..].as_ptr() as *const _, data.len() - at) };
        if n <= 0 { unsafe { libc::close(fd) }; bail!("couldn't write the state for the switch"); }
        at += n as usize;
    }
    Ok(fd)
}

fn read_state(fd: RawFd) -> Result<Value> {
    let mut out = vec![];
    let mut buf = vec![0u8; 256 * 1024];
    loop {
        let n = unsafe { libc::pread(fd, buf.as_mut_ptr() as *mut _, buf.len(), out.len() as i64) };
        if n < 0 { bail!("the state from the previous version can't be read"); }
        if n == 0 { break; }
        out.extend_from_slice(&buf[..n as usize]);
    }
    let v: Value = serde_json::from_slice(&out).context("the state from the previous version is damaged")?;
    if v["format"].as_u64() != Some(FORMAT) { bail!("the state from the previous version has another format"); }
    Ok(v)
}

/// `ripple handover-check`: run by the old version with the state on standard input, to see that this one works and understands it.
pub fn check() -> Result<()> {
    let v = read_state(0)?;
    let sessions = v["sessions"].as_array().context("no list of sessions")?;
    for s in sessions {
        if s["fd"].as_i64().is_none() || s["pid"].as_i64().is_none() { bail!("a session can't be taken over"); }
    }
    let raw = std::fs::read(super::config_dir().join("config.json"))?;
    serde_json::from_slice::<super::Config>(&raw).context("the settings can't be read")?;
    println!("ok {}", sessions.len());
    Ok(())
}

/// The state left by the version before this one, when this process is its continuation.
pub fn incoming() -> Option<Result<Value>> {
    let fd: RawFd = std::env::var(STATE).ok()?.parse().ok()?;
    Some(read_state(fd))
}

/// Taking over worked: forget where the state came from, so programs started from here don't inherit it.
pub fn settled() {
    if let Some(fd) = std::env::var(STATE).ok().and_then(|v| v.parse::<RawFd>().ok()) { unsafe { libc::close(fd) }; }
    // Safe: called once while starting, before any session or worker reads the environment.
    unsafe { std::env::remove_var(STATE); std::env::remove_var(BACK); }
}

/// Taking over failed: go back to the version before this one, which still has everything it needs in the same file.
pub fn go_back(v: Option<&Value>, why: &anyhow::Error) {
    let Ok(back) = std::env::var(BACK) else { return };
    let Some(fd) = std::env::var(STATE).ok().and_then(|v| v.parse::<RawFd>().ok()) else { return };
    eprintln!("ripple: {} couldn't take over ({why:#}); going back to the previous version", crate::VERSION);
    for s in v.and_then(|v| v["sessions"].as_array()).into_iter().flatten() { if let Some(f) = s["fd"].as_i64() { keep_open(f as RawFd, true); } }
    let _ = exec(Path::new(&back), fd, None);
}

fn keep_open(fd: RawFd, keep: bool) {
    unsafe { libc::fcntl(fd, libc::F_SETFD, if keep { 0 } else { libc::FD_CLOEXEC }) };
}

/// Becomes `exe`. Only returns if that couldn't be started.
fn exec(exe: &Path, state: RawFd, back: Option<&Path>) -> std::io::Error {
    use std::os::unix::ffi::OsStrExt;
    let c = |b: &[u8]| CString::new(b.to_vec()).unwrap_or_default();
    let path = c(exe.as_os_str().as_bytes());
    let mut args = vec![path.clone()];
    args.extend(std::env::args_os().skip(1).map(|a| c(a.as_bytes())));
    let mut env: Vec<CString> = std::env::vars_os().filter(|(k, _)| k != STATE && k != BACK)
        .map(|(k, v)| c(&[k.as_bytes(), b"=", v.as_bytes()].concat())).collect();
    env.push(c(format!("{STATE}={state}").as_bytes()));
    if let Some(b) = back { env.push(c(&[BACK.as_bytes(), b"=", b.as_os_str().as_bytes()].concat())); }
    let ptrs = |v: &[CString]| v.iter().map(|s| s.as_ptr()).chain([std::ptr::null()]).collect::<Vec<_>>();
    let (a, e) = (ptrs(&args), ptrs(&env));
    unsafe { libc::execve(path.as_ptr(), a.as_ptr(), e.as_ptr()) };
    std::io::Error::last_os_error()
}

fn state(d: &Arc<Daemon>) -> Value {
    let sessions: Vec<_> = d.sessions.lock().unwrap().values().cloned().collect();
    json!({"format": FORMAT, "from": crate::VERSION, "next_id": d.next_id(), "sessions": sessions.iter().map(|s| s.handover()).collect::<Vec<_>>(),
        "env": d.session_env.lock().unwrap().clone(), "clips": d.clips.lock().unwrap().clone(), "monitors": d.monitors.handover()})
}

/// Starts the new version on the side and lets it read the state as it is now.
fn try_out(exe: &Path, d: &Arc<Daemon>) -> Result<()> {
    use std::os::fd::FromRawFd;
    let v = state(d);
    for s in v["sessions"].as_array().into_iter().flatten() { if let Some(f) = s["fd"].as_i64() { keep_open(f as RawFd, false); } }
    let fd = memfd(&serde_json::to_vec(&v)?)?;
    let input = unsafe { std::process::Stdio::from_raw_fd(fd) };
    let out = std::process::Command::new(exe).arg("handover-check").stdin(input).output().with_context(|| format!("{} doesn't start", exe.display()))?;
    if !out.status.success() || !out.stdout.starts_with(b"ok") {
        bail!("{}", String::from_utf8_lossy(&out.stderr).trim().lines().last().unwrap_or("it can't take over from this version").to_string());
    }
    Ok(())
}

/// Switches to `exe`. Doesn't return when it works.
fn switch(d: &Arc<Daemon>, exe: &Path, back: &Path) -> anyhow::Error {
    d.save_sessions();
    let sessions: Vec<_> = d.sessions.lock().unwrap().values().cloned().collect();
    // From here nothing more is read from the terminals; what programs write waits there for the new version.
    let _holds: Vec<_> = sessions.iter().map(|s| s.hold()).collect();
    let made = serde_json::to_vec(&state(d)).map_err(anyhow::Error::from).and_then(|b| memfd(&b));
    let fd = match made { Ok(fd) => fd, Err(e) => return e };
    let first = exec(exe, fd, Some(back));
    // It was started a moment ago to try it out, so this is close to impossible. Continue as a fresh copy of this version.
    let second = exec(Path::new("/proc/self/exe"), fd, None);
    anyhow!("the switch failed: {first}; {second}")
}

/// {"op": "update"}: brings this computer to the newest version and carries on in it. Progress is sent as {"step": "..."} lines, then
/// {"ok", "from", "to", "switching"} or {"error"}. "check": only look. "reload": don't download, just move to what is installed.
pub async fn update<W>(d: Arc<Daemon>, req: Value, mut w: W) -> Result<()>
where
    W: AsyncWrite + Unpin + Send + 'static,
{
    static BUSY: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());
    let Ok(_one) = BUSY.try_lock() else {
        return proto::write_json(&mut w, &json!({"error": "This computer is already updating Ripple"})).await;
    };
    let (tx, mut rx) = tokio::sync::mpsc::unbounded_channel::<String>();
    let check = req["check"].as_bool().unwrap_or(false);
    let reload = req["reload"].as_bool().unwrap_or(false);
    let d2 = d.clone();
    let work = tokio::task::spawn_blocking(move || -> Result<(String, Option<(PathBuf, PathBuf)>)> {
        let say = |s: &str| { let _ = tx.send(s.to_string()); };
        let exe = update::installed().ok_or_else(|| anyhow!("can't tell where Ripple is installed"))?;
        let mut to = update::version_of(&exe).unwrap_or_else(|_| "0".into());
        // The copy to go back to: exactly what is running now, whatever has happened to its file since.
        let back = super::config_dir().join("ripple.previous");
        if !check {
            say("Keeping a copy of the version that works now");
            let tmp = back.with_extension("new");
            std::fs::copy("/proc/self/exe", &tmp).and_then(|_| {
                use std::os::unix::fs::PermissionsExt;
                std::fs::set_permissions(&tmp, std::fs::Permissions::from_mode(0o755))?;
                std::fs::rename(&tmp, &back)
            }).context("couldn't keep a copy of the current version, so nothing was changed")?;
        }
        if !reload {
            say("Asking GitHub for the newest version");
            let rel = update::latest()?;
            if update::newer(&rel.version, &to) {
                if check { return Ok((rel.version, None)); }
                update::install(&rel, &say)?;
                to = rel.version;
            }
        }
        if check || (!reload && !update::newer(&to, crate::VERSION)) { return Ok((to, None)); }
        say(&format!("Trying out Ripple {to} before switching"));
        let tried = update::version_of(&exe).and_then(|v| if reload || v == to { Ok(()) } else { Err(anyhow!("the installed program says it is {v}")) }).and_then(|_| try_out(&exe, &d2));
        if let Err(e) = tried {
            // Put the working program back where it was, so a later restart of the service can't start the broken one either.
            if !reload {
                let tmp = exe.with_file_name(".ripple.back");
                let _ = std::fs::copy(&back, &tmp).and_then(|_| std::fs::rename(&tmp, &exe));
            }
            return Err(e.context(format!("Ripple {to} was not switched to, and {} keeps running", crate::VERSION)));
        }
        Ok((to, Some((exe, back))))
    });
    while let Some(s) = rx.recv().await { let _ = proto::write_json(&mut w, &json!({"step": s})).await; }
    let (to, go) = match work.await.map_err(anyhow::Error::from).and_then(|r| r) {
        Ok(v) => v,
        Err(e) => return proto::write_json(&mut w, &json!({"error": format!("{e:#}")})).await,
    };
    let sessions = d.sessions.lock().unwrap().len();
    let newer = update::newer(&to, crate::VERSION);
    proto::write_json(&mut w, &json!({"ok": true, "from": crate::VERSION, "to": to, "newer": newer, "switching": go.is_some(), "sessions": sessions})).await?;
    use tokio::io::AsyncWriteExt;
    let _ = w.shutdown().await;
    let Some((exe, back)) = go else { return Ok(()) };
    // Its own task: the phone that asked may drop its connection, and the switch still has to finish.
    tokio::spawn(async move {
        tokio::time::sleep(std::time::Duration::from_millis(400)).await;
        // Say goodbye, so phones reconnect at once instead of waiting until the silence looks like a dead connection.
        let ep = d.endpoint.lock().unwrap().take();
        if let Some((ep, _)) = ep {
            ep.close(0u32.into(), b"restarting");
            let _ = tokio::time::timeout(std::time::Duration::from_millis(800), ep.wait_idle()).await;
        }
        let e = tokio::task::spawn_blocking(move || switch(&d, &exe, &back)).await;
        eprintln!("ripple: {e:?}");
    });
    Ok(())
}
