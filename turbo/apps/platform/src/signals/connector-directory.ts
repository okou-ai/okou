import { command, computed, state } from "ccstate";
import { connectorSyncContract } from "@okouai/api-contracts/client/connector-sync";
import type {
  ConnectorSyncPage,
  ConnectorDirectoryRow,
} from "@okouai/api-contracts/contracts/connector-sync";
import type { PlatformUserPermissionGrant } from "./connector-domain.ts";
import { accept } from "../lib/accept.ts";
import { now } from "../lib/time.ts";
import { apiClient$ } from "./api-client.ts";
import { authenticatedSessionKey$, clerk$ } from "./auth.ts";
import { connectorCache } from "./external/connector-idb.ts";
import { waitAblyInvalidationLoopUntil$ } from "./realtime.ts";
import {
  createDeferredPromise,
  onDomEventFn,
  resetSignal,
  setLoop,
} from "./utils.ts";

interface Owner {
  key: string;
  wake: () => void;
  catchUp: () => Promise<SavedDirectory | undefined>;
  first: Promise<SavedDirectory | undefined>;
}
const active$ = state<Owner | null>(null);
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
export const usingConnectorDirectory$ = computed((get) => {
  return Boolean(get(localOwner$));
});
// During a cold start all readers share the initial restore or bootstrap.
// A pending checkpoint must never be interpreted as an empty or legacy directory.
export const localConnectorDirectory$ = computed((get) => {
  const owner = get(localOwner$);
  return owner ? (get(saved$) ?? owner.first) : undefined;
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
export const retireConnectorDirectory$ = command(({ set }) => {
  set(active$, null);
  set(reset$);
  set(saved$, undefined);
});

// The authenticated session owns all three subscriptions. A failed realtime
// startup is reported once, while online and visibility can still wake a read.
export const runConnectorDirectory$ = command(
  async ({ set }, member: Promise<boolean>, signal: AbortSignal) => {
    const authenticated = await member;
    signal.throwIfAborted();
    if (!authenticated) {
      return;
    }
    let initialReconcilePending = true;
    const isInitialReconcilePending = () => {
      return initialReconcilePending;
    };
    await set(startConnectorDirectory$, isInitialReconcilePending, signal);
    signal.throwIfAborted();
    const topics = [
      "connector:changed",
      "connectorPermissionUpdated",
      "connectorAccountAccessChanged",
    ];
    using _fallback = {
      [Symbol.dispose]() {
        if (initialReconcilePending && !signal.aborted) {
          initialReconcilePending = false;
          set(refreshConnectorDirectory$);
        }
      },
    };
    // All topics invalidate the same snapshot. Reconcile only once, and let
    // that post-attach sync replace a redundant pre-attach read on warm loads.
    await Promise.all(
      topics.map((topic, index) => {
        return set(
          waitAblyInvalidationLoopUntil$,
          {
            scope: "member",
            topic,
            invalidations: [refreshConnectorDirectory$],
            ...(index === 0
              ? {
                  reconcile: true,
                  options: {
                    onSubscribed() {
                      initialReconcilePending = false;
                    },
                  },
                }
              : {}),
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

const startConnectorDirectory$ = command(
  async (
    { get, set },
    isInitialReconcilePending: () => boolean,
    parent: AbortSignal,
  ) => {
    if (get(localOwner$)) {
      return;
    }
    set(retireConnectorDirectory$);
    const signal = set(reset$, parent);
    const key = get(authenticatedSessionKey$);
    if (!key) {
      return;
    }
    const first = createDeferredPromise<SavedDirectory | undefined>(
      { rejection: "owner" },
      signal,
    );
    let pending = createDeferredPromise<void>(signal);
    function wake() {
      if (!pending.settled()) {
        pending.resolve();
      }
    }
    // A completed write must wait for a read dispatched after that write.
    // Share the next scheduled read with any other hints in this turn.
    let confirmation: typeof first | undefined;
    function catchUp() {
      confirmation ??= createDeferredPromise<SavedDirectory | undefined>(
        { rejection: "owner" },
        signal,
      );
      wake();
      return confirmation.promise;
    }
    const owner = { key, wake, catchUp, first: first.promise };
    set(active$, owner);
    const clerk = await get(clerk$);
    signal.throwIfAborted();
    if (
      !clerk.user ||
      !clerk.organization ||
      key !== get(authenticatedSessionKey$)
    ) {
      set(retireConnectorDirectory$);
      return;
    }
    const member = { userId: clerk.user.id, orgId: clerk.organization.id };
    let cache: Awaited<ReturnType<typeof connectorCache>> | undefined;
    const client = get(apiClient$)(connectorSyncContract);
    async function readDirectory() {
      // Keep the subscription alive if storage fails to open. The next
      // invalidation can restore both cursors before making a network read.
      if (!cache) {
        const opened = await connectorCache(member, signal);
        const release = async () => {
          if (owner !== get(active$) || key !== get(authenticatedSessionKey$)) {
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
      }
      const base = get(saved$);
      if (!base) {
        const stored = await cache.read();
        signal.throwIfAborted();
        if (stored) {
          if (!isInitialReconcilePending()) {
            wake();
          }
          return { ...stored, grantsBySlug: indexGrants(stored) };
        }
        // The cold request covers hints received while opening storage.
        // Hints after dispatch still need a separate cursor read.
        if (pending.settled() && !confirmation) {
          pending = createDeferredPromise<void>(signal);
        }
      }
      const result = await accept(
        client.read({
          query: base
            ? {
                accountsSince: base.accounts.throughSeq,
                permissionsSince: base.permissions.throughSeq,
              }
            : {},
          fetchOptions: { signal },
        }),
        [200, 401, 403, 404],
        signal,
        { showErrorToast: false },
      );
      signal.throwIfAborted();
      if (result.status !== 200) {
        set(retireConnectorDirectory$);
        return undefined;
      }
      const next = await cache.save(base, result.body);
      signal.throwIfAborted();
      return mergeDirectory(base, next);
    }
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
        return false;
      },
      0,
      signal,
    );
    wake();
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
