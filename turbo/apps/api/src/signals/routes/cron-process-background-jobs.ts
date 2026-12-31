import { processPendingDriveUploads$ } from "../services/drive-upload-worker";
import { processPendingCompletionPushes$ } from "../services/completion-push.service";
import { processHostedDomainChecks$ } from "../services/hosted-domain-verification-jobs.service";
import { recoverLinkApprovalWorkflows$ } from "../services/link-approval-workflow.service";
import { command } from "ccstate";
import { cronProcessBackgroundJobsContract } from "@okouai/api-contracts/contracts/cron";
import type { RouteEntry } from "../route-entry";
import { cronBoundedRoute } from "./cron-auth";

const process$ = cronBoundedRoute(
  command(async ({ set }, workSignal: AbortSignal) => {
    const approvals = await set(recoverLinkApprovalWorkflows$, workSignal);
    workSignal.throwIfAborted();
    const domainChecks = await set(processHostedDomainChecks$, workSignal);
    workSignal.throwIfAborted();
    const pushes = await set(processPendingCompletionPushes$, workSignal);
    workSignal.throwIfAborted();
    const uploads = await set(processPendingDriveUploads$, workSignal);
    return {
      processed: approvals + domainChecks + pushes + uploads,
      cleaned: 0,
    };
  }),
);

export const cronProcessBackgroundJobsRoutes: readonly RouteEntry[] = [
  { route: cronProcessBackgroundJobsContract.process, handler: process$ },
];
