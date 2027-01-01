//! Request handling for every stream, local (Unix socket) or remote (QUIC).

use super::Daemon;
use super::session::Out;
use crate::proto::{self, Frame};
use anyhow::{Result, anyhow, bail};
use serde_json::{Value, json};
use std::path::Path;
use std::sync::Arc;
use tokio::io::{AsyncRead, AsyncWrite};
use tokio::sync::{broadcast, mpsc};

#[derive(Clone)]
pub struct Peer {
    pub local: bool,
    pub fp: String,
    pub addr: String,
}

pub async fn serve_unix(d: Arc<Daemon>, path: &Path) -> Result<()> {
    if path.exists() {
        if tokio::net::UnixStream::connect(path).await.is_ok() {
            bail!("Ripple is already running");
        }
        let _ = std::fs::remove_file(path);
    }
    let l = tokio::net::UnixListener::bind(path)?;
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = std::fs::set_permissions(path, std::fs::Permissions::from_mode(0o600));
    }
    tokio::spawn(async move {
        loop {
            let Ok((s, _)) = l.accept().await else { continue };
            // Only this user's programs may talk to the daemon.
            let same_user = s.peer_cred().map(|c| c.uid() == unsafe { libc::getuid() }).unwrap_or(false);
            if !same_user {
                continue;
            }
            let d = d.clone();
            tokio::spawn(async move {
                let (r, w) = s.into_split();
                let _ = handle(d, Peer { local: true, fp: String::new(), addr: "local".into() }, r, w).await;
            });
        }
    });
    Ok(())
}

pub async fn serve_quic(d: Arc<Daemon>, ep: quinn::Endpoint) {
    while let Some(inc) = ep.accept().await {
        let d = d.clone();
        tokio::spawn(async move {
            let Ok(conn) = inc.await else { return };
            let Some(fp) = crate::tls::peer_fingerprint(&conn) else { return };
            let addr = crate::net::canonical(conn.remote_address()).to_string();
            if d.is_trusted(&fp) {
                d.touch_device(&fp);
                let _ = d.events.send(json!({"event": "device", "fp": fp, "connected": true, "addr": addr}));
            }
            loop {
                let Ok((send, recv)) = conn.accept_bi().await else { break };
                let d = d.clone();
                let peer = Peer { local: false, fp: fp.clone(), addr: addr.clone() };
                tokio::spawn(async move {
                    let _ = handle(d, peer, recv, send).await;
                });
            }
            if d.is_trusted(&fp) {
                let _ = d.events.send(json!({"event": "device", "fp": fp, "connected": false}));
            }
        });
    }
}

fn err(msg: impl Into<String>) -> Value {
    json!({"error": msg.into()})
}

pub async fn handle<R, W>(d: Arc<Daemon>, peer: Peer, mut r: R, mut w: W) -> Result<()>
where
    R: AsyncRead + Unpin + Send + 'static,
    W: AsyncWrite + Unpin + Send + 'static,
{
    let req = proto::read_json(&mut r).await?;
    let op = req["op"].as_str().unwrap_or("").to_string();
    let trusted = peer.local || d.is_trusted(&peer.fp);
    if !trusted && op != "pair" {
        proto::write_json(&mut w, &err("This phone isn't paired with this computer (or was forgotten). Pair again.")).await?;
        return Ok(());
    }
    let local_only = ["pair_code", "pair_answer", "devices", "forget", "config", "set_config", "offer", "notify", "set_env", "clip_clear"];
    if !peer.local && local_only.contains(&op.as_str()) {
        proto::write_json(&mut w, &err("Only allowed on the computer itself")).await?;
        return Ok(());
    }
    let reply: Value = match op.as_str() {
        "hello" | "info" => json!({"computer": d.info(), "sessions": d.list_sessions(), "doorbell": doorbell_status(&d)}),
        "stats" => super::stats::stats().await,
        "power" => super::stats::power(&d, req["action"].as_str().unwrap_or(""), &req),
        // Wake another computer on this network for a phone that is not on it.
        "wake_others" => super::stats::send_magic(&req["macs"].as_array().map(|a| a.iter().filter_map(|m| m.as_str().map(String::from)).collect::<Vec<_>>()).unwrap_or_default()),
        "clip_set" => {
            let from = if peer.local { "computer" } else { "phone" };
            let added = d.add_clip(req["text"].as_str().unwrap_or("").to_string(), from);
            json!({"ok": true, "added": added})
        }
        "clip_list" => json!({"clips": d.clips.lock().unwrap().clone(), "enabled": d.cfg.read().unwrap().clipboard_sync}),
        "clip_clear" => { d.clips.lock().unwrap().clear(); json!({"ok": true}) }
        "sessions" => json!({"sessions": d.list_sessions()}),
        "monitor_list" => super::monitor::overview(&d),
        "monitor_start" => super::monitor::Monitors::start(&d, &req),
        "monitor_tell_all" => {
            d.cfg.write().unwrap().tell_when_done = req["on"].as_bool().unwrap_or(true);
            let _ = d.save_config();
            json!({"ok": true})
        }
        "monitor_edit" => d.monitors.edit(&req),
        "monitor_cancel" => d.monitors.cancel(req["id"].as_u64().unwrap_or(0)),
        "set_env" => {
            const KEEP: [&str; 10] = ["DISPLAY", "WAYLAND_DISPLAY", "XAUTHORITY", "DBUS_SESSION_BUS_ADDRESS", "SSH_AUTH_SOCK", "GPG_AGENT_INFO", "XDG_SESSION_TYPE", "XDG_CURRENT_DESKTOP", "LANG", "PATH"];
            let mut env = vec![];
            if let Some(m) = req["env"].as_object() {
                for (k, v) in m {
                    if KEEP.contains(&k.as_str()) {
                        if let Some(v) = v.as_str() {
                            env.push((k.clone(), v.to_string()));
                        }
                    }
                }
            }
            *d.session_env.lock().unwrap() = env;
            json!({"ok": true})
        }
        "set_look" => {
            let look = req["look"].as_str().unwrap_or("AQUA").to_uppercase();
            let follow = d.cfg.read().unwrap().follow_phone_look;
            if peer.local || follow {
                if ["AQUA", "BLISS", "DARK", "SUPER"].contains(&look.as_str()) {
                    d.cfg.write().unwrap().look = look.clone();
                    let _ = d.save_config();
                    let _ = d.events.send(json!({"event": "look", "look": look}));
                }
            }
            json!({"ok": true, "look": d.cfg.read().unwrap().look.clone()})
        }
        "new" => {
            let cols = req["cols"].as_u64().unwrap_or(80) as u16;
            let rows = req["rows"].as_u64().unwrap_or(24) as u16;
            match d.new_session(str_opt(&req, "name"), str_opt(&req, "cwd"), str_opt(&req, "command"), cols, rows) {
                Ok(s) => json!({"id": s.id, "session": s.summary()}),
                Err(e) => err(e.to_string()),
            }
        }
        // "created" comes from a phone that could only ask later (it was out of reach): the number may belong to another session by now.
        "kill" => match d.session(req["id"].as_u64().unwrap_or(0) as u32).filter(|s| req["created"].as_u64().is_none_or(|c| c == s.created)) {
            Some(s) => {
                d.close_session(&s);
                json!({"ok": true})
            }
            None => err("That session has already ended"),
        },
        "rename" => match d.session(req["id"].as_u64().unwrap_or(0) as u32) {
            Some(s) => {
                *s.name.lock().unwrap() = req["name"].as_str().unwrap_or("Terminal").to_string();
                d.sessions_changed();
                json!({"ok": true})
            }
            None => err("That session has already ended"),
        },
        "peek" => match d.session(req["id"].as_u64().unwrap_or(0) as u32) {
            Some(s) => json!({"text": s.peek(), "session": s.summary()}),
            None => err("That session has ended"),
        },
        "input" => match d.session(req["id"].as_u64().unwrap_or(0) as u32) {
            Some(s) => {
                let text = req["text"].as_str().unwrap_or("").as_bytes();
                s.by_hand(text);
                s.write(text).await?;
                json!({"ok": true})
            }
            None => err("That session has ended"),
        },
        "attach" => return attach(d, peer.local, req, r, w).await,
        "update" => return super::handover::update(d, req, w).await,
        "wm" => super::wm::handle(&d, &req).await,
        "screen" => return super::screen::serve(d, req, r, w).await,
        "watch" => return watch(d, peer, r, w).await,
        "pair" => pair(&d, &peer, &req).await,
        "pair_code" => {
            let code = d.new_code();
            let uri = d.pair_uri(&code);
            let qr = qrcode::QrCode::new(uri.as_bytes()).map_err(|e| anyhow!("{e}"))?;
            let text = qr.render::<qrcode::render::unicode::Dense1x2>().quiet_zone(true).build();
            let svg = qr.render::<qrcode::render::svg::Color>().min_dimensions(260, 260).build();
            let pretty = format!("{}-{}", &code[..5], &code[5..]);
            json!({"code": pretty, "uri": uri, "qr_text": text, "qr_svg": svg, "computer": d.info()})
        }
        "pair_answer" => {
            let id = req["request"].as_str().unwrap_or("");
            match d.pending.lock().unwrap().remove(id) {
                Some(p) => {
                    let _ = p.reply.send(req["allow"].as_bool().unwrap_or(false));
                    json!({"ok": true})
                }
                None => err("That request has expired"),
            }
        }
        "pending" => {
            let list: Vec<Value> = d.pending.lock().unwrap().iter().map(|(k, p)| json!({"request": k, "device": p.device, "compare": p.compare})).collect();
            json!({"pending": list})
        }
        "devices" => json!({"devices": d.devices.lock().unwrap().clone()}),
        "forget" => {
            let fp = req["fp"].as_str().unwrap_or("").to_string();
            d.devices.lock().unwrap().retain(|x| x.fp != fp);
            d.save_devices()?;
            let _ = d.events.send(json!({"event": "devices"}));
            json!({"ok": true})
        }
        "config" => json!({"config": d.cfg.read().unwrap().clone(), "socket": super::socket_path(), "fingerprint": d.id.fingerprint()}),
        "set_config" => set_config(&d, &req),
        "offer" => {
            let path = req["path"].as_str().unwrap_or("");
            match super::files::offer(&d, path).await {
                Ok(v) => v,
                Err(e) => err(e.to_string()),
            }
        }
        "notify" => {
            let _ = d.events.send(json!({"event": "attention", "session": req["session"].as_u64().unwrap_or(0), "name": req["title"].as_str().unwrap_or("Ripple"), "text": req["text"].as_str().unwrap_or(""), "kind": "message"}));
            json!({"ok": true})
        }
        "ls" | "stat" | "mkdir" | "rm" | "mv" | "home" | "du" | "thumb" => match super::files::simple(&d, &op, &req).await {
            Ok(v) => v,
            Err(e) => err(e.to_string()),
        },
        "file_job" => super::filejobs::start(&req).unwrap_or_else(|e| err(e.to_string())),
        "file_job_state" => super::filejobs::state(&req).unwrap_or_else(|e| err(e.to_string())),
        "sync_tree" | "sync_rm" | "find_dirs" | "find" => match super::folder::simple(&op, &req).await {
            Ok(v) => v,
            Err(e) => err(e.to_string()),
        },
        "sync_watch" => return super::folder::watch(req, r, w).await,
        "get" => return super::files::get(req, r, w).await,
        "put" => return super::files::put(d, req, r, w).await,
        _ => err(format!("unknown request {op}")),
    };
    proto::write_json(&mut w, &reply).await?;
    Ok(())
}

fn doorbell_status(d: &Daemon) -> Value {
    let (ok, msg) = d.doorbell_state.lock().unwrap().clone();
    json!({"listening": ok, "message": msg, "enabled": d.cfg.read().unwrap().doorbell_enabled})
}

fn str_opt(v: &Value, k: &str) -> Option<String> {
    v[k].as_str().map(String::from).filter(|s| !s.is_empty())
}

fn set_config(d: &Arc<Daemon>, req: &Value) -> Value {
    {
        let mut c = d.cfg.write().unwrap();
        if let Some(v) = req["name"].as_str() {
            c.name = v.to_string();
        }
        if let Some(v) = req["shell"].as_str() {
            c.shell = v.to_string();
        }
        if let Some(v) = req["doorbell_enabled"].as_bool() {
            c.doorbell_enabled = v;
        }
        if let Some(v) = req["doorbell_server"].as_str() {
            c.doorbell.server = v.trim_end_matches('/').to_string();
        }
        if let Some(v) = req["upnp"].as_bool() {
            c.upnp = v;
        }
        if let Some(v) = req["notify_quiet_secs"].as_u64() {
            c.notify_quiet_secs = v;
        }
        if let Some(v) = req["shared_dir"].as_str() {
            c.shared_dir = v.to_string();
            let _ = std::fs::create_dir_all(v);
        }
        if let Some(v) = req["auto_update"].as_bool() {
            c.auto_update = v;
        }
        if let Some(v) = req["follow_phone_look"].as_bool() {
            c.follow_phone_look = v;
        }
        if let Some(v) = req["restore_sessions"].as_bool() {
            c.restore_sessions = v;
        }
        if let Some(v) = req["remote_desktop"].as_bool() {
            c.remote_desktop = v;
        }
        if let Some(v) = req["clipboard_sync"].as_bool() {
            c.clipboard_sync = v;
        }
        if let Some(v) = req["extra_addresses"].as_array() {
            c.extra_addresses = v.iter().filter_map(|x| x.as_str().map(String::from)).filter(|s| !s.trim().is_empty()).collect();
        }
        if let Some(v) = req["port"].as_u64() {
            c.port = v as u16;
        }
        if let Some(v) = req["checkin_minutes"].as_u64() {
            c.checkin_minutes = v.min(120);
        }
    }
    let _ = d.save_config();
    super::reach::restart_doorbell(d.clone());
    json!({"ok": true, "config": d.cfg.read().unwrap().clone()})
}

async fn pair(d: &Arc<Daemon>, peer: &Peer, req: &Value) -> Value {
    if peer.local {
        return err("Pair from the phone");
    }
    let device = req["device"].as_str().unwrap_or("Phone").chars().take(60).collect::<String>();
    let my_fp = d.id.fingerprint();
    let mut ok = false;
    if let Some(proof) = req["proof"].as_str() {
        let now = crate::util::now_secs();
        let codes: Vec<String> = d.codes.lock().unwrap().iter().filter(|(_, e)| *e > now).map(|(c, _)| c.clone()).collect();
        for c in &codes {
            let want = crate::util::hmac_hex(c.as_bytes(), &[my_fp.as_bytes(), peer.fp.as_bytes()]);
            if crate::util::ct_eq(&want, proof) {
                ok = true;
                d.codes.lock().unwrap().retain(|(x, _)| x != c);
            }
        }
        if !ok {
            return err("That pairing code is wrong or has expired. Show a new one on the computer.");
        }
    } else {
        // Ask the person at the computer.
        let (tx, rx) = tokio::sync::oneshot::channel();
        let rid = hex::encode(crate::util::random_bytes(6));
        let compare = crate::util::compare_code(&my_fp, &peer.fp);
        d.pending.lock().unwrap().insert(rid.clone(), super::PairRequest { device: device.clone(), fp: peer.fp.clone(), compare: compare.clone(), reply: tx });
        let _ = d.events.send(json!({"event": "pair_request", "request": rid, "device": device, "compare": compare, "addr": peer.addr}));
        let _ = std::process::Command::new("notify-send")
            .args(["-a", "Ripple", "-i", "utilities-terminal", &format!("{device} wants to connect"), &format!("Open Ripple to allow it. Code {compare}")])
            .spawn();
        ok = matches!(tokio::time::timeout(std::time::Duration::from_secs(180), rx).await, Ok(Ok(true)));
        d.pending.lock().unwrap().remove(&rid);
        let _ = d.events.send(json!({"event": "pair_done", "request": rid}));
        if !ok {
            return err("The computer didn't allow this phone");
        }
    }
    {
        let mut list = d.devices.lock().unwrap();
        list.retain(|x| x.fp != peer.fp);
        list.push(super::Device { fp: peer.fp.clone(), name: device, added: crate::util::now_secs(), last_seen: crate::util::now_secs() });
    }
    let _ = d.save_devices();
    let _ = d.events.send(json!({"event": "devices"}));
    json!({"ok": true, "computer": d.info()})
}

async fn watch<R, W>(d: Arc<Daemon>, peer: Peer, mut r: R, mut w: W) -> Result<()>
where
    R: AsyncRead + Unpin + Send + 'static,
    W: AsyncWrite + Unpin + Send + 'static,
{
    let mut rx = d.events.subscribe();
    proto::write_json(&mut w, &json!({"ok": true, "sessions": d.list_sessions(), "computer": d.info()})).await?;
    if let Some(ev) = super::going::leaving() { proto::write_json(&mut w, &ev).await?; }
    if peer.local {
        let list: Vec<Value> = d.pending.lock().unwrap().iter().map(|(k, p)| json!({"event": "pair_request", "request": k, "device": p.device, "compare": p.compare})).collect();
        for ev in list {
            proto::write_json(&mut w, &ev).await?;
        }
    }
    let (closed_tx, mut closed) = tokio::sync::oneshot::channel::<()>();
    tokio::spawn(async move {
        while let Ok(Some(_)) = proto::read_frame(&mut r).await {}
        let _ = closed_tx.send(());
    });
    loop {
        tokio::select! {
            ev = rx.recv() => match ev {
                Ok(ev) => {
                    let private = ev["event"] == "pair_request" || ev["event"] == "pair_done" || ev["event"] == "devices";
                    if private && !peer.local { continue; }
                    proto::write_json(&mut w, &ev).await?;
                }
                Err(broadcast::error::RecvError::Lagged(_)) => {
                    proto::write_json(&mut w, &json!({"event": "sessions", "sessions": d.list_sessions()})).await?;
                }
                Err(_) => break,
            },
            _ = &mut closed => break,
        }
    }
    Ok(())
}

/// Size news for a client that can show a terminal of any size.
fn size_json(sess: &super::session::Session, me: u64, size: (u16, u16)) -> Value {
    let (who, local) = sess.wanted_size().map(|w| (w.0, w.1)).unwrap_or((me, false));
    json!({"size": [size.0, size.1], "yours": who == me, "from": if local { "computer" } else { "phone" }})
}

async fn attach<R, W>(d: Arc<Daemon>, local: bool, req: Value, mut r: R, mut w: W) -> Result<()>
where
    R: AsyncRead + Unpin + Send + 'static,
    W: AsyncWrite + Unpin + Send + 'static,
{
    let cols = req["cols"].as_u64().unwrap_or(80) as u16;
    let rows = req["rows"].as_u64().unwrap_or(24) as u16;
    let history = req["history"].as_bool().unwrap_or(true);
    let sess = match req["id"].as_u64() {
        Some(id) => match d.session(id as u32) {
            Some(s) => s,
            None => {
                proto::write_json(&mut w, &err("That session has ended")).await?;
                return Ok(());
            }
        },
        // Only a request with no id at all starts a session; a bad id (negative, text) must never create one.
        None if !req["id"].is_null() => {
            proto::write_json(&mut w, &err("That session has ended")).await?;
            return Ok(());
        }
        None => match d.new_session(str_opt(&req, "name"), str_opt(&req, "cwd"), str_opt(&req, "command"), cols, rows) {
            Ok(s) => s,
            Err(e) => {
                proto::write_json(&mut w, &err(e.to_string())).await?;
                return Ok(());
            }
        },
    };
    // Several clients can watch one terminal (phones and windows on the computer), and it has one size (see Session::wanted_size). Clients
    // that say "mirror" are told that size and every change to it, in order with the output, and show the terminal exactly as it is.
    // Before, only the output was sent: a client with another size drew lines meant for someone else's width, which is what garbled
    // full-screen programs like opencode. A burst of size changes (a keyboard sliding up, a window being dragged) is settled first.
    let mirror = req["mirror"].as_bool().unwrap_or(false);
    static NEXT_CLIENT: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(1);
    let me = NEXT_CLIENT.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
    let sized = !req["keep_size"].as_bool().unwrap_or(false);
    if sized {
        sess.join(me, local, (cols, rows), req["fit"].as_bool().unwrap_or(false), req["follow"].as_bool().unwrap_or(false));
        sess.apply_size();
    }
    let mut settle: Option<tokio::time::Instant> = None;
    let (snap, mut shown, mut out) = sess.subscribe_with_snapshot(history);
    proto::write_json(&mut w, &json!({"ok": true, "id": sess.id, "session": sess.summary()})).await?;
    if mirror { proto::write_json(&mut w, &size_json(&sess, me, shown)).await?; }
    proto::write_data(&mut w, &snap).await?;
    d.sessions_changed();
    let (in_tx, mut input) = mpsc::channel::<Frame>(256);
    tokio::spawn(async move {
        while let Ok(Some(f)) = proto::read_frame(&mut r).await {
            if in_tx.send(f).await.is_err() {
                break;
            }
        }
    });
    let mut ended = sess.ended.subscribe();
    let result: Result<()> = async {
        loop {
            let finished: Option<i32> = *ended.borrow();
            if let Some(code) = finished {
                proto::write_json(&mut w, &json!({"ended": code})).await?;
                break;
            }
            tokio::select! {
                b = out.recv() => match b {
                    Ok(first) => {
                        // Coalesce bursts into one write, up to a change of size.
                        let mut buf: Vec<u8> = vec![];
                        let mut next = Some(first);
                        let mut size = None;
                        while let Some(item) = next.take() {
                            match item {
                                Out::Data(b) => buf.extend_from_slice(&b),
                                Out::Size(c, r) => { size = Some((c, r)); break; }
                            }
                            if buf.len() < 256 * 1024 { next = out.try_recv().ok(); }
                        }
                        if !buf.is_empty() { proto::write_data(&mut w, &buf).await?; }
                        if let Some(s) = size { shown = s; if mirror { proto::write_json(&mut w, &size_json(&sess, me, shown)).await?; } }
                    }
                    Err(broadcast::error::RecvError::Lagged(_)) => {
                        let (snap, size) = sess.snapshot(false);
                        if mirror && size != shown { shown = size; proto::write_json(&mut w, &size_json(&sess, me, shown)).await?; }
                        proto::write_data(&mut w, &snap).await?;
                    }
                    Err(_) => break,
                },
                _ = async { match settle { Some(t) => tokio::time::sleep_until(t).await, None => std::future::pending().await } } => {
                    settle = None;
                    sess.apply_size();
                }
                f = input.recv() => match f {
                    Some(Frame::Data(bytes)) => {
                        if sized && !super::session::automatic(&bytes) { sess.used(me); sess.apply_size(); }
                        sess.by_hand(&bytes);
                        sess.write(&bytes).await?;
                    }
                    Some(Frame::Json(v)) => {
                        if let Some(sz) = v.get("resize").and_then(|s| s.as_array()) {
                            if sz.len() == 2 {
                                sess.set_client(me, Some((sz[0].as_u64().unwrap_or(80) as u16, sz[1].as_u64().unwrap_or(24) as u16)), None, None);
                                settle = Some(tokio::time::Instant::now() + std::time::Duration::from_millis(140));
                            }
                        } else if let Some(fit) = v["fit"].as_bool() {
                            sess.set_client(me, None, Some(fit), v["follow"].as_bool());
                            sess.apply_size();
                            if mirror { proto::write_json(&mut w, &size_json(&sess, me, shown)).await?; }
                        } else if v["redraw"].as_bool() == Some(true) {
                            let (snap, size) = sess.snapshot(v["history"].as_bool().unwrap_or(false));
                            if mirror && size != shown { shown = size; proto::write_json(&mut w, &size_json(&sess, me, shown)).await?; }
                            proto::write_data(&mut w, &snap).await?;
                        } else if v["detach"].as_bool() == Some(true) {
                            break;
                        }
                    }
                    None => break,
                },
                _ = ended.changed() => {}
            }
        }
        Ok(())
    }
    .await;
    drop(out);
    // The ones still looking get their say again (a phone that asked for its own size has gone, the window on the computer closed).
    sess.leave(me);
    sess.apply_size();
    d.sessions_changed();
    result
}
