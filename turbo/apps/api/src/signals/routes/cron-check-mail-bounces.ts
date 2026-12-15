import { cronCheckMailBouncesContract } from "@okouai/api-contracts/contracts/cron";
import type { RouteEntry } from "../route-entry";
import { processMailBounceChecks$ } from "../services/mail-draft.service";
import { cronBoundedRoute } from "./cron-auth";

export const cronCheckMailBouncesRoutes: readonly RouteEntry[] = [
  {
    route: cronCheckMailBouncesContract.check,
    handler: cronBoundedRoute(processMailBounceChecks$),
  },
];
