import { command, computed, state } from "ccstate";
import { remoteDeviceSyncContract } from "@okouai/api-contracts/client/remote-device-sync";
import type { RemoteDevicePage } from "@okouai/api-contracts/contracts/remote-device-sync";
import { accept } from "../lib/accept.ts";
import { apiClient$ } from "./api-client.ts";
import { authenticatedSessionKey$, clerk$ } from "./auth.ts";
import { remoteDeviceLocalSyncEnabled$ } from "./external/feature-switch.ts";
import {
  computerCache,
  type ComputerSnapshot,
} from "./external/owned-computers-idb.ts";
import { detach, onDomEventFn, Reason, resetSignal } from "./utils.ts";

interface Owner {
  userId: string;
  orgId: string;
  key: string;
  cache: Awaited<ReturnType<typeof computerCache>>;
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

const current$ = state<Owner | null>(null);
const active$ = computed((get) => {
  const owner = get(current$);
  return get(remoteDeviceLocalSyncEnabled$) &&
    owner?.key === get(authenticatedSessionKey$)
    ? owner
    : null;
});
export const savedComputers$ = computed((get) => {
  return get(active$)?.snapshot?.rows ?? [];
});
const reset$ = resetSignal();
const supersede$ = resetSignal();

export const retireComputers$ = command(({ get, set }) => {
  const owner = get(current$);
  set(current$, null);
  if (owner) {
    detach(owner.cache.retire(), Reason.Daemon, "clear saved computers");
  }
  set(reset$);
});

const refresh$ = command(async ({ get, set }, parent: AbortSignal) => {
  const owner = get(active$);
  if (!owner) {
    return;
  }
  const signal = set(supersede$, parent);
  const client = get(apiClient$)(remoteDeviceSyncContract);
  let checkpoint = owner.snapshot;
  for (;;) {
    const response = await accept(
      client.read({
        query: checkpoint ? { since: checkpoint.throughSeq } : {},
        fetchOptions: { signal },
      }),
      [200, 401, 403, 404],
      signal,
      { showErrorToast: false },
    );
    signal.throwIfAborted();
    if (get(active$) !== owner) {
      return;
    }
    if (response.status !== 200) {
      set(retireComputers$);
      return;
    }
    const page = response.body;
    const next = replay(owner, checkpoint, page);
    if (!page.reset && next.throughSeq === owner.snapshot?.throughSeq) {
      return;
    }
    checkpoint = next;
    if (!page.more) {
      break;
    }
  }
  const snapshot = await owner.cache.commit(owner.snapshot, checkpoint);
  signal.throwIfAborted();
  if (get(active$) === owner) {
    set(current$, { ...owner, snapshot });
  }
});

export const syncComputers$ = command(({ get, set }) => {
  const owner = get(active$);
  if (owner) {
    detach(
      set(refresh$, owner.signal),
      Reason.Daemon,
      "sync personal computers",
    );
  }
});

export const startComputers$ = command(
  async ({ get, set }, root: AbortSignal) => {
    if (!get(remoteDeviceLocalSyncEnabled$)) {
      set(retireComputers$);
      return;
    }
    if (get(active$)) {
      return;
    }
    const signal = set(reset$, root);
    const key = get(authenticatedSessionKey$);
    const clerk = await get(clerk$);
    signal.throwIfAborted();
    if (!key || !clerk.organization || !clerk.user) {
      return;
    }
    const userId = clerk.user.id;
    const orgId = clerk.organization.id;
    const cache = await computerCache(JSON.stringify([userId, orgId]), signal);
    signal.throwIfAborted();
    signal.addEventListener(
      "abort",
      onDomEventFn(() => {
        return cache.close();
      }),
      { once: true },
    );
    const snapshot = await cache.read();
    signal.throwIfAborted();
    if (key !== get(authenticatedSessionKey$)) {
      return;
    }
    set(current$, { key, orgId, userId, cache, signal, snapshot });
    set(syncComputers$);
  },
);
