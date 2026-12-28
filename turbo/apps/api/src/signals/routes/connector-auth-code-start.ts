import type { ConnectorAuthClient } from "@okouai/connectors/connector-auth-method";
import type { FeatureSwitchContext } from "@okouai/core/feature-switch";
import { startConnectorOAuthClient } from "../services/connector-oauth-request.service";
import type { ResolvedConnectorActionMethod } from "../services/connector-action-resolver.service";
import type { ConnectorAuthMethodRuntimeConfig } from "@okouai/connectors/connector-config";
import { buildConnectorAuthCodeAuthorizationUrlWithMethod } from "@okouai/connectors/auth-providers";
import type { AuthUrlResult } from "@okouai/connectors/auth-providers/provider-flow-types";

import { connectorOAuthSettings } from "../../lib/connector-oauth-settings";
import { generateConnectorOAuthState } from "../../lib/connector-oauth-state";

function normalizeAuthUrlResult(result: string | AuthUrlResult): AuthUrlResult {
  return typeof result === "string" ? { url: result } : result;
}

type PrepareBuiltinConnectorAuthCodeStartWithMethodResult =
  | {
      readonly ok: true;
      readonly state: string;
      readonly redirectUri: string;
      readonly authClient: ConnectorAuthClient;
      readonly oauthClientId: string | null;
    }
  | {
      readonly ok: false;
      readonly reason: "auth_client_not_configured" | "wrong_grant_kind";
    };

export type BuiltinAuthorizationMethod = Pick<
  ResolvedConnectorActionMethod,
  "connectorSlug" | "authMethodId" | "method"
> & { readonly features: FeatureSwitchContext | undefined };

export function prepareBuiltinConnectorAuthCodeStartWithMethod(args: {
  readonly resolved: BuiltinAuthorizationMethod;
  readonly redirectUri: string;
}): PrepareBuiltinConnectorAuthCodeStartWithMethodResult {
  if (
    args.resolved.method.grant.kind !== "auth-code" ||
    !args.resolved.method.client
  ) {
    return { ok: false, reason: "wrong_grant_kind" };
  }
  const client = startConnectorOAuthClient(
    args.resolved,
    args.resolved.features,
  );
  if (!client) {
    return { ok: false, reason: "auth_client_not_configured" };
  }
  const state = generateConnectorOAuthState();
  return {
    ok: true,
    state,
    redirectUri: args.redirectUri,
    ...client,
  };
}

export async function buildBuiltinConnectorAuthCodeAuthUrlWithMethod(args: {
  readonly connectorSlug: string;
  readonly authMethodId: string;
  readonly method: ConnectorAuthMethodRuntimeConfig;
  readonly authClient: ConnectorAuthClient;
  readonly redirectUri: string;
  readonly state: string;
}): Promise<AuthUrlResult> {
  return normalizeAuthUrlResult(
    await buildConnectorAuthCodeAuthorizationUrlWithMethod({
      oauthSettings: connectorOAuthSettings(),
      connectorSlug: args.connectorSlug,
      authMethodId: args.authMethodId,
      method: args.method,
      authClient: args.authClient,
      redirectUri: args.redirectUri,
      state: args.state,
    }),
  );
}
