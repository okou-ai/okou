import { refreshConnectorDirectory$ } from "../../connector-directory.ts";
import { command, computed, state } from "ccstate";
import { connectorPermissionsContract } from "@okouai/api-contracts/client/connector-permissions";
import { accept } from "../../../lib/accept.ts";
import { apiClient$ } from "../../api-client.ts";
import { authenticatedSessionGuard$ } from "../../auth.ts";
import { reverify$ } from "../../reverification.ts";
import {
  activeUserPermissionGrantSnapshot,
  permissionChangeRequiresVerification,
} from "../../user-permission-grants.ts";
import {
  managedConnectorAccessSlug$,
  setConnectorAccessManagement$,
} from "./connector-access-management.ts";
import { connectorPermissionDraftChanges } from "./permission-grant-save.ts";
import type { PermissionDrawerSnapshot } from "./permission-drawer-session.ts";
import {
  clearPermissionDraftInheritedExpiration,
  createEmptyPermissionDraftIntent,
  setPermissionDraftConnectorPolicy,
  setPermissionDraftExpiration,
  setPermissionDraftGroupAllowExpiration,
  setPermissionDraftGroupPolicy,
  setPermissionDraftPolicy,
  setPermissionDraftUnknownExpiration,
  setPermissionDraftUnknownPolicy,
  stagePermissionDraftConnectorRestore,
  type PermissionDraftIntent,
} from "./permission-draft-intent.ts";

interface PermissionDrawerUiState {
  readonly key: PermissionDrawerSnapshot | null;
  readonly draft: PermissionDraftIntent;
  readonly expandedGroups: ReadonlySet<string>;
  readonly visibleCounts: Readonly<Record<string, number>>;
  readonly search: string;
  readonly scrolled: boolean;
}

function emptyPermissionDrawerUiState(
  key: PermissionDrawerSnapshot | null,
): PermissionDrawerUiState {
  return {
    key,
    draft: createEmptyPermissionDraftIntent(),
    expandedGroups: new Set(),
    visibleCounts: {},
    search: "",
    scrolled: false,
  };
}

export function permissionDrawerUiStateForKey(
  current: PermissionDrawerUiState,
  key: PermissionDrawerSnapshot,
): PermissionDrawerUiState {
  return current.key === key ? current : emptyPermissionDrawerUiState(key);
}

const internalPermissionDrawerUiState$ = state<PermissionDrawerUiState>(
  emptyPermissionDrawerUiState(null),
);

export const permissionDrawerUiState$ = computed((get) => {
  return get(internalPermissionDrawerUiState$);
});

const updatePermissionDrawerState$ = command(
  (
    { get, set },
    key: PermissionDrawerSnapshot,
    updater: (
      current: PermissionDrawerUiState,
    ) => Partial<PermissionDrawerUiState>,
  ) => {
    const current = permissionDrawerUiStateForKey(
      get(internalPermissionDrawerUiState$),
      key,
    );
    set(internalPermissionDrawerUiState$, { ...current, ...updater(current) });
  },
);

type DraftEditArgs<Edit extends (args: never) => PermissionDraftIntent> = Omit<
  Parameters<Edit>[0],
  "draft"
>;

/** One member edit to the drawer's permission draft. */
export type PermissionDrawerDraftEdit =
  | ({ readonly kind: "permission-policy" } & DraftEditArgs<
      typeof setPermissionDraftPolicy
    >)
  | ({ readonly kind: "connector-policy" } & DraftEditArgs<
      typeof setPermissionDraftConnectorPolicy
    >)
  | ({ readonly kind: "group-policy" } & DraftEditArgs<
      typeof setPermissionDraftGroupPolicy
    >)
  | ({ readonly kind: "group-allow-expiration" } & DraftEditArgs<
      typeof setPermissionDraftGroupAllowExpiration
    >)
  | { readonly kind: "restore-connector" }
  | ({ readonly kind: "permission-expiration" } & DraftEditArgs<
      typeof setPermissionDraftExpiration
    >)
  | ({ readonly kind: "unknown-expiration" } & DraftEditArgs<
      typeof setPermissionDraftUnknownExpiration
    >)
  | ({ readonly kind: "unknown-policy" } & DraftEditArgs<
      typeof setPermissionDraftUnknownPolicy
    >);

function applyPermissionDrawerDraftEdit(
  draft: PermissionDraftIntent,
  edit: PermissionDrawerDraftEdit,
  key: PermissionDrawerSnapshot,
): PermissionDraftIntent {
  switch (edit.kind) {
    case "permission-policy": {
      const updated = setPermissionDraftPolicy({ ...edit, draft });
      if (edit.policy !== "deny" || !key.grants) {
        return updated;
      }
      const permissionName = edit.permissionName;
      const category = key.metadata.categories?.categories[permissionName];
      return category !== undefined &&
        draft.groupExpirations[category] !== undefined
        ? clearPermissionDraftInheritedExpiration({
            draft: updated,
            permissionName,
          })
        : setPermissionDraftExpiration({
            draft: updated,
            permissionName,
            expiresIn: null,
          });
    }
    case "connector-policy": {
      return setPermissionDraftConnectorPolicy({ ...edit, draft });
    }
    case "group-policy": {
      return setPermissionDraftGroupPolicy({ ...edit, draft });
    }
    case "group-allow-expiration": {
      return setPermissionDraftGroupAllowExpiration({ ...edit, draft });
    }
    case "restore-connector": {
      return stagePermissionDraftConnectorRestore();
    }
    case "permission-expiration": {
      return setPermissionDraftExpiration({ ...edit, draft });
    }
    case "unknown-expiration": {
      return setPermissionDraftUnknownExpiration({ ...edit, draft });
    }
    case "unknown-policy": {
      const updated = setPermissionDraftUnknownPolicy({ ...edit, draft });
      return edit.policy === "deny" && key.grants
        ? setPermissionDraftUnknownExpiration({
            draft: updated,
            expiresIn: null,
          })
        : updated;
    }
  }
}

export const editPermissionDrawerDraft$ = command(
  ({ set }, key: PermissionDrawerSnapshot, edit: PermissionDrawerDraftEdit) => {
    set(updatePermissionDrawerState$, key, (current) => {
      return {
        draft: applyPermissionDrawerDraftEdit(current.draft, edit, key),
      };
    });
  },
);

export const togglePermissionDrawerGroup$ = command(
  ({ set }, key: PermissionDrawerSnapshot, category: string) => {
    set(updatePermissionDrawerState$, key, (current) => {
      const expandedGroups = new Set(current.expandedGroups);
      if (expandedGroups.has(category)) {
        expandedGroups.delete(category);
      } else {
        expandedGroups.add(category);
      }
      return { expandedGroups };
    });
  },
);

export const showMorePermissionDrawerRows$ = command(
  (
    { set },
    key: PermissionDrawerSnapshot,
    rowKey: string,
    pageSize: number,
  ) => {
    set(updatePermissionDrawerState$, key, (current) => {
      return {
        visibleCounts: {
          ...current.visibleCounts,
          [rowKey]: (current.visibleCounts[rowKey] ?? pageSize) + pageSize,
        },
      };
    });
  },
);

export const setPermissionDrawerSearch$ = command(
  ({ set }, key: PermissionDrawerSnapshot, search: string) => {
    set(updatePermissionDrawerState$, key, (current) => {
      const visibleCounts = { ...current.visibleCounts };
      delete visibleCounts.permissions;
      return { search, visibleCounts };
    });
  },
);

export const setPermissionDrawerScrolled$ = command(
  ({ set }, key: PermissionDrawerSnapshot, scrolled: boolean) => {
    set(updatePermissionDrawerState$, key, () => {
      return { scrolled };
    });
  },
);

export const dismissPermissionDrawer$ = command(({ set }) => {
  set(internalPermissionDrawerUiState$, emptyPermissionDrawerUiState(null));
  set(setConnectorAccessManagement$, null);
});

export const applyPermissionDrawer$ = command(
  async ({ get, set }, key: PermissionDrawerSnapshot, signal: AbortSignal) => {
    const { metadata, grants } = key;
    const current = get(internalPermissionDrawerUiState$);
    if (current.key !== key) {
      return;
    }
    const snapshot = activeUserPermissionGrantSnapshot(grants);
    const changes = connectorPermissionDraftChanges({
      metadata,
      initialPolicies: snapshot.policies ?? {},
      initialGrants: snapshot.grants,
      intent: current.draft,
    });
    const assertCurrent = await get(authenticatedSessionGuard$);
    signal.throwIfAborted();
    if (
      permissionChangeRequiresVerification(changes) &&
      !(await set(reverify$, signal))
    ) {
      return;
    }
    signal.throwIfAborted();
    assertCurrent();
    const connectorSlug = metadata.connectorSlug;
    if (
      get(internalPermissionDrawerUiState$).key !== key ||
      get(managedConnectorAccessSlug$) !== connectorSlug
    ) {
      return;
    }
    const client = get(apiClient$)(connectorPermissionsContract, {
      getTokenGuard: () => {
        return assertCurrent;
      },
    });
    await accept(
      client.apply({
        body: { target: { kind: "builtin", connectorSlug }, ...changes },
        fetchOptions: { signal },
      }),
      [200],
      signal,
    );
    signal.throwIfAborted();
    set(refreshConnectorDirectory$);
    if (get(internalPermissionDrawerUiState$).key === key) {
      set(dismissPermissionDrawer$);
    }
  },
);
