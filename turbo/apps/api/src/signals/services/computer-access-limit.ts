import { computed } from "ccstate";
import { and, eq, sql } from "drizzle-orm";
import {
  computerAccessDurationSchema,
  computerAccessHours,
} from "@okouai/api-contracts/validators/computer-access";
import { orgMetadata } from "@okouai/db/schema/org-metadata";
import { orgPlanEntitlements } from "@okouai/db/runtime/org-plan-entitlement";
import {
  nullableDriverValueDecoder,
  pgBooleanDecoder,
} from "../../lib/db-structured-result";
import { organizationAuthContext$ } from "../auth/auth-context";
import { db$ } from "../external/db";

// An outgoing billing writer can downgrade the plan without clearing the new flag.
export const computerAccessLimitAllowed = and(
  eq(orgPlanEntitlements.computerAccessLimitAllowed, true),
  eq(orgPlanEntitlements.planKey, "team"),
  eq(orgPlanEntitlements.status, "active"),
)!.mapWith(nullableDriverValueDecoder(pgBooleanDecoder));

export interface ComputerPolicy {
  readonly computerAccessHours: number | null;
  readonly computerAccessLimitAllowed: boolean | null;
}

export function resolveComputerAccessLimit(policy: ComputerPolicy | undefined) {
  if (!policy?.computerAccessLimitAllowed) {
    return undefined;
  }
  return computerAccessDurationSchema.options.find((option) => {
    return computerAccessHours[option] === policy.computerAccessHours;
  });
}

export const computerAccessPolicy$ = computed(async (get) => {
  const { orgId } = get(organizationAuthContext$);
  const [row] = await get(db$)
    .select({
      computerAccessHours: orgMetadata.computerAccessHours,
      computerAccessLimitAllowed,
    })
    .from(orgMetadata)
    .leftJoin(
      orgPlanEntitlements,
      eq(orgPlanEntitlements.orgId, orgMetadata.orgId),
    )
    .where(eq(orgMetadata.orgId, orgId));
  const hours = row?.computerAccessHours ?? null;
  const enabled = resolveComputerAccessLimit(row) !== undefined;
  // Saved limits still cap grants after a workspace loses Team eligibility.
  const durations = computerAccessDurationSchema.options.filter((option) => {
    const duration = computerAccessHours[option];
    if (!enabled && (option === "14d" || option === "30d")) {
      return false;
    }
    return hours === null || (duration !== null && duration <= hours);
  });
  return { durations, hours, enabled };
});

// Hold the policy row through both grant writes and legacy grant conversion.
// A concurrent tightening either observes this write or wins the lock first.
export function computerGrantAllowed(
  orgId: string,
  action: "ask" | "deny" | "allow",
  duration: number | null,
) {
  const requested = action === "allow" ? duration : 0;
  return sql`COALESCE((
    SELECT computer_access_hours IS NULL OR COALESCE(${requested}::integer <= computer_access_hours, false)
    FROM ${orgMetadata} WHERE ${eq(orgMetadata.orgId, orgId)} FOR SHARE
  ), true)`;
}
