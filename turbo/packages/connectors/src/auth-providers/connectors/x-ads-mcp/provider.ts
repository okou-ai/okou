import type { AuthCodeConnectorAuthProvider } from "../../types";
import { oauthRefreshResultToProviderResult } from "../../oauth/types";
import {
  buildXAuthorizationUrl,
  exchangeXCodeTokens,
  refreshXToken,
} from "../x/oauth";

export const xAdsMcpProvider: AuthCodeConnectorAuthProvider<"x-ads-mcp"> = {
  grant: {
    kind: "auth-code",
    buildAuthUrl: (args) => {
      const { clientId } = args.authClient;
      return buildXAuthorizationUrl(
        args.authCodeGrant,
        clientId,
        args.redirectUri,
        args.state,
      );
    },
    exchangeCode: async (args) => {
      const { clientId, clientSecret } = args.authClient;
      if (!args.state) {
        throw new Error(
          "X Ads MCP PKCE requires state for code_verifier derivation",
        );
      }
      const result = await exchangeXCodeTokens(
        args.authCodeGrant,
        clientId,
        clientSecret,
        args.code,
        args.redirectUri,
        args.state,
      );
      return {
        outputs: {
          accessToken: result.accessToken,
          refreshToken: result.refreshToken,
        },
        expiresIn: result.expiresIn,
        scopes: result.scopes,
        userInfo: null,
      };
    },
  },
  access: {
    kind: "refresh-token",
    refresh: async (args, signal: AbortSignal) => {
      const { clientId, clientSecret } = args.authClient;
      return oauthRefreshResultToProviderResult(
        await refreshXToken(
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
