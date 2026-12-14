import { command } from "ccstate";
import { webhookGoogleCalendarContract } from "@okouai/api-contracts/contracts/webhooks";

import type { RouteEntry } from "../route-entry";
import { request$ } from "../context/hono";
import { now } from "../../lib/time";
import { dispatchGoogleCalendarWebhook$ } from "../services/google-calendar-automation-event.service";
import { googlePubSubResponse } from "./google-pubsub-response";

const postGoogleCalendarWebhook$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<Response> => {
    const request = get(request$);
    await request.text();
    signal.throwIfAborted();

    const result = await set(
      dispatchGoogleCalendarWebhook$,
      {
        headers: request.raw.headers,
        apiStartTime: now(),
      },
      signal,
    );
    signal.throwIfAborted();

    return googlePubSubResponse(result);
  },
);

export const webhooksGoogleCalendarRoutes: readonly RouteEntry[] = [
  {
    route: webhookGoogleCalendarContract.post,
    handler: postGoogleCalendarWebhook$,
  },
];
