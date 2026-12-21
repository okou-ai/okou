import { array, boolean, number, object, string } from "zod";
import { orgTierSchema } from "../contracts/orgs";

/**
 * Running task schema — shows currently executing runs
 */
export const runningTaskSchema = object({
  runId: string().nullable(),
  userEmail: string(),
  startedAt: string().nullable(),
  isOwner: boolean(),
});

/**
 * Concurrency info schema
 */
export const concurrencyMemberUsageSchema = object({
  userId: string(),
  displayName: string(),
  active: number(),
});

export const concurrencyInfoSchema = object({
  tier: orgTierSchema,
  limit: number(),
  active: number(),
  available: number(),
  memberUsage: array(concurrencyMemberUsageSchema),
});

/**
 * Queue response schema
 */
export const queueResponseSchema = object({
  concurrency: concurrencyInfoSchema,
  runningTasks: array(runningTaskSchema),
});
