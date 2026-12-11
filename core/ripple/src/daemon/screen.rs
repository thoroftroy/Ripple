//! Remote desktop: shows this computer's screen on the phone and takes the phone's mouse and keyboard.
//!
//! The phone opens a stream with {"op": "screen"}. The reply is {"ok", "w", "h"} (the whole X screen in pixels), then:
//! - JSON frames {"f": {"w", "h", "cx", "cy", "n"}} each followed by data frames holding the n bytes of a JPEG of the screen scaled to w × h,
//!   sent only when the picture changed;
//! - JSON frames {"c": [x, y]} when only the pointer moved.
//! The phone writes JSON frames back: {"t": "move", "x", "y"}, {"t": "down"/"up"/"click", "b": 1..7}, {"t": "key", "sym", "mods": []},
//! {"t": "text", "s"} and {"t": "q", "w", "fps", "quality", "mon"} to change the picture size, rate, JPEG quality and monitor
//! (an index into the reply's "monitors", or -1 for the whole screen). Each "f" also carries the shown region (x, y, rw, rh).
//! Coordinates are always in full screen pixels. X11 only: capture is GetImage on the root window, input is the XTEST extension.

use anyhow::{Result, anyhow, bail};
use serde_json::{Value, json};
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use std::time::{Duration, Instant};
use tokio::io::{AsyncRead, AsyncWrite};
use x11rb::connection::{Connection, RequestConnection as _};
use x11rb::wrapper::ConnectionExt as _;
use x11rb::protocol::xproto::{ConnectionExt as _, ImageFormat, Window};
use x11rb::protocol::xtest::ConnectionExt as _;
use x11rb::protocol::randr::ConnectionExt as _;
use x11rb::rust_connection::{DefaultStream, RustConnection};

use super::Daemon;
use crate::proto;

/// Where the desktop is: the session's DISPLAY and XAUTHORITY as the desktop app reported them, else this process's own,
/// else systemd's user environment, else the usual :0 with the newest cookie file in /run/user.
fn display_env(d: &Daemon) -> (String, Option<String>) {
    let saved = d.session_env.lock().unwrap().clone();
    let get = |k: &str| saved.iter().find(|(n, _)| n == k).map(|(_, v)| v.clone()).or_else(|| std::env::var(k).ok());
    let mut display = get("DISPLAY");
    let mut xauth = get("XAUTHORITY");
    if display.is_none() || xauth.is_none() {
        if let Ok(out) = std::process::Command::new("systemctl").args(["--user", "show-environment"]).output() {
            for line in String::from_utf8_lossy(&out.stdout).lines() {
                if let Some(v) = line.strip_prefix("DISPLAY=") { display.get_or_insert(v.to_string()); }
                if let Some(v) = line.strip_prefix("XAUTHORITY=") { xauth.get_or_insert(v.to_string()); }
            }
        }
    }
    if xauth.is_none() {
        let uid = unsafe { libc::getuid() };
        let newest = std::fs::read_dir(format!("/run/user/{uid}")).ok().into_iter().flatten().filter_map(|e| e.ok())
            .filter(|e| e.file_name().to_string_lossy().starts_with("xauth_"))
            .max_by_key(|e| e.metadata().and_then(|m| m.modified()).ok());
        xauth = newest.map(|e| e.path().to_string_lossy().to_string()).or_else(|| {
            let p = format!("{}/.Xauthority", std::env::var("HOME").unwrap_or_default());
            std::path::Path::new(&p).exists().then_some(p)
        });
    }
    (display.unwrap_or_else(|| ":0".into()), xauth)
}

/// The MIT-MAGIC-COOKIE-1 for display number `num` from an Xauthority file (format: family, address, number, name, data).
fn cookie(path: &str, num: &str) -> Option<(Vec<u8>, Vec<u8>)> {
    let b = std::fs::read(path).ok()?;
    let mut i = 0usize;
    let field = |i: &mut usize| -> Option<Vec<u8>> {
        let n = u16::from_be_bytes([*b.get(*i)?, *b.get(*i + 1)?]) as usize;
        let v = b.get(*i + 2..*i + 2 + n)?.to_vec();
        *i += 2 + n;
        Some(v)
    };
    let mut any = None;
    while i + 2 <= b.len() {
        i += 2; // family
        let _addr = field(&mut i)?;
        let number = field(&mut i)?;
        let name = field(&mut i)?;
        let data = field(&mut i)?;
        if name == b"MIT-MAGIC-COOKIE-1" {
            if number == num.as_bytes() { return Some((name, data)); }
            any.get_or_insert((name, data));
        }
    }
    any
}

fn connect(d: &Daemon) -> Result<(RustConnection, usize)> {
    let saved_type = d.session_env.lock().unwrap().iter().find(|(k, _)| k == "XDG_SESSION_TYPE").map(|(_, v)| v.clone());
    if saved_type.or_else(|| std::env::var("XDG_SESSION_TYPE").ok()).as_deref() == Some("wayland") {
        bail!("Remote desktop needs an X11 desktop for now; this computer runs Wayland");
    }
    let (display, xauth) = display_env(d);
    let parsed = x11rb_protocol::parse_display::parse_display(Some(&display)).map_err(|e| anyhow!("Can't read DISPLAY {display}: {e:?}"))?;
    let num = parsed.display.to_string();
    let (name, data) = xauth.as_deref().and_then(|p| cookie(p, &num)).unwrap_or_default();
    let mut last = None;
    for addr in parsed.connect_instruction() {
        match DefaultStream::connect(&addr) {
            Ok((stream, _)) => {
                let screen = parsed.screen as usize;
                return RustConnection::connect_to_stream_with_auth_info(stream, screen, name, data)
                    .map(|c| (c, screen))
                    .map_err(|e| anyhow!("The desktop on {display} refused Ripple: {e}"));
            }
            Err(e) => last = Some(e),
        }
    }
    Err(anyhow!("Can't reach the desktop on {display}: {}", last.map(|e| e.to_string()).unwrap_or_default()))
}

/// Keysym to keycode lookup, with one spare keycode borrowed for characters the keyboard layout lacks (like xdotool does).
struct Keys {
    min: u8,
    per: u8,
    map: Vec<u32>,
    spare: Option<u8>,
}

impl Keys {
    fn load(c: &RustConnection) -> Result<Keys> {
        let s = c.setup();
        let (min, max) = (s.min_keycode, s.max_keycode);
        let r = c.get_keyboard_mapping(min, max - min + 1)?.reply()?;
        let per = r.keysyms_per_keycode;
        let spare = (0..=(max - min) as usize).rev()
            .find(|&k| r.keysyms[k * per as usize..(k + 1) * per as usize].iter().all(|&s| s == 0))
            .map(|k| min + k as u8);
        Ok(Keys { min, per, map: r.keysyms, spare })
    }

    /// (keycode, needs shift)
    fn find(&self, sym: u32) -> Option<(u8, bool)> {
        let per = self.per as usize;
        for (k, chunk) in self.map.chunks(per).enumerate() {
            if chunk.first() == Some(&sym) { return Some((self.min + k as u8, false)); }
        }
        for (k, chunk) in self.map.chunks(per).enumerate() {
            if chunk.get(1) == Some(&sym) { return Some((self.min + k as u8, true)); }
        }
        None
    }
}

const SHIFT_L: u32 = 0xffe1;

fn key_event(c: &RustConnection, code: u8, down: bool) -> Result<()> {
    c.xtest_fake_input(if down { 2 } else { 3 }, code, 0, x11rb::NONE, 0, 0, 0)?;
    Ok(())
}

fn tap_sym(c: &RustConnection, keys: &mut Keys, sym: u32, mods: &[u32]) -> Result<()> {
    let mut held = vec![];
    for &m in mods {
        if let Some((code, _)) = keys.find(m) { key_event(c, code, true)?; held.push(code); }
    }
    let (code, shift) = match keys.find(sym) {
        Some(k) => k,
        None => {
            // Not on this layout: put it on the spare key for this one press.
            let spare = keys.spare.ok_or_else(|| anyhow!("no free key to type that character"))?;
            let row = vec![sym; keys.per as usize];
            c.change_keyboard_mapping(1, spare, keys.per, &row)?;
            c.sync()?;
            let i = (spare - keys.min) as usize * keys.per as usize;
            keys.map[i..i + keys.per as usize].copy_from_slice(&row);
            (spare, false)
        }
    };
    let shift_code = if shift { keys.find(SHIFT_L).map(|k| k.0) } else { None };
    if let Some(s) = shift_code { key_event(c, s, true)?; }
    key_event(c, code, true)?;
    key_event(c, code, false)?;
    if let Some(s) = shift_code { key_event(c, s, false)?; }
    for code in held.into_iter().rev() { key_event(c, code, false)?; }
    c.flush()?;
    Ok(())
}

fn char_sym(ch: char) -> u32 {
    match ch {
        '\n' | '\r' => 0xff0d,
        '\t' => 0xff09,
        '\u{8}' => 0xff08,
        c if (' '..='~').contains(&c) || ('\u{a0}'..='\u{ff}').contains(&c) => c as u32,
        c => 0x0100_0000 | c as u32,
    }
}

fn input(c: &RustConnection, root: Window, keys: &mut Keys, m: &Value, shared: &Shared) -> Result<()> {
    let num = |k: &str| m[k].as_f64().unwrap_or(0.0).round() as i16;
    match m["t"].as_str().unwrap_or("") {
        "move" => { c.xtest_fake_input(6, 0, 0, root, num("x"), num("y"), 0)?; }
        "down" | "up" | "click" => {
            if m.get("x").is_some() { c.xtest_fake_input(6, 0, 0, root, num("x"), num("y"), 0)?; }
            let b = m["b"].as_u64().unwrap_or(1).clamp(1, 7) as u8;
            let kind = m["t"].as_str().unwrap_or("");
            if kind != "up" { c.xtest_fake_input(4, b, 0, root, 0, 0, 0)?; }
            if kind != "down" { c.xtest_fake_input(5, b, 0, root, 0, 0, 0)?; }
        }
        "key" => {
            let mods: Vec<u32> = m["mods"].as_array().map(|a| a.iter().filter_map(|v| v.as_u64().map(|v| v as u32)).collect()).unwrap_or_default();
            tap_sym(c, keys, m["sym"].as_u64().unwrap_or(0) as u32, &mods)?;
        }
        "text" => {
            for ch in m["s"].as_str().unwrap_or("").chars().take(4000) { tap_sym(c, keys, char_sym(ch), &[])?; }
        }
        "q" => {
            if let Some(w) = m["w"].as_u64() { shared.width.store(w.clamp(320, 3840) as u32, Ordering::Relaxed); }
            if let Some(f) = m["fps"].as_u64() { shared.fps.store(f.clamp(1, 30) as u32, Ordering::Relaxed); }
            if let Some(q) = m["quality"].as_u64() { shared.quality.store(q.clamp(20, 95) as u32, Ordering::Relaxed); }
            if let Some(i) = m["mon"].as_i64() {
                let all = *shared.monitors.last().unwrap_or(&(0, 0, 1, 1));
                *shared.region.lock().unwrap() = if i >= 0 { shared.monitors.get(i as usize).copied().unwrap_or(all) } else { all };
            }
            shared.force.store(true, Ordering::Relaxed);
        }
        _ => {}
    }
    c.flush()?;
    Ok(())
}

struct Shared {
    /// The part of the screen being shown: one monitor, or the whole screen.
    region: std::sync::Mutex<(i16, i16, u16, u16)>,
    monitors: Vec<(i16, i16, u16, u16)>,
    width: AtomicU32,
    fps: AtomicU32,
    quality: AtomicU32,
    force: AtomicBool,
    stop: AtomicBool,
}

enum Out {
    Frame { w: u32, h: u32, cx: i16, cy: i16, region: (i16, i16, u16, u16), jpeg: Vec<u8> },
    Cursor(i16, i16),
}

/// Scales a BGRX screenshot down to `dw` × `dh` RGB, averaging a 2 × 2 sample per pixel (sharp enough for text, cheap).
fn scale(src: &[u8], sw: usize, sh: usize, stride: usize, dw: usize, dh: usize) -> Vec<u8> {
    let mut out = vec![0u8; dw * dh * 3];
    let fx = sw as f32 / dw as f32;
    let fy = sh as f32 / dh as f32;
    for y in 0..dh {
        let y0 = ((y as f32 * fy) as usize).min(sh - 1);
        let y1 = (((y as f32 + 0.5) * fy) as usize).min(sh - 1);
        for x in 0..dw {
            let x0 = ((x as f32 * fx) as usize).min(sw - 1);
            let x1 = (((x as f32 + 0.5) * fx) as usize).min(sw - 1);
            let px = |xx: usize, yy: usize| { let i = yy * stride + xx * 4; [src[i + 2] as u32, src[i + 1] as u32, src[i] as u32] };
            let (a, b, c, e) = (px(x0, y0), px(x1, y0), px(x0, y1), px(x1, y1));
            let o = (y * dw + x) * 3;
            for k in 0..3 { out[o + k] = ((a[k] + b[k] + c[k] + e[k] + 2) / 4) as u8; }
        }
    }
    out
}

fn fingerprint(b: &[u8]) -> u64 {
    // Every 61st byte is plenty to notice a change on screen, and costs almost nothing.
    let mut h: u64 = 0xcbf2_9ce4_8422_2325;
    for v in b.iter().step_by(61) { h = (h ^ *v as u64).wrapping_mul(0x100_0000_01b3); }
    h ^ b.len() as u64
}

fn capture_loop(c: Arc<RustConnection>, root: Window, sw: u16, sh: u16, shared: Arc<Shared>, want: std::sync::mpsc::Receiver<()>, tx: tokio::sync::mpsc::Sender<Out>) {
    let depth_ok = c.setup().pixmap_formats.iter().any(|f| f.depth == c.setup().roots[0].root_depth && f.bits_per_pixel == 32);
    if !depth_ok { return; }
    let mut last = 0u64;
    let mut last_cursor = (-1i16, -1i16);
    let mut ready = true;
    while !shared.stop.load(Ordering::Relaxed) {
        let started = Instant::now();
        let period = Duration::from_millis(1000 / shared.fps.load(Ordering::Relaxed).max(1) as u64);
        if !ready {
            match want.recv_timeout(Duration::from_millis(500)) {
                Ok(()) => ready = true,
                Err(std::sync::mpsc::RecvTimeoutError::Timeout) => continue,
                Err(_) => return,
            }
        }
        let cursor = c.query_pointer(root).ok().and_then(|r| r.reply().ok()).map(|p| (p.root_x, p.root_y)).unwrap_or(last_cursor);
        let (rx, ry, rw, rh) = *shared.region.lock().unwrap();
        let (rw, rh) = (rw.min(sw).max(1), rh.min(sh).max(1));
        let img = match c.get_image(ImageFormat::Z_PIXMAP, root, rx, ry, rw, rh, !0).map(|r| r.reply()) {
            Ok(Ok(i)) => i,
            _ => { std::thread::sleep(Duration::from_millis(500)); continue; }
        };
        let fp = fingerprint(&img.data) ^ ((rx as u64) << 48 | (ry as u64) << 32 | (rw as u64) << 16 | rh as u64);
        let force = shared.force.swap(false, Ordering::Relaxed);
        if fp != last || force {
            last = fp;
            let dw = (shared.width.load(Ordering::Relaxed) as usize).min(rw as usize);
            let dh = ((rh as usize * dw) / rw as usize).max(1);
            let rgb = scale(&img.data, rw as usize, rh as usize, rw as usize * 4, dw, dh);
            let mut jpeg = Vec::with_capacity(dw * dh / 4);
            let q = shared.quality.load(Ordering::Relaxed) as u8;
            if image::codecs::jpeg::JpegEncoder::new_with_quality(&mut jpeg, q).encode(&rgb, dw as u32, dh as u32, image::ExtendedColorType::Rgb8).is_ok() {
                if tx.blocking_send(Out::Frame { w: dw as u32, h: dh as u32, cx: cursor.0, cy: cursor.1, region: (rx, ry, rw, rh), jpeg }).is_err() { return; }
                ready = false;
                last_cursor = cursor;
            }
        } else if cursor != last_cursor {
            last_cursor = cursor;
            if tx.blocking_send(Out::Cursor(cursor.0, cursor.1)).is_err() { return; }
        }
        let spent = started.elapsed();
        if spent < period { std::thread::sleep(period - spent); }
    }
}

pub async fn serve<R, W>(d: Arc<Daemon>, req: Value, mut r: R, mut w: W) -> Result<()>
where
    R: AsyncRead + Unpin + Send + 'static,
    W: AsyncWrite + Unpin + Send + 'static,
{
    if !d.cfg.read().unwrap().remote_desktop {
        proto::write_json(&mut w, &json!({"error": "Remote desktop is turned off on this computer. Turn it on with: ripple config remote_desktop true"})).await?;
        return Ok(());
    }
    let opened = { let d = d.clone(); tokio::task::spawn_blocking(move || connect(&d)).await? };
    let (conn, screen) = match opened {
        Ok(v) => v,
        Err(e) => { proto::write_json(&mut w, &json!({"error": e.to_string()})).await?; return Ok(()); }
    };
    if conn.extension_information(x11rb::protocol::xtest::X11_EXTENSION_NAME).ok().flatten().is_none() {
        proto::write_json(&mut w, &json!({"error": "This desktop has no XTEST extension, so the phone can't move the mouse"})).await?;
        return Ok(());
    }
    let conn = Arc::new(conn);
    let (root, sw, sh) = { let s = &conn.setup().roots[screen]; (s.root, s.width_in_pixels, s.height_in_pixels) };
    // Monitors from RandR (each shown on its own reads far better on a phone), then the whole screen as the last choice.
    let mut mons: Vec<(i16, i16, u16, u16, String, bool)> = conn.randr_get_monitors(root, true).ok().and_then(|r| r.reply().ok())
        .map(|r| r.monitors.iter().map(|m| {
            let name = conn.get_atom_name(m.name).ok().and_then(|r| r.reply().ok()).map(|r| String::from_utf8_lossy(&r.name).to_string()).unwrap_or_default();
            (m.x, m.y, m.width, m.height, name, m.primary)
        }).collect()).unwrap_or_default();
    mons.sort_by_key(|m| (m.1, m.0));
    let start = req["mon"].as_i64().map(|i| i as usize).filter(|&i| i < mons.len())
        .or_else(|| mons.iter().position(|m| m.5)).unwrap_or(0);
    let mut regions: Vec<(i16, i16, u16, u16)> = mons.iter().map(|m| (m.0, m.1, m.2, m.3)).collect();
    regions.push((0, 0, sw, sh));
    let first = if mons.len() > 1 { regions[start] } else { (0, 0, sw, sh) };
    let monitors_json: Vec<Value> = mons.iter().map(|m| json!({"x": m.0, "y": m.1, "w": m.2, "h": m.3, "name": m.4, "primary": m.5})).collect();
    let shared = Arc::new(Shared {
        region: std::sync::Mutex::new(first),
        monitors: regions,
        width: AtomicU32::new(req["w"].as_u64().unwrap_or(1600).clamp(320, 3840) as u32),
        fps: AtomicU32::new(req["fps"].as_u64().unwrap_or(10).clamp(1, 30) as u32),
        quality: AtomicU32::new(req["quality"].as_u64().unwrap_or(70).clamp(20, 95) as u32),
        force: AtomicBool::new(true),
        stop: AtomicBool::new(false),
    });
    proto::write_json(&mut w, &json!({"ok": true, "w": sw, "h": sh, "monitors": monitors_json, "mon": if mons.len() > 1 { start as i64 } else { -1 }})).await?;

    let (tx, mut rx) = tokio::sync::mpsc::channel::<Out>(4);
    let (want_tx, want_rx) = std::sync::mpsc::channel::<()>();
    { let (c, s) = (conn.clone(), shared.clone()); std::thread::spawn(move || capture_loop(c, root, sw, sh, s, want_rx, tx)); }

    // Input from the phone runs on its own thread, in order, so a burst of moves never delays a click.
    let (in_tx, in_rx) = std::sync::mpsc::channel::<Value>();
    {
        let (c, s) = (conn.clone(), shared.clone());
        std::thread::spawn(move || {
            let Ok(mut keys) = Keys::load(&c) else { return };
            while let Ok(m) = in_rx.recv() { let _ = input(&c, root, &mut keys, &m, &s); }
        });
    }
    let reader = tokio::spawn(async move {
        while let Ok(Some(f)) = proto::read_frame(&mut r).await {
            if let proto::Frame::Json(v) = f {
                if v["close"].as_bool() == Some(true) { break; }
                if in_tx.send(v).is_err() { break; }
            }
        }
    });
    let result: Result<()> = async {
        loop {
            tokio::select! {
                out = rx.recv() => match out {
                    Some(Out::Frame { w: fw, h: fh, cx, cy, region, jpeg }) => {
                        proto::write_json(&mut w, &json!({"f": {"w": fw, "h": fh, "cx": cx, "cy": cy, "n": jpeg.len(),
                            "x": region.0, "y": region.1, "rw": region.2, "rh": region.3}})).await?;
                        proto::write_data(&mut w, &jpeg).await?;
                        let _ = want_tx.send(());
                    }
                    Some(Out::Cursor(x, y)) => proto::write_json(&mut w, &json!({"c": [x, y]})).await?,
                    None => { proto::write_json(&mut w, &json!({"error": "The screen can't be read (only 24-bit colour desktops work)"})).await?; break; }
                },
                _ = tokio::time::sleep(Duration::from_secs(1)) => { if reader.is_finished() { break; } }
            }
        }
        Ok(())
    }.await;
    shared.stop.store(true, Ordering::Relaxed);
    reader.abort();
    result
}
