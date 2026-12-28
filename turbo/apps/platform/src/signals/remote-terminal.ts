import {
  createTerminalStream,
  createScreen,
  terminalRuntime$,
  createTerminalInput,
  type TerminalStream,
  type StreamPhase,
} from "./terminal-stream.ts";
import {
  terminalChannel,
  type TerminalAction,
} from "@okouai/core/node-tunnel/terminal";
import { command, computed, state, type Computed, type Command } from "ccstate";
import { animationFrame } from "signal-timers";
import { uuid } from "zod";

import {
  searchParams$,
  panelRouteParams$,
  replacePanelParams$,
  replaceSearchParams$,
} from "./route.ts";
import { createResourceMonitor } from "./node-resources.ts";

export const terminalConnection$ = computed((get) => {
  return uuid().safeParse(get(searchParams$).get("terminal")).data;
});

interface View {
  phase: StreamPhase | "ready" | "unavailable";
  ids: string[];
  titles?: Record<string, string>;
  latency?: number;
  // The host-confirmed shell id gates control and input until the next snapshot.
  id?: string;
  control: boolean;
}
function initial(): View {
  return { phase: "connecting", ids: [], control: false };
}
type Action = TerminalAction & { type: "create" | "attach" | "end" };
type Selection = "open" | "exit";
interface TerminalNavigation {
  dashboard: ReturnType<typeof createResourceMonitor>;
  active$: Computed<boolean>;
  cwd$: Computed<string | undefined>;
  empty$: Command<void, []>;
}
function createTerminalSessions(sidebar?: TerminalNavigation) {
  const view$ = state<View>(initial());
  const input = createTerminalInput<TerminalAction>();
  const params$ = sidebar ? panelRouteParams$ : searchParams$;
  const sessionKey = sidebar ? "pnl_sessionId" : "session";
  const sessionId$ = computed((get) => {
    return uuid().safeParse(get(params$).get(sessionKey)).data;
  });
  const resetView$ = command(({ set }, phase: StreamPhase) => {
    set(view$, { ...initial(), phase });
  });
  const update$ = command(({ set }, change: Partial<View>) => {
    set(view$, (current) => {
      return { ...current, ...change };
    });
  });
  const route$ = command(({ get, set }, id: string | undefined) => {
    if (id === get(sessionId$)) {
      return;
    }
    const params = new URLSearchParams(get(params$));
    if (id) {
      params.set(sessionKey, id);
    } else {
      params.delete(sessionKey);
    }
    set(sidebar ? replacePanelParams$ : replaceSearchParams$, params);
  });
  const terminalAction$ = command(({ get, set }, action: Action) => {
    const view = get(view$);
    if (action.type === "attach" && action.id === view.id) {
      return;
    }
    if (action.type === "attach" || action.type === "create") {
      set(update$, { phase: "connecting", id: undefined, control: false });
      set(route$, action.type === "attach" ? action.id : undefined);
    }
    set(
      input.send$,
      action.type === "create" && sidebar
        ? { ...action, cwd: get(sidebar.cwd$) }
        : action,
    );
  });
  const select$ = command(({ get, set }, reason: Selection) => {
    if (sidebar && !get(sidebar.active$)) {
      set(update$, { phase: "ready" });
      return;
    }
    const { ids } = get(view$);
    const resume = reason === "open" ? get(sessionId$) : undefined;
    const id = resume ?? (sidebar || ids.length === 1 ? ids[0] : undefined);
    if (id) {
      set(terminalAction$, { type: "attach", id });
    } else if (reason === "exit" && sidebar) {
      set(sidebar.empty$);
    } else if (ids.length === 0) {
      set(terminalAction$, { type: "create" });
    } else {
      set(update$, { phase: "ready" });
    }
  });
  const detached$ = command(({ get, set }): Selection | undefined => {
    const { id, ids } = get(view$);
    set(route$, undefined);
    set(update$, { id: undefined, control: false, phase: "ready" });
    // A removal can arrive before detach. Only resync if the list still
    // contains the shell (including a viewer detached because of lag).
    const follow = sidebar && get(sidebar.active$);
    if (id && !ids.includes(id)) {
      if (follow) {
        set(select$, "exit");
      }
      return undefined;
    }
    set(input.send$, { type: "list" });
    return follow ? "exit" : undefined;
  });
  const receiveList$ = command(
    (
      { get, set },
      message: Extract<TerminalFrame, { type: "list" }>,
      latency?: number,
    ) => {
      set(update$, {
        ids: tabOrder(get(view$).ids, message.ids),
        titles: message.titles,
        latency: latency === undefined ? undefined : Math.round(latency),
      });
    },
  );
  return {
    detached$,
    receiveList$,
    input,
    update$,
    select$,
    route$,
    sessionId$,
    resetView$,
    terminalAction$,
    view$: computed((get) => {
      return get(view$);
    }),
    ensureSession$: command(({ get, set }) => {
      const { phase, id } = get(view$);
      if ((phase === "ready" && !id) || phase === "unavailable") {
        set(select$, "open");
      }
    }),
  };
}

export function createTerminalSignals(sidebar?: TerminalNavigation) {
  const sessions = createTerminalSessions(sidebar);
  const { view$, sessionId$, terminalAction$, ensureSession$, resetView$ } =
    sessions;
  const screen$ = state<TerminalScreen | null>(null);
  const retain$ = command(
    ({ set }, screen: TerminalScreen, signal: AbortSignal) => {
      set(screen$, screen);
      signal.addEventListener(
        "abort",
        () => {
          set(screen$, null);
        },
        { once: true },
      );
    },
  );
  const run$ = createTerminalReader(sessions, retain$, sidebar);
  const resources = sidebar?.dashboard ?? createResourceMonitor("standalone");
  const connection = createTerminalStream(
    sidebar ? "terminal" : "standalone",
    run$,
    resetView$,
  );
  return {
    ...connection,
    terminalView$: view$,
    terminalAction$,
    ensureSession$,
    resources,
    sync$: command(
      ({ get, set }, connectionId: string, signal: AbortSignal) => {
        if (!get(connection.opened$)) {
          set(connection.open$, connectionId, signal);
          return;
        }
        const view = get(view$);
        const id = get(sessionId$);
        if (
          (view.phase === "ready" || view.phase === "unavailable") &&
          id &&
          id !== view.id
        ) {
          set(terminalAction$, { type: "attach", id });
        } else if (view.id) {
          // A retained tab missed viewport changes while hidden. Let the tab
          // switch commit before measuring the same shell again.
          animationFrame(
            () => {
              if (get(view$).id === view.id) {
                get(screen$)?.resize(true);
              }
            },
            { signal },
          );
        }
      },
    ),
  };
}
export type TerminalSignals = ReturnType<typeof createTerminalSignals>;
export const standaloneTerminal = createTerminalSignals();

type Channel = ReturnType<typeof terminalChannel>;
type Request = Parameters<Channel["send"]>[0];

// The Node reports UUID order. Preserve the order of already visible shells.
function tabOrder(current: string[], next: string[]) {
  return [
    ...current.filter((key) => {
      return next.includes(key);
    }),
    ...next.filter((key) => {
      return !current.includes(key);
    }),
  ];
}

type TerminalFrame = Awaited<ReturnType<Channel["receive"]>>;
// An unavailable reply carries no id. Correlate it and snapshots with the
// last attach/create sent on this channel, independently of history changes.
function shellRequests(channel: Channel, send: (packet: Request) => void) {
  let sentId: string | undefined;
  return {
    write(packet: Request) {
      if (packet.type === "attach" || packet.type === "create") {
        sentId = packet.type === "attach" ? packet.id : undefined;
      }
      return channel.send(packet);
    },
    accept(selected: string | undefined, snapshotId?: string) {
      if (snapshotId && sentId && sentId !== snapshotId) {
        return false;
      }
      if (selected && selected !== sentId) {
        send({ type: "attach", id: selected });
        return false;
      }
      sentId = snapshotId;
      return true;
    },
  };
}

function createShellScreen(
  element: HTMLDivElement,
  send: (packet: Request) => void,
  activeId: () => string | undefined,
  signal: AbortSignal,
) {
  // A shell has a single controller. Claim once on entry, then only on
  // local input so two attached windows cannot keep taking it from each other.
  let control: "opening" | "taking" | "active" | "idle" = "opening";
  let writingOutput = false;
  function take(id: string) {
    if (control !== "taking") {
      control = "taking";
      send({ type: "take", id });
    }
  }
  const screen = createScreen(
    element,
    (packet) => {
      if (control !== "active") {
        // Ghostty emits terminal replies synchronously during output.
        if (packet.type === "resize" || writingOutput || document.hidden) {
          return;
        }
        // The shared FIFO puts take ahead of the very first keystroke.
        take(packet.id);
      }
      send(packet);
    },
    activeId,
    signal,
  );
  return {
    ...screen,
    enter() {
      control = "opening";
    },
    output(data: string) {
      writingOutput = true;
      screen.output(data);
      writingOutput = false;
    },
    async control(enabled: boolean) {
      if (enabled) {
        control = "active";
        await screen.fit(true);
      } else if (control !== "taking") {
        const id = activeId();
        if (control === "opening" && id && !document.hidden) {
          take(id);
        } else {
          control = "idle";
        }
      }
    },
  };
}

type TerminalScreen = ReturnType<typeof createScreen>;

function createTerminalReader(
  sessions: ReturnType<typeof createTerminalSessions>,
  retain$: Command<void, [TerminalScreen, AbortSignal]>,
  sidebar?: TerminalNavigation,
) {
  const { view$, input, update$, select$, route$, sessionId$ } = sessions;
  return command(
    async (
      { get, set },
      { element, stream, session }: TerminalStream,
      signal: AbortSignal,
    ) => {
      const channel = terminalChannel(stream);
      const send = (packet: Request) => {
        set(input.send$, packet);
      };
      let selection: Selection | undefined = "open";
      const screen = createShellScreen(
        element,
        send,
        () => {
          return !sidebar || get(sidebar.active$) ? get(view$).id : undefined;
        },
        signal,
      );
      const requests = shellRequests(channel, send);
      set(retain$, screen, signal);
      async function snapshot(
        message: Extract<TerminalFrame, { type: "snapshot" }>,
      ) {
        // Request-only hosts may confirm a new shell without sending the list.
        if (!get(view$).ids.includes(message.id)) {
          send({ type: "list" });
        }
        const runtime = await get(terminalRuntime$);
        signal.throwIfAborted();
        const selected = get(sessionId$);
        if (!requests.accept(selected, message.id)) {
          return;
        }
        if (!selected) {
          set(route$, message.id);
        }
        // The host can also refresh the same shell on leaving an alternate screen.
        if (get(view$).id !== message.id) {
          screen.enter();
        }
        screen.snapshot(runtime, message);
        set(update$, { id: message.id, phase: "ready" });
      }
      async function receive() {
        send({ type: "list" });
        while (!signal.aborted) {
          const message = await channel.receive();
          signal.throwIfAborted();
          switch (message.type) {
            case "list": {
              set(
                sessions.receiveList$,
                message,
                session.networkStats?.()?.rttMs,
              );
              if (selection) {
                set(select$, selection);
                selection = undefined;
              }
              await screen.fit();
              signal.throwIfAborted();
              break;
            }
            case "snapshot": {
              await snapshot(message);
              signal.throwIfAborted();
              break;
            }
            case "control": {
              if (get(view$).id) {
                set(update$, { control: message.control });
                await screen.control(message.control);
                signal.throwIfAborted();
              }
              break;
            }
            case "size": {
              screen.size(message.cols, message.rows);
              break;
            }
            case "output": {
              if (get(view$).id) {
                screen.output(message.data);
              }
              break;
            }
            case "detached": {
              if (get(view$).id) {
                screen.clear();
                selection = set(sessions.detached$);
              }
              break;
            }
            case "ended": {
              // The active view gets its own detached event.
              const { id, ids } = get(view$);
              if (message.id !== id && ids.includes(message.id)) {
                send({ type: "list" });
              }
              break;
            }
            case "unavailable": {
              if (!requests.accept(get(sessionId$))) {
                break;
              }
              set(route$, undefined);
              set(update$, {
                phase: "unavailable",
                control: false,
                id: undefined,
              });
              send({ type: "list" });
              break;
            }
          }
        }
      }
      await Promise.all([set(input.write$, requests.write, signal), receive()]);
    },
  );
}
