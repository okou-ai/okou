import { db$ } from "../external/db";
import { formatIntegrationChatMessage$ } from "./integration-run-errors.service";
import { sendPendingAgentPhoneContactCard$ } from "./agentphone-contact-card.service";
import type { RunFailureReasonToken } from "@okouai/api-contracts/contracts/run-failure-reasons";
import { agentphoneChatThreadRoutes } from "@okouai/db/schema/agentphone-chat-thread-route";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { command } from "ccstate";
import { and, eq } from "drizzle-orm";
import { logger } from "../../lib/log";
import {
  sendAgentPhoneMessage$,
  type AgentPhoneSentMessage,
} from "../external/agentphone-client";
import {
  sendWhatsappTextWithTaskFallback$,
  type WhatsappCompletedTask,
  loadWhatsappCompletedTask$,
} from "./whatsapp-task-notification.service";
import { isClerkResourceNotFound, clerk$ } from "../external/clerk";
import { settle, tapError } from "../utils";
import type { AgentPhoneDeliveryTarget } from "./agentphone-chat-callback-payload";
import {
  agentPhoneReplyDestination,
  agentPhoneRouteLinkColumn,
  agentPhoneReplyChunks,
  agentPhoneUserLinksForChannel,
  markdownToImessagePlain,
  type AgentPhoneMessageVisibilityRecipient,
  recordAgentPhoneGroupReplyRoute$,
  resolveAgentPhoneConversationVisibilityRecipients$,
  storeOutboundAgentPhoneMessage$,
} from "./agentphone-shared.service";
import {
  canonicalChatEventContent,
  canonicalChatEventError,
} from "./canonical-chat-event-read.service";
import {
  admissionFailureEventCondition,
  loadChannelChatDeliveryRunAndEvent$,
  runChannelChatDeliveryDispatch,
} from "./channel-chat-delivery.service";

const L = logger("InternalCallbacksAgentPhoneChat");

const AGENTPHONE_ACCOUNT_SWITCH_GUIDANCE =
  "Or switch to a different Okou account or workspace: send /switch.";

const formatAgentPhoneMessageContent$ = command(
  async (
    { get, set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly isGroup: boolean;
      readonly content: string;
      readonly error: string | null;
      readonly chatEventId: string;
      readonly runFailureId: string | null;
      readonly failureReason: RunFailureReasonToken | null;
    },
    signal: AbortSignal,
  ): Promise<string> => {
    const content = await set(formatIntegrationChatMessage$, args, signal);
    const insufficientCredits =
      args.runFailureId !== null
        ? args.failureReason === "insufficient_credits"
        : args.error === "insufficient_credits";
    // Workspace identity and account-management instructions belong in a DM.
    if (args.isGroup || !insufficientCredits) {
      return markdownToImessagePlain(content);
    }

    const workspace = await settle(
      get(clerk$).organizations.getOrganization(
        { organizationId: args.orgId },
        undefined,
        signal,
      ),
      signal,
    );
    signal.throwIfAborted();
    if (!workspace.ok) {
      if (!isClerkResourceNotFound(workspace.error)) {
        throw workspace.error;
      }
      return [
        "The workspace connected to this phone is no longer available.",
        AGENTPHONE_ACCOUNT_SWITCH_GUIDANCE,
      ].join("\n\n");
    }

    return [
      `Your phone is connected to workspace "${workspace.value.name}".`,
      markdownToImessagePlain(content),
      AGENTPHONE_ACCOUNT_SWITCH_GUIDANCE,
    ].join("\n\n");
  },
);

const loadAgentPhoneRouteBinding$ = command(
  async (
    { get },
    args: {
      readonly target: AgentPhoneDeliveryTarget;
      readonly userId: string;
      readonly orgId: string;
      readonly chatThreadId: string;
    },
    signal: AbortSignal,
  ): Promise<{ readonly userLinkId: string } | undefined> => {
    const links = agentPhoneUserLinksForChannel(args.target.channel);
    const [route] = await get(db$)
      .select({ userLinkId: links.id })
      .from(agentphoneChatThreadRoutes)
      .innerJoin(
        links,
        eq(links.id, agentPhoneRouteLinkColumn(args.target.channel)),
      )
      .where(
        and(
          eq(
            agentPhoneRouteLinkColumn(args.target.channel),
            args.target.userLinkId,
          ),
          eq(
            agentphoneChatThreadRoutes.rootMessageId,
            args.target.rootMessageId,
          ),
          eq(agentphoneChatThreadRoutes.chatThreadId, args.chatThreadId),
          eq(links.userId, args.userId),
          eq(links.orgId, args.orgId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return route;
  },
);

function outboundAgentPhoneDeliveryValues(args: {
  readonly target: AgentPhoneDeliveryTarget;
  readonly message: AgentPhoneSentMessage;
  readonly visibilityRecipients: readonly AgentPhoneMessageVisibilityRecipient[];
  readonly body: string;
}) {
  return {
    agentphoneMessageId: args.message.id,
    conversationId: args.target.conversationId,
    groupId: args.target.isGroup ? args.target.groupId : null,
    agentphoneAgentId: args.target.agentphoneAgentId,
    userLinkId: args.target.userLinkId,
    phoneHandle: args.target.phoneHandle,
    fromNumber: args.target.isGroup
      ? args.target.toNumber
      : (args.message.fromNumber ?? args.target.toNumber),
    toNumber: args.message.toNumber,
    body: args.body,
    channel: args.target.isGroup
      ? args.target.channel
      : (args.message.channel ?? args.target.channel),
    userChannel: args.target.channel,
    visibilityRecipients: args.visibilityRecipients,
  };
}

const sendAndRecordAgentPhoneReply$ = command(
  async (
    { set },
    args: {
      readonly target: AgentPhoneDeliveryTarget;
      readonly body: string;
      readonly chatThreadId: string;
      readonly completedTask?: WhatsappCompletedTask;
    },
    signal: AbortSignal,
  ): Promise<"delivered"> => {
    const toNumber = agentPhoneReplyDestination({
      isGroup: args.target.isGroup,
      groupId: args.target.groupId,
      phoneHandle: args.target.phoneHandle,
    });
    if (args.target.isGroup && !args.target.conversationId) {
      throw new Error("AgentPhone group reply is missing a conversation id");
    }
    const visibilityRecipients = args.target.isGroup
      ? await set(
          resolveAgentPhoneConversationVisibilityRecipients$,
          args.target.conversationId!,
          signal,
        )
      : [];
    signal.throwIfAborted();

    const messages: { message: AgentPhoneSentMessage; body: string }[] = [];
    for (const body of agentPhoneReplyChunks(args.body, args.target.channel)) {
      const part =
        args.target.channel === "whatsapp"
          ? await set(
              sendWhatsappTextWithTaskFallback$,
              {
                agentphoneAgentId: args.target.agentphoneAgentId,
                toNumber,
                replyToMessageId: args.target.messageId,
                body,
                completedTask:
                  messages.length === 0 ? args.completedTask : undefined,
              },
              signal,
            )
          : {
              message: await set(
                sendAgentPhoneMessage$,
                {
                  agentphoneAgentId: args.target.agentphoneAgentId,
                  toNumber,
                  ...(args.target.channel === "imessage"
                    ? { replyToMessageId: args.target.messageId }
                    : {}),
                  body,
                },
                signal,
              ),
              body,
              template: undefined,
            };
      const { message } = part;
      // Preserve each accepted part before attempting the next one; failures do
      // not erase earlier receipts or trigger an automatic resend.
      if (args.target.channel === "imessage" && args.target.isGroup) {
        await set(recordAgentPhoneGroupReplyRoute$, {
          userLinkId: args.target.userLinkId,
          conversationId: args.target.conversationId!,
          messageId: message.id,
          chatThreadId: args.chatThreadId,
          rootMessageId: args.target.rootMessageId,
        });
      }
      if (args.target.channel === "whatsapp") {
        await set(
          storeOutboundAgentPhoneMessage$,
          outboundAgentPhoneDeliveryValues({
            target: args.target,
            message,
            visibilityRecipients,
            body: part.body,
          }),
        );
      }
      messages.push({ message, body: part.body });
      signal.throwIfAborted();
      if (part.template) {
        break;
      }
    }
    if (args.target.channel !== "whatsapp") {
      // Durable recording of completed provider effects, not another send.
      for (const part of messages) {
        await set(
          storeOutboundAgentPhoneMessage$,
          outboundAgentPhoneDeliveryValues({
            target: args.target,
            message: part.message,
            visibilityRecipients,
            body: part.body,
          }),
        );
      }
    }
    return "delivered";
  },
);

const deliverAgentPhoneChatReply$ = command(
  async (
    { set },
    args: {
      readonly runId: string;
      readonly chatEventId: string;
      readonly target: AgentPhoneDeliveryTarget;
      readonly status: "completed" | "failed";
    },
    signal: AbortSignal,
  ): Promise<"delivered" | "skipped_revoked"> => {
    const { run, messageContent, messageError, runFailureId, failureReason } =
      await set(
        loadChannelChatDeliveryRunAndEvent$,
        {
          channelLabel: "AgentPhone",
          contextType: "agentphone",
          runId: args.runId,
          chatEventId: args.chatEventId,
        },
        signal,
      );
    const binding = await set(
      loadAgentPhoneRouteBinding$,
      { ...run, target: args.target },
      signal,
    );
    if (!binding) {
      return "skipped_revoked";
    }
    const body = await set(
      formatAgentPhoneMessageContent$,
      {
        orgId: run.orgId,
        userId: run.userId,
        isGroup: args.target.isGroup,
        content: messageContent,
        error: messageError,
        runFailureId,
        failureReason,
        chatEventId: args.chatEventId,
      },
      signal,
    );
    signal.throwIfAborted();
    const completedTask =
      args.target.channel === "whatsapp" &&
      !args.target.isGroup &&
      args.status === "completed" &&
      !messageError
        ? await set(
            loadWhatsappCompletedTask$,
            {
              runId: args.runId,
              userId: run.userId,
              orgId: run.orgId,
              chatThreadId: run.chatThreadId,
            },
            signal,
          )
        : undefined;
    return await set(
      sendAndRecordAgentPhoneReply$,
      {
        target: args.target,
        body,
        chatThreadId: run.chatThreadId,
        completedTask,
      },
      signal,
    );
  },
);

export const dispatchAgentPhoneChatDeliveryOnce$ = command(
  async (
    { set },
    args: {
      readonly runId: string;
      readonly chatEventId: string;
      readonly target: AgentPhoneDeliveryTarget;
      readonly status: "completed" | "failed";
    },
    signal: AbortSignal,
  ): Promise<void> => {
    signal.throwIfAborted();
    const outcome = await runChannelChatDeliveryDispatch(
      {
        actionType: "agentphone_chat_delivery",
        channelName: "AgentPhone",
        runId: args.runId,
        chatEventId: args.chatEventId,
        log: L,
      },
      set(deliverAgentPhoneChatReply$, args, signal),
      signal,
    );
    if (
      args.status === "completed" &&
      outcome === "delivered" &&
      args.target.channel !== "whatsapp"
    ) {
      await tapError(
        set(
          sendPendingAgentPhoneContactCard$,
          { ...args.target, chatEventId: args.chatEventId },
          signal,
        ),
        (error) => {
          L.warn("AgentPhone contact card follow-up failed", { error });
        },
      );
    }
  },
);

export const deliverAgentPhoneChatAdmissionFailure$ = command(
  async (
    { get, set },
    args: {
      readonly chatThreadId: string;
      readonly userId: string;
      readonly orgId: string;
      readonly target: AgentPhoneDeliveryTarget;
      readonly chatEventId: string;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const [event] = await get(db$)
      .select({
        content: canonicalChatEventContent(),
        error: canonicalChatEventError(),
      })
      .from(chatEvents)
      .where(admissionFailureEventCondition(args))
      .limit(1);
    signal.throwIfAborted();
    if (!event?.content) {
      return;
    }

    const binding = await set(loadAgentPhoneRouteBinding$, args, signal);
    if (!binding) {
      return;
    }

    const body = await set(
      formatAgentPhoneMessageContent$,
      {
        orgId: args.orgId,
        userId: args.userId,
        isGroup: args.target.isGroup,
        content: event.content,
        error: event.error,
        runFailureId: null,
        failureReason: null,
        chatEventId: args.chatEventId,
      },
      signal,
    );
    signal.throwIfAborted();
    await set(
      sendAndRecordAgentPhoneReply$,
      {
        target: args.target,
        body,
        chatThreadId: args.chatThreadId,
      },
      signal,
    );
  },
);
