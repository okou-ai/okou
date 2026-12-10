import { useGet, useLastResolved } from "ccstate-react";
import {
  captureRecommendedFollowupsShown,
  type RecommendedFollowupLayout,
} from "../../lib/posthog.ts";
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

function recommendedFollowupShownKey(
  threadId: string,
  layout: RecommendedFollowupLayout,
  source: RecommendedFollowupSource,
): string {
  return [
    threadId,
    layout,
    source.eventId,
    source.followups.length,
    ...source.followups.map((followup) => {
      return `${followup.kind}:${followup.generationType ?? ""}`;
    }),
  ].join("|");
}

export function reportRecommendedFollowupsShown(
  element: HTMLDivElement | null,
  source: RecommendedFollowupSource,
  threadId: string,
  layout: RecommendedFollowupLayout,
): void {
  if (!element) {
    return;
  }

  const shownKey = recommendedFollowupShownKey(threadId, layout, source);
  if (element.dataset.followupsShownKey === shownKey) {
    return;
  }
  element.dataset.followupsShownKey = shownKey;

  captureRecommendedFollowupsShown({
    threadId,
    messageId: source.eventId,
    layout,
    followups: source.followups,
  });
}
