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

// Clerk counts pending invitations and native joins. Release existing caps on
// the first invitation or approval, even before the billing sweep reaches them.
export const syncOrgMemberLimit$ = command(
  async (
    { get, set },
    orgId: string,
    signal: AbortSignal,
    reason: "invitation" | "paid" | "observed" | "sweep",
  ) => {
    const db = set(writeDb$);
    const [plan] = await db
      .select({
        planKey: plans.planKey,
        status: plans.status,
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
    if (!plan.pending && reason !== "observed") {
      return access;
    }

    // Rotate failed attempts to the back of the sweep. A lost response leaves
    // the row pending and the next attempt reads Clerk before writing again.
    await db
      .update(plans)
      .set({
        clerkMemberLimitAttemptedAt: nowDate(),
        clerkSyncedFreeMemberLimit: null,
      })
      .where(eq(plans.orgId, orgId));
    signal.throwIfAborted();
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
    if (!organization.ok && !isClerkResourceNotFound(organization.error)) {
      throw organization.error;
    }
    const actual = organization.ok
      ? organization.value.maxAllowedMemberships
      : 0;
    if (!Number.isSafeInteger(actual) || actual < 0) {
      throw new Error(`Invalid Clerk membership limit for ${orgId}`);
    }
    if (actual > 0) {
      const updated = await organizations.updateOrganization(orgId, {
        maxAllowedMemberships: 0,
      });
      signal.throwIfAborted();
      if (updated.maxAllowedMemberships !== 0) {
        throw new Error(
          `Clerk did not release the membership limit for ${orgId}`,
        );
      }
    }

    // A plan transition can race the provider call. Use the current plan for
    // rewards, checkout and refunds, independently of the Clerk setting.
    const [current] = await db
      .update(plans)
      .set({
        clerkSyncedFreeMemberLimit: organization.ok ? 0 : -1,
        clerkMemberLimitBeforeFree: null,
        clerkMemberLimitWriteTarget: null,
      })
      .where(eq(plans.orgId, orgId))
      .returning({
        status: plans.status,
        planKey: plans.planKey,
      });
    signal.throwIfAborted();
    return organization.ok && current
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
