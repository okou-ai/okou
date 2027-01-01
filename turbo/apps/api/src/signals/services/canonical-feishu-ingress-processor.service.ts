import { UNAVAILABLE_DEFAULT_MODEL_NOTICE } from "./integration-chat-thread-publication";
import { getMemberRoleAndUpdateCache$ } from "./auth.service";
import { addFeishuThinkingReaction$ } from "./feishu-thinking-indicator.service";
import type { FeishuPlatform } from "@okouai/api-contracts/contracts/feishu-platform";
import { feishuChatIngress } from "@okouai/db/schema/feishu-chat-ingress";
import { feishuOrgConnections } from "@okouai/db/schema/feishu-org-connection";
import { feishuOrgInstallations } from "@okouai/db/schema/feishu-org-installation";
import { command } from "ccstate";
import { and, asc, eq, inArray, lt, or } from "drizzle-orm";
import { array, object, string, enum as zEnum } from "zod";
import { buildFeishuNoticeMessage } from "../../lib/feishu-message-card";
import {
  formatFeishuMessageContent,
  type FeishuPromptFile,
} from "../../lib/feishu-message-content";
import { logger } from "../../lib/log";
import { inferMimetype } from "../../lib/mimetype";
import { now, nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import {
  deliverFeishuMessage$,
  FeishuHistoryRejection,
  feishuMessageHistoryUrl,
  type FeishuHistoryMessage,
  loadFeishuInstallationContext$,
  readFeishuIngressHistory,
} from "../external/feishu-client";
import { settle } from "../utils";
import { createChatEventSourcePart } from "./chat-event-annotation.service";
import { createUserMessageDocument } from "./chat-user-message.service";
import {
  ensureFeishuChatThreadRoute$,
  feishuRouteThreadId,
} from "./feishu-chat-ingress.service";
import {
  buildFeishuChatOpenUrl,
  isFeishuInstallationEnabled$,
} from "./feishu-config";
import { feishuOAuthAccountId } from "./feishu-custom-connector.service";
import {
  dispatchConnectedFeishuCommand$,
  formatFeishuConversationHistory,
  feishuMessageReceivedValues,
  feishuMessageReceivedCondition,
  replyToUnconnectedFeishuMessage$,
  type FeishuDispatchConnection,
  type FeishuDispatchInstallation,
  type FeishuInboundMessage,
} from "./feishu-dispatch.service";
import { publishFeishuOrgChanged$ } from "./feishu-realtime.service";
import {
  CANONICAL_INGRESS_STALE_AFTER_MS,
  CANONICAL_INGRESS_SWEEP_LIMIT,
  createEnqueuedChannelChatScheduler,
  drainCanonicalIngressRows,
  resolveAndEnqueueIntegrationChatInput$,
} from "./integration-chat-queue.service";
import {
  canonicalInputFilePrompt,
  integrationInputMessageFiles,
  materializeIntegrationInputAssets$,
  readyIntegrationInputAsset,
  type IntegrationInputAsset,
  type IntegrationInputFile,
} from "./integration-input-assets.service";
import { resolveOptionalChatEnrichment } from "./queued-launch-enrichment.service";

const L = logger("CanonicalFeishuIngressProcessor");
const feishuDispatchL = logger("FeishuDispatch");

const feishuPromptFileSchema = object({
  fileId: string(),
  messageId: string(),
  fileKey: string(),
  type: zEnum(["file", "image"]),
  filename: string(),
});

const feishuInboundMessageSchema = object({
  installationId: string(),
  eventId: string(),
  tenantKey: string(),
  appId: string(),
  messageId: string(),
  chatId: string(),
  chatType: zEnum(["group", "p2p", "topic_group"]),
  rootId: string().nullable(),
  parentId: string().nullable(),
  threadId: string().nullable(),
  openId: string(),
  text: string(),
  promptText: string(),
  files: array(feishuPromptFileSchema),
});

interface CanonicalFeishuInboundMessage extends FeishuInboundMessage {
  readonly platform: FeishuPlatform;
}

function claimableFeishuIngress(currentTime: Date) {
  const staleBefore = new Date(
    currentTime.getTime() - CANONICAL_INGRESS_STALE_AFTER_MS,
  );
  return or(
    inArray(feishuChatIngress.status, ["pending", "failed"]),
    and(
      eq(feishuChatIngress.status, "processing"),
      lt(feishuChatIngress.updatedAt, staleBefore),
    ),
  );
}

const claimIngress$ = command(
  async ({ set }, ingressId: string, currentTime: Date): Promise<boolean> => {
    const db = set(writeDb$);
    const claimed = await db
      .update(feishuChatIngress)
      .set({
        status: "processing",
        lastError: null,
        updatedAt: currentTime,
      })
      .where(
        and(
          eq(feishuChatIngress.id, ingressId),
          claimableFeishuIngress(currentTime),
        ),
      );
    return Boolean(claimed.rowCount);
  },
);

const markIngressProcessed$ = command(
  async ({ set }, ingressId: string): Promise<void> => {
    await set(writeDb$)
      .update(feishuChatIngress)
      .set({ status: "processed", lastError: null, updatedAt: nowDate() })
      .where(
        and(
          eq(feishuChatIngress.id, ingressId),
          eq(feishuChatIngress.status, "processing"),
        ),
      );
  },
);

type ClaimedFeishuIngress = Pick<
  typeof feishuChatIngress.$inferSelect,
  "installationId" | "payload" | "reactionId" | "createdAt"
> &
  Pick<
    typeof feishuOrgInstallations.$inferSelect,
    | "orgId"
    | "ownerUserId"
    | "appId"
    | "platform"
    | "botName"
    | "messageReceivedAt"
  > & {
    ingressId: typeof feishuChatIngress.$inferSelect.id;
  };

function parseMatchingMessage(
  ingress: ClaimedFeishuIngress,
): CanonicalFeishuInboundMessage {
  const message = feishuInboundMessageSchema.parse(
    JSON.parse(ingress.payload) as unknown,
  );
  if (
    message.installationId !== ingress.installationId ||
    message.appId !== ingress.appId
  ) {
    throw new Error(
      "Canonical Feishu ingress payload does not match installation",
    );
  }
  return { ...message, platform: ingress.platform };
}

const loadConnection$ = command(
  async (
    { get },
    message: CanonicalFeishuInboundMessage,
  ): Promise<FeishuDispatchConnection | undefined> => {
    const db = get(db$);
    const [connection] = await db
      .select({
        id: feishuOrgConnections.id,
        userId: feishuOrgConnections.userId,
        orgId: feishuOrgConnections.orgId,
        connectorId: feishuOrgConnections.connectorId,
        feishuUserName: feishuOrgConnections.feishuUserName,
      })
      .from(feishuOrgConnections)
      .where(
        and(
          eq(feishuOrgConnections.installationId, message.installationId),
          eq(feishuOrgConnections.feishuOpenId, message.openId),
        ),
      )
      .limit(1);
    if (!connection) {
      return undefined;
    }
    const connectorId = await get(
      feishuOAuthAccountId({
        orgId: connection.orgId,
        userId: connection.userId,
        installationId: message.installationId,
        memberConnectorId: connection.connectorId,
        feishuOpenId: message.openId,
      }),
    );
    return connectorId ? { ...connection, connectorId } : undefined;
  },
);

const markIngressFailed$ = command(
  async ({ set }, ingressId: string, error: unknown): Promise<void> => {
    const db = set(writeDb$);
    const message = error instanceof Error ? error.message : "Unknown error";
    await db
      .update(feishuChatIngress)
      .set({
        status: "failed",
        lastError: message.slice(0, 4000),
        updatedAt: nowDate(),
      })
      .where(
        and(
          eq(feishuChatIngress.id, ingressId),
          eq(feishuChatIngress.status, "processing"),
        ),
      );
  },
);

interface PersistedCanonicalFeishuIngress {
  readonly orgId: string;
  readonly userId: string;
  readonly chatThreadId: string;
  readonly message: CanonicalFeishuInboundMessage;
  readonly receivedAt: Date;
}

interface CanonicalFeishuLaunchContext {
  readonly conversationHistory: string;
  readonly messageText: string;
  readonly messageFiles: {
    readonly fileId: string;
    readonly messageId: string;
    readonly fileKey: string;
    readonly type: "file" | "image";
  }[];
  readonly chatType: "group" | "p2p" | "topic_group";
  readonly chatId: string;
  readonly messageId: string;
  readonly threadId: string;
  readonly replyInThread: boolean;
  readonly reactionId: string | null;
  readonly senderOpenId: string;
  readonly connectionId: string;
  readonly installationId: string;
}

function canonicalFeishuLaunchContext(args: {
  readonly message: CanonicalFeishuInboundMessage;
  readonly connectionId: string;
  readonly reactionId: string | undefined;
  readonly conversationHistory: string;
  readonly files: readonly FeishuPromptFile[];
}): CanonicalFeishuLaunchContext {
  return {
    conversationHistory: args.conversationHistory,
    messageText: args.message.promptText,
    messageFiles: [...args.message.files, ...args.files].map((file) => {
      return {
        fileId: file.fileId,
        messageId: file.messageId,
        fileKey: file.fileKey,
        type: file.type,
      };
    }),
    chatType: args.message.chatType,
    chatId: args.message.chatId,
    messageId: args.message.messageId,
    threadId:
      args.message.threadId ??
      args.message.rootId ??
      args.message.parentId ??
      args.message.messageId,
    replyInThread: true,
    reactionId: args.reactionId ?? null,
    senderOpenId: args.message.openId,
    connectionId: args.connectionId,
    installationId: args.message.installationId,
  };
}

function feishuInboundUserMessage(
  message: CanonicalFeishuInboundMessage,
  chatOpenUrl: string,
  assets: readonly IntegrationInputAsset[],
) {
  return createUserMessageDocument({
    text: message.files.length
      ? formatFeishuMessageContent(
          {
            text: message.text,
            files: message.files.filter((file) => {
              return !readyIntegrationInputAsset(assets, file.fileId);
            }),
          },
          message.platform,
        )
      : message.promptText,
    files: integrationInputMessageFiles(assets),
    nonContentPart: createChatEventSourcePart({
      kind: message.platform,
      chatOpenUrl,
    }),
  });
}

function feishuInputFiles(
  message: CanonicalFeishuInboundMessage,
  platform: FeishuPlatform,
): readonly IntegrationInputFile[] {
  return message.files.map((file) => {
    return {
      sourceId: file.fileId,
      filename: file.filename,
      contentType: inferMimetype(file.filename),
      provenance: {
        provider: platform,
        installationId: message.installationId,
        messageId: message.messageId,
        externalFileId: `${file.type}:${file.fileKey}`,
      },
      resource: {
        provider: platform,
        installationId: message.installationId,
        messageId: file.messageId,
        fileKey: file.fileKey,
        resourceType: file.type,
      },
    };
  });
}

const persistCanonicalFeishuIngress$ = command(
  async (
    { set },
    args: {
      readonly ingress: ClaimedFeishuIngress;
      readonly connection: FeishuDispatchConnection;
      readonly message: CanonicalFeishuInboundMessage;
      readonly launchContext: CanonicalFeishuLaunchContext;
      readonly chatThreadId: string;
    },
    signal: AbortSignal,
  ): Promise<PersistedCanonicalFeishuIngress> => {
    const assets = await set(
      materializeIntegrationInputAssets$,
      {
        userId: args.connection.userId,
        orgId: args.connection.orgId,
        chatThreadId: args.chatThreadId,
        files: feishuInputFiles(args.message, args.ingress.platform),
      },
      signal,
    );
    const messageText = args.message.files.reduce((prompt, file) => {
      const asset = readyIntegrationInputAsset(assets, file.fileId);
      return asset
        ? prompt.replace(
            formatFeishuMessageContent(
              { text: "", files: [file] },
              args.message.platform,
            ),
            () => {
              return canonicalInputFilePrompt(asset);
            },
          )
        : prompt;
    }, args.message.promptText);

    const chatOpenUrl = buildFeishuChatOpenUrl(
      args.message.chatId,
      args.message.platform,
    );
    await set(
      resolveAndEnqueueIntegrationChatInput$,
      {
        orgId: args.connection.orgId,
        userId: args.connection.userId,
        input: {
          id: args.ingress.ingressId,
          chatThreadId: args.chatThreadId,
          eventType: "input.prompt",
          userMessage: feishuInboundUserMessage(
            args.message,
            chatOpenUrl,
            assets,
          ),
          runId: null,
          feishuContext: {
            ...args.launchContext,
            messageText,
          },
          createdAt: args.ingress.createdAt,
        },
        ingress: { kind: "feishu", ingressId: args.ingress.ingressId },
      },
      signal,
    );
    signal.throwIfAborted();
    return {
      orgId: args.connection.orgId,
      userId: args.connection.userId,
      chatThreadId: args.chatThreadId,
      message: args.message,
      receivedAt: args.ingress.createdAt,
    };
  },
);

const finishUnconnectedFeishuIngress$ = command(
  async (
    { set },
    args: {
      readonly ingressId: string;
      readonly message: CanonicalFeishuInboundMessage;
      readonly botName: string | null;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    await set(
      replyToUnconnectedFeishuMessage$,
      { message: args.message, botName: args.botName },
      signal,
    );
    signal.throwIfAborted();
    await set(markIngressProcessed$, args.ingressId);
  },
);

const loadFeishuIngressDispatchContext$ = command(
  async ({ set }, ingressId: string, signal: AbortSignal) => {
    const db = set(writeDb$);
    const [ingress] = await db
      .select({
        ingressId: feishuChatIngress.id,
        installationId: feishuChatIngress.installationId,
        payload: feishuChatIngress.payload,
        reactionId: feishuChatIngress.reactionId,
        createdAt: feishuChatIngress.createdAt,
        orgId: feishuOrgInstallations.orgId,
        ownerUserId: feishuOrgInstallations.ownerUserId,
        appId: feishuOrgInstallations.appId,
        platform: feishuOrgInstallations.platform,
        installationType: feishuOrgInstallations.installationType,
        setupCompletedAt: feishuOrgInstallations.setupCompletedAt,
        removedAt: feishuOrgInstallations.removedAt,
        botName: feishuOrgInstallations.botName,
        messageReceivedAt: feishuOrgInstallations.messageReceivedAt,
      })
      .from(feishuChatIngress)
      .innerJoin(
        feishuOrgInstallations,
        eq(feishuOrgInstallations.id, feishuChatIngress.installationId),
      )
      .where(
        and(
          eq(feishuChatIngress.id, ingressId),
          eq(feishuChatIngress.status, "processing"),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!ingress) {
      throw new Error("Canonical Feishu ingress is unavailable");
    }
    if (
      !(await set(isFeishuInstallationEnabled$, ingress, signal, {
        useWriteDb: true,
      }))
    ) {
      throw new Error("Lark integration is not enabled");
    }
    const message = parseMatchingMessage(ingress);
    const installation: FeishuDispatchInstallation = {
      orgId: ingress.orgId,
      platform: ingress.platform,
      ownerUserId: ingress.ownerUserId,
      botName: ingress.botName,
      messageReceivedAt: ingress.messageReceivedAt,
    };
    if (!installation.messageReceivedAt) {
      const markedAsReceived = await db
        .update(feishuOrgInstallations)
        .set(feishuMessageReceivedValues(message.tenantKey))
        .where(feishuMessageReceivedCondition(message.installationId));
      signal.throwIfAborted();
      if (markedAsReceived.rowCount) {
        await set(
          publishFeishuOrgChanged$,
          {
            orgId: installation.orgId,
            ownerUserId: installation.ownerUserId,
            useWriteDb: true,
          },
          signal,
        );
      }
    }
    signal.throwIfAborted();
    const connection = await set(loadConnection$, message);
    signal.throwIfAborted();
    return { ingress, message, installation, connection };
  },
);

const loadFeishuHistory$ = command(
  async (
    { set },
    args: {
      readonly installationId: string;
      readonly containerType: "chat" | "thread";
      readonly containerId: string;
    },
    signal: AbortSignal,
  ): Promise<{
    readonly messages: readonly FeishuHistoryMessage[];
    readonly notice?: string;
  }> => {
    const history = await settle(
      (async () => {
        const { token, apiOrigin, providerName } = await set(
          loadFeishuInstallationContext$,
          { installationId: args.installationId, useWriteDb: true },
          signal,
        );
        const url = feishuMessageHistoryUrl(apiOrigin, args);
        const response = await fetch(url, {
          headers: {
            authorization: `Bearer ${token}`,
            "content-type": "application/json; charset=utf-8",
          },
          signal,
        });
        return readFeishuIngressHistory(response, providerName, signal);
      })(),
      signal,
    );
    if (history.ok) {
      return { messages: history.value };
    }
    const rejection =
      history.error instanceof FeishuHistoryRejection
        ? history.error
        : undefined;
    feishuDispatchL.warn("Failed to load Feishu conversation history", {
      ...(rejection?.details ?? { error: history.error }),
      installationId: args.installationId,
      containerType: args.containerType,
      containerId: args.containerId,
    });
    const source = args.containerType === "chat" ? "Chat" : "Thread";
    return {
      messages: [],
      notice: [`${source} history could not be loaded.`, rejection?.message]
        .filter(Boolean)
        .join(" "),
    };
  },
);

const loadFeishuConversationHistory$ = command(
  async (
    { set },
    args: { readonly message: FeishuInboundMessage },
    signal: AbortSignal,
  ) => {
    const { message } = args;
    const [history, threadHistory] = await Promise.all([
      set(
        loadFeishuHistory$,
        {
          installationId: message.installationId,
          containerType: "chat",
          containerId: message.chatId,
        },
        signal,
      ),
      message.chatType !== "p2p" && message.threadId
        ? set(
            loadFeishuHistory$,
            {
              installationId: message.installationId,
              containerType: "thread",
              containerId: message.threadId,
            },
            signal,
          )
        : undefined,
    ]);
    signal.throwIfAborted();
    const context = formatFeishuConversationHistory(
      history.messages,
      message,
      threadHistory?.messages ?? [],
    );
    return {
      text: [history.notice, threadHistory?.notice, context.text]
        .filter(Boolean)
        .join("\n\n"),
      files: context.files,
    };
  },
);

const processClaimedIngress$ = command(
  async (
    { set },
    args: {
      readonly ingressId: string;
    },
    signal: AbortSignal,
  ): Promise<PersistedCanonicalFeishuIngress | null> => {
    const db = set(writeDb$);
    const { ingress, message, installation, connection } = await set(
      loadFeishuIngressDispatchContext$,
      args.ingressId,
      signal,
    );
    const commandHandled =
      connection &&
      (await set(
        dispatchConnectedFeishuCommand$,
        { installation, connection, message },
        signal,
      ));
    signal.throwIfAborted();
    if (commandHandled) {
      await set(markIngressProcessed$, ingress.ingressId);
      signal.throwIfAborted();
      return null;
    }

    if (
      !connection ||
      (
        await set(
          getMemberRoleAndUpdateCache$,
          connection.orgId,
          connection.userId,
          signal,
        )
      ).kind !== "member"
    ) {
      await set(
        finishUnconnectedFeishuIngress$,
        {
          ingressId: ingress.ingressId,
          message,
          botName: installation.botName,
        },
        signal,
      );
      return null;
    }

    const routeThreadId = feishuRouteThreadId(message);
    const route = await set(
      ensureFeishuChatThreadRoute$,
      {
        connectionId: connection.id,
        chatId: message.chatId,
        threadId: routeThreadId,
        userId: connection.userId,
        orgId: connection.orgId,
        currentTime: ingress.createdAt,
      },
      signal,
    );
    signal.throwIfAborted();

    if (!route) {
      await set(
        deliverFeishuMessage$,
        {
          kind: "reply",
          installationId: message.installationId,
          messageId: message.messageId,
          message: buildFeishuNoticeMessage({
            title: "Model unavailable",
            text: UNAVAILABLE_DEFAULT_MODEL_NOTICE,
            kind: "warning",
          }),
          replyInThread: true,
          idempotencyKey: `model-${ingress.ingressId}`,
        },
        signal,
      );
      signal.throwIfAborted();
      await set(markIngressProcessed$, ingress.ingressId);
      signal.throwIfAborted();
      return null;
    }
    const reactionId =
      ingress.reactionId ??
      (await set(addFeishuThinkingReaction$, message, signal));
    signal.throwIfAborted();
    if (reactionId && reactionId !== ingress.reactionId) {
      await db
        .update(feishuChatIngress)
        .set({ reactionId, updatedAt: nowDate() })
        .where(eq(feishuChatIngress.id, ingress.ingressId));
    }
    const history = resolveOptionalChatEnrichment(
      "feishu",
      await settle(
        set(loadFeishuConversationHistory$, { message }, signal),
        signal,
      ),
      () => {
        return { text: "Conversation history could not be loaded.", files: [] };
      },
    );
    signal.throwIfAborted();
    const persistInput = {
      chatThreadId: route.chatThreadId,
      ingress,
      connection,
      message,
      launchContext: canonicalFeishuLaunchContext({
        message,
        connectionId: connection.id,
        reactionId,
        conversationHistory: history.text,
        files: history.files,
      }),
    };
    return await set(persistCanonicalFeishuIngress$, persistInput, signal);
  },
);

export const processCanonicalFeishuIngress$ = command(
  async (
    { set },
    args: { readonly ingressId: string },
    signal: AbortSignal,
  ): Promise<void> => {
    const claimed = await set(claimIngress$, args.ingressId, nowDate());
    signal.throwIfAborted();
    if (!claimed) {
      return;
    }

    const result = await settle(
      set(
        processClaimedIngress$,
        {
          ingressId: args.ingressId,
        },
        signal,
      ),
      signal,
    );
    signal.throwIfAborted();
    if (!result.ok) {
      await set(markIngressFailed$, args.ingressId, result.error);
      signal.throwIfAborted();
      L.error("Failed to process canonical Feishu ingress", {
        ingressId: args.ingressId,
        error: result.error,
      });
      throw result.error;
    }
    if (!result.value) {
      return;
    }
    L.debug("Canonical Feishu ingress persisted", {
      type: "canonical_feishu_ingress_processing",
      ingressId: args.ingressId,
      endToEndDurationMs: Math.max(
        0,
        now() - result.value.receivedAt.getTime(),
      ),
      success: true,
    });

    const persisted = result.value;
    await set(
      scheduleFeishuChannelChat$,
      {
        orgId: persisted.orgId,
        userId: persisted.userId,
        chatThreadId: persisted.chatThreadId,
        createdAt: persisted.receivedAt,
        eventId: args.ingressId,
        waitPayload: {
          ingressId: args.ingressId,
          installationId: persisted.message.installationId,
          messageId: persisted.message.messageId,
        },
      },
      signal,
    );
  },
);

const sendFeishuQueueWaitNotice$ = command(
  async (
    { set },
    target: {
      readonly ingressId: string;
      readonly installationId: string;
      readonly messageId: string;
    },
    notice: string | null,
    signal: AbortSignal,
  ): Promise<void> => {
    if (!notice) {
      return;
    }
    await set(
      deliverFeishuMessage$,
      {
        kind: "reply",
        installationId: target.installationId,
        messageId: target.messageId,
        message: buildFeishuNoticeMessage({
          title: "Waiting for a run slot",
          text: notice,
          kind: "warning",
        }),
        replyInThread: true,
        idempotencyKey: `queued-${target.ingressId}`,
      },
      signal,
    );
  },
);

const scheduleFeishuChannelChat$ = createEnqueuedChannelChatScheduler(
  sendFeishuQueueWaitNotice$,
);

export const drainStaleCanonicalFeishuIngress$ = command(
  async ({ set }, signal: AbortSignal): Promise<void> => {
    const db = set(writeDb$);
    const rows = await db
      .select({ id: feishuChatIngress.id })
      .from(feishuChatIngress)
      .where(claimableFeishuIngress(nowDate()))
      .orderBy(
        asc(feishuChatIngress.updatedAt),
        asc(feishuChatIngress.createdAt),
        asc(feishuChatIngress.id),
      )
      .limit(CANONICAL_INGRESS_SWEEP_LIMIT);
    signal.throwIfAborted();

    await drainCanonicalIngressRows(
      rows,
      (ingressId) => {
        return set(processCanonicalFeishuIngress$, { ingressId }, signal);
      },
      signal,
    );
  },
);
