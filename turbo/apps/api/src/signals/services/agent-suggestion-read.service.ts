import {
  suggestionStatus,
  liveSuggestion,
  cardState,
  suggestionRow,
} from "./agent-suggestions-lifecycle";
import { command, computed } from "ccstate";
import {
  feedListArtifactTransforms,
  feedSummaryArtifactTransforms,
  projectArtifactSuggestion,
} from "@okouai/api-contracts/client-transforms/artifact-mentions";
import { selectClientResponseTransforms } from "@okouai/api-contracts/client-transforms/select";
import {
  CLIENT_TYPE_HEADER,
  CLIENT_VERSION_HEADER,
} from "@okouai/api-contracts/contracts/client-headers";
import {
  and,
  asc,
  desc,
  eq,
  gt,
  getTableColumns,
  inArray,
  ne,
  or,
  sql,
} from "drizzle-orm";
import { memberReflections } from "@okouai/db/schema/proactive-schedule";
import {
  chatEvents,
  chatEventTerminalPredicate,
} from "@okouai/db/schema/chat-event";
import { workflowAutomations } from "@okouai/db/runtime/workflow-automation";
import type { RunFailureReasonToken } from "@okouai/api-contracts/contracts/run-failure-reasons";
import { reflectionEnabled } from "./proactive-reflection";
import { feedItems } from "@okouai/db/schema/feed-item";
import {
  FEED_PAGE_SIZE,
  SUGGESTION_RETENTION_MS,
  suggestionReceiptSchema,
  suggestionSchema,
  platformEventSchema,
} from "@okouai/api-contracts/contracts/feed";
import { db$ } from "../external/db";
import { request$, route$ } from "../context/hono";
import { organizationAuthContext$ } from "../auth/auth-context";
import {
  nullableDriverValueDecoder,
  pgTextDecoder,
  pgNullDecoder,
} from "../../lib/db-structured-result";
import { nowDate } from "../../lib/time";
import { withSuggestionConsumeToken } from "./agent-suggestion-consumption-token";
import {
  readableWorkflows,
  visibleWorkflowCondition,
} from "./workflow-visibility";
import {
  activeFeedEvent,
  currentReminderCredits,
} from "./purchased-credit-expiry-feed.service";
import { builtInWorkflow } from "./builtin-workflows";

interface Owner {
  readonly orgId: string;
  readonly userId: string;
}
export function suggestionOwner(owner: Owner) {
  return and(
    eq(feedItems.orgId, owner.orgId),
    eq(feedItems.userId, owner.userId),
    eq(feedItems.type, "suggestion"),
  );
}
export const storedSuggestion$ = command(
  async ({ get }, owner: Owner, id: string, signal: AbortSignal) => {
    const [row] = await get(db$)
      .select()
      .from(feedItems)
      .where(and(suggestionOwner(owner), eq(feedItems.id, id)))
      .limit(1);
    signal.throwIfAborted();
    return row ? suggestionRow(row) : null;
  },
);
const recentSuggestionReceipts$ = command(
  async ({ get }, owner: Owner, signal: AbortSignal) => {
    const cutoff = new Date(nowDate().getTime() - SUGGESTION_RETENTION_MS);
    const rows = await get(db$)
      .select({
        id: feedItems.id,
        type: feedItems.type,
        priority: feedItems.priority,
        state: feedItems.state,
        createdAt: feedItems.createdAt,
        updatedAt: feedItems.updatedAt,
        expiresAt: feedItems.expiresAt,
      })
      .from(feedItems)
      .where(
        and(
          suggestionOwner(owner),
          ne(suggestionStatus, "active"),
          gt(feedItems.updatedAt, cutoff),
        ),
      )
      .orderBy(sql`${desc(feedItems.updatedAt)} NULLS LAST`, asc(feedItems.id))
      .limit(100);
    signal.throwIfAborted();
    return rows.map((row) => {
      return suggestionReceiptSchema.parse({
        ...row,
        content: null,
        createdAt: row.createdAt.toISOString(),
        updatedAt: row.updatedAt.toISOString(),
        expiresAt: row.expiresAt?.toISOString() ?? null,
      });
    });
  },
);

/** Resolve current descriptions for the same workflows the signed-in member can open. */
const feedAutomationDescriptions$ = command(
  async ({ get }, workflowIds: readonly string[], signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    if (auth.tokenType !== "session" || workflowIds.length === 0) {
      return new Map<string, string | null>();
    }
    const rows = await get(db$)
      .select({
        id: readableWorkflows.id,
        definitionName: readableWorkflows.officialDefinitionName,
        description: sql`coalesce(
          ${readableWorkflows.archivedOfficialSnapshot}#>>'{revision,definition,workflow,description}',
          ${readableWorkflows.description}
        )`.mapWith(nullableDriverValueDecoder(pgTextDecoder)),
      })
      .from(readableWorkflows)
      .where(
        and(
          eq(readableWorkflows.orgId, auth.orgId),
          inArray(readableWorkflows.id, workflowIds),
          visibleWorkflowCondition(auth.userId, readableWorkflows),
        ),
      );
    signal.throwIfAborted();
    return new Map(
      rows.map(({ id, description, definitionName }) => {
        return [
          id,
          builtInWorkflow(definitionName)?.description ?? description,
        ] as const;
      }),
    );
  },
);

/** Resolve the latest failed run's reason token for paused automations owned by the member. */
const feedAutomationLastFailureReasons$ = command(
  async (
    { get },
    owner: Owner,
    automationIds: readonly string[],
    signal: AbortSignal,
  ) => {
    const auth = get(organizationAuthContext$);
    if (auth.tokenType !== "session" || automationIds.length === 0) {
      return new Map<string, RunFailureReasonToken>();
    }
    const rows = await get(db$)
      .select({
        automationId: workflowAutomations.id,
        eventType: chatEvents.eventType,
        failureReason: chatEvents.failureReason,
      })
      .from(workflowAutomations)
      .innerJoin(
        chatEvents,
        and(
          eq(chatEvents.runId, workflowAutomations.lastRunId),
          eq(chatEvents.orgId, owner.orgId),
          eq(chatEvents.userId, owner.userId),
          chatEventTerminalPredicate(chatEvents.eventType),
        ),
      )
      .where(
        and(
          eq(workflowAutomations.orgId, owner.orgId),
          eq(workflowAutomations.ownerUserId, owner.userId),
          inArray(workflowAutomations.id, automationIds),
        ),
      );
    signal.throwIfAborted();
    return new Map(
      rows.flatMap(({ automationId, eventType, failureReason }) => {
        return eventType === "run.failed" &&
          failureReason !== null &&
          failureReason !== "unknown"
          ? ([[automationId, failureReason]] as const)
          : [];
      }),
    );
  },
);

// Native caches replay the displayed snapshot after storage expiry. Project in
// this response owner before signing; the route transform stays idempotent.
// Remove this pre-sign projection with the native transforms in #53163.
const projectNativeArtifactSuggestions$ = computed((get) => {
  const request = get(request$);
  const route = get(route$);
  return (
    selectClientResponseTransforms({
      transforms: [
        ...feedListArtifactTransforms,
        ...feedSummaryArtifactTransforms,
      ],
      client: request.header(CLIENT_TYPE_HEADER),
      version: request.header(CLIENT_VERSION_HEADER),
      method: route.method,
      path: route.path,
      status: 200,
    }).length > 0
  );
});

export const readActiveFeedCards$ = command(
  async (
    { get, set },
    owner: Owner,
    options: {
      readonly type?: "suggestion" | "event";
      readonly firstOnly?: boolean;
      readonly includeCreditExpiry: boolean;
    },
    signal: AbortSignal,
  ) => {
    const limit = options.firstOnly ? 1 : FEED_PAGE_SIZE;
    const at = nowDate();
    const rows = await get(db$)
      .select({
        ...getTableColumns(feedItems),
        remainingCredits: options.includeCreditExpiry
          ? currentReminderCredits
          : sql`NULL`.mapWith(pgNullDecoder),
      })
      .from(feedItems)
      .where(
        and(
          eq(feedItems.orgId, owner.orgId),
          eq(feedItems.userId, owner.userId),
          or(
            options.type !== "event" ? liveSuggestion(at) : undefined,
            options.type !== "suggestion"
              ? activeFeedEvent(at, options.includeCreditExpiry)
              : undefined,
          ),
        ),
      )
      .orderBy(
        sql`${desc(feedItems.priority)} NULLS LAST`,
        asc(feedItems.createdAt),
        asc(feedItems.id),
      )
      .limit(limit);
    signal.throwIfAborted();
    const projectArtifacts = get(projectNativeArtifactSuggestions$);
    const items = rows.map((row) => {
      if (row.type !== "suggestion") {
        return platformEventSchema.parse({
          ...row,
          type: "event",
          content:
            row.type === "purchased-credit-expiry"
              ? { ...row.content, remainingCredits: row.remainingCredits }
              : row.content,
          sourceType: "platform-event",
          createdAt: row.createdAt.toISOString(),
          updatedAt: row.updatedAt.toISOString(),
          expiresAt: row.expiresAt?.toISOString() ?? null,
        });
      }
      const suggestion = suggestionSchema.parse(suggestionRow(row));
      const item = withSuggestionConsumeToken(
        owner,
        projectArtifacts ? projectArtifactSuggestion(suggestion) : suggestion,
      );
      return { ...item, state: cardState(item.state) };
    });
    const pausedEvents = items.flatMap((item) => {
      return item.type === "event" &&
        item.content.eventType === "automation-disabled"
        ? [item.content]
        : [];
    });
    const [descriptions, failureReasons] = await Promise.all([
      set(
        feedAutomationDescriptions$,
        [
          ...new Set(
            pausedEvents.map((content) => {
              return content.workflowId;
            }),
          ),
        ],
        signal,
      ),
      set(
        feedAutomationLastFailureReasons$,
        owner,
        [
          ...new Set(
            pausedEvents.map((content) => {
              return content.automationId;
            }),
          ),
        ],
        signal,
      ),
    ]);
    signal.throwIfAborted();
    const cards = items.map((item) => {
      if (
        item.type !== "event" ||
        item.content.eventType !== "automation-disabled"
      ) {
        return item;
      }
      const description = descriptions.get(item.content.workflowId)?.trim();
      const lastFailureReason = failureReasons.get(item.content.automationId);
      return description || lastFailureReason
        ? {
            ...item,
            content: {
              ...item.content,
              ...(description ? { automationDescription: description } : {}),
              ...(lastFailureReason ? { lastFailureReason } : {}),
            },
          }
        : item;
    });
    return { items: cards };
  },
);

export const readFeedItems$ = command(
  async (
    { set },
    owner: Owner,
    type: "suggestion" | "event" | undefined,
    includeCreditExpiry: boolean,
    signal: AbortSignal,
  ) => {
    const [page, receipts] = await Promise.all([
      set(readActiveFeedCards$, owner, { type, includeCreditExpiry }, signal),
      type === "event" ? [] : set(recentSuggestionReceipts$, owner, signal),
    ]);
    signal.throwIfAborted();
    return {
      status: 200 as const,
      body: {
        items: page.items,
        receipts: receipts.map((receipt) => {
          return { ...receipt, state: cardState(receipt.state) };
        }),
      },
    };
  },
);
export const readSuggestionManagement$ = command(
  async (
    { get, set },
    owner: Owner,
    after: string | undefined,
    signal: AbortSignal,
  ) => {
    const rows = await get(db$)
      .select()
      .from(feedItems)
      .where(
        and(
          suggestionOwner(owner),
          liveSuggestion(nowDate()),
          after ? gt(feedItems.id, after) : undefined,
        ),
      )
      .orderBy(asc(feedItems.id))
      .limit(101);
    signal.throwIfAborted();
    const page = rows.slice(0, 100);
    const suggestions = page.map((row) => {
      return withSuggestionConsumeToken(
        owner,
        suggestionSchema.parse(suggestionRow(row)),
      );
    });
    const receipts = after
      ? []
      : await set(recentSuggestionReceipts$, owner, signal);
    return {
      status: 200 as const,
      body: {
        items: suggestions,
        receipts,
        nextAfter: rows.length > 100 ? (page.at(-1)?.id ?? null) : null,
      },
    };
  },
);

export const readReflection$ = computed(async (get) => {
  const owner = get(organizationAuthContext$);
  const [row] = await get(db$)
    .select({
      content: memberReflections.content,
      lastUpdatedAt: memberReflections.lastUpdatedAt,
    })
    .from(memberReflections)
    .where(
      and(
        eq(memberReflections.orgId, owner.orgId),
        eq(memberReflections.userId, owner.userId),
        reflectionEnabled(memberReflections.orgId, memberReflections.userId),
      ),
    );
  return row
    ? { content: row.content, lastUpdatedAt: row.lastUpdatedAt.toISOString() }
    : null;
});
