import type { ConnectorSlug } from "@okouai/api-contracts/contracts/connector-identity";
import {
  toolDetail,
  personalToolCounts$,
  withToolPermissions,
} from "../services/connector-tool-policy";
import { connectorCatalogContract } from "@okouai/api-contracts/contracts/connector-catalog";
import { getAllFeatureStates } from "@okouai/core/feature-switch";
import {
  connectorCatalog,
  connectorCatalogEntries,
} from "@okouai/db/runtime/connector-catalog";
import { command, computed } from "ccstate";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { pathParamsOf, queryOf } from "../context/request";
import { db$ } from "../external/db";
import { setResHeader$ } from "../context/hono";
import type { RouteEntry } from "../route-entry";
import {
  createUserFeatureSwitchContext,
  userFeatureSwitchOverrides,
} from "../services/feature-switches.service";
import {
  publicConnectorCatalogPermissionDetail,
  isConnectorCatalogUnavailableError,
} from "../services/connector-catalog-reader.service";
import {
  connectorCatalogDisplayColumns,
  materializeConnectorCatalogDisplayRow,
  type ConnectorCatalogDisplayConnector,
} from "../services/connector-catalog-columns";
import {
  catalogSource,
  connectorCatalogStatusFromSnapshot,
  connectorCatalogConnectItemsFromSource,
  connectorCatalogListFromSnapshot,
  connectorCatalogDiscoveryFromSnapshot,
  loadAcceptedDisplayConnectorCatalogSnapshot$,
  publicConnectorCatalogStatusFromSource,
  type ConnectorCatalogSlugSource,
} from "../services/connector-catalog-external-reader.service";
import {
  connectorCatalogCurrentWhere,
  connectorCatalogSlugJoin,
  connectorCatalogSlugSourceFromRows,
} from "../services/connector-catalog-slug-source.service";
import { notFound, providerUnavailable } from "../../lib/error";
import { settle } from "../utils";
import { connectorIconResponse } from "../services/connector-icon-response";
import { builtinConnectorAccountSlugs } from "../services/connector-account-lifecycle.service";
import { acceptedConnectorCatalogRelease$ } from "../services/connector-catalog-release.service";

const savedBuiltinSlugs$ = builtinConnectorAccountSlugs(
  organizationAuthContext$,
);

export const connectorCatalogAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  requiredCapability: "connector:read",
} as const;

function connectorCatalogNotFound() {
  return notFound("Connector catalog item not found");
}

function connectorCatalogUnavailable() {
  return providerUnavailable("Connector catalog is temporarily unavailable");
}

async function settleConnectorCatalogRead<T>(
  read: Promise<T>,
  signal: AbortSignal,
): Promise<{ readonly ok: true; readonly value: T } | { readonly ok: false }> {
  const result = await settle(read, signal);
  if (result.ok) {
    return result;
  }
  if (isConnectorCatalogUnavailableError(result.error)) {
    return { ok: false };
  }
  throw result.error;
}

const connectorCatalogRequestContext$ = command(async ({ get }) => {
  const auth = get(organizationAuthContext$);
  const overrides = await get(
    userFeatureSwitchOverrides(auth.orgId, auth.userId),
  );
  const featureSwitchContext = {
    orgId: auth.orgId,
    userId: auth.userId,
    overrides,
  };
  get(db$);
  return {
    featureStates: getAllFeatureStates(featureSwitchContext),
  };
});

function withPersonalTools<
  T extends Pick<
    ConnectorCatalogDisplayConnector,
    "slug" | "permissionSummary"
  >,
>(entry: T, counts: ReadonlyMap<string, number>) {
  const extra = counts.get(entry.slug);
  if (!extra) {
    return entry;
  }
  const { permissionSummary } = entry;
  return {
    ...entry,
    permissionSummary: {
      ...permissionSummary,
      hasPermissions: true,
      permissionCount: permissionSummary.permissionCount + extra,
    },
  };
}

const memberDisplayCatalog$ = command(async ({ get, set }) => {
  const snapshot = await set(loadAcceptedDisplayConnectorCatalogSnapshot$);
  if (snapshot.identity.schemaVersion !== 5) {
    return snapshot;
  }
  const { orgId, userId } = get(organizationAuthContext$);
  const counts = await set(
    personalToolCounts$,
    { orgId, userId },
    snapshot.identity.catalogDigest,
  );
  if (!counts.size) {
    return snapshot;
  }
  const connectors = snapshot.artifact.connectors.map((entry) => {
    return withPersonalTools(entry, counts);
  });
  return {
    ...snapshot,
    artifact: { connectors },
    connectorBySlug: new Map(
      connectors.map((entry) => {
        return [entry.slug, entry];
      }),
    ),
  };
});
const listConnectorCatalogInner$ = command(
  async ({ set }, signal: AbortSignal) => {
    const context = await set(connectorCatalogRequestContext$);
    signal.throwIfAborted();

    const catalog = await settleConnectorCatalogRead(
      (async () => {
        const snapshot = await set(memberDisplayCatalog$);
        return connectorCatalogListFromSnapshot({
          featureStates: context.featureStates,
          catalog: snapshot,
        });
      })(),
      signal,
    );
    if (!catalog.ok) {
      return connectorCatalogUnavailable();
    }

    return { status: 200 as const, body: catalog.value };
  },
);

const loadDisplayCatalogSlugs$ = command(
  async ({ get }, slugs: readonly ConnectorSlug[]) => {
    const rows = await get(db$)
      .select({
        current: {
          schemaVersion: connectorCatalog.schemaVersion,
          hash: connectorCatalog.hash,
        },
        entry: connectorCatalogDisplayColumns,
      })
      .from(connectorCatalog)
      .leftJoin(connectorCatalogEntries, connectorCatalogSlugJoin(slugs))
      .where(connectorCatalogCurrentWhere());
    return connectorCatalogSlugSourceFromRows(
      rows.map((row) => {
        return {
          current: row.current,
          entry:
            row.entry === null
              ? null
              : materializeConnectorCatalogDisplayRow(row.entry),
        };
      }),
      slugs,
    );
  },
);

const listConnectorCatalogStatusInner$ = command(
  async ({ set }, signal: AbortSignal) => {
    const context = await set(connectorCatalogRequestContext$);
    signal.throwIfAborted();

    const featureStates = context.featureStates;
    const catalog = await settleConnectorCatalogRead(
      (async () => {
        const snapshot = await set(memberDisplayCatalog$);
        return connectorCatalogStatusFromSnapshot({
          featureStates,
          catalog: snapshot,
        });
      })(),
      signal,
    );
    if (!catalog.ok) {
      return connectorCatalogUnavailable();
    }

    return { status: 200 as const, body: catalog.value };
  },
);

/**
 * Metadata for connect surfaces.
 * Shared by the one-click picker and the onboarding sources.
 */
export const listConnectorCatalogConnectItems$ = command(
  async (
    { set },
    filter:
      | {
          readonly kind: "slugs";
          readonly connectorSlugs: readonly ConnectorSlug[];
        }
      | { readonly kind: "one-click" },
    signal: AbortSignal,
  ) => {
    const context = await set(connectorCatalogRequestContext$);
    signal.throwIfAborted();

    const catalog = await settleConnectorCatalogRead(
      (async () => {
        const featureStates = context.featureStates;
        let source: ConnectorCatalogSlugSource<ConnectorCatalogDisplayConnector>;
        if (filter.kind === "slugs") {
          const slugs = filter.connectorSlugs;
          if (slugs.length === 0) {
            source = { connectors: [], filteredMethodKeys: new Set<string>() };
          } else {
            source = await set(loadDisplayCatalogSlugs$, slugs);
          }
        } else {
          source = catalogSource(
            await set(loadAcceptedDisplayConnectorCatalogSnapshot$),
          );
        }
        return connectorCatalogConnectItemsFromSource({
          catalog: source,
          featureStates,
          oneClickOnly: filter.kind === "one-click",
        });
      })(),
      signal,
    );
    if (!catalog.ok) {
      return connectorCatalogUnavailable();
    }

    return { status: 200 as const, body: catalog.value };
  },
);

const listOneClickConnectorCatalogInner$ = command(
  async ({ set }, signal: AbortSignal) => {
    return await set(
      listConnectorCatalogConnectItems$,
      { kind: "one-click" },
      signal,
    );
  },
);

const discoverConnectorCatalogInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const query = get(queryOf(connectorCatalogContract.discovery));
    const context = await set(connectorCatalogRequestContext$);
    signal.throwIfAborted();
    const savedConnectorSlugs = await get(savedBuiltinSlugs$);
    signal.throwIfAborted();

    const catalogDiscoveryFeatureStates = context.featureStates;
    const catalogDiscoveryKeyword = query.keyword;
    const catalogDiscoveryCategory = query.category;
    const catalog = await settleConnectorCatalogRead(
      (async () => {
        const snapshot = await set(memberDisplayCatalog$);
        return connectorCatalogDiscoveryFromSnapshot({
          featureStates: catalogDiscoveryFeatureStates,
          savedConnectorSlugs,
          keyword: catalogDiscoveryKeyword,
          category: catalogDiscoveryCategory,
          catalog: snapshot,
        });
      })(),
      signal,
    );
    if (!catalog.ok) {
      return connectorCatalogUnavailable();
    }

    return { status: 200 as const, body: catalog.value };
  },
);

const getConnectorCatalogInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const featureStates = getAllFeatureStates(
      await get(connectorCatalogFeatureContext$),
    );
    signal.throwIfAborted();

    const params = get(pathParamsOf(connectorCatalogContract.get));
    const connector = await settleConnectorCatalogRead(
      (async () => {
        const catalog = await set(loadDisplayCatalogSlugs$, [
          params.connectorSlug,
        ]);
        const item = publicConnectorCatalogStatusFromSource({
          catalog,
          connectorSlug: params.connectorSlug,
          featureStates,
        });
        if (!item || catalog.identity.schemaVersion !== 5) {
          return item;
        }
        const { orgId, userId } = get(organizationAuthContext$);
        const counts = await set(
          personalToolCounts$,
          { orgId, userId },
          catalog.identity.catalogDigest,
          item.slug,
        );
        return withPersonalTools(item, counts);
      })(),
      signal,
    );
    if (!connector.ok) {
      return connectorCatalogUnavailable();
    }
    if (!connector.value) {
      return connectorCatalogNotFound();
    }

    return { status: 200 as const, body: { connector: connector.value } };
  },
);

// The logo is a public asset. Resolve it against the accepted release without
// reading an account, an organization's catalog, or a connector's auth methods.
const getConnectorCatalogIcon$ = command(
  async ({ get }, signal: AbortSignal) => {
    const { connectorSlug } = get(pathParamsOf(connectorCatalogContract.icon));
    const [row] = await get(db$)
      .select({ icon: connectorCatalogEntries.icon })
      .from(connectorCatalog)
      .leftJoin(
        connectorCatalogEntries,
        connectorCatalogSlugJoin([connectorSlug]),
      )
      .where(connectorCatalogCurrentWhere());
    signal.throwIfAborted();
    if (!row) {
      return connectorCatalogUnavailable();
    }
    if (!row.icon) {
      return connectorCatalogNotFound();
    }
    return connectorIconResponse(row.icon, signal);
  },
);

const connectorCatalogIdentity$ = computed((get) => {
  const { orgId, userId } = get(organizationAuthContext$);
  return Promise.resolve({ orgId, userId });
});
const connectorCatalogFeatureContext$ = createUserFeatureSwitchContext(
  connectorCatalogIdentity$,
);

const connectorCatalogPermissionsScope$ = computed(async (get) => {
  const featureContext = await get(connectorCatalogFeatureContext$);
  const params = get(pathParamsOf(connectorCatalogContract.permissions));
  return {
    connectorSlug: params.connectorSlug,
    featureStates: getAllFeatureStates(featureContext),
  };
});

const connectorCatalogPermissions$ = publicConnectorCatalogPermissionDetail(
  connectorCatalogPermissionsScope$,
);

const toolDetail$ = toolDetail(
  computed(async (get) => {
    const identity = await get(connectorCatalogIdentity$);
    return {
      ...identity,
      slug: (await get(connectorCatalogPermissionsScope$)).connectorSlug,
    };
  }),
);
const getConnectorCatalogPermissionsInner$ = command(
  async ({ get }, signal: AbortSignal) => {
    await get(connectorCatalogPermissionsScope$);
    signal.throwIfAborted();

    const permissions = await settleConnectorCatalogRead(
      get(connectorCatalogPermissions$),
      signal,
    );
    if (!permissions.ok) {
      return connectorCatalogUnavailable();
    }
    if (!permissions.value) {
      return connectorCatalogNotFound();
    }

    const view = await get(toolDetail$);
    signal.throwIfAborted();
    if (view.kind === "unavailable") {
      return connectorCatalogUnavailable();
    }
    const detail =
      view.kind === "tools"
        ? withToolPermissions(permissions.value, view, view.grantsByName)
        : permissions.value;
    if (!("permissions" in detail)) {
      return connectorCatalogNotFound();
    }
    return { status: 200 as const, body: { permissions: detail } };
  },
);

const getConnectorCatalogReleaseInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const catalog = await get(acceptedConnectorCatalogRelease$);
    signal.throwIfAborted();
    set(setResHeader$, "Cache-Control", "no-store");
    return { status: 200 as const, body: { catalog } };
  },
);

export const connectorCatalogRoutes: readonly RouteEntry[] = [
  {
    route: connectorCatalogContract.list,
    handler: authRoute(connectorCatalogAuth, listConnectorCatalogInner$),
  },
  {
    route: connectorCatalogContract.status,
    handler: authRoute(connectorCatalogAuth, listConnectorCatalogStatusInner$),
  },
  {
    route: connectorCatalogContract.discovery,
    handler: authRoute(connectorCatalogAuth, discoverConnectorCatalogInner$),
  },
  {
    route: connectorCatalogContract.oneClick,
    handler: authRoute(
      connectorCatalogAuth,
      listOneClickConnectorCatalogInner$,
    ),
  },
  {
    route: connectorCatalogContract.release,
    handler: authRoute(connectorCatalogAuth, getConnectorCatalogReleaseInner$),
  },
  {
    route: connectorCatalogContract.get,
    handler: authRoute(connectorCatalogAuth, getConnectorCatalogInner$),
  },
  {
    route: connectorCatalogContract.icon,
    handler: getConnectorCatalogIcon$,
  },
  {
    route: connectorCatalogContract.permissions,
    handler: authRoute(
      connectorCatalogAuth,
      getConnectorCatalogPermissionsInner$,
    ),
  },
];
