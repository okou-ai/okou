import {
  array,
  boolean,
  uuid,
  enum as enumeration,
  number,
  string,
  object,
  type infer as Infer,
} from "zod";

export const RUN_DIAGNOSTICS_RETENTION_DAYS = 7;
export const RUN_DIAGNOSTICS_RETENTION_MS =
  RUN_DIAGNOSTICS_RETENTION_DAYS * 86_400_000;

const count = number().int().nonnegative();
export const contextSnapshotSchema = object({
  runtime: enumeration(["codex", "pi", "claude-code", "antigravity"]),
  input: count.nullable(),
  window: count.positive().nullable(),
  bytes: object({
    instructions: count,
    user: count,
    assistant: count,
    calls: count,
    results: count,
  }).strict(),
}).strict();

export const runDiagnosticsSchema = object({
  context: contextSnapshotSchema.optional(),
  usage: object({
    input: count,
    cacheRead: count,
    cacheCreation: count,
    output: count,
    requests: count,
    partial: boolean(),
    timing: object({
      generated: count,
      generationMs: count,
      firstTokenMs: count.optional(),
      toolCalls: count,
    })
      .strict()
      .optional(),
  })
    .strict()
    .optional(),
}).strict();
export type RunDiagnostics = Infer<typeof runDiagnosticsSchema>;

const label = string().max(96).nullable();
const liveSubagentsSchema = array(
  object({
    id: count,
    name: label,
    task: label,
    status: enumeration(["running", "completed", "failed", "interrupted"]),
    activity: enumeration([
      "command",
      "editing",
      "search",
      "tool",
      "writing",
      "thinking",
    ]).nullable(),
    elapsed: count,
  }).strict(),
).max(32);

export const liveProgressSchema = object({
  subagents: liveSubagentsSchema,
  plan: object({
    steps: array(
      object({
        step: string().max(512),
        status: enumeration(["pending", "inProgress", "completed"]),
      }).strict(),
    ).max(64),
    truncated: boolean(),
  })
    .strict()
    .optional(),
}).strict();

// Same bounded evidence for live Runner reads and the Guest's terminal webhook.
export const runnerActivityEntriesSchema = array(
  object({
    sequence: count,
    index: count,
    kind: enumeration(["message", "tool", "result"]),
    name: string(),
    callId: string(),
    excerpt: string(),
  }),
)
  .max(16)
  .refine((entries) => {
    return (
      new TextEncoder().encode(JSON.stringify(entries)).byteLength <= 16 * 1024
    );
  });

const task = object({
  id: string().regex(/^[a-z0-9_-]{1,48}$/u),
  label: string().trim().min(1).max(160),
  status: enumeration(["pending", "inProgress", "completed", "failed"]),
}).strict();
export const activityTasksSchema = array(task).min(1).max(6);

export const activityPanelSchema = object({
  tasks: array(task).max(6),
  connectors: array(string().max(64)).max(32),
  connections: array(uuid()).max(16),
}).strict();

// The cursor stays with the publisher. Only the panel is sent to viewers.
export const activityCursorSchema = object({
  revision: string().min(1).max(128),
  nativePlan: boolean(),
  applied: object({ sequence: count, index: count }).strict().nullable(),
  panel: activityPanelSchema,
}).strict();
export type ActivityCursor = Infer<typeof activityCursorSchema>;

// The thread retains only bounded panel content, never diagnostic counters or rates.
export const runActivitySchema = liveProgressSchema.partial().extend({
  panel: activityPanelSchema,
});
export type RunActivity = Infer<typeof runActivitySchema>;

// Live data is never accepted by the completion webhook.
export const liveRunDiagnosticsSchema = runDiagnosticsSchema.extend({
  ...liveProgressSchema.partial().shape,
  panel: activityPanelSchema.optional(),
  liveRates: object({
    tps: array(number().nonnegative()).length(30),
    averageTtftMs: count.optional(),
  })
    .strict()
    .optional(),
});
export type LiveRunDiagnostics = Infer<typeof liveRunDiagnosticsSchema>;
