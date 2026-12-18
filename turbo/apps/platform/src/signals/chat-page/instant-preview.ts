import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { chatThreadInstantContract } from "@okouai/api-contracts/client/chat-threads";
import type { UserMessageInputDocument } from "@okouai/api-contracts/contracts/chat-threads";
import { command, computed, state } from "ccstate";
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
  readonly text: string;
  readonly clientEventId?: string;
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
  const visible$ = computed((get) => {
    const preview = get(preview$);
    if (!preview?.text) {
      return null;
    }
    if (!preview.clientEventId) {
      return get(eligible$) && get(draft.input$).trim() === preview.prompt
        ? preview
        : null;
    }
    // Only bridge the optimistic send. The first real reply or a terminal
    // event replaces the preview, including on rejection and cancellation.
    const last = get(events.chatEvents$).at(-1);
    return last?.eventType === "input.prompt" &&
      (last.id === preview.clientEventId ||
        last.revokesEventId === preview.clientEventId)
      ? preview
      : null;
  });

  const stream$ = command(
    async ({ get, set }, prompt: string, signal: AbortSignal) => {
      if (!get(eligible$) || get(draft.input$).trim() !== prompt) {
        return;
      }
      const client = get(apiClient$)(chatThreadInstantContract);
      const response = await accept(
        client.preview({
          params: { id: events.threadId },
          body: { text: prompt },
          extraHeaders: { Accept: "application/x-ndjson" },
          fetchOptions: { signal },
        }),
        [200, 404, 429, 503],
        signal,
      );
      if (response.status !== 200) {
        return;
      }
      const decoder = new TextDecoder();
      let pending = "";
      for await (const bytes of response.body) {
        signal.throwIfAborted();
        const lines = (pending + decoder.decode(bytes, { stream: true })).split(
          "\n",
        );
        pending = lines.pop()!;
        for (const line of lines) {
          const delta: unknown = JSON.parse(line);
          if (typeof delta !== "string") {
            return;
          }
          const current = get(preview$);
          if (!current || (current.clientEventId && !get(visible$))) {
            return;
          }
          set(preview$, { ...current, text: current.text + delta });
        }
      }
    },
  );
  const debounced$ = debounceCommand(stream$, 500);
  const changed$ = command(
    async ({ get, set }, plainChat: boolean, parent: AbortSignal) => {
      const signal = set(reset$, parent);
      set(preview$, null);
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
      set(preview$, { prompt, text: "" });
      await set(debounced$, prompt, signal);
    },
  );
  const submit$ = command(
    ({ get, set }, message: UserMessageInputDocument | null) => {
      const current = get(visible$);
      if (
        !current ||
        current.clientEventId ||
        current.prompt !== plainText(message)
      ) {
        set(reset$);
        set(preview$, null);
        return;
      }
      const clientEventId = crypto.randomUUID();
      set(preview$, { ...current, clientEventId });
      return { clientEventId, text: current.text };
    },
  );
  return { visible$, changed$, submit$ };
}
export type InstantPreviewSignals = ReturnType<typeof createInstantPreview>;
