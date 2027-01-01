"""End to end checks against private daemons: ended sessions stay ended, the monitor never types over a person, and phones are told about
sleep and shutdown. Run after `cargo build -p ripple`: python3 round_daemon.py. Touches no real session, phone, relay or power state."""
import http.server, json, os, signal, socket, struct, subprocess, sys, tempfile, threading, time, unittest
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
HERE = Path(__file__).resolve().parent
BINARY = os.environ.get("RIPPLE_TEST_BINARY", str(HERE.parents[1] / "target/debug/ripple"))

class Relay(http.server.BaseHTTPRequestHandler):
    """Enough of ntfy for the doorbell."""
    def log_message(self, *a): pass
    def do_POST(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", 0))).decode()
        self.server.box.append((time.time(), body)); self.send_response(200); self.send_header("Content-Length", "2"); self.end_headers(); self.wfile.write(b"{}")
    def do_GET(self):
        out = "".join(json.dumps({"id": str(i), "event": "message", "time": int(t), "message": m}) + "\n" for i, (t, m) in enumerate(self.server.box)).encode()
        self.send_response(200); self.send_header("Content-Length", str(len(out))); self.end_headers(); self.wfile.write(out)
        if "poll=1" not in self.path: time.sleep(5)

class Daemon:
    def __init__(self, **extra):
        self.tmp = tempfile.TemporaryDirectory(prefix="rip-", dir="/tmp"); self.root = Path(self.tmp.name)
        for d in ("config/ripple", "run", "home"): (self.root / d).mkdir(parents=True)
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s: s.bind(("127.0.0.1", 0)); port = s.getsockname()[1]
        cfg = {"port": port, "doorbell_enabled": False, "upnp": False, "auto_update": False, "restore_sessions": True, "notify_quiet_secs": 0, "shared_dir": str(self.root / "shared")}
        cfg.update(extra.pop("config", {}))
        (self.root / "config/ripple/config.json").write_text(json.dumps(cfg))
        self.env = dict(os.environ, HOME=str(self.root / "home"), XDG_CONFIG_HOME=str(self.root / "config"), XDG_RUNTIME_DIR=str(self.root / "run"), SHELL="/bin/bash",
                        RIPPLE_TEST_HANDS_OFF="6", DBUS_SYSTEM_BUS_ADDRESS="unix:path=/nonexistent", **extra)
        for k in ("RIPPLE_SOCKET", "INVOCATION_ID", "RIPPLE_SESSION"): self.env.pop(k, None)
        self.start()
    def start(self):
        self.p = subprocess.Popen([BINARY, "daemon"], env=self.env, stdout=subprocess.DEVNULL, stderr=open(self.root / "log", "a"))
        until(lambda: self.up())
    def up(self):
        try: return self.ask(op="sessions")
        except OSError: return False
    def stop(self): self.p.terminate(); self.p.wait(10)
    def open(self, **req):
        s = socket.socket(socket.AF_UNIX); s.settimeout(20); s.connect(str(self.root / "run/ripple.sock")); send(s, req); return s
    def ask(self, **req):
        with self.open(**req) as s: return recv(s)
    def ids(self): return [x["id"] for x in self.ask(op="sessions")["sessions"]]

def send(s, v, kind=1): b = json.dumps(v).encode() if kind == 1 else v; s.sendall(bytes([kind]) + struct.pack(">I", len(b)) + b)
def recv(s):
    def n(k):
        d = b""
        while len(d) < k:
            x = s.recv(k - len(d))
            if not x: raise EOFError
            d += x
        return d
    h = n(5); b = n(struct.unpack(">I", h[1:])[0]); return json.loads(b) if h[0] == 1 else b
def until(f, secs=15, what=""):
    end = time.time() + secs
    while time.time() < end:
        v = f()
        if v: return v
        time.sleep(.1)
    raise AssertionError("timed out " + what)

def chacha20(key, nonce, data):
    """The cipher alone (the tag isn't checked): Python has none of its own."""
    rot = lambda v, c: ((v << c) & 0xffffffff) | (v >> (32 - c)); out = bytearray()
    for block in range((len(data) + 63) // 64):
        st = [0x61707865, 0x3320646e, 0x79622d32, 0x6b206574, *struct.unpack("<8I", key), block + 1, *struct.unpack("<3I", nonce)]; x = st[:]
        def q(a, b, c, d):
            for p, r, t, n in ((a, b, d, 16), (c, d, b, 12), (a, b, d, 8), (c, d, b, 7)): x[p] = (x[p] + x[r]) & 0xffffffff; x[t] = rot(x[t] ^ x[p], n)
        for _ in range(10):
            for i in ((0,4,8,12),(1,5,9,13),(2,6,10,14),(3,7,11,15),(0,5,10,15),(1,6,11,12),(2,7,8,13),(3,4,9,14)): q(*i)
        ks = struct.pack("<16I", *[(a + b) & 0xffffffff for a, b in zip(x, st)])
        out += bytes(a ^ b for a, b in zip(data[block * 64:block * 64 + 64], ks))
    return bytes(out)

def ended_stay_ended():
    d = Daemon()
    try:
        # One program ignores being told the terminal closed, one runs in the background and holds the terminal open.
        # (The shell is interactive, so each has its own process group.)
        sid = d.ask(op="new")["id"]
        d.ask(op="input", id=sid, text="(trap '' HUP TERM; exec -a stubborn sleep 60) & bash -c \"trap '' HUP TERM; while :; do sleep 1; done\"\n"); time.sleep(1.2)
        keep = d.ask(op="new", name="Keep")["id"]; created = next(x for x in d.ask(op="sessions")["sessions"] if x["id"] == keep)["created"]
        time.sleep(3.2)
        assert "error" in d.ask(op="kill", id=keep, created=created - 5), "a late request ended another session"
        t = time.time(); assert d.ask(op="kill", id=sid)["ok"]; assert d.ids() == [keep], d.ids(); assert time.time() - t < 1
        saved = lambda: [x["id"] for x in json.loads((d.root / "config/ripple/sessions.json").read_text())]
        assert saved() == [keep], saved()
        d.stop(); d.start()
        assert d.ids() == [keep], d.ids()
        assert d.ask(op="sessions")["sessions"][0]["created"] == created, "created was lost"
        assert d.ask(op="kill", id=keep, created=created)["ok"]; assert d.ids() == []
    finally: d.stop()

class Fake:
    def __init__(self, *args):
        self.d = Daemon(); self.log = self.d.root / "sent"; self.log.touch()
        exe = self.d.root / "claude"; exe.symlink_to(sys.executable)
        self.id = self.d.ask(op="new", cwd=str(self.d.root), command=f"exec {exe} -u '{HERE}/fake_claude.py' {self.log} {' '.join(args)}")["id"]
        until(lambda: self.state() == "ready", what="ready")
    def state(self): return self.d.ask(op="monitor_list")["states"].get(str(self.id))
    def watch(self): self.m = self.d.ask(op="monitor_start", mode="claude", condition="all", action="nudge", sessions=[self.id], message="CARRY ON", settle=5, max_nudges=0)["id"]
    def label(self): return next(m for m in self.d.ask(op="monitor_list")["monitors"] if m["id"] == self.m)["sessions"][0]["status"]
    def type(self, t): self.d.ask(op="input", id=self.id, text=t)
    def sent(self): return self.log.read_text().split("\n")[:-1]

def never_types_over_a_person():
    f = Fake()
    try:
        # A message of three lines, then a long pause for thought.
        f.type("dear claude"); f.type("\n"); f.type("second"); f.type("\n"); f.type("third"); f.watch()
        end = time.time() + 16
        while time.time() < end: assert f.sent() == [], f.sent(); time.sleep(.3)
        assert f.state() == "typing", f.state(); assert "never sent" in f.label(), f.label()
        f.type(" done"); time.sleep(.6); f.type("\r"); until(lambda: f.sent()); assert f.sent() == ["dear claude\\nsecond\\nthird done"], f.sent()
        t = time.time(); until(lambda: len(f.sent()) > 1, 25, "carry on after the person was done"); assert f.sent()[1] == "CARRY ON"; assert time.time() - t > 4
    finally: f.d.stop()

def waits_for_background_and_lost_enter():
    f = Fake("lose-enter")
    try:
        f.type("\x02"); f.watch(); until(lambda: f.state() == "background"); time.sleep(9); assert f.sent() == []; assert "background" in f.label()
        f.type("\x04"); until(lambda: f.sent(), 30, "words after a lost Enter"); assert f.sent()[0] == "CARRY ON", f.sent()
    finally: f.d.stop()

def phones_hear_about_sleep_and_shutdown():
    relay = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Relay); relay.box = []; relay.daemon_threads = True; threading.Thread(target=relay.serve_forever, daemon=True).start()
    tmp = tempfile.TemporaryDirectory(prefix="ripbus-", dir="/tmp"); addr = f"unix:path={tmp.name}/bus"
    bus = subprocess.Popen(["dbus-daemon", "--session", "--nofork", f"--address={addr}"], stdout=subprocess.DEVNULL)
    until(lambda: os.path.exists(f"{tmp.name}/bus"))
    login = subprocess.Popen([sys.executable, str(HERE / "fake_logind.py"), addr, tmp.name + "/held"], stdin=subprocess.PIPE, text=True)
    d = None
    try:
        time.sleep(1)
        import base64; key = base64.b64encode(os.urandom(32)).decode()
        d = Daemon(config={"doorbell_enabled": True, "doorbell": {"server": f"http://127.0.0.1:{relay.server_port}", "topic": "t", "key": key}}); d.stop()
        d.env["DBUS_SYSTEM_BUS_ADDRESS"] = addr; d.start()
        def notes():
            return [json.loads(chacha20(base64.b64decode(key), x[:12], x[12:-16])) for x in (base64.b64decode(m) for _, m in list(relay.box))]
        until(lambda: any(n["t"] == "up" for n in notes()), what="up note")
        held = lambda: Path(tmp.name + "/held").read_text().strip() if os.path.exists(tmp.name + "/held") else ""
        until(lambda: held() == "held", what="delay lock")
        w = d.open(op="watch"); recv(w)
        def say(x): login.stdin.write(x + "\n"); login.stdin.flush()
        def event():
            while True:
                e = recv(w)
                if isinstance(e, dict) and e.get("event") == "going": return e["why"]
        say("sleep 1"); assert event() == "sleep"; until(lambda: notes()[-1].get("why") == "sleep"); until(lambda: held() == "free", what="lock let go")
        w = d.open(op="watch"); recv(w); assert event() == "sleep", "a phone that connects while it is going down isn't told"
        n = len(relay.box); say("sleep 0"); until(lambda: held() == "held"); until(lambda: len(relay.box) > n); assert notes()[-1]["t"] == "up"
        say("shutdown reboot"); assert event() == "restart"; until(lambda: notes()[-1].get("why") == "restart")
        n = len(relay.box); say("shutdown cancel"); until(lambda: len(relay.box) > n); assert notes()[-1]["t"] == "up"
        say("shutdown poweroff"); assert event() == "shutdown"; until(lambda: notes()[-1].get("why") == "shutdown")
    finally:
        if d: d.stop()
        login.kill(); bus.kill()

def news(w, secs):
    """What phones are told in that time, or the first thing said."""
    end = time.time() + secs
    while time.time() < end:
        w.settimeout(max(.1, end - time.time()))
        try: e = recv(w)
        except (TimeoutError, socket.timeout): return None
        if isinstance(e, dict) and e.get("event") == "attention": return e

def tells_without_being_asked():
    f = Fake()
    try:
        w = f.d.open(op="watch"); recv(w)
        assert news(w, 8) is None, "said something though nothing was done"
        for n in range(2):
            f.type("do it"); time.sleep(.5); f.type("\r"); e = news(w, 25)
            assert e and e["session"] == f.id and e["text"] == "Claude is finished. Done.", e
        assert news(w, 9) is None, "said it twice"
        # Switched off: silent. With a monitor for this session as well: still said once.
        f.d.ask(op="monitor_tell_all", on=False); f.type("do it"); time.sleep(.5); f.type("\r"); assert news(w, 12) is None
        f.d.ask(op="monitor_tell_all", on=True); f.d.ask(op="monitor_start", mode="claude", condition="all", action="notify", sessions=[f.id], repeat=True)
        for n in range(2):
            f.type("do it"); time.sleep(.5); f.type("\r"); assert news(w, 25), "the monitor didn't say it"
            assert news(w, 7) is None, "said it twice"
    finally: f.d.stop()

def moves_and_zips_many():
    d = Daemon()
    try:
        h = d.root / "home"; (h / "a/deep").mkdir(parents=True); (h / "to").mkdir(); (h / "a/deep/x.txt").write_text("x"); (h / "b.txt").write_text("b")
        def job(**r):
            j = d.ask(op="file_job", **r); assert j.get("ok"), j
            return until(lambda: (lambda s: s if s["finished"] else None)(d.ask(op="file_job_state", job=j["job"])))
        r = job(kind="mv", paths=["~/a", "~/b.txt"], to="~/to"); assert "failed" not in r and (h / "to/a/deep/x.txt").exists() and not (h / "a").exists(), r
        r = job(kind="zip", paths=[str(h / "to/a"), str(h / "to/b.txt")], to=str(h / "all.zip")); assert r["made"] == [str(h / "all.zip")], r
        r = job(kind="unzip", paths=["~/all.zip"], to="~"); assert (h / "all/a/deep/x.txt").read_text() == "x", r
        assert "error" in d.ask(op="file_job", kind="mv", paths=["~/not there"], to="~/to"); assert "error" in d.ask(op="file_job_state", job=999)
    finally: d.stop()

if __name__ == "__main__":
    tests = [tells_without_being_asked, moves_and_zips_many, ended_stay_ended, never_types_over_a_person, waits_for_background_and_lost_enter, phones_hear_about_sleep_and_shutdown]
    bad = 0
    with ThreadPoolExecutor() as ex:
        for t, r in [(t, ex.submit(t)) for t in tests]:
            try: r.result(); print("ok  ", t.__name__)
            except BaseException as e: bad += 1; import traceback; print("FAIL", t.__name__); traceback.print_exception(e)
    sys.exit(bad)
