"""The service moves to a new version of itself without stopping what runs in the terminals. Private daemon, scratch folders only."""
import json, os, shutil, socket, struct, subprocess, sys, tempfile, time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
t = Path(tempfile.mkdtemp(prefix="rt-"))
for d in ("config/ripple", "run", "home"): (t / d).mkdir(parents=True)
exe = t / "ripple"; shutil.copy(ROOT / "target/debug/ripple", exe)
with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s: s.bind(("127.0.0.1", 0)); port = s.getsockname()[1]
(t / "config/ripple/config.json").write_text(json.dumps({"port": port, "doorbell_enabled": False, "upnp": False, "auto_update": False, "restore_sessions": False, "shared_dir": str(t / "shared")}))
env = dict(os.environ, HOME=str(t / "home"), XDG_CONFIG_HOME=str(t / "config"), XDG_RUNTIME_DIR=str(t / "run"), SHELL="/bin/sh")
for k in ("RIPPLE_SOCKET", "INVOCATION_ID"): env.pop(k, None)

class C:
    def __init__(self, v):
        self.s = socket.socket(socket.AF_UNIX); self.s.settimeout(8); self.s.connect(str(t / "run/ripple.sock")); self.send(v)
    def send(self, v): b = json.dumps(v).encode(); self.frame(1, b)
    def frame(self, k, b): self.s.sendall(struct.pack(">BI", k, len(b)) + b)
    def exact(self, n):
        b = b""
        while len(b) < n:
            p = self.s.recv(n - len(b))
            if not p: raise EOFError
            b += p
        return b
    def read(self):
        k, n = struct.unpack(">BI", self.exact(5)); b = self.exact(n)
        return json.loads(b) if k == 1 else b
    def until(self, want):
        while True:
            v = self.read()
            if want(v): return v
def ask(v): return C(v).read()

p = subprocess.Popen([str(exe), "daemon"], env=env, stderr=open(t / "log", "w"))
try:
    for _ in range(100):
        if (t / "run/ripple.sock").exists(): break
        time.sleep(.05)
    sid = ask({"op": "new", "name": "Count", "command": "n=0; while :; do n=$((n+1)); echo tick-$n; sleep .05; done", "cols": 90, "rows": 25})["id"]
    a = C({"op": "attach", "id": sid, "cols": 90, "rows": 25, "mirror": True}); assert a.until(lambda v: isinstance(v, dict) and "size" in v)["size"] == [90, 25]
    b = C({"op": "attach", "id": sid, "cols": 40, "rows": 60, "mirror": True, "fit": True}); assert a.until(lambda v: isinstance(v, dict) and "size" in v)["size"] == [40, 60]
    # The terminal has the size of the one used last. A window the desktop opens by itself, and what it answers by itself, isn't use.
    size = lambda: (lambda s: [s["cols"], s["rows"]])(ask({"op": "sessions"})["sessions"][0])
    h = C({"op": "attach", "id": sid, "cols": 80, "rows": 24}); h.read(); h.frame(2, b"\x1b[?65;1;9c"); h.send({"resize": [100, 30]}); time.sleep(.4); assert size() == [40, 60], size()
    h.frame(2, b"x"); time.sleep(.3); assert size() == [100, 30], size()
    b.send({"fit": True}); time.sleep(.3); assert size() == [40, 60], size()
    # A phone set to the computer's size never changes it, not even by typing, and keeps it when the computer's window closes.
    b.send({"fit": False, "follow": True}); time.sleep(.3); assert size() == [100, 30], size()
    b.frame(2, b"y"); b.send({"resize": [41, 60]}); time.sleep(.4); assert size() == [100, 30], size()
    b.send({"fit": True, "follow": False}); time.sleep(.3); assert size() == [41, 60], size()
    b.send({"resize": [40, 60]}); h.s.close(); time.sleep(.4); assert size() == [40, 60], size()
    a.until(lambda v: isinstance(v, dict) and v.get("size") == [40, 60])
    b.s.close(); a.until(lambda v: isinstance(v, dict) and v.get("size") == [90, 25])
    f = C({"op": "attach", "id": sid, "cols": 40, "rows": 60, "mirror": True, "follow": True}); f.read(); v = f.read(); assert v["size"] == [90, 25] and not v["yours"], v
    a.s.close(); time.sleep(.3); assert size() == [90, 25], size(); f.s.close()
    pid = ask({"op": "sessions"})["sessions"][0]
    r = subprocess.run([str(exe), "reload"], env=env, capture_output=True, text=True, timeout=40); print(r.stdout, r.stderr); assert r.returncode == 0
    time.sleep(.5)
    now = ask({"op": "sessions"})["sessions"]; assert [s["id"] for s in now] == [sid] and now[0]["name"] == "Count", now
    assert p.poll() is None
    time.sleep(.5)
    text = ask({"op": "peek", "id": sid})["text"]; nums = [int(x[5:]) for x in text.split() if x.startswith("tick-")]
    assert len(nums) > 5 and nums == list(range(nums[0], nums[0] + len(nums))), nums
    n = nums[-1]; time.sleep(.4); assert int(ask({"op": "peek", "id": sid})["text"].split()[-1][5:]) > n
    # A broken new version is never switched to.
    bad = t / "bad"; bad.write_text("#!/bin/sh\nexit 1\n"); bad.chmod(0o755); os.rename(bad, exe)  # as the installer does
    e = C({"op": "update", "reload": True}).until(lambda v: "step" not in v); print(e); assert "keeps running" in e["error"]
    assert len(ask({"op": "sessions"})["sessions"]) == 1
    ask({"op": "kill", "id": sid}); time.sleep(.5); assert ask({"op": "sessions"})["sessions"] == []
    print("PASS")
finally:
    p.terminate(); p.wait(5); print((t / "log").read_text()); shutil.rmtree(t, ignore_errors=True)
