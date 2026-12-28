import { mcpElicitationPayloadSchema } from "../validators/mcp-elicitation";
import { object, string, uuid, enum as zEnum, type infer as Infer } from "zod";
import { authHeadersSchema, initContract } from "./base";
import { googleDriveReconnectSchema } from "./artifact-google-drive-sync";
import { apiErrorSchema } from "./errors";

const c = initContract();

export const driveApprovalSchema = object({
  requestId: uuid(),
  email: string(),
  toolName: zEnum(["search_files", "create_file", "download_file_content"]),
  payload: mcpElicitationPayloadSchema,
});
const driveOAuthReviewSchema = object({
  email: string(),
  action: zEnum(["connect", "reconnect", "confirm"]),
  connectionId: uuid().optional(),
});
export const driveAnswerSchema = object({
  requestId: uuid(),
  choice: string().min(1).max(64),
});
export type DriveUploadApproval = Infer<typeof driveApprovalSchema>;
export type DriveOAuthReview = Infer<typeof driveOAuthReviewSchema>;
export type DriveUploadAnswer = Infer<typeof driveAnswerSchema>;

export const artifactGoogleDriveContract = c.router({
  /**
   * Accepts a catalog artifact ID or a specific uploaded file ID. The Chat
   * supplies the Drive account independently of the artifact's source.
   */
  uploadFromChat: {
    method: "POST",
    path: "/api/artifacts/:artifactId/google-drive/chat-uploads",
    headers: authHeadersSchema,
    pathParams: object({ artifactId: uuid() }),
    body: object({
      chatThreadId: uuid(),
      connectionId: uuid().optional(),
      mode: zEnum(["original", "google"]),
      answer: driveAnswerSchema.optional(),
      authorizedConnectionId: uuid().optional(),
    }),
    responses: {
      200: object({
        id: string(),
        name: string(),
        webViewLink: string().nullable(),
        mimeType: string().optional(),
      }),
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema.extend({
        recovery: googleDriveReconnectSchema.optional(),
        approval: driveApprovalSchema.optional(),
        oauth: driveOAuthReviewSchema.optional(),
      }),
      404: apiErrorSchema,
      503: apiErrorSchema,
    },
    summary: "Upload an owned artifact to the current Drive account in a Chat",
  },
});
