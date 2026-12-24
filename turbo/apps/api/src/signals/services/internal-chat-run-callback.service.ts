import { openRouterKey$ } from "./openrouter-key";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { loadUserFeatureSwitchContext$ } from "./feature-switches.service";
import type { IntegrationHeartbeatConfig } from "@okouai/api-contracts/contracts/runners";
import { publishChatThreadMessageCreated$ } from "./chat-event-publication.service";
import { deliverEmailChatAdmissionFailure$ } from "./internal-email-chat-run-callback.service";
import { loadWechatQueuedDelivery$ } from "./wechat-context.service";
import { reconcileWechatThreadTyping$ } from "./wechat-thread-typing.service";
import { sendWechatChatReply$ } from "./wechat-delivery.service";
import { writeDb$ } from "../external/db";
import { recordLastEventToComplete$ } from "./internal-chat-run-output-timing.service";
import { clearCanonicalSlackThreadStatusIfIdle$ } from "./canonical-slack-thread-status.service";
import { touchChatThreadLastMessageAtIndependently$ } from "./chat-event-shared.service";
import {
  dispatchConfiguredChatRunFinishedEvent$,
  dispatchProjectRecall$,
} from "./chat-run-finished-event-dispatch.service";
import {
  loadDiscordDeliveryTarget$,
  loadDiscordQueuedDelivery$,
} from "./discord-queued-launch-context.service";
import { scheduleDiscordRunTyping$ } from "./discord-run-typing.service";
import {
  deliverAgentPhoneChatAdmissionFailure$,
  dispatchAgentPhoneChatDeliveryOnce$,
} from "./internal-agentphone-chat-run-callback.service";
import {
  clearCanonicalFeishuThinkingReaction$,
  deliverFeishuChatAdmissionFailure$,
  dispatchFeishuChatDeliveryOnce$,
} from "./internal-feishu-chat-run-callback.service";
import {
  deliverSlackChatAdmissionFailure$,
  dispatchSlackChatDeliveryOnce$,
} from "./internal-slack-chat-run-callback.service";
import {
  deliverTeamsChatAdmissionFailure$,
  dispatchTeamsChatDeliveryOnce$,
} from "./internal-teams-chat-run-callback.service";
import {
  deliverTelegramChatAdmissionFailure$,
  dispatchTelegramChatDeliveryOnce$,
} from "./internal-telegram-chat-run-callback.service";
import { sendUserPushNotifications$ } from "./push-notifications.service";
import { formatRunErrorForRunOwner$ } from "./run-error-format.service";
import type { EmailDeliveryTarget } from "./email-chat-callback-payload";
import { createEmailQueuedDelivery } from "./email-queued-launch-context.service";
import type { WechatDeliveryTarget } from "./wechat-chat-callback-payload";
import { chatEventCommandResultSchema } from "./chat-event-append.service";
import { parseRawRows } from "../../lib/db-raw-rows";

import type { RunFailureReasonToken } from "@okouai/api-contracts/contracts/run-failure-reasons";
import {
  isExternalDeliveryContextType,
  publicChatFailureReason,
  COMPLETION_FALLBACK_CONTEXT_TYPES,
} from "./run-terminal-chat";
import { serializeError } from "@okouai/core/log-utils";
import {
  chatEvents,
  type ChatEventUserMessage,
} from "@okouai/db/schema/chat-event";
import { command } from "ccstate";
import { DatabaseError } from "pg";

import { logger } from "../../lib/log";
import { safeSqlStateCode } from "../../lib/pg-errors";
import { requestIO } from "../context/request-io";
import {
  publishChatDatabaseSignal$,
  publishChatIndicatorsChangedSafely$,
  publishThreadListChanged$,
} from "../external/realtime";
import {
  bestEffort,
  settle,
  settleIncludingAbort,
  tapError,
  withAsyncCleanup,
} from "../utils";
import type { AgentPhoneDeliveryTarget } from "./agentphone-chat-callback-payload";
import { createAgentPhoneQueuedDelivery } from "./agentphone-queued-launch-context.service";
import { integrationCompletionFallbackEventIdForRun } from "./assistant-event-id";
import { loadCompletedRunOutput$ } from "./chat-event-row-read.service";
import { chatEventInsertSql } from "./chat-event.service";
import type { ChatQueueHeadContext } from "./chat-queue-run-assembly";
import type {
  QueuedUserMessage,
  QueuedUserMessageTriggerSource,
} from "./chat-queued-event.service";
import type { ChatRunFinishedEvent } from "./chat-run-finished-event";
import {
  canonicalDeliveryEventReadPlan,
  integrationCompletionFallbackReadPlan,
  type ChatRunInfo,
  type ChatThreadForRunRow,
  type TerminalChatRunInputContextType,
  type TerminalRunCallbackSnapshot,
  loadTerminalChatCallbackContext$,
} from "./chat-run-state-read.service";
import type { ChatLaunchTail } from "@okouai/db/jsonb-contracts/agent-run-session-conversation";
import { publishChatLaunch } from "../external/chat-launch";
import { estimateLaunchedRun$ } from "./run-estimate.service";
import {
  generateAndPersistChatThreadTitle$,
  generateChatNotificationSummary,
} from "./chat-title.service";

import type { DiscordDeliveryTarget } from "./discord-chat-callback-payload";
import type { FeishuDeliveryTarget } from "./feishu-chat-callback-payload";
import {
  createFeishuLaunchContext,
  feishuDeliveryFromContext,
} from "./feishu-queued-launch-context.service";
import { sendDiscordChatReply$ } from "./internal-discord-chat-run-callback.service";
import { createSlackQueuedDelivery } from "./slack-queued-launch-context.service";
import type { SlackDeliveryTarget } from "./slack-chat-callback-payload";
import type { TeamsDeliveryTarget } from "./teams-chat-callback-payload";
import { createTeamsQueuedDelivery } from "./teams-queued-launch-context.service";
import type { TelegramDeliveryTarget } from "./telegram-chat-callback-payload";
import { createTelegramQueuedDelivery } from "./telegram-queued-launch-context.service";

const log = logger("callback:chat");

type TerminalChatCallbackWork =
  | DuplicateTerminalCallback
  | {
      readonly outcome: "written";
      readonly deliveryEventId: string | undefined;
      readonly runFinishedEvent: ChatRunFinishedEvent;
      readonly deferredSideEffects:
        | {
            readonly status: "completed";
            readonly run: ChatRunInfo;
            readonly lastResultText: string | null;
          }
        | {
            readonly status: "failed";
            readonly run: ChatRunInfo;
            readonly displayErrorMessage: string;
          };
    };

interface TerminalChatEventBaseArgs {
  readonly runId: string;
  readonly threadId: string;
  readonly userId: string;
  readonly orgId: string;

  readonly threadProjectId: string | null;
  readonly threadMuted: boolean;
  readonly threadHidden: boolean;
  readonly inputContextType: TerminalChatRunInputContextType;
  readonly unarchiveOnReply: boolean;
}

interface DuplicateTerminalCallback {
  readonly outcome: "duplicate";
}

function shouldDispatchProjectRecall(args: {
  readonly threadProjectId: string | null;
  readonly threadMuted: boolean;
  readonly threadHidden: boolean;
}): boolean {
  return (
    args.threadProjectId !== null && !args.threadMuted && !args.threadHidden
  );
}

const finalizeTerminalChatEvent$ = command(
  async (
    { set },
    args: TerminalChatEventBaseArgs & {
      readonly touchedAt: Date;
      readonly recallAt: Date;
      readonly syncThroughSeqId: number;
      readonly activateThreadState: boolean;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const externalChannel = isExternalDeliveryContextType(
      args.inputContextType,
    );
    await set(
      touchChatThreadLastMessageAtIndependently$,
      args.threadId,
      {
        touchedAt: args.touchedAt,
        terminalAt: args.touchedAt,
        orgId: args.orgId,
        unarchive: args.activateThreadState && args.unarchiveOnReply,
        markRead: args.activateThreadState && externalChannel,
        userId: args.userId,
      },
      signal,
    );
    if (shouldDispatchProjectRecall(args)) {
      await set(dispatchProjectRecall$, args, args.recallAt, signal);
    }
    if (args.threadHidden) {
      return;
    }
    const target = { userId: args.userId, orgId: args.orgId };
    await set(
      publishChatThreadMessageCreated$,
      {
        ...target,
        threadId: args.threadId,
        syncThroughSeqId: args.syncThroughSeqId,
      },
      signal,
    );
    await set(publishThreadListChanged$, target);
    signal.throwIfAborted();
    // Both the Run's status and its terminal marker have committed.
    await set(publishChatIndicatorsChangedSafely$, target);
    signal.throwIfAborted();
    await set(publishChatDatabaseSignal$, target, "chatRunFinished", {
      threadId: args.threadId,
    });
    signal.throwIfAborted();
  },
);

/** The publication statement already appended any required fallback before
 * its marker. Only the winner can use the receipt for post-commit delivery. */
const completionDeliveryEvent$ = command(
  async (
    { set },
    args: TerminalChatCallbackPreparationArgs,
    signal: AbortSignal,
  ) => {
    if (!isExternalDeliveryContextType(args.inputContextType)) {
      return undefined;
    }
    const tx = set(writeDb$);
    const plan = canonicalDeliveryEventReadPlan(args.runId);
    const [event] = await tx
      .select(plan.columns)
      .from(chatEvents)
      .where(plan.condition)
      .orderBy(plan.order)
      .limit(plan.limit);
    signal.throwIfAborted();
    if (
      event ||
      args.inputContextType === null ||
      !Object.hasOwn(COMPLETION_FALLBACK_CONTEXT_TYPES, args.inputContextType)
    ) {
      return event?.id;
    }
    const fallback = integrationCompletionFallbackReadPlan(
      integrationCompletionFallbackEventIdForRun(args.runId),
    );
    const [existing] = await tx
      .select(fallback.columns)
      .from(chatEvents)
      .where(fallback.condition)
      .limit(fallback.limit);
    signal.throwIfAborted();
    if (!existing) {
      throw new Error("Missing integration completion fallback");
    }
    return existing.id;
  },
);

/** Child errors can contain private provider responses, SQL and parameters. */
function completedChatCallbackFailure(error: unknown) {
  const sqlState =
    error instanceof Error && error.cause instanceof DatabaseError
      ? safeSqlStateCode(error)
      : undefined;
  return {
    operation: "push",
    reason: sqlState
      ? "database_error"
      : error instanceof TypeError
        ? "type_error"
        : error instanceof SyntaxError
          ? "syntax_error"
          : error instanceof Error
            ? "error"
            : "non_error",
    ...(sqlState === undefined ? {} : { sqlState }),
  };
}

const runTerminalChatCallbackSideEffects$ = command(
  async (
    { get, set },
    args: {
      readonly runId: string;
      readonly chatThreadId: string;
      readonly userId: string;
      readonly orgId: string;
      readonly prompt: string;
      readonly result:
        | { status: "completed"; lastResultText?: string | null }
        | { status: "failed"; displayErrorMessage: string };
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const deferredSideEffects = args.result;
    const basePush = {
      runId: args.runId,
      status: deferredSideEffects.status,
      userId: args.userId,
      orgId: args.orgId,
      threadId: args.chatThreadId,
    };
    const title = args.prompt.slice(0, 60);
    const url = `/chats/${args.chatThreadId}`;
    if (deferredSideEffects.status === "completed") {
      const pushed = await settle(
        (async () => {
          const summaryStarted = performance.now();
          const summary = deferredSideEffects.lastResultText
            ? await generateChatNotificationSummary(
                await get(openRouterKey$),
                {
                  prompt: args.prompt,
                  resultText: deferredSideEffects.lastResultText,
                  runId: args.runId,
                },
                signal,
              )
            : null;
          log.debug("Push summary generated", {
            runId: args.runId,
            durationMs: performance.now() - summaryStarted,
          });
          signal.throwIfAborted();
          await set(
            sendUserPushNotifications$,
            {
              ...basePush,
              notification: {
                title,
                body: summary ?? "Your task is complete",
                url,
              },
            },
            signal,
          );
        })(),
        signal,
      );
      if (!pushed.ok) {
        const failures = [completedChatCallbackFailure(pushed.error)];
        // `cause` preserves the finite projection through Error serialization.
        const error = new AggregateError(
          failures,
          "Completed chat callback side effects failed",
          { cause: { failures } },
        );
        log.warn("Failed to process terminal chat callback side effects", {
          runId: args.runId,
          status: "completed",
          error: serializeError(error),
        });
      }
      return;
    }
    await tapError(
      set(
        sendUserPushNotifications$,
        {
          ...basePush,
          notification: {
            title,
            body: `Task failed: ${deferredSideEffects.displayErrorMessage.slice(0, 80)}`,
            url,
          },
        },
        signal,
      ),
      (error) => {
        log.warn("Failed to process terminal chat callback side effects", {
          runId: args.runId,
          status: "failed",
          error,
        });
      },
    );
  },
);

export interface QueuedChatPromptData {
  readonly threadId: string;
  readonly userId: string;
  readonly orgId: string;
  readonly queuedMessage: QueuedUserMessage;
}

type LocalPromptSource = "web" | "agent" | "proactive";

export type QueuedLaunchMaterial = {
  readonly integrationHeartbeat: IntegrationHeartbeatConfig | null;
} & (
  | { readonly triggerSource: LocalPromptSource; readonly channel?: never }
  | {
      readonly triggerSource: Exclude<
        QueuedUserMessageTriggerSource,
        LocalPromptSource
      >;
      readonly channel: QueuedAdmissionFailureChannel;
    }
);

interface QueuedAdmissionFailureDelivery {
  readonly chatThreadId: string;
  readonly userId: string;
  readonly orgId: string;
}

type QueuedAdmissionFailureChannel = QueuedAdmissionFailureDelivery &
  (
    | {
        readonly kind: "Slack";
        readonly target: SlackDeliveryTarget;
      }
    | { readonly kind: "Feishu"; readonly target: FeishuDeliveryTarget }
    | {
        readonly kind: "Teams";
        readonly target: TeamsDeliveryTarget;
      }
    | { readonly kind: "Discord"; readonly target: DiscordDeliveryTarget }
    | { readonly kind: "Wechat"; readonly target: WechatDeliveryTarget }
    | {
        readonly kind: "Telegram";
        readonly target: TelegramDeliveryTarget;
      }
    | {
        readonly kind: "Email";
        readonly target: EmailDeliveryTarget;
      }
    | {
        readonly kind: "AgentPhone";
        readonly target: AgentPhoneDeliveryTarget;
      }
  );

const sendQueuedAdmissionFailure$ = command(
  async (
    { set },
    channel: QueuedAdmissionFailureChannel,
    chatEventId: string,
    signal: AbortSignal,
  ): Promise<void> => {
    // Preserve acquisition before channel dispatch, without forwarding the DB.
    set(writeDb$);
    const { kind, target, chatThreadId, orgId, userId } = channel;
    const base = { chatThreadId, orgId, userId, chatEventId };
    switch (kind) {
      case "Slack": {
        return await set(
          deliverSlackChatAdmissionFailure$,
          { ...base, ...target },
          signal,
        );
      }
      case "Feishu": {
        return await set(
          deliverFeishuChatAdmissionFailure$,
          { ...base, target },
          signal,
        );
      }
      case "Teams": {
        return await set(
          deliverTeamsChatAdmissionFailure$,
          { ...base, target },
          signal,
        );
      }
      case "Discord": {
        return await set(sendDiscordChatReply$, { ...base, target }, signal);
      }
      case "Wechat": {
        await set(sendWechatChatReply$, { ...base, target }, signal);
        return;
      }
      case "Telegram": {
        return await set(
          deliverTelegramChatAdmissionFailure$,
          { ...base, target },
          signal,
        );
      }
      case "Email": {
        return await set(
          deliverEmailChatAdmissionFailure$,
          { ...base, target },
          signal,
        );
      }
      case "AgentPhone": {
        return await set(
          deliverAgentPhoneChatAdmissionFailure$,
          { ...base, target },
          signal,
        );
      }
    }
  },
);

const deliverQueuedAdmissionFailureToChannel$ = command(
  async (
    { set },
    channel: QueuedAdmissionFailureChannel,
    chatEventId: string,
    signal: AbortSignal,
  ): Promise<void> => {
    await tapError(
      set(sendQueuedAdmissionFailure$, channel, chatEventId, signal),
      (error) => {
        log.warn(
          `Failed to deliver canonical ${channel.kind} admission error`,
          {
            threadId: channel.chatThreadId,
            error,
          },
        );
      },
    );
    signal.throwIfAborted();
    if (channel.kind === "Wechat") {
      requestIO().hint(
        set(
          reconcileWechatThreadTyping$,
          { chatThreadId: channel.chatThreadId, target: channel.target },
          new AbortController().signal,
        ),
      );
    }
    if (channel.kind !== "Feishu") {
      return;
    }
    await tapError(
      set(clearCanonicalFeishuThinkingReaction$, channel.target, signal),
      (error) => {
        log.warn(
          `Failed to clear ${channel.kind} admission thinking reaction`,
          {
            threadId: channel.chatThreadId,
            error,
          },
        );
      },
    );
  },
);

/** The committed run's title and typing observations need no read plan. */
export interface QueuedPromptLaunchContext {
  readonly userId: string;
  readonly orgId: string;
  readonly threadId: string;
  readonly auxiliary:
    | {
        readonly kind: "inline";
        readonly title: boolean;
        readonly prompt: string;
        readonly incompleteRequests: readonly string[];
      }
    | { readonly kind: "tail"; readonly input: ChatLaunchTail }
    | { readonly kind: "skip" };
  readonly userMessage: ChatEventUserMessage;
  readonly channel?: QueuedAdmissionFailureChannel;
  readonly provisionalTitle?: string;
}

export const recordQueuedPromptRunLaunch$ = command(
  (
    { set },
    args: QueuedPromptLaunchContext,
    runId: string,
    signal: AbortSignal,
  ): void => {
    signal.throwIfAborted();
    const { threadId, channel } = args;
    if (args.auxiliary.kind === "tail") {
      publishChatLaunch(runId);
    } else if (args.auxiliary.kind === "inline") {
      const launched = { ...args, ...args.auxiliary, runId };
      if (args.auxiliary.title) {
        requestIO().join(
          set(generateAndPersistChatThreadTitle$, launched, signal),
        );
      }
      requestIO().join(set(estimateLaunchedRun$, launched, signal));
    }
    if (channel?.kind === "Discord") {
      set(scheduleDiscordRunTyping$, {
        runId,
        chatThreadId: threadId,
        target: channel.target,
      });
    }
    if (channel?.kind === "Wechat") {
      requestIO().hint(
        set(
          reconcileWechatThreadTyping$,
          { chatThreadId: threadId, target: channel.target },
          new AbortController().signal,
        ),
      );
    }
  },
);

interface TerminalChatCallbackPreparationArgs {
  readonly runId: string;
  readonly run: ChatRunInfo;
  readonly chatThread: ChatThreadForRunRow;
  readonly inputContextType: TerminalChatRunInputContextType;
  readonly unarchiveOnReply: boolean;
}

function terminalThreadEventScope(args: TerminalChatCallbackPreparationArgs) {
  return {
    runId: args.runId,
    threadId: args.chatThread.chatThreadId,
    userId: args.chatThread.userId,
    orgId: args.chatThread.orgId,

    threadProjectId: args.chatThread.projectId,
    threadMuted: args.chatThread.muted,
    threadHidden: args.chatThread.hidden,
    inputContextType: args.inputContextType,
    unarchiveOnReply: args.unarchiveOnReply,
  };
}

function buildTerminalChatCallbackWork(
  args: TerminalChatCallbackPreparationArgs,
  work: {
    readonly deliveryEventId: string | undefined;
    readonly runStatus: "completed" | "failed" | "cancelled";
    readonly failureReason: RunFailureReasonToken | null;
    readonly lastResultText: string | null;
    readonly deferredSideEffects: Extract<
      TerminalChatCallbackWork,
      { readonly outcome: "written" }
    >["deferredSideEffects"];
  },
): TerminalChatCallbackWork {
  return {
    outcome: "written",
    deliveryEventId: work.deliveryEventId,
    runFinishedEvent: {
      chatThreadId: args.chatThread.chatThreadId,
      runId: args.runId,
      runStatus: work.runStatus,
      failureReason: work.failureReason,
      lastResultText: work.lastResultText,
      sourceThreadTitle: args.chatThread.title,
      sourceAutonomyBudget: args.run.autonomyBudget,
    },
    deferredSideEffects: work.deferredSideEffects,
  };
}

const prepareCompletedTerminalChatCallbackWork$ = command(
  async (
    { set },
    args: TerminalChatCallbackPreparationArgs,
    signal: AbortSignal,
  ): Promise<TerminalChatCallbackWork> => {
    const marker = args.run.terminalEvent;
    if (!marker) {
      return { outcome: "duplicate" };
    }
    // The reply is the newest output message the Runner reported delivering.
    const lastResultText = await set(loadCompletedRunOutput$, {
      runId: args.runId,
      lastEventSequence: args.run.lastEventSequence,
    });
    signal.throwIfAborted();
    requestIO().telemetry(
      tapError(
        set(recordLastEventToComplete$, args.runId, args.run.completedAt),
        (error) => {
          log.warn("Failed to record last_event_to_complete", {
            runId: args.runId,
            error,
          });
        },
      ),
    );
    const deliveryEventId = await set(completionDeliveryEvent$, args, signal);
    await set(
      finalizeTerminalChatEvent$,
      {
        ...terminalThreadEventScope(args),
        touchedAt: marker.createdAt,
        recallAt: marker.createdAt,
        syncThroughSeqId: marker.seqId,
        activateThreadState: true,
      },
      signal,
    );
    signal.throwIfAborted();
    return buildTerminalChatCallbackWork(args, {
      deliveryEventId,
      runStatus: "completed",
      failureReason: null,
      lastResultText,
      deferredSideEffects: {
        status: "completed",
        run: args.run,
        lastResultText,
      },
    });
  },
);

const prepareFailedTerminalChatCallbackWork$ = command(
  async (
    { set },
    args: TerminalChatCallbackPreparationArgs,
    signal: AbortSignal,
  ): Promise<TerminalChatCallbackWork> => {
    const runStatus = args.run.status === "cancelled" ? "cancelled" : "failed";
    const displayErrorMessage =
      args.run.terminalEvent?.message ??
      (await set(
        formatRunErrorForRunOwner$,
        {
          externalSurface: isExternalDeliveryContextType(args.inputContextType),
          runSnapshot: {
            status: args.run.status,
            modelProvider: args.run.modelProvider,
            modelRuntimeProvider: args.run.modelRuntimeProvider,
            failureReason: args.run.failureReason,
            selectedModel: args.run.selectedModel,
          },
        },
        signal,
      ));
    signal.throwIfAborted();
    const failureReason =
      runStatus === "cancelled" ? null : publicChatFailureReason(args.run);
    // A rejected launch has no completion webhook. It still appends here.
    const event =
      args.run.terminalEvent !== undefined || failureReason === null
        ? args.run.terminalEvent
        : parseRawRows(
            chatEventCommandResultSchema,
            await set(writeDb$).execute(
              chatEventInsertSql(
                {
                  chatThreadId: args.chatThread.chatThreadId,
                  eventType: "run.failed",
                  content: displayErrorMessage,
                  runId: args.runId,
                  failureReason,
                },
                "run-lifecycle",
              ),
            ),
          )[0];
    signal.throwIfAborted();
    if (!event) {
      return { outcome: "duplicate" };
    }
    await set(
      finalizeTerminalChatEvent$,
      {
        ...terminalThreadEventScope(args),
        touchedAt: event.createdAt,
        recallAt: event.createdAt,
        syncThroughSeqId: event.seqId,
        activateThreadState: runStatus === "failed",
      },
      signal,
    );
    signal.throwIfAborted();
    return buildTerminalChatCallbackWork(args, {
      deliveryEventId: event.id,
      runStatus,
      failureReason,
      // Failed runs surface their error separately; patterns only ever
      // match assistant output, so terminal errors carry no matchable text.
      lastResultText: null,
      deferredSideEffects: {
        status: "failed",
        run: args.run,
        displayErrorMessage,
      },
    });
  },
);

const clearTerminalIntegrationStatus$ = command(
  async (
    { set },
    channel: QueuedAdmissionFailureChannel | undefined,
    signal: AbortSignal,
  ): Promise<void> => {
    if (!channel) {
      return;
    }
    switch (channel.kind) {
      case "Wechat": {
        await set(
          reconcileWechatThreadTyping$,
          { chatThreadId: channel.chatThreadId, target: channel.target },
          signal,
        );
        return;
      }
      case "Slack": {
        await tapError(
          set(
            clearCanonicalSlackThreadStatusIfIdle$,
            {
              chatThreadId: channel.chatThreadId,
              channelId: channel.target.channelId,
              threadTs: channel.target.threadTs,
              workspaceId: channel.target.workspaceId,
              ...(channel.target.routeThreadTs
                ? { routeThreadTs: channel.target.routeThreadTs }
                : {}),
            },
            signal,
          ),
          (error) => {
            log.warn("Failed to clear canonical Slack thread status", {
              chatThreadId: channel.chatThreadId,
              error,
            });
          },
        );
        signal.throwIfAborted();
        return;
      }
      case "Feishu": {
        await tapError(
          set(clearCanonicalFeishuThinkingReaction$, channel.target, signal),
          (error) => {
            log.warn("Failed to clear canonical Feishu thinking reaction", {
              messageId: channel.target.messageId,
              error,
            });
          },
        );
        signal.throwIfAborted();
        return;
      }
      default: {
        return;
      }
    }
  },
);

/** Channel deliveries are attempted once; a failure is only logged. */
const dispatchCanonicalChannelDelivery$ = command(
  async (
    { set },
    args: {
      readonly runId: string;
      readonly status: "completed" | "failed";
      readonly chatEventId: string | undefined;
      readonly channel: QueuedAdmissionFailureChannel | undefined;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const { channel, chatEventId, runId, status } = args;
    if (!channel || !chatEventId) {
      return;
    }
    const settled = await settle(
      set(
        sendCanonicalChannelDelivery$,
        { runId, status, chatEventId, channel },
        signal,
      ),
      signal,
    );
    if (!settled.ok) {
      log.error(`Failed to finalize canonical ${channel.kind} delivery`, {
        runId,
        chatEventId,
        error: settled.error,
      });
    }
  },
);

const sendCanonicalChannelDelivery$ = command(
  (
    { set },
    args: {
      readonly runId: string;
      readonly status: "completed" | "failed";
      readonly chatEventId: string;
      readonly channel: QueuedAdmissionFailureChannel;
    },
    signal: AbortSignal,
  ): Promise<unknown> => {
    const { channel, chatEventId, runId, status } = args;
    const owner = {
      userId: channel.userId,
      orgId: channel.orgId,
      chatThreadId: channel.chatThreadId,
      chatEventId,
    };
    switch (channel.kind) {
      case "Slack": {
        return set(
          dispatchSlackChatDeliveryOnce$,
          { runId, chatEventId, target: channel.target },
          signal,
        );
      }
      case "Feishu": {
        return set(
          dispatchFeishuChatDeliveryOnce$,
          { runId, chatEventId, target: channel.target },
          signal,
        );
      }
      case "Teams": {
        return set(
          dispatchTeamsChatDeliveryOnce$,
          { runId, chatEventId, target: channel.target },
          signal,
        );
      }
      case "Telegram": {
        return set(
          dispatchTelegramChatDeliveryOnce$,
          { runId, chatEventId, target: channel.target, status },
          signal,
        );
      }
      case "Email": {
        return set(
          deliverEmailChatAdmissionFailure$,
          { ...owner, target: channel.target },
          signal,
        );
      }
      case "AgentPhone": {
        return set(
          dispatchAgentPhoneChatDeliveryOnce$,
          { runId, chatEventId, target: channel.target, status },
          signal,
        );
      }
      case "Wechat": {
        return set(
          sendWechatChatReply$,
          { ...owner, target: channel.target },
          signal,
        );
      }
      case "Discord": {
        return set(
          sendDiscordChatReply$,
          { ...owner, target: channel.target },
          signal,
        );
      }
    }
  },
);

const finishTerminalChatCallbackAfterProjection$ = command(
  async (
    { set },
    args: {
      readonly runId: string;
      readonly callbackStatus: "completed" | "failed";
      readonly work: TerminalChatCallbackWork;
      readonly chatThread: ChatThreadForRunRow;
      readonly inputContextType: TerminalChatRunInputContextType;
      readonly deliveryChannel: QueuedAdmissionFailureChannel | undefined;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const { work } = args;
    if (work.outcome === "duplicate") {
      return;
    }

    const result = work.deferredSideEffects;
    if (
      result.status === "completed" &&
      result.run.titleOnCompletion &&
      args.chatThread.title &&
      result.lastResultText
    ) {
      requestIO().join(
        set(
          generateAndPersistChatThreadTitle$,
          {
            threadId: args.chatThread.chatThreadId,
            userId: args.chatThread.userId,
            orgId: args.chatThread.orgId,
            provisionalTitle: args.chatThread.title,
            reply: result.lastResultText,
          },
          signal,
        ),
      );
    }

    await withAsyncCleanup(
      () => {
        return set(
          dispatchCanonicalChannelDelivery$,
          {
            runId: args.runId,
            status: args.callbackStatus,
            chatEventId: work.deliveryEventId,
            channel: args.deliveryChannel,
          },
          signal,
        );
      },
      async () => {
        // Always clear the indicator, including a rejected delivery.
        await bestEffort(
          set(
            clearTerminalIntegrationStatus$,
            args.deliveryChannel,
            new AbortController().signal,
          ),
        );
      },
    );
    signal.throwIfAborted();

    await set(
      dispatchConfiguredChatRunFinishedEvent$,
      work.runFinishedEvent,
      signal,
    );
    signal.throwIfAborted();

    // Hidden threads never need a push summary. Mute and archive state can
    // change during generation, so delivery still checks the current thread.
    // Channel failures must not fall back to client push.
    if (
      args.chatThread.hidden ||
      isExternalDeliveryContextType(args.inputContextType)
    ) {
      return;
    }

    // Terminal chat events commit at most once per run, so push runs at most once.
    requestIO().join(
      set(
        runTerminalChatCallbackSideEffects$,
        {
          runId: args.runId,
          chatThreadId: args.chatThread.chatThreadId,
          userId: args.chatThread.userId,
          orgId: args.chatThread.orgId,
          prompt: work.deferredSideEffects.run.prompt,
          result: work.deferredSideEffects,
        },
        signal,
      ),
    );
  },
);

export const handleChatTerminalRun$ = command(
  async (
    { set },
    args: {
      readonly runId: string;
      readonly status: "completed" | "failed";
      readonly runSnapshot?: TerminalRunCallbackSnapshot;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    set(writeDb$);
    const { runId, status: callbackStatus, runSnapshot } = args;

    let deliveryChannel: QueuedAdmissionFailureChannel | undefined;
    const prepared = await settle(
      (async () => {
        const context = await set(
          loadTerminalChatCallbackContext$,
          {
            runId,
            callbackStatus,
            ...(runSnapshot ? { runSnapshot } : {}),
          },
          signal,
        );
        if (context.kind !== "ready") {
          return null;
        }
        const { run, chatThread, inputContextType, inputContextId } = context;
        const externalChannel = isExternalDeliveryContextType(inputContextType);
        if (externalChannel) {
          deliveryChannel = await set(
            loadChannelForChatEvent$,
            {
              id: runId,
              chatThreadId: chatThread.chatThreadId,
              orgId: chatThread.orgId,
              userId: chatThread.userId,
              contextType: inputContextType,
              ...(inputContextId ? { contextId: inputContextId } : {}),
              phase: "terminal",
            },
            signal,
          );
          signal.throwIfAborted();
        }
        // Resolve rollout before changing archive state.
        const unarchiveOnReply =
          !externalChannel ||
          (chatThread.archived &&
            !chatThread.muted &&
            run.status !== "cancelled" &&
            isFeatureEnabled(
              FeatureSwitchKey.UnarchiveIntegrationReplies,
              await set(
                loadUserFeatureSwitchContext$,
                chatThread.orgId,
                chatThread.userId,
                signal,
              ),
            ));
        const preparation = {
          runId,
          run,
          chatThread,
          inputContextType,
          unarchiveOnReply,
        };
        const work = await (run.status === "completed"
          ? set(prepareCompletedTerminalChatCallbackWork$, preparation, signal)
          : set(prepareFailedTerminalChatCallbackWork$, preparation, signal));
        return { work, chatThread, inputContextType, deliveryChannel };
      })(),
      signal,
    );
    if (!prepared.ok) {
      const cleared = await settleIncludingAbort(
        set(clearTerminalIntegrationStatus$, deliveryChannel, signal),
      );
      signal.throwIfAborted();
      if (!cleared.ok) {
        log.error(
          "Failed to clear integration status after terminal callback error",
          { runId, error: cleared.error },
        );
      }
      throw prepared.error;
    }
    if (!prepared.value) {
      return;
    }
    await set(
      finishTerminalChatCallbackAfterProjection$,
      { runId, callbackStatus, ...prepared.value },
      signal,
    );
  },
);

type QueuedRejectionHead = Pick<
  ChatQueueHeadContext,
  "id" | "chatThreadId" | "orgId" | "userId" | "contextType"
>;

/** Data for a static delivery command; it never captures a Store. */
export type QueuedPromptRejectionTarget =
  | { readonly kind: "source"; readonly head: QueuedRejectionHead }
  | {
      readonly kind: "channel";
      readonly channel: QueuedAdmissionFailureChannel;
    };

type ResolvedChannelTarget =
  | { readonly kind: "Slack"; readonly target: SlackDeliveryTarget }
  | { readonly kind: "Feishu"; readonly target: FeishuDeliveryTarget }
  | { readonly kind: "Teams"; readonly target: TeamsDeliveryTarget }
  | { readonly kind: "Discord"; readonly target: DiscordDeliveryTarget }
  | { readonly kind: "Wechat"; readonly target: WechatDeliveryTarget }
  | { readonly kind: "Telegram"; readonly target: TelegramDeliveryTarget }
  | { readonly kind: "Email"; readonly target: EmailDeliveryTarget }
  | { readonly kind: "AgentPhone"; readonly target: AgentPhoneDeliveryTarget };

const loadChannelForChatEvent$ = command(
  async (
    { get, set },
    head: {
      readonly id: string;
      readonly chatThreadId: string;
      readonly orgId: string;
      readonly userId: string;
      readonly contextType: string | null;
      readonly contextId?: string;
      readonly phase: "queued-rejection" | "terminal";
    },
    signal: AbortSignal,
  ): Promise<QueuedAdmissionFailureChannel | undefined> => {
    const owner = {
      chatThreadId: head.chatThreadId,
      orgId: head.orgId,
      userId: head.userId,
    };
    const source = {
      ...owner,
      eventId: head.id,
      ...(head.contextId ? { contextId: head.contextId } : {}),
    };
    signal.throwIfAborted();
    let resolved: ResolvedChannelTarget | undefined;
    switch (head.contextType) {
      case "slack": {
        const target = await get(createSlackQueuedDelivery(source));
        signal.throwIfAborted();
        resolved = target ? { kind: "Slack", target } : undefined;
        break;
      }
      case "feishu": {
        const context = await get(createFeishuLaunchContext(source));
        signal.throwIfAborted();
        resolved = context
          ? { kind: "Feishu", target: feishuDeliveryFromContext(context) }
          : undefined;
        break;
      }
      case "teams": {
        const target = await get(createTeamsQueuedDelivery(source));
        signal.throwIfAborted();
        resolved = target ? { kind: "Teams", target } : undefined;
        break;
      }
      case "discord": {
        const target = await set(
          head.phase === "terminal"
            ? loadDiscordDeliveryTarget$
            : loadDiscordQueuedDelivery$,
          source,
          signal,
        );
        resolved = target ? { kind: "Discord", target } : undefined;
        break;
      }
      case "wechat": {
        const target = await set(loadWechatQueuedDelivery$, source, signal);
        resolved = target ? { kind: "Wechat", target } : undefined;
        break;
      }
      case "telegram": {
        const target = await get(createTelegramQueuedDelivery(source));
        signal.throwIfAborted();
        resolved = target ? { kind: "Telegram", target } : undefined;
        break;
      }
      case "email": {
        const target = await get(createEmailQueuedDelivery(source));
        signal.throwIfAborted();
        resolved = target ? { kind: "Email", target } : undefined;
        break;
      }
      case "agentphone": {
        const target = await get(createAgentPhoneQueuedDelivery(source));
        signal.throwIfAborted();
        resolved = target ? { kind: "AgentPhone", target } : undefined;
        break;
      }
      default: {
        return undefined;
      }
    }
    return resolved ? { ...owner, ...resolved } : undefined;
  },
);

export const deliverQueuedPromptRejection$ = command(
  async (
    { set },
    target: QueuedPromptRejectionTarget,
    assistantEventId: string,
    signal: AbortSignal,
  ): Promise<void> => {
    const channel =
      target.kind === "source"
        ? await set(
            loadChannelForChatEvent$,
            { ...target.head, phase: "queued-rejection" },
            signal,
          )
        : target.channel;
    if (channel) {
      await set(
        deliverQueuedAdmissionFailureToChannel$,
        channel,
        assistantEventId,
        signal,
      );
    }
  },
);
