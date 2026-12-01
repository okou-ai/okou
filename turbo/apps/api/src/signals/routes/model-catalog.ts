import { getModelRunOptions } from "@okouai/api-contracts/contracts/model-run-options";
import {
  isPiRouteRuntimeCapable,
  piCatalogModel,
} from "@okouai/core/pi-execution";
import {
  isPiRouteClass,
  modelCatalogContract,
} from "@okouai/api-contracts/contracts/model-catalog";
import {
  AUTO_SELECTED_MODEL,
  AUTO_RUN_PROVIDER,
  AUTO_RUN_UPSTREAM_MODEL,
} from "@okouai/core/auto-run-model";
import { command } from "ccstate";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import type { RouteEntry } from "../route-entry";
import {
  isAntigravityModel,
  modelCatalog$,
  resolveCatalogModel,
} from "../services/model-catalog.service";

const getModelCatalog$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const catalog = await get(modelCatalog$);
  signal.throwIfAborted();
  const routes = catalog.routes.filter((route) => {
    if (isAntigravityModel(route.model)) {
      return (
        route.subscriptionType === "antigravity" &&
        catalog.byModel.get(route.model)?.replacedBy === null
      );
    }
    return (
      route.enabled &&
      (route.subscriptionType === "codex-oauth-token" ||
        route.subscriptionType === "claude-code-oauth-token") &&
      catalog.byModel.get(route.model)?.replacedBy === null
    );
  });
  return {
    status: 200 as const,
    body: {
      models: [
        {
          model: AUTO_SELECTED_MODEL,
          displayName: "Auto",
          runOptions: getModelRunOptions(AUTO_SELECTED_MODEL),
          sortOrder: 0,
          replacedBy: null,
          resolvedModel: AUTO_SELECTED_MODEL,
          builtInOnRestrictedPlans: true,
          piRouteClass: "gpt-codex" as const,
        },
        ...catalog.models
          .filter((row) => {
            return row.model !== AUTO_SELECTED_MODEL;
          })
          .map((row) => {
            const resolution = resolveCatalogModel(catalog, row.model);
            if (resolution.kind === "unknown") {
              throw new Error(
                "Catalog row disappeared during metadata projection",
              );
            }
            return {
              model: row.model,
              displayName: row.displayName,
              runOptions: getModelRunOptions(row.model),
              sortOrder: row.sortOrder,
              replacedBy: row.replacedBy,
              resolvedModel: resolution.resolvedModel,
              builtInOnRestrictedPlans: false,
              piRouteClass: isPiRouteClass(row.piRouteClass)
                ? row.piRouteClass
                : null,
            };
          }),
      ],
      routes: [
        {
          model: AUTO_SELECTED_MODEL,
          providerType: "built-in",
          concreteProviderType: AUTO_RUN_PROVIDER,
          subscriptionType: null,
          upstreamModel: AUTO_RUN_UPSTREAM_MODEL,
          enabled: true,
          priority: 0,
          serviceTiers: [],
          defaultServiceTier: null,
          efforts: [],
          defaultEffort: null,
          piRuntimeCapable: isPiRouteRuntimeCapable({
            catalogModel: piCatalogModel(catalog, AUTO_SELECTED_MODEL),
            modelProviderType: "built-in",
            runtimeProviderType: AUTO_RUN_PROVIDER,
          }),
        },
        ...routes.map(
          ({ pricingKind: _kind, pricingProvider: _pricing, ...route }) => {
            return {
              ...route,
              piRuntimeCapable: isPiRouteRuntimeCapable({
                catalogModel: piCatalogModel(catalog, route.model),
                modelProviderType: route.providerType,
                runtimeProviderType: route.concreteProviderType,
              }),
              serviceTiers: [...route.serviceTiers],
              efforts: [...route.efforts],
            };
          },
        ),
      ],
      systemDefaultModel: AUTO_SELECTED_MODEL,
    },
  };
});
export const modelCatalogRoutes: readonly RouteEntry[] = [
  {
    route: modelCatalogContract.get,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        acceptAnySandboxCapability: true,
      },
      getModelCatalog$,
    ),
  },
];
