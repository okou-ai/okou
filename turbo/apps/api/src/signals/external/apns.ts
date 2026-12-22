import { accept, HttpStatusError } from "@okouai/connectors/accept";
import { SignJWT, importPKCS8 } from "jose";
import { command } from "ccstate";
import { v5 as uuidv5 } from "uuid";
import {
  APNS_TIMEOUT_MS,
  postApnsNotification,
} from "../../lib/apns-transport";
import { env } from "../../lib/env";
import { currentRequestRuntime } from "../../lib/request-runtime";
import { now } from "../../lib/time";
import {
  awaitWithSignal,
  readBoundedResponseText,
  safeJsonParse,
  settleIncludingAbort,
} from "../utils";

import {
  deliveryToken,
  type DeliveryTokens,
  readProviderToken$,
  storeProviderToken$,
} from "./provider-response-cache";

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
    await set(
      storeProviderToken$,
      {
        key: cacheKey,
        token: jwt,
        expiresAt: new Date(now() + PROVIDER_TOKEN_REUSE_MS),
      },
      signal,
    );
    return jwt;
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

/** One attempt per registration. A transport failure must never retire a token. */
export const sendApnsNotification$ = command(
  async (
    { set },
    args: {
      readonly environment: ApnsEnvironment;
      readonly deviceToken: string;
      readonly notificationId: string;
      readonly payload: string;
      readonly tokens: DeliveryTokens;
    },
    signal: AbortSignal,
  ): Promise<{ readonly status: number; readonly reason?: string }> => {
    const { tokens, ...device } = args;
    const signed = await settleIncludingAbort(
      deliveryToken(tokens, `apns:${args.environment}`, () => {
        return set(providerToken$, args.environment, signal);
      }),
    );
    signal.throwIfAborted();
    if (!signed.ok) {
      throw new ApnsRequestError("sign", classifyApnsError(signed.error));
    }
    const runtime = currentRequestRuntime();
    const transport = runtime?.apns;
    if (!transport && (runtime || env("ENV") === "production")) {
      throw new ApnsRequestError("send", "MissingBinding");
    }
    const id = uuidv5(args.notificationId, uuidv5.URL);
    const deadline = AbortSignal.any([
      signal,
      AbortSignal.timeout(APNS_TIMEOUT_MS),
    ]);
    const notification = {
      ...device,
      jwt: signed.value,
      id,
      expiration: String(Math.floor(now() / 1000) + 3600),
    };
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
    if (!sent.ok) {
      throw new ApnsRequestError("send", classifyApnsError(sent.error));
    }
    const response = sent.value;
    const body = await settleIncludingAbort(
      readBoundedResponseText(response, 4096, deadline),
    );
    signal.throwIfAborted();
    if (!body.ok) {
      throw new ApnsRequestError("response", classifyApnsError(body.error));
    }
    if (
      body.value.kind !== "text" ||
      response.headers.get("apns-id")?.toLowerCase() !== id
    ) {
      throw new ApnsRequestError("response", "InvalidResponse");
    }
    if (response.status === 200) {
      if (body.value.text !== "") {
        throw new ApnsRequestError("response", "InvalidResponse");
      }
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
