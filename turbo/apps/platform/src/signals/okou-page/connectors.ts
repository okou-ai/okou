import { command, computed, state, type Command, type Computed } from "ccstate";
import type { ConnectorAccountTarget } from "@okouai/api-contracts/contracts/connector-accounts";
import type { ConnectorSlug } from "@okouai/api-contracts/contracts/connector-identity";
import type { CustomConnectorResponse } from "@okouai/api-contracts/contracts/custom-connectors";
import type { PublicConnectorCatalogDiscoveryResponse } from "@okouai/api-contracts/contracts/connector-catalog";
import type { BuiltinConnectorBrief } from "@okouai/api-contracts/contracts/connected-connectors";
import { pageSignal$ } from "../page-signal.ts";
import { onRef, resetSignal } from "../utils.ts";
import type { PlatformConnectorCatalogStatusItem } from "../connector-domain.ts";
import {
  createDebouncedConnectorKeyword,
  relatedConnectorCatalog,
  subscribeBuiltinConnectorChanges$,
  withConnectorCompletion,
} from "../external/connectors.ts";
import {
  customConnectors$,
  resetCustomConnectorConnectInput$,
} from "./settings/custom-connectors.ts";
import { resetBuiltinManualGrantForm$ } from "./settings/connectors.ts";
import { createChatConnectorAccessSignals } from "./chat-connector-access.ts";

export interface ComposerConnectorUiState {
  readonly showAddDialog: boolean;
  readonly selectedConnectorSlug: ConnectorSlug | null;
  readonly selectedConnector: PlatformConnectorCatalogStatusItem | null;
  readonly selectedCustomConnectorId: string | null;
  readonly addDialogSearch: string;
  readonly popoverSearch: string;
  readonly deviceSearch: string;
  readonly popoverPane: "connectors" | "devices" | "returned";
  readonly popoverOpen: boolean;
  readonly directoryTab: ConnectorDirectoryTab;
  readonly directoryCategory: string | null;
  readonly directoryDetailSlug: ConnectorSlug | null;
}

/**
 * Which half of the directory is showing. There is no "yours": the composer's
 * connector popover already lists every connected connector with its accounts
 * and permissions, so the directory is the surface for adding one.
 */
export type ConnectorDirectoryTab = "discover" | "custom";

export interface ComposerConnectorSignals {
  readonly addDialogCatalog$: Computed<
    Promise<PublicConnectorCatalogDiscoveryResponse | null>
  >;
  readonly addDialogBrowseCatalog$: Computed<
    Promise<PublicConnectorCatalogDiscoveryResponse | null>
  >;
  readonly addDialogCatalogItems$: Computed<
    Promise<readonly PlatformConnectorCatalogStatusItem[]>
  >;
  readonly addDialogCustomConnectors$: Computed<
    Promise<readonly CustomConnectorResponse[]>
  >;
  readonly connectorUiState$: Computed<ComposerConnectorUiState>;
  readonly popoverOpen$: Computed<boolean>;
  readonly dialogsOpen$: Computed<boolean>;
  readonly openAccountManager$: Command<
    Promise<void>,
    [ConnectorAccountTarget, HTMLElement | undefined, AbortSignal]
  >;
  readonly openAddConnectorsDialog$: Command<void, []>;
  readonly openConnectorPermissions$: Command<void, [BuiltinConnectorBrief]>;
  readonly directoryFinalFocus$: Command<HTMLElement | boolean, []>;
  readonly setPopoverOpen$: Command<void, [boolean]>;
  readonly searchConnectors$: Command<void, [string]>;
  readonly triggerElement$: Computed<HTMLElement | null>;
  readonly setTriggerRef$: Command<
    (() => void) | undefined,
    [HTMLElement | null]
  >;
  readonly updateConnectorUiState$: Command<
    void,
    [Partial<ComposerConnectorUiState>]
  >;
  readonly chatAccess: ReturnType<typeof createChatConnectorAccessSignals>;
}

/** Browse reads ask for no keyword; the category, when set, scopes them. */
const emptyCatalogKeyword$ = computed(() => {
  return "";
});
const browseCatalog$ = relatedConnectorCatalog(emptyCatalogKeyword$);

function initialComposerConnectorUiState(): ComposerConnectorUiState {
  return {
    showAddDialog: false,
    selectedConnectorSlug: null,
    selectedConnector: null,
    selectedCustomConnectorId: null,
    addDialogSearch: "",
    popoverSearch: "",
    deviceSearch: "",
    popoverPane: "connectors",
    popoverOpen: false,
    directoryTab: "discover",
    directoryCategory: null,
    directoryDetailSlug: null,
  };
}

function createConnectorNavigation(
  chatAccess: ReturnType<typeof createChatConnectorAccessSignals>,
  ui: Pick<
    ComposerConnectorSignals,
    "connectorUiState$" | "updateConnectorUiState$" | "triggerElement$"
  >,
) {
  const openConnectorPermissions$ = command(
    ({ set }, connector: BuiltinConnectorBrief) => {
      set(chatAccess.setPermissions$, {
        target: { kind: "builtin", connectorSlug: connector.slug },
        label: connector.label,
      });
      set(ui.updateConnectorUiState$, {
        showAddDialog: false,
      });
    },
  );
  const directoryFinalFocus$ = command(({ get }) => {
    const state = get(ui.connectorUiState$);
    if (
      get(chatAccess.permissions$) ||
      state.selectedConnectorSlug ||
      state.selectedCustomConnectorId
    ) {
      return false;
    }
    return get(ui.triggerElement$) ?? true;
  });
  return {
    openConnectorPermissions$,
    directoryFinalFocus$,
    searchConnectors$: command(({ get, set }, search: string) => {
      if (get(chatAccess.target$)) {
        set(chatAccess.closeTarget$);
      }
      set(ui.updateConnectorUiState$, { popoverSearch: search });
    }),
  };
}

function createConnectorUiSelectors(
  connectorUiState$: Computed<ComposerConnectorUiState>,
): Pick<ComposerConnectorSignals, "popoverOpen$" | "dialogsOpen$"> {
  return {
    popoverOpen$: computed((get) => {
      return get(connectorUiState$).popoverOpen;
    }),
    dialogsOpen$: computed((get) => {
      const uiState = get(connectorUiState$);
      return (
        uiState.showAddDialog ||
        uiState.selectedConnector !== null ||
        uiState.selectedCustomConnectorId !== null
      );
    }),
  };
}

function createConnectorTriggerSignals(
  chatAccess: ReturnType<typeof createChatConnectorAccessSignals>,
) {
  const internalTriggerElement$ = state<HTMLElement | null>(null);
  const triggerElement$ = computed((get) => {
    return get(internalTriggerElement$);
  });
  const setTriggerRef$ = onRef(
    command(({ set }, element: HTMLElement, signal: AbortSignal) => {
      set(internalTriggerElement$, element);
      signal.addEventListener("abort", () => {
        set(internalTriggerElement$, null);
        set(chatAccess.accountManager.close$);
      });
    }),
  );
  return { triggerElement$, setTriggerRef$ };
}

function createAddDialogSearchSync(
  addDialogSearch: ReturnType<typeof createDebouncedConnectorKeyword>,
) {
  return command(
    (
      { get, set },
      current: ComposerConnectorUiState,
      next: ComposerConnectorUiState,
    ): void => {
      if (!next.showAddDialog && current.showAddDialog) {
        set(addDialogSearch.cancel$);
        return;
      }
      if (next.addDialogSearch === current.addDialogSearch) {
        return;
      }
      if (next.showAddDialog && next.addDialogSearch.trim()) {
        set(
          addDialogSearch.scheduleKeyword$,
          next.addDialogSearch,
          get(pageSignal$),
        );
      } else {
        set(addDialogSearch.cancel$);
      }
    },
  );
}

function createConnectorUiSignals(
  chatAccess: ReturnType<typeof createChatConnectorAccessSignals>,
  addDialogSearch: ReturnType<typeof createDebouncedConnectorKeyword>,
): Pick<
  ComposerConnectorSignals,
  | "connectorUiState$"
  | "updateConnectorUiState$"
  | "openAddConnectorsDialog$"
  | "openAccountManager$"
  | "openConnectorPermissions$"
  | "directoryFinalFocus$"
  | "setPopoverOpen$"
  | "searchConnectors$"
  | "triggerElement$"
  | "setTriggerRef$"
> {
  const internalUiState$ = state(initialComposerConnectorUiState());
  const { triggerElement$, setTriggerRef$ } =
    createConnectorTriggerSignals(chatAccess);
  const syncAddDialogSearch$ = createAddDialogSearchSync(addDialogSearch);
  const resetBuiltinSubscription$ = resetSignal();
  const connectorUiState$ = computed((get): ComposerConnectorUiState => {
    return get(internalUiState$);
  });
  const updateConnectorUiState$ = command(
    ({ get, set }, patch: Partial<ComposerConnectorUiState>): void => {
      const current = get(internalUiState$);
      const next = { ...current, ...patch };
      const wasOpen =
        current.showAddDialog || current.selectedConnectorSlug !== null;
      const isOpen = next.showAddDialog || next.selectedConnectorSlug !== null;
      if (isOpen && !wasOpen) {
        const signal = set(resetBuiltinSubscription$, get(pageSignal$));
        set(subscribeBuiltinConnectorChanges$, signal);
      } else if (!isOpen && wasOpen) {
        set(resetBuiltinSubscription$);
      }
      if (patch.selectedConnectorSlug) {
        set(resetBuiltinManualGrantForm$, patch.selectedConnectorSlug);
      }
      if (patch.selectedCustomConnectorId) {
        set(resetCustomConnectorConnectInput$);
      }
      set(syncAddDialogSearch$, current, next);
      set(internalUiState$, next);
    },
  );
  const openAddConnectorsDialog$ = command(({ set }): void => {
    // Ordinary entry starts a fresh browsing session without changing explicit
    // connector/account targets or the lifetime of an ongoing connection.
    set(updateConnectorUiState$, {
      showAddDialog: true,
      addDialogSearch: "",
      directoryTab: "discover",
      directoryCategory: null,
      directoryDetailSlug: null,
    });
  });
  const setPopoverOpen$ = command(({ get, set }, open: boolean): void => {
    if (open) {
      set(updateConnectorUiState$, { popoverOpen: true });
      set(chatAccess.open$, get(pageSignal$));
    } else {
      set(chatAccess.close$);
      set(updateConnectorUiState$, {
        popoverOpen: false,
        popoverSearch: "",
        deviceSearch: "",
        popoverPane: "connectors",
      });
    }
  });
  const openAccountManager$ = command(
    async (
      { set },
      target: ConnectorAccountTarget,
      trigger: HTMLElement | undefined,
      signal: AbortSignal,
    ) => {
      if (await set(chatAccess.accountManager.open$, target, trigger, signal)) {
        set(setPopoverOpen$, false);
      }
    },
  );
  return {
    connectorUiState$,
    updateConnectorUiState$,
    openAddConnectorsDialog$,
    ...createConnectorNavigation(chatAccess, {
      connectorUiState$,
      updateConnectorUiState$,
      triggerElement$,
    }),
    setPopoverOpen$,
    openAccountManager$,
    triggerElement$,
    setTriggerRef$,
  };
}

export function createComposerConnectorSignals(): ComposerConnectorSignals {
  const chatAccess = createChatConnectorAccessSignals();
  const addDialogSearch = createDebouncedConnectorKeyword();
  const ui = createConnectorUiSignals(chatAccess, addDialogSearch);
  const addDialogKeyword$ = computed((get) => {
    return get(ui.connectorUiState$).addDialogSearch;
  });
  const addDialogCategory$ = computed((get) => {
    return get(ui.connectorUiState$).directoryCategory;
  });
  const searchedCatalog$ = relatedConnectorCatalog(
    addDialogSearch.debouncedFor(addDialogKeyword$),
  );
  /**
   * A chosen category is fetched by name, so the directory holds all of it.
   * The browse response carries a slice per category, which is what the
   * shelves want and what a category page must not settle for: the count the
   * chip offers on the way in is the number this has to deliver.
   */
  const categoryCatalog$ = relatedConnectorCatalog(
    emptyCatalogKeyword$,
    addDialogCategory$,
  );
  const addDialogBrowseCatalog$ = computed(async (get) => {
    return get(ui.connectorUiState$).showAddDialog
      ? await get(browseCatalog$)
      : null;
  });
  const addDialogCatalog$ = computed(async (get) => {
    if (!get(ui.connectorUiState$).showAddDialog) {
      return null;
    }
    if (get(addDialogKeyword$).trim()) {
      return await get(searchedCatalog$);
    }
    if (get(addDialogCategory$)) {
      return await get(categoryCatalog$);
    }
    return await get(addDialogBrowseCatalog$);
  });
  const addDialogCatalogItems$ = computed(async (get) => {
    return (
      (await get(addDialogCatalog$))?.connectors.map(withConnectorCompletion) ??
      []
    );
  });
  const addDialogCustomConnectors$ = computed(async (get) => {
    const uiState = get(ui.connectorUiState$);
    if (!uiState.showAddDialog && !uiState.selectedCustomConnectorId) {
      return [];
    }
    return await get(customConnectors$);
  });
  return {
    addDialogCatalog$,
    addDialogBrowseCatalog$,
    addDialogCatalogItems$,
    addDialogCustomConnectors$,
    ...ui,
    ...createConnectorUiSelectors(ui.connectorUiState$),
    chatAccess,
  };
}
