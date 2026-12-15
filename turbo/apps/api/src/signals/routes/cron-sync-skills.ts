import { cronSyncSkillsContract } from "@okouai/api-contracts/contracts/cron";

import type { RouteEntry } from "../route-entry";
import { syncSkills$ } from "../services/cron-sync-skills.service";
import { cronSuccessRoute } from "./cron-auth";

export const cronSyncSkillsRoutes: readonly RouteEntry[] = [
  {
    route: cronSyncSkillsContract.sync,
    handler: cronSuccessRoute(syncSkills$),
  },
];
