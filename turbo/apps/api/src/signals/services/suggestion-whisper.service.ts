import { whisper } from "@okouai/api-contracts/contracts/inner-voice";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { feedItems } from "@okouai/db/schema/feed-item";
import { computed, type Computed } from "ccstate";
import { and, eq, isNotNull, isNull, ne, or } from "drizzle-orm";
import { nowDate } from "../../lib/time";
import { db$ } from "../external/db";
import { suggestionOwner } from "./agent-suggestion-read.service";
import { liveSuggestion } from "./agent-suggestions-lifecycle";
import { memberFeatureRollout } from "./member-feature-rollout";

interface RunOwner {
  readonly runId: string;
  readonly orgId: string;
  readonly userId: string;
}

export function createSuggestionWhisper(owner$: Computed<RunOwner>) {
  return computed(async (get) => {
    const owner = get(owner$);
    const cards = await get(db$)
      .select({
        threadId: activeAgentRuns.chatThreadId,
        content: feedItems.content,
      })
      .from(activeAgentRuns)
      .innerJoin(
        feedItems,
        and(suggestionOwner(owner), liveSuggestion(nowDate())),
      )
      .where(
        and(
          eq(activeAgentRuns.runId, owner.runId),
          eq(activeAgentRuns.orgId, owner.orgId),
          eq(activeAgentRuns.userId, owner.userId),
          eq(activeAgentRuns.status, "running"),
          isNotNull(activeAgentRuns.chatThreadId),
          or(
            isNull(activeAgentRuns.triggerSource),
            ne(activeAgentRuns.triggerSource, "proactive"),
          ),
          memberFeatureRollout(owner, FeatureSwitchKey.ForYouInnerVoice),
        ),
      );

    // A destination is only a candidate. Keep card text and drafts out of the
    // reminder and have the agent recheck the live options before any edit.
    const match = cards.find(({ threadId, content }) => {
      return (
        threadId &&
        content &&
        "options" in content &&
        (content.customOption.threadId === threadId ||
          content.options.some((option) => {
            return option.threadId === threadId;
          }))
      );
    });
    if (!match) {
      return null;
    }
    return whisper(
      `Check For You via \`okou feed list --type suggestion --all --json\` (follow nextAfter). Match options[].threadId or customOption.threadId to ${match.threadId}. Only for work taken on here, use \`okou feed update <id> --file changes.json\` to preserve remaining choices or \`okou feed delete <id>\` if no user action remains. Skip unrelated or uncertain cards. Never execute card drafts.`,
    ).prompt;
  });
}
