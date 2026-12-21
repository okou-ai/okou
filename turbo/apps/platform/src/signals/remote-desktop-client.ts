import {
  startClipboard,
  type ClipboardEvents,
} from "../lib/desktop/clipboard.ts";
import {
  displayCommand,
  readDisplays,
  type DesktopDisplays,
} from "../lib/desktop/displays.ts";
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

export interface DisplayMenu {
  readonly displays: DesktopDisplays["displays"];
  readonly selected: number;
  readonly ready: boolean;
}

export interface DesktopClient {
  readonly resolution: CaptureHeight;
  clipboard(signal: AbortSignal, events: ClipboardEvents): void;
  control(enabled: boolean): void;
  selectDisplay(id: number): void;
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
  switching: boolean,
) {
  if (new TextDecoder().decode(await channel.read(4)) !== "OKS2") {
    throw new Error("Unsupported desktop protocol");
  }
  const flags =
    (await desktopCapabilities()) |
    (captureHeights.indexOf(resolution) << 3) |
    (switching ? 32 : 0);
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
  video: {
    configure: ((next: DesktopDisplays) => void) | undefined;
    picture(data: ArrayBuffer, key: boolean): void;
    shape(data: Uint8Array<ArrayBuffer>): void;
  },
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
      video.shape(await channel.read(size));
    } else if (
      kind === 4 &&
      video.configure &&
      size >= 16 &&
      size <= 16 + 64 * 9 &&
      (size - 16) % 9 === 0
    ) {
      const next = readDisplays(await channel.read(size));
      lifetime.throwIfAborted();
      video.configure(next);
    } else if ((kind === 1 || kind === 2) && size && size <= 16 * 1024 * 1024) {
      const data = (await channel.read(size)).buffer;
      video.picture(data, kind === 1);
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
  listenWorker(worker, element, send, owner);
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
  { lifetime, stop }: { lifetime: AbortSignal; stop: () => void },
) {
  worker.addEventListener("error", stop, { signal: lifetime });
  worker.addEventListener("messageerror", stop, { signal: lifetime });
  worker.addEventListener("message", ({ data }: MessageEvent<unknown>) => {
    if (lifetime.aborted) {
      return;
    }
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
  resetSurface(): AbortSignal;
  displays(menu: DisplayMenu): void;
}

interface SurfaceOptions {
  readonly width: number;
  readonly height: number;
  readonly element: HTMLElement;
  readonly localCursor: boolean;
  readonly session: NodeTunnelSession;
  readonly send: ReturnType<typeof sender>;
  readonly codec: number;
  readonly switching: boolean;
  stop(): void;
}

function startSurface(
  surface: SurfaceOptions,
  w: number,
  h: number,
  signal: AbortSignal,
  onReady: (
    canvas: HTMLCanvasElement,
    input: ReturnType<typeof desktopInput>,
  ) => void,
) {
  const { element, localCursor, session, send, codec, stop, switching } =
    surface;
  const canvas = createDisplay(w, h, signal);
  const input = desktopInput(
    canvas,
    localCursor && !window.matchMedia("(pointer: coarse)").matches,
    send,
    signal,
    session.welcome.screenFeatures?.includes("pixelScroll") ?? false,
  );
  element.append(canvas);
  const decode = workerDecoder(element, canvas, codec, send, {
    lifetime: signal,
    stop,
  });
  let first = true;
  let ready = !switching;
  if (!ready) {
    element.addEventListener(
      "desktop-frame",
      () => {
        ready = true;
        onReady(canvas, input);
      },
      { once: true, signal },
    );
  }
  return {
    canvas,
    input,
    signal,
    get ready() {
      return ready;
    },
    picture(data: ArrayBuffer, key: boolean) {
      if (first && !key) {
        throw new Error("Expected desktop keyframe");
      }
      first = false;
      return decode(data, key);
    },
  };
}

function desktopServices(
  options: DesktopOptions,
  { element, session }: SurfaceOptions,
  traffic: ReturnType<typeof desktopTraffic>,
  lifetime: AbortSignal,
  current: () => ReturnType<typeof startSurface> | undefined,
): Pick<DesktopClient, "clipboard" | "monitor"> {
  return {
    clipboard(owner, events) {
      const surface = current();
      if (!surface?.ready) {
        return;
      }
      startClipboard(
        {
          session,
          grantId: options.grantId,
          ensureFresh: options.ensureFresh,
          canvas: surface.canvas,
          input: surface.input,
          ...events,
        },
        AbortSignal.any([surface.signal, owner]),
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
  };
}

// Each stream owns one selection sequence. The menu follows the last request
// while capture and input wait for the matching host reply and a new picture.
function desktopTargets(update: DesktopOptions["displays"]) {
  let catalog: DesktopDisplays | undefined;
  let pending: number | undefined;
  let selection = 0;
  return {
    get awaitingSelection() {
      return pending !== undefined;
    },
    select(id: number) {
      if (
        !catalog ||
        id === (pending ?? catalog.active) ||
        !catalog.displays.some((display) => {
          return display.id === id;
        })
      ) {
        return false;
      }
      pending = id;
      selection += 1;
      return true;
    },
    configure(next: DesktopDisplays) {
      if (next.selection < selection) {
        return false;
      }
      if (next.selection > selection) {
        throw new Error("Unexpected desktop selection");
      }
      const changed = next.epoch !== catalog?.epoch;
      pending = undefined;
      catalog = next;
      return changed;
    },
    publish(surface: ReturnType<typeof startSurface> | undefined) {
      if (catalog) {
        update({
          displays: catalog.displays,
          selected: pending ?? catalog.active,
          ready: surface?.ready ?? false,
        });
      }
    },
  };
}

async function streamDesktop(
  options: DesktopOptions,
  settings: SurfaceOptions,
  channel: Channel,
  lifetime: AbortSignal,
  update: (phase: DesktopPhase, client?: DesktopClient) => void,
) {
  const { width, height, codec, send, switching } = settings;
  let signal = options.resetSurface();
  const traffic = desktopTraffic(channel, { width, height, codec });
  let controlling = !options.watching;
  const targets = desktopTargets(options.displays);
  let restoreFocus = false;
  let surface: ReturnType<typeof startSurface> | undefined;
  const client: DesktopClient = {
    resolution: options.resolution,
    selectDisplay(id) {
      if (targets.select(id)) {
        retireSurface();
        send(displayCommand(4, id));
        targets.publish(surface);
      }
    },
    ...desktopServices(options, settings, traffic, lifetime, () => {
      return surface;
    }),
    control(enabled) {
      controlling = enabled;
      if (surface?.ready) {
        surface.input.control(enabled);
        if (enabled) {
          surface.canvas.focus({ preventScroll: true });
        } else {
          surface.canvas.blur();
        }
      }
      publish();
    },
  };
  function publish() {
    update(controlling ? "controlling" : "watching", client);
  }
  function retireSurface() {
    if (surface) {
      restoreFocus = document.activeElement === surface.canvas;
      surface.input.control(false);
      signal = options.resetSurface();
      surface = undefined;
      publish();
    }
  }
  function onReady(
    canvas: HTMLCanvasElement,
    input: ReturnType<typeof desktopInput>,
  ) {
    input.control(controlling);
    if (
      restoreFocus &&
      controlling &&
      document.activeElement === document.body
    ) {
      canvas.focus({ preventScroll: true });
    }
    restoreFocus = false;
    targets.publish(surface);
    publish();
  }
  function configure(next: DesktopDisplays) {
    const changed = targets.configure(next);
    if (changed) {
      retireSurface();
    }
    if (changed && next.active) {
      traffic.width = next.width;
      traffic.height = next.height;
      surface = startSurface(
        settings,
        next.width,
        next.height,
        signal,
        onReady,
      );
      send(displayCommand(6, next.epoch));
    }
    targets.publish(surface);
  }
  if (!switching) {
    surface = startSurface(settings, width, height, signal, onReady);
    surface.input.control(controlling);
  }
  publish();
  await receiveFrames(
    channel,
    {
      configure: switching ? configure : undefined,
      shape(data) {
        surface?.input.shape(data);
      },
      picture(data, key) {
        if (surface) {
          return surface.picture(data, key);
        }
        if (targets.awaitingSelection) {
          // Retire pictures already in flight before our SELECT arrived.
          send(Uint8Array.of(0));
          return;
        }
        throw new Error("Unexpected desktop picture");
      },
    },
    send,
    lifetime,
  );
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
    const { resolution } = options;
    const switching =
      session.welcome.screenFeatures?.includes("displaySwitchV1") ?? false;
    const { codec, width, height, localCursor } = await negotiate(
      channel,
      resolution,
      switching,
    );
    lifetime.throwIfAborted();
    const send = sender(channel, stop, lifetime);
    // OKS2 selects the in-stream video channel with a zero-length offer.
    await channel.write(new Uint8Array(4));
    lifetime.throwIfAborted();
    failure = "disconnected";
    await streamDesktop(
      options,
      {
        element,
        localCursor,
        session,
        send,
        codec,
        switching,
        width,
        height,
        stop,
      },
      channel,
      lifetime,
      update,
    );
  }
  await Promise.allSettled([run()]);
  stop();
  update(failure);
}
