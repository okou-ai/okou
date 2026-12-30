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
  openCustomConnectorEditDialog$,
  openCustomConnectorShare$,
} from "./settings/custom-connectors.ts";
import { setConnectorAccessManagement$ } from "./settings/connector-access-management.ts";
import {
  directorySearch$,
  openDirectoryResource$,
} from "./workspace-directory.ts";

// Discovery belongs to this dialog, independent of both the sidebar query
// and any filters on a /connectors page behind it.
const keyword$ = state("");
const category$ = state<string | null>(null);
const limit$ = state(30);
const search = createDebouncedCatalogKeyword();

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

export const resetConnectorPicker$ = command(({ get, set }) => {
  set(search.cancel$);
  set(keyword$, get(directorySearch$).trim());
  set(category$, null);
  set(limit$, 30);
});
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
    preview = false,
  ) => {
    if (preview) {
      set(openDirectoryResource$, {
        type: "connector",
        connectorSlug: connector.slug,
      });
    } else {
      set(setSidebarDrawerOpen$, false);
    }
    set(openBuiltinAccountManager$, connector, signal);
  },
);

export const manageWorkspacePermissions$ = command(
  (
    { set },
    slug: PlatformConnectorCatalogStatusItem["slug"],
    inPanel: boolean,
  ) => {
    if (!inPanel) {
      set(openDirectoryResource$, { type: "connector", connectorSlug: slug });
    }
    set(setConnectorAccessManagement$, slug, true);
  },
);

export const manageWorkspaceCustomConnector$ = command(
  (
    { set },
    connector: CustomConnectorResponse,
    action: "accounts" | "edit" | "share",
    signal: AbortSignal,
  ) => {
    set(setSidebarDrawerOpen$, false);
    if (action === "accounts") {
      set(openCustomAccountManager$, connector, signal);
    } else if (action === "edit") {
      set(openCustomConnectorEditDialog$, connector);
    } else {
      set(openCustomConnectorShare$, connector);
    }
  },
);
