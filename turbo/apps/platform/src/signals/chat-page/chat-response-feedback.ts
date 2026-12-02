import { chatResponseFeedbackContract } from "@okouai/api-contracts/client/chat-response-feedback";
import type {
  ChatResponseFeedback,
  ChatResponseFeedbackReason,
  ChatResponseFeedbackRequest,
} from "@okouai/api-contracts/contracts/chat-response-feedback";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { command, computed, state, type Computed } from "ccstate";
import { timeout } from "signal-timers";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { pageVersion$ } from "../page-signal.ts";
import { resetSignal } from "../utils.ts";
import type { ChatRunUsageSignals } from "./chat-run-usage.ts";

interface FeedbackDraft {
  readonly runId: string;
  readonly reasons: readonly ChatResponseFeedbackReason[];
  readonly comment: string;
}

function createFeedbackStorage(
  threadId: string,
  hasVisibleRunUsage$: Computed<boolean>,
) {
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
    if (!get(hasVisibleRunUsage$)) {
      return undefined;
    }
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
  const mutation$ = state<Promise<void> | undefined>(undefined);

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
  const save$ = command(
    (
      { set },
      runId: string,
      body: ChatResponseFeedbackRequest | null,
      signal: AbortSignal,
    ) => {
      const mutation = set(write$, runId, body, signal);
      set(mutation$, mutation);
      return mutation;
    },
  );

  return { feedback$, mutation$, save$ };
}

export function createChatResponseFeedbackSignals(
  threadId: string,
  visibleRunUsageSignals$: Computed<readonly ChatRunUsageSignals[]>,
  lastUsageEventIdByRunId$: Computed<ReadonlyMap<string, string>>,
) {
  const hasVisibleRunUsage$ = computed((get) => {
    const usageEventIds = get(lastUsageEventIdByRunId$);
    return get(visibleRunUsageSignals$).some((run) => {
      return usageEventIds.has(run.runId);
    });
  });
  const { feedback$, mutation$, save$ } = createFeedbackStorage(
    threadId,
    hasVisibleRunUsage$,
  );
  const draft$ = state<FeedbackDraft | null>(null);
  const returnFocusRunId$ = state<string | null>(null);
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
    draft$,
    openRunId$,
    returnFocusRunId$,
    mutation$,
    celebratingRunId$,
    like$: command(async ({ get, set }, runId: string, signal: AbortSignal) => {
      const feedback = await get(feedback$);
      signal.throwIfAborted();
      const remove = feedback?.get(runId)?.rating === "up";
      const celebrationSignal = set(resetCelebration$, signal);
      const pageVersion = get(pageVersion$);
      set(celebration$, null);
      await set(
        save$,
        runId,
        remove ? null : { rating: "up", reasons: [], comment: "" },
        signal,
      );
      if (!remove) {
        set(celebration$, { runId, pageVersion });
        timeout(
          () => {
            set(celebration$, null);
          },
          3000,
          { signal: celebrationSignal },
        );
      }
    }),
    open$: command(({ set }, runId: string) => {
      set(mutation$, undefined);
      set(returnFocusRunId$, runId);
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
      await set(
        save$,
        draft.runId,
        { rating: "down", reasons: [...draft.reasons], comment: draft.comment },
        signal,
      );
      if (get(draft$)?.runId === draft.runId) {
        set(draft$, null);
      }
    }),
    remove$: command(({ set }, runId: string, signal: AbortSignal) => {
      return set(save$, runId, null, signal);
    }),
  };
}

export type ChatResponseFeedbackSignals = ReturnType<
  typeof createChatResponseFeedbackSignals
>;
