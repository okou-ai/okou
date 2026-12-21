import { publishCommittedChatThreadEvents$ } from "./chat-event-publication.service";
import { command } from "ccstate";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { loadUserFeatureSwitchContext$ } from "./feature-switches.service";
import { codexQuestionFormUrl } from "./codex-question-form";
import { logger } from "../../lib/log";
import { safeSqlStateCode } from "../../lib/pg-errors";
import { recordSandboxOperation } from "../external/sandbox-op-log";
import { and, eq, isNotNull, isNull } from "drizzle-orm";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { publicAssistantBalanceError } from "./run-balance-presentation";

import type { AgentEvent, RunEventBatch } from "../../lib/run-events";
import { settleIncludingAbort } from "../utils";
import { nowDate } from "../../lib/time";
import { writeDb$ } from "../external/db";

import {
  appendAssistantEventRows$,
  type InsertAssistantEventsInput,
} from "./chat-event-shared.service";
import { recordFirstAssistantEventAcknowledgementMetric } from "./chat-first-assistant-event-metric.service";
import {
  assertRunOutputOwner,
  prepareRunOutputOwnership$,
  type PreparedRunOutputOwnership,
  type RunOutputDiagnostics,
} from "./run-content-ownership.service";

const log = logger("api:run-output-projection");

type RunOutputMaterializationResult = "accepted" | "ignored-timeout";

interface RunOutputEventAdmission {
  readonly diagnostics: RunOutputDiagnostics;
  readonly payload: RunEventBatch;
}

function recordOf(value: unknown): Record<string, unknown> | null {
  return typeof value === "object" && value !== null
    ? (value as Record<string, unknown>)
    : null;
}

function anthropicMessageText(event: AgentEvent): string | null {
  if (event.type !== "assistant") {
    return null;
  }

  const message = recordOf(event.message);
  const content = message?.content;
  if (!Array.isArray(content)) {
    return null;
  }

  const parts: string[] = [];
  for (const block of content) {
    const record = recordOf(block);
    if (
      record?.type === "text" &&
      typeof record.text === "string" &&
      record.text.trim().length > 0
    ) {
      parts.push(record.text);
    }
  }
  if (parts.length === 0) {
    return null;
  }
  return parts.length === 1 ? parts[0]! : parts.join("\n\n");
}

function codexAgentMessageText(event: AgentEvent): string | null {
  if (event.type !== "item.completed") {
    return null;
  }
  const item = recordOf(event.item);
  if (
    item?.type !== "agent_message" ||
    typeof item.text !== "string" ||
    item.text.trim().length === 0
  ) {
    return null;
  }
  return item.text;
}

function asyncFormQuestions(event: AgentEvent): unknown[] | undefined {
  const item = event.type === "item.completed" ? recordOf(event.item) : null;
  return item?.type === "agent_message" &&
    item.delivery === "async" &&
    Array.isArray(item.questions) &&
    item.questions.length >= 2
    ? item.questions
    : undefined;
}

function assistantMessageText(event: AgentEvent): string | null {
  return anthropicMessageText(event) ?? codexAgentMessageText(event);
}

function hasAssistantEventItems(events: readonly AgentEvent[]): boolean {
  return events.some((event) => {
    return assistantMessageText(event) !== null;
  });
}

function eventOutputId(event: AgentEvent): string {
  if (typeof event.runEventId === "string") {
    return event.runEventId;
  }
  const item = recordOf(event.item);
  if (typeof item?.id === "string") {
    return item.id;
  }

  return `event:${event.sequenceNumber}`;
}

function assistantEventItems(args: {
  readonly events: readonly AgentEvent[];
  readonly runId: string;
  readonly formThreadId?: string;
  readonly modelProvider: string | null;
}): InsertAssistantEventsInput["items"] {
  const items: InsertAssistantEventsInput["items"][number][] = [];
  const events = [...args.events].sort((left, right) => {
    return left.sequenceNumber - right.sequenceNumber;
  });
  for (const event of events) {
    const messageText = assistantMessageText(event);
    if (messageText !== null) {
      const balanceError = publicAssistantBalanceError(
        event,
        args.modelProvider,
      );
      const runEventId = eventOutputId(event);
      const questions = asyncFormQuestions(event);
      const formUrl =
        args.formThreadId && questions && balanceError === undefined
          ? codexQuestionFormUrl(
              args.formThreadId,
              args.runId,
              runEventId,
              questions,
            )
          : undefined;
      items.push({
        runEventSequenceNumber: event.sequenceNumber,
        runEventId,
        ...(balanceError === undefined
          ? { eventType: "output.message", content: formUrl ?? messageText }
          : { eventType: "output.error", error: balanceError }),
      });
    }
  }
  return items;
}

interface AssistantEventInsertion {
  readonly insertedRowCount: number;
  readonly syncThroughSeqId: number | undefined;
  readonly shouldAttemptFirstAssistantEventClaim: boolean;
}

interface AdmittedRunOutputArgs {
  readonly payload: RunEventBatch;
  readonly diagnostics: RunOutputDiagnostics;
  readonly insertion: AssistantEventInsertion | undefined;
}

/** The metric is best effort after the event commit; failures only log. */
async function observeFirstAssistantMetricWrite<T>(
  args: AdmittedRunOutputArgs,
  startedAt: number,
  write: Promise<T>,
  signal: AbortSignal,
): Promise<T | undefined> {
  const result = await settleIncludingAbort(write);
  recordSandboxOperation({
    sandboxType: "runner",
    actionType: "run_output_first_assistant_metric",
    durationMs: performance.now() - startedAt,
    success: result.ok,
    runId: args.payload.runId,
  });
  if (result.ok) {
    return result.value;
  }
  log.warn("First assistant metric write failed after event commit", {
    runId: args.payload.runId,
    errorCode: safeSqlStateCode(result.error),
  });
  signal.throwIfAborted();
  return undefined;
}

const materializeAdmittedRunOutputEvents$ = command(
  async (
    { set },
    args: AdmittedRunOutputArgs,
    signal: AbortSignal,
  ): Promise<void> => {
    const db = set(writeDb$);
    const { payload } = args;

    let firstAssistantAcknowledgement = null;
    if (args.insertion?.shouldAttemptFirstAssistantEventClaim ?? false) {
      const acknowledgedAt = nowDate();
      args.diagnostics.enter("first_assistant_metric");
      const acknowledgementStartedAt = performance.now();
      const [firstAssistantClaim] =
        (await observeFirstAssistantMetricWrite(
          args,
          acknowledgementStartedAt,
          // The active row alone claims the first acknowledgement.
          db
            .update(activeAgentRuns)
            .set({ firstAssistantEventAcknowledgedAt: acknowledgedAt })
            .where(
              and(
                eq(activeAgentRuns.runId, payload.runId),
                isNotNull(activeAgentRuns.apiStartedAt),
                isNull(activeAgentRuns.firstAssistantEventAcknowledgedAt),
              ),
            )
            .returning({ apiStartedAt: activeAgentRuns.apiStartedAt }),
          signal,
        )) ?? [];
      firstAssistantAcknowledgement = firstAssistantClaim?.apiStartedAt
        ? {
            apiStartedAt: firstAssistantClaim.apiStartedAt.getTime(),
            acknowledgedAt: acknowledgedAt.getTime(),
          }
        : null;
    }
    if (firstAssistantAcknowledgement) {
      recordFirstAssistantEventAcknowledgementMetric({
        runId: payload.runId,
        ...firstAssistantAcknowledgement,
      });
    }
    signal.throwIfAborted();
  },
);

const materializePreparedRunOutputEvents$ = command(
  async (
    { set },
    args: {
      readonly payload: RunEventBatch;
      readonly preparedOwnership: PreparedRunOutputOwnership;
      readonly diagnostics: RunOutputDiagnostics;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    // Initialize the database before ownership and event side effects.
    set(writeDb$);
    const { payload, preparedOwnership, diagnostics } = args;
    const { ownership } = preparedOwnership;
    // No transaction or run lock: a timeout committed after preparation may admit
    // this batch. The single reserve+insert statement is the only write here.
    assertRunOutputOwner(ownership, payload.owner);
    signal.throwIfAborted();
    const thread =
      ownership.triggerSource !== null && ownership.thread
        ? { ...ownership.thread, orgId: ownership.orgId }
        : null;
    let formThreadId: string | undefined;
    if (
      thread &&
      (ownership.triggerSource === "web" ||
        ownership.triggerSource === "agent") &&
      payload.events.some((event) => {
        return asyncFormQuestions(event) !== undefined;
      })
    ) {
      const features = await set(
        loadUserFeatureSwitchContext$,
        ownership.orgId,
        ownership.userId,
        signal,
      );
      signal.throwIfAborted();
      if (isFeatureEnabled(FeatureSwitchKey.ChatForms, features)) {
        formThreadId = thread.chatThreadId;
      }
    }
    const items = assistantEventItems({
      events: payload.events,
      modelProvider: preparedOwnership.modelProvider,
      runId: payload.runId,
      formThreadId,
    });
    diagnostics.enter("chat_event_append");
    const insertion = thread
      ? await set(
          appendAssistantEventRows$,
          {
            runId: payload.runId,
            threadId: thread.chatThreadId,
            userId: thread.userId,
            orgId: thread.orgId,
            items,
          },
          signal,
        )
      : undefined;
    signal.throwIfAborted();
    // Auxiliary failures must not hide a committed event from live clients.
    // Retried receipts dedupe the row and therefore cannot own this wakeup.
    if (thread && insertion?.insertedRowCount) {
      await set(
        publishCommittedChatThreadEvents$,
        {
          userId: thread.userId,
          orgId: thread.orgId,
          threadId: thread.chatThreadId,
          threadHidden: thread.hidden,
          ...(insertion?.syncThroughSeqId !== undefined
            ? { syncThroughSeqId: insertion.syncThroughSeqId }
            : {}),
        },
        signal,
      );
    }
    await set(
      materializeAdmittedRunOutputEvents$,
      {
        payload,
        insertion,
        diagnostics,
      },
      signal,
    );
  },
);

const prepareAndMaterializeRunOutputEvents$ = command(
  async (
    { set },
    admission: RunOutputEventAdmission,
    signal: AbortSignal,
  ): Promise<RunOutputMaterializationResult> => {
    const { payload, diagnostics } = admission;
    diagnostics.startAttempt("preparation");

    const preparedOwnership = await set(
      prepareRunOutputOwnership$,
      payload.runId,
      diagnostics,
      { includeThread: hasAssistantEventItems(payload.events) },
    );
    signal.throwIfAborted();
    if (!preparedOwnership) {
      return "ignored-timeout";
    }
    diagnostics.enter("preparation");
    await set(
      materializePreparedRunOutputEvents$,
      { payload, preparedOwnership, diagnostics },
      signal,
    );
    return "accepted";
  },
);

export const materializeRunOutputEvents$ = command(
  async (
    { set },
    admission: RunOutputEventAdmission,
    signal: AbortSignal,
  ): Promise<RunOutputMaterializationResult> => {
    const result = await settleIncludingAbort(
      set(prepareAndMaterializeRunOutputEvents$, admission, signal),
    );
    if (signal.aborted) {
      admission.diagnostics.clear();
    }
    if (!result.ok) {
      admission.diagnostics.recordFailure(result.error);
      throw result.error;
    }
    admission.diagnostics.clear();
    return result.value;
  },
);
