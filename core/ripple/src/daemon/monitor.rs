//! One-shot monitors owned by the daemon. They are deliberately not restored
//! after a daemon restart: an old action must never run against a new session.
//! (Moving to an updated version keeps the sessions, so there they carry on.)
use super::{Daemon, session::Session};
use serde_json::{Value, json};
use std::collections::{BTreeMap, HashSet};
use std::sync::{Arc, Mutex};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{Duration, Instant};

const SETTLE: Duration = Duration::from_secs(20);
const COUNTDOWN: Duration = Duration::from_secs(30);
/// Only telling someone is harmless when it is wrong, so it waits less than an action does.
const TELL_SETTLE: Duration = Duration::from_secs(6);
/// A question stays on the screen; an odd picture between two others does not.
const ASK_SETTLE: Duration = Duration::from_secs(5);

#[derive(Default)]
pub struct Monitors {
    next: AtomicU64,
    items: Mutex<BTreeMap<u64, Value>>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum ClaudeState {
    Working,
    Ready,
    /// At its prompt, but something it started itself is still running (a shell or an agent); it carries on when that ends.
    Background,
    Limit,
    LimitAuto,
    Unknown,
}

/// What people call the assistant that runs as `program`, or None when it is something else.
pub fn assistant(program: &str) -> Option<&'static str> {
    match program {
        "claude" | "claude-code" => Some("Claude"),
        p if p == "opencode" || p == "opencode2" || p == ".opencode" => Some("OpenCode"),
        _ => None,
    }
}

/// OpenCode: its box ends in a row that starts with ╹, and the line under that says "esc interrupt" while it works. A question or a request
/// for permission takes the place of the box.
fn opencode_state(text: &str) -> ClaudeState {
    let lines: Vec<&str> = text.lines().map(str::trim_end).filter(|l| !l.trim().is_empty()).collect();
    let tail = lines[lines.len().saturating_sub(14)..].join("\n").to_lowercase();
    let Some(end) = lines.iter().rposition(|l| l.trim_start().starts_with('╹')) else { return ClaudeState::Unknown };
    // A question drawn below an older box counts, one further up was answered.
    let below = lines[end + 1..].join(" ").to_lowercase();
    if below.contains("permission required") || below.contains("esc dismiss") { return ClaudeState::Unknown; }
    if below.contains("interrupt") {
        if tail.contains("retrying") && (tail.contains("limit") || tail.contains("quota")) { return ClaudeState::LimitAuto; }
        return ClaudeState::Working;
    }
    if tail.contains("usage limit") || tail.contains("usage_limit") || tail.contains("limit reached") || tail.contains("limit_exceeded") || tail.contains("quota exceeded") { return ClaudeState::Limit; }
    if below.contains("commands") || below.contains("agents") { return ClaudeState::Ready; }
    ClaudeState::Unknown
}

/// A line Claude Code itself writes when a turn broke off. Its own words may well mention an error or a permission; those don't count.
fn broke_off(line: &str) -> bool {
    let t = line.trim().trim_start_matches(['⎿', '●', '⏺', '│', '✗', '\u{a0}', ' ']).to_lowercase();
    t.starts_with("interrupted") || t.starts_with("api error") || t.starts_with("error:") || t.starts_with("request failed") || t.starts_with("[request interrupted")
}

/// A choice to make: "❯ 1. Yes" with the other answers under it.
fn choosing(line: &str) -> bool {
    line.trim_start_matches(['│', ' ']).strip_prefix('❯').is_some_and(|l| { let l = l.trim_start_matches([' ', '\u{a0}']); l.starts_with("1. ") || l.starts_with("2. ") || l.starts_with("3. ") })
}

/// A question on the screen that nobody could take for anything else.
fn asks(text: &str) -> bool {
    let lines: Vec<&str> = text.lines().filter(|l| !l.trim().is_empty()).collect();
    lines[lines.len().saturating_sub(16)..].iter().any(|l| choosing(l) || l.contains("△ Permission required"))
}

fn claude_state(text: &str, program: &str) -> ClaudeState {
    match assistant(program) {
        Some("OpenCode") => return opencode_state(text),
        Some(_) => {}
        None => return ClaudeState::Unknown,
    }
    let lines: Vec<&str> = text.lines().collect();
    let visible = &lines[lines.len().saturating_sub(14)..];
    let footer = visible.join(" ").to_lowercase();
    let footer = footer.split_whitespace().collect::<Vec<_>>().join(" ");
    // Claude often leaves old limit messages in the transcript. Prefer the
    // live status area below the last prompt separator when one is present.
    let status_start = visible.iter().rposition(|line| line.chars().filter(|c| *c == '─').count() >= 5)
        .map(|index| index + 1).unwrap_or(0);
    let status = visible[status_start..].join(" ").to_lowercase();
    let status = status.split_whitespace().collect::<Vec<_>>().join(" ");
    // An active automatic wait takes priority over a generic active indicator.
    if (status.contains("continuing automatically at ") || status.contains("continuing automatically in ")
        || (status.contains("continuing shortly") && status.contains("esc to cancel")))
        && (status.contains("limit") || status.contains("esc to cancel"))
    {
        return ClaudeState::LimitAuto;
    }
    if status.contains("esc to interrupt") {
        return ClaudeState::Working;
    }
    if status.contains("press enter to continue") {
        return ClaudeState::Unknown;
    }
    if status.contains("hit your") && status.contains("limit")
        || status.contains("limit reached") || status.contains("usage limit")
        && (status.contains("reset") || status.contains("reached"))
    {
        return ClaudeState::Limit;
    }
    // A previous limit notice can remain above the input after a restart or
    // redraw, even when the live countdown is missing. It is ambiguous, so
    // never treat that screen as completion.
    if footer.contains("hit your") && footer.contains("limit")
        || footer.contains("limit reached") || footer.contains("usage limit")
        && (footer.contains("reset") || footer.contains("reached"))
    {
        return ClaudeState::Limit;
    }
    // Do not treat dialogs, interruptions, failures or running subagents as a
    // finished response, even when an input prompt is visible behind them.
    let prompt = lines.iter().rev().take(14).any(|line| line.trim_start().starts_with('❯'));
    if prompt && !status.contains("esc to cancel") && works_in_background(&status) {
        return ClaudeState::Background;
    }
    // Only what belongs to the program counts, not the answer above the box: that often says "error", "failed" or "permission", and every
    // such answer was taken for a question, so it was never reported as finished.
    if ["esc to cancel", "press enter to continue", "interrupted", "retrying", "agent running", "agents running"].iter().any(|s| status.contains(s))
        || visible.iter().any(|l| choosing(l))
        || visible[..status_start].iter().rev().filter(|l| { let t = l.trim(); !t.is_empty() && !t.starts_with('❯') && !t.chars().all(|c| c == '─') }).take(2).any(|l| broke_off(l))
    {
        return ClaudeState::Unknown;
    }
    if prompt && ["shift+tab to cycle", "bypass permissions", "auto mode on", "accept edits", "plan mode", "? for shortcuts"]
            .iter().any(|s| footer.contains(s))
    {
        return ClaudeState::Ready;
    }
    ClaudeState::Unknown
}

/// "1 shell", "2 shells", "← 1 agent" in the line under the prompt.
fn works_in_background(status: &str) -> bool {
    let words: Vec<&str> = status.split([' ', '·', ',', '\u{a0}']).filter(|w| !w.is_empty()).collect();
    words.windows(2).any(|w| w[0].parse::<u32>().is_ok_and(|n| n > 0) && ["shell", "shells", "agent", "agents", "task", "tasks", "monitor", "monitors"].contains(&w[1]))
}

/// After this long at its prompt with something still running in the background (a server it started, say), it counts as finished.
const BACKGROUND: Duration = Duration::from_secs(30 * 60);
/// Nobody's words are interrupted: this long after the last key press nothing is typed for them.
fn hands_off_time() -> Duration {
    static T: std::sync::OnceLock<Duration> = std::sync::OnceLock::new();
    // Shorter in tests only.
    *T.get_or_init(|| Duration::from_secs(std::env::var("RIPPLE_TEST_HANDS_OFF").ok().and_then(|v| v.parse().ok()).unwrap_or(60)))
}

/// What Claude is doing in a session, in one word for the phone: working, ready, typing (someone is writing to it), background, limit or
/// asking. None when it isn't running Claude.
fn state_word(s: &Session) -> Option<&'static str> {
    let (program, _) = s.foreground();
    assistant(&program)?;
    Some(match claude_state(&s.peek(), &program) {
        ClaudeState::Working => "working",
        ClaudeState::Ready if s.has_draft() || s.hands_off().0 < Duration::from_secs(5) => "typing",
        ClaudeState::Ready => "ready",
        ClaudeState::Background => "background",
        ClaudeState::Limit | ClaudeState::LimitAuto => "limit",
        ClaudeState::Unknown => "asking",
    })
}

/// The monitors, and how Claude is doing in every session (also those nothing watches).
pub fn overview(d: &Daemon) -> Value {
    let mut v = d.monitors.list();
    let sessions: Vec<_> = d.sessions.lock().unwrap().values().cloned().collect();
    v["agents"] = json!(sessions.iter().filter_map(|s| Some((s.id.to_string(), json!(assistant(&s.foreground().0)?)))).collect::<serde_json::Map<_, _>>());
    v["tell_all"] = json!(d.cfg.read().unwrap().tell_when_done);
    v["states"] = json!(sessions.iter().filter_map(|s| Some((s.id.to_string(), json!(state_word(s)?)))).collect::<serde_json::Map<_, _>>());
    v
}

/// The last thing it said, for the notification.
fn last_line(text: &str) -> Option<String> {
    let lines: Vec<&str> = text.lines().collect();
    let rule = |l: &str| l.chars().filter(|c| *c == '─').count() >= 5;
    let end = match lines.iter().rposition(|l| l.trim_start().starts_with('╹')) {
        // OpenCode: above its box, which is drawn with a bar on the left.
        Some(e) => lines[..e].iter().rposition(|l| !l.trim_start().starts_with('┃')).map_or(0, |i| i + 1),
        None => { let e = lines.iter().rposition(|l| rule(l))?; lines[..e].iter().rposition(|l| rule(l))? }
    };
    lines[..end].iter().rev().map(|l| l.trim().trim_start_matches(['●', '⏺', '⎿', ' ']).trim())
        .find(|l| l.chars().filter(|c| c.is_alphabetic()).count() >= 3 && !l.starts_with(['┃', '▣', '✻', '✳', '✽', '✢', '※']) && !(l.contains(" · ") && l.ends_with('s')))
        .map(|l| l.chars().take(180).collect())
}

fn tell(d: &Daemon, s: &Session, program: &str, what: &str) {
    let who = assistant(program).unwrap_or("The session");
    let more = if what.contains("finished") { last_line(&s.peek()).map(|l| format!(". {l}")).unwrap_or_default() } else { String::new() };
    let _ = d.events.send(json!({"event": "attention", "session": s.id, "name": s.display_name(), "text": format!("{who} {what}{more}"), "kind": "message"}));
}

/// Tells the phones whenever Claude or OpenCode finishes or asks something, in any session, without anything having to be set up first.
pub async fn tell_always(d: Arc<Daemon>) {
    #[derive(Default)]
    struct Seen { busy: bool, ready: Option<Instant>, asking: Option<Instant>, asked: bool, met: bool, background: Option<Instant> }
    let mut seen: std::collections::HashMap<u32, Seen> = Default::default();
    loop {
        tokio::time::sleep(Duration::from_secs(2)).await;
        if !d.cfg.read().unwrap().tell_when_done { seen.clear(); continue; }
        let sessions: Vec<_> = d.sessions.lock().unwrap().values().cloned().collect();
        seen.retain(|id, _| sessions.iter().any(|s| s.id == *id));
        // A session with a monitor of its own: that one says when it is finished (or carries on by itself).
        let own: HashSet<u64> = d.monitors.items.lock().unwrap().values()
            .filter(|i| i["status"] == "watching" && i["mode"] == "claude" && (i["action"] == "notify" || i["action"] == "nudge"))
            .flat_map(|i| i["sessions"].as_array().cloned().unwrap_or_default()).filter_map(|s| s["id"].as_u64()).collect();
        for s in &sessions {
            let (program, _) = s.foreground();
            if assistant(&program).is_none() { seen.remove(&s.id); continue; }
            let e = seen.entry(s.id).or_default();
            let text = s.peek();
            let mut kind = claude_state(&text, &program);
            if kind == ClaudeState::Background {
                if e.background.get_or_insert_with(Instant::now).elapsed() >= BACKGROUND { kind = ClaudeState::Ready; }
            } else { e.background = None; }
            match kind {
                ClaudeState::Working | ClaudeState::Background => { e.busy = true; e.ready = None; e.asking = None; e.asked = false; }
                ClaudeState::Ready => {
                    e.asking = None; e.asked = false; e.met = true;
                    if !e.busy { continue; }
                    // Somebody is at it: they can see for themselves.
                    if s.has_draft() || s.hands_off().0 < Duration::from_secs(3) { e.ready = None; if s.has_draft() { e.busy = false; } continue; }
                    if e.ready.get_or_insert_with(Instant::now).elapsed() >= TELL_SETTLE {
                        e.busy = false; e.ready = None;
                        if !own.contains(&(s.id as u64)) { tell(&d, s, &program, "is finished"); }
                    }
                }
                ClaudeState::Limit | ClaudeState::LimitAuto => {
                    e.ready = None; e.asking = None;
                    if e.busy && !own.contains(&(s.id as u64)) { tell(&d, s, &program, "is at a usage limit"); }
                    e.busy = false;
                }
                ClaudeState::Unknown => {
                    e.ready = None;
                    // Quick work can come and go between two looks, so a plain question counts without having seen any.
                    if (e.busy || e.met && asks(&text)) && !e.asked && e.asking.get_or_insert_with(Instant::now).elapsed() >= ASK_SETTLE {
                        e.asked = true; e.busy = true;
                        tell(&d, s, &program, "needs an answer from you");
                    }
                }
            }
        }
    }
}

struct Watched {
    session: Arc<Session>,
    busy: bool,
    ready_since: Option<Instant>,
    limit: Option<ClaudeState>,
    done: bool,
    label: String,
    // Used by the "send words" action only.
    nudges: u32,
    draft_since: Option<Instant>,
    told_draft: bool,
    background_since: Option<Instant>,
    awaiting: Option<Instant>,
    stalls: u32,
    unknown_since: Option<Instant>,
    base_phrase: usize,
    dead: bool,
    /// The screen just after words were sent. If it is different when Claude is back at its prompt, Claude answered,
    /// even if it was too quick to be seen working between two looks.
    sent_screen: u64,
}

fn screen_hash(text: &str) -> u64 {
    use std::hash::{Hash, Hasher};
    let mut h = std::collections::hash_map::DefaultHasher::new();
    text.hash(&mut h);
    h.finish()
}

impl Watched {
    fn new(session: Arc<Session>) -> Self {
        Watched { session, busy: false, ready_since: None, limit: None, done: false, label: "Starting".into(),
            nudges: 0, draft_since: None, told_draft: false, background_since: None, awaiting: None, stalls: 0, unknown_since: None, base_phrase: 0, dead: false, sent_screen: 0 }
    }
}

pub const DEFAULT_NUDGE: &str = "You stopped, but I'm not here to check and this is not finished. Go back over my original request line by line, find anything that is missing, half done or sloppy, and fix it. Test it properly, polish it until it is excellent, and do not cut corners or be lazy. Keep working on your own until it is truly complete.";

fn squash(text: &str) -> String {
    text.to_lowercase().split_whitespace().collect::<Vec<_>>().join(" ")
}

fn count_phrase(text: &str, phrase: &str) -> usize {
    if phrase.is_empty() { 0 } else { squash(text).matches(phrase).count() }
}

impl Monitors {
    pub fn list(&self) -> Value {
        json!({"monitors": self.items.lock().unwrap().values().cloned().collect::<Vec<_>>()})
    }

    /// The active monitors, for the next version to carry on with after an update.
    pub fn handover(&self) -> Value {
        json!({"next": self.next.load(Ordering::Relaxed), "items": self.items.lock().unwrap().values().cloned().collect::<Vec<_>>()})
    }

    /// Carries on with the monitors of the version before this one. Safe here, unlike after a restart: the sessions are the same ones.
    pub fn take_over(d: &Arc<Daemon>, v: &Value) {
        for old in v["items"].as_array().into_iter().flatten() {
            let Some(id) = old["id"].as_u64().filter(|i| *i > 0) else { continue };
            if old["status"] != "watching" && old["status"] != "countdown" {
                d.monitors.items.lock().unwrap().insert(id, old.clone());
                continue;
            }
            let subjects = old["sessions"].as_array().cloned().unwrap_or_default();
            let mut req = old.clone();
            req["sessions"] = json!(subjects.iter().map(|s| s["id"].clone()).collect::<Vec<_>>());
            // Already seen working: finishing now still counts.
            req["was_busy"] = json!(subjects.iter().filter(|s| s["status"] != "Starting").map(|s| s["id"].clone()).collect::<Vec<_>>());
            req["until_hours"] = match old["until"].as_u64() { Some(t) => json!((t.saturating_sub(crate::util::now_secs()).max(1)) as f64 / 3600.0), None => json!(0) };
            d.monitors.next.store(id - 1, Ordering::Relaxed);
            let r = Self::start(d, &req);
            let mut items = d.monitors.items.lock().unwrap();
            match items.get_mut(&id).filter(|_| r["ok"] == true) {
                Some(item) => for k in ["created", "nudges", "log", "paused"] { if !old[k].is_null() { item[k] = old[k].clone(); } },
                None => { let mut gone = old.clone(); gone["status"] = json!("failed"); gone["result"] = json!({"ok": false, "reason": r["error"]}); items.insert(id, gone); }
            }
        }
        d.monitors.next.fetch_max(v["next"].as_u64().unwrap_or(0), Ordering::Relaxed);
    }

    pub fn cancel(&self, id: u64) -> Value {
        let mut items = self.items.lock().unwrap();
        match items.get_mut(&id) {
            Some(item) if item["status"] == "watching" || item["status"] == "countdown" => {
                item["status"] = json!("cancelled");
                json!({"ok": true})
            }
            Some(_) => json!({"error": "This monitor is no longer active"}),
            None => json!({"error": "Monitor not found"}),
        }
    }

    /// Change a running "send words" monitor: its words, how many times, or pause it.
    pub fn edit(&self, req: &Value) -> Value {
        let id = req["id"].as_u64().unwrap_or(0);
        let mut items = self.items.lock().unwrap();
        let Some(item) = items.get_mut(&id) else { return json!({"error": "Monitor not found"}) };
        if item["status"] != "watching" || item["action"] != "nudge" {
            return json!({"error": "Only an active send-words monitor can be changed"});
        }
        if let Some(m) = req["message"].as_str() {
            let m = m.trim();
            item["message"] = json!(if m.is_empty() { DEFAULT_NUDGE.to_string() } else { m.chars().take(8000).collect() });
        }
        // 0 means no count limit: it keeps going until stopped, the time limit, or Claude says it is truly finished.
        if let Some(n) = req["max_nudges"].as_u64() { item["max_nudges"] = json!(n.min(100_000)); }
        if let Some(f) = req["finish_phrase"].as_str() { item["finish_phrase"] = json!(squash(f.trim())); }
        if let Some(b) = req["paused"].as_bool() { item["paused"] = json!(b); }
        if req["send_now"].as_bool() == Some(true) { item["send_now"] = json!(true); }
        if let Some(h) = req["until_hours"].as_f64() {
            item["until"] = if h > 0.0 { json!(crate::util::now_secs() + (h.clamp(0.0, 168.0) * 3600.0) as u64) } else { Value::Null };
        }
        json!({"ok": true})
    }

    fn update(&self, id: u64, status: &str, subjects: &[Watched], remaining: Option<u64>) -> bool {
        let mut items = self.items.lock().unwrap();
        let Some(item) = items.get_mut(&id) else { return false };
        if item["status"] != "watching" && item["status"] != "countdown" { return false; }
        item["status"] = json!(status);
        item["remaining"] = json!(remaining);
        item["sessions"] = json!(subjects.iter().map(|s| json!({
            "id": s.session.id, "name": s.session.display_name(), "status": s.label,
        })).collect::<Vec<_>>());
        true
    }

    pub fn start(d: &Arc<Daemon>, req: &Value) -> Value {
        let mode = req["mode"].as_str().unwrap_or("");
        let action = req["action"].as_str().unwrap_or("");
        let condition = req["condition"].as_str().unwrap_or("");
        let command = req["command"].as_str().unwrap_or("").trim();
        if !matches!(mode, "claude" | "exit_success")
            || !matches!(action, "notify" | "sleep" | "command" | "nudge")
            || !matches!(condition, "any" | "all")
        {
            return json!({"error": "Invalid monitor settings"});
        }
        if action == "nudge" && mode != "claude" {
            return json!({"error": "Sending words only works while watching Claude"});
        }
        if action == "command" && (command.is_empty() || command.len() > 16384 || command.contains('\0')) {
            return json!({"error": "Enter a command to run"});
        }
        let Some(ids) = req["sessions"].as_array() else { return json!({"error": "Select at least one session"}) };
        let run = req["run_command"].as_str().unwrap_or("").trim();
        if !run.is_empty() && (mode != "exit_success" || !ids.is_empty() || run.len() > 16384 || run.contains('\0')) {
            return json!({"error": "A new command must be watched on its own using successful command exit"});
        }
        if run.is_empty() && (ids.is_empty() || ids.len() > 32) {
            return json!({"error": "Select between one and 32 sessions"});
        }
        if d.monitors.items.lock().unwrap().values().filter(|v| v["status"] == "watching" || v["status"] == "countdown").count() >= 32 {
            return json!({"error": "Too many active monitors"});
        }
        let mut seen = HashSet::new();
        let mut subjects = Vec::new();
        let mut started_session = None;
        if !run.is_empty() {
            let cwd = req["cwd"].as_str().map(str::trim).filter(|s| !s.is_empty());
            if cwd.is_some_and(|s| !std::path::Path::new(s).is_dir()) {
                return json!({"error": "The command folder does not exist"});
            }
            let session = match d.new_session(Some("Monitored command".into()), cwd.map(String::from), Some(run.to_string()), 100, 30) {
                Ok(session) => session,
                Err(error) => return json!({"error": error.to_string()}),
            };
            started_session = Some(session.id);
            subjects.push(Watched::new(session));
        }
        for id in ids {
            let Some(id) = id.as_u64().and_then(|n| u32::try_from(n).ok()) else { return json!({"error": "Invalid session id"}) };
            if !seen.insert(id) { return json!({"error": "A session was selected twice"}); }
            let Some(session) = d.session(id) else { return json!({"error": "A selected session has ended"}) };
            if mode == "exit_success" && session.command.is_none() {
                return json!({"error": "Exit status is only available for a session started with a command. Start a new session with its Run field."});
            }
            subjects.push(Watched::new(session));
        }
        if let Some(busy) = req["was_busy"].as_array() {
            for w in &mut subjects { w.busy = busy.iter().any(|b| b.as_u64() == Some(w.session.id as u64)); }
        }
        let id = d.monitors.next.fetch_add(1, Ordering::Relaxed) + 1;
        {
            let mut items = d.monitors.items.lock().unwrap();
            let mut item = json!({"id": id, "mode": mode, "condition": condition, "action": action,
                "status": "watching", "sessions": subjects.iter().map(|s| json!({"id": s.session.id, "name": s.session.display_name(), "status": s.label})).collect::<Vec<_>>(),
                "created": crate::util::now_secs(), "command": command});
            if action == "nudge" {
                let message = req["message"].as_str().unwrap_or("").trim();
                let message = if message.is_empty() { DEFAULT_NUDGE } else { message };
                let max = req["max_nudges"].as_u64().unwrap_or(20).min(100_000);
                let hours = req["until_hours"].as_f64().unwrap_or(0.0).clamp(0.0, 168.0);
                let phrase = squash(req["finish_phrase"].as_str().unwrap_or("").trim());
                item["message"] = json!(message.chars().take(8000).collect::<String>());
                item["max_nudges"] = json!(max);
                item["settle"] = json!(req["settle"].as_u64().unwrap_or(20).clamp(5, 600));
                item["until"] = if hours > 0.0 { json!(crate::util::now_secs() + (hours * 3600.0) as u64) } else { Value::Null };
                item["finish_phrase"] = json!(phrase);
                item["paused"] = json!(false);
                item["nudges"] = json!(0);
                item["log"] = json!([]);
            }
            items.insert(id, item);
        }
        if action == "nudge" {
            tokio::spawn(run_nudge(d.clone(), id, subjects));
            return json!({"ok": true, "id": id, "session": started_session});
        }
        let d = d.clone();
        let mode = mode.to_owned();
        let action = action.to_owned();
        let condition = condition.to_owned();
        let command = command.to_owned();
        // "Tell me" goes on until it is turned off, when the phone asks for that (older ones expect it to end after one).
        let repeat = action == "notify" && mode == "claude" && req["repeat"].as_bool() == Some(true);
        if repeat { if let Some(i) = d.monitors.items.lock().unwrap().get_mut(&id) { i["repeat"] = json!(true); } }
        tokio::spawn(async move {
            let mut deadline: Option<Instant> = None;
            loop {
                for watched in &mut subjects {
                    if mode == "exit_success" {
                        match *watched.session.ended.borrow() {
                            Some(0) => { watched.done = true; watched.label = "Command succeeded".into(); }
                            Some(code) => {
                                watched.done = false;
                                let label = format!("Command ended with code {code}");
                                if watched.label != label {
                                    let text = format!("{}: {label}", watched.session.display_name());
                                    let _ = d.events.send(json!({"event": "attention", "session": watched.session.id,
                                        "name": "Ripple Monitor", "text": text, "kind": "message"}));
                                }
                                watched.label = label;
                            }
                            None => { watched.label = "Running".into(); }
                        }
                    } else {
                        let (program, _) = watched.session.foreground();
                        let mut kind = claude_state(&watched.session.peek(), &program);
                        if kind == ClaudeState::Background {
                            // It goes on by itself when that ends, unless it is something that never does.
                            if watched.background_since.get_or_insert_with(Instant::now).elapsed() >= BACKGROUND { kind = ClaudeState::Ready; }
                        } else { watched.background_since = None; }
                        match kind {
                            ClaudeState::Working => {
                                watched.busy = true; watched.ready_since = None; watched.done = false; watched.unknown_since = None; watched.told_draft = false;
                                watched.limit = None; watched.label = "Working".into();
                            }
                            ClaudeState::Ready if watched.busy => {
                                watched.unknown_since = None;
                                let since = *watched.ready_since.get_or_insert_with(Instant::now);
                                watched.done = since.elapsed() >= if action == "notify" { TELL_SETTLE } else { SETTLE };
                                watched.label = if watched.done { "Response appears finished" } else { "Checking response" }.into();
                            }
                            ClaudeState::Background => {
                                watched.busy = true; watched.ready_since = None; watched.done = false; watched.limit = None;
                                watched.label = "Waiting for its background work".into();
                            }
                            ClaudeState::Limit | ClaudeState::LimitAuto => {
                                watched.busy = false; watched.ready_since = None; watched.done = false;
                                watched.label = if kind == ClaudeState::LimitAuto { "Usage limit, automatic continuation shown" } else { "Usage limit, continuation not confirmed" }.into();
                                if watched.limit.is_none() || (watched.limit == Some(ClaudeState::Limit) && kind == ClaudeState::LimitAuto) {
                                    let text = format!("{}: {}", watched.session.display_name(), watched.label);
                                    let _ = d.events.send(json!({"event": "attention", "session": watched.session.id,
                                        "name": "Ripple Monitor", "text": text, "kind": "message"}));
                                }
                                watched.limit = Some(kind);
                            }
                            ClaudeState::Ready => {
                                watched.ready_since = None; watched.done = false; watched.limit = None; watched.unknown_since = None;
                                watched.label = "At its prompt, waiting to see it work".into();
                            }
                            ClaudeState::Unknown => {
                                // A question in the middle of its work: it is still the same piece of work afterwards.
                                watched.ready_since = None; watched.done = false; watched.limit = None;
                                watched.label = "Waiting for an answer".into();
                                let since = *watched.unknown_since.get_or_insert_with(Instant::now);
                                if action == "notify" && watched.busy && !watched.told_draft && since.elapsed() >= ASK_SETTLE && assistant(&program).is_some() {
                                    watched.told_draft = true;
                                    tell(&d, &watched.session, &program, "needs an answer from you");
                                }
                            }
                        }
                    }
                }
                let ready = if condition == "all" { subjects.iter().all(|s| s.done) } else { subjects.iter().any(|s| s.done) };
                if ready && deadline.is_none() {
                    deadline = Some(Instant::now() + if action == "notify" { Duration::ZERO } else { COUNTDOWN });
                } else if !ready {
                    deadline = None;
                }
                let due = deadline.is_some_and(|t| Instant::now() >= t);
                let remaining = deadline.map(|t| t.saturating_duration_since(Instant::now()).as_secs());
                // The transition to "running" and cancellation take the same lock.
                if !d.monitors.update(id, if due && !repeat { "running" } else if deadline.is_some() { "countdown" } else { "watching" }, &subjects, remaining) {
                    break;
                }
                if due && repeat {
                    for w in subjects.iter_mut().filter(|w| w.done) {
                        let (program, _) = w.session.foreground();
                        tell(&d, &w.session, &program, "is finished");
                        w.busy = false; w.done = false; w.ready_since = None;
                    }
                    deadline = None;
                    tokio::time::sleep(Duration::from_secs(2)).await;
                    continue;
                }
                if due {
                    let names = subjects.iter().filter(|s| s.done).map(|s| s.session.display_name()).collect::<Vec<_>>().join(", ");
                    let text = format!("Monitor condition met: {names}");
                    let _ = d.events.send(json!({"event": "attention", "session": 0, "name": "Ripple Monitor", "text": text, "kind": "message"}));
                    let result = match action.as_str() {
                        "sleep" => super::stats::power(&d, "sleep", &json!({})),
                        "command" => match std::process::Command::new("/bin/sh").args(["-lc", &command])
                            .stdin(std::process::Stdio::null()).stdout(std::process::Stdio::null())
                            .stderr(std::process::Stdio::null()).spawn() {
                            Ok(mut child) => {
                                match tokio::task::spawn_blocking(move || child.wait()).await {
                                    Ok(Ok(status)) if status.success() => json!({"ok": true, "code": 0}),
                                    Ok(Ok(status)) => json!({"error": format!("Action command failed: {status}")}),
                                    Ok(Err(error)) => json!({"error": error.to_string()}),
                                    Err(error) => json!({"error": error.to_string()}),
                                }
                            }
                            Err(e) => json!({"error": e.to_string()}),
                        },
                        _ => json!({"ok": true}),
                    };
                    if let Some(item) = d.monitors.items.lock().unwrap().get_mut(&id) {
                        item["status"] = json!(if result.get("error").is_some() { "failed" } else { "completed" });
                        item["result"] = result.clone();
                    }
                    if let Some(error) = result["error"].as_str() {
                        let _ = d.events.send(json!({"event": "attention", "session": 0, "name": "Ripple Monitor",
                            "text": format!("Monitor action failed: {error}"), "kind": "message"}));
                    }
                    break;
                }
                tokio::time::sleep(Duration::from_secs(2)).await;
            }
        });
        json!({"ok": true, "id": id, "session": started_session})
    }
}

/// Types the user's words into Claude each time it has truly finished (not at a usage limit,
/// not at a question), so a long job carries on by itself while the user is away.
async fn run_nudge(d: Arc<Daemon>, id: u64, mut subjects: Vec<Watched>) {
    // A session already sitting at Claude's prompt when this starts has finished: it gets words too, after the settle time.
    // (Before, it waited to see it work first, so of two sessions only the busy one was ever kept going.)
    for w in &mut subjects { w.busy = true; }
    let say = |text: String| { let _ = d.events.send(json!({"event": "attention", "session": 0, "name": "Ripple Monitor", "text": text, "kind": "message"})); };
    let finish = |status: &str, reason: &str| {
        if let Some(item) = d.monitors.items.lock().unwrap().get_mut(&id) {
            if item["status"] == "watching" { item["status"] = json!(status); item["result"] = json!({"ok": true, "reason": reason}); }
        }
    };
    loop {
        let cfg = { d.monitors.items.lock().unwrap().get(&id).cloned() };
        let Some(cfg) = cfg else { return };
        if cfg["status"] != "watching" { return; }
        let paused = cfg["paused"].as_bool().unwrap_or(false);
        let settle = Duration::from_secs(cfg["settle"].as_u64().unwrap_or(20));
        let max = cfg["max_nudges"].as_u64().unwrap_or(20) as u32;
        let phrase = cfg["finish_phrase"].as_str().unwrap_or("").to_string();
        let send_now = cfg["send_now"].as_bool().unwrap_or(false);
        if send_now { if let Some(i) = d.monitors.items.lock().unwrap().get_mut(&id) { i["send_now"] = json!(false); } }
        if let Some(until) = cfg["until"].as_u64() {
            if crate::util::now_secs() >= until {
                finish("completed", "Time limit reached");
                say("Keep-working monitor: the time limit was reached, so it stopped sending words".into());
                return;
            }
        }
        let mut log_new: Vec<Value> = vec![];
        let unlimited = max == 0;
        let stop: Option<(&str, String)> = None;
        for w in &mut subjects {
            if w.dead || w.done { continue; }
            if w.session.ended.borrow().is_some() { w.dead = true; w.label = "Session ended".into(); continue; }
            let (program, _) = w.session.foreground();
            let text = w.session.peek();
            let mut kind = claude_state(&text, &program);
            if kind == ClaudeState::Background {
                if send_now || w.background_since.get_or_insert_with(Instant::now).elapsed() >= BACKGROUND { kind = ClaudeState::Ready; }
            } else { w.background_since = None; }
            match kind {
                ClaudeState::Background => {
                    w.busy = true; w.ready_since = None; w.limit = None; w.awaiting = None; w.unknown_since = None;
                    w.label = "Waiting for its background work".into();
                }
                ClaudeState::Working => {
                    w.busy = true; w.ready_since = None; w.limit = None; w.stalls = 0; w.awaiting = None; w.unknown_since = None;
                    w.label = "Working".into();
                }
                ClaudeState::Ready => {
                    w.unknown_since = None; w.limit = None;
                    // Somebody is writing: their half written message is theirs to finish, however long they think about it. Watching the
                    // line they type on wasn't enough: it missed every line after the first, and a pause of 20 seconds.
                    let (key, touch) = w.session.hands_off();
                    let ours = w.awaiting.is_some_and(|a| key > a.elapsed());
                    if w.session.has_draft() && ours {
                        // Our own words are still in the box: the Enter after them was lost.
                        if w.awaiting.is_some_and(|a| a.elapsed() > Duration::from_secs(4)) && w.stalls < 3 {
                            w.stalls += 1;
                            let _ = w.session.write(b"\r").await;
                            w.sent_screen = screen_hash(&w.session.peek()); w.awaiting = Some(Instant::now());
                            continue;
                        }
                    } else if w.session.has_draft() {
                        let since = *w.draft_since.get_or_insert_with(Instant::now);
                        w.ready_since = None; w.awaiting = None; w.busy = true;
                        w.label = if key < hands_off_time() { "You are typing, so it waits" } else { "Waiting: there is a message in its box that was never sent" }.into();
                        if !w.told_draft && since.elapsed() > Duration::from_secs(600) && key > Duration::from_secs(600) {
                            w.told_draft = true;
                            say(format!("{}: there is an unsent message in its box, so Ripple is not typing anything. Send or clear it to carry on", w.session.display_name()));
                        }
                        continue;
                    }
                    w.draft_since = None; w.told_draft = false;
                    if key < hands_off_time() && !send_now {
                        w.ready_since = None;
                        w.label = "You were just typing, so it waits a minute".into();
                        if w.awaiting.is_none() { w.busy = true; }
                        continue;
                    }
                    // Reading along with the mouse or a finger: give that the usual wait from the last move.
                    if touch < settle && w.ready_since.is_some_and(|r| r.elapsed() > touch) { w.ready_since = Some(Instant::now() - touch); }
                    if w.awaiting.is_some() && !w.busy && screen_hash(&text) != w.sent_screen {
                        w.busy = true; w.awaiting = None; w.stalls = 0; w.ready_since = None;
                    }
                    let since = *w.ready_since.get_or_insert_with(Instant::now);
                    let waited = since.elapsed();
                    if !w.busy {
                        if let Some(a) = w.awaiting {
                            if a.elapsed() > Duration::from_secs(60) {
                                // The words did not start Claude working again. Try once more, but not for ever.
                                w.stalls += 1; w.awaiting = None; w.busy = true; w.ready_since = None;
                                if w.stalls >= 3 {
                                    // Only this session stops; the others carry on.
                                    w.done = true; w.label = format!("Stopped: it did not react to {} messages in a row", w.stalls);
                                    say(format!("{}: {}", w.session.display_name(), w.label));
                                    continue;
                                }
                            }
                        }
                        w.label = if w.awaiting.is_some() { "Words sent, waiting for it to start".into() } else { "Ready, waiting to see it work".into() };
                    }
                    let maxed = !unlimited && w.nudges >= max;
                    if !phrase.is_empty() && w.busy && waited >= Duration::from_secs(3) {
                        let now = count_phrase(&text, &phrase);
                        if now > w.base_phrase {
                            w.done = true; w.label = "It said it is truly finished".into();
                            say(format!("{}: {}", w.session.display_name(), w.label));
                            continue;
                        }
                        if now < w.base_phrase { w.base_phrase = now; }
                    }
                    if maxed && w.busy { w.label = format!("Sent all {max}, finished"); }
                    let go = !paused && !maxed && stop.is_none()
                        && ((w.busy && waited >= settle) || (send_now && w.awaiting.is_none()));
                    if w.busy && !maxed { w.label = if paused { "Finished, paused".into() } else { format!("Finished, sending words in {} s", settle.saturating_sub(waited).as_secs()) }; }
                    // Looked at again right before typing: a key may have been pressed since the top of this round.
                    if go && !w.session.has_draft() && (send_now || w.session.hands_off().0 > hands_off_time()) {
                        let messages: Vec<&str> = cfg["message"].as_str().unwrap_or(DEFAULT_NUDGE).split("\n---\n").map(str::trim).filter(|m| !m.is_empty()).collect();
                        let message = messages.get(w.nudges as usize % messages.len().max(1)).copied().unwrap_or(DEFAULT_NUDGE);
                        let clean: String = message.chars().map(|c| if c.is_control() { ' ' } else { c }).collect();
                        let before = count_phrase(&text, &phrase);
                        let sent = async {
                            w.session.write(clean.as_bytes()).await?;
                            tokio::time::sleep(Duration::from_millis(500)).await;
                            w.session.write(b"\r").await
                        }.await;
                        match sent {
                            Ok(()) => {
                                tokio::time::sleep(Duration::from_millis(300)).await;
                                w.sent_screen = screen_hash(&w.session.peek());
                                w.nudges += 1; w.busy = false; w.ready_since = None; w.awaiting = Some(Instant::now());
                                w.base_phrase = before + usize::from(!phrase.is_empty() && squash(&clean).contains(&phrase));
                                w.label = if unlimited { format!("Sent words ({} so far)", w.nudges) } else { format!("Sent words ({} of {max})", w.nudges) };
                                log_new.push(json!({"t": crate::util::now_secs(), "session": w.session.display_name(),
                                    "text": clean.chars().take(160).collect::<String>(), "n": w.nudges}));
                            }
                            Err(e) => { w.label = format!("Could not type: {e}"); }
                        }
                    }
                }
                ClaudeState::Limit | ClaudeState::LimitAuto => {
                    w.ready_since = None; w.unknown_since = None; w.awaiting = None;
                    w.label = if kind == ClaudeState::LimitAuto { "Usage limit, will carry on by itself" } else { "Usage limit, waiting" }.into();
                    if w.limit.is_none() || (w.limit == Some(ClaudeState::Limit) && kind == ClaudeState::LimitAuto) {
                        say(format!("{}: {}", w.session.display_name(), w.label));
                    }
                    w.limit = Some(kind);
                }
                ClaudeState::Unknown => {
                    w.ready_since = None;
                    let since = *w.unknown_since.get_or_insert_with(Instant::now);
                    // A brief odd screen between two states is normal; a long one means someone has to look.
                    if since.elapsed() > Duration::from_secs(15) { w.busy = false; w.awaiting = None; w.label = "Needs you (question, dialog or error)".into(); }
                    else if w.label.starts_with("Finished") || w.label.starts_with("Ready") { w.label = "Checking the screen".into(); }
                }
            }
        }
        let all_over = subjects.iter().all(|w| w.dead || w.done || (!unlimited && w.nudges >= max && w.busy && w.awaiting.is_none()));
        {
            let mut items = d.monitors.items.lock().unwrap();
            let Some(item) = items.get_mut(&id) else { return };
            if item["status"] != "watching" { return; }
            item["remaining"] = Value::Null;
            item["sessions"] = json!(subjects.iter().map(|s| json!({"id": s.session.id, "name": s.session.display_name(), "status": s.label, "nudges": s.nudges})).collect::<Vec<_>>());
            item["nudges"] = json!(subjects.iter().map(|s| s.nudges).sum::<u32>());
            if !log_new.is_empty() {
                let log = item["log"].as_array_mut().unwrap();
                log.extend(log_new);
                let extra = log.len().saturating_sub(40);
                log.drain(..extra);
            }
        }
        if let Some((status, reason)) = stop {
            finish(status, &reason);
            say(format!("Keep-working monitor stopped: {reason}"));
            return;
        }
        if all_over {
            let total: u32 = subjects.iter().map(|s| s.nudges).sum();
            let reason = if subjects.iter().all(|w| w.dead) { "The sessions ended".to_string() }
                else if subjects.iter().all(|w| w.dead || w.done) { "Every session is finished or stopped".to_string() }
                else { format!("Sent {total} messages, the limit you set") };
            finish("completed", &reason);
            say(format!("Keep-working monitor finished: {reason}"));
            return;
        }
        tokio::time::sleep(Duration::from_secs(2)).await;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn conservative_claude_screen_detection() {
        let ready = "────────\n❯ \n────────\n⏵⏵ auto mode on (shift+tab to cycle)";
        assert_eq!(claude_state(ready, "claude"), ClaudeState::Ready);
        assert_eq!(claude_state(&format!("{ready} · esc to interrupt"), "claude"), ClaudeState::Working);
        assert_eq!(claude_state(ready, "fish"), ClaudeState::Unknown);
        assert_eq!(claude_state(&format!("Interrupted\n{ready}"), "claude"), ClaudeState::Unknown);
        assert_eq!(claude_state("Usage limit reached · resets 3pm\nContinuing automatically at 3pm · esc to cancel", "claude"), ClaudeState::LimitAuto);
        assert_eq!(claude_state("You've hit your monthly spend limit · your 5-hour limit resets 3:50am\n\
            Usage limit reached · set to continue automatically at 3:50am\n\
            ❯\n⚠ Usage limit reached · limit resets 3:50am\n\
            Continuing automatically at 3:50am · Esc to cancel · /usage-credits to continue now\n\
            ⏵⏵ auto mode on (shift+tab to cycle) · ← 1 agent", "claude"), ClaudeState::LimitAuto);
        assert_eq!(claude_state("You've hit your 5-hour limit · resets 3pm", "claude"), ClaudeState::Limit);
        assert_eq!(claude_state("You've hit your weekly limit · resets Monday", "claude"), ClaudeState::Limit);
        assert_eq!(claude_state("You've hit your monthly spend limit", "claude"), ClaudeState::Limit);
        assert_eq!(claude_state("Your usage limit has reset · Press enter to continue", "claude"), ClaudeState::Unknown);
        assert_eq!(claude_state("Usage limit reached · set to continue automatically at 3pm\n────────\n❯\n────────\n⏵⏵ auto mode on (shift+tab to cycle)", "claude"), ClaudeState::Limit);
        assert_eq!(claude_state(&format!("Error: request failed\n{ready}"), "claude"), ClaudeState::Unknown);
        assert_eq!(claude_state(&format!("{ready} · 1 shell · ↓ to manage"), "claude"), ClaudeState::Background);
        assert_eq!(claude_state(&format!("{ready} · ← 2 agents"), "claude"), ClaudeState::Background);
        assert_eq!(claude_state(&format!("{ready} · 1 shell · esc to interrupt"), "claude"), ClaudeState::Working);
        assert_eq!(claude_state(&format!("{ready} · ← for agents"), "claude"), ClaudeState::Ready);
        // Its own words are not a state: answers that talk about errors and permissions are finished answers.
        assert_eq!(claude_state(&format!("● I fixed the error that made the permission check fail.\n  Two tests failed before, none do now. Do you want to release it?\n{ready}"), "claude"), ClaudeState::Ready);
        assert_eq!(claude_state(&format!("● Error: handling now retries\n  It was interrupted by approval prompts.\n\n✻ Brewed for 2m\n\n{ready}"), "claude"), ClaudeState::Ready);
        assert_eq!(claude_state(&format!("  ⎿  API Error: 500 overloaded\n\n{ready}"), "claude"), ClaudeState::Unknown);
        assert_eq!(claude_state("────────\n Bash command\n Do you want to proceed?\n ❯ 1. Yes\n   2. No\n\n Esc to cancel · Tab to amend", "claude"), ClaudeState::Unknown);
    }

    const OC_BOX: &str = "  ┃\n  ┃\n  ┃\n  ┃  Build · Big Model Somewhere\n  ╹▀▀▀▀▀▀▀▀▀▀▀▀▀▀▀▀▀▀▀▀▀\n";

    #[test]
    fn opencode_screens() {
        let done = format!(" • Title +\n  ┃\n  ┃  hello\n  ┃\n\n     All done, the error is gone.\n\n     Build · Big Model · 7.1s\n\n{OC_BOX}  /home/me/proj        shift+tab agents  ctrl+p commands\n");
        assert_eq!(claude_state(&done, "opencode"), ClaudeState::Ready);
        assert_eq!(claude_state(&done, "fish"), ClaudeState::Unknown);
        assert_eq!(last_line(&done).as_deref(), Some("All done, the error is gone."));
        let busy = format!("     Hello there,\n\n{OC_BOX}   ■■⬝⬝⬝⬝⬝⬝ esc interrupt        shift+tab agents  ctrl+p commands\n");
        assert_eq!(claude_state(&busy, "opencode"), ClaudeState::Working);
        let ask = "  ┃\n  ┃  RUNIT please\n  ┃\n  ┃  △ Permission required\n  ┃\n  ┃  $ touch hello\n  ┃\n  ┃   Allow once   Always allow   Reject    ctrl+f fullscreen  ⇆ select  enter confirm\n  ┃\n";
        assert_eq!(claude_state(ask, "opencode"), ClaudeState::Unknown);
        assert_eq!(claude_state(&format!("     Error: usage limit reached\n\n{OC_BOX}  ~/p   ctrl+p commands"), "opencode"), ClaudeState::Limit);
    }

    #[test]
    fn says_what_claude_said_last() {
        let s = "● Everything builds.\n\n  All 12 tests pass.\n\n✻ Worked for 3m 20s\n\n────────\n❯ \n────────\n⏵⏵ auto mode on (shift+tab to cycle)";
        assert_eq!(last_line(s).as_deref(), Some("All 12 tests pass."));
    }
}
