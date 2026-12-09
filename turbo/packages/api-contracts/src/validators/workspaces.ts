import {
  array,
  boolean,
  iso,
  number,
  object,
  string,
  uuid,
  enum as zEnum,
  type infer as zInfer,
} from "zod";
import { chatThreadWorkspacePathSchema } from "./chat-threads";

export const workspaceSkillScopeSchema = zEnum(["workspace", "personal"]);
export type WorkspaceSkillScope = zInfer<typeof workspaceSkillScopeSchema>;

export const workspaceSkillSchema = object({
  name: string().trim().min(1).max(120),
  description: string().max(2000).nullable(),
  argumentHint: string().max(300).nullable(),
  path: string().min(1).max(2048),
  scope: workspaceSkillScopeSchema,
}).strict();
export type WorkspaceSkill = zInfer<typeof workspaceSkillSchema>;

export const workspaceNameSchema = string().trim().min(1).max(200);

export const workspaceSummarySchema = object({
  id: uuid(),
  connectionId: uuid(),
  path: chatThreadWorkspacePathSchema,
  name: workspaceNameSchema,
  skillsRevision: number().int().nonnegative(),
  skillsCount: number().int().nonnegative(),
  lastUsedAt: iso.datetime({ offset: true }),
  archivedAt: iso.datetime({ offset: true }).nullable(),
}).strict();
export type WorkspaceSummary = zInfer<typeof workspaceSummarySchema>;

export const workspaceFileEntryKindSchema = zEnum(["file", "directory"]);
export type WorkspaceFileEntryKind = zInfer<
  typeof workspaceFileEntryKindSchema
>;

export const workspaceFileSearchItemSchema = object({
  path: string().min(1).max(4096),
  kind: workspaceFileEntryKindSchema,
}).strict();
export type WorkspaceFileSearchItem = zInfer<
  typeof workspaceFileSearchItemSchema
>;

export const workspaceFileSearchResponseSchema = object({
  items: array(workspaceFileSearchItemSchema),
  truncated: boolean(),
}).strict();
export type WorkspaceFileSearchResponse = zInfer<
  typeof workspaceFileSearchResponseSchema
>;

export const workspaceLocalConnectionSchema = object({
  hostId: uuid(),
  localPort: number().int().min(1).max(65535),
  localToken: string().min(1).max(256),
}).strict();
export type WorkspaceLocalConnection = zInfer<
  typeof workspaceLocalConnectionSchema
>;

export const workspacesChangedEvent = "workspacesChanged";
export const workspaceSkillsChangedEvent = "workspaceSkillsChanged";

export const hostWorkspaceTargetSchema = object({
  id: uuid(),
  path: chatThreadWorkspacePathSchema,
  skillsHash: string().nullable(),
}).strict();
export type HostWorkspaceTarget = zInfer<typeof hostWorkspaceTargetSchema>;
