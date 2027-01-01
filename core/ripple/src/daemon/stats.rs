//! Resource usage of this computer and power actions (sleep, lock), read straight from /proc and /sys.

use serde_json::{Value, json};
use std::sync::Mutex;
use std::time::{Duration, Instant};

#[derive(Clone, Copy, Default)]
struct Sample {
    idle: u64,
    total: u64,
    rx: u64,
    tx: u64,
}

static LAST: Mutex<Option<(Instant, Sample)>> = Mutex::new(None);

fn read(path: &str) -> String {
    std::fs::read_to_string(path).unwrap_or_default()
}

fn cpu_counters() -> (u64, u64) {
    let text = read("/proc/stat");
    let line = text.lines().next().unwrap_or("");
    let nums: Vec<u64> = line.split_whitespace().skip(1).filter_map(|x| x.parse().ok()).collect();
    if nums.len() < 5 {
        return (0, 0);
    }
    // idle + iowait count as idle; guest time is already inside user/nice.
    let idle = nums[3] + nums.get(4).copied().unwrap_or(0);
    let total: u64 = nums.iter().take(8).sum();
    (idle, total)
}

fn net_counters() -> (u64, u64) {
    let (mut rx, mut tx) = (0u64, 0u64);
    for l in read("/proc/net/dev").lines().skip(2) {
        let Some((name, rest)) = l.split_once(':') else { continue };
        let name = name.trim();
        if name == "lo" || name.starts_with("docker") || name.starts_with("veth") || name.starts_with("br-") {
            continue;
        }
        let f: Vec<u64> = rest.split_whitespace().filter_map(|x| x.parse().ok()).collect();
        if f.len() >= 9 {
            rx += f[0];
            tx += f[8];
        }
    }
    (rx, tx)
}

fn sample() -> Sample {
    let (idle, total) = cpu_counters();
    let (rx, tx) = net_counters();
    Sample { idle, total, rx, tx }
}

fn meminfo() -> (u64, u64, u64, u64) {
    let text = read("/proc/meminfo");
    let get = |k: &str| -> u64 {
        text.lines().find(|l| l.starts_with(k)).and_then(|l| l.split_whitespace().nth(1)).and_then(|v| v.parse::<u64>().ok()).unwrap_or(0) * 1024
    };
    (get("MemTotal:"), get("MemAvailable:"), get("SwapTotal:"), get("SwapFree:"))
}

/// Hottest CPU-ish temperature in °C.
fn temperature() -> Option<f64> {
    let mut best: Option<f64> = None;
    let mut consider = |v: f64| {
        if (1.0..130.0).contains(&v) {
            best = Some(best.map_or(v, |b: f64| b.max(v)));
        }
    };
    if let Ok(dir) = std::fs::read_dir("/sys/class/hwmon") {
        for h in dir.flatten() {
            let p = h.path();
            let name = read(&p.join("name").to_string_lossy());
            let name = name.trim();
            if !["k10temp", "coretemp", "zenpower", "cpu_thermal", "acpitz"].contains(&name) {
                continue;
            }
            if let Ok(files) = std::fs::read_dir(&p) {
                for f in files.flatten() {
                    let n = f.file_name().to_string_lossy().to_string();
                    if n.starts_with("temp") && n.ends_with("_input") {
                        if let Ok(v) = read(&f.path().to_string_lossy()).trim().parse::<f64>() {
                            consider(v / 1000.0);
                        }
                    }
                }
            }
        }
    }
    best
}

/// Busiest GPU's load in percent (AMD exposes it in sysfs; NVIDIA through nvidia-smi).
fn gpu_busy() -> Option<u32> {
    let mut best: Option<u32> = None;
    if let Ok(dir) = std::fs::read_dir("/sys/class/drm") {
        for c in dir.flatten() {
            let n = c.file_name().to_string_lossy().to_string();
            if n.starts_with("card") && !n.contains('-') {
                if let Ok(v) = read(&c.path().join("device/gpu_busy_percent").to_string_lossy()).trim().parse::<u32>() {
                    best = Some(best.map_or(v, |b| b.max(v)));
                }
            }
        }
    }
    if best.is_none() {
        if let Ok(o) = std::process::Command::new("nvidia-smi").args(["--query-gpu=utilization.gpu", "--format=csv,noheader,nounits"]).output() {
            if o.status.success() {
                best = String::from_utf8_lossy(&o.stdout).lines().filter_map(|l| l.trim().parse::<u32>().ok()).max();
            }
        }
    }
    best
}

fn disk_root() -> (u64, u64) {
    unsafe {
        let mut st: libc::statvfs = std::mem::zeroed();
        let p = std::ffi::CString::new("/").unwrap();
        if libc::statvfs(p.as_ptr(), &mut st) == 0 {
            let bs = st.f_frsize as u64;
            return (st.f_blocks as u64 * bs, st.f_bavail as u64 * bs);
        }
    }
    (0, 0)
}

/// Current usage. Rates come from the difference to the previous call (or a short sample the first time).
pub async fn stats() -> Value {
    let prev = *LAST.lock().unwrap();
    let (since, a) = match prev {
        Some((t, s)) if t.elapsed() < Duration::from_secs(8) && t.elapsed() > Duration::from_millis(400) => (t, s),
        _ => {
            let s = sample();
            tokio::time::sleep(Duration::from_millis(350)).await;
            (Instant::now() - Duration::from_millis(350), s)
        }
    };
    let b = sample();
    let secs = since.elapsed().as_secs_f64().max(0.1);
    *LAST.lock().unwrap() = Some((Instant::now(), b));
    let dt = b.total.saturating_sub(a.total).max(1) as f64;
    let cpu = (100.0 * (1.0 - b.idle.saturating_sub(a.idle) as f64 / dt)).clamp(0.0, 100.0);
    let (mt, ma, st, sf) = meminfo();
    let (dtot, dfree) = disk_root();
    let load: Vec<f64> = read("/proc/loadavg").split_whitespace().take(3).filter_map(|x| x.parse().ok()).collect();
    let uptime = read("/proc/uptime").split_whitespace().next().and_then(|x| x.parse::<f64>().ok()).unwrap_or(0.0);
    let cores = std::thread::available_parallelism().map(|n| n.get()).unwrap_or(1);
    json!({
        "cpu": cpu.round(),
        "cores": cores,
        "eco": eco_state(),
        "mem_total": mt,
        "mem_used": mt.saturating_sub(ma),
        "swap_total": st,
        "swap_used": st.saturating_sub(sf),
        "gpu": gpu_busy(),
        "temp": temperature().map(|t| t.round()),
        "net_down": ((b.rx.saturating_sub(a.rx)) as f64 / secs) as u64,
        "net_up": ((b.tx.saturating_sub(a.tx)) as f64 / secs) as u64,
        "disk_total": dtot,
        "disk_free": dfree,
        "load": load,
        "uptime": uptime as u64,
    })
}

/// Hardware addresses of this computer's network cards, wired first, so a phone can wake it later.
pub fn hardware_addresses() -> Vec<String> {
    let mut wired = vec![];
    let mut wireless = vec![];
    if let Ok(dir) = std::fs::read_dir("/sys/class/net") {
        for i in dir.flatten() {
            let name = i.file_name().to_string_lossy().to_string();
            let p = i.path();
            // Only real cards (they have a device link); skips lo, tailscale, docker, veth, bridges.
            if !p.join("device").exists() {
                continue;
            }
            let mac = read(&p.join("address").to_string_lossy()).trim().to_lowercase();
            if mac.len() != 17 || mac == "00:00:00:00:00:00" {
                continue;
            }
            if p.join("wireless").exists() || name.starts_with("wl") { wireless.push(mac) } else { wired.push(mac) }
        }
    }
    wired.extend(wireless);
    wired
}

/// True when `ethtool <name>` (readable without root) reports the card will wake on a magic packet.
fn wol_active(name: &str) -> bool {
    std::process::Command::new("ethtool").arg(name).output().ok()
        .map(|o| String::from_utf8_lossy(&o.stdout).lines().any(|l| { let l = l.trim(); l.starts_with("Wake-on:") && l.contains('g') && !l.contains("Supports") }))
        .unwrap_or(false)
}

/// Makes the network cards (wired and Wi-Fi) answer a wake-up packet, and applies the setting to the live card right now.
/// NetworkManager only reads its profile when a link comes up, so without the `reapply` the setting is not in force when the computer sleeps.
fn arm_wake_on_lan() -> Vec<String> {
    let mut notes = vec![];
    let Ok(dir) = std::fs::read_dir("/sys/class/net") else { return notes };
    let con = std::process::Command::new("nmcli").args(["-t", "-f", "NAME,DEVICE,TYPE", "connection", "show", "--active"]).output().ok().map(|o| String::from_utf8_lossy(&o.stdout).to_string()).unwrap_or_default();
    for i in dir.flatten() {
        let name = i.file_name().to_string_lossy().to_string();
        let p = i.path();
        if !p.join("device").exists() {
            continue;
        }
        let wireless = p.join("wireless").exists() || name.starts_with("wl");
        // A wired card with no cable in can't receive a wake-up: arming it only adds a confusing note.
        if !wireless && read(&p.join("carrier").to_string_lossy()).trim() != "1" {
            continue;
        }
        let profile = con.lines().find_map(|l| { let f: Vec<&str> = l.split(':').collect(); (f.len() >= 2 && f[1] == name).then(|| f[0].to_string()) });
        // This card may not survive sleep when it has to listen for a wake-up; an earlier Ripple asked it to, so that is taken back.
        if wireless && super::wifi::fragile(&name).is_some() {
            if let Some(pr) = &profile {
                let set = std::process::Command::new("nmcli").args(["-g", "802-11-wireless.wake-on-wlan", "connection", "show", pr]).output().map(|o| String::from_utf8_lossy(&o.stdout).contains("magic")).unwrap_or(false);
                if set && std::process::Command::new("nmcli").args(["connection", "modify", pr, "802-11-wireless.wake-on-wlan", "0"]).status().is_ok_and(|s| s.success()) {
                    let _ = std::process::Command::new("nmcli").args(["device", "reapply", &name]).status();
                }
            }
            notes.push(if super::wifi::protected() { format!("{name} (Wi-Fi): restarts after sleep, can't wake the computer") }
                else { format!("{name} (Wi-Fi): this card can stop working after sleep. Run `ripple wifi-setup` once on the computer to make that less likely") });
            continue;
        }
        let mut armed = false;
        if let Some(pr) = &profile {
            let key = if wireless { "802-11-wireless.wake-on-wlan" } else { "802-3-ethernet.wake-on-lan" };
            armed = std::process::Command::new("nmcli").args(["connection", "modify", pr, key, "magic"]).status().map(|s| s.success()).unwrap_or(false);
            if armed {
                // Apply to the running card now, without dropping the connection.
                let _ = std::process::Command::new("nmcli").args(["device", "reapply", &name]).status();
            }
        }
        if !armed && !wireless {
            armed = std::process::Command::new("ethtool").args(["-s", &name, "wol", "g"]).output().map(|o| o.status.success()).unwrap_or(false);
        }
        let kind = if wireless { "Wi-Fi" } else { "wired" };
        if armed && (wireless || wol_active(&name)) {
            notes.push(format!("{name} ({kind}): wake-on-LAN armed"));
        } else if armed {
            notes.push(format!("{name} ({kind}): wake-on-LAN set, but the card does not report it is on. Turn on Wake-on-LAN (or PCIe/Power On By PCI-E) in the BIOS"));
        } else {
            notes.push(format!("{name} ({kind}): could not arm wake-on-LAN. Turn it on in the BIOS and run `nmcli connection modify <connection> 802-3-ethernet.wake-on-lan magic` once."));
        }
    }
    notes
}

/// Sends a Wake-on-LAN magic packet for each address, on every local network this computer is on. Used so a computer that is awake
/// can wake another one for a phone that is away from home.
pub fn send_magic(macs: &[String]) -> Value {
    let Ok(sock) = std::net::UdpSocket::bind("0.0.0.0:0") else { return json!({"error": "Could not open a network socket"}) };
    let _ = sock.set_broadcast(true);
    let mut sent = 0;
    for mac in macs {
        let hw: Vec<u8> = mac.split(':').filter_map(|b| u8::from_str_radix(b, 16).ok()).collect();
        if hw.len() != 6 {
            continue;
        }
        let mut pkt = vec![0xFFu8; 6];
        for _ in 0..16 {
            pkt.extend_from_slice(&hw);
        }
        for dst in ["255.255.255.255:9", "255.255.255.255:7"] {
            if sock.send_to(&pkt, dst).is_ok() {
                sent += 1;
            }
        }
        // Directed broadcast on each subnet this computer is on (read from `ip -4 -o addr`).
        if let Ok(o) = std::process::Command::new("ip").args(["-4", "-o", "addr"]).output() {
            for l in String::from_utf8_lossy(&o.stdout).lines() {
                if let Some(brd) = l.split_whitespace().skip_while(|w| *w != "brd").nth(1) {
                    for port in [9, 7] {
                        if sock.send_to(&pkt, format!("{brd}:{port}")).is_ok() {
                            sent += 1;
                        }
                    }
                }
            }
        }
    }
    json!({"ok": sent > 0, "sent": sent})
}

/// Runs a power action after a short delay, so the reply reaches the phone first.
pub fn power(d: &std::sync::Arc<super::Daemon>, action: &str, req: &Value) -> Value {
    let (prog, args): (&str, Vec<&str>) = match action {
        "sleep" | "suspend" => ("systemctl", vec!["suspend"]),
        "lock" => ("loginctl", vec!["lock-session"]),
        "reboot" | "restart" => ("systemctl", vec!["reboot"]),
        "poweroff" | "shutdown" => ("systemctl", vec!["poweroff"]),
        "screen_off" => ("sh", vec!["-c", "loginctl lock-session; sleep 1; (xset dpms force off || true) 2>/dev/null"]),
        // Eco mode: the computer stays on and reachable (so Ripple, files and sessions keep working) but draws far less power:
        // power-saver profile, screen off, brightness at the minimum. "eco_off" puts it back.
        "eco" => return eco_on(),
        "eco_off" => return eco_off(),
        _ => return json!({"error": "Unknown power action"}),
    };
    let mut notes = if matches!(action, "sleep" | "suspend" | "poweroff" | "shutdown") { arm_wake_on_lan() } else { vec![] };
    if matches!(action, "sleep" | "suspend") {
        // The phone's choice of check-ins becomes the default for sleeps it doesn't choose for (Monitor, `ripple sleep`).
        if let Some(m) = req["checkin_minutes"].as_u64() {
            d.cfg.write().unwrap().checkin_minutes = m.min(24 * 60);
            let _ = d.save_config();
        }
        let plan = super::nap::plan_from(d, req);
        return match super::nap::start(d.clone(), plan) {
            Ok(()) => {
                notes.push(format!("It {}", plan.describe()));
                json!({"ok": true, "notes": notes, "checkin_secs": plan.checkin, "wake_after_secs": plan.wake_after})
            }
            Err(e) => json!({"error": e}),
        };
    }
    let prog = prog.to_string();
    let args: Vec<String> = args.into_iter().map(String::from).collect();
    std::thread::spawn(move || {
        std::thread::sleep(Duration::from_millis(1500));
        let _ = std::process::Command::new(prog).args(args).status();
    });
    json!({"ok": true, "notes": notes})
}

// ----- Eco mode -----------------------------------------------------------------------------------------------------
// The computer remembers that it is in eco mode, and what it was like before, in eco.json (so a daemon restart does not
// forget). "Leave eco mode" puts back the power profile and brightness it had, instead of guessing "balanced, 100 %".

fn eco_file() -> std::path::PathBuf { crate::daemon::config_dir().join("eco.json") }

fn run_out(prog: &str, args: &[&str]) -> Option<String> {
    let o = std::process::Command::new(prog).args(args).output().ok()?;
    if !o.status.success() { return None; }
    Some(String::from_utf8_lossy(&o.stdout).trim().to_string())
}

fn power_profile() -> Option<String> { run_out("powerprofilesctl", &["get"]).filter(|s| !s.is_empty()) }

/// Screen brightness in percent, from `brightnessctl -m` ("device,class,current,42%,max").
fn brightness_pct() -> Option<u32> {
    run_out("brightnessctl", &["-m"])?.lines().next()?.split(',').nth(3)?.trim_end_matches('%').parse().ok()
}

fn eco_saved() -> Option<Value> {
    serde_json::from_slice::<Value>(&std::fs::read(eco_file()).ok()?).ok().filter(|v| v.is_object())
}

/// True / false when it can be told, null when it cannot (no saved state is "not in eco").
pub fn eco_state() -> Value {
    let Some(_) = eco_saved() else { return json!(false) };
    match power_profile() {
        // Someone moved it off power-saver by hand: it is no longer in eco mode.
        Some(p) => json!(p == "power-saver"),
        None => json!(true),
    }
}

fn eco_on() -> Value {
    if eco_saved().is_none() {
        let before = json!({"profile": power_profile(), "brightness": brightness_pct(), "at": crate::util::now_secs()});
        let _ = std::fs::write(eco_file(), serde_json::to_vec(&before).unwrap_or_default());
    }
    let can_profile = power_profile().is_some();
    std::thread::spawn(|| {
        std::thread::sleep(Duration::from_millis(1500));
        let _ = std::process::Command::new("sh").args(["-c", "powerprofilesctl set power-saver 2>/dev/null; loginctl lock-session; sleep 1; (brightnessctl set 1% >/dev/null 2>&1 || true); (xset dpms force off || true) 2>/dev/null"]).status();
    });
    let mut notes = vec![];
    if !can_profile { notes.push("This computer has no power profiles (powerprofilesctl), so only the screen is dimmed and switched off.".to_string()); }
    json!({"ok": true, "eco": true, "notes": notes})
}

fn eco_off() -> Value {
    let saved = eco_saved();
    let profile = saved.as_ref().and_then(|v| v["profile"].as_str().map(String::from)).filter(|p| p != "power-saver").unwrap_or_else(|| "balanced".into());
    let bright = saved.as_ref().and_then(|v| v["brightness"].as_u64());
    let _ = std::fs::remove_file(eco_file());
    let mut cmd = format!("powerprofilesctl set {} 2>/dev/null; (xset dpms force on || true) 2>/dev/null", shell_word(&profile));
    if let Some(b) = bright { cmd.push_str(&format!("; (brightnessctl set {}% >/dev/null 2>&1 || true)", b.clamp(5, 100))); }
    let r = std::process::Command::new("sh").args(["-c", &cmd]).status();
    let mut notes = vec![];
    if saved.is_none() { notes.push("It was not in eco mode as far as Ripple knows; normal settings were applied anyway.".to_string()); }
    if power_profile().is_some_and(|p| p != profile) { notes.push(format!("Could not switch the power profile back to {profile}.")); }
    json!({"ok": r.is_ok(), "eco": false, "notes": notes})
}

fn shell_word(s: &str) -> String { s.chars().filter(|c| c.is_ascii_alphanumeric() || *c == '-').collect() }
