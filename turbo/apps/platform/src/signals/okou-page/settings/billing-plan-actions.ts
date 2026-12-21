import { command } from "ccstate";
import {
  closeDowngradeDialog$,
  confirmDowngrade$,
  confirmUsagePackMigration$,
  openDowngradeDialog$,
  type UsagePackMigrationConfirmArgs,
} from "../billing.ts";
import { dismissBillingPlans$ } from "./settings-dialog.ts";
import {
  setBillingSubPage$,
  setLockedTarget$,
  type BillingDowngradeTargetTier,
} from "./workspace-settings-state.ts";

export const openPlanDowngrade$ = command(
  ({ set }, lockedTarget: BillingDowngradeTargetTier | null) => {
    set(setLockedTarget$, lockedTarget);
    set(openDowngradeDialog$);
  },
);

export const replaceBillingCancellationWithPro$ = command(({ set }) => {
  set(setBillingSubPage$, false);
  set(openPlanDowngrade$, "pro");
});

export const dismissPlanDowngrade$ = command(({ set }) => {
  set(closeDowngradeDialog$);
  set(setLockedTarget$, null);
});

export const confirmPlanDowngrade$ = command(
  async ({ set }, target: "limited-free-1" | "pro", signal: AbortSignal) => {
    await set(confirmDowngrade$, target, signal);
    set(setLockedTarget$, null);
  },
);

export const confirmBillingMigration$ = command(
  async ({ set }, args: UsagePackMigrationConfirmArgs, signal: AbortSignal) => {
    await set(confirmUsagePackMigration$, args, signal);
    set(dismissBillingPlans$);
  },
);
