import { cleanDiagnostics$ } from "../services/run-diagnostics.service";
import { cronCleanupBackgroundJobsContract } from "@okouai/api-contracts/contracts/cron";
import { command } from "ccstate";
import type { RouteEntry } from "../route-entry";
import { cleanupUnconnectedEmailMessages$ } from "../services/email-channel-maintenance.service";
import { cleanupOnboardingRecommendationJobs$ } from "../services/onboarding-recommendation.service";
import { cleanupWorkflowAttachments$ } from "../services/workflow-attachment-cleanup.service";
import { cronUnauthorized, hasValidCronSecret$ } from "./cron-auth";

const cleanup$ = command(async ({ get, set }, signal: AbortSignal) => {
  if (!get(hasValidCronSecret$)) {
    return cronUnauthorized();
  }
  const workSignal = AbortSignal.any([signal, AbortSignal.timeout(50_000)]);
  const cleanedRecommendations = await set(
    cleanupOnboardingRecommendationJobs$,
    {},
    workSignal,
  );
  signal.throwIfAborted();
  const cleanedAttachments = await set(cleanupWorkflowAttachments$, workSignal);
  signal.throwIfAborted();
  await set(cleanupUnconnectedEmailMessages$, workSignal);
  signal.throwIfAborted();
  await set(cleanDiagnostics$, workSignal);
  signal.throwIfAborted();
  return {
    status: 200 as const,
    body: {
      cleaned: cleanedRecommendations.processed + cleanedAttachments,
    },
  };
});

export const cronCleanupBackgroundJobsRoutes: readonly RouteEntry[] = [
  { route: cronCleanupBackgroundJobsContract.cleanup, handler: cleanup$ },
];
