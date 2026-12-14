// A knock must be answered within seconds, even when the live stream from the relay is slow: the daemon also asks the relay for
// recent messages every few seconds. Own test binary (own process) with a scratch config folder and a fresh relay topic, so it
// never touches a real Ripple setup.
use ripple::daemon::{Daemon, Device};
use std::time::{Duration, Instant};

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_knock_from_a_paired_phone_is_answered_quickly() {
    let dir = std::env::temp_dir().join(format!("ripple-bell-test-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).unwrap();
    // Safe: this test binary runs only this one test, before any other thread reads the environment.
    unsafe { std::env::set_var("XDG_CONFIG_HOME", &dir) };
    let d = Daemon::load().unwrap();
    d.cfg.write().unwrap().port = 47895;
    d.cfg.write().unwrap().upnp = false;
    // RIPPLE_TEST_RELAY=http://127.0.0.1:8099 keeps this off the public relay, which allows each home only so many requests.
    if let Ok(server) = std::env::var("RIPPLE_TEST_RELAY") {
        d.cfg.write().unwrap().doorbell.server = server;
    }
    let phone = ripple::identity::Identity::generate("test phone").unwrap();
    d.devices.lock().unwrap().push(Device { fp: phone.fingerprint(), name: "test phone".into(), added: 0, last_seen: 0 });
    ripple::daemon::reach::start(d.clone()).await;
    tokio::time::sleep(Duration::from_secs(2)).await;

    let bell = d.cfg.read().unwrap().doorbell.clone();
    let nonce = "abc123";
    let started = Instant::now();
    let since = ripple::util::now_secs().saturating_sub(2);
    let b2 = bell.clone();
    let fp = phone.fingerprint();
    tokio::task::spawn_blocking(move || b2.ring(&serde_json::json!({"t": "knock", "from": fp, "addrs": ["[::1]:50000"], "nonce": nonce, "ts": ripple::util::now_secs()}))).await.unwrap().unwrap();
    let mut answered = false;
    while started.elapsed() < Duration::from_secs(15) && !answered {
        let b = bell.clone();
        let msgs = tokio::task::spawn_blocking(move || b.poll(since)).await.unwrap().unwrap_or_default();
        answered = msgs.iter().any(|m| m["t"] == "answer" && m["nonce"] == nonce);
        tokio::time::sleep(Duration::from_millis(400)).await;
    }
    println!("answered after {:?}", started.elapsed());
    assert!(answered, "the daemon never answered the knock");
    let _ = std::fs::remove_dir_all(&dir);
}
