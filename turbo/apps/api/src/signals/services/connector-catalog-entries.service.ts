import { customConnectorVisibleTo } from "./custom-connector-access";
import { computed, type Computed } from "ccstate";
import {
  and,
  eq,
  exists,
  inArray,
  isNotNull,
  ne,
  not,
  or,
  sql,
} from "drizzle-orm";
import { alias, QueryBuilder } from "drizzle-orm/pg-core";
import { performance } from "node:perf_hooks";
import {
  array,
  literal,
  number,
  type infer as Infer,
  object,
  string,
  unknown as zUnknown,
} from "zod";
import { connectors } from "@okouai/db/runtime/connector";
import {
  connectorCatalog,
  connectorCatalogEntries,
  connectorToolRoutes,
} from "@okouai/db/runtime/connector-catalog";
import { orgCustomConnectors } from "@okouai/db/schema/org-custom-connector";
import {
  servingCatalogCondition,
  supportedCatalogGeneration,
} from "./catalog-generation";
import {
  connectorSlugSchema,
  type ConnectorSlug,
} from "@okouai/api-contracts/contracts/connector-identity";
import {
  contentBundleSchema,
  type ContentBundle,
} from "@okouai/api-contracts/contracts/content-bundle";
import {
  nullableDriverValueDecoder,
  pgTextDecoder,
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
  runtimeConnector,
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
  connectorCatalogExecutionEntryColumns,
  connectorCatalogSkillSourceVersionId,
  connectorCatalogSkillPublicationColumns,
  hasPreparedConnectorCatalogSkill,
  materializeConnectorCatalogExecutionRow,
  type ConnectorCatalogExecutionConnector,
} from "./connector-catalog-columns";
import {
  readyRunCatalogSnapshot,
  type RunCatalogSnapshot,
} from "./connector-catalog-run-snapshot.service";
import {
  contextJsonProjection,
  contextJsonRows,
  contextProjectionSchema,
} from "./context-rowset";
import { FEISHU_CUSTOM_CONNECTOR_PERMISSION_BUNDLE_REF } from "./feishu-custom-connector-permissions";
import { currentBinding, routeJoin } from "./connector-tool-route";
import type { ConnectorMember } from "./member-connector-selection";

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
const supportedCatalogSchema = servingCatalogCondition();
export const bootstrapCatalogIdentitySchema = object({
  schemaVersion: number().int(),
  hash: string(),
});
const catalogIdentityDecoder = zodDriverValueDecoder(
  bootstrapCatalogIdentitySchema,
);

export const bootstrapCatalogEntriesSchema = array(
  object({
    entry: contextProjectionSchema(connectorCatalogExecutionEntryColumns).and(
      object({
        skillSourceVersionId: string().nullable(),
      }),
    ),
    skillPublication: contextProjectionSchema(
      connectorCatalogSkillPublicationColumns,
    ),
  }),
);
const bootstrapCatalogEntriesDecoder = zodDriverValueDecoder(
  bootstrapCatalogEntriesSchema,
);

export const memberToolRoutesSchema = array(
  object({
    slug: connectorSlugSchema,
    mode: literal(["http", "tools"]).nullable(),
    source: string().nullable(),
    bundle: contentBundleSchema.nullable(),
  }),
);

// Read member routing in the same statement as the catalog pointer. Membership
// can change even on a full hit in the immutable catalog cache.
export function bootstrapMemberToolRoutesColumn(
  member: ConnectorMember,
  catalogIdentity: ReturnType<typeof bootstrapConnectorCatalogIdentityCte>,
  candidateSlugs: ReturnType<typeof bootstrapMemberCatalogSlugsCte>,
) {
  const previous = alias(connectorCatalogEntries, "previous_http_entry");
  const entries = connectorCatalogEntries;
  const routes = connectorToolRoutes;
  const views = new QueryBuilder()
    .select({
      payload: sql`jsonb_build_object(
        'slug', ${entries.slug},
        'mode', case when ${routes.mode}='http' or ${catalogIdentity.rollout}='active' then ${routes.mode} end,
        'source', ${previous.skillContentBundleSourceVersionId},
        'bundle', ${previous.skillContentBundle}
      )`
        .mapWith(zodDriverValueDecoder(zUnknown()))
        .as("payload"),
    })
    .from(catalogIdentity)
    .crossJoin(candidateSlugs)
    .innerJoin(
      entries,
      and(
        eq(entries.hash, catalogIdentity.hash),
        eq(entries.slug, candidateSlugs.slug),
        sql`${entries.permissionDefinition}->>'kind'='mcp-tools'`,
      ),
    )
    .leftJoin(
      routes,
      and(
        routeJoin(member),
        eq(routes.binding, currentBinding({ ...member, slug: entries.slug })),
      ),
    )
    .leftJoin(
      previous,
      and(
        eq(routes.mode, "http"),
        eq(previous.hash, catalogIdentity.baselineHash),
        eq(previous.slug, entries.slug),
      ),
    )
    .where(eq(catalogIdentity.schemaVersion, 5));
  return contextJsonRows(views).mapWith(
    zodDriverValueDecoder(memberToolRoutesSchema),
  );
}

/** One-row CTE capturing the active catalog generation pointer for bootstrap reads. */
export function bootstrapConnectorCatalogIdentityCte() {
  const builder = new QueryBuilder();
  return builder.$with("bootstrap_catalog_identity").as(
    builder
      .select({
        ...catalogIdentityColumns,
        baselineHash: connectorCatalog.baselineHash,
        rollout: connectorCatalog.rollout,
      })
      .from(connectorCatalog)
      .where(supportedCatalogSchema)
      .limit(1),
  );
}

/** Scalar subquery projecting the active catalog generation pointer from its CTE. */
export function bootstrapConnectorCatalogIdentityColumn(
  catalogIdentity: ReturnType<typeof bootstrapConnectorCatalogIdentityCte>,
) {
  const statement = new QueryBuilder()
    .select({
      payload: sql`jsonb_build_object(
        'schemaVersion', ${catalogIdentity.schemaVersion},
        'hash', ${catalogIdentity.hash}
      )`.mapWith(catalogIdentityDecoder),
    })
    .from(catalogIdentity)
    .limit(1);
  return sql`(${statement})`.mapWith(
    nullableDriverValueDecoder(catalogIdentityDecoder),
  );
}

/** CTE collecting a member's builtin connector slugs and custom permission-bundle dependency slugs. */
export function bootstrapMemberCatalogSlugsCte(member: ConnectorMember) {
  const { userId, orgId } = member;
  const builder = new QueryBuilder();
  const builtinSlugs = builder
    .select({
      slug: connectors.connectorSlug,
    })
    .from(connectors)
    .where(
      and(
        eq(connectors.orgId, orgId),
        eq(connectors.userId, userId),
        isNotNull(connectors.connectorSlug),
      ),
    );
  const customBundleSlugs = builder
    .select({
      slug: sql`substring(${orgCustomConnectors.permissionBundleRef} from '^builtin:([^@]+)@1$')`
        .mapWith(nullableDriverValueDecoder(pgTextDecoder))
        .as("slug"),
    })
    .from(orgCustomConnectors)
    .where(
      and(
        eq(orgCustomConnectors.orgId, orgId),
        customConnectorVisibleTo(userId),
        eq(orgCustomConnectors.enabled, true),
        isNotNull(orgCustomConnectors.permissionBundleRef),
        ne(
          orgCustomConnectors.permissionBundleRef,
          FEISHU_CUSTOM_CONNECTOR_PERMISSION_BUNDLE_REF,
        ),
        sql`${orgCustomConnectors.permissionBundleRef} ~ '^builtin:([^@]+)@1$'`,
        exists(
          builder
            .select({ id: connectors.id })
            .from(connectors)
            .where(
              and(
                eq(connectors.orgId, orgId),
                eq(connectors.userId, userId),
                eq(connectors.customConnectorId, orgCustomConnectors.id),
              ),
            ),
        ),
      ),
    );
  return builder
    .$with("bootstrap_catalog_slugs")
    .as(builtinSlugs.union(customBundleSlugs));
}

/**
 * Scalar JSONB rowset folding uncached connector catalog entries into the
 * bootstrap environment read. Filtering candidate slugs before joining
 * `connector_catalog_entries` keeps full cache hits at zero PK probes.
 */
export function bootstrapConnectorCatalogEntriesColumn(args: {
  readonly catalogIdentity: ReturnType<
    typeof bootstrapConnectorCatalogIdentityCte
  >;
  readonly candidateSlugs: ReturnType<typeof bootstrapMemberCatalogSlugsCte>;
  readonly capture: RunCatalogBootstrapCapture;
}) {
  const { catalogIdentity, candidateSlugs, capture } = args;
  const builder = new QueryBuilder();
  const baseQuery = builder
    .select({
      payload: sql`jsonb_build_object(
        'entry', ${contextJsonProjection(connectorCatalogExecutionEntryColumns)} || jsonb_build_object(
          'skillSourceVersionId', ${connectorCatalogSkillSourceVersionId}
        ),
        'skillPublication', ${contextJsonProjection(connectorCatalogSkillPublicationColumns)}
      )`
        .mapWith(zodDriverValueDecoder(zUnknown()))
        .as("payload"),
    })
    .from(catalogIdentity);
  function uncached(hash: string, slugs: readonly string[]) {
    return or(
      ne(catalogIdentity.hash, hash),
      not(sql`(${candidateSlugs.slug} = ANY(${sql.param(slugs)}::text[]))`),
    );
  }
  const { hint, snapshot } = capture;
  const cacheMiss = and(
    hint === null ? undefined : uncached(hint.hash, hint.cachedSlugs),
    snapshot === undefined || snapshot.hash === hint?.hash
      ? undefined
      : uncached(snapshot.hash, snapshot.coveredSlugs),
  );
  const candidateJoin = cacheMiss
    ? baseQuery.innerJoin(candidateSlugs, cacheMiss)
    : baseQuery.crossJoin(candidateSlugs);
  const entries = candidateJoin.innerJoin(
    connectorCatalogEntries,
    and(
      eq(connectorCatalogEntries.hash, catalogIdentity.hash),
      eq(connectorCatalogEntries.slug, candidateSlugs.slug),
    ),
  );
  return contextJsonRows(entries).mapWith(bootstrapCatalogEntriesDecoder);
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
  captured: ImmutableConnectorCatalogCapture | null | undefined,
): ImmutableConnectorCatalogCapture {
  if (captured === undefined || captured === null) {
    throw new Error("Immutable connector catalog current is missing");
  }
  if (!supportedCatalogGeneration(captured.schemaVersion)) {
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
interface PrefetchedRunCatalog extends RunCatalogBootstrapCapture {
  readonly rows: readonly FetchedRunCatalogRow[];
}

interface CatalogRequest {
  readonly memberToolRoutes: Infer<typeof memberToolRoutesSchema>;
  readonly runtimeConnectorSlugs: readonly ConnectorSlug[];
  readonly metadataConnectorSlugs: readonly ConnectorSlug[];
  readonly capturedCatalog: ImmutableConnectorCatalogCapture | null;
  readonly prefetchedCatalog: PrefetchedRunCatalog;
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

export interface RunCatalogBootstrapHint {
  readonly schemaVersion: number;
  readonly hash: string;
  readonly cachedSlugs: readonly ConnectorSlug[];
  readonly generation: RunCatalogGenerationCache;
}

export interface RunCatalogBootstrapCapture {
  readonly capability: ReturnType<
    typeof connectorCatalogExecutableCapabilityState
  >;
  readonly hint: RunCatalogBootstrapHint | null;
  readonly snapshot: RunCatalogSnapshot | undefined;
}

const MAX_CACHED_ABSENT_SLUGS = 512;

const runCatalogEntryCache = singleton(
  (): {
    key: string | undefined;
    schemaVersion: number | undefined;
    hash: string | undefined;
    capabilityDigest: string | undefined;
    generation: RunCatalogGenerationCache;
  } => {
    return {
      key: undefined,
      schemaVersion: undefined,
      hash: undefined,
      capabilityDigest: undefined,
      generation: { entries: new Map(), absentCount: 0 },
    };
  },
);

export function currentRunCatalogBootstrapCapture(): RunCatalogBootstrapCapture {
  const capability = connectorCatalogExecutableCapabilityState();
  const cache = runCatalogEntryCache();
  const snapshot = readyRunCatalogSnapshot();
  if (
    !supportedCatalogGeneration(cache.schemaVersion) ||
    cache.hash === undefined ||
    cache.capabilityDigest !== capability.digest ||
    cache.generation.entries.size === 0
  ) {
    return { capability, hint: null, snapshot };
  }
  const { entries } = cache.generation;
  const cachedSlugs = [...entries.keys()];
  if (
    snapshot?.schemaVersion === cache.schemaVersion &&
    snapshot.hash === cache.hash
  ) {
    for (const slug of snapshot.coveredSlugs) {
      if (!entries.has(slug)) {
        cachedSlugs.push(slug);
      }
    }
  }
  return {
    capability,
    snapshot,
    hint: {
      schemaVersion: cache.schemaVersion,
      hash: cache.hash,
      cachedSlugs,
      generation: cache.generation,
    },
  };
}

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
    cache.schemaVersion = capturedCatalog.schemaVersion;
    cache.hash = capturedCatalog.hash;
    cache.capabilityDigest = capabilityDigest;
    // In-flight captures retain their local generation map across rotations.
    cache.generation = { entries: new Map(), absentCount: 0 };
  }
  return cache.generation;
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
    readonly snapshotHitSlugCount: number;
    readonly materializeMs: number;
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
  const materializedRows = fetchedRows.map(({ entry, skillPublication }) => {
    const execution = materializeConnectorCatalogExecutionRow(entry);
    return {
      execution,
      skillPublication:
        skillPublication.sourceVersionId !== null ? skillPublication : null,
    };
  });
  const fetchedSlugs = new Set<ConnectorSlug>(
    materializedRows.map(({ execution }) => {
      return execution.slug;
    }),
  );
  const filtered = evaluateConnectorCatalogCompatibility({
    artifact: {
      connectors: materializedRows.map(({ execution }) => {
        return execution;
      }),
    },
    capability,
  });
  const filteredMethodKeys = new Set(
    filtered.map((method) => {
      return `${method.connectorSlug}\0${method.authMethodId}`;
    }),
  );
  for (const { execution, skillPublication } of materializedRows) {
    const cachedEntry: CachedRunCatalogEntry = {
      execution,
      runtimeConnector: runtimeConnector(
        execution,
        filteredMethodKeys,
        connectorRuntimeCatalogDetail(execution),
      ),
      skillPublication,
    };
    resolvedBySlug.set(execution.slug, cachedEntry);
    if (
      hasPreparedConnectorCatalogSkill(
        execution.skillSourceVersionId,
        skillPublication,
      )
    ) {
      generation.entries.set(execution.slug, cachedEntry);
    }
  }
  for (const slug of missingSlugs) {
    if (
      !fetchedSlugs.has(slug) &&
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

function applyMemberRoutes(
  views: Infer<typeof memberToolRoutesSchema>,
  resolvedBySlug: Map<ConnectorSlug, CachedRunCatalogEntry>,
  toolSlugs: Set<string>,
) {
  for (const { slug, mode, source, bundle } of views) {
    const cached = resolvedBySlug.get(slug);
    if (!cached || !mode) {
      resolvedBySlug.delete(slug);
      continue;
    }
    if (mode === "tools") {
      toolSlugs.add(slug);
      resolvedBySlug.set(slug, {
        ...cached,
        execution: { ...cached.execution, firewall: { kind: "none" } },
      });
    } else {
      if (source && !bundle) {
        throw new Error("Missing pinned HTTP Skill");
      }
      resolvedBySlug.set(slug, {
        execution: {
          ...cached.execution,
          skillSourceVersionId: source,
        },
        runtimeConnector: {
          ...cached.runtimeConnector,
          skillSourceVersionId: source,
        },
        skillPublication: source ? { sourceVersionId: source, bundle } : null,
      });
    }
  }
}

export function createRunConnectorCatalogCapture(
  requested$: Computed<Promise<CatalogRequest | null>>,
): Computed<Promise<RunConnectorCatalogCapture | null>> {
  return computed(async (get) => {
    const requested = await get(requested$);
    if (!requested) {
      return null;
    }
    const capturedCatalog = requireSupportedCapture(requested.capturedCatalog);
    const { runtimeConnectorSlugs, metadataConnectorSlugs, prefetchedCatalog } =
      requested;
    const slugs = uniqueSortedConnectorSlugs([
      ...runtimeConnectorSlugs,
      ...metadataConnectorSlugs,
    ]);
    const { capability, hint, rows, snapshot } = prefetchedCatalog;
    // Reuse the pre-query generation map when it matches the captured catalog
    // so concurrent rotations never lose SQL-excluded slugs or overwrite a
    // newer singleton generation back to an older hash.
    const generation =
      hint !== null &&
      hint.schemaVersion === capturedCatalog.schemaVersion &&
      hint.hash === capturedCatalog.hash
        ? hint.generation
        : generationCacheForCatalog(capturedCatalog, capability.digest);
    const { resolvedBySlug, missingSlugs, cacheHitSlugCount } =
      readGenerationCacheEntries(generation, slugs);
    const materializeStartedAt = performance.now();
    let snapshotHitSlugCount = 0;
    if (missingSlugs.length > 0) {
      const missingSlugSet = new Set<string>(missingSlugs);
      const missingRows = rows.filter(({ entry }) => {
        return missingSlugSet.has(entry.slug);
      });
      if (
        snapshot?.schemaVersion === capturedCatalog.schemaVersion &&
        snapshot.hash === capturedCatalog.hash
      ) {
        for (const slug of missingSlugs) {
          const row = snapshot.rows.get(slug);
          if (row !== undefined) {
            missingRows.push(row);
            snapshotHitSlugCount += 1;
          } else if (snapshot.absentSlugs.has(slug)) {
            // A verified absence resolved a cache miss without returning a row.
            snapshotHitSlugCount += 1;
          }
        }
      }
      populateGenerationCacheFromRows({
        generation,
        missingSlugs,
        fetchedRows: missingRows,
        capability,
        resolvedBySlug,
      });
    }
    // Apply member-specific routing only to this Run's copy, never the shared
    // cache or the snapshot. Unknown or stale membership gives no capability.
    const toolSlugs = new Set<string>();
    applyMemberRoutes(requested.memberToolRoutes, resolvedBySlug, toolSlugs);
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
      catalog: toolSlugs.size ? { ...catalog, toolSlugs } : catalog,
      skillPublications,
      query: {
        durationMs: 0,
        finishedAt: now(),
        cacheOutcome,
        requestedSlugCount: slugs.length,
        returnedEntryCount: resolvedBySlug.size,
        cacheHitSlugCount,
        cacheMissSlugCount: missingSlugs.length,
        snapshotHitSlugCount,
        materializeMs,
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
