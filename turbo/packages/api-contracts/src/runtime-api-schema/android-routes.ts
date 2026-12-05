import { kotlinRouteBindings } from "../kotlin-bindings/bindings";
import { androidUpgradeRequiredSchema } from "../contracts/android-client-compatibility";
import { chatConnectorAccessContract } from "../contracts/chat-connector-access";
import { modelCatalogContract } from "../contracts/model-catalog";
import { platformRealtimeTokenContract } from "../contracts/realtime";
import { runModelsMainContract } from "../contracts/run-models";
import { userModelPreferenceContract } from "../contracts/user-model-preference";
import { workflowsDetailContract } from "../contracts/workflows";
import type { RuntimeApiRouteBinding } from "./routes";

// Installed Android builds retain these contracts after current bindings retire.
const retiredConnectorBindings = [
  {
    name: "connectorOverview",
    route: chatConnectorAccessContract.overview,
  },
  {
    name: "chatConnectorAccess",
    route: chatConnectorAccessContract.getThread,
  },
  {
    name: "chatConnectorOverride",
    route: chatConnectorAccessContract.setThreadOverride,
  },
  {
    name: "connectorAccountDefaults",
    route: chatConnectorAccessContract.accountDefaults,
  },
  {
    name: "connectorAccountDefaultUpdate",
    route: chatConnectorAccessContract.updateAccountDefault,
  },
] as const;

// Installed Android builds retain POST /api/realtime/token until they move to GET /api/realtime/token.
const retiredRealtimeBindings = [
  {
    name: "realtimeToken",
    route: platformRealtimeTokenContract.create,
  },
] as const;

// Installed Android builds retain these model contracts until they move to GET /api/v2/models.
const retiredModelBindings = [
  {
    name: "recoveryCatalog",
    route: modelCatalogContract.get,
  },
  {
    name: "recoveryModels",
    route: runModelsMainContract.list,
  },
  {
    name: "defaultModelPreference",
    route: userModelPreferenceContract.get,
  },
] as const;

// Installed Android builds read workflow run history until the floor excludes builds with the tab.
const retiredWorkflowBindings = [
  {
    name: "workflowRunHistory",
    route: workflowsDetailContract.runHistory,
  },
] as const;

export const androidRouteBindings: readonly RuntimeApiRouteBinding[] = [
  ...kotlinRouteBindings,
  ...retiredConnectorBindings,
  ...retiredRealtimeBindings,
  ...retiredModelBindings,
  ...retiredWorkflowBindings,
].map(({ name, route, ...rest }) => {
  const authenticated = "authenticated" in rest ? rest.authenticated : true;
  return {
    id: `android.${name}`,
    owner: "android",
    route: {
      ...route,
      responses:
        authenticated === false
          ? route.responses
          : { ...route.responses, 426: androidUpgradeRequiredSchema },
    },
  };
});
