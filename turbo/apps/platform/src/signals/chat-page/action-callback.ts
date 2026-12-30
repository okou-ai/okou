import { chatInputStatusContract } from "@okouai/api-contracts/client/chat-input-status";
import type { UserMessageInputDocument } from "@okouai/api-contracts/contracts/chat-threads";
import { apiClient$, type ApiClientFactory } from "../api-client.ts";
import { command, computed, state, type Computed } from "ccstate";
import { accept } from "../../lib/accept.ts";
import { textToMessageDocument } from "../okou-page/user-message-document-codec.ts";
import { sendChatEvent } from "./chat-event-api.ts";
import { chatActionIdMatches } from "./chat-action-context.ts";

export interface ChatActionCallback {
  readonly callbackPrompt: string | null;
  readonly callbackIds?: ChatActionCallbackIds;
  readonly receipt?: ReturnType<typeof createCardReceipt>;
  readonly threadId: string | null;
}

export interface ChatActionCallbackIds {
  readonly clientEventId: string;
  readonly chatThreadSortEventId: string;
}

export type CardReceipt = "sent" | "rejected" | "revoked";
export type CardInputReceipts = Computed<ReadonlyMap<string, CardReceipt>>;

export const noCardReceipt$ = computed((): CardReceipt | null => {
  return null;
});

export async function readCardReceipt(
  client: ApiClientFactory,
  threadId: string,
  eventId: string,
  signal?: AbortSignal,
): Promise<CardReceipt | null> {
  const { body } = await accept(
    client(chatInputStatusContract).get({
      params: { threadId, eventId },
      fetchOptions: { signal },
    }),
    [200],
    signal,
  );
  signal?.throwIfAborted();
  if (
    !chatActionIdMatches(body.threadId, threadId) ||
    body.eventId !== eventId
  ) {
    throw new Error("Mismatched follow-up receipt");
  }
  if (body.status === "unavailable") {
    return null;
  }
  return body.status === "rejected" || body.status === "revoked"
    ? body.status
    : "sent";
}

export function createCardReceipt(
  threadId: string,
  eventId: string,
  receipts$?: CardInputReceipts,
) {
  const observed$ = state<CardReceipt | null>(null);
  const status$ = computed((get) => {
    const observed = get(observed$);
    // A queued input can later be rejected or revoked. Either source may
    // already know its replacement while the other still sees the queue.
    if (observed === "rejected" || observed === "revoked") {
      return observed;
    }
    return (receipts$ && get(receipts$).get(eventId)) ?? observed;
  });
  const check$ = command(async ({ get, set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    if (get(status$)) {
      return true;
    }
    const receipt = await readCardReceipt(
      get(apiClient$),
      threadId,
      eventId,
      signal,
    );
    signal.throwIfAborted();
    if (receipt === null) {
      return get(status$) !== null;
    }
    set(observed$, receipt);
    return true;
  });
  return {
    status$,
    check$,
  };
}

export const recordedCardCallback$ = command(
  async ({ set }, callback: ChatActionCallback, signal: AbortSignal) => {
    return callback.receipt
      ? await set(callback.receipt.check$, signal)
      : false;
  },
);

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
