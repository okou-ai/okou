import { cronProcessMarketingRewardJobsContract } from "@okouai/api-contracts/contracts/cron";
import { command } from "ccstate";
import type { RouteEntry } from "../route-entry";
import { captureMarketingInvitationAuthority$ } from "../services/marketing-invitation-observation.service";
import { archiveLegacyRewardEvents$ } from "../services/get-started-task-facts.service";
import { deliverAtomWorkflowEvents$ } from "../services/atom-workflow-event-delivery.service";
import { deliverMarketingRewardProjections$ } from "../services/marketing-reward-projection.service";
import { cronUnauthorized, hasValidCronSecret$ } from "./cron-auth";

const process$ = command(async ({ get, set }, signal: AbortSignal) => {
  if (!get(hasValidCronSecret$)) {
    return cronUnauthorized();
  }
  const workSignal = AbortSignal.any([signal, AbortSignal.timeout(50_000)]);
  const invitationObservations = await set(
    captureMarketingInvitationAuthority$,
    {},
    workSignal,
  );
  signal.throwIfAborted();
  const rewardEvents = await set(archiveLegacyRewardEvents$, {}, workSignal);
  signal.throwIfAborted();
  const atomEvents = await set(deliverAtomWorkflowEvents$, {}, workSignal);
  signal.throwIfAborted();
  const rewardProjections = await set(
    deliverMarketingRewardProjections$,
    workSignal,
  );
  signal.throwIfAborted();
  return {
    status: 200 as const,
    body: {
      processed:
        invitationObservations.processed +
        rewardEvents.processed +
        atomEvents.processed +
        rewardProjections,
    },
  };
});

export const cronProcessMarketingRewardJobsRoutes: readonly RouteEntry[] = [
  { route: cronProcessMarketingRewardJobsContract.process, handler: process$ },
];
