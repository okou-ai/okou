import { createStore } from "ccstate";
import { delay } from "signal-timers";
import { monotonicNow } from "../time.ts";
import {
  detach,
  Reason,
  resetSignal,
  waitLoopUntil,
} from "../../signals/utils.ts";

// Frames are replaceable only *after* decoding. Dropping a delta before then
// would corrupt the desktop until the next key frame.
type Request =
  | {
      surface: OffscreenCanvas;
      codec: number;
      feedback: boolean;
    }
  | { resume: true }
  | { key: boolean; data: ArrayBuffer };

const scope = globalThis as unknown as {
  addEventListener(
    type: "message",
    listener: (event: MessageEvent<Request>) => void,
  ): void;
  postMessage(status: "paint" | "ack" | "recover" | "error"): void;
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
  let latest: VideoFrame | undefined;
  let first = true;
  return (picture?: VideoFrame) => {
    const previous = latest;
    latest = picture;
    previous?.close();
    if (previous || !picture) {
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

// Only watch outstanding decodes. A static desktop can be silent indefinitely.
function playback(
  { surface, codec, feedback }: Extract<Request, { surface: OffscreenCanvas }>,
  resetRecovery: () => AbortSignal,
  signal: AbortSignal,
) {
  const draw = renderer(surface);
  const config = {
    codec: codec === 2 ? "hvc1.1.6.L153.B0" : "avc1.42e02a",
    optimizeForLatency: true,
  };
  let timestamp = 0;
  let firstTimestamp = 0;
  let pending = 0;
  let deadline = 0;
  let watching = false;
  let waiting = false;
  let retrying = false;

  // At most one alarm per stall window, even at 120 fps.
  async function checkProgress() {
    await waitLoopUntil(
      () => {
        const remaining = Math.ceil(deadline - monotonicNow());
        return !pending || remaining <= 0 || { nextIntervalMs: remaining };
      },
      0,
      signal,
    );
    signal.throwIfAborted();
    watching = false;
    if (pending) {
      recover();
    }
  }

  function watch() {
    deadline = monotonicNow() + 750;
    if (!watching) {
      watching = true;
      detach(checkProgress(), Reason.Daemon);
    }
  }

  function recover() {
    if (waiting) {
      return;
    }
    if (!feedback || retrying) {
      fail();
      return;
    }
    waiting = true;
    retrying = true;
    firstTimestamp = timestamp;
    pending = 0;
    draw();
    if (decoder.state !== "closed") {
      decoder.reset();
    }
    scope.postMessage("recover");
    detach(watchRecovery(resetRecovery()), Reason.Daemon);
  }

  async function watchRecovery(recovery: AbortSignal) {
    await delay(10_000, { signal: recovery });
    recovery.throwIfAborted();
    fail();
  }

  function output(frame: VideoFrame) {
    if (waiting || frame.timestamp < firstTimestamp) {
      frame.close();
      return;
    }
    if (retrying) {
      resetRecovery();
      retrying = false;
    }
    pending -= 1;
    if (feedback && pending > 0) {
      watch();
    }
    draw(frame);
    scope.postMessage("ack");
  }

  // WebCodecs can reject a key-marked chunk synchronously instead of
  // invoking the decoder's error callback. Keep other worker faults fatal.
  globalThis.addEventListener("error", (event) => {
    const error: unknown = event.error;
    if (
      pending > 0 &&
      error instanceof DOMException &&
      error.name === "DataError"
    ) {
      event.preventDefault();
      recover();
    }
  });

  let decoder = new VideoDecoder({ output, error: recover });
  decoder.configure(config);
  return (message: Exclude<Request, { surface: OffscreenCanvas }>) => {
    if ("resume" in message) {
      // This message follows all old-epoch chunks on the worker's FIFO.
      if (decoder.state === "closed") {
        decoder = new VideoDecoder({ output, error: recover });
      }
      decoder.configure(config);
      waiting = false;
      return;
    }
    if (waiting) {
      return;
    }
    if (decoder.state !== "configured") {
      recover();
      return;
    }
    pending += 1;
    if (feedback && pending === 1) {
      watch();
    }
    const chunk = new EncodedVideoChunk({
      type: message.key ? "key" : "delta",
      timestamp: timestamp++,
      data: message.data,
    });
    decoder.decode(chunk);
  };
}

function listen() {
  // Each surface owns a dedicated worker. Terminating it ends all its timers.
  const store = createStore();
  const resetPlayback$ = resetSignal();
  const resetRecovery$ = resetSignal();
  let decode: ReturnType<typeof playback> | undefined;
  globalThis.addEventListener("unhandledrejection", fail);
  scope.addEventListener("message", ({ data }) => {
    if ("surface" in data) {
      const signal = store.set(resetPlayback$);
      decode = playback(
        data,
        () => {
          return store.set(resetRecovery$, signal);
        },
        signal,
      );
    } else {
      decode?.(data);
    }
  });
}
listen();
