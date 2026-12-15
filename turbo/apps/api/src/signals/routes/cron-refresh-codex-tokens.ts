import { cronRefreshCodexTokensContract } from "@okouai/api-contracts/contracts/cron";

import type { RouteEntry } from "../route-entry";
import { refreshCodexTokens$ } from "../services/cron-refresh-codex-tokens.service";
import { cronRoute } from "./cron-auth";

export const cronRefreshCodexTokensRoutes: readonly RouteEntry[] = [
  {
    route: cronRefreshCodexTokensContract.refresh,
    handler: cronRoute(refreshCodexTokens$),
  },
];
