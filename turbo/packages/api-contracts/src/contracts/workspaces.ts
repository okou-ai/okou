import {
  array,
  boolean,
  object,
  string,
  uuid,
  type infer as zInfer,
} from "zod";
import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";
import { chatThreadWorkspacePathSchema } from "../validators/chat-threads";
import {
  workspaceLocalConnectionSchema,
  workspaceNameSchema,
  workspaceSkillSchema,
  workspaceSummarySchema,
} from "../validators/workspaces";

export {
  hostWorkspaceTargetSchema,
  workspaceFileEntryKindSchema,
  workspaceFileSearchItemSchema,
  workspaceFileSearchResponseSchema,
  workspaceLocalConnectionSchema,
  workspaceNameSchema,
  workspaceSkillSchema,
  workspaceSkillScopeSchema,
  workspaceSummarySchema,
  type HostWorkspaceTarget,
  type WorkspaceFileEntryKind,
  type WorkspaceFileSearchItem,
  type WorkspaceFileSearchResponse,
  type WorkspaceLocalConnection,
  type WorkspaceSkill,
  type WorkspaceSkillScope,
  type WorkspaceSummary,
} from "../validators/workspaces";

const c = initContract();

const workspaceIdPathParamsSchema = object({
  id: uuid(),
});

const workspacesListResponseSchema = object({
  workspaces: array(workspaceSummarySchema),
}).strict();

const workspaceResponseSchema = object({
  workspace: workspaceSummarySchema,
}).strict();

const workspaceUpsertBodySchema = object({
  connectionId: uuid(),
  path: chatThreadWorkspacePathSchema,
  name: workspaceNameSchema.optional(),
}).strict();

const workspaceUpdateBodySchema = object({
  name: workspaceNameSchema.optional(),
  archived: boolean().optional(),
})
  .strict()
  .refine(
    (body) => {
      return body.name !== undefined || body.archived !== undefined;
    },
    { message: "At least one workspace field must be provided" },
  );

const workspaceSkillsResponseSchema = object({
  workspaceId: uuid(),
  revision: string().min(1),
  skills: array(workspaceSkillSchema),
}).strict();

const workspaceLocalConnectionsResponseSchema = object({
  connections: array(workspaceLocalConnectionSchema),
}).strict();

export const workspacesContract = c.router({
  list: {
    method: "GET",
    path: "/api/workspaces",
    headers: authHeadersSchema,
    responses: {
      200: workspacesListResponseSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
    },
    summary: "List active Desktop workspaces for the signed-in user",
  },
  upsert: {
    method: "POST",
    path: "/api/workspaces",
    headers: authHeadersSchema,
    body: workspaceUpsertBodySchema,
    responses: {
      200: workspaceResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary: "Create or activate a Desktop workspace for a connection and path",
  },
  update: {
    method: "PATCH",
    path: "/api/workspaces/:id",
    headers: authHeadersSchema,
    pathParams: workspaceIdPathParamsSchema,
    body: workspaceUpdateBodySchema,
    responses: {
      200: workspaceResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary: "Rename or archive a Desktop workspace",
  },
  skills: {
    method: "GET",
    path: "/api/workspaces/:id/skills",
    headers: authHeadersSchema,
    pathParams: workspaceIdPathParamsSchema,
    responses: {
      200: workspaceSkillsResponseSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary:
      "List indexed workspace and host personal skills available for a workspace",
  },
  localConnections: {
    method: "GET",
    path: "/api/workspaces/local-connections",
    headers: authHeadersSchema,
    responses: {
      200: workspaceLocalConnectionsResponseSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
    },
    summary:
      "List loopback connection endpoints for the signed-in user's online Desktop hosts",
  },
});

export type WorkspacesListResponse = zInfer<
  typeof workspacesListResponseSchema
>;
export type WorkspaceResponse = zInfer<typeof workspaceResponseSchema>;
export type WorkspaceUpsertBody = zInfer<typeof workspaceUpsertBodySchema>;
export type WorkspaceUpdateBody = zInfer<typeof workspaceUpdateBodySchema>;
export type WorkspaceSkillsResponse = zInfer<
  typeof workspaceSkillsResponseSchema
>;
export type WorkspaceLocalConnectionsResponse = zInfer<
  typeof workspaceLocalConnectionsResponseSchema
>;
export type WorkspacesContract = typeof workspacesContract;
