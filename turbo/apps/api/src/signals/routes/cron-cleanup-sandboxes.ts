import { cronCleanupSandboxesContract } from "@okouai/api-contracts/contracts/cron";

import type { RouteEntry } from "../route-entry";
import { cleanupSandboxes$ } from "../services/cron-cleanup-sandboxes.service";
import { cronRoute } from "./cron-auth";

export const cronCleanupSandboxesRoutes: readonly RouteEntry[] = [
  {
    route: cronCleanupSandboxesContract.cleanup,
    handler: cronRoute(cleanupSandboxes$),
  },
];
