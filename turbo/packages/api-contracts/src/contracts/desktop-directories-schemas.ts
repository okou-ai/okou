import { array, boolean, object, string, type infer as zInfer } from "zod";

export const desktopDirectoryEntrySchema = object({
  name: string().min(1),
  path: string().min(1),
});

export const workspaceDirectoryListingSchema = object({
  path: string().min(1),
  parentPath: string().min(1).nullable(),
  homePath: string().min(1),
  directories: array(desktopDirectoryEntrySchema),
  truncated: boolean(),
});

export type WorkspaceDirectoryEntry = zInfer<
  typeof desktopDirectoryEntrySchema
>;
export type WorkspaceDirectoryListing = zInfer<
  typeof workspaceDirectoryListingSchema
>;
