import { deleteFeishuOwnerAccounts$ } from "./feishu-account-cleanup.service";
import { eraseOnboardingDrafts$ } from "./onboarding-draft.service";
import { deletePersonalInstructions$ } from "./personal-instructions.service";
import { deleteMarketingContentGrants$ } from "./marketing-handoff.service";
import { deleteTeamsOwnerAccounts$ } from "./teams-workspace-identity.service";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { workflowAutomations } from "@okouai/db/runtime/workflow-automation";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { morningBriefEnrollments } from "@okouai/db/schema/morning-brief-enrollment";
import { proactiveSchedules } from "@okouai/db/schema/proactive-schedule";
import { morningBriefScheduleClaims } from "@okouai/db/schema/morning-brief-schedule-claim";
import { orgMembersCache } from "@okouai/db/schema/org-members-cache";
import { orgMetadata } from "@okouai/db/schema/org-metadata";
import { queuedChatThreads } from "@okouai/db/schema/queued-chat-thread";
import { command } from "ccstate";
import { and, eq, inArray, isNotNull, ne, notExists, or } from "drizzle-orm";
import { alias, QueryBuilder } from "drizzle-orm/pg-core";
import { logger } from "../../lib/log";
import { nowDate } from "../../lib/time";
import { writeDb$ } from "../external/db";
import { publishCancelToRunnerGroup } from "../external/realtime";
import {
  getStripeClient,
  listAllStripeSubscriptions,
} from "../external/stripe-client";
import { joinAll, tapError } from "../utils";
import { scheduleReleasedSlotPicks$ } from "./pick-chat-run.service";
import { cancelClerkDeletedOwnerRuns$ } from "./agent-run-cancellation.service";
import {
  cancelClerkBannedUserRuns$,
  type DeletedOwner,
} from "./agent-run-terminal-transition.service";
import { appendCanonicalChatEventsSql } from "./chat-event-append.service";
import { pendingChatQueueEventCondition } from "./chat-event-queue.service";
import { finalizeOrgMemberRemovalCleanup$ } from "./org-data.service";
import { cancelAndRefundOrgBillingForDeletion$ } from "./org-deletion-billing.service";
import { publishBrowserInvalidationsForRuns } from "./remote-runtime-wakeup.service";
import { deleteFeatureGuideReceipts$ } from "./feature-guides.service";
import { deleteWechatOwnerData$ } from "./wechat-owner-cleanup.service";
import { deleteEmailOwnerData$ } from "./email-channel-maintenance.service";
import { workflowScheduleRevocationRows } from "./workflow-automation-enqueue.service";

const L = logger("WebhookClerkCleanup");

async function publishCancelBestEffort(
  runnerGroup: string | null,
  runId: string,
): Promise<void> {
  if (!runnerGroup) {
    return;
  }
  await tapError(
    publishCancelToRunnerGroup(runnerGroup, runId, "hard"),
    (error) => {
      L.warn("failed to publish run cancellation", {
        runId,
        runnerGroup,
        error,
      });
    },
  );
}

/** Stop future dispatch without removing the owner's stored content or intent. */
const stopClerkDeletedOwnerSchedules$ = command(
  async ({ set }, owner: DeletedOwner, signal: AbortSignal): Promise<void> => {
    const db = set(writeDb$);
    const stoppedAt = nowDate();
    const removedSchedules = db.$with("removed_proactive_schedules").as(
      db
        .delete(proactiveSchedules)
        .where(
          owner.kind === "user"
            ? eq(proactiveSchedules.userId, owner.userId)
            : eq(proactiveSchedules.orgId, owner.orgId),
        )
        .returning({ task: proactiveSchedules.task }),
    );
    const disabledAutomations = db.$with("disabled_workflow_automations").as(
      db
        .update(workflowAutomations)
        .set({ enabled: false, updatedAt: stoppedAt })
        .where(
          owner.kind === "user"
            ? eq(workflowAutomations.ownerUserId, owner.userId)
            : eq(workflowAutomations.orgId, owner.orgId),
        )
        .returning({ id: workflowAutomations.id }),
    );
    const departedEnrollments = db.$with("departed_morning_briefs").as(
      db
        .update(morningBriefEnrollments)
        .set({ state: "departed", updatedAt: stoppedAt })
        .where(
          and(
            owner.kind === "user"
              ? eq(morningBriefEnrollments.userId, owner.userId)
              : eq(morningBriefEnrollments.orgId, owner.orgId),
            inArray(morningBriefEnrollments.state, ["checking", "pending"]),
          ),
        )
        .returning({ orgId: morningBriefEnrollments.orgId }),
    );
    // Keep journal identity and history; only unsettled occurrences stop.
    await db
      .with(removedSchedules, disabledAutomations, departedEnrollments)
      .update(morningBriefScheduleClaims)
      .set({
        settlement: "revoked",
        settledAt: stoppedAt,
        updatedAt: stoppedAt,
      })
      .where(
        and(
          owner.kind === "user"
            ? eq(morningBriefScheduleClaims.ownerUserId, owner.userId)
            : eq(morningBriefScheduleClaims.orgId, owner.orgId),
          eq(morningBriefScheduleClaims.settlement, "unsettled"),
        ),
      );
    signal.throwIfAborted();
  },
);

/** Revoke queued inputs and remove dispatch markers before the lifecycle owner
 * atomically hard-cancels owned work and releases its slots. Already in-flight
 * requests may finish; this is not a writer fence or reconciliation loop.
 */
const stopClerkDeletedOwnerRuns$ = command(
  async ({ set }, owner: DeletedOwner, signal: AbortSignal): Promise<void> => {
    const db = set(writeDb$);
    // The input events are the queue; dispatch markers alone can be repaired
    // by cron or completion. Append revocations and retain the original events.
    const pendingInputs = await db
      .select({
        id: chatEvents.id,
        chatThreadId: chatEvents.chatThreadId,
        createdAt: chatEvents.createdAt,
        contextType: chatEvents.contextType,
        contextId: chatEvents.contextId,
      })
      .from(chatEvents)
      .innerJoin(chatThreads, eq(chatThreads.id, chatEvents.chatThreadId))
      .where(
        and(
          owner.kind === "user"
            ? eq(chatThreads.userId, owner.userId)
            : eq(chatThreads.orgId, owner.orgId),
          pendingChatQueueEventCondition(),
        ),
      );
    signal.throwIfAborted();
    if (pendingInputs.length > 0) {
      await db.execute(
        appendCanonicalChatEventsSql(
          pendingInputs.flatMap((event) => {
            return workflowScheduleRevocationRows({
              chatThreadId: event.chatThreadId,
              targets: [event],
              currentTime: nowDate(),
            });
          }),
          "any",
        ),
      );
      signal.throwIfAborted();
    }
    await db
      .delete(queuedChatThreads)
      .where(
        owner.kind === "organization"
          ? eq(queuedChatThreads.orgId, owner.orgId)
          : inArray(
              queuedChatThreads.chatThreadId,
              db
                .select({ id: chatThreads.id })
                .from(chatThreads)
                .where(eq(chatThreads.userId, owner.userId)),
            ),
      );
    signal.throwIfAborted();
    const runs = await set(cancelClerkDeletedOwnerRuns$, owner, signal);
    signal.throwIfAborted();
    await joinAll([
      publishBrowserInvalidationsForRuns(runs, null, signal),
      ...runs.map((run) => {
        return publishCancelBestEffort(run.runnerGroup, run.runId);
      }),
    ]);
    signal.throwIfAborted();
  },
);

interface StripeSubscriptionCleanupTargets {
  readonly cancelNowSubscriptionIds: Set<string>;
  readonly cancelAtPeriodEndSubscriptionIds: Set<string>;
  readonly nonRenewingSubscriptionIds: Set<string>;
}

function queueStripeSubscriptionCleanup(
  targets: StripeSubscriptionCleanupTargets,
  subscription: {
    readonly id: string;
    readonly status: string | null;
    readonly cancel_at_period_end: boolean | null;
  },
): void {
  if (subscription.status === "canceled") {
    targets.nonRenewingSubscriptionIds.add(subscription.id);
    return;
  }
  if (subscription.status === "trialing") {
    targets.cancelNowSubscriptionIds.add(subscription.id);
    return;
  }
  if (subscription.cancel_at_period_end) {
    targets.nonRenewingSubscriptionIds.add(subscription.id);
    return;
  }
  targets.cancelAtPeriodEndSubscriptionIds.add(subscription.id);
}

function queueFallbackStripeSubscriptionCleanup(
  targets: StripeSubscriptionCleanupTargets,
  subscriptionId: string | null,
  subscriptionStatus: string | null,
): void {
  if (
    !subscriptionId ||
    subscriptionStatus === "canceled" ||
    targets.nonRenewingSubscriptionIds.has(subscriptionId) ||
    targets.cancelNowSubscriptionIds.has(subscriptionId) ||
    targets.cancelAtPeriodEndSubscriptionIds.has(subscriptionId)
  ) {
    return;
  }
  if (subscriptionStatus === "trialing") {
    targets.cancelNowSubscriptionIds.add(subscriptionId);
    return;
  }
  targets.cancelAtPeriodEndSubscriptionIds.add(subscriptionId);
}

const cleanupClerkDeletedOwner$ = command(
  async ({ set }, owner: DeletedOwner, signal: AbortSignal): Promise<void> => {
    await set(deleteTeamsOwnerAccounts$, owner, signal);
    await set(deleteFeishuOwnerAccounts$, owner, signal);
    await set(deleteWechatOwnerData$, owner, signal);
    await set(deleteEmailOwnerData$, owner, signal);
    await set(stopClerkDeletedOwnerSchedules$, owner, signal);
    await set(stopClerkDeletedOwnerRuns$, owner, signal);
    signal.throwIfAborted();
    await set(eraseOnboardingDrafts$, owner);
    signal.throwIfAborted();
    await set(deletePersonalInstructions$, owner, signal);
  },
);

export const cleanupClerkDeletedOrg$ = command(
  async ({ set }, orgId: string, signal: AbortSignal): Promise<void> => {
    await set(
      cleanupClerkDeletedOwner$,
      { kind: "organization", orgId },
      signal,
    );
  },
);

export const cleanupClerkDeletedOrgBilling$ = command(
  async ({ set }, orgId: string, signal: AbortSignal): Promise<void> => {
    await set(cancelAndRefundOrgBillingForDeletion$, orgId, signal);
    signal.throwIfAborted();
  },
);

export const cleanupClerkDeletedUser$ = command(
  async ({ set }, userId: string, signal: AbortSignal): Promise<void> => {
    await set(deleteFeatureGuideReceipts$, userId, signal);
    await set(deleteMarketingContentGrants$, userId, signal);
    await set(cleanupClerkDeletedOwner$, { kind: "user", userId }, signal);
  },
);

export const cleanupClerkDeletedOrgMembership$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly membershipId?: string;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    await set(finalizeOrgMemberRemovalCleanup$, args, signal);
    signal.throwIfAborted();
  },
);

export const cleanupClerkBannedUser$ = command(
  async ({ set }, userId: string, signal: AbortSignal): Promise<void> => {
    const db = set(writeDb$);
    const cancelled = await set(cancelClerkBannedUserRuns$, userId, signal);
    set(
      scheduleReleasedSlotPicks$,
      cancelled.flatMap((run) => {
        return run.releasedOrgId === null
          ? []
          : [{ runId: run.runId, orgId: run.releasedOrgId }];
      }),
      signal,
    );
    // Keep runner invalidation inside the post-commit boundary observed below.
    const notifySignal = new AbortController().signal;
    await joinAll([
      publishBrowserInvalidationsForRuns(cancelled, null, notifySignal),
      ...cancelled.map((run) => {
        return publishCancelBestEffort(run.runnerGroup, run.runId);
      }),
    ]);
    signal.throwIfAborted();
    await (async (): Promise<void> => {
      const otherAdmins = alias(orgMembersCache, "other_org_admins");
      const qb = new QueryBuilder();
      const soleAdminBillingOrgs = await db
        .select({
          orgId: orgMembersCache.orgId,
          stripeCustomerId: orgMetadata.stripeCustomerId,
          stripeSubscriptionId: orgMetadata.stripeSubscriptionId,
          subscriptionStatus: orgMetadata.subscriptionStatus,
        })
        .from(orgMembersCache)
        .innerJoin(orgMetadata, eq(orgMetadata.orgId, orgMembersCache.orgId))
        .where(
          and(
            eq(orgMembersCache.userId, userId),
            eq(orgMembersCache.role, "admin"),
            or(
              isNotNull(orgMetadata.stripeCustomerId),
              isNotNull(orgMetadata.stripeSubscriptionId),
            ),
            notExists(
              qb
                .select({ userId: otherAdmins.userId })
                .from(otherAdmins)
                .where(
                  and(
                    eq(otherAdmins.orgId, orgMembersCache.orgId),
                    eq(otherAdmins.role, "admin"),
                    ne(otherAdmins.userId, userId),
                  ),
                ),
            ),
          ),
        );
      for (const meta of soleAdminBillingOrgs) {
        const { orgId } = meta;
        await tapError(
          (async (): Promise<void> => {
            const stripe = getStripeClient();
            const targets: StripeSubscriptionCleanupTargets = {
              cancelNowSubscriptionIds: new Set<string>(),
              cancelAtPeriodEndSubscriptionIds: new Set<string>(),
              nonRenewingSubscriptionIds: new Set<string>(),
            };
            if (meta.stripeCustomerId) {
              const subscriptions = await listAllStripeSubscriptions(stripe, {
                customer: meta.stripeCustomerId,
                status: "all",
              });
              for (const subscription of subscriptions) {
                queueStripeSubscriptionCleanup(targets, subscription);
              }
            }
            queueFallbackStripeSubscriptionCleanup(
              targets,
              meta.stripeSubscriptionId,
              meta.subscriptionStatus,
            );
            for (const subscriptionId of targets.cancelNowSubscriptionIds) {
              await stripe.subscriptions.cancel(subscriptionId);
            }
            for (const subscriptionId of targets.cancelAtPeriodEndSubscriptionIds) {
              await stripe.subscriptions.update(subscriptionId, {
                cancel_at_period_end: true,
              });
            }
          })(),
          (error) => {
            L.warn(
              "failed to cancel stripe subscriptions for banned last admin",
              { userId, orgId, error },
            );
          },
        );
      }
    })();
  },
);
