import { computed, type Computed } from "ccstate";
import { and, eq, inArray, sql } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { performance } from "node:perf_hooks";
import { number, object, string } from "zod";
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
import {
  nullableDriverValueDecoder,
  zodDriverValueDecoder,
} from "../../lib/db-structured-result";
import { singleton } from "../../lib/singleton";
import { now } from "../../lib/time";
import { db$ } from "../external/db";
import type { ApiDispatchTimingObservation } from "./api-dispatch-timing.service";
import {
  connectorCatalogExecutableCapabilityState,
  evaluateConnectorCatalogCompatibility,
} from "./connector-catalog-compatibility.service";
import {
  connectorRuntimeCatalogDetail,
  materializeConnectorRuntimeConnector,
  materializeConnectorRuntimeLookup,
  uniqueSortedConnectorSlugs,
  type ConnectorRuntimeCatalogDetail,
  type ConnectorRuntimeConnector,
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
const catalogIdentityDecoder = zodDriverValueDecoder(
  object({
    schemaVersion: number().int(),
    hash: string(),
  }),
);

/** Scalar subquery capturing the active catalog generation pointer alongside bootstrap reads. */
export function currentConnectorCatalogIdentityColumn() {
  const statement = new QueryBuilder()
    .select({
      payload: sql`jsonb_build_object(
        'schemaVersion', ${connectorCatalog.schemaVersion},
        'hash', ${connectorCatalog.hash}
      )`.mapWith(catalogIdentityDecoder),
    })
    .from(connectorCatalog)
    .where(supportedCatalogSchema)
    .limit(1);
  return sql`(${statement})`.mapWith(
    nullableDriverValueDecoder(catalogIdentityDecoder),
  );
}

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
  readonly capturedCatalog: ImmutableConnectorCatalogCapture | null;
}

interface CatalogSkillPublication {
  readonly bundle: ContentBundle | null;
  readonly sourceVersionId: string | null;
}

interface CachedRunCatalogEntry {
  readonly execution: ConnectorCatalogExecutionConnector;
  readonly runtimeConnector: ConnectorRuntimeConnector<ConnectorRuntimeCatalogDetail>;
  readonly skillPublication: CatalogSkillPublication | null;
}

interface RunCatalogGenerationCache {
  readonly entries: Map<ConnectorSlug, CachedRunCatalogEntry | null>;
  absentCount: number;
}

const MAX_CACHED_ABSENT_SLUGS = 512;

const runCatalogEntryCache = singleton(
  (): {
    key: string | undefined;
    generation: RunCatalogGenerationCache;
  } => {
    return {
      key: undefined,
      generation: { entries: new Map(), absentCount: 0 },
    };
  },
);

function generationCacheForCatalog(
  capturedCatalog: ImmutableConnectorCatalogCapture,
  capabilityDigest: string,
): RunCatalogGenerationCache {
  const key = [
    capturedCatalog.schemaVersion,
    capturedCatalog.hash,
    capabilityDigest,
  ].join("\0");
  const cache = runCatalogEntryCache();
  if (cache.key !== key) {
    cache.key = key;
    // In-flight captures retain their local generation map across rotations.
    cache.generation = { entries: new Map(), absentCount: 0 };
  }
  return cache.generation;
}

function isPermanentlyImmutableCatalogEntry(
  execution: ConnectorCatalogExecutionConnector,
  skillPublication: CatalogSkillPublication | null,
): boolean {
  // Bundled skills can be backfilled additively on an unchanged sync when still
  // null; avoid caching until their content bundle is populated.
  return (
    execution.skillSourceVersionId === null ||
    (skillPublication !== null &&
      skillPublication.bundle !== null &&
      skillPublication.sourceVersionId === execution.skillSourceVersionId)
  );
}

export interface RunConnectorCatalogCapture {
  readonly catalog: ConnectorExecutionRuntimeSelection;
  readonly skillPublications: ReadonlyMap<string, CatalogSkillPublication>;
  readonly query: ApiDispatchTimingObservation & {
    readonly cacheOutcome: "hit" | "partial" | "miss";
    readonly requestedSlugCount: number;
    readonly returnedEntryCount: number;
    readonly cacheHitSlugCount: number;
    readonly cacheMissSlugCount: number;
    readonly materializeMs: number;
    readonly databaseTiming: Readonly<Record<string, string | number>>;
  };
}

interface FetchedRunCatalogRow {
  readonly entry: {
    readonly slug: string;
    readonly authMethods: typeof connectorCatalogEntries.$inferSelect.authMethods;
    readonly mcp: typeof connectorCatalogEntries.$inferSelect.mcp;
    readonly label: string;
    readonly skillSourceVersionId: string | null;
    readonly firewall: typeof connectorCatalogEntries.$inferSelect.firewall;
  };
  readonly skillPublication: CatalogSkillPublication;
}

function readGenerationCacheEntries(
  generation: RunCatalogGenerationCache,
  slugs: readonly ConnectorSlug[],
): {
  readonly resolvedBySlug: Map<ConnectorSlug, CachedRunCatalogEntry>;
  readonly missingSlugs: ConnectorSlug[];
  readonly cacheHitSlugCount: number;
} {
  const resolvedBySlug = new Map<ConnectorSlug, CachedRunCatalogEntry>();
  const missingSlugs: ConnectorSlug[] = [];
  let cacheHitSlugCount = 0;
  for (const slug of slugs) {
    if (generation.entries.has(slug)) {
      cacheHitSlugCount += 1;
      const cached = generation.entries.get(slug);
      if (cached !== null && cached !== undefined) {
        resolvedBySlug.set(slug, cached);
      }
    } else {
      missingSlugs.push(slug);
    }
  }
  return { resolvedBySlug, missingSlugs, cacheHitSlugCount };
}

function catalogQueryDatabaseTiming(
  queryDurationMs: number,
  pool: PgPoolAcquisitionCapture,
  client: PgQueryExecutionCapture,
): Readonly<Record<string, string | number>> {
  const { acquisitions } = pool;
  const { executions } = client;
  const checkout = acquisitions.length === 1 ? acquisitions[0] : undefined;
  const query = executions.length === 1 ? executions[0] : undefined;
  return {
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
            queryDurationMs - checkout.durationMs - query.durationMs,
          ),
        }
      : {}),
  };
}

function populateGenerationCacheFromRows(args: {
  readonly generation: RunCatalogGenerationCache;
  readonly missingSlugs: readonly ConnectorSlug[];
  readonly fetchedRows: readonly FetchedRunCatalogRow[];
  readonly capability: ReturnType<
    typeof connectorCatalogExecutableCapabilityState
  >;
  readonly resolvedBySlug: Map<ConnectorSlug, CachedRunCatalogEntry>;
}): void {
  const { generation, missingSlugs, fetchedRows, capability, resolvedBySlug } =
    args;
  const fetchedEntries: ConnectorCatalogExecutionConnector[] = [];
  const fetchedSkillBySlug = new Map<
    ConnectorSlug,
    CatalogSkillPublication | null
  >();
  for (const { entry, skillPublication } of fetchedRows) {
    const execution = materializeConnectorCatalogExecutionRow(entry);
    fetchedEntries.push(execution);
    fetchedSkillBySlug.set(
      execution.slug,
      skillPublication.sourceVersionId !== null ? skillPublication : null,
    );
  }
  const filtered = evaluateConnectorCatalogCompatibility({
    artifact: { connectors: fetchedEntries },
    capability,
  });
  const filteredMethodKeys = new Set(
    filtered.map((method) => {
      return `${method.connectorSlug}\0${method.authMethodId}`;
    }),
  );
  for (const execution of fetchedEntries) {
    const skillPublication = fetchedSkillBySlug.get(execution.slug) ?? null;
    const cachedEntry: CachedRunCatalogEntry = {
      execution,
      runtimeConnector: materializeConnectorRuntimeConnector({
        connector: execution,
        filteredMethodKeys,
        catalogDetail: connectorRuntimeCatalogDetail(execution),
      }),
      skillPublication,
    };
    resolvedBySlug.set(execution.slug, cachedEntry);
    if (isPermanentlyImmutableCatalogEntry(execution, skillPublication)) {
      generation.entries.set(execution.slug, cachedEntry);
    }
  }
  for (const slug of missingSlugs) {
    if (
      !fetchedSkillBySlug.has(slug) &&
      !generation.entries.has(slug) &&
      generation.absentCount < MAX_CACHED_ABSENT_SLUGS
    ) {
      generation.entries.set(slug, null);
      generation.absentCount += 1;
    }
  }
}

function assembleRunCatalogSelection(args: {
  readonly capturedCatalog: ImmutableConnectorCatalogCapture;
  readonly capabilityDigest: string;
  readonly slugs: readonly ConnectorSlug[];
  readonly runtimeConnectorSlugs: readonly ConnectorSlug[];
  readonly metadataConnectorSlugs: readonly ConnectorSlug[];
  readonly resolvedBySlug: ReadonlyMap<ConnectorSlug, CachedRunCatalogEntry>;
}): {
  readonly catalog: ConnectorExecutionRuntimeSelection;
  readonly skillPublications: ReadonlyMap<string, CatalogSkillPublication>;
} {
  const runtimeSlugSet = new Set(args.runtimeConnectorSlugs);
  const entries: ConnectorCatalogExecutionConnector[] = [];
  const prematerializedRuntimeConnectors = new Map<
    ConnectorSlug,
    ConnectorRuntimeConnector<ConnectorRuntimeCatalogDetail>
  >();
  const skillPublications = new Map<string, CatalogSkillPublication>();
  for (const slug of args.slugs) {
    const resolved = args.resolvedBySlug.get(slug);
    if (resolved === undefined) {
      continue;
    }
    entries.push(resolved.execution);
    if (runtimeSlugSet.has(slug)) {
      prematerializedRuntimeConnectors.set(slug, resolved.runtimeConnector);
      // Metadata-only entries supply runtime metadata without exposing a
      // skill publication.
      if (resolved.skillPublication !== null) {
        skillPublications.set(slug, resolved.skillPublication);
      }
    }
  }
  const catalogIdentity = catalogIdentityFromCapture(
    args.capturedCatalog,
    args.capabilityDigest,
  );
  const selection = materializeConnectorRuntimeLookup({
    catalogIdentity,
    connectors: entries,
    catalogDetailForConnector: connectorRuntimeCatalogDetail,
    filteredMethodKeys: new Set<string>(),
    prematerializedRuntimeConnectors,
    runtimeConnectorSlugs: uniqueSortedConnectorSlugs(
      args.runtimeConnectorSlugs,
    ),
    metadataConnectorSlugs: uniqueSortedConnectorSlugs(
      args.metadataConnectorSlugs,
    ),
  });
  return {
    catalog: { ...selection, catalogIdentity },
    skillPublications,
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
    const capturedCatalog = requireSupportedCapture(
      requested.capturedCatalog ?? undefined,
    );
    const { runtimeConnectorSlugs, metadataConnectorSlugs } = requested;
    const slugs = uniqueSortedConnectorSlugs([
      ...runtimeConnectorSlugs,
      ...metadataConnectorSlugs,
    ]);
    const capability = connectorCatalogExecutableCapabilityState();
    const generation = generationCacheForCatalog(
      capturedCatalog,
      capability.digest,
    );
    const { resolvedBySlug, missingSlugs, cacheHitSlugCount } =
      readGenerationCacheEntries(generation, slugs);
    let queryDurationMs = 0;
    let queryFinishedAt = now();
    let databaseTiming: Readonly<Record<string, string | number>> = {};
    let fetchedRows: readonly FetchedRunCatalogRow[] = [];
    if (missingSlugs.length > 0) {
      const db = get(db$);
      const pool: PgPoolAcquisitionCapture = { acquisitions: [] };
      const client: PgQueryExecutionCapture = { executions: [] };
      const startedAt = performance.now();
      // Fetch the small skill bundle reference unconditionally on misses so
      // metadata-only reads also warm subsequent runtime captures.
      const statement = db
        .select({
          entry: connectorCatalogExecutionColumns,
          skillPublication: {
            bundle: connectorCatalogEntries.skillContentBundle,
            sourceVersionId:
              connectorCatalogEntries.skillContentBundleSourceVersionId,
          },
        })
        .from(connectorCatalogEntries)
        .where(
          and(
            eq(connectorCatalogEntries.hash, capturedCatalog.hash),
            catalogEntrySlugIsIn(missingSlugs),
          ),
        );
      fetchedRows = await withPgPoolAcquisitionCapture(pool, () => {
        return withPgQueryExecutionCapture(client, async () => {
          return await statement;
        });
      });
      queryDurationMs = performance.now() - startedAt;
      queryFinishedAt = now();
      databaseTiming = catalogQueryDatabaseTiming(
        queryDurationMs,
        pool,
        client,
      );
    }
    const materializeStartedAt = performance.now();
    if (missingSlugs.length > 0) {
      populateGenerationCacheFromRows({
        generation,
        missingSlugs,
        fetchedRows,
        capability,
        resolvedBySlug,
      });
    }
    const { catalog, skillPublications } = assembleRunCatalogSelection({
      capturedCatalog,
      capabilityDigest: capability.digest,
      slugs,
      runtimeConnectorSlugs,
      metadataConnectorSlugs,
      resolvedBySlug,
    });
    const materializeMs = performance.now() - materializeStartedAt;
    const cacheOutcome: RunConnectorCatalogCapture["query"]["cacheOutcome"] =
      missingSlugs.length === 0
        ? "hit"
        : cacheHitSlugCount === 0
          ? "miss"
          : "partial";
    return {
      catalog,
      skillPublications,
      query: {
        durationMs: queryDurationMs,
        finishedAt: queryFinishedAt,
        cacheOutcome,
        requestedSlugCount: slugs.length,
        returnedEntryCount: resolvedBySlug.size,
        cacheHitSlugCount,
        cacheMissSlugCount: missingSlugs.length,
        materializeMs,
        databaseTiming,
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
