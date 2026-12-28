import type { OpenIdAuthConnectorAuthProvider } from "../../types";
import {
  buildSteamOpenIdAuthorizationUrl,
  parseSteamOpenIdCallback,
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
    parseCallback: parseSteamOpenIdCallback,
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
