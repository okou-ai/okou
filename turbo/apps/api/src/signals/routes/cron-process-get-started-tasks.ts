import { cronProcessGetStartedTasksContract } from "@okouai/api-contracts/contracts/cron";
import { command } from "ccstate";
import type { RouteEntry } from "../route-entry";
import { observePendingInvitations$ } from "../services/invitation-observation.service";
import { archiveGetStartedTaskHistory$ } from "../services/get-started-task-facts.service";
import { cronBoundedRoute } from "./cron-auth";

const process$ = cronBoundedRoute(
  command(async ({ set }, workSignal: AbortSignal) => {
    const processed = await set(observePendingInvitations$, workSignal);
    workSignal.throwIfAborted();
    await set(archiveGetStartedTaskHistory$, workSignal);
    workSignal.throwIfAborted();
    return { processed };
  }),
);

export const cronProcessGetStartedTasksRoutes: readonly RouteEntry[] = [
  { route: cronProcessGetStartedTasksContract.process, handler: process$ },
];
