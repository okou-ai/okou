import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import type { AgentRunContextSignals } from "./agent-run-context.signals";
import { computed, type Computed } from "ccstate";
import {
  resolveGenerationTemplatesGuidance,
  usesManagedImageInstructions,
} from "../../lib/generation-template-prompt";
import { projectUserMessage } from "./chat-user-message.service";
import type { PickedThreadInputEvent } from "./thread-run-prompt/types";

export function createRunTemplates(
  event$: Computed<Promise<PickedThreadInputEvent | null>>,
  disabledPaidTools$: Computed<Promise<readonly string[]>>,
  featureSwitches$: AgentRunContextSignals["featureSwitches$"],
) {
  return computed(async (get) => {
    const event = await get(event$);
    if (event && !event.userMessage) {
      throw new Error("Queued input event is missing userMessage");
    }
    const templates = event?.userMessage
      ? projectUserMessage(event.userMessage).templates
      : [];
    const includeManagedImageInstructions =
      usesManagedImageInstructions(templates) &&
      !(await get(disabledPaidTools$)).includes("image-generation");
    const guidance = resolveGenerationTemplatesGuidance(templates, {
      includeManagedImageInstructions,
      workflowAsSkills: isFeatureEnabled(
        FeatureSwitchKey.WorkflowAsSkills,
        await get(featureSwitches$),
      ),
    });
    if (guidance.status === "invalid") {
      return {
        error: { code: "BAD_REQUEST" as const, message: guidance.message },
      };
    }
    return {
      selections: templates,
      systemPromptVariables: {},
      userPromptVariables: { generationTemplatePrompt: guidance.render() },
    };
  });
}
