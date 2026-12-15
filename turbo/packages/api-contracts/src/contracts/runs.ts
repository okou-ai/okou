import {
  array,
  literal,
  number,
  object,
  string,
  enum as zEnum,
  type infer as zInfer,
} from "zod";

import {
  networkLogActionSchema,
  modelCatalogCacheStatusSchema,
  modelCatalogCacheBypassReasonSchema,
  modelCatalogCacheUpstreamEncodingSchema,
  modelCatalogPrefetchRoleSchema,
  modelCatalogCacheMillisecondsSchema,
  modelCatalogCacheEvictionCountSchema,
  networkLogEntrySchema,
  runningTaskSchema,
  concurrencyMemberUsageSchema,
  concurrencyInfoSchema,
  queueResponseSchema,
} from "../validators/runs";

export const claudeToolEntrySchema = string()
  .refine(
    (tool) => {
      return tool.trim().length > 0;
    },
    {
      message: "Claude tool name must not be empty",
    },
  )
  .refine(
    (tool) => {
      return !tool.includes(",");
    },
    {
      message: "Claude tool name must not contain commas",
    },
  )
  .refine(
    (tool) => {
      return !tool.trimStart().startsWith("-");
    },
    {
      message: "Claude tool name must not start with a hyphen",
    },
  );

// Stored in Postgres `integer` columns. Keep request validation aligned with
// the DB range so malformed sandbox payloads fail as 400s instead of DB errors.
export const MAX_EVENT_SEQUENCE_NUMBER = 2_147_483_647;
export const eventSequenceNumberSchema = number()
  .int()
  .nonnegative()
  .max(MAX_EVENT_SEQUENCE_NUMBER);

/**
 * All valid run status values
 */
export const ALL_RUN_STATUSES = [
  "queued",
  "pending",
  "running",
  "completed",
  "failed",
  "timeout",
  "cancelled",
] as const;

/**
 * Run status enum
 */
const runStatusSchema = zEnum(ALL_RUN_STATUSES);

/**
 * Published writeback versions retained as exact Run completion retry evidence.
 */
export const runStorageOutputSchema = object({
  name: string(),
  version: string(),
  missingRootPolicy: zEnum(["fail", "preserveParentVersion"]).optional(),
});

/** Completion outputs, including those saved after failure/cancellation recovery. */
const runResultSchema = object({
  // Only writeback outputs are persisted. Read-only versions belong to launch mounts.
  storageOutputs: array(runStorageOutputSchema).optional(),
  framework: zEnum(["pi", "claude-code", "codex", "antigravity"]).optional(),
  frameworkSessionId: string().optional(),
});

/**
 * Cancel run response schema
 */
const cancelRunResponseSchema = object({
  id: string(),
  status: literal("cancelled"),
  message: string(),
});

// Export schemas for reuse
export {
  runStatusSchema,
  cancelRunResponseSchema,
  runResultSchema,
  networkLogActionSchema,
  modelCatalogCacheStatusSchema,
  modelCatalogCacheBypassReasonSchema,
  modelCatalogCacheUpstreamEncodingSchema,
  modelCatalogPrefetchRoleSchema,
  modelCatalogCacheMillisecondsSchema,
  modelCatalogCacheEvictionCountSchema,
  networkLogEntrySchema,
  runningTaskSchema,
  concurrencyMemberUsageSchema,
  concurrencyInfoSchema,
  queueResponseSchema,
};

// Export inferred types for consumers
export type RunStatus = zInfer<typeof runStatusSchema>;
export type RunResult = zInfer<typeof runResultSchema>;
export type CancelRunResponse = zInfer<typeof cancelRunResponseSchema>;
export type NetworkLogAction = zInfer<typeof networkLogActionSchema>;
export type NetworkLogEntry = zInfer<typeof networkLogEntrySchema>;
/**
 * Axiom raw network event — the shape returned by `queryAxiom` for network logs.
 * Uses `_time` (Axiom's timestamp field) instead of `timestamp`, and includes
 * `runId`/`userId` used for Axiom filtering.
 */
export type AxiomNetworkEvent = Omit<NetworkLogEntry, "timestamp"> & {
  _time: string;
  runId: string;
  userId: string;
};
export type RunningTask = zInfer<typeof runningTaskSchema>;
export type ConcurrencyMemberUsage = zInfer<
  typeof concurrencyMemberUsageSchema
>;
export type ConcurrencyInfo = zInfer<typeof concurrencyInfoSchema>;
export type QueueResponse = zInfer<typeof queueResponseSchema>;
