import { computed, type Computed } from "ccstate";
import {
  isFeatureEnabled,
  type FeatureSwitchContext,
} from "@okouai/core/feature-switch";
import { resolveConnectorAuthClient } from "@okouai/connectors/connector-auth-method";
import {
  isTeamsFileGrant,
  TEAMS_FILE_SCOPES,
} from "@okouai/connectors/auth-providers/oauth/microsoft";
import {
  FeatureSwitchKey,
  googleRemediationSwitch,
} from "@okouai/core/feature-switch-key";
import { workspaceReplacements } from "@okouai/connectors/connector-catalog/artifacts/google-workspace";
import { isGmailConnector } from "@okouai/connectors/connector-catalog/artifacts/tool-policy";
import type { ConnectorRuntimeMethod } from "./connector-catalog-runtime.service";
import { createUserFeatureSwitchContext } from "./feature-switches.service";
import { optionalEnv } from "../../lib/env";

const googleUserClient = {
  clientRegistration: "static",
  clientType: "confidential",
  clientIdEnv: "GOOGLE_USER_OAUTH_CLIENT_ID",
  clientSecretEnv: "GOOGLE_USER_OAUTH_CLIENT_SECRET",
} as const;

type OAuthMethod = Pick<
  ConnectorRuntimeMethod,
  "connectorSlug" | "authMethodId" | "method"
>;

// Grants and attempts created before client binding used the catalog client.
export function isOriginalGoogleOAuthClient(clientId: string | null) {
  return (
    clientId === null || clientId === optionalEnv("GOOGLE_OAUTH_CLIENT_ID")
  );
}

export function isGoogleUserConnector(slug: string) {
  return workspaceReplacements.has(slug);
}

// Only new consent selects by rollout. The MCP grants always use the catalog client.
export function startConnectorOAuthClient(
  runtime: OAuthMethod,
  features: FeatureSwitchContext | undefined,
) {
  const client = runtime.method.client;
  if (!client) {
    return undefined;
  }
  const userConnector =
    isGoogleUserConnector(runtime.connectorSlug) &&
    runtime.authMethodId === "oauth";
  const useUserClient =
    userConnector &&
    features &&
    isFeatureEnabled(googleRemediationSwitch(runtime.connectorSlug), features);
  const authClient = resolveConnectorAuthClient(
    useUserClient ? googleUserClient : client,
    optionalEnv,
  );
  if (!authClient) {
    return undefined;
  }
  const oauthClientId =
    userConnector && authClient.clientRegistration === "static"
      ? authClient.clientId
      : null;
  if (useUserClient && isOriginalGoogleOAuthClient(oauthClientId)) {
    return undefined;
  }
  return { authClient, oauthClientId };
}

// Both code exchange and refresh must match the issuing client's public ID.
// A removed or replaced client cannot be substituted by another grant.
export function resolveConnectorOAuthClient(
  runtime: OAuthMethod,
  { oauthClientId }: { readonly oauthClientId: string | null },
) {
  const client = runtime.method.client;
  if (!client) {
    return undefined;
  }
  const useUserClient =
    isGoogleUserConnector(runtime.connectorSlug) &&
    runtime.authMethodId === "oauth" &&
    !isOriginalGoogleOAuthClient(oauthClientId);
  const resolved = resolveConnectorAuthClient(
    useUserClient ? googleUserClient : client,
    optionalEnv,
  );
  if (
    oauthClientId !== null &&
    (resolved?.clientRegistration !== "static" ||
      resolved.clientId !== oauthClientId)
  ) {
    return undefined;
  }
  return resolved;
}

const GMAIL_FILTER_SCOPE =
  "https://www.googleapis.com/auth/gmail.settings.filters";

export function gmailFilterScopeEnabled(
  identity$: Computed<{ readonly orgId: string; readonly userId: string }>,
) {
  const features$ = createUserFeatureSwitchContext(identity$);
  return computed(async (get) => {
    return isFeatureEnabled(
      FeatureSwitchKey.GmailFilterScope,
      await get(features$),
    );
  });
}

// Extend only this user's consent request. The shared catalog describes
// baseline access for existing grants, including mail and draft operations.
export function oauthRequestMethod(
  { connectorSlug, authMethodId, method }: ConnectorRuntimeMethod,
  requestFilters: boolean,
  storedScopes?: readonly string[] | null,
): ConnectorRuntimeMethod["method"] {
  const { client, grant } = method;
  // An intentional file-only connection is current. A standalone Microsoft 365
  // authorization still requests the full catalog grant.
  if (
    connectorSlug === "microsoft-365" &&
    authMethodId === "oauth" &&
    grant.kind === "auth-code" &&
    client &&
    isTeamsFileGrant(storedScopes)
  ) {
    return {
      ...method,
      client,
      grant: { ...grant, scopes: [...TEAMS_FILE_SCOPES] },
    };
  }
  if (
    !requestFilters ||
    !isGmailConnector(connectorSlug) ||
    authMethodId !== "oauth" ||
    grant.kind !== "auth-code" ||
    !client ||
    grant.scopes.includes(GMAIL_FILTER_SCOPE)
  ) {
    return method;
  }
  return {
    ...method,
    client,
    grant: { ...grant, scopes: [...grant.scopes, GMAIL_FILTER_SCOPE] },
  };
}
