import { command } from "ccstate";
import { webhookGoogleFormsContract } from "@okouai/api-contracts/contracts/webhooks";

import { now } from "../../lib/time";
import { request$ } from "../context/hono";
import type { RouteEntry } from "../route-entry";
import { dispatchGoogleFormsPubSubPush$ } from "../services/google-forms-automation-event.service";

import { googlePubSubResponse } from "./google-pubsub-response";

const postGoogleFormsWebhook$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<Response> => {
    const request = get(request$);
    const rawBody = await request.text();
    signal.throwIfAborted();
    const result = await set(
      dispatchGoogleFormsPubSubPush$,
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

export const webhooksGoogleFormsRoutes: readonly RouteEntry[] = [
  {
    route: webhookGoogleFormsContract.post,
    handler: postGoogleFormsWebhook$,
  },
];
