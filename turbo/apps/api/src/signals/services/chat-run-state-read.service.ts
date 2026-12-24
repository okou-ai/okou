import type { UserMessageDocument } from "@okouai/api-contracts/contracts/chat-threads";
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

export interface ChatRunInfo {
  readonly titleOnCompletion?: boolean;
  /** User request projected from the Run's `input.prompt` event. */
  readonly prompt: string;
  readonly status: string;
  readonly failureReason: RunFailureReasonToken | null;
  readonly modelProvider: string | null;
  readonly modelRuntimeProvider: string | null;
  readonly selectedModel: string | null;
  /** Newest event sequence the Runner reported delivering; only a completion
   * webhook reports it. */
  readonly lastEventSequence: number | null;
  readonly autonomyBudget: number | null;
  readonly completedAt?: Date | null;
  /** Only the transition that inserted the marker owns post-commit delivery.
   * A null receipt means the statement did not append a marker. */
  readonly terminalEvent?: {
    readonly id: string;
    readonly seqId: number;
    readonly createdAt: Date;
    readonly message?: string;
  } | null;
}

/** Terminal facts read before the active row is released. The callback reads
 * the prompt from the Run's input event. */
export interface TerminalRunCallbackSnapshot extends Omit<
  ChatRunInfo,
  "prompt"
> {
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

/** The user's own request from the Run's `input.prompt` event (`id = run_id`). */
function runInputPrompt(userMessage: UserMessageDocument | null): string {
  return userMessage ? projectUserMessage(userMessage).agentPrompt : "";
}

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

const terminalEvent = alias(chatEvents, "chat_run_state_terminal");

function threadOwnerJoinCondition(
  threadId: SQLWrapper,
  orgId: SQLWrapper,
  userId: SQLWrapper,
) {
  return and(
    eq(threadId, chatThreads.id),
    eq(orgId, chatThreads.orgId),
    eq(userId, chatThreads.userId),
  );
}

function terminalEventJoinCondition(runId: SQLWrapper) {
  return and(
    eq(terminalEvent.runId, runId),
    chatEventTerminalPredicate(terminalEvent.eventType),
  );
}

const TERMINAL_EVENT_STATUS: Readonly<Partial<Record<string, string>>> =
  Object.freeze({
    "run.completed": "completed",
    "run.cancelled": "cancelled",
    "run.failed": "failed",
  });

const loadActiveOrEventCallbackContext$ = command(
  async (
    { get },
    args: {
      readonly runId: string;
      readonly callbackStatus: "completed" | "failed";
    },
    signal: AbortSignal,
  ): Promise<TerminalChatCallbackContext> => {
    const db = get(db$);
    const [activeRow] = await db
      .select({
        chatThreadId: activeAgentRuns.chatThreadId,
        triggerSource: activeAgentRuns.triggerSource,
        status: activeAgentRuns.status,
        modelProvider: activeAgentRuns.modelProvider,
        modelRuntimeProvider: activeAgentRuns.modelRuntimeProvider,
        selectedModel: activeAgentRuns.selectedModel,
        autonomyBudget: activeAgentRuns.autonomyBudget,
        orgId: activeAgentRuns.orgId,
        ...joinedThreadCallbackColumns,
        inputContextType: chatEvents.contextType,
        inputContextId: chatEvents.contextId,
        userMessage: canonicalChatEventUserMessage(),
        terminalFailureReason: terminalEvent.failureReason,
        terminalCreatedAt: terminalEvent.createdAt,
      })
      .from(activeAgentRuns)
      .leftJoin(
        chatThreads,
        threadOwnerJoinCondition(
          activeAgentRuns.chatThreadId,
          activeAgentRuns.orgId,
          activeAgentRuns.userId,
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
        terminalEventJoinCondition(activeAgentRuns.runId),
      )
      .where(eq(activeAgentRuns.runId, args.runId))
      .limit(1);
    signal.throwIfAborted();
    if (activeRow) {
      if (!activeRow.chatThreadId || activeRow.triggerSource === null) {
        return { kind: "not-chat-run" };
      }
      return buildReadyCallbackContext({
        ...args,
        persistedThreadId: activeRow.chatThreadId,
        orgId: activeRow.orgId,
        run: {
          prompt: runInputPrompt(activeRow.userMessage),
          status: activeRow.status ?? args.callbackStatus,
          failureReason: activeRow.terminalFailureReason ?? null,
          modelProvider: activeRow.modelProvider,
          modelRuntimeProvider: activeRow.modelRuntimeProvider,
          selectedModel: activeRow.selectedModel,
          lastEventSequence: null,
          autonomyBudget: activeRow.autonomyBudget,
          completedAt: activeRow.terminalCreatedAt ?? null,
        },
        thread: activeRow,
      });
    }
    const [eventRow] = await db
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
        threadOwnerJoinCondition(
          chatEvents.chatThreadId,
          chatEvents.orgId,
          chatEvents.userId,
        ),
      )
      .leftJoin(terminalEvent, terminalEventJoinCondition(chatEvents.id))
      .where(eq(chatEvents.id, args.runId))
      .limit(1);
    signal.throwIfAborted();
    if (!eventRow) {
      return { kind: "not-chat-run" };
    }
    return buildReadyCallbackContext({
      ...args,
      persistedThreadId: eventRow.chatThreadId,
      orgId: eventRow.orgId,
      run: {
        prompt: runInputPrompt(eventRow.userMessage),
        status:
          (eventRow.terminalEventType !== null &&
          Object.hasOwn(TERMINAL_EVENT_STATUS, eventRow.terminalEventType)
            ? TERMINAL_EVENT_STATUS[eventRow.terminalEventType]
            : undefined) ?? args.callbackStatus,
        failureReason: eventRow.terminalFailureReason ?? null,
        modelProvider: null,
        modelRuntimeProvider: null,
        selectedModel: eventRow.modelSelection?.selectedModel ?? null,
        lastEventSequence: null,
        autonomyBudget: eventRow.autonomyBudget,
        completedAt: eventRow.terminalCreatedAt ?? null,
      },
      thread: eventRow,
    });
  },
);

export const loadTerminalChatCallbackContext$ = command(
  async (
    { get, set },
    args: {
      readonly runId: string;
      readonly callbackStatus: "completed" | "failed";
      readonly runSnapshot?: TerminalRunCallbackSnapshot;
    },
    signal: AbortSignal,
  ): Promise<TerminalChatCallbackContext> => {
    const snapshot = args.runSnapshot;
    if (!snapshot) {
      return set(loadActiveOrEventCallbackContext$, args, signal);
    }
    if (!snapshot.chatThreadId || snapshot.triggerSource === null) {
      return { kind: "not-chat-run" };
    }
    const [row] = await get(db$)
      .select({
        ...joinedThreadCallbackColumns,
        inputContextType: chatEvents.contextType,
        inputContextId: chatEvents.contextId,
        userMessage: canonicalChatEventUserMessage(),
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
      run: { ...snapshot, prompt: runInputPrompt(row?.userMessage ?? null) },
      thread: row,
    });
  },
);

/** Active rows can outlive the terminal event while the Runner stops. */
export function unfinishedActiveChatRunExists(scope: {
  readonly runId: SQLWrapper;
}): SQL {
  return exists(
    new QueryBuilder()
      .select({ runId: activeAgentRuns.runId })
      .from(activeAgentRuns)
      .where(
        and(
          eq(activeAgentRuns.runId, scope.runId),
          notExists(
            new QueryBuilder()
              .select({ id: terminalEvent.id })
              .from(terminalEvent)
              .where(terminalEventJoinCondition(activeAgentRuns.runId)),
          ),
        ),
      ),
  );
}
