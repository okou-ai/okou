import { cleanupGmailRunAttachments$ } from "../services/gmail-run-attachment.service";
import { cleanDiagnostics$ } from "../services/run-diagnostics.service";
import { cronCleanupBackgroundJobsContract } from "@okouai/api-contracts/contracts/cron";
import { command } from "ccstate";
import type { RouteEntry } from "../route-entry";
import { cleanupUnconnectedEmailMessages$ } from "../services/email-channel-maintenance.service";
import { cleanupOnboardingRecommendationJobs$ } from "../services/onboarding-recommendation.service";
import { cleanupWorkflowAttachments$ } from "../services/workflow-attachment-cleanup.service";
import { cronBoundedRoute } from "./cron-auth";

const cleanup$ = cronBoundedRoute(
  command(async ({ set }, workSignal: AbortSignal) => {
    const cleanedRecommendations = await set(
      cleanupOnboardingRecommendationJobs$,
      workSignal,
    );
    workSignal.throwIfAborted();
    const cleanedAttachments = await set(
      cleanupWorkflowAttachments$,
      workSignal,
    );
    workSignal.throwIfAborted();
    await set(cleanupUnconnectedEmailMessages$, workSignal);
    workSignal.throwIfAborted();
    await set(cleanDiagnostics$, workSignal);
    workSignal.throwIfAborted();
    const gmail = await set(cleanupGmailRunAttachments$, workSignal);
    return { cleaned: cleanedRecommendations + cleanedAttachments + gmail };
  }),
);

export const cronCleanupBackgroundJobsRoutes: readonly RouteEntry[] = [
  { route: cronCleanupBackgroundJobsContract.cleanup, handler: cleanup$ },
];
