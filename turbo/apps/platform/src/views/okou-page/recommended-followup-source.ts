import { useGet, useLastResolved } from "ccstate-react";
import type {
  RecommendedFollowupSource,
  ThreadFollowupSignals,
} from "../../signals/chat-page/thread-followup.ts";

/**
 * The follow-up for the thread's current key. A value resolved for an earlier
 * turn is never shown while the current key's request is still pending.
 */
export function useRecommendedFollowupSource(
  followup: ThreadFollowupSignals,
): RecommendedFollowupSource | null {
  const key = useGet(followup.key$);
  const source = useLastResolved(followup.source$);
  return key !== null && source?.eventId === key ? source : null;
}
