import { resetSignal } from "./utils.ts";
import { currentCatalogTarget$ } from "./agent-catalog.ts";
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
}
type Action = Exclude<AgentAction, { type: "list" | "attachExact" }>;

function createSelection(standalone: boolean) {
  const params$ = standalone ? searchParams$ : panelRouteParams$;
  const key = standalone ? "session" : "pnl_agentSession";
  const session$ = computed((get) => {
    const target = get(currentCatalogTarget$);
    if (target !== undefined) {
      return target?.name;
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
  const showDialog$ = command(({ get, set }, kind: Dialog["kind"] | null) => {
    set(folderBrowser.reset$);
    if (!kind) {
      set(dialog$, null);
      return;
    }
    if (kind === "new") {
      set(cwd$, (projectCwd$ && get(projectCwd$)) ?? "~");
    }
    set(dialog$, { kind });
  });

  return {
    dialog$: computed((get) => {
      return get(dialog$);
    }),
    showDialog$,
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

  const resetView$ = command(({ set }, phase: StreamPhase) => {
    set(dialog.showDialog$, null);
    set(catalog$, { sessions: [], agents: [] });
    set(phase$, phase);
  });

  // The URL selects a session. Only its snapshot can arm the keyboard.
  const attach$ = command(({ get, set }) => {
    const { sessions } = get(catalog$);
    const target = get(currentCatalogTarget$);
    if (target === null) {
      set(phase$, "unavailable");
      return;
    }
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
    set(
      input.send$,
      target
        ? {
            type: "attachExact",
            name: target.name,
            instanceId: target.instanceId,
            permit: target.permit,
          }
        : { type: "attach", name: session.name },
    );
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
      if (get(currentCatalogTarget$) === undefined) {
        set(select$, undefined);
      }
      if (get(dialog.dialog$)?.kind === "end") {
        set(dialog.showDialog$, null);
      }
    },
  );

  const run$ = createAgentReader({
    screen$,
    session$,
    input,
    phase$,
    catalog$,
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
    view$: computed((get) => {
      const phase = get(phase$);
      return {
        ...get(catalog$),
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
        if (
          !get(connection.opened$) ||
          (selectionChanged && get(currentCatalogTarget$) !== undefined)
        ) {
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

type Snapshot = Extract<
  Awaited<ReturnType<ReturnType<typeof agentChannel>["receive"]>>,
  { type: "snapshot" }
>;

function withAgentStatus(
  catalog: Catalog,
  frame: { name: string; state: string },
) {
  const sessions = catalog.sessions.map((session) => {
    return session.name === frame.name && session.state !== "ended"
      ? { ...session, state: frame.state }
      : session;
  });
  return { ...catalog, sessions };
}

function createAgentReader({
  screen$,
  session$,
  input,
  phase$,
  catalog$,
  attach$,
  clearSelection$,
}: {
  screen$: State<ReturnType<typeof createScreen> | null>;
  session$: Computed<string | undefined>;
  input: ReturnType<typeof createTerminalInput<AgentAction>>;
  phase$: State<Phase>;
  catalog$: State<Catalog>;
  attach$: Command<void, []>;
  clearSelection$: Command<void, ["empty" | "unavailable"]>;
}) {
  const resetScreen$ = resetSignal();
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
      signal.addEventListener("abort", () => {
        set(screen$, null);
      });
      async function snapshot(frame: Snapshot) {
        if (requests.name !== frame.name) {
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
        element.replaceChildren();
        const screen = createScreen(
          element,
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
      async function receive() {
        set(input.send$, { type: "list" });
        while (!signal.aborted) {
          const frame = await channel.receive();
          signal.throwIfAborted();
          switch (frame.type) {
            case "agents": {
              set(catalog$, {
                sessions: frame.sessions,
                agents: frame.agents,
                latency,
              });
              if (get(phase$) === "connecting") {
                set(attach$);
              } else if (requests.ended(frame, get(phase$), get(session$))) {
                set(phase$, "empty");
              }
              break;
            }
            case "agentStatus": {
              set(catalog$, withAgentStatus(get(catalog$), frame));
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
              if (frame.type === "detached" && !controlledId()) {
                break;
              }
              viewer = undefined;
              if (requests.name !== get(session$) && get(session$)) {
                set(attach$);
                break;
              }
              set(clearSelection$, requests.finish(frame.type, get(catalog$)));
              break;
            }
          }
        }
      }
      await Promise.all([set(input.write$, requests.write, signal), receive()]);
    },
  );
}
