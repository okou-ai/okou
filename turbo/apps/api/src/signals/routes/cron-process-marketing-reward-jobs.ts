import { cronProcessGetStartedTasksContract } from "@okouai/api-contracts/contracts/cron";
import { command } from "ccstate";
import type { RouteEntry } from "../route-entry";
import { observePendingInvitations$ } from "../services/marketing-invitation-observation.service";
import { archiveGetStartedTaskHistory$ } from "../services/get-started-task-facts.service";
import { cronUnauthorized, hasValidCronSecret$ } from "./cron-auth";

const process$ = command(async ({ get, set }, signal: AbortSignal) => {
  if (!get(hasValidCronSecret$)) {
    return cronUnauthorized();
  }
  const workSignal = AbortSignal.any([signal, AbortSignal.timeout(50_000)]);
  const processed = await set(observePendingInvitations$, workSignal);
  signal.throwIfAborted();
  workSignal.throwIfAborted();
  await set(archiveGetStartedTaskHistory$, workSignal);
  signal.throwIfAborted();
  workSignal.throwIfAborted();
  return { status: 200 as const, body: { processed } };
});

export const cronProcessGetStartedTasksRoutes: readonly RouteEntry[] = [
  { route: cronProcessGetStartedTasksContract.process, handler: process$ },
];
