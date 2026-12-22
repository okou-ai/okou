"""Run with dbus-run-session -- xvfb-run -a /usr/bin/python3 -I linux/test_screen.py."""

import ctypes
import importlib.util
import os
import select
import socket
import struct
import subprocess
import tempfile
import threading
import unittest
from pathlib import Path
from types import SimpleNamespace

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


class PortalRequest(dbus.service.Object):
    @dbus.service.signal("org.freedesktop.portal.Request", signature="ua{sv}")
    def Response(self, code, result):
        pass


class PendingPortal(dbus.service.Object):
    @dbus.service.method(PROPS, in_signature="s", out_signature="a{sv}")
    def GetAll(self, interface):
        return {"AvailableCursorModes": dbus.UInt32(self.modes)}

    def request(self, options, sender, response, code=0):
        client = sender[1:].replace(".", "_")
        path = f"/org/freedesktop/portal/desktop/request/{client}/{options['handle_token']}"
        if self.modes is None:
            self.pending.set()
        else:
            GLib.idle_add(PortalRequest(self.connection, path).Response, code, response)
        return path

    @dbus.service.method("org.freedesktop.portal.RemoteDesktop", in_signature="oa{sv}",
                         out_signature="o", sender_keyword="sender")
    def SelectDevices(self, session, options, sender):
        return self.request(options, sender, {})

    @dbus.service.method("org.freedesktop.portal.ScreenCast", in_signature="oa{sv}",
                         out_signature="o", sender_keyword="sender")
    def SelectSources(self, session, options, sender):
        self.selected = options["cursor_mode"]
        return self.request(options, sender, {}, code=1)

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
        return self.request(options, sender, {"session_handle": dbus.ObjectPath("/session")})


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
        self.portal.modes = None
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

    def helper(self, *args, channel=subprocess.PIPE, prefix=""):
        env = dict(
            os.environ, DBUS_SYSTEM_BUS_ADDRESS=os.environ["DBUS_SESSION_BUS_ADDRESS"]
        )
        if "--seat" in args:
            env["XDG_RUNTIME_DIR"] = "/nonexistent"
            env.pop("DISPLAY")
            env.pop("XAUTHORITY")
        script = prefix + (SCREEN.parent / "screen/pipewire.py").read_text() + "\n" + SCREEN.read_text()
        proc = subprocess.Popen(
            ["/usr/bin/python3", "-I", "-u", "-c", script, *args],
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

    def test_display_hotplug_switch_and_input_on_one_stream(self):
        x = ctypes.CDLL("libX11.so.6")
        x.XOpenDisplay.restype = ctypes.c_void_p
        display = ctypes.c_void_p(x.XOpenDisplay(None))
        self.addCleanup(x.XCloseDisplay, display)
        root = x.XDefaultRootWindow(display)
        subprocess.run(["xrandr", "--setmonitor", "left", "640/100x720/120+0+0", "screen"],
                       check=True)
        self.addCleanup(subprocess.run, ["xrandr", "--delmonitor", "left"])
        node = self.helper()

        def command(text):
            node.stdin.write((text + "\n").encode())
            node.stdin.flush()

        def read(kind):
            self.assertTrue(select.select([node.stdout], [], [], 5)[0])
            actual, length = struct.unpack(">BI", node.stdout.read(5))
            self.assertEqual(actual, kind)
            return node.stdout.read(length)

        command("105")  # AVC, 1080p, display switching and video feedback.
        self.assertEqual(struct.unpack(">HHB", node.stdout.read(5)), (640, 720, 1))
        command("V")
        self.assertEqual(struct.unpack_from(">IIIHH", read(4)), (1, 0, 1, 640, 720))
        command("R 1")
        read(1)
        add = ["xrandr", "--setmonitor", "right", "600/100x800/120+640+0", "none"]
        subprocess.run(add, check=True)
        catalog = read(4)
        self.assertEqual(struct.unpack_from(">IIIHH", catalog), (1, 0, 1, 640, 720))
        self.assertEqual(struct.unpack_from(">IHHB", catalog, 25)[:3], (2, 600, 800))
        command("S 2")
        self.assertEqual(struct.unpack_from(">IIIHH", read(4)), (2, 1, 2, 600, 800))
        command("R 1\nG")
        self.assertFalse(select.select([node.stdout], [], [], 0.1)[0])
        command("R 2")
        read(1)
        command("P 0 20 30\nS 2")
        self.assertEqual(struct.unpack_from(">IIIHH", read(4)), (3, 2, 2, 600, 800))
        fields = [ctypes.c_int() for _ in range(5)]
        root_return, child = ctypes.c_ulong(), ctypes.c_ulong()
        x.XQueryPointer(display, root, ctypes.byref(root_return), ctypes.byref(child),
                        *(ctypes.byref(f) for f in fields))
        self.assertEqual((fields[0].value, fields[1].value), (660, 30))
        command("R 3")
        read(1)
        # A click can arrive before the viewer learns that its display disappeared.
        buttons = 4 | 8  # ButtonPressMask | ButtonReleaseMask
        x.XSelectInput(display, root, buttons)
        x.XSync(display, False)
        subprocess.run(["xrandr", "--delmonitor", "right"], check=True)
        command("P 1 80 50\nP 0 80 50")
        self.assertEqual(struct.unpack_from(">IIIHH", read(4)), (4, 2, 0, 0, 0))
        self.assertFalse(x.XCheckWindowEvent(display, root, buttons, (ctypes.c_long * 24)()))
        subprocess.run(add, check=True)
        self.addCleanup(subprocess.run, ["xrandr", "--delmonitor", "right"])
        self.assertEqual(struct.unpack_from(">IHHB", read(4), 25)[0], 3)
        command("S 2")
        self.assertEqual(struct.unpack_from(">IIIHH", read(4)), (5, 3, 0, 0, 0))
        command("S 1")
        self.assertEqual(struct.unpack_from(">IIIHH", read(4)), (6, 4, 1, 640, 720))
        command("R 6")
        read(1)

    def test_v3_grants_one_picture_at_a_time_and_closes_while_waiting(self):
        node = self.helper()
        node.stdin.write(b"1\nV\n")
        node.stdin.flush()
        self.assertTrue(select.select([node.stdout], [], [], 5)[0])
        self.assertEqual(struct.unpack(">HHB", node.stdout.read(5))[2], 1)

        def picture():
            kind, size = struct.unpack(">BI", node.stdout.read(5))
            self.assertTrue(node.stdout.read(size).startswith(b"\x00\x00\x00\x01"))
            self.assertFalse(select.select([node.stdout], [], [], 0.1)[0])
            return kind

        self.assertEqual(picture(), 1)
        node.stdin.write(b"B 1500000\nG\n")
        node.stdin.flush()
        self.assertTrue(select.select([node.stdout], [], [], 5)[0])
        self.assertEqual(picture(), 2)
        output, error = node.communicate(timeout=5)
        self.assertEqual(output, b"")
        self.assertEqual(node.returncode, 0, error)

    def test_controller_gets_cursor_shapes_and_observer_gets_the_pointer_in_video(self):
        node = self.helper()
        node.stdin.write(b"1\nV\n")
        node.stdin.flush()
        width, height, _ = struct.unpack(">HHB", node.stdout.read(5))
        frames = bytearray()
        shapes = []

        def capture(count):
            while count:
                kind, size = struct.unpack(">BI", node.stdout.read(5))
                payload = node.stdout.read(size)
                if kind == 3:
                    self.assertTrue(payload[2:].startswith(b"\x89PNG\r\n\x1a\n"))
                    w, h = struct.unpack_from(">II", payload, 18)
                    self.assertLess(payload[0], w)
                    self.assertLess(payload[1], h)
                    shapes.append(payload)
                else:
                    frames.extend(payload)
                    node.stdin.write(b"G\n")
                    node.stdin.flush()
                    count -= 1

        capture(3)
        self.assertEqual(shapes, [])
        node.stdin.write(b"C 1\n")
        node.stdin.flush()
        capture(12)
        self.assertEqual(len(shapes), 1)

        # Change shape without moving the mouse. Keep the display open while
        # the server owns the cursor, then restore the original root pointer.
        x = ctypes.CDLL("libX11.so.6")
        x.XOpenDisplay.restype = ctypes.c_void_p
        display = ctypes.c_void_p(x.XOpenDisplay(None))
        root = x.XDefaultRootWindow(display)
        try:
            x.XDefineCursor(display, root, x.XCreateFontCursor(display, 152))  # XC_xterm
            x.XSync(display, 0)
            capture(12)
            self.assertEqual(len(shapes), 2)
            self.assertNotEqual(shapes[0], shapes[1])
            node.stdin.write(b"C 0\n")
            node.stdin.flush()
            capture(12)
            self.assertEqual(len(shapes), 2)
            node.stdin.write(b"C 1\n")
            node.stdin.flush()
            capture(12)
            self.assertEqual(len(shapes), 3)
            self.assertEqual(shapes[2], shapes[1])
        finally:
            x.XUndefineCursor(display, root)
            x.XCloseDisplay(display)

        # Inspect the decoded Xvfb desktop, including the original embedded
        # cursor, to catch double pointers and missing observer feedback.
        pixels = subprocess.check_output([
            "ffmpeg", "-loglevel", "error", "-f", "h264", "-i", "-",
            "-vf", r"select=eq(mod(n\,12)\,2),scale=out_range=full", "-fps_mode", "passthrough",
            "-pix_fmt", "gray", "-f", "rawvideo", "-",
        ], input=frames, timeout=10)
        size = width * height
        for index, visible in enumerate([True, False, False, True, False]):
            self.assertEqual(max(pixels[index * size:(index + 1) * size]) > 128, visible)

    def test_x11_without_xfixes_still_hides_embedded_pointer_during_control(self):
        hide_xfixes = (
            "import ctypes as _c\n"
            "_orig_cdll = _c.CDLL\n"
            "def _no_xfixes(name, *a, **kw):\n"
            "    if name == 'libXfixes.so.3':\n"
            "        raise OSError('missing libXfixes')\n"
            "    return _orig_cdll(name, *a, **kw)\n"
            "_c.CDLL = _no_xfixes\n"
        )
        node = self.helper(prefix=hide_xfixes)
        node.stdin.write(b"1\nV\n")
        node.stdin.flush()
        width, height, codec = struct.unpack(">HHB", node.stdout.read(5))
        self.assertEqual(codec, 1)
        frames = bytearray()
        shapes = []

        def capture(count):
            while count:
                kind, size = struct.unpack(">BI", node.stdout.read(5))
                payload = node.stdout.read(size)
                if kind == 3:
                    shapes.append(payload)
                else:
                    frames.extend(payload)
                    node.stdin.write(b"G\n")
                    node.stdin.flush()
                    count -= 1

        capture(3)
        node.stdin.write(b"C 1\n")
        node.stdin.flush()
        capture(12)
        node.stdin.write(b"C 0\n")
        node.stdin.flush()
        capture(12)
        self.assertEqual(shapes, [])

        pixels = subprocess.check_output([
            "ffmpeg", "-loglevel", "error", "-f", "h264", "-i", "-",
            "-vf", r"select=eq(mod(n\,12)\,2),scale=out_range=full", "-fps_mode", "passthrough",
            "-pix_fmt", "gray", "-f", "rawvideo", "-",
        ], input=frames, timeout=10)
        size = width * height
        for index, visible in enumerate([True, False, True]):
            self.assertEqual(max(pixels[index * size:(index + 1) * size]) > 128, visible)

    def screen_module(self):
        script = (SCREEN.parent / "screen/pipewire.py").read_text() + "\n" + SCREEN.read_text()
        with tempfile.TemporaryDirectory() as tmp:
            mod_path = Path(tmp) / "okou_screen.py"
            mod_path.write_text(script)
            spec = importlib.util.spec_from_file_location("okou_screen", mod_path)
            mod = importlib.util.module_from_spec(spec)
            spec.loader.exec_module(mod)
        mod.Gst.init(None)
        return mod

    def test_wayland_stops_input_when_the_portal_mapping_is_stale(self):
        mod = self.screen_module()

        class PortalSource(mod.Portal):
            def __init__(self):
                self.monitors = [mod.Monitor(51, False, 640, 360)]
                self.cursor = None
                self.events = []

            def open(self, monitor):
                self.stream = monitor.source
                self.size = monitor.width, monitor.height
                self.source = "appsrc name=capture is-live=true format=time"

            def close(self):
                pass

            def notify(self, method, signature, *args):
                self.events.append((method, *args))

        def click(screen, width, height):
            source = screen.pipe.get_by_name("capture")
            negotiated = threading.Event()
            source.get_static_pad("src").connect("notify::caps", lambda *_: negotiated.set())
            source.set_property("caps", mod.Gst.Caps.from_string(
                f"video/x-raw,format=BGRx,width={width},height={height},framerate=60/1"))
            self.assertTrue(negotiated.wait(2))
            screen.command(b"P 1 480 180")
            screen.command(b"P 0 480 180")

        # A monitor can rotate before selection, or resize while it is being captured.
        for initial, stale in [(None, (720, 1280)), ((1280, 720), (960, 540))]:
            with self.subTest(initial=initial, stale=stale):
                portal = PortalSource()
                closed = threading.Event()
                screen = mod.Screen(portal, 41, SimpleNamespace(quit=closed.set))
                self.addCleanup(screen.stop)
                screen.command(b"R 1")
                if initial:
                    # Physical pixels can differ from the portal's logical coordinates.
                    click(screen, *initial)
                    self.assertEqual(portal.events[0], ("PointerMotionAbsolute", 51, 480, 180))
                    self.assertIn(("PointerButton", 272, 1), portal.events)
                    portal.events.clear()
                click(screen, *stale)
                self.assertEqual(portal.events, [])
                self.assertTrue(closed.wait(2))

    def test_pipewire_separates_cursor_for_controllers_and_composites_for_observers(self):
        mod = self.screen_module()

        fixed_pod = mod.pod(
            0x40003, 4,
            (0x20001, 3, mod.BGRX),
            (0x20003, 10, 1280, 720),
        )
        fixed_buf = ctypes.create_string_buffer(fixed_pod)
        self.assertEqual(mod.video_format(ctypes.addressof(fixed_buf)), ("BGRx", 1280, 720))

        choice_pod = mod.pod(
            0x40003, 4,
            (0x20001, 19, 3, 0, 4, 3, mod.RGBA, mod.RGBA),
            (0x20003, 10, 64, 64),
        )
        choice_buf = ctypes.create_string_buffer(choice_pod)
        self.assertEqual(mod.video_format(ctypes.addressof(choice_buf)), ("RGBA", 64, 64))

        r_fd, w_fd = os.pipe()
        reader = os.fdopen(r_fd, "rb", 0)
        writer = os.fdopen(w_fd, "wb", 0)
        self.addCleanup(reader.close)
        self.addCleanup(writer.close)
        mod.sys = type("S", (), {"stdout": type("O", (), {"buffer": writer})()})()

        pw = object.__new__(mod.PipeWire)
        pw.enabled = False
        pw.w = 64
        pw.h = 64
        pw.frame = pw.shape = pw.sent = pw.position = None
        pipe = mod.pipeline(mod.PipeWire.source, 64, 64)
        grants = mod.SimpleQueue()
        mod.send_frames(pipe, pw, grants)
        pw.src = pipe.get_by_name("capture")
        pw.overlay = pipe.get_by_name("pointer")
        pw.src.set_property("caps", mod.Gst.Caps.from_string(
            "video/x-raw,format=BGRx,width=64,height=64,framerate=60/1"))
        self.assertNotEqual(pipe.set_state(mod.Gst.State.PLAYING), mod.Gst.StateChangeReturn.FAILURE)
        self.addCleanup(pipe.set_state, mod.Gst.State.NULL)

        frames = bytearray()
        shapes = []

        def read_exact(n):
            out = bytearray()
            while len(out) < n:
                self.assertTrue(select.select([reader], [], [], 5)[0], "timed out waiting for frame")
                chunk = reader.read(n - len(out))
                self.assertTrue(chunk, "unexpected EOF")
                out.extend(chunk)
            return bytes(out)

        def read_video_frame():
            while True:
                kind, size = struct.unpack(">BI", read_exact(5))
                payload = read_exact(size)
                if kind == 3:
                    self.assertTrue(payload[2:].startswith(b"\x89PNG\r\n\x1a\n"))
                    shapes.append(payload)
                else:
                    frames.extend(payload)
                    grants.put(True)
                    return

        def make_cursor(ident, x, y, hx, hy, rgba_bytes=None):
            header = struct.pack("IIiiiiI", ident, 0, x, y, hx, hy, 28 if rgba_bytes else 0)
            if not rgba_bytes:
                return header
            bitmap = struct.pack("IIIiI", mod.BGRA, 8, 8, 32, 20) + rgba_bytes
            return header + bitmap

        def feed(frame_bytes, cursor_bytes, chunk_size, chunk_flags=0, data_type=2):
            frame_c = ctypes.create_string_buffer(frame_bytes)
            cursor_c = ctypes.create_string_buffer(cursor_bytes)
            chunk = mod.Chunk(offset=0, size=chunk_size, stride=64 * 4, flags=chunk_flags)
            data = mod.Data(
                type=data_type, flags=0, fd=-1, mapoffset=0, maxsize=len(frame_bytes),
                data=ctypes.addressof(frame_c), chunk=ctypes.pointer(chunk),
            )
            meta = mod.Meta(type=mod.CURSOR, size=len(cursor_bytes), data=ctypes.addressof(cursor_c))
            buf = mod.Buffer(n_metas=1, n_datas=1, metas=ctypes.pointer(meta), datas=ctypes.pointer(data))
            pw.receive(buf)

        black = bytes(64 * 64 * 4)
        white_square = bytes([255, 255, 255, 255] * 64)
        half_square = bytes([255, 255, 255, 255] * 32 + [0, 0, 0, 0] * 32)

        # Observer receives composited pointer on initial video frame.
        feed(black, make_cursor(1, 20, 20, 3, 1, white_square), len(black))
        read_video_frame()
        self.assertEqual(shapes, [])

        # Observer receives pointer motion even when chunk sets SPA_CHUNK_FLAG_EMPTY with non-zero size.
        feed(black, make_cursor(1, 40, 40, 0, 0), len(black), chunk_flags=2)
        read_video_frame()
        self.assertEqual(shapes, [])

        # Controller separates pointer from video and receives the current shape and hotspot.
        pw.enabled = True
        pw.sent = None
        pw.draw()
        read_video_frame()
        self.assertEqual(len(shapes), 1)
        self.assertEqual((shapes[0][0], shapes[0][1]), (3, 1))

        # Controller receives a shape update carried on an SPA_CHUNK_FLAG_EMPTY buffer.
        feed(black, make_cursor(2, 40, 40, 1, 2, half_square), len(black), chunk_flags=2)
        read_video_frame()
        self.assertEqual(len(shapes), 2)
        self.assertEqual((shapes[1][0], shapes[1][1]), (1, 2))
        self.assertNotEqual(shapes[0], shapes[1])

        # Controller position-only move does not push a frame, then observer sees the moved pointer.
        feed(black, make_cursor(2, 50, 50, 0, 0), len(black), chunk_flags=2)
        pw.enabled = False
        pw.sent = None
        pw.draw()
        read_video_frame()
        self.assertEqual(len(shapes), 2)

        # A new source can supply mapped RGB through SPA_DATA_MemPtr instead of MemFd.
        feed(b"\xff" * len(black), make_cursor(0, 0, 0, 0, 0), len(black), data_type=1)
        read_video_frame()

        pixels = subprocess.check_output([
            "ffmpeg", "-loglevel", "error", "-f", "h264", "-i", "-",
            "-vf", "scale=out_range=full", "-fps_mode", "passthrough",
            "-pix_fmt", "gray", "-f", "rawvideo", "-",
        ], input=bytes(frames), timeout=10)
        self.assertEqual(len(pixels), 6 * 64 * 64)

        def peak(frame_index, x0, y0, x1, y1):
            base = frame_index * 64 * 64
            return max(pixels[base + y * 64 + x] for y in range(y0, y1) for x in range(x0, x1))

        # Frame 0: observer pointer at (17..25, 19..27).
        self.assertGreater(peak(0, 16, 18, 26, 28), 128)
        self.assertLessEqual(peak(0, 36, 38, 46, 48), 128)
        # Frame 1: observer pointer moved to (37..45, 39..47) via SPA_CHUNK_FLAG_EMPTY.
        self.assertLessEqual(peak(1, 16, 18, 26, 28), 128)
        self.assertGreater(peak(1, 36, 38, 46, 48), 128)
        # Frames 2 and 3: controller video has no embedded pointer.
        self.assertLessEqual(peak(2, 0, 0, 64, 64), 128)
        self.assertLessEqual(peak(3, 0, 0, 64, 64), 128)
        # Frame 4: observer pointer restored at (49..57, 48..56).
        self.assertGreater(peak(4, 48, 47, 58, 57), 128)
        self.assertGreater(min(pixels[5 * 64 * 64:]), 128)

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

    def test_display_extension_works_with_a_separately_installed_login_helper(self):
        with tempfile.TemporaryDirectory() as root, socket.socket(socket.AF_UNIX) as listener:
            path = root + "/screen"
            listener.bind(path)
            listener.listen()
            listener.settimeout(5)
            node = self.helper("--seat", path)
            node.stdin.write(b"41\nV\n")
            node.stdin.flush()
            with listener.accept()[0] as channel:
                channel.settimeout(5)
                self.assertEqual(channel.recv(2, socket.MSG_WAITALL), b"9\n")
                header = struct.pack(">HHB", 640, 480, 1)
                channel.sendall(header)
                self.assertEqual(node.stdout.read(5), header)
                self.assertEqual(node.stdout.read(5), struct.pack(">BI", 4, 25))
                self.assertEqual(node.stdout.read(25), struct.pack(">IIIHHIHHB",
                                 1, 0, 1, 640, 480, 1, 640, 480, 1))
                node.stdin.write(b"R 1\n")
                node.stdin.flush()
                self.assertEqual(channel.recv(2, socket.MSG_WAITALL), b"V\n")
            self.assertEqual(node.wait(timeout=5), 0)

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
            node.stdin.write(b"1\nV\n")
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

    def test_wayland_prefers_cursor_metadata_and_respects_portal_refusal(self):
        self.session.properties.update(Class="user", Type="wayland")
        for modes, expected in [(7, 4), (3, 2)]:
            with self.subTest(modes=modes):
                self.portal.modes = modes
                self.portal.selected = None
                node = self.helper("--seat", "/unavailable")
                output, error = node.communicate(b"1\nV\n", timeout=5)
                self.assertEqual(output, b"")
                self.assertIn(b"Remote desktop request declined", error)
                self.assertEqual(self.portal.selected, expected)

    def test_seat_change_cancels_pending_wayland_portal(self):
        self.session.properties.update(Class="user", Type="wayland")
        self.portal.pending = threading.Event()
        node = self.helper("--seat", "/unavailable")
        node.stdin.write(b"1\nV\n")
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
        output, error = greeter.communicate(b"1\nV\n", timeout=5)
        self.assertEqual(output, b"")
        self.assertIn(b"PermissionError", error)

    def test_other_account_cannot_be_captured(self):
        self.session.properties.update(
            Class="user", User=(dbus.UInt32(os.getuid() + 1), dbus.ObjectPath("/"))
        )
        node = self.helper("--seat", "/unavailable")
        output, error = node.communicate(b"1\nV\n", timeout=5)
        self.assertEqual(output, b"")
        self.assertIn(b"PermissionError", error)

    def test_greeter_service_rechecks_the_session_before_opening_x11(self):
        self.session.properties.update(Class="user")
        greeter = self.helper("--greeter")
        output, error = greeter.communicate(b"1\nV\n", timeout=5)
        self.assertEqual(output, b"")
        self.assertIn(b"PermissionError", error)


if __name__ == "__main__":
    unittest.main()
