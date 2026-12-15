// A single renderer for the received video track and in-tunnel access units.
// Frames are replaceable only *after* decoding. Dropping a delta before then
// would corrupt the desktop until the next key frame.
type Picture = VideoFrame | ImageBitmap;
type Request =
  | {
      surface: OffscreenCanvas;
      codec: number;
      stream?: ReadableStream<VideoFrame>;
    }
  | { key: boolean; data: ArrayBuffer };

const scope = globalThis as unknown as {
  addEventListener(
    type: "message",
    listener: (event: MessageEvent<Request>) => Promise<void>,
  ): void;
  postMessage(status: "paint" | "ack" | "error"): void;
  requestAnimationFrame(callback: () => void): number;
};

function renderer(surface: OffscreenCanvas) {
  const gl = surface.getContext("webgl2", {
    alpha: false,
    antialias: false,
    depth: false,
  });
  if (!gl) {
    throw new Error("Desktop requires WebGL2");
  }
  const program = gl.createProgram();
  for (const [type, code] of [
    [
      gl.VERTEX_SHADER,
      `out vec2 uv;
       void main() {
         vec2 corner = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
         uv = vec2(corner.x, 1.0 - corner.y);
         gl_Position = vec4(corner * 2.0 - 1.0, 0.0, 1.0);
       }`,
    ],
    [
      gl.FRAGMENT_SHADER,
      `precision highp float;
       in vec2 uv;
       uniform sampler2D image;
       out vec4 color;
       void main() { color = texture(image, uv); }`,
    ],
  ] as const) {
    const shader = gl.createShader(type);
    if (!shader) {
      throw new Error("Desktop shader unavailable");
    }
    gl.shaderSource(shader, "#version 300 es\n" + code);
    gl.compileShader(shader);
    gl.attachShader(program, shader);
  }
  gl.linkProgram(program);
  if (!gl.getProgramParameter(program, gl.LINK_STATUS)) {
    throw new Error("Desktop shader failed");
  }
  gl.useProgram(program);
  gl.bindTexture(gl.TEXTURE_2D, gl.createTexture());
  gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.LINEAR);
  gl.texStorage2D(gl.TEXTURE_2D, 1, gl.RGBA8, surface.width, surface.height);
  surface.addEventListener("webglcontextlost", fail);
  let latest: Picture | undefined;
  let first = true;
  return (picture: Picture) => {
    const previous = latest;
    latest = picture;
    if (previous) {
      previous.close();
      return;
    }
    scope.requestAnimationFrame(() => {
      const frame = latest;
      latest = undefined;
      if (!frame) {
        return;
      }
      gl.texSubImage2D(
        gl.TEXTURE_2D,
        0,
        0,
        0,
        gl.RGBA,
        gl.UNSIGNED_BYTE,
        frame,
      );
      frame.close();
      gl.drawArrays(gl.TRIANGLES, 0, 3);
      if (first && gl.getError() !== gl.NO_ERROR) {
        fail();
        return;
      }
      first = false;
      scope.postMessage("paint");
    });
  };
}

function fail() {
  scope.postMessage("error");
}

async function readTrack(
  stream: ReadableStream<VideoFrame>,
  draw: (frame: Picture) => void,
) {
  const reader = stream.getReader();
  for (;;) {
    const { value, done } = await reader.read();
    if (done) {
      return;
    }
    draw(value);
  }
}

function listen() {
  let decode:
    ((bytes: ArrayBuffer, key: boolean) => void | Promise<void>) | undefined;

  async function start({
    surface,
    codec,
    stream,
  }: Extract<Request, { surface: OffscreenCanvas }>) {
    const draw = renderer(surface);
    if (stream) {
      await readTrack(stream, draw);
      fail();
      return;
    }
    function output(frame: Picture) {
      draw(frame);
      scope.postMessage("ack");
    }
    if (codec === 3) {
      // Linux desktops with only the GStreamer JPEG plugin.
      let sequence = 0;
      let latest = 0;
      decode = async (bytes) => {
        const id = ++sequence;
        const picture = await createImageBitmap(
          new Blob([bytes], { type: "image/jpeg" }),
        );
        if (id < latest) {
          picture.close();
          scope.postMessage("ack");
          return;
        }
        latest = id;
        output(picture);
      };
      return;
    }
    const decoder = new VideoDecoder({ output, error: fail });
    decoder.configure({
      codec: codec === 2 ? "hvc1.1.6.L153.B0" : "avc1.42e02a",
      optimizeForLatency: true,
    });
    let timestamp = 0;
    decode = (data, key) => {
      decoder.decode(
        new EncodedVideoChunk({
          type: key ? "key" : "delta",
          timestamp: timestamp++,
          data,
        }),
      );
    };
  }

  globalThis.addEventListener("unhandledrejection", fail);
  scope.addEventListener("message", async ({ data }) => {
    if ("surface" in data) {
      await start(data);
    } else {
      await decode?.(data.data, data.key);
    }
  });
}
listen();
