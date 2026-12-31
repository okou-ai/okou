import { object, string, uuid, enum as zEnum } from "zod";
import { mcpElicitationPayloadSchema } from "./mcp-elicitation";

export const driveApprovalSchema = object({
  requestId: uuid(),
  email: string(),
  toolName: zEnum(["search_files", "create_file", "download_file_content"]),
  payload: mcpElicitationPayloadSchema,
});
export const driveOAuthReviewSchema = object({
  email: string(),
  action: zEnum(["connect", "reconnect", "confirm"]),
  connectionId: uuid().optional(),
});
export const driveAnswerSchema = object({
  requestId: uuid(),
  choice: string().min(1).max(64),
});
