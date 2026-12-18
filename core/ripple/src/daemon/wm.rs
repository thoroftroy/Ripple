//! Window controls for the phone: what is open on which workspace, and the moves a tiling window manager is used through all day
//! (go to a workspace, focus, move, full screen, float, split, close, start a program). Works with i3, over its own socket.
//!
//! {"op": "wm"} looks, {"op": "wm", "do": "...", ...} acts and then looks. Only the actions below can be asked for.

use super::Daemon;
use anyhow::{Context, Result, bail};
use serde_json::{Value, json};
use std::io::{Read, Write};
use std::os::unix::net::UnixStream;
use std::sync::Arc;
use std::time::Duration;
use x11rb::protocol::xproto::{AtomEnum, ConnectionExt as _};

struct I3(UnixStream);

impl I3 {
    fn open(d: &Daemon) -> Result<Option<I3>> {
        let (c, screen) = super::screen::connect(d)?;
        use x11rb::connection::Connection;
        let root = c.setup().roots[screen].root;
        let atom = c.intern_atom(false, b"I3_SOCKET_PATH")?.reply()?.atom;
        let path = c.get_property(false, root, atom, AtomEnum::ANY, 0, 1024)?.reply()?.value;
        if path.is_empty() { return Ok(None); }
        let path = String::from_utf8_lossy(&path).trim_end_matches('\0').to_string();
        let s = UnixStream::connect(&path).context("i3 isn't answering")?;
        s.set_read_timeout(Some(Duration::from_secs(3)))?;
        s.set_write_timeout(Some(Duration::from_secs(3)))?;
        Ok(Some(I3(s)))
    }

    fn ask(&mut self, kind: u32, body: &str) -> Result<Value> {
        let mut m = b"i3-ipc".to_vec();
        m.extend((body.len() as u32).to_ne_bytes());
        m.extend(kind.to_ne_bytes());
        m.extend(body.as_bytes());
        self.0.write_all(&m)?;
        let mut head = [0u8; 14];
        self.0.read_exact(&mut head)?;
        let n = u32::from_ne_bytes(head[6..10].try_into()?) as usize;
        if &head[..6] != b"i3-ipc" || n > 32 * 1024 * 1024 { bail!("i3 sent something unexpected"); }
        let mut b = vec![0u8; n];
        self.0.read_exact(&mut b)?;
        Ok(serde_json::from_slice(&b)?)
    }

    fn run(&mut self, cmd: &str) -> Result<()> {
        let r = self.ask(0, cmd)?;
        for x in r.as_array().into_iter().flatten() {
            if x["success"] != true { bail!("{}", x["error"].as_str().unwrap_or("i3 couldn't do that")); }
        }
        Ok(())
    }

    fn look(&mut self) -> Result<Value> {
        let spaces = self.ask(1, "")?;
        let tree = self.ask(4, "")?;
        let mut windows = vec![];
        fn walk(n: &Value, ws: &str, floating: bool, out: &mut Vec<Value>) {
            let ws = if n["type"] == "workspace" { n["name"].as_str().unwrap_or("") } else { ws };
            if !n["window"].is_null() && !ws.is_empty() && ws != "__i3_scratch" {
                let r = &n["rect"];
                out.push(json!({"id": n["id"], "title": n["name"], "app": n["window_properties"]["class"], "ws": ws, "focused": n["focused"],
                    "floating": floating, "full": n["fullscreen_mode"].as_i64().unwrap_or(0) > 0, "urgent": n["urgent"],
                    "rect": [r["x"], r["y"], r["width"], r["height"]]}));
            }
            for c in n["nodes"].as_array().into_iter().flatten() { walk(c, ws, floating, out); }
            for c in n["floating_nodes"].as_array().into_iter().flatten() { walk(c, ws, true, out); }
        }
        walk(&tree, "", false, &mut windows);
        let spaces: Vec<Value> = spaces.as_array().into_iter().flatten().map(|w| json!({"name": w["name"], "num": w["num"], "focused": w["focused"],
            "visible": w["visible"], "urgent": w["urgent"], "output": w["output"], "rect": [w["rect"]["x"], w["rect"]["y"], w["rect"]["width"], w["rect"]["height"]]})).collect();
        Ok(json!({"ok": true, "wm": "i3", "workspaces": spaces, "windows": windows}))
    }
}

fn quoted(s: &str) -> String {
    format!("\"{}\"", s.replace('\\', "\\\\").replace('"', "\\\""))
}

/// The i3 command for an action, or None when it isn't one that may be asked for.
pub fn command(req: &Value) -> Option<String> {
    let dir = || req["dir"].as_str().filter(|d| ["left", "right", "up", "down"].contains(d));
    let name = || req["name"].as_str().filter(|n| !n.is_empty() && n.len() < 200 && !n.contains(['\n', '\0'])).map(quoted);
    // A window picked from the list, else the focused one.
    let on = match &req["window"] { Value::Null => String::new(), w => format!("[con_id={}] ", w.as_u64()?) };
    Some(match req["do"].as_str()? {
        "workspace" => format!("workspace --no-auto-back-and-forth {}", name()?),
        "send" => format!("{on}move container to workspace {}", name()?),
        "focus" => match dir() { Some(d) => format!("focus {d}"), None if !on.is_empty() => format!("{on}focus"), None => return None },
        "move" => format!("{on}move {}", dir()?),
        "grow" => format!("{on}resize {} {} 8 px or 8 ppt", if req["less"] == true { "shrink" } else { "grow" }, match req["side"].as_str()? { "width" => "width", "height" => "height", _ => return None }),
        "fullscreen" => format!("{on}fullscreen toggle"),
        "float" => format!("{on}floating toggle"),
        "split" => format!("split {}", match req["way"].as_str()? { "h" => "h", "v" => "v", _ => return None }),
        "layout" => format!("layout {}", match req["way"].as_str()? { "tabbed" => "tabbed", "stacking" => "stacking", "split" => "toggle split", _ => return None }),
        "output" => format!("{on}move container to output next"),
        "close" => format!("{on}kill"),
        _ => return None,
    })
}

/// Programs with a menu entry: (id, name).
fn apps() -> Vec<(String, String)> {
    let home = std::env::var("HOME").unwrap_or_default();
    let data = std::env::var("XDG_DATA_DIRS").unwrap_or_else(|_| "/usr/local/share:/usr/share".into());
    let mut found = std::collections::BTreeMap::new();
    let dirs = std::iter::once(format!("{home}/.local/share")).chain(data.split(':').map(String::from)).chain([format!("{home}/.local/share/flatpak/exports/share"), "/var/lib/flatpak/exports/share".into()]);
    for dir in dirs {
        for e in std::fs::read_dir(format!("{dir}/applications")).into_iter().flatten().flatten() {
            let file = e.file_name().to_string_lossy().to_string();
            let Some(id) = file.strip_suffix(".desktop") else { continue };
            if found.contains_key(id) { continue; }
            let Ok(text) = std::fs::read_to_string(e.path()) else { continue };
            let main: Vec<&str> = text.lines().skip_while(|l| l.trim() != "[Desktop Entry]").skip(1).take_while(|l| !l.starts_with('[')).collect();
            let get = |k: &str| main.iter().find_map(|l| l.strip_prefix(k)?.trim_start().strip_prefix('=')).map(str::trim);
            let hidden = get("NoDisplay") == Some("true") || get("Hidden") == Some("true") || get("Type") != Some("Application") || get("Exec").is_none();
            // Hidden ones are remembered too: they hide the same entry of a later folder.
            found.insert(id.to_string(), get("Name").filter(|_| !hidden).map(String::from));
        }
    }
    let mut list: Vec<_> = found.into_iter().filter_map(|(id, n)| Some((id, n?))).collect();
    list.sort_by_key(|(_, n)| n.to_lowercase());
    list
}

fn act(d: &Daemon, req: &Value) -> Result<Value> {
    match req["do"].as_str() {
        Some("apps") => return Ok(json!({"ok": true, "apps": apps().iter().map(|(id, n)| json!({"id": id, "name": n})).collect::<Vec<_>>()})),
        Some("launch") => {
            let id = req["id"].as_str().unwrap_or("");
            if !apps().iter().any(|(i, _)| i == id) { bail!("That program isn't in this computer's menu any more"); }
            let (display, xauth) = super::screen::display_env(d);
            let mut c = std::process::Command::new("gtk-launch");
            c.arg(id).env("DISPLAY", display).stdin(std::process::Stdio::null()).stdout(std::process::Stdio::null()).stderr(std::process::Stdio::null());
            if let Some(x) = xauth { c.env("XAUTHORITY", x); }
            let mut child = c.spawn().context("gtk-launch is needed to start programs (it comes with GTK)")?;
            std::thread::spawn(move || { let _ = child.wait(); });
            return Ok(json!({"ok": true}));
        }
        _ => {}
    }
    let Some(mut i3) = I3::open(d)? else { return Ok(json!({"ok": true, "wm": null, "workspaces": [], "windows": []})) };
    if !req["do"].is_null() {
        let Some(cmd) = command(req) else { bail!("Ripple on this computer doesn't know that window action") };
        i3.run(&cmd)?;
    }
    i3.look()
}

pub async fn handle(d: &Arc<Daemon>, req: &Value) -> Value {
    if !d.cfg.read().unwrap().remote_desktop {
        return json!({"error": "Remote desktop is turned off on this computer. Turn it on with: ripple config remote_desktop true"});
    }
    let (d, req) = (d.clone(), req.clone());
    match tokio::task::spawn_blocking(move || act(&d, &req)).await {
        Ok(Ok(v)) => v,
        Ok(Err(e)) => json!({"error": format!("{e:#}")}),
        Err(e) => json!({"error": e.to_string()}),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_known_actions_and_no_way_out_of_a_name() {
        assert_eq!(command(&json!({"do": "workspace", "name": "2"})).unwrap(), "workspace --no-auto-back-and-forth \"2\"");
        assert_eq!(command(&json!({"do": "workspace", "name": "a\"; exec rm"})).unwrap(), "workspace --no-auto-back-and-forth \"a\\\"; exec rm\"");
        assert_eq!(command(&json!({"do": "focus", "window": 12})).unwrap(), "[con_id=12] focus");
        assert_eq!(command(&json!({"do": "move", "dir": "left"})).unwrap(), "move left");
        for bad in [json!({"do": "exec", "name": "x"}), json!({"do": "move", "dir": "left; exec x"}), json!({"do": "focus"}), json!({"do": "close", "window": "1] kill"}), json!({"do": "workspace", "name": "a\nb"})] {
            assert!(command(&bad).is_none(), "{bad}");
        }
    }
}
