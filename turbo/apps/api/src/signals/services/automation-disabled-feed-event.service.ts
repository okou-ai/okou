import { workflowAutomations } from "@okouai/db/runtime/workflow-automation";
import { workflows } from "@okouai/db/schema/workflow";
import { feedPreferences } from "@okouai/db/schema/feed-preference";
import { command } from "ccstate";
import { and, eq, sql, type SQL } from "drizzle-orm";
import type { PgUpdateSetSource } from "drizzle-orm/pg-core";
import { db$, writeDb$ } from "../external/db";
import {
  automationDisabledFeedEventInsertSql,
  automationDisableTransitionColumns,
} from "./automation-disabled-feed-event-sql";

export interface PreparedAutomationDisabledFeedEvent {
  readonly automationId: string;
  readonly workflowId: string;
  readonly orgId: string;
  readonly userId: string;
  readonly automationName: string;
  readonly disabledAt: string;
  readonly id: string;
}

/** Commit an automation failure update together with its optional disabled feed event. */
export const commitAutomationDisableTransition$ = command(
  async (
    { set },
    args: {
      readonly values: PgUpdateSetSource<typeof workflowAutomations>;
      readonly where: SQL | undefined;
      readonly feedEvent: PreparedAutomationDisabledFeedEvent | null;
    },
    signal?: AbortSignal,
  ) => {
    const db = set(writeDb$);
    const transition = db
      .$with("automation_disable_transition")
      .as(
        db
          .update(workflowAutomations)
          .set(args.values)
          .where(args.where)
          .returning(automationDisableTransitionColumns()),
      );
    const notice = db
      .$with("automation_disable_feed_event", {})
      .as(
        automationDisabledFeedEventInsertSql(
          args.feedEvent,
          sql.identifier("automation_disable_transition"),
        ),
      );
    const [committed] = await db
      .with(transition, notice)
      .select({
        id: transition.id,
        enabled: transition.enabled,
        consecutiveFailures: transition.consecutiveFailures,
      })
      .from(transition);
    signal?.throwIfAborted();
    return committed ?? null;
  },
);

/** Prepare the owner's audience before the owning atomic disable statement. */
export const prepareAutomationDisabledFeedEvent$ = command(
  async (
    { get },
    automation: typeof workflowAutomations.$inferSelect,
    disabledAt: Date,
    signal?: AbortSignal,
  ): Promise<PreparedAutomationDisabledFeedEvent | null> => {
    if (
      !automation.enabled ||
      automation.kind !== "schedule" ||
      (automation.scheduleType !== "cron" && automation.scheduleType !== "loop")
    ) {
      return null;
    }
    const [workflow] = await get(db$)
      .select({
        name: workflows.name,
        systemUpdates: feedPreferences.systemUpdates,
      })
      .from(workflows)
      .leftJoin(
        feedPreferences,
        and(
          eq(feedPreferences.orgId, automation.orgId),
          eq(feedPreferences.userId, automation.ownerUserId),
        ),
      )
      .where(
        and(
          eq(workflows.id, automation.workflowId),
          eq(workflows.orgId, automation.orgId),
        ),
      )
      .limit(1);
    signal?.throwIfAborted();
    if (!workflow || workflow.systemUpdates === false) {
      return null;
    }
    return {
      automationId: automation.id,
      workflowId: automation.workflowId,
      orgId: automation.orgId,
      userId: automation.ownerUserId,
      automationName: workflow.name,
      disabledAt: disabledAt.toISOString(),
      // This identity belongs to this attempted transition, not the automation's lifetime.
      id: crypto.randomUUID(),
    };
  },
);
