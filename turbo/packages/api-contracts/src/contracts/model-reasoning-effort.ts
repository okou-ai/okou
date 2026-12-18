import {
  object,
  record,
  union,
  enum as zEnum,
  type infer as zInfer,
} from "zod";

import { runModelIdSchema } from "./run-model-id";

/** The effort vocabulary of the Codex and Claude Code harnesses. */
const CODEX_REASONING_EFFORTS = [
  "low",
  "medium",
  "high",
  "xhigh",
  "max",
  "ultra",
] as const;

const CLAUDE_CODE_EFFORTS = [
  "low",
  "medium",
  "high",
  "extra",
  "max",
  "ultracode",
] as const;

export const reasoningEffortSchema = union([
  zEnum(CODEX_REASONING_EFFORTS),
  zEnum(CLAUDE_CODE_EFFORTS),
]);

export type ReasoningEffort = zInfer<typeof reasoningEffortSchema>;

const REASONING_EFFORT_LABELS: Readonly<Record<ReasoningEffort, string>> =
  Object.freeze({
    low: "Low",
    medium: "Medium",
    high: "High",
    xhigh: "xHigh",
    extra: "Extra",
    max: "Max",
    ultra: "Ultra",
    ultracode: "Ultracode",
  });

/** Format a wire reasoning effort value using its product display label. */
export function formatReasoningEffort(effort: ReasoningEffort): string {
  return REASONING_EFFORT_LABELS[effort];
}

const modelSettingSchema = object({
  effort: reasoningEffortSchema.optional(),
}).strict();

// Keys are catalog model IDs. Only the effort vocabulary is checked here; the
// server accepts an effort when the model's catalog route lists it.
export const modelSettingsSchema = record(runModelIdSchema, modelSettingSchema);

export type ModelSettings = zInfer<typeof modelSettingsSchema>;

export const modelSettingsPatchSchema = object({
  model: runModelIdSchema,
  effort: reasoningEffortSchema,
}).strict();

export type ModelSettingsPatch = zInfer<typeof modelSettingsPatchSchema>;

/**
 * Protocol narrowing of a route's catalog efforts for one execution: Pi and
 * non-Pi runtimes accept different subsets.
 */
export function narrowRouteReasoningEfforts(args: {
  readonly model: string | null | undefined;
  readonly efforts: readonly ReasoningEffort[];
  readonly piExecution: boolean;
  readonly runtimeProviderType: string | null | undefined;
}): readonly ReasoningEffort[] {
  return args.efforts.filter((effort) => {
    return effort !== "ultracode" && (!args.piExecution || effort !== "ultra");
  });
}

/** An unavailable route choice falls back without changing the saved preference. */
export function resolveRouteReasoningEffort(args: {
  readonly model: string | null | undefined;
  readonly effort: ReasoningEffort | undefined;
  readonly efforts: readonly ReasoningEffort[];
  readonly defaultEffort: ReasoningEffort | undefined;
  readonly piExecution: boolean;
  readonly runtimeProviderType: string | null | undefined;
}): ReasoningEffort | undefined {
  if (args.effort === undefined) return undefined;
  const choices = narrowRouteReasoningEfforts(args);
  if (choices.includes(args.effort)) return args.effort;
  return args.defaultEffort && choices.includes(args.defaultEffort)
    ? args.defaultEffort
    : undefined;
}

/** Apply one concrete override. Deleting overrides is intentionally unsupported. */
export function withModelReasoningEffort(
  settings: ModelSettings | null | undefined,
  patch: ModelSettingsPatch,
): ModelSettings {
  return {
    ...settings,
    [patch.model]: {
      ...settings?.[patch.model],
      effort: patch.effort,
    },
  };
}
