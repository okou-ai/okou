import { command, computed, state } from "ccstate";
import { boolean, object, string, uuid } from "zod";
import { remoteDevicesContract } from "@okouai/api-contracts/client/remote-devices";
import { accept } from "../lib/accept.ts";
import { now } from "../lib/time.ts";
import {
  createAgentRef,
  resolveAgentRef,
  browserCode,
  confirmComputer,
  createCatalogReader,
  forgetCatalog,
  pairing,
  previousCatalog,
  type AgentSummary,
  type Reading,
} from "../lib/agent-catalog.ts";
import { apiClient$ } from "./api-client.ts";
import { resolveApiBase } from "./api-base.ts";
import { authenticatedSessionKey$ } from "./auth.ts";
import {
  remoteDeviceDirectory$,
  invalidateRemoteDeviceDirectory$,
} from "./remote-device-directory.ts";
import { onDomEventFn, resetSignal, setLoop, detach, Reason } from "./utils.ts";
import { reverify$ } from "./reverification.ts";
import {
  panelRouteParams$,
  updatePanelParams$,
  searchParams$,
} from "./route.ts";

type Host = {
  id: string;
  name: string;
  reading: Reading | "unpaired" | "verify";
  cached?: { at: number; sessions: readonly AgentSummary[] };
};
type HostRow = AgentSummary & {
  host: string;
  computer: string;
  key: string;
  cached?: boolean;
};
const store$ = state<{ owner: string; hosts: Host[] } | null>(null);
const resume$ = state<{ run: () => void } | null>(null);
const begin$ = resetSignal();
const packet = object({
  from: uuid(),
  online: boolean().optional(),
  box: string().max(65_536).optional(),
});
const priority = Object.freeze(["blocked", "error", "working", "done", "idle"]);
const lockedOrder$ = state<readonly string[]>([]);
const expanded$ = state(false);
const exploring$ = state(false);
const query$ = state("");
const selected$ = state<{
  ref: string;
  owner: string;
  host: string;
  name: string;
  permit: string;
  instanceId: string;
  endpoint: string;
} | null>(null);
const pairDialog$ = state<{
  host: string;
  name: string;
  code: string;
  paired: boolean;
} | null>(null);

export const currentCatalogTarget$ = computed((get) => {
  const params = get(panelRouteParams$);
  const page = get(searchParams$);
  const ref = params.get("pnl_agentRef") ?? page.get("agentRef");
  if (!ref) {
    return;
  }
  const selection = get(selected$);
  if (
    !selection ||
    selection.ref !== ref ||
    selection.owner !== get(authenticatedSessionKey$) ||
    selection.host !==
      (params.get("pnl_connectionId") ?? page.get("localAgent"))
  ) {
    return null;
  }
  return selection;
});
export const catalogPairDialog$ = computed((get) => {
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
    if (row.cached) {
      return priority.length + 1;
    }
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

export const homeCatalog$ = computed((get) => {
  const hosts = get(catalogComputers$);
  if (!hosts) {
    return;
  }
  const rows = hosts.flatMap((h) => {
    const live = typeof h.reading === "object" ? h.reading : undefined;
    const sessions = live?.sessions ?? h.cached?.sessions ?? [];
    return sessions.map((s) => {
      return {
        ...s,
        host: h.id,
        computer: h.name,
        key: h.id + "/" + s.instanceId,
        cached: !live,
      };
    });
  });
  if (!rows.length) {
    return;
  }
  const liveRows = rows.filter((row) => {
    return !row.cached;
  });
  const pending = liveRows.filter((row) => {
    return row.state === "blocked" || row.state === "error";
  }).length;
  const query = get(query$);
  const search = query.trim().toLowerCase();
  const sorted = rankSessions(rows, get(lockedOrder$));
  const expanded = get(expanded$);
  const idle =
    liveRows.length === rows.length &&
    rows.every((row) => {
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
    total: liveRows.length,
    pending,
    idle,
    expanded,
    query,
    exploring: get(exploring$),
  };
});

export const openCatalogSession$ = command(
  async ({ get, set }, row: HostRow, signal: AbortSignal) => {
    const identity = get(authenticatedSessionKey$);
    if (!identity || row.cached) {
      return;
    }
    const ref = await createAgentRef(identity, row.host, row.instanceId);
    signal.throwIfAborted();
    if (!ref) {
      return;
    }
    const store = get(store$);
    const source = store?.hosts.find((h) => {
      return h.id === row.host;
    })?.reading;
    if (
      !store ||
      store.owner !== get(authenticatedSessionKey$) ||
      typeof source !== "object" ||
      !source.sessions.some((s) => {
        return s.instanceId === row.instanceId && s.name === row.name;
      })
    ) {
      return;
    }

    set(selected$, {
      ref,
      owner: store.owner,
      host: row.host,
      instanceId: row.instanceId,
      name: row.name,
      endpoint: source.endpoint,
      permit: source.permit,
    });
    set(
      updatePanelParams$,
      new URLSearchParams({
        pnl_type: "agent",
        pnl_connectionId: row.host,
        pnl_agentRef: ref,
      }),
    );
  },
);

type Handoff = { host: string; ref: string; open: () => void };
const handoff$ = state<Handoff | null>(null);
const readCatalog$ = command(async ({ get, set }, signal: AbortSignal) => {
  const owner = get(authenticatedSessionKey$);
  if (!owner || document.hidden) {
    return;
  }
  const devices = await get(remoteDeviceDirectory$);
  signal.throwIfAborted();
  const eligible = devices
    .filter((d) => {
      return !d.sharedWithMe;
    })
    .flatMap((d) => {
      return d.connections
        .filter((c) => {
          return (
            c.supportsTerminal && c.supportsAgent && c.supportsAgentCatalog
          );
        })
        .map((c) => {
          return {
            id: c.id,
            name: d.connections.length > 1 ? c.displayName : d.displayName,
          };
        });
    });
  const transfer = get(handoff$);
  if (!eligible.length) {
    set(store$, null);
    transfer?.open();
    return;
  }
  const instance = transfer
    ? await resolveAgentRef(owner, transfer.host, transfer.ref)
    : undefined;
  signal.throwIfAborted();
  if (
    transfer &&
    (!instance ||
      !eligible.some((h) => {
        return h.id === transfer.host;
      }))
  ) {
    transfer.open();
    return;
  }
  const { hosts, pairs } = await prepareHosts(
    owner,
    eligible,
    transfer,
    signal,
  );
  signal.throwIfAborted();
  set(store$, { owner, hosts });
  if (!pairs.size) {
    transfer?.open();
    return;
  }
  const response = await accept(
    get(apiClient$)(remoteDevicesContract).agentCatalog({
      body: { connections: [...pairs.keys()] },
      fetchOptions: { signal },
    }),
    [200, 400, 401, 403, 404, 503],
    signal,
    { showErrorToast: false },
  );
  signal.throwIfAborted();
  const publish = set(catalogPublisher$, owner, transfer, instance, signal);
  if (response.status !== 200) {
    for (const id of pairs.keys()) {
      publish(id, response.status === 403 ? "verify" : "failed");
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
      publish(id, "failed");
      await forgetCatalog(owner, id);
      signal.throwIfAborted();
      continue;
    }
    const cached = await previousCatalog(owner, id, pair);
    signal.throwIfAborted();
    publish(id, "loading", cached);
    readers.set(id, await createCatalogReader(owner, id, pair, signal));
    last.set(id, now());
  }
  signal.throwIfAborted();
  if (!readers.size) {
    return;
  }
  await watchCatalog(
    {
      url,
      key,
      readers,
      last,
      missed,
      publish,
      renew: () => {
        return set(resumeCatalog$);
      },
    },
    signal,
  );
});

type Reader = Awaited<ReturnType<typeof createCatalogReader>>;
async function watchCatalog(
  {
    url,
    key,
    readers,
    last,
    missed,
    publish,
    renew,
  }: {
    url: string;
    key: string;
    readers: Map<string, Reader>;
    last: Map<string, number>;
    missed: Set<string>;
    publish: (id: string, reading: Host["reading"]) => void;
    renew: () => void;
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
  const events = new ReadableStream<string>({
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
        if (signal.aborted) {
          return;
        }
        if (event.code === 4001) {
          renew();
          return;
        }
        for (const id of readers.keys()) {
          publish(id, "failed");
        }
      });
    },
  });
  setLoop(
    () => {
      for (const [id, at] of last) {
        if (now() - at > 60_000) {
          last.delete(id);
          publish(id, "failed");
        }
      }
      return false;
    },
    5000,
    signal,
    { testIntervalMs: 5000 },
  );
  const stream = events.getReader();
  for (;;) {
    const result = await stream.read();
    signal.throwIfAborted();
    if (result.done || socket.readyState !== WebSocket.OPEN) {
      return;
    }
    const { from, box, online } = packet.parse(JSON.parse(result.value));
    const reader = readers.get(from);
    if (!reader) {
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
        publish(from, "failed");
        continue;
      }
      if (box) {
        publish(from, "loading");
        missed.add(from);
      }
      const request = await reader.subscribe();
      signal.throwIfAborted();
      if (socket.readyState === WebSocket.OPEN) {
        socket.send(JSON.stringify({ to: from, box: request }));
      }
      last.set(from, now());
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

export const setupAgentCatalog$ = command(
  ({ set }, signal: AbortSignal, transfer?: Handoff) => {
    set(handoff$, transfer ?? null);
    set(resume$, {
      run() {
        if (signal.aborted) {
          return;
        }
        const active = set(begin$, signal);
        set(store$, null);
        if (!document.hidden) {
          detach(set(readCatalog$, active), Reason.Daemon);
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
        set(handoff$, null);
        set(resume$, null);
        set(store$, null);
        set(pairDialog$, null);
        set(selected$, null);
        set(query$, "");
      },
      { once: true },
    );
    set(resumeCatalog$);
  },
);
export const retryCatalog$ = command(
  async ({ get, set }, verify: boolean, signal: AbortSignal) => {
    if (!get(resume$) || (verify && !(await set(reverify$, signal)))) {
      return;
    }
    signal.throwIfAborted();
    set(invalidateRemoteDeviceDirectory$);
    set(resumeCatalog$);
  },
);
export const pairCatalog$ = command(
  async ({ get, set }, host: string | undefined, signal: AbortSignal) => {
    set(pairDialog$, null);
    const owner = get(authenticatedSessionKey$);
    const item = get(store$)?.hosts.find((h) => {
      return h.id === host;
    });
    if (!item || !owner) {
      return;
    }
    const code = await browserCode(owner, item.id);
    signal.throwIfAborted();
    const pair = await pairing(owner, item.id);
    signal.throwIfAborted();
    if (get(authenticatedSessionKey$) === owner && get(resume$)) {
      set(pairDialog$, {
        host: item.id,
        name: item.name,
        code,
        paired: !!pair?.computer,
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
    if (item.paired) {
      await forgetCatalog(owner, item.host);
    } else {
      await confirmComputer(owner, item.host, key.trim());
    }
    signal.throwIfAborted();
    set(pairDialog$, null);
    set(resumeCatalog$);
  },
);

const catalogPublisher$ = command(
  (
    { get, set },
    owner: string,
    transfer: Handoff | null,
    instance: string | undefined,
    signal: AbortSignal,
  ) => {
    const publish = (
      id: string,
      reading: Host["reading"],
      cached?: Host["cached"],
    ) => {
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
      if (
        transfer &&
        get(handoff$) === transfer &&
        id === transfer.host &&
        reading !== "loading"
      ) {
        const row =
          typeof reading === "object"
            ? reading.sessions.find((s) => {
                return s.instanceId === instance;
              })
            : undefined;
        if (row && typeof reading === "object") {
          set(selected$, {
            owner,
            host: id,
            name: row.name,
            instanceId: row.instanceId,
            ref: transfer.ref,
            endpoint: reading.endpoint,
            permit: reading.permit,
          });
        }
        transfer.open();
      }
      set(store$, (previous) => {
        return (
          previous && {
            owner,
            hosts: previous.hosts.map((h) => {
              return h.id === id ? { id, name: h.name, reading, cached } : h;
            }),
          }
        );
      });
    };
    return publish;
  },
);

async function prepareHosts(
  owner: string,
  eligible: Pick<Host, "name" | "id">[],
  transfer: Handoff | null,
  signal: AbortSignal,
) {
  const hosts: Host[] = [];
  const pairs = new Map<
    string,
    NonNullable<Awaited<ReturnType<typeof pairing>>>
  >();
  for (const host of eligible) {
    if (transfer && host.id !== transfer.host) {
      continue;
    }
    const pair = await pairing(owner, host.id);
    signal.throwIfAborted();
    if (pair?.computer) {
      pairs.set(host.id, pair);
    }
    hosts.push({ ...host, reading: pair?.computer ? "loading" : "unpaired" });
  }
  return { hosts, pairs };
}
