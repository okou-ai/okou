import { command, computed, state } from "ccstate";
import type { RemoteDirectoryDevice } from "@okouai/api-contracts/contracts/remote-devices";
import { remoteDevicesContract } from "@okouai/api-contracts/client/remote-devices";
import {
  createAgentDeviceSignals,
  type AgentDeviceSignals,
  type AgentComputer,
  type AgentSessionRow,
  type AgentSessionSignals,
  type PendingAgentHost,
} from "./agent-device.ts";
import { accept } from "../lib/accept.ts";
import { i18n } from "../i18n/index.ts";
import { apiClient$ } from "./api-client.ts";
import { authenticatedSessionKey$ } from "./auth.ts";
import { localStorageSignals } from "./external/local-storage.ts";
import { locale$ } from "./locale.ts";
import { setAblyInvalidationLoop$ } from "./realtime.ts";
import { onDomEventFn, resetSignal, detach, Reason } from "./utils.ts";
import { reverify$ } from "./reverification.ts";
import { navigatePanel$, panelSearchParams$ } from "./route.ts";
import { panelParams } from "./chat-page/panel-location.ts";

type Directory = {
  owner: string;
  signal: AbortSignal;
};
const directory$ = state<Directory | null>(null);
const computers$ = state<ReadonlyMap<string, AgentDeviceSignals>>(new Map());
const refreshSignal$ = resetSignal();

const priority = Object.freeze(["blocked", "error", "working", "done", "idle"]);
const lockedOrder$ = state<readonly string[]>([]);
const expanded$ = state(false);
const exploring$ = state(false);
const query$ = state("");
export const catalogQuery$ = computed((get) => {
  return get(query$);
});
export const setCatalogSearch$ = command(({ set }, value: string) => {
  return set(query$, value);
});
export const exploreCapabilities$ = command(({ get, set }) => {
  return set(exploring$, !get(exploring$));
});
export const expandCatalog$ = command(({ get, set }) => {
  set(query$, "");
  set(expanded$, !get(expanded$));
  set(lockedOrder$, []);
});
export const holdCatalogOrder$ = command(
  ({ get, set }, keys: readonly string[]) => {
    if (!keys.length || !get(lockedOrder$).length) {
      set(lockedOrder$, keys);
    }
  },
);

function rankSessions(
  rows: readonly AgentSessionRow[],
  held: readonly string[],
) {
  const order = new Map(
    held.map((key, i) => {
      return [key, i];
    }),
  );
  const rank = (row: AgentSessionRow) => {
    const n = priority.indexOf(row.state);
    return n === -1 ? priority.length : n;
  };
  return [...rows].sort((a, b) => {
    const before = order.get(a.key) ?? Infinity;
    const after = order.get(b.key) ?? Infinity;
    return before === after ? rank(a) - rank(b) : before - after;
  });
}

export const catalogComputers$ = computed((get) => {
  if (get(directory$)?.owner !== get(authenticatedSessionKey$)) {
    return [];
  }
  return [...get(computers$).values()].map((computer) => {
    return get(computer.host$);
  });
});

export const pendingAgentHosts$ = computed(
  (get): readonly PendingAgentHost[] => {
    if (
      get(directory$)?.owner !== get(authenticatedSessionKey$) ||
      get(sidebarQuery$).trim()
    ) {
      return [];
    }
    return [...get(computers$).values()].flatMap((computer) => {
      const pending = get(computer.pending$);
      return pending ? [pending] : [];
    });
  },
);

export function catalogRows(host: AgentComputer) {
  return typeof host.reading === "string" ? [] : host.reading;
}

const EMPTY_LIVE_AGENT_SESSIONS: ReadonlyMap<string, AgentSessionSignals> =
  new Map();

export const liveAgentSessions$ = computed(
  (get): ReadonlyMap<string, AgentSessionSignals> => {
    if (get(directory$)?.owner !== get(authenticatedSessionKey$)) {
      return EMPTY_LIVE_AGENT_SESSIONS;
    }
    const sessions = new Map<string, AgentSessionSignals>();
    for (const computer of get(computers$).values()) {
      for (const session of get(computer.sessions$)) {
        sessions.set(session.key, session);
      }
    }
    return sessions.size > 0 ? sessions : EMPTY_LIVE_AGENT_SESSIONS;
  },
);

export const localAgents$ = computed((get) => {
  return get(catalogComputers$).flatMap(catalogRows);
});

export const agentNames = Object.freeze({
  codex: "Codex",
  claude: "Claude Code",
  antigravity: "Antigravity",
});

export function agentSearchText(row: AgentSessionRow, sessionLabel?: string) {
  const compactLabel = sessionLabel?.replace(/\s+/g, "");
  return [
    row.name,
    row.computer,
    row.folderLabel,
    agentNames[row.agent],
    "agent session",
    "agent-session",
    "agentsession",
    ...(sessionLabel ? [sessionLabel] : []),
    ...(compactLabel && compactLabel !== sessionLabel ? [compactLabel] : []),
  ]
    .join("\n")
    .toLowerCase();
}

function matchesAgent(
  row: AgentSessionRow,
  search: string,
  sessionLabel?: string,
) {
  return agentSearchText(row, sessionLabel).includes(search);
}

// Search text and decrypted folder labels stay in memory.
const sidebarQuery$ = state("");
export const agentSearch$ = computed((get) => {
  return get(sidebarQuery$);
});
export const searchAgents$ = command(({ set }, value: string) => {
  set(sidebarQuery$, value);
});

export const sidebarAgentSessions$ = computed(
  (get): readonly AgentSessionSignals[] => {
    if (get(directory$)?.owner !== get(authenticatedSessionKey$)) {
      return [];
    }
    const term = get(sidebarQuery$).trim().toLowerCase();
    const sessions = [...get(computers$).values()].flatMap((computer) => {
      return get(computer.sessions$);
    });
    if (!term) {
      return sessions;
    }
    get(locale$);
    const sessionLabel = i18n.t(($) => {
      return $.localAgent.session;
    });
    return sessions.filter((session) => {
      return matchesAgent(get(session.row$), term, sessionLabel);
    });
  },
);

// Hosts are read again after every reload and every return to the tab. Until
// they answer, keep the layout that was last shown instead of moving the
// devices below it twice.
const lastEmpty = localStorageSignals("workspace-agents-empty");

/** No session to size the list for, whatever the search says. */
export const sidebarAgentsEmpty$ = computed((get) => {
  const computers =
    get(directory$)?.owner === get(authenticatedSessionKey$)
      ? [...get(computers$).values()]
      : [];
  const hasSessions = computers.some((computer) => {
    return get(computer.sessions$).length > 0;
  });
  if (hasSessions) {
    return false;
  }
  const pending = computers.map((computer) => {
    return get(computer.pending$)?.reading;
  });
  return !pending.length || pending.includes("subscribing")
    ? get(lastEmpty.get$) !== "false"
    : pending.every((reading) => {
        return reading === undefined;
      });
});

export const hasSidebarAgentContent$ = computed((get) => {
  return (
    get(sidebarAgentSessions$).length > 0 ||
    get(pendingAgentHosts$).length > 0 ||
    get(sidebarQuery$).trim().length > 0
  );
});

export const homeCatalog$ = computed((get) => {
  const rows = get(localAgents$);
  if (!rows.length) {
    return;
  }
  const pending = rows.filter((row) => {
    return row.state === "blocked" || row.state === "error";
  }).length;
  const query = get(query$);
  const search = query.trim().toLowerCase();
  const sorted = rankSessions(rows, get(lockedOrder$));
  const expanded = get(expanded$);
  const exploring = get(exploring$);
  const idle = rows.every((row) => {
    return row.state === "idle";
  });
  let filtered: readonly AgentSessionRow[];
  if (expanded) {
    get(locale$);
    const sessionLabel = i18n.t(($) => {
      return $.localAgent.session;
    });
    filtered = sorted.filter((row) => {
      return matchesAgent(row, search, sessionLabel);
    });
  } else {
    filtered = sorted.slice(0, 4);
  }
  return {
    showComputer: get(catalogComputers$).length > 1,
    rows: filtered,
    keys: sorted.map((s) => {
      return s.key;
    }),
    total: rows.length,
    pending,
    idle,
    expanded,
    exploring,
  };
});

export type HomeDirectory = NonNullable<
  Awaited<ReturnType<typeof homeCatalog$.read>>
>;

export const openCatalogSession$ = command(
  ({ get, set }, row: Pick<AgentSessionRow, "deviceId" | "name">) => {
    const current = get(panelSearchParams$);
    set(
      navigatePanel$,
      panelParams({
        type: "node",
        deviceId: row.deviceId,
        threadId: current.get("pnl_threadId") ?? undefined,
        tool: "agent",
        agentSession: row.name,
      }),
    );
  },
);

export function catalogHosts(device: RemoteDirectoryDevice) {
  if (device.sharedWithMe) {
    return [];
  }
  const connection = device.connections.find((c) => {
    return c.id === device.id && c.supportsTerminal && c.supportsAgent;
  });
  return connection
    ? [{ id: device.id, name: device.displayName, connection }]
    : [];
}

// Endpoint rotation need not advance the durable device cursor. Read the
// indexed subset with Agents on directory notifications, then diff locally.
const syncAgentHosts$ = command(async ({ get, set }, signal: AbortSignal) => {
  const directory = get(directory$);
  if (!directory) {
    return;
  }
  const client = get(apiClient$)(remoteDevicesContract);
  const response = await accept(
    client.agentHosts({ query: {}, fetchOptions: { signal } }),
    [200, 401, 403],
    signal,
    { showErrorToast: false },
  );
  signal.throwIfAborted();
  if (get(authenticatedSessionKey$) !== directory.owner) {
    return;
  }
  if (response.status !== 200) {
    set(clearComputers$);
    set(lastEmpty.set$, "true");
    return;
  }
  if (!response.body.upserts.length) {
    set(lastEmpty.set$, "true");
  }
  const snapshot = new Map(
    response.body.upserts.map((row) => {
      return [row.id, row];
    }),
  );
  const current = get(computers$);
  const next = new Map(current);
  for (const [id, device] of next) {
    const row = snapshot.get(id);
    if (row && device.matches(row.presence)) {
      set(device.reconcile$, row.displayName);
      snapshot.delete(id);
    } else {
      set(device.cleanup$);
      next.delete(id);
    }
  }
  for (const row of snapshot.values()) {
    const device = createAgentDeviceSignals(row);
    next.set(row.id, device);
    set(device.setup$, directory.signal);
  }
  if (snapshot.size > 0 || current.size !== next.size) {
    set(computers$, next);
  }
});

const clearComputers$ = command(({ get, set }) => {
  set(refreshSignal$);
  set(lastEmpty.set$, String(get(sidebarAgentsEmpty$)));
  for (const computer of get(computers$).values()) {
    set(computer.cleanup$);
  }
  set(computers$, new Map());
});

export const refreshLocalAgents$ = command(({ get, set }) => {
  const directory = get(directory$);
  if (!directory || document.hidden) {
    return;
  }
  const signal = set(refreshSignal$, directory.signal);
  detach(set(syncAgentHosts$, signal), Reason.Daemon, "personal Agent hosts");
});

export const setupLocalAgent$ = command(({ get, set }, signal: AbortSignal) => {
  const owner = get(authenticatedSessionKey$);
  if (!owner) {
    return;
  }
  const directory = {
    owner,
    signal,
  };
  set(directory$, directory);
  set(refreshLocalAgents$);
  document.addEventListener(
    "visibilitychange",
    onDomEventFn(() => {
      if (document.hidden) {
        set(clearComputers$);
      } else {
        set(refreshLocalAgents$);
      }
    }),
    { signal },
  );
  signal.addEventListener(
    "abort",
    () => {
      set(clearComputers$);
      set(directory$, null);
      set(query$, "");
      set(sidebarQuery$, "");
      set(expanded$, false);
      set(exploring$, false);
      set(lockedOrder$, []);
    },
    { once: true },
  );
});

// Register realtime listeners for host changes without post-subscribe refetches.
export const subscribeLocalAgents$ = command(({ set }, signal: AbortSignal) => {
  set(
    setAblyInvalidationLoop$,
    {
      scope: "member",
      topic: "computerUseHostsChanged",
      invalidations: [refreshLocalAgents$],
    },
    signal,
  );
  set(
    setAblyInvalidationLoop$,
    {
      scope: "member",
      topic: "localAgentHostsChanged",
      invalidations: [refreshLocalAgents$],
    },
    signal,
  );
});

export const verifyCatalog$ = command(
  async ({ get, set }, host: string, signal: AbortSignal) => {
    if (!(await set(reverify$, signal))) {
      return;
    }
    signal.throwIfAborted();
    const computer = get(computers$).get(host);
    if (computer) {
      set(computer.verified$);
    }
  },
);
