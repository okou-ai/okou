import type {
  NodeTunnelSession,
  NodeTunnelStream,
} from "@okouai/core/node-tunnel/session";
import { command, computed, state, type Command } from "ccstate";
import type { TerminalInput } from "@okouai/core/node-tunnel/terminal";
import {
  createStreamWriter,
  openBrowserStream$,
} from "./open-browser-stream.ts";
import { reverify$ } from "./reverification.ts";
import {
  createDeferredPromise,
  detach,
  onRef,
  Reason,
  resetSignal,
  waitForAnimationFrame,
} from "./utils.ts";

export interface TerminalStream {
  element: HTMLDivElement;
  stream: NodeTunnelStream;
  session: NodeTunnelSession;
  close: () => void;
}

export type StreamPhase = "connecting" | "disconnected" | "denied";

export function createTerminalStream(
  operation: "agent" | "terminal",
  run$: Command<Promise<void>, [TerminalStream, AbortSignal]>,
  resetView$: Command<void, [StreamPhase]>,
) {
  const reset$ = resetSignal();
  const resetStream$ = resetSignal();
  const owner$ = state<"waiting" | "mounted" | null>(null);
  const screen$ = state<{
    element: HTMLDivElement;
    signal: AbortSignal;
  } | null>(null);
  const waiting$ = state<(() => void) | null>(null);

  // Navigation can precede the capability check and React commit. A ref
  // supplies the screen to the pending command, never opens a stream itself.
  const mount$ = onRef(
    command(({ get, set }, element: HTMLDivElement, signal: AbortSignal) => {
      set(screen$, { element, signal });
      get(waiting$)?.();
      set(waiting$, null);
      signal.addEventListener(
        "abort",
        () => {
          if (get(screen$)?.element === element) {
            set(screen$, null);
          }
        },
        { once: true },
      );
    }),
  );

  const connect$ = command(
    async ({ get, set }, connectionId: string, parent: AbortSignal) => {
      parent.throwIfAborted();
      const signal = set(reset$, parent);
      set(owner$, "waiting");
      set(resetView$, "connecting");
      signal.addEventListener(
        "abort",
        () => {
          set(waiting$, null);
          set(owner$, null);
          set(resetView$, "disconnected");
        },
        { once: true },
      );

      if (!get(screen$)) {
        const mounted = createDeferredPromise<void>(signal);
        set(waiting$, () => {
          return mounted.resolve;
        });
        await mounted.promise;
        signal.throwIfAborted();
      }
      const screen = get(screen$);
      if (!screen) {
        set(reset$);
        return;
      }
      set(owner$, "mounted");
      screen.signal.addEventListener(
        "abort",
        () => {
          set(reset$);
        },
        {
          once: true,
          signal,
        },
      );

      let phase: StreamPhase = "disconnected";
      async function open(element: HTMLDivElement) {
        const verified = await set(reverify$, signal);
        signal.throwIfAborted();
        if (!verified) {
          phase = "denied";
          return;
        }
        const response = await set(
          openBrowserStream$,
          connectionId,
          operation,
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
        await set(run$, { element, ...response.body }, owner);
      }
      await open(screen.element).finally(() => {
        if (!signal.aborted) {
          set(resetStream$);
          set(resetView$, phase);
        }
      });
    },
  );

  return {
    mount$,
    opened$: computed((get) => {
      return get(owner$) !== null;
    }),
    retained$: computed((get) => {
      return get(owner$) === "mounted";
    }),
    open$: command(({ set }, id: string, signal: AbortSignal) => {
      detach(set(connect$, id, signal), Reason.Daemon);
    }),
    close$: command(({ get, set }) => {
      if (get(owner$)) {
        set(reset$);
      }
    }),
  };
}

export function serialWriter<T extends { type: string }>(
  channel: { send: (message: T) => Promise<void> },
  signal: AbortSignal,
  close: () => void,
) {
  let queued = 0;
  let stopped = false;
  const writer = createStreamWriter(
    async ({ request, cost }: { request: T; cost: number }) => {
      signal.throwIfAborted();
      if (!stopped) {
        await channel.send(request);
        queued -= cost;
      }
    },
    signal,
  );
  function send(request: T) {
    const cost =
      "data" in request && typeof request.data === "string"
        ? request.data.length
        : 1;
    queued += cost;
    if (queued > 262_144) {
      stopped = true;
      close();
      return;
    }
    writer.enqueue({ request, cost });
  }
  return { send, done: writer.done };
}

async function loadTerminalRuntime() {
  const { init, Terminal, FitAddon } = await import("ghostty-web");
  await init();
  return { Terminal, FitAddon };
}

// Share initialization (including failures) until the page is reloaded.
export const terminalRuntime$ = computed(loadTerminalRuntime);

function mountScreen(
  { Terminal, FitAddon }: Awaited<ReturnType<typeof loadTerminalRuntime>>,
  element: HTMLDivElement,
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
  const term = new Terminal({
    fontSize: 14,
    cursorBlink: true,
    theme: { background: "#1e1e1e" },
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
  window.addEventListener("resize", resize, { signal });
  document.addEventListener("fullscreenchange", resize, { signal });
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
  element: HTMLDivElement,
  send: (request: TerminalInput) => void,
  controlledId: () => string | undefined,
  signal: AbortSignal,
) {
  let screen: ReturnType<typeof mountScreen> | undefined;
  const active = () => {
    return !signal.aborted && !element.closest("[hidden]");
  };
  return {
    snapshot(
      runtime: Awaited<ReturnType<typeof loadTerminalRuntime>>,
      { cols, rows }: { cols: number; rows: number },
    ) {
      if (!screen) {
        screen = mountScreen(
          runtime,
          element,
          send,
          { active, controlledId },
          signal,
        );
      }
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
    async fit(focus = false) {
      if (!screen || document.hidden || !active()) {
        return;
      }
      await waitForAnimationFrame(signal);
      signal.throwIfAborted();
      if (active()) {
        screen.resize();
        if (focus && controlledId()) {
          screen.term.focus();
        }
      }
    },
  };
}
