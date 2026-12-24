import { chatResponseFeedbackContract } from "@okouai/api-contracts/client/chat-response-feedback";
import type {
  ChatResponseFeedback,
  ChatResponseFeedbackReason,
  ChatResponseFeedbackRequest,
} from "@okouai/api-contracts/contracts/chat-response-feedback";
import { command, computed, state, type Computed } from "ccstate";
import { timeout } from "signal-timers";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { pageVersion$ } from "../page-signal.ts";
import { resetSignal, throttleCommand } from "../utils.ts";

interface FeedbackDraft {
  readonly runId: string;
  readonly reasons: readonly ChatResponseFeedbackReason[];
  readonly comment: string;
}

interface FeedbackMutation {
  readonly request: Promise<void>;
  readonly like?: { readonly runId: string; readonly liked: boolean };
}

function createFeedbackStorage(threadId: string) {
  const serverFeedback$ = computed(async (get) => {
    const client = get(apiClient$)(chatResponseFeedbackContract);
    const result = await accept(client.list({ params: { threadId } }), [200]);
    return result.body.feedback;
  });
  // Mutation receipts take precedence over an older read without another request.
  const confirmed$ = state<ReadonlyMap<string, ChatResponseFeedback | null>>(
    new Map(),
  );
  const localFeedback$ = computed((get) => {
    return new Map(
      [...get(confirmed$)].flatMap(([runId, item]) => {
        return item === null ? [] : [[runId, item] as const];
      }),
    );
  });
  const feedback$ = computed(async (get) => {
    const confirmed = get(confirmed$);
    const feedback = new Map(
      (await get(serverFeedback$)).map((item) => {
        return [item.runId, item] as const;
      }),
    );
    for (const [runId, item] of confirmed) {
      if (item === null) {
        feedback.delete(runId);
      } else {
        feedback.set(runId, item);
      }
    }
    return feedback;
  });

  const write$ = command(
    async (
      { get, set },
      runId: string,
      body: ChatResponseFeedbackRequest | null,
      signal: AbortSignal,
    ) => {
      const client = get(apiClient$)(chatResponseFeedbackContract);
      let feedback: ChatResponseFeedback | null = null;
      if (body) {
        const result = await accept(
          client.upsert({
            params: { threadId, runId },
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
            params: { threadId, runId },
            fetchOptions: { signal },
          }),
          [204],
          signal,
        );
      }
      set(confirmed$, new Map(get(confirmed$)).set(runId, feedback));
    },
  );
  // A second tap can undo a like before the first write finishes. Serialize
  // writes per reply and keep only the latest choice behind the active write.
  const writeLike$ = throttleCommand(write$, 0, (runId) => {
    return runId;
  });
  return { feedback$, localFeedback$, write$, writeLike$ };
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.draft$
export function createChatResponseFeedbackSignals(
  threadId: string,
  newResponseRunIds$: Computed<ReadonlySet<string>>,
) {
  const { feedback$, localFeedback$, write$, writeLike$ } =
    createFeedbackStorage(threadId);
  const change$ = state<FeedbackMutation | undefined>(undefined);
  const mutation$ = computed((get) => {
    return get(change$)?.request;
  });
  const trackMutation$ = command(
    async ({ get, set }, change: FeedbackMutation, signal: AbortSignal) => {
      set(change$, change);
      await change.request;
      signal.throwIfAborted();
      // An earlier receipt must not clear a newer optimistic choice.
      if (get(change$) === change) {
        set(change$, undefined);
      }
    },
  );
  const draft$ = state<FeedbackDraft | null>(null);
  const openRunId$ = computed((get) => {
    return get(draft$)?.runId ?? null;
  });
  const celebration$ = state<{
    readonly runId: string;
    readonly pageVersion: number;
  } | null>(null);
  const celebratingRunId$ = computed((get) => {
    const celebration = get(celebration$);
    return celebration?.pageVersion === get(pageVersion$)
      ? celebration.runId
      : null;
  });
  const resetCelebration$ = resetSignal();
  return {
    feedback$,
    localFeedback$,
    newResponseRunIds$,
    draft$,
    openRunId$,
    mutation$,
    celebratingRunId$,
    likeChoice$: computed((get) => {
      return get(change$)?.like;
    }),
    like$: command(
      ({ get, set }, runId: string, liked: boolean, signal: AbortSignal) => {
        signal.throwIfAborted();
        const celebrationSignal = set(resetCelebration$, signal);
        if (liked) {
          set(celebration$, { runId, pageVersion: get(pageVersion$) });
          timeout(
            () => {
              set(celebration$, null);
            },
            520,
            { signal: celebrationSignal },
          );
        } else {
          set(celebration$, null);
        }
        const request = set(
          writeLike$,
          runId,
          liked ? { rating: "up", reasons: [], comment: "" } : null,
          signal,
        );
        return set(trackMutation$, { request, like: { runId, liked } }, signal);
      },
    ),
    open$: command(({ set }, runId: string) => {
      set(change$, undefined);
      set(draft$, { runId, reasons: [], comment: "" });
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
      const request = set(
        write$,
        draft.runId,
        { rating: "down", reasons: [...draft.reasons], comment: draft.comment },
        signal,
      );
      await set(trackMutation$, { request }, signal);
      if (get(draft$)?.runId === draft.runId) {
        set(draft$, null);
      }
    }),
    remove$: command(({ set }, runId: string, signal: AbortSignal) => {
      const request = set(write$, runId, null, signal);
      return set(trackMutation$, { request }, signal);
    }),
  };
}

export type ChatResponseFeedbackSignals = ReturnType<
  typeof createChatResponseFeedbackSignals
>;
