import { computed, type Computed, type State } from "ccstate";
import {
  groupSemanticChatEvents,
  semanticChatEventsFromChatEvents,
  type SemanticChatEventState,
  type SemanticChatGroups,
} from "@okouai/api-contracts/contracts/chat-event-semantics";
import type { ChatEvent } from "./chat-event-types.ts";
import { projectChatRuns } from "@okouai/api-contracts/contracts/chat-run-state";
import {
  lastAssistantCancelledFromGroups,
  modelSelectionForChatRun,
  type ChatRunModelSelection,
} from "./chat-event-state.ts";

/**
 * The key of the thread's recommended follow-up: its latest user input, once
 * that input's run completed and nothing newer was sent. The server applies
 * the same rule before it suggests a follow-up for the key.
 */
function latestCompletedUserEventIdFromGroups(
  groups: SemanticChatGroups<SemanticChatEventState>,
): string | null {
  const { activeGroups } = groups;
  if (activeGroups.at(-1)?.role !== "assistant") {
    return null;
  }
  const completed = new Set<string>();
  for (let i = activeGroups.length - 1; i >= 0; i--) {
    const { events } = activeGroups[i]!;
    for (let j = events.length - 1; j >= 0; j--) {
      const { event } = events[j]!;
      if (event.eventType === "run.completed") {
        completed.add(event.runId);
      } else if (event.eventType === "input.rejected") {
        return null;
      } else if (
        event.eventType === "input.prompt" ||
        event.eventType === "input.automation"
      ) {
        return event.seqId !== undefined &&
          event.runId !== undefined &&
          completed.has(event.runId)
          ? event.id
          : null;
      }
    }
  }
  return null;
}

/** Shared event projections owned by one thread's signal graph. */
export function createChatEventProjectionSignals(
  chatEvents$: Computed<ChatEvent[]>,
  persisted$: Computed<ChatEvent[]> | State<readonly ChatEvent[]>,
) {
  const semanticGroups$ = computed((get) => {
    return groupSemanticChatEvents(
      semanticChatEventsFromChatEvents(get(chatEvents$)),
    );
  });
  const hasEvents$ = computed((get) => {
    return Promise.resolve(get(semanticGroups$).allGroups.length > 0);
  });
  const queuedEvents$ = computed((get) => {
    // Only unclaimed automations are queued, in one trailing user group.
    const { activeGroups, allGroups } = get(semanticGroups$);
    return (
      allGroups[activeGroups.length]?.events.flatMap(({ event }) => {
        return event.eventType === "input.automation" ? [event] : [];
      }) ?? []
    );
  });
  const persistedRuns$ = computed((get) => {
    return projectChatRuns(get(persisted$));
  });
  const runs$ = computed((get) => {
    const events = get(chatEvents$);
    return events === get(persisted$)
      ? get(persistedRuns$)
      : projectChatRuns(events);
  });
  const liveRunIds$ = computed((get) => {
    return get(runs$).liveRunIds;
  });
  const activeRunId$ = computed((get): string | null => {
    return get(liveRunIds$).at(-1) ?? null;
  });
  const runningModelSelection$ = computed(
    (get): Promise<ChatRunModelSelection | null> => {
      return Promise.resolve(
        modelSelectionForChatRun(
          get(chatEvents$),
          get(activeRunId$),
          get(runs$).revokedEventIds,
        ),
      );
    },
  );
  const sending$ = computed((get): Promise<boolean> => {
    const running = get(runs$).state === "running";
    const lastAssistantCancelled = lastAssistantCancelledFromGroups(
      get(semanticGroups$),
    );
    return Promise.resolve(running && !lastAssistantCancelled);
  });

  return {
    serverRunState$: computed((get) => {
      return get(persistedRuns$).state;
    }),
    latestRunId$: computed((get) => {
      return get(runs$).latestRunId;
    }),
    liveRunId$: computed((get) => {
      return get(runs$).latestLiveRunId;
    }),
    latestCompletedUserEventId$: computed((get) => {
      return latestCompletedUserEventIdFromGroups(get(semanticGroups$));
    }),
    semanticGroups$,
    hasEvents$,
    queuedEvents$,
    liveRunIds$,
    activeRunId$,
    runningModelSelection$,
    sending$,
  };
}

export type ChatEventProjectionSignals = ReturnType<
  typeof createChatEventProjectionSignals
>;
