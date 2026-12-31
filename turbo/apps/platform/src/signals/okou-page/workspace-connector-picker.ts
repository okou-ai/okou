import { command, computed, state } from "ccstate";
import {
  createDebouncedCatalogKeyword,
  relatedConnectorCatalog,
} from "../external/connectors.ts";
import type { PlatformConnectorCatalogStatusItem } from "../connector-domain.ts";
import type { CustomConnectorResponse } from "@okouai/api-contracts/contracts/custom-connectors";
import { setSidebarDrawerOpen$ } from "./nav.ts";
import {
  openBuiltinAccountManager$,
  openCustomAccountManager$,
} from "./settings/connector-account-dialogs.ts";
import {
  openCustomConnectorDeleteDialog$,
  openCustomConnectorEditDialog$,
  openCustomConnectorShare$,
} from "./settings/custom-connectors.ts";
import { setConnectorAccessManagement$ } from "./settings/connector-access-management.ts";
import { sidebarSection$ } from "../route.ts";
import { directorySearch$ } from "./workspace-directory.ts";

// Discovery belongs to this dialog, independent of both the sidebar query
// and any filters on a /connectors page behind it.
const open$ = state(false);
const keyword$ = state("");
const category$ = state<string | null>(null);
const limit$ = state(30);
const search = createDebouncedCatalogKeyword();

export const connectorPickerOpen$ = computed((get) => {
  return get(open$);
});
export const pickerKeyword$ = computed((get) => {
  return get(keyword$);
});
export const pickerCategory$ = computed((get) => {
  return get(category$);
});
export const pickerLimit$ = computed((get) => {
  return get(limit$);
});
export const pickerCatalog$ = relatedConnectorCatalog(
  search.debouncedFor(pickerKeyword$),
  pickerCategory$,
);

export const changeConnectorPickerOpen$ = command(
  ({ get, set }, open: boolean) => {
    set(open$, open);
    set(search.cancel$);
    if (!open) {
      return;
    }
    set(
      keyword$,
      get(sidebarSection$) === "connectors" ? get(directorySearch$).trim() : "",
    );
    set(category$, null);
    set(limit$, 30);
  },
);
export const searchConnectorPicker$ = command(
  ({ set }, keyword: string, signal: AbortSignal) => {
    if (keyword.trim()) {
      set(search.scheduleKeyword$, keyword, signal);
    } else {
      set(search.cancel$);
    }
    set(keyword$, keyword);
    set(limit$, 30);
  },
);
export const selectPickerCategory$ = command(
  ({ set }, category: string | null) => {
    set(category$, category);
    set(limit$, 30);
  },
);
export const showMorePickerResults$ = command(({ get, set }) => {
  set(limit$, get(limit$) + 30);
});

export const manageWorkspaceConnector$ = command(
  (
    { set },
    connector: PlatformConnectorCatalogStatusItem,
    signal: AbortSignal,
  ) => {
    set(setSidebarDrawerOpen$, false);
    set(openBuiltinAccountManager$, connector, signal);
  },
);

export const manageWorkspacePermissions$ = command(
  ({ set }, slug: PlatformConnectorCatalogStatusItem["slug"]) => {
    set(setSidebarDrawerOpen$, false);
    set(setConnectorAccessManagement$, slug);
  },
);

export const manageWorkspaceCustomConnector$ = command(
  (
    { set },
    connector: CustomConnectorResponse,
    action: "accounts" | "edit" | "share" | "delete",
    signal: AbortSignal,
  ) => {
    set(setSidebarDrawerOpen$, false);
    if (action === "accounts") {
      set(openCustomAccountManager$, connector, signal);
    } else if (action === "edit") {
      set(openCustomConnectorEditDialog$, connector);
    } else if (action === "share") {
      set(openCustomConnectorShare$, connector);
    } else if (connector.access?.owner) {
      set(openCustomConnectorDeleteDialog$, connector);
    }
  },
);
