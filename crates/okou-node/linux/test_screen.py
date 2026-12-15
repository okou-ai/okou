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


class PendingPortal(dbus.service.Object):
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
        cls.portal = PendingPortal(bus, "/org/freedesktop/portal/desktop")
        cls.manager = UserManager(bus, "/org/freedesktop/systemd1")
        cls.seat = LoginObject(bus, SEAT)
        cls.session = LoginObject(bus, SESSION)
        loop = GLib.MainLoop()
        threading.Thread(target=loop.run, daemon=True).start()
        cls.addClassCleanup(loop.quit)

    def setUp(self):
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

    def test_capture_limits_keep_the_source_aspect_ratio(self):
        for flags, source, expected in [
            (0, "3840x2160", (1920, 1080)),
            (5, "3840x2160", (3840, 2160)),
            (13, "3840x2160", (1920, 1080)),
            (16, "3840x2400", (2304, 1440)),
            (24, "4096x2160", (3840, 2024)),
            (24, "1280x720", (1280, 720)),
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
            node.stdin.write(b"0\nR\n")
            node.stdin.flush()
            self.assertTrue(
                select.select([node.stdout], [], [], 5)[0], "No screen header"
            )
            width, height, codec = struct.unpack(">HHB", node.stdout.read(5))
            self.assertGreater(width * height, 0)
            self.assertEqual(codec, 3)
            kind, size = struct.unpack(">BI", node.stdout.read(5))
            self.assertEqual(kind, 1)
            self.assertTrue(node.stdout.read(size).startswith(b"\xff\xd8"))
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
        output, error = node.communicate(b"0\n", timeout=5)
        self.assertEqual(node.returncode, 0, error)
        width, height, codec = struct.unpack(">HHB", output)
        self.assertGreater(width * height, 0)
        self.assertEqual(codec, 3)

    def test_seat_change_cancels_pending_wayland_portal(self):
        self.session.properties.update(Class="user", Type="wayland")
        self.portal.pending = threading.Event()
        node = self.helper("--seat", "/unavailable")
        self.assertTrue(self.portal.pending.wait(timeout=5))
        self.seat.PropertiesChanged(
            "org.freedesktop.login1.Seat",
            {"ActiveSession": ("2", dbus.ObjectPath("/new"))},
            [],
        )
        output, error = node.communicate(b"0\nR\n", timeout=5)
        self.assertEqual(output, b"")
        self.assertIn(b"PermissionError", error)

    def test_wayland_greeter_requires_a_different_capture_backend(self):
        self.session.properties.update(Type="wayland")
        greeter = self.helper("--greeter")
        output, error = greeter.communicate(b"0\nR\n", timeout=5)
        self.assertEqual(output, b"")
        self.assertIn(b"PermissionError", error)

    def test_other_account_cannot_be_captured(self):
        self.session.properties.update(
            Class="user", User=(dbus.UInt32(os.getuid() + 1), dbus.ObjectPath("/"))
        )
        node = self.helper("--seat", "/unavailable")
        output, error = node.communicate(b"0\nR\n", timeout=5)
        self.assertEqual(output, b"")
        self.assertIn(b"PermissionError", error)

    def test_greeter_service_rechecks_the_session_before_opening_x11(self):
        self.session.properties.update(Class="user")
        greeter = self.helper("--greeter")
        output, error = greeter.communicate(b"0\nR\n", timeout=5)
        self.assertEqual(output, b"")
        self.assertIn(b"PermissionError", error)


if __name__ == "__main__":
    unittest.main()
