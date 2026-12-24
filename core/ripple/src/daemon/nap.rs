//! Timed sleep and check-in sleep: real sleep (fans off, a few watts) that ends when you chose, or can be ended from anywhere.
//!
//! A sleeping computer runs no software, so it cannot hear the phone. A magic packet only travels on the home network, and a
//! Wi-Fi-only computer with no other computer at home has nobody to send one for a phone that is away. So each sleep can carry
//! a plan, picked on the phone: wake up for good after a set time, and/or check in every N minutes. A check-in wakes for a few
//! seconds, asks the doorbell relay whether a paired phone left a "wake" message since it went to sleep, and sleeps again if not.
//! Both use the computer's own hardware alarm clock (the RTC wake alarm). With no plan it is plain sleep.
//!
//! It tells the alarm from a person (keyboard, power button) or a magic packet by the time: the alarm can only have woken it
//! at or after the time it was set for. Anything earlier was something else, and then it stays awake.
//!
//! Writing the alarm needs permission on /sys/class/rtc/rtc0/wakealarm, which only root has by default: `ripple wake-setup`
//! gives it to this user once (a udev rule, so it lasts across reboots). Without it, sleep is plain sleep.

use super::Daemon;
use serde_json::Value;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{Duration, Instant};

pub const ALARM: &str = "/sys/class/rtc/rtc0/wakealarm";
static NAPPING: AtomicBool = AtomicBool::new(false);

/// True from the moment a phone asked for sleep until the computer stays awake again, also during its check-ins.
pub fn napping() -> bool { NAPPING.load(Ordering::SeqCst) }

/// True when this user may set the wake alarm.
pub fn alarm_ready() -> bool {
    std::fs::OpenOptions::new().write(true).open(ALARM).is_ok()
}

/// How a sleep should end, chosen each time the computer is put to sleep.
#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub struct Plan {
    /// Wake briefly this often (seconds) to look for a wake message from a phone; 0 = never.
    pub checkin: u64,
    /// Wake for good this many seconds from now; 0 = not on a timer.
    pub wake_after: u64,
}

impl Plan {
    pub fn needs_alarm(&self) -> bool {
        self.checkin > 0 || self.wake_after > 0
    }

    /// How the phone or the CLI says it, e.g. "checks in every 10 min, wakes up in 2 h".
    pub fn describe(&self) -> String {
        let mut parts = vec![];
        if self.checkin > 0 {
            parts.push(format!("checks in every {}", span(self.checkin)));
        }
        if self.wake_after > 0 {
            parts.push(format!("wakes up by itself in {}", span(self.wake_after)));
        }
        if parts.is_empty() { "sleeps until the power button, a key or wake-on-LAN wakes it".into() } else { parts.join(", ") }
    }
}

/// The plan in a power request ("checkin_minutes", "wake_after_minutes"); a missing check-in uses the computer's setting.
pub fn plan_from(d: &Daemon, req: &Value) -> Plan {
    let checkin = req["checkin_minutes"].as_u64().unwrap_or_else(|| d.cfg.read().unwrap().checkin_minutes);
    let wake_after = req["wake_after_minutes"].as_u64().unwrap_or(0);
    // Check-ins read the doorbell; without it they could never hear anything.
    let checkin = if d.cfg.read().unwrap().doorbell_enabled { checkin.min(24 * 60) } else { 0 };
    Plan { checkin: checkin * 60, wake_after: wake_after.min(7 * 24 * 60) * 60 }
}

fn set_alarm(at: u64) -> std::io::Result<()> {
    // The kernel refuses a new alarm while one is set: clear it first.
    std::fs::write(ALARM, "0")?;
    std::fs::write(ALARM, at.to_string())
}

fn clear_alarm() {
    let _ = std::fs::write(ALARM, "0");
}

fn clock(id: libc::clockid_t) -> Duration {
    let mut t = libc::timespec { tv_sec: 0, tv_nsec: 0 };
    // SAFETY: clock_gettime only writes into the timespec it is given.
    unsafe { libc::clock_gettime(id, &mut t) };
    Duration::new(t.tv_sec as u64, t.tv_nsec as u32)
}

/// How long the computer has been suspended in total since boot. The monotonic clock stops while suspended and the boot-time
/// clock does not, so this grows exactly when it slept.
fn suspended_total() -> Duration {
    clock(libc::CLOCK_BOOTTIME).saturating_sub(clock(libc::CLOCK_MONOTONIC))
}

/// Puts the computer to sleep with this plan, after a moment so the reply reaches the phone first. Err when the plan needs the
/// wake alarm and this user may not set it.
pub fn start(d: Arc<Daemon>, plan: Plan) -> Result<(), String> {
    if plan.needs_alarm() && !alarm_ready() {
        return Err("Ripple can't set this computer's wake alarm yet. Run `ripple wake-setup` on the computer once, or choose plain sleep".into());
    }
    if NAPPING.swap(true, Ordering::SeqCst) {
        // Already going to sleep (asked twice): nothing more to do.
        return Ok(());
    }
    std::thread::spawn(move || {
        std::thread::sleep(Duration::from_millis(1500));
        if plan.needs_alarm() {
            run(&d, plan);
        } else {
            let _ = std::process::Command::new("systemctl").arg("suspend").status();
        }
        NAPPING.store(false, Ordering::SeqCst);
        super::going::awake(&d);
    });
    Ok(())
}

fn run(d: &Arc<Daemon>, plan: Plan) {
    let since = crate::util::now_secs();
    let wake_at = (plan.wake_after > 0).then(|| since + plan.wake_after);
    eprintln!("ripple: going to sleep; it {}", plan.describe());
    let mut checkins = 0u32;
    loop {
        let now = crate::util::now_secs();
        let next_checkin = (plan.checkin > 0).then(|| now + plan.checkin);
        let Some(at) = [next_checkin, wake_at].into_iter().flatten().min() else { return };
        if let Err(e) = set_alarm(at) {
            eprintln!("ripple: couldn't set the wake alarm ({e}); staying awake");
            return;
        }
        let before = suspended_total();
        let asked = std::process::Command::new("systemctl").arg("suspend").status().map(|s| s.success()).unwrap_or(false);
        // `systemctl suspend` can return before or after the sleep, depending on the system: wait until it has really slept.
        let t0 = Instant::now();
        while suspended_total().saturating_sub(before) < Duration::from_secs(1) {
            if !asked || t0.elapsed() > Duration::from_secs(90) {
                eprintln!("ripple: the computer did not go to sleep{}; staying awake", if asked { "" } else { " (suspend was refused)" });
                clear_alarm();
                return;
            }
            std::thread::sleep(Duration::from_millis(250));
        }
        let now = crate::util::now_secs();
        if now + 2 < at {
            // Woken before the alarm: a person at the computer, or a magic packet from the home network.
            clear_alarm();
            eprintln!("ripple: woken after {} (keyboard, power button or wake-on-LAN); staying awake", span(now.saturating_sub(since)));
            return;
        }
        if wake_at.is_some_and(|w| now + 2 >= w) {
            eprintln!("ripple: slept the {} it was asked to; staying awake", span(plan.wake_after));
            return;
        }
        checkins += 1;
        // The screen comes on with the computer: keep it dark during a check-in.
        let _ = std::process::Command::new("sh").args(["-c", "(xset dpms force off || true) 2>/dev/null"]).status();
        if let Some(by) = wake_requested(d, since) {
            eprintln!("ripple: {by} asked this computer to wake up (check-in {checkins}, asleep {}); staying awake", span(now.saturating_sub(since)));
            let _ = std::process::Command::new("sh").args(["-c", "(xset dpms force on || true) 2>/dev/null"]).status();
            return;
        }
        if checkins == 1 || checkins % 12 == 0 {
            eprintln!("ripple: check-in {checkins}: nobody asked to wake it; back to sleep");
        }
    }
}

/// Asks the doorbell relay whether a paired phone left a "wake" message since `since`. Gives up after about 30 seconds (Wi-Fi
/// that did not come back) so a broken network cannot keep the computer awake. Returns the name of the phone that asked.
pub fn wake_requested(d: &Arc<Daemon>, since: u64) -> Option<String> {
    let bell = d.info().doorbell?;
    let t0 = Instant::now();
    let mut wait = Duration::from_millis(500);
    loop {
        match bell.poll(since.saturating_sub(5)) {
            Ok(msgs) => return msgs.iter().find_map(|m| is_wake(d, m, since)),
            Err(e) if t0.elapsed() > Duration::from_secs(30) => {
                eprintln!("ripple: check-in couldn't reach the doorbell relay ({e})");
                return None;
            }
            Err(_) => {
                std::thread::sleep(wait);
                wait = (wait * 2).min(Duration::from_secs(4));
            }
        }
    }
}

/// The name of the phone, when `m` is a wake message from a paired phone sent after the computer went to sleep.
fn is_wake(d: &Daemon, m: &Value, since: u64) -> Option<String> {
    if m["t"] != "wake" {
        return None;
    }
    let from = m["from"].as_str()?;
    let ts = m["ts"].as_u64()?;
    // The phone's clock may be off by a little; a wake sent well before the sleep began is stale.
    if !d.is_trusted(from) || ts + 60 < since {
        return None;
    }
    Some(d.devices.lock().unwrap().iter().find(|x| crate::util::ct_eq(&x.fp, from)).map(|x| x.name.clone()).unwrap_or_else(|| "A phone".into()))
}

fn span(s: u64) -> String {
    match s {
        0..=119 => format!("{s} s"),
        120..=7199 => format!("{} min", s / 60),
        _ => format!("{:.1} h", s as f64 / 3600.0),
    }
}

/// The udev rule `ripple wake-setup` installs: lets `group` set the wake alarm, at every boot.
pub fn udev_rule(group: &str) -> String {
    format!("# Installed by `ripple wake-setup`: lets Ripple set the computer's wake alarm, so it can check in while asleep.\nACTION==\"add\", SUBSYSTEM==\"rtc\", KERNEL==\"rtc0\", RUN+=\"/usr/bin/chgrp {group} /sys%p/wakealarm\", RUN+=\"/usr/bin/chmod g+w /sys%p/wakealarm\"\n")
}
