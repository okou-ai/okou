import { connectorAuthCodeGrantCallbackOrigin } from "@okouai/connectors/connector-auth-method";
import { isConnectorAppOauthCallbackEnabled } from "@okouai/connectors/app-oauth-callback";
import type { ConnectorAuthMethodRuntimeConfig } from "@okouai/connectors/connector-config";

import { env } from "../../lib/env";
import { getOAuthApiOrigin } from "../../lib/oauth-origin";

export function getBuiltinConnectorOAuthCallbackUrlForMethod(args: {
  readonly request: Request;
  readonly method: ConnectorAuthMethodRuntimeConfig;
  readonly connectorSlug: string;
  readonly callbackTarget: "app" | undefined;
}): string {
  if (args.method.grant.kind !== "auth-code") {
    throw new Error("Auth-code connector method required");
  }
  const callbackOrigin = connectorAuthCodeGrantCallbackOrigin(
    args.method.grant,
  );
  // Providers of Web-origin connectors register the App callback, so clients
  // that omit the target (the CLI and Android) use it as well. Everything else
  // returns to the API directly.
  if (
    (args.callbackTarget === "app" || callbackOrigin === "web") &&
    isConnectorAppOauthCallbackEnabled(args.connectorSlug)
  ) {
    return new URL(
      `/connectors/${encodeURIComponent(args.connectorSlug)}/callback`,
      env("APP_URL"),
    ).toString();
  }
  return new URL(
    `/api/connectors/${encodeURIComponent(args.connectorSlug)}/callback`,
    getOAuthApiOrigin(args.request),
  ).toString();
}

export function getBuiltinConnectorOpenIdCallbackOriginForMethod(args: {
  readonly request: Request;
  readonly method: ConnectorAuthMethodRuntimeConfig;
}): string {
  if (args.method.grant.kind !== "openid-auth") {
    throw new Error("OpenID connector method required");
  }
  return getOAuthApiOrigin(args.request);
}
