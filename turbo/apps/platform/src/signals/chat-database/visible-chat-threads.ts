import { replayChatThreadEvents } from "@okouai/core/chat-thread-event-replay";
import type { OptimisticChatThreadEvent } from "../chat-page/chat-thread-event-types.ts";
import type { ChatThreadEventQueryResult } from "./types.ts";

export function visibleChatThreads(
  { snapshot, events }: ChatThreadEventQueryResult,
  edits: readonly OptimisticChatThreadEvent[] = [],
) {
  return replayChatThreadEvents(
    snapshot?.chatThreads ?? [],
    edits.length ? [...events, ...edits] : events,
  );
}
