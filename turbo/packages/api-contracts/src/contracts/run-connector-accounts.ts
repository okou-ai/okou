import {
  array,
  boolean,
  literal,
  enum as zEnum,
  object,
  string,
  uuid,
} from "zod";
import { authHeadersSchema, initContract } from "./base";
import {
  connectorAccountSelectionSchema,
  connectorAccountTargetSchema,
} from "./connector-accounts";
import { publicConnectorCatalogPermissionDetailSchema } from "./connector-catalog";
import { apiErrorSchema } from "./errors";

const c = initContract();
const errors = {
  400: apiErrorSchema,
  401: apiErrorSchema,
  403: apiErrorSchema,
  404: apiErrorSchema,
} as const;
export const runConnectorAccountsContract = c.router({
  list: {
    method: "GET",
    path: "/api/run/connector-accounts",
    headers: authHeadersSchema,
    query: object({ include: literal("permissions").optional() }).strict(),
    responses: {
      200: object({
        chatThreadId: uuid(),
        permissionMetadata: array(
          publicConnectorCatalogPermissionDetailSchema,
        ).optional(),
        accounts: array(
          object({
            target: connectorAccountTargetSchema,
            connectionId: uuid(),
            displayName: string().nullable(),
            enabled: boolean(),
            isCurrent: boolean(),
            isDefault: boolean(),
          }).strict(),
        ),
        permissionGrants: array(
          object({
            target: connectorAccountTargetSchema,
            permission: string(),
            action: zEnum(["allow", "deny"]),
            expiresAt: string().nullable(),
          }).strict(),
        ),
      }).strict(),
      ...errors,
      503: apiErrorSchema,
    },
    summary:
      "Read safe account allowance and current selection for the authenticated Run",
  },
  select: {
    method: "PUT",
    path: "/api/run/connector-accounts/current",
    headers: authHeadersSchema,
    body: connectorAccountSelectionSchema,
    responses: { 200: connectorAccountSelectionSchema, ...errors },
    summary: "Select an already allowed account for this Run's Chat",
  },
  approve: {
    method: "POST",
    path: "/api/chat-threads/:threadId/connector-account-approval",
    headers: authHeadersSchema,
    pathParams: object({ threadId: uuid() }),
    body: connectorAccountSelectionSchema,
    responses: { 200: connectorAccountSelectionSchema, ...errors },
    summary:
      "Owner confirmation allowing and selecting one exact account in a Chat",
  },
  approveMember: {
    method: "POST",
    path: "/api/chat-threads/:threadId/member-connector-account-approval",
    headers: authHeadersSchema,
    pathParams: object({ threadId: uuid() }),
    body: connectorAccountSelectionSchema,
    responses: { 200: connectorAccountSelectionSchema, ...errors },
    summary:
      "Allow one exact account across the member's Chats for one hour and select it in the requesting Chat",
  },
});
