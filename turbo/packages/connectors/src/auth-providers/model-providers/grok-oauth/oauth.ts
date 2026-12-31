import {
  boolean,
  number,
  object,
  string,
  url,
  type infer as zInfer,
} from "zod";
import { accept } from "../../../accept";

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

// Trimming opaque values can conflate subjects or change a rotated token.
const opaqueValue = string()
  .min(1)
  .refine((value) => {
    return value === value.trim();
  });
// RFC 6749 §3.3. Only a valid scope list can establish that CLI access was lost.
const scope = string().regex(
  /^[\x21\x23-\x5B\x5D-\x7E]+(?: [\x21\x23-\x5B\x5D-\x7E]+)*$/u,
);
const token = object({
  access_token: opaqueValue,
  refresh_token: opaqueValue.optional(),
  expires_in: seconds,
  scope: scope.optional(),
});
const deviceGrant = token.required({ refresh_token: true });
const profile = object({
  sub: opaqueValue.max(255),
  email: string().trim().min(1).max(320).nullish(),
  email_verified: boolean().optional(),
});
const oauthFailure = object({ error: string() });

function postGrokForm(
  path: "/device/code" | "/token",
  fields: Record<string, string>,
  signal: AbortSignal,
) {
  return fetch(issuer + path, {
    method: "POST",
    headers: { "content-type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams(fields),
    redirect: "manual",
    signal,
  });
}

export async function requestGrokDeviceCode(
  clientId: string,
  signal: AbortSignal,
) {
  const response = await accept(
    postGrokForm(
      "/device/code",
      {
        client_id: clientId,
        scope: "openid email offline_access grok-cli:access",
      },
      signal,
    ),
    [200],
  );
  return approval.parse(await response.json());
}

function checkCliScope<T extends zInfer<typeof token>>(grant: T) {
  if (
    grant.scope !== undefined &&
    !grant.scope.split(" ").includes("grok-cli:access")
  ) {
    return { ok: false, errorCode: "missing_cli_scope" } as const;
  }
  return { ok: true, grant } as const;
}

export async function readGrokProfile(
  accessToken: string,
  signal: AbortSignal,
) {
  const identity = await accept(
    fetch(issuer + "/userinfo", {
      headers: { authorization: `Bearer ${accessToken}` },
      redirect: "manual",
      signal,
    }),
    [200],
  );
  return profile.parse(await identity.json());
}

export async function exchangeGrokDeviceCode(
  clientId: string,
  deviceCode: string,
  signal: AbortSignal,
) {
  const response = await accept(
    postGrokForm(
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
  const body: unknown = await response.json();
  if (response.status === 400) {
    return { ok: false, errorCode: oauthFailure.parse(body).error } as const;
  }
  return checkCliScope(deviceGrant.parse(body));
}

/** A refresh must prove the same subject before either token can be published. */
export async function refreshGrokToken(
  clientId: string,
  refreshToken: string,
  subject: string,
  signal: AbortSignal,
) {
  const response = await accept(
    postGrokForm(
      "/token",
      {
        client_id: clientId,
        grant_type: "refresh_token",
        refresh_token: refreshToken,
      },
      signal,
    ),
    [200, 400, 401],
  );
  const body: unknown = await response.json();
  if (response.status !== 200) {
    const { error } = oauthFailure.parse(body);
    if (error === "invalid_grant" || error === "access_denied") {
      return { ok: false, errorCode: error } as const;
    }
    throw new Error("Grok token refresh failed");
  }
  const scoped = checkCliScope(token.parse(body));
  if (!scoped.ok) {
    return scoped;
  }
  const { grant } = scoped;
  const user = await readGrokProfile(grant.access_token, signal);
  if (user.sub !== subject) {
    return { ok: false, errorCode: "subject_mismatch" } as const;
  }
  return {
    ok: true,
    data: {
      access_token: grant.access_token,
      expires_in: grant.expires_in,
      // RFC 6749 §6 only replaces the refresh token when a new one is issued.
      refresh_token: grant.refresh_token ?? refreshToken,
    },
  } as const;
}
