import {
  orgPlanEntitlements as plans,
  pendingClerkMemberLimitCondition,
} from "@okouai/db/runtime/org-plan-entitlement";
import { command, computed } from "ccstate";
import { and, eq, sql } from "drizzle-orm";
import { delay } from "signal-timers";

import { logger } from "../../lib/log";
import { mapConcurrent } from "../../lib/map-concurrent";
import { now, nowDate } from "../../lib/time";
import { clerk$, isClerkResourceNotFound } from "../external/clerk";
import { db$, writeDb$ } from "../external/db";
import { settle } from "../utils";
import { runtimeStatusForEntitlement } from "./org-plan-entitlement-read.service";

const log = logger("OrgMemberLimit");
const CLERK_WRITE_LEASE_MS = 5 * 60 * 1000;
const orgMemberLimitSelection = Object.freeze({
  status: plans.status,
  planKey: plans.planKey,
  freeLimit: plans.freeMemberLimit,
  previous: plans.clerkMemberLimitBeforeFree,
  synced: plans.clerkSyncedFreeMemberLimit,
  writeTarget: plans.clerkMemberLimitWriteTarget,
  attemptedAt: plans.clerkMemberLimitAttemptedAt,
});

interface MemberLimitPolicy {
  status: string;
  planKey: string;
  freeLimit: number;
  previous: number | null;
  synced: number | null;
  writeTarget: number | null;
  attemptedAt: Date | null;
}

function samePolicy(orgId: string, policy: MemberLimitPolicy) {
  return and(
    eq(plans.orgId, orgId),
    eq(plans.planKey, policy.planKey),
    eq(plans.status, policy.status),
    eq(plans.freeMemberLimit, policy.freeLimit),
    sql`${plans.clerkMemberLimitBeforeFree} IS NOT DISTINCT FROM ${policy.previous}::integer`,
    sql`${plans.clerkSyncedFreeMemberLimit} IS NOT DISTINCT FROM ${policy.synced}::integer`,
    sql`${plans.clerkMemberLimitWriteTarget} IS NOT DISTINCT FROM ${policy.writeTarget}::integer`,
    policy.writeTarget !== null && policy.attemptedAt
      ? eq(plans.clerkMemberLimitAttemptedAt, policy.attemptedAt)
      : undefined,
  );
}

function freeSeatLimit(limit: number, previous: number | null) {
  // Clerk uses zero for unlimited. Respect an existing stricter organization cap.
  return previous !== null && previous > 0 ? Math.min(limit, previous) : limit;
}

interface SyncOptions {
  readonly invite?: "direct" | "paid";
  readonly observedClerkLimit?: number;
}

function memberLimitState(policy: MemberLimitPolicy, options: SyncOptions) {
  const free = policy.planKey === "limited-free-1";
  const status = runtimeStatusForEntitlement(policy.status);
  const marker = free ? policy.freeLimit : 0;
  const expected = free
    ? freeSeatLimit(policy.freeLimit, policy.previous)
    : policy.previous;
  const access = {
    status,
    planKey: policy.planKey,
    limit: free ? expected : null,
  };
  const confirmedPolicy = policy.synced === marker;
  // A refund for an ineligible paid invitation must not depend on Clerk.
  const ineligible = options.invite === "paid" && (free || status !== "active");
  // After release Clerk owns paid settings again. Capture any changes on the next downgrade.
  const released = !free && (policy.previous === null || policy.synced === 0);
  const verify = options.invite === "direct" && free;
  const drift =
    options.observedClerkLimit !== undefined &&
    options.observedClerkLimit !== expected;
  return {
    access,
    free,
    marker,
    confirmedPolicy,
    needsCheck:
      !ineligible && !released && (!confirmedPolicy || verify || drift),
  };
}

function nativeMemberLimit(
  policy: MemberLimitPolicy,
  free: boolean,
  actual: number,
) {
  const capture = free && (policy.previous === null || policy.synced === 0);
  const previous = capture ? actual : policy.previous;
  return {
    previous,
    target: free ? freeSeatLimit(policy.freeLimit, previous) : previous,
  };
}

function activeClerkWrite(policy: MemberLimitPolicy, actual: number) {
  return (
    policy.writeTarget !== null &&
    actual !== policy.writeTarget &&
    policy.attemptedAt !== null &&
    now() - policy.attemptedAt.getTime() < CLERK_WRITE_LEASE_MS
  );
}

const syncCurrentMemberLimit$ = command(
  async (
    { get, set },
    orgId: string,
    signal: AbortSignal,
    options: SyncOptions,
  ) => {
    const db = set(writeDb$);
    const [policy] = await db
      .select(orgMemberLimitSelection)
      .from(plans)
      .where(eq(plans.orgId, orgId));
    signal.throwIfAborted();
    if (!policy) {
      return null;
    }
    const { access, free, marker, confirmedPolicy, needsCheck } =
      memberLimitState(policy, options);
    if (!needsCheck) {
      return access;
    }
    if (!confirmedPolicy && policy.writeTarget === null) {
      await db
        .update(plans)
        .set({ clerkMemberLimitAttemptedAt: nowDate() })
        .where(samePolicy(orgId, policy));
    }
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
    if (!organization.ok) {
      if (!isClerkResourceNotFound(organization.error)) {
        throw organization.error;
      }
      // Clerk organization IDs are never reused. Keep historical entitlements
      // for billing without scheduling a missing organization every hour.
      await db
        .update(plans)
        .set({
          clerkSyncedFreeMemberLimit: -1,
          clerkMemberLimitWriteTarget: null,
        })
        .where(samePolicy(orgId, policy));
      signal.throwIfAborted();
      return null;
    }
    const actual = organization.value.maxAllowedMemberships;
    if (!Number.isSafeInteger(actual) || actual < 0) {
      throw new Error(`Invalid Clerk membership limit for ${orgId}`);
    }

    // The provider may still apply an older write after this GET. Keep its
    // claim pending even when today's plan happens to match the current value.
    if (activeClerkWrite(policy, actual)) {
      return "busy" as const;
    }
    const { previous, target } = nativeMemberLimit(policy, free, actual);
    if (target === null) {
      throw new Error(`Missing saved Clerk membership limit for ${orgId}`);
    }
    let saved = policy;
    if (actual !== target) {
      // Capture the pre-Free baseline and claim this specific PATCH before IO.
      // Its observed target or an expired lease allows another worker to recover.
      const [claimed] = await db
        .update(plans)
        .set({
          clerkMemberLimitBeforeFree: previous,
          clerkSyncedFreeMemberLimit: null,
          clerkMemberLimitWriteTarget: target,
          clerkMemberLimitAttemptedAt: nowDate(),
        })
        .where(samePolicy(orgId, policy))
        .returning(orgMemberLimitSelection);
      signal.throwIfAborted();
      if (!claimed) {
        return "changed" as const;
      }
      saved = claimed;
      const updated = await organizations.updateOrganization(orgId, {
        maxAllowedMemberships: target,
      });
      signal.throwIfAborted();
      if (updated.maxAllowedMemberships !== target) {
        throw new Error(
          `Clerk did not apply the membership limit for ${orgId}`,
        );
      }
    }
    const match = samePolicy(orgId, saved);
    const confirmed =
      actual === target && confirmedPolicy
        ? (await db.select({ orgId: plans.orgId }).from(plans).where(match))
            .length > 0
        : ((
            await db
              .update(plans)
              .set({
                clerkMemberLimitBeforeFree: previous,
                clerkSyncedFreeMemberLimit: marker,
                clerkMemberLimitWriteTarget: null,
              })
              .where(match)
          ).rowCount ?? 0) > 0;
    signal.throwIfAborted();
    if (confirmed) {
      return { ...access, limit: free ? target : null };
    }
    return "changed" as const;
  },
);

/** Clerk arbitrates membership and pending invitations together, including native joins. */
export const syncOrgMemberLimit$ = command(
  async (
    { set },
    orgId: string,
    signal: AbortSignal,
    options: SyncOptions = {},
  ) => {
    // A plan change can cross a Clerk write. Re-read both authorities before
    // correcting it. Provider failures are left for redelivery.
    for (let attempt = 0; attempt < 3; attempt++) {
      const result = await set(syncCurrentMemberLimit$, orgId, signal, options);
      signal.throwIfAborted();
      if (result === "busy") {
        if (!options.invite) {
          break;
        }
        await delay(100, { signal });
      } else if (result !== "changed") {
        return result;
      }
    }
    throw new Error(
      `Membership limit changed during synchronization for ${orgId}`,
    );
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
        set(syncOrgMemberLimit$, orgId, signal),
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
