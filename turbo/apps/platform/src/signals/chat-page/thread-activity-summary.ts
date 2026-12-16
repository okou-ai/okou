import { command, computed, state, type Computed } from "ccstate";
import { activitySummaryResponseSchema } from "@okouai/api-contracts/validators/chat-thread-activity-summary";
import { chatThreadActivitySummaryContract } from "@okouai/api-contracts/client/chat-thread-activity-summary";
import type {
  ActivitySummaryResponse,
  ThinkingMessage,
} from "@okouai/api-contracts/contracts/chat-thread-activity-summary";
import { accept } from "../../lib/accept.ts";
import { currentChatThreadId$ } from "../chat-thread-list.ts";
import { apiClient$ } from "../api-client.ts";
import { setLoop } from "../utils.ts";
import { createActiveRunSubscription } from "./active-run-subscription.ts";
import type { ChatEventSignals } from "./chat-event-signals.ts";
import type { ChatEvent } from "./chat-event-types.ts";
import type { ThreadMeta } from "./chat-thread-event-sourcing.ts";

const REQUEST_INTERVAL_MS = 15_000;

export interface ThinkingSummaries extends Pick<
  ActivitySummaryResponse,
  "runId"
> {
  readonly messages: readonly ThinkingMessage[];
}

function createThinkingSummaryDemand(
  threadId: string,
  currentActiveRunId$: Computed<string | null>,
  chatEvents$: Computed<ChatEvent[]>,
) {
  // The live publisher owns the wide panel. Suspend the legacy indicator
  // subscription while the same run is served over svc:agent.
  const observer$ = state<string | null>(null);
  const reconcile$ = state<(() => void) | null>(null);
  const legacyRunId$ = computed((get) => {
    const id = get(currentActiveRunId$);
    return id === get(observer$) ? null : id;
  });
  const observe$ = command(
    ({ set, get }, runId: string, signal: AbortSignal) => {
      set(observer$, runId);
      get(reconcile$)?.();
      signal.addEventListener(
        "abort",
        () => {
          if (get(observer$) === runId) {
            set(observer$, null);
            get(reconcile$)?.();
          }
        },
        { once: true },
      );
    },
  );
  const reloadVersion$ = state(0);
  const readyRunId$ = state<string | null>(null);
  // Refresh the run's summary on its fixed interval for as long as it is the
  // demand. The guard keeps a thread that is no longer current from reloading
  // before its own subscription is torn down.
  const refreshRunSummary$ = command(
    ({ get, set }, runId: string, signal: AbortSignal): void => {
      set(readyRunId$, null);
      setLoop(
        () => {
          if (get(currentActiveRunId$) !== runId) {
            return false;
          }
          set(reloadVersion$, (version) => {
            return version + 1;
          });
          set(readyRunId$, runId);
          return false;
        },
        REQUEST_INTERVAL_MS,
        signal,
        { testIntervalMs: 100 },
      );
    },
  );
  const subscription = createActiveRunSubscription(
    chatEvents$,
    legacyRunId$,
    refreshRunSummary$,
  );
  const subscribe$ = command(({ get, set }, signal: AbortSignal) => {
    const reconcile = set(subscription.subscribe$, signal);
    set(reconcile$, () => {
      return reconcile;
    });
    signal.addEventListener(
      "abort",
      () => {
        if (get(reconcile$) === reconcile) {
          set(reconcile$, null);
        }
      },
      { once: true },
    );
    return reconcile;
  });
  const runId$ = subscription.runId$;
  const demandSummaries$ = computed(async (get) => {
    get(reloadVersion$);
    const runId = get(runId$);
    if (!runId || get(readyRunId$) !== runId) {
      return null;
    }
    const response = await accept(
      get(apiClient$)(chatThreadActivitySummaryContract).summarize({
        params: { id: threadId },
        body: { runId },
      }),
      [200, 401, 403, 404],
      undefined,
      { showErrorToast: false },
    );
    if (response.status !== 200) {
      return null;
    }
    const data = activitySummaryResponseSchema.parse(response.body);
    if (data.runId !== runId || data.status === "unavailable") {
      throw new Error("Activity summary is unavailable for the current run");
    }
    if (data.status === "ineligible") {
      return null;
    }
    return data;
  });

  return {
    observe$,
    demandSummaries$,
    subscribe$,
  };
}

export function createThreadActivitySummarySignals(
  threadId: string,
  {
    chatEvents$,
    activeRunId$,
  }: Pick<ChatEventSignals, "chatEvents$" | "activeRunId$">,
  threadMeta$: Computed<ThreadMeta | null>,
) {
  const currentActiveRunId$ = computed((get): string | null => {
    if (get(currentChatThreadId$) !== threadId || get(threadMeta$) === null) {
      return null;
    }
    return get(activeRunId$);
  });
  const demand = createThinkingSummaryDemand(
    threadId,
    currentActiveRunId$,
    chatEvents$,
  );

  return {
    observe$: demand.observe$,
    subscribe$: demand.subscribe$,
    thinkingSummaries$: demand.demandSummaries$,
  };
}
