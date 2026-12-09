import { cronRefreshCodexTokensContract } from "@okouai/api-contracts/contracts/cron";
import { command } from "ccstate";

import type { RouteEntry } from "../route-entry";
import { refreshCodexTokens$ } from "../services/cron-refresh-codex-tokens.service";
import { cronUnauthorized, hasValidCronSecret$ } from "./cron-auth";

const refreshCodexTokensRoute$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    if (!get(hasValidCronSecret$)) {
      return cronUnauthorized();
    }
    const body = await set(refreshCodexTokens$, signal);
    return { status: 200 as const, body };
  },
);

export const cronRefreshCodexTokensRoutes: readonly RouteEntry[] = [
  {
    route: cronRefreshCodexTokensContract.refresh,
    handler: refreshCodexTokensRoute$,
  },
];
