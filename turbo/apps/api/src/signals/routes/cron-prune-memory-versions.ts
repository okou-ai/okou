import { cronPruneMemoryVersionsContract } from "@okouai/api-contracts/contracts/cron";
import { command } from "ccstate";

import type { RouteEntry } from "../route-entry";
import { retireMemoryVersions$ } from "../services/memory-version-retention.service";
import { cronUnauthorized, hasValidCronSecret$ } from "./cron-auth";

const pruneMemoryVersions$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    if (!get(hasValidCronSecret$)) {
      return cronUnauthorized();
    }

    const retired = await set(retireMemoryVersions$, signal);
    signal.throwIfAborted();
    return {
      status: 200 as const,
      body: { retired },
    };
  },
);

export const cronPruneMemoryVersionsRoutes: readonly RouteEntry[] = [
  {
    route: cronPruneMemoryVersionsContract.prune,
    handler: pruneMemoryVersions$,
  },
];
