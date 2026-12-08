import {
  array,
  boolean,
  enum as zEnum,
  object,
  string,
  type infer as zInfer,
} from "zod";

const feishuRunFileSchema = object({
  fileId: string().min(1),
  messageId: string().min(1),
  fileKey: string().min(1),
  type: zEnum(["file", "image"]),
});

export const feishuDeliveryTargetSchema = object({
  installationId: string(),
  connectionId: string(),
  chatId: string(),
  messageId: string(),
  threadId: string(),
  replyInThread: boolean(),
  reactionId: string().optional(),
  files: array(feishuRunFileSchema).optional(),
});

export type FeishuDeliveryTarget = zInfer<typeof feishuDeliveryTargetSchema>;

export const feishuChatCallbackPayloadSchema =
  feishuDeliveryTargetSchema.extend({
    chatEventId: string(),
  });
