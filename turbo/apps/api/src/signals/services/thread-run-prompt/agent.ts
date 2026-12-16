import { AGENT_EXECUTION_TIMEOUT_SECONDS } from "@okouai/api-contracts/contracts/runners";
import type { FeatureSwitchContext } from "@okouai/core/feature-switch";
import { FREE_PRESENTATION_SLIDE_LIMIT } from "@okouai/core/presentation-generation-instructions";
import type { AgentRunContextSignals } from "../agent-run-context.signals";
import { hasSpendableCredits } from "../execution-credit-balance.service";
import { computed, type Computed } from "ccstate";
import {
  OKOU_IDENTITY_PROMPT,
  personalScopePrompt,
} from "../personal-scope-prompt";
import {
  type AgentToolsPromptInputs,
  buildAgentToolsPrompt,
  buildAgentToolsPromptInputs,
} from "../agent-tools-prompt.service";
import type { LaunchFramework } from "../launch-framework";
import type { RunPrompt } from "../run-prompt-and-skills";
import type { PickedThreadInputEvent } from "./types";

function buildExecutionTimeLimitPrompt(): string {
  const executionHours = AGENT_EXECUTION_TIMEOUT_SECONDS / (60 * 60);
  return `Run limit: ${executionHours} hours. Files survive compaction. Deliver accessible files or links, never sandbox paths.`;
}

export function agentInstructions(
  tools: AgentToolsPromptInputs,
  framework: LaunchFramework | "pi",
  limited: boolean,
  contextType: PickedThreadInputEvent["contextType"],
) {
  return {
    agentIdentity: OKOU_IDENTITY_PROMPT,
    executionLimit: buildExecutionTimeLimitPrompt(),
    tools: [
      buildAgentToolsPrompt(tools),
      tools.markdownHtmlPreviewEnabled &&
        (contextType === "web" || contextType === "agent_run") &&
        "Use tables for values, Mermaid for flows, html-preview for charts, artifacts for interaction. See okou run context.",
      personalScopePrompt(framework),
      limited &&
        `Free: above ${FREE_PRESENTATION_SLIDE_LIMIT} slides stop before planning. Offer ${FREE_PRESENTATION_SLIDE_LIMIT} and return okou upgrade pro --presentation-limit URL.`,
    ]
      .filter(Boolean)
      .join("\n"),
  };
}

export function createAgentPrompt(
  featureSwitches$: Computed<Promise<FeatureSwitchContext>>,
  disabledPaidTools$: Computed<Promise<readonly string[]>>,
  workspace: Pick<AgentRunContextSignals, "plan$" | "credits$">,
  framework$: Computed<Promise<LaunchFramework | "pi">>,
  contextType$: Computed<Promise<PickedThreadInputEvent["contextType"]>>,
): Computed<Promise<RunPrompt>> {
  return computed(async (get): Promise<RunPrompt> => {
    const [
      featureSwitchContext,
      disabledPaidTools,
      balance,
      plan,
      contextType,
      framework,
    ] = await Promise.all([
      get(featureSwitches$),
      get(disabledPaidTools$),
      get(workspace.credits$),
      get(workspace.plan$),
      get(contextType$),
      get(framework$),
    ]);
    const presentationLimitApplies = plan?.planKey === "limited-free-1";
    return {
      systemPromptVariables: agentInstructions(
        buildAgentToolsPromptInputs({
          featureSwitchContext,
          disabledPaidTools,
          dataRouterEnabled:
            contextType !== "proactive" && hasSpendableCredits(balance),
        }),
        framework,
        presentationLimitApplies,
        contextType,
      ),
      userPromptVariables: {},
    };
  });
}
