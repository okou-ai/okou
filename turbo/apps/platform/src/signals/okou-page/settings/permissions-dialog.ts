import { command, computed, state } from "ccstate";
import type { UserPermissionGrantExpiresIn } from "@okouai/api-contracts/validators/user-permission-grants";
import {
  UNKNOWN_PERMISSION_GRANT,
  type FirewallPolicyValue,
} from "@okouai/connectors/firewall-contracts";
import { connectorPermissionDraftChanges } from "./permission-grant-save.ts";
import {
  activeUserPermissionGrantSnapshot,
  supportsUnknownEndpoints,
} from "../../user-permission-grants.ts";
import type {
  PermissionDrawerSnapshot,
  PermissionDrawerSession,
} from "./permission-drawer-session.ts";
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

interface InitialPermissionDrawerUiState {
  readonly draft?: PermissionDraftIntent;
  readonly search?: string;
}

function emptyPermissionDrawerUiState(
  key: PermissionDrawerSnapshot | null,
  initial?: InitialPermissionDrawerUiState,
): PermissionDrawerUiState {
  return {
    key,
    draft: initial?.draft ?? createEmptyPermissionDraftIntent(),
    expandedGroups: new Set(),
    visibleCounts: {},
    search: initial?.search ?? "",
    scrolled: false,
  };
}

export function permissionDrawerUiStateForKey(
  current: PermissionDrawerUiState,
  key: PermissionDrawerSnapshot,
  initial?: InitialPermissionDrawerUiState,
): PermissionDrawerUiState {
  return current.key === key
    ? current
    : emptyPermissionDrawerUiState(key, initial);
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
    initial: InitialPermissionDrawerUiState | undefined,
    updater: (
      current: PermissionDrawerUiState,
    ) => Partial<PermissionDrawerUiState>,
  ) => {
    const current = permissionDrawerUiStateForKey(
      get(internalPermissionDrawerUiState$),
      key,
      initial,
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
  (
    { set },
    key: PermissionDrawerSnapshot,
    edit: PermissionDrawerDraftEdit,
    initial?: InitialPermissionDrawerUiState,
  ) => {
    set(updatePermissionDrawerState$, key, initial, (current) => {
      return {
        draft: applyPermissionDrawerDraftEdit(current.draft, edit, key),
      };
    });
  },
);

export const togglePermissionDrawerGroup$ = command(
  (
    { set },
    key: PermissionDrawerSnapshot,
    category: string,
    initial?: InitialPermissionDrawerUiState,
  ) => {
    set(updatePermissionDrawerState$, key, initial, (current) => {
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
    initial?: InitialPermissionDrawerUiState,
  ) => {
    set(updatePermissionDrawerState$, key, initial, (current) => {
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
  (
    { set },
    key: PermissionDrawerSnapshot,
    search: string,
    initial?: InitialPermissionDrawerUiState,
  ) => {
    set(updatePermissionDrawerState$, key, initial, (current) => {
      const visibleCounts = { ...current.visibleCounts };
      delete visibleCounts.permissions;
      return { search, visibleCounts };
    });
  },
);

export const setPermissionDrawerScrolled$ = command(
  (
    { set },
    key: PermissionDrawerSnapshot,
    scrolled: boolean,
    initial?: InitialPermissionDrawerUiState,
  ) => {
    set(updatePermissionDrawerState$, key, initial, () => {
      return { scrolled };
    });
  },
);

export const resetPermissionDrawerState$ = command(({ set }) => {
  set(internalPermissionDrawerUiState$, emptyPermissionDrawerUiState(null));
});

/** Leaves the drawer: its edits are discarded with its owner's surface. */
export const dismissPermissionDrawer$ = command(
  ({ set }, session: PermissionDrawerSession) => {
    set(resetPermissionDrawerState$);
    set(session.close$);
  },
);

function drawerChanges(
  { metadata, grants }: PermissionDrawerSnapshot,
  intent: PermissionDraftIntent,
) {
  const snapshot = activeUserPermissionGrantSnapshot(grants ?? []);
  return {
    metadata,
    initialPolicies: snapshot.policies ?? {},
    initialGrants: snapshot.grants,
    intent,
  };
}

// Resolve bulk edits against the names the member saw. Never extend an old
// group or connector edit to a tool that arrived during the refresh.
export const refreshPermissionDrawer$ = command(
  (
    { get, set },
    before: PermissionDrawerSnapshot,
    after: PermissionDrawerSnapshot,
  ) => {
    const current = get(internalPermissionDrawerUiState$);
    if (current.key !== before) {
      return;
    }
    const changes = connectorPermissionDraftChanges(
      drawerChanges(before, current.draft),
    );
    const names = new Set(
      after.metadata.permissions.map(({ name }) => {
        return name;
      }),
    );
    const permissionPolicies: Record<string, FirewallPolicyValue> = {};
    const permissionExpirations: Record<string, UserPermissionGrantExpiresIn> =
      {};
    let unknownPolicy: PermissionDraftIntent["unknownPolicy"];
    let unknownExpiration: PermissionDraftIntent["unknownExpiration"];
    for (const grant of changes.grants) {
      if (
        grant.permission === UNKNOWN_PERMISSION_GRANT &&
        supportsUnknownEndpoints(after.metadata)
      ) {
        unknownPolicy = grant.action;
        unknownExpiration = grant.expiresIn;
      } else if (names.has(grant.permission)) {
        permissionPolicies[grant.permission] = grant.action;
        if (grant.expiresIn) {
          permissionExpirations[grant.permission] = grant.expiresIn;
        }
      }
    }
    set(internalPermissionDrawerUiState$, {
      ...current,
      key: after,
      draft: {
        ...createEmptyPermissionDraftIntent(),
        resetPending: current.draft.resetPending,
        permissionPolicies,
        permissionExpirations,
        unknownPolicy,
        unknownExpiration,
      },
    });
  },
);

export const applyPermissionDrawer$ = command(
  async (
    { get, set },
    session: PermissionDrawerSession,
    key: PermissionDrawerSnapshot,
    signal: AbortSignal,
  ): Promise<void> => {
    if (!key.grants) {
      throw new Error("Permission drawer has no grants to save against");
    }
    const intent = permissionDrawerUiStateForKey(
      get(internalPermissionDrawerUiState$),
      key,
    ).draft;
    const saved = await set(session.save$, drawerChanges(key, intent), signal);
    signal.throwIfAborted();
    if (saved) {
      set(dismissPermissionDrawer$, session);
    }
  },
);
