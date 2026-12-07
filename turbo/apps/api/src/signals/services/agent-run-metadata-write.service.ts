import { isBuiltInModelProviderType } from "@okouai/api-contracts/contracts/model-provider-types";
import { agentRuns } from "@okouai/db/runtime/agent-run";
import type { SQL } from "drizzle-orm";

import { AUTONOMY_BUDGET_CEILING } from "../autonomy-budget-limit";

type StoredRunMetadataValues = Pick<
  typeof agentRuns.$inferSelect,
  | "triggerSource"
  | "autonomyBudget"
  | "modelProvider"
  | "modelProviderId"
  | "modelProviderCredentialScope"
  | "selectedModel"
  | "modelRuntimeProvider"
  | "modelRuntimeModel"
  | "modelUsageProvider"
  | "modelLongContextMinTotalInputTokens"
  | "builtInModelKeyId"
  | "reasoningEffort"
  | "codexServiceTier"
  | "selectedImageModel"
  | "chatThreadId"
  | "apiStartedAt"
  | "firstAssistantEventAcknowledgedAt"
>;

export type RunMetadataValues = Readonly<
  Omit<StoredRunMetadataValues, "triggerSource" | "autonomyBudget"> & {
    readonly triggerSource: NonNullable<
      StoredRunMetadataValues["triggerSource"]
    >;
    readonly autonomyBudget: NonNullable<
      StoredRunMetadataValues["autonomyBudget"]
    >;
  }
>;

type RunMetadataInput = Readonly<
  Pick<RunMetadataValues, "triggerSource"> &
    Partial<Omit<RunMetadataValues, "triggerSource">>
>;

// Execution/account/usage provenance is captured at launch, never repinned by
// later timing or autonomy updates. Historical repair has its own CAS.
type MutableRunMetadataValues = Pick<
  RunMetadataValues,
  "autonomyBudget" | "apiStartedAt" | "firstAssistantEventAcknowledgedAt"
>;
type RunMetadataPatch = {
  [Key in keyof MutableRunMetadataValues]: Readonly<
    Pick<MutableRunMetadataValues, Key> & Partial<MutableRunMetadataValues>
  >;
}[keyof MutableRunMetadataValues];

interface RunMetadataWriteArgs {
  readonly patch: RunMetadataPatch;
  readonly where: SQL;
}

function normalizeRunModelMetadata(
  input: RunMetadataInput,
): Pick<
  RunMetadataValues,
  | "modelProvider"
  | "modelProviderId"
  | "modelProviderCredentialScope"
  | "selectedModel"
  | "modelRuntimeProvider"
  | "modelRuntimeModel"
  | "modelUsageProvider"
  | "modelLongContextMinTotalInputTokens"
  | "builtInModelKeyId"
  | "reasoningEffort"
  | "codexServiceTier"
> {
  return {
    modelProvider: isBuiltInModelProviderType(input.modelProvider)
      ? "built-in"
      : (input.modelProvider ?? null),
    modelProviderId: input.modelProviderId ?? null,
    modelProviderCredentialScope: input.modelProviderCredentialScope ?? null,
    selectedModel: input.selectedModel ?? null,
    modelRuntimeProvider: input.modelRuntimeProvider ?? null,
    modelRuntimeModel: input.modelRuntimeModel ?? null,
    modelUsageProvider: input.modelUsageProvider ?? null,
    modelLongContextMinTotalInputTokens:
      input.modelLongContextMinTotalInputTokens ?? null,
    builtInModelKeyId: input.builtInModelKeyId ?? null,
    reasoningEffort: input.reasoningEffort ?? null,
    codexServiceTier: input.codexServiceTier ?? null,
  };
}

export function normalizeRunMetadata(
  input: RunMetadataInput,
): RunMetadataValues {
  return {
    triggerSource: input.triggerSource,
    autonomyBudget: input.autonomyBudget ?? AUTONOMY_BUDGET_CEILING,
    ...normalizeRunModelMetadata(input),
    selectedImageModel: input.selectedImageModel ?? null,
    chatThreadId: input.chatThreadId ?? null,
    apiStartedAt: input.apiStartedAt ?? null,
    firstAssistantEventAcknowledgedAt:
      input.firstAssistantEventAcknowledgedAt ?? null,
  };
}

// Owners with an existing write boundary execute this value plan themselves;
// it contains no executor and does not open another connection or transaction.
export function runMetadataWritePlan(args: RunMetadataWriteArgs) {
  return {
    patch: args.patch,
    where: args.where,
    returning: { id: agentRuns.id, apiStartedAt: agentRuns.apiStartedAt },
  };
}
