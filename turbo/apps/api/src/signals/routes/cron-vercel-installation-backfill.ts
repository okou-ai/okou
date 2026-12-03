import { command } from "ccstate";
import { cronVercelInstallationBackfillContract } from "@okouai/api-contracts/contracts/cron";

import { queryOf } from "../context/request";
import type { RouteEntry } from "../route-entry";
import { backfillVercelInstallations$ } from "../services/cron-vercel-installation-backfill.service";
import { cronUnauthorized, hasValidCronSecret$ } from "./cron-auth";

const backfillVercelInstallationsRoute$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    if (!get(hasValidCronSecret$)) {
      return cronUnauthorized();
    }
    const query = get(queryOf(cronVercelInstallationBackfillContract.backfill));
    const body = await set(backfillVercelInstallations$, query, signal);
    return { status: 200 as const, body };
  },
);

export const cronVercelInstallationBackfillRoutes: readonly RouteEntry[] = [
  {
    route: cronVercelInstallationBackfillContract.backfill,
    handler: backfillVercelInstallationsRoute$,
  },
];
