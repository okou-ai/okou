import {
  discriminatedUnion,
  literal,
  number,
  object,
  string,
  url,
  uuid,
  enum as zEnum,
} from "zod";
import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";

const c = initContract();
const errors = {
  400: apiErrorSchema,
  401: apiErrorSchema,
  403: apiErrorSchema,
  404: apiErrorSchema,
  409: apiErrorSchema,
  503: apiErrorSchema,
};
const session = object({ sessionToken: string().min(1) });
const seconds = number().int().positive();

export const grokDeviceAuthContract = c.router({
  start: {
    method: "POST",
    path: "/api/model-providers/grok/device-auth/sessions",
    headers: authHeadersSchema,
    body: object({
      scope: literal("personal"),
      mode: zEnum(["add", "reconnect"]),
      modelProviderId: uuid().optional(),
    }),
    responses: {
      200: session.extend({
        browserUrl: url(),
        verificationCode: string(),
        expiresIn: seconds,
        interval: seconds,
      }),
      ...errors,
    },
    summary: "Start personal Grok sign-in",
  },
  complete: {
    method: "POST",
    path: "/api/model-providers/grok/device-auth/sessions/complete",
    headers: authHeadersSchema,
    body: session,
    responses: {
      200: discriminatedUnion("status", [
        object({ status: literal("pending"), interval: seconds }),
        object({ status: literal("complete") }),
      ]),
      ...errors,
    },
    summary: "Check Grok device approval and connect the verified account",
  },
  cancel: {
    method: "POST",
    path: "/api/model-providers/grok/device-auth/sessions/cancel",
    headers: authHeadersSchema,
    body: session,
    responses: { 200: object({ status: literal("cancelled") }), ...errors },
    summary: "Cancel personal Grok sign-in",
  },
  activate: {
    method: "POST",
    path: "/api/me/grok/accounts/:id/activate",
    headers: authHeadersSchema,
    pathParams: object({ id: uuid() }),
    body: object({}),
    responses: { 204: c.noBody(), ...errors },
    summary: "Select a personal Grok account",
  },
  disconnect: {
    method: "DELETE",
    path: "/api/me/grok/accounts/:id",
    headers: authHeadersSchema,
    pathParams: object({ id: uuid() }),
    responses: { 204: c.noBody(), ...errors },
    summary: "Remove a personal Grok account",
  },
});
