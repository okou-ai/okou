import { createArtifactCatalogSidebarSignals } from "./artifact-catalog-sidebar.ts";
import { createArtifactCatalogSignals } from "./create-artifact-catalog-signals.ts";

/** Panel detail reads stay independent of the page filters and pagination. */
export const pageCatalog = createArtifactCatalogSignals();
export const artifactCatalogSidebar = createArtifactCatalogSidebarSignals(
  createArtifactCatalogSignals(),
);
