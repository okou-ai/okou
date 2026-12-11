import {
  publishChatThreadMessageCreated$,
  projectCommittedChatThreadSearch$,
} from "./chat-event-publication.service";
import { deliverEmailChatAdmissionFailure$ } from "./internal-email-chat-run-callback.service";
import { loadWechatQueuedDelivery$ } from "./wechat-context.service";
import { reconcileWechatThreadTyping$ } from "./wechat-thread-typing.service";
import { sendWechatChatReply$ } from "./wechat-delivery.service";
import { writeDb$ } from "../external/db";
import { recordLastEventToComplete$ } from "./internal-chat-run-output-timing.service";
import { clearCanonicalSlackThreadStatusIfIdle$ } from "./canonical-slack-thread-status.service";
import {
  insertAssistantEvents$,
  touchChatThreadLastMessageAtIndependently$,
} from "./chat-event-shared.service";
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

import { publicProviderBalanceFailureReason } from "@okouai/api-contracts/contracts/run-balance-errors";
import {
  normalizeRunFailureReason,
  type RunFailureReasonToken,
} from "@okouai/api-contracts/contracts/run-failure-reasons";
import { serializeError } from "@okouai/core/log-utils";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { command } from "ccstate";
import { DatabaseError } from "pg";

import { logger } from "../../lib/log";
import { safeSqlStateCode } from "../../lib/pg-errors";
import { nowDate } from "../../lib/time";
import { waitUntil } from "../context/wait-until";
import {
  publishChatIndicatorsChangedSafely,
  publishThreadListChangedSafely,
} from "../external/realtime";
import { settle, settleIncludingAbort, tapError } from "../utils";
import type { AgentPhoneDeliveryTarget } from "./agentphone-chat-callback-payload";
import { createAgentPhoneQueuedDelivery } from "./agentphone-queued-launch-context.service";
import { integrationCompletionFallbackEventIdForRun } from "./assistant-event-id";
import {
  type CompletedRunOutput,
  loadCompletedRunOutput$,
} from "./chat-event-row-read.service";
import {
  assistantErrorEventInsertSql,
  runLifecycleMarkerInsertSql,
  integrationCompletionFallbackInsertSql,
} from "./chat-event.service";
import type {
  ChatQueueHeadContext,
  ChatQueueHeadRejection,
} from "./chat-queue-run-assembly";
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
import {
  generateChatNotificationSummary,
  generateAndPersistChatThreadTitle$,
} from "./chat-title.service";
import { estimateLaunchedRun$ } from "./run-estimate.service";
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

interface QueuedIntegrationDeliveries {
  readonly slackDelivery?: SlackDeliveryTarget;
  readonly feishuDelivery?: FeishuDeliveryTarget;
  readonly teamsDelivery?: TeamsDeliveryTarget;
  readonly discordDelivery?: DiscordDeliveryTarget;
  readonly wechatDelivery?: WechatDeliveryTarget;
  readonly telegramDelivery?: TelegramDeliveryTarget;
  readonly emailDelivery?: EmailDeliveryTarget;
  readonly agentphoneDelivery?: AgentPhoneDeliveryTarget;
}

type CompletedChatCallbackResult =
  | {
      readonly outcome: "written";
      readonly lastResultText: string | null;
      readonly deliveryEventId: string | undefined;
    }
  | DuplicateTerminalCallback;

type FailedChatCallbackResult =
  | {
      readonly outcome: "written";
      readonly displayErrorMessage: string;
      readonly failureReason: RunFailureReasonToken | null;
      readonly deliveryEventId: string;
    }
  | DuplicateTerminalCallback;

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

function isExternalDeliveryContextType(
  contextType: TerminalChatRunInputContextType,
): boolean {
  switch (contextType) {
    case "slack":
    case "feishu":
    case "teams":
    case "discord":
    case "wechat":
    case "telegram":
    case "email":
    case "agentphone": {
      return true;
    }
    default: {
      return false;
    }
  }
}

function prefersResultFallbackForContextType(
  contextType: TerminalChatRunInputContextType,
): boolean {
  switch (contextType) {
    case "slack":
    case "teams":
    case "discord":
    case "wechat":
    case "telegram":
    case "email":
    case "agentphone": {
      return true;
    }
    default: {
      return false;
    }
  }
}

function requiresIntegrationCompletionFallback(
  contextType: TerminalChatRunInputContextType,
  event: "completed" | "cancelled",
): boolean {
  if (event !== "completed") {
    return false;
  }
  switch (contextType) {
    case "teams":
    case "discord":
    case "wechat":
    case "telegram":
    case "email":
    case "agentphone": {
      return true;
    }
    default: {
      return false;
    }
  }
}

const publishAssistantErrorEventSignals$ = command(
  async (
    { set },
    args: {
      readonly userId: string;
      readonly orgId: string;
      readonly threadId: string;
      readonly threadHidden: boolean;
      readonly syncThroughSeqId?: number;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    if (args.threadHidden) {
      return;
    }
    await set(
      publishChatThreadMessageCreated$,
      {
        userId: args.userId,
        orgId: args.orgId,
        threadId: args.threadId,
        ...(args.syncThroughSeqId !== undefined
          ? { syncThroughSeqId: args.syncThroughSeqId }
          : {}),
      },
      signal,
    );
    await publishThreadListChangedSafely({
      userId: args.userId,
      orgId: args.orgId,
    });
    signal.throwIfAborted();
    // The Run's terminal status committed before its callback wrote this marker.
    await publishChatIndicatorsChangedSafely({
      userId: args.userId,
      orgId: args.orgId,
    });
    signal.throwIfAborted();
  },
);

const publishRunLifecycleMarkerSignals$ = command(
  async (
    { set },
    args: {
      readonly userId: string;
      readonly orgId: string;
      readonly threadId: string;
      readonly threadHidden: boolean;
      readonly syncThroughSeqId?: number;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    if (args.threadHidden) {
      return;
    }
    await set(
      publishChatThreadMessageCreated$,
      {
        userId: args.userId,
        orgId: args.orgId,
        threadId: args.threadId,
        ...(args.syncThroughSeqId !== undefined
          ? { syncThroughSeqId: args.syncThroughSeqId }
          : {}),
      },
      signal,
    );
    await publishThreadListChangedSafely({
      userId: args.userId,
      orgId: args.orgId,
    });
    signal.throwIfAborted();
    // The Run's terminal status committed before its callback wrote this marker.
    await publishChatIndicatorsChangedSafely({
      userId: args.userId,
      orgId: args.orgId,
    });
    signal.throwIfAborted();
  },
);

interface AssistantErrorEventArgs {
  readonly runId: string;
  readonly threadId: string;
  readonly userId: string;
  readonly orgId: string;
  readonly threadArchived: boolean;
  readonly threadProjectId: string | null;
  readonly threadMuted: boolean;
  readonly threadHidden: boolean;
  readonly lifecycleEvent: "failed" | "cancelled";
  readonly failureReason: RunFailureReasonToken | null;
  readonly displayErrorMessage: string;
  readonly inputContextType: TerminalChatRunInputContextType;
}

interface DuplicateTerminalCallback {
  readonly outcome: "duplicate";
}

function assistantErrorEventTouchOptions(
  args: AssistantErrorEventArgs,
  markerCreatedAt: Date,
) {
  const externalChannel = isExternalDeliveryContextType(args.inputContextType);
  return {
    touchedAt: markerCreatedAt,
    terminalAt: markerCreatedAt,
    orgId: args.orgId,
    unarchive: args.lifecycleEvent === "failed" && !externalChannel,
    markRead: args.lifecycleEvent === "failed" && externalChannel,
    threadSnapshot: {
      id: args.threadId,
      userId: args.userId,
      archived: args.threadArchived,
      hidden: args.threadHidden,
    },
  };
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

function resolvedErrorFailureReason(
  lifecycleEvent: "failed" | "cancelled",
  inputFailureReason: RunFailureReasonToken | null,
): RunFailureReasonToken | null {
  if (lifecycleEvent === "cancelled") {
    return null;
  }
  return normalizeRunFailureReason(inputFailureReason);
}

const insertAssistantErrorEvent$ = command(
  async (
    { set },
    input: AssistantErrorEventArgs,
    signal: AbortSignal,
  ): Promise<FailedChatCallbackResult> => {
    const database = set(writeDb$);
    const { displayErrorMessage } = input;
    signal.throwIfAborted();
    const insertedEvent =
      parseRawRows(
        chatEventCommandResultSchema,
        await database.execute(
          assistantErrorEventInsertSql(input, displayErrorMessage),
        ),
      )[0] ?? null;
    signal.throwIfAborted();
    if (!insertedEvent) {
      return { outcome: "duplicate" };
    }
    const failureReason = resolvedErrorFailureReason(
      input.lifecycleEvent,
      input.failureReason,
    );

    await set(
      touchChatThreadLastMessageAtIndependently$,
      input.threadId,
      assistantErrorEventTouchOptions(input, insertedEvent.createdAt),
      signal,
    );
    if (shouldDispatchProjectRecall(input)) {
      await set(dispatchProjectRecall$, input, insertedEvent.createdAt, signal);
    }
    await set(
      publishAssistantErrorEventSignals$,
      { ...input, syncThroughSeqId: insertedEvent.seqId },
      signal,
    );
    signal.throwIfAborted();
    return {
      outcome: "written",
      displayErrorMessage,
      failureReason,
      deliveryEventId: insertedEvent.id,
    };
  },
);

interface RunLifecycleMarkerArgs {
  readonly runId: string;
  readonly threadId: string;
  readonly userId: string;
  readonly orgId: string;
  readonly threadArchived: boolean;
  readonly threadProjectId: string | null;
  readonly threadMuted: boolean;
  readonly threadHidden: boolean;
  readonly event: "completed" | "cancelled";
  readonly inputContextType: TerminalChatRunInputContextType;
}

function runLifecycleMarkerTouchOptions(
  args: RunLifecycleMarkerArgs,
  markerCreatedAt: Date,
) {
  const externalChannel = isExternalDeliveryContextType(args.inputContextType);
  return {
    touchedAt: markerCreatedAt,
    terminalAt: markerCreatedAt,
    orgId: args.orgId,
    unarchive: args.event === "completed" && !externalChannel,
    markRead: args.event === "completed" && externalChannel,
    threadSnapshot: {
      id: args.threadId,
      userId: args.userId,
      archived: args.threadArchived,
      hidden: args.threadHidden,
    },
  };
}

const insertRunLifecycleMarker$ = command(
  async (
    { set },
    args: RunLifecycleMarkerArgs,
    signal: AbortSignal,
  ): Promise<
    | DuplicateTerminalCallback
    | {
        readonly outcome: "written";
        readonly deliveryEventId: string | undefined;
      }
  > => {
    signal.throwIfAborted();
    const markerCreatedAt = nowDate();
    const tx = set(writeDb$);
    const input = { ...args };
    const inserted = await (async () => {
      const canonicalReadEnabled = isExternalDeliveryContextType(
        input.inputContextType,
      );
      let deliveryEvent = await (async () => {
        if (!canonicalReadEnabled) {
          return undefined;
        }
        const plan = canonicalDeliveryEventReadPlan(input.runId);
        const [event] = await tx
          .select(plan.columns)
          .from(chatEvents)
          .where(plan.condition)
          .orderBy(plan.order)
          .limit(plan.limit);
        return event;
      })();
      if (
        !deliveryEvent &&
        requiresIntegrationCompletionFallback(
          input.inputContextType,
          input.event,
        )
      ) {
        const eventId = integrationCompletionFallbackEventIdForRun(input.runId);
        const insertedFallback =
          parseRawRows(
            chatEventCommandResultSchema,
            await tx.execute(
              integrationCompletionFallbackInsertSql(eventId, {
                runId: input.runId,
                threadId: input.threadId,
                createdAt: markerCreatedAt,
              }),
            ),
          )[0] ?? null;
        if (insertedFallback) {
          deliveryEvent = { id: insertedFallback.id };
        } else {
          const plan = integrationCompletionFallbackReadPlan(eventId);
          const [existing] = await tx
            .select(plan.columns)
            .from(chatEvents)
            .where(plan.condition)
            .limit(plan.limit);
          if (!existing) {
            throw new Error(
              "Failed to persist integration completion fallback",
            );
          }
          deliveryEvent = existing;
        }
      }
      const marker =
        parseRawRows(
          chatEventCommandResultSchema,
          await tx.execute(runLifecycleMarkerInsertSql(input, markerCreatedAt)),
        )[0] ?? null;
      if (!marker) {
        return null;
      }
      return {
        markerCreatedAt: marker.createdAt,
        markerSeqId: marker.seqId,
        deliveryEventId: deliveryEvent?.id,
      };
    })();
    signal.throwIfAborted();
    if (!inserted) {
      return { outcome: "duplicate" };
    }
    await set(
      touchChatThreadLastMessageAtIndependently$,
      args.threadId,
      runLifecycleMarkerTouchOptions(args, markerCreatedAt),
      signal,
    );
    if (shouldDispatchProjectRecall(args)) {
      await set(dispatchProjectRecall$, args, inserted.markerCreatedAt, signal);
    }
    await set(
      publishRunLifecycleMarkerSignals$,
      { ...args, syncThroughSeqId: inserted.markerSeqId },
      signal,
    );
    signal.throwIfAborted();
    return {
      outcome: "written",
      deliveryEventId: inserted.deliveryEventId,
    };
  },
);

const materializeCompletedChatResult$ = command(
  async (
    { set },
    args: {
      readonly runId: string;
      readonly chatThread: ChatThreadForRunRow;
      readonly output: CompletedRunOutput;
      readonly preferResultFallback: boolean;
    },
    signal: AbortSignal,
  ): Promise<string | null> => {
    const { latestAssistant, resultFallback } = args.output;
    const shouldInsertResultFallback =
      resultFallback !== null &&
      (latestAssistant === null ||
        (args.preferResultFallback &&
          resultFallback.sequenceNumber > latestAssistant.sequenceNumber &&
          resultFallback.content !== latestAssistant.content));
    if (shouldInsertResultFallback) {
      const inserted = await set(
        insertAssistantEvents$,
        {
          runId: args.runId,
          threadId: args.chatThread.chatThreadId,
          userId: args.chatThread.userId,
          orgId: args.chatThread.orgId,
          items: [
            {
              eventType: "output.message",
              runEventSequenceNumber: resultFallback.sequenceNumber,
              content: resultFallback.content,
              runEventId: `callback:${resultFallback.sequenceNumber}`,
            },
          ],
        },
        signal,
      );
      if (inserted > 0) {
        waitUntil(
          set(
            projectCommittedChatThreadSearch$,
            {
              userId: args.chatThread.userId,
              orgId: args.chatThread.orgId,
              threadId: args.chatThread.chatThreadId,
            },
            signal,
          ),
        );
      }
      signal.throwIfAborted();
      return resultFallback.content;
    }
    return latestAssistant?.content ?? null;
  },
);

const handleCompletedChatCallback$ = command(
  async (
    { set },
    args: {
      readonly runId: string;
      readonly run: ChatRunInfo;
      readonly chatThread: ChatThreadForRunRow;
      readonly inputContextType: TerminalChatRunInputContextType;
    },
    signal: AbortSignal,
  ): Promise<CompletedChatCallbackResult> => {
    const output = await set(loadCompletedRunOutput$, {
      runId: args.runId,
      lastEventSequence: args.run.lastEventSequence,
    });
    signal.throwIfAborted();

    const lastResultText = await set(
      materializeCompletedChatResult$,
      {
        runId: args.runId,
        chatThread: args.chatThread,
        output,
        preferResultFallback: prefersResultFallbackForContextType(
          args.inputContextType,
        ),
      },
      signal,
    );
    signal.throwIfAborted();

    waitUntil(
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

    const inserted = await set(
      insertRunLifecycleMarker$,
      {
        runId: args.runId,
        threadId: args.chatThread.chatThreadId,
        userId: args.chatThread.userId,
        orgId: args.chatThread.orgId,
        threadArchived: args.chatThread.archived,
        threadProjectId: args.chatThread.projectId,
        threadMuted: args.chatThread.muted,
        threadHidden: args.chatThread.hidden,
        event: "completed",
        inputContextType: args.inputContextType,
      },
      signal,
    );
    signal.throwIfAborted();
    waitUntil(
      set(
        projectCommittedChatThreadSearch$,
        {
          userId: args.chatThread.userId,
          orgId: args.chatThread.orgId,
          threadId: args.chatThread.chatThreadId,
        },
        signal,
      ),
    );
    if (inserted.outcome === "duplicate") {
      return inserted;
    }

    return {
      lastResultText,
      outcome: inserted.outcome,
      deliveryEventId: inserted.deliveryEventId,
    };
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

const runCompletedChatCallbackSideEffects$ = command(
  async (
    { set },
    args: {
      readonly runId: string;
      readonly run: ChatRunInfo;
      readonly chatThread: ChatThreadForRunRow;
      readonly lastResultText: string | null;
      readonly sendClientPush: boolean;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const pushStep = (async () => {
      if (!args.sendClientPush) {
        return;
      }
      const summaryStarted = performance.now();
      let summary: string | null = null;
      if (args.lastResultText) {
        summary = await generateChatNotificationSummary(
          {
            prompt: args.run.prompt,
            resultText: args.lastResultText,
            runId: args.runId,
          },
          signal,
        );
      }

      log.debug("Push summary generated", {
        runId: args.runId,
        durationMs: performance.now() - summaryStarted,
      });
      signal.throwIfAborted();
      await set(
        sendUserPushNotifications$,
        {
          runId: args.runId,
          status: "completed",
          userId: args.chatThread.userId,
          orgId: args.chatThread.orgId,
          threadId: args.chatThread.chatThreadId,
          notification: {
            title: args.run.prompt.slice(0, 60),
            body: summary ?? "Your task is complete",
            url: `/chats/${args.chatThread.chatThreadId}`,
          },
        },
        signal,
      );
    })();

    const pushed = await settle(pushStep, signal);
    if (!pushed.ok) {
      const failures = [completedChatCallbackFailure(pushed.error)];
      // `cause` preserves the finite projection through Error serialization.
      throw new AggregateError(
        failures,
        "Completed chat callback side effects failed",
        { cause: { failures } },
      );
    }
  },
);

const handleFailedChatCallback$ = command(
  async (
    { set },
    args: {
      readonly runId: string;
      readonly run: ChatRunInfo;
      readonly chatThread: ChatThreadForRunRow;
      readonly failureReason: RunFailureReasonToken | null;
      readonly lifecycleEvent: "failed" | "cancelled";
      readonly inputContextType: TerminalChatRunInputContextType;
    },
    signal: AbortSignal,
  ): Promise<FailedChatCallbackResult> => {
    const lifecycleEvent = args.lifecycleEvent;
    const displayErrorMessage = await set(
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
    );
    signal.throwIfAborted();
    const result = await set(
      insertAssistantErrorEvent$,
      {
        runId: args.runId,
        threadId: args.chatThread.chatThreadId,
        userId: args.chatThread.userId,
        orgId: args.chatThread.orgId,
        threadArchived: args.chatThread.archived,
        threadProjectId: args.chatThread.projectId,
        threadMuted: args.chatThread.muted,
        threadHidden: args.chatThread.hidden,
        lifecycleEvent,
        failureReason: args.failureReason,
        displayErrorMessage,
        inputContextType: args.inputContextType,
      },
      signal,
    );
    waitUntil(
      set(
        projectCommittedChatThreadSearch$,
        {
          userId: args.chatThread.userId,
          orgId: args.chatThread.orgId,
          threadId: args.chatThread.chatThreadId,
        },
        signal,
      ),
    );
    return result;
  },
);

const runFailedChatCallbackSideEffects$ = command(
  async (
    { set },
    args: {
      readonly runId: string;
      readonly run: ChatRunInfo;
      readonly chatThread: ChatThreadForRunRow;
      readonly displayErrorMessage: string;
      readonly sendClientPush: boolean;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    if (!args.sendClientPush) {
      return;
    }
    await set(
      sendUserPushNotifications$,
      {
        runId: args.runId,
        status: "failed",
        userId: args.chatThread.userId,
        orgId: args.chatThread.orgId,
        threadId: args.chatThread.chatThreadId,
        notification: {
          title: args.run.prompt.slice(0, 60),
          body: `Task failed: ${args.displayErrorMessage.slice(0, 80)}`,
          url: `/chats/${args.chatThread.chatThreadId}`,
        },
      },
      signal,
    );
  },
);

async function runTerminalChatCallbackSideEffects(args: {
  readonly runId: string;
  readonly status: "completed" | "failed";
  readonly operation: Promise<void>;
}): Promise<void> {
  await tapError(args.operation, (error) => {
    log.warn("Failed to process terminal chat callback side effects", {
      runId: args.runId,
      status: args.status,
      error:
        args.status === "completed" && error instanceof AggregateError
          ? serializeError(error)
          : error,
    });
  });
}

export interface QueuedChatPromptData {
  readonly threadId: string;
  readonly userId: string;
  readonly orgId: string;
  readonly queuedMessage: QueuedUserMessage;
}

export interface QueuedLaunchMaterial {
  readonly triggerSource: QueuedUserMessageTriggerSource;
  readonly delivery: QueuedIntegrationDeliveries;
}

function unreachableQueuedContextType(contextType: never): never {
  throw new Error(`Unsupported queued context type: ${String(contextType)}`);
}

function requiredQueuedDelivery<Delivery>(
  delivery: Delivery | undefined,
  contextType: QueuedUserMessage["contextType"],
): Delivery {
  if (!delivery) {
    throw new Error(`${contextType} queue item is missing delivery material`);
  }
  return delivery;
}

export function queuedPromptRejectionContext(
  input: QueuedChatPromptData,
  delivery: QueuedIntegrationDeliveries,
): Omit<ChatQueueHeadRejection, "error"> {
  const channel = queuedPromptRejectionChannel(input, delivery);
  return {
    userId: input.userId,
    ...(channel ? { delivery: { kind: "channel", channel } } : {}),
  };
}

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

/** Web admissions have no integration delivery. */
function queuedPromptRejectionChannel(
  input: QueuedChatPromptData,
  delivery: QueuedIntegrationDeliveries,
): QueuedAdmissionFailureChannel | undefined {
  const base = {
    chatThreadId: input.threadId,
    userId: input.userId,
    orgId: input.orgId,
  };
  const contextType = input.queuedMessage.contextType;
  switch (contextType) {
    case "proactive":
    case "web":
    case "agent_run": {
      return undefined;
    }
    case "slack": {
      return {
        ...base,
        kind: "Slack",
        target: requiredQueuedDelivery(delivery.slackDelivery, contextType),
      };
    }
    case "feishu": {
      return {
        ...base,
        kind: "Feishu",
        target: requiredQueuedDelivery(delivery.feishuDelivery, contextType),
      };
    }
    case "teams": {
      return {
        ...base,
        kind: "Teams",
        target: requiredQueuedDelivery(delivery.teamsDelivery, contextType),
      };
    }
    case "discord": {
      return {
        ...base,
        kind: "Discord",
        target: requiredQueuedDelivery(delivery.discordDelivery, contextType),
      };
    }
    case "wechat": {
      return {
        ...base,
        kind: "Wechat",
        target: requiredQueuedDelivery(delivery.wechatDelivery, contextType),
      };
    }
    case "telegram": {
      return {
        ...base,
        kind: "Telegram",
        target: requiredQueuedDelivery(delivery.telegramDelivery, contextType),
      };
    }
    case "email": {
      return {
        ...base,
        kind: "Email",
        target: requiredQueuedDelivery(delivery.emailDelivery, contextType),
      };
    }
    case "agentphone": {
      return {
        ...base,
        kind: "AgentPhone",
        target: requiredQueuedDelivery(
          delivery.agentphoneDelivery,
          contextType,
        ),
      };
    }
    default: {
      return unreachableQueuedContextType(contextType);
    }
  }
}

const sendQueuedAdmissionFailure$ = command(
  async (
    { set },
    channel: QueuedAdmissionFailureChannel,
    chatEventId: string,
    signal: AbortSignal,
  ): Promise<void> => {
    // Preserve acquisition before channel dispatch, without forwarding the DB.
    set(writeDb$);
    const base = {
      chatThreadId: channel.chatThreadId,
      orgId: channel.orgId,
      userId: channel.userId,
      chatEventId,
    };
    switch (channel.kind) {
      case "Slack": {
        await set(
          deliverSlackChatAdmissionFailure$,
          {
            chatThreadId: channel.chatThreadId,
            orgId: channel.orgId,
            userId: channel.userId,
            chatEventId,
            ...channel.target,
          },
          signal,
        );
        return;
      }
      case "Feishu": {
        await set(
          deliverFeishuChatAdmissionFailure$,
          {
            chatThreadId: channel.chatThreadId,
            orgId: channel.orgId,
            userId: channel.userId,
            chatEventId,
            target: channel.target,
          },
          signal,
        );
        return;
      }
      case "Teams": {
        await set(
          deliverTeamsChatAdmissionFailure$,
          {
            chatThreadId: channel.chatThreadId,
            orgId: channel.orgId,
            userId: channel.userId,
            chatEventId,
            target: channel.target,
          },
          signal,
        );
        return;
      }
      case "Discord": {
        await set(
          sendDiscordChatReply$,
          {
            chatThreadId: channel.chatThreadId,
            orgId: channel.orgId,
            userId: channel.userId,
            chatEventId,
            target: channel.target,
          },
          signal,
        );
        return;
      }
      case "Wechat": {
        await set(
          sendWechatChatReply$,
          { ...base, target: channel.target },
          signal,
        );
        return;
      }
      case "Telegram": {
        await set(
          deliverTelegramChatAdmissionFailure$,
          {
            chatThreadId: channel.chatThreadId,
            userId: channel.userId,
            orgId: channel.orgId,
            chatEventId,
            target: channel.target,
          },
          signal,
        );
        return;
      }
      case "Email": {
        await set(
          deliverEmailChatAdmissionFailure$,
          {
            chatThreadId: channel.chatThreadId,
            userId: channel.userId,
            orgId: channel.orgId,
            chatEventId,
            target: channel.target,
          },
          signal,
        );
        return;
      }
      case "AgentPhone": {
        await set(
          deliverAgentPhoneChatAdmissionFailure$,
          {
            chatThreadId: channel.chatThreadId,
            userId: channel.userId,
            orgId: channel.orgId,
            chatEventId,
            target: channel.target,
          },
          signal,
        );
        return;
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
      waitUntil(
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
  readonly prompt: string;
  readonly voiceClipFileIds?: readonly string[];
  readonly triggerSource: QueuedUserMessageTriggerSource;
  readonly discordDelivery?: DiscordDeliveryTarget;
  readonly wechatDelivery?: WechatDeliveryTarget;
  readonly integrationContext?: string;
  /** The claimed thread snapshot already had a title or rename. */
  readonly titled: boolean;
}

export const recordQueuedPromptRunLaunch$ = command(
  (
    { set },
    args: QueuedPromptLaunchContext,
    runId: string,
    signal: AbortSignal,
  ): void => {
    signal.throwIfAborted();
    set(writeDb$);
    const { threadId, userId } = args;
    waitUntil(
      set(
        generateAndPersistChatThreadTitle$,
        {
          threadId,
          userId,
          orgId: args.orgId,
          prompt: args.prompt,
          voiceClipFileIds: args.voiceClipFileIds,
          integrationContext: args.integrationContext,
          includePriorRounds: true,
          titled: args.titled,
        },
        signal,
      ),
    );
    waitUntil(
      set(
        estimateLaunchedRun$,
        {
          runId,
          threadId,
          userId,
          orgId: args.orgId,
          prompt: args.prompt,
        },
        signal,
      ),
    );
    if (args.discordDelivery) {
      set(scheduleDiscordRunTyping$, {
        runId,
        chatThreadId: threadId,
        target: args.discordDelivery,
      });
    }
    if (args.wechatDelivery) {
      waitUntil(
        set(
          reconcileWechatThreadTyping$,
          { chatThreadId: threadId, target: args.wechatDelivery },
          new AbortController().signal,
        ),
      );
    }
  },
);

const prepareCompletedTerminalChatCallbackWork$ = command(
  async (
    { set },
    args: {
      readonly runId: string;
      readonly run: ChatRunInfo;
      readonly chatThread: ChatThreadForRunRow;
      readonly inputContextType: TerminalChatRunInputContextType;
    },
    signal: AbortSignal,
  ): Promise<TerminalChatCallbackWork> => {
    const completed = await set(handleCompletedChatCallback$, args, signal);
    signal.throwIfAborted();
    if (completed.outcome === "duplicate") {
      return completed;
    }

    return {
      outcome: completed.outcome,
      deliveryEventId: completed.deliveryEventId,
      runFinishedEvent: {
        chatThreadId: args.chatThread.chatThreadId,
        runId: args.runId,
        runStatus: "completed",
        failureReason: null,
        lastResultText: completed.lastResultText,
        sourceThreadTitle: args.chatThread.title,
        sourceAutonomyBudget: args.run.autonomyBudget,
      },
      deferredSideEffects: {
        status: "completed",
        run: args.run,
        lastResultText: completed.lastResultText,
      },
    };
  },
);

const prepareFailedTerminalChatCallbackWork$ = command(
  async (
    { set },
    args: {
      readonly runId: string;
      readonly run: ChatRunInfo;
      readonly chatThread: ChatThreadForRunRow;
      readonly inputContextType: TerminalChatRunInputContextType;
    },
    signal: AbortSignal,
  ): Promise<TerminalChatCallbackWork> => {
    const failed = await set(
      handleFailedChatCallback$,
      {
        ...args,
        lifecycleEvent:
          args.run.status === "cancelled" ? "cancelled" : "failed",
        failureReason:
          args.run.failureReason === "provider_insufficient_credits"
            ? (publicProviderBalanceFailureReason(args.run.modelProvider) ??
              null)
            : args.run.failureReason,
      },
      signal,
    );
    signal.throwIfAborted();
    if (failed.outcome === "duplicate") {
      return failed;
    }

    const runStatus = args.run.status === "cancelled" ? "cancelled" : "failed";

    return {
      outcome: failed.outcome,
      deliveryEventId: failed.deliveryEventId,
      runFinishedEvent: {
        chatThreadId: args.chatThread.chatThreadId,
        runId: args.runId,
        runStatus,
        failureReason: runStatus === "failed" ? failed.failureReason : null,
        // Failed runs surface their error separately; patterns only ever
        // match assistant output, so terminal errors carry no matchable text.
        lastResultText: null,
        sourceThreadTitle: args.chatThread.title,
        sourceAutonomyBudget: args.run.autonomyBudget,
      },
      deferredSideEffects: {
        status: "failed",
        run: args.run,
        displayErrorMessage: failed.displayErrorMessage,
      },
    };
  },
);

const clearSlackThreadStatusAfterTerminalCallback$ = command(
  async (
    { set },
    args: {
      readonly chatThreadId: string;
      readonly slackDelivery: SlackDeliveryTarget;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    await tapError(
      set(
        clearCanonicalSlackThreadStatusIfIdle$,
        {
          chatThreadId: args.chatThreadId,
          channelId: args.slackDelivery.channelId,
          threadTs: args.slackDelivery.threadTs,
          workspaceId: args.slackDelivery.workspaceId,
          ...(args.slackDelivery.routeThreadTs
            ? { routeThreadTs: args.slackDelivery.routeThreadTs }
            : {}),
        },
        signal,
      ),
      (error) => {
        log.warn("Failed to clear canonical Slack thread status", {
          chatThreadId: args.chatThreadId,
          error,
        });
      },
    );
    signal.throwIfAborted();
  },
);

const clearFeishuThinkingAfterTerminalCallback$ = command(
  async (
    { set },
    args: {
      readonly feishuDelivery: FeishuDeliveryTarget;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    await tapError(
      set(clearCanonicalFeishuThinkingReaction$, args.feishuDelivery, signal),
      (error) => {
        log.warn("Failed to clear canonical Feishu thinking reaction", {
          messageId: args.feishuDelivery.messageId,
          error,
        });
      },
    );
    signal.throwIfAborted();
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
        await set(
          clearSlackThreadStatusAfterTerminalCallback$,
          {
            chatThreadId: channel.chatThreadId,
            slackDelivery: channel.target,
          },
          signal,
        );
        return;
      }
      case "Feishu": {
        await set(
          clearFeishuThinkingAfterTerminalCallback$,
          { feishuDelivery: channel.target },
          signal,
        );
        return;
      }
      default: {
        return;
      }
    }
  },
);

const tryClearTerminalIntegrationStatus$ = command(
  async (
    { set },
    channel: QueuedAdmissionFailureChannel | undefined,
    signal: AbortSignal,
  ) => {
    return await settleIncludingAbort(
      set(clearTerminalIntegrationStatus$, channel, signal),
    );
  },
);

/** Channel deliveries are attempted once; a failure is only logged. */
async function logCanonicalDeliveryFailure(
  target: {
    readonly name: string;
    readonly runId: string;
    readonly chatEventId: string;
  },
  delivery: Promise<unknown>,
  signal: AbortSignal,
): Promise<void> {
  const settled = await settle(delivery, signal);
  if (!settled.ok) {
    log.error(`Failed to finalize canonical ${target.name} delivery`, {
      runId: target.runId,
      chatEventId: target.chatEventId,
      error: settled.error,
    });
  }
}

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
    await logCanonicalDeliveryFailure(
      { name: channel.kind, runId, chatEventId },
      set(
        sendCanonicalChannelDelivery$,
        { runId, status, chatEventId, channel },
        signal,
      ),
      signal,
    );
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

    await set(
      dispatchCanonicalChannelDelivery$,
      {
        runId: args.runId,
        status: args.callbackStatus,
        chatEventId: work.deliveryEventId,
        channel: args.deliveryChannel,
      },
      signal,
    ).finally(() => {
      // Integration status clears keep their established detached owner: they
      // must neither hold the completion ACK nor be cancelled with its request.
      // The thread's queue is woken by whoever releases the run's active slot.
      waitUntil(
        set(
          clearTerminalIntegrationStatus$,
          args.deliveryChannel,
          new AbortController().signal,
        ),
      );
    });
    signal.throwIfAborted();

    await set(
      dispatchConfiguredChatRunFinishedEvent$,
      work.runFinishedEvent,
      signal,
    );
    signal.throwIfAborted();

    // Terminal chat events commit at most once per run, so push runs at most once.
    const { deferredSideEffects } = work;
    const backgroundSignal = new AbortController().signal;
    // Use this Run's source context type, not delivery success.
    // Channel failures must not fall back to Web push.
    const sendClientPush = !isExternalDeliveryContextType(
      args.inputContextType,
    );
    waitUntil(
      runTerminalChatCallbackSideEffects({
        runId: args.runId,
        status: args.callbackStatus,
        operation:
          deferredSideEffects.status === "completed"
            ? set(
                runCompletedChatCallbackSideEffects$,
                {
                  runId: args.runId,
                  chatThread: args.chatThread,
                  run: deferredSideEffects.run,
                  lastResultText: deferredSideEffects.lastResultText,
                  sendClientPush,
                },
                backgroundSignal,
              )
            : set(
                runFailedChatCallbackSideEffects$,
                {
                  runId: args.runId,
                  run: deferredSideEffects.run,
                  chatThread: args.chatThread,
                  displayErrorMessage: deferredSideEffects.displayErrorMessage,
                  sendClientPush,
                },
                backgroundSignal,
              ),
      }),
    );
  },
);

const processTerminalChatRun$ = command(
  async (
    { set },
    args: {
      readonly runId: string;
      readonly status: "completed" | "failed";
      readonly runSnapshot?: TerminalRunCallbackSnapshot;
    },
    signal: AbortSignal,
  ): Promise<void> => {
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
        if (isExternalDeliveryContextType(inputContextType)) {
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
        const preparation = {
          runId,
          run,
          chatThread,
          inputContextType,
        };
        const work = await (run.status === "completed"
          ? set(prepareCompletedTerminalChatCallbackWork$, preparation, signal)
          : set(prepareFailedTerminalChatCallbackWork$, preparation, signal));
        return { work, chatThread, inputContextType, deliveryChannel };
      })(),
      signal,
    );
    if (!prepared.ok) {
      const cleared = await set(
        tryClearTerminalIntegrationStatus$,
        deliveryChannel,
        signal,
      );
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
      {
        runId,
        callbackStatus,
        work: prepared.value.work,
        chatThread: prepared.value.chatThread,
        inputContextType: prepared.value.inputContextType,
        deliveryChannel: prepared.value.deliveryChannel,
      },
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
    const delivery = owner;
    signal.throwIfAborted();
    switch (head.contextType) {
      case "slack": {
        const target = await get(createSlackQueuedDelivery(source));
        signal.throwIfAborted();
        return target ? { ...delivery, kind: "Slack", target } : undefined;
      }
      case "feishu": {
        const context = await get(createFeishuLaunchContext(source));
        signal.throwIfAborted();
        return context
          ? {
              ...delivery,
              kind: "Feishu",
              target: feishuDeliveryFromContext(context),
            }
          : undefined;
      }
      case "teams": {
        const target = await get(createTeamsQueuedDelivery(source));
        signal.throwIfAborted();
        return target ? { ...delivery, kind: "Teams", target } : undefined;
      }
      case "discord": {
        const target = await set(
          head.phase === "terminal"
            ? loadDiscordDeliveryTarget$
            : loadDiscordQueuedDelivery$,
          source,
          signal,
        );
        signal.throwIfAborted();
        return target ? { ...delivery, kind: "Discord", target } : undefined;
      }
      case "wechat": {
        const target = await set(loadWechatQueuedDelivery$, source, signal);
        signal.throwIfAborted();
        return target ? { ...delivery, kind: "Wechat", target } : undefined;
      }
      case "telegram": {
        const target = await get(createTelegramQueuedDelivery(source));
        signal.throwIfAborted();
        return target ? { ...delivery, kind: "Telegram", target } : undefined;
      }
      case "email": {
        const target = await get(createEmailQueuedDelivery(source));
        signal.throwIfAborted();
        return target ? { ...delivery, kind: "Email", target } : undefined;
      }
      case "agentphone": {
        const target = await get(createAgentPhoneQueuedDelivery(source));
        signal.throwIfAborted();
        return target ? { ...delivery, kind: "AgentPhone", target } : undefined;
      }
      default: {
        return undefined;
      }
    }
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

/** Recover authorized source routing only after an unexpected rejection commits. */
export const deliverUnexpectedQueuedPromptRejection$ = command(
  async (
    { set },
    args: {
      readonly head: QueuedRejectionHead;
      readonly assistantEventId: string;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    await set(
      deliverQueuedPromptRejection$,
      { kind: "source", head: args.head },
      args.assistantEventId,
      signal,
    );
  },
);

export const handleChatTerminalRun$ = command(
  async (
    { set },
    input: {
      readonly runId: string;
      readonly status: "completed" | "failed";
      readonly runSnapshot?: TerminalRunCallbackSnapshot;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    set(writeDb$);
    await set(processTerminalChatRun$, input, signal);
  },
);
