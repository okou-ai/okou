import { hkdfSync } from "node:crypto";
import { accept } from "@okouai/connectors/accept";
import {
  boolean,
  discriminatedUnion,
  literal,
  number,
  object,
  string,
  enum as zEnum,
  type infer as zInfer,
} from "zod";

import { env, envSingleton, optionalEnv } from "../../lib/env";

const SUBSCRIPTION_PROBE_SECRET_INFO = "okou-subscription-probe-v1";
const PROBE_REQUEST_TIMEOUT_MS = 30_000;

export type CodexRateLimitResetCreditOutcome =
  "reset" | "nothingToReset" | "noCredit" | "alreadyRedeemed";

const usageWindowSchema = object({
  usedPercent: number().min(0).max(100),
  remainingPercent: number().min(0).max(100),
  resetAt: string().nullable(),
  windowSeconds: number().int().positive(),
});

const subscriptionUsageSchema = object({
  fiveHour: usageWindowSchema.nullable(),
  weekly: usageWindowSchema.nullable(),
});

const subscriptionCreditsSchema = object({
  unlimited: boolean(),
  balance: number().nonnegative().nullable(),
});

const probeUsageSnapshotSchema = object({
  accountEmail: string().nullable().optional(),
  workspaceName: string().nullable().optional(),
  planType: string().nullable().optional(),
  subscriptionResetPeriod: string().nullable().optional(),
  subscriptionNextResetAt: string().nullable().optional(),
  subscriptionUsage: subscriptionUsageSchema.nullable().optional(),
  subscriptionCredits: subscriptionCreditsSchema.nullable().optional(),
  subscriptionResetCredits: number().int().nonnegative().nullable().optional(),
  subscriptionResetCreditsNextExpiresAt: string().nullable().optional(),
});

export type SubscriptionProbeSnapshot = zInfer<typeof probeUsageSnapshotSchema>;

const probeUsageResponseSchema = discriminatedUnion("status", [
  object({
    status: literal("ok"),
    snapshot: probeUsageSnapshotSchema,
  }),
  object({
    status: literal("auth_error"),
    errorCode: string().min(1),
    message: string().min(1),
  }),
  object({
    status: literal("error"),
    errorCode: string().min(1),
    message: string().min(1),
  }),
]);

export type SubscriptionProbeUsageResult = zInfer<
  typeof probeUsageResponseSchema
>;

const codexResetCreditConsumeResponseSchema = discriminatedUnion("status", [
  object({
    status: literal("ok"),
    outcome: zEnum(["reset", "nothingToReset", "noCredit", "alreadyRedeemed"]),
    snapshot: probeUsageSnapshotSchema.nullable().optional(),
  }),
  object({
    status: literal("auth_error"),
    errorCode: string().min(1),
    message: string().min(1),
  }),
  object({
    status: literal("error"),
    errorCode: string().min(1),
    message: string().min(1),
  }),
]);

export type SubscriptionProbeCodexResetConsumeResult = zInfer<
  typeof codexResetCreditConsumeResponseSchema
>;

export type SubscriptionProbeUsageRequest =
  | {
      readonly provider: "antigravity";
      readonly accessToken: string;
    }
  | {
      readonly provider: "claude-code-oauth-token";
      readonly accessToken: string;
    }
  | {
      readonly provider: "codex-oauth-token";
      readonly accessToken: string;
      readonly accountId: string;
      readonly idToken?: string | null;
    };

export interface SubscriptionProbeCodexResetConsumeRequest {
  readonly accessToken: string;
  readonly accountId: string;
  readonly idToken?: string | null;
  readonly idempotencyKey: string;
}

const getSubscriptionProbeSecret = envSingleton((): string => {
  const masterKey = Buffer.from(env("SECRETS_ENCRYPTION_KEY"), "hex");
  return Buffer.from(
    hkdfSync("sha256", masterKey, "", SUBSCRIPTION_PROBE_SECRET_INFO, 32),
  ).toString("hex");
});

function probeWorkerBaseUrl(): string | null {
  const raw = optionalEnv("SUBSCRIPTION_PROBE_WORKER_URL")?.trim();
  if (!raw) {
    return null;
  }
  return raw.replace(/\/+$/u, "");
}

export function isSubscriptionProbeWorkerConfigured(): boolean {
  return probeWorkerBaseUrl() !== null;
}

async function postProbeWorkerJson(
  path: string,
  payload: unknown,
  signal: AbortSignal,
): Promise<unknown> {
  const baseUrl = probeWorkerBaseUrl();
  if (!baseUrl) {
    throw new Error("SUBSCRIPTION_PROBE_WORKER_URL is not configured");
  }
  const secret = getSubscriptionProbeSecret();
  const requestSignal = AbortSignal.any([
    signal,
    AbortSignal.timeout(PROBE_REQUEST_TIMEOUT_MS),
  ]);
  const response = await accept(
    fetch(`${baseUrl}${path}`, {
      method: "POST",
      headers: {
        authorization: `Bearer ${secret}`,
        "content-type": "application/json",
      },
      body: JSON.stringify(payload),
      signal: requestSignal,
    }),
    [200],
  );
  signal.throwIfAborted();
  return await response.json();
}

export async function probeSubscriptionUsageViaWorker(
  request: SubscriptionProbeUsageRequest,
  signal: AbortSignal,
): Promise<SubscriptionProbeUsageResult> {
  const raw = await postProbeWorkerJson("/v1/probe/usage", request, signal);
  const parsed = probeUsageResponseSchema.safeParse(raw);
  if (!parsed.success) {
    throw new Error("Subscription probe worker returned invalid usage payload");
  }
  return parsed.data;
}

export async function consumeCodexResetCreditViaWorker(
  request: SubscriptionProbeCodexResetConsumeRequest,
  signal: AbortSignal,
): Promise<SubscriptionProbeCodexResetConsumeResult> {
  const raw = await postProbeWorkerJson(
    "/v1/probe/codex-reset-credit/consume",
    request,
    signal,
  );
  const parsed = codexResetCreditConsumeResponseSchema.safeParse(raw);
  if (!parsed.success) {
    throw new Error(
      "Subscription probe worker returned invalid codex reset-credit payload",
    );
  }
  return parsed.data;
}
