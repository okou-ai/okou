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
    return { processed: approvals + domainChecks, cleaned: 0 };
  }),
);

export const cronProcessBackgroundJobsRoutes: readonly RouteEntry[] = [
  { route: cronProcessBackgroundJobsContract.process, handler: process$ },
];
