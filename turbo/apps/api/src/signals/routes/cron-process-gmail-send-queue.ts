import { cronProcessGmailSendQueueContract } from "@okouai/api-contracts/contracts/cron";
import { command } from "ccstate";
import type { RouteEntry } from "../route-entry";
import { processGmailSendQueue$ } from "../services/mail-draft.service";
import { cronUnauthorized, hasValidCronSecret$ } from "./cron-auth";

const process$ = command(async ({ get, set }, signal: AbortSignal) => {
  if (!get(hasValidCronSecret$)) {
    return cronUnauthorized();
  }
  const workSignal = AbortSignal.any([signal, AbortSignal.timeout(50_000)]);
  const summary = await set(processGmailSendQueue$, {}, workSignal);
  signal.throwIfAborted();
  return {
    status: 200 as const,
    body: summary,
  };
});

export const cronProcessGmailSendQueueRoutes: readonly RouteEntry[] = [
  { route: cronProcessGmailSendQueueContract.process, handler: process$ },
];
