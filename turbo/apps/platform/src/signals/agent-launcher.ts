import { command, computed, state, type Command } from "ccstate";
import {
  agentChannel,
  type AgentAction,
  type AgentCatalog,
} from "@okouai/core/node-tunnel/agent";
import { openCatalogSession$, searchAgents$ } from "./agent-catalog.ts";
import {
  createAgentCatalog,
  type Agent,
  type AgentPhase,
  type SessionAction,
} from "./agent-session.ts";
import { createDesktopFolderBrowserSignals } from "./okou-page/thread-workspace.ts";
import { folderBasename } from "./projects/project-path.ts";
import { createTerminalIO, type StreamPhase } from "./terminal-stream.ts";
import { openDeviceSessionStream$ } from "./device-stream.ts";
import { detach, Reason, resetSignal } from "./utils.ts";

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
  return /^[a-z]/u.test(name) &&
    !/^t[1-9][0-9bcdfghjkmnpqrstvwxyz]*$/u.test(name)
    ? name
    : `session-${name}`.slice(0, maxSessionNameLength);
}

type Intent = "new" | "history";
interface Target {
  id: string;
  name: string;
  /** Receives the started session instead of opening its panel. */
  opened$?: Command<void, [string]>;
}

// The directory needs a verified stream after a computer is chosen.
// A device panel can supply its already verified catalog and start command.
interface Draft {
  agent?: Agent;
  cwd: string;
}
interface Preset extends Draft {
  id: string;
  view$: ReturnType<typeof createAgentCatalog>["view$"];
  action$: Command<void, [SessionAction]>;
}
const intent$ = state<Intent | null>(null);
const target$ = state<Target | Preset | null>(null);
const draft$ = state<Draft | null>(null);
const folderBrowser = createDesktopFolderBrowserSignals();
const phase$ = state<AgentPhase>("connecting");
const data$ = state<AgentCatalog>({ agents: [], sessions: [] });
const input = createTerminalIO<AgentAction>();
const catalog = createAgentCatalog(data$, phase$, input);
const createSession$ = command(({ get, set }, agent?: Agent) => {
  set(intent$, "new");
  set(failed$, false);
  const installed = agent ?? get(data$).agents[0];
  set(draft$, installed ? { agent: installed, cwd: "" } : null);
});
const pending$ = state<string | null>(null);
const failed$ = state(false);

const reset$ = command(({ set }, phase: StreamPhase) => {
  set(phase$, phase);
  set(catalog.reset$);
  set(draft$, null);
  set(folderBrowser.reset$);
  set(pending$, null);
  set(failed$, false);
});

const receive$ = command(
  async ({ get, set }, deviceId: string, signal: AbortSignal) => {
    set(reset$, "connecting");
    let phase: StreamPhase = "disconnected";
    using _finish = {
      [Symbol.dispose]() {
        if (!signal.aborted) {
          set(reset$, phase);
        }
      },
    };
    const opened = await set(
      openDeviceSessionStream$,
      {
        deviceId,
        target: "agent",
        requireDirectoryCapability: true,
      },
      signal,
    );
    signal.throwIfAborted();
    if (!opened.ok) {
      phase = opened.phase;
      return;
    }
    using _stream = {
      [Symbol.dispose]() {
        opened.close();
      },
    };
    const channel = agentChannel(opened.stream);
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
              // A later catalog can arrive before the next start or resume.
              confirmed = false;
              const session = frame.sessions.find((s) => {
                return s.name === name && s.state !== "ended";
              });
              if (session) {
                set(opened$, session.name);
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
              !get(draft$)
            ) {
              set(createSession$);
            }
            break;
          }
          case "installResult": {
            const installed = set(
              catalog.finishInstall$,
              frame.success,
              frame.agents,
            );
            if (installed && !get(draft$)) {
              set(createSession$, installed);
            }
            break;
          }
          case "snapshot": {
            // A matching snapshot confirms this launch. A catalog update alone
            // may describe a concurrent launch from a different client.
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
    await Promise.all([
      set(input.write$, channel.send, undefined, signal),
      read(),
    ]);
  },
);

const resetStream$ = resetSignal();
const closeConnection$ = command(({ set }) => {
  set(resetStream$);
});
const show$ = command(({ set }, intent: Intent | null, preset?: Preset) => {
  set(closeConnection$);
  set(folderBrowser.reset$);
  set(target$, preset ?? null);
  set(draft$, preset ? { agent: preset.agent, cwd: preset.cwd } : null);
  set(intent$, intent);
});
const opened$ = command(({ get, set }, name: string) => {
  const target = get(target$);
  if (!target) {
    return;
  }
  set(show$, null);
  if ("opened$" in target && target.opened$) {
    set(target.opened$, name);
    return;
  }
  set(searchAgents$, "");
  set(openCatalogSession$, { deviceId: target.id, name });
});
const action$ = command(({ get, set }, action: SessionAction) => {
  const target = get(target$);
  if (target && "action$" in target) {
    set(show$, null);
    set(target.action$, action);
    return;
  }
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

const view$ = computed((get) => {
  const target = get(target$);
  const preset = target && "view$" in target ? target : null;
  return {
    ...get(preset?.view$ ?? catalog.view$),
    phase: preset ? ("empty" as const) : get(phase$),
    target,
    intent: get(intent$),
    failed: !preset && get(failed$),
    name: undefined,
  };
});

export const agentLauncher = Object.freeze({
  action$,
  show$,
  createSession$,
  intent$: computed((get) => {
    return get(intent$);
  }),
  closeFor$: command(({ get, set }, source: Command<void, [SessionAction]>) => {
    const target = get(target$);
    if (target && "action$" in target && target.action$ === source) {
      set(show$, null);
    }
  }),
  folderBrowser,
  draft$: computed((get) => {
    return get(draft$);
  }),
  chooseAgent$: command(({ get, set }, agent: Agent) => {
    const draft = get(draft$);
    if (draft) {
      set(draft$, { ...draft, agent });
    }
  }),
  installOptions$: command(({ set }) => {
    set(folderBrowser.reset$);
    set(draft$, null);
  }),
  defaultName$: computed((get) => {
    const draft = get(draft$);
    if (!draft) {
      return "";
    }
    const base = sessionNameFromFolder(draft.cwd);
    // Ended sessions keep their names for resume.
    const taken = new Set<string>();
    for (const session of get(view$).sessions) {
      taken.add(session.name);
    }
    let name = base;
    for (let index = 2; taken.has(name); index++) {
      const suffix = `-${index}`;
      name = base.slice(0, maxSessionNameLength - suffix.length) + suffix;
    }
    return name;
  }),
  setCwd$: command(({ get, set }, cwd: string) => {
    const draft = get(draft$);
    if (draft) {
      set(draft$, { ...draft, cwd });
      set(folderBrowser.reset$);
    }
  }),
  requestInstall$: catalog.requestInstall$,
  checkAgents$: catalog.checkAgents$,
  view$,
  closeDirectory$: command(({ get, set }) => {
    const target = get(target$);
    if (!target || "name" in target) {
      set(show$, null);
    }
  }),
  pick$: command(({ set }, target: Target, signal: AbortSignal) => {
    set(target$, target);
    const owner = set(resetStream$, signal);
    detach(set(receive$, target.id, owner), Reason.Daemon, "agent launcher");
  }),
});
