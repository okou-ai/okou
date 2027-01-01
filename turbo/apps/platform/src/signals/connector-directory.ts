import { command, computed, state } from "ccstate";
import { connectorSyncContract } from "@okouai/api-contracts/client/connector-sync";
import type {
  ConnectorSyncPage,
  ConnectorDirectoryRow,
} from "@okouai/api-contracts/contracts/connector-sync";
import type { SyncFrontierStream } from "@okouai/api-contracts/contracts/sync-frontier";
import type { PlatformUserPermissionGrant } from "./connector-domain.ts";
import { accept } from "../lib/accept.ts";
import { now } from "../lib/time.ts";
import { apiClient$, type ApiClientFactory } from "./api-client.ts";
import { authenticatedSessionKey$, clerk$ } from "./auth.ts";
import { connectorCache } from "./external/connector-idb.ts";
import { waitAblyInvalidationLoopUntil$ } from "./realtime.ts";
import {
  createDeferredPromise,
  type DeferredPromise,
  onDomEventFn,
  resetSignal,
  setLoop,
} from "./utils.ts";

interface Owner {
  key: string;
  wake: () => void;
  catchUp: () => Promise<SavedDirectory | undefined>;
  first: Promise<SavedDirectory | undefined>;
  resolveFirst: (value: SavedDirectory | undefined) => void;
}
const active$ = state<Owner | null>(null);
const pendingSession$ = state<DeferredPromise<
  SavedDirectory | undefined
> | null>(null);

type GrantIndex = ReadonlyMap<string, readonly PlatformUserPermissionGrant[]>;
export interface SavedDirectory extends ConnectorSyncPage {
  grantsBySlug: GrantIndex;
}
const saved$ = state<SavedDirectory | undefined>(undefined);
const reset$ = resetSignal();

const localOwner$ = computed((get) => {
  const owner = get(active$);
  return owner?.key === get(authenticatedSessionKey$) ? owner : null;
});

// Single source of truth: readers await the member directory once prepared.
export const localConnectorDirectory$ = computed((get) => {
  const owner = get(localOwner$);
  if (owner) {
    return get(saved$) ?? owner.first;
  }
  return get(pendingSession$)?.promise ?? undefined;
});

async function initialAccounts(first: Promise<SavedDirectory | undefined>) {
  return (await first)?.accounts.upserts;
}

// Consumers that inspect accounts should not refetch on grant-only updates.
export const localConnectorAccounts$ = computed((get) => {
  const directory = get(localConnectorDirectory$);
  return directory instanceof Promise
    ? initialAccounts(directory)
    : directory?.accounts.upserts;
});

export const refreshConnectorDirectory$ = command(({ get }) => {
  get(active$)?.wake();
});

export const catchUpConnectorDirectory$ = command(({ get }) => {
  return get(localOwner$)?.catchUp();
});

const settlePendingSession$ = command(
  ({ get }, value: SavedDirectory | undefined) => {
    const pending = get(pendingSession$);
    if (pending && !pending.settled()) {
      pending.resolve(value);
    }
  },
);

export const prepareConnectorDirectory$ = command(
  ({ set }, signal: AbortSignal) => {
    set(
      pendingSession$,
      createDeferredPromise<SavedDirectory | undefined>(
        { rejection: "owner" },
        signal,
      ),
    );
  },
);

export const retireConnectorDirectory$ = command(({ set }) => {
  set(settlePendingSession$, undefined);
  set(pendingSession$, null);
  set(active$, null);
  set(reset$);
  set(saved$, undefined);
});

export const subscribeConnectorDirectory$ = command(
  async ({ set }, member: Promise<boolean>, signal: AbortSignal) => {
    const authenticated = await member;
    signal.throwIfAborted();
    if (!authenticated) {
      set(settlePendingSession$, undefined);
      return;
    }
    const topics = [
      "connector:changed",
      "connectorPermissionUpdated",
      "connectorAccountAccessChanged",
    ];
    await Promise.all(
      topics.map((topic) => {
        return set(
          waitAblyInvalidationLoopUntil$,
          {
            scope: "member",
            topic,
            invalidations: [refreshConnectorDirectory$],
          },
          signal,
        );
      }),
    );
  },
);

function mergeDirectory(
  base: SavedDirectory | undefined,
  next: ConnectorSyncPage,
): SavedDirectory {
  if (
    next.accounts.throughSeq === base?.accounts.throughSeq &&
    next.permissions.throughSeq === base.permissions.throughSeq
  ) {
    return base;
  }
  return {
    ...next,
    accounts:
      base?.accounts.throughSeq === next.accounts.throughSeq
        ? base.accounts
        : next.accounts,
    grantsBySlug: indexGrants(next, base?.grantsBySlug),
  };
}

function createConnectorCacheOpener(
  member: { readonly userId: string; readonly orgId: string },
  isRetired: () => boolean,
  signal: AbortSignal,
) {
  let cache: Awaited<ReturnType<typeof connectorCache>> | undefined;
  return async () => {
    if (cache) {
      return cache;
    }
    const opened = await connectorCache(member, signal);
    const release = async () => {
      if (isRetired()) {
        await opened.retire();
      } else {
        opened.close();
      }
    };
    if (signal.aborted) {
      await release();
      signal.throwIfAborted();
    }
    signal.addEventListener("abort", onDomEventFn(release), { once: true });
    cache = opened;
    return opened;
  };
}

async function readConnectorPage(
  args: {
    readonly ensureCache: () => Promise<
      Awaited<ReturnType<typeof connectorCache>>
    >;
    readonly createClient: ApiClientFactory;
    readonly base: SavedDirectory | undefined;
    readonly wake: () => void;
    readonly retire: () => void;
  },
  signal: AbortSignal,
): Promise<SavedDirectory | undefined> {
  const { ensureCache, base, wake, retire } = args;
  const opened = await ensureCache();
  if (!base) {
    const stored = await opened.read();
    signal.throwIfAborted();
    if (stored) {
      wake();
      return { ...stored, grantsBySlug: indexGrants(stored) };
    }
  }
  const result = await accept(
    args.createClient(connectorSyncContract).read({
      query: base
        ? {
            accountsSince: base.accounts.throughSeq,
            permissionsSince: base.permissions.throughSeq,
          }
        : {},
      fetchOptions: { signal },
    }),
    [200, 401, 403],
    signal,
    { showErrorToast: false },
  );
  signal.throwIfAborted();
  if (result.status !== 200) {
    retire();
    return undefined;
  }
  const next = await opened.save(base, result.body);
  signal.throwIfAborted();
  return mergeDirectory(base, next);
}

function connectorCursors(saved: SavedDirectory | undefined): {
  readonly connectorAccounts?: number;
  readonly connectorPermissions?: number;
} {
  return {
    connectorAccounts: saved?.accounts.throughSeq,
    connectorPermissions: saved?.permissions.throughSeq,
  };
}

export const openConnectorDirectory$ = command(
  async ({ get, set }, parent: AbortSignal) => {
    if (get(localOwner$)) {
      return connectorCursors(get(saved$));
    }
    set(active$, null);
    set(saved$, undefined);
    const signal = set(reset$, parent);
    const key = get(authenticatedSessionKey$);
    if (!key) {
      set(settlePendingSession$, undefined);
      return connectorCursors(undefined);
    }
    const first = createDeferredPromise<SavedDirectory | undefined>(
      { rejection: "owner" },
      signal,
    );
    const resolveFirst = (value: SavedDirectory | undefined) => {
      if (!first.settled()) {
        first.resolve(value);
      }
      set(settlePendingSession$, value);
    };
    let pending = createDeferredPromise<void>(signal);
    const wake = () => {
      if (!pending.settled()) {
        pending.resolve();
      }
    };
    // A completed write must wait for a read dispatched after that write.
    // Share the next scheduled read with any other hints in this turn.
    let confirmation: typeof first | undefined;
    const catchUp = () => {
      confirmation ??= createDeferredPromise<SavedDirectory | undefined>(
        { rejection: "owner" },
        signal,
      );
      wake();
      return confirmation.promise;
    };
    const owner: Owner = {
      key,
      wake,
      catchUp,
      first: first.promise,
      resolveFirst,
    };
    set(active$, owner);
    const clerk = await get(clerk$);
    signal.throwIfAborted();
    if (
      !clerk.user ||
      !clerk.organization ||
      key !== get(authenticatedSessionKey$)
    ) {
      set(retireConnectorDirectory$);
      return connectorCursors(undefined);
    }
    const ensureCache = createConnectorCacheOpener(
      { userId: clerk.user.id, orgId: clerk.organization.id },
      () => {
        return owner !== get(active$) || key !== get(authenticatedSessionKey$);
      },
      signal,
    );
    const createClient = get(apiClient$);
    const readDirectory = () => {
      return readConnectorPage(
        {
          ensureCache,
          createClient,
          base: get(saved$),
          wake,
          retire: () => {
            set(retireConnectorDirectory$);
          },
        },
        signal,
      );
    };

    // One serial consumer. Any number of hints during a request wake the next read.
    setLoop(
      async () => {
        await pending.promise;
        signal.throwIfAborted();
        pending = createDeferredPromise<void>(signal);
        const waiting = confirmation;
        confirmation = undefined;
        const reading = readDirectory();
        waiting?.resolve(reading);
        if (!first.settled()) {
          first.resolve(reading);
        }
        const next = await reading;
        signal.throwIfAborted();
        set(saved$, next);
        set(settlePendingSession$, next);
        return false;
      },
      0,
      signal,
    );

    const opened = await ensureCache();
    signal.throwIfAborted();
    const stored = await opened.read();
    signal.throwIfAborted();
    if (!stored) {
      return connectorCursors(undefined);
    }
    const restored: SavedDirectory = {
      ...stored,
      grantsBySlug: indexGrants(stored),
    };
    set(saved$, restored);
    resolveFirst(restored);
    return connectorCursors(restored);
  },
);

export const applyConnectorFrontier$ = command(
  (
    { get },
    frontier: {
      readonly accounts: SyncFrontierStream;
      readonly permissions: SyncFrontierStream;
    },
  ) => {
    const owner = get(localOwner$);
    if (!owner) {
      return;
    }
    const current = get(saved$);
    if (
      frontier.accounts.action === "upToDate" &&
      frontier.permissions.action === "upToDate" &&
      current
    ) {
      owner.resolveFirst(current);
      return;
    }
    owner.wake();
  },
);

export function localAccountPolicies(
  accounts: readonly ConnectorDirectoryRow[],
  slug: string,
) {
  const at = now();
  return accounts
    .filter((row) => {
      return row.connectorSlug === slug;
    })
    .map((row) => {
      return {
        connectionId: row.id,
        allowed: row.chatAccessAllowed,
        expiresAt: row.chatAccessExpiresAt,
        enabled: accountEnabled(row, at),
      };
    });
}

function accountEnabled(row: ConnectorDirectoryRow, at: number) {
  return (
    row.chatAccessAllowed &&
    (row.chatAccessExpiresAt === null ||
      Date.parse(row.chatAccessExpiresAt) > at)
  );
}

// Keep the drawer's draft when another slug or the account identities change.
function indexGrants(
  directory: ConnectorSyncPage,
  previous?: GrantIndex,
): GrantIndex {
  const groups = new Map<string, PlatformUserPermissionGrant[]>();
  for (const { connectorSlug } of directory.accounts.upserts) {
    groups.set(connectorSlug, []);
  }
  for (const { connectorSlug, permission, action, expiresAt } of directory
    .permissions.upserts) {
    groups
      .get(connectorSlug)
      ?.push({ connectorSlug, permission, action, expiresAt });
  }
  const index = new Map<string, readonly PlatformUserPermissionGrant[]>();
  for (const [slug, grants] of groups) {
    grants.sort((a, b) => {
      return a.permission.localeCompare(b.permission);
    });
    const saved = previous?.get(slug);
    const unchanged =
      saved &&
      saved.length === grants.length &&
      saved.every((row, i) => {
        const next = grants[i];
        return (
          row.permission === next?.permission &&
          row.action === next.action &&
          row.expiresAt === next.expiresAt
        );
      });
    index.set(slug, unchanged ? saved : grants);
  }
  return index;
}
