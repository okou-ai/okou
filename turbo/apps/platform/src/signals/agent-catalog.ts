import { command, computed, state } from "ccstate";
import type { RemoteDirectoryDevice } from "@okouai/api-contracts/contracts/remote-devices";
import { remoteDevicesContract } from "@okouai/api-contracts/client/remote-devices";
import {
  agentChannel,
  type AgentCatalog,
} from "@okouai/core/node-tunnel/agent";
import { accept } from "../lib/accept.ts";
import { apiClient$ } from "./api-client.ts";
import { authenticatedSessionKey$ } from "./auth.ts";
import { openBrowserStream$ } from "./open-browser-stream.ts";
import { folderBasename } from "./projects/project-path.ts";
import { setAblyInvalidationLoop$ } from "./realtime.ts";
import { onDomEventFn, resetSignal, detach, Reason } from "./utils.ts";
import { reverify$ } from "./reverification.ts";
import { navigatePanel$, panelSearchParams$ } from "./route.ts";
import { panelParams } from "./chat-page/panel-location.ts";

type AgentSummary = {
  name: string;
  agent: AgentCatalog["agents"][number];
  state: string;
  folderLabel: string;
};
type Host = {
  id: string;
  name: string;
  reading: readonly AgentSummary[] | "subscribing" | "disconnected" | "verify";
};
export type AgentSessionRow = AgentSummary & {
  deviceId: string;
  computer: string;
  key: string;
};
type Directory = {
  owner: string;
  signal: AbortSignal;
};
const directory$ = state<Directory | null>(null);
const cursor$ = state<number | undefined>(undefined);
const computers$ = state<ReadonlyMap<string, Computer>>(new Map());
const refreshSignal$ = resetSignal();

function createComputer(id: string, name: string) {
  const host$ = state<Host>({ id, name, reading: "subscribing" });
  return {
    id,
    host$: computed((get) => {
      return get(host$);
    }),
    rename$: command(({ set }, name: string) => {
      set(host$, (previous) => {
        return previous.name === name ? previous : { ...previous, name };
      });
    }),
    publish$: command(({ set }, reading: Host["reading"]) => {
      set(host$, (previous) => {
        return { ...previous, reading };
      });
    }),
    reset$: resetSignal(),
  };
}
type Computer = ReturnType<typeof createComputer>;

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

export function rankSessions(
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

export const pendingAgentHosts$ = computed((get) => {
  if (get(sidebarQuery$).trim()) {
    return [];
  }
  return get(catalogComputers$).filter((host) => {
    return typeof host.reading === "string";
  });
});

export function catalogRows(h: Host) {
  const sessions = typeof h.reading === "string" ? [] : h.reading;
  return sessions.map((s) => {
    return {
      ...s,
      deviceId: h.id,
      computer: h.name,
      key: h.id + "/" + s.name,
    };
  });
}

export const localAgents$ = computed((get) => {
  return get(catalogComputers$).flatMap(catalogRows);
});

export const agentNames = Object.freeze({
  codex: "Codex",
  claude: "Claude Code",
  antigravity: "Antigravity",
});

export function agentSearchText(row: AgentSessionRow) {
  return [row.name, row.computer, row.folderLabel, agentNames[row.agent]]
    .join("\n")
    .toLowerCase();
}

function matchesAgent(row: AgentSessionRow, search: string) {
  return agentSearchText(row).includes(search);
}

// Search text and decrypted folder labels stay in memory.
const sidebarQuery$ = state("");
export const agentSearch$ = computed((get) => {
  return get(sidebarQuery$);
});
export const searchAgents$ = command(({ set }, value: string) => {
  set(sidebarQuery$, value);
});

export const sidebarAgents$ = computed((get) => {
  const term = get(sidebarQuery$).trim().toLowerCase();
  return get(localAgents$).filter((row) => {
    return !term || matchesAgent(row, term);
  });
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
  const filtered = expanded
    ? sorted.filter((row) => {
        return matchesAgent(row, search);
      })
    : sorted.slice(0, 4);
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

// One list subscription per active computer, sharing the regular Control
// connection with the panel. Only the panel ever requests an attachment.
const readComputer$ = command(
  async ({ set }, computer: Computer, signal: AbortSignal) => {
    set(computer.publish$, "subscribing");
    let failure: "disconnected" | "verify" = "disconnected";
    using _subscription = {
      [Symbol.dispose]() {
        if (!signal.aborted) {
          set(computer.publish$, failure);
        }
      },
    };
    const response = await set(
      openBrowserStream$,
      computer.id,
      "agentList",
      signal,
    );
    if (response.status !== 200) {
      if (
        response.status === 403 &&
        response.body.error.code === "REVERIFICATION_REQUIRED"
      ) {
        failure = "verify";
      }
      return;
    }
    const { stream, close } = response.body;
    using _stream = { [Symbol.dispose]: close };
    signal.throwIfAborted();
    signal.addEventListener("abort", close, { once: true });
    const channel = agentChannel(stream);
    await channel.send({ type: "list" });
    signal.throwIfAborted();
    let rows: AgentSummary[] = [];
    while (!signal.aborted) {
      const frame = await channel.receive();
      signal.throwIfAborted();
      if (frame.type === "agents") {
        rows = frame.sessions.flatMap(({ name, agent, state, cwd }) => {
          if (state === "ended") {
            return [];
          }
          return [
            {
              name,
              agent,
              state,
              folderLabel: folderBasename(cwd),
            },
          ];
        });
      } else if (frame.type === "agentStatus") {
        rows = rows.map((row) => {
          return row.name === frame.name ? { ...row, state: frame.state } : row;
        });
      } else {
        throw new Error("Unexpected Agent list response");
      }
      set(computer.publish$, rows);
    }
  },
);

const startComputer$ = command(({ get, set }, computer: Computer) => {
  const directory = get(directory$);
  if (directory) {
    const signal = set(computer.reset$, directory.signal);
    detach(
      set(readComputer$, computer, signal),
      Reason.Daemon,
      "Agent sessions",
    );
  }
});

const syncAgentHosts$ = command(async ({ get, set }, signal: AbortSignal) => {
  const directory = get(directory$);
  if (!directory) {
    return;
  }
  const client = get(apiClient$)(remoteDevicesContract);
  let since = get(cursor$);
  const changes = new Map<string, string | null>();
  let reset = false;
  for (;;) {
    const response = await accept(
      client.agentHosts({
        query: { since },
        fetchOptions: { signal },
      }),
      [200, 401, 403],
      signal,
      { showErrorToast: false },
    );
    signal.throwIfAborted();
    if (response.status !== 200) {
      set(clearComputers$);
      return;
    }
    const page = response.body;
    if (page.reset) {
      changes.clear();
      reset = true;
    }
    for (const id of page.deletes) {
      changes.set(id, null);
    }
    for (const row of page.upserts) {
      changes.set(row.id, row.displayName);
    }
    since = page.throughSeq;
    if (!page.more) {
      break;
    }
  }
  if (get(authenticatedSessionKey$) !== directory.owner) {
    return;
  }
  const next = new Map(get(computers$));
  if (reset) {
    for (const id of next.keys()) {
      if (!changes.has(id)) {
        changes.set(id, null);
      }
    }
  }
  for (const [id, name] of changes) {
    const previous = next.get(id);
    if (previous && name !== null) {
      set(previous.rename$, name);
      // A fresh host update can restore a lost stream. Leave live and
      // in-flight subscriptions, including verification, alone.
      if (get(previous.host$).reading === "disconnected") {
        set(startComputer$, previous);
      }
      continue;
    }
    if (previous) {
      set(previous.reset$);
      next.delete(id);
    }
    if (name !== null) {
      const computer = createComputer(id, name);
      next.set(id, computer);
      set(startComputer$, computer);
    }
  }
  set(computers$, next);
  set(cursor$, since);
});

const clearComputers$ = command(({ get, set }) => {
  set(refreshSignal$);
  for (const computer of get(computers$).values()) {
    set(computer.reset$);
  }
  set(computers$, new Map());
  set(cursor$, undefined);
});

const refreshLocalAgents$ = command(({ get, set }) => {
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
  document.addEventListener(
    "visibilitychange",
    onDomEventFn(() => {
      if (document.hidden) {
        set(clearComputers$);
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
  set(refreshLocalAgents$);
});

// Start the indexed read immediately. The authenticated realtime owner
// reports startup failures once and registers listeners after connection.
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
  // Both topics advance the same device cursor. Reconcile only once.
  set(
    setAblyInvalidationLoop$,
    {
      scope: "member",
      topic: "localAgentHostsChanged",
      invalidations: [refreshLocalAgents$],
      reconcile: true,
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
    if (computer && get(computer.host$).reading === "verify") {
      set(startComputer$, computer);
    }
  },
);
