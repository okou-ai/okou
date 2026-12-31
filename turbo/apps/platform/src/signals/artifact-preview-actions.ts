import { panelSession$ } from "./chat-page/panel-location.ts";
import { command, computed, state } from "ccstate";
import { connectorCatalogItemBySlug } from "./external/connectors.ts";
import type { ChatThreadArtifactGoogleDriveRecovery } from "@okouai/api-contracts/contracts/chat-threads";

const legacyDrive$ = connectorCatalogItemBySlug("google-drive");
const workspaceDrive$ = connectorCatalogItemBySlug(
  "google-workspace-drive-mcp",
);
const inactiveCatalogItem$ = computed(() => {
  return null;
});

export function artifactDriveCatalog(
  needsAccount: boolean,
  recovery: ChatThreadArtifactGoogleDriveRecovery | undefined,
) {
  if (!needsAccount || !recovery || recovery.action === "unavailable") {
    return { slug: null, item$: inactiveCatalogItem$ };
  }
  const slug = recovery.connectorSlug ?? "google-drive";
  return {
    slug,
    item$: slug === "google-drive" ? legacyDrive$ : workspaceDrive$,
  };
}

// The loading header and the loaded preview use different subtrees. Keep
// a menu the user opened across that handoff, but never across selections.
type Menu = "download" | "more";
const openMenu$ = state<{
  readonly owner: NonNullable<ReturnType<typeof panelSession$.read>>;
  readonly menu: Menu;
} | null>(null);

export const artifactPanelMenu$ = computed((get) => {
  const open = get(openMenu$);
  return open?.owner === get(panelSession$) ? open.menu : null;
});
export const closeArtifactPanelMenu$ = command(({ set }) => {
  set(openMenu$, null);
});
export const setArtifactPanelMenu$ = command(
  ({ get, set }, menu: Menu, open: boolean) => {
    const owner = get(panelSession$);
    if (owner && (open || get(artifactPanelMenu$) === menu)) {
      set(openMenu$, open ? { owner, menu } : null);
    }
  },
);
