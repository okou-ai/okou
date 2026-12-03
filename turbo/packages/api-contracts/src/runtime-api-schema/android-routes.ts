import { kotlinRouteBindings } from "../kotlin-bindings/bindings";
import { androidUpgradeRequiredSchema } from "../contracts/android-client-compatibility";
import { chatConnectorAccessContract } from "../contracts/chat-connector-access";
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

export const androidRouteBindings: readonly RuntimeApiRouteBinding[] = [
  ...kotlinRouteBindings,
  ...retiredConnectorBindings,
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
