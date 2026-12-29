import {
  agentChannel,
  type AgentAction,
  type AgentCatalog,
  type AgentSetup,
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
  terminalRuntime$,
  type TerminalStream,
  type StreamPhase,
} from "./terminal-stream.ts";
import {
  panelRouteParams$,
  replacePanelParams$,
  searchParams$,
  replaceSearchParams$,
} from "./route.ts";

export const agentConnection$ = computed((get) => {
  return uuid().safeParse(get(searchParams$).get("localAgent")).data;
});

type Phase = StreamPhase | "pending" | "ready" | "empty" | "unavailable";
interface Dialog {
  readonly kind: "new" | "end";
  readonly agent?: AgentSetup["agent"];
}
type Action = Exclude<AgentAction, { type: "list" } | AgentSetup>;
type Setup = AgentSetup & { status: "pending" | "failed" | "done" };

function createSelection(standalone: boolean) {
  const params$ = standalone ? searchParams$ : panelRouteParams$;
  const key = standalone ? "session" : "pnl_agentSession";
  const session$ = computed((get) => {
    return get(params$).get(key) ?? undefined;
  });
  const select$ = command(({ get, set }, name: string | undefined) => {
    if (get(session$) === name) {
      return;
    }
    const params = new URLSearchParams(get(params$));
    if (name) {
      params.set(key, name);
    } else {
      params.delete(key);
    }
    set(standalone ? replaceSearchParams$ : replacePanelParams$, params);
  });

  return { session$, select$ };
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
      }
      set(dialog$, { kind, agent });
    },
  );

  return {
    dialog$: computed((get) => {
      return get(dialog$);
    }),
    showDialog$,
    chooseAgent$: command(({ set }, agent: AgentSetup["agent"]) => {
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
  const setup$ = state<Setup | null>(null);
  const checking$ = state(false);

  const requestSetup$ = command(({ get, set }, request: AgentSetup) => {
    const catalog = get(catalog$);
    if (
      !catalog.canSetup ||
      get(checking$) ||
      get(setup$)?.status === "pending"
    ) {
      return;
    }
    set(setup$, { ...request, status: "pending" });
    set(input.send$, request);
  });

  const finishSetup$ = command(
    ({ get, set }, success: boolean, agents: AgentCatalog["agents"]) => {
      const setup = get(setup$);
      if (setup?.status !== "pending") {
        return;
      }
      set(catalog$, { ...get(catalog$), agents });
      const done = success && agents.includes(setup.agent);
      set(setup$, { ...setup, status: done ? "done" : "failed" });
      if (
        done &&
        setup.action === "install" &&
        get(phase$) === "empty" &&
        !get(dialog.dialog$)
      ) {
        set(dialog.showDialog$, "new", setup.agent);
      }
    },
  );

  return {
    view$: computed((get) => {
      return {
        ...get(catalog$),
        setup: get(setup$),
        checking: get(checking$),
      };
    }),
    reset$: command(({ set }) => {
      set(catalog$, { sessions: [], agents: [] });
      set(setup$, null);
      set(checking$, false);
    }),
    refresh$: command(({ set }, frame: AgentCatalog, latency?: number) => {
      set(checking$, false);
      const { agents, sessions, canSetup } = frame;
      set(catalog$, { agents, sessions, canSetup, latency });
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
    finishSetup$,
    requestSetup$,
    checkAgents$: command(({ get, set }) => {
      if (
        get(phase$) === "empty" &&
        !get(checking$) &&
        get(setup$)?.status !== "pending"
      ) {
        set(setup$, null);
        set(checking$, true);
        set(input.send$, { type: "list" });
      }
    }),
  };
}

export function createAgentPanel(
  location: "sidebar" | "standalone",
  projectCwd$?: Computed<string | undefined>,
) {
  const { session$, select$ } = createSelection(location === "standalone");
  const catalog$ = state<Catalog>({ sessions: [], agents: [] });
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
    set(input.send$, { type: "attach", name: session.name });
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
      set(select$, undefined);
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
  });
  const connection = createTerminalStream("agent", location, run$, resetView$);
  return Object.freeze({
    mount$: connection.mount$,
    resize$: command(({ get }) => {
      get(screen$)?.resize();
    }),
    close$: connection.close$,
    reconnect$: connection.open$,
    requestSetup$: catalog.requestSetup$,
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
    sync$: command(
      (
        { get, set },
        connectionId: string,
        selectionChanged: boolean,
        signal: AbortSignal,
      ) => {
        if (!get(connection.opened$)) {
          set(connection.open$, connectionId, signal);
          return;
        }
        const phase = get(phase$);
        // Removing the name from a live panel selects the same default as
        // opening it. A stop or detach clears the name after leaving "ready".
        if (
          selectionChanged &&
          (phase === "ready" ||
            ((phase === "unavailable" || phase === "empty") && get(session$)))
        ) {
          set(attach$);
        }
      },
    ),
    action$,
  });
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

function createAgentReader({
  catalog,
  screen$,
  session$,
  input,
  phase$,
  attach$,
  clearSelection$,
}: {
  catalog: ReturnType<typeof createAgentCatalog>;
  screen$: State<ReturnType<typeof createScreen> | null>;
  session$: Computed<string | undefined>;
  input: ReturnType<typeof createTerminalInput<AgentAction>>;
  phase$: State<Phase>;
  attach$: Command<void, []>;
  clearSelection$: Command<void, ["empty" | "unavailable"]>;
}) {
  return command(
    async (
      { get, set },
      { element, stream, session }: TerminalStream,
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
      const screen = createScreen(
        element,
        (packet) => {
          set(input.send$, packet);
        },
        controlledId,
        signal,
      );
      set(screen$, screen);
      signal.addEventListener("abort", () => {
        set(screen$, null);
      });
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
            case "setupResult": {
              set(catalog.finishSetup$, frame.success, frame.agents);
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
              if (requests.name !== frame.name) {
                break;
              }
              const runtime = await get(terminalRuntime$);
              signal.throwIfAborted();
              if (frame.name !== get(session$)) {
                set(attach$);
                break;
              }
              screen.snapshot(runtime, frame);
              viewer = frame.id;
              set(phase$, "ready");
              await screen.fit(true);
              signal.throwIfAborted();
              break;
            }
            case "output": {
              if (controlledId()) {
                screen.output(frame.data);
              }
              break;
            }
            case "size": {
              if (controlledId()) {
                screen.size(frame.cols, frame.rows);
              }
              break;
            }
            case "detached":
            case "stopped":
            case "unavailable": {
              if (frame.type === "detached" && !controlledId()) {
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
