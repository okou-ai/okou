import { cronProjectChatEventSearchContract } from "@okouai/api-contracts/contracts/cron";

import type { RouteEntry } from "../route-entry";
import { projectChatEventSearch$ } from "../services/cron-project-chat-event-search.service";
import { cronSuccessRoute } from "./cron-auth";

export const cronProjectChatEventSearchRoutes: readonly RouteEntry[] = [
  {
    route: cronProjectChatEventSearchContract.project,
    handler: cronSuccessRoute(projectChatEventSearch$),
  },
];
