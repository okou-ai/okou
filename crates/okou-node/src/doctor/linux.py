"""Read-only probe in the same session and interpreter as screen.py."""
import ctypes
import os
import shutil
import sys

wayland = sys.argv[1] == "Wayland"
if sys.argv[1] == "seat0":
    try:
        seat = seat_session(GLib.MainLoop(), False)
    except PermissionError as error:
        print(str(error))
        sys.exit(0)
    if seat is None:
        print("DEFER Private seat socket available. User desktop checks deferred until login.")
        sys.exit(0)
    wayland = os.environ["XDG_SESSION_TYPE"] == "wayland"
    if wayland:
        print("PORTAL")

agent = shutil.which("agent-desktop")
if not agent:
    print("INFO Optional agent-desktop is absent from the service PATH.")
if not wayland:
    try:
        x11 = ctypes.CDLL("libX11.so.6")
        xtst = ctypes.CDLL("libXtst.so.6")
        x11.XOpenDisplay.restype = ctypes.c_void_p
        display = ctypes.c_void_p(x11.XOpenDisplay(None))
        if not display:
            print("Cannot open DISPLAY. Check the service session and XAUTHORITY.")
        else:
            values = [ctypes.c_int() for _ in range(4)]
            if not xtst.XTestQueryExtension(display, *map(ctypes.byref, values)):
                print("Enable the XTEST extension on this X server.")
            x11.XCloseDisplay(display)
    except OSError:
        print("Install libX11 and libXtst (Ubuntu: sudo apt install libx11-6 libxtst6).")

try:
    import gi
    gi.require_version("Gst", "1.0")
    from gi.repository import Gio, GLib, Gst
except (ImportError, ValueError):
    print("Install PyGObject and GStreamer (Ubuntu: sudo apt install python3-gi python3-gst-1.0).")
    sys.exit(0)

Gst.init(None)
plugins = ["queue", "videoconvert", "videoscale", "appsink",
           "pipewiresrc" if wayland else "ximagesrc"]
missing = [name for name in plugins if not Gst.ElementFactory.find(name)]
if missing:
    packages = "gstreamer1.0-plugins-base gstreamer1.0-plugins-good"
    if wayland:
        packages += " gstreamer1.0-pipewire"
    print(f"Missing {', '.join(missing)} (Ubuntu: sudo apt install {packages}).")
if not any(Gst.ElementFactory.find(name) for name in ("x264enc", "openh264enc")):
    print("Missing x264enc or openh264enc (Ubuntu: sudo apt install gstreamer1.0-plugins-ugly).")


def interfaces(name, path):
    try:
        bus = Gio.bus_get_sync(Gio.BusType.SESSION)
        response = bus.call_sync(
            name, path, "org.freedesktop.DBus.Introspectable", "Introspect",
            None, None, Gio.DBusCallFlags.NO_AUTO_START, 1500, None)
        return response.unpack()[0]
    except GLib.Error:
        return ""


if wayland:
    portal = interfaces("org.freedesktop.portal.Desktop", "/org/freedesktop/portal/desktop")
    for interface in ("RemoteDesktop", "ScreenCast"):
        if "org.freedesktop.portal." + interface not in portal:
            print(f"Check the {interface} portal backend and session D-Bus.")
    runtime = os.environ.get("XDG_RUNTIME_DIR", "")
    remote = os.environ.get("PIPEWIRE_REMOTE") or "pipewire-0"
    if not runtime or not os.path.exists(os.path.join(runtime, remote)):
        print("Check the user PipeWire service and XDG_RUNTIME_DIR.")
if agent and "org.a11y.Bus" not in interfaces("org.a11y.Bus", "/org/a11y/bus"):
    print("AGENT Check AT-SPI and the user session bus.")
