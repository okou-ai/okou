import {
  agentChannel,
  type AgentAction,
  type AgentCatalog,
  type AgentUnavailableReason,
} from "@okouai/core/node-tunnel/agent";
import {
  command,
  computed,
  state,
  type Command,
  type State,
  type Computed,
} from "ccstate";
import { uuid } from "zod";
import { agentLauncher } from "./agent-launcher.ts";
import {
  createAgentCatalog,
  type Agent,
  type AgentPhase,
  type Catalog,
  type SessionAction,
} from "./agent-session.ts";
import {
  createTerminalStream,
  createScreen,
  createTerminalIO,
  loadTerminalRuntime,
  type TerminalStream,
  type StreamPhase,
} from "./terminal-stream.ts";
import {
  panelRouteParams$,
  updatePanelSearchParams$,
  searchParams$,
  replaceSearchParams$,
} from "./route.ts";

export const agentConnection$ = computed((get) => {
  return uuid().safeParse(get(searchParams$).get("localAgent")).data;
});

function createSelection(standalone: boolean) {
  const params$ = standalone ? searchParams$ : panelRouteParams$;
  const key = standalone ? "session" : "pnl_agentSession";
  const session$ = computed((get) => {
    if (!standalone && get(params$).get("pnl_tool") !== "agent") {
      return undefined;
    }
    return get(params$).get(key) ?? undefined;
  });
  const select$ = command(({ get, set }, name: string | undefined) => {
    if (get(session$) === name) {
      return;
    }
    const params = new URLSearchParams(get(params$));
    if (name) {
      if (!standalone) {
        params.set("pnl_tool", "agent");
      }
      params.set(key, name);
    } else {
      params.delete(key);
    }
    set(standalone ? replaceSearchParams$ : updatePanelSearchParams$, params);
  });

  return { session$, select$ };
}

export type FailedAgentLaunch = {
  readonly agent: Agent;
  readonly cwd: string;
  readonly name: string;
  readonly reason?: AgentUnavailableReason;
};

type PendingStart = {
  readonly agent: Agent;
  readonly cwd: string;
  readonly name: string;
};

// A live attachment is the host's reply, not the session requested by the URL.
type Attachment =
  | StreamPhase
  | "pending"
  | "unavailable"
  | Pick<Snapshot, "id" | "name">
  | null;

function agentAttachment(
  attachment$: State<Attachment>,
  session$: Computed<string | undefined>,
) {
  const phase$ = computed((get): AgentPhase => {
    const attachment = get(attachment$);
    if (attachment === null) {
      return "empty";
    }
    return typeof attachment === "string" ? attachment : "ready";
  });
  const inputId$ = computed((get) => {
    const attachment = get(attachment$);
    return attachment &&
      typeof attachment === "object" &&
      attachment.name === get(session$)
      ? attachment.id
      : undefined;
  });
  return { phase$, inputId$ };
}

function hasSessionName(sessions: AgentCatalog["sessions"], name: string) {
  return sessions.some((session) => {
    return session.name === name;
  });
}

function createLaunchRecovery(
  catalog: ReturnType<typeof createAgentCatalog>,
  phase$: Computed<AgentPhase>,
) {
  const pendingStart$ = state<PendingStart | null>(null);
  const failedLaunch$ = state<FailedAgentLaunch | null>(null);
  return {
    failedLaunch$: computed((get) => {
      return get(failedLaunch$);
    }),
    clear$: command(({ set }) => {
      set(pendingStart$, null);
      set(failedLaunch$, null);
    }),
    trackAction$: command(({ set }, action: SessionAction) => {
      set(failedLaunch$, null);
      set(
        pendingStart$,
        action.type === "start"
          ? { agent: action.agent, cwd: action.cwd, name: action.name }
          : null,
      );
    }),
    finish$: command(
      (
        { get, set },
        phase: "empty" | "unavailable",
        reason?: AgentUnavailableReason,
      ) => {
        const pendingStart = get(pendingStart$);
        set(pendingStart$, null);
        if (phase !== "unavailable" || !pendingStart) {
          set(failedLaunch$, null);
          return;
        }
        const resolvedReason =
          reason ??
          (hasSessionName(get(catalog.view$).sessions, pendingStart.name)
            ? "alreadyExists"
            : undefined);
        set(failedLaunch$, { ...pendingStart, reason: resolvedReason });
      },
    ),
    reconcileCatalog$: command(
      ({ get, set }, sessions: AgentCatalog["sessions"]) => {
        const failed = get(failedLaunch$);
        if (
          get(phase$) === "unavailable" &&
          failed &&
          !failed.reason &&
          hasSessionName(sessions, failed.name)
        ) {
          set(failedLaunch$, { ...failed, reason: "alreadyExists" });
        }
      },
    ),
  };
}

function createAgentAttach({
  location,
  catalog,
  session$,
  select$,
  attachment$,
  ending$,
  launch,
  input,
}: {
  readonly location: "sidebar" | "standalone";
  readonly catalog: ReturnType<typeof createAgentCatalog>;
  readonly session$: Computed<string | undefined>;
  readonly select$: Command<void, [string | undefined]>;
  readonly attachment$: State<Attachment>;
  readonly ending$: State<string | null>;
  readonly launch: ReturnType<typeof createLaunchRecovery>;
  readonly input: ReturnType<typeof createTerminalIO<AgentAction>>;
}) {
  return command(({ get, set }) => {
    const { sessions } = get(catalog.view$);
    const requested = get(session$);
    if (
      location === "standalone" &&
      !requested &&
      get(searchParams$).has("agentRef")
    ) {
      set(attachment$, "unavailable");
      return;
    }
    if (location === "sidebar" && !requested) {
      set(attachment$, null);
      return;
    }
    const session = sessions.find((s) => {
      return s.state !== "ended" && (!requested || s.name === requested);
    });
    set(ending$, null);
    set(launch.clear$);
    if (!session) {
      set(attachment$, requested ? "unavailable" : null);
      return;
    }
    set(attachment$, "pending");
    set(select$, session.name);
    set(input.send$, { type: "attach", name: session.name });
  });
}

function createLauncherActions({
  panelId,
  projectCwd$,
  catalog,
  phase$,
  action$,
  retry$,
  launch,
}: {
  readonly panelId: string | undefined;
  readonly projectCwd$: Computed<string | undefined> | undefined;
  readonly catalog: ReturnType<typeof createAgentCatalog>;
  readonly phase$: Computed<AgentPhase>;
  readonly action$: Command<void, [SessionAction]>;
  readonly retry$: Command<void, []>;
  readonly launch: ReturnType<typeof createLaunchRecovery>;
}) {
  const openLauncher$ = command(
    (
      { get, set },
      options: { agent?: Agent; cwd: string; focusName?: boolean },
    ) => {
      const id = panelId ?? get(agentConnection$);
      if (id) {
        set(agentLauncher.show$, true, {
          id,
          view$: catalog.view$,
          phase$,
          action$,
          requestInstall$: catalog.requestInstall$,
          checkAgents$: catalog.checkAgents$,
          retry$,
          ...options,
        });
      }
    },
  );
  const createSession$ = command(({ get, set }, agent?: Agent) => {
    set(openLauncher$, {
      agent: agent ?? get(catalog.view$).agents[0],
      cwd: (projectCwd$ && get(projectCwd$)) ?? "~",
    });
  });
  const retryLaunch$ = command(({ get, set }) => {
    const failed = get(launch.failedLaunch$);
    if (failed) {
      set(openLauncher$, {
        agent: failed.agent,
        cwd: failed.cwd,
        focusName: true,
      });
    }
  });
  return { createSession$, retryLaunch$ };
}

export function createAgentPanel(
  location: "sidebar" | "standalone",
  projectCwd$?: Computed<string | undefined>,
  panelId?: string,
) {
  const catalog$ = state<Catalog>({ sessions: [], agents: [] });
  const { session$, select$ } = createSelection(location === "standalone");
  const attachment$ = state<Attachment>("connecting");
  const { phase$, inputId$ } = agentAttachment(attachment$, session$);
  const input = createTerminalIO<AgentAction>();
  const catalog = createAgentCatalog(catalog$, phase$, input);
  const ending$ = state<string | null>(null);
  const launch = createLaunchRecovery(catalog, phase$);

  const resetView$ = command(({ set }, phase: StreamPhase) => {
    set(ending$, null);
    set(launch.clear$);
    set(catalog.reset$);
    set(attachment$, phase);
  });

  // The URL selects a session. Only its snapshot can arm the keyboard.
  const attach$ = createAgentAttach({
    location,
    catalog,
    session$,
    select$,
    attachment$,
    ending$,
    launch,
    input,
  });

  const action$ = command(({ get, set }, action: SessionAction) => {
    const phase = get(phase$);
    if (phase !== "ready" && phase !== "empty" && phase !== "unavailable") {
      return;
    }
    set(ending$, null);
    set(launch.trackAction$, action);
    set(attachment$, "pending");
    if (action.type !== "stop") {
      set(select$, action.name);
    }
    set(input.send$, action);
  });

  const clearSelection$ = command(
    (
      { set },
      phase: "empty" | "unavailable",
      reason?: AgentUnavailableReason,
    ) => {
      set(launch.finish$, phase, reason);
      set(attachment$, phase === "empty" ? null : phase);
      set(select$, undefined);
      set(ending$, null);
    },
  );

  const showSessions$ = command(({ set }) => {
    set(clearSelection$, "empty");
  });

  const retry$ = command(({ set }) => {
    set(connection.retry$);
  });
  const { createSession$, retryLaunch$ } = createLauncherActions({
    panelId,
    projectCwd$,
    catalog,
    phase$,
    action$,
    retry$,
    launch,
  });
  const run$ = createAgentReader({
    createSession$,
    action$,
    catalog,
    session$,
    input,
    inputId$,
    attachment$,
    phase$,
    attach$,
    clearSelection$,
    launch,
  });
  const connection = createTerminalStream("agent", location, run$, resetView$);
  return Object.freeze({
    mount$: connection.mount$,
    resize$: input.resize$,
    close$: connection.close$,
    open$: connection.open$,
    retry$: connection.retry$,
    recover$: connection.recover$,
    requestInstall$: catalog.requestInstall$,
    checkAgents$: catalog.checkAgents$,
    view$: computed((get) => {
      const phase = get(phase$);
      return {
        ...get(catalog.view$),
        phase,
        name: get(inputId$) ? get(session$) : undefined,
        failedLaunch:
          phase === "unavailable" ? get(launch.failedLaunch$) : null,
      };
    }),
    createSession$,
    retryLaunch$,
    showSessions$,
    ending$: computed((get) => {
      return get(ending$);
    }),
    confirmEnd$: command(({ get, set }, open: boolean) => {
      set(ending$, open ? (get(session$) ?? null) : null);
    }),
    sync$: agentSync(connection, phase$, session$, attach$),
    action$,
  });
}

function agentSync(
  connection: ReturnType<typeof createTerminalStream>,
  phase$: Computed<AgentPhase>,
  session$: Computed<string | undefined>,
  attach$: Command<void, []>,
) {
  return command(
    (
      { get, set },
      deviceId: string,
      selectionChanged: boolean,
      signal: AbortSignal,
      passive?: boolean,
    ) => {
      if (
        !get(connection.opened$) ||
        get(phase$) === "disconnected" ||
        (!passive && get(phase$) === "denied" && selectionChanged)
      ) {
        set(connection.open$, deviceId, signal, passive);
        return;
      }
      const phase = get(phase$);
      // An explicit selection can arrive while the list is already open.
      if (
        selectionChanged &&
        (phase === "ready" ||
          ((phase === "unavailable" || phase === "empty") && get(session$)))
      ) {
        set(attach$);
      }
    },
  );
}
export const standaloneAgent = createAgentPanel("standalone");

// Detach and the final catalog can arrive in either order. A viewer can
// also detach from a live session, so only its own ended entry confirms exit.
function agentRequests(channel: ReturnType<typeof agentChannel>) {
  let name: string | undefined;
  let detached = false;
  function confirmedExit(catalog: Catalog) {
    return (
      detached &&
      catalog.sessions.some((s) => {
        return s.name === name && s.state === "ended";
      })
    );
  }
  return {
    get name() {
      return name;
    },
    write(packet: Parameters<typeof channel.send>[0]) {
      if ("name" in packet) {
        name = packet.name;
        detached = false;
      }
      return channel.send(packet);
    },
    finish(type: "detached" | "stopped" | "unavailable", catalog: Catalog) {
      detached = type === "detached";
      return type === "stopped" || confirmedExit(catalog)
        ? "empty"
        : "unavailable";
    },
    ended(catalog: Catalog, phase: AgentPhase, selected: string | undefined) {
      return phase === "unavailable" && !selected && confirmedExit(catalog);
    },
  };
}

type Snapshot = Extract<
  Awaited<ReturnType<ReturnType<typeof agentChannel>["receive"]>>,
  { type: "snapshot" }
>;

interface AgentReaderSignals {
  createSession$: Command<void, [Agent?]>;
  action$: Command<void, [SessionAction]>;
  catalog: ReturnType<typeof createAgentCatalog>;
  session$: Computed<string | undefined>;
  input: ReturnType<typeof createTerminalIO<AgentAction>>;
  inputId$: Computed<string | undefined>;
  attachment$: State<Attachment>;
  phase$: Computed<AgentPhase>;
  attach$: Command<void, []>;
  clearSelection$: Command<
    void,
    ["empty" | "unavailable", AgentUnavailableReason?]
  >;
  launch: ReturnType<typeof createLaunchRecovery>;
}

function createInstallCompletion({
  catalog,
  action$,
  phase$,
  createSession$,
}: Pick<
  AgentReaderSignals,
  "catalog" | "action$" | "phase$" | "createSession$"
>) {
  return command(
    ({ get, set }, success: boolean, agents: AgentCatalog["agents"]) => {
      const installed = set(catalog.finishInstall$, success, agents);
      if (!installed) {
        return;
      }
      if (get(agentLauncher.open$)) {
        set(agentLauncher.selectInstalled$, action$, installed);
      } else if (get(phase$) === "empty") {
        set(createSession$, installed);
      }
    },
  );
}

function createCatalogRefresh({
  catalog,
  action$,
  phase$,
  attach$,
}: Pick<AgentReaderSignals, "catalog" | "action$" | "phase$" | "attach$">) {
  return command(
    ({ get, set }, frame: AgentCatalog, latency: number | undefined) => {
      const wasChecking = get(catalog.view$).checking;
      set(catalog.refresh$, frame, latency);
      if (wasChecking && frame.agents.length) {
        set(agentLauncher.syncDiscovered$, action$, frame.agents[0]);
      }
      if (get(phase$) === "connecting") {
        set(attach$);
        return true;
      }
      return false;
    },
  );
}

function createAgentFrameHandler({
  signals,
  requests,
  screen,
  controlledId,
  latency,
  finishInstall$,
  refreshCatalog$,
  snapshot,
}: {
  readonly signals: AgentReaderSignals;
  readonly requests: ReturnType<typeof agentRequests>;
  readonly screen: ReturnType<typeof createScreen>;
  readonly controlledId: () => string | undefined;
  readonly latency: number | undefined;
  readonly finishInstall$: ReturnType<typeof createInstallCompletion>;
  readonly refreshCatalog$: ReturnType<typeof createCatalogRefresh>;
  readonly snapshot: (frame: Snapshot) => Promise<void>;
}) {
  const {
    catalog,
    session$,
    attachment$,
    phase$,
    attach$,
    clearSelection$,
    launch,
  } = signals;
  return command(
    async (
      { get, set },
      frame: Awaited<ReturnType<ReturnType<typeof agentChannel>["receive"]>>,
      signal: AbortSignal,
    ) => {
      switch (frame.type) {
        case "installResult": {
          set(finishInstall$, frame.success, frame.agents);
          return;
        }
        case "agents": {
          if (
            !set(refreshCatalog$, frame, latency) &&
            requests.ended(frame, get(phase$), get(session$))
          ) {
            set(launch.clear$);
            set(attachment$, null);
            return;
          }
          set(launch.reconcileCatalog$, frame.sessions);
          return;
        }
        case "agentStatus": {
          set(catalog.status$, frame.name, frame.state);
          return;
        }
        case "snapshot": {
          await snapshot(frame);
          signal.throwIfAborted();
          return;
        }
        case "output": {
          if (controlledId()) {
            screen.output(frame.data);
          }
          return;
        }
        case "size": {
          if (controlledId()) {
            screen.size(frame.cols, frame.rows);
          }
          return;
        }
        case "detached":
        case "stopped":
        case "unavailable": {
          if (frame.type === "detached" && get(phase$) !== "ready") {
            return;
          }
          if (requests.name !== get(session$) && get(session$)) {
            set(attach$);
            return;
          }
          set(
            clearSelection$,
            requests.finish(frame.type, get(catalog.view$)),
            frame.type === "unavailable" ? frame.reason : undefined,
          );
        }
      }
    },
  );
}

function createAgentReader(signals: AgentReaderSignals) {
  const { action$, session$, input, inputId$, attachment$, attach$, launch } =
    signals;
  const finishInstall$ = createInstallCompletion(signals);
  const refreshCatalog$ = createCatalogRefresh(signals);
  return command(
    async (
      { get, set },
      { surface, stream, session }: TerminalStream,
      signal: AbortSignal,
    ) => {
      const channel = agentChannel(stream);
      signal.addEventListener("abort", () => {
        set(agentLauncher.closeFor$, action$);
      });
      const latency = session.networkStats?.()?.rttMs;
      const requests = agentRequests(channel);
      const controlledId = () => {
        return get(inputId$);
      };
      const screen = createScreen(
        surface,
        (packet) => {
          set(input.send$, packet);
        },
        controlledId,
        signal,
      );
      async function snapshot(frame: Snapshot) {
        if (requests.name !== frame.name) {
          return;
        }
        const runtime = await loadTerminalRuntime();
        signal.throwIfAborted();
        if (frame.name !== get(session$)) {
          set(attach$);
          return;
        }
        screen.snapshot(runtime, frame);
        set(launch.clear$);
        set(attachment$, { id: frame.id, name: frame.name });
        await screen.fit(true);
      }
      const handleFrame$ = createAgentFrameHandler({
        signals,
        requests,
        screen,
        controlledId,
        latency,
        finishInstall$,
        refreshCatalog$,
        snapshot,
      });
      async function receive() {
        set(input.send$, { type: "list" });
        while (!signal.aborted) {
          const frame = await channel.receive();
          signal.throwIfAborted();
          await set(handleFrame$, frame, signal);
        }
      }
      await Promise.all([
        set(
          input.write$,
          (packet) => {
            return requests.write(packet);
          },
          screen.resize,
          signal,
        ),
        receive(),
      ]);
    },
  );
}
