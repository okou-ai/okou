import { accept, HttpStatusError } from "@okouai/connectors/accept";
import { getVercelOidcTokenSync } from "@vercel/oidc";
import { delay } from "signal-timers";
import {
  array,
  iso,
  literal,
  number,
  object,
  string,
  type infer as zInfer,
} from "zod";

import { envSingleton, optionalEnv } from "../../lib/env";
import { logger } from "../../lib/log";
import { currentRequestRuntime } from "../../lib/request-runtime";
import { now } from "../../lib/time";
import {
  gcpLlmTransportReason,
  type GcpLlmTransportReason,
} from "./gcp-llm-transport";
import {
  onRejection,
  readBoundedResponseText,
  safeJsonParse,
  safeSync,
  settle,
  startUntrackedBestEffortCleanup,
} from "../utils";

const L = logger("GcpLlmAuth");
const STS_URL = "https://sts.us-west1.rep.googleapis.com/v1/token";
const MTLS_STS_URL = "https://sts.mtls.googleapis.com/v1/token";
const CLOUD_PLATFORM_SCOPE = "https://www.googleapis.com/auth/cloud-platform";
const ACCESS_TOKEN_TYPE = "urn:ietf:params:oauth:token-type:access_token";
const REFRESH_SKEW_MS = 5 * 60_000;
const CLOCK_SKEW_MS = 5 * 60_000;
const MAX_TOKEN_ATTEMPTS = 3;
const INITIAL_BACKOFF_MS = 1000;
const MAX_RESPONSE_BYTES = 64 * 1024;

const baseConfigurationSchema = object({
  project: string().regex(/^[a-z][a-z0-9-]{4,28}[a-z0-9]$/u),
  provider: string().regex(
    /^projects\/\d+\/locations\/global\/workloadIdentityPools\/[a-z0-9-]+\/providers\/[a-z0-9-]+$/u,
  ),
});
const serviceAccountSchema = string().regex(
  /^[a-z][a-z0-9-]{4,28}[a-z0-9]@[a-z][a-z0-9-]{4,28}[a-z0-9]\.iam\.gserviceaccount\.com$/u,
);
const certificateChainSchema = array(string().regex(/^[A-Za-z0-9+/]+={0,2}$/u))
  .min(1)
  .max(5);
export type GcpWorkloadIdentityConfiguration = zInfer<
  typeof baseConfigurationSchema
> & {
  readonly serviceAccount: string;
} & (
    | { readonly identity: "oidc" }
    | {
        readonly identity: "mtls";
        readonly certificateChain: readonly string[];
      }
  );
type Configuration = GcpWorkloadIdentityConfiguration;

const fixedBaseConfiguration = envSingleton(() => {
  const result = baseConfigurationSchema.safeParse({
    project: optionalEnv("GCP_LLM_PROJECT_ID"),
    provider: optionalEnv("GCP_LLM_WORKLOAD_IDENTITY_PROVIDER"),
  });
  return result.success ? result.data : undefined;
});

const fixedLlmServiceAccount = envSingleton(() => {
  const result = serviceAccountSchema.safeParse(
    optionalEnv("GCP_LLM_SERVICE_ACCOUNT_EMAIL"),
  );
  return result.success ? result.data : undefined;
});

const fixedFcmServiceAccount = envSingleton(() => {
  const result = serviceAccountSchema.safeParse(
    optionalEnv("GCP_FCM_SERVICE_ACCOUNT_EMAIL"),
  );
  return result.success ? result.data : undefined;
});

const fixedCertificateChain = envSingleton(() => {
  const chain = optionalEnv("GCP_MTLS_CERTIFICATE_CHAIN");
  const result = certificateChainSchema.safeParse(
    chain ? safeJsonParse(chain) : undefined,
  );
  return result.success ? result.data : undefined;
});

function resolveConfiguration(
  serviceAccount: string | undefined,
): Configuration | undefined {
  const base = fixedBaseConfiguration();
  if (!base || !serviceAccount) {
    return undefined;
  }
  const configuration = { ...base, serviceAccount };
  const runtime = currentRequestRuntime();
  if (!runtime) {
    return { ...configuration, identity: "oidc" };
  }
  const certificates = fixedCertificateChain();
  if (!runtime.gcpMtls || !certificates) {
    return undefined;
  }
  return {
    ...configuration,
    identity: "mtls",
    certificateChain: certificates,
  };
}

/** Decode fixed env lazily; request identity and bindings retain their owner. */
export function gcpLlmConfiguration(): Configuration | undefined {
  return resolveConfiguration(fixedLlmServiceAccount());
}

/** Decode fixed FCM service-account env lazily against the shared WIF pool. */
export function gcpFcmConfiguration(): Configuration | undefined {
  return resolveConfiguration(fixedFcmServiceAccount());
}

export class GcpLlmAuthError extends Error {
  constructor(
    readonly stage: "oidc" | "mtls" | "sts" | "impersonation",
    readonly status: number,
    readonly temporary = false,
    readonly reason:
      | GcpLlmTransportReason
      | "http"
      | "invalid_response"
      | "missing_identity" = "invalid_response",
    readonly retryAfterMs?: number,
  ) {
    super("Google Cloud LLM authentication failed");
    this.name = "GcpLlmAuthError";
  }
}

interface Credential {
  readonly accessToken: string;
  readonly expiresAt: number;
}

// Cache completed credentials only; each request owns its token exchange.
const credentials = envSingleton((): Map<string, Credential> => {
  return new Map();
});

const stsResponseSchema = object({
  access_token: string().trim().min(1),
  token_type: literal("Bearer"),
  issued_token_type: literal(ACCESS_TOKEN_TYPE),
  expires_in: number().finite().positive().max(3600),
});
const impersonationResponseSchema = object({
  accessToken: string().trim().min(1),
  expireTime: iso.datetime({ offset: true }),
});

function retryAfterMs(value: string | null): number | undefined {
  if (!value?.trim()) {
    return undefined;
  }
  const text = value.trim();
  const milliseconds = /^\d+(?:\.\d+)?$/u.test(text)
    ? Number(text) * 1000
    : Date.parse(text) - now();
  return Number.isFinite(milliseconds) ? Math.max(0, milliseconds) : undefined;
}

async function readTokenResponse(
  pending: Promise<Response>,
  stage: "sts" | "impersonation",
  signal: AbortSignal,
): Promise<unknown> {
  const rejectTransport = (error: unknown) => {
    signal.throwIfAborted();
    const reason = gcpLlmTransportReason(error);
    if (reason) {
      throw new GcpLlmAuthError(stage, 503, true, reason);
    }
  };
  const response = await onRejection(accept(pending, [200]), (error) => {
    signal.throwIfAborted();
    if (error instanceof HttpStatusError) {
      if (error.response.body) {
        startUntrackedBestEffortCleanup(error.response.body.cancel());
      }
      throw new GcpLlmAuthError(
        stage,
        error.status,
        error.status === 429 || error.status >= 500,
        "http",
        retryAfterMs(error.response.headers.get("Retry-After")),
      );
    }
    rejectTransport(error);
  });
  signal.throwIfAborted();
  const body = await onRejection(
    readBoundedResponseText(response, MAX_RESPONSE_BYTES),
    rejectTransport,
  );
  signal.throwIfAborted();
  if (body.kind !== "text") {
    throw new GcpLlmAuthError(stage, 502);
  }
  return safeJsonParse(body.text);
}

/** Recover only the failed token endpoint. */
async function tokenResponse(
  request: () => Promise<Response>,
  stage: "sts" | "impersonation",
  signal: AbortSignal,
): Promise<unknown> {
  let attempts = 0;
  while (true) {
    signal.throwIfAborted();
    attempts += 1;
    const result = await settle(
      readTokenResponse(request(), stage, signal),
      signal,
    );
    if (result.ok) {
      return result.value;
    }
    const error = result.error;
    // A locally rejected response can also have status 502. Retry only actual
    // transient HTTP/transport failures, never validation or identity errors.
    const retryable =
      error instanceof GcpLlmAuthError &&
      (error.reason === "network" ||
        error.reason === "upstream_timeout" ||
        (error.reason === "http" &&
          [429, 500, 502, 503, 504].includes(error.status)));
    if (!retryable || attempts >= MAX_TOKEN_ATTEMPTS) {
      throw error;
    }
    const wait = Math.max(
      INITIAL_BACKOFF_MS * 2 ** (attempts - 1) +
        Math.floor(Math.random() * INITIAL_BACKOFF_MS),
      error.retryAfterMs ?? 0,
    );
    await delay(wait, { signal });
  }
}

function stsRequest(
  configuration: Configuration,
  signal: AbortSignal,
): () => Promise<Response> {
  if (configuration.identity === "mtls") {
    const binding = currentRequestRuntime()?.gcpMtls;
    if (!binding) {
      throw new GcpLlmAuthError("mtls", 503, false, "missing_identity");
    }
    return () => {
      return binding.fetch(MTLS_STS_URL, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          grant_type: "urn:ietf:params:oauth:grant-type:token-exchange",
          audience: `//iam.googleapis.com/${configuration.provider}`,
          scope: CLOUD_PLATFORM_SCOPE,
          requested_token_type: ACCESS_TOKEN_TYPE,
          subject_token_type: "urn:ietf:params:oauth:token-type:mtls",
          subject_token: JSON.stringify(configuration.certificateChain),
        }),
        signal,
      });
    };
  }
  // Read the current request context without the SDK's local CLI refresh path.
  const subjectToken = safeSync(getVercelOidcTokenSync);
  if (!("ok" in subjectToken) || !subjectToken.ok) {
    throw new GcpLlmAuthError("oidc", 401, false, "missing_identity");
  }
  return () => {
    return fetch(STS_URL, {
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded" },
      body: new URLSearchParams({
        grant_type: "urn:ietf:params:oauth:grant-type:token-exchange",
        audience: `//iam.googleapis.com/${configuration.provider}`,
        scope: CLOUD_PLATFORM_SCOPE,
        requested_token_type: ACCESS_TOKEN_TYPE,
        subject_token_type: "urn:ietf:params:oauth:token-type:jwt",
        subject_token: subjectToken.ok,
      }),
      signal,
    });
  };
}

async function exchange(
  configuration: Configuration,
  scope: string,
  signal: AbortSignal,
): Promise<Credential> {
  signal.throwIfAborted();
  const sts = stsResponseSchema.safeParse(
    await tokenResponse(stsRequest(configuration, signal), "sts", signal),
  );
  if (!sts.success) {
    throw new GcpLlmAuthError("sts", 502);
  }
  const response = () => {
    return fetch(
      `https://iamcredentials.googleapis.com/v1/projects/-/serviceAccounts/${configuration.serviceAccount}:generateAccessToken`,
      {
        method: "POST",
        headers: {
          Authorization: `Bearer ${sts.data.access_token}`,
          "Content-Type": "application/json",
        },
        body: JSON.stringify({ scope: [scope], lifetime: "3600s" }),
        signal,
      },
    );
  };
  const token = impersonationResponseSchema.safeParse(
    await tokenResponse(response, "impersonation", signal),
  );
  if (!token.success) {
    throw new GcpLlmAuthError("impersonation", 502);
  }
  const expiresAt = Date.parse(token.data.expireTime);
  const receivedAt = now();
  const maxLocalExpiry = receivedAt + 3_600_000;
  if (
    !Number.isFinite(expiresAt) ||
    expiresAt <= receivedAt ||
    expiresAt > maxLocalExpiry + CLOCK_SKEW_MS
  ) {
    throw new GcpLlmAuthError("impersonation", 502);
  }
  // Google's absolute timestamp uses its clock. Accept bounded clock skew,
  // but do not let it extend local reuse beyond the requested token lifetime.
  return {
    accessToken: token.data.accessToken,
    expiresAt: Math.min(expiresAt, maxLocalExpiry),
  };
}

async function refreshCredential(
  configuration: Configuration,
  scope: string,
  signal: AbortSignal,
): Promise<Credential> {
  return await onRejection(exchange(configuration, scope, signal), (error) => {
    signal.throwIfAborted();
    if (error instanceof GcpLlmAuthError) {
      L.warn("Google Cloud authentication rejected", {
        stage: error.stage,
        status: error.status,
        reason: error.reason,
        scope,
      });
    }
  });
}

/** Reuse completed tokens without sharing request-owned authentication I/O. */
export async function gcpAccessToken(
  configuration: Configuration,
  scope: string,
  signal: AbortSignal,
): Promise<string> {
  signal.throwIfAborted();
  const cacheKey = `${configuration.identity}\0${configuration.serviceAccount}\0${scope}`;
  const cache = credentials();
  const cached = cache.get(cacheKey);
  if (cached && cached.expiresAt > now() + REFRESH_SKEW_MS) {
    return cached.accessToken;
  }
  const credential = await refreshCredential(configuration, scope, signal);
  signal.throwIfAborted();
  cache.set(cacheKey, credential);
  return credential.accessToken;
}

/** Reuse completed cloud-platform tokens for Google LLM operations. */
export async function gcpLlmAccessToken(
  configuration: Configuration,
  signal: AbortSignal,
): Promise<string> {
  return await gcpAccessToken(configuration, CLOUD_PLATFORM_SCOPE, signal);
}
