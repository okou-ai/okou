import {
  array,
  number,
  object,
  string,
  enum as zEnum,
  type infer as zInfer,
} from "zod";

import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";
import { usageRecordRangeSchema } from "./usage-record";

const c = initContract();

export const usageSubscriptionTokenGranularitySchema = zEnum(["hour", "day"]);
export type UsageSubscriptionTokenGranularity = zInfer<
  typeof usageSubscriptionTokenGranularitySchema
>;

export const usageSubscriptionTokenTotalsSchema = object({
  totalTokens: number(),
  inputTokens: number(),
  outputTokens: number(),
  cacheReadTokens: number(),
  cacheWriteTokens: number(),
  requests: number(),
});
export type UsageSubscriptionTokenTotals = zInfer<
  typeof usageSubscriptionTokenTotalsSchema
>;

export const usageSubscriptionTokenModelSummarySchema = object({
  modelKey: string(),
  label: string(),
  totalTokens: number(),
  inputTokens: number(),
  outputTokens: number(),
  cacheReadTokens: number(),
  cacheWriteTokens: number(),
  requests: number(),
});
export type UsageSubscriptionTokenModelSummary = zInfer<
  typeof usageSubscriptionTokenModelSummarySchema
>;

export const usageSubscriptionTokenBucketModelSchema = object({
  modelKey: string(),
  totalTokens: number(),
  inputTokens: number(),
  outputTokens: number(),
  cacheReadTokens: number(),
  cacheWriteTokens: number(),
  requests: number(),
});
export type UsageSubscriptionTokenBucketModel = zInfer<
  typeof usageSubscriptionTokenBucketModelSchema
>;

export const usageSubscriptionTokenBucketSchema = object({
  bucketStart: string(),
  bucketKey: string(),
  label: string(),
  totalTokens: number(),
  requests: number(),
  byModel: array(usageSubscriptionTokenBucketModelSchema),
});
export type UsageSubscriptionTokenBucket = zInfer<
  typeof usageSubscriptionTokenBucketSchema
>;

export const usageSubscriptionTokensResponseSchema = object({
  period: object({
    start: string(),
    end: string(),
  }).nullable(),
  granularity: usageSubscriptionTokenGranularitySchema,
  timezone: string(),
  totals: usageSubscriptionTokenTotalsSchema,
  models: array(usageSubscriptionTokenModelSummarySchema),
  buckets: array(usageSubscriptionTokenBucketSchema),
});
export type UsageSubscriptionTokensResponse = zInfer<
  typeof usageSubscriptionTokensResponseSchema
>;

export const usageSubscriptionTokensContract = c.router({
  get: {
    method: "GET",
    path: "/api/usage/subscription-tokens",
    headers: authHeadersSchema,
    query: object({
      range: usageRecordRangeSchema.default("today"),
      tz: string().default("UTC"),
    }),
    responses: {
      200: usageSubscriptionTokensResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      500: apiErrorSchema,
      503: apiErrorSchema,
    },
    summary:
      "Get personal subscription LLM token usage aggregated by time bucket and model",
  },
});

export type UsageSubscriptionTokensContract =
  typeof usageSubscriptionTokensContract;
