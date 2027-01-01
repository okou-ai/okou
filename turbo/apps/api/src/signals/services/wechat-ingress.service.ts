import { wakeThreadInput$ } from "./runner-input.service";
import { writeDb$ } from "../external/db";
import { reconcileWechatThreadTyping$ } from "./wechat-thread-typing.service";
import { pickEnqueuedChatThread$ } from "./chat-thread-queue-drain.service";
import {
  sendWechatQueueWaitNotice$,
  sendWechatInputFailureNotice$,
} from "./wechat-notice.service";
import { wechatAttachments } from "../external/wechat-media";
import { MAX_WECHAT_FILE_SIZE_BYTES } from "@okouai/api-contracts/contracts/integrations-wechat-files";
import {
  integrationInputMessageFiles,
  type IntegrationInputFile,
  materializeIntegrationInputAssets$,
} from "./integration-input-assets.service";
import { isWechatOwnerMessage, wechatEventId } from "./wechat-message-identity";
import { queuedChatThreads } from "@okouai/db/schema/queued-chat-thread";
import { randomUUID } from "node:crypto";
import { command } from "ccstate";
import { and, eq, sql } from "drizzle-orm";
import { object, uuid } from "zod";
import {
  wechatConnections,
  wechatChatThreadRoutes,
  chatWechatContext,
  wechatMessages,
} from "@okouai/db/schema/wechat";
import { requestIO } from "../context/request-io";
import type { WechatMessage } from "@okouai/api-contracts/contracts/wechat-protocol";
import { monotonicNow, nowDate } from "../../lib/time";
import { recordWechatDeliveryPhase } from "./wechat-delivery-timing.service";
import { parseRawRows } from "../../lib/db-raw-rows";
import {
  integrationChatThreadValues,
  loadIntegrationThreadDefaults$,
  integrationRouteAndThreadCreationSql,
} from "./integration-chat-thread-publication";
import {
  integrationModelReplacementSql,
  publishCommittedChannelChatThread$,
} from "./integration-chat-queue.service";
import { resolveEnqueuedChatInputModel$ } from "./chat-input-model.service";
import {
  createUserMessageDocument,
  projectUserMessage,
} from "./chat-user-message.service";
import { prepareChatEvent } from "./chat-event.service";
import { canonicalChatEventAppendCtes } from "./chat-event-append.service";
import { encryptStoredSecretValue } from "./crypto.utils";

type Connection = typeof wechatConnections.$inferSelect;

export class WechatIngressError extends Error {
  constructor(
    readonly reason: "default_agent_unavailable" | "attachment_unavailable",
    readonly retryable: boolean,
  ) {
    super(`WeChat input unavailable: ${reason}`);
    this.name = "WechatIngressError";
  }
}

function activeBinding(connection: Connection) {
  return and(
    eq(wechatConnections.id, connection.id),
    eq(wechatConnections.generation, connection.generation),
    eq(wechatConnections.status, "active"),
  );
}

const readActiveWechatRoute$ = command(
  async ({ set }, connection: Connection, signal: AbortSignal) => {
    const [row] = await set(writeDb$)
      .select({ chatThreadId: wechatChatThreadRoutes.chatThreadId })
      .from(wechatConnections)
      .leftJoin(
        wechatChatThreadRoutes,
        eq(wechatChatThreadRoutes.connectionId, wechatConnections.id),
      )
      .where(activeBinding(connection))
      .limit(1);
    signal.throwIfAborted();
    return row;
  },
);

const ensureThread$ = command(
  async (
    { set },
    connection: Connection,
    message: WechatMessage,
    signal: AbortSignal,
  ) => {
    const existing = await set(readActiveWechatRoute$, connection, signal);
    if (!existing) {
      return;
    }
    if (existing.chatThreadId) {
      return existing.chatThreadId;
    }
    const db = set(writeDb$);
    const owner = { orgId: connection.orgId, userId: connection.userId };
    const defaults = await set(loadIntegrationThreadDefaults$, owner, signal);
    signal.throwIfAborted();
    if (!defaults) {
      await set(
        sendWechatInputFailureNotice$,
        { connection, message, failure: "model_unavailable" },
        signal,
      );
      signal.throwIfAborted();
      return;
    }
    const thread = integrationChatThreadValues(
      { ...owner, currentTime: nowDate() },
      randomUUID(),
      defaults,
    );
    const routeInsert = db
      .insert(wechatChatThreadRoutes)
      .select(
        db
          .select({
            id: sql`gen_random_uuid()`
              .mapWith(wechatChatThreadRoutes.id)
              .as("id"),
            connectionId: wechatConnections.id,
            chatThreadId: sql`${thread.id}::uuid`
              .mapWith(wechatChatThreadRoutes.chatThreadId)
              .as("chat_thread_id"),
            createdAt: sql`now()`
              .mapWith(wechatChatThreadRoutes.createdAt)
              .as("created_at"),
          })
          .from(wechatConnections)
          .where(activeBinding(connection)),
      )
      .onConflictDoNothing({ target: wechatChatThreadRoutes.connectionId })
      .returning({ chatThreadId: wechatChatThreadRoutes.chatThreadId });
    const [inserted] = parseRawRows(
      object({ chatThreadId: uuid() }),
      await db.execute(
        integrationRouteAndThreadCreationSql({
          orgId: connection.orgId,
          thread,
          routeCteName: "wechat_route",
          threadCteName: "wechat_thread",
          routeInsertSql: routeInsert.getSQL(),
          resultSql: sql`SELECT chat_thread_id AS "chatThreadId" FROM wechat_route WHERE EXISTS(SELECT 1 FROM inserted)`,
        }),
      ),
    );
    signal.throwIfAborted();
    if (inserted) {
      return inserted.chatThreadId;
    }
    const winner = await set(readActiveWechatRoute$, connection, signal);
    if (!winner) {
      return;
    }
    if (!winner.chatThreadId) {
      throw new Error("WeChat route publication did not succeed");
    }
    return winner.chatThreadId;
  },
);
function wechatMessagePrompt(message: WechatMessage) {
  const text = (message.item_list ?? [])
    .filter((item) => {
      return item.type === 1 || item.type === 3;
    })
    .map((item) => {
      return item.text_item?.text ?? item.voice_item?.text ?? "";
    })
    .join("\n");
  const attachments = wechatAttachments(message.item_list ?? []);
  const unsupported = (message.item_list ?? []).some((item, index) => {
    return (
      item.type !== 1 &&
      !item.voice_item?.text &&
      !attachments.some((file) => {
        return file.id === String(index);
      })
    );
  });
  return [
    text,
    ...(unsupported
      ? [
          "[The sender included an attachment. This item could not be retrieved; explain that it was not read and ask the sender to resend it as a supported file or text.]",
        ]
      : []),
  ]
    .join("\n")
    .trim();
}
function quotedWechatText(message: WechatMessage) {
  return (
    (message.item_list ?? [])
      .map((item) => {
        return (
          item.ref_msg?.message_item?.text_item?.text ??
          item.ref_msg?.title ??
          ""
        );
      })
      .filter(Boolean)
      .join("\n")
      .slice(0, 12_000) || null
  );
}
const materializeWechatUserMessage$ = command(
  async (
    { set },
    args: {
      readonly connection: Connection;
      readonly message: WechatMessage;
      readonly chatThreadId: string;
      readonly eventId: string;
      readonly text: string;
    },
    signal: AbortSignal,
  ) => {
    const { connection, message } = args;
    const files: IntegrationInputFile[] = wechatAttachments(
      message.item_list ?? [],
    ).map((attachment) => {
      const item = message.item_list?.[Number(attachment.id)];
      if (!item) {
        throw new Error("WeChat attachment has no provider item");
      }
      return {
        sourceId: attachment.id,
        filename: attachment.filename,
        size: attachment.size ?? undefined,
        maxBytes: MAX_WECHAT_FILE_SIZE_BYTES,
        provenance: {
          provider: "wechat",
          installationId: connection.id,
          messageId: message.message_id,
          externalFileId: `${args.eventId}:${attachment.id}`,
        },
        resource: { provider: "wechat", item },
      };
    });
    const assets = await set(
      materializeIntegrationInputAssets$,
      {
        userId: connection.userId,
        orgId: connection.orgId,
        chatThreadId: args.chatThreadId,
        files,
      },
      signal,
    );
    signal.throwIfAborted();
    if (
      assets.some(({ asset }) => {
        return asset.error?.retryable;
      })
    ) {
      // Keep the durable provider batch until a transient import can be retried.
      throw new WechatIngressError("attachment_unavailable", true);
    }
    return createUserMessageDocument({
      text: args.text,
      files: integrationInputMessageFiles(assets),
      nonContentPart: { type: "source", kind: "wechat" },
    });
  },
);

async function wechatMessageMaterial(
  connection: Connection,
  message: WechatMessage,
  contextToken: string,
) {
  const attachments = wechatAttachments(message.item_list ?? []);
  return {
    context: {
      connectionId: connection.id,
      generation: connection.generation,
      senderId: connection.senderId,
      botId: connection.botId,
      messageId: message.message_id,
      contextTokenCiphertext: await encryptStoredSecretValue(contextToken),
      quotedText: quotedWechatText(message),
    },
    attachments,
    mediaCiphertext: attachments.length
      ? await encryptStoredSecretValue(JSON.stringify(message.item_list))
      : null,
  };
}

export const receiveWechatMessage$ = command(
  async (
    { set },
    args: { readonly connection: Connection; readonly message: WechatMessage },
    signal: AbortSignal,
  ) => {
    const { connection, message } = args;
    // Only the verified scanner's direct messages can become an Okou input.
    // A provider can redeliver an old long-poll batch after reconnection. Only
    // messages demonstrably created after consent belong to this new binding.
    if (
      connection.status !== "active" ||
      !isWechatOwnerMessage(connection, message) ||
      (connection.resumedAt !== null &&
        (message.create_time_ms === undefined ||
          message.create_time_ms <= connection.resumedAt.getTime()))
    ) {
      return;
    }
    const id = wechatEventId(
      connection.id,
      connection.generation,
      message.message_id,
    );
    const receivedAt = nowDate().toISOString();
    const receivedStartedAt = monotonicNow();
    const { context, attachments, mediaCiphertext } =
      await wechatMessageMaterial(connection, message, message.context_token);
    signal.throwIfAborted();
    const text = wechatMessagePrompt(message);
    if (!text && attachments.length === 0) {
      return;
    }
    const threadId = await set(ensureThread$, connection, message, signal);
    if (!threadId) {
      return;
    }
    const userMessage = await set(
      materializeWechatUserMessage$,
      { connection, message, chatThreadId: threadId, eventId: id, text },
      signal,
    );
    signal.throwIfAborted();
    const prompt = projectUserMessage(userMessage).agentPrompt;

    const model = await set(
      resolveEnqueuedChatInputModel$,
      { threadId, orgId: connection.orgId, userId: connection.userId },
      signal,
    );

    const currentTime = nowDate();
    const prepared = prepareChatEvent({
      id,
      chatThreadId: threadId,
      eventType: "input.prompt",
      runId: null,
      modelSelection: model.modelSelection,
      userMessage,
      wechatContext: context,
      createdAt: currentTime,
    });
    const db = set(writeDb$);
    // Context, receipt (the deterministic canonical event ID), and queue commit
    // together. Replays do not enqueue again; a concurrent disconnect fails closed.
    const contextInsert = sql`INSERT INTO chat_wechat_context
      (id,chat_thread_id,connection_id,generation,sender_id,bot_id,message_id,context_token_ciphertext,quoted_text,created_at)
      SELECT ${id}::uuid,${threadId}::uuid,id,generation,sender_id,bot_id,${message.message_id},${context.contextTokenCiphertext},${context.quotedText},${sql.param(currentTime, chatWechatContext.createdAt)}
      FROM ${wechatConnections} WHERE ${activeBinding(connection)}
      ON CONFLICT DO NOTHING RETURNING id`;
    // Queue compare-and-delete uses JS Dates; preserve millisecond precision.
    const inserted = parseRawRows(
      object({ id: uuid() }),
      await db.execute(sql`WITH context_insert AS (${contextInsert}), ${canonicalChatEventAppendCtes([prepared.row], "id", sql`EXISTS(SELECT 1 FROM ${wechatConnections} WHERE ${activeBinding(connection)}) AND EXISTS(SELECT 1 FROM context_insert)`)}
 , ${integrationModelReplacementSql(model.threadModelReplacement, currentTime)}, archived AS (
 INSERT INTO wechat_messages(id,connection_id,generation,provider_message_id,direction,status,content,quoted_text,attachments,media_ciphertext,created_at)
 SELECT ${id}::uuid,${connection.id}::uuid,${connection.generation}::uuid,${message.message_id},'inbound','received',${prompt},${context.quotedText},${sql.param(attachments, wechatMessages.attachments)},${mediaCiphertext},${sql.param(currentTime, wechatMessages.createdAt)} FROM inserted
 ON CONFLICT DO NOTHING RETURNING id
 ), enqueued AS (
 INSERT INTO queued_chat_threads (chat_thread_id,org_id,queued_at)
 SELECT ${threadId}::uuid,${connection.orgId},${sql.param(currentTime, queuedChatThreads.queuedAt)} FROM inserted
 WHERE EXISTS(SELECT 1 FROM archived) AND (SELECT count(*) FROM model_events)>=0
 ON CONFLICT(chat_thread_id) DO UPDATE SET queued_at=greatest(EXCLUDED.queued_at,queued_chat_threads.queued_at+interval '1 millisecond') RETURNING chat_thread_id)
 SELECT id FROM inserted WHERE EXISTS(SELECT 1 FROM enqueued)`),
    );
    signal.throwIfAborted();
    if (inserted.length > 0) {
      const owner = { orgId: connection.orgId, userId: connection.userId };
      recordWechatDeliveryPhase({
        phase: "message_received",
        inputEventId: id,
        chatThreadId: threadId,
        timestamp: receivedAt,
        durationMs: monotonicNow() - receivedStartedAt,
        success: true,
      });
      requestIO().hint(
        set(
          reconcileWechatThreadTyping$,
          {
            chatThreadId: threadId,
            target: {
              connectionId: connection.id,
              generation: connection.generation,
              senderId: connection.senderId,
              messageId: message.message_id,
              contextId: id,
            },
          },
          new AbortController().signal,
        ),
      );
      await set(
        publishCommittedChannelChatThread$,
        {
          ...owner,
          chatThreadId: threadId,
          createdAt: currentTime,
          eventId: id,
          authorizedScope: owner,
        },
        signal,
      );
    }

    await set(wakeThreadInput$, threadId, signal);

    await set(
      pickEnqueuedChatThread$,
      { orgId: connection.orgId, chatThreadId: threadId },
      signal,
    );
    signal.throwIfAborted();
    // A replay can resume an interrupted pick without repeating the notice.
    if (inserted.length > 0) {
      const input = { ...args, chatThreadId: threadId, eventId: id };
      await set(sendWechatQueueWaitNotice$, input, signal);
    }
  },
);
