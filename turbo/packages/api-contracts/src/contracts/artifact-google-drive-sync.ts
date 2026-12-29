import {
  discriminatedUnion,
  object,
  literal,
  uuid,
  string,
  boolean,
  type infer as Infer,
} from "zod";

// Absent for the original Drive connection and on responses from older APIs.
const workspaceDriveSlug = literal("google-workspace-drive-mcp").optional();

export const googleDriveReconnectSchema = object({
  action: literal("reconnect"),
  connectionId: uuid(),
  connectorSlug: workspaceDriveSlug,
});

export const chatThreadArtifactGoogleDriveRecoverySchema = discriminatedUnion(
  "action",
  [
    object({
      action: literal("connect"),
      connectorSlug: workspaceDriveSlug,
    }),
    googleDriveReconnectSchema,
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
      // Only needed when webViewLink belongs to a separate Workspace copy.
      originalWebViewLink: string().nullable().optional(),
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
