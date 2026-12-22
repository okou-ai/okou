import { computed, type Computed } from "ccstate";
import {
  CHAT_SEARCH_RESULT_LIMIT,
  type ChatSearchMessage,
  type ChatSearchResult,
} from "@okouai/api-contracts/contracts/chat-threads";
import { projects } from "@okouai/db/schema/project";
import { chatEventSearchMessages } from "@okouai/db/schema/chat-event-search";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { and, desc, eq, exists, notExists, sql, type SQL } from "drizzle-orm";
import { type AnyPgColumn, QueryBuilder } from "drizzle-orm/pg-core";

import {
  chatSearchBigramTsquery,
  chatSearchMatchRanges,
} from "../../lib/chat-search-bigram";
import { db$ } from "../external/db";

type ChatSearchMessageRow = {
  readonly chatThreadId: string;
  readonly seqId: number;
  readonly runId: string | null;
  readonly role: "user" | "assistant";
  readonly createdAt: Date;
  readonly text: string;
};

const CHAT_SEARCH_PROBE_LIMIT = 1000;

function toChatSearchMessage(row: ChatSearchMessageRow): ChatSearchMessage {
  return {
    chatThreadId: row.chatThreadId,
    role: row.role,
    content: row.text,
    createdAt: row.createdAt.toISOString(),
    seqId: row.seqId,
    runId: row.runId,
  };
}

type ChatSearchInput = {
  readonly userId: string;
  readonly orgId: string;
  readonly keyword: string;
  readonly projectId?: string;
  readonly projectMetadata?: boolean;
};

function chatSearchScope(
  args: Pick<ChatSearchInput, "userId" | "orgId" | "projectId">,
) {
  return and(
    eq(chatEventSearchMessages.userId, args.userId),
    eq(chatEventSearchMessages.orgId, args.orgId),
    eq(chatThreads.userId, args.userId),
    eq(chatThreads.orgId, args.orgId),
    eq(chatThreads.hidden, false),
    args.projectId ? eq(chatThreads.projectId, args.projectId) : undefined,
  );
}

function newestFirst(keys: {
  readonly createdAt: AnyPgColumn;
  readonly chatThreadId: AnyPgColumn;
  readonly seqId: AnyPgColumn;
}) {
  // Match chat_event_search_messages_user_org_created_idx so an ordered
  // scan can stop as soon as it has enough visible messages.
  return [
    sql`${desc(keys.createdAt)} NULLS LAST`,
    desc(keys.chatThreadId),
    desc(keys.seqId),
  ];
}

function chatSearchKeys(args: ChatSearchInput, tsquery: string) {
  const query = new QueryBuilder();
  const matchingKeys = (condition?: SQL) => {
    return query
      .select({
        chatThreadId: chatEventSearchMessages.chatThreadId,
        seqId: chatEventSearchMessages.seqId,
        createdAt: chatEventSearchMessages.createdAt,
        projectId: chatThreads.projectId,
      })
      .from(chatEventSearchMessages)
      .innerJoin(
        chatThreads,
        eq(chatThreads.id, chatEventSearchMessages.chatThreadId),
      )
      .where(
        and(
          chatSearchScope(args),
          sql`${chatEventSearchMessages.tsv} @@ to_tsquery('simple', ${tsquery})`,
          condition,
        ),
      );
  };

  // Both paths share one snapshot. Sort the probe only when it contains every
  // match. An extra hit switches to an ordered query over all scoped matches.
  const probe = query
    .$with("chat_search_probe")
    .as(matchingKeys().limit(CHAT_SEARCH_PROBE_LIMIT + 1));
  const overflow = query
    .select({ seqId: probe.seqId })
    .from(probe)
    .offset(CHAT_SEARCH_PROBE_LIMIT)
    .limit(1);
  const newest = query
    .select()
    .from(probe)
    .where(notExists(overflow))
    .orderBy(...newestFirst(probe))
    .limit(CHAT_SEARCH_RESULT_LIMIT)
    .unionAll(
      matchingKeys(exists(overflow))
        .orderBy(...newestFirst(chatEventSearchMessages))
        .limit(CHAT_SEARCH_RESULT_LIMIT),
    )
    .as("chat_search_newest");
  return { probe, newest };
}

export function chatSearch(
  input: ChatSearchInput | Computed<ChatSearchInput>,
): Computed<
  Promise<{
    readonly results: readonly (ChatSearchResult & {
      readonly projectId: string | null;
      readonly projectName: string | null;
    })[];
  }>
> {
  const input$ =
    "read" in input
      ? input
      : computed(() => {
          return input;
        });
  return computed(async (get) => {
    const args = get(input$);
    const tsquery = chatSearchBigramTsquery(args.keyword);
    if (tsquery === null) {
      return { results: [] };
    }

    const { probe, newest } = chatSearchKeys(args, tsquery);
    const matches = await get(db$)
      .with(probe)
      .select({
        chatThreadId: chatEventSearchMessages.chatThreadId,
        seqId: chatEventSearchMessages.seqId,
        runId: chatEventSearchMessages.runId,
        role: chatEventSearchMessages.role,
        createdAt: chatEventSearchMessages.createdAt,
        text: chatEventSearchMessages.text,
        projectId: projects.id,
        projectName: projects.name,
      })
      .from(newest)
      .innerJoin(
        chatEventSearchMessages,
        and(
          eq(chatEventSearchMessages.chatThreadId, newest.chatThreadId),
          eq(chatEventSearchMessages.seqId, newest.seqId),
        ),
      )
      .leftJoin(
        projects,
        and(
          args.projectMetadata ? eq(projects.id, newest.projectId) : sql`false`,
          eq(projects.orgId, args.orgId),
          eq(projects.userId, args.userId),
        ),
      )
      .where(args.projectId ? eq(projects.id, args.projectId) : undefined)
      .orderBy(...newestFirst(newest));

    const results = matches.map((match) => {
      const matchedMessage = toChatSearchMessage(match);
      return {
        chatThreadId: match.chatThreadId,
        projectId: match.projectId,
        projectName: match.projectName,
        matchedMessage,
        matchedRanges: chatSearchMatchRanges(
          matchedMessage.content,
          args.keyword,
        ),
      };
    });

    return { results };
  });
}
