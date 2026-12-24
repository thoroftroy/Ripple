//! Folders a phone keeps a live copy of (opened as a vault in Scribble): a full listing in one request, a watch that says when
//! something in the folder changed, deletes that go to the Trash, and finding a folder by name.

use crate::proto;
use anyhow::{Result, anyhow, bail};
use serde_json::{Value, json};
use std::collections::HashSet;
use std::os::unix::fs::MetadataExt;
use std::path::{Path, PathBuf};
use std::time::{Duration, Instant};
use tokio::io::{AsyncRead, AsyncWrite};

/// Bigger files stay on the computer only.
const MAX_FILE: u64 = 25 * 1024 * 1024;
const MAX_FILES: usize = 20_000;
const MAX_TOTAL: u64 = 2 * 1024 * 1024 * 1024;

pub fn mtime_ms(m: &std::fs::Metadata) -> i64 {
    m.mtime() * 1000 + m.mtime_nsec() / 1_000_000
}

#[derive(Default, Debug, PartialEq)]
pub struct Tree {
    pub dirs: Vec<String>,
    pub files: Vec<(String, i64, u64)>,
    /// Paths (and everything under them) that are left alone on both sides: links, big files, build output, unreadable folders and
    /// names a phone can't store. They are listed so that the phone never takes their absence for a delete.
    pub skip: Vec<String>,
    total: u64,
}

/// Never mentioned at all: hidden files and half-written ones. The phone has the same rule.
fn ignored(name: &str) -> bool {
    name.starts_with('.') || name.ends_with(".tmp") || name.ends_with(".ripple-part") || name.ends_with(".scribble-tmp") || name.ends_with('~')
}

fn build_output(dir: &Path, name: &str) -> bool {
    matches!(name, "node_modules" | "__pycache__") || dir.join("CACHEDIR.TAG").exists() || (name == "target" && dir.with_file_name("Cargo.toml").exists())
}

pub fn scan(root: &Path) -> Result<Tree> {
    if !root.is_dir() {
        bail!("{} isn't a folder on this computer any more", root.display());
    }
    let mut t = Tree::default();
    walk(root, "", &mut t, true)?;
    Ok(t)
}

fn walk(dir: &Path, rel: &str, t: &mut Tree, top: bool) -> Result<()> {
    let listing = std::fs::read_dir(dir).and_then(|rd| rd.collect::<std::io::Result<Vec<_>>>());
    let mut list = match listing {
        Ok(l) => l,
        Err(e) if top => bail!("Can't open {}: {}", dir.display(), e),
        Err(_) => {
            t.skip.push(rel.to_string());
            return Ok(());
        }
    };
    list.sort_by_key(|e| e.file_name());
    // A phone's storage doesn't tell "Notes" from "notes", so only the first of two such names is copied.
    let mut seen = HashSet::new();
    for e in list {
        let os = e.file_name();
        let Some(name) = os.to_str() else { continue };
        if ignored(name) {
            continue;
        }
        let path = if rel.is_empty() { name.to_string() } else { format!("{rel}/{name}") };
        let bad_name = name.chars().any(|c| c.is_control() || "\"*:<>?\\|".contains(c));
        let Ok(m) = std::fs::symlink_metadata(e.path()) else {
            t.skip.push(path);
            continue;
        };
        if bad_name || !seen.insert(name.to_lowercase()) || !(m.is_dir() || m.is_file()) {
            t.skip.push(path);
        } else if m.is_dir() {
            if build_output(&e.path(), name) {
                t.skip.push(path);
            } else {
                t.dirs.push(path.clone());
                walk(&e.path(), &path, t, false)?;
            }
        } else if m.len() > MAX_FILE {
            t.skip.push(path);
        } else {
            t.total += m.len();
            t.files.push((path, mtime_ms(&m), m.len()));
            if t.files.len() > MAX_FILES || t.total > MAX_TOTAL {
                bail!("That folder is too big to keep on a phone (over {MAX_FILES} files or 2 GB). Open a folder inside it instead.");
            }
        }
    }
    Ok(())
}

pub async fn simple(op: &str, req: &Value) -> Result<Value> {
    let root = super::files::expand(req["path"].as_str().unwrap_or(""));
    let req = req.clone();
    let op = op.to_string();
    tokio::task::spawn_blocking(move || match op.as_str() {
        "sync_tree" => {
            let t = scan(&root)?;
            let files: Vec<Value> = t.files.iter().map(|(p, m, s)| json!([p, m, s])).collect();
            Ok(json!({"path": root.to_string_lossy(), "dirs": t.dirs, "files": files, "skip": t.skip}))
        }
        "sync_rm" => remove(&root, &req),
        "find_dirs" => Ok(json!({"dirs": find(&root, req["query"].as_str().unwrap_or(""))})),
        "find" => {
            let (hits, more) = find_all(&root, req["query"].as_str().unwrap_or(""));
            Ok(json!({"entries": hits, "more": more}))
        }
        _ => bail!("unknown request"),
    })
    .await?
}

/// Checks that a file is still the version the phone last saw ("if_mtime" and "if_size"), or still isn't there ("if_absent").
pub fn unchanged(path: &Path, req: &Value) -> Result<()> {
    let now = std::fs::symlink_metadata(path).ok();
    if req["if_absent"].as_bool() == Some(true) && now.is_some() {
        bail!("changed: {} exists on the computer", path.display());
    }
    if let Some(want) = req["if_mtime"].as_i64() {
        let same = now.map(|m| mtime_ms(&m) == want && req["if_size"].as_u64().is_none_or(|s| s == m.len())).unwrap_or(false);
        if !same {
            bail!("changed: {} was changed on the computer", path.display());
        }
    }
    Ok(())
}

fn remove(path: &Path, req: &Value) -> Result<Value> {
    if req["dir"].as_bool() == Some(true) {
        // Only ever an empty folder: whatever the phone doesn't know about stays.
        std::fs::remove_dir(path)?;
    } else {
        unchanged(path, req)?;
        // A note that was named before anything was written in it isn't worth keeping.
        if std::fs::metadata(path)?.len() == 0 { std::fs::remove_file(path)? } else { trash(path)? }
    }
    Ok(json!({"ok": true}))
}

/// Moves a file to the desktop's Trash, from where the file manager can restore it.
fn trash(path: &Path) -> Result<()> {
    let data = std::env::var("XDG_DATA_HOME").ok().filter(|s| !s.is_empty()).map(PathBuf::from).or_else(|| std::env::var("HOME").ok().map(|h| PathBuf::from(h).join(".local/share"))).ok_or_else(|| anyhow!("no home folder"))?;
    let (files, info) = (data.join("Trash/files"), data.join("Trash/info"));
    std::fs::create_dir_all(&files)?;
    std::fs::create_dir_all(&info)?;
    let name = path.file_name().ok_or_else(|| anyhow!("no file name"))?.to_string_lossy().to_string();
    let when = std::process::Command::new("date").arg("+%Y-%m-%dT%H:%M:%S").output().map(|o| String::from_utf8_lossy(&o.stdout).trim().to_string()).unwrap_or_default();
    let escaped: String = path.to_string_lossy().bytes().map(|b| if b.is_ascii_alphanumeric() || b"/-_.~".contains(&b) { (b as char).to_string() } else { format!("%{b:02X}") }).collect();
    for i in 1..10_000 {
        let n = if i == 1 { name.clone() } else { format!("{name}.{i}") };
        // Creating the info file claims the name (the Trash specification asks for this order).
        let note = info.join(format!("{n}.trashinfo"));
        let Ok(mut f) = std::fs::File::options().write(true).create_new(true).open(&note) else { continue };
        if files.join(&n).exists() {
            let _ = std::fs::remove_file(&note);
            continue;
        }
        use std::io::Write;
        write!(f, "[Trash Info]\nPath={escaped}\nDeletionDate={when}\n")?;
        let to = files.join(&n);
        let moved = std::fs::rename(path, &to).or_else(|_| std::fs::copy(path, &to).and_then(|_| std::fs::remove_file(path)));
        if moved.is_err() {
            let _ = std::fs::remove_file(&note);
        }
        return Ok(moved?);
    }
    bail!("The Trash is full of files called {name}")
}

/// Folders whose name contains `query`, nearest first, so a project can be opened by typing part of its name.
fn find(root: &Path, query: &str) -> Vec<String> {
    let q = query.trim().to_lowercase();
    let mut out = vec![];
    if q.is_empty() {
        return out;
    }
    let started = Instant::now();
    let mut level = vec![root.to_path_buf()];
    for _ in 0..8 {
        let mut next = vec![];
        for dir in level {
            let Ok(rd) = std::fs::read_dir(&dir) else { continue };
            let mut kids: Vec<PathBuf> = rd.filter_map(|e| e.ok()).filter(|e| e.file_type().map(|t| t.is_dir()).unwrap_or(false)).map(|e| e.path()).collect();
            kids.sort();
            for k in kids {
                let name = k.file_name().map(|n| n.to_string_lossy().to_string()).unwrap_or_default();
                if ignored(&name) || build_output(&k, &name) {
                    continue;
                }
                if name.to_lowercase().contains(&q) {
                    out.push(k.to_string_lossy().to_string());
                }
                next.push(k);
            }
            if out.len() >= 40 || started.elapsed() > Duration::from_secs(4) {
                return out;
            }
        }
        level = next;
    }
    out
}

/// Files and folders under `root` with every word of `query` in their name, nearest first. True when there may be more than these.
fn find_all(root: &Path, query: &str) -> (Vec<Value>, bool) {
    let words: Vec<String> = query.to_lowercase().split_whitespace().map(str::to_string).collect();
    let mut out = vec![];
    if words.is_empty() {
        return (out, false);
    }
    let started = Instant::now();
    let mut level = vec![root.to_path_buf()];
    while !level.is_empty() {
        let mut next = vec![];
        for dir in level {
            if out.len() >= 300 || started.elapsed() > Duration::from_secs(8) {
                return (out, true);
            }
            let Ok(rd) = std::fs::read_dir(&dir) else { continue };
            let mut kids: Vec<_> = rd.filter_map(|e| e.ok()).collect();
            kids.sort_by_key(|e| e.file_name());
            for e in kids {
                let name = e.file_name().to_string_lossy().to_string();
                // file_type() doesn't follow links, so a link to a parent folder can't send this round in circles.
                let Ok(kind) = e.file_type() else { continue };
                if name.starts_with('.') || ignored(&name) || (kind.is_dir() && build_output(&e.path(), &name)) {
                    continue;
                }
                let low = name.to_lowercase();
                if words.iter().all(|w| low.contains(w)) {
                    if let Ok(m) = std::fs::metadata(e.path()) {
                        out.push(json!({"path": e.path().to_string_lossy(), "name": name, "dir": m.is_dir(), "size": m.len(), "mtime": mtime_ms(&m)}));
                    }
                }
                if kind.is_dir() {
                    next.push(e.path());
                }
            }
        }
        level = next;
    }
    (out, false)
}

/// Sends {"changed": true} each time something in the folder changes, until the phone closes the stream. The folder is listed about
/// once a second, less often when listing it is slow, and only while a phone is watching.
pub async fn watch<R, W>(req: Value, mut r: R, mut w: W) -> Result<()>
where
    R: AsyncRead + Unpin + Send + 'static,
    W: AsyncWrite + Unpin + Send + 'static,
{
    let root = super::files::expand(req["path"].as_str().unwrap_or(""));
    let look = move || {
        let root = root.clone();
        async move {
            let started = Instant::now();
            let t = tokio::task::spawn_blocking(move || scan(&root).map_err(|e| e.to_string())).await;
            (t.unwrap_or_else(|e| Err(e.to_string())), started.elapsed())
        }
    };
    let (mut last, _) = look().await;
    proto::write_json(&mut w, &json!({"ok": true})).await?;
    let (closed_tx, mut closed) = tokio::sync::oneshot::channel::<()>();
    tokio::spawn(async move {
        while let Ok(Some(_)) = proto::read_frame(&mut r).await {}
        let _ = closed_tx.send(());
    });
    let mut pause = Duration::from_millis(700);
    loop {
        tokio::select! {
            _ = tokio::time::sleep(pause) => {}
            _ = &mut closed => return Ok(()),
        }
        let (now, took) = look().await;
        pause = Duration::from_millis(700).max(took * 40).min(Duration::from_secs(30));
        if now != last {
            last = now;
            proto::write_json(&mut w, &json!({"changed": true})).await?;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn scratch(name: &str) -> PathBuf {
        let d = std::env::temp_dir().join(format!("ripple-folder-{name}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&d);
        std::fs::create_dir_all(&d).unwrap();
        d
    }

    #[test]
    fn finds_files_by_any_words_in_their_name() {
        let d = scratch("findall");
        std::fs::create_dir_all(d.join("a/b/Holiday plans")).unwrap();
        std::fs::create_dir_all(d.join(".hidden")).unwrap();
        std::fs::write(d.join("a/b/plans for the Holiday.txt"), "x").unwrap();
        std::fs::write(d.join("a/other.txt"), "x").unwrap();
        std::fs::write(d.join(".hidden/holiday plans.txt"), "x").unwrap();
        std::os::unix::fs::symlink(&d, d.join("a/loop")).unwrap();
        let (hits, more) = find_all(&d, "holiday PLANS");
        let names: Vec<_> = hits.iter().map(|h| h["name"].as_str().unwrap().to_string()).collect();
        assert_eq!(names, ["Holiday plans", "plans for the Holiday.txt"]);
        assert!(!more && find_all(&d, "  ").0.is_empty());
        std::fs::remove_dir_all(&d).unwrap();
    }

    #[test]
    fn lists_notes_and_empty_folders_but_not_hidden_or_built_files() {
        let d = scratch("scan");
        for p in ["docs/regions", ".git", "node_modules/x", "game/target/debug", "target"] {
            std::fs::create_dir_all(d.join(p)).unwrap();
        }
        std::fs::write(d.join("game/Cargo.toml"), "x").unwrap();
        std::fs::write(d.join("game/target/debug/big.o"), "x").unwrap();
        std::fs::write(d.join("target/keep.md"), "x").unwrap();
        std::fs::write(d.join("docs/a.md"), "hello").unwrap();
        std::fs::write(d.join("docs/A.md"), "other").unwrap();
        std::fs::write(d.join("docs/what?.md"), "q").unwrap();
        std::fs::write(d.join("docs/a.md.tmp"), "half").unwrap();
        std::os::unix::fs::symlink("/", d.join("root")).unwrap();
        let t = scan(&d).unwrap();
        assert_eq!(t.dirs, ["docs", "docs/regions", "game", "target"]);
        assert_eq!(t.files.iter().map(|f| f.0.as_str()).collect::<Vec<_>>(), ["docs/A.md", "game/Cargo.toml", "target/keep.md"]);
        assert_eq!(t.skip, ["docs/a.md", "docs/what?.md", "game/target", "node_modules", "root"]);
        assert!(scan(&d.join("gone")).is_err());
        assert_eq!(find(&d, "REGI"), [d.join("docs/regions").to_string_lossy().to_string()]);
        let _ = std::fs::remove_dir_all(&d);
    }

    #[test]
    fn only_touches_the_version_the_phone_saw() {
        let d = scratch("guard");
        let f = d.join("a.md");
        std::fs::write(&f, "one").unwrap();
        let m = mtime_ms(&std::fs::metadata(&f).unwrap());
        assert!(unchanged(&f, &json!({"if_mtime": m, "if_size": 3})).is_ok());
        assert!(unchanged(&f, &json!({"if_mtime": m - 5, "if_size": 3})).is_err());
        assert!(unchanged(&f, &json!({"if_mtime": m, "if_size": 4})).is_err());
        assert!(unchanged(&f, &json!({"if_absent": true})).is_err());
        assert!(unchanged(&d.join("new.md"), &json!({"if_absent": true})).is_ok());
        assert!(unchanged(&d.join("new.md"), &json!({"if_mtime": m})).is_err());
        assert!(remove(&f, &json!({"if_mtime": m - 5})).is_err());
        assert!(f.exists());
        assert!(remove(&d, &json!({"dir": true})).is_err());
        let _ = std::fs::remove_dir_all(&d);
    }
}
