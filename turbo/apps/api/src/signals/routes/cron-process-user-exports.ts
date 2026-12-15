import { cronProcessUserExportsContract } from "@okouai/api-contracts/contracts/cron";
import { command } from "ccstate";
import type { RouteEntry } from "../route-entry";
import { cleanupDurableUserExports$ } from "../services/user-export-cleanup.service";
import { executeDurableUserExportWork$ } from "../services/user-export-durable.service";
import { cronBoundedRoute } from "./cron-auth";

const process$ = cronBoundedRoute(
  command(async ({ set }, workSignal: AbortSignal) => {
    const cleanedExports = await set(cleanupDurableUserExports$, workSignal);
    workSignal.throwIfAborted();
    const exports = await set(executeDurableUserExportWork$, {}, workSignal);
    return {
      processed: exports.processed,
      cleaned: cleanedExports.processed,
    };
  }),
);

export const cronProcessUserExportsRoutes: readonly RouteEntry[] = [
  { route: cronProcessUserExportsContract.process, handler: process$ },
];
