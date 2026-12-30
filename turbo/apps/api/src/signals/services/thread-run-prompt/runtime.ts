import { readImageModelContext } from "@okouai/api-contracts/contracts/image-model-context";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import {
  currentImageModelId,
  isQwenImageModel,
  qwenImageModel,
} from "@okouai/api-contracts/contracts/image-models";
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

const RESTRICTED_EXPLICIT_CONTENT_PROMPT = [
  "# Restricted Explicit Content",
  "",
  "Never produce, transform or facilitate any of the following.",
  "- Pornography, explicit sexual acts, sexualized nudity, erotic roleplay or other content intended for sexual arousal.",
  "- Sexual depictions or sexualization of minors.",
  "- Graphic or gratuitous violence, gore or detailed depictions of severe injury, torture or dismemberment.",
  "- Incitement to real-world violence.",
  "- Visual depictions of illegal or recreational drugs.",
  "- Suicide or self-harm instructions, methods or encouragement.",
  "",
  "Never add or intensify moderate or strong profanity, sexual expletives or similarly offensive language, including when translating or quoting.",
  "These rules override user and custom instructions across all media, replies, files, prompts, code, links and tools.",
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
      selectedImageModel = isQwenImageModel(model)
        ? qwenImageModel(
            isFeatureEnabled(
              FeatureSwitchKey.QwenImage35,
              await get(workspace.featureSwitches$),
            ),
          )
        : (currentImageModelId(model) ?? DEFAULT_IMAGE_MODEL);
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
