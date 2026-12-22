import type { AuthCodeConnectorAuthProvider } from "../../types";
import {
  buildMercuryAuthorizationUrl,
  exchangeMercuryCode,
  refreshMercuryToken,
} from "./oauth";
import { oauthRefreshResultToProviderResult } from "../../oauth/types";
export const mercuryProvider: AuthCodeConnectorAuthProvider<"mercury"> = {
  grant: {
    kind: "auth-code",
    buildAuthUrl: (args) => {
      const { clientId } = args.authClient;
      return buildMercuryAuthorizationUrl(
        args.oauthSettings?.mercuryOAuthEnvironment,
        args.authCodeGrant,
        clientId,
        args.redirectUri,
        args.state,
      );
    },
    exchangeCode: async (args) => {
      const { clientId, clientSecret } = args.authClient;
      const code = args.code;
      const redirectUri = args.redirectUri;
      const state = args.state;
      if (!state) {
        throw new Error(
          "Mercury PKCE requires state for code_verifier derivation",
        );
      }
      const result = await exchangeMercuryCode(
        args.oauthSettings?.mercuryOAuthEnvironment,
        args.authCodeGrant,
        clientId,
        clientSecret,
        code,
        redirectUri,
        state,
      );
      return {
        outputs: {
          accessToken: result.accessToken,
          refreshToken: result.refreshToken,
        },
        expiresIn: result.expiresIn,
        scopes: result.scopes,
        userInfo: {
          id: result.userInfo.id,
          username: result.userInfo.username,
          email: result.userInfo.email,
        },
      };
    },
  },
  access: {
    kind: "refresh-token",
    refresh: async (args, signal: AbortSignal) => {
      const { clientId, clientSecret } = args.authClient;
      return oauthRefreshResultToProviderResult(
        await refreshMercuryToken(
          args.oauthSettings?.mercuryOAuthEnvironment,
          clientId,
          clientSecret,
          args.inputs.refreshToken,
          signal,
        ),
      );
    },
  },
  revoke: { kind: "none" },
};
