import {
  agentChannel,
  type AgentAction,
  type AgentCatalog,
} from "@okouai/core/node-tunnel/agent";
import { command, computed, state } from "ccstate";
import { openBrowserStream$ } from "./open-browser-stream.ts";
import {
  mountScreen,
  serialWriter,
  terminalRuntime$,
} from "./remote-terminal.ts";
import { reverify$ } from "./reverification.ts";
import { onRef, resetSignal, waitForAnimationFrame } from "./utils.ts";

interface AgentView extends AgentCatalog {
  phase:
    | "connecting"
    | "pending"
    | "ready"
    | "empty"
    | "unavailable"
    | "denied"
    | "disconnected";
  name?: string;
}

function initial(): AgentView {
  return { phase: "connecting", sessions: [], agents: [] };
}

export function createAgentSignals(connectionId: string) {
  const view$ = state<AgentView>(initial());
  const previous$ = state<string | undefined>(undefined);
  const client$ = state<{ send: (action: AgentAction) => void } | null>(null);
  const dialog$ = state<"new" | "end" | null>(null);
  const attempt$ = state(0);
  const reset$ = resetSignal();
  const mount$ = onRef(
    command(
      async ({ get, set }, element: HTMLDivElement, signal: AbortSignal) => {
        set(view$, initial());
        set(client$, null);
        set(dialog$, null);
        signal.addEventListener(
          "abort",
          () => {
            set(client$, null);
            set(dialog$, null);
            set(view$, initial());
          },
          { once: true },
        );
        const update = (change: Partial<AgentView>) => {
          if (!signal.aborted) {
            set(view$, (current) => {
              return { ...current, ...change };
            });
          }
        };
        let close: (() => void) | undefined;
        let failure: AgentView["phase"] = "disconnected";
        async function connect() {
          const verified = await set(reverify$, signal);
          signal.throwIfAborted();
          if (!verified) {
            failure = "denied";
            return;
          }
          const response = await set(
            openBrowserStream$,
            connectionId,
            "agent",
            signal,
          );
          signal.throwIfAborted();
          if (response.status !== 200) {
            if (response.status === 403 || response.status === 404) {
              failure = "denied";
            }
            return;
          }
          close = response.body.close;
          signal.addEventListener("abort", close, { once: true });
          const owner = set(reset$, signal);
          const channel = agentChannel(response.body.stream);
          await runAgentView(
            {
              element,
              channel,
              close,
              previous: get(previous$),
              loadRuntime: () => {
                return get(terminalRuntime$);
              },
              register: (send) => {
                set(client$, { send });
              },
              remember: (name) => {
                set(previous$, name);
              },
              update,
            },
            owner,
          );
        }
        await connect().finally(() => {
          signal.throwIfAborted();
          if (close) {
            signal.removeEventListener("abort", close);
            set(reset$);
            close();
          }
          set(dialog$, null);
          set(client$, null);
          update({ phase: failure });
        });
      },
    ),
  );
  return {
    mount$,
    view$: computed((get) => {
      return get(view$);
    }),
    dialog$: computed((get) => {
      return get(dialog$);
    }),
    attempt$: computed((get) => {
      return get(attempt$);
    }),
    reconnect$: command(({ set }) => {
      set(attempt$, (n) => {
        return n + 1;
      });
    }),
    showDialog$: command(({ set }, next: "new" | "end" | null) => {
      set(dialog$, next);
    }),
    action$: command(({ get, set }, action: AgentAction) => {
      const view = get(view$);
      if (view.phase === "pending" || view.phase === "connecting") {
        return;
      }
      if (action.type !== "list") {
        set(dialog$, null);
      }
      get(client$)?.send(action);
    }),
  };
}

function selectSession(
  { sessions }: AgentCatalog,
  previous: string | undefined,
) {
  const live = sessions.filter((s) => {
    return s.state !== "ended";
  });
  return (
    live.find((s) => {
      return s.name === previous;
    }) ?? live[0]
  );
}

type Channel = ReturnType<typeof agentChannel>;
async function runAgentView(
  {
    element,
    channel,
    close,
    previous,
    loadRuntime,
    register,
    remember,
    update,
  }: {
    element: HTMLDivElement;
    channel: Channel;
    close: () => void;
    previous: string | undefined;
    loadRuntime: () => Promise<Parameters<typeof mountScreen>[0]>;
    register: (send: (action: AgentAction) => void) => void;
    remember: (name: string | undefined) => void;
    update: (change: Partial<AgentView>) => void;
  },
  signal: AbortSignal,
) {
  const writer = serialWriter(channel, signal, close);
  let id: string | undefined;
  let screen: ReturnType<typeof mountScreen> | undefined;
  const send = (action: AgentAction) => {
    if (action.type !== "list") {
      // Stop local input synchronously, before queuing the switch. Only
      // the next viewer's snapshot can arm the keyboard again.
      id = undefined;
      update({ phase: "pending" });
    }
    writer.send(action);
  };
  register(send);
  let first = true;
  async function receive() {
    send({ type: "list" });
    while (!signal.aborted) {
      const frame = await channel.receive();
      signal.throwIfAborted();
      switch (frame.type) {
        case "agents": {
          update({ sessions: frame.sessions, agents: frame.agents });
          if (first) {
            first = false;
            const selected = selectSession(frame, previous);
            if (selected) {
              send({ type: "attach", name: selected.name });
            } else {
              update({ phase: "empty" });
            }
          }
          break;
        }
        case "snapshot": {
          if (!screen) {
            const runtime = await loadRuntime();
            signal.throwIfAborted();
            screen = mountScreen(
              runtime,
              element,
              writer.send,
              {
                active: () => {
                  return !signal.aborted && !element.closest("[hidden]");
                },
                controlledId: () => {
                  return id;
                },
              },
              signal,
            );
          }
          screen.term.reset();
          screen.term.resize(frame.cols, frame.rows);
          screen.term.clear();
          id = frame.id;
          remember(frame.name);
          update({ phase: "ready", name: frame.name });
          await waitForAnimationFrame(signal);
          signal.throwIfAborted();
          if (id === frame.id) {
            screen.resize();
            screen.term.focus();
          }
          break;
        }
        case "output": {
          if (id) {
            screen?.term.write(
              Uint8Array.from(atob(frame.data), (char) => {
                return char.charCodeAt(0);
              }),
            );
          }
          break;
        }
        case "size": {
          if (id) {
            screen?.term.resize(frame.cols, frame.rows);
          }
          break;
        }
        case "detached": {
          if (id) {
            id = undefined;
            update({ phase: "unavailable", name: undefined });
            send({ type: "list" });
          }
          break;
        }
        case "stopped": {
          remember(undefined);
          update({ phase: "empty", name: undefined });
          break;
        }
        case "unavailable": {
          update({ phase: "unavailable", name: undefined });
          break;
        }
      }
    }
  }

  await Promise.all([writer.done, receive()]);
}
