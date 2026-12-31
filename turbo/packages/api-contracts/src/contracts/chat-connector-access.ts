import { userPermissionGrantExpiresInSchema } from "../validators/user-permission-grants";
import {
  array,
  boolean,
  discriminatedUnion,
  literal,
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
import {
  connectorAuthMethodIdSchema,
  connectorSlugSchema,
} from "./connector-identity";
import { publicConnectorCatalogIconSchema } from "./connector-catalog";

const c = initContract();
const targetBody = object({ target: connectorAccountTargetSchema }).strict();
const threadParams = object({ threadId: uuid() });
const accountDefaultsSchema = object({
  connectionId: uuid(),
  displayName: string().nullable(),
  defaultEnabled: boolean(),
  isDefault: boolean(),
}).strict();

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
const chatConnectorAccessSchema = object({
  target: connectorAccountTargetSchema,
  accounts: array(
    accountDefaultsSchema
      .extend({
        overrideEnabled: boolean().nullable(),
        enabled: boolean(),
      })
      .strict(),
  ),
  currentConnectionId: uuid().nullable(),
  available: boolean(),
}).strict();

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

const chatConnectorOverviewEntrySchema = memberConnectorOverviewEntrySchema
  .extend({
    accounts: array(
      memberConnectorOverviewAccountSchema
        .extend({
          defaultEnabled: boolean(),
          isDefault: boolean(),
          overrideEnabled: boolean().nullable(),
        })
        .strict(),
    ),
    currentConnectionId: uuid().nullable(),
  })
  .strict();

const overviewQuery = object({ threadId: uuid().optional() });

const errors = {
  400: apiErrorSchema,
  401: apiErrorSchema,
  403: apiErrorSchema,
  404: apiErrorSchema,
} as const;

/** New owner configuration contracts leave strict existing account shapes intact. */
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
  approveAccount: {
    method: "POST",
    path: "/api/connector-account-access/:connectionId/approve",
    headers: authHeadersSchema,
    pathParams: object({ connectionId: uuid() }),
    body: targetBody.extend({
      expiresIn: userPermissionGrantExpiresInSchema.optional(),
    }),
    responses: { 200: connectorAccountPolicySchema, ...errors },
    summary:
      "Grant the selected duration of member-wide access to a saved connector account",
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
  overview: {
    method: "GET",
    path: "/api/chat-connector-overview",
    headers: authHeadersSchema,
    query: overviewQuery.strict(),
    responses: {
      200: array(chatConnectorOverviewEntrySchema),
      ...errors,
      503: apiErrorSchema,
    },
    summary:
      "Read connector identities and effective Chat preferences together",
  },
  overviewTarget: {
    method: "GET",
    path: "/api/chat-connector-overview/target",
    headers: authHeadersSchema,
    query: discriminatedUnion("kind", [
      object({
        ...overviewQuery.shape,
        kind: literal("builtin"),
        connectorSlug: connectorSlugSchema,
      }).strict(),
      object({
        ...overviewQuery.shape,
        kind: literal("custom"),
        customConnectorId: uuid(),
      }).strict(),
    ]),
    responses: {
      200: object({
        connector: chatConnectorOverviewEntrySchema.nullable(),
      }).strict(),
      ...errors,
      503: apiErrorSchema,
    },
    summary: "Refresh one connector's Chat overview, or null after its removal",
  },
  accountDefaults: {
    method: "GET",
    path: "/api/connector-account-access/defaults",
    headers: authHeadersSchema,
    query: connectorAccountTargetQuerySchema,
    responses: { 200: array(accountDefaultsSchema), ...errors },
    summary: "Read account defaults for an owned connector target",
  },
  updateAccountDefault: {
    method: "PUT",
    path: "/api/connector-account-access/:connectionId/default-enabled",
    headers: authHeadersSchema,
    pathParams: object({ connectionId: uuid() }),
    body: targetBody.extend({ enabled: boolean() }).strict(),
    responses: { 200: accountDefaultsSchema, ...errors },
    summary: "Set an account's inherited Chat allowance",
  },
  getThread: {
    method: "GET",
    path: "/api/chat-threads/:threadId/connector-access",
    headers: authHeadersSchema,
    pathParams: threadParams,
    query: connectorAccountTargetQuerySchema,
    responses: { 200: chatConnectorAccessSchema, ...errors },
    summary: "Read effective Chat accounts and current selection",
  },
  setThreadOverride: {
    method: "PUT",
    path: "/api/chat-threads/:threadId/connector-access/:connectionId",
    headers: authHeadersSchema,
    pathParams: threadParams.extend({ connectionId: uuid() }),
    body: targetBody.extend({ enabled: boolean().nullable() }).strict(),
    responses: { 200: chatConnectorAccessSchema, ...errors },
    summary: "Allow, deny or inherit one account in a Chat",
  },
  setThreadCurrent: {
    method: "PUT",
    path: "/api/chat-threads/:threadId/connector-current",
    headers: authHeadersSchema,
    pathParams: threadParams,
    body: targetBody.extend({ connectionId: uuid() }).strict(),
    responses: { 200: chatConnectorAccessSchema, ...errors },
    summary: "Return an empty response for the retired Chat account write",
  },
});
