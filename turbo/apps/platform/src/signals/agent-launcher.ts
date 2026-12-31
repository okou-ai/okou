import { command, computed, state } from "ccstate";
import {
  agentChannel,
  type AgentAction,
  type AgentCatalog,
} from "@okouai/core/node-tunnel/agent";
import { openCatalogSession$, searchAgents$ } from "./agent-catalog.ts";
import {
  createAgentCatalog,
  createSessionDialog,
  type AgentPhase,
  type SessionAction,
} from "./remote-agent.ts";
import {
  createTerminalInput,
  createTerminalStream,
  type TerminalStream,
  type StreamPhase,
} from "./terminal-stream.ts";
import { navigatePanel$ } from "./route.ts";
import { onRef } from "./utils.ts";

type Intent = "new" | "history";
type Target = { id: string; name: string };

// The launch dialog owns its own verified Agent stream. Neither the live
// directory nor the active terminal can be used to prepare another computer.
const intent$ = state<Intent | null>(null);
const target$ = state<Target | null>(null);
const phase$ = state<AgentPhase>("connecting");
const data$ = state<AgentCatalog>({ agents: [], sessions: [] });
const input = createTerminalInput<AgentAction>();
const dialog = createSessionDialog(
  data$,
  computed(() => {
    return "";
  }),
);
const catalog = createAgentCatalog(data$, phase$, input, dialog);
const pending$ = state<string | null>(null);
const failed$ = state(false);

const reset$ = command(({ set }, phase: StreamPhase) => {
  set(phase$, phase);
  set(catalog.reset$);
  set(dialog.showDialog$, null);
  set(pending$, null);
  set(failed$, false);
});

const receive$ = command(
  async ({ get, set }, { stream }: TerminalStream, signal: AbortSignal) => {
    const channel = agentChannel(stream);
    let confirmed = false;
    async function read() {
      set(input.send$, { type: "list" });
      while (!signal.aborted) {
        const frame = await channel.receive();
        signal.throwIfAborted();
        switch (frame.type) {
          case "agents": {
            const checking = get(catalog.view$).checking;
            set(catalog.refresh$, frame);
            const name = get(pending$);
            if (name !== null) {
              if (!confirmed) {
                break;
              }
              const session = frame.sessions.find((s) => {
                return s.name === name && s.state !== "ended";
              });
              if (session) {
                set(opened$, session.instanceId);
                return;
              }
              set(failed$, true);
              set(pending$, null);
            }
            const first = get(phase$) === "connecting";
            set(phase$, "empty");
            if (
              (first || checking) &&
              get(intent$) === "new" &&
              frame.agents.length &&
              !get(dialog.dialog$)
            ) {
              set(dialog.showDialog$, "new");
            }
            break;
          }
          case "installResult": {
            set(catalog.finishInstall$, frame.success, frame.agents);
            break;
          }
          case "snapshot": {
            // A start/resume produces a snapshot, then a fresh catalog with
            // the immutable instance ID. A snapshot ID identifies only a viewer.
            confirmed = frame.name === get(pending$);
            break;
          }
          case "unavailable":
          case "detached": {
            confirmed = false;
            set(pending$, null);
            set(failed$, true);
            set(phase$, "unavailable");
            if (frame.type === "detached") {
              set(input.send$, { type: "list" });
            }
            break;
          }
        }
      }
    }
    await Promise.all([set(input.write$, channel.send, signal), read()]);
  },
);

const connection = createTerminalStream("agent", "sidebar", receive$, reset$);
const show$ = command(({ set }, intent: Intent | null) => {
  set(connection.close$);
  set(target$, null);
  set(intent$, intent);
});
const opened$ = command(({ get, set }, instanceId: string | undefined) => {
  const target = get(target$);
  if (!target) {
    return;
  }
  set(show$, null);
  set(searchAgents$, "");
  if (instanceId) {
    set(openCatalogSession$, { host: target.id, instanceId });
  } else {
    // Older hosts still have the Agent panel. Do not attach by name.
    set(
      navigatePanel$,
      new URLSearchParams({
        pnl_type: "node",
        pnl_tool: "agent",
        pnl_connectionId: target.id,
      }),
    );
  }
});
const action$ = command(({ get, set }, action: SessionAction) => {
  if (
    get(phase$) !== "empty" ||
    (action.type !== "start" && action.type !== "resume")
  ) {
    return;
  }
  set(phase$, "pending");
  set(failed$, false);
  set(pending$, action.name);
  set(input.send$, action);
});

export const agentLauncher = Object.freeze({
  ...dialog,
  action$,
  show$,
  requestInstall$: catalog.requestInstall$,
  checkAgents$: catalog.checkAgents$,
  view$: computed((get) => {
    return {
      ...get(catalog.view$),
      phase: get(phase$),
      target: get(target$),
      intent: get(intent$),
      failed: get(failed$),
      name: undefined,
    };
  }),
  mount$: onRef(
    command(({ set }, _element: HTMLDivElement, signal: AbortSignal) => {
      signal.addEventListener(
        "abort",
        () => {
          set(show$, null);
        },
        { once: true },
      );
    }),
  ),
  pick$: command(({ set }, target: Target, signal: AbortSignal) => {
    set(target$, target);
    set(connection.open$, target.id, signal);
  }),
  create$: command(({ get, set }) => {
    set(intent$, "new");
    set(failed$, false);
    if (get(data$).agents.length) {
      set(dialog.showDialog$, "new");
    }
  }),
});
