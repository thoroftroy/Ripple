//! Remote desktop: shows this computer's screen on the phone and takes the phone's mouse and keyboard.
//!
//! The phone opens a stream with {"op": "screen"}. The reply is {"ok", "w", "h"} (the whole X screen in pixels), then:
//! - JSON frames {"f": {"w", "h", "cx", "cy", "n"}} each followed by data frames holding the n bytes of a JPEG of the screen scaled to w × h,
//!   sent only when the picture changed;
//! - JSON frames {"c": [x, y, s]} when only the pointer moved. The s, and "cs" in an "f", is the number the phone gave its last movement
//!   that had been done by then ("s" in "move", "down", "up" and "click"), so it can tell an old position from the pointer having moved here.
//! The phone writes JSON frames back: {"t": "move", "x", "y"}, {"t": "down"/"up"/"click", "b": 1..7}, {"t": "key", "sym", "mods": []},
//! {"t": "text", "s"} and {"t": "q", "w", "fps", "quality", "mon"} to change the picture size, rate, JPEG quality and monitor
//! (an index into the reply's "monitors", or -1 for the whole screen). Each "f" also carries the shown region (x, y, rw, rh).
//!
//! A phone that opens it with "tiles": true (and gets "tiles": true back) is sent only the parts that changed: "f" then also has "id" and
//! "t": [[x, y, w, h, n], ...], JPEGs of n bytes each, one after the other in the data, to draw at x, y in the w × h picture ("all" starts a
//! new picture). It answers {"t": "ack", "id"} once it has drawn one; at most two are on the way at a time, so a slow connection gets fewer
//! pictures instead of old ones. While answers are slow the JPEG quality drops, and parts sent that way are sent again sharp when the
//! screen is still. {"t": "view", "x", "y", "w", "h", "px"} shows only that part of the monitor, px wide (for zooming in); without a
//! size it goes back to the whole monitor.
//!
//! Coordinates are always in full screen pixels. X11 only: capture is GetImage on the root window, input is the XTEST extension.

use anyhow::{Result, anyhow, bail};
use serde_json::{Value, json};
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicI64, AtomicU32, Ordering};
use std::time::{Duration, Instant};
use tokio::io::{AsyncRead, AsyncWrite};
use x11rb::connection::{Connection, RequestConnection as _};
use x11rb::wrapper::ConnectionExt as _;
use x11rb::protocol::xproto::{ConnectionExt as _, ImageFormat, Window};
use x11rb::protocol::xtest::ConnectionExt as _;
use x11rb::protocol::damage::ConnectionExt as _;
use x11rb::protocol::randr::ConnectionExt as _;
use x11rb::rust_connection::{DefaultStream, RustConnection};

use super::Daemon;
use crate::proto;

/// Where the desktop is: the session's DISPLAY and XAUTHORITY as the desktop app reported them, else this process's own,
/// else systemd's user environment, else the usual :0 with the newest cookie file in /run/user.
pub(super) fn display_env(d: &Daemon) -> (String, Option<String>) {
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

pub(super) fn connect(d: &Daemon) -> Result<(RustConnection, usize)> {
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
                *shared.view.lock().unwrap() = None;
                let all = *shared.monitors.last().unwrap_or(&(0, 0, 1, 1));
                *shared.region.lock().unwrap() = if i >= 0 { shared.monitors.get(i as usize).copied().unwrap_or(all) } else { all };
            }
            shared.force.store(true, Ordering::Relaxed);
        }
        "ack" => { let _ = shared.acks.lock().unwrap().send(m["id"].as_u64().unwrap_or(0)); return Ok(()); }
        "view" => {
            let n = |k: &str| m[k].as_f64().unwrap_or(0.0) as i32;
            *shared.view.lock().unwrap() = (n("w") >= 16 && n("h") >= 16).then(|| (n("x"), n("y"), n("w"), n("h"), m["px"].as_u64().unwrap_or(1600).clamp(320, 3840) as u32));
        }
        _ => {}
    }
    c.flush()?;
    // After the request is on its way to the X server, which answers in order: a position asked for from now on includes it.
    if let Some(s) = m["s"].as_i64() { shared.done.store(s, Ordering::Release); }
    Ok(())
}

struct Shared {
    /// The number of the phone's last pointer movement that was carried out.
    done: AtomicI64,
    tiles: bool,
    /// The part being looked at when zoomed in (x, y, w, h), and how many pixels wide to send it.
    view: std::sync::Mutex<Option<(i32, i32, i32, i32, u32)>>,
    acks: std::sync::Mutex<std::sync::mpsc::Sender<u64>>,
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
    Frame { meta: Value, data: Vec<u8> },
    Cursor(i16, i16, i64),
}

/// Size of the squares the picture is compared in.
const TILE: usize = 64;

/// A rectangle (x, y, w, h).
type Rect = (usize, usize, usize, usize);

/// A BGRX screenshot and the size it is sent at.
struct Shot<'a> { data: &'a [u8], sw: usize, sh: usize, dw: usize, dh: usize }

impl Shot<'_> {
    /// One rectangle of the scaled picture as RGB. Scaling down averages every pixel that falls into one, so small text stays readable.
    fn rgb(&self, (x0, y0, w, h): Rect) -> Vec<u8> {
        let stride = self.sw * 4;
        let mut out = Vec::with_capacity(w * h * 3);
        if self.dw == self.sw && self.dh == self.sh {
            for y in y0..y0 + h {
                for p in self.data[y * stride + x0 * 4..y * stride + (x0 + w) * 4].chunks_exact(4) { out.extend_from_slice(&[p[2], p[1], p[0]]); }
            }
            return out;
        }
        let cols: Vec<(usize, usize)> = (x0..x0 + w).map(|x| self.span(x, self.dw, self.sw)).collect();
        for y in y0..y0 + h {
            let (sy0, sy1) = self.span(y, self.dh, self.sh);
            for &(sx0, sx1) in &cols {
                let (mut r, mut g, mut b) = (0u32, 0u32, 0u32);
                for sy in sy0..sy1 {
                    for p in self.data[sy * stride + sx0 * 4..sy * stride + sx1 * 4].chunks_exact(4) { b += p[0] as u32; g += p[1] as u32; r += p[2] as u32; }
                }
                let n = ((sy1 - sy0) * (sx1 - sx0)) as u32;
                out.extend_from_slice(&[((r + n / 2) / n) as u8, ((g + n / 2) / n) as u8, ((b + n / 2) / n) as u8]);
            }
        }
        out
    }

    /// The source pixels that make up one pixel of the scaled picture (rounded outwards a little: neighbours share an edge pixel).
    fn span(&self, i: usize, d: usize, s: usize) -> (usize, usize) {
        let a = i * s / d;
        (a.min(s - 1), (((i + 1) * s).div_ceil(d)).clamp(a + 1, s))
    }

    /// Which tiles differ from `old`, a screenshot of the same place and size.
    fn changed(&self, old: &[u8]) -> Vec<bool> {
        let (cols, rows) = (self.dw.div_ceil(TILE), self.dh.div_ceil(TILE));
        let mut out = vec![false; cols * rows];
        let xs: Vec<(usize, usize)> = (0..cols).map(|c| (self.span(c * TILE, self.dw, self.sw).0 * 4, self.span(((c + 1) * TILE).min(self.dw) - 1, self.dw, self.sw).1 * 4)).collect();
        for r in 0..rows {
            let (y0, y1) = (self.span(r * TILE, self.dh, self.sh).0, self.span(((r + 1) * TILE).min(self.dh) - 1, self.dh, self.sh).1);
            for y in y0..y1 {
                let line = y * self.sw * 4..(y + 1) * self.sw * 4;
                let (a, b) = (&self.data[line.clone()], &old[line]);
                if a == b { continue; }
                for (c, &(x0, x1)) in xs.iter().enumerate() {
                    if !out[r * cols + c] && a[x0..x1] != b[x0..x1] { out[r * cols + c] = true; }
                }
            }
        }
        out
    }
}

/// Joins marked tiles into few rectangles: neighbours in a row, then the same stretch in the rows below.
fn join(marks: &[bool], dw: usize, dh: usize) -> Vec<Rect> {
    let cols = dw.div_ceil(TILE);
    let mut done: Vec<Rect> = vec![];
    let mut open: Vec<Rect> = vec![];
    for (r, row) in marks.chunks(cols).enumerate() {
        let y = r * TILE;
        let h = TILE.min(dh - y);
        let mut now = vec![];
        let mut c = 0;
        while c < cols {
            if !row[c] { c += 1; continue; }
            let from = c;
            while c < cols && row[c] { c += 1; }
            let (x, w) = (from * TILE, (c * TILE).min(dw) - from * TILE);
            match open.iter().position(|o| o.0 == x && o.2 == w) {
                Some(i) => { let o = open.swap_remove(i); now.push((x, o.1, w, o.3 + h)); }
                None => now.push((x, y, w, h)),
            }
        }
        done.append(&mut open);
        open = now;
    }
    done.append(&mut open);
    done
}

/// How long the screen has to be still before parts sent in a hurry are sent again sharp.
const STILL: Duration = Duration::from_millis(350);

fn capture_loop(c: Arc<RustConnection>, root: Window, sw: u16, sh: u16, shared: Arc<Shared>, acks: std::sync::mpsc::Receiver<u64>, tx: tokio::sync::mpsc::Sender<Out>) {
    let depth_ok = c.setup().pixmap_formats.iter().any(|f| f.depth == c.setup().roots[0].root_depth && f.bits_per_pixel == 32);
    if !depth_ok { return; }
    // The X server says when something was drawn, so a still screen costs nothing. Without that, every round has to look.
    let damage = (|| -> Option<u32> {
        c.damage_query_version(1, 1).ok()?.reply().ok()?;
        let id = c.generate_id().ok()?;
        c.damage_create(id, root, x11rb::protocol::damage::ReportLevel::NON_EMPTY).ok()?.check().ok()?;
        Some(id)
    })();
    let mut old: Vec<u8> = vec![];
    let mut old_key = (0i32, 0i32, 0usize, 0usize, 0usize);
    let mut soft: Vec<bool> = vec![];
    let mut coarse = false;
    let mut last_cursor = (-1i16, -1i16, 0i64);
    let mut on_way: std::collections::VecDeque<(u64, Instant)> = Default::default();
    let mut id = 0u64;
    let mut quality = shared.quality.load(Ordering::Relaxed) as f32;
    let mut slow = 0f32; // how long answers take lately, in ms
    let mut still_since = Instant::now();
    while !shared.stop.load(Ordering::Relaxed) {
        let started = Instant::now();
        let period = Duration::from_millis(1000 / shared.fps.load(Ordering::Relaxed).max(1) as u64);
        let best = shared.quality.load(Ordering::Relaxed) as f32;
        let mut take = |a: u64, on_way: &mut std::collections::VecDeque<(u64, Instant)>| {
            while let Some(&(i, at)) = on_way.front() {
                if i > a { break; }
                on_way.pop_front();
                let ms = at.elapsed().as_millis() as f32;
                slow = if slow == 0.0 { ms } else { slow * 0.6 + ms * 0.4 };
                quality = if slow > 260.0 { (quality - 10.0).max(38.0) } else if slow < 140.0 { (quality + 4.0).min(best) } else { quality.min(best) };
            }
        };
        while let Ok(a) = acks.try_recv() { take(a, &mut on_way); }
        if on_way.len() >= if shared.tiles { 2 } else { 1 } {
            match acks.recv_timeout(Duration::from_millis(500)) {
                Ok(a) => take(a, &mut on_way),
                Err(std::sync::mpsc::RecvTimeoutError::Timeout) => {}
                Err(_) => return,
            }
            continue;
        }
        let done = shared.done.load(Ordering::Acquire);
        let cursor = c.query_pointer(root).ok().and_then(|r| r.reply().ok()).map(|p| (p.root_x, p.root_y, done)).unwrap_or(last_cursor);
        let mut drawn = damage.is_none();
        while let Ok(Some(e)) = c.poll_for_event() { if matches!(e, x11rb::protocol::Event::DamageNotify(_)) { drawn = true; } }
        let (mx, my, mw, mh) = *shared.region.lock().unwrap();
        let (mx, my, mw, mh) = (mx.max(0) as i32, my.max(0) as i32, mw.min(sw).max(1) as i32, mh.min(sh).max(1) as i32);
        let mut px = shared.width.load(Ordering::Relaxed);
        let (mut rx, mut ry, mut rw, mut rh) = (mx, my, mw, mh);
        if let Some((x, y, w, h, p)) = *shared.view.lock().unwrap() {
            rw = w.min(mw); rh = h.min(mh);
            rx = x.clamp(mx, mx + mw - rw); ry = y.clamp(my, my + mh - rh);
            px = p;
        }
        (rw, rh) = (rw.min(sw as i32 - rx).max(1), rh.min(sh as i32 - ry).max(1));
        let quiet = on_way.is_empty() && still_since.elapsed() >= STILL;
        if coarse && quiet { coarse = false; }
        if coarse { px = (px * 3 / 5).max(320); }
        let key = (rx, ry, rw as usize, rh as usize, (px as usize).min(rw as usize));
        let force = shared.force.swap(false, Ordering::Relaxed);
        let sharpen = quiet && soft.iter().any(|s| *s);
        if drawn || force || sharpen || key != old_key {
            if let Some(dm) = damage { let _ = c.damage_subtract(dm, x11rb::NONE, x11rb::NONE); }
            let img = match c.get_image(ImageFormat::Z_PIXMAP, root, rx as i16, ry as i16, rw as u16, rh as u16, !0).map(|r| r.reply()) {
                Ok(Ok(i)) => i,
                _ => { shared.force.store(true, Ordering::Relaxed); std::thread::sleep(Duration::from_millis(500)); continue; }
            };
            let (dw, dh) = (key.4, ((rh as usize * key.4) / rw as usize).max(1));
            let shot = Shot { data: &img.data, sw: rw as usize, sh: rh as usize, dw, dh };
            let all = force || key != old_key || old.len() != img.data.len();
            let tiles = dw.div_ceil(TILE) * dh.div_ceil(TILE);
            let mut marks = if all { vec![true; tiles] } else { shot.changed(&old) };
            let moved = marks.iter().filter(|m| **m).count();
            if soft.len() != tiles || all { soft = vec![false; tiles]; }
            if moved > 0 { if !force { still_since = Instant::now(); } } else if sharpen { marks = soft.clone(); }
            let sending = marks.iter().filter(|m| **m).count();
            if sending > 0 {
                let q = if !shared.tiles || moved == 0 { best } else { quality };
                let rects = if shared.tiles { join(&marks, dw, dh) } else { vec![(0, 0, dw, dh)] };
                let mut data = vec![];
                let mut list = vec![];
                for t in rects {
                    let from = data.len();
                    if image::codecs::jpeg::JpegEncoder::new_with_quality(&mut data, q as u8).encode(&shot.rgb(t), t.2 as u32, t.3 as u32, image::ExtendedColorType::Rgb8).is_err() { data.truncate(from); continue; }
                    list.push(json!([t.0, t.1, t.2, t.3, data.len() - from]));
                }
                for (s, m) in soft.iter_mut().zip(&marks) { if *m { *s = q + 1.0 < best; } }
                id += 1;
                let mut f = json!({"w": dw, "h": dh, "cx": cursor.0, "cy": cursor.1, "cs": cursor.2, "n": data.len(), "x": rx, "y": ry, "rw": rw, "rh": rh});
                if shared.tiles { f["id"] = json!(id); f["all"] = json!(all); f["t"] = json!(list); f["q"] = json!(q as u32); }
                if tx.blocking_send(Out::Frame { meta: json!({"f": f}), data }).is_err() { return; }
                on_way.push_back((id, Instant::now()));
                last_cursor = cursor;
                // Still too slow at the lowest quality while much is moving (a video, say): fewer pixels until it stops.
                if shared.tiles && moved * 5 > tiles * 2 && slow > 450.0 && quality <= 40.0 { coarse = true; }
            }
            old = img.data;
            old_key = key;
        }
        if cursor != last_cursor {
            last_cursor = cursor;
            if tx.blocking_send(Out::Cursor(cursor.0, cursor.1, cursor.2)).is_err() { return; }
        }
        let spent = started.elapsed();
        if spent < period { std::thread::sleep(period - spent); }
    }
    if let Some(dm) = damage { let _ = c.damage_destroy(dm); let _ = c.flush(); }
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
    let (want_tx, want_rx) = std::sync::mpsc::channel::<u64>();
    let tiles = req["tiles"].as_bool().unwrap_or(false);
    let shared = Arc::new(Shared {
        done: AtomicI64::new(0),
        tiles,
        view: std::sync::Mutex::new(None),
        acks: std::sync::Mutex::new(want_tx.clone()),
        region: std::sync::Mutex::new(first),
        monitors: regions,
        width: AtomicU32::new(req["w"].as_u64().unwrap_or(1600).clamp(320, 3840) as u32),
        fps: AtomicU32::new(req["fps"].as_u64().unwrap_or(10).clamp(1, 30) as u32),
        quality: AtomicU32::new(req["quality"].as_u64().unwrap_or(70).clamp(20, 95) as u32),
        force: AtomicBool::new(true),
        stop: AtomicBool::new(false),
    });
    proto::write_json(&mut w, &json!({"ok": true, "tiles": tiles, "w": sw, "h": sh, "monitors": monitors_json, "mon": if mons.len() > 1 { start as i64 } else { -1 }})).await?;

    let (tx, mut rx) = tokio::sync::mpsc::channel::<Out>(4);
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
                    Some(Out::Frame { meta, data }) => {
                        proto::write_json(&mut w, &meta).await?;
                        proto::write_data(&mut w, &data).await?;
                        // Older phones don't answer: written counts as received.
                        if !tiles { let _ = want_tx.send(u64::MAX); }
                    }
                    Some(Out::Cursor(x, y, s)) => proto::write_json(&mut w, &json!({"c": [x, y, s]})).await?,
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

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_changed_tiles_are_sent_and_they_cover_the_change() {
        let (sw, sh, dw, dh) = (400usize, 300usize, 260usize, 195usize);
        let a = vec![10u8; sw * sh * 4];
        let mut b = a.clone();
        b[(150 * sw + 200) * 4] = 200;
        let shot = Shot { data: &b, sw, sh, dw, dh };
        let marks = shot.changed(&a);
        assert!(marks.iter().any(|m| *m) && marks.iter().filter(|m| **m).count() <= 4);
        let (px, py) = (200 * dw / sw, 150 * dh / sh);
        assert!(join(&marks, dw, dh).iter().any(|r| (r.0..r.0 + r.2).contains(&px) && (r.1..r.1 + r.3).contains(&py)));
        assert!(!shot.changed(&b).iter().any(|m| *m));
        let all = join(&vec![true; dw.div_ceil(TILE) * dh.div_ceil(TILE)], dw, dh);
        assert_eq!(all, vec![(0, 0, dw, dh)]);
        assert_eq!(shot.rgb((0, 0, dw, dh)).len(), dw * dh * 3);
    }

    #[test]
    fn joined_rectangles_never_overlap_or_miss() {
        let (dw, dh) = (64 * 7 - 5, 64 * 5 - 9);
        let marks: Vec<bool> = (0..35).map(|i| (i * 7919 + 13) % 5 < 2).collect();
        let mut seen = vec![0; 35];
        for (x, y, w, h) in join(&marks, dw, dh) { for r in y / TILE..(y + h).div_ceil(TILE) { for c in x / TILE..(x + w).div_ceil(TILE) { seen[r * 7 + c] += 1; } } }
        assert_eq!(seen, marks.iter().map(|m| *m as i32).collect::<Vec<_>>());
    }
}
