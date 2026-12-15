import { publishAgentSuggestionsChangedSafely } from "../external/realtime";
import {
  chatEvents,
  chatEventTerminalPredicate,
} from "@okouai/db/schema/chat-event";
import {
  morningBriefScheduleClaims,
  type MorningBriefScheduleClaimSettlement,
} from "@okouai/db/schema/morning-brief-schedule-claim";
import { workflowAutomations } from "@okouai/db/runtime/workflow-automation";
import { command } from "ccstate";
import { and, eq, getTableColumns, max, sql } from "drizzle-orm";
import { boolean, literal, object } from "zod";
import { parseRawRows } from "../../lib/db-raw-rows";
import { pgTextDecoder } from "../../lib/db-structured-result";

import { logger } from "../../lib/log";
import { nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import { settle } from "../utils";
import { workflowAutomationColumns } from "./autonomy-budget-schema.service";
import {
  prepareAutomationDisabledFeedEvent$,
  type PreparedAutomationDisabledFeedEvent,
} from "./automation-disabled-feed-event.service";
import { advanceTimeAutomationAfterCompletion } from "./time-automation";

import {
  MORNING_BRIEF_SETTLEMENT_CLAIM_LOST,
  morningBriefScheduleSettlementClaimCondition,
  morningBriefScheduleSettlementPublicationSql,
  type InFlightScheduleAdvance,
} from "./workflow-schedule-settlement";

type AutomationRow = typeof workflowAutomations.$inferSelect;

const log = logger("MorningBriefScheduleClaim");

/** Preserve the failure limit for occurrences admitted by the previous scheduler. */
const MAX_CONSECUTIVE_FAILURES = 3;

/** How the caller identifies the occurrence it is settling. */
type MorningBriefScheduleSettlementSubject =
  | { readonly kind: "claim"; readonly claimId: string }
  | { readonly kind: "run"; readonly runId: string };

interface SettleMorningBriefScheduleInput {
  readonly automationId: string;
  readonly subject: MorningBriefScheduleSettlementSubject;
  readonly settlement: Exclude<
    MorningBriefScheduleClaimSettlement,
    "unsettled"
  >;
  readonly isCreditError?: boolean;
}

interface SettleMorningBriefScheduleArgs extends SettleMorningBriefScheduleInput {
  readonly isCreditError: boolean;
}

function settlementClaimCondition(args: SettleMorningBriefScheduleInput) {
  return and(
    eq(morningBriefScheduleClaims.automationId, args.automationId),
    args.subject.kind === "claim"
      ? eq(morningBriefScheduleClaims.id, args.subject.claimId)
      : eq(morningBriefScheduleClaims.runId, args.subject.runId),
  );
}

const prepareMorningBriefScheduleSettlement$ = command(
  async (
    { set },
    args: SettleMorningBriefScheduleInput,
    signal?: AbortSignal,
  ): Promise<SettleMorningBriefScheduleArgs | null> => {
    const db = set(writeDb$);
    const inspectCreditError =
      args.isCreditError === undefined &&
      args.subject.kind === "run" &&
      args.settlement !== "completed";
    // The exact journal binding authorizes this read; no unrelated Run is inspected.
    const [binding] = inspectCreditError
      ? await db
          .select({
            id: morningBriefScheduleClaims.id,
            failureReason: chatEvents.failureReason,
          })
          .from(morningBriefScheduleClaims)
          .leftJoin(
            chatEvents,
            and(
              eq(chatEvents.runId, morningBriefScheduleClaims.runId),
              chatEventTerminalPredicate(chatEvents.eventType),
            ),
          )
          .where(settlementClaimCondition(args))
          .limit(1)
      : await db
          .select({ id: morningBriefScheduleClaims.id })
          .from(morningBriefScheduleClaims)
          .where(settlementClaimCondition(args))
          .limit(1);
    signal?.throwIfAborted();
    if (!binding) {
      return null;
    }
    const isCreditError = inspectCreditError
      ? "failureReason" in binding &&
        binding.failureReason === "insufficient_credits"
      : (args.isCreditError ?? false);
    return { ...args, isCreditError };
  },
);

function legacyMorningBriefSettlementPlan(
  automation: AutomationRow,
  args: SettleMorningBriefScheduleArgs,
  settledAt: Date,
) {
  if (
    !automation.enabled ||
    automation.nextRunAt !== null ||
    automation.scheduleType !== "cron"
  ) {
    return null;
  }
  const consecutiveFailures =
    args.settlement === "completed"
      ? 0
      : automation.consecutiveFailures + (args.isCreditError ? 0 : 1);
  const shouldDisable =
    !args.isCreditError && consecutiveFailures >= MAX_CONSECUTIVE_FAILURES;
  const nextRunAt = advanceTimeAutomationAfterCompletion({
    scheduleType: "cron",
    cronExpression: automation.cronExpression,
    intervalSeconds: automation.intervalSeconds,
    timezone: automation.timezone,
    completedAt: settledAt,
    shouldDisable: false,
  });
  const advance: InFlightScheduleAdvance = {
    automationId: args.automationId,
    read: {
      scheduleType: "cron",
      cronExpression: automation.cronExpression,
      intervalSeconds: automation.intervalSeconds,
      timezone: automation.timezone,
    },
    automationValues: {
      consecutiveFailures,
      ...(shouldDisable ? { enabled: false } : {}),
      nextRunAt,
      updatedAt: settledAt,
    },
    at: settledAt,
    requireEmptySlot: true,
  };
  return { shouldDisable, consecutiveFailures, advance };
}

type MorningBriefScheduleSettlementOutcome = {
  readonly orgId: string | null;
  readonly userId: string | null;
  readonly consecutiveFailures: number;
} | null;

/** Another settler already settled this occurrence; roll back this transaction. */
class MorningBriefClaimAlreadySettled extends Error {}

interface PreparedMorningBriefScheduleSettlement {
  readonly automationRevision: string;
  readonly claim: typeof morningBriefScheduleClaims.$inferSelect;
  readonly settledAt: Date;
  readonly plan: ReturnType<typeof legacyMorningBriefSettlementPlan>;
  readonly feedEvent: PreparedAutomationDisabledFeedEvent | null;
}

const morningBriefSettlementPublicationRow = object({
  candidate_present: boolean(),
  automation_current: boolean(),
  advanced: boolean(),
  settled: boolean(),
  assertion: literal(0),
}).strict();

function isMorningBriefSettlementClaimLost(error: unknown): boolean {
  const cause = error instanceof Error ? error.cause : undefined;
  return (
    typeof cause === "object" &&
    cause !== null &&
    "code" in cause &&
    cause.code === "22P02" &&
    "message" in cause &&
    cause.message ===
      `invalid input syntax for type integer: "${MORNING_BRIEF_SETTLEMENT_CLAIM_LOST}"`
  );
}

const prepareMorningBriefSchedulePublication$ = command(
  async (
    { set },
    args: SettleMorningBriefScheduleArgs,
  ): Promise<PreparedMorningBriefScheduleSettlement | null> => {
    const db = set(writeDb$);
    const latestClaim = db
      .select({
        maxClaimSequence: max(morningBriefScheduleClaims.claimSequence)
          .mapWith(morningBriefScheduleClaims.claimSequence)
          .as("max_claim_sequence"),
      })
      .from(morningBriefScheduleClaims)
      .where(eq(morningBriefScheduleClaims.automationId, args.automationId))
      .as("latest_claim");
    const [observed] = await db
      .select({
        automation: workflowAutomationColumns(),
        revision: sql`${workflowAutomations}.xmin::text`.mapWith(pgTextDecoder),
        claim: getTableColumns(morningBriefScheduleClaims),
        maxClaimSequence: latestClaim.maxClaimSequence,
      })
      .from(workflowAutomations)
      .innerJoin(
        morningBriefScheduleClaims,
        and(
          eq(morningBriefScheduleClaims.automationId, workflowAutomations.id),
          settlementClaimCondition(args),
        ),
      )
      .leftJoin(latestClaim, sql`true`)
      .where(eq(workflowAutomations.id, args.automationId))
      .limit(1);
    if (
      !observed ||
      observed.claim.settlement !== "unsettled" ||
      observed.maxClaimSequence !== observed.claim.claimSequence
    ) {
      return null;
    }
    const settledAt = nowDate();
    const plan = legacyMorningBriefSettlementPlan(
      observed.automation,
      args,
      settledAt,
    );
    const feedEvent = plan?.shouldDisable
      ? await set(
          prepareAutomationDisabledFeedEvent$,
          observed.automation,
          settledAt,
        )
      : null;
    return {
      automationRevision: observed.revision,
      claim: observed.claim,
      settledAt,
      plan,
      feedEvent,
    };
  },
);

const publishMorningBriefScheduleSettlement$ = command(
  async (
    { set },
    args: SettleMorningBriefScheduleArgs,
    prepared: PreparedMorningBriefScheduleSettlement,
  ): Promise<MorningBriefScheduleSettlementOutcome> => {
    const db = set(writeDb$);
    const identity = {
      automationId: args.automationId,
      claimId: prepared.claim.id,
      claimSequence: prepared.claim.claimSequence,
    };
    const statement = morningBriefScheduleSettlementPublicationSql({
      ...identity,
      automationRevision: prepared.automationRevision,
      settlement: args.settlement,
      settledAt: prepared.settledAt,
      advance: prepared.plan?.advance ?? null,
      feedEvent: prepared.feedEvent,
    });
    const executed = await settle(
      (async () => {
        return parseRawRows(
          morningBriefSettlementPublicationRow,
          await db.execute(statement),
        );
      })(),
    );
    if (!executed.ok) {
      if (isMorningBriefSettlementClaimLost(executed.error)) {
        throw new MorningBriefClaimAlreadySettled();
      }
      throw executed.error;
    }
    const [receipt] = executed.value;
    if (
      executed.value.length !== 1 ||
      !receipt ||
      (receipt.advanced && !receipt.settled)
    ) {
      throw new Error("Invalid Morning Brief settlement publication receipt");
    }
    if (!receipt.candidate_present) {
      return null;
    }
    if (
      !receipt.automation_current ||
      (prepared.plan !== null && !receipt.advanced)
    ) {
      const [current] = await db
        .select({ id: morningBriefScheduleClaims.id })
        .from(morningBriefScheduleClaims)
        .where(morningBriefScheduleSettlementClaimCondition(identity))
        .limit(1);
      if (!current) {
        return null;
      }
      throw new Error("Morning Brief schedule changed while settling; retry");
    }
    const outcome =
      prepared.plan?.shouldDisable && receipt.advanced && receipt.settled
        ? {
            orgId: prepared.claim.orgId,
            userId: prepared.claim.ownerUserId,
            consecutiveFailures: prepared.plan.consecutiveFailures,
          }
        : null;
    if (outcome) {
      if (prepared.feedEvent) {
        await publishAgentSuggestionsChangedSafely(prepared.feedEvent);
      }
      // Publication already committed; report an actual pause before the caller observes cancellation.
      log.warn(
        "Morning Brief paused after consecutive failures; recovery is scheduled",
        { automationId: args.automationId, ...outcome },
      );
    }
    return outcome;
  },
);

/** Settle the Official occurrence and its successor in one atomic publication. */
const commitMorningBriefScheduleSettlement$ = command(
  async (
    { set },
    args: SettleMorningBriefScheduleArgs,
    signal?: AbortSignal,
  ): Promise<void> => {
    const result = await settle(
      (async () => {
        const prepared = await set(
          prepareMorningBriefSchedulePublication$,
          args,
        );
        signal?.throwIfAborted();
        if (!prepared) {
          return null;
        }
        const outcome = await set(
          publishMorningBriefScheduleSettlement$,
          args,
          prepared,
        );
        signal?.throwIfAborted();
        return outcome;
      })(),
      signal,
    );
    signal?.throwIfAborted();
    if (!result.ok) {
      if (result.error instanceof MorningBriefClaimAlreadySettled) {
        return;
      }
      throw result.error;
    }
  },
);

export const settleMorningBriefScheduleForRun$ = command(
  async (
    { set },
    args: {
      readonly automationId: string;
      readonly runId: string;
      readonly settlement: Exclude<
        MorningBriefScheduleClaimSettlement,
        "unsettled" | "pre_run_failure"
      >;
    },
    signal?: AbortSignal,
  ): Promise<boolean> => {
    const prepared = await set(
      prepareMorningBriefScheduleSettlement$,
      {
        automationId: args.automationId,
        subject: { kind: "run", runId: args.runId },
        settlement: args.settlement,
      },
      signal,
    );
    if (!prepared) {
      return false;
    }
    await set(commitMorningBriefScheduleSettlement$, prepared, signal);
    return true;
  },
);

export const settleMorningBriefSchedulePreRunFailure$ = command(
  async (
    { set },
    args: {
      readonly automationId: string;
      readonly claimId: string;
      readonly isCreditError: boolean;
    },
    signal?: AbortSignal,
  ): Promise<void> => {
    const prepared = await set(
      prepareMorningBriefScheduleSettlement$,
      {
        automationId: args.automationId,
        subject: { kind: "claim", claimId: args.claimId },
        settlement: "pre_run_failure",
        isCreditError: args.isCreditError,
      },
      signal,
    );
    if (prepared) {
      await set(commitMorningBriefScheduleSettlement$, prepared, signal);
    }
  },
);

export const morningBriefScheduleClaimBound$ = command(
  async ({ get }, runId: string, signal: AbortSignal): Promise<boolean> => {
    const [bound] = await get(db$)
      .select({ id: morningBriefScheduleClaims.id })
      .from(morningBriefScheduleClaims)
      .where(eq(morningBriefScheduleClaims.runId, runId))
      .limit(1);
    signal.throwIfAborted();
    return bound !== undefined;
  },
);
