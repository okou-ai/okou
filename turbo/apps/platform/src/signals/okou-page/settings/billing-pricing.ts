import { computed } from "ccstate";
import type {
  BillingStatusResponse,
  UsagePackMigrationStateResponse,
} from "@okouai/api-contracts/contracts/billing";

import {
  billingStatusAsync$,
  usagePackManagementAsync$,
  usagePackMigrationAsync$,
} from "../billing.ts";

type BillingPricingMode =
  | { readonly kind: "pricing"; readonly status: BillingStatusResponse }
  | {
      readonly kind: "migration" | "migration-progress";
      readonly status: BillingStatusResponse;
      readonly migration: UsagePackMigrationStateResponse;
    };

export const billingPricingMode$ = computed(
  async (get): Promise<BillingPricingMode> => {
    const [status, migration] = await Promise.all([
      get(billingStatusAsync$),
      get(usagePackMigrationAsync$),
    ]);

    if (!migration) {
      return { kind: "pricing", status };
    }

    const progressOnly =
      migration.status === "applying" ||
      (migration.status === "scheduled" && !migration.configuration);
    return {
      kind: progressOnly ? "migration-progress" : "migration",
      status,
      migration,
    };
  },
);

// Keep the chooser mounted while eligibility resolves without loading
// subscription management for workspaces routed to migration.
export const pricingManagement$ = computed(async (get) => {
  const mode = await get(billingPricingMode$);
  return mode.kind === "pricing" ? get(usagePackManagementAsync$) : null;
});
