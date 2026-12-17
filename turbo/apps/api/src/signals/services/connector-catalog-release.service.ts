import { currentCatalogSchema } from "./connector-catalog-columns";
import { connectorCatalog } from "@okouai/db/runtime/connector-catalog";
import { computed } from "ccstate";

import { db$ } from "../external/db";

export const acceptedConnectorCatalogRelease$ = computed(async (get) => {
  const [catalog] = await get(db$)
    .select({
      schemaVersion: connectorCatalog.schemaVersion,
      catalogDigest: connectorCatalog.hash,
      catalogVersion: connectorCatalog.catalogVersion,
    })
    .from(connectorCatalog)
    .where(currentCatalogSchema);
  return catalog ?? null;
});
