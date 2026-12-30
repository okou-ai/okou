import { command, computed } from "ccstate";
import { uuid } from "zod";
import { refreshWorkspaceLayout$ } from "../chat-page/workspace-layout.ts";
import { apiClient$ } from "../api-client.ts";
import { readCatalogDetail } from "../artifacts-page/create-artifact-catalog-signals.ts";
import { connectorCatalogItemForSlug } from "../external/connectors.ts";
import {
  panelSearchParams$,
  panelRouteParams$,
  replacePanelParams$,
} from "../route.ts";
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

export const directoryFullscreen$ = computed((get) => {
  return get(panelRouteParams$).get("pnl_fullscreen") === "1";
});

export const toggleDirectoryFullscreen$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    const params = new URLSearchParams(get(panelRouteParams$));
    if (get(directoryFullscreen$)) {
      params.delete("pnl_fullscreen");
    } else {
      params.set("pnl_fullscreen", "1");
    }
    set(replacePanelParams$, params);
    await set(refreshWorkspaceLayout$, signal);
  },
);
