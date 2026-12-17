import { accept, HttpStatusError } from "@okouai/connectors/accept";
import {
  array,
  boolean,
  literal,
  number,
  object,
  string,
  union,
  enum as zEnum,
  type infer as zInfer,
  unknown as zUnknown,
} from "zod";

import { logger } from "../../lib/log";
import { now } from "../../lib/time";
import {
  onRejection,
  readBoundedResponseText,
  safeJsonParse,
  settleIncludingAbort,
  startUntrackedBestEffortCleanup,
} from "../utils";
import type {
  SubscriptionUsageMetadata,
  SubscriptionUsageWindowMetadata,
} from "./model-provider-subscription-usage.types";
import {
  ANTIGRAVITY_CLOUD_CODE_BASE_URL,
  antigravityCloudCodeHeaders,
} from "./subscription-usage-cli-requests";
import {
  FIVE_HOUR_SECONDS,
  fixedWindowReset,
  selectLiveWindow,
  WEEK_SECONDS,
} from "./subscription-usage-windows";

const L = logger("antigravity-usage.service");

const FORBIDDEN_BODY_MAX_BYTES = 16 * 1024;
const FORBIDDEN_BODY_TIMEOUT_MS = 250;

type CloudCodeMethod = "loadCodeAssist" | "retrieveUserQuotaSummary";

// Upstream messages, metadata, and unknown reason values can contain account
// data. Only allowlisted reason codes may reach the warning.
const cloudCodeReasonSchema = zEnum([
  "ACCESS_TOKEN_SCOPE_INSUFFICIENT",
  "IAM_PERMISSION_DENIED",
  "SERVICE_DISABLED",
  "USER_PROJECT_DENIED",
  "domainPolicy",
  "insufficientPermissions",
  "rateLimitExceeded",
  "userRateLimitExceeded",
]);

const cloudCodeErrorSchema = object({
  error: object({
    details: array(zUnknown()).optional(),
    errors: array(zUnknown()).optional(),
  }),
});
const cloudCodeErrorInfoSchema = object({
  "@type": literal("type.googleapis.com/google.rpc.ErrorInfo"),
  reason: cloudCodeReasonSchema,
});
const cloudCodeLegacyErrorSchema = object({ reason: cloudCodeReasonSchema });

type CloudCodeReason = zInfer<typeof cloudCodeReasonSchema>;

export function parseAntigravityCloudCodeForbiddenReason(
  rawBody: string | undefined,
): CloudCodeReason | undefined {
  if (!rawBody) {
    return undefined;
  }
  const parsed = cloudCodeErrorSchema.safeParse(safeJsonParse(rawBody));
  if (!parsed.success) {
    return undefined;
  }
  for (const detail of parsed.data.error.details ?? []) {
    const info = cloudCodeErrorInfoSchema.safeParse(detail);
    if (info.success) {
      return info.data.reason;
    }
  }
  for (const detail of parsed.data.error.errors ?? []) {
    const legacy = cloudCodeLegacyErrorSchema.safeParse(detail);
    if (legacy.success) {
      return legacy.data.reason;
    }
  }
  return undefined;
}

export class AntigravityCloudCodeForbiddenError extends Error {
  readonly #method: CloudCodeMethod;
  readonly #reason: CloudCodeReason | undefined;

  constructor(method: CloudCodeMethod, reason: CloudCodeReason | undefined) {
    super("Unexpected upstream HTTP status: 403");
    this.name = "AntigravityCloudCodeForbiddenError";
    this.#method = method;
    this.#reason = reason;
  }

  get logFields() {
    return {
      upstreamStatus: 403,
      upstreamMethod: this.#method,
      upstreamReason: this.#reason,
    };
  }
}

async function readCloudCodeForbiddenReason(
  response: Response,
  signal: AbortSignal,
): Promise<CloudCodeReason | undefined> {
  const readSignal = AbortSignal.any([
    signal,
    AbortSignal.timeout(FORBIDDEN_BODY_TIMEOUT_MS),
  ]);
  // Keep the observed 403 if the optional error body fails to arrive in time.
  const body = await settleIncludingAbort(
    readBoundedResponseText(response, FORBIDDEN_BODY_MAX_BYTES, readSignal),
  );
  if (!body.ok || body.value.kind !== "text") {
    return undefined;
  }
  return parseAntigravityCloudCodeForbiddenReason(body.value.text);
}

const FIVE_HOUR_WINDOW_PATTERN =
  /^(?:5\s*h(?:ours?|rs?)?|five[\s_-]*hour|session|18000s)$/;
const WEEKLY_WINDOW_PATTERN =
  /^(?:7\s*d(?:ays?)?|1\s*w|week(?:ly)?|seven[\s_-]*day|604800s)$/;
const FIVE_HOUR_TEXT_PATTERN =
  /(?:^|[-_\s])(?:5\s*h(?:ours?|rs?)?|five[\s_-]*hour)(?:$|[-_\s])/;
const WEEKLY_TEXT_PATTERN =
  /(?:^|[-_\s])(?:7\s*d(?:ays?)?|week(?:ly)?|seven[\s_-]*day)(?:$|[-_\s])/;

const tierSchema = object({
  id: string().nullish(),
  name: string().nullish(),
}).nullish();

const loadCodeAssistSchema = object({
  cloudaicompanionProject: union([
    string(),
    object({ id: string().optional() }),
  ]).nullish(),
  currentTier: tierSchema,
  paidTier: tierSchema,
  ineligibleTiers: array(zUnknown()).nullish(),
});

// Matches google/internal/cloud/code/v1internal/quota_summary.proto.
const quotaSummaryBucketSchema = object({
  bucketId: string().nullish(),
  displayName: string().nullish(),
  description: string().nullish(),
  window: string().nullish(),
  remainingFraction: number().nullish(),
  disabled: boolean().nullish(),
  resetTime: string().nullish(),
});

const quotaSummaryGroupSchema = object({
  displayName: string().nullish(),
  description: string().nullish(),
  buckets: array(quotaSummaryBucketSchema).nullish(),
});

const quotaSummarySchema = object({
  groups: array(quotaSummaryGroupSchema).nullish(),
});

type LoadCodeAssistResponse = zInfer<typeof loadCodeAssistSchema>;
type QuotaSummaryBucket = zInfer<typeof quotaSummaryBucketSchema>;
type QuotaSummaryGroup = zInfer<typeof quotaSummaryGroupSchema>;
type QuotaSummaryResponse = zInfer<typeof quotaSummarySchema>;

type QuotaWindowKind = "fiveHour" | "weekly";

interface CandidateBucket {
  readonly fraction: number | null;
  readonly resetAt: Date | null;
}

type AntigravitySubscriptionMetadata =
  | {
      readonly ineligible: true;
    }
  | {
      readonly ineligible?: never;
      readonly planType?: string | null;
      readonly subscriptionResetPeriod?: string | null;
      readonly subscriptionNextResetAt?: Date | null;
      readonly subscriptionUsage?: SubscriptionUsageMetadata | null;
    };

async function postCloudCode(
  args: {
    readonly accessToken: string;
    readonly method: CloudCodeMethod;
    readonly body: unknown;
  },
  signal: AbortSignal,
): Promise<unknown> {
  const request = accept(
    fetch(`${ANTIGRAVITY_CLOUD_CODE_BASE_URL}/v1internal:${args.method}`, {
      method: "POST",
      headers: antigravityCloudCodeHeaders(args.accessToken),
      body: JSON.stringify(args.body),
      signal,
    }),
    [200, 403],
  );
  const response = await onRejection(request, (error) => {
    if (error instanceof HttpStatusError && error.response.body) {
      startUntrackedBestEffortCleanup(error.response.body.cancel());
    }
  });
  if (response.status === 403) {
    throw new AntigravityCloudCodeForbiddenError(
      args.method,
      await readCloudCodeForbiddenReason(response, signal),
    );
  }
  return await response.json();
}

function projectId(response: LoadCodeAssistResponse): string | undefined {
  const project = response.cloudaicompanionProject;
  const id = typeof project === "string" ? project : project?.id;
  return id?.trim() || undefined;
}

function hasActiveTier(tier: LoadCodeAssistResponse["currentTier"]): boolean {
  return Boolean(tier?.id?.trim() || tier?.name?.trim());
}

/**
 * Matches `agy` loadCodeAssist eligibility gating for read-only usage queries:
 * any ineligibleTiers entry rejects the account, and accounts with neither
 * currentTier nor paidTier are not onboarded (read-only checks never call
 * onboardUser).
 */
function isAntigravityAccountEligible(
  response: LoadCodeAssistResponse,
): boolean {
  if ((response.ineligibleTiers?.length ?? 0) > 0) {
    return false;
  }
  return (
    hasActiveTier(response.currentTier) || hasActiveTier(response.paidTier)
  );
}

/** Short plan label for the Settings badge, from the paid or current tier. */
function planTypeFromTiers(response: LoadCodeAssistResponse): string | null {
  for (const tier of [response.paidTier, response.currentTier]) {
    const text = `${tier?.id ?? ""} ${tier?.name ?? ""}`.toLowerCase();
    if (text.includes("ultra")) {
      return "ultra";
    }
    if (text.includes("pro")) {
      return "pro";
    }
    if (text.includes("free")) {
      return "free";
    }
  }
  // Tier identifiers are not secret; record them to extend the mapping.
  L.warn("antigravity plan tier unrecognized", {
    paidTierId: response.paidTier?.id ?? null,
    currentTierId: response.currentTier?.id ?? null,
  });
  return null;
}

function usageWindow(
  bucket: CandidateBucket,
  windowSeconds: number,
): SubscriptionUsageWindowMetadata {
  const { fraction, resetAt } = bucket;
  const remainingPercent =
    fraction === null
      ? null
      : Math.round(Math.min(Math.max(fraction, 0), 1) * 1000) / 10;
  return {
    usedPercent:
      remainingPercent === null
        ? null
        : Math.round((100 - remainingPercent) * 10) / 10,
    remainingPercent,
    resetAt,
    windowSeconds,
  };
}

function parseResetTime(value: string | null | undefined): Date | null {
  if (!value) {
    return null;
  }
  const reset = new Date(value);
  return Number.isNaN(reset.getTime()) ? null : reset;
}

/**
 * Select the general Gemini quota group used by Okou's Gemini 4 models,
 * excluding third-party (Claude/GPT) pools and dedicated Argon preview pools.
 */
function isGeminiQuotaGroup(group: QuotaSummaryGroup): boolean {
  const groupName = (group.displayName ?? "").toLowerCase();
  const bucketTexts = (group.buckets ?? []).map((bucket) => {
    return `${bucket.bucketId ?? ""} ${bucket.displayName ?? ""}`.toLowerCase();
  });
  const allText = [groupName, ...bucketTexts].join(" ");
  if (/\b(?:claude|gpt|3p|argon)\b/.test(allText)) {
    return false;
  }
  return allText.includes("gemini");
}

function classifyBucketWindow(
  bucket: QuotaSummaryBucket,
): QuotaWindowKind | null {
  const explicit = bucket.window?.trim().toLowerCase() ?? "";
  if (explicit.length > 0) {
    if (FIVE_HOUR_WINDOW_PATTERN.test(explicit)) {
      return "fiveHour";
    }
    if (WEEKLY_WINDOW_PATTERN.test(explicit)) {
      return "weekly";
    }
    return null;
  }
  const text = `${bucket.bucketId ?? ""} ${bucket.displayName ?? ""}`
    .trim()
    .toLowerCase();
  if (FIVE_HOUR_TEXT_PATTERN.test(text)) {
    return "fiveHour";
  }
  if (WEEKLY_TEXT_PATTERN.test(text)) {
    return "weekly";
  }
  return null;
}

// Compare unrounded fractions and use the earliest reset to break ties.
function tightestFirst(left: CandidateBucket, right: CandidateBucket) {
  return (
    (left.fraction ?? Number.MAX_VALUE) -
      (right.fraction ?? Number.MAX_VALUE) ||
    (left.resetAt?.getTime() ?? Number.MAX_SAFE_INTEGER) -
      (right.resetAt?.getTime() ?? Number.MAX_SAFE_INTEGER)
  );
}

/**
 * Gemini 5-hour and weekly quota windows from retrieveUserQuotaSummary.
 */
function usageFromQuotaSummary(
  response: QuotaSummaryResponse,
  nowMs: number,
): SubscriptionUsageMetadata | null {
  const buckets: Record<QuotaWindowKind, CandidateBucket[]> = {
    fiveHour: [],
    weekly: [],
  };

  for (const group of response.groups ?? []) {
    if (!isGeminiQuotaGroup(group)) {
      continue;
    }
    for (const bucket of group.buckets ?? []) {
      if (bucket.disabled === true) {
        continue;
      }
      const kind = classifyBucketWindow(bucket);
      if (!kind) {
        continue;
      }
      const fraction = bucket.remainingFraction ?? null;
      const resetAt = parseResetTime(bucket.resetTime);
      if (fraction === null && !resetAt) {
        continue;
      }
      buckets[kind].push({ fraction, resetAt });
    }
  }

  if (buckets.fiveHour.length === 0 && buckets.weekly.length === 0) {
    // Group and bucket identifiers are not secret; record them to adjust matching.
    L.warn("antigravity quota summary has no gemini window", {
      groups: (response.groups ?? []).slice(0, 10).map((group) => {
        return {
          displayName: group.displayName ?? null,
          buckets: (group.buckets ?? []).slice(0, 10).map((bucket) => {
            return {
              bucketId: bucket.bucketId ?? null,
              window: bucket.window ?? null,
            };
          }),
        };
      }),
    });
    return null;
  }

  const fiveHour = selectLiveWindow(
    buckets.fiveHour.sort(tightestFirst).map((bucket) => {
      return usageWindow(bucket, FIVE_HOUR_SECONDS);
    }),
    nowMs,
  );
  const weekly = selectLiveWindow(
    buckets.weekly.sort(tightestFirst).map((bucket) => {
      return usageWindow(bucket, WEEK_SECONDS);
    }),
    nowMs,
  );
  if (!fiveHour && !weekly) {
    return null;
  }
  return { fiveHour, weekly };
}

export function parseAntigravityLoadCodeAssistJson(
  rawBody: string,
):
  | { readonly ok: true; readonly planType: string | null }
  | { readonly ok: false } {
  const parsed = loadCodeAssistSchema.safeParse(safeJsonParse(rawBody));
  if (!parsed.success) {
    return { ok: false };
  }
  if (!isAntigravityAccountEligible(parsed.data)) {
    return { ok: true, planType: null };
  }
  return {
    ok: true,
    planType: planTypeFromTiers(parsed.data),
  };
}

export function parseAntigravityQuotaSummaryJson(
  rawBody: string,
  nowMs: number,
):
  | {
      readonly ok: true;
      readonly subscriptionUsage: SubscriptionUsageMetadata | null;
    }
  | { readonly ok: false } {
  const parsed = quotaSummarySchema.safeParse(safeJsonParse(rawBody));
  if (!parsed.success) {
    return { ok: false };
  }
  return {
    ok: true,
    subscriptionUsage: usageFromQuotaSummary(parsed.data, nowMs),
  };
}

/**
 * Read the member's Google AI plan and Gemini 5-hour/weekly quota windows.
 * The quota summary request needs the Cloud Code project returned by
 * loadCodeAssist.
 */
export async function fetchAntigravitySubscriptionMetadata(
  args: {
    readonly accessToken: string;
  },
  signal: AbortSignal,
): Promise<AntigravitySubscriptionMetadata | undefined> {
  const loaded = loadCodeAssistSchema.safeParse(
    await postCloudCode(
      {
        accessToken: args.accessToken,
        method: "loadCodeAssist",
        body: { metadata: { ideType: "ANTIGRAVITY" } },
      },
      signal,
    ),
  );
  signal.throwIfAborted();
  if (!loaded.success) {
    throw new Error("Google AI loadCodeAssist response shape unrecognized");
  }
  if (!isAntigravityAccountEligible(loaded.data)) {
    return { ineligible: true };
  }
  const project = projectId(loaded.data);
  const quotaSummary = await postCloudCode(
    {
      accessToken: args.accessToken,
      method: "retrieveUserQuotaSummary",
      body: project ? { project } : {},
    },
    signal,
  );
  signal.throwIfAborted();
  const summary = quotaSummarySchema.safeParse(quotaSummary);
  if (!summary.success) {
    throw new Error(
      "Google AI retrieveUserQuotaSummary response shape unrecognized",
    );
  }
  const planType = planTypeFromTiers(loaded.data);
  const subscriptionUsage = usageFromQuotaSummary(summary.data, now());
  if (!planType && !subscriptionUsage) {
    return undefined;
  }
  return {
    ...(planType ? { planType } : {}),
    ...fixedWindowReset(
      subscriptionUsage?.fiveHour?.resetAt,
      subscriptionUsage?.weekly?.resetAt,
    ),
    ...(subscriptionUsage ? { subscriptionUsage } : {}),
  };
}
