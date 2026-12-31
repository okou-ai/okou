import { resetSignal } from "./utils.ts";
import {
  agentChannel,
  type AgentAction,
  type AgentCatalog,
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
import { createDesktopFolderBrowserSignals } from "./okou-page/thread-workspace.ts";
import { folderBasename } from "./projects/project-path.ts";
import {
  createTerminalStream,
  createScreen,
  createTerminalInput,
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

type Phase = StreamPhase | "pending" | "ready" | "empty" | "unavailable";
type Agent = AgentCatalog["agents"][number];
interface Dialog {
  readonly kind: "new" | "end";
  readonly agent?: Agent;
}
type Action = Exclude<AgentAction, { type: "list" | "install" }>;
type Installation = { agent: Agent; status: "pending" | "failed" };

function createSelection(standalone: boolean, catalog$: State<Catalog>) {
  const params$ = standalone ? searchParams$ : panelRouteParams$;
  const key = standalone ? "session" : "pnl_agentSession";
  const reference$ = computed((get) => {
    return get(params$).get(standalone ? "agentRef" : "pnl_agentRef");
  });
  const session$ = computed((get) => {
    if (!standalone && get(params$).get("pnl_tool") !== "agent") {
      return undefined;
    }
    const instance = get(reference$);
    if (instance !== null) {
      return get(catalog$).sessions.find((row) => {
        return row.instanceId === instance && row.state !== "ended";
      })?.name;
    }
    return get(params$).get(key) ?? undefined;
  });
  const select$ = command(({ get, set }, name: string | undefined) => {
    if (get(session$) === name) {
      return;
    }
    const params = new URLSearchParams(get(params$));
    params.delete(standalone ? "agentRef" : "pnl_agentRef");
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

  return { session$, select$, reference$ };
}

const noReference$ = computed((): string | null => {
  return null;
});

/** Setup keeps its choice in memory. It never puts a session name in the URL. */
function createLocalSelection() {
  const selected$ = state<string | undefined>(undefined);
  return {
    session$: computed((get) => {
      return get(selected$);
    }),
    select$: command(({ set }, name: string | undefined) => {
      set(selected$, name);
    }),
    reference$: noReference$,
  };
}
type Catalog = AgentCatalog & { latency?: number };

const maxSessionNameLength = 32;

function sessionNameFromFolder(cwd: string) {
  if (!cwd) {
    return "";
  }
  const folder = folderBasename(cwd);
  if (!folder || folder === "~") {
    return folder ? "home" : "root";
  }
  // The agent accepts at most 32 characters and reserves terminal addresses.
  const name = folder
    .toLowerCase()
    .replace(/[^a-z0-9_-]+/gu, "-")
    .slice(0, maxSessionNameLength);
  if (!/[a-z0-9]/u.test(name)) {
    return "session";
  }
  return /^[a-z]/u.test(name) && !/^t[0-9]+$/u.test(name)
    ? name
    : `session-${name}`.slice(0, maxSessionNameLength);
}

function createSessionDialog(
  catalog$: State<Catalog>,
  projectCwd$?: Computed<string | undefined>,
) {
  const dialog$ = state<Dialog | null>(null);
  const folderBrowser = createDesktopFolderBrowserSignals();
  const cwd$ = state("~");
  const showDialog$ = command(
    ({ get, set }, kind: Dialog["kind"] | null, agent?: Dialog["agent"]) => {
      set(folderBrowser.reset$);
      if (!kind) {
        set(dialog$, null);
        return;
      }
      if (kind === "new") {
        set(cwd$, (projectCwd$ && get(projectCwd$)) ?? "~");
        // A later discovery must not switch the user's session to another CLI.
        set(dialog$, { kind, agent: agent ?? get(catalog$).agents[0] });
      } else {
        set(dialog$, { kind });
      }
    },
  );

  return {
    dialog$: computed((get) => {
      return get(dialog$);
    }),
    showDialog$,
    chooseAgent$: command(({ set }, agent: Agent) => {
      set(dialog$, { kind: "new", agent });
    }),
    folderBrowser,
    cwd$: computed((get) => {
      return get(cwd$);
    }),
    defaultName$: computed((get) => {
      if (get(dialog$)?.kind !== "new") {
        return "";
      }
      const base = sessionNameFromFolder(get(cwd$));
      // Ended sessions keep their names for resume.
      const taken = new Set<string>();
      for (const session of get(catalog$).sessions) {
        taken.add(session.name);
      }
      let name = base;
      for (let index = 2; taken.has(name); index++) {
        const suffix = `-${index}`;
        name = base.slice(0, maxSessionNameLength - suffix.length) + suffix;
      }
      return name;
    }),
    setCwd$: command(({ get, set }, path: string) => {
      set(cwd$, path);
      if (get(folderBrowser.step$) === "folders") {
        set(folderBrowser.reset$);
      }
    }),
  };
}

function createAgentCatalog(
  catalog$: State<Catalog>,
  phase$: State<Phase>,
  input: ReturnType<typeof createTerminalInput<AgentAction>>,
  dialog: ReturnType<typeof createSessionDialog>,
) {
  const installation$ = state<Installation | null>(null);
  const checking$ = state(false);

  const requestInstall$ = command(({ get, set }, agent: Agent) => {
    const catalog = get(catalog$);
    if (
      get(phase$) !== "empty" ||
      !catalog.canInstall ||
      get(checking$) ||
      get(installation$)?.status === "pending"
    ) {
      return;
    }
    set(installation$, { agent, status: "pending" });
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
        installation$,
        done ? null : { agent: installation.agent, status: "failed" },
      );
      if (done && get(phase$) === "empty" && !get(dialog.dialog$)) {
        set(dialog.showDialog$, "new", installation.agent);
      }
    },
  );

  return {
    view$: computed((get) => {
      return {
        ...get(catalog$),
        installation: get(installation$),
        checking: get(checking$),
      };
    }),
    reset$: command(({ set }) => {
      set(catalog$, { sessions: [], agents: [] });
      set(installation$, null);
      set(checking$, false);
    }),
    refresh$: command(({ set }, frame: AgentCatalog, latency?: number) => {
      set(checking$, false);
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
        get(phase$) === "empty" &&
        !get(checking$) &&
        get(installation$)?.status !== "pending"
      ) {
        set(installation$, null);
        set(checking$, true);
        set(input.send$, { type: "list" });
      }
    }),
  };
}

export function createAgentPanel(
  location: "sidebar" | "standalone" | "setup",
  projectCwd$?: Computed<string | undefined>,
) {
  const catalog$ = state<Catalog>({ sessions: [], agents: [] });
  const { session$, select$, reference$ } =
    location === "setup"
      ? createLocalSelection()
      : createSelection(location === "standalone", catalog$);
  const phase$ = state<Phase>("connecting");
  const input = createTerminalInput<AgentAction>();
  const screen$ = state<ReturnType<typeof createScreen> | null>(null);
  const dialog = createSessionDialog(catalog$, projectCwd$);
  const catalog = createAgentCatalog(catalog$, phase$, input, dialog);

  const resetView$ = command(({ set }, phase: StreamPhase) => {
    set(dialog.showDialog$, null);
    set(catalog.reset$);
    set(phase$, phase);
  });

  // The URL selects a session. Only its snapshot can arm the keyboard.
  const attach$ = command(({ get, set }) => {
    const { sessions } = get(catalog.view$);
    const requested = get(session$);
    if (get(reference$) !== null && !requested) {
      set(phase$, "unavailable");
      return;
    }
    if (location !== "standalone" && !requested) {
      set(phase$, "empty");
      // Setup asks for a new session straight away when an agent is ready.
      if (location === "setup" && get(catalog.view$).agents.length > 0) {
        set(dialog.showDialog$, "new");
      }
      return;
    }
    const session = sessions.find((s) => {
      return s.state !== "ended" && (!requested || s.name === requested);
    });
    set(dialog.showDialog$, null);
    if (!session) {
      set(phase$, requested ? "unavailable" : "empty");
      return;
    }
    set(phase$, "pending");
    set(select$, session.name);
    set(input.send$, {
      type: "attach",
      name: session.name,
      instanceId: session.instanceId,
    });
  });

  const action$ = command(({ get, set }, action: Action) => {
    const phase = get(phase$);
    if (phase !== "ready" && phase !== "empty" && phase !== "unavailable") {
      return;
    }
    set(dialog.showDialog$, null);
    // A newly live session can already be named in an unavailable deep link.
    // Issue the user's request even when there is no URL change to deliver.
    set(phase$, "pending");
    if (action.type !== "stop") {
      set(select$, action.name);
    }
    set(input.send$, action);
  });

  const clearSelection$ = command(
    ({ get, set }, phase: "empty" | "unavailable") => {
      set(phase$, phase);
      if (get(reference$) === null) {
        set(select$, undefined);
      }
      if (get(dialog.dialog$)?.kind === "end") {
        set(dialog.showDialog$, null);
      }
    },
  );

  const run$ = createAgentReader({
    catalog,
    screen$,
    session$,
    input,
    phase$,
    attach$,
    clearSelection$,
    headless: location === "setup",
  });
  const connection = createTerminalStream(
    "agent",
    location === "standalone" ? "standalone" : "sidebar",
    run$,
    resetView$,
  );
  return Object.freeze({
    mount$: connection.mount$,
    link$: connection.link$,
    dismissLink$: connection.dismissLink$,
    resize$: command(({ get }) => {
      get(screen$)?.resize();
    }),
    close$: connection.close$,
    reconnect$: connection.open$,
    requestInstall$: catalog.requestInstall$,
    checkAgents$: catalog.checkAgents$,
    view$: computed((get) => {
      const phase = get(phase$);
      return {
        ...get(catalog.view$),
        phase,
        name: phase === "ready" ? get(session$) : undefined,
      };
    }),
    ...dialog,
    sync$: agentSync(connection, phase$, session$, reference$, attach$),
    action$,
    clearSelection$: command(({ set }) => {
      set(select$, undefined);
    }),
  });
}

function agentSync(
  connection: ReturnType<typeof createTerminalStream>,
  phase$: State<Phase>,
  session$: Computed<string | undefined>,
  reference$: Computed<string | null>,
  attach$: Command<void, []>,
) {
  return command(
    (
      { get, set },
      connectionId: string,
      selectionChanged: boolean,
      signal: AbortSignal,
      passive?: boolean,
    ) => {
      if (
        !get(connection.opened$) ||
        (!passive && get(phase$) === "denied" && selectionChanged) ||
        (selectionChanged && get(reference$) !== null)
      ) {
        set(connection.open$, connectionId, signal, passive);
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
    ended(catalog: Catalog, phase: Phase, selected: string | undefined) {
      return phase === "unavailable" && !selected && confirmedExit(catalog);
    },
  };
}

type Snapshot = Extract<
  Awaited<ReturnType<ReturnType<typeof agentChannel>["receive"]>>,
  { type: "snapshot" }
>;

interface AgentReaderSignals {
  catalog: ReturnType<typeof createAgentCatalog>;
  screen$: State<ReturnType<typeof createScreen> | null>;
  session$: Computed<string | undefined>;
  input: ReturnType<typeof createTerminalInput<AgentAction>>;
  phase$: State<Phase>;
  attach$: Command<void, []>;
  clearSelection$: Command<void, ["empty" | "unavailable"]>;
  /** Setup only starts a session. It has no screen to draw one on. */
  headless: boolean;
}

function createAgentReader({
  catalog,
  screen$,
  session$,
  input,
  phase$,
  attach$,
  clearSelection$,
  headless,
}: AgentReaderSignals) {
  const resetScreen$ = resetSignal();
  return command(
    async (
      { get, set },
      { surface, stream, session }: TerminalStream,
      signal: AbortSignal,
    ) => {
      const channel = agentChannel(stream);
      const latency = session.networkStats?.()?.rttMs;
      const requests = agentRequests(channel);
      // The viewer id is issued by the host and is valid only on this stream.
      let viewer: string | undefined;
      const controlledId = () => {
        return get(phase$) === "ready" && requests.name === get(session$)
          ? viewer
          : undefined;
      };
      signal.addEventListener("abort", () => {
        set(screen$, null);
      });
      async function snapshot(frame: Snapshot) {
        if (requests.name !== frame.name) {
          return;
        }
        if (headless) {
          set(phase$, "ready");
          return;
        }
        // A resized Ghostty buffer can expose cells from a disposed
        // terminal in the same WASM memory, even after reset and clear.
        const runtime = await loadTerminalRuntime();
        signal.throwIfAborted();
        if (frame.name !== get(session$)) {
          set(attach$);
          return;
        }
        const active = set(resetScreen$, signal);
        surface.element.replaceChildren();
        const screen = createScreen(
          surface,
          (packet) => {
            set(input.send$, packet);
          },
          controlledId,
          active,
        );
        set(screen$, screen);
        screen.snapshot(runtime, frame);
        viewer = frame.id;
        set(phase$, "ready");
        await screen.fit(true);
      }
      function receiveCatalog(frame: AgentCatalog) {
        set(catalog.refresh$, frame, latency);
        if (get(phase$) === "connecting") {
          set(attach$);
        } else if (requests.ended(frame, get(phase$), get(session$))) {
          set(phase$, "empty");
        }
      }
      async function receive() {
        set(input.send$, { type: "list" });
        while (!signal.aborted) {
          const frame = await channel.receive();
          signal.throwIfAborted();
          switch (frame.type) {
            case "installResult": {
              set(catalog.finishInstall$, frame.success, frame.agents);
              break;
            }
            case "agents": {
              receiveCatalog(frame);
              break;
            }
            case "agentStatus": {
              set(catalog.status$, frame.name, frame.state);
              break;
            }
            case "snapshot": {
              await snapshot(frame);
              signal.throwIfAborted();
              break;
            }
            case "output": {
              if (controlledId()) {
                get(screen$)?.output(frame.data);
              }
              break;
            }
            case "size": {
              if (controlledId()) {
                get(screen$)?.size(frame.cols, frame.rows);
              }
              break;
            }
            case "detached":
            case "stopped":
            case "unavailable": {
              // A final catalog can disarm input before this viewer detaches.
              // Ignore the previous viewer only once a switch is underway.
              if (frame.type === "detached" && get(phase$) !== "ready") {
                break;
              }
              viewer = undefined;
              if (requests.name !== get(session$) && get(session$)) {
                set(attach$);
                break;
              }
              set(
                clearSelection$,
                requests.finish(frame.type, get(catalog.view$)),
              );
              break;
            }
          }
        }
      }
      await Promise.all([set(input.write$, requests.write, signal), receive()]);
    },
  );
}
