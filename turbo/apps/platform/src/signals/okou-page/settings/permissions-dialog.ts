import { command, computed, state } from "ccstate";
import { activeUserPermissionGrantSnapshot } from "../../user-permission-grants.ts";
import type {
  PermissionDrawerChanges,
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
  readonly key: string | null;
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
  key: string | null,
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
  key: string,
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
    key: string,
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
  | ({ readonly kind: "clear-inherited-expiration" } & DraftEditArgs<
      typeof clearPermissionDraftInheritedExpiration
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
): PermissionDraftIntent {
  switch (edit.kind) {
    case "permission-policy": {
      return setPermissionDraftPolicy({ ...edit, draft });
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
    case "clear-inherited-expiration": {
      return clearPermissionDraftInheritedExpiration({ ...edit, draft });
    }
    case "unknown-expiration": {
      return setPermissionDraftUnknownExpiration({ ...edit, draft });
    }
    case "unknown-policy": {
      return setPermissionDraftUnknownPolicy({ ...edit, draft });
    }
  }
}

export const editPermissionDrawerDraft$ = command(
  (
    { set },
    key: string,
    edit: PermissionDrawerDraftEdit,
    initial?: InitialPermissionDrawerUiState,
  ) => {
    set(updatePermissionDrawerState$, key, initial, (current) => {
      return { draft: applyPermissionDrawerDraftEdit(current.draft, edit) };
    });
  },
);

export const togglePermissionDrawerGroup$ = command(
  (
    { set },
    key: string,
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
    key: string,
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
    key: string,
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
    key: string,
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

/**
 * Save against the catalog the member saw. Resolving it again after a refresh
 * could apply an old draft to a new permission with the same name.
 */
export const applyPermissionDrawer$ = command(
  async (
    { get, set },
    session: PermissionDrawerSession,
    key: string,
    metadata: PermissionDrawerChanges["metadata"],
    signal: AbortSignal,
  ): Promise<void> => {
    const intent = permissionDrawerUiStateForKey(
      get(internalPermissionDrawerUiState$),
      key,
    ).draft;
    const grants = await get(session.grants$);
    signal.throwIfAborted();
    if (!grants) {
      throw new Error("Permission drawer has no grants to save against");
    }
    const snapshot = activeUserPermissionGrantSnapshot(grants);
    const saved = await set(
      session.save$,
      {
        metadata,
        initialPolicies: snapshot.policies ?? {},
        initialGrants: snapshot.grants,
        intent,
      },
      signal,
    );
    signal.throwIfAborted();
    if (saved) {
      set(dismissPermissionDrawer$, session);
    }
  },
);
