import type { UserMessageInputDocument } from "@okouai/api-contracts/contracts/chat-threads";
import { apiClient$ } from "../api-client.ts";
import { command, type Computed } from "ccstate";
import { textToMessageDocument } from "../okou-page/user-message-document-codec.ts";
import { sendChatEvent } from "./chat-event-api.ts";

export interface ChatActionCallbackIds {
  readonly clientEventId: string;
  readonly chatThreadSortEventId: string;
}

export type CardReceipt = "sent" | "rejected" | "revoked";
export type CardInputReceipts = Computed<ReadonlyMap<string, CardReceipt>>;

export const runChatActionCallback$ = command(
  async (
    { get },
    args: {
      readonly threadId: string;
      readonly callbackPrompt: string;
      readonly userMessage?: UserMessageInputDocument;
      readonly callbackIds?: ChatActionCallbackIds;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const userMessage =
      args.userMessage ?? textToMessageDocument(args.callbackPrompt);
    if (!userMessage) {
      throw new Error("Failed to serialize callback user message");
    }
    await sendChatEvent(
      get(apiClient$),
      {
        threadId: args.threadId,
        prompt: args.callbackPrompt,
        hasTextContent: true,
        userMessage,
        clientEventId: args.callbackIds?.clientEventId ?? crypto.randomUUID(),
        chatThreadSortEventId:
          args.callbackIds?.chatThreadSortEventId ?? crypto.randomUUID(),
      },
      signal,
    );
  },
);
