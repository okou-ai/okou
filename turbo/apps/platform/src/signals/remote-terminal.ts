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
import {
  command,
  computed,
  state,
  type Computed,
  type Command,
  type State,
} from "ccstate";
import { animationFrame } from "signal-timers";
import { uuid } from "zod";

import {
  searchParams$,
  panelRouteParams$,
  updatePanelSearchParams$,
  replaceSearchParams$,
} from "./route.ts";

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
  active$: Computed<boolean>;
  cwd$: Computed<string | undefined>;
  empty$: Command<void, []>;
}
function createTerminalModel(
  pendingNew$: State<boolean>,
  preferred$: State<string | undefined>,
  inputEnabled$: State<boolean>,
  sidebar?: TerminalNavigation,
) {
  const view$ = state<View>(initial());
  const input = createTerminalInput<TerminalAction>();
  const params$ = sidebar ? panelRouteParams$ : searchParams$;
  const sessionKey = sidebar ? "pnl_sessionId" : "session";
  const sessionId$ = computed((get) => {
    if (sidebar && get(params$).get("pnl_tool") !== "terminal") {
      return undefined;
    }
    return uuid().safeParse(get(params$).get(sessionKey)).data;
  });
  const resetView$ = command(({ set }, phase: StreamPhase) => {
    set(view$, { ...initial(), phase });
    if (sidebar) {
      set(inputEnabled$, false);
    }
    if (phase !== "connecting") {
      set(pendingNew$, false);
    }
  });
  const update$ = command(({ set }, change: Partial<View>) => {
    set(view$, (current) => {
      return { ...current, ...change };
    });
  });
  const route$ = command(({ get, set }, id: string | undefined) => {
    set(preferred$, id);
    if ((sidebar && !get(sidebar.active$)) || id === get(sessionId$)) {
      return;
    }
    const params = new URLSearchParams(get(params$));
    if (id) {
      params.set(sessionKey, id);
    } else {
      params.delete(sessionKey);
    }
    set(sidebar ? updatePanelSearchParams$ : replaceSearchParams$, params);
  });
  const terminalAction$ = command(({ get, set }, action: Action) => {
    const view = get(view$);
    if (action.type === "attach" && action.id === view.id) {
      return;
    }
    if (action.type === "attach" || action.type === "create") {
      if (sidebar) {
        // The host grants control to the creator. Attaching stays read-only
        // until the viewer explicitly requests control.
        set(inputEnabled$, action.type === "create" && !document.hidden);
      }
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
  const inputId$ = computed((get) => {
    const view = get(view$);
    if (
      sidebar &&
      (!get(sidebar.active$) || !get(inputEnabled$) || !view.control)
    ) {
      return undefined;
    }
    return view.id;
  });
  const control$ = command(({ get, set }, enabled: boolean) => {
    if (sidebar && !enabled && get(view$).control) {
      set(inputEnabled$, false);
    }
    set(update$, { control: enabled });
  });
  return {
    view$: computed((get) => {
      return get(view$);
    }),
    inputId$,
    control$,
    input,
    sessionId$,
    update$,
    resetView$,
    route$,
    terminalAction$,
  };
}

function createTerminalSessions(sidebar?: TerminalNavigation) {
  const pendingNew$ = state(false);
  const preferred$ = state<string | undefined>(undefined);
  const inputEnabled$ = state(!sidebar);
  const model = createTerminalModel(
    pendingNew$,
    preferred$,
    inputEnabled$,
    sidebar,
  );
  const { view$, input, sessionId$, update$, route$, terminalAction$ } = model;
  const select$ = command(({ get, set }, reason: Selection) => {
    const { ids } = get(view$);
    if (get(pendingNew$)) {
      set(pendingNew$, false);
      if (sidebar && get(sidebar.active$)) {
        set(terminalAction$, { type: "create" });
        return;
      }
    }
    const resume =
      reason === "open" && (!sidebar || get(sidebar.active$))
        ? get(sessionId$)
        : undefined;
    const previous = get(preferred$);
    const id =
      resume ??
      (sidebar && previous && ids.includes(previous)
        ? previous
        : sidebar || ids.length === 1
          ? ids[0]
          : undefined);
    if (id) {
      set(terminalAction$, { type: "attach", id });
    } else if (sidebar) {
      set(update$, { phase: "ready" });
      if (reason === "exit" && get(sidebar.active$)) {
        set(sidebar.empty$);
      }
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
    const follow = !!sidebar;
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
      const firstShell =
        sidebar &&
        get(view$).phase === "ready" &&
        !get(view$).ids.length &&
        !get(view$).id &&
        message.ids.length > 0;
      set(update$, {
        ids: tabOrder(get(view$).ids, message.ids),
        titles: message.titles,
        latency: latency === undefined ? undefined : Math.round(latency),
      });
      if (firstShell) {
        set(select$, "open");
      }
    },
  );
  return {
    inputId$: model.inputId$,
    control$: model.control$,
    detached$,
    receiveList$,
    input,
    update$,
    select$,
    route$,
    sessionId$,
    resetView$: model.resetView$,
    terminalAction$,
    view$,
    clearIntent$: command(({ set }) => {
      set(pendingNew$, false);
      set(preferred$, undefined);
    }),
    stopInput$: command(({ set }) => {
      set(inputEnabled$, false);
    }),
    enabled$: computed((get) => {
      return get(inputEnabled$);
    }),
    take$: command(({ get, set }) => {
      const { id, control } = get(view$);
      if (!id || !sidebar || !get(sidebar.active$)) {
        return;
      }
      set(inputEnabled$, true);
      if (!control) {
        set(input.send$, { type: "take", id });
      }
    }),
    requestNew$: command(({ get, set }) => {
      const phase = get(view$).phase;
      if (phase === "ready" || phase === "unavailable") {
        set(terminalAction$, { type: "create" });
      } else {
        set(pendingNew$, true);
      }
    }),
  };
}

export function createTerminalSignals(sidebar?: TerminalNavigation) {
  const sessions = createTerminalSessions(sidebar);
  const { view$, sessionId$, terminalAction$, resetView$ } = sessions;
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
  const run$ = createTerminalReader(sessions, retain$);
  const connection = createTerminalStream(
    "terminal",
    sidebar ? "sidebar" : "standalone",
    run$,
    resetView$,
  );
  return {
    ...connection,
    resize$: command(({ get }) => {
      get(screen$)?.resize();
    }),
    terminalView$: view$,
    sessionId$,
    terminalAction$,
    clearIntent$: sessions.clearIntent$,
    inputEnabled$: computed((get) => {
      return get(sessions.enabled$) && get(view$).control;
    }),
    stopInput$: sessions.stopInput$,
    take$: command(({ get, set }) => {
      set(sessions.take$);
      if (get(view$).control) {
        get(screen$)?.resize(true);
      }
    }),
    create$: command(({ get, set }, id: string, signal: AbortSignal) => {
      const phase = get(view$).phase;
      if (
        !get(connection.opened$) ||
        phase === "denied" ||
        phase === "disconnected"
      ) {
        set(connection.open$, id, signal);
      }
      set(sessions.requestNew$);
    }),
    sync$: command(
      (
        { get, set },
        connectionId: string,
        signal: AbortSignal,
        passive?: boolean,
      ) => {
        if (!get(connection.opened$)) {
          set(connection.open$, connectionId, signal, passive);
          return;
        }
        const view = get(view$);
        const id = passive ? undefined : get(sessionId$);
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
  surface: TerminalStream["surface"],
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
    surface,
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
) {
  const { view$, input, update$, select$, route$, sessionId$ } = sessions;
  return command(
    async (
      { get, set },
      { surface, stream, session }: TerminalStream,
      signal: AbortSignal,
    ) => {
      const channel = terminalChannel(stream);
      const send = (packet: Request) => {
        set(input.send$, packet);
      };
      let selection: Selection | undefined = "open";
      const screen = createShellScreen(
        surface,
        send,
        () => {
          return get(sessions.inputId$);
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
                set(sessions.control$, message.control);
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
