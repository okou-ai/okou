import {
  array,
  boolean,
  enum as zEnum,
  number,
  object,
  record,
  string,
  uuid,
} from "zod";
import {
  subscriptionUsageObservedBodySchema,
  subscriptionUsageObservedResetCreditDetailsSchema,
} from "./subscription-usage-observation";

export const RUNNER_EPHEMERAL_TASK_MAX_BODY_BYTES = 128 * 1024;
export const RUNNER_EPHEMERAL_TASK_HEADER_VALUE_MAX_BYTES = 8 * 1024;
const RUNNER_EPHEMERAL_TASK_MIN_TIMEOUT_MS = 1_000;
const RUNNER_EPHEMERAL_TASK_MAX_TIMEOUT_MS = 60_000;
const RUNNER_EPHEMERAL_TASK_MAX_RETRY_AFTER_SECONDS = 24 * 60 * 60;

export const ephemeralEgressRuleSchema = object({
  scheme: zEnum(["https"]),
  host: string().min(1).max(253),
  port: number().int().min(1).max(65_535).optional(),
  methods: array(string().min(1).max(32)).min(1),
  pathPrefixes: array(string().min(1).max(1024)).min(1).optional(),
  exactPaths: array(string().min(1).max(1024)).min(1).optional(),
  injectHeaders: record(
    string().min(1),
    string().min(1).max(RUNNER_EPHEMERAL_TASK_HEADER_VALUE_MAX_BYTES),
  ).optional(),
  stripHeaders: array(string().min(1)).optional(),
})
  .strict()
  .refine(
    (rule) => {
      return (
        (rule.pathPrefixes?.length ?? 0) > 0 ||
        (rule.exactPaths?.length ?? 0) > 0
      );
    },
    {
      message: "At least one of pathPrefixes or exactPaths is required",
    },
  );

const taskPathSchema = string().min(1).max(1024);

export const ephemeralTaskRequestSchema = object({
  taskId: uuid(),
  limits: object({
    timeoutMs: number()
      .int()
      .min(RUNNER_EPHEMERAL_TASK_MIN_TIMEOUT_MS)
      .max(RUNNER_EPHEMERAL_TASK_MAX_TIMEOUT_MS),
  }).strict(),
  workload: object({
    argv: array(string()).min(1).max(128),
    env: record(string(), string()).optional(),
    files: array(
      object({
        path: taskPathSchema,
        contentBase64: string(),
        mode: number()
          .int()
          .refine((mode) => {
            return mode === 0o600 || mode === 0o700;
          }),
      }).strict(),
    )
      .max(16)
      .optional(),
  }).strict(),
  egress: object({ rules: array(ephemeralEgressRuleSchema).max(16) })
    .strict()
    .optional(),
  capture: object({
    stdoutMaxBytes: number()
      .int()
      .nonnegative()
      .max(512 * 1024)
      .optional(),
    stderrMaxBytes: number()
      .int()
      .nonnegative()
      .max(64 * 1024)
      .optional(),
    files: array(taskPathSchema).max(8).optional(),
  })
    .strict()
    .optional(),
}).strict();

export const ephemeralEgressObservationSchema = object({
  host: string(),
  method: string(),
  path: string(),
  status: number().int().min(100).max(599).nullable(),
  retryAfterSeconds: number()
    .int()
    .min(0)
    .max(RUNNER_EPHEMERAL_TASK_MAX_RETRY_AFTER_SECONDS)
    .optional(),
  subscriptionUsageBody: subscriptionUsageObservedBodySchema.optional(),
  resetCreditDetails:
    subscriptionUsageObservedResetCreditDetailsSchema.optional(),
}).strict();

export const ephemeralTaskResponseSchema = object({
  taskId: uuid(),
  status: zEnum(["completed", "timed_out"]),
  exitCode: number().int().nullable(),
  stdout: string(),
  stderr: string(),
  stdoutTruncated: boolean(),
  stderrTruncated: boolean(),
  files: array(
    object({
      path: taskPathSchema,
      contentBase64: string().nullable(),
      truncated: boolean(),
    }).strict(),
  ),
  egress: object({
    requests: array(ephemeralEgressObservationSchema),
    requestsTruncated: boolean(),
    deniedCount: number().int().nonnegative(),
  })
    .strict()
    .nullable(),
}).strict();
