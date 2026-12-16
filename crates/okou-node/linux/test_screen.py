"""Run with dbus-run-session -- xvfb-run -a /usr/bin/python3 -I linux/test_screen.py."""

import os
import select
import socket
import struct
import subprocess
import tempfile
import threading
import unittest
from pathlib import Path

import dbus.service
from dbus.mainloop.glib import DBusGMainLoop
from gi.repository import GLib

SCREEN = Path(__file__).resolve().parents[1] / "src/node/screen.py"
SEAT = "/org/freedesktop/login1/seat/seat0"
SESSION = "/org/freedesktop/login1/session/c1"
PROPS = "org.freedesktop.DBus.Properties"


class LoginObject(dbus.service.Object):
    @dbus.service.method(PROPS, in_signature="s", out_signature="a{sv}")
    def GetAll(self, interface):
        return self.properties

    @dbus.service.signal(PROPS, signature="sa{sv}as")
    def PropertiesChanged(self, interface, changes, invalid):
        pass


class UserManager(dbus.service.Object):
    @dbus.service.method(PROPS, in_signature="ss", out_signature="v")
    def Get(self, interface, prop):
        if interface != "org.freedesktop.systemd1.Manager" or prop != "Environment":
            raise dbus.DBusException("Unexpected property")
        return dbus.Array(
            [f"{key}={os.environ[key]}" for key in ("DISPLAY", "XAUTHORITY")],
            signature="s",
        )


class IdleManager(dbus.service.Object):
    @dbus.service.method("org.freedesktop.login1.Manager", in_signature="ssss",
                         out_signature="h")
    def Inhibit(self, what, who, why, mode):
        if (what, mode) != ("idle", "block"):
            raise dbus.DBusException("Unexpected inhibitor")
        reader, writer = os.pipe()
        self.reader = os.fdopen(reader, "rb")
        try:
            return dbus.types.UnixFd(writer)
        finally:
            os.close(writer)


class MutterDisplay(dbus.service.Object):
    @dbus.service.method(PROPS, in_signature="ss", out_signature="v")
    def Get(self, interface, prop):
        if (interface, prop) != ("org.gnome.Mutter.DisplayConfig", "PowerSaveMode"):
            raise dbus.DBusException("Unexpected property")
        return dbus.Int32(self.mode)

    @dbus.service.method(PROPS, in_signature="ssv")
    def Set(self, interface, prop, value):
        self.Get(interface, prop)
        self.mode = value


class PendingPortal(dbus.service.Object):
    @dbus.service.method("org.freedesktop.portal.Inhibit", in_signature="sua{sv}",
                         out_signature="o", sender_keyword="sender")
    def Inhibit(self, window, flags, options, sender):
        if self.inhibit_error:
            raise dbus.DBusException("Unavailable", name=self.inhibit_error)
        self.holds[sender] = flags
        return "/org/freedesktop/portal/desktop/request/" + sender[1:].replace(".", "_") + "/hold"

    @dbus.service.method(
        "org.freedesktop.portal.RemoteDesktop",
        in_signature="a{sv}",
        out_signature="o",
        sender_keyword="sender",
    )
    def CreateSession(self, options, sender):
        self.pending.set()
        client = sender[1:].replace(".", "_")
        return f"/org/freedesktop/portal/desktop/request/{client}/{options['handle_token']}"


class ScreenTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        DBusGMainLoop(set_as_default=True)
        bus = dbus.SessionBus()
        cls.name = dbus.service.BusName(
            "org.freedesktop.login1", bus, do_not_queue=True
        )
        cls.manager_name = dbus.service.BusName(
            "org.freedesktop.systemd1", bus, do_not_queue=True
        )
        cls.portal_name = dbus.service.BusName(
            "org.freedesktop.portal.Desktop", bus, do_not_queue=True
        )
        cls.mutter_name = dbus.service.BusName(
            "org.gnome.Mutter.DisplayConfig", bus, do_not_queue=True
        )
        cls.display = MutterDisplay(bus, "/org/gnome/Mutter/DisplayConfig")
        cls.portal = PendingPortal(bus, "/org/freedesktop/portal/desktop")
        cls.idle = IdleManager(bus, "/org/freedesktop/login1")
        cls.manager = UserManager(bus, "/org/freedesktop/systemd1")
        cls.seat = LoginObject(bus, SEAT)
        cls.session = LoginObject(bus, SESSION)
        loop = GLib.MainLoop()
        threading.Thread(target=loop.run, daemon=True).start()
        cls.addClassCleanup(loop.quit)

    def setUp(self):
        self.portal.holds = {}
        self.portal.inhibit_error = None
        self.idle.reader = None
        self.display.mode = 3
        self.seat.properties = {"ActiveSession": ("c1", dbus.ObjectPath(SESSION))}
        self.session.properties = {
            "Active": True,
            "Type": "x11",
            "Class": "greeter",
            "Seat": ("seat0", dbus.ObjectPath(SEAT)),
            "User": (dbus.UInt32(os.getuid()), dbus.ObjectPath("/")),
        }

    def helper(self, *args, channel=subprocess.PIPE):
        env = dict(
            os.environ, DBUS_SYSTEM_BUS_ADDRESS=os.environ["DBUS_SESSION_BUS_ADDRESS"]
        )
        if "--seat" in args:
            env["XDG_RUNTIME_DIR"] = "/nonexistent"
            env.pop("DISPLAY")
            env.pop("XAUTHORITY")
        proc = subprocess.Popen(
            ["/usr/bin/python3", "-I", "-u", str(SCREEN), *args],
            stdin=channel,
            stdout=channel,
            stderr=subprocess.PIPE,
            env=env,
        )
        self.addCleanup(proc.communicate)
        self.addCleanup(proc.kill)
        return proc

    def clipboard(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        script = SCREEN.read_text() + "\n" + (SCREEN.parent / "screen/clipboard.py").read_text()
        env = dict(os.environ, DBUS_SYSTEM_BUS_ADDRESS=os.environ["DBUS_SESSION_BUS_ADDRESS"],
                   NO_AT_BRIDGE="1")
        proc = subprocess.Popen(["/usr/bin/python3", "-I", "-u", "-c", script, "--clipboard", tmp.name],
                                stdin=subprocess.PIPE, stdout=subprocess.PIPE, env=env, bufsize=0)
        self.addCleanup(proc.communicate)
        self.addCleanup(proc.kill)
        return proc

    def clip_read(self, proc, expected):
        self.assertTrue(select.select([proc.stdout], [], [], 4)[0], f"waiting for kind {expected}")
        kind, size = struct.unpack(">BI", proc.stdout.read(5))
        self.assertEqual(kind, expected)
        return proc.stdout.read(size)

    def test_greeter_does_not_share_a_clipboard(self):
        self.clip_read(self.clipboard(), 12)

    def test_clipboard_transfers_text_and_downloads_only_the_current_offer(self):
        self.session.properties.update(Class="user", LockedHint=False)
        proc = self.clipboard()
        self.clip_read(proc, 11)
        clip = ["xclip", "-selection", "clipboard"]
        text = "Hello 你好".encode()
        proc.stdin.write(struct.pack(">BI", 1, len(text)) + text)
        stamp = self.clip_read(proc, 6)
        reuse = struct.pack(">BI", 13, 4) + stamp
        proc.stdin.write(reuse)
        self.assertEqual(self.clip_read(proc, 6), stamp)
        self.assertEqual(subprocess.check_output([*clip, "-o"], timeout=3), text)
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "test.txt"
            path.write_bytes(text)
            subprocess.run([*clip, "-t", "text/uri-list"], input=path.as_uri().encode(), check=True)
            self.clip_read(proc, 8)
            offer = self.clip_read(proc, 3)
            proc.stdin.write(reuse)
            self.clip_read(proc, 7)
            self.assertEqual(offer[4:], struct.pack(">I", len(text)) + b"test.txt")
            want = struct.pack(">BI", 4, 4) + offer[:4]
            proc.stdin.write(want)
            self.assertEqual(self.clip_read(proc, 5), text)
            path.write_text("changed")
            proc.stdin.write(want)
            self.clip_read(proc, 7)
        subprocess.run(clip, input=b"from X11", check=True)
        self.clip_read(proc, 8)
        self.assertEqual(self.clip_read(proc, 1), b"from X11")
        self.session.properties["LockedHint"] = True
        self.session.PropertiesChanged("org.freedesktop.login1.Session", {"LockedHint": True}, [])
        self.clip_read(proc, 10)
        proc.stdin.write(struct.pack(">BI", 1, len(text)) + text)
        self.clip_read(proc, 7)

    def test_capture_limits_keep_the_source_aspect_ratio(self):
        for flags, source, expected in [
            (1, "3840x2160", (1920, 1080)),
            (5, "3840x2160", (3840, 2160)),
            (13, "3840x2160", (1920, 1080)),
            (17, "3840x2400", (2304, 1440)),
            (25, "4096x2160", (3840, 2024)),
            (25, "1280x720", (1280, 720)),
        ]:
            with self.subTest(flags=flags, source=source):
                # EOF before the transport choice stops capture after the header.
                header = subprocess.check_output(
                    [
                        "xvfb-run", "-a", "-s", f"-screen 0 {source}x24",
                        "/usr/bin/python3", "-I", "-u", str(SCREEN),
                    ],
                    input=f"{flags}\n".encode(),
                    timeout=10,
                )
                self.assertEqual(struct.unpack(">HHB", header)[:2], expected)

    def test_greeter_frame_and_seat_change(self):
        with (
            tempfile.TemporaryDirectory() as root,
            socket.socket(socket.AF_UNIX) as listener,
        ):
            path = root + "/screen"
            listener.bind(path)
            listener.listen()
            listener.settimeout(5)
            node = self.helper("--seat", path)
            with listener.accept()[0] as channel:
                greeter = self.helper("--greeter", channel=channel)
            node.stdin.write(b"1\nR\n")
            node.stdin.flush()
            self.assertTrue(
                select.select([node.stdout], [], [], 5)[0], "No screen header"
            )
            width, height, codec = struct.unpack(">HHB", node.stdout.read(5))
            self.assertGreater(width * height, 0)
            self.assertEqual(codec, 1)
            kind, size = struct.unpack(">BI", node.stdout.read(5))
            self.assertEqual(kind, 1)
            self.assertTrue(node.stdout.read(size).startswith(b"\x00\x00\x00\x01"))
            self.seat.PropertiesChanged(
                "org.freedesktop.login1.Seat",
                {"ActiveSession": ("2", dbus.ObjectPath("/new"))},
                [],
            )
            self.assertEqual(greeter.wait(timeout=5), 0)
            self.assertEqual(node.wait(timeout=5), 0)

    def test_reconnection_uses_the_signed_in_accounts_current_display(self):
        self.session.properties.update(Class="user")
        node = self.helper("--seat", "/unavailable")
        output, error = node.communicate(b"1\n", timeout=5)
        self.assertEqual(node.returncode, 0, error)
        width, height, codec = struct.unpack(">HHB", output)
        self.assertGreater(width * height, 0)
        self.assertEqual(codec, 1)

    def test_inhibit_refusal_keeps_capture_available_without_a_system_hold(self):
        self.portal.inhibit_error = "org.freedesktop.portal.Error.NotAllowed"
        node = self.helper()
        output, error = node.communicate(b"1\n", timeout=5)
        self.assertEqual(node.returncode, 0, error)
        self.assertEqual(len(output), 5)
        self.assertIsNone(self.idle.reader)

    def test_x11_without_portal_holds_logind_fd_until_disconnect(self):
        self.portal.inhibit_error = "org.freedesktop.DBus.Error.UnknownMethod"
        node = self.helper()
        node.stdin.write(b"1\n")
        node.stdin.flush()
        self.assertTrue(select.select([node.stdout], [], [], 5)[0])
        self.assertEqual(len(node.stdout.read(5)), 5)
        with self.idle.reader as reader:
            self.assertFalse(select.select([reader], [], [], 0)[0])
            node.communicate(timeout=5)
            self.assertTrue(select.select([reader], [], [], 2)[0])
            self.assertEqual(reader.read(), b"")

    def test_idle_and_suspend_inhibitors_follow_each_screen_connection(self):
        bus = dbus.SessionBus()
        first, second = self.helper(), self.helper()
        for proc in (first, second):
            proc.stdin.write(b"1\n")
            proc.stdin.flush()
            self.assertTrue(select.select([proc.stdout], [], [], 5)[0])
            self.assertEqual(len(proc.stdout.read(5)), 5)
        a, b = self.portal.holds
        self.assertEqual(self.portal.holds, {a: 12, b: 12})
        self.assertTrue(bus.name_has_owner(a))
        first.kill()
        first.wait(timeout=5)
        self.assertFalse(bus.name_has_owner(a))
        self.assertTrue(bus.name_has_owner(b))
        second.communicate(timeout=5)
        self.assertFalse(bus.name_has_owner(b))

    def test_seat_change_cancels_pending_wayland_portal(self):
        self.session.properties.update(Class="user", Type="wayland")
        self.portal.pending = threading.Event()
        node = self.helper("--seat", "/unavailable")
        node.stdin.write(b"1\nR\n")
        node.stdin.flush()
        self.assertTrue(self.portal.pending.wait(timeout=5))
        self.assertEqual(self.display.mode, 0)
        self.assertEqual(self.portal.holds, {})
        self.seat.PropertiesChanged(
            "org.freedesktop.login1.Seat",
            {"ActiveSession": ("2", dbus.ObjectPath("/new"))},
            [],
        )
        output, error = node.communicate(timeout=5)
        self.assertEqual(output, b"")
        self.assertIn(b"PermissionError", error)

    def test_wayland_greeter_requires_a_different_capture_backend(self):
        self.session.properties.update(Type="wayland")
        greeter = self.helper("--greeter")
        output, error = greeter.communicate(b"1\nR\n", timeout=5)
        self.assertEqual(output, b"")
        self.assertIn(b"PermissionError", error)

    def test_other_account_cannot_be_captured(self):
        self.session.properties.update(
            Class="user", User=(dbus.UInt32(os.getuid() + 1), dbus.ObjectPath("/"))
        )
        node = self.helper("--seat", "/unavailable")
        output, error = node.communicate(b"1\nR\n", timeout=5)
        self.assertEqual(output, b"")
        self.assertIn(b"PermissionError", error)

    def test_greeter_service_rechecks_the_session_before_opening_x11(self):
        self.session.properties.update(Class="user")
        greeter = self.helper("--greeter")
        output, error = greeter.communicate(b"1\nR\n", timeout=5)
        self.assertEqual(output, b"")
        self.assertIn(b"PermissionError", error)


if __name__ == "__main__":
    unittest.main()
