import type { AgentAction, AgentCatalog } from "@okouai/core/node-tunnel/agent";
import { command, computed, state, type State, type Computed } from "ccstate";
import type { createTerminalIO, StreamPhase } from "./terminal-stream.ts";

export type AgentPhase =
  StreamPhase | "pending" | "ready" | "empty" | "unavailable";
export type Agent = AgentCatalog["agents"][number];
export type SessionAction = Exclude<AgentAction, { type: "list" | "install" }>;
type Installation = { agent: Agent; status: "pending" | "failed" };

export type Catalog = AgentCatalog & { latency?: number };

function isConnectedPhase(phase: AgentPhase) {
  return phase === "empty" || phase === "ready" || phase === "unavailable";
}

export function createAgentCatalog(
  catalog$: State<Catalog>,
  phase$: State<AgentPhase> | Computed<AgentPhase>,
  input: ReturnType<typeof createTerminalIO<AgentAction>>,
) {
  // Both requests complete on a host frame. A write only enqueues the request.
  const operation$ = state<Installation | "checking" | null>(null);
  const installation$ = computed((get) => {
    const operation = get(operation$);
    return operation === "checking" ? null : operation;
  });

  const requestInstall$ = command(({ get, set }, agent: Agent) => {
    const catalog = get(catalog$);
    if (
      !isConnectedPhase(get(phase$)) ||
      !catalog.canInstall ||
      get(operation$) === "checking" ||
      get(installation$)?.status === "pending"
    ) {
      return;
    }
    set(operation$, { agent, status: "pending" });
    set(input.send$, { type: "install", agent });
  });

  const finishInstall$ = command(
    ({ get, set }, success: boolean, agents: AgentCatalog["agents"]) => {
      const installation = get(installation$);
      if (installation?.status !== "pending") {
        return;
      }
      set(catalog$, { ...get(catalog$), agents });
      const done = success && agents.includes(installation.agent);
      set(
        operation$,
        done ? null : { agent: installation.agent, status: "failed" },
      );
      return done && isConnectedPhase(get(phase$))
        ? installation.agent
        : undefined;
    },
  );

  return {
    view$: computed((get) => {
      return {
        ...get(catalog$),
        installation: get(installation$),
        checking: get(operation$) === "checking",
      };
    }),
    reset$: command(({ set }) => {
      set(catalog$, { sessions: [], agents: [] });
      set(operation$, null);
    }),
    refresh$: command(({ get, set }, frame: AgentCatalog, latency?: number) => {
      if (get(operation$) === "checking") {
        set(operation$, null);
      }
      const { agents, sessions, canInstall } = frame;
      set(catalog$, { agents, sessions, canInstall, latency });
    }),
    status$: command(({ get, set }, name: string, status: string) => {
      const catalog = get(catalog$);
      const sessions = catalog.sessions.map((session) => {
        return session.name === name && session.state !== "ended"
          ? { ...session, state: status }
          : session;
      });
      set(catalog$, { ...catalog, sessions });
    }),
    finishInstall$,
    requestInstall$,
    checkAgents$: command(({ get, set }) => {
      if (
        isConnectedPhase(get(phase$)) &&
        get(operation$) !== "checking" &&
        get(installation$)?.status !== "pending"
      ) {
        set(operation$, "checking");
        set(input.send$, { type: "list" });
      }
    }),
  };
}
