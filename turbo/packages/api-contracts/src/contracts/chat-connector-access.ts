import {
  array,
  boolean,
  object,
  string,
  enum as zEnum,
  uuid,
  type infer as zInfer,
} from "zod";

import { authHeadersSchema, initContract } from "./base";
import {
  connectorAccountTargetQuerySchema,
  connectorAccountTargetSchema,
} from "./connector-accounts";
import { apiErrorSchema } from "./errors";
import { connectorAuthMethodIdSchema } from "./connector-identity";
import { publicConnectorCatalogIconSchema } from "./connector-catalog";

const c = initContract();
const targetBody = object({ target: connectorAccountTargetSchema }).strict();

const connectorAccountPolicySchema = object({
  connectionId: uuid(),
  allowed: boolean(),
  enabled: boolean(),
  expiresAt: string().nullable(),
}).strict();

const connectorAccountPolicyChoiceSchema = zEnum([
  "deny",
  "allow-always",
  "allow-1h",
  "allow-24h",
  "allow-7d",
]);

export type ConnectorAccountPolicyChoice = zInfer<
  typeof connectorAccountPolicyChoiceSchema
>;

const memberConnectorOverviewAccountSchema = object({
  connectionId: uuid(),
  displayName: string().nullable(),
  authMethod: connectorAuthMethodIdSchema,
  externalId: string().nullable(),
  externalUsername: string().nullable(),
  externalEmail: string().nullable(),
  enabled: boolean(),
}).strict();

const memberConnectorOverviewEntrySchema = object({
  target: connectorAccountTargetSchema,
  label: string(),
  icon: publicConnectorCatalogIconSchema.nullable(),
  hasPermissions: boolean(),
  // Only opted-in directory clients need to distinguish managed custom cards.
  integrationManaged: boolean().optional(),
  accounts: array(memberConnectorOverviewAccountSchema),
}).strict();

export type MemberConnectorOverviewEntry = zInfer<
  typeof memberConnectorOverviewEntrySchema
>;

const errors = {
  400: apiErrorSchema,
  401: apiErrorSchema,
  403: apiErrorSchema,
  404: apiErrorSchema,
} as const;

export const chatConnectorAccessContract = c.router({
  memberOverview: {
    method: "GET",
    path: "/api/connector-account-access",
    headers: authHeadersSchema,
    // Directory clients already have the member's built-in rows. Return only
    // public briefs for the requested slugs plus the current custom accounts.
    // An empty list requests custom accounts alone. Omission is the installed API.
    query: object({
      directorySlugs: string().optional(),
    }).strict(),
    responses: {
      200: array(memberConnectorOverviewEntrySchema),
      ...errors,
      503: apiErrorSchema,
    },
    summary:
      "Read a workspace member's connector accounts and effective allowance",
  },
  memberOverviewTarget: {
    method: "GET",
    path: "/api/connector-account-access/target",
    headers: authHeadersSchema,
    query: connectorAccountTargetQuerySchema,
    responses: {
      200: array(memberConnectorOverviewEntrySchema),
      ...errors,
      503: apiErrorSchema,
    },
    summary: "Refresh a workspace member's account overview for one connector",
  },
  accountPolicies: {
    method: "GET",
    path: "/api/connector-account-access/policies",
    headers: authHeadersSchema,
    query: connectorAccountTargetQuerySchema,
    responses: { 200: array(connectorAccountPolicySchema), ...errors },
    summary: "Read the member's access policies for a connector target",
  },
  updateAccountPolicy: {
    method: "PUT",
    path: "/api/connector-account-access/:connectionId/policy",
    headers: authHeadersSchema,
    pathParams: object({ connectionId: uuid() }),
    body: targetBody
      .extend({ policy: connectorAccountPolicyChoiceSchema })
      .strict(),
    responses: { 200: connectorAccountPolicySchema, ...errors },
    summary: "Set a member-wide access policy for a saved connector account",
  },
});
