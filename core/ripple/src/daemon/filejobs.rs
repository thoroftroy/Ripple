//! Copying, moving, zipping and deleting many things at once, for the phone. The work runs here as a job the phone asks about now and then,
//! so a lost connection never leaves it half done, and a cancelled or failed copy leaves the originals as they were.

use anyhow::{Result, anyhow, bail};
use serde_json::{Value, json};
use std::collections::HashMap;
use std::io::{Read, Write};
use std::os::unix::fs::PermissionsExt;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering::SeqCst};
use std::sync::{Arc, LazyLock, Mutex};
use std::time::Instant;

type End = (std::result::Result<Vec<PathBuf>, String>, Instant);

#[derive(Default)]
struct Job {
    total: AtomicU64,
    done: AtomicU64,
    stop: AtomicBool,
    now: Mutex<String>,
    /// Some once it has ended: what was made, or what went wrong.
    end: Mutex<Option<End>>,
}

static JOBS: LazyLock<Mutex<HashMap<u64, Arc<Job>>>> = LazyLock::new(Default::default);
static NEXT: AtomicU64 = AtomicU64::new(1);

const STOPPED: &str = "Stopped";

fn exists(p: &Path) -> bool { std::fs::symlink_metadata(p).is_ok() }

/// Whether moving or deleting this would take the home folder (or the whole disk) with it. Only looks at the paths.
fn holds_home(path: &Path, home: &Path) -> bool {
    path.file_name().is_none() || !path.is_absolute() || path.components().any(|c| c == std::path::Component::ParentDir) || home.starts_with(path)
}

/// "notes.txt" or, when that is taken, "notes (2).txt". Nothing is ever written over.
fn free(path: &Path, dir: bool) -> Result<PathBuf> {
    if !exists(path) { return Ok(path.to_path_buf()); }
    let name = path.file_name().map(|n| n.to_string_lossy().to_string()).unwrap_or_default();
    // A folder called "v1.2" has no extension, and "a.tar.gz" has two.
    let twice = [".tar.gz", ".tar.xz"].iter().any(|e| name.ends_with(e));
    let cut = if dir { None } else if twice { Some(name.len() - 7) } else { name.rfind('.').filter(|i| *i > 0) };
    let (stem, ext) = cut.map_or((name.as_str(), ""), |i| name.split_at(i));
    let parent = path.parent().unwrap_or(Path::new("/"));
    (2..10_000).map(|i| parent.join(format!("{stem} ({i}){ext}"))).find(|p| !exists(p)).ok_or_else(|| anyhow!("There are too many copies of {name} there"))
}

impl Job {
    fn check(&self) -> Result<()> { if self.stop.load(SeqCst) { bail!(STOPPED) } Ok(()) }
    fn at(&self, p: &Path) { *self.now.lock().unwrap() = p.file_name().map(|n| n.to_string_lossy().to_string()).unwrap_or_default(); }

    fn measure(&self, p: &Path) -> u64 {
        if self.stop.load(SeqCst) { return 0; }
        let Ok(m) = std::fs::symlink_metadata(p) else { return 0 };
        if m.is_dir() { return 1 + std::fs::read_dir(p).map(|d| d.flatten().map(|e| self.measure(&e.path())).sum::<u64>()).unwrap_or(0); }
        1 + if m.is_file() { m.len() } else { 0 }
    }

    fn pump(&self, r: &mut impl Read, w: &mut impl Write) -> Result<()> {
        let mut buf = vec![0u8; 256 * 1024];
        loop {
            self.check()?;
            let n = r.read(&mut buf)?;
            if n == 0 { return Ok(()); }
            w.write_all(&buf[..n])?;
            self.done.fetch_add(n as u64, SeqCst);
        }
    }

    fn copy(&self, from: &Path, to: &Path) -> Result<()> {
        self.check()?;
        self.at(from);
        let m = std::fs::symlink_metadata(from).map_err(|e| anyhow!("Can't read {}: {e}", from.display()))?;
        if m.file_type().is_symlink() {
            std::os::unix::fs::symlink(std::fs::read_link(from)?, to)?;
        } else if m.is_dir() {
            std::fs::create_dir(to).map_err(|e| anyhow!("Can't make {}: {e}", to.display()))?;
            for e in std::fs::read_dir(from).map_err(|e| anyhow!("Can't open {}: {e}", from.display()))? {
                let e = e?;
                self.copy(&e.path(), &to.join(e.file_name()))?;
            }
            // Last: a folder nobody may write in can't be filled.
            let _ = std::fs::set_permissions(to, m.permissions());
        } else if m.is_file() {
            let mut r = std::fs::File::open(from).map_err(|e| anyhow!("Can't read {}: {e}", from.display()))?;
            let mut w = std::fs::OpenOptions::new().write(true).create_new(true).open(to).map_err(|e| anyhow!("Can't write {}: {e}", to.display()))?;
            self.pump(&mut r, &mut w).map_err(|e| if e.to_string() == STOPPED { e } else { anyhow!("Can't copy {}: {e}", from.display()) })?;
            let _ = w.set_permissions(m.permissions());
            if let Ok(t) = m.modified() { let _ = w.set_modified(t); }
        } else {
            bail!("{} is not a file or a folder, so it can't be copied", from.display());
        }
        self.done.fetch_add(1, SeqCst);
        Ok(())
    }

    fn delete(&self, p: &Path) -> Result<()> {
        self.check()?;
        self.at(p);
        // Not followed: of a link only the link itself goes.
        let m = std::fs::symlink_metadata(p).map_err(|e| anyhow!("Can't find {}: {e}", p.display()))?;
        if m.is_dir() {
            for e in std::fs::read_dir(p).map_err(|e| anyhow!("Can't open {}: {e}", p.display()))? { self.delete(&e?.path())?; }
            std::fs::remove_dir(p).map_err(|e| anyhow!("Can't delete {}: {e}", p.display()))?;
        } else {
            std::fs::remove_file(p).map_err(|e| anyhow!("Can't delete {}: {e}", p.display()))?;
        }
        self.done.fetch_add(1 + if m.is_file() { m.len() } else { 0 }, SeqCst);
        Ok(())
    }

    fn pack(&self, zip: &mut zip::ZipWriter<std::fs::File>, from: &Path, name: &str) -> Result<()> {
        self.check()?;
        self.at(from);
        // What a link points to goes in, except for a folder: that could go round in circles.
        let link = std::fs::symlink_metadata(from)?.file_type().is_symlink();
        let Ok(m) = std::fs::metadata(from) else { return Ok(()) };
        let options = zip::write::SimpleFileOptions::default().unix_permissions(m.permissions().mode() & 0o777).large_file(m.len() >= 0xF000_0000);
        if m.is_dir() {
            if link { return Ok(()); }
            zip.add_directory(name, options)?;
            for e in std::fs::read_dir(from).map_err(|e| anyhow!("Can't open {}: {e}", from.display()))? {
                let e = e?;
                self.pack(zip, &e.path(), &format!("{name}/{}", e.file_name().to_string_lossy()))?;
            }
        } else if m.is_file() {
            // Pictures, music and archives are as small as they get.
            let ext = from.extension().map(|e| e.to_string_lossy().to_lowercase()).unwrap_or_default();
            let packed = ["jpg", "jpeg", "png", "webp", "gif", "heic", "mp4", "mkv", "webm", "mov", "mp3", "m4a", "ogg", "opus", "flac", "zip", "gz", "xz", "zst", "7z", "rar", "apk", "jar"].contains(&ext.as_str());
            zip.start_file(name, options.compression_method(if packed { zip::CompressionMethod::Stored } else { zip::CompressionMethod::Deflated }))?;
            let mut r = std::fs::File::open(from).map_err(|e| anyhow!("Can't read {}: {e}", from.display()))?;
            self.pump(&mut r, zip)?;
        }
        self.done.fetch_add(1, SeqCst);
        Ok(())
    }

    fn unpack(&self, from: &Path, into: &Path) -> Result<()> {
        let lower = from.to_string_lossy().to_lowercase();
        if ![".zip", ".jar", ".apk", ".epub", ".cbz"].iter().any(|e| lower.ends_with(e)) {
            // tar, 7z and the like: bsdtar keeps them inside the folder by itself.
            self.at(from);
            let mut child = std::process::Command::new("bsdtar").arg("-xf").arg(from).arg("-C").arg(into)
                .stdin(std::process::Stdio::null()).stdout(std::process::Stdio::null()).stderr(std::process::Stdio::null()).spawn()
                .map_err(|_| anyhow!("This computer can only unpack zip files. Installing bsdtar (libarchive) adds the others"))?;
            loop {
                if let Some(s) = child.try_wait()? { if s.success() { return Ok(()); } bail!("Can't unpack {}: it may be damaged or need a password", from.display()); }
                if self.stop.load(SeqCst) { let _ = child.kill(); let _ = child.wait(); bail!(STOPPED); }
                std::thread::sleep(std::time::Duration::from_millis(100));
            }
        }
        let mut zip = zip::ZipArchive::new(std::fs::File::open(from)?).map_err(|e| anyhow!("Can't read {}: {e}", from.display()))?;
        let mut all = zip.len() as u64;
        for i in 0..zip.len() { all += zip.by_index_raw(i).map(|f| f.size()).unwrap_or(0); }
        self.total.fetch_add(all, SeqCst);
        for i in 0..zip.len() {
            self.check()?;
            let mut f = zip.by_index(i).map_err(|e| anyhow!("Can't unpack {}: {e}", from.display()))?;
            // A name that climbs out of the folder ("../../.bashrc") is refused, and links are left out: one could point anywhere.
            let Some(name) = f.enclosed_name() else { bail!("{} has a file that wants to go outside its folder, so it was not unpacked", from.display()) };
            if f.unix_mode().is_some_and(|m| m & 0o170000 == 0o120000) { continue; }
            let to = into.join(name);
            self.at(&to);
            if f.is_dir() { std::fs::create_dir_all(&to)?; } else {
                if let Some(p) = to.parent() { std::fs::create_dir_all(p)?; }
                let mut w = std::fs::File::create(&to).map_err(|e| anyhow!("Can't write {}: {e}", to.display()))?;
                self.pump(&mut f, &mut w)?;
                if let Some(m) = f.unix_mode() { let _ = w.set_permissions(std::fs::Permissions::from_mode(m & 0o777 | 0o600)); }
            }
            self.done.fetch_add(1, SeqCst);
        }
        Ok(())
    }

    fn zip(&self, paths: &[PathBuf], to: &Path) -> Result<PathBuf> {
        let target = free(to, false)?;
        let part = free(&target.with_file_name(format!(".{}.part", target.file_name().unwrap_or_default().to_string_lossy())), false)?;
        let file = std::fs::OpenOptions::new().read(true).write(true).create_new(true).open(&part).map_err(|e| anyhow!("Can't write in that folder: {e}"))?;
        let r = (|| -> Result<()> {
            let mut zip = zip::ZipWriter::new(file);
            for p in paths { self.pack(&mut zip, p, &p.file_name().unwrap_or_default().to_string_lossy())?; }
            zip.finish()?.sync_all()?;
            Ok(std::fs::rename(&part, &target)?)
        })();
        // Only the unfinished zip this made itself.
        if r.is_err() { let _ = std::fs::remove_file(&part); }
        r.map(|_| target)
    }

    fn run(&self, kind: &str, paths: &[PathBuf], to: &Path) -> Result<Vec<PathBuf>> {
        if kind != "unzip" { self.total.store(paths.iter().map(|p| self.measure(p)).sum(), SeqCst); }
        let mut made = vec![];
        match kind {
            "rm" => for p in paths { self.delete(p)?; },
            "zip" => made.push(self.zip(paths, to)?),
            "unzip" => for p in paths {
                let name = p.file_name().unwrap_or_default().to_string_lossy().to_string();
                let stem = name.find(".tar.").map(|i| name[..i].to_string()).unwrap_or_else(|| p.file_stem().unwrap_or_default().to_string_lossy().to_string());
                let target = free(&to.join(stem), true)?;
                std::fs::create_dir(&target).map_err(|e| anyhow!("Can't write in that folder: {e}"))?;
                // The folder is new, made on the line above, so clearing it away takes nothing else along.
                if let Err(e) = self.unpack(p, &target) { let _ = std::fs::remove_dir_all(&target); return Err(e); }
                made.push(target);
            },
            _ => for p in paths {
                self.check()?;
                let dir = std::fs::symlink_metadata(p)?.is_dir();
                let target = free(&to.join(p.file_name().unwrap_or_default()), dir)?;
                if kind == "mv" {
                    self.at(p);
                    let size = self.measure(p);
                    match std::fs::rename(p, &target) {
                        Ok(()) => { self.done.fetch_add(size, SeqCst); made.push(target); continue; }
                        // Another disk: copied below, and only then taken away here.
                        Err(e) if e.raw_os_error() == Some(libc::EXDEV) => {}
                        Err(e) => bail!("Can't move {}: {e}", p.display()),
                    }
                }
                if let Err(e) = self.copy(p, &target) {
                    // `free` made sure nothing was there, so what is there now is this unfinished copy.
                    let _ = if dir { std::fs::remove_dir_all(&target) } else { std::fs::remove_file(&target) };
                    return Err(e);
                }
                if kind == "mv" {
                    let r = if dir { std::fs::remove_dir_all(p) } else { std::fs::remove_file(p) };
                    r.map_err(|e| anyhow!("{} was copied, but the original can't be removed: {e}", p.display()))?;
                }
                made.push(target);
            },
        }
        Ok(made)
    }
}

/// `file_job` {kind: cp|mv|rm|zip|unzip, paths, to}: starts it and answers with its number.
pub fn start(req: &Value) -> Result<Value> {
    let kind = req["kind"].as_str().unwrap_or("").to_string();
    if !matches!(kind.as_str(), "cp" | "mv" | "rm" | "zip" | "unzip") { bail!("unknown request {kind}"); }
    let mut paths: Vec<PathBuf> = req["paths"].as_array().cloned().unwrap_or_default().iter().filter_map(|p| p.as_str()).filter(|p| !p.is_empty()).map(super::files::expand).collect();
    if paths.is_empty() { bail!("Nothing was chosen"); }
    let home = super::files::expand("~");
    for p in &paths {
        if p.file_name().is_none() || (matches!(kind.as_str(), "mv" | "rm") && holds_home(p, &home)) { bail!("{} can't be moved or deleted", p.display()); }
        if !exists(p) { bail!("{} isn't there any more", p.display()); }
    }
    let to = req["to"].as_str().filter(|t| !t.is_empty()).map(super::files::expand);
    if kind != "rm" {
        let to = to.as_ref().ok_or_else(|| anyhow!("Choose where it goes"))?;
        let dir = if kind == "zip" { to.parent().unwrap_or(Path::new("/")) } else { to };
        if !dir.is_dir() { bail!("{} isn't a folder", dir.display()); }
        if matches!(kind.as_str(), "cp" | "mv") {
            let real = dir.canonicalize()?;
            for p in &paths {
                if std::fs::symlink_metadata(p)?.is_dir() && real.starts_with(p.canonicalize()?) { bail!("A folder can't go inside itself"); }
            }
            // Moving something to where it is already is nothing to do.
            if kind == "mv" { paths.retain(|p| p.parent().and_then(|d| d.canonicalize().ok()).as_deref() != Some(&real)); }
        }
    }
    let job = Arc::new(Job::default());
    let id = NEXT.fetch_add(1, SeqCst);
    {
        let mut jobs = JOBS.lock().unwrap();
        jobs.retain(|_, j| j.end.lock().unwrap().as_ref().is_none_or(|(_, t)| t.elapsed().as_secs() < 600));
        jobs.insert(id, job.clone());
    }
    std::thread::Builder::new().name("ripple-files".into()).spawn(move || {
        let r = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| job.run(&kind, &paths, to.as_deref().unwrap_or(Path::new("/")))))
            .unwrap_or_else(|_| Err(anyhow!("Something went wrong on the computer")));
        *job.end.lock().unwrap() = Some((r.map_err(|e| e.to_string()), Instant::now()));
    })?;
    Ok(json!({"ok": true, "job": id}))
}

/// `file_job_state` {job, stop?}: how far it is. "finished" comes with "made" or "failed".
pub fn state(req: &Value) -> Result<Value> {
    let job = JOBS.lock().unwrap().get(&req["job"].as_u64().unwrap_or(0)).cloned().ok_or_else(|| anyhow!("The computer doesn't know about that any more"))?;
    if req["stop"].as_bool() == Some(true) { job.stop.store(true, SeqCst); }
    let end = job.end.lock().unwrap();
    let mut v = json!({"ok": true, "total": job.total.load(SeqCst), "done": job.done.load(SeqCst), "now": *job.now.lock().unwrap(), "finished": end.is_some()});
    match end.as_ref() {
        Some((Ok(made), _)) => v["made"] = json!(made.iter().map(|p| p.to_string_lossy()).collect::<Vec<_>>()),
        Some((Err(e), _)) => { v["failed"] = json!(e); v["stopped"] = json!(e == STOPPED); }
        None => {}
    }
    Ok(v)
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A new folder of its own for each test; everything the tests touch is inside it.
    fn place(name: &str) -> PathBuf {
        let d = std::env::temp_dir().join(format!("ripple-filejobs-{name}-{}", std::process::id()));
        std::fs::create_dir(&d).unwrap();
        std::fs::create_dir_all(d.join("src/inner")).unwrap();
        std::fs::create_dir_all(d.join("out")).unwrap();
        std::fs::write(d.join("src/a.txt"), "hello ".repeat(5000)).unwrap();
        std::fs::write(d.join("src/inner/b.bin"), [7u8; 1000]).unwrap();
        std::os::unix::fs::symlink("a.txt", d.join("src/link")).unwrap();
        d
    }
    fn go(kind: &str, paths: &[PathBuf], to: &Path) -> Value {
        let id = start(&json!({"kind": kind, "paths": paths, "to": to})).unwrap()["job"].clone();
        for _ in 0..200 { let s = state(&json!({"job": id})).unwrap(); if s["finished"] == true { return s; } std::thread::sleep(std::time::Duration::from_millis(20)); }
        panic!("never finished");
    }

    #[test]
    fn home_and_what_holds_it_are_off_limits() {
        // Made-up paths: nothing is touched.
        let home = Path::new("/home/someone");
        for p in ["/", "/home", "/home/someone", "/home/someone/", "relative", "/home/someone/x/.."] { assert!(holds_home(Path::new(p), home), "{p}"); }
        for p in ["/home/someone/x", "/home/someone2", "/mnt/disk/x"] { assert!(!holds_home(Path::new(p), home), "{p}"); }
    }

    #[test]
    fn copies_and_moves_whole_folders_without_writing_over_anything() {
        let d = place("cp");
        let s = go("cp", &[d.join("src")], &d.join("out"));
        assert_eq!(s["done"], s["total"]);
        assert_eq!(std::fs::read(d.join("out/src/inner/b.bin")).unwrap().len(), 1000);
        assert_eq!(std::fs::read_link(d.join("out/src/link")).unwrap(), Path::new("a.txt"));
        go("cp", &[d.join("src")], &d.join("out"));
        assert!(d.join("out/src (2)/a.txt").exists());
        go("cp", &[d.join("src/a.txt")], &d.join("src"));
        assert!(d.join("src/a (2).txt").exists());
        go("mv", &[d.join("src/inner"), d.join("src/a.txt")], &d.join("out"));
        assert!(d.join("out/inner/b.bin").exists() && !d.join("src/inner").exists() && !d.join("src/a.txt").exists());
        assert!(start(&json!({"kind": "mv", "paths": [d.join("out")], "to": d.join("out/src")})).is_err(), "into itself");
        go("rm", &[d.join("out/src (2)")], &d);
        assert!(!d.join("out/src (2)").exists() && d.join("out/src/a.txt").exists());
        std::fs::remove_dir_all(d).unwrap();
    }

    #[test]
    fn zips_and_unzips() {
        let d = place("zip");
        let s = go("zip", &[d.join("src")], &d.join("out/all.zip"));
        assert!(s["failed"].is_null(), "{s}");
        assert!(std::fs::metadata(d.join("out/all.zip")).unwrap().len() < 5000);
        let s = go("unzip", &[d.join("out/all.zip")], &d.join("out"));
        assert!(s["failed"].is_null(), "{s}");
        assert_eq!(std::fs::read(d.join("out/all/src/a.txt")).unwrap(), std::fs::read(d.join("src/a.txt")).unwrap());
        assert_eq!(std::fs::read_dir(d.join("out")).unwrap().count(), 2, "nothing left over");
        std::fs::remove_dir_all(d).unwrap();
    }

    #[test]
    fn a_zip_cannot_climb_out_of_its_folder() {
        let d = place("slip");
        let mut z = zip::ZipWriter::new(std::fs::File::create(d.join("bad.zip")).unwrap());
        z.start_file("../../escaped.txt", zip::write::SimpleFileOptions::default()).unwrap();
        z.write_all(b"x").unwrap();
        z.finish().unwrap();
        let s = go("unzip", &[d.join("bad.zip")], &d.join("out"));
        assert!(!d.join("escaped.txt").exists() && !d.parent().unwrap().join("escaped.txt").exists());
        assert!(s["failed"].is_string(), "{s}");
        assert_eq!(std::fs::read_dir(d.join("out")).unwrap().count(), 0);
        std::fs::remove_dir_all(d).unwrap();
    }
}
