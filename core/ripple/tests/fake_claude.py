"""Draws a screen like Claude Code's: an answer, a box to type in, a status line. Used by round_daemon.py."""
import os, select, sys, termios, time, tty
fd = 0
old = termios.tcgetattr(fd); tty.setraw(fd)
log = open(sys.argv[1], "a", buffering=1)
lose_enter = len(sys.argv) > 2 and sys.argv[2] == "lose-enter"
box, busy, background = "", 0.0, ""
def draw():
    now = time.time()
    rule = "\x1b[38;2;136;136;136m" + "─" * 60 + "\x1b[m"
    lines = box.split("\n")
    status = "  \x1b[38;2;255;193;7m⏵⏵ auto mode on (shift+tab to cycle)" + (" · esc to interrupt" if now < busy else background)
    out = ["● Done.", "", rule, "\x1b[38;2;168;168;168m❯\u00a0\x1b[m" + (lines[0] if box else "\x1b[2mTry this\x1b[m")] + ["  " + l for l in lines[1:]] + [rule, status + "\x1b[m"]
    sys.stdout.write("\x1b[H\x1b[2J" + "\r\n".join(out)); sys.stdout.flush()
last = None
while True:
    now = (box, time.time() < busy, background)
    if now != last: draw(); last = now
    if select.select([fd], [], [], .2)[0]:
        d = os.read(fd, 4096).decode("utf8", "replace")
        if d == "\r":
            if lose_enter: lose_enter = False; continue
            log.write(box.replace("\n", "\\n") + "\n"); busy = time.time() + 1.5; box = ""
        elif d == "\x02": background = " · 1 shell"
        elif d == "\x04": background = ""
        elif d == "\x15": box = ""
        elif d == "\n": box += "\n"
        elif not d.startswith("\x1b"): box += d
