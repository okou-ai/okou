import {
  exchangeGrokDeviceCode,
  readGrokProfile,
  requestGrokDeviceCode,
} from "@okouai/connectors/auth-providers/model-providers/grok-oauth/oauth";
import { deadlineAfter, now } from "../../lib/time";
import { OAUTH_REFRESH_TIMEOUT_MS } from "./oauth-refresh-failure.service";

function grokAuthSignal(signal: AbortSignal) {
  return AbortSignal.any([signal, deadlineAfter(OAUTH_REFRESH_TIMEOUT_MS)]);
}

export function requestGrokCode(clientId: string, signal: AbortSignal) {
  return requestGrokDeviceCode(clientId, grokAuthSignal(signal));
}

export async function pollGrokCode(
  clientId: string,
  deviceCode: string,
  signal: AbortSignal,
) {
  const result = await exchangeGrokDeviceCode(
    clientId,
    deviceCode,
    grokAuthSignal(signal),
  );
  if (!result.ok) {
    const error = result.errorCode;
    switch (error) {
      case "missing_cli_scope": {
        return {
          status: "error",
          errorKey: "BAD_REQUEST",
          message: "Grok CLI access was not granted",
        } as const;
      }
      case "authorization_pending":
      case "slow_down": {
        return { status: "pending", slowDown: error === "slow_down" } as const;
      }
      case "access_denied": {
        return {
          status: "error",
          errorKey: "GROK_SIGN_IN_DENIED",
          message: "Grok sign-in was denied",
        } as const;
      }
      case "expired_token": {
        return {
          status: "error",
          errorKey: "GROK_SIGN_IN_EXPIRED",
          message: "Grok sign-in expired",
        } as const;
      }
      default: {
        return {
          status: "error",
          errorKey: "BAD_REQUEST",
          message: "Grok sign-in failed",
        } as const;
      }
    }
  }

  const { grant } = result;
  const tokenExpiresAt = new Date(now() + grant.expires_in * 1000);
  const user = await readGrokProfile(
    grant.access_token,
    grokAuthSignal(signal),
  );
  return {
    status: "approved",
    secretValues: {
      GROK_ACCESS_TOKEN: grant.access_token,
      GROK_REFRESH_TOKEN: grant.refresh_token,
    },
    metadata: {
      externalAccountId: user.sub,
      accountEmail: user.email_verified === true ? user.email : null,
      tokenExpiresAt,
    },
  } as const;
}
