import type { ConnectorOAuthBinding } from "@okouai/db/jsonb-contracts/connector-oauth";
import type { StoredBuiltinOAuthState } from "./connector-oauth-state.service";
import {
  connectorNativeAppReturnUrl,
  connectorNativeHttpsReturnHostSchema,
  type ConnectorNativeAppReturn,
  type ConnectorNativeCallback,
  type ConnectorNativePlatform,
} from "@okouai/api-contracts/validators/connectors";
import { env } from "../../lib/env";

export function connectorStartUrl(
  attemptId: string,
  providerUrl: string,
  binding?: ConnectorOAuthBinding,
) {
  if (binding?.mode !== "confirmation") {
    return providerUrl;
  }
  const url = new URL("/connectors/oauth/confirm", env("APP_URL"));
  // Installed CLI versions reject fragments. This public ID cannot approve
  // a request or read its target without the owner's workspace session.
  url.searchParams.set("attemptId", attemptId);
  return url.toString();
}

// Keep provider context and registered redirect URIs unchanged. The random state
// remains opaque to providers and can still be consumed by an older API.
const IOS_HTTPS_STATE_PREFIX = "ios-https-v1:";
const ANDROID_HTTPS_STATE_PREFIX = "android-https-v1:";

function connectorNativePlatformFromState(
  state: string,
): ConnectorNativePlatform | undefined {
  if (state.startsWith(IOS_HTTPS_STATE_PREFIX)) {
    return "ios";
  }
  if (state.startsWith(ANDROID_HTTPS_STATE_PREFIX)) {
    return "android";
  }
  return undefined;
}

export function connectorHttpsReturnState(args: {
  readonly state: string;
  readonly nativeCallback: ConnectorNativeCallback | undefined;
}): string {
  if (!args.nativeCallback || connectorHttpsReturnHost() === undefined) {
    return args.state;
  }
  const prefix =
    args.nativeCallback === "android-https"
      ? ANDROID_HTTPS_STATE_PREFIX
      : IOS_HTTPS_STATE_PREFIX;
  return `${prefix}${args.state}`;
}

function connectorHttpsReturnHost(): ConnectorNativeAppReturn["httpsHost"] {
  const url = new URL(env("APP_URL"));
  const host = connectorNativeHttpsReturnHostSchema.safeParse(url.hostname);
  return url.protocol === "https:" && url.port === "" && host.success
    ? host.data
    : undefined;
}

export function connectorHttpsCallbackUrl(
  state: string,
  attemptId: string,
): string | undefined {
  const platform = connectorNativePlatformFromState(state);
  const httpsHost = connectorHttpsReturnHost();
  return platform && httpsHost
    ? connectorNativeAppReturnUrl({
        platform,
        attemptId,
        httpsHost,
      })
    : undefined;
}

/** The server selects the platform at start, before issuing a ticket or receipt. */
export function connectorHttpsReturn(
  state: Pick<StoredBuiltinOAuthState, "id" | "state">,
): ConnectorNativeAppReturn | undefined {
  const platform = connectorNativePlatformFromState(state.state);
  const httpsHost = connectorHttpsReturnHost();
  return platform && httpsHost
    ? { platform, attemptId: state.id, httpsHost }
    : undefined;
}
