import { builtinConnectorOauthDeviceAuthSessionContract } from "@okouai/api-contracts/contracts/connectors";

import type { RouteEntry } from "../route-entry";
import {
  pollBuiltinConnectorOauthDeviceAuthSession$,
  startBuiltinConnectorOauthDeviceAuthSession$,
} from "../services/builtin-connector-oauth-device-auth.service";
import { builtinConnectorSessionRoute } from "./connectors-external-code";

export const builtinConnectorsOauthDeviceAuthRoutes: readonly RouteEntry[] = [
  builtinConnectorSessionRoute(
    builtinConnectorOauthDeviceAuthSessionContract.create,
    startBuiltinConnectorOauthDeviceAuthSession$,
    (input) => {
      return {
        orgId: input.orgId,
        userId: input.userId,
        connectorSlug: input.params.connectorSlug,
        authMethod: input.body.authMethod,
        options: input.body.options,
        account: input.body.account,
      };
    },
  ),
  builtinConnectorSessionRoute(
    builtinConnectorOauthDeviceAuthSessionContract.poll,
    pollBuiltinConnectorOauthDeviceAuthSession$,
    (input) => {
      return {
        orgId: input.orgId,
        userId: input.userId,
        connectorSlug: input.params.connectorSlug,
        sessionId: input.params.sessionId,
        sessionToken: input.body.sessionToken,
      };
    },
    false,
  ),
];
