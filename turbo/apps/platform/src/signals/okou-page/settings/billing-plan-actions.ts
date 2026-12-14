import { command } from "ccstate";
import {
  closeDowngradeDialog$,
  confirmDowngrade$,
  confirmUsagePackMigration$,
  type UsagePackMigrationConfirmArgs,
} from "../billing.ts";
import { dismissBillingPlans$ } from "./settings-dialog.ts";
import { setLockedTarget$ } from "./workspace-settings-state.ts";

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
