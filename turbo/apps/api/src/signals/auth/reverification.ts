import { orgPlanEntitlements } from "@okouai/db/runtime/org-plan-entitlement";
import { orgMetadata } from "@okouai/db/schema/org-metadata";
import { computed } from "ccstate";
import { eq } from "drizzle-orm";
import { db$ } from "../external/db";
import { authContext$ } from "./auth-context";
import { recentlyVerified$ } from "./clerk-session";

export const reverificationEnabled$ = computed(async (get) => {
  const { orgId } = get(authContext$);
  if (!orgId) {
    return false;
  }
  const [org] = await get(db$)
    .select({
      allowed: orgPlanEntitlements.reverificationAllowed,
      enabled: orgMetadata.requireReverification,
    })
    .from(orgMetadata)
    .innerJoin(
      orgPlanEntitlements,
      eq(orgPlanEntitlements.orgId, orgMetadata.orgId),
    )
    .where(eq(orgMetadata.orgId, orgId));
  return org?.allowed === true && org.enabled;
});

export const verificationRequired = {
  status: 403,
  body: {
    error: {
      code: "REVERIFICATION_REQUIRED",
      message: "Verify your identity to continue",
    },
  },
} as const;

// Evaluate the signed Clerk session for this request. A successful preflight
// never substitutes for the check on the mutation itself.
export const reverificationDenied$ = computed(async (get) => {
  const auth = get(authContext$);
  if (auth.tokenType === "session" && (await get(recentlyVerified$))) {
    return null;
  }
  return (await get(reverificationEnabled$)) ? verificationRequired : null;
});
