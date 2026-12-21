import {
  catalogIdentityColumns,
  currentCatalogSchema,
} from "./connector-catalog-columns";
import { connectorCatalog } from "@okouai/db/runtime/connector-catalog";
import { command, computed } from "ccstate";

import { db$ } from "../external/db";

const { schemaVersion, hash } = catalogIdentityColumns;

export const acceptedConnectorCatalogRelease$ = computed(async (get) => {
  const [catalog] = await get(db$)
    .select({
      schemaVersion,
      hash,
      catalogVersion: connectorCatalog.catalogVersion,
    })
    .from(connectorCatalog)
    .where(currentCatalogSchema);
  return catalog ?? null;
});

// Seed verification reads the committed identity after switching the pointer.
export const readPublishedCatalogIdentity$ = command(
  async ({ get }, signal: AbortSignal) => {
    signal.throwIfAborted();
    const [published] = await get(db$)
      .select({
        schemaVersion,
        hash,
      })
      .from(connectorCatalog)
      .where(currentCatalogSchema);
    signal.throwIfAborted();
    return published ?? null;
  },
);
