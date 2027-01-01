import { panelRouter, syncRoutePanel$ } from "./route.ts";
import { onExpiry } from "./wait-until-expiry.ts";
import { now } from "../lib/time.ts";
import { remoteDevicesContract } from "@okouai/api-contracts/client/remote-devices";
import { command, computed, state } from "ccstate";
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
  clearComputerPresence$,
  reconcileComputerPresence$,
  resumeComputerPresence$,
  suspendComputerPresence$,
} from "./computer-presence.ts";
import { detach, onDomEventFn, Reason, resetSignal } from "./utils.ts";

interface Owner {
  userId: string;
  orgId: string;
  key: string;
  cache?: Awaited<ReturnType<typeof computerCache>>;
  snapshot: ComputerSnapshot | undefined;
  signal: AbortSignal;
}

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

function joinComputers(
  snapshot: ComputerSnapshot | undefined,
  live: NonNullable<RemoteDevicePage["live"]>,
): RemoteDirectoryDevice[] {
  const access = new Map(
    live.owned.map((device) => {
      return [device.id, device];
    }),
  );
  const devices = (snapshot?.rows ?? []).flatMap(({ id, displayName }) => {
    const device = access.get(id);
    if (!device) {
      return [];
    }
    return [
      readDirectoryItem({
        ...device,
        displayName,
        connections: device.connections.map((connection) => {
          return { ...connection, displayName };
        }),
      }),
    ];
  });
  // Mention limits apply to the combined directory, in name order.
  return [...devices, ...live.shared.map(readDirectoryItem)].sort((a, b) => {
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
  set(clearComputerPresence$);
  if (owner?.cache) {
    detach(owner.cache.retire(), Reason.Daemon, "clear saved computers");
  }
  set(reset$);
});

const refresh$ = command(async ({ get, set }, signal: AbortSignal) => {
  let owner = get(active$);
  if (!owner) {
    return [];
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
      return [];
    }
    owner = { ...owner, snapshot };
    set(current$, owner);
  }
  const client = get(apiClient$)(remoteDeviceSyncContract);
  let checkpoint = owner.snapshot;
  for (;;) {
    const response = await accept(
      client.read({
        query: { since: checkpoint?.throughSeq, live: "1" },
        fetchOptions: { signal },
      }),
      [200, 401, 403, 404],
      signal,
      { showErrorToast: false },
    );
    signal.throwIfAborted();
    if (get(active$) !== owner) {
      return [];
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
    return page.live ? joinComputers(snapshot, page.live) : undefined;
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
    devices = body.devices.map(readDirectoryItem);
  }
  set(scheduleAccessExpiry$, devices, parent);
  set(reconcileComputerPresence$, devices, parent);
  return devices;
});

// All consumers share this read from cache restoration to the final live page.
export const syncComputers$ = command(({ get, set }) => {
  const owner = get(active$);
  if (owner) {
    const result = set(readDirectory$, owner.signal);
    set(read$, { key: owner.key, result });
    set(refreshNode$);
    detach(result, Reason.Daemon, "sync personal computers");
  }
});

export const startComputers$ = command(
  async ({ get, set }, root: AbortSignal) => {
    if (get(active$)) {
      return;
    }
    const signal = set(reset$, root);
    const key = get(authenticatedSessionKey$);
    const clerk = await get(clerk$);
    signal.throwIfAborted();
    if (
      !key ||
      !clerk.organization ||
      !clerk.user ||
      key !== get(authenticatedSessionKey$)
    ) {
      return;
    }
    window.addEventListener(
      "online",
      onDomEventFn(() => {
        set(syncComputers$);
      }),
      { signal },
    );
    document.addEventListener(
      "visibilitychange",
      onDomEventFn(() => {
        if (document.hidden) {
          set(suspendComputerPresence$);
        } else {
          set(resumeComputerPresence$, signal);
        }
      }),
      { signal },
    );
    set(current$, {
      key,
      orgId: clerk.organization.id,
      userId: clerk.user.id,
      signal,
      snapshot: undefined,
    });
    set(syncComputers$);
  },
);
