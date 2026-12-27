import {
  createTerminalStream,
  createScreen,
  terminalRuntime$,
  serialWriter,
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
  id?: string;
  control: boolean;
}
function initial(): View {
  return { phase: "connecting", ids: [], control: false };
}
type Action = Exclude<TerminalAction, { type: "list" }>;
type TerminalSender = (action: Action) => void;
type Selection = "open" | "exit";
interface TerminalNavigation {
  dashboard: ReturnType<typeof createResourceMonitor>;
  active$: Computed<boolean>;
  cwd$: Computed<string | undefined>;
  empty$: Command<void, []>;
}
export function createTerminalSignals(sidebar?: TerminalNavigation) {
  const view$ = state<View>(initial());
  const send$ = state<TerminalSender | null>(null);
  const params$ = sidebar ? panelRouteParams$ : searchParams$;
  const sessionKey = sidebar ? "pnl_sessionId" : "session";
  const sessionId$ = computed((get) => {
    return uuid().safeParse(get(params$).get(sessionKey)).data;
  });
  const resetView$ = command(({ set }, phase: StreamPhase) => {
    set(send$, null);
    set(view$, { ...initial(), phase });
  });
  const update$ = command(({ get, set }, change: Partial<View>) => {
    set(view$, (current) => {
      return { ...current, ...change };
    });
    if ("id" in change && change.id !== get(sessionId$)) {
      const params = new URLSearchParams(get(params$));
      if (change.id) {
        params.set(sessionKey, change.id);
      } else {
        params.delete(sessionKey);
      }
      set(sidebar ? replacePanelParams$ : replaceSearchParams$, params);
    }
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
      get(send$)?.({ type: "attach", id });
    } else if (reason === "exit" && sidebar) {
      set(sidebar.empty$);
    } else if (ids.length === 0) {
      get(send$)?.({ type: "create" });
    } else {
      set(update$, { phase: "ready" });
    }
  });
  const run$ = createTerminalReader(view$, send$, update$, select$, sidebar);
  const connection = createTerminalStream("terminal", run$, resetView$);
  return {
    ...connection,
    terminalView$: computed((get) => {
      return get(view$);
    }),
    terminalAction$: command(({ get }, action: Action) => {
      if (action.type !== "attach" || action.id !== get(view$).id) {
        get(send$)?.(action);
      }
    }),
    ensureSession$: command(({ get, set }) => {
      const { phase, id } = get(view$);
      if ((phase === "ready" && !id) || phase === "unavailable") {
        set(select$, "open");
      }
    }),
    resources: sidebar?.dashboard ?? createResourceMonitor(),
    sync$: command(
      ({ get, set }, connectionId: string, signal: AbortSignal) => {
        if (!get(connection.opened$)) {
          set(connection.open$, connectionId, signal);
          return;
        }
        const view = get(view$);
        const id = get(sessionId$);
        if (view.phase === "ready" && id && id !== view.id) {
          get(send$)?.({ type: "attach", id });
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

function createTerminalReader(
  view$: State<View>,
  send$: State<TerminalSender | null>,
  update$: Command<void, [Partial<View>]>,
  select$: Command<void, [Selection]>,
  sidebar?: TerminalNavigation,
) {
  return command(
    async (
      { get, set },
      { element, stream, session, close }: TerminalStream,
      signal: AbortSignal,
    ) => {
      const channel = terminalChannel(stream);
      const writer = serialWriter(channel, signal, close);
      const send = (request: Request) => {
        writer.send(
          request.type === "create" && sidebar
            ? { ...request, cwd: get(sidebar.cwd$) }
            : request,
        );
      };
      set(send$, () => {
        return send;
      });
      let selection: Selection | undefined = "open";
      const screen = createScreen(
        element,
        send,
        () => {
          const { control, id } = get(view$);
          return control && (!sidebar || get(sidebar.active$)) ? id : undefined;
        },
        signal,
      );
      function detached() {
        const { id, ids } = get(view$);
        screen.clear();
        set(update$, { id: undefined, control: false, phase: "ready" });
        // A removal can arrive before detach. Only ask again when the
        // list might still contain the exited shell or the viewer lagged.
        const follow = sidebar && get(sidebar.active$);
        if (id && !ids.includes(id)) {
          if (follow) {
            set(select$, "exit");
          }
          return;
        }
        selection = follow ? "exit" : undefined;
        send({ type: "list" });
      }
      async function receive() {
        send({ type: "list" });
        while (!signal.aborted) {
          const message = await channel.receive();
          signal.throwIfAborted();
          switch (message.type) {
            case "list": {
              const sample = session.networkStats?.()?.rttMs;
              set(update$, {
                ids: tabOrder(get(view$).ids, message.ids),
                titles: message.titles,
                latency: sample === undefined ? undefined : Math.round(sample),
              });
              if (selection) {
                set(select$, selection);
                selection = undefined;
              }
              await screen.fit();
              signal.throwIfAborted();
              break;
            }
            case "snapshot": {
              // Request-only hosts may confirm a new shell without sending the list.
              if (!get(view$).ids.includes(message.id)) {
                send({ type: "list" });
              }
              const runtime = await get(terminalRuntime$);
              signal.throwIfAborted();
              screen.snapshot(runtime, message);
              set(update$, { id: message.id, control: false, phase: "ready" });
              break;
            }
            case "control": {
              set(update$, { control: message.control });
              if (message.control) {
                await screen.fit(true);
                signal.throwIfAborted();
              }
              break;
            }
            case "size": {
              screen.size(message.cols, message.rows);
              break;
            }
            case "output": {
              screen.output(message.data);
              break;
            }
            case "detached": {
              detached();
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
              set(update$, { id: get(view$).id, phase: "unavailable" });
              send({ type: "list" });
              break;
            }
          }
        }
      }
      await Promise.all([writer.done, receive()]);
    },
  );
}
