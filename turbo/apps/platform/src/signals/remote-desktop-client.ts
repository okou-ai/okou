import {
  startClipboard,
  type ClipboardEvents,
} from "../lib/desktop/clipboard.ts";
import {
  displayCommand,
  readDisplays,
  type DesktopDisplays,
} from "../lib/desktop/displays.ts";
import {
  privacyScreen,
  type PrivacyStyle,
  type DesktopPrivacy,
} from "../lib/desktop/privacy.ts";
import { desktopInput, mergeInput } from "../lib/desktop/input.ts";
import { createStreamWriter } from "./open-browser-stream.ts";
import { desktopCapabilities } from "./remote-desktop-video.ts";
import { interactiveChannel } from "@okouai/core/node-tunnel/browser";
import type {
  NodeTunnelStream,
  NodeTunnelSession,
} from "@okouai/core/node-tunnel/session";
import { monitorDesktop, type DesktopStats } from "./remote-desktop-stats.ts";

import {
  claimDesktop,
  replacement,
  type DesktopHandoff,
} from "./remote-desktop-handoff.ts";

export type DesktopPhase =
  | DesktopHandoff
  | "connecting"
  | "connectionFailed"
  | "watching"
  | "controlling"
  | "denied"
  | "offline"
  | "unsupported"
  | "nativeUnavailable"
  | "disconnected";

// Wire order of bits 3–4 in OKS2. Zero is reserved for legacy peers.
export const captureHeights = [1080, 1440, 2160] as const;
export type CaptureHeight = (typeof captureHeights)[number];

export interface DisplayMenu {
  readonly displays: DesktopDisplays["displays"];
  readonly selected: number;
  readonly ready: boolean;
  readonly privacy: DesktopPrivacy | undefined;
  readonly resolution: CaptureHeight;
}

export interface DesktopClient {
  readonly resolution: CaptureHeight;
  clipboard(signal: AbortSignal, events: ClipboardEvents): void;
  control(enabled: boolean): void;
  selectDisplay(id: number): void;
  selectPrivacy(style: PrivacyStyle): void;
  changeResolution(height: CaptureHeight): "reconnect" | "changed" | "busy";
  monitor(signal: AbortSignal, publish: (stats: DesktopStats) => void): void;
}

// Serialize input and bound the queue if the link stops draining.
function sender(
  channel: ReturnType<typeof interactiveChannel>,
  stop: () => void,
  signal: AbortSignal,
) {
  let queued = 0;
  let tail:
    { data: Uint8Array<ArrayBuffer>; merge: "motion" | "scroll" } | undefined;
  const writer = createStreamWriter(async (data: Uint8Array<ArrayBuffer>) => {
    if (tail?.data === data) {
      tail = undefined;
    }
    signal.throwIfAborted();
    await channel.write(data);
    queued -= data.length;
  }, signal);
  function send(data: Uint8Array<ArrayBuffer>, merge?: "motion" | "scroll") {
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
    writer.enqueue(data);
  }
  return { send, done: writer.done };
}

type Channel = ReturnType<typeof interactiveChannel>;
type Send = ReturnType<typeof sender>["send"];

async function negotiate(
  channel: Channel,
  resolution: CaptureHeight,
  {
    switching,
    feedback,
    handoff,
  }: {
    switching: boolean;
    feedback: boolean;
    handoff: ((phase: DesktopPhase) => void) | undefined;
  },
  signal: AbortSignal,
) {
  if (new TextDecoder().decode(await channel.read(4)) !== "OKS2") {
    throw new Error("Unsupported desktop protocol");
  }
  signal.throwIfAborted();
  const flags =
    (await desktopCapabilities()) |
    ((captureHeights.indexOf(resolution) + 1) << 3) |
    (switching ? 32 : 0) |
    (feedback ? 64 : 0);
  signal.throwIfAborted();
  await channel.write(
    handoff ? Uint8Array.of(flags | 128, 4) : Uint8Array.of(flags),
  );
  const inherited = handoff
    ? await claimDesktop(channel, handoff, signal)
    : undefined;
  if (inherited === false) {
    return undefined;
  }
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
  return {
    codec,
    width,
    height,
    inherited,
    localCursor: header.getUint8(5) === 1,
  };
}

const probeBytes = 28 * 1024;

async function readProbe(channel: Channel, size: number) {
  if (size < probeBytes + 4 || size > 16 * 1024 * 1024 + 4) {
    throw new Error("Invalid desktop probe size");
  }
  const length = new DataView((await channel.read(4)).buffer).getUint32(0);
  if (!length || Math.max(length, probeBytes) !== size - 4) {
    throw new Error("Invalid desktop probe");
  }
  const start = performance.now();
  const { buffer } = await channel.read(size - 4);
  const elapsed = Math.round((performance.now() - start) * 1000);
  return {
    data: length === buffer.byteLength ? buffer : buffer.slice(0, length),
    elapsed,
  };
}

function acknowledgePicture(elapsed?: number) {
  return elapsed === undefined ? Uint8Array.of(0) : displayCommand(7, elapsed);
}

function validCatalogSize(size: number) {
  return size >= 16 && size <= 16 + 64 * 9 && (size - 16) % 9 === 0;
}

async function receiveFrames(
  channel: Channel,
  video: {
    configure: ((next: DesktopDisplays) => void) | undefined;
    privacy: ((data: Uint8Array) => void) | undefined;
    feedback: boolean;
    replaced(phase: DesktopHandoff): void;
    picture(data: ArrayBuffer, key: boolean, elapsed?: number): void;
    shape(data: Uint8Array<ArrayBuffer>): void;
  },
  send: Send,
  lifetime: AbortSignal,
) {
  while (!lifetime.aborted) {
    const packet = new DataView((await channel.read(5)).buffer);
    lifetime.throwIfAborted();
    const kind = packet.getUint8(0);
    const size = packet.getUint32(1);
    if (kind === 0 && !size) {
      send(Uint8Array.of(0));
    } else if (kind === 3 && size <= 65_536) {
      const shape = await channel.read(size);
      lifetime.throwIfAborted();
      video.shape(shape);
    } else if (kind === 4 && video.configure && validCatalogSize(size)) {
      const next = readDisplays(await channel.read(size));
      lifetime.throwIfAborted();
      video.configure(next);
    } else if (kind === 7 && size === 1) {
      const phase = await replacement(channel);
      lifetime.throwIfAborted();
      video.replaced(phase);
      return;
    } else if (kind === 6 && video.privacy && size === 2) {
      const status = await channel.read(size);
      lifetime.throwIfAborted();
      video.privacy(status);
    } else if (kind === 5 && video.feedback) {
      const { data, elapsed } = await readProbe(channel, size);
      lifetime.throwIfAborted();
      video.picture(data, false, elapsed);
    } else if ((kind === 1 || kind === 2) && size && size <= 16 * 1024 * 1024) {
      const data = (await channel.read(size)).buffer;
      lifetime.throwIfAborted();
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

interface WorkerOwner {
  feedback: boolean;
  lifetime: AbortSignal;
  stop(): void;
  recover(): void;
}

function workerDecoder(
  element: HTMLElement,
  canvas: HTMLCanvasElement,
  codec: number,
  send: Send,
  owner: WorkerOwner,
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
  const acknowledgements: Uint8Array<ArrayBuffer>[] = [];
  listenWorker(
    worker,
    element,
    () => {
      const ack = acknowledgements.shift();
      if (ack) {
        send(ack);
      }
    },
    {
      ...owner,
      recover() {
        acknowledgements.length = 0;
        owner.recover();
      },
    },
  );
  const surface = canvas.transferControlToOffscreen();
  worker.postMessage({ surface, codec, feedback: owner.feedback }, [surface]);
  return {
    resume() {
      worker.postMessage({ resume: true });
    },
    picture(data: ArrayBuffer, key: boolean, elapsed?: number) {
      acknowledgements.push(acknowledgePicture(elapsed));
      worker.postMessage({ data, key }, [data]);
    },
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
  acknowledge: () => void,
  { lifetime, stop, recover }: WorkerOwner,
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
      acknowledge();
    } else if (data === "recover") {
      recover();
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
  readonly savedPrivacy: PrivacyStyle | undefined;
  rememberPrivacy(style: PrivacyStyle): void;
}

interface SurfaceOptions {
  readonly inherited: PrivacyStyle | undefined;
  replaced(phase: DesktopHandoff): void;
  readonly width: number;
  readonly height: number;
  readonly element: HTMLElement;
  readonly localCursor: boolean;
  readonly session: NodeTunnelSession;
  readonly send: Send;
  readonly codec: number;
  readonly switching: boolean;
  readonly feedback: boolean;
  stop(): void;
}

function startSurface(
  surface: SurfaceOptions,
  signal: AbortSignal,
  recover: () => void,
  onReady: (
    canvas: HTMLCanvasElement,
    input: ReturnType<typeof desktopInput>,
  ) => void,
) {
  const { element, localCursor, session, send, codec, stop, switching } =
    surface;
  const canvas = createDisplay(surface.width, surface.height, signal);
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
    feedback: surface.feedback,
    recover,
    stop,
  });
  let first = true;
  let ready = !switching;
  function waitForPaint() {
    element.addEventListener(
      "desktop-frame",
      () => {
        ready = true;
        onReady(canvas, input);
      },
      { once: true, signal },
    );
  }
  if (!ready) {
    waitForPaint();
  }
  return {
    control(enabled: boolean) {
      if (!ready) {
        return;
      }
      input.control(enabled);
      if (enabled) {
        canvas.focus({ preventScroll: true });
      } else {
        canvas.blur();
      }
    },
    pause() {
      if (ready) {
        ready = false;
        input.control(false);
        waitForPaint();
      }
    },
    resume() {
      first = true;
      decode.resume();
    },
    canvas,
    input,
    signal,
    get ready() {
      return ready;
    },
    picture(data: ArrayBuffer, key: boolean, elapsed?: number) {
      if (first && !key) {
        throw new Error("Expected desktop keyframe");
      }
      first = false;
      return decode.picture(data, key, elapsed);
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
function desktopTargets(
  update: (catalog: Omit<DisplayMenu, "privacy" | "resolution">) => void,
) {
  let catalog: DesktopDisplays | undefined;
  let pending: number | undefined;
  let selection = 0;
  let recovering = false;
  return {
    get awaitingSelection() {
      return pending !== undefined;
    },
    get recovering() {
      return recovering;
    },
    reselect(reason: "quality" | "recovery") {
      if (!catalog?.active || pending !== undefined) {
        return undefined;
      }
      recovering = reason === "recovery";
      pending = catalog.active;
      selection += 1;
      return pending;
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
      recovering = false;
      pending = id;
      selection += 1;
      return true;
    },
    configure(next: DesktopDisplays) {
      if (next.selection < selection) {
        return "same";
      }
      if (next.selection > selection) {
        throw new Error("Unexpected desktop selection");
      }
      const changed = next.epoch !== catalog?.epoch;
      const resume =
        recovering &&
        next.active === catalog?.active &&
        next.width === catalog.width &&
        next.height === catalog.height;
      recovering = false;
      pending = undefined;
      catalog = next;
      if (resume && !changed) {
        throw new Error("Expected a fresh desktop epoch");
      }
      return resume ? "resume" : changed ? "restart" : "same";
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

function displayControls(
  options: DesktopOptions,
  { switching, send, feedback, stop, inherited }: SurfaceOptions,
  video: {
    current(): ReturnType<typeof startSurface> | undefined;
    retire(): void;
    watch(): void;
  },
) {
  const privacy =
    switching &&
    options.session.welcome.screenFeatures?.includes("privacyScreen")
      ? privacyScreen(send, options.rememberPrivacy, inherited)
      : undefined;
  let resolution = options.resolution;
  const targets = desktopTargets((catalog) => {
    options.displays({ ...catalog, privacy: privacy?.status, resolution });
  });
  if (inherited === undefined && options.savedPrivacy) {
    privacy?.request(options.savedPrivacy);
  }

  const commands: Pick<
    DesktopClient,
    "selectPrivacy" | "changeResolution" | "selectDisplay"
  > = {
    selectPrivacy(style) {
      if (privacy && !targets.awaitingSelection) {
        privacy.request(style);
        targets.publish(video.current());
      }
    },
    changeResolution(height) {
      if (!privacy) {
        return "reconnect";
      }
      if (
        privacy.status.pending ||
        !video.current()?.ready ||
        !targets.reselect("quality")
      ) {
        return "busy";
      }
      video.watch();
      video.retire();
      resolution = height;
      send(Uint8Array.of(9, captureHeights.indexOf(height) + 1));
      targets.publish(video.current());
      return "changed";
    },
    selectDisplay(id) {
      if (!privacy?.status.pending && targets.select(id)) {
        video.retire();
        send(displayCommand(4, id));
        targets.publish(video.current());
      }
    },
  };
  function recover() {
    const surface = video.current();
    if (targets.recovering) {
      return;
    }
    const recovering = feedback ? targets.reselect("recovery") : undefined;
    if (!surface || recovering === undefined) {
      stop();
      return;
    }
    surface.pause();
    send(displayCommand(4, recovering));
    targets.publish(surface);
  }
  return {
    targets,
    recover,
    commands,
    receivePrivacy: privacy
      ? (bytes: Uint8Array) => {
          privacy.receive(bytes);
          if (privacy.status.event === "locked") {
            video.watch();
          }
          targets.publish(video.current());
        }
      : undefined,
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
  let controlling = settings.inherited !== undefined || !options.watching;
  const { targets, commands, receivePrivacy, recover } = displayControls(
    options,
    settings,
    {
      current() {
        return surface;
      },
      retire: retireSurface,
      watch() {
        client.control(false);
      },
    },
  );
  let restoreFocus = false;
  let surface: ReturnType<typeof startSurface> | undefined;
  const client: DesktopClient = {
    resolution: options.resolution,
    ...commands,
    ...desktopServices(options, settings, traffic, lifetime, () => {
      return surface;
    }),
    control(enabled) {
      controlling = enabled;
      surface?.control(enabled);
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
    const action = targets.configure(next);
    if (action === "restart") {
      retireSurface();
      if (next.active) {
        traffic.width = next.width;
        traffic.height = next.height;
        surface = startSurface(
          { ...settings, width: next.width, height: next.height },
          signal,
          recover,
          onReady,
        );
      }
    } else if (action === "resume") {
      surface?.resume();
    }
    if (action !== "same" && next.active) {
      send(displayCommand(6, next.epoch));
    }
    targets.publish(surface);
  }
  if (!switching) {
    surface = startSurface(settings, signal, recover, onReady);
    surface.input.control(controlling);
  }
  publish();
  await receiveFrames(
    channel,
    {
      feedback: settings.feedback,
      replaced: settings.replaced,
      configure: switching ? configure : undefined,
      privacy: receivePrivacy,
      shape(data) {
        surface?.input.shape(data);
      },
      picture(data, key, elapsed) {
        // READY will reclaim these credits before any new picture is sent.
        if (targets.awaitingSelection) {
          return;
        }
        if (surface) {
          return surface.picture(data, key, elapsed);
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
      session.welcome.screenFeatures?.includes("displaySwitch") ?? false;
    const feedback =
      switching &&
      session.welcome.screenFeatures?.includes("videoFeedback") === true;
    const handoff =
      switching && session.welcome.screenFeatures?.includes("desktopHandoff");
    const format = await negotiate(
      channel,
      resolution,
      { switching, feedback, handoff: handoff ? update : undefined },
      lifetime,
    );
    lifetime.throwIfAborted();
    if (!format) {
      failure = "disconnected";
      return;
    }
    // OKS2 selects the in-stream video channel with a zero-length offer.
    await channel.write(new Uint8Array(4));
    lifetime.throwIfAborted();
    failure = "disconnected";
    const { send, done } = sender(channel, stop, lifetime);
    await Promise.all([
      done,
      streamDesktop(
        options,
        {
          element,
          ...format,
          session,
          send,
          switching,
          feedback,
          replaced(phase) {
            failure = phase;
            stop();
          },
          stop,
        },
        channel,
        lifetime,
        update,
      ),
    ]);
  }
  await run().finally(() => {
    stop();
    update(failure);
  });
}
