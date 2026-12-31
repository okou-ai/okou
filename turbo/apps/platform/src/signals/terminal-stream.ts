import { createViewerStream, type Viewer } from "./viewer-stream.ts";
import type {
  NodeTunnelSession,
  NodeTunnelStream,
} from "@okouai/core/node-tunnel/session";
import { command, computed, state, type Command } from "ccstate";
import { animationFrame } from "signal-timers";
import type { ITheme, Terminal as GhosttyTerminal } from "ghostty-web";
import type { TerminalInput } from "@okouai/core/node-tunnel/terminal";
import { terminalTheme$ } from "./terminal-themes.ts";
import {
  openBrowserStream$,
  createStreamWriter,
} from "./open-browser-stream.ts";
import {
  remoteDeviceDirectory$,
  terminalDevice,
} from "./remote-device-directory.ts";
import { createResourceMonitor } from "./node-resources.ts";
import { reverifyWithPrompt$ } from "./reverification.ts";
import { waitForAnimationFrame, onDomEventFn } from "./utils.ts";

export const standaloneResources = createResourceMonitor();

const openLink$ = command((_, href: string) => {
  const url = URL.parse(href);
  if (url && (url.protocol === "https:" || url.protocol === "http:")) {
    window.open(url.href, "_blank", "noopener,noreferrer");
  }
});

interface TerminalSurface {
  previewable: boolean;
  readTheme: () => Required<ITheme>;
  element: HTMLDivElement;
  openLink: (href: string) => void;
}

export interface TerminalStream {
  surface: TerminalSurface;
  stream: NodeTunnelStream;
  session: NodeTunnelSession;
}

export type StreamPhase = "connecting" | "disconnected" | "denied";

export function createTerminalStream(
  target: "agent" | "terminal",
  location: "standalone" | "sidebar",
  run$: Command<Promise<void>, [TerminalStream, AbortSignal]>,
  resetView$: Command<void, [StreamPhase]>,
) {
  const connect$ = command(
    async (
      { get, set },
      { element, deviceId, passive }: Viewer,
      signal: AbortSignal,
    ) => {
      // FitAddon subtracts padding before fitting whole rows. Keep a gap even
      // when the grid would otherwise fill the height exactly.
      element.className =
        "relative flex size-full py-[8px] [&>canvas]:m-auto [&>canvas]:flex-none";
      set(resetView$, "connecting");
      let phase: StreamPhase = "disconnected";
      async function open() {
        // Only standalone shells can target a host outside the directory.
        // Agent links require the same capability as the sidebar.
        if (target === "agent" || location === "sidebar") {
          const devices = await get(remoteDeviceDirectory$);
          signal.throwIfAborted();
          if (!terminalDevice(devices, deviceId)[target]) {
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
          deviceId,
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
        signal.addEventListener("abort", close, { once: true });
        const surface: TerminalSurface = {
          previewable: target === "terminal" && location === "sidebar",
          element,
          readTheme() {
            return get(terminalTheme$);
          },
          openLink(href) {
            set(openLink$, href);
          },
        };
        const reader = set(run$, { surface, ...response.body }, signal);
        if (location === "standalone") {
          await Promise.all([
            reader,
            set(standaloneResources.start$, deviceId, signal),
          ]);
        } else {
          await reader;
        }
      }
      await open().finally(() => {
        if (!signal.aborted) {
          set(resetView$, phase);
        }
      });
    },
  );

  const viewer = createViewerStream(connect$, location === "sidebar");
  return {
    ...viewer,
    close$: command(({ get, set }) => {
      if (get(viewer.opened$)) {
        set(viewer.close$);
        set(resetView$, "disconnected");
      }
    }),
  };
}

// One writer serializes menu actions, host requests and keystrokes. Keep
// the channel and Ghostty in the reader that owns their lifetime.
export function createTerminalIO<T extends { type: string }>() {
  type Packet = T | TerminalInput;
  const port$ = state<{
    enqueue(packet: Packet): void;
    resize?: (focus?: boolean) => void;
  } | null>(null);
  return {
    send$: command(({ get }, packet: Packet) => {
      get(port$)?.enqueue(packet);
    }),
    resize$: command(({ get }, focus?: boolean) => {
      get(port$)?.resize?.(focus);
    }),
    write$: command(
      (
        { set },
        write: (packet: Packet) => Promise<void>,
        resize: ((focus?: boolean) => void) | undefined,
        signal: AbortSignal,
      ) => {
        const writer = createStreamWriter(write, signal, {
          highWaterMark: 262_144,
          size(packet) {
            return "data" in packet && typeof packet.data === "string"
              ? packet.data.length
              : 1;
          },
        });
        set(port$, { enqueue: writer.enqueue, resize });
        signal.addEventListener(
          "abort",
          () => {
            set(port$, null);
          },
          { once: true },
        );
        return writer.done;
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
  runtime: Awaited<ReturnType<typeof loadTerminalRuntime>>,
  surface: TerminalSurface,
  send: (request: TerminalInput) => void,
  controlledId: () => string | undefined,
  active: () => boolean,
) {
  const { element, readTheme, openLink } = surface;
  const { Terminal, FitAddon, ghostty } = runtime;
  const theme = readTheme();
  element.style.backgroundColor = theme.background;
  const term = new Terminal({
    ghostty,
    fontSize: 14,
    cursorStyle: "underline",
    cursorBlink: false,
    theme,
    autoFocus: false,
    linkActivation: "click",
    onLinkActivate(href) {
      if (active()) {
        openLink(href);
      }
    },
  });
  const fit = new FitAddon();
  term.loadAddon(fit);
  term.open(element);
  if (surface.previewable) {
    trackPreviewCursor(term);
  }
  term.onData((data) => {
    const id = controlledId();
    if (!id || !active() || !element.contains(document.activeElement)) {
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
  return { term, fit, runtime };
}

function listenForResize(
  element: HTMLDivElement,
  resize: () => void,
  signal: AbortSignal,
) {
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
      if (element.isConnected) {
        animationFrame(
          () => {
            resize();
          },
          { signal },
        );
      }
    },
    { signal },
  );
  window.addEventListener(
    "pointerup",
    () => {
      resize();
    },
    { signal },
  );
}

export function createScreen(
  surface: TerminalSurface,
  send: (request: TerminalInput) => void,
  controlledId: () => string | undefined,
  signal: AbortSignal,
) {
  const { element, readTheme } = surface;
  let screen: ReturnType<typeof mountScreen> | undefined;
  function active() {
    return (
      !signal.aborted &&
      !document.hidden &&
      element.isConnected &&
      !element.closest("[hidden], [inert]")
    );
  }
  function dispose() {
    screen?.term.dispose();
    screen = undefined;
    element.replaceChildren();
  }
  signal.addEventListener("abort", dispose, { once: true });
  function syncCursor() {
    if (screen) {
      const focused = element.contains(document.activeElement);
      screen.term.options.cursorStyle = focused ? "block" : "underline";
      screen.term.options.cursorBlink = focused;
    }
  }
  element.addEventListener("focusin", syncCursor, { signal });
  element.addEventListener("focusout", syncCursor, { signal });
  window.addEventListener(
    "okou-theme-change",
    () => {
      if (screen) {
        const next = readTheme();
        screen.term.options.theme = next;
        element.style.backgroundColor = next.background;
      }
    },
    { signal },
  );
  element.addEventListener(
    "keydown",
    onDomEventFn(async (event: KeyboardEvent) => {
      if (
        !(event.metaKey || event.ctrlKey) ||
        event.key.toLowerCase() !== "c" ||
        !active() ||
        !screen?.term.hasSelection()
      ) {
        return;
      }
      const url = selectedTerminalUrl(
        screen.term.getSelection(),
        screen.term.cols,
      );
      if (url) {
        event.preventDefault();
        event.stopPropagation();
        await navigator.clipboard.writeText(url.href);
      }
    }),
    { capture: true, signal },
  );
  function resize(focus?: boolean) {
    if (!screen || !active()) {
      return;
    }
    const { term, fit } = screen;
    const id = controlledId();
    if (!id) {
      return;
    }
    const size = fit.proposeDimensions();
    if (size) {
      const cols = Math.min(400, size.cols);
      const rows = Math.min(160, size.rows);
      if (cols !== term.cols || rows !== term.rows) {
        send({ type: "resize", id, cols, rows });
      }
    }
    if (focus) {
      term.focus();
    }
  }
  listenForResize(element, resize, signal);
  return {
    snapshot(
      runtime: Awaited<ReturnType<typeof loadTerminalRuntime>>,
      { cols, rows }: { cols: number; rows: number },
    ) {
      // A new Agent attachment has its own WASM memory. Do not expose cells
      // from the previous session when the host changes the grid.
      if (screen && screen.runtime !== runtime) {
        dispose();
      }
      screen ??= mountScreen(runtime, surface, send, controlledId, active);
      screen.term.reset();
      screen.term.resize(cols, rows);
      // Ghostty can reuse cells from the previous screen after a resize and reset.
      screen.term.clear();
    },
    clear() {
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
    async fit(focus?: boolean) {
      if (!screen || !active()) {
        return;
      }
      await waitForAnimationFrame(signal);
      signal.throwIfAborted();
      resize(focus);
    },
  };
}
