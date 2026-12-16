import { array, object, string, uuid, enum as zEnum } from "zod";

export const thinkingMessageSchema = object({
  id: string().min(1),
  text: string().min(1),
});

export const activityTasksSchema = array(
  object({
    id: string().regex(/^[a-z0-9_-]{1,48}$/u),
    label: string().trim().min(1).max(160),
    status: zEnum(["pending", "inProgress", "completed", "failed"]),
  }).strict(),
)
  .min(1)
  .max(6);

export const activityPanelSchema = object({
  tasks: activityTasksSchema,
  connectors: array(string().max(64)).max(32),
  connections: array(uuid()).max(16),
}).strict();

export const activitySummaryResponseSchema = object({
  runId: uuid(),
  panel: activityPanelSchema.optional(),
  messages: array(thinkingMessageSchema).max(4),
  status: zEnum(["available", "ineligible", "unavailable"]),
});
