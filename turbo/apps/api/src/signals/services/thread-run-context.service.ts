import type { FeatureSwitchContext } from "@okouai/core/feature-switch";
import { computed, type Computed } from "ccstate";
import {
  createAgentPhoneLaunchContext,
  type AgentPhoneThreadContext,
} from "./agentphone-queued-launch-context.service";
import type { IntegrationLaunchSource } from "./channel-chat-delivery.service";
import {
  createFeishuLaunchContext,
  type FeishuThreadContext,
} from "./feishu-queued-launch-context.service";
import {
  createSlackLaunchContext,
  type SlackThreadContext,
} from "./slack-queued-launch-context.service";
import {
  createTeamsLaunchContext,
  type TeamsThreadContext,
} from "./teams-queued-launch-context.service";
import {
  createTelegramLaunchContext,
  type TelegramThreadContext,
} from "./telegram-queued-launch-context.service";
import type { PickedThreadInputEvent } from "./thread-run-prompt/types";

type PickedThreadInputEventNode = Computed<
  Promise<PickedThreadInputEvent | null>
>;

function createChannelLaunchSource(
  pickedEvent$: PickedThreadInputEventNode,
  orgId: string,
  contextType: "slack" | "feishu" | "teams" | "telegram" | "agentphone",
): Computed<Promise<IntegrationLaunchSource | null>> {
  return computed(async (get) => {
    const pickedEvent = await get(pickedEvent$);
    if (
      pickedEvent?.contextType !== contextType ||
      pickedEvent.contextId === null
    ) {
      return null;
    }
    return {
      eventId: pickedEvent.id,
      chatThreadId: pickedEvent.chatThreadId,
      contextId: pickedEvent.contextId,
      orgId,
      userId: pickedEvent.userId,
    };
  });
}

function createChannelThreadContext<T>(
  pickedEvent$: PickedThreadInputEventNode,
  orgId: string,
  contextType: "slack" | "teams" | "telegram" | "agentphone",
  createContext: (
    source: IntegrationLaunchSource,
  ) => Computed<Promise<T | null>>,
): Computed<Promise<T | null>> {
  const source$ = createChannelLaunchSource(pickedEvent$, orgId, contextType);
  return computed(async (get) => {
    const source = await get(source$);
    return source ? await get(createContext(source)) : null;
  });
}

export function createSlackThreadContext(
  pickedEvent$: PickedThreadInputEventNode,
  orgId: string,
): Computed<Promise<SlackThreadContext>> {
  return createChannelThreadContext(
    pickedEvent$,
    orgId,
    "slack",
    createSlackLaunchContext,
  );
}

export function createFeishuThreadContext(
  pickedEvent$: PickedThreadInputEventNode,
  orgId: string,
  featureSwitches$: Computed<Promise<FeatureSwitchContext>>,
): Computed<Promise<FeishuThreadContext>> {
  const source$ = createChannelLaunchSource(pickedEvent$, orgId, "feishu");
  return createFeishuLaunchContext(source$, featureSwitches$);
}

export function createTeamsThreadContext(
  pickedEvent$: PickedThreadInputEventNode,
  orgId: string,
): Computed<Promise<TeamsThreadContext>> {
  return createChannelThreadContext(
    pickedEvent$,
    orgId,
    "teams",
    createTeamsLaunchContext,
  );
}

export function createTelegramThreadContext(
  pickedEvent$: PickedThreadInputEventNode,
  orgId: string,
): Computed<Promise<TelegramThreadContext>> {
  return createChannelThreadContext(
    pickedEvent$,
    orgId,
    "telegram",
    createTelegramLaunchContext,
  );
}

export function createAgentPhoneThreadContext(
  pickedEvent$: PickedThreadInputEventNode,
  orgId: string,
): Computed<Promise<AgentPhoneThreadContext>> {
  return createChannelThreadContext(
    pickedEvent$,
    orgId,
    "agentphone",
    createAgentPhoneLaunchContext,
  );
}
