import { waitUntil } from "../context/wait-until";
import { command } from "ccstate";
import { eq } from "drizzle-orm";
import { chatFeishuContext } from "@okouai/db/schema/chat-feishu-context";
import { writeDb$ } from "../external/db";
import { getOfficialTelegramBotConfig } from "../external/telegram-official";
import { sendChatAction } from "../external/telegram-client";
import { logger } from "../../lib/log";
import { settle } from "../utils";
import { reconcileCanonicalSlackThreadStatus$ } from "./canonical-slack-thread-status.service";
import { createSlackQueuedDelivery } from "./slack-queued-launch-context.service";
import { createTeamsQueuedDelivery } from "./teams-queued-launch-context.service";
import { sendTeamsRunStartIndicator } from "./teams-thinking-indicator.service";
import { createTelegramQueuedDelivery } from "./telegram-queued-launch-context.service";
import { createAgentPhoneQueuedDelivery } from "./agentphone-queued-launch-context.service";
import { loadWechatQueuedDelivery$ } from "./wechat-context.service";
import { reconcileWechatThreadTyping$ } from "./wechat-thread-typing.service";
import { sendAgentPhoneRunTyping } from "./agentphone-run-typing.service";
import { createFeishuRecoveryContext } from "./feishu-queued-launch-context.service";
import { addFeishuThinkingReaction$ } from "./feishu-thinking-indicator.service";
import {
  pickEnqueuedChatThread$,
  notifyRunningChatRunOfPendingInput$,
} from "./chat-thread-queue-drain.service";
import { publishCommittedChannelChatThread$ } from "./integration-chat-queue.service";
import {
  integrationModelRecoveryIdentity$,
  type RecoveryActor,
} from "./integration-model-recovery-access.service";
import {
  loadIntegrationModelChoices$,
  saveIntegrationModelChoice$,
  type SaveIntegrationModelChoiceArgs,
} from "./integration-model-recovery.service";
import type { IntegrationRecoveryInput } from "./integration-recovery-input.service";

const L = logger("IntegrationRecoveryContinuation");

const showRecoveryIndicator$ = command(
  async (
    { get, set },
    input: IntegrationRecoveryInput,
    signal: AbortSignal,
  ): Promise<void> => {
    signal.throwIfAborted();
    switch (input.contextType) {
      case "teams": {
        const activity = await get(createTeamsQueuedDelivery(input));
        signal.throwIfAborted();
        if (activity) {
          await sendTeamsRunStartIndicator({ activity }, signal);
        }
        break;
      }
      case "slack": {
        const target = await get(createSlackQueuedDelivery(input));
        signal.throwIfAborted();
        if (target) {
          await set(
            reconcileCanonicalSlackThreadStatus$,
            { ...target, chatThreadId: input.chatThreadId },
            signal,
          );
        }
        break;
      }
      case "feishu": {
        const context = await get(createFeishuRecoveryContext(input));
        signal.throwIfAborted();
        if (context) {
          const reactionId = await set(
            addFeishuThinkingReaction$,
            context,
            signal,
          );
          if (reactionId) {
            await set(writeDb$)
              .update(chatFeishuContext)
              .set({ reactionId })
              .where(eq(chatFeishuContext.id, input.eventId));
            signal.throwIfAborted();
          }
        }
        break;
      }
      case "telegram": {
        const target = await get(createTelegramQueuedDelivery(input));
        signal.throwIfAborted();
        const botToken = getOfficialTelegramBotConfig().botToken;
        if (target && botToken) {
          await sendChatAction(botToken, target.chatId);
          signal.throwIfAborted();
        }
        break;
      }
      case "agentphone": {
        const target = await get(createAgentPhoneQueuedDelivery(input));
        signal.throwIfAborted();
        if (
          target?.conversationId &&
          (target.channel === "imessage" || target.channel === "whatsapp")
        ) {
          await sendAgentPhoneRunTyping(
            { conversationId: target.conversationId, phase: "admission" },
            signal,
          );
        }
        break;
      }
      case "wechat": {
        const target = await set(loadWechatQueuedDelivery$, input, signal);
        signal.throwIfAborted();
        if (target) {
          await set(
            reconcileWechatThreadTyping$,
            { chatThreadId: input.chatThreadId, target },
            signal,
          );
        }
        break;
      }
      // Discord starts its existing typing lifecycle at Run launch.
      // Email and SMS/MMS do not have an ingress typing indicator.
    }
  },
);

/** The normal queue owns admission, native session continuity and source delivery. */
export const continueIntegrationRecovery$ = command(
  async (
    { set },
    input: IntegrationRecoveryInput,
    signal: AbortSignal,
  ): Promise<void> => {
    const indicator = await settle(
      set(showRecoveryIndicator$, input, signal),
      signal,
    );
    if (!indicator.ok) {
      L.warn("Could not show recovery indicator", {
        eventId: input.eventId,
        error: indicator.error,
      });
    }
    await set(
      publishCommittedChannelChatThread$,
      { ...input, authorizedScope: input },
      signal,
    );
    await set(pickEnqueuedChatThread$, input, signal);
    await set(notifyRunningChatRunOfPendingInput$, input.chatThreadId, signal);
  },
);

export const loadIntegrationModelRecoveryChoices$ = command(
  async ({ set }, actor: RecoveryActor, signal: AbortSignal) => {
    const identity = await set(
      integrationModelRecoveryIdentity$,
      actor,
      signal,
    );
    return identity
      ? await set(loadIntegrationModelChoices$, identity, signal)
      : null;
  },
);

export const saveAndContinueIntegrationModelChoice$ = command(
  async (
    { set },
    args: SaveIntegrationModelChoiceArgs,
    signal: AbortSignal,
  ): Promise<string> => {
    const saved = await set(saveIntegrationModelChoice$, args, signal);
    if (saved.input) {
      waitUntil(
        "continue_integration_recovery",
        set(continueIntegrationRecovery$, saved.input, signal),
      );
    }
    return saved.message;
  },
);
