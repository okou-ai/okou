import { formatIntegrationChatMessage$ } from "./integration-run-errors.service";
import { createHash } from "node:crypto";
import { sendPreparedWechatText$ } from "./wechat-message-send.service";
import {
  requireWechatSendAccess$,
  type WechatSendAccess,
} from "./wechat-access.service";
import { recordWechatDeliveryPhase } from "./wechat-delivery-timing.service";
import { monotonicNow, nowDate } from "../../lib/time";
import { command } from "ccstate";
import { logger } from "../../lib/log";
import { and, eq } from "drizzle-orm";
import { object, string, uuid } from "zod";
import { agentRunCallbacks } from "@okouai/db/runtime/agent-run-callback";
import { settle } from "../utils";
import {
  chatWechatContext,
  wechatConnections,
  wechatChatThreadRoutes,
} from "@okouai/db/schema/wechat";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { writeDb$ } from "../external/db";
import {
  canonicalChatEventDeliveryContent,
  canonicalChatEventError,
  canonicalChatEventRunFailureId,
} from "./canonical-chat-event-read.service";
import { chatEventTypeIn } from "./chat-event-type.service";
import {
  wechatDeliveryTargetSchema,
  type WechatDeliveryTarget,
} from "./wechat-chat-callback-payload";
interface WechatReplyRequest {
  readonly chatEventId: string;
  readonly chatThreadId: string;
  readonly orgId: string;
  readonly userId: string;
  readonly target: WechatDeliveryTarget;
  readonly content?: string;
}

const log = logger("api:wechat:delivery");

const formatWechatReply$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly runId: string | null;
      readonly chatEventId: string;
      readonly runFailureId?: string | null;
      readonly content: string;
      readonly error: string | null;
    },
    signal: AbortSignal,
  ) => {
    return await set(formatIntegrationChatMessage$, args, signal);
  },
);

export const sendWechatChatReply$ = command(
  async ({ set }, args: WechatReplyRequest, signal: AbortSignal) => {
    const prepareStartedAt = monotonicNow();
    const owner = {
      orgId: args.orgId,
      userId: args.userId,
      channelId: args.target.connectionId,
      generation: args.target.generation,
      contextId: args.target.contextId,
    };
    const initialAccess = await set(requireWechatSendAccess$, owner, signal);
    if (initialAccess.kind === "denied") {
      return;
    }
    const db = set(writeDb$);
    const [reply] = await db
      .select({
        content: canonicalChatEventDeliveryContent(),
        error: canonicalChatEventError(),
        runFailureId: canonicalChatEventRunFailureId(),
        runId: chatEvents.runId,
      })
      .from(wechatConnections)
      .innerJoin(
        wechatChatThreadRoutes,
        and(
          eq(wechatChatThreadRoutes.connectionId, wechatConnections.id),
          eq(wechatChatThreadRoutes.chatThreadId, args.chatThreadId),
        ),
      )
      .innerJoin(
        chatThreads,
        eq(chatThreads.id, wechatChatThreadRoutes.chatThreadId),
      )
      .innerJoin(
        chatEvents,
        and(
          eq(chatEvents.id, args.chatEventId),
          eq(chatEvents.chatThreadId, chatThreads.id),
          chatEventTypeIn([
            "output.message",
            "output.error",
            "run.failed",
            "run.cancelled",
          ]),
        ),
      )
      .innerJoin(
        chatWechatContext,
        and(
          eq(chatWechatContext.connectionId, wechatConnections.id),
          eq(chatWechatContext.generation, wechatConnections.generation),
          eq(chatWechatContext.senderId, wechatConnections.senderId),
          eq(chatWechatContext.chatThreadId, args.chatThreadId),
        ),
      )
      .where(
        and(
          eq(wechatConnections.id, args.target.connectionId),
          eq(wechatConnections.generation, args.target.generation),
          eq(wechatConnections.senderId, args.target.senderId),
          eq(wechatConnections.orgId, args.orgId),
          eq(wechatConnections.userId, args.userId),
          eq(wechatConnections.status, "active"),
          eq(chatThreads.userId, args.userId),
          eq(chatThreads.orgId, args.orgId),
          eq(chatWechatContext.id, args.target.contextId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!reply?.content) {
      return;
    }
    let content = args.content;
    if (content === undefined) {
      content = await set(
        formatWechatReply$,
        {
          ...owner,
          ...reply,
          content: reply.content,
          chatEventId: args.chatEventId,
        },
        signal,
      );
    }

    recordWechatDeliveryPhase({
      phase: "reply_prepare",
      inputEventId: args.target.contextId,
      chatThreadId: args.chatThreadId,
      operationId: args.chatEventId,
      runId: reply.runId ?? undefined,
      durationMs: monotonicNow() - prepareStartedAt,
      success: true,
    });
    return await set(
      sendWechatReplyChunks$,
      { ...args, content, runId: reply.runId },
      initialAccess,
      signal,
    );
  },
);

const sendWechatReplyChunks$ = command(
  async (
    { set },
    args: WechatReplyRequest & {
      readonly content: string;
      readonly runId: string | null;
    },
    initialAccess: WechatSendAccess & { readonly kind: "allowed" },
    signal: AbortSignal,
  ) => {
    const points = Array.from(args.content);
    const requestHash = createHash("sha256").update(args.content).digest("hex");
    const owner = {
      orgId: args.orgId,
      userId: args.userId,
      channelId: args.target.connectionId,
      generation: args.target.generation,
      contextId: args.target.contextId,
    };
    for (let offset = 0; offset < points.length; offset += 2000) {
      // A prior provider request is an authorization boundary for the next chunk.
      const access =
        offset === 0
          ? initialAccess
          : await set(requireWechatSendAccess$, owner, signal);
      if (access.kind === "denied") {
        throw new Error(access.response.body.error.message);
      }
      const result = await set(
        sendPreparedWechatText$,
        access,
        {
          operationId: args.chatEventId,
          runId: args.runId,
          index: offset / 2000,
          text: points.slice(offset, offset + 2000).join(""),
          requestHash,
        },
        signal,
      );
      if (result.kind === "denied") {
        // A recorded ambiguous send is terminal. Recovery must not resend it
        // or continue with later chunks after a gap in the reply.
        if (result.response.body.error.code === "WECHAT_DELIVERY_UNKNOWN") {
          return "unknown" as const;
        }
        throw new Error(result.response.body.error.message);
      }
    }
  },
);

const wechatReplyRequestSchema = object({
  content: string().optional(),
  chatEventId: uuid(),
  chatThreadId: uuid(),
  orgId: string(),
  userId: string(),
  target: wechatDeliveryTargetSchema,
});

/** Claim and send once. Failures are logged and never retried. */
export const dispatchWechatChatDelivery$ = command(
  async ({ set }, callbackId: string, signal: AbortSignal): Promise<void> => {
    const db = set(writeDb$);
    const [callback] = await db
      .update(agentRunCallbacks)
      .set({ attempts: 1, lastAttemptAt: nowDate() })
      .where(
        and(
          eq(agentRunCallbacks.id, callbackId),
          eq(agentRunCallbacks.internalKind, "wechat:chat"),
          eq(agentRunCallbacks.status, "pending"),
          eq(agentRunCallbacks.attempts, 0),
        ),
      )
      .returning({ payload: agentRunCallbacks.payload });
    signal.throwIfAborted();
    if (!callback) {
      return;
    }

    // Confirmed chunks are read from their receipts; unknown chunks are final.
    const delivery = await settle(
      set(
        sendWechatChatReply$,
        wechatReplyRequestSchema.parse(callback.payload),
        signal,
      ),
      signal,
    );
    const owned = and(
      eq(agentRunCallbacks.id, callbackId),
      eq(agentRunCallbacks.status, "pending"),
    );
    if (!delivery.ok) {
      const message =
        delivery.error instanceof Error
          ? delivery.error.message
          : "WeChat reply delivery failed";
      await db
        .update(agentRunCallbacks)
        .set({ status: "failed", lastError: message.slice(0, 4000) })
        .where(owned);
      signal.throwIfAborted();
      log.error("WeChat reply delivery failed", {
        callbackId,
        error: delivery.error,
      });
      return;
    }
    await db
      .update(agentRunCallbacks)
      .set(
        delivery.value === "unknown"
          ? { status: "failed", lastError: "WECHAT_DELIVERY_UNKNOWN" }
          : { status: "delivered", deliveredAt: nowDate(), lastError: null },
      )
      .where(owned);
    signal.throwIfAborted();
  },
);
