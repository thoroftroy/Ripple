//! Updating the Linux app from the project's GitHub releases.

use anyhow::{Context, Result, anyhow};
use std::io::Read;
use std::path::PathBuf;

pub const REPO: &str = "thoroftroy/Ripple";

pub fn newer(a: &str, b: &str) -> bool {
    let p = |s: &str| s.trim_start_matches('v').split('.').map(|x| x.parse::<u64>().unwrap_or(0)).collect::<Vec<_>>();
    p(a) > p(b)
}

pub struct Release {
    pub version: String,
    url: String,
    size: u64,
}

fn agent() -> ureq::Agent {
    ureq::Agent::config_builder().timeout_global(Some(std::time::Duration::from_secs(120))).build().into()
}

/// The newest release that has a Linux download.
pub fn latest() -> Result<Release> {
    let mut body = String::new();
    agent()
        .get(&format!("https://api.github.com/repos/{REPO}/releases?per_page=10"))
        .header("Accept", "application/vnd.github+json")
        .header("User-Agent", "ripple-updater")
        .call()
        .context("couldn't reach GitHub")?
        .into_body()
        .into_reader()
        .read_to_string(&mut body)?;
    let releases: serde_json::Value = serde_json::from_str(&body)?;
    // The release tag is the phone app's version; the Linux app's own version is in the file name (ripple-linux-x86_64-0.1.24.tar.gz).
    let found = releases.as_array().into_iter().flatten().flat_map(|r| r["assets"].as_array().into_iter().flatten()).find_map(|a| {
        let version = a["name"].as_str()?.strip_prefix("ripple-linux-x86_64-")?.strip_suffix(".tar.gz")?.to_string();
        Some(Release { version, url: a["browser_download_url"].as_str()?.to_string(), size: a["size"].as_u64().unwrap_or(0) })
    });
    found.ok_or_else(|| anyhow!("no Linux release found"))
}

/// Downloads a release and runs its installer, saying what it is doing. The running service keeps its old copy.
pub fn install(rel: &Release, say: &dyn Fn(&str)) -> Result<()> {
    let tmp = std::env::temp_dir().join(format!("ripple-update-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&tmp);
    std::fs::create_dir_all(&tmp)?;
    let result = (|| {
        say(&format!("Downloading Ripple {} ({:.1} MB)", rel.version, rel.size as f64 / 1e6));
        let mut data = vec![];
        agent().get(&rel.url).header("User-Agent", "ripple-updater").call().context("the download failed")?.into_body().into_reader().read_to_end(&mut data).context("the download was cut off")?;
        if rel.size > 0 && data.len() as u64 != rel.size {
            return Err(anyhow!("the download is incomplete ({} of {} bytes)", data.len(), rel.size));
        }
        say("Unpacking");
        let tarball = tmp.join("ripple.tar.gz");
        std::fs::write(&tarball, &data)?;
        if !std::process::Command::new("tar").arg("-xzf").arg(&tarball).arg("-C").arg(&tmp).status()?.success() {
            return Err(anyhow!("couldn't unpack the download"));
        }
        let installer = std::fs::read_dir(&tmp)?.filter_map(|e| e.ok()).map(|e| e.path().join("install.sh")).find(|p| p.exists()).ok_or_else(|| anyhow!("the download has no installer"))?;
        say(&format!("Installing Ripple {}", rel.version));
        let out = std::process::Command::new("sh").arg(&installer).arg("--update").output()?;
        if !out.status.success() {
            return Err(anyhow!("the installer failed: {}", String::from_utf8_lossy(&out.stderr).trim()));
        }
        Ok(())
    })();
    let _ = std::fs::remove_dir_all(&tmp);
    result
}

/// `ripple update`: returns a message describing what happened.
pub fn run(check_only: bool) -> Result<String> {
    let rel = latest()?;
    if !newer(&rel.version, crate::VERSION) {
        return Ok(format!("Ripple {} is up to date.", crate::VERSION));
    }
    if check_only {
        return Ok(format!("Ripple {} is available (you have {}). Run `ripple update`.", rel.version, crate::VERSION));
    }
    install(&rel, &|_| {})?;
    Ok(format!("Updated to Ripple {}. New windows use it now. Run `ripple reload` to move the service to it; programs in your terminals keep running.", rel.version))
}

/// Where the program this process was started from lives now (its file may have been replaced since).
pub fn installed() -> Option<PathBuf> {
    let p = std::env::current_exe().ok()?;
    let s = p.to_string_lossy();
    let p = PathBuf::from(s.strip_suffix(" (deleted)").unwrap_or(&s));
    // Running from the copy that was kept for going back: the installed one is in its usual place.
    if p.file_name().is_some_and(|n| n == "ripple.previous") { return Some(PathBuf::from(std::env::var("HOME").ok()?).join(".local/bin/ripple")); }
    Some(p)
}

pub fn version_of(exe: &std::path::Path) -> Result<String> {
    let out = std::process::Command::new(exe).arg("version").output().with_context(|| format!("couldn't start {}", exe.display()))?;
    let text = String::from_utf8_lossy(&out.stdout).trim().to_string();
    text.strip_prefix("ripple ").filter(|_| out.status.success()).map(String::from).ok_or_else(|| anyhow!("{} doesn't start properly", exe.display()))
}
