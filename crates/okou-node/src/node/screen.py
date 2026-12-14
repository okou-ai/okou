"""Linux screen helper, embedded in okou-node. Only the parent owns the tunnel."""
import ctypes
import os
import secrets
import struct
import sys

import gi

gi.require_version("Gst", "1.0")
from gi.repository import Gio, GLib, Gst

BUS = "org.freedesktop.portal.Desktop"
PATH = "/org/freedesktop/portal/desktop"
REMOTE = "org.freedesktop.portal.RemoteDesktop"
CAST = "org.freedesktop.portal.ScreenCast"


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
        self.bus = Gio.bus_get_sync(Gio.BusType.SESSION)
        session = GLib.Variant("s", "okou_" + secrets.token_hex(8))
        result = self.request(REMOTE, "CreateSession", session_handle_token=session)
        self.session = result["session_handle"]
        self.request(REMOTE, "SelectDevices", self.session, types=GLib.Variant("u", 3))
        self.request(CAST, "SelectSources", self.session, types=GLib.Variant("u", 1),
                     cursor_mode=GLib.Variant("u", 2))
        grant = self.request(REMOTE, "Start", self.session, "")
        if grant.get("devices", 0) & 3 != 3:
            raise PermissionError("Keyboard and pointer access are required")
        [(self.stream, props)] = grant["streams"]
        self.size = props["size"]  # NotifyPointerMotionAbsolute uses logical coordinates.
        handle, fds = self.bus.call_with_unix_fd_list_sync(
            BUS, PATH, CAST, "OpenPipeWireRemote", GLib.Variant("(oa{sv})", (self.session, {})),
            GLib.VariantType.new("(h)"), Gio.DBusCallFlags.NONE, 10000, None, None)
        self.fd = fds.get(handle.unpack()[0])
        self.source = f"pipewiresrc fd={self.fd} path={self.stream}"
        self.bus.signal_subscribe(BUS, "org.freedesktop.portal.Session", "Closed", self.session,
                                  None, Gio.DBusSignalFlags.NONE, lambda *_: loop.quit())

    def request(self, interface, method, *args, **options):
        token = "okou_" + secrets.token_hex(8)
        options["handle_token"] = GLib.Variant("s", token)
        sender = self.bus.get_unique_name().lstrip(":").replace(".", "_")
        path = f"{PATH}/request/{sender}/{token}"
        responses = []
        wait = GLib.MainLoop()

        def receive(_bus, _sender, _path, _iface, _signal, result, *_):
            responses.append(result.unpack())
            wait.quit()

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
            wait.run()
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


class X11:
    source = "ximagesrc use-damage=true show-pointer=true ! video/x-raw,framerate=60/1"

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


def pipeline(source, width, height, h264):
    # Only discard raw buffers; a missing reference picture breaks H.264.
    if h264 and Gst.ElementFactory.find("x264enc"):
        codec = ("x264enc tune=zerolatency speed-preset=ultrafast threads=1 "
                 "key-int-max=120 bitrate=6000 aud=false bframes=0 byte-stream=true "
                 "! video/x-h264,stream-format=byte-stream,alignment=au,profile=constrained-baseline")
        encoding = 50
    elif h264 and Gst.ElementFactory.find("openh264enc"):
        codec = ("openh264enc usage-type=screen complexity=low bitrate=6000000 "
                 "rate-control=bitrate multi-thread=1 num-slices=1 gop-size=120")
        encoding = 50
    else:
        codec = "jpegenc quality=80"
        encoding = 21
    pipe = Gst.parse_launch(
        f"{source} ! queue leaky=downstream max-size-buffers=1 max-size-bytes=0 max-size-time=0 "
        f"! videoconvert ! videoscale ! video/x-raw,format=I420,width={width},height={height} "
        f"! {codec} ! appsink name=frames sync=false emit-signals=true max-buffers=1")

    def send(sink):
        sample = sink.emit("pull-sample")
        buffer = sample.get_buffer()
        size = buffer.get_size()
        try:
            sys.stdout.buffer.write(struct.pack(">BI", encoding, size) + buffer.extract_dup(0, size))
        except BrokenPipeError:
            return Gst.FlowReturn.ERROR
        return Gst.FlowReturn.OK

    pipe.get_by_name("frames").connect("new-sample", send)
    return pipe


def main():
    loop = GLib.MainLoop()
    wayland = os.environ.get("WAYLAND_DISPLAY") or os.environ.get("XDG_SESSION_TYPE") == "wayland"
    desktop = Portal(loop) if wayland else X11()
    Gst.init(None)
    w, h = desktop.size
    scale = min(1, 1920 / w, 1080 / h)
    width, height = max(2, int(w * scale) & ~1), max(2, int(h * scale) & ~1)
    sys.stdout.buffer.write(struct.pack(">HH", width, height))
    # Never prefetch input past the mode line. GLib only sees bytes still
    # in the pipe, so a buffered readline could swallow the first click.
    commands = sys.stdin.buffer.raw
    mode = commands.readline()
    if not mode:
        return
    pipe = pipeline(desktop.source, width, height, mode == b"H\n")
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
            controls.apply(line)
        return True

    GLib.io_add_watch(0, GLib.PRIORITY_DEFAULT, GLib.IO_IN | GLib.IO_HUP, read_input)
    bus = pipe.get_bus()
    bus.add_signal_watch()
    bus.connect("message::error", lambda *_: loop.quit())
    bus.connect("message::eos", lambda *_: loop.quit())
    try:
        if pipe.set_state(Gst.State.PLAYING) != Gst.StateChangeReturn.FAILURE:
            loop.run()
    finally:
        controls.release()
        pipe.set_state(Gst.State.NULL)


if __name__ == "__main__":
    main()
