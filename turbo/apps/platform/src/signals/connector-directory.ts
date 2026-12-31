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
import { connectorLocalSyncEnabled$ } from "./external/feature-switch.ts";
import { setAblyInvalidationLoop$ } from "./realtime.ts";
import {
  createDeferredPromise,
  onDomEventFn,
  resetSignal,
  setLoop,
} from "./utils.ts";

interface Owner {
  key: string;
  wake: () => void;
}
const active$ = state<Owner | null>(null);
type GrantIndex = ReadonlyMap<string, readonly PlatformUserPermissionGrant[]>;
interface SavedDirectory extends ConnectorSyncPage {
  grantsBySlug: GrantIndex;
}
const saved$ = state<SavedDirectory | undefined>(undefined);
const reset$ = resetSignal();

export const localConnectorDirectory$ = computed((get) => {
  const owner = get(active$);
  return owner &&
    owner.key === get(authenticatedSessionKey$) &&
    get(connectorLocalSyncEnabled$)
    ? get(saved$)
    : undefined;
});
// Consumers that inspect accounts should not refetch on grant-only updates.
export const localConnectorAccounts$ = computed((get) => {
  return get(localConnectorDirectory$)?.accounts.upserts;
});
export const refreshConnectorDirectory$ = command(({ get }) => {
  get(active$)?.wake();
});
export const retireConnectorDirectory$ = command(({ set }) => {
  set(active$, null);
  set(reset$);
  set(saved$, undefined);
});

export const startConnectorDirectory$ = command(
  async ({ get, set }, parent: AbortSignal) => {
    const enabled = get(connectorLocalSyncEnabled$);
    if (enabled === Boolean(get(active$))) {
      return;
    }
    set(retireConnectorDirectory$);
    if (!enabled) {
      return;
    }
    const signal = set(reset$, parent);
    const clerk = await get(clerk$);
    signal.throwIfAborted();
    const key = get(authenticatedSessionKey$);
    if (!key || !clerk.user || !clerk.organization) {
      return;
    }
    const cache = connectorCache(
      { userId: clerk.user.id, orgId: clerk.organization.id },
      signal,
    );
    let pending = createDeferredPromise<void>(signal);
    function wake() {
      if (!pending.settled()) {
        pending.resolve();
      }
    }
    const owner = { key, wake };
    set(active$, owner);
    signal.addEventListener(
      "abort",
      onDomEventFn(async () => {
        if (owner !== get(active$) || key !== get(authenticatedSessionKey$)) {
          await cache.retire();
        } else {
          await cache.close();
        }
      }),
      { once: true },
    );
    const stored = await cache.read();
    signal.throwIfAborted();
    if (stored) {
      set(saved$, { ...stored, grantsBySlug: indexGrants(stored) });
    }
    const client = get(apiClient$)(connectorSyncContract);
    // One serial consumer. Any number of hints during a request wake the next read.
    setLoop(
      async () => {
        await pending.promise;
        signal.throwIfAborted();
        pending = createDeferredPromise<void>(signal);
        const base = get(saved$);
        const { body } = await accept(
          client.read({
            query: base
              ? {
                  accountsSince: base.accounts.throughSeq,
                  permissionsSince: base.permissions.throughSeq,
                }
              : {},
            fetchOptions: { signal },
          }),
          [200],
          signal,
          { showErrorToast: false },
        );
        signal.throwIfAborted();
        const next = await cache.save(base, body);
        signal.throwIfAborted();
        if (
          next.accounts.throughSeq !== base?.accounts.throughSeq ||
          next.permissions.throughSeq !== base.permissions.throughSeq
        ) {
          set(saved$, {
            ...next,
            accounts:
              base?.accounts.throughSeq === next.accounts.throughSeq
                ? base.accounts
                : next.accounts,
            grantsBySlug: indexGrants(next, base?.grantsBySlug),
          });
        }
        return false;
      },
      0,
      signal,
    );
    for (const topic of [
      "connector:changed",
      "connectorPermissionUpdated",
      "connectorAccountAccessChanged",
    ]) {
      set(
        setAblyInvalidationLoop$,
        {
          scope: "member",
          topic,
          invalidations: [refreshConnectorDirectory$],
          reconcile: true,
        },
        signal,
      );
    }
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
