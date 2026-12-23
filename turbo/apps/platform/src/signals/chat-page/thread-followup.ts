import { computed, type Computed } from "ccstate";
import { CHAT_OPTIONS_PATH_PREFIX } from "@okouai/api-contracts/validators/chat-options";
import { PRESENTATION_PAYWALL_RUN_PARAM } from "@okouai/core/presentation-generation-instructions";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { chatThreadFollowupContract } from "@okouai/api-contracts/client/chat-thread-followup";
import type { ChatRecommendedFollowup } from "@okouai/api-contracts/contracts/chat-threads";
import { chatThreadFollowupResponseSchema } from "@okouai/api-contracts/validators/chat-thread-followup";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { EXIT, visit } from "unist-util-visit";
import { parseMarkdownTree } from "../../lib/markdown/pipeline.ts";
import { presentationUpgradeRunId } from "./plan-upgrade-block.ts";
import { chatEventTreePlan } from "./chat-event-body-blocks.ts";
import type { ChatEventProjectionSignals } from "./chat-event-projection-signals.ts";
import type { ThreadMeta } from "./chat-thread-event-sourcing.ts";

// Only a real link for this turn replaces a suggested reply. Code samples
// and references to other runs should not suppress normal suggestions.
function hasPresentationOffer(content: string, runId: string): boolean {
  if (!content.includes(PRESENTATION_PAYWALL_RUN_PARAM)) {
    return false;
  }
  let found = false;
  visit(parseMarkdownTree(content, {}), "element", (node) => {
    const href = node.properties.href;
    if (
      node.tagName === "a" &&
      typeof href === "string" &&
      presentationUpgradeRunId(href) === runId
    ) {
      found = true;
      return EXIT;
    }
    return undefined;
  });
  return found;
}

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
    semanticGroups$,
  }: Pick<
    ChatEventProjectionSignals,
    "latestCompletedUserEventId$" | "semanticGroups$"
  >,
  threadMeta$: Computed<ThreadMeta | null>,
): ThreadFollowupSignals {
  const key$ = computed((get): string | null => {
    if (get(threadMeta$) === null) {
      return null;
    }
    return get(latestCompletedUserEventId$);
  });
  // A suggested reply is fixed for the turn, but the selection can still change.
  // Use the same card parser as the transcript so examples stay ordinary text.
  const optionsMessages$ = computed((get) => {
    const reply = get(semanticGroups$).activeGroups.at(-1);
    if (reply?.role !== "assistant") {
      return null;
    }
    const messages = reply.events.filter(({ event }) => {
      return (
        event.eventType === "output.message" &&
        (event.content?.includes("okou-options") ||
          event.content?.includes(CHAT_OPTIONS_PATH_PREFIX + "/") ||
          event.content?.includes(PRESENTATION_PAYWALL_RUN_PARAM))
      );
    });
    return messages.length ? messages : null;
  });
  const source$ = computed(
    async (get): Promise<RecommendedFollowupSource | null> => {
      const userEventId = get(key$);
      if (userEventId === null) {
        return null;
      }
      const messages = get(optionsMessages$);
      if (messages) {
        const features = await get(featureSwitches$);
        const enabled = features[FeatureSwitchKey.ChatForms];
        if (
          messages.some(({ event }) => {
            if (
              event.runId &&
              event.content &&
              hasPresentationOffer(event.content, event.runId)
            ) {
              return true;
            }
            const plan = chatEventTreePlan(event, { threadId }, enabled);
            return plan?.descriptors.some((block) => {
              return block.type === "options-action";
            });
          })
        ) {
          return null;
        }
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
