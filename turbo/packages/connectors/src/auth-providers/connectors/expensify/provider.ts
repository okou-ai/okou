import type { AuthCodeConnectorAuthProvider } from "../../types";
import { effectiveOAuthScopes, reportedOAuthScopes } from "../../oauth/scope";
import {
  buildExpensifyAuthorizationUrl,
  exchangeExpensifyCode,
  refreshExpensifyToken,
} from "./oauth";

export const expensifyProvider: AuthCodeConnectorAuthProvider<"expensify"> = {
  grant: {
    kind: "auth-code",
    buildAuthUrl: ({ authClient, redirectUri, state }) => {
      return buildExpensifyAuthorizationUrl(
        authClient.clientId,
        redirectUri,
        state,
      );
    },
    async exchangeCode({ authClient, redirectUri, code, codeVerifier }) {
      if (!codeVerifier) {
        throw new Error("Missing Expensify PKCE verifier");
      }
      const tokens = await exchangeExpensifyCode(
        authClient,
        redirectUri,
        code,
        codeVerifier,
      );
      return {
        outputs: {
          accessToken: tokens.access_token,
          refreshToken: tokens.refresh_token,
        },
        expiresIn: tokens.expires_in,
        scopes: effectiveOAuthScopes(tokens.scope, ["integrations:api"], " "),
        userInfo: null,
      };
    },
  },
  access: {
    kind: "refresh-token",
    async refresh({ authClient, inputs }, signal) {
      const tokens = await refreshExpensifyToken(
        authClient,
        inputs.refreshToken,
        signal,
      );
      const scopes = reportedOAuthScopes(tokens.scope, " ");
      return {
        outputs: {
          accessToken: tokens.access_token,
          refreshToken: tokens.refresh_token,
        },
        expiresIn: tokens.expires_in,
        ...(scopes === null ? {} : { scopes }),
      };
    },
  },
  revoke: { kind: "none" },
};
