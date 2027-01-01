import { connectorSlugSchema } from "@okouai/api-contracts/contracts/connector-identity";
import { connectorSyncContract } from "@okouai/api-contracts/contracts/connector-sync";
import { connectorSync } from "../services/connector-sync.service";
import { customConnectorVisibleTo } from "../services/custom-connector-access";
import { command, computed, type Computed } from "ccstate";
import {
  connectedConnectorsContract,
  type ConnectedConnectors,
} from "@okouai/api-contracts/contracts/connected-connectors";
import {
  chatConnectorAccessContract,
  type MemberConnectorOverviewEntry,
} from "@okouai/api-contracts/contracts/chat-connector-access";
import type { ConnectorAccountTarget } from "@okouai/api-contracts/contracts/connector-accounts";
import { isIntegrationManagedCustomConnectorProviderAdapter } from "@okouai/api-contracts/contracts/custom-connectors";
import {
  getAllFeatureStates,
  type FeatureSwitchContext,
} from "@okouai/core/feature-switch";

import {
  connectorCatalog,
  connectorCatalogEntries,
} from "@okouai/db/runtime/connector-catalog";
import { connectors } from "@okouai/db/runtime/connector";
import { orgCustomConnectors } from "@okouai/db/schema/org-custom-connector";
import { orgCustomConnectorOauthConfigs } from "@okouai/db/schema/org-custom-connector-oauth-config";
import { and, eq, exists } from "drizzle-orm";

import { providerUnavailable } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { queryOf } from "../context/request";
import { db$ } from "../external/db";
import type { RouteEntry } from "../route-entry";
import { builtinConnectorAccountSlugs } from "../services/connector-account-lifecycle.service";
import {
  currentCatalogSchema,
  catalogIdentityColumns,
  connectorCatalogDisplayColumns,
} from "../services/connector-catalog-columns";
import {
  connectorBriefsFromSource,
  connectorCatalogStatusFromSource,
} from "../services/connector-catalog-external-reader.service";
import {
  personalToolCounts$,
  withPersonalTools,
} from "../services/connector-tool-policy";
import { isConnectorCatalogUnavailableError } from "../services/connector-catalog-reader.service";
import {
  connectorCatalogSlugJoin,
  connectorCatalogSlugSourceFromRows,
} from "../services/connector-catalog-slug-source.service";
import { effectiveCustomConnectorPermissionBundleRef } from "../services/feishu-custom-connector-permissions";
import { createUserFeatureSwitchContext } from "../services/feature-switches.service";
import { memberConnectorOverview } from "../services/chat-connector-overview.service";
import { settle } from "../utils";

interface ConnectorOwner {
  readonly orgId: string;
  readonly userId: string;
  readonly target?: ConnectorAccountTarget;
  readonly directorySlugs?: readonly string[];
}

/** Shared member discovery policy for directory and Chat overview reads. */
function connectedConnectorData(
  owner$: Computed<ConnectorOwner>,
  context$: Computed<Promise<FeatureSwitchContext>>,
) {
  const builtinSlugs$ = builtinConnectorAccountSlugs(owner$);
  const builtinSource$ = computed(async (get) => {
    const owner = get(owner$);
    if (owner.target?.kind === "custom") {
      return null;
    }
    const [saved, context] = await Promise.all([
      owner.directorySlugs ?? get(builtinSlugs$),
      get(context$),
    ]);
    const target = owner.target;
    const slugs = target
      ? saved.filter((slug) => {
          return slug === target.connectorSlug;
        })
      : saved;
    if (slugs.length === 0) {
      return null;
    }
    const rows = await get(db$)
      .select({
        current: catalogIdentityColumns,
        entry: connectorCatalogDisplayColumns,
      })
      .from(connectorCatalog)
      .leftJoin(connectorCatalogEntries, connectorCatalogSlugJoin(slugs))
      .where(currentCatalogSchema);
    return {
      slugs,
      catalog: connectorCatalogSlugSourceFromRows(rows, slugs),
      featureStates: getAllFeatureStates(context),
    };
  });
  const builtinBriefs$ = computed(async (get) => {
    const source = await get(builtinSource$);
    if (!source) {
      return [];
    }
    return connectorBriefsFromSource({
      catalog: source.catalog,
      featureStates: source.featureStates,
    });
  });
  const customBriefs$ = computed(async (get) => {
    const owner = get(owner$);
    if (owner.target?.kind === "builtin") {
      return [];
    }
    const db = get(db$);
    const rows = await db
      .select({
        id: orgCustomConnectors.id,
        slug: orgCustomConnectors.slug,
        displayName: orgCustomConnectors.displayName,
        permissionBundleRef: orgCustomConnectors.permissionBundleRef,
        authMode: orgCustomConnectors.authMode,
        prefixTemplates: orgCustomConnectors.prefixTemplates,
        oauthProviderAdapter: orgCustomConnectorOauthConfigs.providerAdapter,
      })
      .from(orgCustomConnectors)
      .leftJoin(
        orgCustomConnectorOauthConfigs,
        and(
          eq(
            orgCustomConnectorOauthConfigs.connectorId,
            orgCustomConnectors.id,
          ),
          eq(orgCustomConnectorOauthConfigs.orgId, orgCustomConnectors.orgId),
        ),
      )
      .where(
        and(
          eq(orgCustomConnectors.orgId, owner.orgId),
          customConnectorVisibleTo(owner.userId),
          exists(
            db
              .select({ id: connectors.id })
              .from(connectors)
              .where(
                and(
                  eq(connectors.orgId, owner.orgId),
                  eq(connectors.userId, owner.userId),
                  eq(connectors.customConnectorId, orgCustomConnectors.id),
                  owner.target?.kind === "custom"
                    ? eq(
                        connectors.customConnectorId,
                        owner.target.customConnectorId,
                      )
                    : undefined,
                ),
              ),
          ),
        ),
      )
      .orderBy(orgCustomConnectors.displayName);
    return rows.map((row) => {
      return {
        id: row.id,
        slug: row.slug,
        displayName: row.displayName,
        permissionBundleRef: effectiveCustomConnectorPermissionBundleRef(row),
        integrationManaged: isIntegrationManagedCustomConnectorProviderAdapter(
          row.oauthProviderAdapter,
        ),
      };
    });
  });
  const briefs$ = computed(
    async (
      get,
    ): Promise<
      Pick<ConnectedConnectors, "builtinConnectors" | "customConnectors">
    > => {
      const [builtinConnectors, customConnectors] = await Promise.all([
        get(builtinBriefs$),
        get(customBriefs$),
      ]);
      return { builtinConnectors: [...builtinConnectors], customConnectors };
    },
  );
  return { briefs$, builtinSource$, customBriefs$ };
}

function connectedConnectorBriefs(
  owner$: Computed<ConnectorOwner>,
  context$: Computed<Promise<FeatureSwitchContext>>,
) {
  return connectedConnectorData(owner$, context$).briefs$;
}

const owner$ = computed((get) => {
  const { orgId, userId } = get(organizationAuthContext$);
  return { orgId, userId };
});
const context$ = createUserFeatureSwitchContext(owner$);
const connectedData = connectedConnectorData(owner$, context$);
const list$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "no-store");
  const result = await settle(
    (async (): Promise<ConnectedConnectors> => {
      const [source, customConnectors] = await Promise.all([
        get(connectedData.builtinSource$),
        get(connectedData.customBriefs$),
      ]);
      signal.throwIfAborted();
      if (!source) {
        return {
          builtinConnectors: [],
          customConnectors,
          builtinCatalog: [],
        };
      }
      const builtinConnectors = [
        ...connectorBriefsFromSource({
          catalog: source.catalog,
          featureStates: source.featureStates,
        }),
      ];
      let catalog = source.catalog;
      if (
        catalog.connectors.some(({ permissionSummary }) => {
          return permissionSummary.hasToolPolicy;
        })
      ) {
        const counts = await set(
          personalToolCounts$,
          get(owner$),
          catalog.identity.catalogDigest,
          source.slugs,
        );
        signal.throwIfAborted();
        if (counts.size) {
          catalog = {
            ...catalog,
            connectors: catalog.connectors.map((entry) => {
              return withPersonalTools(entry, counts);
            }),
          };
        }
      }
      const builtinCatalog = [
        ...connectorCatalogStatusFromSource({
          catalog,
          featureStates: source.featureStates,
        }),
      ];
      return { builtinConnectors, customConnectors, builtinCatalog };
    })(),
  );
  signal.throwIfAborted();
  if (!result.ok) {
    if (isConnectorCatalogUnavailableError(result.error)) {
      return providerUnavailable(
        "Connector catalog is temporarily unavailable",
      );
    }
    throw result.error;
  }
  return { status: 200 as const, body: result.value };
});

const ownerAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  accept: ["session"],
} as const;

const memberOverviewTargetScope$ = computed((get) => {
  return {
    ...get(owner$),
    target: get(queryOf(chatConnectorAccessContract.memberOverviewTarget)),
  };
});
const memberOverviewOwner$ = computed((get) => {
  const { directorySlugs } = get(
    queryOf(chatConnectorAccessContract.memberOverview),
  );
  if (directorySlugs === undefined) {
    return get(owner$);
  }
  const slugs = new Set(
    directorySlugs.split(",").filter((slug) => {
      return connectorSlugSchema.safeParse(slug).success;
    }),
  );
  return { ...get(owner$), directorySlugs: [...slugs] };
});
const memberOverview$ = memberConnectorOverview(
  memberOverviewOwner$,
  connectedConnectorBriefs(memberOverviewOwner$, context$),
);
const memberOverviewTarget$ = memberConnectorOverview(
  memberOverviewTargetScope$,
  connectedConnectorBriefs(memberOverviewTargetScope$, context$),
);
function memberOverviewHandler(
  entries$: Computed<Promise<MemberConnectorOverviewEntry[]>>,
) {
  return command(async ({ get, set }, signal: AbortSignal) => {
    set(setResHeader$, "Cache-Control", "no-store");
    const result = await settle(get(entries$));
    signal.throwIfAborted();
    if (!result.ok) {
      if (isConnectorCatalogUnavailableError(result.error)) {
        return providerUnavailable(
          "Connector catalog is temporarily unavailable",
        );
      }
      throw result.error;
    }
    return { status: 200 as const, body: result.value };
  });
}

const directory$ = connectorSync(owner$, queryOf(connectorSyncContract.read));
const syncHandler$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const body = await get(directory$);
  signal.throwIfAborted();
  return { status: 200 as const, body };
});

export const connectedConnectorsRoutes: readonly RouteEntry[] = [
  {
    route: connectorSyncContract.read,
    handler: authRoute(ownerAuth, syncHandler$),
  },
  {
    route: chatConnectorAccessContract.memberOverview,
    handler: authRoute(ownerAuth, memberOverviewHandler(memberOverview$)),
  },
  {
    route: chatConnectorAccessContract.memberOverviewTarget,
    handler: authRoute(ownerAuth, memberOverviewHandler(memberOverviewTarget$)),
  },
  {
    route: connectedConnectorsContract.list,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        agentAccess: true,
      },
      list$,
    ),
  },
];
