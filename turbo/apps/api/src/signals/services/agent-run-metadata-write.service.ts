import { isBuiltInModelProviderType } from "@okouai/api-contracts/contracts/model-provider-types";
import type { activeAgentRuns } from "@okouai/db/schema/active-agent-run";

import { AUTONOMY_BUDGET_CEILING } from "../autonomy-budget-limit";

/** Launch metadata stored on the active row. The usage provider travels in
 * the signed sandbox token instead. */
type StoredRunMetadataValues = Pick<
  typeof activeAgentRuns.$inferSelect,
  | "triggerSource"
  | "autonomyBudget"
  | "modelProvider"
  | "modelProviderId"
  | "modelProviderCredentialScope"
  | "selectedModel"
  | "modelRuntimeProvider"
  | "modelRuntimeModel"
  | "builtInModelKeyId"
  | "selectedImageModel"
  | "chatThreadId"
  | "apiStartedAt"
  | "firstAssistantEventAcknowledgedAt"
> & { readonly modelUsageProvider: string | null };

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
  | "builtInModelKeyId"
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
    builtInModelKeyId: input.builtInModelKeyId ?? null,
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
