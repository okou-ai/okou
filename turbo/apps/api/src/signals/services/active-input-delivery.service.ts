import { isGmailRunFile } from "@okouai/api-contracts/validators/gmail-attachments";
import { chatEventCommandResultSchema } from "./chat-event-append.service";
import { parseRawRows } from "../../lib/db-raw-rows";
import { command } from "ccstate";
import { runStatusSchema } from "@okouai/api-contracts/contracts/runs";
import {
  readPresentationPreferenceContext,
  type PresentationPreferenceContext,
} from "@okouai/api-contracts/contracts/presentation-preference-context";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import {
  chatEvents,
  chatEventTerminalPredicate,
} from "@okouai/db/schema/chat-event";
import { lastThreadRunMeta } from "@okouai/db/schema/last-thread-run-meta";
import { and, desc, eq, inArray, isNotNull } from "drizzle-orm";
import { alias } from "drizzle-orm/pg-core";

import { logger } from "../../lib/log";
import { recordTemplateUsage } from "../../lib/template-usage-log";
import { resolveThreadGenerationTemplates } from "../../lib/thread-generation-template";
import { nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import { settle } from "../utils";
import { DiscordQueuedLaunchUnavailableError } from "./discord-queued-launch-context.service";
import { WechatLaunchUnavailableError } from "./wechat-context.service";
import {
  activeInputDeliveryPromptFitsControlPayload,
  activeInputSourceFields,
  materializeActiveInputSource$,
  type ActiveInputSourceRow,
} from "./active-input-prompt.service";
import { runTimeBudgetEventIdForRun } from "./assistant-event-id";
import {
  chatEventReplacementInsertSql,
  type NewChatEvent,
} from "./chat-event.service";
import {
  loadRevokedChatEventIds$,
  pendingChatInputsReadPlan,
  pendingChatInputsFromRows,
} from "./chat-event-queue.service";
import type { NextSteerableInput } from "@okouai/api-contracts/contracts/runners";
import { projectUserMessage } from "./chat-user-message.service";
import { canonicalChatEventUserMessage } from "./canonical-chat-event-read.service";

/*
 * Steering a pending input into a running sandbox run.
 *
 * The runner reads the next steerable input and declares the source chat event
 * ID it handed to the model. The declaration consumes the source by appending
 * a replacement that carries the run ID and revokes the source. The unique
 * revoke edge is the only mutual exclusion against pick, recall and other
 * consumers: the loser re-reads the revoker and treats a replacement by the
 * same run as already steered.
 */

const L = logger("active-input-delivery");

interface ActiveInputDeliveryScope {
  readonly runId: string;
  readonly chatThreadId: string;
  readonly userId: string;
  readonly orgId: string;
  readonly running: boolean;
}

interface ActiveInputRunThread {
  readonly runId: string;
  readonly chatThreadId: string;
}

type SteeredInputDeclarationResult =
  | {
      readonly outcome: "steered";
      readonly replacementsAppended: boolean;
      readonly chatThreadId: string;
    }
  | {
      readonly outcome: "conflict";
      readonly reason: "input_already_consumed" | "run_not_running";
    }
  | { readonly outcome: "not_found" }
  | { readonly outcome: "forbidden" };

type NextSteerableInputResult =
  | { readonly outcome: "found"; readonly input: NextSteerableInput | null }
  | { readonly outcome: "forbidden" };

/**
 * Queue inputs a run consumes in thread order. Budget input is excluded: it is
 * appended whenever the run nears its time limit, so its position says nothing
 * about which queued prompts the run has already taken.
 */
const RUN_QUEUE_INPUT_EVENT_TYPES = [
  "input.prompt",
  "input.automation",
] as const;

type ActiveInputConsumption =
  | { readonly outcome: "appended" }
  | { readonly outcome: "steered" }
  | { readonly outcome: "rejected" }
  | { readonly outcome: "invalid" };

const loadActiveInputDeliveryScope$ = command(
  async (
    { get },
    args: {
      readonly runId: string;
      readonly userId: string;
      readonly orgId: string;
      readonly readThreadId?: string;
    },
    signal: AbortSignal,
  ): Promise<ActiveInputDeliveryScope | null> => {
    const db = get(db$);
    const [row] = await db
      .select({
        runId: activeAgentRuns.runId,
        chatThreadId: activeAgentRuns.chatThreadId,
        userId: activeAgentRuns.userId,
        orgId: activeAgentRuns.orgId,
        status: activeAgentRuns.status,
      })
      .from(activeAgentRuns)
      .where(
        and(
          eq(activeAgentRuns.runId, args.runId),
          eq(activeAgentRuns.userId, args.userId),
          eq(activeAgentRuns.orgId, args.orgId),
          isNotNull(activeAgentRuns.triggerSource),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (row) {
      if (!row.chatThreadId) {
        return null;
      }
      return {
        ...row,
        chatThreadId: row.chatThreadId,
        running: runStatusSchema.parse(row.status ?? "pending") === "running",
      };
    }
    const terminalEvent = db
      .select({ chatThreadId: chatEvents.chatThreadId })
      .from(chatEvents)
      .where(
        and(
          eq(chatEvents.runId, args.runId),
          eq(chatEvents.userId, args.userId),
          eq(chatEvents.orgId, args.orgId),
          chatEventTerminalPredicate(chatEvents.eventType),
        ),
      );
    // Slot release records the last Run before the callback appends its event.
    // Only a read with the signed thread ID can use that proof of retirement.
    const retired = args.readThreadId
      ? terminalEvent.unionAll(
          db
            .select({ chatThreadId: lastThreadRunMeta.chatThreadId })
            .from(lastThreadRunMeta)
            .where(
              and(
                eq(lastThreadRunMeta.chatThreadId, args.readThreadId),
                eq(lastThreadRunMeta.lastRunId, args.runId),
                eq(lastThreadRunMeta.userId, args.userId),
                eq(lastThreadRunMeta.orgId, args.orgId),
                isNotNull(lastThreadRunMeta.completedAt),
              ),
            ),
        )
      : terminalEvent;
    const [terminal] = await retired.limit(1);
    signal.throwIfAborted();
    if (!terminal) {
      return null;
    }
    return {
      runId: args.runId,
      chatThreadId: terminal.chatThreadId,
      userId: args.userId,
      orgId: args.orgId,
      running: false,
    };
  },
);

function replacementTarget(source: ActiveInputSourceRow) {
  return {
    id: source.id,
    chatThreadId: source.chatThreadId,
    createdAt: source.createdAt,
    eventType: source.eventType,
    contextType: source.contextType,
    contextId: source.contextId,
    modelSelection: source.modelSelection,
    autonomyBudget: source.autonomyBudget,
  };
}

const loadActiveInputSource$ = command(
  async (
    { get, set },
    args: {
      readonly chatThreadId: string;
      readonly eventId: string;
      readonly write?: boolean;
    },
  ): Promise<ActiveInputSourceRow | undefined> => {
    const db = args.write ? set(writeDb$) : get(db$);
    const [source] = await db
      .select(activeInputSourceFields())
      .from(chatEvents)
      .where(
        and(
          eq(chatEvents.chatThreadId, args.chatThreadId),
          eq(chatEvents.id, args.eventId),
        ),
      );
    return source;
  },
);

const appendActiveInputReplacement$ = command(
  async (
    { set },
    source: ActiveInputSourceRow,
    replacement: NewChatEvent,
  ): Promise<boolean> => {
    const [row] = parseRawRows(
      chatEventCommandResultSchema,
      await set(writeDb$).execute(
        chatEventReplacementInsertSql(replacementTarget(source), replacement),
      ),
    );
    return row !== undefined;
  },
);

interface SteeringAnchor {
  readonly seqId: number;
  /** The frozen default of the input the run consumed last. */
  readonly presentationPreference: PresentationPreferenceContext | undefined;
}

/**
 * The thread position of the queue input the run consumed last. Its latest
 * replacement is appended when it consumes the input, after prompts queued in
 * the meantime, so the anchor is the position of the input it revoked.
 */
const steeringAnchor$ = command(
  async ({ get }, scope: ActiveInputRunThread): Promise<SteeringAnchor> => {
    const sourceEvents = alias(chatEvents, "steering_source_event");
    const [ownInput] = await get(db$)
      .select({
        seqId: chatEvents.seqId,
        revokesEventId: chatEvents.revokesEventId,
        userMessage: canonicalChatEventUserMessage(),
        sourceSeqId: sourceEvents.seqId,
      })
      .from(chatEvents)
      .leftJoin(
        sourceEvents,
        and(
          eq(sourceEvents.chatThreadId, chatEvents.chatThreadId),
          eq(sourceEvents.id, chatEvents.revokesEventId),
        ),
      )
      .where(
        and(
          eq(chatEvents.chatThreadId, scope.chatThreadId),
          eq(chatEvents.runId, scope.runId),
          inArray(chatEvents.eventType, [...RUN_QUEUE_INPUT_EVENT_TYPES]),
        ),
      )
      .orderBy(desc(chatEvents.seqId))
      .limit(1);
    if (!ownInput) {
      return { seqId: 0, presentationPreference: undefined };
    }
    if (ownInput.userMessage === null) {
      throw new Error("Consumed run input is missing userMessage");
    }
    const presentationPreference = readPresentationPreferenceContext(
      ownInput.userMessage,
    );
    if (ownInput.revokesEventId === null) {
      return { seqId: ownInput.seqId, presentationPreference };
    }
    if (ownInput.sourceSeqId === null) {
      throw new Error("Consumed run input source is missing from its thread");
    }
    return { seqId: ownInput.sourceSeqId, presentationPreference };
  },
);

/**
 * The next run-less, unrevoked prompt or budget a running sandbox may steer.
 * Prompts follow the last consumed queue input; the run's own budget remains
 * eligible regardless of that anchor. Both are returned in sequence order.
 * Read-only.
 * A prompt that cannot be steered as is (its Discord binding is gone, or it
 * exceeds the control payload) yields `null` and stays queued for the next
 * pick, which rejects or launches it; later prompts do not overtake it.
 */
export const loadNextSteerableInput$ = command(
  async (
    { get, set },
    args: {
      readonly runId: string;
      readonly userId: string;
      readonly orgId: string;
      readonly readThreadId: string | undefined;
    },
    signal: AbortSignal,
  ): Promise<NextSteerableInputResult> => {
    const db = get(db$);
    const scope = await set(loadActiveInputDeliveryScope$, args, signal);
    if (!scope) {
      return { outcome: "forbidden" };
    }
    if (!scope.running) {
      return { outcome: "found", input: null };
    }
    const anchor = await set(steeringAnchor$, scope);
    signal.throwIfAborted();
    const read = pendingChatInputsReadPlan({
      chatThreadId: scope.chatThreadId,
      eventTypes: ["input.prompt"],
      budgetForRunId: scope.runId,
      afterSeqId: anchor.seqId,
    });
    const candidates = await db
      .select(read.columns)
      .from(read.from)
      .where(read.where);
    signal.throwIfAborted();
    const revoked = await set(
      loadRevokedChatEventIds$,
      candidates.map(({ id }) => {
        return id;
      }),
    );
    signal.throwIfAborted();
    const [next] = pendingChatInputsFromRows(candidates, revoked);
    if (!next) {
      return { outcome: "found", input: null };
    }
    const source = await set(loadActiveInputSource$, {
      chatThreadId: scope.chatThreadId,
      eventId: next.id,
    });
    signal.throwIfAborted();
    if (!source) {
      throw new Error("Pending steerable input disappeared from its thread");
    }
    // These files can only be delivered with a fresh Run's initial prompt.
    if (source.userMessage?.parts.some(isGmailRunFile)) {
      return { outcome: "found", input: null };
    }
    const prompt = await settle(
      set(
        materializeActiveInputSource$,
        source,
        {
          ...scope,
          previousPresentationPreference: anchor.presentationPreference,
        },
        signal,
      ),
      signal,
    );
    if (!prompt.ok) {
      if (
        !(prompt.error instanceof DiscordQueuedLaunchUnavailableError) &&
        !(prompt.error instanceof WechatLaunchUnavailableError)
      ) {
        throw prompt.error;
      }
      return { outcome: "found", input: null };
    }
    const input = { eventId: source.id, ...prompt.value };
    if (!activeInputDeliveryPromptFitsControlPayload(input)) {
      return { outcome: "found", input: null };
    }
    return { outcome: "found", input };
  },
);

/**
 * The runner handed a prompt or its own budget to the model. Consume it with
 * a replacement; a replacement by this run makes a repeat idempotent, and any
 * other revoker is a conflict the runner ignores.
 */
export const declareSteeredInput$ = command(
  async (
    { set },
    args: {
      readonly runId: string;
      readonly eventId: string;
      readonly userId: string;
      readonly orgId: string;
    },
    signal: AbortSignal,
  ): Promise<SteeredInputDeclarationResult> => {
    const db = set(writeDb$);
    const scope = await set(loadActiveInputDeliveryScope$, args, signal);
    if (!scope) {
      return { outcome: "forbidden" };
    }
    const { running } = scope;
    const sourceEventId = args.eventId;
    const append = running;
    const consumed = await (async (): Promise<ActiveInputConsumption> => {
      const source = await set(loadActiveInputSource$, {
        chatThreadId: scope.chatThreadId,
        eventId: sourceEventId,
        write: true,
      });
      if (
        !source?.userMessage ||
        source.userMessage.parts.some(isGmailRunFile) ||
        (source.eventType !== "input.prompt" &&
          (source.eventType !== "input.budget" ||
            source.contextType !== "agent_run" ||
            source.contextId !== scope.runId))
      ) {
        return { outcome: "invalid" };
      }
      if (append && source.runId === null) {
        const steeredInput = {
          chatThreadId: scope.chatThreadId,
          runId: scope.runId,
          userMessage: source.userMessage,
        };
        const appended = await set(
          appendActiveInputReplacement$,
          source,
          source.eventType === "input.budget"
            ? { ...steeredInput, eventType: "input.budget" }
            : { ...steeredInput, eventType: "input.prompt" },
        );
        if (appended) {
          // Record the committed winner before the caller observes cancellation.
          if (source.eventType === "input.prompt") {
            const projection = projectUserMessage(source.userMessage);
            const { identities } = resolveThreadGenerationTemplates({
              explicit: projection.primaryTemplate,
              explicitTemplates: projection.templates,
              includeManagedImageInstructions: false,
            });
            recordTemplateUsage(
              {
                runId: scope.runId,
                sourceEventId: source.id,
                orgId: scope.orgId,
                userId: scope.userId,
                chatThreadId: scope.chatThreadId,
                dispatchPath: "active-input",
                usedAt: nowDate(),
              },
              identities,
            );
          }
          return { outcome: "appended" };
        }
      }
      const [revoker] = await db
        .select({ eventType: chatEvents.eventType, runId: chatEvents.runId })
        .from(chatEvents)
        .where(eq(chatEvents.revokesEventId, source.id))
        .limit(1);
      return revoker?.runId === scope.runId &&
        revoker.eventType === source.eventType
        ? { outcome: "steered" }
        : { outcome: "rejected" };
    })();
    signal.throwIfAborted();
    if (consumed.outcome === "invalid") {
      return { outcome: "not_found" };
    }
    if (consumed.outcome === "rejected") {
      return {
        outcome: "conflict",
        reason: running ? "input_already_consumed" : "run_not_running",
      };
    }
    return {
      outcome: "steered",
      replacementsAppended: consumed.outcome === "appended",
      chatThreadId: scope.chatThreadId,
    };
  },
);

/**
 * Revoke the run's time budget input when nothing consumed it.
 *
 * Call only after the terminal transition commits. Steering appends while the
 * run is running, so no budget input can appear afterwards. The budget event
 * ID is derived from the run, so this is one primary-key read and one append;
 * the unique revoke edge lets exactly one consumer revoke the source. Best
 * effort: a failed expiry leaves an unconsumed budget that neither a later
 * run's steering nor the ordinary queue picker can consume.
 */
export const expireRunTimeBudgetInput$ = command(
  async (
    { set },
    args: ActiveInputRunThread,
    signal: AbortSignal,
  ): Promise<boolean> => {
    const expired = await settle(set(revokePendingRunTimeBudgetInput$, args));
    signal.throwIfAborted();
    if (!expired.ok) {
      L.error("Failed to expire run time budget input", {
        runId: args.runId,
        error: expired.error,
      });
      return false;
    }
    return expired.value;
  },
);

const revokePendingRunTimeBudgetInput$ = command(
  async ({ set }, args: ActiveInputRunThread): Promise<boolean> => {
    const source = await set(loadActiveInputSource$, {
      chatThreadId: args.chatThreadId,
      eventId: runTimeBudgetEventIdForRun(args.runId),
      write: true,
    });
    if (!source) {
      return false;
    }
    return await set(appendActiveInputReplacement$, source, {
      chatThreadId: args.chatThreadId,
      eventType: "control.revoke",
      runId: args.runId,
    });
  },
);
