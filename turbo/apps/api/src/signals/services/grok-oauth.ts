import { grokSettingsResponseSchema } from "@okouai/api-contracts/contracts/grok-usage";
import {
  exchangeGrokDeviceCode,
  readGrokProfile,
  requestGrokDeviceCode,
} from "@okouai/connectors/auth-providers/model-providers/grok-oauth/oauth";
import { deadlineAfter, now } from "../../lib/time";
import {
  readBoundedResponseText,
  safeJsonParse,
  settleIncludingAbort,
  startUntrackedBestEffortCleanup,
} from "../utils";
import { OAUTH_REFRESH_TIMEOUT_MS } from "./oauth-refresh-failure.service";
import { SUBSCRIPTION_CLIS } from "./subscription-usage-cli-requests";

function grokAuthSignal(signal: AbortSignal) {
  return AbortSignal.any([signal, deadlineAfter(OAUTH_REFRESH_TIMEOUT_MS)]);
}

export function requestGrokCode(clientId: string, signal: AbortSignal) {
  return requestGrokDeviceCode(clientId, grokAuthSignal(signal));
}

async function fetchGrokSettings(accessToken: string, signal: AbortSignal) {
  const { version } = SUBSCRIPTION_CLIS.grok;
  // Match the CLI's first settings request, before it has loaded a user ID.
  const response = await fetch("https://cli-chat-proxy.grok.com/v1/settings", {
    headers: {
      accept: "*/*",
      authorization: `Bearer ${accessToken}`,
      "x-xai-token-auth": "xai-grok-cli",
      "x-userid": "",
      "x-grok-client-identifier": "grok-shell",
      "x-grok-client-mode": "stdio",
      "x-grok-client-version": version,
      "user-agent": `grok-shell/${version} (linux; x86_64)`,
    },
    redirect: "manual",
    signal,
  });
  if (response.status !== 200) {
    if (response.body) {
      startUntrackedBestEffortCleanup(response.body.cancel());
    }
    return;
  }
  const body = await readBoundedResponseText(response, 64 * 1024, signal);
  if (body.kind === "text") {
    return grokSettingsResponseSchema.safeParse(safeJsonParse(body.text)).data;
  }
}

export async function readGrokSignInPlan(
  accessToken: string,
  signal: AbortSignal,
) {
  // A local deadline can also abort a read after headers arrive. Only a
  // cancellation of the sign-in itself should propagate to the caller.
  const result = await settleIncludingAbort(
    fetchGrokSettings(
      accessToken,
      AbortSignal.any([signal, deadlineAfter(2000)]),
    ),
  );
  signal.throwIfAborted();
  return result.ok ? result.value : undefined;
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
