//! Wi-Fi cards that can die in their sleep. MediaTek's mt79xx cards sometimes fail to start their firmware again after a suspend, more so when
//! they were asked to stay half awake for wake-up packets, and then only cutting the power brings them back. So those are not asked to, and
//! `ripple wifi-setup` lets go of the driver before sleep and starts it fresh afterwards.

use std::path::Path;

pub const UNIT: &str = "/etc/systemd/system/ripple-wifi-sleep.service";

/// The driver of a network card, when it is one of these.
pub fn fragile(name: &str) -> Option<String> {
    let link = std::fs::read_link(format!("/sys/class/net/{name}/device/driver")).ok()?;
    let driver = link.file_name()?.to_string_lossy().to_string();
    is_fragile(&driver).then_some(driver)
}

fn is_fragile(driver: &str) -> bool { driver.starts_with("mt79") && driver.ends_with('e') && driver.chars().all(|c| c.is_ascii_alphanumeric()) }

fn cards() -> Vec<(String, String)> {
    std::fs::read_dir("/sys/class/net").map(|d| d.flatten().filter_map(|e| { let n = e.file_name().to_string_lossy().to_string(); fragile(&n).map(|d| (n, d)) }).collect()).unwrap_or_default()
}

pub fn driver() -> Option<String> { cards().into_iter().next().map(|c| c.1) }

pub fn protected() -> bool { Path::new(UNIT).exists() }

/// Runs before sleep and, when sleep ends, its ExecStop. A card that doesn't show up again is taken off the bus and looked for once more.
pub fn unit(driver: &str) -> String {
    format!(r#"# Written by `ripple wifi-setup`. To undo: sudo systemctl disable --now ripple-wifi-sleep; sudo rm {UNIT}
[Unit]
Description=Restart the Wi-Fi driver around sleep (Ripple)
Before=sleep.target
StopWhenUnneeded=yes

[Service]
Type=oneshot
RemainAfterExit=yes
TimeoutStartSec=10
TimeoutStopSec=40
ExecStart=-/bin/sh -c 'modprobe -r {driver}'
ExecStop=-/bin/sh -c 'up() {{ i=0; while [ $$i -lt 8 ]; do ls -d /sys/class/net/*/wireless >/dev/null 2>&1 && return 0; i=$$((i+1)); sleep 1; done; return 1; }}; modprobe {driver}; up && exit 0; for d in /sys/bus/pci/devices/*; do [ "$$(cat $$d/vendor)" = 0x14c3 ] && [ "$$(cat $$d/class)" = 0x028000 ] && echo 1 > $$d/remove; done; sleep 1; echo 1 > /sys/bus/pci/rescan; modprobe {driver}; up'

[Install]
WantedBy=sleep.target
"#)
}

fn connected() -> bool { cards().iter().any(|(n, _)| std::fs::read_to_string(format!("/sys/class/net/{n}/operstate")).is_ok_and(|s| s.trim() == "up")) }

static WAS_UP: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);

pub fn before_sleep() { WAS_UP.store(connected(), std::sync::atomic::Ordering::SeqCst); }

/// Says so on the computer's screen when its Wi-Fi did not survive: restarting doesn't help, and nothing else tells you that.
pub fn after_sleep() {
    if !WAS_UP.swap(false, std::sync::atomic::Ordering::SeqCst) { return; }
    std::thread::spawn(|| {
        for _ in 0..30 { std::thread::sleep(std::time::Duration::from_secs(2)); if connected() { return; } }
        eprintln!("ripple: Wi-Fi did not come back after sleep");
        let _ = std::process::Command::new("notify-send").args(["-u", "critical", "-a", "Ripple", "Wi-Fi didn't come back after sleep",
            "If it can't be turned on, the card itself is stuck. Restarting doesn't help: shut down, switch off the power for ten seconds, then start again. “ripple wifi-setup” makes this less likely."]).status();
    });
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn only_the_cards_that_need_it() {
        assert!(is_fragile("mt7921e") && is_fragile("mt7925e"));
        assert!(!is_fragile("iwlwifi") && !is_fragile("r8169") && !is_fragile("mt7921u") && !is_fragile("mt7921e; rm"));
        let u = unit("mt7921e");
        assert!(u.contains("modprobe -r mt7921e") && !u.contains("{{"));
        // A single $ would be filled in by systemd before the shell sees it.
        assert!(!u.replace("$$", "").contains('$'));
    }
}
