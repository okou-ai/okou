import { command } from "ccstate";
import {
  cronVercelInstallationBackfillContract,
  vercelInstallationMigrationContract,
} from "@okouai/api-contracts/contracts/cron";

import { isStaffOrg } from "@okouai/core/staff-org";

import { resourceUnavailable } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { queryOf } from "../context/request";
import type { RouteEntry } from "../route-entry";
import {
  backfillVercelInstallations$,
  readVercelInstallationMigrationProgress$,
} from "../services/cron-vercel-installation-backfill.service";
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

const migrationProgress$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    if (!isStaffOrg(get(organizationAuthContext$).orgId)) {
      return resourceUnavailable(
        "Only staff can read Vercel migration progress",
      );
    }
    set(setResHeader$, "Cache-Control", "private, no-store");
    const body = await set(readVercelInstallationMigrationProgress$, signal);
    signal.throwIfAborted();
    return { status: 200 as const, body };
  },
);

export const cronVercelInstallationBackfillRoutes: readonly RouteEntry[] = [
  {
    route: vercelInstallationMigrationContract.progress,
    handler: authRoute(
      {
        accept: ["session"],
        requireOrganization: true,
        missingOrganizationStatus: 401,
      },
      migrationProgress$,
    ),
  },
  {
    route: cronVercelInstallationBackfillContract.backfill,
    handler: backfillVercelInstallationsRoute$,
  },
];
