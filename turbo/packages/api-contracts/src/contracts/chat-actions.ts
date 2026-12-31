import { workspaceOAuthSchema } from "../validators/workspace-operation";
import { object, string, uuid } from "zod";
import { authHeadersSchema, initContract } from "./base";
import { toolConfirmationSchema } from "./mcp-connectors";
import { apiErrorSchema } from "./errors";
import {
  createSchema,
  chatActionDecisionSchema,
  chatActionViewSchema,
} from "../validators/chat-actions";
export {
  approvalPresentationSchema,
  type ApprovalPresentation,
  chatActionSchema,
  chatActionDecisionSchema,
  chatActionDialogSchema,
  chatActionViewSchema,
  type ChatAction,
  type ChatActionDecision,
  type ChatActionDialog,
  type ChatActionView,
  type CreateChatAction,
} from "../validators/chat-actions";
const id = uuid();
const c = initContract();
const errors = {
  400: apiErrorSchema,
  401: apiErrorSchema,
  403: apiErrorSchema,
  404: apiErrorSchema,
  409: apiErrorSchema,
} as const;
const pathParams = object({ actionId: id });
export const chatActionsContract = c.router({
  create: {
    method: "POST",
    path: "/api/chat/actions",
    headers: authHeadersSchema,
    body: createSchema,
    responses: {
      201: object({ actionId: id, url: string() }).strict(),
      ...errors,
    },
    summary: "Create an approval bound to the authenticated source",
  },
  workspaceAccess: {
    method: "GET",
    path: "/api/chat/actions/:actionId/workspace-access",
    headers: authHeadersSchema,
    pathParams,
    responses: { 200: workspaceOAuthSchema, ...errors },
    summary:
      "Read the matching Google connection for a pending Workspace review",
  },
  toolConfirmation: {
    method: "GET",
    path: "/api/chat/actions/:actionId/tool-confirmation",
    headers: authHeadersSchema,
    pathParams,
    responses: { 200: toolConfirmationSchema, ...errors },
    summary: "Read the tool form for this member's action",
  },
  get: {
    method: "GET",
    path: "/api/chat/actions/:actionId",
    headers: authHeadersSchema,
    pathParams,
    query: object({ details: string().optional() }),
    responses: { 200: chatActionViewSchema, ...errors },
    summary: "Inspect an approval without authorizing it",
  },
  decide: {
    method: "POST",
    path: "/api/chat/actions/:actionId/decision",
    headers: authHeadersSchema,
    pathParams,
    body: chatActionDecisionSchema,
    responses: {
      200: chatActionViewSchema,
      202: object({ url: string() }).strict(),
      ...errors,
    },
    summary: "Decide an approval once under current policy",
  },
});
