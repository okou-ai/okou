import { computed, type Computed } from "ccstate";
import {
  resolveGenerationTemplatesGuidance,
  usesManagedImageInstructions,
} from "../../lib/generation-template-prompt";
import { templateUsageIdentities } from "../../lib/template-usage-identity";
import { projectUserMessage } from "./chat-user-message.service";
import type { PickedThreadInputEvent } from "./thread-run-prompt/types";

export function createRunTemplates(
  event$: Computed<Promise<PickedThreadInputEvent | null>>,
  disabledPaidTools$: Computed<Promise<readonly string[]>>,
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
    });
    if (guidance.status === "invalid") {
      return {
        error: { code: "BAD_REQUEST" as const, message: guidance.message },
      };
    }
    return {
      templateUsageIdentities: templateUsageIdentities(templates),
      systemPromptVariables: {},
      userPromptVariables: { generationTemplatePrompt: guidance.render() },
    };
  });
}
