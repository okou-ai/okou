import { boolean, number, object, string, type infer as zInfer } from "zod";

const RFC3339_UTC_REGEX = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?Z$/u;

export const subscriptionUsageObservedWindowSchema = object({
  usedPercent: number().min(0).max(100).optional(),
  limitWindowSeconds: number()
    .int()
    .positive()
    .max(Number.MAX_SAFE_INTEGER)
    .optional(),
  resetAtEpochSeconds: number()
    .int()
    .nonnegative()
    .max(Number.MAX_SAFE_INTEGER)
    .optional(),
  resetAfterSeconds: number()
    .int()
    .nonnegative()
    .max(Number.MAX_SAFE_INTEGER)
    .optional(),
}).strict();

export const subscriptionUsageObservedCreditsSchema = object({
  unlimited: boolean(),
  balance: number().nonnegative().nullable(),
}).strict();

export const subscriptionUsageObservedBodySchema = object({
  planType: string().min(1).max(64).optional(),
  primaryWindow: subscriptionUsageObservedWindowSchema.optional(),
  secondaryWindow: subscriptionUsageObservedWindowSchema.optional(),
  credits: subscriptionUsageObservedCreditsSchema.optional(),
  resetCreditsAvailableCount: number()
    .int()
    .nonnegative()
    .max(Number.MAX_SAFE_INTEGER)
    .optional(),
}).strict();

export const subscriptionUsageObservedResetCreditDetailsSchema = object({
  nextExpiresAt: string().regex(RFC3339_UTC_REGEX).nullable(),
}).strict();

export type SubscriptionUsageObservedWindow = zInfer<
  typeof subscriptionUsageObservedWindowSchema
>;
export type SubscriptionUsageObservedCredits = zInfer<
  typeof subscriptionUsageObservedCreditsSchema
>;
export type SubscriptionUsageObservedBody = zInfer<
  typeof subscriptionUsageObservedBodySchema
>;
export type SubscriptionUsageObservedResetCreditDetails = zInfer<
  typeof subscriptionUsageObservedResetCreditDetailsSchema
>;
