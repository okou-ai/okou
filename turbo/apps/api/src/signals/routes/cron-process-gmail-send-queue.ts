import { cronProcessGmailSendQueueContract } from "@okouai/api-contracts/contracts/cron";
import { command } from "ccstate";
import type { RouteEntry } from "../route-entry";
import { processGmailSendQueue$ } from "../services/mail-draft.service";
import { cronBoundedRoute } from "./cron-auth";

export const cronProcessGmailSendQueueRoutes: readonly RouteEntry[] = [
  {
    route: cronProcessGmailSendQueueContract.process,
    handler: cronBoundedRoute(
      command(({ set }, signal: AbortSignal) => {
        return set(processGmailSendQueue$, {}, signal);
      }),
    ),
  },
];
