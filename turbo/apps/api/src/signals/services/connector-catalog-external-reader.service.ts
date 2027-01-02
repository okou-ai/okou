import { workspaceReplacements } from "@okouai/connectors/connector-catalog/artifacts/google-workspace";
import {
  serviceResource,
  onlyServiceRoutes,
} from "@okouai/connectors/connector-catalog/artifacts/mcp-endpoint";
import {
  FeatureSwitchKey,
  googleRemediationSwitch,
} from "@okouai/core/feature-switch-key";
import {
  connectorScorer,
  connectorSearchTerms,
  type SearchableConnector,
} from "./connector-search";
import {
  CONNECTOR_SEARCH_LIMIT,
  type BuiltinConnectorSearchItem,
  type BuiltinConnectorSearchResponse,
} from "@okouai/api-contracts/contracts/connectors";
import {
  isOneClickConnectorGrantKind,
  type PublicConnectorCatalogAuthMethodDetail,
  type PublicConnectorCatalogAuthMethodSummary,
  type PublicConnectorCatalogConnectItem,
  type PublicConnectorCatalogConnectListResponse,
  type PublicConnectorCatalogDetail,
  type PublicConnectorCatalogDiscoveryResponse,
  type PublicConnectorCatalogIcon,
  type PublicConnectorCatalogItem,
  type PublicConnectorCatalogListResponse,
  type PublicConnectorCatalogPermissionDetail,
  type PublicConnectorCatalogStatusItem,
} from "@okouai/api-contracts/contracts/connector-catalog";
import type { BuiltinConnectorBrief } from "@okouai/api-contracts/contracts/connected-connectors";
import { connectorCatalogEntries } from "@okouai/db/runtime/connector-catalog";
import { connectors } from "@okouai/db/runtime/connector";
import { matchFirewallBaseAuthority } from "@okouai/connectors/firewall-rule-matcher";
import { command, computed } from "ccstate";
import {
  and,
  count,
  eq,
  inArray,
  isNotNull,
  or,
  sql,
  type SQL,
} from "drizzle-orm";

import { db$ } from "../external/db";
import { acceptedConnectorCatalogRelease$ } from "./connector-catalog-release.service";
import type { ConnectorCatalogAuthMethod } from "@okouai/connectors/connector-catalog/artifacts/artifacts";
import {
  compactConnectorCatalogDefaultPolicy,
  connectorCatalogPermissionSummary,
  type CatalogEntry,
  type CatalogFirewall,
} from "@okouai/connectors/connector-catalog/entry-columns";
import { SLIDES_MCP } from "./google-workspace-access";
import { isGmailConnector, withToolPermissions } from "./connector-tool-policy";
import {
  acceptedCatalogEntriesReadPlan,
  type ConnectorCatalogDisplayConnector,
  type ConnectorCatalogResolutionConnector,
  type ConnectorCatalogSearchConnector,
} from "./connector-catalog-columns";
import { isConnectorCatalogIconKey } from "@okouai/connectors/connector-catalog/artifacts/icon";
import { deriveConnectorCatalogFirewallPermissions } from "@okouai/connectors/connector-catalog/artifacts/relationships";
import {
  connectorCatalogExecutableCapabilityState,
  evaluateConnectorCatalogCompatibility,
  type ExecutableCapabilityState,
} from "./connector-catalog-compatibility.service";
import { connectorDiagnosticBasePattern } from "./connector-diagnostic-base";
import type { ConnectorFeatureStates } from "./connector-catalog-feature-states";
import { connectorAuthMethodFeatureSwitch } from "./connector-auth-method-feature-switches";
import {
  CONNECTOR_DISCOVERY_PER_CATEGORY,
  compareConnectorPopularity,
  connectorPopularityRank,
  createConnectorPopularityIndex,
  isInternalConnector,
} from "./connector-popularity";
import {
  catalogIdentityFromCapture,
  type ConnectorCatalogView,
  type ExternalCatalogIdentity,
} from "./connector-catalog-view";
const CONNECTOR_CATALOG_ICON_BASE_URL = "https://static.vm0.io/";

/**
 * A subset of accepted connectors, together with the compatibility filter that
 * applies to their auth methods. Per-slug reads build it from current and
 * immutable entries; catalog-wide reads build it from the accepted snapshot.
 */
type CompatibleCatalogConnector = Pick<
  CatalogEntry,
  "slug" | "authMethods" | "mcp"
> &
  Partial<Pick<CatalogEntry, "label">>;

type CatalogPermissionConnector = Pick<
  CatalogEntry,
  "slug" | "authMethods" | "mcp" | "label" | "icon"
> & { readonly firewall: CatalogFirewall };

export interface ConnectorCatalogSlugSource<
  Connector extends CompatibleCatalogConnector = CatalogEntry,
> {
  readonly connectors: readonly Connector[];
  readonly filteredMethodKeys: ReadonlySet<string>;
}

interface AcceptedCatalogSnapshot<
  Connector extends CompatibleCatalogConnector,
> {
  readonly identity: ExternalCatalogIdentity;
  readonly artifact: { readonly connectors: readonly Connector[] };
  readonly connectorBySlug: ReadonlyMap<string, Connector>;
  readonly filteredMethodKeys: ReadonlySet<string>;
}

type AcceptedDisplayCatalogSnapshot =
  AcceptedCatalogSnapshot<ConnectorCatalogDisplayConnector>;

type AcceptedSearchCatalogSnapshot =
  AcceptedCatalogSnapshot<ConnectorCatalogSearchConnector>;

interface EffectiveConnector<
  Connector extends CompatibleCatalogConnector =
    ConnectorCatalogDisplayConnector,
> {
  readonly connector: Connector;
  readonly authMethods: readonly ConnectorCatalogAuthMethod[];
}

interface ExternalCatalogSnapshotArgs {
  readonly catalog: AcceptedDisplayCatalogSnapshot;
  readonly featureStates: ConnectorFeatureStates;
}

interface ExternalCatalogSourceArgs<
  Connector extends CompatibleCatalogConnector =
    ConnectorCatalogDisplayConnector,
> {
  readonly catalog: ConnectorCatalogSlugSource<Connector>;
  readonly featureStates: ConnectorFeatureStates;
}

interface ExternalCatalogConnectorReadArgs<
  Connector extends CompatibleCatalogConnector =
    ConnectorCatalogDisplayConnector,
> extends ExternalCatalogSourceArgs<Connector> {
  readonly connectorSlug: string;
}

interface CatalogSearchSnapshotArgs {
  readonly catalog: AcceptedSearchCatalogSnapshot;
  readonly custom: readonly SearchableConnector[];
  readonly limit: number | undefined;
  readonly skillSlugs: ReadonlySet<string>;
  readonly featureStates: ConnectorFeatureStates;
  readonly keyword: string | undefined;
}

interface CatalogDiscoverySnapshotArgs extends ExternalCatalogSnapshotArgs {
  readonly savedConnectorSlugs: readonly string[];
  readonly keyword: string | undefined;
  readonly category: string | undefined;
}

type ExternalConnectorCatalogUnavailableReason =
  "missing_current_identity" | "missing_entries";

export class ExternalConnectorCatalogUnavailableError extends Error {
  readonly code: `CONNECTOR_CATALOG_UNAVAILABLE:${ExternalConnectorCatalogUnavailableReason}`;

  constructor(
    readonly reason: ExternalConnectorCatalogUnavailableReason,
    message = "Accepted external connector catalog is unavailable",
  ) {
    super(message);
    this.name = "ExternalConnectorCatalogUnavailableError";
    this.code = `CONNECTOR_CATALOG_UNAVAILABLE:${reason}`;
  }
}

function authMethodKey(connectorSlug: string, authMethodId: string): string {
  return `${connectorSlug}\0${authMethodId}`;
}

function materializeAcceptedConnectorCatalog<
  Connector extends CompatibleCatalogConnector,
>(args: {
  readonly identity: ExternalCatalogIdentity;
  readonly capability: ExecutableCapabilityState;
  readonly connectors: readonly Connector[];
}): AcceptedCatalogSnapshot<Connector> {
  const artifact = { connectors: [...args.connectors] };
  const filteredAuthMethods = evaluateConnectorCatalogCompatibility({
    artifact,
    capability: args.capability,
  });

  return {
    identity: args.identity,
    artifact,
    connectorBySlug: new Map(
      artifact.connectors.map((connector) => {
        return [connector.slug, connector];
      }),
    ),
    filteredMethodKeys: new Set(
      filteredAuthMethods.map((filtered) => {
        return authMethodKey(filtered.connectorSlug, filtered.authMethodId);
      }),
    ),
  };
}

const acceptedConnectorCatalogIdentity$ = computed(async (get) => {
  const release = await get(acceptedConnectorCatalogRelease$);
  if (!release) {
    throw new ExternalConnectorCatalogUnavailableError(
      "missing_current_identity",
    );
  }
  const capability = connectorCatalogExecutableCapabilityState();
  return {
    identity: catalogIdentityFromCapture(release, capability.digest),
    capability,
  };
});

/** Narrows a catalog-wide display read; every given field must match. */
interface ConnectorCatalogDisplayFilter {
  readonly connectorSlugs?: readonly string[];
  /** A slug or label, compared without case. */
  readonly selector?: string;
  readonly generation?: string;
}

function displayFilterCondition(
  filter: ConnectorCatalogDisplayFilter,
): SQL | undefined {
  const { connectorSlugs, selector, generation } = filter;
  return and(
    connectorSlugs &&
      inArray(connectorCatalogEntries.slug, [...connectorSlugs]),
    selector === undefined
      ? undefined
      : or(
          sql`lower(${connectorCatalogEntries.slug}) = lower(${selector})`,
          sql`lower(${connectorCatalogEntries.label}) = lower(${selector})`,
        ),
    generation === undefined
      ? undefined
      : sql`to_jsonb(${connectorCatalogEntries.generation}) @> to_jsonb(ARRAY[${generation}]::text[])`,
  );
}

export const loadAcceptedDisplayConnectorCatalogSnapshot$ = command(
  async (
    { get },
    filter: ConnectorCatalogDisplayFilter = {},
  ): Promise<AcceptedDisplayCatalogSnapshot> => {
    const { identity, capability } = await get(
      acceptedConnectorCatalogIdentity$,
    );
    // Entries are immutable and retained by hash. A later pointer switch cannot
    // strand this capture. Display reads never materialize runtime entries.
    const plan = acceptedCatalogEntriesReadPlan(identity.catalogDigest);
    const narrowed = displayFilterCondition(filter);
    const rows = await get(db$)
      .select(plan.displayColumns)
      .from(connectorCatalogEntries)
      .where(and(plan.condition, narrowed))
      .orderBy(plan.orderBy);
    if (rows.length === 0 && narrowed === undefined) {
      throw new ExternalConnectorCatalogUnavailableError("missing_entries");
    }
    return materializeAcceptedConnectorCatalog({
      identity,
      capability,
      connectors: rows,
    });
  },
);

/**
 * Entries whose searchable text contains any query term: a superset of what the
 * scorer accepts, so ranking and totals do not depend on this filter. JSON and
 * array text escape quotes and backslashes, so both spellings are compared.
 */
function searchCandidateCondition(keyword: string): SQL {
  const entry = connectorCatalogEntries;
  const patterns = connectorSearchTerms(keyword).flatMap((term) => {
    return [...new Set([term, JSON.stringify(term).slice(1, -1)])].map(
      (text) => {
        return `%${text.replaceAll(/[\\%_]/gu, String.raw`\$&`)}%`;
      },
    );
  });
  return sql`lower(concat_ws(E'\n', ${entry.slug}, ${entry.label}, ${entry.category}, ${entry.description}, ${entry.tags}::text, ${entry.generation}::text, ${entry.authMethods}::text)) LIKE ANY(${sql.param(patterns)}::text[])`;
}

export const loadAcceptedSearchConnectorCatalogSnapshot$ = command(
  async (
    { get },
    rawKeyword: string | undefined,
  ): Promise<AcceptedSearchCatalogSnapshot> => {
    const { identity, capability } = await get(
      acceptedConnectorCatalogIdentity$,
    );
    const plan = acceptedCatalogEntriesReadPlan(identity.catalogDigest);
    const keyword = rawKeyword?.trim();
    const rows = await get(db$)
      .select(plan.searchColumns)
      .from(connectorCatalogEntries)
      .where(
        and(
          plan.condition,
          keyword ? searchCandidateCondition(keyword) : undefined,
        ),
      )
      .orderBy(plan.orderBy);
    if (rows.length === 0 && !keyword) {
      throw new ExternalConnectorCatalogUnavailableError("missing_entries");
    }
    return materializeAcceptedConnectorCatalog({
      identity,
      capability,
      connectors: rows,
    });
  },
);

export const loadAcceptedConnectedSearchCatalogSnapshot$ = command(
  async (
    { get },
    args: {
      readonly connectorSlugs: readonly string[];
      readonly keyword: string | undefined;
    },
  ): Promise<{
    readonly catalog: AcceptedSearchCatalogSnapshot;
    readonly catalogTotal: number;
  }> => {
    const { identity, capability } = await get(
      acceptedConnectorCatalogIdentity$,
    );
    const plan = acceptedCatalogEntriesReadPlan(identity.catalogDigest);
    const keyword = args.keyword?.trim();
    const db = get(db$);
    const [counts, rows] = await Promise.all([
      db
        .select({ total: count() })
        .from(connectorCatalogEntries)
        .where(plan.condition),
      args.connectorSlugs.length === 0
        ? Promise.resolve([])
        : db
            .select(plan.searchColumns)
            .from(connectorCatalogEntries)
            .where(
              and(
                plan.condition,
                inArray(connectorCatalogEntries.slug, [...args.connectorSlugs]),
                keyword ? searchCandidateCondition(keyword) : undefined,
              ),
            )
            .orderBy(plan.orderBy),
    ]);
    const catalogTotal = counts[0]?.total ?? 0;
    if (catalogTotal === 0) {
      throw new ExternalConnectorCatalogUnavailableError("missing_entries");
    }
    return {
      catalog: materializeAcceptedConnectorCatalog({
        identity,
        capability,
        connectors: rows,
      }),
      catalogTotal,
    };
  },
);

export const loadConnectorCatalogSnapshotByHash$ = command(
  async (
    { get },
    args: { readonly schemaVersion: number; readonly hash: string },
  ): Promise<ConnectorCatalogView> => {
    const capability = connectorCatalogExecutableCapabilityState();
    const identity = catalogIdentityFromCapture(args, capability.digest);
    const plan = acceptedCatalogEntriesReadPlan(identity.catalogDigest);
    const rows = await get(db$)
      .select(plan.runtimeColumns)
      .from(connectorCatalogEntries)
      .where(plan.condition)
      .orderBy(plan.orderBy);
    if (rows.length === 0) {
      throw new ExternalConnectorCatalogUnavailableError("missing_entries");
    }
    return materializeAcceptedConnectorCatalog({
      identity,
      capability,
      connectors: rows,
    });
  },
);

/**
 * The entries that can own a request to `origin`: every authority match, the
 * connectors the caller names, and the member's saved connectors, whose stored
 * variables can resolve to an authority the published template does not show.
 */
export const loadConnectorCatalogDiagnosticSnapshot$ = command(
  async (
    { get },
    args: {
      readonly origin: string;
      readonly connectorSlugs: readonly string[];
      readonly orgId: string;
      readonly userId: string;
    },
    signal: AbortSignal,
  ): Promise<ConnectorCatalogView> => {
    const { identity, capability } = await get(
      acceptedConnectorCatalogIdentity$,
    );
    signal.throwIfAborted();
    const plan = acceptedCatalogEntriesReadPlan(identity.catalogDigest);
    const db = get(db$);
    const routes = await db
      .select(plan.routeColumns)
      .from(connectorCatalogEntries)
      .where(plan.condition);
    signal.throwIfAborted();
    if (routes.length === 0) {
      throw new ExternalConnectorCatalogUnavailableError("missing_entries");
    }
    const slugs = new Set(args.connectorSlugs);
    for (const { slug, bases } of routes) {
      const matches = bases.some((base) => {
        const pattern = connectorDiagnosticBasePattern(base);
        return (
          pattern !== null && matchFirewallBaseAuthority(args.origin, pattern)
        );
      });
      if (matches) {
        slugs.add(slug);
      }
    }
    const savedSlugs = db
      .select({ slug: connectors.connectorSlug })
      .from(connectors)
      .where(
        and(
          eq(connectors.orgId, args.orgId),
          eq(connectors.userId, args.userId),
          eq(connectors.isDefault, true),
          isNotNull(connectors.connectorSlug),
        ),
      );
    const rows = await db
      .select(plan.runtimeColumns)
      .from(connectorCatalogEntries)
      .where(
        and(
          plan.condition,
          or(
            inArray(connectorCatalogEntries.slug, [...slugs]),
            inArray(connectorCatalogEntries.slug, savedSlugs),
          ),
        ),
      )
      .orderBy(plan.orderBy);
    signal.throwIfAborted();
    return materializeAcceptedConnectorCatalog({
      identity,
      capability,
      connectors: rows,
    });
  },
);

/**
 * Applies rollout policy to discovery projections only. Feature switches must
 * never be reused as connector authorization or execution checks;
 * ConnectorActionResolver intentionally does not read them.
 */
export function connectorAuthMethodFeatureEnabled(
  connectorSlug: string,
  authMethodId: string,
  featureStates: ConnectorFeatureStates,
): boolean {
  const featureSwitch = connectorAuthMethodFeatureSwitch(
    connectorSlug,
    authMethodId,
  );
  return featureSwitch === undefined || featureStates?.[featureSwitch] === true;
}

export function catalogSource<Connector extends CompatibleCatalogConnector>(
  catalog: AcceptedCatalogSnapshot<Connector>,
): ConnectorCatalogSlugSource<Connector> {
  return {
    connectors: catalog.artifact.connectors,
    filteredMethodKeys: catalog.filteredMethodKeys,
  };
}

function effectiveConnectors<
  Connector extends CompatibleCatalogConnector,
>(args: {
  readonly catalog: ConnectorCatalogSlugSource<Connector>;
  readonly featureStates: ConnectorFeatureStates;
}): readonly EffectiveConnector<Connector>[] {
  const visible = args.catalog.connectors.flatMap((connector) => {
    const authMethods = connector.authMethods.filter((method) => {
      if (
        args.catalog.filteredMethodKeys.has(
          authMethodKey(connector.slug, method.id),
        )
      ) {
        return false;
      }
      if (!method.visible) {
        return false;
      }
      if (
        !connectorAuthMethodFeatureEnabled(
          connector.slug,
          method.id,
          args.featureStates,
        )
      ) {
        return false;
      }
      return true;
    });
    if (authMethods.length === 0) {
      return [];
    }
    return [{ connector, authMethods }];
  });
  // The visible list already filters each replacement by its own OAuth switch.
  // Keep existing accounts manageable without showing two identical choices.
  return visible.map((entry) => {
    const { connector } = entry;
    const replacement = workspaceReplacements.get(connector.slug);
    if (!connector.label || !replacement) {
      return entry;
    }
    const duplicate = visible.some(({ connector: other }) => {
      return other.slug === replacement && other.label === connector.label;
    });
    if (!duplicate) {
      return entry;
    }
    return {
      ...entry,
      connector: { ...connector, label: connector.label + " (Legacy)" },
    };
  });
}

export function iconForCatalog(
  connector: Pick<CatalogEntry, "icon">,
): PublicConnectorCatalogIcon {
  const key = connector.icon.key;
  if (!isConnectorCatalogIconKey(key)) {
    throw new Error(`Invalid connector catalog icon key "${key}"`);
  }
  return {
    url: `${CONNECTOR_CATALOG_ICON_BASE_URL}${key}`,
    invertInDarkMode: connector.icon.invertInDarkMode,
    ...(connector.icon.scale === undefined
      ? {}
      : { scale: connector.icon.scale }),
  };
}

function authMethodSummaryForCatalog(
  method: ConnectorCatalogAuthMethod,
): PublicConnectorCatalogAuthMethodSummary {
  return {
    id: method.id,
    label: method.label,
    description: method.description,
    grantKind: method.grant.kind,
    supportsRefresh: method.access.kind === "refresh-token",
  };
}

export function authMethodDetailForCatalog(
  method: ConnectorCatalogAuthMethod,
): PublicConnectorCatalogAuthMethodDetail {
  return {
    ...authMethodSummaryForCatalog(method),
    manualFields:
      method.grant.kind === "manual"
        ? method.grant.fields.map((field) => {
            return {
              id: field.publicId,
              label: field.label,
              required: field.required,
              placeholder: field.placeholder,
              inputType: field.storage === "variable" ? "text" : "password",
            };
          })
        : [],
    startOptions:
      method.grant.kind === "device-auth"
        ? method.grant.startOptions.map((option) => {
            return {
              id: option.publicId,
              kind: option.kind,
              label: option.label,
              required: option.required,
              defaultValue: option.defaultValue,
              options: option.options.map((choice) => {
                return { ...choice };
              }),
            };
          })
        : [],
  };
}

function connectorCatalogItem(
  effective: EffectiveConnector,
  popularityIndex: ReadonlyMap<
    string,
    number
  > = createConnectorPopularityIndex(),
): PublicConnectorCatalogItem {
  const rank = connectorPopularityRank(
    popularityIndex,
    effective.connector.slug,
  );
  const { hasToolPolicy: _hasToolPolicy, ...permissionSummary } =
    effective.connector.permissionSummary;
  return {
    slug: effective.connector.slug,
    label: effective.connector.label,
    description: effective.connector.description,
    icon: iconForCatalog(effective.connector),
    category: effective.connector.category,
    ...(rank === Number.MAX_SAFE_INTEGER ? {} : { popularityRank: rank }),
    generation: [...effective.connector.generation],
    tags: [...effective.connector.tags],
    mcp: serviceResource(effective.connector.mcp),
    authMethods: effective.authMethods.map(authMethodSummaryForCatalog),
    permissionSummary,
  };
}

function connectorCatalogDetail(
  effective: EffectiveConnector,
  popularityIndex?: ReadonlyMap<string, number>,
): PublicConnectorCatalogDetail {
  return {
    ...connectorCatalogItem(effective, popularityIndex),
    authMethods: effective.authMethods.map(authMethodDetailForCatalog),
  };
}

export function getConnectorCatalogResolutionDetail(
  connector: ConnectorCatalogResolutionConnector,
): PublicConnectorCatalogDetail {
  return connectorCatalogDetail({
    connector: {
      ...connector,
      permissionSummary: connectorCatalogPermissionSummary(connector),
    },
    authMethods: connector.authMethods,
  });
}

interface ConnectorCatalogStatusItemArgs {
  readonly effective: EffectiveConnector;
  readonly popularityIndex: ReadonlyMap<string, number>;
}

type ConnectorCatalogConnectHints = Omit<
  PublicConnectorCatalogStatusItem,
  keyof PublicConnectorCatalogDetail
>;

function connectorCatalogStatusItem(
  args: ConnectorCatalogStatusItemArgs,
): PublicConnectorCatalogStatusItem {
  return {
    ...connectorCatalogDetail(args.effective, args.popularityIndex),
    ...connectorCatalogConnectHints(args),
  };
}

/**
 * The status item without the per-connector detail a list does not show. The
 * permission summary is the costly part: it derives every firewall permission.
 */
function connectorCatalogConnectItem(
  args: ConnectorCatalogStatusItemArgs,
): PublicConnectorCatalogConnectItem {
  const rank = connectorPopularityRank(
    args.popularityIndex,
    args.effective.connector.slug,
  );
  return {
    slug: args.effective.connector.slug,
    label: args.effective.connector.label,
    description: args.effective.connector.description,
    icon: iconForCatalog(args.effective.connector),
    ...(rank === Number.MAX_SAFE_INTEGER ? {} : { popularityRank: rank }),
    authMethods: args.effective.authMethods.map(authMethodDetailForCatalog),
    ...connectorCatalogConnectHints(args),
  };
}

function connectorCatalogConnectHints(
  args: ConnectorCatalogStatusItemArgs,
): ConnectorCatalogConnectHints {
  const [singleMethod] = args.effective.authMethods;

  return {
    singleAuthCodeAuthMethodId:
      args.effective.authMethods.length === 1 &&
      singleMethod?.grant.kind === "auth-code"
        ? singleMethod.id
        : null,
    connectNotice: null,
  };
}

export function connectorCatalogListFromSnapshot(
  args: ExternalCatalogSnapshotArgs,
): PublicConnectorCatalogListResponse {
  const catalog = args.catalog;
  const connectors = effectiveConnectors({
    catalog: catalogSource(catalog),
    featureStates: args.featureStates,
  });
  const popularityIndex = createConnectorPopularityIndex();
  return {
    connectors: connectors.map((connector) => {
      return connectorCatalogItem(connector, popularityIndex);
    }),
  };
}

function connectorMatchesKeyword(
  entry: EffectiveConnector<ConnectorCatalogSearchConnector>,
  keyword: string,
): boolean {
  return (
    entry.connector.slug.toLowerCase().includes(keyword) ||
    entry.connector.label.toLowerCase().includes(keyword)
  );
}

function sortedByPopularity<Connector extends ConnectorCatalogSearchConnector>(
  effective: readonly EffectiveConnector<Connector>[],
): EffectiveConnector<Connector>[] {
  const index = createConnectorPopularityIndex();
  return [...effective].sort((left, right) => {
    return compareConnectorPopularity(index, left.connector, right.connector);
  });
}

function withoutInternalConnectors<
  Connector extends CompatibleCatalogConnector,
>(
  effective: readonly EffectiveConnector<Connector>[],
): EffectiveConnector<Connector>[] {
  return effective.filter((entry) => {
    return !isInternalConnector(entry.connector.slug);
  });
}

/**
 * The keyword-free discovery response. Every category contributes its own top
 * slice, so a category holding a quarter of the catalog cannot crowd out the
 * eleven others, and each slice is ordered by rank rather than alphabetically.
 *
 * Only discovery browses this way. `/api/connectors/search` answers a
 * keyword-free call with a ranked head of the whole catalog, because an agent
 * asking that endpoint for "everything" wants the catalog, not a shelf layout.
 */
function browseEffectiveConnectors(
  effective: readonly EffectiveConnector[],
): EffectiveConnector[] {
  const perCategory = new Map<string, EffectiveConnector[]>();
  for (const entry of withoutInternalConnectors(
    sortedByPopularity(effective),
  )) {
    const bucket = perCategory.get(entry.connector.category);
    if (bucket) {
      if (bucket.length < CONNECTOR_DISCOVERY_PER_CATEGORY) {
        bucket.push(entry);
      }
      continue;
    }
    perCategory.set(entry.connector.category, [entry]);
  }
  return [...perCategory.values()].flat();
}

/** Every connector in one category, best-ranked first. */
function categoryEffectiveConnectors(
  effective: readonly EffectiveConnector[],
  category: string,
): EffectiveConnector[] {
  return withoutInternalConnectors(sortedByPopularity(effective)).filter(
    (entry) => {
      return entry.connector.category === category;
    },
  );
}

function searchEffectiveConnectors<
  Connector extends ConnectorCatalogSearchConnector,
>(
  effective: readonly EffectiveConnector<Connector>[],
  keyword: string | undefined,
  options: { readonly excludeInternal: boolean } = { excludeInternal: false },
): EffectiveConnector<Connector>[] {
  const ranked = options.excludeInternal
    ? withoutInternalConnectors(sortedByPopularity(effective))
    : sortedByPopularity(effective);
  const normalizedKeyword = keyword?.trim().toLowerCase();
  if (!normalizedKeyword) {
    return ranked.slice(0, CONNECTOR_SEARCH_LIMIT);
  }
  return ranked
    .filter((entry) => {
      return connectorMatchesKeyword(entry, normalizedKeyword);
    })
    .slice(0, CONNECTOR_SEARCH_LIMIT);
}

/** How many connectors each category holds, before the per-category slice. */
function categoryConnectorCounts(
  effective: readonly EffectiveConnector[],
): Record<string, number> {
  const counts: Record<string, number> = {};
  for (const entry of effective) {
    if (isInternalConnector(entry.connector.slug)) {
      continue;
    }
    counts[entry.connector.category] =
      (counts[entry.connector.category] ?? 0) + 1;
  }
  return counts;
}

function discoveryEffectiveConnectors(
  effective: readonly EffectiveConnector[],
  args: Pick<
    CatalogDiscoverySnapshotArgs,
    "keyword" | "category" | "savedConnectorSlugs"
  >,
): EffectiveConnector[] {
  if (args.keyword?.trim()) {
    return searchEffectiveConnectors(effective, args.keyword, {
      excludeInternal: true,
    });
  }
  const category = args.category?.trim();
  if (category) {
    // A category is asked for by name, so it answers with the whole category
    // rather than the browse slice. The count the client already shows next to
    // the category is that same number; returning twelve of it would make the
    // count a claim the page cannot keep.
    return categoryEffectiveConnectors(effective, category);
  }
  const savedSlugs = new Set(args.savedConnectorSlugs);
  return [
    ...effective.filter((entry) => {
      return savedSlugs.has(entry.connector.slug);
    }),
    ...browseEffectiveConnectors(effective).filter((entry) => {
      return !savedSlugs.has(entry.connector.slug);
    }),
  ];
}

function preferWorkspaceAgentRoutes(
  hits: BuiltinConnectorSearchItem[],
  keyword: string,
) {
  // Rank the matching agent route before applying --limit. Keep the
  // original account available for triggers and user-initiated access.
  for (const [legacy, replacement] of workspaceReplacements) {
    const official =
      legacy === "google-drive" && /\bslides\b/iu.test(keyword)
        ? SLIDES_MCP
        : replacement;
    const ordinary = hits.findIndex((hit) => {
      return !hit.custom && hit.slug === legacy;
    });
    const mcp = hits.findIndex((hit) => {
      return !hit.custom && hit.slug === official;
    });
    if (ordinary !== -1 && mcp > ordinary) {
      const [preferred] = hits.splice(mcp, 1);
      hits.splice(ordinary, 0, {
        ...preferred!,
        score: hits[ordinary]!.score,
      });
    }
  }
}

function workspaceSearchGuidance(
  connectors: readonly BuiltinConnectorSearchItem[],
  states: ConnectorFeatureStates,
): Omit<BuiltinConnectorSearchResponse, "connectors" | "total"> {
  const mcpOnly = states?.[FeatureSwitchKey.GoogleOAuthRemediation] === true;
  const showGmailGuidance =
    mcpOnly &&
    connectors.some((hit) => {
      return !hit.custom && isGmailConnector(hit.slug);
    });
  return {
    ...(showGmailGuidance ? { gmailMcpOnly: true } : {}),
    ...(mcpOnly
      ? {
          driveMcpOnly: true,
          slidesMcpOnly: true,
          docsMcpOnly: true,
          sheetsMcpOnly: true,
        }
      : {}),
    ...(states?.[googleRemediationSwitch("google-calendar")]
      ? { calendarMcpOnly: true }
      : {}),
    ...(states?.[googleRemediationSwitch("google-contacts")]
      ? { contactsMcpOnly: true }
      : {}),
  };
}

export function connectorCatalogSearchFromSnapshot(
  args: CatalogSearchSnapshotArgs,
): BuiltinConnectorSearchResponse {
  const effective = effectiveConnectors({
    catalog: catalogSource(args.catalog),
    featureStates: args.featureStates,
  });
  const { skillSlugs } = args;
  const keyword = args.keyword?.trim();
  const relevance = keyword ? connectorScorer(keyword) : null;
  const hits: BuiltinConnectorSearchItem[] = [];
  const limit = args.limit ?? CONNECTOR_SEARCH_LIMIT;
  const collect = (connector: SearchableConnector) => {
    const score = relevance ? relevance(connector) : 0;
    if (keyword && score === 0) {
      return;
    }
    hits.push({
      slug: connector.slug,
      label: connector.label,
      description: connector.description,
      authMethods: connector.authMethods.map((method) => {
        return method.id;
      }),
      ...(connector.custom ? { custom: connector.custom } : {}),
      skillAvailable:
        skillSlugs.has(connector.slug) &&
        !(
          !connector.custom &&
          workspaceReplacements.has(connector.slug) &&
          args.featureStates?.[googleRemediationSwitch(connector.slug)] === true
        ),
      score,
    });
  };
  for (const { connector, authMethods } of keyword
    ? effective
    : sortedByPopularity(effective)) {
    if (!keyword && hits.length === limit) {
      break;
    }
    collect({ ...connector, authMethods });
  }
  for (const connector of args.custom) {
    if (!keyword && hits.length === limit) {
      break;
    }
    collect(connector);
  }
  if (keyword) {
    const popularity = createConnectorPopularityIndex();
    hits.sort((a, b) => {
      return (
        b.score - a.score ||
        compareConnectorPopularity(popularity, a, b) ||
        a.slug.localeCompare(b.slug)
      );
    });
    preferWorkspaceAgentRoutes(hits, keyword);
  }
  const connectors = hits.slice(0, limit);
  return {
    connectors,
    ...workspaceSearchGuidance(connectors, args.featureStates),
    total: keyword ? hits.length : effective.length + args.custom.length,
  };
}

export function publicConnectorCatalogStatusFromSource(
  args: ExternalCatalogConnectorReadArgs,
): PublicConnectorCatalogStatusItem | null {
  const effective = effectiveConnectors({
    catalog: args.catalog,
    featureStates: args.featureStates,
  });
  const entry = effective.find((connector) => {
    return connector.connector.slug === args.connectorSlug;
  });
  if (!entry) {
    return null;
  }
  return connectorCatalogStatusItem({
    effective: entry,
    popularityIndex: createConnectorPopularityIndex(),
  });
}

/**
 * Connect items for the connectors a connect surface lists: every connector in
 * the source, or only those that connect in one browser step.
 */
export function connectorCatalogConnectItemsFromSource(
  args: ExternalCatalogSourceArgs & {
    readonly oneClickOnly: boolean;
  },
): PublicConnectorCatalogConnectListResponse {
  const effective = effectiveConnectors(args).filter((entry) => {
    return (
      !args.oneClickOnly ||
      entry.authMethods.some((method) => {
        return isOneClickConnectorGrantKind(method.grant.kind);
      })
    );
  });
  const popularityIndex = createConnectorPopularityIndex();
  return {
    connectors: effective.map((entry) => {
      return connectorCatalogConnectItem({
        effective: entry,
        popularityIndex,
      });
    }),
  };
}

/**
 * Label, icon, and permission presence for connectors a caller already names,
 * limited to the ones visible under the caller's feature switches.
 */
export function connectorBriefsFromSource(
  args: ExternalCatalogSourceArgs,
): readonly BuiltinConnectorBrief[] {
  return effectiveConnectors(args).map((entry) => {
    return {
      slug: entry.connector.slug,
      label: entry.connector.label,
      icon: iconForCatalog(entry.connector),
      hasPermissions: entry.connector.permissionSummary.hasPermissions,
    };
  });
}

export function connectorCatalogStatusFromSource(
  args: ExternalCatalogSourceArgs,
): readonly PublicConnectorCatalogStatusItem[] {
  return connectorCatalogStatusItems(effectiveConnectors(args));
}

export function connectorCatalogDiscoveryFromSnapshot(
  args: CatalogDiscoverySnapshotArgs,
): PublicConnectorCatalogDiscoveryResponse {
  const effective = effectiveConnectors({
    catalog: catalogSource(args.catalog),
    featureStates: args.featureStates,
  });
  return {
    connectors: connectorCatalogStatusItems(
      discoveryEffectiveConnectors(effective, args),
    ),
    totalConnectorCount: effective.length,
    categoryConnectorCounts: categoryConnectorCounts(effective),
  };
}

function connectorCatalogStatusItems(
  effective: readonly EffectiveConnector[],
): PublicConnectorCatalogStatusItem[] {
  const popularityIndex = createConnectorPopularityIndex();
  return effective.map((entry) => {
    return connectorCatalogStatusItem({
      effective: entry,
      popularityIndex,
    });
  });
}

export function publicConnectorCatalogPermissionDetailsFromSource(
  args: ExternalCatalogSourceArgs<CatalogPermissionConnector> & {
    readonly toolsBySlug: ReadonlyMap<string, readonly { name: string }[]>;
  },
): PublicConnectorCatalogPermissionDetail[] {
  return effectiveConnectors(args).flatMap((entry) => {
    const detail = permissionDetail(
      entry,
      args.toolsBySlug.get(entry.connector.slug) ?? [],
      args.featureStates?.[FeatureSwitchKey.GoogleOAuthRemediation] === true,
    );
    return detail ? [detail] : [];
  });
}

function permissionDetail(
  entry: EffectiveConnector<CatalogPermissionConnector>,
  grantsByName: readonly { name: string }[],
  remediation: boolean,
): PublicConnectorCatalogPermissionDetail | null {
  if (
    onlyServiceRoutes(entry.connector.mcp) &&
    entry.connector.firewall.kind !== "mcp"
  ) {
    return null;
  }
  const identity = {
    connectorSlug: entry.connector.slug,
    label: entry.connector.label,
    icon: iconForCatalog(entry.connector),
  };
  const firewall = entry.connector.firewall;
  if (firewall.kind === "none") {
    return null;
  }
  if (firewall.kind === "mcp") {
    return withToolPermissions(
      identity,
      firewall,
      grantsByName,
      !onlyServiceRoutes(entry.connector.mcp),
      remediation,
    );
  }
  const permissions = deriveConnectorCatalogFirewallPermissions(
    firewall.config.apis,
  );
  return {
    ...identity,
    permissionCount: permissions.length,
    permissions: permissions.map((permission) => {
      return { ...permission };
    }),
    categories:
      firewall.categories === null
        ? null
        : {
            categories: { ...firewall.categories.byPermission },
            displayOrder: [...firewall.categories.displayOrder],
          },
    defaultPolicy: compactConnectorCatalogDefaultPolicy({ firewall }),
  };
}
