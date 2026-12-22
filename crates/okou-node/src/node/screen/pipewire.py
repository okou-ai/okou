# PipeWire's GStreamer source omits the SPA cursor bitmap. For streams with
# cursor metadata, consume the portal's fd directly and feed the same encoder
# through appsrc. Only request mapped, packed RGB frames, never DMA-BUF.
# Prepended to screen.py in the Linux capture helper. Both capture paths
# share the cursor PNG encoder and GStreamer imports from that file.

import ctypes as ct

Pointer = ct.c_void_p
UInt = ct.c_uint32
Int = ct.c_int32
MEM_PTR, MEM_FD = 1, 2  # SPA_DATA_MemPtr, SPA_DATA_MemFd
RGBX, BGRX, RGBA, BGRA = 7, 8, 11, 12
FORMATS = {RGBX: "RGBx", BGRX: "BGRx", RGBA: "RGBA", BGRA: "BGRA"}
CURSOR = 5  # SPA_META_Cursor


class Chunk(ct.Structure):
    _fields_ = [("offset", UInt), ("size", UInt), ("stride", Int), ("flags", Int)]


class Data(ct.Structure):
    _fields_ = [("type", UInt), ("flags", UInt), ("fd", ct.c_int64), ("mapoffset", UInt),
                ("maxsize", UInt), ("data", Pointer), ("chunk", ct.POINTER(Chunk))]


class Meta(ct.Structure):
    _fields_ = [("type", UInt), ("size", UInt), ("data", Pointer)]


class Buffer(ct.Structure):
    _fields_ = [("n_metas", UInt), ("n_datas", UInt), ("metas", ct.POINTER(Meta)),
                ("datas", ct.POINTER(Data))]


StateCallback = ct.CFUNCTYPE(None, Pointer, Int, Int, ct.c_char_p)
ParamCallback = ct.CFUNCTYPE(None, Pointer, UInt, Pointer)
ProcessCallback = ct.CFUNCTYPE(None, Pointer)


class Events(ct.Structure):
    # struct pw_stream_events, version 0
    _fields_ = [("version", UInt), ("destroy", Pointer),
                ("state", StateCallback),
                ("control", Pointer), ("io", Pointer),
                ("param", ParamCallback),
                ("add", Pointer), ("remove", Pointer), ("process", ProcessCallback),
                ("drained", Pointer)]


def pod(kind, param, *properties):
    # SPA POD objects are native-endian, with each property padded to 8 bytes.
    body = struct.pack("II", kind, param)
    for key, value_type, *values in properties:
        body += struct.pack("IIII", key, 0, len(values) * 4, value_type)
        body += struct.pack(f"{len(values)}I", *values)
        if len(values) % 2:
            body += bytes(4)
    return struct.pack("II", len(body), 15) + body


def video_format(param):
    size = UInt.from_address(param).value
    if not 8 <= size <= 65536:
        raise ValueError("Invalid SPA format")
    pod_bytes = ct.string_at(param, size + 8)
    offset = 16
    width = height = pixel = 0
    while offset + 16 <= len(pod_bytes):
        key, _, length, kind = struct.unpack_from("IIII", pod_bytes, offset)
        offset += 16
        end = offset + ((length + 7) & ~7)
        if end > len(pod_bytes):
            raise ValueError("Invalid SPA property")
        if kind == 19 and length >= 16:  # SPA_TYPE_Choice, first value is fixed
            length, kind = struct.unpack_from("II", pod_bytes, offset + 8)
            offset += 16
            if offset + length > end:
                raise ValueError("Invalid SPA choice")
        if key == 0x20001 and kind == 3 and length == 4:
            pixel, = struct.unpack_from("I", pod_bytes, offset)
        if key == 0x20003 and kind == 10 and length == 8:
            width, height = struct.unpack_from("II", pod_bytes, offset)
        offset = end
    if pixel not in FORMATS or not (0 < width <= 16384 and 0 < height <= 16384):
        raise ValueError("Unsupported PipeWire format")
    return FORMATS[pixel], width, height


class PipeWire:
    source = ("appsrc name=capture is-live=true format=time do-timestamp=true "
              "max-buffers=1 leaky-type=downstream ! gdkpixbufoverlay "
              "name=pointer positioning-mode=pixels-absolute")

    def __init__(self, fd, node, loop):
        self.loop = loop
        self.node = node
        self.enabled = False
        self.frame = self.shape = self.sent = self.position = None
        self.pw = pw = ct.CDLL("libpipewire-0.3.so.0")
        pw.pw_init(None, None)

        def create(fn, *args):
            fn.restype = Pointer
            result = fn(*args)
            if not result:
                raise RuntimeError(fn.__name__)
            return Pointer(result)

        self.thread = create(pw.pw_thread_loop_new, b"okou", None)
        driver = create(pw.pw_thread_loop_get_loop, self.thread)
        self.context = create(pw.pw_context_new, driver, None, 0)
        self.core = create(pw.pw_context_connect_fd, self.context, fd, None, 0)
        self.stream = create(pw.pw_stream_new, self.core, b"Okou Screen", None)
        pw.pw_stream_dequeue_buffer.restype = ct.POINTER(ct.POINTER(Buffer))
        # Keep the spa_hook (list, callbacks, removed, priv) and C callbacks
        # alive until after the stream has been destroyed.
        self.hook = (Pointer * 6)()
        self.events = Events(state=StateCallback(self.state), param=ParamCallback(self.param),
                             process=ProcessCallback(self.process))
        pw.pw_stream_add_listener(self.stream, self.hook, ct.byref(self.events), None)

    def start(self, pipe):
        self.src = pipe.get_by_name("capture")
        self.overlay = pipe.get_by_name("pointer")
        # SPA_PARAM_EnumFormat: video/raw, enumerated packed formats.
        formats = pod(0x40003, 3, (1, 3, 2), (2, 3, 1),
                      (0x20001, 19, 3, 0, 4, 3, BGRX, *FORMATS))
        params = (ct.c_char_p * 1)(formats)
        auto_connect, map_buffers = 1, 4
        flags = auto_connect | map_buffers
        if self.pw.pw_stream_connect(self.stream, 0, self.node, flags, params, 1) < 0:
            raise RuntimeError("Cannot connect to the shared monitor")
        if self.pw.pw_thread_loop_start(self.thread) < 0:
            raise RuntimeError("Cannot start PipeWire")

    def stop(self):
        # Destroying a stream during a switch is not loss of portal consent.
        self.loop = None
        pw = self.pw
        pw.pw_thread_loop_stop(self.thread)
        pw.pw_stream_destroy(self.stream)
        pw.pw_core_disconnect(self.core)
        pw.pw_context_destroy(self.context)
        pw.pw_thread_loop_destroy(self.thread)
        # The bound callbacks retain this capture and its last full-size frame.
        self.events = None

    def state(self, _, old, state, error):
        if state <= 0 and self.loop:
            GLib.idle_add(self.disconnected)

    def disconnected(self):
        if self.loop:
            self.loop.quit()

    def param(self, _, kind, param):
        if kind != 4 or not param:  # SPA_PARAM_Format
            return
        try:
            fmt, self.w, self.h = video_format(param)
            self.frame = None
            # Variable-rate x264 holds a static desktop until a second frame.
            # Declare nominal timing without synthesizing duplicates.
            self.src.set_property("caps", Gst.Caps.from_string(
                f"video/x-raw,format={fmt},width={self.w},height={self.h},framerate=60/1"))
            # SPA_PARAM_Buffers (CPU-readable RGB), SPA_PARAM_Meta (cursor and bitmap).
            memory_types = (1 << MEM_PTR) | (1 << MEM_FD)
            params = (ct.c_char_p * 2)(pod(0x40004, 5, (6, 4, memory_types)),
                                       pod(0x40005, 6, (1, 3, CURSOR), (2, 4, 48 + 384**2 * 4)))
            if self.pw.pw_stream_update_params(self.stream, params, 2) < 0:
                raise RuntimeError("Cannot request cursor metadata")
        except (ValueError, RuntimeError, struct.error, GLib.Error):
            GLib.idle_add(self.disconnected)

    def process(self, _):
        buf = self.pw.pw_stream_dequeue_buffer(self.stream)
        if not buf:
            return
        try:
            self.receive(buf[0].contents)
        except (ValueError, RuntimeError, GLib.Error):
            GLib.idle_add(self.disconnected)
        finally:
            self.pw.pw_stream_queue_buffer(self.stream, buf)

    def control(self, _pipe, enabled):
        self.pw.pw_thread_loop_lock(self.thread)
        try:
            self.enabled = enabled
            self.sent = None
            self.draw()
        finally:
            self.pw.pw_thread_loop_unlock(self.thread)

    def changed(self):
        shape = self.shape
        if shape is self.sent:
            return None
        self.sent = shape
        return cursor_packet(*shape) if shape else b"\0"

    def update_cursor(self, meta):
        # SPA offsets are relative to their enclosing cursor/bitmap. A
        # position-only update references the most recent bitmap and hotspot.
        if not meta.data or meta.size < 28:
            return
        ident, _, x, y, hx, hy, offset = struct.unpack("IIiiiiI", ct.string_at(meta.data, 28))
        self.position = (x, y) if ident else None
        if not ident or not 28 <= offset <= meta.size - 20:
            return
        fmt, w, h, stride, start = struct.unpack("IIIiI", ct.string_at(meta.data + offset, 20))
        if (fmt not in (BGRA, RGBA) or not (0 < w <= 384 and 0 < h <= 384)
                or not (0 <= hx < w and 0 <= hy < h) or stride < w * 4 or start < 20
                or offset + start + (h - 1) * stride + w * 4 > meta.size):
            self.shape = None
            return
        base = meta.data + offset + start
        rgba = bytearray().join(ct.string_at(base + row * stride, w * 4) for row in range(h))
        if fmt == BGRA:
            rgba[0::4], rgba[2::4] = rgba[2::4], rgba[0::4]
        self.shape = (cursor_pixbuf(rgba, w, h), hx, hy) if any(rgba[3::4]) else None

    def receive(self, buf):
        previous = self.shape
        for i in range(buf.n_metas):
            if buf.metas[i].type == CURSOR:
                self.update_cursor(buf.metas[i])
        data = buf.datas[0] if buf.n_datas else None
        chunk = data.chunk.contents if data and data.chunk else None
        if chunk and chunk.size and not (chunk.flags & 2):
            row = self.w * 4
            size = (self.h - 1) * chunk.stride + row
            if (data.type not in (MEM_PTR, MEM_FD) or not data.data or chunk.flags & 1 or chunk.stride < row
                    or size > chunk.size or chunk.offset + size > data.maxsize):
                return
            # The portal reuses mapped memory as soon as the buffer is returned.
            self.frame = Gst.Buffer.new_allocate(None, row * self.h, None)
            with self.frame.map(Gst.MapFlags.WRITE) as mapped:
                out = ct.addressof(ct.c_char.from_buffer(mapped.data))
                src = data.data + chunk.offset
                if chunk.stride == row:
                    ct.memmove(out, src, size)
                else:
                    for y in range(self.h):
                        ct.memmove(out + y * row, src + y * chunk.stride, row)
        elif self.enabled and self.shape is previous:
            return
        self.draw()

    def draw(self):
        # A mode switch or cursor-only update can arrive on a static desktop.
        # Reuse the unmodified image with a fresh timestamp for the overlay.
        if self.frame is None:
            return
        if not self.enabled and self.shape and self.position:
            image, hx, hy = self.shape
            x, y = self.position
            self.overlay.set_properties(pixbuf=image.copy(), offset_x=x - hx, offset_y=y - hy, alpha=1.0)
        else:
            self.overlay.set_property("alpha", 0.0)
        buf = self.frame.copy_region(Gst.BufferCopyFlags.MEMORY, 0, self.frame.get_size())
        self.src.emit("push-buffer", buf)
