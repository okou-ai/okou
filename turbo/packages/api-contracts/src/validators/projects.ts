import {
  array,
  boolean,
  number,
  object,
  string,
  uuid,
  enum as zEnum,
  type infer as zInfer,
} from "zod";
import { chatThreadWorkspacePathSchema } from "./chat-threads";
export const projectSchema = object({
  id: uuid(),
  name: string().trim().min(1).max(120),
  createdAt: string(),
  updatedAt: string(),
  // Older snapshots and draining API writers may not have assigned a rank yet.
  sortOrder: string().nullable().optional(),
  archived: boolean().nullable().optional(),
  lastArchivedAt: string().nullable().optional(),
  // Immutable local Desktop host + folder binding set only at creation.
  connectionId: uuid().nullable().optional(),
  path: chatThreadWorkspacePathSchema.nullable().optional(),
});
export type Project = zInfer<typeof projectSchema>;
export const projectEventSchema = object({
  id: uuid(),
  seqId: number().int().positive(),
  projectId: uuid(),
  kind: zEnum(["created", "renamed", "deleted", "sort_updated"]),
  name: string().nullable(),
  sortOrder: string().nullable().optional(),
  archived: boolean().nullable().optional(),
  lastArchivedAt: string().nullable().optional(),
  connectionId: uuid().nullable().optional(),
  path: string().nullable().optional(),
  createdAt: string(),
});
export type ProjectEvent = zInfer<typeof projectEventSchema>;
export const projectSnapshotArchiveSchema = object({
  projects: array(projectSchema),
  latestEventId: uuid().nullable(),
  latestSeqId: number().int().nonnegative(),
});
export const projectEventQueryResultSchema = object({
  snapshot: projectSnapshotArchiveSchema.nullable(),
  events: array(projectEventSchema),
});
