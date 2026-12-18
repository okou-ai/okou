import { readImageModelContext } from "@okouai/api-contracts/contracts/image-model-context";
import { isImageModelId } from "@okouai/api-contracts/contracts/image-models";
import { isImageModelRestrictedForPlan } from "@okouai/api-contracts/contracts/image-model-price-tiers";
import {
  DEFAULT_IMAGE_MODEL,
  type ImageModel,
} from "@okouai/core/image-model-catalog";
import { computed, type Computed } from "ccstate";
import type { AgentRunContextSignals } from "../agent-run-context.signals";
import type { ExecutionMemberMetadata } from "../execution-member-metadata.service";
import type { LaunchFramework } from "../launch-framework";
import type { RunPrompt } from "../run-prompt-and-skills";
import type { PickedThreadInputEvent } from "./types";

const ANTIGRAVITY_RUNTIME_OVERRIDES_PROMPT =
  "# Antigravity Runtime Overrides\nNever deliver via <appDataDir>/brain/, ArtifactMetadata, /artifact, file:// or desktop controls. Use active integration's `upload-file` or publish before reporting success.";

export const RESTRICTED_EXPLICIT_CONTENT_PROMPT = [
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

const BUILT_IN_IMAGE_MODEL_PROMPT =
  "# Built-in image model\nFixed: printenv OKOU_RUN_IMAGE_MODEL. Connector models are independent.";

export function runtimeInstructions(
  framework: LaunchFramework | "pi",
  images: boolean,
) {
  return {
    builtInImageModel: images ? BUILT_IN_IMAGE_MODEL_PROMPT : "",
    antigravityRuntimeOverrides:
      framework === "antigravity" ? ANTIGRAVITY_RUNTIME_OVERRIDES_PROMPT : "",
    restrictedExplicitContent: RESTRICTED_EXPLICIT_CONTENT_PROMPT,
  };
}

export function createRuntimePrompt(
  memberMetadata$: Computed<Promise<ExecutionMemberMetadata>>,
  resources: {
    readonly disabledPaidTools$: Computed<Promise<readonly string[]>>;
    readonly framework$: Computed<Promise<LaunchFramework | "pi">>;
  },
  workspace: Pick<AgentRunContextSignals, "plan$">,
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
    return readImageModelContext(event.userMessage);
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
        systemPromptVariables: runtimeInstructions(
          framework,
          selectedImageModel !== null,
        ),
        userPromptVariables: {},
      },
    };
  });
}
