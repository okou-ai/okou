import { computed, type Computed } from "ccstate";
import { chatThreadFollowupContract } from "@okouai/api-contracts/client/chat-thread-followup";
import type { ChatRecommendedFollowup } from "@okouai/api-contracts/contracts/chat-threads";
import { chatThreadFollowupResponseSchema } from "@okouai/api-contracts/validators/chat-thread-followup";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import type { ChatEventProjectionSignals } from "./chat-event-projection-signals.ts";
import type { ThreadMeta } from "./chat-thread-event-sourcing.ts";

export interface RecommendedFollowupSource {
  /** The completed user input the follow-up was suggested for. */
  readonly eventId: string;
  readonly followups: readonly ChatRecommendedFollowup[];
}

export interface ThreadFollowupSignals {
  /** The current thread's latest completed user input, or null. */
  readonly key$: Computed<string | null>;
  /**
   * The follow-up suggested for the key. A view must compare its `eventId`
   * with the current key before showing a previously resolved value.
   */
  readonly source$: Computed<Promise<RecommendedFollowupSource | null>>;
}

const noFollowupKey$ = computed((): string | null => {
  return null;
});
const noFollowupSource$ = computed(
  (): Promise<RecommendedFollowupSource | null> => {
    return Promise.resolve(null);
  },
);

/** A composer outside a thread has no recommended follow-up. */
export function noThreadFollowup(): ThreadFollowupSignals {
  return { key$: noFollowupKey$, source$: noFollowupSource$ };
}

/**
 * Requests one follow-up for the thread's latest completed user input on
 * demand, the way the activity summary is requested for a running turn. The
 * request starts only while a view reads `source$`, so a thread shown in
 * either pane asks for its own follow-up.
 */
export function createThreadFollowupSignals(
  threadId: string,
  {
    latestCompletedUserEventId$,
  }: Pick<ChatEventProjectionSignals, "latestCompletedUserEventId$">,
  threadMeta$: Computed<ThreadMeta | null>,
): ThreadFollowupSignals {
  const key$ = computed((get): string | null => {
    if (get(threadMeta$) === null) {
      return null;
    }
    return get(latestCompletedUserEventId$);
  });
  const source$ = computed(
    async (get): Promise<RecommendedFollowupSource | null> => {
      const userEventId = get(key$);
      if (userEventId === null) {
        return null;
      }
      const response = await accept(
        get(apiClient$)(chatThreadFollowupContract).suggest({
          params: { id: threadId },
          body: { userEventId },
        }),
        [200, 401, 403, 404],
        undefined,
        { showErrorToast: false },
      );
      if (response.status !== 200) {
        return null;
      }
      const data = chatThreadFollowupResponseSchema.parse(response.body);
      if (data.status === "available" && data.followup !== null) {
        return { eventId: userEventId, followups: [data.followup] };
      }
      if (data.status === "unavailable") {
        return { eventId: userEventId, followups: [] };
      }
      return null;
    },
  );
  return { key$, source$ };
}
