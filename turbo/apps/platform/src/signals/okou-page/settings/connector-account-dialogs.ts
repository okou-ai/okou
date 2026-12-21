import { command, computed, state } from "ccstate";
import { isIntegrationManagedCustomConnector } from "@okouai/api-contracts/validators/custom-connectors";
import type { CustomConnectorResponse } from "@okouai/api-contracts/contracts/custom-connectors";
import type { ConnectorAuthMethodId } from "@okouai/api-contracts/contracts/connector-identity";
import type {
  ConnectorAccountConnection,
  ConnectorAccountTarget,
} from "@okouai/api-contracts/contracts/connector-accounts";

import type {
  PlatformConnectorAccountMutationIntent,
  PlatformConnectorCatalogConnectItem,
  PlatformConnectorCatalogStatusItem,
} from "../../connector-domain.ts";
import { onRef, resetSignal, waitLoopUntil } from "../../utils.ts";
import {
  connectorAccountDeletionImpact$,
  deleteConnectorAccount$,
  readConnectorAccount$,
  renameConnectorAccount$,
  settingsConnectorAccounts,
  createConnectorAccountAccessSettingsSignals,
} from "./connector-accounts.ts";
import {
  resetBuiltinManualGrantForm$,
  setBuiltinConnectorScopeReviewSelection$,
  type BuiltinConnectorScopeReviewSelection,
} from "./connectors.ts";
import { resetCustomConnectorConnectInput$ } from "./custom-connectors.ts";

export type ConnectorAccountConnectMode =
  | { readonly kind: "add" }
  | {
      readonly kind: "reconnect";
      readonly connectionId: string;
      readonly authMethod?: ConnectorAuthMethodId;
      readonly account?: ConnectorAccountConnection;
    };

export interface ConnectorAccountMutationOptions {
  readonly account: PlatformConnectorAccountMutationIntent;
  readonly useDefaultConnectorProjection?: true;
}

export interface DefaultConnectorAccountMutationOptions {
  readonly account: PlatformConnectorAccountMutationIntent;
  readonly useDefaultConnectorProjection: true;
}

export type CustomConnectorAccountMutationIntent =
  PlatformConnectorAccountMutationIntent | { readonly intent: "default" };

export interface CustomConnectorAccountMutationOptions {
  readonly account: CustomConnectorAccountMutationIntent;
}

export function defaultBuiltinConnectorAccountOptions(
  connector: PlatformConnectorCatalogConnectItem | undefined,
): DefaultConnectorAccountMutationOptions | null {
  if (!connector) {
    return null;
  }
  const connection = connector.connection;
  if (!connection) {
    return connector.connected
      ? null
      : {
          account: { intent: "add" },
          useDefaultConnectorProjection: true,
        };
  }
  return {
    account: { intent: "reconnect", connectionId: connection.id },
    useDefaultConnectorProjection: true,
  };
}

export function defaultCustomConnectorAccountOptions(
  connector: CustomConnectorResponse | undefined,
): CustomConnectorAccountMutationOptions | null {
  if (!connector) {
    return null;
  }
  if (!isIntegrationManagedCustomConnector(connector)) {
    // Resolve the current default once per submission, before any account
    // mutation or provider authorization. Readiness does not identify it.
    return {
      account: { intent: "default" },
    };
  }
  if (!connector.connected) {
    return {
      account: { intent: "add" },
    };
  }
  return connector.connectedAccountId
    ? {
        account: {
          intent: "reconnect",
          connectionId: connector.connectedAccountId,
        },
      }
    : null;
}

export function accountMutationIntent(
  mode: ConnectorAccountConnectMode,
): PlatformConnectorAccountMutationIntent {
  return mode.kind === "add"
    ? { intent: "add" }
    : { intent: "reconnect", connectionId: mode.connectionId };
}

type AccountManagerState =
  | {
      readonly kind: "builtin";
      readonly connector: PlatformConnectorCatalogStatusItem;
    }
  | { readonly kind: "custom"; readonly connector: CustomConnectorResponse };

type AccountConnectDialogState = AccountManagerState & {
  readonly mode: ConnectorAccountConnectMode;
};

const internalAccountManager$ = state<AccountManagerState | null>(null);
const internalAccountConnectDialog$ = state<AccountConnectDialogState | null>(
  null,
);

export const builtinAccountManager$ = computed((get) => {
  const manager = get(internalAccountManager$);
  return manager?.kind === "builtin" ? manager.connector : null;
});

export const builtinAccountConnectDialog$ = computed((get) => {
  const dialog = get(internalAccountConnectDialog$);
  return dialog?.kind === "builtin"
    ? { connector: dialog.connector, mode: dialog.mode }
    : null;
});

export const customAccountManager$ = computed((get) => {
  const manager = get(internalAccountManager$);
  return manager?.kind === "custom" ? manager.connector : null;
});

export const customAccountConnectDialog$ = computed((get) => {
  const dialog = get(internalAccountConnectDialog$);
  return dialog?.kind === "custom"
    ? { connector: dialog.connector, mode: dialog.mode }
    : null;
});

function accountManagerTarget(
  manager: AccountManagerState,
): ConnectorAccountTarget {
  return manager.kind === "builtin"
    ? { kind: "builtin", connectorSlug: manager.connector.slug }
    : { kind: "custom", customConnectorId: manager.connector.id };
}

export const managedConnectorAccountAccessSettings$ = computed((get) => {
  const manager = get(internalAccountManager$);
  return manager
    ? createConnectorAccountAccessSettingsSignals(accountManagerTarget(manager))
    : null;
});

const closeManagedAccountAccessSettings$ = command(({ get, set }) => {
  const settings = get(managedConnectorAccountAccessSettings$);
  if (settings) {
    set(settings.close$);
  }
});

const openAccountManager$ = command(
  ({ get, set }, manager: AccountManagerState, signal: AbortSignal) => {
    set(closeManagedAccountAccessSettings$);
    set(internalAccountManager$, manager);
    set(internalAccountConnectDialog$, null);
    set(
      settingsConnectorAccounts.setTarget$,
      accountManagerTarget(manager),
      signal,
    );
    const settings = get(managedConnectorAccountAccessSettings$);
    if (settings) {
      set(settings.open$, signal);
    }
  },
);

const closeAccountManager$ = command(({ set }) => {
  set(closeManagedAccountAccessSettings$);
  set(internalAccountManager$, null);
  set(settingsConnectorAccounts.clearTarget$);
});

const openAccountConnectDialog$ = command(
  ({ set }, dialog: AccountConnectDialogState) => {
    set(closeAccountManager$);
    if (dialog.kind === "builtin") {
      set(setBuiltinConnectorScopeReviewSelection$, null);
      set(resetBuiltinManualGrantForm$, dialog.connector.slug);
    } else {
      set(resetCustomConnectorConnectInput$);
    }
    set(internalAccountConnectDialog$, dialog);
  },
);

const closeAccountConnectDialog$ = command(({ set }) => {
  set(internalAccountConnectDialog$, null);
});

export const openBuiltinAccountManager$ = command(
  (
    { set },
    connector: PlatformConnectorCatalogStatusItem,
    signal: AbortSignal,
  ) => {
    set(openAccountManager$, { kind: "builtin", connector }, signal);
  },
);

export const closeBuiltinAccountManager$ = closeAccountManager$;

export const openBuiltinAccountConnectDialog$ = command(
  (
    { set },
    connector: PlatformConnectorCatalogStatusItem,
    mode: ConnectorAccountConnectMode,
  ) => {
    set(openAccountConnectDialog$, { kind: "builtin", connector, mode });
  },
);

export const closeBuiltinAccountConnectDialog$ = closeAccountConnectDialog$;

export const openBuiltinConnectorScopeReview$ = command(
  ({ set }, selection: BuiltinConnectorScopeReviewSelection) => {
    set(closeAccountManager$);
    set(setBuiltinConnectorScopeReviewSelection$, selection);
  },
);

export const openCustomAccountManager$ = command(
  ({ set }, connector: CustomConnectorResponse, signal: AbortSignal) => {
    set(openAccountManager$, { kind: "custom", connector }, signal);
  },
);

export const closeCustomAccountManager$ = closeAccountManager$;

export const openCustomAccountConnectDialog$ = command(
  (
    { set },
    connector: CustomConnectorResponse,
    mode: ConnectorAccountConnectMode,
  ) => {
    set(openAccountConnectDialog$, { kind: "custom", connector, mode });
  },
);

export const closeCustomAccountConnectDialog$ = closeAccountConnectDialog$;

export const CONNECTOR_ACCOUNT_NAME_PRESETS = [
  "primary",
  "secondary",
  "personal",
  "work",
  "customer",
  "company",
] as const;

export type ConnectorAccountNamePreset =
  (typeof CONNECTOR_ACCOUNT_NAME_PRESETS)[number];

interface ConnectorAccountNamePrompt {
  readonly target: ConnectorAccountTarget;
  readonly account: ConnectorAccountConnection;
  readonly connectorLabel: string;
}

const internalConnectorAccountNamePrompt$ =
  state<ConnectorAccountNamePrompt | null>(null);
const internalConnectorAccountNamePromptValue$ = state("");

export const connectorAccountNamePrompt$ = computed((get) => {
  return get(internalConnectorAccountNamePrompt$);
});

export const connectorAccountNamePromptValue$ = computed((get) => {
  return get(internalConnectorAccountNamePromptValue$);
});

export const setConnectorAccountNamePromptValue$ = command(
  ({ set }, value: string) => {
    set(internalConnectorAccountNamePromptValue$, value);
  },
);

export const closeConnectorAccountNamePrompt$ = command(({ set }) => {
  set(internalConnectorAccountNamePrompt$, null);
  set(internalConnectorAccountNamePromptValue$, "");
});

export const saveConnectorAccountNamePrompt$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const prompt = get(internalConnectorAccountNamePrompt$);
    if (!prompt) {
      return;
    }
    const displayName =
      get(internalConnectorAccountNamePromptValue$).trim() || null;
    await set(
      renameConnectorAccount$,
      {
        target: prompt.target,
        connectionId: prompt.account.id,
        displayName,
      },
      signal,
    );
    if (get(internalConnectorAccountNamePrompt$) === prompt) {
      set(closeConnectorAccountNamePrompt$);
    }
  },
);

export const finishConnectorAccountConnection$ = command(
  async (
    { set },
    args: {
      readonly target: ConnectorAccountTarget;
      readonly connectionId: string;
      readonly connectorLabel: string;
      readonly mode: ConnectorAccountConnectMode;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    set(settingsConnectorAccounts.reload$, signal);
    if (args.mode.kind !== "add") {
      return;
    }
    const account = await set(
      readConnectorAccount$,
      { target: args.target, connectionId: args.connectionId },
      signal,
    );
    signal.throwIfAborted();
    set(internalConnectorAccountNamePromptValue$, "");
    set(internalConnectorAccountNamePrompt$, {
      target: args.target,
      account,
      connectorLabel: args.connectorLabel,
    });
  },
);

interface ConnectorAccountRenameDraft {
  readonly phase: "closing-menu" | "editing";
  readonly account: ConnectorAccountConnection;
  readonly displayName: string;
}

const internalConnectorAccountRenameDraft$ =
  state<ConnectorAccountRenameDraft | null>(null);
const internalConnectorAccountManagerDraftGeneration$ = state(0);
const resetConnectorAccountRenameSave$ = resetSignal();
const internalAccountManagerElement$ = state<HTMLDivElement | null>(null);
const internalAccountRenameInput$ = state<HTMLInputElement | null>(null);
const internalAccountActionsFocus$ = state<string | null>(null);

export const connectorAccountManagerRef$ = onRef(
  command(({ set }, element: HTMLDivElement, signal: AbortSignal) => {
    set(internalAccountManagerElement$, element);
    signal.addEventListener("abort", () => {
      set(internalAccountManagerElement$, null);
      set(resetConnectorAccountManagerDrafts$);
    });
  }),
);

export const connectorAccountRenameInputRef$ = onRef(
  command(({ set }, element: HTMLInputElement, signal: AbortSignal) => {
    set(internalAccountRenameInput$, element);
    element.focus();
    signal.addEventListener("abort", () => {
      set(internalAccountRenameInput$, null);
    });
  }),
);

export const connectorAccountActionsRef$ = onRef(
  command(({ get, set }, element: HTMLButtonElement, _signal: AbortSignal) => {
    if (element.dataset.connectionId === get(internalAccountActionsFocus$)) {
      set(internalAccountActionsFocus$, null);
      element.focus();
    }
  }),
);

export const connectorAccountRenameDraft$ = computed((get) => {
  return get(internalConnectorAccountRenameDraft$);
});

export const connectorRenameAccount$ = computed((get) => {
  return get(connectorAccountRenameDraft$)?.account;
});

export const connectorRenameMenuClosingId$ = computed((get) => {
  const draft = get(connectorAccountRenameDraft$);
  return draft?.phase === "closing-menu" ? draft.account.id : null;
});

export const connectorRenameEditingId$ = computed((get) => {
  const draft = get(connectorAccountRenameDraft$);
  return draft?.phase === "editing" ? draft.account.id : null;
});

export const startConnectorAccountRename$ = command(
  ({ set }, account: ConnectorAccountConnection) => {
    set(resetConnectorAccountRenameSave$);
    set(internalAccountActionsFocus$, null);
    set(internalConnectorAccountManagerDraftGeneration$, (generation) => {
      return generation + 1;
    });
    set(internalConnectorAccountDeletionDraft$, null);
    set(internalConnectorAccountRenameDraft$, {
      phase: "closing-menu",
      account,
      displayName: account.displayName ?? "",
    });
  },
);

// Let Base UI finish closing the menu before replacing its trigger and popup.
export const completeConnectorAccountRenameMenu$ = command(
  ({ set }, connectionId: string) => {
    set(internalConnectorAccountRenameDraft$, (draft) => {
      return draft?.account.id === connectionId &&
        draft.phase === "closing-menu"
        ? { ...draft, phase: "editing" as const }
        : draft;
    });
  },
);

export const setConnectorAccountRenameValue$ = command(
  ({ set }, displayName: string) => {
    set(internalConnectorAccountRenameDraft$, (draft) => {
      return draft ? { ...draft, displayName } : null;
    });
  },
);

const finishConnectorAccountRename$ = command(
  ({ get, set }, restoreAccount: boolean) => {
    const draft = get(internalConnectorAccountRenameDraft$);
    const manager = get(internalAccountManagerElement$);
    if (!draft || !manager) {
      return;
    }
    // A filtered-out or no-longer-loaded row cannot receive focus. Keep a
    // stable destination inside the manager while React commits the new rows.
    const search = manager.querySelector<HTMLInputElement>(
      "[data-account-search]",
    );
    (search ?? manager).focus();
    set(internalAccountActionsFocus$, restoreAccount ? draft.account.id : null);
    set(internalConnectorAccountRenameDraft$, null);
  },
);

export const clearConnectorAccountRename$ = command(
  ({ set }, restoreAccount: boolean) => {
    set(resetConnectorAccountRenameSave$);
    set(finishConnectorAccountRename$, restoreAccount);
  },
);

const saveConnectorAccountRenameCommand$ = command(
  async ({ get, set }, target: ConnectorAccountTarget, signal: AbortSignal) => {
    const draft = get(internalConnectorAccountRenameDraft$);
    if (!draft) {
      return;
    }
    await set(
      renameConnectorAccount$,
      {
        target,
        connectionId: draft.account.id,
        displayName: draft.displayName.trim() || null,
      },
      signal,
    );
    signal.throwIfAborted();
    await waitLoopUntil(
      async (loopSignal) => {
        const accountsPromise = get(settingsConnectorAccounts.accounts$);
        const [refresh] = await Promise.allSettled([accountsPromise]);
        loopSignal.throwIfAborted();
        // Search or pagination may change while the mutation refresh is pending.
        // A superseded debounced search can also reject with its own cancellation.
        // Only the currently rendered query can determine the return destination.
        if (accountsPromise !== get(settingsConnectorAccounts.accounts$)) {
          return false;
        }
        if (refresh.status === "rejected") {
          throw refresh.reason;
        }
        const accounts = refresh.value;
        const pinnedDefault =
          !get(settingsConnectorAccounts.search$).trim() &&
          accounts.defaultConnection;
        const restoreAccount =
          accounts.available &&
          ((pinnedDefault && pinnedDefault.id === draft.account.id) ||
            accounts.connections.some((account) => {
              return account.id === draft.account.id;
            }));
        set(finishConnectorAccountRename$, Boolean(restoreAccount));
        return true;
      },
      0,
      signal,
    );
  },
);

export const saveConnectorAccountRename$ = command(
  ({ get, set }, target: ConnectorAccountTarget, pageSignal: AbortSignal) => {
    const signal = set(resetConnectorAccountRenameSave$, pageSignal);
    // Save becomes disabled while pending; keep its focus in the mounted form.
    get(internalAccountRenameInput$)?.focus();
    return set(saveConnectorAccountRenameCommand$, target, signal);
  },
);

interface ConnectorAccountDeletionDraft {
  readonly account: ConnectorAccountConnection;
  readonly explicitSelectionCount: number;
}

const internalConnectorAccountDeletionDraft$ =
  state<ConnectorAccountDeletionDraft | null>(null);

export const connectorAccountDeletionDraft$ = computed((get) => {
  return get(internalConnectorAccountDeletionDraft$);
});

export const prepareConnectorAccountDeletion$ = command(
  async (
    { get, set },
    account: ConnectorAccountConnection,
    signal: AbortSignal,
  ): Promise<void> => {
    const generation = get(internalConnectorAccountManagerDraftGeneration$) + 1;
    set(internalConnectorAccountManagerDraftGeneration$, generation);
    set(internalConnectorAccountRenameDraft$, null);
    set(internalConnectorAccountDeletionDraft$, null);
    const impact = await set(
      connectorAccountDeletionImpact$,
      { target: account.target, connectionId: account.id },
      signal,
    );
    signal.throwIfAborted();
    if (get(internalConnectorAccountManagerDraftGeneration$) !== generation) {
      return;
    }
    set(internalConnectorAccountDeletionDraft$, {
      account,
      explicitSelectionCount: impact.explicitSelectionCount,
    });
  },
);

export const clearConnectorAccountDeletion$ = command(({ set }) => {
  set(internalConnectorAccountDeletionDraft$, null);
});

export const confirmConnectorAccountDeletion$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const draft = get(internalConnectorAccountDeletionDraft$);
    if (!draft) {
      return;
    }
    await set(
      deleteConnectorAccount$,
      { target: draft.account.target, connectionId: draft.account.id },
      signal,
    );
    if (get(internalConnectorAccountDeletionDraft$) === draft) {
      set(clearConnectorAccountDeletion$);
    }
  },
);

export const resetConnectorAccountManagerDrafts$ = command(({ set }) => {
  set(resetConnectorAccountRenameSave$);
  set(internalAccountActionsFocus$, null);
  set(internalConnectorAccountManagerDraftGeneration$, (generation) => {
    return generation + 1;
  });
  set(internalConnectorAccountRenameDraft$, null);
  set(internalConnectorAccountDeletionDraft$, null);
});

export const resetConnectorAccountDialogs$ = command(({ set }) => {
  set(closeAccountManager$);
  set(closeAccountConnectDialog$);
  set(closeConnectorAccountNamePrompt$);
  set(resetConnectorAccountManagerDrafts$);
});
