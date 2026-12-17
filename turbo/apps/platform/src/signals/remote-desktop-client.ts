import {
  startClipboard,
  type ClipboardEvents,
} from "../lib/desktop/clipboard.ts";
import { desktopInput, mergeInput } from "../lib/desktop/input.ts";
import { desktopCapabilities, desktopVideo } from "./remote-desktop-video.ts";
import {
  openBrowserService,
  secureDesktopStream,
  UnsupportedServiceError,
} from "@okouai/core/node-tunnel/browser";
import type {
  NodeTunnelPipeGrant,
  NodeTunnelTicket,
} from "@okouai/api-contracts/contracts/node-tunnel";
import { monitorDesktop, type DesktopStats } from "./remote-desktop-stats.ts";

export type DesktopPhase =
  | "connecting"
  | "connectionFailed"
  | "watching"
  | "controlling"
  | "denied"
  | "offline"
  | "expired"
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

// Serialize AES-GCM counters and bound queued input if the link stops draining.
function sender(
  secure: Awaited<ReturnType<typeof secureDesktopStream>>,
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
      const [outcome] = await Promise.allSettled([secure.write(data)]);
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

type Channel = Awaited<ReturnType<typeof secureDesktopStream>>;

async function negotiate(
  secure: Channel,
  direct: boolean,
  resolution: CaptureHeight,
) {
  if (new TextDecoder().decode(await secure.read(4)) !== "OKS2") {
    throw new Error("Unsupported desktop protocol");
  }
  const flags =
    (await desktopCapabilities(direct)) |
    (captureHeights.indexOf(resolution) << 3);
  await secure.write(Uint8Array.of(flags));
  const header = new DataView((await secure.read(6)).buffer);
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
  return { flags, codec, width, height, localCursor: header.getUint8(5) === 1 };
}

async function receiveFrames(
  secure: Channel,
  worker: Worker,
  input: ReturnType<typeof desktopInput>,
  send: ReturnType<typeof sender>,
  { direct, lifetime }: { direct: boolean; lifetime: AbortSignal },
) {
  while (!lifetime.aborted) {
    const packet = new DataView((await secure.read(5)).buffer);
    const kind = packet.getUint8(0);
    const size = packet.getUint32(1);
    if (kind === 0 && !size && !direct) {
      send(Uint8Array.of(0));
    } else if (kind === 3 && size <= 65_536) {
      input.shape(await secure.read(size));
    } else if (
      !direct &&
      (kind === 1 || kind === 2) &&
      size &&
      size <= 16 * 1024 * 1024
    ) {
      const data = (await secure.read(size)).buffer;
      worker.postMessage({ data, key: kind === 1 }, [data]);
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
  const worker = new Worker(
    new URL("../lib/desktop/desktop-video-worker.ts", import.meta.url),
    { type: "module" },
  );
  lifetime.addEventListener(
    "abort",
    () => {
      worker.terminate();
      canvas.remove();
    },
    { once: true },
  );
  return { canvas, worker };
}

function desktopTraffic(
  secure: Channel,
  video: Awaited<ReturnType<typeof desktopVideo>>,
  direct: boolean,
  v3TransportPath: string | undefined,
  { width, height, codec }: { width: number; height: number; codec: number },
) {
  return {
    width,
    height,
    codec: codec === 1 ? "H.264" : "HEVC",
    transport: video
      ? "RTP"
      : v3TransportPath !== undefined
        ? v3TransportPath === "direct"
          ? "QUIC"
          : "QUIC-relay"
        : direct
          ? "DataChannel"
          : "relay",
    get bufferMs() {
      return video?.bufferMs;
    },
    get decodeMs() {
      return video?.decodeMs;
    },
    get received() {
      return secure.received + (video?.received ?? 0);
    },
    get sent() {
      return secure.sent;
    },
  };
}

function listenWorker(
  worker: Worker,
  element: HTMLElement,
  send: ReturnType<typeof sender>,
  stop: () => void,
  direct: boolean,
) {
  worker.addEventListener("error", stop);
  worker.addEventListener("messageerror", stop);
  worker.addEventListener("message", ({ data }: MessageEvent<unknown>) => {
    if (data === "paint") {
      element.dispatchEvent(new Event("desktop-frame"));
    } else if (data === "ack" && !direct) {
      send(Uint8Array.of(0));
    } else {
      stop();
    }
  });
}

type DesktopOptions = (
  | {
      readonly authorization: NodeTunnelTicket;
      readonly grant: NodeTunnelPipeGrant;
    }
  | {
      readonly paired: Awaited<ReturnType<typeof openBrowserService>> & {
        close(): void;
        ensureFresh(): Promise<void>;
      };
    }
) & {
  readonly pairingKey: string;
  readonly resolution: CaptureHeight;
  readonly watching: boolean;
};

export async function runDesktopClient(
  options: DesktopOptions,
  version: string,
  element: HTMLElement,
  { lifetime, stop }: { lifetime: AbortSignal; stop: () => void },
  update: (phase: DesktopPhase, client?: DesktopClient) => void,
) {
  let failure: DesktopPhase = "connectionFailed";
  async function run() {
    const { session, stream, direct } =
      "paired" in options
        ? options.paired
        : await openBrowserService({
            ...options,
            version,
            target: "svc:screen",
            signal: lifetime,
          });
    const close = () => {
      if ("paired" in options) {
        options.paired.close();
      } else {
        session.close();
      }
    };
    if (lifetime.aborted) {
      close();
      return;
    }
    lifetime.addEventListener("abort", close, { once: true });
    failure = "nativeUnavailable";
    const secure = await secureDesktopStream(
      stream,
      options.pairingKey,
      "okou-screen-v2",
    );
    const isV3 = Boolean(session.welcome.endpointId);
    const { resolution } = options;
    const { flags, codec, width, height, localCursor } = await negotiate(
      secure,
      // Grouped sessions and Tunnel v3 carry encoded frames in their encrypted
      // stream (WebCodecs) without creating an RTCPeerConnection.
      direct && !("paired" in options) && !isV3,
      resolution,
    );
    lifetime.throwIfAborted();
    const send = sender(secure, stop, lifetime);
    const video = await desktopVideo(secure, flags, codec, lifetime, {
      stop,
      feedback: send,
    });
    lifetime.throwIfAborted();
    const { canvas, worker } = createDisplay(width, height, lifetime);
    const input = desktopInput(
      canvas,
      localCursor && !window.matchMedia("(pointer: coarse)").matches,
      send,
      lifetime,
      // Linux uses X11 wheel buttons. Only macOS accepts pixel deltas.
      session.welcome.screenFeatures?.includes("pixelScroll") ?? false,
    );
    const traffic = desktopTraffic(
      secure,
      video,
      direct,
      isV3 ? (session.welcome.transportPath ?? "relay") : undefined,
      {
        width,
        height,
        codec,
      },
    );
    const client: DesktopClient = {
      resolution,
      clipboard(owner, events) {
        startClipboard(
          {
            session,
            pairingKey: options.pairingKey,
            ensureFresh:
              "paired" in options ? options.paired.ensureFresh : undefined,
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
    listenWorker(worker, element, send, stop, Boolean(video));
    element.append(canvas);
    const surface = canvas.transferControlToOffscreen();
    worker.postMessage(
      { surface, codec, stream: video?.stream },
      video ? [surface, video.stream] : [surface],
    );
    // Connecting must not redirect typing from the chat. Only click or an
    // explicit switch to control focuses the remote desktop.
    input.control(!options.watching);
    failure = "disconnected";
    update(options.watching ? "watching" : "controlling", client);
    await receiveFrames(secure, worker, input, send, {
      direct: Boolean(video),
      lifetime,
    });
  }
  const [outcome] = await Promise.allSettled([run()]);
  stop();
  update(
    outcome.status === "rejected" &&
      outcome.reason instanceof UnsupportedServiceError
      ? "unsupported"
      : failure,
  );
}
