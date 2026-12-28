import {
  discriminatedUnion,
  object,
  literal,
  uuid,
  string,
  boolean,
  type infer as Infer,
} from "zod";

export const chatThreadArtifactGoogleDriveRecoverySchema = discriminatedUnion(
  "action",
  [
    object({
      action: literal("connect"),
      connectorSlug: literal("google-workspace-drive-mcp").optional(),
    }),
    object({
      action: literal("reconnect"),
      connectorSlug: literal("google-workspace-drive-mcp").optional(),
      connectionId: uuid(),
    }),
    object({ action: literal("unavailable") }),
  ],
);

export const chatThreadArtifactGoogleDriveSyncSchema = discriminatedUnion(
  "status",
  [
    object({
      status: literal("synced"),
      id: string(),
      name: string(),
      webViewLink: string().nullable(),
      mimeType: string().optional(),
      originalUploaded: boolean().optional(),
    }),
    object({
      status: literal("not_synced"),
    }),
    object({
      status: literal("disconnected"),
      recovery: chatThreadArtifactGoogleDriveRecoverySchema,
    }),
    object({
      status: literal("unknown"),
    }),
  ],
);

export type ChatThreadArtifactGoogleDriveSync = Infer<
  typeof chatThreadArtifactGoogleDriveSyncSchema
>;
export type ChatThreadArtifactGoogleDriveRecovery = Infer<
  typeof chatThreadArtifactGoogleDriveRecoverySchema
>;
