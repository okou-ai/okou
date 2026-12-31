import { accept } from "@okouai/connectors/accept";
import { boolean, number, object, string, url } from "zod";

import { deadlineAfter, now } from "../../lib/time";
import { safeJsonParse } from "../utils";

const issuer = "https://auth.x.ai/oauth2";
const seconds = number().int().positive();
const verificationUrl = url({
  protocol: /^https$/,
  hostname: /(^|\.)x\.ai$/u,
}).refine((value) => {
  const parsed = new URL(value);
  return !parsed.username && !parsed.password && !parsed.port;
});

const approval = object({
  device_code: string().min(1),
  user_code: string().min(1),
  verification_uri: verificationUrl,
  expires_in: seconds,
  interval: seconds.default(5),
});
const token = object({
  access_token: string().min(1),
  refresh_token: string().min(1),
  expires_in: seconds,
  scope: string().optional(),
});
const profile = object({
  sub: string().trim().min(1).max(255),
  email: string().trim().min(1).max(320).nullish(),
  email_verified: boolean().optional(),
});
const oauthFailure = object({ error: string() });

function postForm(
  path: "/device/code" | "/token",
  fields: Record<string, string>,
  signal: AbortSignal,
) {
  return fetch(issuer + path, {
    method: "POST",
    headers: { "content-type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams(fields),
    redirect: "manual",
    signal: AbortSignal.any([signal, deadlineAfter(15_000)]),
  });
}

export async function requestGrokCode(clientId: string, signal: AbortSignal) {
  const response = await accept(
    postForm(
      "/device/code",
      {
        client_id: clientId,
        scope: "openid email offline_access grok-cli:access",
      },
      signal,
    ),
    [200],
  );
  return approval.parse(safeJsonParse(await response.text()));
}

export async function pollGrokCode(
  clientId: string,
  deviceCode: string,
  signal: AbortSignal,
) {
  const response = await accept(
    postForm(
      "/token",
      {
        client_id: clientId,
        grant_type: "urn:ietf:params:oauth:grant-type:device_code",
        device_code: deviceCode,
      },
      signal,
    ),
    [200, 400],
  );
  const body = safeJsonParse(await response.text());
  if (response.status === 400) {
    const { error } = oauthFailure.parse(body);
    switch (error) {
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

  const grant = token.parse(body);
  if (
    grant.scope !== undefined &&
    !grant.scope.split(" ").includes("grok-cli:access")
  ) {
    return {
      status: "error",
      errorKey: "BAD_REQUEST",
      message: "Grok CLI access was not granted",
    } as const;
  }
  const tokenExpiresAt = new Date(now() + grant.expires_in * 1000);
  const identity = await accept(
    fetch(issuer + "/userinfo", {
      headers: { authorization: `Bearer ${grant.access_token}` },
      redirect: "manual",
      signal: AbortSignal.any([signal, deadlineAfter(15_000)]),
    }),
    [200],
  );
  const user = profile.parse(safeJsonParse(await identity.text()));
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
