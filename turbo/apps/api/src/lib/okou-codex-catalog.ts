import {
  OKOU_MODEL_METADATA,
  OKOU_RUN_MODELS,
} from "@okouai/api-contracts/contracts/okou-model-metadata";

// Codex 0.156.1 snapshot without skill announcements, which Okou's shared prompt governs.
import OKOU_CODEX_MODEL_MESSAGES from "./okou-codex-model-messages.json";

const CODEX_REASONING_DESCRIPTIONS = {
  low: "Fast responses with lighter reasoning",
  high: "Greater reasoning depth for complex problems",
  max: "Maximum reasoning depth for the hardest problems",
} as const;

const CODEX_MODEL_DEFAULTS = {
  shell_type: "shell_command",
  visibility: "list",
  supported_in_api: true,
  include_skills_usage_instructions: false,
  include_plugin_usage_instructions: false,
  include_apps_usage_instructions: false,
  supports_reasoning_summary_parameter: true,
  default_reasoning_summary: "none",
  support_verbosity: true,
  default_verbosity: "low",
  apply_patch_tool_type: "freeform",
  web_search_tool_type: "text_and_image",
  truncation_policy: {
    mode: "tokens",
    limit: 10_000,
  },
  supports_image_detail_original: true,
  comp_hash: "3000",
  experimental_supported_tools: ["send_user_message_async", "clock"],
  supports_search_tool: true,
  supports_experimental_context: false,
  use_responses_lite: true,
  supports_reasoning_effort_updates: false,
  node_repl_auto_review_required: true,
  node_repl_disabled: false,
  tool_mode: "code_mode_only",
  multi_agent_version: "v2",
} as const;

/**
 * Project an Okou model's Codex catalog record onto the model ID used at
 * runtime. Returns undefined for a model without Okou metadata.
 */
export function getModelProviderCodexCatalogForModel(
  logicalModel: string,
  runtimeModel: string,
): Record<string, unknown> | undefined {
  const matchedSlug = OKOU_RUN_MODELS.find((slug) => {
    return slug === logicalModel;
  });
  if (!matchedSlug) {
    return undefined;
  }
  const metadata = OKOU_MODEL_METADATA[matchedSlug];
  return {
    models: [
      {
        ...CODEX_MODEL_DEFAULTS,
        slug: runtimeModel,
        display_name: metadata.displayName,
        description: `OpenRouter preset backed by ${metadata.backingModelDisplayName} (${metadata.openRouterModelId}).`,
        default_reasoning_level: metadata.reasoningEffort,
        supported_reasoning_levels: [
          {
            effort: metadata.reasoningEffort,
            description: CODEX_REASONING_DESCRIPTIONS[metadata.reasoningEffort],
          },
        ],
        priority: metadata.codex.priority,
        context_window: metadata.codex.contextWindow,
        max_context_window: metadata.codex.maxContextWindow,
        effective_context_window_percent:
          metadata.codex.effectiveContextWindowPercent,
        input_modalities: [...metadata.inputModalities],
        model_messages: OKOU_CODEX_MODEL_MESSAGES[metadata.backingModel],
      },
    ],
  };
}
