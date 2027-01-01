import type { SyncFrontierStream } from "@okouai/api-contracts/contracts/sync-frontier";
import { panelRouter, syncRoutePanel$ } from "./route.ts";
import { onExpiry } from "./wait-until-expiry.ts";
import { now } from "../lib/time.ts";
import { remoteDevicesContract } from "@okouai/api-contracts/client/remote-devices";
import { command, computed, state, type Command } from "ccstate";
import { remoteDeviceSyncContract } from "@okouai/api-contracts/client/remote-device-sync";
import type { RemoteDevicePage } from "@okouai/api-contracts/contracts/remote-device-sync";
import type { RemoteDirectoryDevice } from "@okouai/api-contracts/contracts/remote-devices";
import { readDirectoryItem } from "@okouai/api-contracts/validators/remote-device-approval";
import { accept } from "../lib/accept.ts";
import { apiClient$ } from "./api-client.ts";
import { authenticatedSessionKey$, clerk$ } from "./auth.ts";
import {
  computerCache,
  type ComputerSnapshot,
} from "./external/owned-computers-idb.ts";
import {
  createDeferredPromise,
  type DeferredPromise,
  detach,
  onDomEventFn,
  Reason,
  resetSignal,
  throwIfAbort,
} from "./utils.ts";

interface Owner {
  userId: string;
  orgId: string;
  key: string;
  cache?: Awaited<ReturnType<typeof computerCache>>;
  snapshot: ComputerSnapshot | undefined;
  signal: AbortSignal;
  pendingInitial?: DeferredPromise<RemoteDirectoryDevice[]>;
}

function resolvePendingComputers(
  owner: Owner,
  value: RemoteDirectoryDevice[] | Promise<RemoteDirectoryDevice[]>,
): void {
  if (owner.pendingInitial && !owner.pendingInitial.settled()) {
    owner.pendingInitial.resolve(value);
  }
}

function rejectPendingComputers(owner: Owner, error: unknown): void {
  if (owner.pendingInitial && !owner.pendingInitial.settled()) {
    owner.pendingInitial.reject(error);
  }
}

type OwnedComputersListener = Command<
  void,
  [readonly RemoteDirectoryDevice[], AbortSignal]
>;
interface OwnedComputersListenerEntry {
  readonly listener: OwnedComputersListener;
  readonly signal: AbortSignal;
}
const ownedListeners$ = state<ReadonlySet<OwnedComputersListenerEntry>>(
  new Set(),
);
const latestOwned$ = state<{
  readonly key: string;
  readonly devices: readonly RemoteDirectoryDevice[];
} | null>(null);

export const registerOwnedComputersListener$ = command(
  ({ get, set }, listener: OwnedComputersListener, signal: AbortSignal) => {
    if (signal.aborted) {
      return;
    }
    const entry: OwnedComputersListenerEntry = { listener, signal };
    const next = new Set(get(ownedListeners$));
    next.add(entry);
    set(ownedListeners$, next);
    signal.addEventListener(
      "abort",
      () => {
        const remaining = new Set(get(ownedListeners$));
        if (remaining.delete(entry)) {
          set(ownedListeners$, remaining);
        }
      },
      { once: true },
    );
    const latest = get(latestOwned$);
    if (latest && latest.key === get(authenticatedSessionKey$)) {
      set(listener, latest.devices, signal);
    }
  },
);

const notifyOwnedComputers$ = command(
  ({ get, set }, key: string, devices: readonly RemoteDirectoryDevice[]) => {
    set(latestOwned$, { key, devices });
    for (const entry of get(ownedListeners$)) {
      if (!entry.signal.aborted) {
        set(entry.listener, devices, entry.signal);
      }
    }
  },
);

function replay(
  owner: Owner,
  previous: ComputerSnapshot | undefined,
  page: RemoteDevicePage,
) {
  if (
    page.userId !== owner.userId ||
    page.orgId !== owner.orgId ||
    !Number.isSafeInteger(page.throughSeq) ||
    page.throughSeq < 0 ||
    (page.reset && page.more) ||
    (!page.reset &&
      (!previous ||
        page.throughSeq < previous.throughSeq ||
        (page.throughSeq === previous.throughSeq &&
          (page.more || page.upserts.length || page.deletes.length))))
  ) {
    throw new Error("Invalid personal computer directory page");
  }
  const rows = new Map(
    (page.reset ? [] : (previous?.rows ?? [])).map((row) => {
      return [row.id, row];
    }),
  );
  for (const id of page.deletes) {
    rows.delete(id);
  }
  for (const row of page.upserts) {
    rows.set(row.id, row);
  }
  return { throughSeq: page.throughSeq, rows: [...rows.values()] };
}

function joinOwnedComputers(
  snapshot: ComputerSnapshot | undefined,
  live: NonNullable<RemoteDevicePage["live"]>,
): RemoteDirectoryDevice[] {
  const access = new Map(
    live.owned.map((device) => {
      return [device.id, device];
    }),
  );
  const devices = (snapshot?.rows ?? []).flatMap(
    ({ id, displayName, sharing }) => {
      const device = access.get(id);
      if (!device) {
        return [];
      }
      return [
        readDirectoryItem({
          ...device,
          displayName,
          sharing: device.sharing ?? sharing,
          connections: device.connections.map((connection) => {
            return { ...connection, displayName };
          }),
        }),
      ];
    },
  );
  return devices.sort((a, b) => {
    return (
      a.displayName.localeCompare(b.displayName) || a.id.localeCompare(b.id)
    );
  });
}

const read$ = state<{
  key: string;
  result: Promise<RemoteDirectoryDevice[]>;
} | null>(null);
export const syncedComputers$ = computed((get) => {
  return get(read$);
});
const current$ = state<Owner | null>(null);
const active$ = computed((get) => {
  const owner = get(current$);
  return owner?.key === get(authenticatedSessionKey$) ? owner : null;
});
export const savedComputers$ = computed((get) => {
  return get(active$)?.snapshot?.rows ?? [];
});
const reset$ = resetSignal();
const supersede$ = resetSignal();

export const retireComputers$ = command(({ get, set }) => {
  const owner = get(current$);
  set(current$, null);
  set(read$, null);
  set(latestOwned$, null);
  if (owner?.cache) {
    detach(owner.cache.retire(), Reason.Daemon, "clear saved computers");
  }
  set(reset$);
});

const openOwnerCache$ = command(async ({ get, set }, signal: AbortSignal) => {
  let owner = get(active$);
  if (!owner) {
    return null;
  }
  const parent = owner.signal;
  const cache =
    owner.cache ??
    (await computerCache(JSON.stringify([owner.userId, owner.orgId]), parent));
  if (!owner.cache && signal.aborted) {
    cache.close();
  }
  signal.throwIfAborted();
  if (!owner.cache) {
    parent.addEventListener(
      "abort",
      onDomEventFn(() => {
        return cache.close();
      }),
      { once: true },
    );
    owner = { ...owner, cache };
    set(current$, owner);
  }
  if (!owner.snapshot) {
    const snapshot = await cache.read();
    signal.throwIfAborted();
    if (get(active$) !== owner) {
      return null;
    }
    owner = { ...owner, snapshot };
    set(current$, owner);
  }
  return { owner, cache };
});

const refresh$ = command(async ({ get, set }, signal: AbortSignal) => {
  const ready = await set(openOwnerCache$, signal);
  if (!ready) {
    return [];
  }
  const { owner, cache } = ready;
  const client = get(apiClient$)(remoteDeviceSyncContract);
  let checkpoint = owner.snapshot;
  let liveParam: "owned" | "1" = "owned";
  for (;;) {
    const response = await accept(
      client.read({
        query: { since: checkpoint?.throughSeq, live: liveParam },
        fetchOptions: { signal },
      }),
      liveParam === "owned" ? [200, 400, 401, 403, 404] : [200, 401, 403, 404],
      signal,
      { showErrorToast: false },
    );
    signal.throwIfAborted();
    if (get(active$) !== owner) {
      return [];
    }
    // Rollout fallback (surface: new web/app -> old API): older API versions
    // validate live as /^1$/ and return 400 for live=owned. Remove once older
    // API builds are excluded from rollback.
    if (response.status === 400 && liveParam === "owned") {
      liveParam = "1";
      continue;
    }
    if (response.status !== 200) {
      set(current$, { ...owner, snapshot: undefined });
      await cache.retire();
      signal.throwIfAborted();
      // A rolled-back API can return 404 for sync while still serving the directory.
      return response.status === 404 ? undefined : [];
    }
    const page = response.body;
    checkpoint = replay(owner, checkpoint, page);
    if (page.more) {
      continue;
    }
    // A grant, connection or share may change without a personal event.
    let snapshot = owner.snapshot;
    if (page.reset || checkpoint.throughSeq !== snapshot?.throughSeq) {
      snapshot = await cache.commit(snapshot, checkpoint);
      signal.throwIfAborted();
      if (get(active$) !== owner) {
        return [];
      }
      set(current$, { ...owner, snapshot });
    }
    return page.live ? joinOwnedComputers(snapshot, page.live) : undefined;
  }
});

// A computer's availability and permissions can change without a URL edit.
const refreshNode$ = command(({ get, set }) => {
  if (get(panelRouter.type$) === "node" && get(panelRouter.session$)) {
    set(syncRoutePanel$);
  }
});

function accessDeadlines(devices: readonly RemoteDirectoryDevice[]) {
  const deadlines: number[] = [];
  for (const device of devices) {
    if (device.accessExpiresAt) {
      deadlines.push(Date.parse(device.accessExpiresAt));
    }
    for (const service of device.services ?? []) {
      if (service.expiresAt) {
        deadlines.push(Date.parse(service.expiresAt));
      }
    }
  }
  return deadlines.sort((a, b) => {
    return a - b;
  });
}

const replaceDeadline$ = resetSignal();
const expiredAt$ = state(0);
export const accessExpiry$ = computed((get) => {
  return get(expiredAt$);
});

// Keep the previous deadlines until a fresh directory has actually arrived.
// Reading the directory and crossing a deadline never schedule a list request.
const scheduleAccessExpiry$ = command(
  ({ set }, devices: readonly RemoteDirectoryDevice[], parent: AbortSignal) => {
    const signal = set(replaceDeadline$, parent);
    const deadlines = accessDeadlines(devices);
    function scheduleNext() {
      const time = now();
      const next = deadlines.find((at) => {
        return at > time;
      });
      if (next !== undefined) {
        onExpiry(
          next,
          () => {
            set(expiredAt$, next);
            set(refreshNode$);
            scheduleNext();
          },
          signal,
        );
      }
    }
    scheduleNext();
  },
);

const readDirectory$ = command(async ({ get, set }, parent: AbortSignal) => {
  const signal = set(supersede$, parent);
  let devices = await set(refresh$, signal);
  signal.throwIfAborted();
  if (!devices) {
    // API 3.142.0 can gate sync (404). Pre-live pages also need current grants.
    const { body } = await accept(
      get(apiClient$)(remoteDevicesContract).list({ fetchOptions: { signal } }),
      [200],
      signal,
    );
    signal.throwIfAborted();
    devices = body.devices
      .filter((device) => {
        return !device.sharedWithMe;
      })
      .map(readDirectoryItem);
  }
  set(scheduleAccessExpiry$, devices, parent);
  const owner = get(active$);
  if (owner) {
    set(notifyOwnedComputers$, owner.key, devices);
  }
  return devices;
});

// All consumers share this read from cache restoration to the final live page.
export const syncComputers$ = command(({ get, set }) => {
  const owner = get(active$);
  if (owner) {
    const result = set(readDirectory$, owner.signal);
    set(read$, { key: owner.key, result });
    resolvePendingComputers(owner, result);
    set(refreshNode$);
    detach(result, Reason.Daemon, "sync personal computers");
  }
});

export const failComputersInitialRead$ = command(({ get }, error: unknown) => {
  const owner = get(active$);
  if (owner) {
    rejectPendingComputers(owner, error);
  }
});

export const openComputers$ = command(
  async (
    { get, set },
    root: AbortSignal,
  ): Promise<{ readonly devices?: number }> => {
    const existing = get(active$);
    if (existing) {
      if (!existing.snapshot) {
        await set(openOwnerCache$, existing.signal);
      }
      return { devices: get(active$)?.snapshot?.throughSeq };
    }
    const signal = set(reset$, root);
    const key = get(authenticatedSessionKey$);
    if (!key) {
      return {};
    }
    const pendingInitial = createDeferredPromise<RemoteDirectoryDevice[]>(
      { rejection: "owner" },
      signal,
    );
    set(read$, { key, result: pendingInitial.promise });
    const clerk = await get(clerk$);
    signal.throwIfAborted();
    if (
      !clerk.organization ||
      !clerk.user ||
      key !== get(authenticatedSessionKey$)
    ) {
      if (!pendingInitial.settled()) {
        pendingInitial.resolve([]);
      }
      if (get(read$)?.result === pendingInitial.promise) {
        set(read$, null);
      }
      return {};
    }
    const owner: Owner = {
      key,
      orgId: clerk.organization.id,
      userId: clerk.user.id,
      signal,
      snapshot: undefined,
      pendingInitial,
    };
    set(current$, owner);
    // eslint-disable-next-line no-restricted-syntax -- settle pendingInitial before rethrowing cache failure
    try {
      await set(openOwnerCache$, signal);
    } catch (error) {
      throwIfAbort(error);
      rejectPendingComputers(owner, error);
      throw error;
    }
    signal.throwIfAborted();
    return { devices: get(active$)?.snapshot?.throughSeq };
  },
);

export const applyComputersFrontier$ = command(
  ({ get, set }, frontier: SyncFrontierStream) => {
    const owner = get(active$);
    if (!owner) {
      return;
    }
    if (
      frontier.action === "upToDate" &&
      owner.snapshot !== undefined &&
      owner.snapshot.rows.length === 0
    ) {
      resolvePendingComputers(owner, []);
      set(read$, { key: owner.key, result: Promise.resolve([]) });
      set(notifyOwnedComputers$, owner.key, []);
      return;
    }
    set(syncComputers$);
  },
);
