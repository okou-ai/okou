import { accept, HttpStatusError } from "@okouai/connectors/accept";
import { SignJWT, importPKCS8 } from "jose";
import { command } from "ccstate";
import { v5 as uuidv5 } from "uuid";
import {
  APNS_TIMEOUT_MS,
  apnsFetchMs,
  postApnsNotification,
} from "../../lib/apns-transport";
import { env } from "../../lib/env";
import { currentRequestRuntime } from "../../lib/request-runtime";
import { monotonicNow, now } from "../../lib/time";
import {
  awaitWithSignal,
  readBoundedResponseText,
  safeJsonParse,
  safeSync,
  settleIncludingAbort,
} from "../utils";

import {
  deliveryToken,
  type DeliveryTokens,
  publishApnsToken$,
  readProviderToken$,
} from "./provider-response-cache";
import { recordApiOperationTimings } from "./sandbox-op-log";

type ApnsEnvironment = "production" | "sandbox";
function configuration(environment: ApnsEnvironment) {
  // The production key is topic/environment restricted. Never use it for sandbox.
  const privateKey = env(
    environment === "production"
      ? "APNS_PRIVATE_KEY_BASE64"
      : "APNS_SANDBOX_PRIVATE_KEY_BASE64",
  );
  const keyId = env(
    environment === "production" ? "APNS_KEY_ID" : "APNS_SANDBOX_KEY_ID",
  );
  const teamId = env(
    environment === "production" ? "APNS_TEAM_ID" : "APNS_SANDBOX_TEAM_ID",
  );
  if (!privateKey && !keyId && !teamId) {
    return null;
  }
  if (!privateKey || !keyId || !teamId) {
    throw new Error(`Incomplete APNs ${environment} configuration`);
  }
  return { privateKey, keyId, teamId };
}

export function hasApnsConfiguration(environment: ApnsEnvironment): boolean {
  return configuration(environment) !== null;
}

/** Apple rejects provider tokens renewed more often than every 20 minutes. */
const PROVIDER_TOKEN_REUSE_MS = 50 * 60_000;

const providerToken$ = command(
  async (
    { set },
    environment: ApnsEnvironment,
    signal: AbortSignal,
  ): Promise<string> => {
    const config = configuration(environment);
    if (!config) {
      throw new Error(`Missing APNs ${environment} configuration`);
    }
    const cacheKey = `apns:${environment}:${config.teamId}:${config.keyId}`;
    const cached = await set(readProviderToken$, cacheKey, signal);
    signal.throwIfAborted();
    if (cached !== undefined) {
      return cached;
    }
    const key = await importPKCS8(
      Buffer.from(config.privateKey, "base64").toString("utf8"),
      "ES256",
    );
    signal.throwIfAborted();
    const jwt = await new SignJWT({})
      .setProtectedHeader({ alg: "ES256", kid: config.keyId })
      .setIssuer(config.teamId)
      .setIssuedAt(Math.floor(now() / 1000))
      .sign(key);
    signal.throwIfAborted();
    return await set(
      publishApnsToken$,
      {
        key: cacheKey,
        token: jwt,
        expiresAt: new Date(now() + PROVIDER_TOKEN_REUSE_MS),
      },
      signal,
    );
  },
);

// Never log a provider exception, URL or arbitrary response text.
function classifyApnsError(error: unknown) {
  if (error instanceof HttpStatusError) {
    return "HttpStatusError";
  }
  if (error instanceof DOMException && error.name === "TimeoutError") {
    return "TimeoutError";
  }
  return error instanceof TypeError ? "TypeError" : "Error";
}

export class ApnsRequestError extends Error {
  constructor(
    readonly phase: "sign" | "send" | "response",
    readonly errorType:
      | ReturnType<typeof classifyApnsError>
      | "InvalidResponse"
      | "MissingBinding",
  ) {
    super(`APNs ${phase} failed`);
  }
}

const providerReasons = Object.freeze([
  "BadDeviceToken",
  "DeviceTokenNotForTopic",
  "Unregistered",
  "ExpiredToken",
  "BadTopic",
  "TopicDisallowed",
  "BadPriority",
  "BadCollapseId",
  "BadExpirationDate",
  "BadMessageId",
  "InvalidPushType",
  "PayloadEmpty",
  "PayloadTooLarge",
  "ExpiredProviderToken",
  "InvalidProviderToken",
  "MissingProviderToken",
  "TooManyProviderTokenUpdates",
  "TooManyRequests",
  "InternalServerError",
  "ServiceUnavailable",
  "Shutdown",
  "Forbidden",
]);

interface ApnsTiming {
  token_ms: number;
  send_ms?: number;
  provider_headers_ms?: number;
  response_ms?: number;
}

function recordAttempt(
  durationMs: number,
  timing: ApnsTiming,
  outcome: ApnsRequestError | number,
) {
  safeSync(() => {
    recordApiOperationTimings([
      {
        actionType: "apns_delivery",
        durationMs,
        success: outcome === 200,
        dimensions: {
          ...timing,
          ...(typeof outcome === "number"
            ? { status: outcome }
            : { phase: outcome.phase, error_type: outcome.errorType }),
        },
      },
    ]);
  });
}

export const authorizeApns$ = command(
  async (
    { set },
    environment: ApnsEnvironment,
    tokens: DeliveryTokens,
    signal: AbortSignal,
  ) => {
    const started = monotonicNow();
    const signed = await settleIncludingAbort(
      deliveryToken(tokens, `apns:${environment}`, () => {
        return set(providerToken$, environment, signal);
      }),
    );
    signal.throwIfAborted();
    const tokenMs = monotonicNow() - started;
    if (!signed.ok) {
      const error = new ApnsRequestError(
        "sign",
        classifyApnsError(signed.error),
      );
      recordAttempt(tokenMs, { token_ms: tokenMs }, error);
      throw error;
    }
    return { environment, jwt: signed.value, tokenMs };
  },
);

export interface ApnsNotification {
  readonly environment: ApnsEnvironment;
  readonly deviceToken: string;
  readonly notificationId: string;
  readonly payload: string;
  readonly jwt: string;
  readonly tokenMs: number;
}

/** One attempt per registration. A transport failure must never retire a token. */
export const sendApnsNotification$ = command(
  async (
    _,
    args: ApnsNotification,
    signal: AbortSignal,
  ): Promise<{ readonly status: number; readonly reason?: string }> => {
    const { tokenMs, ...device } = args;
    const started = monotonicNow();
    const timing: ApnsTiming = { token_ms: tokenMs };
    function failure(
      phase: "send" | "response",
      type: ApnsRequestError["errorType"],
    ) {
      const error = new ApnsRequestError(phase, type);
      recordAttempt(tokenMs + monotonicNow() - started, timing, error);
      return error;
    }

    const runtime = currentRequestRuntime();
    const transport = runtime?.apns;
    if (!transport && (runtime || env("ENV") === "production")) {
      throw failure("send", "MissingBinding");
    }
    const id = uuidv5(args.notificationId, uuidv5.URL);
    const deadline = AbortSignal.any([
      signal,
      AbortSignal.timeout(APNS_TIMEOUT_MS),
    ]);
    const notification = {
      ...device,
      id,
      expiration: String(Math.floor(now() / 1000) + 3600),
    };
    const sending = monotonicNow();
    const sent = await settleIncludingAbort(() => {
      const response = transport
        ? transport.send(notification)
        : postApnsNotification(notification, deadline);
      return accept(
        awaitWithSignal(response, deadline),
        [200, 400, 403, 404, 405, 410, 413, 429, 500, 503],
      );
    });
    signal.throwIfAborted();
    const headersAt = monotonicNow();
    timing.send_ms = headersAt - sending;
    if (!sent.ok) {
      throw failure("send", classifyApnsError(sent.error));
    }
    const response = sent.value;
    timing.provider_headers_ms = apnsFetchMs(response);
    const body = await settleIncludingAbort(
      readBoundedResponseText(response, 4096, deadline),
    );
    signal.throwIfAborted();
    timing.response_ms = monotonicNow() - headersAt;
    if (!body.ok) {
      throw failure("response", classifyApnsError(body.error));
    }
    if (
      body.value.kind !== "text" ||
      response.headers.get("apns-id")?.toLowerCase() !== id
    ) {
      throw failure("response", "InvalidResponse");
    }
    if (response.status === 200 && body.value.text !== "") {
      throw failure("response", "InvalidResponse");
    }
    recordAttempt(tokenMs + monotonicNow() - started, timing, response.status);
    if (response.status === 200) {
      return { status: 200 };
    }
    const parsed = safeJsonParse(body.value.text);
    const reason =
      parsed &&
      typeof parsed === "object" &&
      "reason" in parsed &&
      typeof parsed.reason === "string" &&
      providerReasons.includes(parsed.reason)
        ? parsed.reason
        : undefined;
    return { status: response.status, reason };
  },
);
