import { chatResponseFeedbackContract } from "@okouai/api-contracts/client/chat-response-feedback";
import type {
  ChatResponseFeedback,
  ChatResponseFeedbackReason,
  ChatResponseFeedbackRequest,
} from "@okouai/api-contracts/contracts/chat-response-feedback";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { command, computed, state } from "ccstate";
import { timeout } from "signal-timers";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { resetSignal } from "../utils.ts";

interface FeedbackDraft {
  readonly eventId: string;
  readonly reasons: readonly ChatResponseFeedbackReason[];
  readonly comment: string;
}

function createFeedbackStorage(threadId: string) {
  const serverFeedback$ = computed(async (get) => {
    const switches = await get(featureSwitches$);
    if (!switches[FeatureSwitchKey.ChatResponseFeedback]) {
      return [];
    }
    const client = get(apiClient$)(chatResponseFeedbackContract);
    const result = await accept(client.list({ params: { threadId } }), [200]);
    return result.body.feedback;
  });
  // Mutation receipts take precedence over an older read without another request.
  const confirmed$ = state<ReadonlyMap<string, ChatResponseFeedback | null>>(
    new Map(),
  );
  const feedback$ = computed(async (get) => {
    const confirmed = get(confirmed$);
    const feedback = new Map(
      (await get(serverFeedback$)).map((item) => {
        return [item.eventId, item] as const;
      }),
    );
    for (const [eventId, item] of confirmed) {
      if (item === null) {
        feedback.delete(eventId);
      } else {
        feedback.set(eventId, item);
      }
    }
    return feedback;
  });
  const mutation$ = state<Promise<void> | undefined>(undefined);

  const write$ = command(
    async (
      { get, set },
      eventId: string,
      body: ChatResponseFeedbackRequest | null,
      signal: AbortSignal,
    ) => {
      const client = get(apiClient$)(chatResponseFeedbackContract);
      let feedback: ChatResponseFeedback | null = null;
      if (body) {
        const result = await accept(
          client.upsert({
            params: { threadId, eventId },
            body,
            fetchOptions: { signal },
          }),
          [200],
          signal,
          { showErrorToast: body.rating !== "down" },
        );
        feedback = result.body;
      } else {
        await accept(
          client.remove({
            params: { threadId, eventId },
            fetchOptions: { signal },
          }),
          [204],
          signal,
        );
      }
      set(confirmed$, new Map(get(confirmed$)).set(eventId, feedback));
    },
  );
  const save$ = command(
    (
      { set },
      eventId: string,
      body: ChatResponseFeedbackRequest | null,
      signal: AbortSignal,
    ) => {
      const mutation = set(write$, eventId, body, signal);
      set(mutation$, mutation);
      return mutation;
    },
  );

  return { feedback$, mutation$, save$ };
}

export function createChatResponseFeedbackSignals(threadId: string) {
  const { feedback$, mutation$, save$ } = createFeedbackStorage(threadId);
  const draft$ = state<FeedbackDraft | null>(null);
  const openEventId$ = computed((get) => {
    return get(draft$)?.eventId ?? null;
  });
  const celebratingEventId$ = state<string | null>(null);
  const resetCelebration$ = resetSignal();
  return {
    feedback$,
    draft$,
    openEventId$,
    mutation$,
    celebratingEventId$,
    like$: command(
      async ({ get, set }, eventId: string, signal: AbortSignal) => {
        const feedback = await get(feedback$);
        signal.throwIfAborted();
        const remove = feedback.get(eventId)?.rating === "up";
        const celebrationSignal = set(resetCelebration$, signal);
        set(celebratingEventId$, null);
        await set(
          save$,
          eventId,
          remove ? null : { rating: "up", reasons: [], comment: "" },
          signal,
        );
        if (!remove) {
          set(celebratingEventId$, eventId);
          timeout(
            () => {
              set(celebratingEventId$, null);
            },
            1100,
            { signal: celebrationSignal },
          );
        }
      },
    ),
    open$: command(({ set }, eventId: string) => {
      set(mutation$, undefined);
      set(draft$, { eventId, reasons: [], comment: "" });
    }),
    close$: command(({ set }) => {
      set(draft$, null);
    }),
    toggleReason$: command(
      ({ get, set }, reason: ChatResponseFeedbackReason) => {
        const draft = get(draft$);
        if (draft) {
          set(draft$, {
            ...draft,
            reasons: draft.reasons.includes(reason)
              ? draft.reasons.filter((item) => {
                  return item !== reason;
                })
              : [...draft.reasons, reason],
          });
        }
      },
    ),
    changeComment$: command(({ get, set }, comment: string) => {
      const draft = get(draft$);
      if (draft) {
        set(draft$, { ...draft, comment });
      }
    }),
    submit$: command(async ({ get, set }, signal: AbortSignal) => {
      const draft = get(draft$);
      if (!draft) {
        return;
      }
      await set(
        save$,
        draft.eventId,
        { rating: "down", reasons: [...draft.reasons], comment: draft.comment },
        signal,
      );
      if (get(draft$)?.eventId === draft.eventId) {
        set(draft$, null);
      }
    }),
    remove$: command(({ set }, eventId: string, signal: AbortSignal) => {
      return set(save$, eventId, null, signal);
    }),
  };
}

export type ChatResponseFeedbackSignals = ReturnType<
  typeof createChatResponseFeedbackSignals
>;
