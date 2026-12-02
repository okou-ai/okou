import { computed, type Computed } from "ccstate";
import {
  groupSemanticChatEvents,
  isUsageEvent,
  semanticChatEventsFromChatEvents,
  type SemanticChatEventState,
  type SemanticChatGroups,
} from "@okouai/api-contracts/contracts/chat-event-semantics";
import type { ChatEvent } from "./chat-event-types.ts";
import {
  chatRunEventContextFromChatEvents,
  deriveRunIndicatorStateFromChatEvents,
  liveRunIdsFromChatEvents,
} from "@okouai/api-contracts/contracts/chat-run-state";
import {
  lastAssistantCancelledFromGroups,
  modelSelectionForChatRun,
  queuedEventsFromSemanticEvents,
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
  for (
    let groupIndex = activeGroups.length - 1;
    groupIndex >= 0;
    groupIndex--
  ) {
    const group = activeGroups[groupIndex];
    if (group?.role !== "user") {
      continue;
    }
    for (
      let eventIndex = group.events.length - 1;
      eventIndex >= 0;
      eventIndex--
    ) {
      const event = group.events[eventIndex]?.event;
      if (
        !event ||
        (event.eventType !== "input.prompt" &&
          event.eventType !== "input.automation" &&
          event.eventType !== "input.rejected")
      ) {
        continue;
      }
      const runId = event.runId;
      if (
        event.eventType === "input.rejected" ||
        runId === undefined ||
        event.seqId === undefined
      ) {
        return null;
      }
      const completed = activeGroups.slice(groupIndex + 1).some((later) => {
        return later.events.some(({ event: candidate }) => {
          return (
            candidate.eventType === "run.completed" && candidate.runId === runId
          );
        });
      });
      return completed ? event.id : null;
    }
  }
  return null;
}

/** Shared event projections owned by one thread's signal graph. */
export function createChatEventProjectionSignals(
  chatEvents$: Computed<ChatEvent[]>,
) {
  const semanticEvents$ = computed((get): SemanticChatEventState[] => {
    return semanticChatEventsFromChatEvents(get(chatEvents$));
  });
  const semanticGroups$ = computed((get) => {
    return groupSemanticChatEvents(get(semanticEvents$));
  });
  const hasEvents$ = computed((get): Promise<boolean> => {
    return Promise.resolve(
      get(semanticEvents$).some((entry) => {
        return !isUsageEvent(entry.event);
      }),
    );
  });
  const queuedEvents$ = computed((get) => {
    return queuedEventsFromSemanticEvents(get(semanticEvents$));
  });
  const runContext$ = computed((get) => {
    return chatRunEventContextFromChatEvents(get(chatEvents$));
  });
  const runIndicatorState$ = computed((get) => {
    return deriveRunIndicatorStateFromChatEvents(
      get(chatEvents$),
      get(runContext$),
    );
  });
  const liveRunIds$ = computed((get) => {
    return liveRunIdsFromChatEvents(get(chatEvents$), get(runContext$));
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
          get(runContext$).revokedEventIds,
        ),
      );
    },
  );
  const sending$ = computed((get): Promise<boolean> => {
    const running = get(runIndicatorState$) !== null;
    const lastAssistantCancelled = lastAssistantCancelledFromGroups(
      get(semanticGroups$),
    );
    return Promise.resolve(running && !lastAssistantCancelled);
  });

  return {
    latestCompletedUserEventId$: computed((get) => {
      return latestCompletedUserEventIdFromGroups(get(semanticGroups$));
    }),
    semanticEvents$,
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
