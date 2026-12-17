import {
  literal,
  object,
  strictObject,
  string,
  uuidv4,
  enum as zEnum,
  type infer as zInfer,
} from "zod";

import { authHeadersSchema, initContract } from "./base";

const c = initContract();

export const acquisitionEventRequestSchema = strictObject({
  tag: zEnum(["onboarding-start", "checkout-start"]),
  eventId: uuidv4(),
});

export type AcquisitionEventRequest = zInfer<
  typeof acquisitionEventRequestSchema
>;

const errorSchema = object({ code: string(), error: string() });

/** The website owns identity verification, first-touch attribution and event storage. */
export const acquisitionEventsContract = c.router({
  record: {
    method: "POST",
    path: "/api/events",
    headers: authHeadersSchema,
    body: acquisitionEventRequestSchema,
    responses: {
      200: object({ code: literal("EVENT_RECORDED") }),
      204: c.noBody(),
      400: errorSchema,
      401: errorSchema,
      403: errorSchema,
      413: errorSchema,
      415: errorSchema,
      500: errorSchema,
      503: errorSchema,
    },
    summary:
      "Record an acquisition event with optional first-touch attribution",
  },
});
