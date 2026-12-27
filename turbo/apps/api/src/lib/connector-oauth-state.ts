import type { ConnectorAccountMutationIntent } from "@okouai/api-contracts/contracts/connector-accounts";
import type { ConnectorOAuthBinding } from "@okouai/db/jsonb-contracts/connector-oauth";
import { logger } from "./log";
import { nowDate } from "./time";

const connectorOAuthLog = logger("api:connector-oauth");

type OAuthFamily = ConnectorOAuthBinding["family"] | "custom-automatic";

// Count logical exchanges independently of staged returns and completions.
// Keep provider data, credentials and identities out of these events.
export function recordConnectorOAuthEvent(
  event:
    | { phase: "exchange"; family: OAuthFamily }
    | {
        phase: "staged";
        family: ConnectorOAuthBinding["family"];
        mode: ConnectorOAuthBinding["mode"];
        pendingBytes: number;
        elapsedMs: number;
      }
    | {
        phase: "completion";
        family: OAuthFamily;
        mode: ConnectorOAuthBinding["mode"];
        outcome: "success" | "cancelled" | "error";
        elapsedMs: number;
      },
) {
  connectorOAuthLog.info("Connector OAuth lifecycle", event);
}

const CONNECTOR_OAUTH_STATE_TTL_MS = 15 * 60 * 1000;

const CONNECTOR_OAUTH_REDIRECT_STATUS = 307;

export const builtinOAuthFamilyByGrant = {
  "auth-code": "builtin",
  "openid-auth": "openid",
} as const;
export type BuiltinGrantKind = keyof typeof builtinOAuthFamilyByGrant;

export function generateConnectorOAuthState(): string {
  const array = new Uint8Array(32);
  crypto.getRandomValues(array);
  return Array.from(array, (byte) => {
    return byte.toString(16).padStart(2, "0");
  }).join("");
}

// A reconnect selects an existing account and never reserves an insert ID.
// Only built-in Automatic assigns its new account ID at publication.
export function connectorOAuthAccountIds(
  family: ConnectorOAuthBinding["family"],
  account: ConnectorAccountMutationIntent,
  attemptId: string,
) {
  if (account.intent === "reconnect") {
    return { reservedId: undefined, connectionId: account.connectionId };
  }
  const reservedId = family === "automatic" ? undefined : attemptId;
  return { reservedId, connectionId: reservedId };
}

export function connectorOAuthStateExpiresAt(
  binding?: ConnectorOAuthBinding,
): Date {
  // Pinned iOS 0.105.0 stops checking for its receipt after ten minutes (#60266).
  const ttl =
    binding?.mode === "confirmation" && binding.source === "ios"
      ? 10 * 60 * 1000
      : CONNECTOR_OAUTH_STATE_TTL_MS;
  return new Date(nowDate().getTime() + ttl);
}

export function connectorOAuthRedirectResponse(url: string): Response {
  return new Response(null, {
    status: CONNECTOR_OAUTH_REDIRECT_STATUS,
    headers: { location: url },
  });
}
