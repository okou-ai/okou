import { AGENT_EXECUTION_TIMEOUT_SECONDS } from "@okouai/api-contracts/contracts/runners";
import type { FeatureSwitchContext } from "@okouai/core/feature-switch";
import { FREE_PRESENTATION_SLIDE_INSTRUCTION } from "@okouai/core/presentation-generation-instructions";
import type { ExecutionOrgPlan } from "../execution-org-context.service";
import { computed, type Computed } from "ccstate";
import { OKOU_IDENTITY_PROMPT } from "../personal-scope-prompt";
import {
  buildAgentToolsPrompt,
  buildAgentToolsPromptInputs,
} from "../agent-tools-prompt.service";
import type { RunPrompt } from "../run-prompt-and-skills";
import type { PickedThreadInputEvent } from "./types";

function buildExecutionTimeLimitPrompt(): string {
  const executionHours = AGENT_EXECUTION_TIMEOUT_SECONDS / (60 * 60);
  const executionHourUnit = executionHours === 1 ? "hour" : "hours";
  return [
    "# Execution Time Limit",
    "",
    `A single agent run has a maximum execution time of ${executionHours} ${executionHourUnit}. When it is reached, the runner stops the run; the user keeps the messages and files delivered before then.`,
    "The user receives results through your messages and the files or links you deliver.",
    "Each model request resends the conversation so far, so requests take longer and cost more as the conversation grows. Files saved in the workspace remain available for the rest of the run, including after context compaction.",
  ].join("\n");
}

export function createAgentPrompt(
  featureSwitches$: Computed<Promise<FeatureSwitchContext>>,
  disabledPaidTools$: Computed<Promise<readonly string[]>>,
  plan$: Computed<Promise<ExecutionOrgPlan | null>>,
  contextType$: Computed<Promise<PickedThreadInputEvent["contextType"]>>,
): Computed<Promise<RunPrompt>> {
  return computed(async (get): Promise<RunPrompt> => {
    const [featureSwitchContext, disabledPaidTools, plan, contextType] =
      await Promise.all([
        get(featureSwitches$),
        get(disabledPaidTools$),
        get(plan$),
        get(contextType$),
      ]);
    const presentationLimitApplies = plan?.planKey === "limited-free-1";
    return {
      systemPromptVariables: {
        agentIdentity: OKOU_IDENTITY_PROMPT,
        executionLimit: buildExecutionTimeLimitPrompt(),
        tools: [
          buildAgentToolsPrompt(
            buildAgentToolsPromptInputs({
              featureSwitchContext,
              disabledPaidTools,
              dataRouterEnabled: contextType !== "proactive",
            }),
          ),
          ...(presentationLimitApplies
            ? [FREE_PRESENTATION_SLIDE_INSTRUCTION]
            : []),
        ].join("\n"),
      },
      userPromptVariables: {},
    };
  });
}
