import type { AuthCodeConnectorAuthProvider } from "../../types";
import {
  buildGoogleAuthorizationUrl,
  exchangeGoogleOAuthCode,
  refreshGoogleToken,
} from "../../oauth/google";
import { oauthRefreshResultToProviderResult } from "../../oauth/types";

const SLUG = "chrome-extension";
const WEB_STORE_SCOPE = "https://www.googleapis.com/auth/chromewebstore";

function requireWebStoreAccess(scopes: readonly string[]) {
  const grantedScopes = new Set(scopes);
  if (!grantedScopes.has(WEB_STORE_SCOPE)) {
    throw new Error("Grant Chrome Web Store access to connect this account.");
  }
}

export const chromeExtensionProvider: AuthCodeConnectorAuthProvider<
  typeof SLUG
> = {
  grant: {
    kind: "auth-code",
    buildAuthUrl: (args) => {
      return buildGoogleAuthorizationUrl(
        args.authCodeGrant,
        SLUG,
        args.authClient.clientId,
        args.redirectUri,
        args.state,
      );
    },
    exchangeCode: async (args) => {
      const result = await exchangeGoogleOAuthCode(
        args.authCodeGrant,
        SLUG,
        args.authClient.clientId,
        args.authClient.clientSecret,
        args.code,
        args.redirectUri,
        args.codeVerifier,
      );
      requireWebStoreAccess(result.scopes);
      if (!result.refreshToken) {
        throw new Error(
          "Sign in again to grant offline Chrome Web Store access.",
        );
      }
      return {
        outputs: {
          accessToken: result.accessToken,
          refreshToken: result.refreshToken,
        },
        expiresIn: result.expiresIn,
        scopes: result.scopes,
        userInfo: {
          id: result.userInfo.id,
          username: result.userInfo.name,
          email: result.userInfo.email,
        },
      };
    },
  },
  access: {
    kind: "refresh-token",
    refresh: async (args, signal) => {
      const result = await refreshGoogleToken(
        SLUG,
        args.authClient.clientId,
        args.authClient.clientSecret,
        args.inputs.refreshToken,
        signal,
      );
      if (result.scopes) requireWebStoreAccess(result.scopes);
      return oauthRefreshResultToProviderResult(result);
    },
  },
  revoke: { kind: "none" },
};
