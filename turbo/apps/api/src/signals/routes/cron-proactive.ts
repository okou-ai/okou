import { dispatchProactiveSchedules$ } from "../services/proactive-dispatch.service";
import { cronProactiveContract } from "@okouai/api-contracts/contracts/cron";
import type { RouteEntry } from "../route-entry";
import { cronRoute } from "./cron-auth";

export const cronProactiveRoutes: readonly RouteEntry[] = [
  {
    route: cronProactiveContract.dispatch,
    handler: cronRoute(dispatchProactiveSchedules$),
  },
];
