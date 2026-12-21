import { and, eq, exists, inArray, sql } from "drizzle-orm";
import {
  connectorCatalog,
  connectorCatalogEntries,
} from "@okouai/db/runtime/connector-catalog";
import type {
  CatalogEntry,
  NetworkFirewall,
} from "@okouai/connectors/connector-catalog/entry-columns";
import type { ConnectorSlug } from "@okouai/api-contracts/contracts/connector-identity";
import {
  ExternalConnectorCatalogUnavailableError,
  getConnectorCatalogResolutionDetail,
  type ConnectorCatalogSlugSource,
} from "./connector-catalog-external-reader.service";
import {
  connectorCatalogExecutableCapabilityState,
  evaluateConnectorCatalogCompatibility,
} from "./connector-catalog-compatibility.service";
import {
  materializeConnectorRuntimeAuthLookup,
  materializeConnectorRuntimeLookup,
  uniqueSortedConnectorSlugs,
  type ConnectorRuntimeAuthLookup,
  type ConnectorRuntimeSelection,
} from "./connector-catalog-runtime.service";
import {
  createAcceptedConnectorServerFirewallCatalogFromConnectors,
  selectConnectorServerFirewalls,
  type ConnectorServerFirewallSelection,
} from "./connector-server-firewall-catalog.service";
import {
  currentCatalogSchema,
  catalogIdentityColumns,
  connectorCatalogCompatibilityColumns,
  connectorCatalogRuntimeColumns,
  nullableHttpFirewallSchema,
  type ConnectorCatalogResolutionConnector,
} from "./connector-catalog-columns";
import {
  nullableDriverValueDecoder,
  pgBooleanDecoder,
  zodDriverValueDecoder,
} from "../../lib/db-structured-result";
import { singleton } from "../../lib/singleton";
import { db$ } from "../external/db";
import { command, computed } from "ccstate";
import {
  catalogIdentityFromCapture,
  type ExternalCatalogIdentity,
} from "./connector-catalog-view";

export function connectorCatalogSlugJoin(slugs: readonly ConnectorSlug[]) {
  return and(
    eq(connectorCatalogEntries.hash, connectorCatalog.hash),
    inArray(connectorCatalogEntries.slug, [...new Set(slugs)]),
  );
}

export type CatalogCompatibilityEntry = Pick<
  CatalogEntry,
  "slug" | "authMethods" | "mcp"
>;

interface CatalogSlugRow<
  Entry extends CatalogCompatibilityEntry = ConnectorCatalogResolutionConnector,
> {
  readonly current: {
    readonly schemaVersion: number;
    readonly hash: string;
  };
  readonly entry: Entry | null;
}

function currentFromRows<Row extends CatalogSlugRow<CatalogCompatibilityEntry>>(
  rows: readonly Row[],
): Row["current"] {
  const current = rows[0]?.current;
  if (current === undefined) {
    throw new ExternalConnectorCatalogUnavailableError(
      "missing_current_identity",
    );
  }
  return current;
}

/**
 * Missing entries are omitted here, as if the slug were never authorized.
 */
export function connectorCatalogSlugSourceFromRows<
  Entry extends CatalogCompatibilityEntry,
>(
  rows: readonly CatalogSlugRow<Entry>[],
  requestedSlugs: readonly ConnectorSlug[],
): ConnectorCatalogSlugSource<Entry> & {
  readonly identity: ExternalCatalogIdentity;
} {
  const current = currentFromRows(rows);
  const entries = new Map(
    rows.flatMap(({ entry }) => {
      return entry === null ? [] : [[entry.slug, entry] as const];
    }),
  );
  const connectors = [...new Set(requestedSlugs)].flatMap((slug) => {
    const entry = entries.get(slug);
    return entry === undefined ? [] : [entry];
  });
  const capability = connectorCatalogExecutableCapabilityState();
  const filtered = evaluateConnectorCatalogCompatibility({
    artifact: { connectors },
    capability,
  });
  return {
    identity: catalogIdentityFromCapture(current, capability.digest),
    connectors,
    filteredMethodKeys: new Set(
      filtered.map((method) => {
        return `${method.connectorSlug}\0${method.authMethodId}`;
      }),
    ),
  };
}

/** Runtime slugs without an entry are omitted, like metadata-only slugs. */
export function connectorCatalogSlugRuntimeFromRows(
  rows: readonly CatalogSlugRow[],
  args: {
    readonly runtimeConnectorSlugs: readonly ConnectorSlug[];
    readonly metadataConnectorSlugs?: readonly ConnectorSlug[];
  },
) {
  const runtimeConnectorSlugs = args.runtimeConnectorSlugs;
  const metadataConnectorSlugs = args.metadataConnectorSlugs ?? [];
  const source = connectorCatalogSlugSourceFromRows(rows, [
    ...runtimeConnectorSlugs,
    ...metadataConnectorSlugs,
  ]);
  return materializeConnectorRuntimeLookup({
    connectors: source.connectors,
    catalogDetailForConnector: getConnectorCatalogResolutionDetail,
    filteredMethodKeys: source.filteredMethodKeys,
    catalogIdentity: source.identity,
    runtimeConnectorSlugs: uniqueSortedConnectorSlugs(runtimeConnectorSlugs),
    metadataConnectorSlugs: uniqueSortedConnectorSlugs(metadataConnectorSlugs),
  });
}

/** The catalog identity captured with these rows. */
export function connectorCatalogSlugIdentityFromRows(
  rows: readonly CatalogSlugRow[],
): ExternalCatalogIdentity {
  const current = currentFromRows(rows);
  return catalogIdentityFromCapture(
    current,
    connectorCatalogExecutableCapabilityState().digest,
  );
}

export interface ConnectorRuntimeAuthSelection extends ConnectorRuntimeAuthLookup {
  /** Only `firewallConnectorSlugs`; no other entry reads its firewall. */
  readonly serverFirewalls: ConnectorServerFirewallSelection;
}

/**
 * Captures the current pointer and the named entries in one statement. Every
 * slug reads its auth methods and MCP descriptor; label and firewall rules are
 * read only for `firewallConnectorSlugs`. Missing entries are omitted, as they
 * are absent from a whole-catalog snapshot.
 */
export function connectorRuntimeAuthSelectionReadPlan(args: {
  readonly connectorSlugs: readonly string[];
  readonly firewallConnectorSlugs?: readonly ConnectorSlug[];
}) {
  const firewallConnectorSlugs = uniqueSortedConnectorSlugs(
    args.firewallConnectorSlugs ?? [],
  );
  const requestedConnectorSlugs = [
    ...args.connectorSlugs,
    ...firewallConnectorSlugs,
  ];
  const firewallEntry = inArray(connectorCatalogEntries.slug, [
    ...firewallConnectorSlugs,
  ]);
  return {
    columns: {
      current: catalogIdentityColumns,
      entry: {
        slug: connectorCatalogCompatibilityColumns.slug,
        authMethods: connectorCatalogCompatibilityColumns.authMethods,
        mcp: connectorCatalogCompatibilityColumns.mcp,
        label:
          sql`CASE WHEN ${firewallEntry} THEN ${connectorCatalogRuntimeColumns.label} END`.mapWith(
            nullableDriverValueDecoder(connectorCatalogEntries.label),
          ),
        firewall:
          sql`CASE WHEN ${firewallEntry} THEN ${connectorCatalogRuntimeColumns.firewall} END`.mapWith(
            zodDriverValueDecoder(nullableHttpFirewallSchema),
          ),
      },
    },
    join: connectorCatalogSlugJoin(requestedConnectorSlugs),
    requestedConnectorSlugs,
    firewallConnectorSlugs,
  };
}

export function connectorRuntimeAuthSelectionFromRows(
  rows: readonly {
    readonly current: { readonly schemaVersion: number; readonly hash: string };
    readonly entry:
      | (CatalogCompatibilityEntry & {
          readonly label: string | null;
          readonly firewall: NetworkFirewall | null;
        })
      | null;
  }[],
  requestedConnectorSlugs: readonly string[],
  firewallConnectorSlugs: readonly ConnectorSlug[],
): ConnectorRuntimeAuthSelection {
  const source = connectorCatalogSlugSourceFromRows(
    rows,
    requestedConnectorSlugs,
  );
  const lookup = materializeConnectorRuntimeAuthLookup(source);
  const firewallCatalog =
    createAcceptedConnectorServerFirewallCatalogFromConnectors({
      catalogIdentity: source.identity,
      connectors: source.connectors.flatMap(
        ({ slug, mcp, label, firewall }) => {
          return label === null || firewall === null
            ? []
            : [
                {
                  slug,
                  label,
                  firewall,
                  mcp,
                },
              ];
        },
      ),
      runtimeMethodsForSlug: (connectorSlug) => {
        return [
          ...(lookup.connectors.get(connectorSlug)?.methods.values() ?? []),
        ].map((method) => {
          return method.method;
        });
      },
    });
  return {
    ...lookup,
    serverFirewalls: selectConnectorServerFirewalls({
      catalog: firewallCatalog,
      connectorSlugs: firewallConnectorSlugs,
    }),
  };
}

export const readConnectorRuntimeAuthSelection$ = command(
  async (
    { get },
    args: {
      readonly connectorSlugs: readonly string[];
      readonly firewallConnectorSlugs?: readonly ConnectorSlug[];
    },
    signal: AbortSignal,
  ): Promise<ConnectorRuntimeAuthSelection> => {
    const plan = connectorRuntimeAuthSelectionReadPlan(args);
    const rows = await get(db$)
      .select(plan.columns)
      .from(connectorCatalog)
      .leftJoin(connectorCatalogEntries, plan.join)
      .where(currentCatalogSchema);
    signal.throwIfAborted();
    return connectorRuntimeAuthSelectionFromRows(
      rows,
      plan.requestedConnectorSlugs,
      plan.firewallConnectorSlugs,
    );
  },
);

export function createConnectorRuntimeAuthSelection(args: {
  readonly connectorSlugs: readonly string[];
}) {
  return computed(async (get) => {
    const plan = connectorRuntimeAuthSelectionReadPlan(args);
    const rows = await get(db$)
      .select(plan.columns)
      .from(connectorCatalog)
      .leftJoin(connectorCatalogEntries, plan.join)
      .where(currentCatalogSchema);
    return connectorRuntimeAuthSelectionFromRows(
      rows,
      plan.requestedConnectorSlugs,
      plan.firewallConnectorSlugs,
    );
  });
}

/**
 * Runtime connectors for the named slugs, captured with the pointer in one
 * statement. Missing entries are omitted, as they are absent from a
 * whole-catalog snapshot; a missing pointer fails like a whole-catalog read.
 * Metadata-only slugs contribute firewall metadata and never grant execution.
 */
export function connectorRuntimeSlugSelectionReadPlan(args: {
  readonly connectorSlugs: readonly ConnectorSlug[];
  readonly metadataConnectorSlugs?: readonly ConnectorSlug[];
}) {
  const metadataConnectorSlugs = args.metadataConnectorSlugs ?? [];
  return {
    columns: {
      current: catalogIdentityColumns,
      entry: {
        slug: connectorCatalogRuntimeColumns.slug,
        label: connectorCatalogRuntimeColumns.label,
        description: connectorCatalogRuntimeColumns.description,
        category: connectorCatalogRuntimeColumns.category,
        icon: connectorCatalogRuntimeColumns.icon,
        tags: connectorCatalogRuntimeColumns.tags,
        generation: connectorCatalogRuntimeColumns.generation,
        authMethods: connectorCatalogRuntimeColumns.authMethods,
        mcp: connectorCatalogRuntimeColumns.mcp,
        skillSourceVersionId:
          connectorCatalogRuntimeColumns.skillSourceVersionId,
        firewall: connectorCatalogRuntimeColumns.firewall,
      },
    },
    join: connectorCatalogSlugJoin([
      ...args.connectorSlugs,
      ...metadataConnectorSlugs,
    ]),
    selection: {
      connectorSlugs: args.connectorSlugs,
      metadataConnectorSlugs,
    },
  };
}

export function connectorRuntimeSlugSelectionFromRows(
  args: {
    readonly connectorSlugs: readonly ConnectorSlug[];
    readonly metadataConnectorSlugs: readonly ConnectorSlug[];
  },
  rows: readonly CatalogSlugRow[],
): ConnectorRuntimeSelection {
  return {
    ...connectorCatalogSlugRuntimeFromRows(rows, {
      runtimeConnectorSlugs: args.connectorSlugs,
      metadataConnectorSlugs: args.metadataConnectorSlugs,
    }),
    catalogIdentity: connectorCatalogSlugIdentityFromRows(rows),
  };
}

// Keep one positive lookup from the immutable catalog. Never retain unknown
// user input, live account data, or decisions about visibility or permission.
const environmentLookup = singleton(
  (): {
    last?: {
      readonly name: string;
      readonly hash: string;
      readonly rows: readonly CatalogSlugRow[];
    };
  } => {
    return {};
  },
);

/** Binding keys narrow the read. Executable runtime methods still decide ownership. */
export const readEnvironmentRuntimeSelection$ = command(
  async ({ get }, environmentName: string, signal: AbortSignal) => {
    // PostgreSQL jsonb cannot store NUL or unpaired surrogates as object keys.
    const canBind =
      !environmentName.includes("\0") &&
      !/\p{Surrogate}/u.test(environmentName);
    const db = get(db$);
    const cache = environmentLookup();
    const cached =
      cache.last?.name === environmentName ? cache.last : undefined;
    // NULL cannot match an entry. A hit checks the pointer but skips the
    // binding scan. A new release supplies its candidates in this same read.
    const lookupHash = cached
      ? sql`nullif(${connectorCatalog.hash}, ${cached.hash})`
      : connectorCatalog.hash;
    const rows = await db
      .select({
        current: catalogIdentityColumns,
        entry: connectorCatalogRuntimeColumns,
        hasEntries: exists(
          db
            .select({ slug: connectorCatalogEntries.slug })
            .from(connectorCatalogEntries)
            .where(eq(connectorCatalogEntries.hash, connectorCatalog.hash)),
        ).mapWith(pgBooleanDecoder),
      })
      .from(connectorCatalog)
      .leftJoin(
        connectorCatalogEntries,
        and(
          eq(connectorCatalogEntries.hash, lookupHash),
          canBind
            ? sql`EXISTS (
                SELECT 1 FROM jsonb_array_elements(${connectorCatalogEntries.authMethods}) AS method
                WHERE (method->'access'->'envBindings') ? ${environmentName}
              )`
            : sql`false`,
        ),
      )
      .where(currentCatalogSchema);
    signal.throwIfAborted();
    if (rows[0]?.hasEntries === false) {
      throw new ExternalConnectorCatalogUnavailableError("missing_entries");
    }
    const { hash } = currentFromRows(rows);
    const candidates = cached?.hash === hash ? cached.rows : rows;
    if (rows[0]?.entry) {
      cache.last = { name: environmentName, hash, rows };
    }
    const connectorSlugs = candidates.flatMap(({ entry }) => {
      return entry ? [entry.slug] : [];
    });
    return connectorRuntimeSlugSelectionFromRows(
      { connectorSlugs, metadataConnectorSlugs: [] },
      candidates,
    );
  },
);
