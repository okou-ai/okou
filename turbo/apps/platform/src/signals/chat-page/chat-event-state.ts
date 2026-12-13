import type { ChatThreadServiceTier } from "@okouai/api-contracts/contracts/chat-threads";
import { isCancelledRunEvent } from "./chat-run-lifecycle.ts";
import type { ChatEvent } from "./chat-event-types.ts";

import type {
  SemanticChatEventState,
  SemanticChatGroups,
} from "@okouai/api-contracts/contracts/chat-event-semantics";

export function queuedEventsFromSemanticEvents(
  semanticEvents: readonly SemanticChatEventState[],
) {
  return semanticEvents.flatMap(({ event, isQueued }) => {
    return isQueued && event.eventType === "input.automation" ? [event] : [];
  });
}

export function lastAssistantCancelledFromGroups(
  groups: SemanticChatGroups,
): boolean {
  const lastGroup = groups.allGroups.at(-1);
  const lastEvent = lastGroup?.events.at(-1)?.event;
  return lastEvent ? isCancelledRunEvent(lastEvent) : false;
}

export interface ChatRunModelSelection {
  readonly selectedModel: string;
  readonly serviceTier?: ChatThreadServiceTier;
}

export function modelSelectionForChatRun(
  events: readonly ChatEvent[],
  runningRunId: string | null,
  revokedEventIds: ReadonlySet<string>,
): ChatRunModelSelection | null {
  if (runningRunId === null) {
    return null;
  }

  for (const event of events) {
    if (
      event.eventType !== "input.prompt" ||
      event.runId !== runningRunId ||
      revokedEventIds.has(event.id)
    ) {
      continue;
    }
    const model = event.userMessage.parts.find((part) => {
      return part.type === "model";
    });
    if (model?.type === "model") {
      return {
        selectedModel: model.selectedModel,
        ...(model.serviceTier === undefined
          ? {}
          : { serviceTier: model.serviceTier }),
      };
    }
  }
  return null;
}
