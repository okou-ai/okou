import { workspaceMcpOnly } from "../google-workspace-access";
import { buildReflectionInstruction } from "../proactive-reflection";
import { proactiveInstructions } from "../proactive-run-context.service";
import { MORNING_BRIEF_WITHOUT_SUGGESTIONS_INSTRUCTION } from "../proactive-task-instructions";
import { mergeRunPrompt, renderRunPrompts } from "../run-prompt-and-skills";
import { createEmailThreadPrompt } from "./email";
import { createSuggestionsPrompt } from "./suggestions";
import { createWechatThreadPrompt } from "./wechat";
import type { ImageModel } from "@okouai/core/image-model-catalog";
import { computed, type Computed } from "ccstate";
import { performance } from "node:perf_hooks";
import type { AgentRunContextSignals } from "../agent-run-context.signals";
import {
  launchFrameworkForProviderType,
  type LaunchFramework,
} from "../launch-framework";
import type { ThreadContext } from "../thread-context.signals";
import { createAgentPrompt } from "./agent";
import { createAgentPhoneThreadPrompt } from "./agentphone";
import { createAutomationThreadPrompt } from "./automation";
import { createComputerUsePrompt } from "./computer-use";
import { createDiscordThreadPrompt } from "./discord";
import { createFeishuThreadPrompt } from "./feishu";
import { createRotatedPrompt } from "./rotated";
import { createRuntimePrompt } from "./runtime";
import { createSlackThreadPrompt } from "./slack";
import { createTeamsThreadPrompt } from "./teams";
import { createTelegramThreadPrompt } from "./telegram";
import type { PickedThreadInputEvent } from "./types";
import { createUserPrompt } from "./user";
import { createWebThreadPrompt } from "./web";
import { now } from "../../../lib/time";

export interface PreparedRunPrompt {
  readonly runContext: string;
  readonly appendedSystemPrompt: string;
  readonly userPrompt: string;
  readonly estimatePrompt: string;
  readonly incompleteRequests: readonly string[];
  readonly userTimezone: string | undefined;
  readonly selectedImageModel: ImageModel | null;
}

export class RunPromptError extends Error {
  constructor(
    readonly code: string,
    message: string,
  ) {
    super(message);
    this.name = "RunPromptError";
  }
}

function unavailablePromptContext(
  contextType?: PickedThreadInputEvent["contextType"],
) {
  return new RunPromptError(
    contextType === "discord" ? "DISCORD_ACCESS_REVOKED" : "CONFLICT",
    contextType === "discord"
      ? "This Discord conversation is no longer available."
      : "This conversation is no longer available.",
  );
}

function createIntegrationPrompts(
  pickedEvent$: Computed<Promise<PickedThreadInputEvent | null>>,
  featureSwitches$: AgentRunContextSignals["featureSwitches$"],
  framework$: Computed<Promise<LaunchFramework | "pi">>,
  threadContext: ThreadContext,
  actor: { readonly orgId: string; readonly userId: string },
) {
  const webPrompt$ = createWebThreadPrompt(
    pickedEvent$,
    featureSwitches$,
    framework$,
    threadContext.projectContext$,
    actor,
  );
  return {
    proactive: computed(async (get) => {
      const source = await get(threadContext.proactiveInput$);
      if (!source) {
        return null;
      }
      const suggestionsDisabledBrief =
        source.task === "morning-brief" && !source.suggestionsEnabled;
      const instruction = suggestionsDisabledBrief
        ? MORNING_BRIEF_WITHOUT_SUGGESTIONS_INSTRUCTION
        : proactiveInstructions[source.task];
      const permission = suggestionsDisabledBrief
        ? "\nSuggestions are disabled for this Morning Brief. Skip all Suggestions maintenance."
        : "";
      return {
        userPromptVariables: {
          message: [
            instruction,
            source.includeReflection ? buildReflectionInstruction(source) : "",
            `Scheduled occurrence (UTC): ${source.scheduledAt.toISOString()}`,
            permission,
          ]
            .filter(Boolean)
            .join("\n\n"),
        },
        systemPromptVariables: {},
      };
    }),
    web: webPrompt$,
    agent_run: webPrompt$,
    slack: createSlackThreadPrompt(
      pickedEvent$,
      threadContext.slackContext$,
      featureSwitches$,
    ),
    feishu: createFeishuThreadPrompt(
      pickedEvent$,
      threadContext.feishuContext$,
      featureSwitches$,
    ),
    teams: createTeamsThreadPrompt(
      pickedEvent$,
      threadContext.teamsContext$,
      featureSwitches$,
    ),
    telegram: createTelegramThreadPrompt(
      pickedEvent$,
      threadContext.telegramContext$,
      featureSwitches$,
    ),
    email: createEmailThreadPrompt(
      threadContext.emailContext$,
      featureSwitches$,
      threadContext.emailMailboxConnections$,
    ),
    agentphone: createAgentPhoneThreadPrompt(
      pickedEvent$,
      threadContext.agentPhoneContext$,
      featureSwitches$,
    ),
    wechat: createWechatThreadPrompt(threadContext.wechatContext$),
    discord: createDiscordThreadPrompt(
      pickedEvent$,
      threadContext.discordContext$,
      featureSwitches$,
    ),
    automation: createAutomationThreadPrompt(
      threadContext.automationSnapshot$,
      threadContext.automationPayload$,
    ),
  };
}

function createSharedPromptSources(
  bootstrap: AgentRunContextSignals,
  pickedEvent$: Computed<Promise<PickedThreadInputEvent | null>>,
  threadContext: ThreadContext,
) {
  const featureSwitches$ = computed((get) => {
    return get(bootstrap.featureSwitches$);
  });
  const disabledPaidTools$ = computed((get) => {
    return get(bootstrap.disabledPaidTools$);
  });
  const framework$ = createLaunchFramework(threadContext.modelRoute$);
  const contextType$ = computed(async (get) => {
    const event = await get(pickedEvent$);
    if (!event?.contextType) {
      throw unavailablePromptContext();
    }
    return event.contextType;
  });
  const templates$ = computed(async (get) => {
    const type = await get(contextType$);
    if (type === "automation" || type === "proactive") {
      return null;
    }
    const templates = await get(threadContext.templates$);
    if (templates.error) {
      throw new RunPromptError(templates.error.code, templates.error.message);
    }
    return templates;
  });
  return {
    featureSwitches$,
    disabledPaidTools$,
    framework$,
    contextType$,
    templates$,
  };
}

/** Build prompt guidance and the remaining startup packages. */
export function createPromptAndPackageSignals(
  bootstrap: AgentRunContextSignals,
  pickedEvent$: Computed<Promise<PickedThreadInputEvent | null>>,
  threadContext: ThreadContext,
) {
  const memberMetadata$ = computed((get) => {
    return get(bootstrap.memberMetadata$);
  });
  const shared = createSharedPromptSources(
    bootstrap,
    pickedEvent$,
    threadContext,
  );
  const {
    contextType$,
    templates$,
    featureSwitches$,
    disabledPaidTools$,
    framework$,
  } = shared;
  const actor = { orgId: bootstrap.orgId, userId: bootstrap.userId };
  const integrationPrompts = createIntegrationPrompts(
    pickedEvent$,
    featureSwitches$,
    framework$,
    threadContext,
    actor,
  );
  const agentPrompt$ = createAgentPrompt(
    featureSwitches$,
    disabledPaidTools$,
    bootstrap,
    contextType$,
  );
  const suggestionsPrompt$ = createSuggestionsPrompt(
    bootstrap,
    pickedEvent$,
    threadContext,
  );
  const userPrompt$ = createUserPrompt(memberMetadata$);
  const deviceUsePrompt$ = createComputerUsePrompt(
    pickedEvent$,
    featureSwitches$,
  );
  const rotatedPrompt$ = createRotatedPrompt(threadContext.incompleteContext$);
  const runtimePrompt$ = createRuntimePrompt(
    memberMetadata$,
    shared,
    bootstrap,
    pickedEvent$,
  );
  const prompt$ = computed(async (get): Promise<PreparedRunPrompt> => {
    const contextType = await get(contextType$);
    const timing = get(threadContext.dispatchTiming$);
    const joinStartedAt = performance.now();
    const [
      integration,
      continuation,
      templates,
      agent,
      user,
      deviceUse,
      runtime,
      suggestions,
    ] = await Promise.all([
      get(integrationPrompts[contextType]),
      contextType === "automation" || contextType === "proactive"
        ? null
        : get(rotatedPrompt$),
      get(templates$),
      get(agentPrompt$),
      get(userPrompt$),
      get(deviceUsePrompt$),
      get(runtimePrompt$),
      get(suggestionsPrompt$),
    ]);
    timing.recordDuration(
      "api_dispatch_prepare_prompt_dependency_join",
      "nested",
      performance.now() - joinStartedAt,
      now(),
    );
    if (!integration) {
      throw unavailablePromptContext(contextType);
    }
    const renderStartedAt = performance.now();
    const combined = mergeRunPrompt([
      agent,
      integration,
      ...(continuation ? [continuation.prompt] : []),
      ...(templates ? [templates] : []),
      user,
      deviceUse,
      runtime.prompt,
      suggestions,
    ]);
    const prompts = renderRunPrompts(
      combined,
      contextType,
      workspaceMcpOnly(await get(featureSwitches$)),
    );
    timing.recordDuration(
      "api_dispatch_prepare_prompt_render",
      "nested",
      performance.now() - renderStartedAt,
      now(),
    );
    return {
      runContext: prompts.runContext,
      appendedSystemPrompt: prompts.systemPrompt,
      userPrompt: prompts.userPrompt,
      estimatePrompt: combined.userPromptVariables.message ?? "",
      incompleteRequests: continuation?.userRequests ?? [],
      // createUserPrompt already consumed this memoized member observation.
      userTimezone:
        (await get(memberMetadata$)).preferences?.timezone ?? undefined,
      selectedImageModel: runtime.selectedImageModel,
    };
  });
  return {
    prompt$,
    suggestionsPrompt$,
  };
}

function createLaunchFramework(
  modelRoute$: ThreadContext["modelRoute$"],
): Computed<Promise<LaunchFramework | "pi">> {
  return computed(async (get) => {
    const model = await get(modelRoute$);
    if ("status" in model) {
      throw new Error("Runtime prompt requires a valid run model route");
    }
    return model.piModelConfig === undefined
      ? launchFrameworkForProviderType(model.type)
      : "pi";
  });
}
