import { command, computed, state } from "ccstate";
import { boolean, object, string, uuid } from "zod";
import type { RemoteDirectoryDevice } from "@okouai/api-contracts/contracts/remote-devices";
import { remoteDevicesContract } from "@okouai/api-contracts/client/remote-devices";
import { accept } from "../lib/accept.ts";
import { now } from "../lib/time.ts";
import {
  browserCode,
  confirmComputer,
  createCatalogReader,
  forgetCatalog,
  pairing,
  type AgentSummary,
  type Reading,
} from "../lib/agent-catalog.ts";
import { apiClient$ } from "./api-client.ts";
import { resolveApiBase } from "./api-base.ts";
import { authenticatedIdentity$, authenticatedSessionKey$ } from "./auth.ts";
import { setAblyInvalidationLoop$ } from "./realtime.ts";
import {
  onDomEventFn,
  resetSignal,
  setLoop,
  detach,
  Reason,
  createDeferredPromise,
  type DeferredPromise,
} from "./utils.ts";
import { reverify$ } from "./reverification.ts";
import { panelRouteParams$, navigatePanel$, searchParams$ } from "./route.ts";

type Host = {
  id: string;
  name: string;
  reading: Reading | "unpaired" | "paired" | "verify";
  renewing?: readonly AgentSummary[];
};
type HostRow = AgentSummary & {
  host: string;
  computer: string;
  key: string;
  renewing?: boolean;
};
type Directory = {
  owner: string;
  signal: AbortSignal;
  ready: DeferredPromise<void>;
};
const directory$ = state<Directory | null>(null);
const cursor$ = state<number | undefined>(undefined);
const computers$ = state<ReadonlyMap<string, Computer>>(new Map());
const refreshSignal$ = resetSignal();
const resetPairing$ = resetSignal();

function createComputer(
  id: string,
  name: string,
  active: boolean,
  signal: AbortSignal,
) {
  const host$ = state<Host>({ id, name, reading: "subscribing" });
  const retry$ = state<(() => Promise<void>) | null>(null);
  return {
    id,
    active,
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
        return {
          id,
          name: previous.name,
          reading,
          renewing:
            reading === "subscribing" ? visibleRows(previous) : undefined,
        };
      });
    }),
    reset$: resetSignal(),
    ready: createDeferredPromise<void>(signal),
    retry$: computed((get) => {
      return get(retry$);
    }),
    setRetry$: command(({ set }, retry: (() => Promise<void>) | null) => {
      set(retry$, () => {
        return retry;
      });
    }),
  };
}
type Computer = ReturnType<typeof createComputer>;

function finish(ready: DeferredPromise<void>) {
  if (!ready.settled()) {
    ready.resolve();
  }
}

// The durable pairing belongs to this browser and workspace member. Live
// subscriptions and permits still belong to exactly one login session.
const pairingOwner$ = computed(async (get) => {
  const { orgId, userId } = await get(authenticatedIdentity$);
  return JSON.stringify([orgId, userId]);
});

const packet = object({
  from: uuid(),
  online: boolean().optional(),
  renewing: boolean().optional(),
  box: string().max(65_536).optional(),
});
const priority = Object.freeze(["blocked", "error", "working", "done", "idle"]);
const lockedOrder$ = state<readonly string[]>([]);
const expanded$ = state(false);
const exploring$ = state(false);
const query$ = state("");
export const catalogQuery$ = computed((get) => {
  return get(query$);
});
const selected$ = state<{
  owner: string;
  host: string;
  name: string;
  permit: string;
  instanceId: string;
  endpoint: string;
} | null>(null);
export type PairDialog = {
  host: string;
  name: string;
  code: string;
  paired: boolean;
};
const pairDialog$ = state<(PairDialog & { signal: AbortSignal }) | null>(null);

// A URL selects an instance. Only the paired computer supplies the endpoint
// and the permit. Keep an attached terminal independent of directory renewal.
const requestedTarget$ = computed((get) => {
  const panel = get(panelRouteParams$);
  const page = get(searchParams$);
  const instanceId =
    panel.get("pnl_type") === "node" && panel.get("pnl_tool") === "agent"
      ? panel.get("pnl_agentRef")
      : page.get("agentRef");
  if (instanceId === null) {
    return;
  }
  return {
    host: panel.get("pnl_connectionId") ?? page.get("localAgent"),
    instanceId,
  };
});

export const currentCatalogTarget$ = computed((get) => {
  const request = get(requestedTarget$);
  if (!request) {
    return;
  }
  const selected = get(selected$);
  if (
    selected?.instanceId === request.instanceId &&
    selected.host === request.host &&
    selected.owner === get(authenticatedSessionKey$)
  ) {
    return selected;
  }
  return null;
});

export const resolveCatalogTarget$ = command(
  async ({ get, set }, host: string, signal: AbortSignal) => {
    const request = get(requestedTarget$);
    if (!request) {
      return;
    }
    const owner = get(authenticatedSessionKey$);
    if (!owner || request.host !== host) {
      return null;
    }
    const directory = get(directory$);
    if (directory?.owner !== owner) {
      return null;
    }
    await directory.ready.promise;
    signal.throwIfAborted();
    const computer = get(computers$).get(host);
    if (!computer) {
      return null;
    }
    await computer.ready.promise;
    signal.throwIfAborted();
    if (
      get(authenticatedSessionKey$) !== owner ||
      get(computers$).get(host) !== computer ||
      get(requestedTarget$)?.instanceId !== request.instanceId ||
      get(requestedTarget$)?.host !== host
    ) {
      return null;
    }
    const reading = get(computer.host$).reading;
    if (typeof reading !== "object") {
      return null;
    }
    const row = reading.sessions.find((s) => {
      return s.instanceId === request.instanceId;
    });
    if (!row) {
      return null;
    }
    const selected = {
      owner,
      host,
      instanceId: row.instanceId,
      name: row.name,
      endpoint: reading.endpoint,
      permit: reading.permit,
    };
    set(selected$, selected);
    return selected;
  },
);

export const catalogPairDialog$ = computed((get): PairDialog | null => {
  return get(pairDialog$);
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
  rows: readonly HostRow[],
  held: readonly string[],
) {
  const order = new Map(
    held.map((key, i) => {
      return [key, i];
    }),
  );
  const rank = (row: HostRow) => {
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
    return (
      get(computers$).get(host.id)?.active &&
      typeof host.reading === "string" &&
      !host.renewing?.length
    );
  });
});

export function catalogRows(h: Host) {
  const sessions = visibleRows(h) ?? [];
  return sessions.map((s) => {
    return {
      ...s,
      host: h.id,
      computer: h.name,
      key: h.id + "/" + s.instanceId,
      renewing: typeof h.reading !== "object",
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

export function agentSearchText(row: HostRow) {
  return [row.name, row.computer, row.folderLabel, agentNames[row.agent]]
    .join("\n")
    .toLowerCase();
}

function matchesAgent(row: HostRow, search: string) {
  return agentSearchText(row).includes(search);
}

// Search decrypted fields in memory. Never include a session or folder
// name in the workspace URL, browser history or an API request.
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
    showComputer: get(catalogComputers$).some((host) => {
      return host.id !== rows[0]?.host && get(computers$).get(host.id)?.active;
    }),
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

export const openCatalogSession$ = command(({ set }, row: HostRow) => {
  if (!row.renewing) {
    set(
      navigatePanel$,
      new URLSearchParams({
        pnl_type: "node",
        pnl_tool: "agent",
        pnl_connectionId: row.host,
        pnl_agentRef: row.instanceId,
      }),
    );
  }
});

export function catalogHosts(device: RemoteDirectoryDevice) {
  if (device.sharedWithMe) {
    return [];
  }
  return device.connections
    .filter((c) => {
      return c.supportsTerminal && c.supportsAgent && c.supportsAgentCatalog;
    })
    .map((c) => {
      return {
        id: c.id,
        name:
          device.connections.length > 1 ? c.displayName : device.displayName,
      };
    });
}

// Each computer owns its connection and its pairing. Adding a computer or
// rotating a ticket must never disconnect a different computer's viewer.
const readComputer$ = command(
  async (
    { get, set },
    computer: Computer,
    owner: string,
    signal: AbortSignal,
  ) => {
    const { id } = computer;
    const publish = (reading: Host["reading"]) => {
      if (signal.aborted || owner !== get(authenticatedSessionKey$)) {
        return;
      }
      if (typeof reading === "object") {
        const selected = get(selected$);
        if (
          selected?.host === id &&
          selected.owner === owner &&
          selected.endpoint === reading.endpoint &&
          selected.permit !== reading.permit &&
          reading.sessions.some((s) => {
            return s.instanceId === selected.instanceId;
          })
        ) {
          set(selected$, { ...selected, permit: reading.permit });
        }
      }
      set(computer.publish$, reading);
      if (reading !== "subscribing") {
        finish(computer.ready);
      }
    };
    publish("subscribing");
    const member = await get(pairingOwner$);
    signal.throwIfAborted();
    const pair = await pairing(member, id);
    signal.throwIfAborted();
    if (!pair?.computer || !computer.active) {
      publish(pair?.computer ? "paired" : "unpaired");
      return;
    }
    const response = await accept(
      get(apiClient$)(remoteDevicesContract).agentCatalog({
        body: { connections: [id] },
        fetchOptions: { signal },
      }),
      [200, 400, 403, 503],
      signal,
      { showErrorToast: false },
    );
    signal.throwIfAborted();
    // The last session can exit between projection and viewer admission.
    if (response.status === 400 || response.status === 503) {
      publish("disconnected");
      return;
    }
    if (response.status === 403) {
      publish("verify");
      return;
    }
    const { url: relay, key, connections } = response.body;
    if (!connections.includes(id)) {
      publish("disconnected");
      return;
    }
    // A preview gateway may rewrite the API origin. Never send an admission
    // token to an arbitrary host supplied by the response.
    const address = new URL(relay);
    if (
      !/^\/api\/remote-devices\/agent-catalog\/live\/[0-9a-f]{64}$/u.test(
        address.pathname,
      ) ||
      address.protocol !== "wss:"
    ) {
      throw new Error("Unexpected catalog address");
    }
    const api = new URL(resolveApiBase(), location.href);
    api.protocol = "wss:";
    api.pathname = address.pathname;
    const reader = await createCatalogReader(
      id,
      { ...pair, computer: pair.computer },
      signal,
    );
    signal.throwIfAborted();
    await watchCatalog(
      {
        id,
        reader,
        url: api.href,
        key,
        publish,
        registerRetry(retry) {
          set(computer.setRetry$, retry);
        },
        close(code) {
          if (signal.aborted) {
            return;
          }
          if (code === 4001) {
            set(startComputer$, computer);
          } else {
            publish("disconnected");
            set(computer.setRetry$, null);
            set(computer.reset$);
          }
        },
      },
      signal,
    );
  },
);

const startComputer$ = command(({ get, set }, computer: Computer) => {
  const directory = get(directory$);
  if (!directory) {
    return;
  }
  const signal = set(computer.reset$, directory.signal);
  if (computer.ready.settled()) {
    computer.ready = createDeferredPromise<void>(directory.signal);
  }
  set(computer.setRetry$, null);
  detach(
    (async () => {
      // A failed admission or a malformed stream can terminate before
      // the first frame. Release exact-instance navigation in either case.
      using _reader = {
        [Symbol.dispose]() {
          if (!signal.aborted) {
            finish(computer.ready);
            if (
              get(computer.host$).reading === "subscribing" ||
              get(computer.retry$)
            ) {
              set(computer.publish$, "disconnected");
            }
            set(computer.setRetry$, null);
            set(computer.reset$);
          }
        },
      };
      await set(readComputer$, computer, directory.owner, signal);
    })(),
    Reason.Daemon,
    "encrypted Agent directory",
  );
});

type Reader = Awaited<ReturnType<typeof createCatalogReader>>;
function catalogEvents(socket: WebSocket, close: (code: number) => void) {
  return new ReadableStream<string>({
    start(controller) {
      socket.addEventListener("message", ({ data }) => {
        if (
          typeof data !== "string" ||
          data.length > 66_000 ||
          (controller.desiredSize ?? 0) < -512
        ) {
          socket.close(4002);
          return;
        }
        controller.enqueue(data);
      });
      socket.addEventListener("close", (event) => {
        controller.close();
        close(event.code);
      });
    },
  });
}

async function watchCatalog(
  {
    id,
    url,
    key,
    reader,
    publish,
    registerRetry,
    close,
  }: {
    id: string;
    url: string;
    key: string;
    reader: Reader;
    publish: (reading: Host["reading"]) => void;
    registerRetry: (retry: () => Promise<void>) => void;
    close: (code: number) => void;
  },
  signal: AbortSignal,
) {
  const socket = new WebSocket(url, key);
  signal.addEventListener(
    "abort",
    () => {
      return socket.close();
    },
    { once: true },
  );
  const events = catalogEvents(socket, close);
  let last: number | undefined = now();
  let missed = false;
  const subscribe = async () => {
    const request = await reader.subscribe();
    signal.throwIfAborted();
    if (socket.readyState === WebSocket.OPEN) {
      socket.send(JSON.stringify({ to: id, box: request }));
      last = now();
    }
  };
  registerRetry(async () => {
    missed = false;
    publish("subscribing");
    await subscribe();
  });
  setLoop(
    () => {
      if (last !== undefined && now() - last > 60_000) {
        last = undefined;
        publish("disconnected");
      }
      return false;
    },
    5000,
    signal,
    { testIntervalMs: 0 },
  );
  for await (const value of events.values({ preventCancel: true })) {
    signal.throwIfAborted();
    if (socket.readyState !== WebSocket.OPEN) {
      continue;
    }
    const { from, box, online, renewing } = packet.parse(JSON.parse(value));
    if (from !== id) {
      continue;
    }
    if (renewing) {
      last = now();
      publish("subscribing");
      continue;
    }
    if (online === false) {
      last = undefined;
      publish("offline");
      continue;
    }
    const data = box ? await reader.receive(box) : "gap";
    signal.throwIfAborted();
    if (data === "gap") {
      if (box && missed) {
        publish("disconnected");
        continue;
      }
      if (box) {
        publish("subscribing");
        missed = true;
      }
      await subscribe();
    } else if (data && socket.readyState === WebSocket.OPEN) {
      missed = false;
      last = now();
      publish(data);
    }
  }
}

const retireComputer$ = command(({ set }, computer: Computer) => {
  set(computer.reset$);
  finish(computer.ready);
});

// Only an explicit request from Devices may read a pairing for an idle
// computer. It cannot open a subscription until a session is advertised.
export const ensureCatalogHosts$ = command(
  ({ get, set }, hosts: readonly Pick<Host, "id" | "name">[]) => {
    const directory = get(directory$);
    if (!directory) {
      return;
    }
    for (const { id, name } of hosts) {
      if (!get(computers$).has(id)) {
        const computer = createComputer(id, name, false, directory.signal);
        set(computers$, new Map(get(computers$)).set(id, computer));
        set(startComputer$, computer);
      }
    }
  },
);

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
      finish(directory.ready);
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
    for (const [id, computer] of next) {
      if (!changes.has(id) && computer.active) {
        changes.set(id, null);
      }
    }
  }
  for (const [id, name] of changes) {
    const previous = next.get(id);
    if (previous?.active && name !== null) {
      set(previous.rename$, name);
      continue;
    }
    if (previous) {
      set(retireComputer$, previous);
      next.delete(id);
    }
    if (name !== null) {
      const computer = createComputer(id, name, true, directory.signal);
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
    set(retireComputer$, computer);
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
  detach(
    (async () => {
      using _ready = {
        [Symbol.dispose]() {
          if (!signal.aborted) {
            finish(directory.ready);
          }
        },
      };
      await set(syncAgentHosts$, signal);
    })(),
    Reason.Daemon,
    "personal Agent hosts",
  );
});

export const setupLocalAgent$ = command(({ get, set }, signal: AbortSignal) => {
  const owner = get(authenticatedSessionKey$);
  if (!owner) {
    return;
  }
  const directory = {
    owner,
    signal,
    ready: createDeferredPromise<void>(signal),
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
      set(resetPairing$);
      set(selected$, null);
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

export const retryCatalog$ = command(
  async ({ get, set }, host: string, verify: boolean, signal: AbortSignal) => {
    if (verify && !(await set(reverify$, signal))) {
      return;
    }
    signal.throwIfAborted();
    const computer = get(computers$).get(host);
    const directory = get(directory$);
    if (computer && directory) {
      const retry = get(computer.retry$);
      if (!verify && retry) {
        await retry();
      } else {
        set(startComputer$, computer);
      }
    }
  },
);
export const closePairing$ = command(({ set }) => {
  set(resetPairing$);
});
export const pairCatalog$ = command(
  ({ set }, host: string, signal: AbortSignal) => {
    return set(openPairing$, host, set(resetPairing$, signal));
  },
);
const openPairing$ = command(
  async ({ get, set }, host: string, signal: AbortSignal) => {
    signal.addEventListener(
      "abort",
      () => {
        set(pairDialog$, null);
      },
      { once: true },
    );
    const owner = get(authenticatedSessionKey$);
    const computer = get(computers$).get(host);
    if (!computer || !owner) {
      return;
    }
    const item = get(computer.host$);
    const member = await get(pairingOwner$);
    signal.throwIfAborted();
    const code = await browserCode(member, item.id);
    signal.throwIfAborted();
    const pair = await pairing(member, item.id);
    signal.throwIfAborted();
    if (
      get(authenticatedSessionKey$) === owner &&
      get(computers$).get(host) === computer
    ) {
      set(pairDialog$, {
        host: item.id,
        name: item.name,
        code,
        paired: !!pair?.computer,
        signal,
      });
    }
  },
);
export const saveCatalogPair$ = command(
  async ({ get, set }, key: string, signal: AbortSignal) => {
    const item = get(pairDialog$);
    const owner = get(authenticatedSessionKey$);
    if (!item || !owner) {
      return;
    }
    const member = await get(pairingOwner$);
    signal.throwIfAborted();
    item.signal.throwIfAborted();
    if (item.paired) {
      await forgetCatalog(member, item.host);
    } else {
      await confirmComputer(member, item.host, key.trim());
    }
    signal.throwIfAborted();
    item.signal.throwIfAborted();
    set(resetPairing$);
    const computer = get(computers$).get(item.host);
    const directory = get(directory$);
    if (computer && directory) {
      set(startComputer$, computer);
    }
  },
);

function visibleRows(host: Host) {
  return typeof host.reading === "object"
    ? host.reading.sessions
    : host.renewing;
}
