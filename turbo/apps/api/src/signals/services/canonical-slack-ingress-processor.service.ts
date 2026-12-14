import {
  publishChatThreadMessageCreated$,
  projectCommittedChatThreadSearch$,
} from "./chat-event-publication.service";
import type { ChatSlackMessageAssets } from "@okouai/db/jsonb-contracts/chat-slack-context";
import { slackChatIngress } from "@okouai/db/schema/slack-chat-ingress";
import { slackChatThreadRoutes } from "@okouai/db/schema/slack-chat-thread-route";
import { slackOrgConnections } from "@okouai/db/schema/slack-org-connection";
import { slackOrgInstallations } from "@okouai/db/schema/slack-org-installation";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { command } from "ccstate";
import {
  and,
  asc,
  eq,
  gte,
  lt,
  lte,
  or,
  sql,
  type InferColumnsDataTypes,
} from "drizzle-orm";
import {
  array,
  custom,
  literal,
  object,
  string,
  union,
  type infer as zInfer,
} from "zod";

import { logger } from "../../lib/log";
import {
  enrichMessageContent,
  fetchConversationContexts,
  type SlackFile,
} from "../../lib/slack-webhook-context";
import { nowDate } from "../../lib/time";
import { writeDb$ } from "../external/db";
import { publishThreadListChangedSafely } from "../external/realtime";
import {
  createSlackClient,
  isOptionalSlackConversationContextFailure,
  slackMessageClientFailure,
  type SlackClient,
} from "../external/slack-message-client";
import { settle, tapError } from "../utils";
import { waitUntil } from "../context/wait-until";
import {
  canonicalInputMessageFiles,
  materializeCanonicalSlackInputAssets$,
  type CanonicalSlackInputAsset,
} from "./canonical-asset.service";
import {
  canonicalSlackThreadStatusTargetForIngress$,
  clearCanonicalSlackThreadStatusIfIdle$,
} from "./canonical-slack-thread-status.service";
import { createChatEventSourcePart } from "./chat-event-annotation.service";
import { resolveEnqueuedChatInputModel$ } from "./chat-input-model.service";
import { chatQueueWaitNotice$ } from "./chat-queue-wait-notice";
import type { ChatQueueWaitReason } from "./chat-queue-wait-reason";
import {
  pickEnqueuedChatThread$,
  enqueuedChatQueueWaitReason$,
  notifyRunningChatRunOfPendingInput$,
} from "./chat-thread-queue-drain.service";
import { createUserMessageDocument } from "./chat-user-message.service";
import { decryptPersistentSecretValue } from "./crypto.utils";
import { loadUserFeatureSwitchContext$ } from "./feature-switches.service";
import { enqueueIntegrationChatInput$ } from "./integration-chat-queue.service";
import { touchNativeChatThread$ } from "./native-chat-event-write.service";
import { resolveOptionalChatEnrichment } from "./queued-launch-enrichment.service";
import {
  isSlackDirectMessageSessionThreadTs,
  slackSessionThreadTs,
} from "./slack-chat-ingress.service";

const L = logger("CanonicalSlackIngressProcessor");
const PROCESSING_STALE_AFTER_MS = 5 * 60 * 1000;
const MAX_PROCESSING_ATTEMPTS = 5;
const RETRY_DELAYS_MS = [
  60 * 1000,
  5 * 60 * 1000,
  30 * 60 * 1000,
  2 * 60 * 60 * 1000,
] as const;
const SWEEP_LIMIT = 20;

function isRetryableSystemErrorCode(code: string): boolean {
  return (
    code.startsWith("08") ||
    code === "40001" ||
    code === "40P01" ||
    code === "53300" ||
    code === "57P01" ||
    code === "57P03" ||
    code === "EAI_AGAIN" ||
    code === "ECONNREFUSED" ||
    code === "ECONNRESET" ||
    code === "EPIPE" ||
    code === "ETIMEDOUT" ||
    code === "UND_ERR_CONNECT_TIMEOUT"
  );
}

const slackAgentEventSchema = union([
  object({
    type: literal("app_mention"),
    user: string(),
    text: string(),
    ts: string(),
    channel: string(),
    channel_type: string().optional(),
    thread_ts: string().optional(),
    files: array(custom<SlackFile>()).optional(),
  }),
  object({
    type: literal("message"),
    channel_type: literal("im"),
    user: string(),
    text: string(),
    ts: string(),
    channel: string(),
    thread_ts: string().optional(),
    subtype: string().optional(),
    bot_id: string().optional(),
    files: array(custom<SlackFile>()).optional(),
  }),
]);

const slackEventCallbackSchema = object({
  type: literal("event_callback"),
  team_id: string(),
  event_id: string(),
  event: slackAgentEventSchema,
});

type SlackAgentEvent = zInfer<typeof slackAgentEventSchema>;

function slackChannelType(
  event: SlackAgentEvent,
): "channel" | "dm" | "group_dm" {
  if (event.channel_type === "im") {
    return "dm";
  }
  if (event.channel_type === "mpim") {
    return "group_dm";
  }
  return "channel";
}

function slackPhysicalThreadTs(event: SlackAgentEvent): string {
  return event.thread_ts ?? event.ts;
}

function claimableIngress(currentTime: Date) {
  const staleBefore = new Date(
    currentTime.getTime() - PROCESSING_STALE_AFTER_MS,
  );
  return or(
    and(
      eq(slackChatIngress.status, "pending"),
      lt(slackChatIngress.processingAttemptCount, MAX_PROCESSING_ATTEMPTS),
    ),
    and(
      eq(slackChatIngress.status, "retryable"),
      lte(slackChatIngress.retryAt, currentTime),
      lt(slackChatIngress.processingAttemptCount, MAX_PROCESSING_ATTEMPTS),
    ),
    and(
      eq(slackChatIngress.status, "processing"),
      lt(slackChatIngress.updatedAt, staleBefore),
      lt(slackChatIngress.processingAttemptCount, MAX_PROCESSING_ATTEMPTS),
    ),
  );
}

function ingressClaimWritePlan(ingressId: string, currentTime: Date) {
  return {
    values: {
      status: "processing" as const,
      processingAttemptCount: sql`${slackChatIngress.processingAttemptCount} + 1`,
      retryAt: null,
      lastErrorClass: null,
      lastError: null,
      updatedAt: currentTime,
    },
    condition: and(
      eq(slackChatIngress.id, ingressId),
      claimableIngress(currentTime),
    ),
  };
}

function claimedSlackIngressReadPlan(ingressId: string) {
  return {
    columns: {
      ingressId: slackChatIngress.id,
      payload: slackChatIngress.payload,
      createdAt: slackChatIngress.createdAt,
      routeId: slackChatThreadRoutes.id,
      channelId: slackChatThreadRoutes.channelId,
      threadTs: slackChatThreadRoutes.threadTs,
      chatThreadId: slackChatThreadRoutes.chatThreadId,
      userId: slackChatThreadRoutes.userId,
      connectionId: slackOrgConnections.id,
      slackUserId: slackOrgConnections.slackUserId,
      workspaceId: slackOrgInstallations.slackWorkspaceId,
      orgId: chatThreads.orgId,
      installationOrgId: slackOrgInstallations.orgId,
      encryptedBotToken: slackOrgInstallations.encryptedBotToken,
      botUserId: slackOrgInstallations.botUserId,
    },
    routeJoin: eq(slackChatIngress.routeId, slackChatThreadRoutes.id),
    connectionJoin: eq(
      slackChatThreadRoutes.connectionId,
      slackOrgConnections.id,
    ),
    installationJoin: eq(
      sql`${slackChatIngress.payload}::jsonb ->> 'team_id'`,
      slackOrgInstallations.slackWorkspaceId,
    ),
    condition: and(
      eq(slackChatIngress.id, ingressId),
      eq(slackChatIngress.status, "processing"),
    ),
    limit: 1,
  };
}

function requireMatchingEvent(
  payload: string,
  route: ClaimedCanonicalSlackIngress,
) {
  const parsed = slackEventCallbackSchema.parse(JSON.parse(payload) as unknown);
  const event = parsed.event;
  const channelType = slackChannelType(event);
  const matchesThread =
    channelType === "dm" && !event.thread_ts
      ? isSlackDirectMessageSessionThreadTs(route.threadTs) ||
        route.threadTs === event.ts
      : slackSessionThreadTs({
          channelType,
          messageTs: event.ts,
          ...(event.thread_ts ? { threadTs: event.thread_ts } : {}),
        }) === route.threadTs;
  if (
    parsed.team_id !== route.workspaceId ||
    event.user !== route.slackUserId ||
    event.channel !== route.channelId ||
    !matchesThread
  ) {
    throw new Error("Canonical Slack ingress payload does not match its route");
  }
  if (
    event.type === "message" &&
    (event.bot_id || (event.subtype && event.subtype !== "file_share"))
  ) {
    throw new Error("Canonical Slack ingress payload is not a user message");
  }
  return event;
}

interface IngressFailureClassification {
  readonly errorClass: string;
  readonly retryable: boolean;
  readonly retryAfterMs: number;
}

function errorCode(error: unknown): string | null {
  if (!(error instanceof Error) || !("code" in error)) {
    return null;
  }
  const code = (error as { readonly code: unknown }).code;
  return typeof code === "string" ? code : null;
}

function classifyIngressFailure(error: unknown): IngressFailureClassification {
  const slackFailure = slackMessageClientFailure(error);
  if (slackFailure) {
    return {
      errorClass: `slack:${slackFailure.code}`,
      retryable: slackFailure.retryable,
      retryAfterMs: slackFailure.retryAfterMs ?? 0,
    };
  }
  const code = errorCode(error);
  if (code && isRetryableSystemErrorCode(code)) {
    return {
      errorClass: `system:${code}`,
      retryable: true,
      retryAfterMs: 0,
    };
  }
  return {
    errorClass: code ? `unclassified:${code}` : "unclassified",
    retryable: false,
    retryAfterMs: 0,
  };
}

interface IngressFailureOutcome {
  readonly status: "retryable" | "terminal";
  readonly errorClass: string;
  readonly retryAt: Date | null;
  readonly applied: boolean;
}

function retryDelayMs(attemptCount: number): number {
  const index = Math.min(
    Math.max(0, attemptCount - 1),
    RETRY_DELAYS_MS.length - 1,
  );
  return RETRY_DELAYS_MS[index] ?? RETRY_DELAYS_MS.at(-1) ?? 0;
}

function ingressFailureWritePlan(args: {
  readonly ingressId: string;
  readonly attemptCount: number;
  readonly error: unknown;
  readonly currentTime: Date;
}) {
  const classification = classifyIngressFailure(args.error);
  const canRetry =
    classification.retryable && args.attemptCount < MAX_PROCESSING_ATTEMPTS;
  const status: IngressFailureOutcome["status"] = canRetry
    ? "retryable"
    : "terminal";
  const errorClass =
    classification.retryable && !canRetry
      ? "attempts_exhausted"
      : classification.errorClass;
  const retryAt = canRetry
    ? new Date(
        args.currentTime.getTime() +
          Math.max(
            retryDelayMs(args.attemptCount),
            classification.retryAfterMs,
          ),
      )
    : null;
  const message =
    args.error instanceof Error ? args.error.message : "Unknown error";
  return {
    status,
    errorClass,
    retryAt,
    values: {
      status,
      retryAt,
      lastErrorClass: errorClass,
      lastError: message.slice(0, 4000),
      updatedAt: args.currentTime,
    },
    condition: and(
      eq(slackChatIngress.id, args.ingressId),
      eq(slackChatIngress.status, "processing"),
      eq(slackChatIngress.processingAttemptCount, args.attemptCount),
    ),
  };
}

interface PersistedCanonicalSlackIngress {
  readonly client: SlackClient;
  readonly workspaceId: string;
  readonly orgId: string;
  readonly userId: string;
  readonly chatThreadId: string;
  readonly channelId: string;
  readonly threadTs: string;
  readonly routeThreadTs?: string;
  readonly createdAt: Date;
}

function persistedCanonicalSlackIngress(
  client: SlackClient,
  ingress: ClaimedCanonicalSlackIngress,
  orgId: string,
  threadTs: string,
  chatThreadId: string,
): PersistedCanonicalSlackIngress {
  return {
    client,
    workspaceId: ingress.workspaceId,
    orgId,
    userId: ingress.userId,
    chatThreadId,
    channelId: ingress.channelId,
    threadTs,
    createdAt: ingress.createdAt,
    ...(threadTs === ingress.threadTs
      ? {}
      : { routeThreadTs: ingress.threadTs }),
  };
}

async function setCanonicalSlackThinkingStatus(args: {
  readonly client: SlackClient;
  readonly ingressId: string;
  readonly channelId: string;
  readonly threadTs: string;
}): Promise<void> {
  await tapError(
    args.client.setThreadStatus(
      args.channelId,
      args.threadTs,
      "is thinking...",
    ),
    (error) => {
      L.warn("Failed to set canonical Slack thinking status", {
        ingressId: args.ingressId,
        error,
      });
    },
  );
}

/**
 * The input waits for an org slot, not for the agent: replace the admission
 * "is thinking..." status with the wait notice. The launched run's progress
 * callbacks set the status again once it runs.
 */
async function postCanonicalSlackWaitNotice(
  ingress: PersistedCanonicalSlackIngress,
  ingressId: string,
  notice: string,
): Promise<void> {
  await tapError(
    (async () => {
      await ingress.client.setThreadStatus(
        ingress.channelId,
        ingress.threadTs,
        "",
      );
      const posted = await ingress.client.postMessage(
        ingress.channelId,
        notice,
        { threadTs: ingress.threadTs },
      );
      if (posted.kind === "slack_error") {
        throw new Error(posted.error);
      }
    })(),
    (error) => {
      L.warn("Failed to post canonical Slack wait notice", {
        ingressId,
        error,
      });
    },
  );
}

/**
 * After the pick: a full organization gets the wait notice in place of the
 * "is thinking..." status; otherwise the status is cleared unless a run owns
 * the thread.
 */
const settleCanonicalSlackStatusAfterPick$ = command(
  async (
    { set },
    args: {
      readonly ingress: PersistedCanonicalSlackIngress;
      readonly ingressId: string;
      readonly reason: ChatQueueWaitReason;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const notice = await set(
      chatQueueWaitNotice$,
      args.reason,
      args.ingress.orgId,
      args.ingress.userId,
      signal,
    );
    if (notice) {
      await postCanonicalSlackWaitNotice(args.ingress, args.ingressId, notice);
      signal.throwIfAborted();
      return;
    }
    await tapError(
      set(
        clearCanonicalSlackThreadStatusIfIdle$,
        {
          workspaceId: args.ingress.workspaceId,
          chatThreadId: args.ingress.chatThreadId,
          channelId: args.ingress.channelId,
          threadTs: args.ingress.threadTs,
          ...(args.ingress.routeThreadTs
            ? { routeThreadTs: args.ingress.routeThreadTs }
            : {}),
        },
        signal,
      ),
      (error) => {
        L.warn("Failed to reconcile canonical Slack thread status", {
          ingressId: args.ingressId,
          error,
        });
      },
    );
  },
);

type ClaimedCanonicalSlackIngress = InferColumnsDataTypes<
  ReturnType<typeof claimedSlackIngressReadPlan>["columns"]
>;

interface CanonicalSlackLaunchContext {
  readonly workspaceId: string;
  readonly channelId: string;
  readonly messageTs: string;
  readonly botUserId: string;
  readonly conversationContext: string;
  readonly messageText: string;
  readonly messageFiles: readonly SlackFile[];
  readonly messageAssets: ChatSlackMessageAssets;
  readonly mentionDisplayNames: Readonly<Record<string, string>>;
  readonly senderDisplayName: string | null;
  readonly senderUserId: string | null;
  readonly channelType: "channel" | "dm" | "group_dm";
  readonly threadTs: string;
  readonly routeThreadTs: string | null;
}

function canonicalSlackLaunchContext(args: {
  readonly workspaceId: string;
  readonly event: SlackAgentEvent;
  readonly routeThreadTs: string;
  readonly botUserId: string;
  readonly messageText: string;
  readonly conversationContext: string;
  readonly canonicalAssets: readonly CanonicalSlackInputAsset[];
  readonly mentionDisplayNames: Readonly<Record<string, string>>;
  readonly userInfoExtras: {
    readonly slackDisplayName?: string;
    readonly slackUserId?: string;
  };
}): CanonicalSlackLaunchContext {
  const threadTs = slackPhysicalThreadTs(args.event);
  return {
    workspaceId: args.workspaceId,
    channelId: args.event.channel,
    messageTs: args.event.ts,
    botUserId: args.botUserId,
    conversationContext: args.conversationContext,
    messageText: args.messageText,
    messageFiles: args.event.files ?? [],
    messageAssets: args.canonicalAssets.map((asset) => {
      return {
        assetId: asset.assetId,
        slackFileId: asset.slackFileId,
        filename: asset.filename,
        contentType: asset.contentType,
        status: asset.status,
      };
    }),
    mentionDisplayNames: args.mentionDisplayNames,
    senderDisplayName: args.userInfoExtras.slackDisplayName ?? null,
    senderUserId: args.userInfoExtras.slackUserId ?? null,
    channelType: slackChannelType(args.event),
    threadTs,
    routeThreadTs: threadTs === args.routeThreadTs ? null : args.routeThreadTs,
  };
}

/**
 * The entry writes its Slack context row, then enqueues the input and marks
 * the ingress processed in one transaction.
 */
const enqueueCanonicalSlackMessage$ = command(
  async (
    { set },
    args: {
      readonly ingress: ClaimedCanonicalSlackIngress;
      readonly orgId: string;
      readonly chatThreadId: string;
      readonly displayContent: string;
      readonly slackContext: CanonicalSlackLaunchContext;
      readonly messagePermalink: string | null;
      readonly canonicalAssets: readonly CanonicalSlackInputAsset[];
    },
    signal: AbortSignal,
  ): Promise<boolean> => {
    const enqueuedModel = await set(
      resolveEnqueuedChatInputModel$,
      {
        threadId: args.chatThreadId,
        orgId: args.orgId,
        userId: args.ingress.userId,
      },
      signal,
    );
    const values = {
      id: args.ingress.ingressId,
      chatThreadId: args.chatThreadId,
      eventType: "input.prompt",
      modelSelection: enqueuedModel.modelSelection,
      userMessage: createUserMessageDocument({
        text: args.displayContent,
        files: canonicalInputMessageFiles(args.canonicalAssets),
        nonContentPart: createChatEventSourcePart({
          kind: "slack",
          messagePermalink: args.messagePermalink,
        }),
      }),
      runId: null,
      slackContext: args.slackContext,
      createdAt: args.ingress.createdAt,
    } as const;
    const enqueuedId = await set(
      enqueueIntegrationChatInput$,
      {
        orgId: args.orgId,
        input: values,
        threadModelReplacement: enqueuedModel.threadModelReplacement,
        ingress: { kind: "slack", ingressId: args.ingress.ingressId },
      },
      signal,
    );
    signal.throwIfAborted();
    return enqueuedId !== null;
  },
);

async function fetchCanonicalConversationContext(args: {
  readonly client: SlackClient;
  readonly ingressId: string;
  readonly event: SlackAgentEvent;
  readonly userInfoResolver: ReturnType<SlackClient["createUserInfoResolver"]>;
}): Promise<{ readonly executionContext: string }> {
  const result = await settle(
    fetchConversationContexts(
      args.client,
      args.event.channel,
      args.event.thread_ts,
      args.event.ts,
      { userInfoResolver: args.userInfoResolver },
    ),
  );
  if (result.ok) {
    return result.value;
  }
  if (!isOptionalSlackConversationContextFailure(result.error)) {
    throw result.error;
  }
  const failure = slackMessageClientFailure(result.error);
  L.debug(
    "Canonical Slack context is unavailable; processing current message",
    {
      ingressId: args.ingressId,
      errorClass: failure ? `slack:${failure.code}` : "slack:authorization",
    },
  );
  return { executionContext: "" };
}

/**
 * Slack API failures keep the ingress retry classification: a revoked token is
 * terminal and a rate limit is retryable. Only unclassified lookup failures and
 * the optional-context authorization errors handled above are omitted.
 */
function rethrowClassifiedSlackFailure(error: unknown): void {
  if (slackMessageClientFailure(error)) {
    throw error;
  }
}

async function loadCanonicalSlackEnrichment(
  args: {
    readonly client: SlackClient;
    readonly ingressId: string;
    readonly event: SlackAgentEvent;
    readonly messageContent: string;
    readonly userInfoResolver: ReturnType<
      SlackClient["createUserInfoResolver"]
    >;
  },
  signal: AbortSignal,
) {
  const { client, ingressId, event, messageContent, userInfoResolver } = args;
  return await Promise.all([
    (async () => {
      const read = enrichMessageContent({
        messageContent,
        files: undefined,
        client,
        userId: event.user,
        userInfoResolver,
      });
      const result = await settle(read, signal);
      return resolveOptionalChatEnrichment("slack", result, (error) => {
        rethrowClassifiedSlackFailure(error);
        return {
          prompt: messageContent,
          displayContent: messageContent,
          userInfoExtras: { slackUserId: event.user },
          mentionDisplayNames: {},
        };
      });
    })(),
    (async () => {
      const read = fetchCanonicalConversationContext({
        client,
        ingressId,
        event,
        userInfoResolver,
      });
      const result = await settle(read, signal);
      return resolveOptionalChatEnrichment("slack", result, (error) => {
        rethrowClassifiedSlackFailure(error);
        return { executionContext: "" };
      });
    })(),
    client.getMessagePermalink(event.channel, event.ts),
  ]);
}

const persistClaimedCanonicalSlackIngress$ = command(
  async (
    { set },
    ingressId: string,
    signal: AbortSignal,
  ): Promise<PersistedCanonicalSlackIngress | undefined> => {
    const db = set(writeDb$);
    const ingress = await (async () => {
      const plan = claimedSlackIngressReadPlan(ingressId);
      const [row] = await db
        .select(plan.columns)
        .from(slackChatIngress)
        .innerJoin(slackChatThreadRoutes, plan.routeJoin)
        .innerJoin(
          chatThreads,
          and(
            eq(chatThreads.id, slackChatThreadRoutes.chatThreadId),
            eq(chatThreads.userId, slackChatThreadRoutes.userId),
          ),
        )
        .innerJoin(slackOrgConnections, plan.connectionJoin)
        .innerJoin(slackOrgInstallations, plan.installationJoin)
        .where(plan.condition)
        .limit(plan.limit);
      return row;
    })();
    signal.throwIfAborted();
    if (!ingress) {
      return undefined;
    }
    if (!ingress.chatThreadId || !ingress.orgId) {
      throw new Error("Canonical Slack ingress route is incomplete");
    }
    const chatThreadId = ingress.chatThreadId;
    const orgId = ingress.orgId;
    const event = requireMatchingEvent(ingress.payload, ingress);
    const threadTs = slackPhysicalThreadTs(event);
    const featureContext = await set(
      loadUserFeatureSwitchContext$,
      ingress.installationOrgId ?? orgId,
      ingress.userId,
      signal,
    );
    signal.throwIfAborted();
    const botToken = await decryptPersistentSecretValue(
      ingress.encryptedBotToken,
      ingress.installationOrgId ? featureContext : {},
    );
    signal.throwIfAborted();
    const client = createSlackClient(botToken);
    await setCanonicalSlackThinkingStatus({
      client,
      ingressId,
      channelId: ingress.channelId,
      threadTs,
    });
    signal.throwIfAborted();
    const userInfoResolver = client.createUserInfoResolver();
    const messageContent = event.text.trim();
    const canonicalAssets = await set(
      materializeCanonicalSlackInputAssets$,
      {
        userId: ingress.userId,
        orgId,
        chatThreadId,
        workspaceId: ingress.workspaceId,
        channelId: ingress.channelId,
        messageTs: event.ts,
        botToken,
        files: event.files ?? [],
      },
      signal,
    );
    signal.throwIfAborted();
    const [enriched, context, permalinkResult] =
      await loadCanonicalSlackEnrichment(
        { client, ingressId, event, messageContent, userInfoResolver },
        signal,
      );
    signal.throwIfAborted();
    const messagePermalink =
      permalinkResult.kind === "ok" ? permalinkResult.permalink : null;
    if (permalinkResult.kind === "slack_error") {
      L.warn("Failed to resolve canonical Slack message permalink", {
        ingressId,
        error: permalinkResult.error,
      });
    }
    const enqueued = await set(
      enqueueCanonicalSlackMessage$,
      {
        ingress,
        orgId,
        chatThreadId,
        displayContent: enriched.displayContent,
        messagePermalink,
        slackContext: canonicalSlackLaunchContext({
          workspaceId: ingress.workspaceId,
          event,
          routeThreadTs: ingress.threadTs,
          botUserId: ingress.botUserId,
          messageText: messageContent,
          conversationContext: context.executionContext,
          canonicalAssets,
          mentionDisplayNames: enriched.mentionDisplayNames,
          userInfoExtras: enriched.userInfoExtras,
        }),
        canonicalAssets,
      },
      signal,
    );
    signal.throwIfAborted();
    if (!enqueued) {
      return undefined;
    }
    return persistedCanonicalSlackIngress(
      client,
      ingress,
      orgId,
      threadTs,
      chatThreadId,
    );
  },
);

const finishCanonicalSlackEnqueue$ = command(
  async (
    { set },
    ingress: PersistedCanonicalSlackIngress,
    ingressId: string,
    signal: AbortSignal,
  ): Promise<void> => {
    const picked = await settle(
      set(
        pickEnqueuedChatThread$,
        {
          orgId: ingress.orgId,
          chatThreadId: ingress.chatThreadId,
        },
        signal,
      ),
    );
    signal.throwIfAborted();
    await set(
      touchNativeChatThread$,
      {
        chatThreadId: ingress.chatThreadId,
        createdAt: ingress.createdAt,
        eventId: ingressId,
      },
      signal,
    );
    waitUntil(
      set(
        projectCommittedChatThreadSearch$,
        {
          userId: ingress.userId,
          orgId: ingress.orgId,
          threadId: ingress.chatThreadId,
        },
        signal,
      ),
    );
    await set(
      publishChatThreadMessageCreated$,
      {
        userId: ingress.userId,
        orgId: ingress.orgId,
        threadId: ingress.chatThreadId,
      },
      signal,
    );
    signal.throwIfAborted();
    await publishThreadListChangedSafely({
      userId: ingress.userId,
      orgId: ingress.orgId,
    });
    signal.throwIfAborted();
    const noticed = await settle(
      (async () => {
        const pick = await set(
          enqueuedChatQueueWaitReason$,
          {
            orgId: ingress.orgId,
            chatThreadId: ingress.chatThreadId,
            eventId: ingressId,
          },
          signal,
        );
        await set(
          settleCanonicalSlackStatusAfterPick$,
          { ingress, ingressId, reason: pick.reason },
          signal,
        );
      })(),
    );
    signal.throwIfAborted();
    if (!picked.ok && !noticed.ok) {
      throw new AggregateError(
        [picked.error, noticed.error],
        "Enqueued chat thread pick and wait notice failed",
      );
    }
    if (!picked.ok) {
      throw picked.error;
    }
    if (!noticed.ok) {
      throw noticed.error;
    }
  },
);

export const processCanonicalSlackIngress$ = command(
  async (
    { set },
    args: { readonly ingressId: string },
    signal: AbortSignal,
  ): Promise<boolean> => {
    const db = set(writeDb$);
    const claimIngressId = args.ingressId;
    const claimTime = nowDate();
    const claimed = await (async () => {
      const plan = ingressClaimWritePlan(claimIngressId, claimTime);
      const [claimed] = await db
        .update(slackChatIngress)
        .set(plan.values)
        .where(plan.condition)
        .returning({
          id: slackChatIngress.id,
          attemptCount: slackChatIngress.processingAttemptCount,
        });
      return claimed;
    })();
    signal.throwIfAborted();
    if (!claimed) {
      return false;
    }

    const result = await settle(
      (async () => {
        const ingress = await set(
          persistClaimedCanonicalSlackIngress$,
          args.ingressId,
          signal,
        );
        signal.throwIfAborted();
        if (!ingress) {
          const target = await set(
            canonicalSlackThreadStatusTargetForIngress$,
            args.ingressId,
            signal,
          );
          signal.throwIfAborted();
          if (target) {
            await set(clearCanonicalSlackThreadStatusIfIdle$, target, signal);
            signal.throwIfAborted();
          }
          return false;
        }
        waitUntil(
          set(finishCanonicalSlackEnqueue$, ingress, args.ingressId, signal),
        );
        waitUntil(
          set(
            notifyRunningChatRunOfPendingInput$,
            ingress.chatThreadId,
            signal,
          ),
        );
        return true;
      })(),
      signal,
    );
    signal.throwIfAborted();
    if (result.ok) {
      return result.value;
    }

    const failureArgs = {
      ingressId: args.ingressId,
      attemptCount: claimed.attemptCount,
      error: result.error,
      currentTime: nowDate(),
    };
    const failure = await (async (): Promise<IngressFailureOutcome> => {
      const plan = ingressFailureWritePlan(failureArgs);
      const [updated] = await db
        .update(slackChatIngress)
        .set(plan.values)
        .where(plan.condition)
        .returning({ id: slackChatIngress.id });
      return {
        status: plan.status,
        errorClass: plan.errorClass,
        retryAt: plan.retryAt,
        applied: updated !== undefined,
      };
    })();
    signal.throwIfAborted();
    await tapError(
      (async () => {
        const target = await set(
          canonicalSlackThreadStatusTargetForIngress$,
          args.ingressId,
          signal,
        );
        signal.throwIfAborted();
        if (target) {
          await set(clearCanonicalSlackThreadStatusIfIdle$, target, signal);
        }
      })(),
      (error) => {
        L.warn("Failed to clear canonical Slack status after ingress failure", {
          ingressId: args.ingressId,
          error,
        });
      },
    );
    signal.throwIfAborted();
    if (failure.applied && failure.status === "retryable") {
      L.warn("Canonical Slack ingress will retry after transient failure", {
        ingressId: args.ingressId,
        attemptCount: claimed.attemptCount,
        errorClass: failure.errorClass,
        retryAt: failure.retryAt,
      });
    } else if (failure.applied) {
      L.error("Canonical Slack ingress reached a terminal failure", {
        ingressId: args.ingressId,
        attemptCount: claimed.attemptCount,
        errorClass: failure.errorClass,
        error: result.error,
      });
    }
    throw result.error;
  },
);

export const drainStaleCanonicalSlackIngress$ = command(
  async ({ set }, signal: AbortSignal): Promise<number> => {
    const db = set(writeDb$);
    const currentTime = nowDate();
    const staleBefore = new Date(
      currentTime.getTime() - PROCESSING_STALE_AFTER_MS,
    );
    await db
      .update(slackChatIngress)
      .set({
        status: "terminal",
        retryAt: null,
        lastErrorClass: "attempts_exhausted",
        lastError: "Canonical Slack ingress processing attempts exhausted",
        updatedAt: currentTime,
      })
      .where(
        and(
          eq(slackChatIngress.status, "processing"),
          lt(slackChatIngress.updatedAt, staleBefore),
          gte(slackChatIngress.processingAttemptCount, MAX_PROCESSING_ATTEMPTS),
        ),
      );
    signal.throwIfAborted();
    const rows = await db
      .select({ id: slackChatIngress.id })
      .from(slackChatIngress)
      .where(claimableIngress(currentTime))
      .orderBy(
        asc(slackChatIngress.updatedAt),
        asc(slackChatIngress.createdAt),
        asc(slackChatIngress.id),
      )
      .limit(SWEEP_LIMIT);
    signal.throwIfAborted();

    let processed = 0;
    for (const row of rows) {
      const result = await settle(
        set(processCanonicalSlackIngress$, { ingressId: row.id }, signal),
        signal,
      );
      signal.throwIfAborted();
      if (result.ok && result.value) {
        processed++;
      }
    }
    return processed;
  },
);
