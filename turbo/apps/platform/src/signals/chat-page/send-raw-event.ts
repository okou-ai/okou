import { chatThreadsContract } from "@okouai/api-contracts/client/chat-threads";
import type { ClientInferRequest } from "@okouai/api-contracts/client/types";
import type { ChatEventSendBody } from "@okouai/api-contracts/contracts/chat-threads";
import { command, type Command } from "ccstate";
import { accept } from "../../lib/accept.ts";
import type { SuggestionDirection } from "../../lib/posthog.ts";
import { apiClient$, type ApiClientFactory } from "../api-client.ts";
import {
  confirmThreadCreation$,
  startThreadCreation$,
  finishPinWait$,
} from "./chat-thread-creation.ts";
import { sendChatEvent } from "./chat-event-api.ts";
import {
  markUserMessageFailed$,
  takeFailedUserMessage$,
} from "./optimistic-chat-events.ts";

type ThreadBody = NonNullable<
  ClientInferRequest<typeof chatThreadsContract.create>
>["body"];

export interface UserMessageRequest {
  readonly body: ChatEventSendBody & {
    clientEventId: string;
    threadId: string;
    prompt: string;
  };
  readonly direction?: SuggestionDirection;
  readonly creation?: {
    readonly body: ThreadBody;
    readonly confirm$: Command<void, [string]>;
  };
}

export async function createNewThreadRecord(
  createClient: ApiClientFactory,
  body: ThreadBody,
  signal: AbortSignal,
) {
  await accept(
    createClient(chatThreadsContract).create({
      body,
      fetchOptions: { signal },
    }),
    [201],
    signal,
  );
  signal.throwIfAborted();
}

export const sendRawEvent$ = command(
  async (
    { get, set },
    {
      clearDraft,
      ...request
    }: UserMessageRequest & { clearDraft?: Promise<unknown> },
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    const { body, direction, creation } = request;
    const client = get(apiClient$);
    if (creation || clearDraft) {
      let persisted = false;
      if (creation) {
        set(startThreadCreation$, body.threadId);
      }
      using _pin = {
        [Symbol.dispose]() {
          if (creation) {
            set(finishPinWait$, body.threadId, persisted);
          }
        },
      };
      // Draft clearing belongs to the initial submission only. A retry must
      // never clear anything the user typed after the failure.
      const [created, cleared] = await Promise.allSettled([
        creation && createNewThreadRecord(client, creation.body, signal),
        clearDraft,
      ]);
      signal.throwIfAborted();
      if (created.status === "rejected") {
        set(markUserMessageFailed$, request);
        throw created.reason;
      }
      if (creation) {
        persisted = true;
        set(creation.confirm$, body.threadId);
        set(confirmThreadCreation$, body.threadId);
      }
      if (cleared.status === "rejected") {
        set(markUserMessageFailed$, { body, direction });
        throw cleared.reason;
      }
    }
    // Until the POST acknowledges this id the local event owns the only
    // replayable copy. Reconciliation may have retired it before we return.
    let retry: UserMessageRequest | undefined = { body, direction };
    using _submission = {
      [Symbol.dispose]() {
        if (retry && !signal.aborted) {
          set(markUserMessageFailed$, retry);
        }
      },
    };
    await sendChatEvent(client, body, signal, direction);
    signal.throwIfAborted();
    retry = undefined;
  },
);

export const retryUserMessage$ = command(
  async ({ set }, eventId: string, signal: AbortSignal) => {
    signal.throwIfAborted();
    const request = set(takeFailedUserMessage$, eventId);
    if (request) {
      await set(sendRawEvent$, request, signal);
    }
  },
);
