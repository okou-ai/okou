import { orgPlanEntitlements } from "@okouai/db/runtime/org-plan-entitlement";
import { orgMetadata } from "@okouai/db/schema/org-metadata";
import { command, computed, type Computed } from "ccstate";
import { eq, exists, isNotNull, or, sql } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import type { SelectResultFields } from "drizzle-orm/query-builders/select.types";
import { db$ } from "../external/db";

export interface OrgPlanCapabilities {
  readonly planKey: string;
  readonly status: "active" | "suspended";
  readonly baseConcurrencyLimit: number;
  readonly canBuyConcurrency: boolean;
  readonly canBuyCredits: boolean;
  readonly showUsagePack: boolean;
  readonly autoRechargeAllowed: boolean;
  readonly restrictedBuiltInModels: boolean;
  readonly workflowWebhookAutomationAllowed: boolean;
  readonly audioLifetimeLimit: number | null;
  readonly audioDailyRateLimit: number;
  readonly audioDailyDurationSeconds: number;
}

export function orgPlanCapabilitySelection() {
  return {
    planKey: orgPlanEntitlements.planKey,
    status: orgPlanEntitlements.status,
    baseConcurrencyLimit: orgPlanEntitlements.baseConcurrencyLimit,
    canBuyConcurrency: orgPlanEntitlements.canBuyConcurrency,
    canBuyCredits: orgPlanEntitlements.canBuyCredits,
    showUsagePack: orgPlanEntitlements.showUsagePack,
    autoRechargeAllowed: orgPlanEntitlements.autoRechargeAllowed,
    restrictedBuiltInModels: orgPlanEntitlements.restrictedBuiltInModels,
    workflowWebhookAutomationAllowed:
      orgPlanEntitlements.workflowWebhookTriggerAllowed,
    audioLifetimeLimit: orgPlanEntitlements.audioLifetimeLimit,
    audioDailyRateLimit: orgPlanEntitlements.audioDailyRateLimit,
    audioDailyDurationSeconds: orgPlanEntitlements.audioDailyDurationSeconds,
  } as const;
}

export const ORG_PLAN_CAPABILITY_SELECTION = orgPlanCapabilitySelection();

export function isInvoiceGrantStatus(status: string | null): boolean {
  return status === "invoice_grant" || status === "atom_grant";
}

export function runtimeStatusForEntitlement(
  status: string,
): OrgPlanCapabilities["status"] {
  if (isInvoiceGrantStatus(status)) {
    return "active";
  }
  switch (status) {
    case "active":
    case "trialing":
    case "past_due":
    case "unpaid":
    case "manual_active": {
      return "active";
    }
    default: {
      return "suspended";
    }
  }
}

export function orgPlanCapabilitiesFromRow<
  Row extends {
    readonly status: string;
    readonly restrictedBuiltInModels: boolean | null;
  },
>(
  capabilities: Row,
  orgId: string,
): Omit<Row, "status" | "restrictedBuiltInModels"> &
  Pick<OrgPlanCapabilities, "status" | "restrictedBuiltInModels"> {
  if (capabilities.restrictedBuiltInModels === null) {
    throw new Error(
      `Unexpected NULL restricted_built_in_models for org plan entitlement ${orgId}`,
    );
  }

  // Destructured rather than spread so the non-null narrowing above survives
  // into the returned capability, which is declared as a plain boolean.
  const { restrictedBuiltInModels, status, ...runtimeCapabilities } =
    capabilities;
  return {
    ...runtimeCapabilities,
    restrictedBuiltInModels,
    status: runtimeStatusForEntitlement(status),
  };
}

// Bootstrap publishes both rows atomically. A separate metadata query after
// an entitlement miss could see a later snapshot and report a broken workspace.
function hasPlanOrMetadata(orgId: string) {
  return or(
    isNotNull(orgPlanEntitlements.orgId),
    exists(
      new QueryBuilder()
        .select({ orgId: orgMetadata.orgId })
        .from(orgMetadata)
        .where(eq(orgMetadata.orgId, orgId)),
    ),
  );
}

export function resolveOrgPlan(
  row:
    | { plan: SelectResultFields<typeof ORG_PLAN_CAPABILITY_SELECTION> | null }
    | undefined,
  orgId: string,
): OrgPlanCapabilities | null {
  if (!row) {
    return null;
  }
  if (!row.plan) {
    throw new Error(`Missing org plan entitlement for ${orgId}`);
  }
  return orgPlanCapabilitiesFromRow(row.plan, orgId);
}

export function orgPlanCapabilities(
  orgIdSource: string | Computed<string>,
): Computed<Promise<OrgPlanCapabilities | null>> {
  return computed(async (get): Promise<OrgPlanCapabilities | null> => {
    const orgId =
      typeof orgIdSource === "string" ? orgIdSource : get(orgIdSource);
    const db = get(db$);
    const [row] = await db
      .select({ plan: ORG_PLAN_CAPABILITY_SELECTION })
      .from(sql`(SELECT 1) AS workspace`)
      .leftJoin(orgPlanEntitlements, eq(orgPlanEntitlements.orgId, orgId))
      .where(hasPlanOrMetadata(orgId));
    return resolveOrgPlan(row, orgId);
  });
}

export const loadOrgPlanCapabilities$ = command(
  async (
    { get },
    orgId: string,
    abortSignal?: AbortSignal,
  ): Promise<OrgPlanCapabilities | null> => {
    const db = get(db$);
    const [row] = await db
      .select({ plan: ORG_PLAN_CAPABILITY_SELECTION })
      .from(sql`(SELECT 1) AS workspace`)
      .leftJoin(orgPlanEntitlements, eq(orgPlanEntitlements.orgId, orgId))
      .where(hasPlanOrMetadata(orgId));
    abortSignal?.throwIfAborted();
    return resolveOrgPlan(row, orgId);
  },
);
