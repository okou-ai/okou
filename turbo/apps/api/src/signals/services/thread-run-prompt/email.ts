import { workspaceMcpOnly } from "../google-workspace-access";
import { computed, type Computed } from "ccstate";
import type { RunPrompt } from "../run-prompt-and-skills";
import type { FeatureSwitchContext } from "@okouai/core/feature-switch";
import type { createEmailThreadContext } from "../email-queued-launch-context.service";
import { buildEmailPrompt, emailHeaders } from "../email-prompt";
import { resolveIntegrationNotePrompt } from "../integration-note-prompt.service";

export function createEmailThreadPrompt(
  context$: ReturnType<typeof createEmailThreadContext>,
  featureSwitches$: Computed<Promise<FeatureSwitchContext>>,
): Computed<Promise<RunPrompt | null>> {
  return computed(async (get) => {
    const context = await get(context$);
    if (!context) {
      return null;
    }
    const featureSwitchContext = await get(featureSwitches$);
    return {
      userPromptVariables: {
        channelHistory: emailHeaders(context),
        message: context.messageText,
      },
      systemPromptVariables: {
        integrationContext: buildEmailPrompt(
          context,
          resolveIntegrationNotePrompt({
            triggerSource: "email",
            featureSwitchContext,
          }),
          context.mailboxes,
          "",
          {
            includeHeaders: false,
            mcpOnly: workspaceMcpOnly(featureSwitchContext),
          },
        ),
        channelUserIdentity: `Email sender: ${context.emailAddress}`,
      },
    };
  });
}
