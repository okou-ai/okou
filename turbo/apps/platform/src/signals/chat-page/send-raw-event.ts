import { startInstantPreview$ } from "./instant-preview.ts";
import { notifyThreadEventsChanged$ } from "./chat-event-change-registry.ts";
import { chatThreadsContract } from "@okouai/api-contracts/client/chat-threads";
import type { ClientInferRequest } from "@okouai/api-contracts/client/types";
import type { ChatEventSendBody } from "@okouai/api-contracts/contracts/chat-threads";
import { command, type Command } from "ccstate";
import { accept } from "../../lib/accept.ts";
import type { SuggestionDirection } from "../../lib/posthog.ts";
import { apiClient$, type ApiClientFactory } from "../api-client.ts";
import { confirmThreadCreation$ } from "./chat-thread-creation.ts";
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
      instant,
      ...request
    }: UserMessageRequest & {
      clearDraft?: Promise<unknown>;
      instant?: "first" | "follow-up";
    },
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    const { body, direction, creation } = request;
    const client = get(apiClient$);
    if (instant && "userMessage" in body && body.userMessage) {
      set(
        startInstantPreview$,
        {
          threadId: body.threadId,
          inputId: body.clientEventId,
          message: body.userMessage,
          firstMessage: instant === "first",
        },
        signal,
      );
    }
    if (creation || clearDraft) {
      // Draft clearing belongs to the initial submission only. A retry must
      // never clear anything the user typed after the failure.
      const [created, cleared] = await Promise.allSettled([
        creation && createNewThreadRecord(client, creation.body, signal),
        clearDraft,
      ]);
      signal.throwIfAborted();
      if (created.status === "rejected") {
        set(markUserMessageFailed$, request);
        await set(notifyThreadEventsChanged$, body.threadId, signal);
        throw created.reason;
      }
      if (creation) {
        set(creation.confirm$, body.threadId);
        set(confirmThreadCreation$, body.threadId);
      }
      if (cleared.status === "rejected") {
        set(markUserMessageFailed$, { body, direction });
        await set(notifyThreadEventsChanged$, body.threadId, signal);
        throw cleared.reason;
      }
    }
    const [sent] = await Promise.allSettled([
      sendChatEvent(client, body, signal, direction),
    ]);
    signal.throwIfAborted();
    if (sent.status === "rejected") {
      set(markUserMessageFailed$, { body, direction });
      await set(notifyThreadEventsChanged$, body.threadId, signal);
      throw sent.reason;
    }
  },
);

export const retryUserMessage$ = command(
  async ({ set }, eventId: string, signal: AbortSignal) => {
    signal.throwIfAborted();
    const request = set(takeFailedUserMessage$, eventId);
    if (request) {
      await Promise.all([
        set(sendRawEvent$, request, signal),
        set(notifyThreadEventsChanged$, request.body.threadId, signal),
      ]);
    }
  },
);
