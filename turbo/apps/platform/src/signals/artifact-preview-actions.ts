import { computed } from "ccstate";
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

export const unresolvedArtifactPreviewAction$ = computed(() => {
  return undefined;
});
