import type { RunFailureReasonToken } from "@okouai/api-contracts/contracts/run-failure-reasons";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import {
  chatEvents,
  chatEventTerminalPredicate,
} from "@okouai/db/schema/chat-event";
import { command } from "ccstate";
import {
  and,
  desc,
  eq,
  exists,
  isNotNull,
  notExists,
  type SQL,
  type SQLWrapper,
} from "drizzle-orm";
import { alias, QueryBuilder } from "drizzle-orm/pg-core";
import { logger } from "../../lib/log";
import { db$ } from "../external/db";
import {
  canonicalChatEventContent,
  canonicalChatEventUserMessage,
} from "./canonical-chat-event-read.service";
import { chatEventTypeIn } from "./chat-event-type.service";
import { projectUserMessage } from "./chat-user-message.service";

const log = logger("callback:chat");

export function canonicalDeliveryEventReadPlan(runId: string) {
  return {
    columns: { id: chatEvents.id },
    condition: and(
      eq(chatEvents.runId, runId),
      chatEventTypeIn(["output.message"]),
      isNotNull(canonicalChatEventContent()),
      isNotNull(chatEvents.runEventSequenceNumber),
    ),
    order: desc(chatEvents.runEventSequenceNumber),
    limit: 1,
  };
}

export function integrationCompletionFallbackReadPlan(eventId: string) {
  return {
    columns: { id: chatEvents.id },
    condition: eq(chatEvents.id, eventId),
    limit: 1,
  };
}

export interface ChatThreadForRunRow {
  readonly chatThreadId: string;
  readonly userId: string;
  readonly orgId: string;
  readonly title: string | null;
  readonly archived: boolean;
  readonly projectId: string | null;
  readonly muted: boolean;
  readonly hidden: boolean;
}

/** Newest framework `result` event kept on the active row. */
export interface ActiveRunLatestResult {
  readonly sequenceNumber: number;
  readonly content: string;
}

/** Both active-row columns are written together; either null means none. */
export function activeRunLatestResult(columns: {
  readonly latestResultSequence: number | null;
  readonly latestResultText: string | null;
}): ActiveRunLatestResult | null {
  return columns.latestResultSequence === null ||
    columns.latestResultText === null
    ? null
    : {
        sequenceNumber: columns.latestResultSequence,
        content: columns.latestResultText,
      };
}

export interface ChatRunInfo {
  readonly prompt: string;
  readonly status: string;
  readonly failureReason: RunFailureReasonToken | null;
  readonly modelProvider: string | null;
  readonly modelRuntimeProvider: string | null;
  readonly selectedModel: string | null;
  readonly lastEventSequence: number | null;
  /** Newest framework result read from the active row before its release.
   * Only a completed Run uses it; other terminal paths carry null. */
  readonly latestResult: ActiveRunLatestResult | null;
  readonly autonomyBudget: number | null;
  readonly completedAt?: Date | null;
}

export interface TerminalRunCallbackSnapshot extends ChatRunInfo {
  readonly chatThreadId: string | null;
  readonly triggerSource: string | null;
  readonly orgId: string;
  readonly userId: string;
}

export type TerminalChatRunInputContextType =
  typeof chatEvents.$inferSelect.contextType;

export type TerminalChatCallbackContext =
  | { readonly kind: "not-chat-run" }
  | { readonly kind: "missing-thread"; readonly persistedThreadId: string }
  | {
      readonly kind: "ready";
      readonly persistedThreadId: string;
      readonly run: ChatRunInfo;
      readonly chatThread: ChatThreadForRunRow;
      readonly inputContextType: TerminalChatRunInputContextType;
      readonly inputContextId: string | null;
    };

interface JoinedThreadCallbackFields {
  readonly joinedThreadId: string | null;
  readonly joinedUserId: string | null;
  readonly joinedTitle: string | null;
  readonly joinedArchived: boolean | null;
  readonly joinedProjectId: string | null;
  readonly joinedMuted: boolean | null;
  readonly joinedHidden: boolean | null;
  readonly inputContextType: TerminalChatRunInputContextType;
  readonly inputContextId: string | null;
}

const joinedThreadCallbackColumns = Object.freeze({
  joinedThreadId: chatThreads.id,
  joinedUserId: chatThreads.userId,
  joinedTitle: chatThreads.title,
  joinedArchived: chatThreads.archived,
  joinedProjectId: chatThreads.projectId,
  joinedMuted: chatThreads.muted,
  joinedHidden: chatThreads.hidden,
});

function buildReadyCallbackContext(args: {
  readonly runId: string;
  readonly callbackStatus: "completed" | "failed";
  readonly persistedThreadId: string;
  readonly orgId: string;
  readonly run: ChatRunInfo;
  readonly thread: JoinedThreadCallbackFields | undefined;
}): TerminalChatCallbackContext {
  const thread = args.thread;
  if (
    !thread?.joinedThreadId ||
    !thread.joinedUserId ||
    thread.joinedArchived === null ||
    thread.joinedMuted === null ||
    thread.joinedHidden === null
  ) {
    log.debug("Skipping terminal chat callback for missing chat thread", {
      runId: args.runId,
      status: args.callbackStatus,
      chatThreadId: args.persistedThreadId,
    });
    return {
      kind: "missing-thread",
      persistedThreadId: args.persistedThreadId,
    };
  }

  return {
    kind: "ready",
    persistedThreadId: args.persistedThreadId,
    run: args.run,
    chatThread: {
      chatThreadId: args.persistedThreadId,
      userId: thread.joinedUserId,
      orgId: args.orgId,
      title: thread.joinedTitle,
      archived: thread.joinedArchived,
      projectId: thread.joinedProjectId,
      muted: thread.joinedMuted,
      hidden: thread.joinedHidden,
    },
    inputContextType: thread.inputContextType,
    inputContextId: thread.inputContextId,
  };
}

const loadSnapshotCallbackContext$ = command(
  async (
    { get },
    args: {
      readonly runId: string;
      readonly callbackStatus: "completed" | "failed";
      readonly snapshot: TerminalRunCallbackSnapshot;
    },
    signal: AbortSignal,
  ): Promise<TerminalChatCallbackContext> => {
    const { snapshot } = args;
    if (!snapshot.chatThreadId || snapshot.triggerSource === null) {
      return { kind: "not-chat-run" };
    }
    const [row] = await get(db$)
      .select({
        ...joinedThreadCallbackColumns,
        inputContextType: chatEvents.contextType,
        inputContextId: chatEvents.contextId,
      })
      .from(chatThreads)
      .leftJoin(
        chatEvents,
        and(
          eq(chatEvents.id, args.runId),
          eq(chatEvents.chatThreadId, chatThreads.id),
        ),
      )
      .where(
        and(
          eq(chatThreads.id, snapshot.chatThreadId),
          eq(chatThreads.orgId, snapshot.orgId),
          eq(chatThreads.userId, snapshot.userId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return buildReadyCallbackContext({
      runId: args.runId,
      callbackStatus: args.callbackStatus,
      persistedThreadId: snapshot.chatThreadId,
      orgId: snapshot.orgId,
      run: {
        prompt: snapshot.prompt,
        status: snapshot.status,
        failureReason: snapshot.failureReason,
        modelProvider: snapshot.modelProvider,
        modelRuntimeProvider: snapshot.modelRuntimeProvider,
        selectedModel: snapshot.selectedModel,
        lastEventSequence: snapshot.lastEventSequence,
        latestResult: snapshot.latestResult,
        autonomyBudget: snapshot.autonomyBudget,
        ...(snapshot.completedAt !== undefined
          ? { completedAt: snapshot.completedAt }
          : {}),
      },
      thread: row,
    });
  },
);

const loadActiveRunCallbackContext$ = command(
  async (
    { get },
    args: {
      readonly runId: string;
      readonly callbackStatus: "completed" | "failed";
    },
    signal: AbortSignal,
  ): Promise<TerminalChatCallbackContext | null> => {
    const [activeRow] = await get(db$)
      .select({
        chatThreadId: activeAgentRuns.chatThreadId,
        triggerSource: activeAgentRuns.triggerSource,
        prompt: activeAgentRuns.prompt,
        status: activeAgentRuns.status,
        modelProvider: activeAgentRuns.modelProvider,
        modelRuntimeProvider: activeAgentRuns.modelRuntimeProvider,
        selectedModel: activeAgentRuns.selectedModel,
        lastEventSequence: activeAgentRuns.lastEventSequence,
        latestResultSequence: activeAgentRuns.latestResultSequence,
        latestResultText: activeAgentRuns.latestResultText,
        autonomyBudget: activeAgentRuns.autonomyBudget,
        orgId: activeAgentRuns.orgId,
        ...joinedThreadCallbackColumns,
        inputContextType: chatEvents.contextType,
        inputContextId: chatEvents.contextId,
        terminalFailureReason: terminalEvent.failureReason,
        terminalCreatedAt: terminalEvent.createdAt,
      })
      .from(activeAgentRuns)
      .leftJoin(
        chatThreads,
        and(
          eq(activeAgentRuns.chatThreadId, chatThreads.id),
          eq(activeAgentRuns.orgId, chatThreads.orgId),
          eq(activeAgentRuns.userId, chatThreads.userId),
        ),
      )
      .leftJoin(
        chatEvents,
        and(
          eq(chatEvents.id, activeAgentRuns.runId),
          eq(chatEvents.chatThreadId, activeAgentRuns.chatThreadId),
        ),
      )
      .leftJoin(
        terminalEvent,
        and(
          eq(terminalEvent.runId, activeAgentRuns.runId),
          chatEventTerminalPredicate(terminalEvent.eventType),
        ),
      )
      .where(eq(activeAgentRuns.runId, args.runId))
      .limit(1);
    signal.throwIfAborted();
    if (!activeRow) {
      return null;
    }
    if (!activeRow.chatThreadId || activeRow.triggerSource === null) {
      return { kind: "not-chat-run" };
    }
    return buildReadyCallbackContext({
      runId: args.runId,
      callbackStatus: args.callbackStatus,
      persistedThreadId: activeRow.chatThreadId,
      orgId: activeRow.orgId,
      run: {
        prompt: activeRow.prompt ?? "",
        status: activeRow.status ?? args.callbackStatus,
        failureReason: activeRow.terminalFailureReason ?? null,
        modelProvider: activeRow.modelProvider,
        modelRuntimeProvider: activeRow.modelRuntimeProvider,
        selectedModel: activeRow.selectedModel,
        lastEventSequence: activeRow.lastEventSequence,
        latestResult: activeRunLatestResult(activeRow),
        autonomyBudget: activeRow.autonomyBudget,
        completedAt: activeRow.terminalCreatedAt ?? null,
      },
      thread: activeRow,
    });
  },
);

const loadEventCallbackContext$ = command(
  async (
    { get },
    args: {
      readonly runId: string;
      readonly callbackStatus: "completed" | "failed";
    },
    signal: AbortSignal,
  ): Promise<TerminalChatCallbackContext> => {
    const [eventRow] = await get(db$)
      .select({
        chatThreadId: chatEvents.chatThreadId,
        orgId: chatEvents.orgId,
        inputContextType: chatEvents.contextType,
        inputContextId: chatEvents.contextId,
        autonomyBudget: chatEvents.autonomyBudget,
        modelSelection: chatEvents.modelSelection,
        userMessage: canonicalChatEventUserMessage(),
        ...joinedThreadCallbackColumns,
        terminalEventType: terminalEvent.eventType,
        terminalFailureReason: terminalEvent.failureReason,
        terminalCreatedAt: terminalEvent.createdAt,
      })
      .from(chatEvents)
      .leftJoin(
        chatThreads,
        and(
          eq(chatEvents.chatThreadId, chatThreads.id),
          eq(chatEvents.orgId, chatThreads.orgId),
          eq(chatEvents.userId, chatThreads.userId),
        ),
      )
      .leftJoin(
        terminalEvent,
        and(
          eq(terminalEvent.runId, chatEvents.id),
          chatEventTerminalPredicate(terminalEvent.eventType),
        ),
      )
      .where(eq(chatEvents.id, args.runId))
      .limit(1);
    signal.throwIfAborted();
    if (!eventRow) {
      return { kind: "not-chat-run" };
    }
    const status =
      eventRow.terminalEventType === "run.completed"
        ? "completed"
        : eventRow.terminalEventType === "run.cancelled"
          ? "cancelled"
          : eventRow.terminalEventType === "run.failed"
            ? "failed"
            : args.callbackStatus;
    return buildReadyCallbackContext({
      runId: args.runId,
      callbackStatus: args.callbackStatus,
      persistedThreadId: eventRow.chatThreadId,
      orgId: eventRow.orgId,
      run: {
        prompt: eventRow.userMessage
          ? projectUserMessage(eventRow.userMessage).agentPrompt
          : "",
        status,
        failureReason: eventRow.terminalFailureReason ?? null,
        modelProvider: null,
        modelRuntimeProvider: null,
        selectedModel: eventRow.modelSelection?.selectedModel ?? null,
        lastEventSequence: null,
        latestResult: null,
        autonomyBudget: eventRow.autonomyBudget,
        completedAt: eventRow.terminalCreatedAt ?? null,
      },
      thread: eventRow,
    });
  },
);

export const loadTerminalChatCallbackContext$ = command(
  async (
    { set },
    args: {
      readonly runId: string;
      readonly callbackStatus: "completed" | "failed";
      readonly runSnapshot?: TerminalRunCallbackSnapshot;
    },
    signal: AbortSignal,
  ): Promise<TerminalChatCallbackContext> => {
    if (args.runSnapshot) {
      return set(
        loadSnapshotCallbackContext$,
        {
          runId: args.runId,
          callbackStatus: args.callbackStatus,
          snapshot: args.runSnapshot,
        },
        signal,
      );
    }
    const active = await set(
      loadActiveRunCallbackContext$,
      { runId: args.runId, callbackStatus: args.callbackStatus },
      signal,
    );
    if (active !== null) {
      return active;
    }
    return set(
      loadEventCallbackContext$,
      { runId: args.runId, callbackStatus: args.callbackStatus },
      signal,
    );
  },
);

const terminalEvent = alias(chatEvents, "chat_run_state_terminal");

/** Active rows can outlive the terminal event while the Runner stops. */
export function unfinishedActiveChatRunExists(
  scope: { readonly runId: SQLWrapper } | { readonly chatThreadId: SQLWrapper },
): SQL {
  return exists(
    new QueryBuilder()
      .select({ runId: activeAgentRuns.runId })
      .from(activeAgentRuns)
      .where(
        and(
          "runId" in scope
            ? eq(activeAgentRuns.runId, scope.runId)
            : eq(activeAgentRuns.chatThreadId, scope.chatThreadId),
          notExists(
            new QueryBuilder()
              .select({ id: terminalEvent.id })
              .from(terminalEvent)
              .where(
                and(
                  eq(terminalEvent.runId, activeAgentRuns.runId),
                  chatEventTerminalPredicate(terminalEvent.eventType),
                ),
              ),
          ),
        ),
      ),
  );
}
