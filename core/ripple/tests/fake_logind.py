"""Stands in for systemd-logind on a private bus: "sleep 1|0" and "shutdown poweroff|reboot|cancel" on standard input send its signals."""
import os, sys, threading
from gi.repository import Gio, GLib
addr, held = sys.argv[1:3]
bus = Gio.DBusConnection.new_for_address_sync(addr, Gio.DBusConnectionFlags.AUTHENTICATION_CLIENT | Gio.DBusConnectionFlags.MESSAGE_BUS_CONNECTION, None, None)
xml = '<node><interface name="org.freedesktop.login1.Manager"><method name="Inhibit"><arg type="s" direction="in"/><arg type="s" direction="in"/><arg type="s" direction="in"/><arg type="s" direction="in"/><arg type="h" direction="out"/></method></interface></node>'
def mark(s): open(held, "w").write(s)
def call(c, sender, path, iface, method, args, inv):
    r, w = os.pipe(); fds = Gio.UnixFDList.new(); i = fds.append(w); os.close(w); mark("held")
    threading.Thread(target=lambda: (os.read(r, 1), mark("free")), daemon=True).start()
    inv.return_value_with_unix_fd_list(GLib.Variant("(h)", (i,)), fds)
P, I = "/org/freedesktop/login1", "org.freedesktop.login1.Manager"
bus.register_object(P, Gio.DBusNodeInfo.new_for_xml(xml).interfaces[0], call, None, None)
Gio.bus_own_name_on_connection(bus, "org.freedesktop.login1", 0, None, None)
def lines():
    for l in sys.stdin:
        a, b = l.split()
        if a == "sleep": bus.emit_signal(None, P, I, "PrepareForSleep", GLib.Variant("(b)", (b == "1",)))
        else:
            on = b != "cancel"
            bus.emit_signal(None, P, I, "PrepareForShutdownWithMetadata", GLib.Variant("(ba{sv})", (on, {"type": GLib.Variant("s", b)})))
            bus.emit_signal(None, P, I, "PrepareForShutdown", GLib.Variant("(b)", (on,)))
threading.Thread(target=lines, daemon=True).start()
GLib.MainLoop().run()
