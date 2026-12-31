import type { FeedbackInput } from "../okou-page/chat-feedback.ts";
import type { ChatRunSource } from "./chat-event-signals.ts";

export type ChatForwardSelection = (
  FeedbackInput | { readonly forkEventId: string }
) & {
  readonly threadId: string;
  readonly runId: string;
};

export type ChatForwardContext = ChatRunSource & ChatForwardSelection;
