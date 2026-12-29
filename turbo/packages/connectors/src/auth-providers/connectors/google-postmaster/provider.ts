import type { AuthCodeConnectorAuthProvider } from "../../types";
import {
  buildGoogleAuthorizationUrl,
  exchangeGoogleOAuthCode,
  refreshGoogleToken,
} from "../../oauth/google";
import { oauthRefreshResultToProviderResult } from "../../oauth/types";

const POSTMASTER_TRAFFIC_SCOPE =
  "https://www.googleapis.com/auth/postmaster.traffic.readonly";

function requireTrafficAccess(scopes: readonly string[]) {
  if (!scopes.includes(POSTMASTER_TRAFFIC_SCOPE)) {
    throw new Error(
      "Grant read-only access to Google Postmaster Tools traffic statistics to connect this account.",
    );
  }
}

export const googlePostmasterProvider: AuthCodeConnectorAuthProvider<"google-postmaster"> =
  {
    grant: {
      kind: "auth-code",
      buildAuthUrl: (args) => {
        const { clientId } = args.authClient;
        return buildGoogleAuthorizationUrl(
          args.authCodeGrant,
          "google-postmaster",
          clientId,
          args.redirectUri,
          args.state,
        );
      },
      exchangeCode: async (args) => {
        const { clientId, clientSecret } = args.authClient;
        const result = await exchangeGoogleOAuthCode(
          args.authCodeGrant,
          "google-postmaster",
          clientId,
          clientSecret,
          args.code,
          args.redirectUri,
          args.codeVerifier,
        );
        requireTrafficAccess(result.scopes);
        if (!result.refreshToken) {
          throw new Error(
            "Sign in again to grant offline Google Postmaster Tools access.",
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
      refresh: async (args, signal: AbortSignal) => {
        const { clientId, clientSecret } = args.authClient;
        const result = await refreshGoogleToken(
          "google-postmaster",
          clientId,
          clientSecret,
          args.inputs.refreshToken,
          signal,
        );
        if (result.scopes) requireTrafficAccess(result.scopes);
        return oauthRefreshResultToProviderResult(result);
      },
    },
    revoke: { kind: "none" },
  };
