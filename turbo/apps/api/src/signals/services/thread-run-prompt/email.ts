import { computed, type Computed } from "ccstate";
import type { RunPrompt } from "../run-prompt-and-skills";
import type { FeatureSwitchContext } from "@okouai/core/feature-switch";
import type { createEmailThreadContext } from "../email-queued-launch-context.service";
import { buildEmailPrompt, emailHeaders } from "../email-prompt";

export function createEmailThreadPrompt(
  context$: ReturnType<typeof createEmailThreadContext>,
  featureSwitches$: Computed<Promise<FeatureSwitchContext>>,
): Computed<Promise<RunPrompt | null>> {
  return computed(async (get) => {
    const context = await get(context$);
    if (!context) {
      return null;
    }
    return {
      userPromptVariables: {
        channelHistory: emailHeaders(context),
        message: context.messageText,
      },
      systemPromptVariables: {
        integrationContext: buildEmailPrompt(
          context,
          await get(featureSwitches$),
        ),
        channelUserIdentity: `Email sender: ${context.emailAddress}`,
      },
    };
  });
}
