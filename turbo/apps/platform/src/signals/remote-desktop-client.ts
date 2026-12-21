import {
  startClipboard,
  type ClipboardEvents,
} from "../lib/desktop/clipboard.ts";
import { desktopInput, mergeInput } from "../lib/desktop/input.ts";
import { desktopCapabilities } from "./remote-desktop-video.ts";
import { interactiveChannel } from "@okouai/core/node-tunnel/browser";
import type {
  NodeTunnelStream,
  NodeTunnelSession,
} from "@okouai/core/node-tunnel/session";
import { monitorDesktop, type DesktopStats } from "./remote-desktop-stats.ts";

export type DesktopPhase =
  | "connecting"
  | "connectionFailed"
  | "watching"
  | "controlling"
  | "denied"
  | "offline"
  | "unsupported"
  | "nativeUnavailable"
  | "disconnected";

// Wire order of bits 3–4 in OKS2. Zero retains the transport's default.
export const captureHeights = [0, 1080, 1440, 2160] as const;
export type CaptureHeight = (typeof captureHeights)[number];

export interface DesktopClient {
  readonly resolution: CaptureHeight;
  clipboard(signal: AbortSignal, events: ClipboardEvents): void;
  control(enabled: boolean): void;
  monitor(signal: AbortSignal, publish: (stats: DesktopStats) => void): void;
}

// Serialize input and bound the queue if the link stops draining.
function sender(
  channel: ReturnType<typeof interactiveChannel>,
  stop: () => void,
  signal: AbortSignal,
) {
  let pending = Promise.resolve();
  let queued = 0;
  let tail:
    { data: Uint8Array<ArrayBuffer>; merge: "motion" | "scroll" } | undefined;
  async function writeAfter(
    previous: Promise<void>,
    data: Uint8Array<ArrayBuffer>,
  ) {
    await previous;
    if (tail?.data === data) {
      tail = undefined;
    }
    if (!signal.aborted) {
      const [outcome] = await Promise.allSettled([channel.write(data)]);
      if (outcome.status === "rejected") {
        stop();
      }
    }
    queued -= data.length;
  }
  return (data: Uint8Array<ArrayBuffer>, merge?: "motion" | "scroll") => {
    if (merge && tail?.merge === merge && mergeInput(tail.data, data)) {
      return;
    }
    // Leave the leading packet alone even for a synchronous burst.
    tail = merge && queued > 0 ? { data, merge } : undefined;
    queued += data.length;
    if (queued > 64 * 1024) {
      stop();
      return;
    }
    pending = writeAfter(pending, data);
  };
}

type Channel = ReturnType<typeof interactiveChannel>;

async function negotiate(
  channel: Channel,
  resolution: CaptureHeight,
  nativeCodecs?: number,
) {
  if (new TextDecoder().decode(await channel.read(4)) !== "OKS2") {
    throw new Error("Unsupported desktop protocol");
  }
  const flags =
    (nativeCodecs ?? (await desktopCapabilities())) |
    (captureHeights.indexOf(resolution) << 3);
  await channel.write(Uint8Array.of(flags));
  const header = new DataView((await channel.read(6)).buffer);
  const width = header.getUint16(0);
  const height = header.getUint16(2);
  const codec = header.getUint8(4);
  if (
    !width ||
    width > 3840 ||
    !height ||
    height > 2160 ||
    (codec !== 1 && codec !== 2) ||
    !(flags & codec)
  ) {
    throw new Error("Invalid desktop display");
  }
  return { codec, width, height, localCursor: header.getUint8(5) === 1 };
}

async function receiveFrames(
  channel: Channel,
  decode: (data: ArrayBuffer, key: boolean) => void | Promise<void>,
  input: ReturnType<typeof desktopInput>,
  send: ReturnType<typeof sender>,
  lifetime: AbortSignal,
) {
  while (!lifetime.aborted) {
    const packet = new DataView((await channel.read(5)).buffer);
    const kind = packet.getUint8(0);
    const size = packet.getUint32(1);
    if (kind === 0 && !size) {
      send(Uint8Array.of(0));
    } else if (kind === 3 && size <= 65_536) {
      input.shape(await channel.read(size));
    } else if ((kind === 1 || kind === 2) && size && size <= 16 * 1024 * 1024) {
      const data = (await channel.read(size)).buffer;
      await decode(data, kind === 1);
    } else {
      throw new Error("Invalid desktop packet");
    }
  }
}

function createDisplay(width: number, height: number, lifetime: AbortSignal) {
  const canvas = document.createElement("canvas");
  canvas.setAttribute("role", "application");
  canvas.width = width;
  canvas.height = height;
  canvas.style.width = `min(100cqw, ${(100 * width) / height}cqh)`;
  canvas.style.aspectRatio = `${width}/${height}`;
  lifetime.addEventListener(
    "abort",
    () => {
      return canvas.remove();
    },
    { once: true },
  );
  return canvas;
}

function workerDecoder(
  element: HTMLElement,
  canvas: HTMLCanvasElement,
  codec: number,
  send: ReturnType<typeof sender>,
  owner: { lifetime: AbortSignal; stop: () => void },
) {
  const worker = new Worker(
    new URL("../lib/desktop/desktop-video-worker.ts", import.meta.url),
    { type: "module" },
  );
  owner.lifetime.addEventListener(
    "abort",
    () => {
      return worker.terminate();
    },
    {
      once: true,
    },
  );
  listenWorker(worker, element, send, owner.stop);
  const surface = canvas.transferControlToOffscreen();
  worker.postMessage({ surface, codec }, [surface]);
  return (data: ArrayBuffer, key: boolean) => {
    worker.postMessage({ data, key }, [data]);
  };
}

function desktopTraffic(
  channel: Channel,
  { width, height, codec }: { width: number; height: number; codec: number },
) {
  return {
    width,
    height,
    codec: codec === 1 ? "H.264" : "HEVC",
    get received() {
      return channel.received;
    },
    get sent() {
      return channel.sent;
    },
  };
}

function listenWorker(
  worker: Worker,
  element: HTMLElement,
  send: ReturnType<typeof sender>,
  stop: () => void,
) {
  worker.addEventListener("error", stop);
  worker.addEventListener("messageerror", stop);
  worker.addEventListener("message", ({ data }: MessageEvent<unknown>) => {
    if (data === "paint") {
      element.dispatchEvent(new Event("desktop-frame"));
    } else if (data === "ack") {
      send(Uint8Array.of(0));
    } else {
      stop();
    }
  });
}

interface DesktopOptions {
  readonly session: NodeTunnelSession;
  readonly stream: NodeTunnelStream;
  close(): void;
  ensureFresh(): Promise<void>;
  readonly grantId: string;
  readonly resolution: CaptureHeight;
  readonly watching: boolean;
  // A native viewer supplies its own display. Resolve only after decoding:
  // OKS2 grants the host another frame for each acknowledgement.
  readonly nativeVideo?: {
    readonly codecs: 1 | 2 | 3;
    decode(data: ArrayBuffer, codec: number, key: boolean): Promise<void>;
  };
}

export async function runDesktopClient(
  options: DesktopOptions,
  element: HTMLElement,
  { lifetime, stop }: { lifetime: AbortSignal; stop: () => void },
  update: (phase: DesktopPhase, client?: DesktopClient) => void,
) {
  let failure: DesktopPhase = "connectionFailed";
  async function run() {
    const { session, stream, close } = options;
    if (lifetime.aborted) {
      close();
      return;
    }
    lifetime.addEventListener("abort", close, { once: true });
    failure = "nativeUnavailable";
    const channel = interactiveChannel(stream);
    const { resolution, nativeVideo } = options;
    const { codec, width, height, localCursor } = await negotiate(
      channel,
      resolution,
      nativeVideo?.codecs,
    );
    lifetime.throwIfAborted();
    const send = sender(channel, stop, lifetime);
    // OKS2 selects the in-stream video channel with a zero-length offer.
    await channel.write(new Uint8Array(4));
    lifetime.throwIfAborted();
    const canvas = createDisplay(width, height, lifetime);
    const input = desktopInput(
      canvas,
      localCursor && !window.matchMedia("(pointer: coarse)").matches,
      send,
      lifetime,
      // Linux uses X11 wheel buttons. Only macOS accepts pixel deltas.
      session.welcome.screenFeatures?.includes("pixelScroll") ?? false,
    );
    const traffic = desktopTraffic(channel, {
      width,
      height,
      codec,
    });
    const client: DesktopClient = {
      resolution,
      clipboard(owner, events) {
        startClipboard(
          {
            session,
            grantId: options.grantId,
            ensureFresh: options.ensureFresh,
            canvas,
            input,
            ...events,
          },
          AbortSignal.any([lifetime, owner]),
        );
      },
      monitor(owner, publish) {
        monitorDesktop(
          element,
          session,
          traffic,
          AbortSignal.any([owner, lifetime]),
          publish,
        );
      },
      control(enabled) {
        input.control(enabled);
        if (enabled) {
          canvas.focus({ preventScroll: true });
        } else {
          canvas.blur();
        }
        update(enabled ? "controlling" : "watching", client);
      },
    };
    element.append(canvas);
    const decode = nativeVideo
      ? async (data: ArrayBuffer, key: boolean) => {
          await nativeVideo.decode(data, codec, key);
          if (!lifetime.aborted) {
            send(Uint8Array.of(0));
          }
        }
      : workerDecoder(element, canvas, codec, send, { lifetime, stop });
    // Connecting must not redirect typing from the chat. Only click or an
    // explicit switch to control focuses the remote desktop.
    input.control(!options.watching);
    failure = "disconnected";
    update(options.watching ? "watching" : "controlling", client);
    await receiveFrames(channel, decode, input, send, lifetime);
  }
  await Promise.allSettled([run()]);
  stop();
  update(failure);
}
