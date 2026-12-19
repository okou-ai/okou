import { chatThreadInstantContract } from "@okouai/api-contracts/client/chat-threads";
import type { UserMessageDocument } from "@okouai/api-contracts/contracts/chat-threads";
import { command } from "ccstate";
import { accept } from "../../lib/accept.ts";
import { nowDate } from "../../lib/time.ts";
import { apiClient$ } from "../api-client.ts";
import { detach, Reason } from "../utils.ts";
import { notifyThreadEventsChanged$ } from "./chat-event-change-registry.ts";
import {
  appendInstantPreview$,
  beginInstantPreview$,
} from "./optimistic-chat-events.ts";

async function* instantFrames(stream: ReadableStream<Uint8Array>) {
  const decoder = new TextDecoder();
  let pending = "";
  for await (const bytes of stream) {
    const text = decoder.decode(bytes, { stream: true });
    const lines = (pending + text).split("\n");
    pending = lines.pop()!;
    for (const line of lines) {
      const value: unknown = JSON.parse(line);
      if (typeof value !== "string") {
        return;
      }
      yield value;
    }
  }
}

const stream$ = command(
  async (
    { get, set },
    threadId: string,
    body: { inputId: string; text: string; firstMessage: boolean },
    signal: AbortSignal,
  ) => {
    const client = get(apiClient$)(chatThreadInstantContract);
    const response = await accept(
      client.preview({
        params: { id: threadId },
        body,
        extraHeaders: { Accept: "application/x-ndjson" },
        fetchOptions: { signal },
      }),
      [200, 400, 403, 404, 409, 429, 503],
      signal,
    );
    if (response.status !== 200) {
      return;
    }
    for await (const delta of instantFrames(response.body)) {
      signal.throwIfAborted();
      if (!set(appendInstantPreview$, threadId, body.inputId, delta)) {
        return;
      }
      await set(notifyThreadEventsChanged$, threadId, signal);
    }
  },
);

export const startInstantPreview$ = command(
  (
    { set },
    {
      threadId,
      inputId,
      message,
      firstMessage,
    }: {
      threadId: string;
      inputId: string;
      message: UserMessageDocument;
      firstMessage: boolean;
    },
    signal: AbortSignal,
  ) => {
    const parts = message.parts.filter((part) => {
      return part.type !== "model";
    });
    const first = parts[0];
    if (
      parts.length !== 1 ||
      first?.type !== "text" ||
      !first.text ||
      first.text.length > 4096
    ) {
      return;
    }
    if (set(beginInstantPreview$, threadId, inputId, nowDate().toISOString())) {
      // Keep the stream under the submission owner, independent of delivery.
      detach(
        set(
          stream$,
          threadId,
          { inputId, text: first.text, firstMessage },
          signal,
        ),
        Reason.Deferred,
        "stream submitted Instant status",
      );
    }
  },
);
