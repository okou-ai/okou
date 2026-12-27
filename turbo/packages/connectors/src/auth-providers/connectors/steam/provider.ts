import type { OpenIdAuthConnectorAuthProvider } from "../../types";
import {
  buildSteamOpenIdAuthorizationUrl,
  validateSteamOpenIdCallback,
  verifySteamOpenIdCallback,
} from "./openid";

export const steamProvider: OpenIdAuthConnectorAuthProvider<"steam"> = {
  grant: {
    kind: "openid-auth",
    buildAuthUrl: (args) => {
      return buildSteamOpenIdAuthorizationUrl({
        returnTo: args.returnTo,
        realm: args.realm,
      });
    },
    validateCallback: validateSteamOpenIdCallback,
    verifyCallback: async (args, signal: AbortSignal) => {
      const result = await verifySteamOpenIdCallback(args, signal);
      return {
        outputs: {
          steamId: result.steamId,
        },
        scopes: [],
        userInfo: {
          id: result.steamId,
          username: result.steamId,
          email: null,
        },
      };
    },
  },
  access: { kind: "none" },
  revoke: { kind: "none" },
};
