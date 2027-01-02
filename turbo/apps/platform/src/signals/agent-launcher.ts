import { command, computed, state, type Command, type Computed } from "ccstate";
import {
  agentChannel,
  type AgentAction,
  type AgentCatalog,
  type AgentUnavailableReason,
} from "@okouai/core/node-tunnel/agent";
import {
  catalogHosts,
  openCatalogSession$,
  searchAgents$,
} from "./agent-catalog.ts";
import {
  createAgentCatalog,
  type Agent,
  type AgentPhase,
  type SessionAction,
} from "./agent-session.ts";
import { createDesktopFolderBrowserSignals } from "./okou-page/thread-workspace.ts";
import { folderBasename } from "./projects/project-path.ts";
import { ownedComputerCatalog$ } from "./remote-device-directory.ts";
import { panelSearchParams$ } from "./route.ts";
import { createTerminalIO, type StreamPhase } from "./terminal-stream.ts";
import { closeDeviceSetup$ } from "./device-setup.ts";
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

type Target = { id: string; name: string };

// The directory needs a verified stream after a computer is chosen.
// A device panel can supply its already verified catalog and start command.
interface Draft {
  agent?: Agent;
  cwd: string;
  focusName?: boolean;
}
interface FailedStart {
  name: string;
  reason?: AgentUnavailableReason;
}
interface Preset extends Draft {
  id: string;
  view$: ReturnType<typeof createAgentCatalog>["view$"];
  phase$: Computed<AgentPhase>;
  action$: Command<void, [SessionAction]>;
  requestInstall$: Command<void, [Agent]>;
  checkAgents$: Command<void, []>;
  retry$: Command<void, []>;
}
const open$ = state(false);
const target$ = state<Target | Preset | null>(null);
const draft$ = state<Draft | null>(null);
const folderBrowser = createDesktopFolderBrowserSignals();
const phase$ = state<AgentPhase>("connecting");
const data$ = state<AgentCatalog>({ agents: [], sessions: [] });
const input = createTerminalIO<AgentAction>();
const catalog = createAgentCatalog(data$, phase$, input);
const pending$ = state<string | null>(null);
const failed$ = state<FailedStart | null>(null);

function hasSessionName(sessions: AgentCatalog["sessions"], name: string) {
  return sessions.some((session) => {
    return session.name === name;
  });
}

const recordFailure$ = command(
  (
    { get, set },
    name: string | null,
    explicitReason?: AgentUnavailableReason,
  ) => {
    set(pending$, null);
    if (!name) {
      set(failed$, { name: "" });
      return;
    }
    const reason =
      explicitReason ??
      (hasSessionName(get(catalog.view$).sessions, name)
        ? "alreadyExists"
        : undefined);
    set(failed$, { name, reason });
  },
);

const reconcileFailureReason$ = command(
  ({ get, set }, sessions: AgentCatalog["sessions"]) => {
    const failed = get(failed$);
    if (failed && !failed.reason && hasSessionName(sessions, failed.name)) {
      set(failed$, { ...failed, reason: "alreadyExists" });
    }
  },
);

const syncDraftAfterCatalog$ = command(
  (
    { get, set },
    agents: AgentCatalog["agents"],
    first: boolean,
    checking: boolean,
  ) => {
    set(phase$, "empty");
    if (!get(open$)) {
      return;
    }
    const current = get(draft$);
    if (first || !current) {
      set(draft$, { agent: agents[0], cwd: current?.cwd ?? "" });
    } else if (checking && !current.agent && agents.length) {
      set(draft$, { agent: agents[0], cwd: current.cwd });
    }
  },
);

const reset$ = command(({ set }, phase: StreamPhase) => {
  set(phase$, phase);
  set(catalog.reset$);
  set(draft$, null);
  set(folderBrowser.reset$);
  set(pending$, null);
  set(failed$, null);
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
              // A later catalog can arrive before the next start.
              confirmed = false;
              const session = frame.sessions.find((s) => {
                return s.name === name && s.state !== "ended";
              });
              if (session) {
                set(opened$, session.name);
                return;
              }
              set(recordFailure$, name);
            } else {
              set(reconcileFailureReason$, frame.sessions);
            }
            const first = get(phase$) === "connecting";
            set(syncDraftAfterCatalog$, frame.agents, first, checking);
            break;
          }
          case "installResult": {
            const installed = set(
              catalog.finishInstall$,
              frame.success,
              frame.agents,
            );
            if (installed) {
              const current = get(draft$);
              set(draft$, { agent: installed, cwd: current?.cwd ?? "" });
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
            set(
              recordFailure$,
              get(pending$),
              frame.type === "unavailable" ? frame.reason : undefined,
            );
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
const show$ = command(({ set }, open: boolean, preset?: Preset) => {
  set(closeConnection$);
  set(closeDeviceSetup$);
  set(folderBrowser.reset$);
  set(target$, preset ?? null);
  set(
    draft$,
    preset
      ? {
          agent: preset.agent,
          cwd: preset.cwd,
          focusName: preset.focusName,
        }
      : null,
  );
  set(open$, open);
});
const opened$ = command(({ get, set }, name: string) => {
  const target = get(target$);
  if (!target) {
    return;
  }
  set(show$, false);
  set(searchAgents$, "");
  set(openCatalogSession$, { deviceId: target.id, name });
});
const action$ = command(({ get, set }, action: SessionAction) => {
  const target = get(target$);
  if (target && "action$" in target) {
    set(show$, false);
    set(target.action$, action);
    return;
  }
  if (get(phase$) !== "empty" || action.type !== "start") {
    return;
  }
  set(phase$, "pending");
  set(failed$, null);
  set(pending$, action.name);
  set(input.send$, action);
});

const pick$ = command(({ set }, target: Target, signal: AbortSignal) => {
  set(target$, target);
  const owner = set(resetStream$, signal);
  detach(set(receive$, target.id, owner), Reason.Daemon, "agent launcher");
});

const openFromDirectory$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    set(show$, true);
    const owner = set(resetStream$, signal);
    const devices = await get(ownedComputerCatalog$);
    signal.throwIfAborted();
    owner.throwIfAborted();
    const available = devices.flatMap(catalogHosts).filter((host) => {
      return host.connection.presence !== null;
    });
    if (!available.length) {
      return;
    }
    const params = get(panelSearchParams$);
    const activeId =
      params.get("pnl_type") === "node" ? params.get("pnl_deviceId") : null;
    const preferred =
      (activeId &&
        available.find((host) => {
          return host.id === activeId;
        })) ||
      available[0];
    set(pick$, { id: preferred.id, name: preferred.name }, signal);
  },
);

const view$ = computed((get) => {
  const target = get(target$);
  const preset = target && "view$" in target ? target : null;
  const presetPhase = preset ? get(preset.phase$) : null;
  const effectivePhase: AgentPhase = presetPhase
    ? presetPhase === "connecting" ||
      presetPhase === "denied" ||
      presetPhase === "disconnected"
      ? presetPhase
      : "empty"
    : get(phase$);
  return {
    ...get(preset?.view$ ?? catalog.view$),
    phase: effectivePhase,
    target,
    locked: Boolean(preset),
    open: get(open$),
    failed: !preset && get(failed$) !== null,
    failedStart: !preset ? get(failed$) : null,
    name: undefined,
  };
});

/** The open launcher has to choose a computer, and there is none to choose. */
const noComputers$ = computed(async (get) => {
  const { open, locked } = get(view$);
  if (!open || locked) {
    return false;
  }
  const devices = await get(ownedComputerCatalog$);
  return devices.flatMap(catalogHosts).length === 0;
});

export const agentLauncher = Object.freeze({
  action$,
  show$,
  openFromDirectory$,
  open$: computed((get) => {
    return get(open$);
  }),
  closeFor$: command(({ get, set }, source: Command<void, [SessionAction]>) => {
    const target = get(target$);
    if (target && "action$" in target && target.action$ === source) {
      set(show$, false);
    }
  }),
  selectInstalled$: command(
    ({ get, set }, source: Command<void, [SessionAction]>, agent: Agent) => {
      const target = get(target$);
      if (target && "action$" in target && target.action$ === source) {
        const current = get(draft$);
        set(draft$, { agent, cwd: current?.cwd ?? "" });
      }
    },
  ),
  syncDiscovered$: command(
    ({ get, set }, source: Command<void, [SessionAction]>, agent: Agent) => {
      const target = get(target$);
      if (target && "action$" in target && target.action$ === source) {
        const current = get(draft$);
        if (current && !current.agent) {
          set(draft$, { agent, cwd: current.cwd });
        }
      }
    },
  ),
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
  requestInstall$: command(({ get, set }, agent: Agent) => {
    const target = get(target$);
    if (target && "requestInstall$" in target) {
      set(target.requestInstall$, agent);
      return;
    }
    set(catalog.requestInstall$, agent);
  }),
  checkAgents$: command(({ get, set }) => {
    const target = get(target$);
    if (target && "checkAgents$" in target) {
      set(target.checkAgents$);
      return;
    }
    set(catalog.checkAgents$);
  }),
  retry$: command(({ get, set }, signal: AbortSignal) => {
    const target = get(target$);
    if (!target) {
      return;
    }
    if ("retry$" in target) {
      set(target.retry$);
    } else {
      set(pick$, target, signal);
    }
  }),
  view$,
  noComputers$,
  closeDirectory$: command(({ get, set }) => {
    const target = get(target$);
    if (!target || !("action$" in target)) {
      set(show$, false);
    }
  }),
  pick$,
});
