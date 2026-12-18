import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { chatThreadInstantContract } from "@okouai/api-contracts/client/chat-threads";
import type { UserMessageInputDocument } from "@okouai/api-contracts/contracts/chat-threads";
import { command, computed, state, type State, type Computed } from "ccstate";
import { nowDate } from "../../lib/time.ts";
import {
  appendOptimisticSessionOutput$,
  createSessionOutputPreviewForThread,
  discardSessionOutput$,
} from "./optimistic-chat-events.ts";
import { notifyChatEventsChanged$ } from "./chat-event-change-registry.ts";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import type { DraftSignals } from "../okou-page/chat-draft.ts";
import { debounceCommand, resetSignal } from "../utils.ts";
import type { ChatEventSignals } from "./chat-event-signals.ts";

function plainText(document: UserMessageInputDocument | null | undefined) {
  const first = document?.parts[0];
  return first?.type === "text" && document?.parts.length === 1
    ? first.text.trim()
    : "";
}

interface Preview {
  readonly prompt: string;
  readonly inputId: string;
  readonly eventId: string;
  readonly submitted: boolean;
}

async function* instantFrames(stream: ReadableStream<Uint8Array>) {
  const decoder = new TextDecoder();
  let pending = "";
  for await (const bytes of stream) {
    const lines = (pending + decoder.decode(bytes, { stream: true })).split(
      "\n",
    );
    pending = lines.pop()!;
    for (const line of lines) {
      const value: unknown = JSON.parse(line);
      if (typeof value === "string") {
        yield value;
      } else if (
        value &&
        typeof value === "object" &&
        "eventId" in value &&
        typeof value.eventId === "string" &&
        "inputId" in value &&
        typeof value.inputId === "string"
      ) {
        yield { eventId: value.eventId, inputId: value.inputId };
      } else {
        return;
      }
    }
  }
}

export function createInstantPreview(
  events: ChatEventSignals,
  draft: DraftSignals,
) {
  const preview$ = state<Preview | null>(null);
  const reset$ = resetSignal();
  const eligible$ = computed((get) => {
    return (
      get(events.liveRunIds$).length === 0 &&
      !get(draft.attachments$).length &&
      !get(draft.voiceClipIds$).length
    );
  });
  const threadId = events.threadId;
  const output$ = createSessionOutputPreviewForThread(threadId);
  const discard$ = command(({ get, set }) => {
    const current = get(preview$);
    if (current && !current.submitted) {
      set(discardSessionOutput$, threadId, current.eventId);
    }
    set(preview$, null);
    set(reset$);
  });

  const stream$ = createInstantStream(events, draft, preview$, eligible$);
  const debounced$ = debounceCommand(stream$, 500);
  const changed$ = command(
    async ({ get, set }, plainChat: boolean, parent: AbortSignal) => {
      if (
        get(preview$)?.submitted &&
        get(output$)?.id === get(preview$)?.eventId
      ) {
        return;
      }
      set(discard$);
      const signal = set(reset$, parent);
      signal.addEventListener(
        "abort",
        () => {
          const current = get(preview$);
          if (current) {
            set(discardSessionOutput$, threadId, current.eventId);
          }
        },
        { once: true },
      );
      if (!plainChat || !get(eligible$)) {
        return;
      }
      const features = await get(featureSwitches$);
      signal.throwIfAborted();
      if (!features[FeatureSwitchKey.InstantMode]) {
        return;
      }
      const prompt = plainText(
        set(draft.readEditorDocument$)?.toMessageDocument({ attachments: [] }),
      );
      if (!prompt || prompt.length > 4096) {
        return;
      }
      await set(debounced$, prompt, signal);
    },
  );
  const submit$ = command(
    ({ get, set }, message: UserMessageInputDocument | null) => {
      const current = get(preview$);
      const output = get(output$);
      if (
        !current ||
        current.submitted ||
        current.eventId !== output?.id ||
        !output.content ||
        !get(eligible$) ||
        current.prompt !== plainText(message)
      ) {
        set(discard$);
        return;
      }
      set(preview$, { ...current, submitted: true });
      return { clientEventId: current.inputId, text: output.content };
    },
  );
  return { changed$, submit$ };
}
export type InstantPreviewSignals = ReturnType<typeof createInstantPreview>;

function createInstantStream(
  events: ChatEventSignals,
  draft: DraftSignals,
  preview$: State<Preview | null>,
  eligible$: Computed<boolean>,
) {
  const threadId = events.threadId;
  return command(async ({ get, set }, prompt: string, signal: AbortSignal) => {
    if (!get(eligible$) || get(draft.input$).trim() !== prompt) {
      return;
    }
    const client = get(apiClient$)(chatThreadInstantContract);
    const response = await accept(
      client.preview({
        params: { id: events.threadId },
        body: { text: prompt, streamEvents: true },
        extraHeaders: { Accept: "application/x-ndjson" },
        fetchOptions: { signal },
      }),
      [200, 404, 429, 503],
      signal,
    );
    if (response.status !== 200) {
      return;
    }
    const createdAt = nowDate().toISOString();
    let chunkIndex = 0;
    for await (const delta of instantFrames(response.body)) {
      signal.throwIfAborted();
      if (typeof delta !== "string") {
        if (get(preview$)) {
          return;
        }
        set(preview$, { prompt, ...delta, submitted: false });
        continue;
      }
      const current = get(preview$);
      if (
        !current ||
        (!current.submitted &&
          (!get(eligible$) || get(draft.input$).trim() !== prompt))
      ) {
        return;
      }
      if (
        !set(
          appendOptimisticSessionOutput$,
          {
            threadId,
            eventId: current.eventId,
            createdAt,
            chunkIndex,
            delta,
          },
          get(events.persistedIds$),
        )
      ) {
        return;
      }
      chunkIndex++;
      await set(notifyChatEventsChanged$, events.chatEvents$, signal);
    }
  });
}
