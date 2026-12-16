# Appended to screen.py in the dedicated clipboard child. Never open the
# greeter socket or request access to another user's display.
import stat
import tempfile
from pathlib import Path as FilePath
from urllib.parse import unquote, urlsplit

TEXT_MAX = 1 << 20
PNG_MAX = 16 << 20
FILE_MAX = 64 << 20
LIMITS = {1: TEXT_MAX, 2: PNG_MAX, 4: 4, 5: FILE_MAX + 256, 13: 4}


def packet(kind, data=b""):
    sys.stdout.buffer.write(struct.pack(">BI", kind, len(data)))
    sys.stdout.buffer.write(data)


class XClipboard:
    def __init__(self, loop, session, gtk, gdk):
        self.loop = loop
        self.session = session
        self.gtk = gtk
        self.selection = gdk.SELECTION_CLIPBOARD
        self.board = gtk.Clipboard.get(self.selection)
        self.owner = gtk.Invisible()
        self.owner.realize()
        self.owner.connect("selection-get", self.provide)
        self.board.connect("owner-change", self.changed)
        self.formats = [
            type(self.selection).intern(name, False)
            for name in ("UTF8_STRING", "image/png", "text/uri-list")
        ]
        self.outgoing = None
        self.offer = None
        self.version = 0
        self.stamp = None
        self.active = None
        self.pending = bytearray()
        session.connect("g-properties-changed", self.lock_changed)
        GLib.io_add_watch(0, GLib.IO_IN | GLib.IO_HUP, self.read)
        self.lock_changed()

    def unlocked(self):
        locked = self.session.get_cached_property("LockedHint")
        active = self.session.get_cached_property("Active")
        return (locked is not None and not locked.unpack() and active is not None
                and active.unpack())

    def lock_changed(self, *_):
        active = self.unlocked()
        if self.active == active:
            return
        self.active = active
        self.stamp = None
        self.version += 1
        self.offer = None
        if not active:
            self.outgoing = None
        packet(11 if active else 10)

    def provide(self, widget, selection, info, timestamp):
        if self.outgoing is not None and self.unlocked():
            selection.set(self.formats[info], 8, self.outgoing)

    def put(self, kind, body):
        if kind == 1:
            body.decode("utf-8")
            target = 0
        elif kind == 2:
            if not body.startswith(b"\x89PNG\r\n\x1a\n"):
                return False
            target = 1
        else:
            n = body[0]
            name = body[1:n+1].decode("utf-8")
            if not n or len(body) < n+1 or len(body)-n-1 > FILE_MAX or name.startswith(".") or "/" in name:
                return False
            path = FilePath(tempfile.mkdtemp(dir=sys.argv[-1])) / name
            with path.open("xb") as file:
                file.write(body[n+1:])
            body = (path.as_uri() + "\r\n").encode()
            target = 2
        self.gtk.selection_clear_targets(self.owner, self.selection)
        self.gtk.selection_add_target(self.owner, self.selection, self.formats[target], target)
        self.outgoing = body
        self.offer = None
        return self.gtk.selection_owner_set(self.owner, self.selection, 0)

    def changed(self, board, event):
        self.version += 1
        self.offer = None
        if event.owner == self.owner.get_window() or not self.unlocked():
            return
        self.outgoing = None
        self.stamp = None
        packet(8)
        if event.owner is not None:
            board.request_targets(self.targets, self.version)

    def targets(self, board, targets, count, version):
        if self.version != version or not self.unlocked() or not targets:
            return
        if any(target.name() in ("x-kde-passwordManagerHint", "application/x-kde-passwordManagerHint")
               for target in targets):
            return
        for index in (2, 1, 0):
            if self.formats[index] in targets:
                board.request_contents(self.formats[index], self.copied, (version, index))
                return

    def copied(self, board, selection, request):
        version, index = request
        if self.version != version or not self.unlocked():
            return
        if not 0 < selection.get_length() <= (TEXT_MAX, PNG_MAX, 65536)[index]:
            return
        body = selection.get_data()
        try:
            if index == 0:
                body.decode("utf-8")
                packet(1, body)
            elif index == 1 and body.startswith(b"\x89PNG\r\n\x1a\n"):
                packet(2, body)
            elif index == 2:
                uri = urlsplit(body.decode().splitlines()[0])
                if uri.scheme != "file" or uri.netloc not in ("", "localhost"):
                    return
                path = FilePath(unquote(uri.path))
                info = path.lstat()
                if path.is_absolute() and stat.S_ISREG(info.st_mode) and info.st_size <= FILE_MAX:
                    token = struct.pack(">I", version)
                    self.offer = token, path, info
                    packet(3, token + struct.pack(">I", info.st_size) + path.name.encode())
        except (OSError, ValueError):
            # A withdrawn selection has already invalidated the previous offer.
            self.offer = None

    def download(self, token):
        if not self.offer or token != self.offer[0]:
            return None
        _, path, offered = self.offer
        with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), "rb") as file:
            info = os.fstat(file.fileno())
            if (os.path.samestat(info, offered) and info.st_size == offered.st_size
                    and info.st_mtime_ns == offered.st_mtime_ns):
                data = file.read(info.st_size)
                if len(data) == info.st_size:
                    return data
        return None

    def read(self, *_):
        chunk = os.read(0, 65536)
        if not chunk:
            self.loop.quit()
            return False
        self.pending.extend(chunk)
        while len(self.pending) >= 5:
            kind, size = struct.unpack_from(">BI", self.pending)
            if not 0 < size <= LIMITS.get(kind, 0):
                self.loop.quit()
                return False
            if len(self.pending) < 5 + size:
                break
            body = bytes(self.pending[5:5+size])
            del self.pending[:5+size]
            try:
                if not self.unlocked():
                    packet(7)
                elif kind == 4:
                    data = self.download(body)
                    if data is None:
                        packet(7)
                    else:
                        packet(5, data)
                elif kind == 13:
                    if self.stamp == body and self.outgoing is not None:
                        packet(6, body)
                    else:
                        packet(7)
                elif self.put(kind, body):
                    self.stamp = secrets.token_bytes(4)
                    packet(6, self.stamp)
                else:
                    packet(7)
            except (OSError, ValueError):
                packet(7)
        return True


def start_clipboard():
    loop = GLib.MainLoop()
    try:
        display = os.environ.get("DISPLAY")
        wayland = os.environ.get("WAYLAND_DISPLAY") or os.environ.get("XDG_SESSION_TYPE") == "wayland"
        seat = seat_session(loop, False)
        if not seat or os.environ.get("XDG_SESSION_TYPE") != "x11":
            return packet(12)
        if not os.environ.get("DISPLAY") or seat[1].get_cached_property("LockedHint") is None:
            return packet(12)
        # Without login-screen support the capture process uses the original
        # environment. Refuse a different display resolved by the user manager.
        if sys.argv[2] != "--seat" and (wayland or display != os.environ["DISPLAY"]):
            return packet(12)
        os.environ["GDK_BACKEND"] = "x11"
        gi.require_version("Gtk", "3.0")
        gi.require_version("Gdk", "3.0")
        from gi.repository import Gtk, Gdk
        if not Gtk.init_check()[0]:
            return packet(12)
    except (GLib.Error, OSError, RuntimeError, ImportError, ValueError, AttributeError, subprocess.SubprocessError):
        return packet(12)
    XClipboard(loop, seat[1], Gtk, Gdk)
    loop.run()


start_clipboard()
