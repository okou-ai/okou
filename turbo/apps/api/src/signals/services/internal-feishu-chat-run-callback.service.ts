import { feishuAccountOwnerCondition } from "./feishu-account-owner";
import { formatIntegrationChatMessage$ } from "./integration-run-errors.service";
import { integrationModelRecoveryForDelivery$ } from "./integration-model-recovery.service";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { feishuChatThreadRoutes } from "@okouai/db/schema/feishu-chat-thread-route";
import { feishuOrgConnections } from "@okouai/db/schema/feishu-org-connection";
import { feishuOrgInstallations } from "@okouai/db/schema/feishu-org-installation";
import { command } from "ccstate";
import { and, countDistinct, eq, isNotNull, isNull } from "drizzle-orm";
import { buildFeishuAgentResponseMessage } from "../../lib/feishu-message-card";
import { logger } from "../../lib/log";
import {
  deliverFeishuMessage$,
  feishuReactionRemovalUrl,
  loadFeishuInstallationContext$,
  parseFeishuReactionRemovalResponse,
  readFeishuResponseJson,
  type FeishuOutboundMessage,
} from "../external/feishu-client";
import { db$, type ReadonlyDb } from "../external/db";
import type { FeishuDeliveryTarget } from "./feishu-chat-callback-payload";
import { canonicalChatEventContent } from "./canonical-chat-event-read.service";
import {
  admissionFailureEventCondition,
  loadChannelChatDeliveryRunAndEvent$,
  replyToFooter,
  runChannelChatDeliveryDispatch,
} from "./channel-chat-delivery.service";

const L = logger("InternalCallbacksFeishuChat");

function feishuBindingQuery(
  db: ReadonlyDb,
  args: {
    readonly orgId: string;
    readonly userId: string;
    readonly chatThreadId: string;
    readonly target: FeishuDeliveryTarget;
    readonly requireConnectorId?: boolean;
  },
) {
  return db
    .select({
      feishuOpenId: feishuOrgConnections.feishuOpenId,
      installationOrgId: feishuOrgInstallations.orgId,
    })
    .from(feishuChatThreadRoutes)
    .innerJoin(
      feishuOrgConnections,
      eq(feishuOrgConnections.id, feishuChatThreadRoutes.connectionId),
    )
    .innerJoin(
      feishuOrgInstallations,
      eq(feishuOrgInstallations.id, feishuOrgConnections.installationId),
    )
    .where(
      and(
        eq(feishuChatThreadRoutes.chatThreadId, args.chatThreadId),
        eq(feishuChatThreadRoutes.chatId, args.target.chatId),
        eq(feishuChatThreadRoutes.threadId, args.target.threadId),
        eq(feishuChatThreadRoutes.userId, args.userId),
        eq(feishuChatThreadRoutes.connectionId, args.target.connectionId),
        eq(feishuOrgConnections.userId, args.userId),
        ...(args.requireConnectorId
          ? [isNotNull(feishuOrgConnections.connectorId)]
          : []),
        eq(feishuOrgInstallations.id, args.target.installationId),
        isNull(feishuOrgInstallations.removedAt),
        feishuAccountOwnerCondition(args),
      ),
    )
    .limit(1);
}

const sendFeishuChatTargetMessage$ = command(
  async (
    { set },
    args: {
      readonly target: FeishuDeliveryTarget;
      readonly message: FeishuOutboundMessage;
      readonly idempotencyKey: string;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    await set(
      deliverFeishuMessage$,
      args.target.replyInThread
        ? {
            kind: "reply",
            installationId: args.target.installationId,
            messageId: args.target.messageId,
            message: args.message,
            replyInThread: true,
            idempotencyKey: args.idempotencyKey,
          }
        : {
            kind: "send",
            installationId: args.target.installationId,
            receiveIdType: "chat_id",
            receiveId: args.target.chatId,
            message: args.message,
            idempotencyKey: args.idempotencyKey,
          },
      signal,
    );
  },
);

export const deliverFeishuChatAdmissionFailure$ = command(
  async (
    { get, set },
    args: {
      readonly chatThreadId: string;
      readonly userId: string;
      readonly orgId: string;
      readonly target: FeishuDeliveryTarget;
      readonly chatEventId: string;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const db = get(db$);
    const [eventRows, bindingRows] = await Promise.all([
      db
        .select({ content: canonicalChatEventContent() })
        .from(chatEvents)
        .where(admissionFailureEventCondition(args))
        .limit(1),
      feishuBindingQuery(db, args),
    ]);
    signal.throwIfAborted();
    const event = eventRows[0];
    if (!event?.content || !bindingRows[0]) {
      throw new Error(
        "Feishu admission failure delivery context is unavailable",
      );
    }
    const recovery = await set(
      integrationModelRecoveryForDelivery$,
      { ...args, eventId: args.chatEventId, admissionFailure: true },
      signal,
    );
    await set(
      sendFeishuChatTargetMessage$,
      {
        target: args.target,
        message: buildFeishuAgentResponseMessage({
          text: event.content,
          modelRecoveryEventId: recovery?.eventId,
        }),
        idempotencyKey: args.chatEventId,
      },
      signal,
    );
  },
);

const deliverFeishuChatReply$ = command(
  async (
    { get, set },
    args: {
      readonly runId: string;
      readonly chatEventId: string;
      readonly target: FeishuDeliveryTarget;
    },
    signal: AbortSignal,
  ): Promise<"delivered" | "skipped_revoked"> => {
    const db = get(db$);
    const { run, messageContent, messageError, runFailureId } = await set(
      loadChannelChatDeliveryRunAndEvent$,
      {
        channelLabel: "Feishu",
        contextType: "feishu",
        runId: args.runId,
        chatEventId: args.chatEventId,
      },
      signal,
    );
    const [binding] = await feishuBindingQuery(db, {
      ...run,
      target: args.target,
      requireConnectorId: true,
    });
    signal.throwIfAborted();
    if (!binding) {
      return "skipped_revoked";
    }

    const [mentionerRow] = await db
      .select({ count: countDistinct(feishuChatThreadRoutes.connectionId) })
      .from(feishuChatThreadRoutes)
      .innerJoin(
        feishuOrgConnections,
        eq(feishuOrgConnections.id, feishuChatThreadRoutes.connectionId),
      )
      .where(
        and(
          eq(feishuOrgConnections.installationId, args.target.installationId),
          eq(feishuChatThreadRoutes.chatId, args.target.chatId),
          eq(feishuChatThreadRoutes.threadId, args.target.threadId),
        ),
      );
    signal.throwIfAborted();
    const footerText = replyToFooter(
      args.target.replyInThread && (mentionerRow?.count ?? 0) > 1
        ? `<at id=${binding.feishuOpenId}></at>`
        : undefined,
    );
    const content = await set(
      formatIntegrationChatMessage$,
      {
        orgId: run.orgId,
        userId: run.userId,
        content: messageContent,
        error: messageError,
        runFailureId,
      },
      signal,
    );
    const recovery = await set(
      integrationModelRecoveryForDelivery$,
      {
        ...run,
        eventId: args.chatEventId,
        runFailureId,
        error: messageError,
      },
      signal,
    );
    await set(
      sendFeishuChatTargetMessage$,
      {
        target: args.target,
        message: buildFeishuAgentResponseMessage({
          text: content,
          footerText,
          modelRecoveryEventId: recovery?.eventId,
        }),
        idempotencyKey: args.runId,
      },
      signal,
    );
    return "delivered";
  },
);

export const removeFeishuThinkingReaction$ = command(
  async (
    { set },
    target: {
      readonly installationId: string;
      readonly messageId: string;
      readonly reactionId: string;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const { token, apiOrigin, providerName } = await set(
      loadFeishuInstallationContext$,
      { installationId: target.installationId },
      signal,
    );
    const response = fetch(
      feishuReactionRemovalUrl(apiOrigin, target.messageId, target.reactionId),
      {
        method: "DELETE",
        headers: {
          authorization: `Bearer ${token}`,
          "content-type": "application/json; charset=utf-8",
        },
      },
    );
    parseFeishuReactionRemovalResponse(
      await readFeishuResponseJson(response, providerName),
      providerName,
    );
  },
);

export const clearCanonicalFeishuThinkingReaction$ = command(
  async (
    { set },
    target: FeishuDeliveryTarget,
    signal: AbortSignal,
  ): Promise<void> => {
    if (!target.reactionId) {
      return;
    }
    await set(
      removeFeishuThinkingReaction$,
      {
        installationId: target.installationId,
        messageId: target.messageId,
        reactionId: target.reactionId,
      },
      signal,
    );
  },
);

export const dispatchFeishuChatDeliveryOnce$ = command(
  async (
    { set },
    args: {
      readonly runId: string;
      readonly chatEventId: string;
      readonly target: FeishuDeliveryTarget;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    await runChannelChatDeliveryDispatch(
      {
        actionType: "feishu_chat_delivery",
        channelName: "Feishu",
        runId: args.runId,
        chatEventId: args.chatEventId,
        log: L,
        logSkippedRevoked: true,
      },
      set(deliverFeishuChatReply$, args, signal),
      signal,
    );
  },
);
