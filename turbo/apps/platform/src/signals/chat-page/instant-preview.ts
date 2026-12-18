import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { chatThreadInstantContract } from "@okouai/api-contracts/client/chat-threads";
import type { UserMessageInputDocument } from "@okouai/api-contracts/contracts/chat-threads";
import { command, computed, state, type State, type Command } from "ccstate";
import { trimUserMessageForSend } from "../okou-page/user-message-document-codec.ts";
import { now, nowDate } from "../../lib/time.ts";
import {
  appendOptimisticSessionOutput$,
  userMessageDelivery$,
  discardSessionOutput$,
} from "./optimistic-chat-events.ts";
import { notifyChatEventsChanged$ } from "./chat-event-change-registry.ts";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import type { DraftSignals } from "../okou-page/chat-draft.ts";
import { debounceCommand, resetSignal, detach, Reason } from "../utils.ts";
import type { ChatEventSignals } from "./chat-event-signals.ts";

// Compare the entire normalized outgoing document, including annotations.
// A cache entry belongs to one composer and is consumed by a single send.
function candidate(document: UserMessageInputDocument | null | undefined) {
  const message = document && trimUserMessageForSend(document);
  const first = message?.parts[0];
  if (
    !message ||
    message.parts.length !== 1 ||
    first?.type !== "text" ||
    !first.text ||
    first.text.length > 4096
  ) {
    return;
  }
  return { key: JSON.stringify(message), prompt: first.text };
}

interface Preview {
  readonly key: string;
  readonly prompt: string;
  readonly inputId: string;
  readonly eventId?: string;
  readonly signal: AbortSignal;
  readonly startedAt: number;
  readonly phase: "scheduled" | "streaming" | "complete";
  readonly text: string;
  readonly submittedAt?: string;
  readonly chunks: number;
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

type PreviewState = State<Preview | null>;
type Publish = Command<Promise<boolean>, [Preview, string, AbortSignal]>;

function createPublish(
  events: ChatEventSignals,
  preview$: PreviewState,
): Publish {
  return command(
    async (
      { get, set },
      entry: Preview,
      delta: string,
      signal: AbortSignal,
    ) => {
      signal.throwIfAborted();
      if (!entry.eventId || !entry.submittedAt || !delta) {
        return false;
      }
      // A slow first fragment must never resurrect a failed, superseded or
      // completed turn, even if the normal output has already been persisted.
      if (entry.chunks === 0) {
        const last = get(events.chatEvents$).at(-1);
        if (
          last?.eventType !== "input.prompt" ||
          (last.id !== entry.inputId &&
            last.revokesEventId !== entry.inputId) ||
          get(userMessageDelivery$).get(entry.inputId) === "failed"
        ) {
          return false;
        }
      }
      if (
        !set(
          appendOptimisticSessionOutput$,
          {
            threadId: events.threadId,
            eventId: entry.eventId,
            createdAt: entry.submittedAt,
            chunkIndex: entry.chunks,
            delta,
          },
          get(events.persistedIds$),
        )
      ) {
        return false;
      }
      set(preview$, { ...entry, chunks: entry.chunks + 1 });
      await set(notifyChatEventsChanged$, events.chatEvents$, signal);
      return true;
    },
  );
}

function createInstantStream(
  events: ChatEventSignals,
  preview$: PreviewState,
  publish$: Publish,
) {
  const read$ = command(
    async ({ get, set }, entry: Preview, signal: AbortSignal) => {
      const { inputId } = entry;

      const client = get(apiClient$)(chatThreadInstantContract);
      const response = await accept(
        client.preview({
          params: { id: events.threadId },
          body: { text: entry.prompt, streamEvents: true, inputId },
          extraHeaders: { Accept: "application/x-ndjson" },
          fetchOptions: { signal },
        }),
        [200, 404, 409, 429, 503],
        signal,
      );
      if (response.status !== 200) {
        return;
      }
      for await (const frame of instantFrames(response.body)) {
        signal.throwIfAborted();
        const current = get(preview$);
        if (current?.inputId !== inputId) {
          return;
        }
        if (typeof frame !== "string") {
          if (current.eventId || frame.inputId !== inputId) {
            return;
          }
          set(preview$, { ...current, eventId: frame.eventId });
        } else if (current.eventId && frame) {
          if (!current.submittedAt) {
            set(preview$, { ...current, text: current.text + frame });
          } else if (!(await set(publish$, current, frame, signal))) {
            return;
          }
        }
      }
      const current = get(preview$);
      if (
        current?.inputId === inputId &&
        !current.submittedAt &&
        current.text
      ) {
        set(preview$, { ...current, phase: "complete" });
      }
    },
  );
  return command(async ({ get, set }, inputId: string, signal: AbortSignal) => {
    signal.throwIfAborted();
    const entry = get(preview$);
    if (entry?.inputId !== inputId || entry.phase !== "scheduled") {
      return;
    }
    set(preview$, { ...entry, phase: "streaming" });
    await set(read$, entry, signal).finally(() => {
      const latest = get(preview$);
      if (latest?.inputId === inputId && latest.phase !== "complete") {
        set(preview$, null);
      }
    });
  });
}

function createPrepare(events: ChatEventSignals, preview$: PreviewState) {
  return command(
    (
      { get, set },
      doc: NonNullable<ReturnType<typeof candidate>>,
      signal: AbortSignal,
    ) => {
      const entry: Preview = {
        ...doc,
        inputId: crypto.randomUUID(),
        signal,
        phase: "scheduled",
        startedAt: now(),
        chunks: 0,
        text: "",
      };
      set(preview$, entry);
      signal.addEventListener(
        "abort",
        () => {
          const current = get(preview$);
          if (current?.inputId === entry.inputId) {
            if (current.eventId && current.submittedAt) {
              set(discardSessionOutput$, events.threadId, current.eventId);
            }
            set(preview$, null);
          }
        },
        { once: true },
      );
      return entry;
    },
  );
}

export function createInstantPreview(
  events: ChatEventSignals,
  draft: DraftSignals,
) {
  const preview$ = state<Preview | null>(null);
  const reset$ = resetSignal();
  const eligible$ = computed((get) => {
    return (
      !get(events.liveRunIds$).length &&
      !get(draft.attachments$).length &&
      !get(draft.voiceClipIds$).length
    );
  });
  const publish$ = createPublish(events, preview$);
  const stream$ = createInstantStream(events, preview$, publish$);
  const debounced$ = debounceCommand(stream$, 500);
  const prepare$ = createPrepare(events, preview$);
  const changed$ = command(
    async ({ get, set }, plainChat: boolean, parent: AbortSignal) => {
      if (get(preview$)?.submittedAt) {
        return;
      }
      const doc =
        plainChat && get(eligible$)
          ? candidate(
              set(draft.readEditorDocument$)?.toMessageDocument({
                attachments: [],
              }),
            )
          : undefined;
      if (!doc) {
        set(reset$);
        return;
      }
      if (get(preview$)?.key === doc.key) {
        return;
      }
      const signal = set(reset$, parent);
      const features = await get(featureSwitches$);
      signal.throwIfAborted();
      if (
        !features[FeatureSwitchKey.InstantMode] ||
        !get(eligible$) ||
        get(draft.input$).trim() !== doc.prompt
      ) {
        return;
      }
      const entry = set(prepare$, doc, signal);
      await set(debounced$, entry.inputId, entry.signal);
    },
  );
  const submit$ = command(
    (
      { get, set },
      message: UserMessageInputDocument | null,
      owner: AbortSignal,
    ) => {
      const current = get(preview$);
      if (!current || current.submittedAt) {
        return;
      }
      const doc = candidate(message);
      if (!doc || !get(eligible$)) {
        set(reset$);
        return;
      }
      const entry =
        current.key === doc.key && now() - current.startedAt < 14 * 60_000
          ? current
          : set(prepare$, doc, set(reset$, owner));
      // A send during debounce starts the request now. The scheduled call
      // sees the streaming phase and cannot start a second request.
      if (entry.phase === "scheduled") {
        detach(
          set(stream$, entry.inputId, entry.signal),
          Reason.Deferred,
          "stream submitted Instant reply",
        );
      }
      return { clientEventId: entry.inputId, text: entry.text };
    },
  );
  const sent$ = command(
    async ({ get, set }, inputId: string, signal: AbortSignal) => {
      const current = get(preview$);
      if (current?.inputId !== inputId) {
        return;
      }
      const sent = { ...current, submittedAt: nowDate().toISOString() };
      set(preview$, sent);
      if (sent.text) {
        await set(publish$, sent, sent.text, signal);
      }
      if (sent.phase === "complete" && get(preview$)?.inputId === inputId) {
        set(preview$, null);
      }
    },
  );
  return { changed$, submit$, sent$ };
}
export type InstantPreviewSignals = ReturnType<typeof createInstantPreview>;
