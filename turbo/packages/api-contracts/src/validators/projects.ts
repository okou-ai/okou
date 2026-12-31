import {
  array,
  boolean,
  number,
  preprocess,
  object,
  string,
  uuid,
  enum as zEnum,
  type infer as zInfer,
} from "zod";
import { readDeviceTarget } from "./device-id";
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
  deviceId: uuid().nullable().optional(),
  path: chatThreadWorkspacePathSchema.nullable().optional(),
});
export type Project = zInfer<typeof projectSchema>;
// Drop the read adapters once old App writers have drained and both R2
// archives and shared browser stores have migrated or expired.
export const projectEventSchema = preprocess(
  readDeviceTarget,
  object({
    id: uuid(),
    seqId: number().int().positive(),
    projectId: uuid(),
    kind: zEnum(["created", "renamed", "deleted", "sort_updated"]),
    name: string().nullable(),
    sortOrder: string().nullable().optional(),
    archived: boolean().nullable().optional(),
    lastArchivedAt: string().nullable().optional(),
    deviceId: uuid().nullable().optional(),
    path: string().nullable().optional(),
    createdAt: string(),
  }),
);
export type ProjectEvent = zInfer<typeof projectEventSchema>;
export const projectSnapshotArchiveSchema = object({
  projects: array(preprocess(readDeviceTarget, projectSchema)),
  latestEventId: uuid().nullable(),
  latestSeqId: number().int().nonnegative(),
});
export const projectEventQueryResultSchema = object({
  snapshot: projectSnapshotArchiveSchema.nullable(),
  events: array(projectEventSchema),
});
