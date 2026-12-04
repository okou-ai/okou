export const OKOU_RUN_MODELS = ["okou-1.0"] as const;

export type OkouRunModel = (typeof OKOU_RUN_MODELS)[number];

const OKOU_RUN_MODEL_SET: ReadonlySet<string> = new Set(OKOU_RUN_MODELS);

export function isOkouRunModel(
  model: string | null | undefined,
): model is OkouRunModel {
  return typeof model === "string" && OKOU_RUN_MODEL_SET.has(model);
}

const OKOU_INPUT_MODALITIES = ["text", "image"] as const;

type PiRuntimeLimits = {
  readonly contextWindow: number;
  readonly maxTokens: number;
};

type CodexRuntimeLimits = {
  readonly contextWindow: number;
  readonly maxContextWindow: number;
  readonly effectiveContextWindowPercent: number;
};

type OpenRouterModelLimits = {
  readonly contextLength: number;
  readonly maxCompletionTokens: number;
};

/** Snapshot of OpenRouter /api/v1/models for each exact backing-model ID. */
const OKOU_BACKING_MODELS = {
  "gpt-6-luna": {
    displayName: "GPT-6 Luna",
    openRouterModelId: "openai/gpt-6-luna",
    contextLength: 1_050_000,
    maxCompletionTokens: 128_000,
  },
} as const satisfies Record<
  string,
  OpenRouterModelLimits & {
    readonly displayName: string;
    readonly openRouterModelId: string;
  }
>;

type OkouBackingModel = keyof typeof OKOU_BACKING_MODELS;

/**
 * Pi context window for Okou aliases. An OpenRouter Preset may route to any of
 * its candidate backends, so Pi uses the smallest window among them (GPT-6
 * Luna, Claude Haiku 5.5 and DeepSeek V4.1 Flash; some Flash providers serve
 * 1,000,000 tokens).
 */
const OKOU_PI_CONTEXT_WINDOW = 1_000_000;

type OkouModelMetadata = {
  readonly displayName: string;
  readonly backingModel: OkouBackingModel;
  readonly backingModelDisplayName: string;
  readonly presetModel: string;
  readonly reasoningEffort: "low" | "high" | "max";
  readonly inputModalities: typeof OKOU_INPUT_MODALITIES;
  readonly pi: PiRuntimeLimits;
  readonly codex: CodexRuntimeLimits & { readonly priority: number };
  readonly openRouterModelId: string;
};

type OkouModelDefinition = {
  readonly displayName: string;
  readonly backingModel: OkouBackingModel;
  readonly presetModel: string;
  readonly reasoningEffort: "low" | "high" | "max";
  readonly codexPriority: number;
};

function defineOkouModel(definition: OkouModelDefinition): OkouModelMetadata {
  const backingModel = OKOU_BACKING_MODELS[definition.backingModel];
  // Codex has no catalog field for max_completion_tokens. Its effective input
  // window therefore reserves the OpenRouter output ceiling from the total
  // context window, rounding down to avoid exceeding the provider's limit.
  const effectiveContextWindowPercent = Math.floor(
    ((backingModel.contextLength - backingModel.maxCompletionTokens) * 100) /
      backingModel.contextLength,
  );
  return {
    displayName: definition.displayName,
    backingModel: definition.backingModel,
    backingModelDisplayName: backingModel.displayName,
    presetModel: definition.presetModel,
    reasoningEffort: definition.reasoningEffort,
    inputModalities: OKOU_INPUT_MODALITIES,
    openRouterModelId: backingModel.openRouterModelId,
    pi: {
      contextWindow: Math.min(
        backingModel.contextLength,
        OKOU_PI_CONTEXT_WINDOW,
      ),
      maxTokens: backingModel.maxCompletionTokens,
    },
    codex: {
      contextWindow: backingModel.contextLength,
      maxContextWindow: backingModel.contextLength,
      effectiveContextWindowPercent,
      priority: definition.codexPriority,
    },
  };
}

/** Okou aliases and OpenRouter model facts shared by both runtime projections. */
export const OKOU_MODEL_METADATA = {
  "okou-1.0": defineOkouModel({
    displayName: "Auto",
    backingModel: "gpt-6-luna",
    presetModel: "@preset/okou-1-0",
    reasoningEffort: "max",
    codexPriority: 3,
  }),
} as const satisfies Record<OkouRunModel, OkouModelMetadata>;
