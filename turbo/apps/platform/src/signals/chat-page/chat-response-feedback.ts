import type {
  ChatResponseFeedbackRating,
  ChatResponseFeedbackReason,
  ChatResponseFeedbackRequest,
} from "@okouai/api-contracts/contracts/chat-response-feedback";
import { command, computed, state, type Computed } from "ccstate";
import { timeout } from "signal-timers";
import { captureChatResponseFeedback } from "../../lib/posthog.ts";
import { authenticatedIdentity$ } from "../auth.ts";
import {
  readResponseFeedback,
  writeResponseFeedback,
} from "../external/response-feedback-store.ts";
import { resetSignal } from "../utils.ts";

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
  const owner$ = computed(async (get) => {
    const { userId, orgId } = await get(authenticatedIdentity$);
    return { userId, orgId, threadId };
  });
  const savedFeedback$ = computed(async (get) => {
    return readResponseFeedback(await get(owner$));
  });
  // Mutation receipts take precedence over an older read without another request.
  const confirmed$ = state<
    ReadonlyMap<string, ChatResponseFeedbackRating | null>
  >(new Map());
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
      (await get(savedFeedback$)).map((item) => {
        return [item.runId, item.rating] as const;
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
      const owner = await get(owner$);
      signal.throwIfAborted();
      const rating = body?.rating ?? null;
      await writeResponseFeedback(owner, runId, rating, signal);
      signal.throwIfAborted();
      set(confirmed$, new Map(get(confirmed$)).set(runId, rating));
      captureChatResponseFeedback(owner.orgId, threadId, runId, body);
    },
  );
  return { feedback$, localFeedback$, write$ };
}

export function createChatResponseFeedbackSignals(
  threadId: string,
  newResponseRunIds$: Computed<ReadonlySet<string>>,
) {
  const { feedback$, localFeedback$, write$ } = createFeedbackStorage(threadId);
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
  const celebration$ = state<string | null>(null);
  const celebratingRunId$ = computed((get) => {
    return get(celebration$);
  });
  const resetCelebration$ = resetSignal();
  return {
    feedback$,
    localFeedback$,
    newResponseRunIds$,
    draft$: computed((get) => {
      return get(draft$);
    }),
    openRunId$,
    mutation$,
    celebratingRunId$,
    likeChoice$: computed((get) => {
      return get(change$)?.like;
    }),
    like$: command(
      ({ set }, runId: string, liked: boolean, signal: AbortSignal) => {
        signal.throwIfAborted();
        const celebrationSignal = set(resetCelebration$, signal);
        if (liked) {
          set(celebration$, runId);
          celebrationSignal.addEventListener(
            "abort",
            () => {
              set(celebration$, null);
            },
            { once: true },
          );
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
          write$,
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
