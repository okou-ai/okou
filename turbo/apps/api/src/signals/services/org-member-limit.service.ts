import {
  orgPlanEntitlements as plans,
  pendingClerkMemberLimitCondition,
} from "@okouai/db/runtime/org-plan-entitlement";
import { command, computed } from "ccstate";
import { eq, sql } from "drizzle-orm";

import { pgBooleanDecoder } from "../../lib/db-structured-result";
import { logger } from "../../lib/log";
import { mapConcurrent } from "../../lib/map-concurrent";
import { nowDate } from "../../lib/time";
import { clerk$, isClerkResourceNotFound } from "../external/clerk";
import { db$, writeDb$ } from "../external/db";
import { settle } from "../utils";
import { runtimeStatusForEntitlement } from "./org-plan-entitlement-read.service";

const log = logger("OrgMemberLimit");

const releaseClerkMemberLimit$ = command(
  async ({ get }, orgId: string, signal: AbortSignal) => {
    const organizations = get(clerk$).organizations;
    const organization = await settle(
      organizations.getOrganization(
        { organizationId: orgId },
        undefined,
        signal,
      ),
      signal,
    );
    signal.throwIfAborted();
    if (!organization.ok) {
      if (isClerkResourceNotFound(organization.error)) {
        return "missing" as const;
      }
      throw organization.error;
    }
    const actual = organization.value.maxAllowedMemberships;
    if (!Number.isSafeInteger(actual) || actual < 0) {
      throw new Error(`Invalid Clerk membership limit for ${orgId}`);
    }
    if (actual === 0) {
      return "unlimited" as const;
    }
    const updated = await organizations.updateOrganization(orgId, {
      maxAllowedMemberships: 0,
    });
    signal.throwIfAborted();
    if (updated.maxAllowedMemberships !== 0) {
      throw new Error(
        `Clerk did not release the membership limit for ${orgId}`,
      );
    }
    return "released" as const;
  },
);

// Clerk counts pending invitations and native joins. An older writer can
// restore a limit before its webhook arrives, so check Clerk at admission.
export const syncOrgMemberLimit$ = command(
  async (
    { set },
    orgId: string,
    signal: AbortSignal,
    reason: "invitation" | "paid" | "observed" | "sweep",
  ) => {
    const db = set(writeDb$);
    const fields = { status: plans.status, planKey: plans.planKey };
    const [plan] = await db
      .select({
        ...fields,
        pending: sql`(${pendingClerkMemberLimitCondition}) IS TRUE`.mapWith(
          pgBooleanDecoder,
        ),
        synced: plans.clerkSyncedFreeMemberLimit,
      })
      .from(plans)
      .where(eq(plans.orgId, orgId));
    signal.throwIfAborted();
    if (!plan || plan.synced === -1) {
      return null;
    }
    const access = {
      planKey: plan.planKey,
      status: runtimeStatusForEntitlement(plan.status),
    };
    // Refund ineligible paid invitations without relying on Clerk.
    if (
      reason === "paid" &&
      (access.planKey === "limited-free-1" || access.status !== "active")
    ) {
      return access;
    }
    if (reason === "sweep" && !plan.pending) {
      return access;
    }

    // Keep observed changes pending on failure and rotate failed sweeps.
    const reconcile = plan.pending || reason === "observed";
    if (reconcile) {
      await db
        .update(plans)
        .set({
          clerkMemberLimitAttemptedAt: nowDate(),
          clerkSyncedFreeMemberLimit: null,
        })
        .where(eq(plans.orgId, orgId));
      signal.throwIfAborted();
    }
    const result = await set(releaseClerkMemberLimit$, orgId, signal);
    signal.throwIfAborted();

    // A plan transition can race the provider call. Use the current plan for
    // rewards, checkout and refunds, independently of the Clerk setting.
    const [current] =
      result === "unlimited" && !reconcile
        ? await db.select(fields).from(plans).where(eq(plans.orgId, orgId))
        : await db
            .update(plans)
            .set({
              clerkSyncedFreeMemberLimit: result === "missing" ? -1 : 0,
              clerkMemberLimitBeforeFree: null,
              clerkMemberLimitWriteTarget: null,
            })
            .where(eq(plans.orgId, orgId))
            .returning(fields);
    signal.throwIfAborted();
    return result !== "missing" && current
      ? {
          planKey: current.planKey,
          status: runtimeStatusForEntitlement(current.status),
        }
      : null;
  },
);

const pendingMemberLimitOrgs$ = computed((get) => {
  return get(db$)
    .select({ orgId: plans.orgId })
    .from(plans)
    .where(pendingClerkMemberLimitCondition)
    .orderBy(
      sql`${plans.clerkMemberLimitAttemptedAt} ASC NULLS FIRST`,
      plans.orgId,
    )
    .limit(100);
});

export const reconcileOrgMemberLimits$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const pending = await get(pendingMemberLimitOrgs$);
    signal.throwIfAborted();
    await mapConcurrent(pending, 5, async ({ orgId }) => {
      signal.throwIfAborted();
      const outcome = await settle(
        set(syncOrgMemberLimit$, orgId, signal, "sweep"),
        signal,
      );
      if (!outcome.ok) {
        log.warn("Could not synchronize Clerk membership limit", {
          orgId,
          error: outcome.error,
        });
      }
    });
  },
);
