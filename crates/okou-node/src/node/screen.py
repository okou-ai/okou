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
class Portal:
    def __init__(self, loop):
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
        separate = (properties.get("AvailableCursorModes", 0) & 4 and GdkPixbuf
                    and Gst.version() >= (1, 20, 0, 0) and Gst.ElementFactory.find("gdkpixbufoverlay")
                    and "PipeWire" in globals())
        self.request(CAST, "SelectSources", self.session, types=GLib.Variant("u", 1),
                     cursor_mode=GLib.Variant("u", 4 if separate else 2))
        grant = self.request(REMOTE, "Start", self.session, "")
        if grant.get("devices", 0) & 3 != 3:
            raise PermissionError("Keyboard and pointer access are required")
        [(self.stream, props)] = grant["streams"]
        self.size = props["size"]  # NotifyPointerMotionAbsolute uses logical coordinates.
        handle, fds = self.bus.call_with_unix_fd_list_sync(
            BUS, PATH, CAST, "OpenPipeWireRemote", GLib.Variant("(oa{sv})", (self.session, {})),
            GLib.VariantType.new("(h)"), Gio.DBusCallFlags.NONE, 10000, None, None)
        self.fd = fds.get(handle.unpack()[0])
        if separate:
            self.cursor = PipeWire(self.fd, self.stream, loop)
            self.source = self.cursor.source
        else:
            self.source = f"pipewiresrc fd={self.fd} path={self.stream}"
        self.bus.signal_subscribe(BUS, "org.freedesktop.portal.Session", "Closed", self.session,
                                  None, Gio.DBusSignalFlags.NONE, lambda *_: loop.quit())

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


class X11:
    source = "ximagesrc name=capture use-damage=true show-pointer=true ! video/x-raw,framerate=60/1"

    def __init__(self):
        self.x = ctypes.CDLL("libX11.so.6")
        self.test = ctypes.CDLL("libXtst.so.6")
        self.x.XInitThreads()
        self.x.XOpenDisplay.restype = ctypes.c_void_p
        self.d = ctypes.c_void_p(self.x.XOpenDisplay(None))
        if not self.d:
            raise RuntimeError("Cannot open X display")
        self.screen = self.x.XDefaultScreen(self.d)
        self.size = self.x.XDisplayWidth(self.d, self.screen), self.x.XDisplayHeight(self.d, self.screen)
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
        self.test.XTestFakeMotionEvent(self.d, self.screen, int(x), int(y), 0)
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


def pipeline(source, width, height):
    # Only discard raw buffers; a missing reference picture breaks H.264.
    if Gst.ElementFactory.find("x264enc"):
        codec = ("x264enc name=encoder tune=zerolatency speed-preset=ultrafast threads=1 "
                 "key-int-max=120 bitrate=6000 aud=false bframes=0 byte-stream=true "
                 "! video/x-h264,stream-format=byte-stream,alignment=au,profile=constrained-baseline")
    elif Gst.ElementFactory.find("openh264enc"):
        codec = ("openh264enc name=encoder usage-type=screen complexity=low bitrate=6000000 "
                 "rate-control=bitrate multi-thread=1 num-slices=1 gop-size=120")
    else:
        raise RuntimeError("Screen capture requires x264enc or openh264enc")
    return Gst.parse_launch(
        f"{source} ! queue leaky=downstream max-size-buffers=1 max-size-bytes=0 max-size-time=0 "
        f"! videoconvert ! videoscale ! video/x-raw,format=I420,width={width},height={height} "
        f"! {codec} ! appsink name=frames sync=false emit-signals=true max-buffers=1")


def send_frames(pipe, cursor, grants=None):
    def send(sink):
        sample = sink.emit("pull-sample")
        buffer = sample.get_buffer()
        size = buffer.get_size()
        try:
            # Keep one writer even when a video packet exceeds PIPE_BUF.
            if cursor and cursor.enabled:
                shape = cursor.changed()
                if shape:
                    sys.stdout.buffer.write(struct.pack(">BI", 3, len(shape)) + shape)
            kind = 2 if buffer.has_flags(Gst.BufferFlags.DELTA_UNIT) else 1
            sys.stdout.buffer.write(struct.pack(">BI", kind, size) + buffer.extract_dup(0, size))
        except BrokenPipeError:
            return Gst.FlowReturn.ERROR
        # Only the encoder thread waits. The leaky queue keeps the newest
        # raw picture and GLib continues to process controls and disconnects.
        if grants is not None and not grants.get():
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
    # stdin and stdout are the paired node's pipes. Only the GDM service
    # can read the greeter's Xauthority. EOF in either direction ends both.
    with socket.socket(socket.AF_UNIX) as client:
        client.connect(path)
        fd = client.fileno()
        while True:
            for src in select.select([0, fd], [], [])[0]:
                if not os.splice(src, fd if src == 0 else 1, 65536):
                    return


def main():
    loop = GLib.MainLoop()
    if len(sys.argv) > 1:
        # Keep the proxy alive for the lifetime of this session. A seat
        # change ends the stream and a fresh pairing selects the next one.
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
    desktop = Portal(loop) if wayland else X11()
    desktop.inhibitor = inhibit_sleep()
    w, h = desktop.size
    fast = flags & 4
    limit = (2160 if fast else 1080, 1080, 1440, 2160)[flags >> 3]
    scale = min(1, (limit * 16 // 9) / w, limit / h)
    width, height = max(2, int(w * scale) & ~1), max(2, int(h * scale) & ~1)
    source = desktop.source
    if fast and not wayland:
        source = source.replace("framerate=60/1", "framerate=120/1")
    cursor = desktop.cursor
    pipe = pipeline(source, width, height)
    # The private helper header marks portals locked to embedded cursors.
    # Keep the X11 greeter socket and its five-byte header unchanged.
    embedded_only = 0x80 if wayland and cursor is None else 0
    sys.stdout.buffer.write(struct.pack(">HHB", width, height, 1 | embedded_only))
    mode = commands.readline()
    if not mode:
        return
    grants = SimpleQueue() if mode == b"V\n" else None
    send_frames(pipe, cursor, grants)
    encoder = pipe.get_by_name("encoder")

    def bitrate(bps):
        kbps = encoder.get_factory().get_name() == "x264enc"
        encoder.set_property("bitrate", bps // 1000 if kbps else bps)

    if mode == b"D\n":
        bitrate(50000000 if width * height > 1920 * 1080 else 16000000)
    controls = Input(desktop, width, height)
    pending = bytearray()

    def read_input(*_):
        chunk = commands.read(4096)
        if not chunk:
            loop.quit()
            return False
        pending.extend(chunk)
        while b"\n" in pending:
            line, _, rest = pending.partition(b"\n")
            pending[:] = rest
            if line.startswith(b"B "):
                bitrate(int(line[2:]))
            elif line == b"G" and grants is not None:
                grants.put(True)
            elif line in (b"C 0", b"C 1") and cursor:
                cursor.control(pipe, line == b"C 1")
            elif line == b"I":
                event = Gst.Structure.new_empty("GstForceKeyUnit")
                event.set_value("all-headers", True)
                encoder.get_static_pad("src").send_event(
                    Gst.Event.new_custom(Gst.EventType.CUSTOM_UPSTREAM, event))
            else:
                controls.apply(line)
        return True

    GLib.io_add_watch(0, GLib.PRIORITY_DEFAULT, GLib.IO_IN | GLib.IO_HUP, read_input)
    bus = pipe.get_bus()
    bus.add_signal_watch()
    bus.connect("message::error", lambda *_: loop.quit())
    bus.connect("message::eos", lambda *_: loop.quit())
    try:
        if pipe.set_state(Gst.State.PLAYING) == Gst.StateChangeReturn.FAILURE:
            return
        if wayland and cursor:
            cursor.start(pipe)
        loop.run()
    finally:
        if grants is not None:
            grants.put(False)
        if wayland and cursor:
            cursor.stop()
        controls.release()
        pipe.set_state(Gst.State.NULL)


if __name__ == "__main__" and sys.argv[1:2] != ["--clipboard"]:
    main()
