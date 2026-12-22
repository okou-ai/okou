import {
  array,
  boolean,
  enum as zEnum,
  iso,
  number,
  object,
  uuid,
  type infer as Infer,
} from "zod";
import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";

const c = initContract();
const task = number().int().min(1).max(6);
const gift = task;
const status = object({
  active: boolean(),
  bonus: boolean(),
  offer: zEnum([
    "closed",
    "ready",
    "pending",
    "used",
    "assigned",
    "unavailable",
  ]),
  completed: array(task),
  claims: array(
    object({
      gift,
      requestId: uuid(),
      credits: number().int().nullable(),
      expiresAt: iso.datetime().nullable(),
      here: boolean(),
    }),
  ),
});
export type ChristmasStatus = Infer<typeof status>;
const errors = {
  400: apiErrorSchema,
  401: apiErrorSchema,
  403: apiErrorSchema,
  409: apiErrorSchema,
  503: apiErrorSchema,
};
export const christmasContract = c.router({
  status: {
    method: "GET",
    path: "/api/christmas/2026",
    headers: authHeadersSchema,
    responses: { 200: status, ...errors },
    summary: "Read Christmas progress for the signed-in account",
  },
  reserve: {
    method: "POST",
    path: "/api/christmas/2026/launch",
    headers: authHeadersSchema,
    body: object({ task, threadId: uuid(), eventId: uuid() }).strict(),
    responses: { 200: object({ reserved: boolean() }), ...errors },
    summary: "Reserve an unsent Christmas task input",
  },
  claim: {
    method: "POST",
    path: "/api/christmas/2026/claim",
    headers: authHeadersSchema,
    body: object({ gift }).strict(),
    responses: { 202: status, ...errors },
    summary: "Request one earned Christmas gift",
  },
});
