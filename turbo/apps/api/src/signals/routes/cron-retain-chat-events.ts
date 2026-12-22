import { cronRetainChatEventsContract } from "@okouai/api-contracts/contracts/cron";
import { command } from "ccstate";

import type { RouteEntry } from "../route-entry";
import { retainChatEvents$ } from "../services/cron-retain-chat-events.service";
import { cronUnauthorized, hasValidCronSecret$ } from "./cron-auth";

const retainChatEventsRoute$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    if (!get(hasValidCronSecret$)) {
      return cronUnauthorized();
    }

    const result = await set(retainChatEvents$, signal);
    signal.throwIfAborted();
    return {
      status: 200 as const,
      body: { success: true as const, ...result },
    };
  },
);

export const cronRetainChatEventsRoutes: readonly RouteEntry[] = [
  {
    route: cronRetainChatEventsContract.retain,
    handler: retainChatEventsRoute$,
  },
];
