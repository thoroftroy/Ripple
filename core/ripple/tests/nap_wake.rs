// Check-in sleep: a computer that wakes for a moment must find a wake message a paired phone left on the relay, and must ignore
// one from an unknown device or from before it went to sleep. Needs RIPPLE_TEST_RELAY (a local ntfy stand-in): it is skipped
// without one, so it never uses the public relay. The real suspend and alarm are not exercised here (they need root).
use ripple::daemon::{Daemon, Device};

#[test]
fn a_check_in_finds_a_wake_message_from_a_paired_phone_only() {
    let Ok(server) = std::env::var("RIPPLE_TEST_RELAY") else {
        eprintln!("skipped: set RIPPLE_TEST_RELAY to a local relay");
        return;
    };
    let dir = std::env::temp_dir().join(format!("ripple-nap-test-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).unwrap();
    // Safe: this test binary runs only this one test, before any other thread reads the environment.
    unsafe { std::env::set_var("XDG_CONFIG_HOME", &dir) };
    let d = Daemon::load().unwrap();
    d.cfg.write().unwrap().doorbell.server = server;
    let phone = ripple::identity::Identity::generate("test phone").unwrap();
    let stranger = ripple::identity::Identity::generate("stranger").unwrap();
    d.devices.lock().unwrap().push(Device { fp: phone.fingerprint(), name: "Pixel".into(), added: 0, last_seen: 0 });
    let bell = d.cfg.read().unwrap().doorbell.clone();
    let now = ripple::util::now_secs();
    let wake = |fp: String, ts: u64| serde_json::json!({"t": "wake", "from": fp, "nonce": "n", "ts": ts});

    // Asleep since now: nothing yet.
    assert_eq!(ripple::daemon::nap::wake_requested(&d, now), None);
    // A stranger's wake, a stale one, and a knock don't count.
    bell.ring(&wake(stranger.fingerprint(), now)).unwrap();
    bell.ring(&wake(phone.fingerprint(), now - 3600)).unwrap();
    bell.ring(&serde_json::json!({"t": "knock", "from": phone.fingerprint(), "ts": now})).unwrap();
    assert_eq!(ripple::daemon::nap::wake_requested(&d, now), None);
    // The paired phone's wake does.
    bell.ring(&wake(phone.fingerprint(), now + 1)).unwrap();
    assert_eq!(ripple::daemon::nap::wake_requested(&d, now).as_deref(), Some("Pixel"));

    // The phone's choices become the plan; a missing check-in uses the computer's setting.
    use ripple::daemon::nap::{Plan, plan_from};
    let plan = |v: serde_json::Value| plan_from(&d, &v);
    assert_eq!(plan(serde_json::json!({})), Plan { checkin: 0, wake_after: 0 });
    assert_eq!(plan(serde_json::json!({"checkin_minutes": 10, "wake_after_minutes": 120})), Plan { checkin: 600, wake_after: 7200 });
    d.cfg.write().unwrap().checkin_minutes = 60;
    assert_eq!(plan(serde_json::json!({"wake_after_minutes": 30})), Plan { checkin: 3600, wake_after: 1800 });
    // Without the doorbell a check-in could never hear anything.
    d.cfg.write().unwrap().doorbell_enabled = false;
    assert_eq!(plan(serde_json::json!({"checkin_minutes": 10})).checkin, 0);
    let _ = std::fs::remove_dir_all(&dir);
}
