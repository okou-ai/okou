import { command, computed } from "ccstate";
import { and, asc, desc, eq, inArray, isNull, or, sql } from "drizzle-orm";
import { feedPreferences } from "@okouai/db/schema/feed-preference";
import { feedItems } from "@okouai/db/schema/feed-item";
import {
  FEED_PAGE_SIZE,
  type FeedSources,
} from "@okouai/api-contracts/contracts/feed";
import { organizationAuthContext$ } from "../auth/auth-context";
import { db$, writeDb$ } from "../external/db";
import { publishAgentSuggestionsChangedSafely$ } from "../external/realtime";
import { activeFeedEvent } from "./purchased-credit-expiry-feed.service";
import { liveSuggestion } from "./agent-suggestions-lifecycle";
import { nowDate } from "../../lib/time";
import { notFound } from "../../lib/error";

interface Owner {
  readonly orgId: string;
  readonly userId: string;
}
function feedOwner(owner: Owner) {
  return and(
    eq(feedItems.orgId, owner.orgId),
    eq(feedItems.userId, owner.userId),
  );
}
export const readFeedSources$ = computed(async (get): Promise<FeedSources> => {
  const owner = get(organizationAuthContext$);
  const [row] = await get(db$)
    .select({
      suggestions: feedPreferences.suggestions,
      whatsNew: feedPreferences.whatsNew,
      offers: feedPreferences.offers,
      systemUpdates: feedPreferences.systemUpdates,
    })
    .from(feedPreferences)
    .where(
      and(
        eq(feedPreferences.orgId, owner.orgId),
        eq(feedPreferences.userId, owner.userId),
      ),
    )
    .limit(1);
  return (
    row ?? {
      suggestions: true,
      whatsNew: true,
      offers: true,
      systemUpdates: true,
    }
  );
});

export const updateFeedSources$ = command(
  async (
    { set },
    owner: Owner,
    patch: Partial<FeedSources>,
    signal: AbortSignal,
  ) => {
    const [row] = await set(writeDb$)
      .insert(feedPreferences)
      .values({ ...owner, ...patch })
      .onConflictDoUpdate({
        target: [feedPreferences.orgId, feedPreferences.userId],
        set: patch,
      })
      .returning({
        suggestions: feedPreferences.suggestions,
        whatsNew: feedPreferences.whatsNew,
        offers: feedPreferences.offers,
        systemUpdates: feedPreferences.systemUpdates,
      });
    signal.throwIfAborted();
    if (!row) {
      throw new Error("Source preference write did not return a row");
    }
    await set(publishAgentSuggestionsChangedSafely$, owner);
    signal.throwIfAborted();
    return row;
  },
);

export const feedUnreadCount$ = command(
  async ({ get }, includeCreditExpiry: boolean, signal: AbortSignal) => {
    const owner = get(organizationAuthContext$);
    const sources = await get(readFeedSources$);
    signal.throwIfAborted();
    if (!sources.suggestions && !sources.systemUpdates) {
      return 0;
    }
    // Read receipts and source preferences apply after the visible page is selected.
    const db = get(db$);
    const visible = db
      .select({
        type: feedItems.type,
        readAt: feedItems.readAt,
      })
      .from(feedItems)
      .where(
        and(
          feedOwner(owner),
          or(
            liveSuggestion(nowDate()),
            activeFeedEvent(nowDate(), includeCreditExpiry),
          ),
        ),
      )
      .orderBy(
        sql`${desc(feedItems.priority)} NULLS LAST`,
        asc(feedItems.createdAt),
        asc(feedItems.id),
      )
      .limit(FEED_PAGE_SIZE)
      .as("visible_feed_items");
    return await db.$count(
      visible,
      and(
        isNull(visible.readAt),
        or(
          sources.suggestions ? eq(visible.type, "suggestion") : undefined,
          sources.systemUpdates
            ? inArray(visible.type, ["event", "purchased-credit-expiry"])
            : undefined,
        ),
      ),
    );
  },
);

export const markFeedItemRead$ = command(
  async ({ set }, owner: Owner, id: string, signal: AbortSignal) => {
    const [row] = await set(writeDb$)
      .update(feedItems)
      // Reading is a receipt, not a content update or a retention extension.
      .set({ readAt: sql`coalesce(${feedItems.readAt}, ${nowDate()})` })
      .where(
        and(
          feedOwner(owner),
          eq(feedItems.id, id),
          or(liveSuggestion(nowDate()), activeFeedEvent(nowDate(), true)),
        ),
      )
      .returning({ readAt: feedItems.readAt });
    signal.throwIfAborted();
    if (!row?.readAt) {
      return notFound("Card not found");
    }
    await set(publishAgentSuggestionsChangedSafely$, owner);
    signal.throwIfAborted();
    return { status: 200 as const, body: { readAt: row.readAt.toISOString() } };
  },
);
