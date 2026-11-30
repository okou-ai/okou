import { computed, type Computed } from "ccstate";
import { and, eq, inArray, sql } from "drizzle-orm";
import { performance } from "node:perf_hooks";
import {
  connectorCatalog,
  connectorCatalogEntries,
} from "@okouai/db/runtime/connector-catalog";
import { SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION } from "@okouai/connectors/connector-catalog/artifacts/artifacts";
import type { ConnectorSlug } from "@okouai/api-contracts/contracts/connector-identity";
import type { ContentBundle } from "@okouai/api-contracts/contracts/content-bundle";
import {
  withPgPoolAcquisitionCapture,
  withPgQueryExecutionCapture,
  type PgPoolAcquisitionCapture,
  type PgQueryExecutionCapture,
} from "../../lib/db-instrumentation";
import { nullableDriverValueDecoder } from "../../lib/db-structured-result";
import { now } from "../../lib/time";
import { db$ } from "../external/db";
import type { ApiDispatchTimingObservation } from "./api-dispatch-timing.service";
import {
  connectorCatalogExecutableCapabilityState,
  evaluateConnectorCatalogCompatibility,
} from "./connector-catalog-compatibility.service";
import {
  connectorRuntimeCatalogDetail,
  materializeConnectorRuntimeLookup,
  uniqueSortedConnectorSlugs,
  type ConnectorRuntimeLookup,
  type ConnectorExecutionRuntimeSelection,
} from "./connector-catalog-runtime.service";
import { catalogIdentityFromCapture } from "./connector-catalog-view";
import {
  connectorCatalogExecutionColumns,
  materializeConnectorCatalogExecutionRow,
  type ConnectorCatalogExecutionConnector,
} from "./connector-catalog-columns";

export interface ImmutableConnectorCatalogCapture {
  readonly schemaVersion: number;
  readonly hash: string;
}

export interface ImmutableConnectorRuntimeSelection extends ConnectorRuntimeLookup {
  readonly capturedCatalog: ImmutableConnectorCatalogCapture;
  readonly catalogIdentity: {
    readonly schemaVersion: number;
    readonly hash: string;
    readonly capabilityDigest: string;
  };
}

/**
 * A requested slug with no entry at the captured hash is left absent, exactly
 * as if the user had never authorized it: a delisted connector cannot be
 * disconnected, so no reader may fail on it. Metadata-only dependencies never
 * grant execution.
 */
interface SelectionInput {
  readonly requestedConnectorSlugs: readonly ConnectorSlug[];
  readonly metadataConnectorSlugs?: readonly ConnectorSlug[];
  readonly capturedCatalog?: ImmutableConnectorCatalogCapture;
}

interface CapturedEntries {
  readonly input: SelectionInput;
  readonly capturedCatalog: ImmutableConnectorCatalogCapture;
  readonly entries: readonly ConnectorCatalogExecutionConnector[];
}

const catalogIdentityColumns = Object.freeze({
  schemaVersion: connectorCatalog.schemaVersion,
  hash: connectorCatalog.hash,
});
const supportedCatalogSchema = eq(
  connectorCatalog.schemaVersion,
  SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION,
);

function catalogEntrySlugIsIn(slugs: readonly ConnectorSlug[]) {
  return sql`${connectorCatalogEntries.slug} = ANY(${sql.param(slugs)}::text[])`;
}

function currentCatalogEntryMatch(slugs: readonly ConnectorSlug[]) {
  return and(
    eq(connectorCatalogEntries.hash, connectorCatalog.hash),
    catalogEntrySlugIsIn(slugs),
  );
}

function requireSupportedCapture(
  captured: ImmutableConnectorCatalogCapture | undefined,
): ImmutableConnectorCatalogCapture {
  if (captured === undefined) {
    throw new Error("Immutable connector catalog current is missing");
  }
  if (captured.schemaVersion !== SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION) {
    throw new Error("Immutable connector catalog schema is unsupported");
  }
  return captured;
}

/** Capture the pointer and requested union in one database statement. */
function capturedEntries(
  input$: Computed<Promise<SelectionInput>>,
): Computed<Promise<CapturedEntries>>;
function capturedEntries(
  input$: Computed<Promise<SelectionInput | null>>,
): Computed<Promise<CapturedEntries | null>>;
function capturedEntries(
  input$: Computed<Promise<SelectionInput | null>>,
): Computed<Promise<CapturedEntries | null>> {
  return computed(async (get) => {
    const input = await get(input$);
    if (!input) {
      return null;
    }
    const slugs = uniqueSortedConnectorSlugs([
      ...input.requestedConnectorSlugs,
      ...(input.metadataConnectorSlugs ?? []),
    ]);
    const db = get(db$);
    let captured = input.capturedCatalog;
    const rows =
      captured === undefined
        ? await db
            .select({
              current: catalogIdentityColumns,
              entry: connectorCatalogExecutionColumns,
            })
            .from(connectorCatalog)
            .leftJoin(connectorCatalogEntries, currentCatalogEntryMatch(slugs))
            .where(supportedCatalogSchema)
        : await db
            .select({
              slug: connectorCatalogExecutionColumns.slug,
              authMethods: connectorCatalogExecutionColumns.authMethods,
              mcp: connectorCatalogExecutionColumns.mcp,
              label: connectorCatalogExecutionColumns.label,
              skillSourceVersionId:
                connectorCatalogExecutionColumns.skillSourceVersionId,
              firewall: connectorCatalogExecutionColumns.firewall,
            })
            .from(connectorCatalogEntries)
            .where(
              and(
                eq(connectorCatalogEntries.hash, captured.hash),
                inArray(connectorCatalogEntries.slug, [...slugs]),
              ),
            );
    const entries = new Map<string, ConnectorCatalogExecutionConnector>();
    for (const row of rows) {
      if ("current" in row) {
        captured = row.current;
        if (row.entry !== null) {
          entries.set(
            row.entry.slug,
            materializeConnectorCatalogExecutionRow(row.entry),
          );
        }
      } else {
        entries.set(row.slug, materializeConnectorCatalogExecutionRow(row));
      }
    }
    return {
      input,
      capturedCatalog: requireSupportedCapture(captured),
      entries: slugs.flatMap((slug) => {
        const entry = entries.get(slug);
        return entry === undefined ? [] : [entry];
      }),
    };
  });
}

export function createImmutableConnectorRuntimeSelection(
  input$: Computed<Promise<SelectionInput>>,
): Computed<Promise<ImmutableConnectorRuntimeSelection>>;
export function createImmutableConnectorRuntimeSelection(
  input$: Computed<Promise<SelectionInput | null>>,
): Computed<Promise<ImmutableConnectorRuntimeSelection | null>>;
export function createImmutableConnectorRuntimeSelection(
  input$: Computed<Promise<SelectionInput | null>>,
): Computed<Promise<ImmutableConnectorRuntimeSelection | null>> {
  const source$ = capturedEntries(input$);
  return computed(async (get) => {
    const source = await get(source$);
    return source ? materializeImmutableSelection(source.input, source) : null;
  });
}

/**
 * An agent can keep a connector whose entry has left the catalog; the Run
 * launches without it instead of failing.
 */
interface CatalogRequest {
  readonly runtimeConnectorSlugs: readonly ConnectorSlug[];
  readonly metadataConnectorSlugs: readonly ConnectorSlug[];
}

interface CatalogSkillPublication {
  readonly bundle: ContentBundle | null;
  readonly sourceVersionId: string | null;
}

export interface RunConnectorCatalogCapture {
  readonly catalog: ConnectorExecutionRuntimeSelection;
  readonly skillPublications: ReadonlyMap<string, CatalogSkillPublication>;
  readonly query: ApiDispatchTimingObservation & {
    readonly requestedSlugCount: number;
    readonly returnedEntryCount: number;
    readonly databaseTiming: Readonly<Record<string, string | number>>;
  };
}

export function createRunConnectorCatalogCapture(
  requested$: Computed<Promise<CatalogRequest | null>>,
): Computed<Promise<RunConnectorCatalogCapture | null>> {
  return computed(async (get) => {
    const requested = await get(requested$);
    if (!requested) {
      return null;
    }
    const { runtimeConnectorSlugs, metadataConnectorSlugs } = requested;
    const slugs = uniqueSortedConnectorSlugs([
      ...runtimeConnectorSlugs,
      ...metadataConnectorSlugs,
    ]);
    const db = get(db$);
    // Metadata-only entries supply runtime metadata without exposing a skill
    // publication. Keep the publication on the same row as its logical source.
    const runtimeSlug = catalogEntrySlugIsIn(runtimeConnectorSlugs);
    const pool: PgPoolAcquisitionCapture = { acquisitions: [] };
    const client: PgQueryExecutionCapture = { executions: [] };
    const startedAt = performance.now();
    const statement = db
      .select({
        current: catalogIdentityColumns,
        entry: connectorCatalogExecutionColumns,
        skillPublication: {
          bundle:
            sql`CASE WHEN ${runtimeSlug} THEN ${connectorCatalogEntries.skillContentBundle} END`.mapWith(
              nullableDriverValueDecoder(
                connectorCatalogEntries.skillContentBundle,
              ),
            ),
          sourceVersionId:
            sql`CASE WHEN ${runtimeSlug} THEN ${connectorCatalogEntries.skillContentBundleSourceVersionId} END`.mapWith(
              nullableDriverValueDecoder(
                connectorCatalogEntries.skillContentBundleSourceVersionId,
              ),
            ),
        },
      })
      .from(connectorCatalog)
      .leftJoin(connectorCatalogEntries, currentCatalogEntryMatch(slugs))
      .where(supportedCatalogSchema);
    const rows = await withPgPoolAcquisitionCapture(pool, () => {
      return withPgQueryExecutionCapture(client, async () => {
        return await statement;
      });
    });
    const durationMs = performance.now() - startedAt;
    const finishedAt = now();
    const capturedCatalog = requireSupportedCapture(rows[0]?.current);
    const bySlug = new Map<string, ConnectorCatalogExecutionConnector>();
    const skillPublications = new Map<string, CatalogSkillPublication>();
    for (const { entry, skillPublication } of rows) {
      if (entry === null) {
        continue;
      }
      bySlug.set(entry.slug, materializeConnectorCatalogExecutionRow(entry));
      if (skillPublication.sourceVersionId !== null) {
        skillPublications.set(entry.slug, skillPublication);
      }
    }
    const selection = materializeImmutableSelection(
      {
        requestedConnectorSlugs: runtimeConnectorSlugs,
        metadataConnectorSlugs,
      },
      {
        capturedCatalog,
        entries: slugs.flatMap((slug) => {
          const entry = bySlug.get(slug);
          return entry === undefined ? [] : [entry];
        }),
      },
    );
    const { acquisitions } = pool;
    const { executions } = client;
    const checkout = acquisitions.length === 1 ? acquisitions[0] : undefined;
    const query = executions.length === 1 ? executions[0] : undefined;
    return {
      catalog: {
        ...selection,
        catalogIdentity: catalogIdentityFromCapture(
          selection.capturedCatalog,
          selection.catalogIdentity.capabilityDigest,
        ),
      },
      skillPublications,
      query: {
        durationMs,
        finishedAt,
        requestedSlugCount: slugs.length,
        returnedEntryCount: bySlug.size,
        databaseTiming: {
          db_pool_acquire_count: acquisitions.length,
          db_client_call_count: executions.length,
          ...(checkout
            ? {
                db_pool_acquire_ms: checkout.durationMs,
                db_pool_acquire_path: checkout.path,
              }
            : {}),
          ...(query ? { db_client_call_ms: query.durationMs } : {}),
          ...(checkout && query
            ? {
                // The driver call includes network and driver decoding. The
                // remainder includes query construction, ORM mapping and overhead.
                catalog_api_remainder_ms: Math.max(
                  0,
                  durationMs - checkout.durationMs - query.durationMs,
                ),
              }
            : {}),
        },
      },
    };
  });
}

function materializeImmutableSelection(
  input: SelectionInput,
  {
    capturedCatalog,
    entries,
  }: Pick<CapturedEntries, "capturedCatalog" | "entries">,
): ImmutableConnectorRuntimeSelection {
  const capability = connectorCatalogExecutableCapabilityState();
  const filtered = evaluateConnectorCatalogCompatibility({
    artifact: { connectors: [...entries] },
    capability,
  });
  return {
    ...materializeConnectorRuntimeLookup({
      catalogIdentity: catalogIdentityFromCapture(
        capturedCatalog,
        capability.digest,
      ),
      connectors: entries,
      catalogDetailForConnector: connectorRuntimeCatalogDetail,
      filteredMethodKeys: new Set(
        filtered.map((method) => {
          return `${method.connectorSlug}\0${method.authMethodId}`;
        }),
      ),
      runtimeConnectorSlugs: uniqueSortedConnectorSlugs(
        input.requestedConnectorSlugs,
      ),
      metadataConnectorSlugs: uniqueSortedConnectorSlugs(
        input.metadataConnectorSlugs ?? [],
      ),
    }),
    capturedCatalog,
    catalogIdentity: {
      schemaVersion: capturedCatalog.schemaVersion,
      hash: capturedCatalog.hash,
      capabilityDigest: capability.digest,
    },
  };
}
