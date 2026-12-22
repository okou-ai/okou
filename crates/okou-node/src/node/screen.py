"""Linux screen helper, embedded in okou-node. Only the parent owns the tunnel."""
import ctypes
import json
import os
import secrets
import select
import socket
import struct
import subprocess
import sys
import threading
from typing import NamedTuple
from queue import SimpleQueue

import gi

gi.require_version("Gst", "1.0")
from gi.repository import Gio, GLib, Gst

try:
    gi.require_version("GdkPixbuf", "2.0")
    from gi.repository import GdkPixbuf
except (ImportError, ValueError):
    # Minimal desktop installations still support the default browser arrow.
    GdkPixbuf = None

BUS = "org.freedesktop.portal.Desktop"
PATH = "/org/freedesktop/portal/desktop"
REMOTE = "org.freedesktop.portal.RemoteDesktop"
CAST = "org.freedesktop.portal.ScreenCast"


def wake_mutter(bus):
    # Wayland has no portable wake request. Mutter reserves -1 for unsupported outputs.
    name = "org.gnome.Mutter.DisplayConfig"
    path = "/org/gnome/Mutter/DisplayConfig"
    props = "org.freedesktop.DBus.Properties"
    try:
        mode = bus.call_sync(name, path, props, "Get",
                             GLib.Variant("(ss)", (name, "PowerSaveMode")), None,
                             Gio.DBusCallFlags.NO_AUTO_START, 1000, None)
        if mode.unpack()[0] in (1, 2, 3):
            bus.call_sync(name, path, props, "Set", GLib.Variant(
                "(ssv)", (name, "PowerSaveMode", GLib.Variant("i", 0))),
                None, Gio.DBusCallFlags.NO_AUTO_START, 1000, None)
    except GLib.Error:
        # Other compositors and read-only configurations can still share a screen.
        pass


def inhibit_sleep():
    # One helper per stream. Losing its D-Bus connection or logind fd ends
    # the inhibition even when the helper is killed.
    reason = "Okou Remote Desktop"
    bus = None
    try:
        bus = Gio.bus_get_sync(Gio.BusType.SESSION)
        options = {"reason": GLib.Variant("s", reason)}
        suspend, idle = 4, 8
        bus.call_sync(BUS, PATH, "org.freedesktop.portal.Inhibit", "Inhibit",
                      GLib.Variant("(sua{sv})", ("", suspend | idle, options)), None,
                      Gio.DBusCallFlags.NONE, 1500, None)
        return bus
    except GLib.Error as error:
        # Only use logind when the portal is absent, never after a refusal.
        missing = (Gio.DBusError.SERVICE_UNKNOWN, Gio.DBusError.UNKNOWN_METHOD,
                   Gio.DBusError.UNKNOWN_INTERFACE, Gio.DBusError.UNKNOWN_OBJECT)
        if bus is not None and not any(error.matches(Gio.dbus_error_quark(), code) for code in missing):
            return None

    # Minimal X11 sessions and GDM may only have a system bus.
    try:
        system = Gio.bus_get_sync(Gio.BusType.SYSTEM)
        _, fds = system.call_with_unix_fd_list_sync(
            "org.freedesktop.login1", "/org/freedesktop/login1",
            "org.freedesktop.login1.Manager", "Inhibit",
            GLib.Variant("(ssss)", ("idle", "Okou", reason, "block")),
            GLib.VariantType.new("(h)"), Gio.DBusCallFlags.NONE, 1500, None, None)
        return fds
    except GLib.Error:
        return None


# The portal request sequence follows AFK-surf/monoid's linux-portal.py.
# MIT License
#
# Copyright (c) 2026 still.fail contributors
#
# Permission is hereby granted, free of charge, to any person obtaining a copy
# of this software and associated documentation files (the "Software"), to deal
# in the Software without restriction, including without limitation the rights
# to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
# copies of the Software, and to permit persons to whom the Software is
# furnished to do so, subject to the following conditions:
#
# The above copyright notice and this permission notice shall be included in all
# copies or substantial portions of the Software.
#
# THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
# IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
# FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
# AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
# LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
# OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
# SOFTWARE.
class Monitor(NamedTuple):
    source: int
    primary: bool
    width: int
    height: int
    x: int = 0
    y: int = 0


class Portal:
    def __init__(self, loop, multiple):
        self.cursor = None
        self.loop = loop
        self.bus = Gio.bus_get_sync(Gio.BusType.SESSION)
        wake_mutter(self.bus)
        session = GLib.Variant("s", "okou_" + secrets.token_hex(8))
        result = self.request(REMOTE, "CreateSession", session_handle_token=session)
        self.session = result["session_handle"]
        self.request(REMOTE, "SelectDevices", self.session, types=GLib.Variant("u", 3))
        properties = self.bus.call_sync(
            BUS, PATH, "org.freedesktop.DBus.Properties", "GetAll",
            GLib.Variant("(s)", (CAST,)), None, Gio.DBusCallFlags.NONE, 3000, None).unpack()[0]
        # The portal fixes the mode at consent. Only request metadata when
        # we can also composite it for observers without a second grant.
        self.separate = (properties.get("AvailableCursorModes", 0) & 4 and GdkPixbuf
                    and Gst.version() >= (1, 20, 0, 0) and Gst.ElementFactory.find("gdkpixbufoverlay")
                    and "PipeWire" in globals())
        self.request(CAST, "SelectSources", self.session, types=GLib.Variant("u", 1),
                     multiple=GLib.Variant("b", multiple),
                     cursor_mode=GLib.Variant("u", 4 if self.separate else 2))
        grant = self.request(REMOTE, "Start", self.session, "")
        if grant.get("devices", 0) & 3 != 3:
            raise PermissionError("Keyboard and pointer access are required")
        # Never enumerate the compositor outside the user's portal grant.
        self.monitors = [Monitor(node, False, *props["size"]) for node, props in grant["streams"]]
        self.bus.signal_subscribe(BUS, "org.freedesktop.portal.Session", "Closed", self.session,
                                  None, Gio.DBusSignalFlags.NONE, lambda *_: loop.quit())

    def open(self, monitor):
        self.stream = monitor.source
        self.size = monitor.width, monitor.height  # NotifyPointerMotionAbsolute uses logical coordinates.
        handle, fds = self.bus.call_with_unix_fd_list_sync(
            BUS, PATH, CAST, "OpenPipeWireRemote", GLib.Variant("(oa{sv})", (self.session, {})),
            GLib.VariantType.new("(h)"), Gio.DBusCallFlags.NONE, 10000, None, None)
        self.fd = fds.get(handle.unpack()[0])
        if self.separate:
            self.cursor = PipeWire(self.fd, self.stream, self.loop)
            self.source = self.cursor.source
        else:
            self.source = f"pipewiresrc name=capture fd={self.fd} path={self.stream}"

    def close(self):
        if self.cursor:
            self.cursor.stop()
            self.cursor = None
        else:
            os.close(self.fd)

    def request(self, interface, method, *args, **options):
        token = "okou_" + secrets.token_hex(8)
        options["handle_token"] = GLib.Variant("s", token)
        sender = self.bus.get_unique_name().lstrip(":").replace(".", "_")
        path = f"{PATH}/request/{sender}/{token}"
        responses = []

        def receive(_bus, _sender, _path, _iface, _signal, result, *_):
            responses.append(result.unpack())
            self.loop.quit()

        subscription = self.bus.signal_subscribe(
            BUS, "org.freedesktop.portal.Request", "Response", path, None,
            Gio.DBusSignalFlags.NONE, receive)
        try:
            signature = ["(a{sv})", "(oa{sv})", "(osa{sv})"][len(args)]
            reply = self.bus.call_sync(BUS, PATH, interface, method,
                                       GLib.Variant(signature, (*args, options)), None,
                                       Gio.DBusCallFlags.NONE, 10000, None)
            if reply.unpack() != (path,):
                raise RuntimeError("Unexpected portal request handle")
            # A seat change must interrupt consent as well as streaming.
            self.loop.run()
            if not responses:
                raise PermissionError("Session changed during portal setup")
            code, result = responses.pop()
            if code:
                raise PermissionError("Remote desktop request declined")
            return result
        finally:
            self.bus.signal_unsubscribe(subscription)

    def notify(self, method, signature, *args):
        params = GLib.Variant("(oa{sv}" + signature + ")", (self.session, {}, *args))
        self.bus.call(BUS, PATH, REMOTE, "Notify" + method, params, None,
                      Gio.DBusCallFlags.NONE, 3000, None, None)

    def key(self, symbol, down):
        self.notify("KeyboardKeysym", "iu", symbol, int(down))

    def move(self, x, y):
        self.notify("PointerMotionAbsolute", "udd", self.stream, x, y)

    def button(self, number, down):
        if number <= 3:
            self.notify("PointerButton", "iu", (272, 274, 273)[number - 1], int(down))
        elif down:
            self.notify("PointerAxisDiscrete", "ui", int(number >= 6), -1 if number % 2 == 0 else 1)


class CursorImage(ctypes.Structure):
    # XFixesCursorImage uses unsigned long even for 32-bit ARGB pixels.
    _fields_ = [("x", ctypes.c_short), ("y", ctypes.c_short),
                ("width", ctypes.c_ushort), ("height", ctypes.c_ushort),
                ("xhot", ctypes.c_ushort), ("yhot", ctypes.c_ushort),
                ("serial", ctypes.c_ulong), ("pixels", ctypes.POINTER(ctypes.c_ulong))]


def cursor_packet(image, xhot, yhot):
    if image is None or not (0 <= xhot < image.get_width() <= 128
                             and 0 <= yhot < image.get_height() <= 128):
        return b"\0"
    try:
        ok, png = image.save_to_bufferv("png", [], [])
    except GLib.Error:
        return b"\0"
    if not ok or len(png) > 65534:
        return b"\0"
    return bytes((xhot, yhot)) + png


def cursor_pixbuf(rgba, width, height):
    return GdkPixbuf.Pixbuf.new_from_bytes(
        GLib.Bytes.new(rgba), GdkPixbuf.Colorspace.RGB, True, 8, width, height, width * 4)


class XCursor:
    def __init__(self, desktop, fixes=None, event=0):
        self.enabled = False
        self.desktop = desktop
        self.fixes = fixes
        self.event = event
        self.initial = False
        self.event_buffer = (ctypes.c_long * 24)()  # XEvent
        if fixes is not None:
            fixes.XFixesGetCursorImage.restype = ctypes.POINTER(CursorImage)
            desktop.x.XDefaultRootWindow.restype = ctypes.c_ulong
            self.root = ctypes.c_ulong(desktop.x.XDefaultRootWindow(desktop.d))

    def control(self, pipe, enabled):
        if self.fixes is not None:
            mask = int(enabled and GdkPixbuf is not None)  # XFixesDisplayCursorNotifyMask
            self.fixes.XFixesSelectCursorInput(self.desktop.d, self.root, mask)
            self.desktop.x.XFlush(self.desktop.d)
        self.initial = enabled
        self.enabled = enabled
        pipe.get_by_name("capture").set_property("show-pointer", not enabled)

    def changed(self):
        # Drain shape notifications, never fetch pixels just because the mouse moved.
        display = self.desktop.d
        if not GdkPixbuf or self.fixes is None:
            return None
        dirty = self.initial
        self.initial = False
        while self.desktop.x.XCheckTypedEvent(display, self.event, self.event_buffer):
            dirty = True
        if not dirty:
            return None
        ptr = self.fixes.XFixesGetCursorImage(display)
        if not ptr:
            return b"\0"
        try:
            image = ptr.contents
            w, h = image.width, image.height
            if not (0 < w <= 128 and 0 < h <= 128):
                return b"\0"
            rgba = bytearray()
            for pixel in image.pixels[:w * h]:
                # XRender stores premultiplied ARGB. PNG uses straight alpha.
                a = pixel >> 24 & 255
                if a:
                    rgba.extend(min(255, (pixel >> shift & 255) * 255 // a) for shift in (16, 8, 0))
                    rgba.append(a)
                else:
                    rgba.extend(b"\0" * 4)
            if not any(rgba[3::4]):
                return b"\0"
            return cursor_packet(cursor_pixbuf(rgba, w, h), image.xhot, image.yhot)
        finally:
            self.desktop.x.XFree(ptr)


class XRRMonitorInfo(ctypes.Structure):
    _fields_ = [("name", ctypes.c_ulong), ("primary", ctypes.c_int),
                ("automatic", ctypes.c_int), ("noutput", ctypes.c_int),
                ("x", ctypes.c_int), ("y", ctypes.c_int),
                ("width", ctypes.c_int), ("height", ctypes.c_int),
                ("mwidth", ctypes.c_int), ("mheight", ctypes.c_int),
                ("outputs", ctypes.POINTER(ctypes.c_ulong))]


class X11:

    def __init__(self):
        self.x = ctypes.CDLL("libX11.so.6")
        self.test = ctypes.CDLL("libXtst.so.6")
        self.x.XInitThreads()
        self.x.XOpenDisplay.restype = ctypes.c_void_p
        self.d = ctypes.c_void_p(self.x.XOpenDisplay(None))
        if not self.d:
            raise RuntimeError("Cannot open X display")
        self.screen = self.x.XDefaultScreen(self.d)
        self.root_size = self.x.XDisplayWidth(self.d, self.screen), self.x.XDisplayHeight(self.d, self.screen)
        self.x.XKeysymToKeycode.restype = ctypes.c_ubyte
        self.wake_display()
        fixes = None
        event = 0
        try:
            candidate = ctypes.CDLL("libXfixes.so.3")
        except OSError:
            candidate = None
        if candidate is not None:
            base, error = ctypes.c_int(), ctypes.c_int()
            if candidate.XFixesQueryExtension(self.d, ctypes.byref(base), ctypes.byref(error)):
                fixes, event = candidate, base.value + 1  # XFixesCursorNotify
        self.cursor = XCursor(self, fixes, event)

    def watch_monitors(self):
        try:
            rr = ctypes.CDLL("libXrandr.so.2")
        except OSError:
            return False
        major, minor = ctypes.c_int(), ctypes.c_int()
        if not rr.XRRQueryVersion(self.d, ctypes.byref(major), ctypes.byref(minor)) or (
                major.value, minor.value) < (1, 5):
            return False
        self.rr = rr
        self.x.XDefaultRootWindow.restype = ctypes.c_ulong
        self.root = ctypes.c_ulong(self.x.XDefaultRootWindow(self.d))
        rr.XRRGetMonitors.restype = ctypes.POINTER(XRRMonitorInfo)
        # Consume RandR changes before applying more input, even if Xlib
        # has already buffered the event while reading cursor shapes.
        base, error = ctypes.c_int(), ctypes.c_int()
        rr.XRRQueryExtension(self.d, ctypes.byref(base), ctypes.byref(error))
        self.event = base.value
        rr.XRRSelectInput(self.d, self.root, 1 | 2 | 4 | 64)
        return True

    def changed(self):
        event = (ctypes.c_long * 24)()
        changed = False
        for kind in (self.event, self.event + 1):
            while self.x.XCheckTypedEvent(self.d, kind, event):
                changed = True
        return changed

    def monitors(self):
        count = ctypes.c_int()
        items = self.rr.XRRGetMonitors(self.d, self.root, True, ctypes.byref(count))
        result = {}
        if items:
            try:
                for m in items[:count.value]:
                    bounds = (m.width, m.height, m.x, m.y)
                    if m.width and m.height and (bounds not in result or m.primary):
                        result[bounds] = Monitor(m.name, bool(m.primary), *bounds)
            finally:
                self.rr.XRRFreeMonitors(items)
        return list(result.values())

    def open(self, monitor):
        self.size = monitor.width, monitor.height
        self.origin = monitor.x, monitor.y
        crop = (f"startx={monitor.x} starty={monitor.y} "
                f"endx={monitor.x + monitor.width - 1} endy={monitor.y + monitor.height - 1}")
        self.source = (f"ximagesrc name=capture {crop} use-damage=true show-pointer=true "
                       "! video/x-raw,framerate=60/1")

    def wake_display(self):
        self.x.XResetScreenSaver(self.d)
        event, error = ctypes.c_int(), ctypes.c_int()
        dpms = ctypes.CDLL("libXext.so.6")
        if dpms.DPMSQueryExtension(self.d, ctypes.byref(event), ctypes.byref(error)):
            level, enabled = ctypes.c_ushort(), ctypes.c_int()
            if (dpms.DPMSInfo(self.d, ctypes.byref(level), ctypes.byref(enabled))
                    and enabled.value and level.value):
                dpms.DPMSForceLevel(self.d, 0)  # DPMSModeOn
        # Suspend blanking for this X client only. X restores its timers when
        # the last suspending connection closes, without changing user settings.
        try:
            saver = ctypes.CDLL("libXss.so.1")
        except OSError:
            saver = None
        if saver and saver.XScreenSaverQueryExtension(self.d, ctypes.byref(event), ctypes.byref(error)):
            major, minor = ctypes.c_int(), ctypes.c_int()
            if (saver.XScreenSaverQueryVersion(self.d, ctypes.byref(major), ctypes.byref(minor))
                    and (major.value, minor.value) >= (1, 1)):
                saver.XScreenSaverSuspend(self.d, True)
        self.x.XFlush(self.d)

    def key(self, symbol, down):
        code = self.x.XKeysymToKeycode(self.d, ctypes.c_ulong(symbol))
        if code:
            self.test.XTestFakeKeyEvent(self.d, code, down, 0)
            self.x.XFlush(self.d)

    def move(self, x, y):
        self.test.XTestFakeMotionEvent(self.d, self.screen,
                                       self.origin[0] + int(x), self.origin[1] + int(y), 0)
        self.x.XFlush(self.d)

    def button(self, number, down):
        self.test.XTestFakeButtonEvent(self.d, number, down, 0)
        self.x.XFlush(self.d)


class Input:
    def __init__(self, desktop, width, height):
        self.desktop = desktop
        self.scale = desktop.size[0] / width, desktop.size[1] / height
        self.keys = set()
        self.buttons = 0

    def apply(self, line):
        kind, *numbers = line.split()
        if kind == b"K":
            down, symbol = map(int, numbers)
            if down and len(self.keys) >= 256:
                return
            (self.keys.add if down else self.keys.discard)(symbol)
            self.desktop.key(symbol, down)
        elif kind == b"P":
            mask, x, y = map(int, numbers)
            self.desktop.move(x * self.scale[0], y * self.scale[1])
            self.set_buttons(mask)

    def set_buttons(self, mask):
        for bit in range(7):
            if (mask ^ self.buttons) & (1 << bit):
                self.desktop.button(bit + 1, bool(mask & (1 << bit)))
        self.buttons = mask

    def release(self):
        self.set_buttons(0)
        for key in self.keys:
            self.desktop.key(key, False)


def pipeline(source, width, height, key_interval=120):
    # Only discard raw buffers; a missing reference picture breaks H.264.
    if Gst.ElementFactory.find("x264enc"):
        codec = ("x264enc name=encoder tune=zerolatency speed-preset=ultrafast threads=1 "
                 f"key-int-max={key_interval} bitrate=6000 aud=false bframes=0 byte-stream=true "
                 "! video/x-h264,stream-format=byte-stream,alignment=au,profile=constrained-baseline")
    elif Gst.ElementFactory.find("openh264enc"):
        codec = ("openh264enc name=encoder usage-type=screen complexity=low bitrate=6000000 "
                 f"rate-control=bitrate multi-thread=1 num-slices=1 gop-size={key_interval}")
    else:
        raise RuntimeError("Screen capture requires x264enc or openh264enc")
    return Gst.parse_launch(
        f"{source} ! queue leaky=downstream max-size-buffers=1 max-size-bytes=0 max-size-time=0 "
        f"! videoconvert ! videoscale ! video/x-raw,format=I420,width={width},height={height} "
        f"! {codec} ! appsink name=frames sync=false emit-signals=true max-buffers=1")


output_lock = threading.Lock()


def packet(kind, data):
    with output_lock:
        sys.stdout.buffer.write(struct.pack(">BI", kind, len(data)) + data)


def send_frames(pipe, cursor, grants):
    def send(sink):
        sample = sink.emit("pull-sample")
        buffer = sample.get_buffer()
        size = buffer.get_size()
        try:
            # Keep one writer even when a video packet exceeds PIPE_BUF.
            if cursor and cursor.enabled:
                shape = cursor.changed()
                if shape:
                    packet(3, shape)
            kind = 2 if buffer.has_flags(Gst.BufferFlags.DELTA_UNIT) else 1
            packet(kind, buffer.extract_dup(0, size))
        except BrokenPipeError:
            return Gst.FlowReturn.ERROR
        # Only the encoder thread waits. The leaky queue keeps the newest
        # raw picture and GLib continues to process controls and disconnects.
        if not grants.get():
            return Gst.FlowReturn.FLUSHING
        return Gst.FlowReturn.OK

    pipe.get_by_name("frames").connect("new-sample", send)


def logind(kind, path):
    return Gio.DBusProxy.new_for_bus_sync(
        Gio.BusType.SYSTEM, Gio.DBusProxyFlags.NONE, None, "org.freedesktop.login1",
        path, "org.freedesktop.login1." + kind, None)


def seat_session(loop, greeter):
    seat = logind("Seat", "/org/freedesktop/login1/seat/seat0")
    _, path = seat.get_cached_property("ActiveSession").unpack()
    if path == "/":
        raise PermissionError("No active seat")
    session = logind("Session", path)

    def prop(name):
        return session.get_cached_property(name).unpack()

    if not prop("Active") or prop("Seat")[0] != "seat0":
        raise PermissionError("No active local session")
    if prop("Class") == "greeter":
        if prop("Type") != "x11":
            raise PermissionError("The login screen requires X11")
        if not greeter:
            return None
    if prop("User")[0] != os.getuid() or prop("Class") != ("greeter" if greeter else "user"):
        raise PermissionError("Active session belongs to another account")

    def changed(proxy, properties, invalid):
        active = proxy.get_cached_property("ActiveSession")
        if active is None or active.unpack()[1] != path:
            loop.quit()

    seat.connect("g-properties-changed", changed)
    seat.connect("notify::g-name-owner", lambda *_: loop.quit())
    # A lingering user manager can start before GDM. Resolve the display
    # for this connection only, without changing the daemon's environment.
    if greeter:
        os.environ.setdefault("XAUTHORITY", f"/run/user/{os.getuid()}/gdm/Xauthority")
    else:
        env = json.loads(subprocess.check_output(
            ["/usr/bin/systemctl", "--user", "show-environment", "--output=json"], timeout=5))
        for name in ("DISPLAY", "WAYLAND_DISPLAY", "XAUTHORITY"):
            os.environ.pop(name, None)
            if name in env:
                os.environ[name] = env[name]
        if prop("Type") == "x11":
            os.environ.pop("WAYLAND_DISPLAY", None)
        elif prop("Type") != "wayland":
            raise PermissionError("No graphical session")
    os.environ["XDG_SESSION_TYPE"] = prop("Type")
    return seat, session


def bridge_greeter(path):
    # stdin and stdout are the node's pipes. Only the GDM service
    # can read the greeter's Xauthority. EOF in either direction ends both.
    with socket.socket(socket.AF_UNIX) as client:
        client.connect(path)
        # The privileged service is installed separately and may predate
        # display switching. Keep the login desktop as its single X root.
        commands = sys.stdin.buffer.raw
        capabilities = commands.readline()
        if not capabilities:
            return
        flags = int(capabilities)
        client.sendall(f"{flags & 31}\n".encode())
        if flags & 32:
            header = client.recv(5, socket.MSG_WAITALL)
            if len(header) != 5:
                return
            sys.stdout.buffer.write(header)
            if commands.readline() != b"V\n":
                return
            w, h, _ = struct.unpack(">HHB", header)
            packet(4, struct.pack(">IIIHHIHHB", 1, 0, 1, w, h, 1, w, h, 1))
            if commands.readline() != b"R 1\n":
                return
            client.sendall(b"V\n")
        fd = client.fileno()
        while True:
            for src in select.select([0, fd], [], [])[0]:
                if not os.splice(src, fd if src == 0 else 1, 65536):
                    return


def capture_size(monitor, flags):
    if monitor is None:
        return 0, 0
    limit = (2160 if flags & 4 else 1080, 1080, 1440, 2160)[(flags >> 3) & 3]
    w, h = monitor.width, monitor.height
    scale = min(1, (limit * 16 // 9) / w, limit / h)
    return max(2, int(w * scale) & ~1), max(2, int(h * scale) & ~1)


class Screen:
    def __init__(self, desktop, flags, loop):
        self.desktop = desktop
        self.flags = flags
        self.loop = loop
        self.pipe = None
        self.local_cursor = False
        self.epoch = 1
        self.selection = 0
        self.sources = {}
        self.next_id = 1
        self.portal = isinstance(desktop, Portal)
        self.portal_sizes = {}
        self.mapping_valid = True
        self.watch = not self.portal and flags & 32 and desktop.watch_monitors()
        self.sources = self.enumerate()
        if not self.sources:
            raise RuntimeError("No active display")
        self.active = next((i for i, m in self.sources.items() if m.primary), next(iter(self.sources)))

    def enumerate(self):
        if self.portal:
            monitors = self.desktop.monitors
        elif self.watch:
            monitors = self.desktop.monitors()
        else:
            monitors = [Monitor(0, True, *self.desktop.root_size)]
        # Keep IDs only while the source is continuously present.
        previous = {m.source: i for i, m in self.sources.items()}
        sources = {}
        for monitor in monitors:
            ident = previous.get(monitor.source)
            if ident is None:
                ident = self.next_id
                self.next_id += 1
            sources[ident] = monitor
        return sources

    def announce(self):
        w, h = capture_size(self.sources.get(self.active), self.flags)
        data = struct.pack(">IIIHH", self.epoch, self.selection, self.active, w, h)
        for ident, m in sorted(self.sources.items()):
            data += struct.pack(">IHHB", ident, m.width, m.height, m.primary)
        packet(4, data)

    def update(self, requested=None):
        sources = self.enumerate()
        if requested is None and sources == self.sources:
            return True
        if requested is not None:
            self.selection += 1
        active = requested if requested in sources else self.active
        if active not in sources:
            active = 0
        before, after = self.sources.get(self.active), sources.get(active)
        # A primary flag change alone is a catalog update.
        if requested is not None or (before and before._replace(primary=False)) != (
                after and after._replace(primary=False)):
            self.stop()
            self.epoch += 1
        self.sources, self.active = sources, active
        self.announce()
        return True

    def portal_format(self, pad, _property):
        caps = pad.get_current_caps()
        if caps is None:  # Pipeline teardown.
            return
        frame = caps.get_structure(0)
        w, h = frame.get_value("width"), frame.get_value("height")
        monitor = self.sources[self.active]
        # The grant fixes logical coordinates. A compositor can resize a stream
        # in place, or rotate an unselected output before its first capture.
        # Allow one logical pixel of rounding per axis for fractional scaling.
        previous = self.portal_sizes.setdefault(self.active, (w, h))
        if previous != (w, h) or abs(w * monitor.height - h * monitor.width) > w + h:
            self.mapping_valid = False
            GLib.idle_add(self.loop.quit, priority=GLib.PRIORITY_HIGH)

    def start(self):
        monitor = self.sources[self.active]
        width, height = capture_size(monitor, self.flags)
        self.desktop.open(monitor)
        source = self.desktop.source
        fps = 120 if self.flags & 4 and not self.portal else 60
        if fps == 120:
            source = source.replace("framerate=60/1", "framerate=120/1")
        interval = 30 * fps if self.flags & 64 else 120
        self.pipe = pipe = pipeline(source, width, height, interval)
        if self.portal:
            pad = pipe.get_by_name("capture").get_static_pad("src")
            pad.connect("notify::caps", self.portal_format)
        self.controls = Input(self.desktop, width, height)
        self.grants = SimpleQueue()
        cursor = self.desktop.cursor
        send_frames(pipe, cursor, self.grants)
        bus = pipe.get_bus()
        bus.add_signal_watch()
        bus.connect("message::error", self.failed)
        bus.connect("message::eos", self.failed)
        if pipe.set_state(Gst.State.PLAYING) == Gst.StateChangeReturn.FAILURE:
            self.loop.quit()
            return False
        if self.portal and cursor:
            cursor.start(pipe)
        if cursor:
            cursor.control(pipe, self.local_cursor)
        return True

    def failed(self, bus, _message):
        if self.pipe and bus == self.pipe.get_bus():
            # An X root resize can invalidate the pipeline before the
            # monitor notification reaches the GLib thread.
            if self.watch:
                self.update()
            if self.pipe:
                self.loop.quit()

    def stop(self):
        if self.pipe is None:
            return
        self.controls.release()
        self.grants.put(False)
        self.pipe.get_bus().remove_signal_watch()
        self.pipe.set_state(Gst.State.NULL)
        if self.portal:
            self.desktop.close()
        self.pipe = None

    def command(self, line):
        if line.startswith(b"S ") and self.flags & 32:
            self.update(int(line[2:]))
        elif line.startswith(b"R ") and self.active and self.pipe is None:
            if int(line[2:]) == self.epoch:
                self.start()
        elif line in (b"C 0", b"C 1"):
            self.local_cursor = line == b"C 1"
            if self.pipe and self.desktop.cursor:
                self.desktop.cursor.control(self.pipe, self.local_cursor)
        elif self.pipe:
            if line.startswith(b"B "):
                encoder = self.pipe.get_by_name("encoder")
                kbps = encoder.get_factory().get_name() == "x264enc"
                bps = int(line[2:])
                encoder.set_property("bitrate", bps // 1000 if kbps else bps)
            elif line == b"G":
                self.grants.put(True)
            elif self.mapping_valid:
                self.controls.apply(line)


def main():
    loop = GLib.MainLoop()
    if len(sys.argv) > 1:
        # Keep the proxy alive for the lifetime of this session. A seat
        # change ends the stream and a new stream selects the next one.
        seat = seat_session(loop, sys.argv[1] == "--greeter")
        if seat is None:
            return bridge_greeter(sys.argv[2])
    # Use the raw pipe so GLib can see input arriving with the initial mode.
    commands = sys.stdin.buffer.raw
    capabilities = commands.readline()
    if not capabilities:
        return
    flags = int(capabilities)
    if not flags & 1:
        raise RuntimeError("Linux screen capture requires an H.264 decoder")
    wayland = os.environ.get("WAYLAND_DISPLAY") or os.environ.get("XDG_SESSION_TYPE") == "wayland"
    Gst.init(None)
    desktop = Portal(loop, bool(flags & 32)) if wayland else X11()
    desktop.inhibitor = inhibit_sleep()
    screen = Screen(desktop, flags, loop)
    width, height = capture_size(screen.sources[screen.active], flags)
    embedded_only = 0x80 if wayland and not desktop.separate else 0
    sys.stdout.buffer.write(struct.pack(">HHB", width, height, 1 | embedded_only))
    if commands.readline() != b"V\n":
        return
    pending = bytearray()

    def read_input(*_):
        chunk = commands.read(4096)
        if not chunk:
            loop.quit()
            return False
        pending.extend(chunk)
        lines = pending.split(b"\n")
        pending[:] = lines.pop()
        try:
            # RandR can omit notifications for logical monitor changes. Recheck
            # the mapping once per batch before starting capture or injecting input.
            if screen.watch and (desktop.changed() or any(
                    line.startswith((b"R ", b"P ", b"K ")) for line in lines)):
                screen.update()
            for line in lines:
                screen.command(line)
        except Exception:
            loop.quit()
            raise
        return True

    GLib.io_add_watch(0, GLib.PRIORITY_DEFAULT, GLib.IO_IN | GLib.IO_HUP, read_input)
    try:
        if flags & 32:
            screen.announce()
            if screen.watch:
                GLib.timeout_add(500, screen.update)
        elif not screen.start():
            return
        loop.run()
    finally:
        screen.stop()


if __name__ == "__main__" and sys.argv[1:2] != ["--clipboard"]:
    main()
