//! Tells the phones when this computer goes to sleep, shuts down or restarts, and when it is back, so they can say so instead of knocking
//! on a door nobody can answer.
//!
//! systemd-logind announces both, and waits a moment for programs that asked it to (a "delay" lock). Phones that are connected are told over
//! their connection; for the others an encrypted note is left on the doorbell relay, where they look when they can't get through.

use super::Daemon;
use futures_util::StreamExt;
use serde_json::json;
use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::Duration;

#[zbus::proxy(interface = "org.freedesktop.login1.Manager", default_service = "org.freedesktop.login1", default_path = "/org/freedesktop/login1")]
trait Login {
    fn inhibit(&self, what: &str, who: &str, why: &str, mode: &str) -> zbus::Result<zbus::zvariant::OwnedFd>;
    #[zbus(signal)]
    fn prepare_for_sleep(&self, start: bool) -> zbus::Result<()>;
    #[zbus(signal)]
    fn prepare_for_shutdown(&self, start: bool) -> zbus::Result<()>;
    /// The same with the kind of shutdown, on newer systems.
    #[zbus(signal)]
    fn prepare_for_shutdown_with_metadata(&self, start: bool, metadata: std::collections::HashMap<String, zbus::zvariant::OwnedValue>) -> zbus::Result<()>;
}

/// When the last goodbye was said (0: it is up, as far as phones know).
static LEFT: AtomicU64 = AtomicU64::new(0);
static WHY: std::sync::Mutex<String> = std::sync::Mutex::new(String::new());

/// The goodbye for a phone that connects in the few seconds between saying it and going down. Not later: during a check-in sleep a phone
/// that gets through is there to wake the computer.
pub fn leaving() -> Option<serde_json::Value> {
    let at = LEFT.load(Ordering::SeqCst);
    (at != 0 && crate::util::now_secs().saturating_sub(at) < 10).then(|| json!({"event": "going", "why": *WHY.lock().unwrap(), "at": at}))
}

/// Leaves a note on the relay. Blocking, at most about `patience`.
fn note(d: &Daemon, msg: serde_json::Value, patience: Duration) {
    let Some(bell) = d.info().doorbell else { return };
    if let Err(e) = bell.ring_until(&msg, patience) { eprintln!("ripple: couldn't tell phones about it: {e}"); }
}

/// `why`: "sleep", "shutdown" or "restart".
async fn goodbye(d: &Arc<Daemon>, why: &str) {
    // Check-in sleep wakes and sleeps again many times: once is enough.
    if LEFT.load(Ordering::SeqCst) != 0 { return; }
    *WHY.lock().unwrap() = why.to_string();
    if why == "sleep" { super::wifi::before_sleep(); }
    LEFT.store(crate::util::now_secs(), Ordering::SeqCst);
    let at = crate::util::now_secs();
    eprintln!("ripple: telling phones: {why}");
    let _ = d.events.send(json!({"event": "going", "why": why, "at": at}));
    let (d2, why) = (d.clone(), why.to_string());
    let from = d.id.fingerprint();
    let sent = tokio::task::spawn_blocking(move || note(&d2, json!({"t": "bye", "from": from, "why": why, "ts": at}), Duration::from_secs(2)));
    // logind waits five seconds at most; the connected phones need a moment too.
    let _ = tokio::join!(tokio::time::timeout(Duration::from_millis(3500), sent), tokio::time::sleep(Duration::from_millis(400)));
}

fn back(d: &Arc<Daemon>) {
    LEFT.store(0, Ordering::SeqCst);
    super::wifi::after_sleep();
    let d = d.clone();
    let from = d.id.fingerprint();
    // The network needs a moment after waking up.
    std::thread::spawn(move || {
        for wait in [2u64, 6, 15, 40] {
            std::thread::sleep(Duration::from_secs(wait));
            if LEFT.load(Ordering::SeqCst) != 0 { return; }
            let Some(bell) = d.info().doorbell else { return };
            if bell.ring(&json!({"t": "up", "from": from, "ts": crate::util::now_secs()})).is_ok() { return; }
        }
    });
}

/// "restart" when the computer will come back by itself.
fn shutdown_kind() -> &'static str {
    let jobs = std::process::Command::new("systemctl").args(["list-jobs", "--no-legend", "--plain"]).output()
        .map(|o| String::from_utf8_lossy(&o.stdout).to_string()).unwrap_or_default();
    if ["reboot.target", "kexec.target", "soft-reboot.target"].iter().any(|t| jobs.contains(t)) { "restart" } else { "shutdown" }
}

async fn follow(d: &Arc<Daemon>) -> zbus::Result<()> {
    let bus = zbus::Connection::system().await?;
    let login = LoginProxy::new(&bus).await?;
    let mut sleeps = login.receive_prepare_for_sleep().await?;
    let mut shutdowns = login.receive_prepare_for_shutdown().await?;
    let mut kinds = login.receive_prepare_for_shutdown_with_metadata().await?;
    let take = || async { login.inhibit("sleep:shutdown", "Ripple", "Telling your phone that this computer is going away", "delay").await.ok() };
    let mut lock = take().await;
    let mut again = tokio::time::interval(Duration::from_secs(5));
    again.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    loop {
        tokio::select! {
            // logind may not have been ready (early at boot, or restarting): without the lock the computer could be gone before phones are told.
            _ = again.tick(), if lock.is_none() && LEFT.load(Ordering::SeqCst) == 0 => { lock = take().await; }
            Some(s) = sleeps.next() => {
                if s.args().is_ok_and(|a| a.start) { goodbye(d, "sleep").await; lock = None; }
                else {
                    lock = take().await;
                    // During check-in sleep nap.rs says when it really stays awake.
                    if !super::nap::napping() { back(d); }
                }
            }
            Some(s) = shutdowns.next() => {
                if s.args().is_ok_and(|a| a.start) {
                    let kind = match tokio::time::timeout(Duration::from_millis(250), kinds.next()).await {
                        Ok(Some(m)) => match m.args().ok().and_then(|a| a.metadata.get("type").and_then(|t| String::try_from(t.try_clone().ok()?).ok())).as_deref() {
                            Some("reboot" | "kexec" | "soft-reboot") => "restart",
                            _ => "shutdown",
                        },
                        _ => shutdown_kind(),
                    };
                    goodbye(d, kind).await; lock = None;
                } else {
                    let _ = tokio::time::timeout(Duration::from_millis(250), kinds.next()).await;
                    back(d); lock = take().await;
                }
            }
            else => return Ok(()),
        }
        let _ = &lock;
    }
}

/// Called by nap.rs when a check-in sleep ends and the computer stays awake.
pub fn awake(d: &Arc<Daemon>) {
    if LEFT.load(Ordering::SeqCst) != 0 { back(d); }
}

/// `continued`: this is the same service in a new version, so nobody was gone.
pub fn start(d: Arc<Daemon>, continued: bool) {
    if !continued { back(&d); }
    tokio::spawn(async move {
        loop {
            if let Err(e) = follow(&d).await { eprintln!("ripple: can't hear about sleep and shutdown ({e}); trying again later"); }
            tokio::time::sleep(Duration::from_secs(300)).await;
        }
    });
}
