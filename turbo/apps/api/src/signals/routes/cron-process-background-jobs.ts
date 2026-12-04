import { processHostedDomainChecks$ } from "../services/hosted-domain-verification-jobs.service";
import { recoverLinkApprovalWorkflows$ } from "../services/link-approval-workflow.service";
import { command } from "ccstate";
import { cronProcessBackgroundJobsContract } from "@okouai/api-contracts/contracts/cron";
import type { RouteEntry } from "../route-entry";
import { cronUnauthorized, hasValidCronSecret$ } from "./cron-auth";
import { prepareMarketingRewardSources$ } from "../services/marketing-reward-source-preparation.service";
import { queryOf } from "../context/request";

const process$ = command(async ({ get, set }, signal: AbortSignal) => {
  if (!get(hasValidCronSecret$)) {
    return cronUnauthorized();
  }
  const workSignal = AbortSignal.any([signal, AbortSignal.timeout(50_000)]);
  const query = get(queryOf(cronProcessBackgroundJobsContract.process));
  if (query.marketingRewardsOnly === "true") {
    const body = await set(
      prepareMarketingRewardSources$,
      query.maxRewardEvents ?? 25,
      workSignal,
    );
    signal.throwIfAborted();
    return { status: 200 as const, body };
  }
  const approvals = await set(recoverLinkApprovalWorkflows$, workSignal);
  signal.throwIfAborted();
  const domainChecks = await set(processHostedDomainChecks$, workSignal);
  signal.throwIfAborted();
  return {
    status: 200 as const,
    body: {
      processed: approvals + domainChecks,
      cleaned: 0,
    },
  };
});

export const cronProcessBackgroundJobsRoutes: readonly RouteEntry[] = [
  { route: cronProcessBackgroundJobsContract.process, handler: process$ },
];
