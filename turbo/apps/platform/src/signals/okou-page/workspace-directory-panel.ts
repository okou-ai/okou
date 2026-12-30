import { command, computed, state } from "ccstate";
import { uuid } from "zod";
import {
  panelSession$,
  type PanelSession,
} from "../chat-page/panel-location.ts";
import { refreshWorkspaceLayout$ } from "../chat-page/workspace-layout.ts";
import { apiClient$ } from "../api-client.ts";
import { readCatalogDetail } from "../artifacts-page/create-artifact-catalog-signals.ts";
import { connectorCatalogItemForSlug } from "../external/connectors.ts";
import { panelSearchParams$ } from "../route.ts";
import { panelConnectorSlug$ } from "./settings/connector-access-management.ts";

export const panelConnector$ = connectorCatalogItemForSlug(panelConnectorSlug$);

export const sharedThreadPreview$ = computed(async (get) => {
  const id = uuid().safeParse(get(panelSearchParams$).get("pnl_artifactId"));
  if (!id.success) {
    return null;
  }
  const detail = await readCatalogDetail(get(apiClient$), id.data);
  return detail?.kind === "shared-thread" ? detail : null;
});

// Hiding the current owner preserves its view. Opening a different resource
// always starts with the normal split, including on Back/Forward.
const fullscreenOwner$ = state<PanelSession | null>(null);
export const directoryFullscreen$ = computed((get) => {
  const owner = get(fullscreenOwner$);
  return owner !== null && get(panelSession$) === owner;
});
export const toggleDirectoryFullscreen$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    const owner = get(panelSession$);
    if (!owner) {
      return;
    }
    set(fullscreenOwner$, get(directoryFullscreen$) ? null : owner);
    await set(refreshWorkspaceLayout$, signal);
  },
);
