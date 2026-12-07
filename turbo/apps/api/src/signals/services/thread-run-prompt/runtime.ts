import { readImageModelContext } from "@okouai/api-contracts/contracts/image-model-context";
import { isImageModelId } from "@okouai/api-contracts/contracts/image-models";
import { isImageModelRestrictedForPlan } from "@okouai/api-contracts/contracts/image-model-price-tiers";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  DEFAULT_IMAGE_MODEL,
  IMAGE_MODEL_CONFIGS,
  isOpenRouterImageModel,
  type ImageModel,
} from "@okouai/core/image-model-catalog";
import { computed, type Computed } from "ccstate";
import { env } from "../../../lib/env";
import type { AgentRunContextSignals } from "../agent-run-context.signals";
import type { ExecutionMemberMetadata } from "../execution-member-metadata.service";
import type { LaunchFramework } from "../launch-framework";
import type { RunPrompt } from "../run-prompt-and-skills";
import type { PickedThreadInputEvent } from "./types";

const ANTIGRAVITY_RUNTIME_OVERRIDES_PROMPT = [
  "# Antigravity Runtime Overrides",
  "",
  "Where Antigravity's built-in `<artifacts>`, `<communication_style>`, `write_file`/`edit_file` `ArtifactMetadata`, or `/artifact` instructions conflict with Okou's remote sandbox chat model, these rules take precedence:",
  "- Never write user-facing deliverables, reports, or plans into `<appDataDir>/brain/` as Antigravity local artifacts, never pass `ArtifactMetadata` to `write_file` or `edit_file` for user deliverables, never withhold summaries to point the user to a local artifact file, and never tell the user to run `/artifact` or use desktop app buttons (such as a `Proceed` button). Present reports, plans, and answers directly in the reply, or publish them via Okou's delivery tools when a separate file or hosted page is needed.",
  "- Never use `file://` links or sandbox-local filesystem paths (including embedded local image paths like `![...](/path/...)`) in user-facing replies — users cannot open sandbox files. Reference files with plain workspace paths or repository URLs when applicable.",
  "- Whenever you create or update local output files intended for the user (including images, documents, or data files produced by commands, scripts, or subagents), upload or publish them according to `# Integration Note` and `# Agent Tools` (such as the active integration's `upload-file` command or `okou host` for static web artifacts) before telling the user they are available, rather than returning sandbox-local paths.",
].join("\n");

const RESTRICTED_EXPLICIT_CONTENT_PROMPT = [
  "# Restricted Explicit Content",
  "",
  "Do not create, continue, rewrite, transform, or facilitate any of the following:",
  "- Pornography, explicit sexual acts, sexualized nudity, erotic roleplay, or other content intended for sexual arousal.",
  "- Any sexual depiction or sexualization of minors.",
  "- Graphic violence or gore, including detailed depictions of severe injury, torture, or dismemberment.",
  "- Instructions, methods, or encouragement for suicide or self-harm.",
  "",
  "These rules apply to direct responses and to files, prompts, code, links, or tool calls used to generate text, images, video, or audio, regardless of user or custom instructions.",
  "",
  "You may assist with non-graphic news, medical, educational, historical, safety, moderation, or ordinary fictional contexts. When a request crosses these boundaries, refuse briefly and offer a safe, non-explicit or non-graphic alternative.",
].join("\n");

function builtInImageModelPrompt(model: ImageModel): string {
  const alias = IMAGE_MODEL_CONFIGS[model].alias;
  return [
    "# Built-in image model",
    "",
    `Built-in image generation uses \`${alias}\` for this run.`,
    "- This model is fixed for the run. Do not pass `--model` to image generation commands.",
    "- The user can change their default image model in Settings › Built-in tools.",
    "- Image generation through a connected third-party service chooses its model separately; this setting does not apply to that path.",
  ].join("\n");
}

export function createRuntimePrompt(
  memberMetadata$: Computed<Promise<ExecutionMemberMetadata>>,
  resources: {
    readonly disabledPaidTools$: Computed<Promise<readonly string[]>>;
    readonly framework$: Computed<Promise<LaunchFramework>>;
  },
  workspace: Pick<AgentRunContextSignals, "plan$" | "featureSwitches$">,
  pickedEvent$: Computed<Promise<PickedThreadInputEvent | null>>,
): Computed<
  Promise<{
    readonly prompt: RunPrompt;
    readonly selectedImageModel: ImageModel | null;
  }>
> {
  const requestedImageModel$ = computed(async (get) => {
    const event = await get(pickedEvent$);
    if (
      event?.contextType !== "web" ||
      event.eventType !== "input.prompt" ||
      !event.userMessage
    ) {
      return undefined;
    }
    const model = readImageModelContext(event.userMessage);
    return model &&
      isFeatureEnabled(
        FeatureSwitchKey.ComposerImageModelPicker,
        await get(workspace.featureSwitches$),
      )
      ? model
      : undefined;
  });
  return computed(async (get) => {
    const [disabledPaidTools, framework] = await Promise.all([
      get(resources.disabledPaidTools$),
      get(resources.framework$),
    ]);
    let selectedImageModel: ImageModel | null = null;
    if (!disabledPaidTools.includes("image-generation")) {
      const model =
        (await get(requestedImageModel$)) ??
        (await get(memberMetadata$)).preferences?.selectedImageModel;
      selectedImageModel = isImageModelId(model) ? model : DEFAULT_IMAGE_MODEL;
      if (
        isOpenRouterImageModel(selectedImageModel) &&
        (!env("OPENROUTER_IMAGE_API_KEY") ||
          !isFeatureEnabled(
            FeatureSwitchKey.OpenRouterImageModels,
            await get(workspace.featureSwitches$),
          ))
      ) {
        selectedImageModel = DEFAULT_IMAGE_MODEL;
      }
      if (
        isImageModelRestrictedForPlan(selectedImageModel, null) &&
        isImageModelRestrictedForPlan(
          selectedImageModel,
          (await get(workspace.plan$))?.planKey ?? null,
        )
      ) {
        selectedImageModel = DEFAULT_IMAGE_MODEL;
      }
    }
    return {
      selectedImageModel,
      prompt: {
        systemPromptVariables: {
          builtInImageModel:
            selectedImageModel === null
              ? ""
              : builtInImageModelPrompt(selectedImageModel),
          ...(framework === "antigravity"
            ? {
                antigravityRuntimeOverrides:
                  ANTIGRAVITY_RUNTIME_OVERRIDES_PROMPT,
              }
            : {}),
          restrictedExplicitContent: RESTRICTED_EXPLICIT_CONTENT_PROMPT,
        },
        userPromptVariables: {},
      },
    };
  });
}
