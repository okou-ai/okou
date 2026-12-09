import { getMemberRoleAndUpdateCache$ } from "./auth.service";
import {
  requireFeishuConversationAccess$,
  FeishuConversationAccessDeniedError,
} from "./feishu-conversation-access.service";
import { feishuAccountOwnerCondition } from "./feishu-account-owner";
import { formatIntegrationChatMessage$ } from "./integration-run-errors.service";
import { integrationModelRecoveryForDelivery$ } from "./integration-model-recovery.service";
import { agentRuns } from "@okouai/db/runtime/agent-run";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { feishuChatThreadRoutes } from "@okouai/db/schema/feishu-chat-thread-route";
import { feishuOrgConnections } from "@okouai/db/schema/feishu-org-connection";
import { feishuOrgInstallations } from "@okouai/db/schema/feishu-org-installation";
import { userFeatureSwitches } from "@okouai/db/schema/user-feature-switches";
import { command } from "ccstate";
import { and, countDistinct, eq, inArray, isNotNull } from "drizzle-orm";
import { buildFeishuAgentResponseMessage } from "../../lib/feishu-message-card";
import { logger } from "../../lib/log";
import {
  FeishuApiError,
  feishuReactionRemovalUrl,
  feishuTokenUpdateValues,
  parseFeishuReactionRemovalResponse,
  readFeishuResponseJson,
  resolveFeishuRequestCredentials$,
  replyWithFeishuMessage$,
  feishuMessagePayload,
  feishuMessageSendBody,
  feishuMessageSendUrl,
  parseFeishuSentMessage,
} from "../external/feishu-client";
import { db$, writeDb$ } from "../external/db";
import { recordSandboxOperation } from "../external/sandbox-op-log";
import { now } from "../../lib/time";
import { settle } from "../utils";
import {
  feishuChatCallbackPayloadSchema,
  type FeishuDeliveryTarget,
} from "./feishu-chat-callback-payload";
import { integrationAgentResponsePresentation } from "./integration-agent-response-presentation.service";
import { chatEventTypeIn } from "./chat-event-type.service";
import {
  canonicalChatEventContent,
  canonicalChatEventDeliveryContent,
  canonicalChatEventError,
  canonicalChatEventRunFailureId,
} from "./canonical-chat-event-read.service";
import {
  feishuInstallationAvailabilityReadPlan,
  feishuInstallationEnabledFromRows,
} from "./feishu-config";

const L = logger("InternalCallbacksFeishuChat");

function recordDelivery(args: {
  readonly runId: string;
  readonly startedAt: number;
  readonly success: boolean;
  readonly outcome: "delivered" | "failed" | "skipped_revoked";
}): void {
  recordSandboxOperation({
    sandboxType: "chat",
    actionType: "feishu_chat_delivery",
    durationMs: Math.max(0, now() - args.startedAt),
    success: args.success,
    runId: args.runId,
    dimensions: { outcome: args.outcome },
  });
}

interface ClaimedFeishuChatDelivery {
  readonly runId: string;
  readonly payload: unknown;
}

const loadFeishuChatDeliveryContext$ = command(
  async (
    { get },
    args: {
      readonly callback: ClaimedFeishuChatDelivery;
    },
    signal: AbortSignal,
  ) => {
    const db = get(db$);
    const payload = feishuChatCallbackPayloadSchema.parse(
      args.callback.payload,
    );
    const [run] = await db
      .select({
        orgId: agentRuns.orgId,
        userId: agentRuns.userId,
        chatThreadId: agentRuns.chatThreadId,
      })
      .from(agentRuns)
      .innerJoin(
        chatThreads,
        and(
          eq(chatThreads.id, agentRuns.chatThreadId),
          eq(chatThreads.userId, agentRuns.userId),
          eq(chatThreads.orgId, agentRuns.orgId),
        ),
      )
      .where(
        and(
          eq(agentRuns.id, args.callback.runId),
          inArray(agentRuns.triggerSource, ["feishu", "lark"]),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!run?.chatThreadId) {
      throw new Error("Feishu chat delivery run context is unavailable");
    }

    const [event] = await db
      .select({
        content: canonicalChatEventDeliveryContent(),
        error: canonicalChatEventError(),
        runFailureId: canonicalChatEventRunFailureId(),
      })
      .from(chatEvents)
      .where(
        and(
          eq(chatEvents.id, payload.chatEventId),
          eq(chatEvents.runId, args.callback.runId),
          eq(chatEvents.chatThreadId, run.chatThreadId),
          chatEventTypeIn([
            "output.message",
            "output.error",
            "run.failed",
            "run.cancelled",
          ]),
          isNotNull(canonicalChatEventDeliveryContent()),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!event?.content) {
      throw new Error("Feishu chat delivery message is unavailable");
    }

    const [binding] = await db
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
          eq(feishuChatThreadRoutes.chatThreadId, run.chatThreadId),
          eq(feishuChatThreadRoutes.chatId, payload.chatId),
          eq(feishuChatThreadRoutes.threadId, payload.threadId),
          eq(feishuChatThreadRoutes.userId, run.userId),
          eq(feishuChatThreadRoutes.connectionId, payload.connectionId),
          eq(feishuOrgConnections.userId, run.userId),
          isNotNull(feishuOrgConnections.connectorId),
          eq(feishuOrgInstallations.id, payload.installationId),
          feishuAccountOwnerCondition(run),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return {
      payload,
      run,
      messageContent: event.content,
      messageError: event.error,
      runFailureId: event.runFailureId,
      binding,
    };
  },
);

const countFeishuMentioners$ = command(
  async (
    { get },
    args: {
      readonly installationId: string;
      readonly chatId: string;
      readonly threadId: string;
    },
  ): Promise<number> => {
    const db = get(db$);
    const [row] = await db
      .select({ count: countDistinct(feishuChatThreadRoutes.connectionId) })
      .from(feishuChatThreadRoutes)
      .innerJoin(
        feishuOrgConnections,
        eq(feishuOrgConnections.id, feishuChatThreadRoutes.connectionId),
      )
      .where(
        and(
          eq(feishuOrgConnections.installationId, args.installationId),
          eq(feishuChatThreadRoutes.chatId, args.chatId),
          eq(feishuChatThreadRoutes.threadId, args.threadId),
        ),
      );
    return row?.count ?? 0;
  },
);

const loadFeishuAdmissionFailureContext$ = command(
  async (
    { get },
    args: {
      readonly chatThreadId: string;
      readonly userId: string;
      readonly orgId: string;
      readonly target: FeishuDeliveryTarget;
      readonly chatEventId: string;
    },
    signal: AbortSignal,
  ): Promise<string> => {
    const db = get(db$);
    const [eventRows, bindingRows] = await Promise.all([
      db
        .select({ content: canonicalChatEventContent() })
        .from(chatEvents)
        .where(
          and(
            eq(chatEvents.id, args.chatEventId),
            eq(chatEvents.chatThreadId, args.chatThreadId),
            chatEventTypeIn(["output.error"]),
            isNotNull(canonicalChatEventContent()),
          ),
        )
        .limit(1),
      db
        .select({ id: feishuOrgInstallations.id })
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
            eq(feishuOrgConnections.installationId, args.target.installationId),
            eq(feishuOrgInstallations.id, args.target.installationId),
            feishuAccountOwnerCondition(args),
          ),
        )
        .limit(1),
    ]);
    signal.throwIfAborted();
    const event = eventRows[0];
    if (!event?.content || !bindingRows[0]) {
      throw new Error(
        "Feishu admission failure delivery context is unavailable",
      );
    }
    return event.content;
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
    const db = set(writeDb$);
    const messageContent = await set(
      loadFeishuAdmissionFailureContext$,
      args,
      signal,
    );
    const recovery = await set(
      integrationModelRecoveryForDelivery$,
      { ...args, eventId: args.chatEventId, admissionFailure: true },
      signal,
    );
    const message = buildFeishuAgentResponseMessage({
      text: messageContent,
      modelRecoveryEventId: recovery?.eventId,
    });
    if (args.target.replyInThread) {
      await set(
        replyWithFeishuMessage$,
        {
          installationId: args.target.installationId,
          messageId: args.target.messageId,
          message,
          replyInThread: true,
          idempotencyKey: args.chatEventId,
        },
        signal,
      );
      return;
    }
    const sendArgs = {
      installationId: args.target.installationId,
      receiveIdType: "chat_id",
      receiveId: args.target.chatId,
      message,
      idempotencyKey: args.chatEventId,
    };
    const sendSignal = signal;
    await (async () => {
      const sendContextArgs = sendArgs;
      const { token, apiOrigin, providerName } = await (async () => {
        const [installation] = await db
          .select()
          .from(feishuOrgInstallations)
          .where(eq(feishuOrgInstallations.id, sendContextArgs.installationId))
          .limit(1);
        sendSignal.throwIfAborted();
        if (!installation) {
          throw new Error("Bot installation not found");
        }
        if (
          !(await (async () => {
            const plan = feishuInstallationAvailabilityReadPlan(installation);
            if (plan.kind === "resolved") {
              return plan.enabled;
            }
            const rows = await db
              .select(plan.columns)
              .from(userFeatureSwitches)
              .where(plan.condition);
            return feishuInstallationEnabledFromRows(plan.scope, rows);
          })())
        ) {
          throw new FeishuApiError("Lark integration is not enabled", 403);
        }
        const credentials = await set(
          resolveFeishuRequestCredentials$,
          installation,
          sendSignal,
        );
        if (credentials.refreshedToken) {
          await db
            .update(feishuOrgInstallations)
            .set(feishuTokenUpdateValues(credentials.refreshedToken))
            .where(
              eq(feishuOrgInstallations.id, sendContextArgs.installationId),
            );
          sendSignal.throwIfAborted();
        }
        return credentials.context;
      })();
      const url = feishuMessageSendUrl(apiOrigin);
      url.searchParams.set("receive_id_type", sendArgs.receiveIdType);
      const response = fetch(url, {
        method: "POST",
        headers: {
          authorization: `Bearer ${token}`,
          "content-type": "application/json; charset=utf-8",
        },
        body: JSON.stringify(
          feishuMessageSendBody(
            sendArgs.receiveId,
            feishuMessagePayload(sendArgs.message),
            sendArgs.idempotencyKey,
          ),
        ),
      });
      return parseFeishuSentMessage(
        await readFeishuResponseJson(response, providerName),
        `${providerName} message send failed`,
        providerName,
      );
    })();
  },
);

const buildFeishuChatReplyMessage$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly eventId: string;
      readonly runFailureId: string | null;
      readonly content: string;
      readonly error: string | null;
      readonly runId: string;
      readonly target: FeishuDeliveryTarget;
      readonly senderOpenId: string;
    },
    signal: AbortSignal,
  ) => {
    const mentionerCount = await set(countFeishuMentioners$, {
      installationId: args.target.installationId,
      chatId: args.target.chatId,
      threadId: args.target.threadId,
    });
    signal.throwIfAborted();
    const presentation = integrationAgentResponsePresentation({
      agentLabel: undefined,
      replyToMention:
        args.target.replyInThread && mentionerCount > 1
          ? `<at id=${args.senderOpenId}></at>`
          : undefined,
    });
    const content = await set(formatIntegrationChatMessage$, args, signal);
    const recovery = await set(
      integrationModelRecoveryForDelivery$,
      args,
      signal,
    );
    return buildFeishuAgentResponseMessage({
      text: content,
      footerText: presentation.footerText,
      modelRecoveryEventId: recovery?.eventId,
    });
  },
);

const authorizeFeishuChatDelivery$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly runId: string;
      readonly binding: { readonly installationOrgId: string } | undefined;
      readonly target: FeishuDeliveryTarget;
    },
    signal: AbortSignal,
  ): Promise<boolean> => {
    if (
      !args.binding ||
      (await set(getMemberRoleAndUpdateCache$, args.orgId, args.userId, signal))
        .kind !== "member"
    ) {
      return false;
    }
    if (args.binding.installationOrgId === args.orgId) {
      return true;
    }
    const access = await settle(
      set(
        requireFeishuConversationAccess$,
        {
          orgId: args.orgId,
          userId: args.userId,
          runId: args.runId,
          installationId: args.target.installationId,
          chat: args.target.chatId,
          messageId: args.target.messageId,
          write: true,
        },
        signal,
      ),
      signal,
    );
    if (access.ok) {
      return true;
    }
    if (access.error instanceof FeishuConversationAccessDeniedError) {
      return false;
    }
    throw access.error;
  },
);

const deliverClaimedFeishuChatCallback$ = command(
  async (
    { set },
    args: {
      readonly callback: ClaimedFeishuChatDelivery;
    },
    signal: AbortSignal,
  ): Promise<"delivered" | "skipped_revoked"> => {
    const db = set(writeDb$);
    const {
      payload,
      run,
      messageContent,
      messageError,
      runFailureId,
      binding,
    } = await set(loadFeishuChatDeliveryContext$, args, signal);
    if (
      !binding ||
      !(await set(
        authorizeFeishuChatDelivery$,
        { ...run, runId: args.callback.runId, binding, target: payload },
        signal,
      ))
    ) {
      return "skipped_revoked";
    }

    const message = await set(
      buildFeishuChatReplyMessage$,
      {
        ...run,
        runId: args.callback.runId,
        eventId: payload.chatEventId,
        content: messageContent,
        error: messageError,
        runFailureId,
        target: payload,
        senderOpenId: binding.feishuOpenId,
      },
      signal,
    );
    if (payload.replyInThread) {
      await set(
        replyWithFeishuMessage$,
        {
          installationId: payload.installationId,
          messageId: payload.messageId,
          message,
          replyInThread: true,
          idempotencyKey: args.callback.runId,
        },
        signal,
      );
    } else {
      const sendArgs = {
        installationId: payload.installationId,
        receiveIdType: "chat_id",
        receiveId: payload.chatId,
        message,
        idempotencyKey: args.callback.runId,
      };
      const { token, apiOrigin, providerName } = await (async () => {
        const [installation] = await db
          .select()
          .from(feishuOrgInstallations)
          .where(eq(feishuOrgInstallations.id, sendArgs.installationId))
          .limit(1);
        signal.throwIfAborted();
        if (!installation) {
          throw new Error("Bot installation not found");
        }
        if (
          !(await (async () => {
            const plan = feishuInstallationAvailabilityReadPlan(installation);
            if (plan.kind === "resolved") {
              return plan.enabled;
            }
            const rows = await db
              .select(plan.columns)
              .from(userFeatureSwitches)
              .where(plan.condition);
            return feishuInstallationEnabledFromRows(plan.scope, rows);
          })())
        ) {
          throw new FeishuApiError("Lark integration is not enabled", 403);
        }
        const credentials = await set(
          resolveFeishuRequestCredentials$,
          installation,
          signal,
        );
        if (credentials.refreshedToken) {
          await db
            .update(feishuOrgInstallations)
            .set(feishuTokenUpdateValues(credentials.refreshedToken))
            .where(eq(feishuOrgInstallations.id, sendArgs.installationId));
          signal.throwIfAborted();
        }
        return credentials.context;
      })();
      signal.throwIfAborted();
      const url = feishuMessageSendUrl(apiOrigin);
      url.searchParams.set("receive_id_type", sendArgs.receiveIdType);
      const response = fetch(url, {
        method: "POST",
        headers: {
          authorization: `Bearer ${token}`,
          "content-type": "application/json; charset=utf-8",
        },
        body: JSON.stringify(
          feishuMessageSendBody(
            sendArgs.receiveId,
            feishuMessagePayload(sendArgs.message),
            sendArgs.idempotencyKey,
          ),
        ),
      });
      parseFeishuSentMessage(
        await readFeishuResponseJson(response, providerName),
        `${providerName} message send failed`,
        providerName,
      );
    }
    return "delivered";
  },
);

export const removeFeishuThinkingReaction$ = command(
  (
    { get, set },
    target: {
      readonly installationId: string;
      readonly messageId: string;
      readonly reactionId: string;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    return (async () => {
      const { token, apiOrigin, providerName } = await (async () => {
        const [installation] = await get(db$)
          .select()
          .from(feishuOrgInstallations)
          .where(eq(feishuOrgInstallations.id, target.installationId))
          .limit(1);
        signal.throwIfAborted();
        if (!installation) {
          throw new Error("Bot installation not found");
        }
        if (
          !(await (async () => {
            const plan = feishuInstallationAvailabilityReadPlan(installation);
            if (plan.kind === "resolved") {
              return plan.enabled;
            }
            const rows = await get(db$)
              .select(plan.columns)
              .from(userFeatureSwitches)
              .where(plan.condition);
            return feishuInstallationEnabledFromRows(plan.scope, rows);
          })())
        ) {
          throw new FeishuApiError("Lark integration is not enabled", 403);
        }
        const credentials = await set(
          resolveFeishuRequestCredentials$,
          installation,
          signal,
        );
        if (credentials.refreshedToken) {
          await set(writeDb$)
            .update(feishuOrgInstallations)
            .set(feishuTokenUpdateValues(credentials.refreshedToken))
            .where(eq(feishuOrgInstallations.id, target.installationId));
          signal.throwIfAborted();
        }
        return credentials.context;
      })();
      const response = fetch(
        feishuReactionRemovalUrl(
          apiOrigin,
          target.messageId,
          target.reactionId,
        ),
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
    })();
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
    const startedAt = now();
    const delivery = await settle(
      set(
        deliverClaimedFeishuChatCallback$,
        {
          callback: {
            runId: args.runId,
            payload: { ...args.target, chatEventId: args.chatEventId },
          },
        },
        signal,
      ),
      signal,
    );
    signal.throwIfAborted();
    if (!delivery.ok) {
      recordDelivery({
        runId: args.runId,
        startedAt,
        success: false,
        outcome: "failed",
      });
      L.warn("Canonical Feishu delivery failed", {
        runId: args.runId,
        chatEventId: args.chatEventId,
        error: delivery.error,
      });
      return;
    }
    recordDelivery({
      runId: args.runId,
      startedAt,
      success: true,
      outcome: delivery.value,
    });
    if (delivery.value === "skipped_revoked") {
      L.debug("Skipped canonical Feishu delivery after binding revocation", {
        runId: args.runId,
        chatEventId: args.chatEventId,
      });
    }
  },
);
