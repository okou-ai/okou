import {
  createStreamWriter,
  openBrowserStream$,
} from "./open-browser-stream.ts";
import { reverify$ } from "./reverification.ts";

import {
  terminalChannel,
  type TerminalAction,
  type TerminalInput,
} from "@okouai/core/node-tunnel/terminal";
import {
  command,
  computed,
  state,
  type Computed,
  type Command,
  type State,
} from "ccstate";
import { uuid } from "zod";

import { searchParams$, panelSearchParams$ } from "./route.ts";
import { createResourceMonitor } from "./node-resources.ts";
import { onRef, resetSignal, waitForAnimationFrame } from "./utils.ts";

async function loadTerminalRuntime() {
  const { init, Terminal, FitAddon } = await import("ghostty-web");
  await init();
  return { Terminal, FitAddon };
}

// Share initialization (including failures) until the page is reloaded.
export const terminalRuntime$ = computed(loadTerminalRuntime);

export const terminalConnection$ = computed((get) => {
  return uuid().safeParse(get(searchParams$).get("terminal")).data;
});

interface View {
  phase: "connecting" | "ready" | "disconnected" | "unavailable" | "denied";
  ids: string[];
  titles?: Record<string, string>;
  latency?: number;
  id?: string;
  control: boolean;
}
function initial(): View {
  return { phase: "connecting", ids: [], control: false };
}
interface TerminalClient {
  send: (action: TerminalAction) => void;
}
interface TerminalNavigation {
  dashboard: ReturnType<typeof createResourceMonitor>;
  active$: Computed<boolean>;
  empty$: Command<void, []>;
}
export function createTerminalSignals(sidebar?: TerminalNavigation) {
  const view$ = state<View>(initial());
  const client$ = state<TerminalClient | null>(null);
  const opened$ = state(false);
  const resetView$ = resetSignal();
  const mountTerminal$ = onRef(
    command(
      async ({ get, set }, element: HTMLDivElement, signal: AbortSignal) => {
        const connectionId = element.dataset.connectionId;
        if (!connectionId) {
          return;
        }
        set(opened$, true);
        const embedded =
          element.dataset.embedded && sidebar ? sidebar : undefined;
        const params = get(embedded ? panelSearchParams$ : searchParams$);
        const resume =
          element.dataset.resume ??
          (embedded && params.get("pnl_connectionId") === connectionId
            ? uuid().safeParse(params.get("pnl_sessionId")).data
            : params.get("terminal") === connectionId
              ? uuid().safeParse(params.get("session")).data
              : undefined);
        signal.addEventListener(
          "abort",
          () => {
            set(client$, null);
            set(view$, initial());
          },
          { once: true },
        );
        set(view$, initial());
        set(client$, null);

        const update = (change: Partial<View>) => {
          if (!signal.aborted) {
            set(view$, (current) => {
              return { ...current, ...change };
            });
          }
        };
        let close: (() => void) | undefined;
        let endPhase: "disconnected" | "denied" = "disconnected";
        async function connect(connectionId: string) {
          const verified = await set(reverify$, signal);
          signal.throwIfAborted();
          if (!verified) {
            return;
          }
          const response = await set(
            openBrowserStream$,
            connectionId,
            "terminal",
            signal,
          );
          signal.throwIfAborted();
          if (response.status !== 200) {
            if (response.status === 403 || response.status === 404) {
              endPhase = "denied";
            }
            return;
          }

          close = response.body.close;
          signal.addEventListener("abort", close, { once: true });
          const owner = set(resetView$, signal);
          const channel = terminalChannel(response.body.stream);
          const writer = serialWriter(channel, owner, close);
          const send = (request: Request) => {
            writer.send(
              request.type === "create"
                ? { ...request, cwd: element.dataset.cwd }
                : request,
            );
          };
          await Promise.all([
            writer.done,
            runView(
              {
                element,
                loadRuntime: () => {
                  return get(terminalRuntime$);
                },
                update,
                send,
                resume,
                rtt: () => {
                  return response.body.session.networkStats?.()?.rttMs;
                },
                sidebar: embedded
                  ? {
                      active: () => {
                        return get(embedded.active$);
                      },
                      empty: () => {
                        set(embedded.empty$);
                      },
                    }
                  : undefined,
                ready: (send) => {
                  set(client$, { send });
                },
              },
              channel,
              owner,
            ),
          ]);
        }
        await connect(connectionId).finally(() => {
          // Unmount closes the stream via the abort listener. For a live
          // owner, release it even when channel setup or either direction fails.
          signal.throwIfAborted();
          if (close) {
            signal.removeEventListener("abort", close);
            set(resetView$);
            close();
          }
          set(client$, null);
          update({ phase: endPhase, control: false });
        });
      },
    ),
  );

  return {
    ...createTerminalControls(view$, client$),
    resources: sidebar?.dashboard ?? createResourceMonitor(),
    opened$: computed((get) => {
      return get(opened$);
    }),
    mountTerminal$,
  };
}
export type TerminalSignals = ReturnType<typeof createTerminalSignals>;
export const standaloneTerminal = createTerminalSignals();

type Channel = ReturnType<typeof terminalChannel>;
type Request = Parameters<Channel["send"]>[0];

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

interface SidebarSession {
  active: () => boolean;
  empty: () => void;
}
export function mountScreen(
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
async function runView(
  {
    element,
    loadRuntime,
    update,
    send,
    resume,
    rtt,
    sidebar,
    ready,
  }: {
    element: HTMLDivElement;
    loadRuntime: typeof loadTerminalRuntime;
    update: (change: Partial<View>) => void;
    send: (request: Request) => void;
    resume: string | undefined;
    rtt: () => number | undefined;
    sidebar: SidebarSession | undefined;
    ready: (send: (action: TerminalAction) => void) => void;
  },
  channel: Channel,
  signal: AbortSignal,
) {
  signal.throwIfAborted();
  let id: string | undefined;
  let control = false;
  let screen: ReturnType<typeof mountScreen> | undefined;
  const active = () => {
    return !sidebar || (sidebar.active() && !element.closest("[hidden]"));
  };
  const sessions = trackSessions(send, update, ready, {
    resume,
    sidebar,
    rtt,
  });
  async function fit(focus = false) {
    if (!document.hidden && active()) {
      await waitForAnimationFrame(signal);
      if (active()) {
        screen?.resize();
        if (focus) {
          screen?.term.focus();
        }
      }
    }
  }
  while (!signal.aborted) {
    const message = await channel.receive();
    signal.throwIfAborted();
    switch (message.type) {
      case "list": {
        sessions.receiveList(message);
        await fit();
        break;
      }
      case "snapshot": {
        control = false;
        id = message.id;
        sessions.attached(id);
        if (!screen) {
          const runtime = await loadRuntime();
          signal.throwIfAborted();
          screen = mountScreen(
            runtime,
            element,
            send,
            {
              controlledId: () => {
                return control ? id : undefined;
              },
              active,
            },
            signal,
          );
        }
        const { term } = screen;
        term.reset();
        term.resize(message.cols, message.rows);
        term.clear();
        update({ id, control, phase: "ready" });
        break;
      }
      case "control": {
        control = message.control;
        update({ control });
        if (control) {
          await fit(true);
        }
        break;
      }
      case "size": {
        screen?.term.resize(message.cols, message.rows);
        break;
      }
      case "output": {
        screen?.term.write(
          Uint8Array.from(atob(message.data), (char) => {
            return char.charCodeAt(0);
          }),
        );
        break;
      }
      case "detached": {
        id = undefined;
        control = false;
        // Ghostty can reuse cells from the previous screen after a resize and reset.
        screen?.term.reset();
        screen?.term.clear();
        update({ id, control, phase: "ready" });
        sessions.detached();
        break;
      }
      case "ended": {
        // The active view gets its own detached event.
        if (message.id !== id) {
          send({ type: "list" });
        }
        break;
      }
      case "unavailable": {
        update({ phase: "unavailable" });
        send({ type: "list" });
        break;
      }
    }
  }
}

function createTerminalControls(
  view$: State<View>,
  client$: State<TerminalClient | null>,
) {
  const terminalView$ = computed((get) => {
    return get(view$);
  });
  const terminalAction$ = command(({ get }, action: TerminalAction) => {
    get(client$)?.send(action);
  });
  const attempt$ = state(0);
  const terminalAttempt$ = computed((get) => {
    return get(attempt$);
  });
  const reconnectTerminal$ = command(({ set }) => {
    return set(attempt$, (n) => {
      return n + 1;
    });
  });

  return {
    ensureSession$: command(({ get, set }) => {
      const view = get(view$);
      if (view.phase === "ready" && view.id && view.ids.includes(view.id)) {
        return;
      }
      if (view.phase === "ready" || view.phase === "unavailable") {
        const first = view.ids[0];
        set(
          terminalAction$,
          first ? { type: "attach", id: first } : { type: "create" },
        );
      }
    }),
    terminalView$,
    terminalAction$,
    terminalAttempt$,
    reconnectTerminal$,
  };
}

function trackSessions(
  send: (request: Request) => void,
  update: (change: Partial<View>) => void,
  ready: (send: (action: TerminalAction) => void) => void,
  {
    resume,
    sidebar,
    rtt,
  }: {
    resume: string | undefined;
    sidebar: SidebarSession | undefined;
    rtt: () => number | undefined;
  },
) {
  let firstList = true;
  let followExit = false;
  let order: string[] = [];
  ready(send);
  send({ type: "list" });

  function receiveList(
    message: Extract<Awaited<ReturnType<Channel["receive"]>>, { type: "list" }>,
  ) {
    const sample = rtt();
    const latency = sample === undefined ? undefined : Math.round(sample);
    const { titles } = message;
    // The node's UUID order is not creation order. Don't move existing tabs.
    order = [
      ...order.filter((key) => {
        return message.ids.includes(key);
      }),
      ...message.ids.filter((key) => {
        return !order.includes(key);
      }),
    ];
    const ids = order;
    update({ ids, titles, latency });
    if (followExit) {
      followExit = false;
      if (sidebar?.active()) {
        if (ids[0]) {
          send({ type: "attach", id: ids[0] });
        } else {
          sidebar.empty();
        }
      }
    }
    if (firstList) {
      firstList = false;
      if (sidebar && !sidebar.active()) {
        update({ phase: "ready" });
        return;
      }
      if (resume) {
        send({ type: "attach", id: resume });
      } else if (ids.length === 0) {
        send({ type: "create" });
      } else if ((sidebar || ids.length === 1) && ids[0]) {
        send({ type: "attach", id: ids[0] });
      } else {
        update({ phase: "ready" });
      }
    }
  }
  return {
    receiveList,
    attached: (id: string) => {
      // A new shell's snapshot can arrive before its first list entry.
      if (!order.includes(id)) {
        send({ type: "list" });
      }
    },
    detached: () => {
      // A removal snapshot can precede detach. A lagging viewer can also
      // detach without any change to the list. Resync before following.
      followExit = Boolean(sidebar?.active());
      send({ type: "list" });
    },
  };
}
