import { publishChatThreadMessageCreated$ } from "./chat-event-publication.service";
import { command } from "ccstate";
import { elapsedSinceApiStartMs } from "@okouai/api-contracts/contracts/api-start-time";
import { agentRuns } from "@okouai/db/runtime/agent-run";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { and, count, eq, gte, isNotNull, isNull, sql } from "drizzle-orm";

import { logger } from "../../lib/log";
import { writeDb$ } from "../external/db";

import { recordSandboxOperation } from "../external/sandbox-op-log";
import { now } from "../../lib/time";
import { tapError } from "../utils";

const L = logger("api:chat-first-assistant-message-metric");

/** The real admitted Run remains the first-assistant-event start edge. */
export function recordThreadRunActivationMarkers(
  run: { readonly runId: string },
  apiStartedAt: number,
): void {
  recordFirstAssistantEventEligibility({ runId: run.runId, apiStartedAt });
}

export function recordFirstAssistantEventEligibility(args: {
  readonly runId: string;
  readonly apiStartedAt: number;
}): void {
  recordSandboxOperation({
    sandboxType: "runner",
    actionType: "first_assistant_message_eligible",
    durationMs: 0,
    success: true,
    runId: args.runId,
    timestamp: new Date(args.apiStartedAt).toISOString(),
  });
}

const recordFirstAssistantEventAcknowledgement$ = command(
  async (
    { set },
    args: {
      readonly runId: string;
      readonly acknowledgedAt: number;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    signal.throwIfAborted();
    const acknowledgedAt = new Date(args.acknowledgedAt);
    const db = set(writeDb$);
    const claimedRun = db.$with("first_assistant_claimed_run").as(
      db
        .update(agentRuns)
        .set({
          firstAssistantEventAcknowledgedAt: acknowledgedAt,
        })
        .where(
          and(
            eq(agentRuns.id, args.runId),
            isNotNull(agentRuns.apiStartedAt),
            isNull(agentRuns.firstAssistantEventAcknowledgedAt),
          ),
        )
        .returning({ id: agentRuns.id }),
    );
    // The Run dual-write keeps the existing Run -> active lock order; the
    // active row alone claims the first acknowledgement.
    const claimedActive = db.$with("first_assistant_claimed_active").as(
      db
        .update(activeAgentRuns)
        .set({
          firstAssistantEventAcknowledgedAt: acknowledgedAt,
        })
        .where(
          and(
            eq(activeAgentRuns.runId, args.runId),
            isNotNull(activeAgentRuns.apiStartedAt),
            isNull(activeAgentRuns.firstAssistantEventAcknowledgedAt),
            gte(sql`(SELECT ${count()} FROM first_assistant_claimed_run)`, 0),
          ),
        )
        .returning({
          runId: activeAgentRuns.runId,
          apiStartedAt: activeAgentRuns.apiStartedAt,
        }),
    );
    const [claimed] = await db
      .with(claimedRun, claimedActive)
      .select({ apiStartedAt: claimedActive.apiStartedAt })
      .from(claimedActive);
    signal.throwIfAborted();
    if (!claimed?.apiStartedAt) {
      return;
    }

    recordFirstAssistantEventAcknowledgementMetric({
      runId: args.runId,
      apiStartedAt: claimed.apiStartedAt.getTime(),
      acknowledgedAt: args.acknowledgedAt,
    });
  },
);

export function recordFirstAssistantEventAcknowledgementMetric(args: {
  readonly runId: string;
  readonly apiStartedAt: number;
  readonly acknowledgedAt: number;
}): void {
  const durationMs = elapsedSinceApiStartMs(
    args.apiStartedAt,
    args.acknowledgedAt,
  );
  if (durationMs === undefined) {
    return;
  }

  recordSandboxOperation({
    sandboxType: "runner",
    actionType: "api_to_first_assistant_message",
    durationMs,
    success: true,
    runId: args.runId,
    timestamp: new Date(args.acknowledgedAt).toISOString(),
  });
}

export const publishFirstAssistantEventCreatedSafely$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly threadId: string;
      readonly userId: string;
      readonly runId: string;
      readonly syncThroughSeqId?: number;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    signal.throwIfAborted();
    await set(publishChatThreadMessageCreated$, args, signal);
    signal.throwIfAborted();
    const acknowledgedAt = now();
    await tapError(
      set(
        recordFirstAssistantEventAcknowledgement$,
        {
          runId: args.runId,
          acknowledgedAt,
        },
        signal,
      ),
      (error) => {
        L.warn("Failed to record first assistant message acknowledgement", {
          runId: args.runId,
          error,
        });
      },
    );
    signal.throwIfAborted();
  },
);
