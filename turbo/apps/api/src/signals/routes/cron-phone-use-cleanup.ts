import { cronPhoneUseCleanupContract } from "@okouai/api-contracts/contracts/cron";
import { command } from "ccstate";

import type { RouteEntry } from "../route-entry";
import { cleanupPhoneUseOperations$ } from "../services/phone-use-retention.service";
import { cronUnauthorized, hasValidCronSecret$ } from "./cron-auth";

const phoneUseCleanup$ = command(async ({ get, set }, signal: AbortSignal) => {
  if (!get(hasValidCronSecret$)) {
    return cronUnauthorized();
  }

  const cleaned = await set(cleanupPhoneUseOperations$, signal);
  signal.throwIfAborted();
  return {
    status: 200 as const,
    body: { cleaned },
  };
});

export const cronPhoneUseCleanupRoutes: readonly RouteEntry[] = [
  {
    route: cronPhoneUseCleanupContract.cleanup,
    handler: phoneUseCleanup$,
  },
];
