import { command, computed, state, type Computed } from "ccstate";
import { timeout } from "signal-timers";
import {
  chatThreadEstimatesContract,
  chatThreadUsageContract,
} from "@okouai/api-contracts/client/chat-threads";
import type {
  ChatEventUsagePayload,
  ChatThreadRunEstimate,
} from "@okouai/api-contracts/contracts/chat-threads";
import { chatThreadEstimatesChangedEvent } from "@okouai/api-contracts/validators/realtime";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { logger } from "../log.ts";
import { setAblyInvalidationLoop$ } from "../realtime.ts";
import { onDomEventFn } from "../utils.ts";
import { createActiveRunSubscription } from "./active-run-subscription.ts";
import type { ChatEventSignals } from "./chat-event-signals.ts";
import type { ChatEventGroup } from "./chat-event.ts";

const L = logger("ChatRunUsage");

export const emptyChatRunUsage$ = computed(
  (): Promise<ChatEventUsagePayload | undefined> => {
    return Promise.resolve(undefined);
  },
);

export const emptyChatRunEstimate$ = computed(
  (): Promise<ChatThreadRunEstimate | undefined> => {
    return Promise.resolve(undefined);
  },
);

export interface ChatRunUsageSignals {
  readonly runId: string;
  readonly usage$: Computed<Promise<ChatEventUsagePayload | undefined>>;
  readonly estimate$: Computed<Promise<ChatThreadRunEstimate | undefined>>;
}

function createRunUsageSignals(
  threadId: string,
  runId: string,
  terminatedRunIds$: Computed<ReadonlySet<string>>,
  usageRevision$: Computed<number>,
  estimateRevision$: Computed<number>,
): ChatRunUsageSignals {
  const isTerminated$ = computed((get): boolean => {
    return get(terminatedRunIds$).has(runId);
  });
  const usage$ = computed(async (get) => {
    if (!get(isTerminated$)) {
      return undefined;
    }
    get(usageRevision$);
    const client = get(apiClient$)(chatThreadUsageContract);
    const result = await accept(
      client.read({
        params: { id: threadId },
        body: { chatEventIds: [runId] },
      }),
      [200],
    );
    return result.body.runs.find((run) => {
      return run.runId === runId;
    })?.usage;
  });
  const estimate$ = computed(async (get) => {
    if (get(isTerminated$)) {
      return undefined;
    }
    const features = await get(featureSwitches$);
    if (features[FeatureSwitchKey.RunEstimate] !== true) {
      return undefined;
    }
    get(estimateRevision$);
    const client = get(apiClient$)(chatThreadEstimatesContract);
    const result = await accept(
      client.read({
        params: { id: threadId },
        body: { runIds: [runId] },
      }),
      [200],
    );
    return result.body.runs.find((run) => {
      return run.runId === runId;
    });
  });
  return { runId, usage$, estimate$ };
}

/** Only visible runs own usage graphs; responses stay in their async computeds. */
export function createChatRunUsageSignals({
  threadId,
  terminatedRunIds$,
  chatEvents$,
  activeRunId$,
}: Pick<
  ChatEventSignals,
  "threadId" | "terminatedRunIds$" | "chatEvents$" | "activeRunId$"
>) {
  // Preserve signal identity across transcript updates, not fetched values.
  // Replacing the render window releases runs that are no longer represented.
  const internalVisibleRuns$ = state<readonly ChatRunUsageSignals[]>([]);
  const internalEstimateRevision$ = state(0);
  const estimateRevision$ = computed((get) => {
    return get(internalEstimateRevision$);
  });
  const reloadEstimates$ = command(({ get, set }) => {
    set(internalEstimateRevision$, get(internalEstimateRevision$) + 1);
  });
  const watchEstimate$ = command(
    ({ get, set }, runId: string, signal: AbortSignal) => {
      set(
        setAblyInvalidationLoop$,
        {
          scope: "member",
          topic: chatThreadEstimatesChangedEvent(threadId),
          invalidations: [reloadEstimates$],
          reconcile: true,
          options: {
            onError: (error) => {
              L.warn("Run estimate subscription unavailable", error);
            },
          },
        },
        signal,
      );
      // If publication failed silently, check once at the end of the old
      // refresh window. A completed run or a navigation cancels this timer.
      timeout(
        onDomEventFn(async () => {
          const run = get(internalVisibleRuns$).find((entry) => {
            return entry.runId === runId;
          });
          if (!run) {
            return;
          }
          const [estimate] = await Promise.allSettled([get(run.estimate$)]);
          signal.throwIfAborted();
          if (estimate.status === "rejected" || !estimate.value) {
            set(reloadEstimates$);
          }
        }),
        20_000,
        { signal },
      );
    },
  );
  const estimates = createActiveRunSubscription(
    chatEvents$,
    activeRunId$,
    watchEstimate$,
  );
  const internalUsageRevision$ = state(0);
  const usageRevision$ = computed((get) => {
    return get(internalUsageRevision$);
  });
  const visibleRunUsageSignals$ = computed(
    (get): readonly ChatRunUsageSignals[] => {
      return get(internalVisibleRuns$);
    },
  );
  const reloadUsage$ = command(({ get, set }): void => {
    set(internalUsageRevision$, get(internalUsageRevision$) + 1);
  });
  const syncVisibleRuns$ = command(
    ({ get, set }, groups: readonly ChatEventGroup[]): void => {
      const runIds = new Set(
        groups
          .filter((group) => {
            return group.role === "assistant";
          })
          .flatMap((group) => {
            return group.events.flatMap((event) => {
              return event.runId === undefined ? [] : [event.runId];
            });
          }),
      );
      const previous = get(internalVisibleRuns$);
      const next = [...runIds].map((runId) => {
        return (
          previous.find((run) => {
            return run.runId === runId;
          }) ??
          createRunUsageSignals(
            threadId,
            runId,
            terminatedRunIds$,
            usageRevision$,
            estimateRevision$,
          )
        );
      });
      if (
        next.length !== previous.length ||
        next.some((run, index) => {
          return run !== previous[index];
        })
      ) {
        set(internalVisibleRuns$, next);
      }
    },
  );
  return {
    visibleRunUsageSignals$,
    syncVisibleRuns$,
    reloadUsage$,
    subscribeEstimates$: estimates.subscribe$,
  };
}
