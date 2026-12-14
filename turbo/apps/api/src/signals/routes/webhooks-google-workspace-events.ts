import { command } from "ccstate";
import { webhookGoogleWorkspaceEventsContract } from "@okouai/api-contracts/contracts/webhooks";

import type { RouteEntry } from "../route-entry";
import { request$ } from "../context/hono";
import { now } from "../../lib/time";
import { dispatchGoogleWorkspaceEventsPubSubPush$ } from "../services/google-meet-automation-event.service";

import { googlePubSubResponse } from "./google-pubsub-response";

const postGoogleWorkspaceEventsWebhook$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<Response> => {
    const request = get(request$);
    const rawBody = await request.text();
    signal.throwIfAborted();

    const result = await set(
      dispatchGoogleWorkspaceEventsPubSubPush$,
      {
        authorization: request.raw.headers.get("authorization"),
        rawBody,
        apiStartTime: now(),
      },
      signal,
    );
    signal.throwIfAborted();

    return googlePubSubResponse(result);
  },
);

export const webhooksGoogleWorkspaceEventsRoutes: readonly RouteEntry[] = [
  {
    route: webhookGoogleWorkspaceEventsContract.post,
    handler: postGoogleWorkspaceEventsWebhook$,
  },
];
