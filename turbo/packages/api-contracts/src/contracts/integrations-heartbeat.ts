import { boolean, literal, object, uuid, type infer as zInfer } from "zod";
import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";
import { integrationHeartbeatTypeSchema } from "./runners";

const c = initContract();

export const integrationHeartbeatBodySchema = object({
  runId: uuid(),
});

export const integrationHeartbeatResponseSchema = object({
  ok: literal(true),
  active: boolean(),
});

export const integrationsHeartbeatContract = c.router({
  send: {
    method: "POST",
    path: "/api/integrations/:type/heartbeat",
    headers: authHeadersSchema,
    pathParams: object({
      type: integrationHeartbeatTypeSchema,
    }),
    body: integrationHeartbeatBodySchema,
    responses: {
      200: integrationHeartbeatResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Refresh typing indicator for an active external-channel run",
  },
});

export type IntegrationsHeartbeatContract =
  typeof integrationsHeartbeatContract;
export type IntegrationHeartbeatBody = zInfer<
  typeof integrationHeartbeatBodySchema
>;
export type IntegrationHeartbeatResponse = zInfer<
  typeof integrationHeartbeatResponseSchema
>;
