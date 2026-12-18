import type { ChatInputModelSelection } from "@okouai/api-contracts/contracts/chat-input-model";
import { formatReasoningEffort } from "@okouai/api-contracts/contracts/model-reasoning-effort";
import { isAutoSelectedModel } from "@okouai/core/auto-run-model";
import { feishuAccountOwnerCondition } from "./feishu-account-owner";
import { integrationModelRecoveryForDelivery$ } from "./integration-model-recovery.service";
import { feishuChatThreadRoutes } from "@okouai/db/schema/feishu-chat-thread-route";
import { feishuOrgConnections } from "@okouai/db/schema/feishu-org-connection";
import { feishuOrgInstallations } from "@okouai/db/schema/feishu-org-installation";
import { command } from "ccstate";
import { and, countDistinct, eq, isNotNull, isNull } from "drizzle-orm";
import { buildFeishuAgentResponseMessage } from "../../lib/feishu-message-card";
import { escapeMarkdownFooterLabel } from "../../lib/integration-message-footer";
import { logger } from "../../lib/log";
import {
  deliverFeishuMessage$,
  feishuReactionRemovalUrl,
  loadFeishuInstallationContext$,
  parseFeishuReactionRemovalResponse,
  readFeishuResponseJson,
  type FeishuOutboundMessage,
} from "../external/feishu-client";
import { db$ } from "../external/db";
import type { FeishuDeliveryTarget } from "./feishu-chat-callback-payload";
import {
  loadAdmissionFailureEvent$,
  loadChannelChatDeliveryRunAndEvent$,
  prepareChannelChatDeliveryContent$,
  replyToFooter,
  runChannelChatDeliveryDispatch,
} from "./channel-chat-delivery.service";
import {
  catalogShortName,
  loadModelCatalog$,
  type ModelCatalog,
} from "./model-catalog.service";

const L = logger("InternalCallbacksFeishuChat");

const loadFeishuBinding$ = command(
  async (
    { get },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly chatThreadId: string;
      readonly target: FeishuDeliveryTarget;
      readonly requireConnectorId?: boolean;
    },
    signal: AbortSignal,
  ) => {
    const [binding] = await get(db$)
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
    signal.throwIfAborted();
    return binding;
  },
);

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
    { set },
    args: {
      readonly chatThreadId: string;
      readonly userId: string;
      readonly orgId: string;
      readonly target: FeishuDeliveryTarget;
      readonly chatEventId: string;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const event = await set(loadAdmissionFailureEvent$, args, signal);
    const binding = event ? await set(loadFeishuBinding$, args, signal) : null;
    if (!event || !binding) {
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

function formatFeishuRunModelLabel(
  catalog: ModelCatalog,
  selection: ChatInputModelSelection,
): string | undefined {
  if (isAutoSelectedModel(selection.selectedModel)) {
    return undefined;
  }
  const parts = [catalogShortName(catalog, selection.selectedModel)];
  if (selection.reasoningEffort) {
    parts.push(formatReasoningEffort(selection.reasoningEffort));
  }
  if (selection.codexServiceTier === "fast") {
    parts.push("Fast");
  } else if (selection.codexServiceTier === "ultrafast") {
    parts.push("Ultrafast");
  }
  return parts.join(" ");
}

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
    const {
      run,
      runModelSelection,
      messageContent,
      messageError,
      runFailureId,
    } = await set(
      loadChannelChatDeliveryRunAndEvent$,
      {
        channelLabel: "Feishu",
        contextType: "feishu",
        runId: args.runId,
        chatEventId: args.chatEventId,
      },
      signal,
    );
    const binding = await set(
      loadFeishuBinding$,
      { ...run, target: args.target, requireConnectorId: true },
      signal,
    );
    if (!binding) {
      return "skipped_revoked";
    }

    const needsModelCatalog =
      runModelSelection !== null &&
      !isAutoSelectedModel(runModelSelection.selectedModel);
    const [[mentionerRow], catalog] = await Promise.all([
      get(db$)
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
        ),
      needsModelCatalog
        ? set(loadModelCatalog$, signal)
        : Promise.resolve(null),
    ]);
    signal.throwIfAborted();
    const replyTo = replyToFooter(
      args.target.replyInThread && (mentionerRow?.count ?? 0) > 1
        ? `<at id=${binding.feishuOpenId}></at>`
        : undefined,
    );
    const rawModelLabel =
      runModelSelection && catalog
        ? formatFeishuRunModelLabel(catalog, runModelSelection)
        : undefined;
    const modelLabel = rawModelLabel
      ? escapeMarkdownFooterLabel(rawModelLabel)
      : undefined;
    const footerText =
      [replyTo, modelLabel].filter(Boolean).join(" · ") || undefined;
    const { content, modelRecoveryEventId } = await set(
      prepareChannelChatDeliveryContent$,
      {
        ...run,
        chatEventId: args.chatEventId,
        content: messageContent,
        error: messageError,
        runFailureId,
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
          modelRecoveryEventId,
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
