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
import { remoteDeviceDirectory$ } from "./remote-device-directory.ts";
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
  reading: Reading | "unpaired" | "verify";
  renewing?: readonly AgentSummary[];
};
type HostRow = AgentSummary & {
  host: string;
  computer: string;
  key: string;
  renewing?: boolean;
};
const store$ = state<{ owner: string; hosts: Host[] } | null>(null);
// On a direct link the panel can open before the first encrypted snapshot.
// Only the requested computer can unblock it. Other hosts load independently.
type Handoff = { host: string; ready: DeferredPromise<void> };
const resume$ = state<{ run: () => void; handoff?: Handoff } | null>(null);
const begin$ = resetSignal();
const resetPairing$ = resetSignal();
const retryReader$ = state<((host: string) => Promise<boolean>) | null>(null);

// The durable pairing belongs to this browser and workspace member. Live
// subscriptions and permits still belong to exactly one login session.
const pairingOwner$ = computed(async (get) => {
  const { orgId, userId } = await get(authenticatedIdentity$);
  return JSON.stringify([orgId, userId]);
});

const requested$ = state<{ session: string; connections: string[] } | null>(
  null,
);
export const catalogLease$ = computed(async (get) => {
  const request = get(requested$);
  if (
    !request?.connections.length ||
    request.session !== get(authenticatedSessionKey$)
  ) {
    return;
  }
  return await accept(
    get(apiClient$)(remoteDevicesContract).agentCatalog({
      body: { connections: request.connections },
    }),
    [200, 403],
  );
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
    const handoff = get(resume$)?.handoff;
    if (handoff?.host === host && !handoff.ready.settled()) {
      await handoff.ready.promise;
      signal.throwIfAborted();
      if (
        get(authenticatedSessionKey$) !== owner ||
        get(requestedTarget$)?.instanceId !== request.instanceId ||
        get(requestedTarget$)?.host !== host
      ) {
        return null;
      }
    }
    const reading = get(catalogComputers$)?.find((h) => {
      return h.id === host;
    })?.reading;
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
  const store = get(store$);
  if (store && store.owner === get(authenticatedSessionKey$)) {
    return store.hosts;
  }
  return undefined;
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

export const homeCatalog$ = computed(async (get) => {
  const hosts = get(catalogComputers$);
  if (!hosts) {
    return;
  }
  const rows = hosts.flatMap(catalogRows);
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
  await get(catalogLease$);
  const idle = rows.every((row) => {
    return row.state === "idle";
  });
  const filtered = expanded
    ? sorted.filter((row) => {
        return [
          row.name,
          row.computer,
          row.folderLabel,
          row.agent === "claude" ? "Claude Code" : row.agent,
        ].some((value) => {
          return value.toLowerCase().includes(search);
        });
      })
    : sorted.slice(0, 4);
  return {
    showComputer: hosts.length > 1,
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

function finishHandoff(handoff?: Handoff) {
  if (handoff && !handoff.ready.settled()) {
    handoff.ready.resolve();
  }
}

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

const readCatalog$ = command(
  async ({ get, set }, onlyHost: string | undefined, signal: AbortSignal) => {
    const handoff = get(resume$)?.handoff;
    // Admission can fail or the stream can close before its first snapshot.
    using _initial = {
      [Symbol.dispose]() {
        if (!signal.aborted) {
          finishHandoff(handoff);
        }
      },
    };
    const owner = get(authenticatedSessionKey$);
    if (!owner || document.hidden) {
      return;
    }
    const devices = await get(remoteDeviceDirectory$);
    signal.throwIfAborted();
    const eligible = devices.flatMap(catalogHosts).filter((host) => {
      return !onlyHost || host.id === onlyHost;
    });
    if (!eligible.length) {
      set(requested$, null);
      set(store$, null);
      return;
    }
    const member = await get(pairingOwner$);
    signal.throwIfAborted();
    const { hosts, pairs } = await prepareHosts(
      member,
      eligible,
      get(catalogComputers$),
      signal,
    );
    signal.throwIfAborted();
    if (owner !== get(authenticatedSessionKey$)) {
      return;
    }
    set(requested$, { session: owner, connections: [...pairs.keys()] });
    set(store$, { owner, hosts });
    if (handoff && !pairs.has(handoff.host)) {
      finishHandoff(handoff);
    }
    const response = await get(catalogLease$);
    signal.throwIfAborted();
    if (!response) {
      return;
    }
    const publish = set(catalogPublisher$, owner, handoff, signal);
    if (response.status === 403) {
      for (const id of pairs.keys()) {
        publish(id, "verify");
      }
      return;
    }
    const { url: relay, key, connections } = response.body;
    const api = new URL(resolveApiBase(), location.href);
    // The API may sit behind a preview gateway. Send the admission only to
    // our configured API origin and never to an arbitrary host in a reply.
    const address = new URL(relay);
    if (
      !/^\/api\/remote-devices\/agent-catalog\/live\/[0-9a-f]{64}$/u.test(
        address.pathname,
      ) ||
      address.protocol !== "wss:"
    ) {
      throw new Error("Unexpected catalog address");
    }
    api.protocol = "wss:";
    api.pathname = address.pathname;
    const url = api.href;
    const readers = new Map<
      string,
      Awaited<ReturnType<typeof createCatalogReader>>
    >();
    const last = new Map<string, number>();
    const missed = new Set<string>();
    for (const [id, pair] of pairs) {
      if (!connections.includes(id)) {
        publish(id, "disconnected");
        continue;
      }
      readers.set(id, await createCatalogReader(id, pair, signal));
      last.set(id, now());
    }
    signal.throwIfAborted();
    if (!readers.size) {
      return;
    }
    // A closed or failed stream must retire its health check even when the
    // page stays visible. A renewal already owns a different signal.
    const finish = (code?: number) => {
      if (signal.aborted) {
        return;
      }
      if (code === 4001) {
        set(resumeCatalog$);
        return;
      }
      for (const id of readers.keys()) {
        publish(id, "disconnected");
      }
      set(retryReader$, null);
      set(begin$);
    };
    using _connection = { [Symbol.dispose]: finish };
    await watchCatalog(
      {
        url,
        key,
        readers,
        last,
        missed,
        publish,
        registerRetry: (retry) => {
          set(retryReader$, () => {
            return retry;
          });
        },
        close: finish,
      },
      signal,
    );
  },
);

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
    url,
    key,
    readers,
    last,
    missed,
    publish,
    registerRetry,
    close,
  }: {
    url: string;
    key: string;
    readers: Map<string, Reader>;
    last: Map<string, number>;
    missed: Set<string>;
    publish: (id: string, reading: Host["reading"]) => void;
    registerRetry: (retry: (host: string) => Promise<boolean>) => void;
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
  const subscribe = async (id: string, reader: Reader) => {
    const request = await reader.subscribe();
    signal.throwIfAborted();
    if (socket.readyState === WebSocket.OPEN) {
      socket.send(JSON.stringify({ to: id, box: request }));
      last.set(id, now());
    }
  };
  registerRetry(async (id) => {
    const reader = readers.get(id);
    if (!reader || socket.readyState !== WebSocket.OPEN || signal.aborted) {
      return false;
    }
    missed.delete(id);
    publish(id, "subscribing");
    await subscribe(id, reader);
    return true;
  });
  setLoop(
    () => {
      for (const [id, at] of last) {
        if (now() - at > 60_000) {
          last.delete(id);
          publish(id, "disconnected");
        }
      }
      return false;
    },
    5000,
    signal,
    { testIntervalMs: 0 },
  );
  // The socket's close event owns closing the stream, including on early exit.
  for await (const value of events.values({ preventCancel: true })) {
    signal.throwIfAborted();
    if (socket.readyState !== WebSocket.OPEN) {
      // Let the close event distinguish a lease renewal from a disconnect.
      continue;
    }
    const { from, box, online, renewing } = packet.parse(JSON.parse(value));
    const reader = readers.get(from);
    if (!reader) {
      continue;
    }
    if (renewing) {
      last.set(from, now());
      publish(from, "subscribing");
      continue;
    }
    if (online === false) {
      last.delete(from);
      publish(from, "offline");
      continue;
    }
    const data = box ? await reader.receive(box) : "gap";
    signal.throwIfAborted();
    if (data === "gap") {
      if (box && missed.has(from)) {
        publish(from, "disconnected");
        continue;
      }
      if (box) {
        publish(from, "subscribing");
        missed.add(from);
      }
      await subscribe(from, reader);
    } else if (data && socket.readyState === WebSocket.OPEN) {
      missed.delete(from);
      last.set(from, now());
      publish(from, data);
    }
  }
}

const resumeCatalog$ = command(({ get }) => {
  return get(resume$)?.run();
});

// Devices can gain a computer after the initial directory read.
export const ensureCatalogHosts$ = command(
  ({ get, set }, hosts: readonly Pick<Host, "id">[]) => {
    const known = get(catalogComputers$);
    for (const host of hosts) {
      if (
        !known?.some((computer) => {
          return computer.id === host.id;
        })
      ) {
        set(resumeCatalog$);
        return;
      }
    }
  },
);

export const setupAgentCatalog$ = command(
  ({ get, set }, signal: AbortSignal, onlyHost?: string) => {
    const host = get(requestedTarget$)?.host;
    const handoff = host
      ? { host, ready: createDeferredPromise<void>(signal) }
      : undefined;
    set(resume$, {
      handoff,
      run() {
        if (signal.aborted) {
          return;
        }
        const active = set(begin$, signal);
        set(retryReader$, null);
        if (!document.hidden) {
          detach(set(readCatalog$, onlyHost, active), Reason.Daemon);
        }
      },
    });
    set(expanded$, false);
    set(query$, "");
    set(exploring$, false);
    set(lockedOrder$, []);
    document.addEventListener(
      "visibilitychange",
      onDomEventFn(() => {
        return set(resumeCatalog$);
      }),
      { signal },
    );
    signal.addEventListener(
      "abort",
      () => {
        set(resume$, null);
        set(store$, null);
        set(requested$, null);
        set(retryReader$, null);
        set(resetPairing$);
        set(selected$, null);
        set(query$, "");
      },
      { once: true },
    );
    set(resumeCatalog$);
  },
);
export const retryCatalog$ = command(
  async ({ get, set }, host: string, verify: boolean, signal: AbortSignal) => {
    if (!get(resume$) || (verify && !(await set(reverify$, signal)))) {
      return;
    }
    signal.throwIfAborted();
    if (!verify && (await get(retryReader$)?.(host))) {
      return;
    }
    signal.throwIfAborted();
    // No live shared transport (or the grant needs reverification).
    // Renew the lease, without invalidating the Devices list.
    set(resumeCatalog$);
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
    const item = get(store$)?.hosts.find((h) => {
      return h.id === host;
    });
    if (!item || !owner) {
      return;
    }
    const member = await get(pairingOwner$);
    signal.throwIfAborted();
    const code = await browserCode(member, item.id);
    signal.throwIfAborted();
    const pair = await pairing(member, item.id);
    signal.throwIfAborted();
    if (get(authenticatedSessionKey$) === owner && get(resume$)) {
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
    set(resumeCatalog$);
  },
);

const catalogPublisher$ = command(
  (
    { get, set },
    owner: string,
    handoff: Handoff | undefined,
    signal: AbortSignal,
  ) => {
    const publish = (id: string, reading: Host["reading"]) => {
      if (signal.aborted || get(authenticatedSessionKey$) !== owner) {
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
      set(store$, (previous) => {
        return (
          previous && {
            owner,
            hosts: previous.hosts.map((h) => {
              if (h.id !== id) {
                return h;
              }
              return {
                id,
                name: h.name,
                reading,
                renewing:
                  reading === "subscribing" ? visibleRows(h) : undefined,
              };
            }),
          }
        );
      });
      if (handoff?.host === id && reading !== "subscribing") {
        finishHandoff(handoff);
      }
    };
    return publish;
  },
);

function visibleRows(host: Host) {
  return typeof host.reading === "object"
    ? host.reading.sessions
    : host.renewing;
}

async function prepareHosts(
  owner: string,
  eligible: Pick<Host, "name" | "id">[],
  previous: Host[] | undefined,
  signal: AbortSignal,
) {
  const hosts: Host[] = [];
  const pairs = new Map<
    string,
    NonNullable<Awaited<ReturnType<typeof pairing>>> & { computer: string }
  >();
  for (const host of eligible) {
    const pair = await pairing(owner, host.id);
    signal.throwIfAborted();
    if (pair?.computer) {
      pairs.set(host.id, { ...pair, computer: pair.computer });
    }
    const last = previous?.find((h) => {
      return h.id === host.id;
    });
    hosts.push({
      ...host,
      reading: pair?.computer ? "subscribing" : "unpaired",
      renewing: pair?.computer && last ? visibleRows(last) : undefined,
    });
  }
  return { hosts, pairs };
}
