export interface FeishuRunFile {
  readonly fileId: string;
  readonly messageId: string;
  readonly fileKey: string;
  readonly type: "file" | "image";
}

export interface FeishuDeliveryTarget {
  readonly installationId: string;
  readonly connectionId: string;
  readonly chatId: string;
  readonly messageId: string;
  readonly threadId: string;
  readonly replyInThread: boolean;
  readonly reactionId?: string;
  readonly files?: readonly FeishuRunFile[];
}
