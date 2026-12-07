import {
  array,
  boolean,
  object,
  string,
  enum as zEnum,
  type infer as zInfer,
} from "zod";

export const desktopDirectoryKindSchema = zEnum(["directories.list"]);

export const desktopDirectoryEntrySchema = object({
  name: string().min(1),
  path: string().min(1),
});

/** Fields sent through the Computer Use queue by directory-listing Desktop builds. */
export const desktopDirectoryPayloadSchema = object({
  path: string().trim().min(1).max(4096).optional(),
});

export const desktopDirectoryResultSchema = object({
  path: string().min(1).optional(),
  parentPath: string().min(1).nullable().optional(),
  homePath: string().min(1).optional(),
  directories: array(desktopDirectoryEntrySchema).optional(),
  truncated: boolean().optional(),
});

export const workspaceDirectoryListingSchema = object({
  path: string().min(1),
  parentPath: string().min(1).nullable(),
  homePath: string().min(1),
  directories: array(desktopDirectoryEntrySchema),
  truncated: boolean(),
});

export type DesktopDirectoryKind = zInfer<typeof desktopDirectoryKindSchema>;
export type WorkspaceDirectoryEntry = zInfer<
  typeof desktopDirectoryEntrySchema
>;
export type WorkspaceDirectoryListing = zInfer<
  typeof workspaceDirectoryListingSchema
>;
