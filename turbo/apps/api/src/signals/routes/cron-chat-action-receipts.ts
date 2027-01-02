import { cronChatActionReceiptsContract } from "@okouai/api-contracts/contracts/cron";
import type { RouteEntry } from "../route-entry";
import { reconcileChannelActions$ } from "../services/chat-action-channels";
import { cleanupChatActions$ } from "../services/cron-cleanup-chat-actions.service";
import { cronBoundedRoute, cronRoute } from "./cron-auth";

export const cronChatActionReceiptsRoutes: readonly RouteEntry[] = [
  {
    route: cronChatActionReceiptsContract.reconcile,
    handler: cronBoundedRoute(reconcileChannelActions$),
  },
  {
    route: cronChatActionReceiptsContract.cleanup,
    handler: cronRoute(cleanupChatActions$),
  },
];
