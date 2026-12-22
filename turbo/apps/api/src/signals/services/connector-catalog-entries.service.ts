import { SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION } from "@okouai/connectors/connector-catalog/artifacts/artifacts";
import { customConnectorVisibleTo } from "./custom-connector-access";
import { computed, type Computed } from "ccstate";
import { and, eq, exists, inArray, isNotNull, ne, sql } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { array, number, object, string, unknown as zUnknown } from "zod";
import { connectors } from "@okouai/db/runtime/connector";
import {
  connectorCatalog,
  connectorCatalogEntries,
} from "@okouai/db/runtime/connector-catalog";
import { orgCustomConnectors } from "@okouai/db/schema/org-custom-connector";
import type { ConnectorSlug } from "@okouai/api-contracts/contracts/connector-identity";
import {
  nullableDriverValueDecoder,
  pgTextDecoder,
  zodDriverValueDecoder,
} from "../../lib/db-structured-result";
import { db$ } from "../external/db";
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
  currentCatalogSchema,
  catalogIdentityColumns,
  connectorCatalogExecutionColumns,
  runCatalogEntrySchema,
  type ConnectorCatalogExecutionConnector,
} from "./connector-catalog-columns";
import { contextJsonRows } from "./context-rowset";
import { FEISHU_CUSTOM_CONNECTOR_PERMISSION_BUNDLE_REF } from "./feishu-custom-connector-permissions";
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

export const bootstrapCatalogIdentitySchema = object({
  schemaVersion: number().int(),
  hash: string(),
});
const catalogIdentityDecoder = zodDriverValueDecoder(
  bootstrapCatalogIdentitySchema,
);

export const bootstrapCatalogEntriesSchema = array(
  object({
    entry: runCatalogEntrySchema,
  }),
);
const bootstrapCatalogEntriesDecoder = zodDriverValueDecoder(
  bootstrapCatalogEntriesSchema,
);

/** One-row CTE capturing the active catalog generation pointer for bootstrap reads. */
export function bootstrapConnectorCatalogIdentityCte() {
  const builder = new QueryBuilder();
  return builder
    .$with("bootstrap_catalog_identity")
    .as(
      builder
        .select(catalogIdentityColumns)
        .from(connectorCatalog)
        .where(currentCatalogSchema),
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
 * Scalar JSONB rowset folding the member's connector catalog entries into the
 * bootstrap environment read, one primary-key probe per candidate slug.
 */
export function bootstrapConnectorCatalogEntriesColumn(args: {
  readonly catalogIdentity: ReturnType<
    typeof bootstrapConnectorCatalogIdentityCte
  >;
  readonly candidateSlugs: ReturnType<typeof bootstrapMemberCatalogSlugsCte>;
}) {
  const { catalogIdentity, candidateSlugs } = args;
  const builder = new QueryBuilder();
  const baseQuery = builder
    .select({
      payload: sql`jsonb_build_object(
        'entry', jsonb_build_object(
          'slug', ${connectorCatalogExecutionColumns.slug},
          'label', ${connectorCatalogExecutionColumns.label},
          'authMethods', ${connectorCatalogExecutionColumns.authMethods},
          'mcp', ${connectorCatalogExecutionColumns.mcp},
          'firewall', ${connectorCatalogExecutionColumns.firewall},
          'skillSourceVersionId', NULL
        )
      )`
        .mapWith(zodDriverValueDecoder(zUnknown()))
        .as("payload"),
    })
    .from(catalogIdentity);
  const entries = baseQuery
    .crossJoin(candidateSlugs)
    .innerJoin(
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
            .where(currentCatalogSchema)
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
          entries.set(row.entry.slug, row.entry);
        }
      } else {
        entries.set(row.slug, row);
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
  /** Every candidate entry read with the pointer by the bootstrap statement. */
  readonly rows: readonly {
    readonly entry: ConnectorCatalogExecutionConnector;
  }[];
}

export function createRunConnectorCatalogCapture(
  requested$: Computed<Promise<CatalogRequest | null>>,
): Computed<Promise<ConnectorExecutionRuntimeSelection | null>> {
  return computed(async (get) => {
    const requested = await get(requested$);
    if (!requested) {
      return null;
    }
    const { runtimeConnectorSlugs, metadataConnectorSlugs, rows } = requested;
    const entryBySlug = new Map(
      rows.map(({ entry }) => {
        return [entry.slug, entry] as const;
      }),
    );
    const slugs = uniqueSortedConnectorSlugs([
      ...runtimeConnectorSlugs,
      ...metadataConnectorSlugs,
    ]);
    const selection = materializeImmutableSelection(
      {
        requestedConnectorSlugs: runtimeConnectorSlugs,
        metadataConnectorSlugs,
      },
      {
        capturedCatalog: requireSupportedCapture(requested.capturedCatalog),
        entries: slugs.flatMap((slug) => {
          const entry = entryBySlug.get(slug);
          return entry === undefined ? [] : [entry];
        }),
      },
    );
    return {
      ...selection,
      catalogIdentity: catalogIdentityFromCapture(
        selection.capturedCatalog,
        selection.catalogIdentity.capabilityDigest,
      ),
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
