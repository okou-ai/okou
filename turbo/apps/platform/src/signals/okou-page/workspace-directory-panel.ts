import { command, computed } from "ccstate";
import { uuid } from "zod";
import { refreshWorkspaceLayout$ } from "../chat-page/workspace-layout.ts";
import { favoritePreview$ } from "../artifacts-page/artifact-location.ts";
import { createCatalogSelectionSignals } from "../artifacts-page/create-artifact-catalog-signals.ts";
import { connectorCatalogItemForSlug } from "../external/connectors.ts";
import {
  panelSearchParams$,
  panelRouteParams$,
  replacePanelParams$,
} from "../route.ts";
import { panelConnectorSlug$ } from "./settings/connector-access-management.ts";

export const panelConnector$ = connectorCatalogItemForSlug(panelConnectorSlug$);

const sharedThreadSelection = createCatalogSelectionSignals(
  computed((get) => {
    return (
      uuid().safeParse(get(panelSearchParams$).get("pnl_artifactId")).data ??
      null
    );
  }),
  { favoritePreview$ },
);

export const sharedThreadPreview$ = computed(async (get) => {
  const detail = await get(sharedThreadSelection.selectedArtifactDetail$);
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
