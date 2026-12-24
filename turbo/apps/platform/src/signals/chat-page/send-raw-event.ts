import { chatThreadsContract } from "@okouai/api-contracts/client/chat-threads";
import type { ClientInferRequest } from "@okouai/api-contracts/client/types";
import type { ChatEventSendBody } from "@okouai/api-contracts/contracts/chat-threads";
import { command, type Command } from "ccstate";
import { accept } from "../../lib/accept.ts";
import type { SuggestionDirection } from "../../lib/posthog.ts";
import { apiClient$, type ApiClientFactory } from "../api-client.ts";
import { confirmThreadCreation$ } from "./chat-thread-creation.ts";
import { hasNewThreadTarget$ } from "./chat-thread-event-sourcing.ts";
import {
  inFlightChatThreadIds$,
  withFirstSubmission,
} from "./chat-thread-submission.ts";
import { sendChatEvent } from "./chat-event-api.ts";
import {
  markUserMessageFailed$,
  pendingThreadCreation$,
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
  readonly firstInput?: true;
}

export interface ThreadCreation {
  readonly body: ThreadBody;
  readonly confirm$: Command<void, [string]>;
  readonly realtime: boolean;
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

const requireFirstInputTarget$ = command(
  ({ set }, request: UserMessageRequest) => {
    if (
      request.firstInput &&
      !set(hasNewThreadTarget$, request.body.threadId)
    ) {
      set(markUserMessageFailed$, request);
      throw new DOMException("Chat removed before first input", "AbortError");
    }
  },
);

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
    const { body, direction } = request;
    const creation = request.firstInput
      ? set(pendingThreadCreation$, body.threadId)
      : undefined;
    const client = get(apiClient$);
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
        throw created.reason;
      }
      // A delayed 201 must not start draft sync or send after removal.
      set(requireFirstInputTarget$, request);
      if (creation) {
        set(confirmThreadCreation$, body.threadId, true);
      }
      if (cleared.status === "rejected") {
        set(markUserMessageFailed$, request);
        throw cleared.reason;
      }
    }
    const [sent] = await Promise.allSettled([
      sendChatEvent(client, body, signal, direction),
    ]);
    signal.throwIfAborted();
    if (sent.status === "rejected") {
      set(markUserMessageFailed$, request);
      throw sent.reason;
    }
  },
);

const retryFirstInput$ = withFirstSubmission(sendRawEvent$);

export const retryUserMessage$ = command(
  async ({ get, set }, eventId: string, signal: AbortSignal) => {
    signal.throwIfAborted();
    const request = set(
      takeFailedUserMessage$,
      eventId,
      get(inFlightChatThreadIds$),
    );
    if (request) {
      set(requireFirstInputTarget$, request);
      if (request.firstInput) {
        await set(retryFirstInput$, request, signal);
      } else {
        await set(sendRawEvent$, request, signal);
      }
    }
  },
);
