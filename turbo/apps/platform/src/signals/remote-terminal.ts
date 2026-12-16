import { pairBrowserStream$ } from "./pair-browser-stream.ts";
import { reverify$ } from "./reverification.ts";
import { prepareTrickle } from "@okouai/core/node-tunnel/trickle";
import { rtcSignaling$ } from "./realtime.ts";
import { nodeTunnelContract } from "@okouai/api-contracts/client/node-tunnel";
import { openBrowserService } from "@okouai/core/node-tunnel/browser";
import {
  terminalChannel,
  type TerminalAction,
} from "@okouai/core/node-tunnel/terminal";
import { command, computed, state, type Computed, type Command } from "ccstate";
import { uuid } from "zod";
import { accept } from "../lib/accept.ts";
import { apiClient$ } from "./api-client.ts";
import { searchParams$ } from "./route.ts";
import { createResourceMonitor } from "./node-resources.ts";
import { monotonicNow } from "../lib/time.ts";
import { onRef, resetSignal, setLoop, waitForAnimationFrame } from "./utils.ts";

async function loadTerminalRuntime() {
  const { init, Terminal, FitAddon } = await import("ghostty-web");
  await init();
  return { Terminal, FitAddon };
}

// Share initialization (including failures) until the page is reloaded.
const terminalRuntime$ = computed(loadTerminalRuntime);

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
interface TerminalNavigation {
  dashboard: ReturnType<typeof createResourceMonitor>;
  active$: Computed<boolean>;
  empty$: Command<void, []>;
}
const openTerminal$ = command(
  async ({ get, set }, connectionId: string, signal: AbortSignal) => {
    const issue = get(apiClient$)(nodeTunnelContract);
    const paired = await set(
      pairBrowserStream$,
      connectionId,
      "terminal",
      signal,
    );
    signal.throwIfAborted();
    using rtc = paired ? undefined : prepareTrickle(get(rtcSignaling$), signal);
    const response =
      paired ??
      (await accept(
        issue.openTerminal({
          query: {
            rtcSocket: globalThis.RTCPeerConnection ? "1" : undefined,
            rtcSession: rtc?.session,
          },
          body: { connectionId },
          fetchOptions: { signal },
        }),
        [200, 400, 403, 404, 409, 503],
        signal,
        { showErrorToast: false },
      ));
    signal.throwIfAborted();
    if (response.status !== 200) {
      return response;
    }
    const opened =
      "paired" in response.body
        ? response.body.paired
        : await openBrowserService({
            ...response.body,
            rtc,
            target: "svc:terminal",
            version: __OKOU_APP_VERSION__,
            signal,
          });
    const { stream } = opened;
    const close = () => {
      if ("paired" in response.body) {
        response.body.paired.close();
      } else {
        opened.session.close();
      }
    };
    return {
      status: 200 as const,
      stream,
      close,
      pairingKey: response.body.pairingKey,
    };
  },
);

export function createTerminalSignals(sidebar?: TerminalNavigation) {
  const { view$, client$, ...controls } = createTerminalState();
  const resetView$ = resetSignal();
  const mountTerminal$ = onRef(
    command(
      async ({ get, set }, element: HTMLDivElement, signal: AbortSignal) => {
        const connectionId = element.dataset.connectionId;
        if (!connectionId) {
          return;
        }
        const embedded =
          element.dataset.embedded && sidebar ? sidebar : undefined;
        const params = get(searchParams$);
        const resume =
          element.dataset.resume ??
          (params.get("terminal") === connectionId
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
        async function connect(connectionId: string) {
          await set(reverify$, signal);
          const response = await set(openTerminal$, connectionId, signal);
          signal.throwIfAborted();
          if (response.status !== 200) {
            update({
              phase:
                response.status === 403 || response.status === 404
                  ? "denied"
                  : "disconnected",
            });
            return;
          }

          const { stream, close, pairingKey } = response;
          signal.addEventListener("abort", close, { once: true });
          const owner = set(resetView$, signal);
          const [outcome] = await Promise.allSettled([
            runView(
              {
                element,
                loadRuntime: () => {
                  return get(terminalRuntime$);
                },
                update,
                close,
                resume,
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
              terminalChannel(stream, pairingKey),
              owner,
            ),
          ]);
          signal.throwIfAborted();
          set(resetView$);
          signal.removeEventListener("abort", close);
          close();
          if (outcome.status === "rejected") {
            throw outcome.reason;
          }
        }
        const [result] = await Promise.allSettled([connect(connectionId)]);
        signal.throwIfAborted();
        set(client$, null);
        if (result.status === "rejected") {
          update({ phase: "disconnected", control: false });
        }
      },
    ),
  );

  return {
    ...controls,
    resources: sidebar?.dashboard ?? createResourceMonitor(),
    mountTerminal$,
  };
}
export type TerminalSignals = ReturnType<typeof createTerminalSignals>;
export const standaloneTerminal = createTerminalSignals();

type Channel = Awaited<ReturnType<typeof terminalChannel>>;
type Request = Parameters<Channel["send"]>[0];

function serialWriter(
  channel: Channel,
  element: HTMLDivElement,
  signal: AbortSignal,
  close: () => void,
) {
  let tail = Promise.resolve();
  let queued = 0;
  let stopped = false;
  async function write(
    previous: Promise<void>,
    request: Request,
    cost: number,
  ) {
    await previous;
    if (signal.aborted || stopped) {
      return;
    }
    const [outcome] = await Promise.allSettled([channel.send(request)]);
    queued -= cost;
    if (outcome.status === "rejected") {
      stopped = true;
      close();
    }
  }
  return (request: Request) => {
    const cost = request.type === "input" ? request.data.length : 1;
    queued += cost;
    if (queued > 262_144) {
      stopped = true;
      close();
      return;
    }
    const message =
      request.type === "create"
        ? { ...request, cwd: element.dataset.cwd }
        : request;
    tail = write(tail, message, cost);
  };
}

interface SidebarSession {
  active: () => boolean;
  empty: () => void;
}
function mountScreen(
  { Terminal, FitAddon }: Awaited<ReturnType<typeof loadTerminalRuntime>>,
  element: HTMLDivElement,
  send: (request: Request) => void,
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
    close,
    resume,
    sidebar,
    ready,
  }: {
    element: HTMLDivElement;
    loadRuntime: typeof loadTerminalRuntime;
    update: (change: Partial<View>) => void;
    close: () => void;
    resume: string | undefined;
    sidebar: SidebarSession | undefined;
    ready: (send: (action: TerminalAction) => void) => void;
  },
  handshake: Promise<Channel>,
  signal: AbortSignal,
) {
  const channel = await handshake;
  signal.throwIfAborted();
  const send = serialWriter(channel, element, signal, close);
  let id: string | undefined;
  let control = false;
  let screen: ReturnType<typeof mountScreen> | undefined;
  const active = () => {
    return !sidebar || sidebar.active();
  };
  const { refresh, receiveList, detached } = trackSessions(
    send,
    update,
    ready,
    { resume, sidebar },
    signal,
  );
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
        receiveList(message);
        await fit();
        break;
      }
      case "snapshot": {
        control = false;
        id = message.id;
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
        refresh();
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
        detached();
        id = undefined;
        control = false;
        // Ghostty can reuse cells from the previous screen after a resize and reset.
        screen?.term.reset();
        screen?.term.clear();
        update({ id, control, phase: "ready" });
        refresh();
        break;
      }
      case "ended": {
        refresh();
        break;
      }
      case "unavailable": {
        update({ phase: "unavailable" });
        refresh();
        break;
      }
    }
  }
}

function createTerminalState() {
  const view$ = state<View>(initial());
  const terminalView$ = computed((get) => {
    return get(view$);
  });
  const client$ = state<{ send: (action: TerminalAction) => void } | null>(
    null,
  );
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
    view$,
    client$,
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
  }: { resume: string | undefined; sidebar: SidebarSession | undefined },
  signal: AbortSignal,
) {
  let firstList = true;
  let followExit = false;
  let order: string[] = [];
  let requestedAt: number | undefined;
  function refresh() {
    if (requestedAt === undefined) {
      requestedAt = monotonicNow();
      send({ type: "list" });
    }
  }
  ready((action) => {
    if (action.type === "list") {
      refresh();
      return;
    }
    send(action);
  });
  // One outstanding list doubles as an end-to-end latency sample and
  // discovers shells started or renamed while we are viewing another tab.
  setLoop(
    () => {
      if (firstList || !document.hidden) {
        refresh();
      }
      return false;
    },
    3000,
    signal,
    { testIntervalMs: 3000 },
  );
  function receiveList(
    message: Extract<Awaited<ReturnType<Channel["receive"]>>, { type: "list" }>,
  ) {
    const latency =
      requestedAt === undefined
        ? undefined
        : Math.round(monotonicNow() - requestedAt);
    requestedAt = undefined;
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
    refresh,
    receiveList,
    detached: () => {
      followExit = Boolean(sidebar?.active());
    },
  };
}
