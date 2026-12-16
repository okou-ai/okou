import { cronProcessGmailSendQueueContract } from "@okouai/api-contracts/contracts/cron";
import type { RouteEntry } from "../route-entry";
import { processGmailSendQueue$ } from "../services/mail-draft.service";
import { cronBoundedRoute } from "./cron-auth";

export const cronProcessGmailSendQueueRoutes: readonly RouteEntry[] = [
  {
    route: cronProcessGmailSendQueueContract.process,
    handler: cronBoundedRoute(processGmailSendQueue$),
  },
];
