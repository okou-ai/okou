import { cronChatActionReceiptsContract } from "@okouai/api-contracts/contracts/cron";
import type { RouteEntry } from "../route-entry";
import { reconcileChannelActions$ } from "../services/chat-action-channels";
import { cronBoundedRoute } from "./cron-auth";
export const cronChatActionReceiptsRoutes: readonly RouteEntry[] = [
  {
    route: cronChatActionReceiptsContract.reconcile,
    handler: cronBoundedRoute(reconcileChannelActions$),
  },
];
