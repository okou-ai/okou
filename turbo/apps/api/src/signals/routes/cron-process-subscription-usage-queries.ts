import { cronProcessSubscriptionUsageQueriesContract } from "@okouai/api-contracts/contracts/cron";
import { command } from "ccstate";

import type { RouteEntry } from "../route-entry";
import { processSubscriptionUsageQueries$ } from "../services/model-provider-subscription-usage.service";
import { cronUnauthorized, hasValidCronSecret$ } from "./cron-auth";

const processRoute$ = command(async ({ get, set }, signal: AbortSignal) => {
  if (!get(hasValidCronSecret$)) {
    return cronUnauthorized();
  }
  const workSignal = AbortSignal.any([signal, AbortSignal.timeout(50_000)]);
  const body = await set(processSubscriptionUsageQueries$, workSignal);
  signal.throwIfAborted();
  return { status: 200 as const, body };
});

export const cronProcessSubscriptionUsageQueriesRoutes: readonly RouteEntry[] =
  [
    {
      route: cronProcessSubscriptionUsageQueriesContract.process,
      handler: processRoute$,
    },
  ];
