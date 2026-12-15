import { servingCatalogCondition } from "./catalog-generation";
import { connectorCatalogEntryColumns } from "@okouai/connectors/connector-catalog/entry-columns";
import { command } from "ccstate";
import { eq, sql } from "drizzle-orm";
import {
  connectorCatalog,
  connectorCatalogEntries,
  connectorCatalogVersions,
} from "@okouai/db/runtime/connector-catalog";
import type { ConnectorCatalogArtifact } from "@okouai/connectors/connector-catalog/artifacts/artifacts";
import { nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
const IMMUTABLE_CATALOG_ENTRY_INSERT_BATCH_SIZE = 100;

export const immutableCatalogHash$ = command(
  async ({ get }, signal: AbortSignal): Promise<string | null> => {
    signal.throwIfAborted();
    const [current] = await get(db$)
      .select({ hash: connectorCatalog.hash })
      .from(connectorCatalog)
      .where(servingCatalogCondition());
    signal.throwIfAborted();
    return current?.hash ?? null;
  },
);

// Bundle preparation fills additive metadata before pointer publication or on an unchanged
// sync. Interrupted preparation leaves a partial generation that a retry at the
// same hash reuses; immutable catalog fields captured by readers never change.
export const prepareImmutableCatalogEntries$ = command(
  async (
    { set },
    args: {
      readonly artifact: Pick<ConnectorCatalogArtifact, "connectors">;
      readonly definitions?: ReadonlyMap<
        string,
        import("@okouai/connectors/connector-catalog/artifacts/v5").CatalogPermissionDefinition
      >;
      readonly hash: string;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const db = set(writeDb$);
    signal.throwIfAborted();
    // Republish and pruning contend on this same business key. If pruning
    // won, its entries are already gone before we look for reusable slugs.
    const createdAt = nowDate();
    await db
      .insert(connectorCatalogVersions)
      .values({ hash: args.hash, createdAt })
      .onConflictDoUpdate({
        target: connectorCatalogVersions.hash,
        set: {
          createdAt: sql`coalesce(${connectorCatalogVersions.createdAt}, excluded.created_at)`,
          retiredAt: null,
        },
      });
    signal.throwIfAborted();
    const existing = await db
      .select({ slug: connectorCatalogEntries.slug })
      .from(connectorCatalogEntries)
      .where(eq(connectorCatalogEntries.hash, args.hash));
    signal.throwIfAborted();
    const existingSlugs = new Set(
      existing.map((entry) => {
        return entry.slug;
      }),
    );
    const missing = args.artifact.connectors.filter((entry) => {
      return !existingSlugs.has(entry.slug);
    });
    if (missing.length === 0) {
      return;
    }
    // Bounded multi-row statements keep a cold ~4,600-entry generation from
    // paying one database round trip per entry. Each batch is independently
    // idempotent; batches follow publication order for every preparer.
    for (
      let offset = 0;
      offset < missing.length;
      offset += IMMUTABLE_CATALOG_ENTRY_INSERT_BATCH_SIZE
    ) {
      await db
        .insert(connectorCatalogEntries)
        .values(
          missing
            .slice(offset, offset + IMMUTABLE_CATALOG_ENTRY_INSERT_BATCH_SIZE)
            .map((connector) => {
              return {
                hash: args.hash,
                slug: connector.slug,
                ...connectorCatalogEntryColumns(connector),
                permissionDefinition:
                  args.definitions?.get(connector.slug) ?? null,
              };
            }),
        )
        .onConflictDoNothing();
      signal.throwIfAborted();
    }
  },
);
