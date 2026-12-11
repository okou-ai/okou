import { command, computed, state, type Command, type Computed } from "ccstate";
import {
  chatThreadEstimatesContract,
  chatThreadUsageContract,
} from "@okouai/api-contracts/client/chat-threads";
import type {
  ChatEventUsagePayload,
  ChatThreadRunEstimate,
} from "@okouai/api-contracts/contracts/chat-threads";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { accept } from "../../lib/accept.ts";
import { now } from "../../lib/time.ts";
import { apiClient$ } from "../api-client.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import type { ChatEventGroup } from "./chat-event.ts";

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

/**
 * The API writes an estimate a few seconds after launch. Transcript updates
 * re-read it at most every few seconds, a bounded number of times, while the
 * run is active.
 */
const ESTIMATE_REFRESH_LIMIT = 4;
const ESTIMATE_REFRESH_INTERVAL_MS = 5000;

export interface ChatRunUsageSignals {
  readonly runId: string;
  readonly usage$: Computed<Promise<ChatEventUsagePayload | undefined>>;
  readonly estimate$: Computed<Promise<ChatThreadRunEstimate | undefined>>;
}

interface InternalChatRunUsageSignals extends ChatRunUsageSignals {
  readonly refreshEstimate$: Command<void, []>;
}

function createRunUsageSignals(
  threadId: string,
  runId: string,
  terminatedRunIds$: Computed<ReadonlySet<string>>,
  usageRevision$: Computed<number>,
): InternalChatRunUsageSignals {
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
  const internalEstimateRefreshes$ = state(0);
  const internalEstimateRefreshedAt$ = state(now());
  const estimate$ = computed(async (get) => {
    get(internalEstimateRefreshes$);
    if (get(isTerminated$)) {
      return undefined;
    }
    const features = await get(featureSwitches$);
    if (features[FeatureSwitchKey.RunEstimate] !== true) {
      return undefined;
    }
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
  const refreshEstimate$ = command(({ get, set }): void => {
    const refreshes = get(internalEstimateRefreshes$);
    const current = now();
    if (
      get(isTerminated$) ||
      refreshes >= ESTIMATE_REFRESH_LIMIT ||
      current - get(internalEstimateRefreshedAt$) < ESTIMATE_REFRESH_INTERVAL_MS
    ) {
      return;
    }
    set(internalEstimateRefreshedAt$, current);
    set(internalEstimateRefreshes$, refreshes + 1);
  });
  return { runId, usage$, estimate$, refreshEstimate$ };
}

/** Only visible runs own usage graphs; responses stay in their async computeds. */
export function createChatRunUsageSignals(
  threadId: string,
  terminatedRunIds$: Computed<ReadonlySet<string>>,
) {
  // Preserve signal identity across transcript updates, not fetched values.
  // Replacing the render window releases runs that are no longer represented.
  const internalVisibleRuns$ = state<readonly InternalChatRunUsageSignals[]>(
    [],
  );
  const internalUsageRevision$ = state(0);
  const usageRevision$ = computed((get) => {
    return get(internalUsageRevision$);
  });
  const visibleRunUsageSignals$ = computed((get) => {
    return get(internalVisibleRuns$);
  });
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
      // A transcript update for an already visible active run may follow
      // its estimate write; newly visible runs read it on first use.
      for (const run of next) {
        if (previous.includes(run)) {
          set(run.refreshEstimate$);
        }
      }
    },
  );
  return { visibleRunUsageSignals$, syncVisibleRuns$, reloadUsage$ };
}
