import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { backgroundJobs } from "@okouai/db/schema/background-job";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { command } from "ccstate";
import {
  and,
  asc,
  desc,
  eq,
  gt,
  isNotNull,
  isNull,
  lte,
  or,
  sql,
  type SQL,
} from "drizzle-orm";
import { alias } from "drizzle-orm/pg-core";
import { DatabaseError } from "pg";
import { logger } from "../../lib/log";
import { safeSqlStateCode } from "../../lib/pg-errors";
import { nowDateSql } from "../../lib/time";
import {
  hasChatLaunchTail,
  publishCompletionPush,
} from "../external/chat-launch";
import { db$, writeDb$ } from "../external/db";
import { settle } from "../utils";
import { enqueueBackgroundJob$ } from "./background-job-command.service";
import { backgroundJobDatabaseNow } from "./background-job.service";
import {
  canonicalChatEventContent,
  canonicalChatEventUserMessage,
} from "./canonical-chat-event-read.service";
import { runInputPrompt } from "./chat-run-state-read.service";
import { sendUserPushNotifications$ } from "./push-notifications.service";
import { isExternalDeliveryContextType } from "./run-terminal-chat";

const log = logger("callback:chat");
const job = Object.freeze({ kind: "chat-completion-push", handlerVersion: 1 });
const pending = and(
  eq(backgroundJobs.kind, job.kind),
  eq(backgroundJobs.handlerVersion, job.handlerVersion),
  eq(backgroundJobs.status, "pending"),
);

function completionPushCutoff(clock = backgroundJobDatabaseNow) {
  return sql`${nowDateSql(clock)} - interval '1 hour'`;
}

interface CompletionPush {
  readonly runId: string;
  readonly threadId: string;
  readonly userId: string;
  readonly orgId: string;
  readonly prompt: string;
  readonly lastResultText: string | null;
}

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

// Only the callback that appended run.completed owns this enqueue. A lost
// insert receipt must never trigger a second, inline delivery.
export const dispatchCompletionPush$ = command(
  async (
    { set },
    args: CompletionPush & {
      readonly terminalEventId: string;
      readonly outputEventId: string | null;
    },
    signal: AbortSignal,
  ) => {
    const tail = hasChatLaunchTail();
    const result = await settle(
      tail
        ? set(
            enqueueBackgroundJob$,
            {
              ...job,
              id: args.terminalEventId,
              userId: args.userId,
              orgId: args.orgId,
              input: { outputEventId: args.outputEventId },
            },
            signal,
          )
        : set(
            sendUserPushNotifications$,
            { ...args, status: "completed" },
            signal,
          ),
      signal,
    );
    if (!result.ok) {
      log.warn("Failed to process completed chat push", {
        runId: args.runId,
        failure: completedChatCallbackFailure(result.error),
      });
    } else if (tail) {
      publishCompletionPush(args.terminalEventId);
    }
  },
);

const terminal = alias(chatEvents, "completion");
const input = alias(chatEvents, "prompt");

// Taking the job and reading its immutable events is one statement. Neither
// a second Tail batch nor cron may retry a possibly accepted provider send.
const takeCompletionPush$ = command(
  async ({ set }, id: string, signal: AbortSignal) => {
    const db = set(writeDb$);
    const taken = db.$with("taken_push").as(
      db
        .delete(backgroundJobs)
        .where(and(pending, eq(backgroundJobs.id, id)))
        .returning({
          id: backgroundJobs.id,
          userId: backgroundJobs.userId,
          orgId: backgroundJobs.orgId,
          input: backgroundJobs.input,
          createdAt: backgroundJobs.createdAt,
        }),
    );
    const outputId = sql`(${taken.input}->>'outputEventId')::uuid`;
    const [row] = await db
      .with(taken)
      .select({
        runId: input.id,
        userId: taken.userId,
        orgId: taken.orgId,
        threadId: chatThreads.id,
        contextType: input.contextType,
        userMessage: canonicalChatEventUserMessage(input.payload),
        lastResultText: canonicalChatEventContent(),
      })
      .from(taken)
      .innerJoin(
        terminal,
        and(eq(terminal.id, taken.id), eq(terminal.eventType, "run.completed")),
      )
      .innerJoin(
        chatThreads,
        and(
          eq(chatThreads.id, terminal.chatThreadId),
          eq(chatThreads.orgId, taken.orgId),
          eq(chatThreads.userId, taken.userId),
        ),
      )
      .innerJoin(
        input,
        and(
          eq(input.id, terminal.runId),
          eq(input.chatThreadId, terminal.chatThreadId),
        ),
      )
      .leftJoin(
        chatEvents,
        and(
          eq(chatEvents.id, outputId),
          eq(chatEvents.eventType, "output.message"),
          eq(chatEvents.runId, terminal.runId),
          eq(chatEvents.chatThreadId, terminal.chatThreadId),
        ),
      )
      .where(
        and(
          // Discard stale work after the same one-hour horizon as APNs and FCM.
          gt(taken.createdAt, completionPushCutoff()),
          eq(chatThreads.hidden, false),
          eq(chatThreads.archived, false),
          eq(chatThreads.muted, false),
          or(isNull(outputId), isNotNull(chatEvents.id)),
        ),
      );
    signal.throwIfAborted();
    return row;
  },
);

export const consumeCompletionPush$ = command(
  async ({ set }, id: string, signal: AbortSignal) => {
    const row = await set(takeCompletionPush$, id, signal);
    if (!row || isExternalDeliveryContextType(row.contextType)) {
      return false;
    }
    const result = await settle(
      set(
        sendUserPushNotifications$,
        {
          ...row,
          status: "completed",
          prompt: runInputPrompt(row.userMessage),
        },
        signal,
      ),
      signal,
    );
    if (!result.ok) {
      log.warn("Failed to deliver completed chat push", {
        runId: row.runId,
        failure: completedChatCallbackFailure(result.error),
      });
    }
    return true;
  },
);

// Pick up missed diagnostics events within the existing bounded cron window.
// Take each job only as it starts so interruption leaves the rest pending.
export const processPendingCompletionPushes$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const db = get(db$);
    const limit = 4;
    const cutoff = completionPushCutoff(
      sql`(statement_timestamp() AT TIME ZONE 'UTC')`,
    );
    // These one-shot jobs are available at enqueue and never rescheduled.
    // Bound both index scans before sorting so a stale backlog can only
    // occupy spare slots after the oldest live notifications.
    const { availableAt } = backgroundJobs;
    const oldest = (range: SQL) => {
      return db
        .select({ id: backgroundJobs.id, availableAt })
        .from(backgroundJobs)
        .where(and(pending, range))
        .orderBy(asc(availableAt), asc(backgroundJobs.id))
        .limit(limit);
    };
    const candidates = oldest(gt(availableAt, cutoff))
      .unionAll(oldest(lte(availableAt, cutoff)))
      .as("candidates");
    const jobs = await db
      .select({ id: candidates.id })
      .from(candidates)
      .orderBy(
        desc(gt(candidates.availableAt, cutoff)),
        asc(candidates.availableAt),
        asc(candidates.id),
      )
      .limit(limit);
    signal.throwIfAborted();
    // Tail can take a later candidate while cron is sending an earlier one.
    let processed = 0;
    for (const { id } of jobs) {
      if (await set(consumeCompletionPush$, id, signal)) {
        processed++;
      }
    }
    return processed;
  },
);
