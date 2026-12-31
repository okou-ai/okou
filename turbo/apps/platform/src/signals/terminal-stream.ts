import type {
  NodeTunnelSession,
  NodeTunnelStream,
} from "@okouai/core/node-tunnel/session";
import { command, computed, state, type Command, type State } from "ccstate";
import { animationFrame } from "signal-timers";
import type { ITheme, Terminal as GhosttyTerminal } from "ghostty-web";
import type { TerminalInput } from "@okouai/core/node-tunnel/terminal";
import { terminalTheme$ } from "./terminal-themes.ts";
import { openBrowserStream$ } from "./open-browser-stream.ts";
import {
  remoteDeviceDirectory$,
  terminalDevice,
} from "./remote-device-directory.ts";
import { createResourceMonitor } from "./node-resources.ts";
import { reverifyWithPrompt$ } from "./reverification.ts";
import {
  detach,
  onRef,
  Reason,
  resetSignal,
  waitForAnimationFrame,
} from "./utils.ts";

export const standaloneResources = createResourceMonitor("standalone");

interface TerminalLink {
  url: URL;
  x: number;
  y: number;
}

interface TerminalSurface {
  previewable: boolean;
  readTheme: () => Required<ITheme>;
  element: HTMLDivElement;
  showLink: (link: TerminalLink | null) => void;
}

export interface TerminalStream {
  surface: TerminalSurface;
  stream: NodeTunnelStream;
  session: NodeTunnelSession;
}

export type StreamPhase = "connecting" | "disconnected" | "denied";

function createTerminalLinks() {
  const link$ = state<TerminalLink | null>(null);
  return {
    link$: computed((get) => {
      return get(link$);
    }),
    setLink$: command(({ set }, link: TerminalLink | null) => {
      set(link$, link);
    }),
    dismissLink$: command(({ set }) => {
      set(link$, null);
    }),
  };
}

function createTerminalElement(host: HTMLDivElement | null) {
  const element = document.createElement("div");
  // FitAddon subtracts padding before fitting whole rows. Keep a gap even
  // when the grid would otherwise fill the height exactly.
  element.className =
    "relative flex size-full py-[8px] [&>canvas]:m-auto [&>canvas]:flex-none";
  host?.append(element);
  return element;
}

function createTerminalHost(surface$: State<HTMLDivElement | null>) {
  // A stream owns its screen. React can mount the host before or after the
  // first snapshot, and can replace it without restarting the connection.
  const host$ = state<HTMLDivElement | null>(null);
  const { link$, setLink$, dismissLink$ } = createTerminalLinks();
  const mount$ = onRef(
    command(({ get, set }, host: HTMLDivElement, signal: AbortSignal) => {
      set(host$, host);
      const surface = get(surface$);
      if (surface) {
        host.append(surface);
      }
      signal.addEventListener(
        "abort",
        () => {
          if (get(host$) === host) {
            set(host$, null);
            set(dismissLink$);
          }
        },
        { once: true },
      );
    }),
  );

  return {
    mount$,
    host$: computed((get) => {
      return get(host$);
    }),
    link$,
    setLink$,
    dismissLink$,
  };
}

export function createTerminalStream(
  target: "agent" | "terminal",
  location: "standalone" | "sidebar",
  run$: Command<Promise<void>, [TerminalStream, AbortSignal]>,
  resetView$: Command<void, [StreamPhase]>,
) {
  const reset$ = resetSignal();
  const resetStream$ = resetSignal();
  const surface$ = state<HTMLDivElement | null>(null);
  const { mount$, host$, link$, setLink$, dismissLink$ } =
    createTerminalHost(surface$);
  const connect$ = command(
    async (
      { get, set },
      connectionId: string,
      passive: boolean,
      parent: AbortSignal,
    ) => {
      parent.throwIfAborted();
      const signal = set(reset$, parent);
      const element = createTerminalElement(get(host$));
      set(surface$, element);
      set(resetView$, "connecting");
      signal.addEventListener(
        "abort",
        () => {
          element.remove();
          set(surface$, null);
          set(resetView$, "disconnected");
        },
        { once: true },
      );

      let phase: StreamPhase = "disconnected";
      async function open() {
        // Only standalone shells can target a host outside the directory.
        // Agent links require the same capability as the sidebar.
        if (target === "agent" || location === "sidebar") {
          const devices = await get(remoteDeviceDirectory$);
          signal.throwIfAborted();
          if (!terminalDevice(devices, connectionId)[target]) {
            phase = "denied";
            return;
          }
        }
        const verified = await set(
          reverifyWithPrompt$,
          passive ? "silent" : null,
          signal,
        );
        signal.throwIfAborted();
        if (!verified) {
          phase = "denied";
          return;
        }
        const response = await set(
          openBrowserStream$,
          connectionId,
          target,
          signal,
        );
        if (response.status !== 200) {
          if (response.status === 403 || response.status === 404) {
            phase = "denied";
          }
          return;
        }
        const { close } = response.body;
        if (signal.aborted) {
          close();
          return;
        }
        const owner = set(resetStream$, signal);
        owner.addEventListener("abort", close, { once: true });
        const surface: TerminalSurface = {
          previewable: target === "terminal" && location === "sidebar",
          element,
          readTheme() {
            return get(terminalTheme$);
          },
          showLink(link) {
            set(setLink$, link);
          },
        };
        owner.addEventListener("abort", () => {
          set(dismissLink$);
        });
        const reader = set(run$, { surface, ...response.body }, owner);
        if (location === "standalone") {
          await Promise.all([
            reader,
            set(standaloneResources.start$, connectionId, owner),
          ]);
        } else {
          await reader;
        }
      }
      await open().finally(() => {
        if (!signal.aborted) {
          set(resetStream$);
          set(resetView$, phase);
        }
      });
    },
  );

  return {
    mount$,
    link$,
    dismissLink$,
    opened$: computed((get) => {
      return get(surface$) !== null;
    }),
    open$: command(
      ({ set }, id: string, signal: AbortSignal, passive?: boolean) => {
        detach(set(connect$, id, !!passive, signal), Reason.Daemon);
      },
    ),
    close$: command(({ get, set }) => {
      if (get(surface$)) {
        set(reset$);
      }
    }),
  };
}

// Menu actions and keystrokes must share one FIFO. Only the queue inlet
// is shared across commands. The reader owns the channel and write completion.
export function createTerminalInput<T extends { type: string }>() {
  type Packet = T | TerminalInput;
  const inlet$ = state<ReadableStreamDefaultController<Packet> | null>(null);
  const size = (packet: Packet) => {
    return "data" in packet && typeof packet.data === "string"
      ? packet.data.length
      : 1;
  };
  return {
    send$: command(({ get }, packet: Packet) => {
      const inlet = get(inlet$);
      if (!inlet || inlet.desiredSize === null) {
        return;
      }
      if (size(packet) > inlet.desiredSize) {
        inlet.error(new Error("Terminal input queue full"));
        return;
      }
      inlet.enqueue(packet);
    }),
    write$: command(
      (
        { set },
        write: (packet: Packet) => Promise<void>,
        signal: AbortSignal,
      ) => {
        const queue = new ReadableStream<Packet>(
          {
            start(controller) {
              set(inlet$, controller);
            },
          },
          { highWaterMark: 262_144, size },
        );
        signal.addEventListener(
          "abort",
          () => {
            set(inlet$, null);
          },
          { once: true },
        );
        return queue.pipeTo(
          new WritableStream<Packet>({
            write(packet) {
              signal.throwIfAborted();
              return write(packet);
            },
          }),
          { signal },
        );
      },
    ),
  };
}

export async function loadTerminalRuntime() {
  const { Ghostty, Terminal, FitAddon } = await import("ghostty-web");
  return { Terminal, FitAddon, ghostty: await Ghostty.load() };
}

// Shell snapshots share their runtime across redraws.
export const terminalRuntime$ = computed(loadTerminalRuntime);

// A reattached vt100 screen can retain the printed rows but lose the OSC 8
// destination. Only offer a link for the user's own full-width selection.
function selectedTerminalUrl(text: string, cols: number) {
  if (!/^https?:\/\//iu.test(text) || !text.includes("\n")) {
    return null;
  }
  const lines = text.split("\n");
  if (
    lines.some((line, index) => {
      return (
        !line ||
        /\s/u.test(line) ||
        (index < lines.length - 1 && line.length !== cols) ||
        (index > 0 && line.includes("://"))
      );
    })
  ) {
    return null;
  }
  return URL.parse(lines.join(""));
}

// The host owns the grid. Only the Dashboard consumes this offset, so
// returning to the full terminal restores its normal scrollable canvas.
function trackPreviewCursor(term: GhosttyTerminal) {
  const renderer = term.renderer;
  if (!renderer) {
    return;
  }
  const canvas = renderer.getCanvas();
  // onCursorMove misses horizontal edits. Resolve the offset in CSS so a
  // panel resize also reframes an idle shell without measuring the DOM.
  term.onRender(() => {
    const { cursorX, cursorY } = term.buffer.active;
    const { width, height } = renderer.getMetrics();
    const right = (cursorX + 1) * width;
    const bottom = Math.min(term.rows, cursorY + 2) * height;
    // Pan eight columns at a time and keep one row below the prompt.
    const x = `min(0px, round(down, 100cqw - ${right}px, ${8 * width}px))`;
    const y = `min(0px, round(down, 100cqh - ${bottom}px, ${height}px))`;
    canvas.style.setProperty("--terminal-crop", `${x} ${y}`);
  });
}

function mountScreen(
  {
    Terminal,
    FitAddon,
    ghostty,
  }: Awaited<ReturnType<typeof loadTerminalRuntime>>,
  { element, showLink, readTheme }: TerminalSurface,
  send: (request: TerminalInput) => void,
  {
    controlledId,
    active,
  }: {
    controlledId: () => string | undefined;
    active: () => boolean;
  },
  signal: AbortSignal,
) {
  const theme = readTheme();
  element.style.backgroundColor = theme.background;
  const term = new Terminal({
    ghostty,
    fontSize: 14,
    cursorBlink: true,
    theme,
    // OSC 8 labels and individual printed rows can all point at one URL.
    linkActivation: "click",
    onLinkActivate(href, event) {
      if (!active()) {
        return;
      }
      // Keep Ghostty's modifier shortcut for its allowed protocols.
      if (event.metaKey || event.ctrlKey) {
        window.open(href, "_blank", "noopener,noreferrer");
        return;
      }
      const url = URL.parse(href);
      if (url && (url.protocol === "https:" || url.protocol === "http:")) {
        showLink({ url, x: event.clientX, y: event.clientY });
      }
    },
  });
  signal.addEventListener(
    "abort",
    () => {
      term.dispose();
    },
    { once: true },
  );
  const fit = new FitAddon();
  term.loadAddon(fit);
  term.open(element);
  // Repaint the live buffer and the whole-cell fitting margins together.
  // A hidden panel can keep its screen while its host is detached.
  window.addEventListener(
    "okou-theme-change",
    () => {
      const next = readTheme();
      if (term.options.theme !== next) {
        term.options.theme = next;
        element.style.backgroundColor = next.background;
      }
    },
    { signal },
  );
  element.addEventListener(
    "click",
    (event) => {
      if (!active() || !term.hasSelection()) {
        return;
      }
      const url = selectedTerminalUrl(term.getSelection(), term.cols);
      if (url) {
        showLink({ url, x: event.clientX, y: event.clientY });
      }
    },
    { signal },
  );

  function resize() {
    if (!active()) {
      return;
    }
    const size = fit.proposeDimensions();
    const id = controlledId();
    if (size && id) {
      const cols = Math.min(400, size.cols);
      const rows = Math.min(160, size.rows);
      if (cols !== term.cols || rows !== term.rows) {
        send({ type: "resize", id, cols, rows });
      }
    }
  }
  // At the split breakpoint the panel can still be zero-width on window
  // resize. Resolve its owner at event time because the host can remount.
  function onPanelTransition(event: TransitionEvent) {
    if (
      (event.propertyName === "flex-basis" || event.propertyName === "width") &&
      event.target === element.closest('[data-sidebar-layout-owner="panel"]')
    ) {
      resize();
    }
  }
  document.addEventListener("transitionend", onPanelTransition, { signal });
  document.addEventListener("transitioncancel", onPanelTransition, { signal });
  // The app switches navigation at the mobile breakpoint. Wait for the
  // new header and bottom navigation to take their space before fitting.
  window.addEventListener(
    "resize",
    () => {
      if (active()) {
        animationFrame(resize, { signal });
      }
    },
    { signal },
  );
  window.addEventListener("pointerup", resize, { signal });
  term.onData((data) => {
    const id = controlledId();
    if (!id || !active()) {
      return;
    }
    let part = "";
    for (const char of data) {
      part += char;
      if (part.length >= 8192) {
        send({ type: "input", id, data: part });
        part = "";
      }
    }
    if (part) {
      send({ type: "input", id, data: part });
    }
  });
  return { term, resize };
}

export function createScreen(
  surface: TerminalSurface,
  send: (request: TerminalInput) => void,
  controlledId: () => string | undefined,
  signal: AbortSignal,
) {
  const { element, showLink } = surface;
  let screen: ReturnType<typeof mountScreen> | undefined;
  const active = () => {
    return (
      !signal.aborted &&
      element.isConnected &&
      !element.closest("[hidden], [inert]")
    );
  };
  function resize(focus = false) {
    if (!screen || document.hidden || !active()) {
      return;
    }
    screen.resize();
    if (focus && controlledId()) {
      screen.term.focus();
    }
  }
  return {
    snapshot(
      runtime: Awaited<ReturnType<typeof loadTerminalRuntime>>,
      { cols, rows }: { cols: number; rows: number },
    ) {
      showLink(null);
      if (!screen) {
        screen = mountScreen(
          runtime,
          surface,
          send,
          { active, controlledId },
          signal,
        );
        if (surface.previewable) {
          trackPreviewCursor(screen.term);
        }
      }
      screen.term.reset();
      screen.term.resize(cols, rows);
      // Ghostty can reuse cells from the previous screen after a resize and reset.
      screen.term.clear();
    },
    clear() {
      showLink(null);
      screen?.term.reset();
      screen?.term.clear();
    },
    output(data: string) {
      screen?.term.write(
        Uint8Array.from(atob(data), (char) => {
          return char.charCodeAt(0);
        }),
      );
    },
    size(cols: number, rows: number) {
      screen?.term.resize(cols, rows);
    },
    resize,
    async fit(focus = false) {
      if (!screen || document.hidden || !active()) {
        return;
      }
      await waitForAnimationFrame(signal);
      signal.throwIfAborted();
      resize(focus);
    },
  };
}
