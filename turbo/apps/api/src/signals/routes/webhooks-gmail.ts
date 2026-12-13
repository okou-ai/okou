import { command } from "ccstate";
import { webhookGmailContract } from "@okouai/api-contracts/contracts/webhooks";

import type { RouteEntry } from "../route-entry";
import { request$ } from "../context/hono";
import { now } from "../../lib/time";
import { dispatchGmailPubSubPush$ } from "../services/gmail-automation-event.service";

import { googlePubSubResponse } from "./google-pubsub-response";

const postGmailWebhook$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<Response> => {
    const request = get(request$);
    const rawBody = await request.text();
    signal.throwIfAborted();

    const result = await set(
      dispatchGmailPubSubPush$,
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

export const webhooksGmailRoutes: readonly RouteEntry[] = [
  {
    route: webhookGmailContract.post,
    handler: postGmailWebhook$,
  },
];
