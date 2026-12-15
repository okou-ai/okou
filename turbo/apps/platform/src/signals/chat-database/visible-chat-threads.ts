import { replayChatThreadEvents } from "@okouai/core/chat-thread-event-replay";
import type { OptimisticChatThreadEvent } from "../chat-page/chat-thread-event-types.ts";
import type { ChatThreadEventQueryResult } from "./types.ts";

// A later event can hide or reveal a snapshot row. Resolve visibility once
// after replay, before publishing any thread to the app.
export function visibleChatThreads(
  { snapshot, events }: ChatThreadEventQueryResult,
  edits: readonly OptimisticChatThreadEvent[] = [],
) {
  return replayChatThreadEvents(
    snapshot?.chatThreads ?? [],
    edits.length ? [...events, ...edits] : events,
  ).filter((thread) => {
    return !thread.hidden;
  });
}
