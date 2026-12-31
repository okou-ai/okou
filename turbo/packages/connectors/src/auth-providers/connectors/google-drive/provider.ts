import type { AuthCodeConnectorAuthProvider } from "../../types";
import {
  buildGoogleAuthorizationUrl,
  exchangeGoogleOAuthCode,
  refreshGoogleToken,
} from "../../oauth/google";
import { oauthRefreshResultToProviderResult } from "../../oauth/types";

type WorkspaceConnector =
  | "google-drive"
  | "google-workspace-drive-mcp"
  | "google-workspace-slides-mcp"
  | "google-workspace-docs-mcp"
  | "google-workspace-sheets-mcp"
  | "google-workspace-calendar-mcp"
  | "google-workspace-people-mcp";

export function googleWorkspaceProvider(
  slug: WorkspaceConnector,
): AuthCodeConnectorAuthProvider<WorkspaceConnector> {
  return {
    grant: {
      kind: "auth-code",
      buildAuthUrl: (args) => {
        const { clientId } = args.authClient;
        const redirectUri = args.redirectUri;
        const state = args.state;
        return buildGoogleAuthorizationUrl(
          args.authCodeGrant,
          slug,
          clientId,
          redirectUri,
          state,
        );
      },
      exchangeCode: async (args) => {
        const { clientId, clientSecret } = args.authClient;
        const code = args.code;
        const redirectUri = args.redirectUri;
        const result = await exchangeGoogleOAuthCode(
          args.authCodeGrant,
          slug,
          clientId,
          clientSecret,
          code,
          redirectUri,
          args.codeVerifier,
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
        const refreshToken = args.inputs.refreshToken;
        return oauthRefreshResultToProviderResult(
          await refreshGoogleToken(
            slug,
            clientId,
            clientSecret,
            refreshToken,
            signal,
          ),
        );
      },
    },
    revoke: { kind: "none" },
  };
}
