import {
  agentChannel,
  type AgentAction,
  type AgentCatalog,
} from "@okouai/core/node-tunnel/agent";
import { command, computed, state, type State, type Command } from "ccstate";
import {
  createTerminalStream,
  createScreen,
  terminalRuntime$,
  serialWriter,
  type TerminalStream,
  type StreamPhase,
} from "./terminal-stream.ts";
import { panelRouteParams$, replacePanelParams$ } from "./route.ts";
interface AgentView extends AgentCatalog {
  phase: StreamPhase | "pending" | "ready" | "empty" | "unavailable";
  name?: string;
}

type Dialog = "new" | "end" | null;
type Action = Exclude<AgentAction, { type: "list" }>;
type AgentSender = (action: Action) => void;

function initial(): AgentView {
  return { phase: "connecting", sessions: [], agents: [] };
}

const agentSession$ = computed((get) => {
  return get(panelRouteParams$).get("pnl_agentSession") ?? undefined;
});

export function createAgentSignals(connectionId: string) {
  const view$ = state<AgentView>(initial());
  const send$ = state<AgentSender | null>(null);
  const dialog$ = state<Dialog>(null);
  const select$ = command(({ get, set }, name: string | undefined) => {
    const params = new URLSearchParams(get(panelRouteParams$));
    if (
      params.get("pnl_connectionId") !== connectionId ||
      get(agentSession$) === name
    ) {
      return;
    }
    if (name) {
      params.set("pnl_agentSession", name);
    } else {
      params.delete("pnl_agentSession");
    }
    set(replacePanelParams$, params);
  });
  const resetView$ = command(({ set }, phase: StreamPhase) => {
    set(send$, null);
    set(dialog$, null);
    set(view$, { ...initial(), phase });
  });
  const run$ = createAgentReader(view$, send$, dialog$, select$);
  const connection = createTerminalStream("agent", run$, resetView$);
  return {
    mount$: connection.mount$,
    close$: connection.close$,
    reconnect$: command(({ set }, signal: AbortSignal) => {
      set(connection.open$, connectionId, signal);
    }),
    view$: computed((get) => {
      return get(view$);
    }),
    dialog$: computed((get) => {
      return get(dialog$);
    }),
    sync$: command(({ get, set }, signal: AbortSignal) => {
      if (!get(connection.opened$)) {
        set(connection.open$, connectionId, signal);
        return;
      }
      const view = get(view$);
      const name = get(agentSession$);
      if (
        name &&
        name !== view.name &&
        view.phase !== "pending" &&
        view.phase !== "connecting"
      ) {
        set(dialog$, null);
        get(send$)?.({ type: "attach", name });
      }
    }),
    showDialog$: command(({ set }, next: Dialog) => {
      set(dialog$, next);
    }),
    action$: command(({ get, set }, action: Action) => {
      const view = get(view$);
      if (view.phase === "pending" || view.phase === "connecting") {
        return;
      }
      set(dialog$, null);
      get(send$)?.(action);
    }),
  };
}

function createAgentReader(
  view$: State<AgentView>,
  send$: State<AgentSender | null>,
  dialog$: State<Dialog>,
  select$: Command<void, [string | undefined]>,
) {
  return command(
    async (
      { get, set },
      { element, stream, close }: TerminalStream,
      signal: AbortSignal,
    ) => {
      const channel = agentChannel(stream);
      const update = (change: Partial<AgentView>) => {
        set(view$, (current) => {
          return { ...current, ...change };
        });
      };
      const writer = serialWriter(channel, signal, close);
      let id: string | undefined;
      const screen = createScreen(
        element,
        writer.send,
        () => {
          return id;
        },
        signal,
      );
      const send: AgentSender = (action) => {
        // Stop local input synchronously, before queuing the switch. Only
        // the next viewer's snapshot can arm the keyboard again.
        id = undefined;
        if (
          action.type === "attach" &&
          !get(view$).sessions.some((s) => {
            return s.name === action.name && s.state !== "ended";
          })
        ) {
          update({ phase: "unavailable", name: undefined });
          return;
        }
        update({ phase: "pending" });
        writer.send(action);
      };
      set(send$, () => {
        return send;
      });
      let first = true;
      async function receive() {
        writer.send({ type: "list" });
        while (!signal.aborted) {
          const frame = await channel.receive();
          signal.throwIfAborted();
          switch (frame.type) {
            case "agents": {
              update({ sessions: frame.sessions, agents: frame.agents });
              if (first) {
                first = false;
                const name =
                  get(agentSession$) ??
                  frame.sessions.find((s) => {
                    return s.state !== "ended";
                  })?.name;
                if (name) {
                  send({ type: "attach", name });
                } else {
                  update({ phase: "empty" });
                }
              }
              break;
            }
            case "snapshot": {
              const runtime = await get(terminalRuntime$);
              signal.throwIfAborted();
              screen.snapshot(runtime, frame);
              id = frame.id;
              update({ phase: "ready", name: frame.name });
              set(select$, frame.name);
              await screen.fit(true);
              signal.throwIfAborted();
              break;
            }
            case "output": {
              if (id) {
                screen.output(frame.data);
              }
              break;
            }
            case "size": {
              if (id) {
                screen.size(frame.cols, frame.rows);
              }
              break;
            }
            case "detached": {
              if (id) {
                id = undefined;
                set(select$, undefined);
                update({ phase: "unavailable", name: undefined });
                if (get(dialog$) === "end") {
                  set(dialog$, null);
                }
              }
              break;
            }
            case "stopped": {
              set(select$, undefined);
              update({ phase: "empty", name: undefined });
              break;
            }
            case "unavailable": {
              set(select$, undefined);
              update({ phase: "unavailable", name: undefined });
              break;
            }
          }
        }
      }

      await Promise.all([writer.done, receive()]);
    },
  );
}
