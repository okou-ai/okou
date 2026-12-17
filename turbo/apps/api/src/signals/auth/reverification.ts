import { orgPlanEntitlements } from "@okouai/db/runtime/org-plan-entitlement";
import { orgMetadata } from "@okouai/db/schema/org-metadata";
import { eq, sql } from "drizzle-orm";
import { auditDetailsSql, auditEventSql } from "../services/audit-event-sql";
import { command, computed } from "ccstate";
import { db$, writeDb$ } from "../external/db";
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

export type VerificationOperation =
  | "oauthConsent"
  | "connectorAuthorization"
  | "accountAccess"
  | "connectorPermissions"
  | "deviceSharing"
  | "deviceAccess"
  | "computerAccessLimit"
  | "serviceAccess"
  | "connectionApproval"
  | "terminal"
  | "remoteDesktop"
  | "bankingGrant"
  | "cliApproval"
  | "disableVerification";

export const verificationDecision$ = computed(async (get) => {
  if (!(await get(reverificationEnabled$))) {
    return null;
  }
  return (
    get(authContext$).tokenType === "session" && (await get(recentlyVerified$))
  );
});

export const recordVerification$ = command(
  async ({ get, set }, operation: VerificationOperation, verified: boolean) => {
    const auth = get(authContext$);
    // Record only the identity decision. The protected mutation may still fail.
    if (auth.orgId && auth.tokenType === "session") {
      const event = auditEventSql({
        orgId: auth.orgId,
        userId: auth.userId,
        type: "security",
        action: "verification.checked",
        outcome: verified ? "success" : "denied",
        details: auditDetailsSql({ operation }),
      });
      await set(writeDb$).execute(sql`SELECT ${event}`);
    }
  },
);

export const checkReverification$ = command(
  async (
    { get, set },
    operation: Exclude<VerificationOperation, "deviceSharing">,
  ) => {
    const verified =
      operation === "disableVerification"
        ? await get(recentlyVerified$)
        : await get(verificationDecision$);
    if (verified === null) {
      return null;
    }
    await set(recordVerification$, operation, verified);
    return verified ? null : verificationRequired;
  },
);
