import {
  array,
  boolean,
  literal,
  object,
  string,
  type infer as zInfer,
} from "zod";

import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";

const c = initContract();

const nullableStringSchema = string().nullable();

const teamsConnectStatusSchema = object({
  isInstalled: boolean(),
  isConnected: boolean(),
  isAdmin: boolean(),
  installUrl: nullableStringSchema,
  connectUrl: nullableStringSchema,
  tenantId: nullableStringSchema,
  tenantName: nullableStringSchema,
  permissionMismatch: boolean().optional(),
  reinstallUrl: nullableStringSchema.optional(),
  linkedAccounts: array(
    object({
      tenantId: string(),
      teamsUserId: nullableStringSchema,
      teamsAadObjectId: nullableStringSchema,
      displayName: nullableStringSchema,
      userPrincipalName: nullableStringSchema,
    }),
  ),
  pendingInstallation: boolean(),
});

const teamsDisconnectResponseSchema = object({
  success: literal(true),
});

export const teamsConnectContract = c.router({
  getStatus: {
    method: "GET",
    path: "/api/integrations/teams/connect",
    headers: authHeadersSchema,
    responses: {
      200: teamsConnectStatusSchema,
      401: apiErrorSchema,
    },
    summary: "Check user Microsoft Teams connection status",
  },
  disconnect: {
    method: "DELETE",
    path: "/api/integrations/teams/connect",
    headers: authHeadersSchema,
    query: object({
      action: string().optional(),
    }),
    responses: {
      200: teamsDisconnectResponseSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary: "Disconnect user from Microsoft Teams installation",
  },
});

export type TeamsConnectStatus = zInfer<typeof teamsConnectStatusSchema>;
export type TeamsDisconnectResponse = zInfer<
  typeof teamsDisconnectResponseSchema
>;
export type TeamsConnectContract = typeof teamsConnectContract;
