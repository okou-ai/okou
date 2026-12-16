import { boolean, object, enum as zEnum, type infer as zInfer } from "zod";

export const proactiveTasks = [
  "morning-brief",
  "suggestions",
  "learning",
  "reflection",
] as const;
export type ProactiveTask = (typeof proactiveTasks)[number];

export type ProactiveWorkflowKind = "suggestions" | "learning";

export const proactivePreferenceSchema = object({
  enabled: boolean(),
  status: zEnum(["preparing", "enabled", "paused", "error"]),
  unavailableReason: zEnum(["missing-timezone"]).nullable(),
});

export type ProactivePreference = zInfer<typeof proactivePreferenceSchema>;
