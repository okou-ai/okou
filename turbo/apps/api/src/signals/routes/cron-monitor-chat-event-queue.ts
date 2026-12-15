import { cronMonitorChatEventQueueContract } from "@okouai/api-contracts/contracts/cron";

import type { RouteEntry } from "../route-entry";
import { monitorChatEventQueue$ } from "../services/cron-monitor-chat-event-queue.service";
import { cronRoute } from "./cron-auth";

export const cronMonitorChatEventQueueRoutes: readonly RouteEntry[] = [
  {
    route: cronMonitorChatEventQueueContract.monitor,
    handler: cronRoute(monitorChatEventQueue$),
  },
];
