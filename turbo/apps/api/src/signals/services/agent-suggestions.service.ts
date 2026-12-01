import { proactiveRunReceipt$ } from "./proactive-run-context.service";
import {
  suggestionStatus,
  cardState,
  suggestionFeedbackEvents,
  liveSuggestion,
  retainedSuggestion,
  suggestionRow,
} from "./agent-suggestions-lifecycle";
import { randomUUID } from "node:crypto";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { suggestionFeedbacks } from "@okouai/api-contracts/contracts/suggestion-context";
import type { SuggestionPresetSelection } from "@okouai/api-contracts/contracts/chat-event-send";
import { serializeFeedbackNote } from "./chat-user-message.service";
import type { UserMessageDocument } from "@okouai/api-contracts/contracts/chat-threads";
import { canonicalChatEventUserMessage } from "./canonical-chat-event-read.service";
import { isDeepStrictEqual } from "node:util";
import { command, computed } from "ccstate";
import {
  and,
  arrayContains,
  eq,
  inArray,
  not,
  notExists,
  sql,
} from "drizzle-orm";
import { feedItems } from "@okouai/db/schema/feed-item";
import { agentRuns } from "@okouai/db/runtime/agent-run";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import {
  suggestionSchema,
  getSuggestionExpiresAt,
  type Suggestion,
  type SuggestionCreate,
  type SuggestionUpdate,
  type SuggestionConsume,
  type SuggestionFeedback,
  type SuggestionFeedbackRequest,
} from "@okouai/api-contracts/contracts/feed";
import { organizationAuthContext$ } from "../auth/auth-context";
import { db$, writeDb$, type Db } from "../external/db";
import {
  badRequestMessage,
  conflict,
  notFound,
  resourceUnavailable,
} from "../../lib/error";
import { nowDate } from "../../lib/time";
import { chatThreadOrganizationPredicate } from "./chat-thread-organization.service";
import { publishAgentSuggestionsChangedSafely } from "../external/realtime";
import {
  storedSuggestion$,
  suggestionOwner,
} from "./agent-suggestion-read.service";
import {
  hasValidSuggestionConsumeToken,
  customSuggestionContextVersion,
  withSuggestionConsumeToken,
} from "./agent-suggestion-consumption-token";
import { readFeedSources$ } from "./feed-sources.service";

interface Owner {
  readonly proactiveCardDelivery?: boolean;
  readonly userId: string;
  readonly orgId: string;
}
function scope(owner: Owner, id: string) {
  return and(suggestionOwner(owner), eq(feedItems.id, id));
}
function containsOption(optionId: string) {
  return optionId === "custom"
    ? sql`${feedItems.content}->'customOption'->>'id' = 'custom'`
    : sql`${feedItems.content}->'options' @> ${sql.param(JSON.stringify([{ id: optionId }]))}::jsonb`;
}
function feedbackIdentity(id: string) {
  return arrayContains(
    suggestionFeedbackEvents,
    sql`${sql.param(JSON.stringify([{ id }]))}::jsonb`,
  );
}
/** Feedback context is captured from the canonical card in the same write. */
type NewFeedback = Omit<SuggestionFeedback, "context">;
function feedbackInput(
  kind: SuggestionFeedback["kind"],
  id: string = randomUUID(),
  targetId: string | null = null,
  note = "",
): NewFeedback {
  return {
    id,
    kind,
    targetId,
    note,
    learnedAt: null,
    createdAt: nowDate().toISOString(),
  };
}
function storedFeedback(feedback: NewFeedback, optionId?: string | null) {
  const context =
    feedback.targetId === null
      ? sql`jsonb_build_object('title', ${feedItems.content}->'title', 'rationale', ${feedItems.content}->'rationale', 'optionLabel', (SELECT choice->'label' FROM jsonb_array_elements(${feedItems.content}->'options') AS choice WHERE choice->>'id' = ${optionId ?? ""} LIMIT 1))`
      : sql`(SELECT previous->'context' FROM jsonb_array_elements(${suggestionFeedbackEvents}) AS previous WHERE previous->>'id' = ${feedback.targetId} LIMIT 1)`;
  return sql`(${sql.param(JSON.stringify(feedback))}::jsonb || jsonb_build_object('context', ${context}))`;
}

// This persisted marker distinguishes atomic acceptance from a separate feed consume.
const presetInputFeedback = {
  kind: "option_selected",
  acceptedWithFirstInput: true,
} as const;

function hasPresetInputFeedback(eventId?: string) {
  const feedback = eventId
    ? { ...presetInputFeedback, id: eventId.toLowerCase() }
    : presetInputFeedback;
  return arrayContains(
    suggestionFeedbackEvents,
    sql`${sql.param(JSON.stringify([feedback]))}::jsonb`,
  );
}

/** A successful selection is the prerequisite of the chat's first input. */
export function selectSuggestionPresetSql(
  owner: Owner,
  { cardId, optionId }: SuggestionPresetSelection,
  eventId: string,
) {
  const at = nowDate();
  const feedback = {
    ...feedbackInput(presetInputFeedback.kind, eventId),
    ...presetInputFeedback,
  };
  const currentOption = sql`${feedItems.content}->'options' @> ${JSON.stringify(
    [{ id: optionId, threadId: null }],
  )}::jsonb`;
  return sql`UPDATE ${feedItems}
    SET state = ${feedItems.state} || jsonb_build_object(
      'status', 'consumed', 'selectedOptionId', ${optionId}::text,
      'feedbacks', ${suggestionFeedbackEvents} || jsonb_build_array(${storedFeedback(feedback, optionId)})
    ), updated_at = ${sql.param(at, feedItems.updatedAt)}
    WHERE ${and(
      scope(owner, cardId),
      liveSuggestion(at),
      currentOption,
      sql`jsonb_array_length(${suggestionFeedbackEvents}) < 100`,
      not(feedbackIdentity(eventId)),
    )}
    RETURNING ${feedItems.id}`;
}

export function suggestionPresetReceipt(
  owner: Owner,
  preset: SuggestionPresetSelection,
  threadId: string,
  eventId: string,
) {
  return computed(async (get) => {
    const [event] = await get(db$)
      .select({ createdAt: chatEvents.createdAt })
      .from(chatEvents)
      .innerJoin(chatThreads, eq(chatThreads.id, chatEvents.chatThreadId))
      .innerJoin(feedItems, scope(owner, preset.cardId))
      .where(
        and(
          eq(chatEvents.id, eventId),
          eq(chatEvents.chatThreadId, threadId),
          eq(chatEvents.eventType, "input.prompt"),
          eq(chatThreads.userId, owner.userId),
          chatThreadOrganizationPredicate(owner.orgId),
          eq(suggestionStatus, "consumed"),
          sql`${feedItems.state}->>'selectedOptionId' = ${preset.optionId}`,
          hasPresetInputFeedback(eventId),
        ),
      )
      .limit(1);
    return event?.createdAt;
  });
}

export const suggestionAccess$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    if (auth.tokenType === "agent") {
      const [run] = await get(db$)
        .select({
          triggerSource: agentRuns.triggerSource,
        })
        .from(agentRuns)
        .where(
          and(
            eq(agentRuns.id, auth.runId),
            eq(agentRuns.userId, auth.userId),
            eq(agentRuns.orgId, auth.orgId),
            eq(agentRuns.status, "running"),
          ),
        )
        .limit(1);
      signal.throwIfAborted();
      if (!run) {
        return resourceUnavailable(
          "Suggestions are available only to a running Okou session.",
        );
      }
      if (run.triggerSource === "proactive") {
        const receipt = await set(proactiveRunReceipt$, auth, signal);
        if (!receipt?.suggestionsEnabled || receipt.task === "learning") {
          return resourceUnavailable(
            "This proactive Run cannot maintain Suggestions.",
          );
        }
        return {
          orgId: auth.orgId,
          userId: auth.userId,
          proactiveCardDelivery: receipt.cardDeliveryEnabled === true,
        };
      }
    }
    return { userId: auth.userId, orgId: auth.orgId };
  },
);

const validateThread$ = command(
  async (
    { get },
    owner: Owner,
    threadId: string | null,
    signal: AbortSignal,
  ) => {
    if (threadId === null) {
      return null;
    }
    const [thread] = await get(db$)
      .select({ id: chatThreads.id })
      .from(chatThreads)
      .where(
        and(
          eq(chatThreads.id, threadId),
          eq(chatThreads.userId, owner.userId),
          chatThreadOrganizationPredicate(owner.orgId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return thread ? null : notFound("Thread not found");
  },
);

export const createSuggestion$ = command(
  async (
    { get, set },
    owner: Owner,
    input: SuggestionCreate,
    signal: AbortSignal,
  ) => {
    const sources = await get(readFeedSources$);
    signal.throwIfAborted();
    if (!(owner.proactiveCardDelivery ?? sources.suggestions)) {
      return resourceUnavailable(
        "New suggestion cards are turned off. Existing cards remain available.",
      );
    }
    for (const { threadId } of [
      ...input.content.options,
      input.content.customOption,
    ]) {
      const invalid = await set(validateThread$, owner, threadId, signal);
      if (invalid) {
        return invalid;
      }
    }
    const at = nowDate();
    const timestamp = at.toISOString();
    const expiresAt = new Date(
      getSuggestionExpiresAt({
        updatedAt: timestamp,
        expiresAt: input.expiresAt,
      }),
    ).toISOString();
    if (Date.parse(expiresAt) <= at.getTime()) {
      return badRequestMessage("Suggestion expiry must be in the future.");
    }
    const item = suggestionSchema.parse({
      ...input,
      expiresAt,
      state: { status: "active", selectedOptionId: null, feedbacks: [] },
      createdAt: timestamp,
      updatedAt: timestamp,
    });
    const [inserted] = await set(writeDb$)
      .insert(feedItems)
      .values({
        ...owner,
        id: item.id,
        type: item.type,
        state: item.state,
        priority: item.priority,
        content: item.content,
        createdAt: at,
        updatedAt: at,
        expiresAt: new Date(expiresAt),
      })
      .onConflictDoUpdate({
        target: [feedItems.orgId, feedItems.userId, feedItems.id],
        set: {
          state: item.state,
          priority: item.priority,
          content: item.content,
          createdAt: at,
          updatedAt: at,
          expiresAt: new Date(expiresAt),
          readAt: null,
        },
        setWhere: and(
          eq(feedItems.type, "suggestion"),
          not(retainedSuggestion(at)),
        ),
      })
      .returning();
    signal.throwIfAborted();
    if (inserted) {
      await publishAgentSuggestionsChangedSafely(owner);
      signal.throwIfAborted();
      return {
        status: 200 as const,
        body: withSuggestionConsumeToken(owner, item),
      };
    }
    const existing = await set(storedSuggestion$, owner, input.id, signal);
    if (
      existing?.content &&
      existing.state.status === "active" &&
      existing.content.title === input.content.title &&
      existing.content.rationale === input.content.rationale &&
      existing.priority === input.priority &&
      isDeepStrictEqual(existing.content.options, input.content.options) &&
      isDeepStrictEqual(
        existing.content.customOption,
        input.content.customOption,
      )
    ) {
      return {
        status: 200 as const,
        body: withSuggestionConsumeToken(owner, existing),
      };
    }
    return conflict(
      "Suggestion identity already exists with different content or has been consumed/removed. Update an active suggestion or use a new ID for a new action.",
    );
  },
);

const changeSuggestion$ = command(
  async (
    { set },
    owner: Owner,
    id: string,
    patch: SuggestionUpdate & {
      readonly status?: "consumed" | "removed";
      readonly selectedOptionId?: string | null;
      readonly feedback?: NewFeedback;
    },
    signal: AbortSignal,
  ) => {
    const at = nowDate();
    const timestamp = at.toISOString();
    const { feedback, status, selectedOptionId, priority, expiresAt, content } =
      patch;
    const [row] = await set(writeDb$)
      .update(feedItems)
      .set({
        content:
          content && Object.keys(content).length
            ? sql`${feedItems.content} || ${sql.param(JSON.stringify(content))}::jsonb`
            : undefined,
        priority,
        state: sql`${feedItems.state} || ${sql.param(
          JSON.stringify({
            ...(status === undefined ? {} : { status }),
            ...(selectedOptionId === undefined ? {} : { selectedOptionId }),
          }),
        )}::jsonb || jsonb_build_object('feedbacks', ${
          feedback
            ? sql`${suggestionFeedbackEvents} || jsonb_build_array(${storedFeedback(feedback, selectedOptionId)})`
            : suggestionFeedbackEvents
        })`,
        updatedAt: at,
        expiresAt:
          status === undefined
            ? new Date(
                getSuggestionExpiresAt({ updatedAt: timestamp, expiresAt }),
              )
            : undefined,
      })
      .where(
        and(
          scope(owner, id),
          feedback
            ? and(
                sql`jsonb_array_length(${suggestionFeedbackEvents}) < 100`,
                not(feedbackIdentity(feedback.id)),
              )
            : undefined,
          status === "consumed"
            ? eq(suggestionStatus, "active")
            : liveSuggestion(at),
          typeof selectedOptionId === "string"
            ? containsOption(selectedOptionId)
            : undefined,
        ),
      )
      .returning();
    signal.throwIfAborted();
    if (!row) {
      return null;
    }
    const result = suggestionSchema.parse(suggestionRow(row));
    await publishAgentSuggestionsChangedSafely(owner);
    signal.throwIfAborted();
    return result;
  },
);

export const updateSuggestion$ = command(
  async (
    { set },
    owner: Owner,
    id: string,
    input: SuggestionUpdate,
    signal: AbortSignal,
  ) => {
    if (
      input.expiresAt !== undefined &&
      Date.parse(input.expiresAt) <= nowDate().getTime()
    ) {
      return badRequestMessage("Suggestion expiry must be in the future.");
    }
    for (const { threadId } of [
      ...(input.content?.options ?? []),
      ...(input.content?.customOption ? [input.content.customOption] : []),
    ]) {
      const invalid = await set(validateThread$, owner, threadId, signal);
      if (invalid) {
        return invalid;
      }
    }
    const item = await set(changeSuggestion$, owner, id, input, signal);
    return item
      ? { status: 200 as const, body: withSuggestionConsumeToken(owner, item) }
      : conflict("Suggestion is unavailable or no longer active.");
  },
);
export const removeSuggestion$ = command(
  async ({ set }, owner: Owner, id: string, signal: AbortSignal) => {
    await set(changeSuggestion$, owner, id, { status: "removed" }, signal);
    return { status: 204 as const, body: undefined };
  },
);

const consumeCachedSuggestion$ = command(
  async (
    { set },
    owner: Owner,
    snapshot: Suggestion,
    action: {
      readonly optionId: string | null;
      readonly feedback: NewFeedback;
    },
    signal: AbortSignal,
  ) => {
    const { optionId, feedback } = action;
    const at = nowDate();
    const item = suggestionSchema.parse({
      ...snapshot,
      consumeToken: undefined,
      state: {
        ...snapshot.state,
        status: "consumed",
        selectedOptionId: optionId,
        feedbacks: [
          ...snapshot.state.feedbacks,
          {
            ...feedback,
            context: {
              title: snapshot.content.title,
              rationale: snapshot.content.rationale,
              optionLabel:
                snapshot.content.options.find((option) => {
                  return option.id === optionId;
                })?.label ?? null,
            },
          },
        ],
      },
      updatedAt: at.toISOString(),
    });
    const [inserted] = await set(writeDb$)
      .insert(feedItems)
      .values({
        ...owner,
        id: item.id,
        type: item.type,
        state: item.state,
        priority: item.priority,
        content: item.content,
        createdAt: new Date(item.createdAt),
        updatedAt: at,
        expiresAt: new Date(getSuggestionExpiresAt(snapshot)),
      })
      .onConflictDoUpdate({
        target: [feedItems.orgId, feedItems.userId, feedItems.id],
        set: {
          state: item.state,
          priority: item.priority,
          content: item.content,
          createdAt: new Date(item.createdAt),
          updatedAt: at,
          expiresAt: new Date(getSuggestionExpiresAt(snapshot)),
        },
        setWhere: and(
          eq(feedItems.type, "suggestion"),
          not(retainedSuggestion(at)),
        ),
      })
      .returning({ id: feedItems.id });
    signal.throwIfAborted();
    if (!inserted) {
      // Publication may have won after the first consume found no active card.
      // Consume its canonical value rather than replacing it with cached data.
      return await set(
        changeSuggestion$,
        owner,
        snapshot.id,
        { status: "consumed", selectedOptionId: optionId, feedback },
        signal,
      );
    }
    await publishAgentSuggestionsChangedSafely(owner);
    signal.throwIfAborted();
    return item;
  },
);

export const consumeSuggestion$ = command(
  async (
    { set },
    owner: Owner,
    id: string,
    input: SuggestionConsume,
    signal: AbortSignal,
  ) => {
    const { optionId, snapshot } = input;
    const feedback = feedbackInput(
      optionId === null ? "dismissed" : "option_selected",
    );
    if (optionId === "custom") {
      return conflict(
        "Send your question or direction to choose the custom option.",
      );
    }
    let item = await set(
      changeSuggestion$,
      owner,
      id,
      { status: "consumed", selectedOptionId: optionId, feedback },
      signal,
    );
    if (
      item === null &&
      snapshot?.id === id &&
      hasValidSuggestionConsumeToken(owner, snapshot) &&
      (optionId === null ||
        snapshot.content.options.some((option) => {
          return option.id === optionId;
        }))
    ) {
      item = await set(
        consumeCachedSuggestion$,
        owner,
        snapshot,
        { optionId, feedback },
        signal,
      );
    }
    return item
      ? {
          status: 200 as const,
          body: { ...item, state: cardState(item.state) },
        }
      : conflict("Suggestion or selected option is no longer available.");
  },
);

type FeedbackRequest = SuggestionFeedbackRequest & {
  readonly snapshot?: Suggestion;
};

const recordInitialSuggestionFeedback$ = command(
  async (
    { set },
    owner: Owner,
    id: string,
    input: FeedbackRequest,
    signal: AbortSignal,
  ) => {
    const feedback = feedbackInput(
      input.kind,
      input.id,
      input.targetId,
      input.note,
    );
    if (input.targetId !== null) {
      return badRequestMessage(
        "This feedback does not target an earlier response.",
      );
    }
    const [saved] = await set(writeDb$)
      .update(feedItems)
      .set({
        state: sql`${feedItems.state} || jsonb_build_object('status', 'consumed', 'selectedOptionId', NULL, 'feedbacks', ${suggestionFeedbackEvents} || jsonb_build_array(${storedFeedback(feedback)}))`,
        updatedAt: nowDate(),
      })
      .where(
        and(
          scope(owner, id),
          eq(suggestionStatus, "active"),
          sql`jsonb_array_length(${suggestionFeedbackEvents}) < 100`,
          not(feedbackIdentity(input.id)),
        ),
      )
      .returning({ id: feedItems.id });
    signal.throwIfAborted();
    if (saved) {
      await publishAgentSuggestionsChangedSafely(owner);
      signal.throwIfAborted();
      return { status: 200 as const, body: { restored: false } };
    }
    let changed: Suggestion | null = null;
    if (
      input.snapshot?.id === id &&
      hasValidSuggestionConsumeToken(owner, input.snapshot)
    ) {
      changed = await set(
        consumeCachedSuggestion$,
        owner,
        input.snapshot,
        { optionId: null, feedback },
        signal,
      );
    }
    if (changed) {
      return { status: 200 as const, body: { restored: false } };
    }
    const current = await set(storedSuggestion$, owner, id, signal);
    return current?.state.feedbacks.some((item) => {
      return (
        item.id === input.id &&
        item.kind === input.kind &&
        item.targetId === input.targetId &&
        item.note === input.note
      );
    })
      ? { status: 200 as const, body: { restored: false } }
      : conflict(
          "Suggestion is no longer available. Refresh your suggestions.",
        );
  },
);

const reviseSuggestionFeedback$ = command(
  async (
    { set },
    owner: Owner,
    id: string,
    revision: {
      readonly input: FeedbackRequest;
      readonly feedbacks: readonly SuggestionFeedback[];
    },
    signal: AbortSignal,
  ) => {
    const { input, feedbacks } = revision;
    const feedback = feedbackInput(
      input.kind,
      input.id,
      input.targetId,
      input.note,
    );
    const target = feedbacks.find((item) => {
      return item.id === input.targetId;
    });
    if (
      !target ||
      target.kind === "undo" ||
      target.kind === "reason" ||
      feedbacks.some((item) => {
        return item.kind === "undo" && item.targetId === input.targetId;
      })
    ) {
      return conflict("This feedback is no longer available to change.");
    }
    if (input.kind === "reason" && input.note.length === 0) {
      return badRequestMessage("Provide a reason to save.");
    }
    const snapshot = input.snapshot;
    const canRestore =
      input.kind === "undo" &&
      snapshot?.id === id &&
      hasValidSuggestionConsumeToken(owner, snapshot) &&
      getSuggestionExpiresAt(snapshot) > nowDate().getTime();
    // The preset already started a chat. Undoing feedback cannot reopen it.
    const restore = canRestore
      ? and(eq(suggestionStatus, "consumed"), not(hasPresetInputFeedback()))
      : sql`false`;
    const at = nowDate();
    const [row] = await set(writeDb$)
      .update(feedItems)
      .set({
        state: sql`${feedItems.state} || jsonb_build_object(
          'status', CASE WHEN ${restore} THEN 'active' ELSE ${suggestionStatus} END,
          'selectedOptionId', CASE WHEN ${restore} THEN NULL ELSE ${feedItems.state}->>'selectedOptionId' END,
          'feedbacks', ${suggestionFeedbackEvents} || jsonb_build_array(${storedFeedback(feedback)})
        )`,
        content: canRestore
          ? sql`CASE WHEN ${restore} THEN ${sql.param(JSON.stringify(snapshot.content))}::jsonb ELSE ${feedItems.content} END`
          : undefined,
        expiresAt: canRestore
          ? sql`CASE WHEN ${restore} THEN ${new Date(getSuggestionExpiresAt(snapshot)).toISOString()}::timestamptz ELSE ${feedItems.expiresAt} END`
          : undefined,
        updatedAt: at,
      })
      .where(
        and(
          scope(owner, id),
          sql`jsonb_array_length(${suggestionFeedbackEvents}) < 100`,
          feedbackIdentity(input.targetId ?? ""),
          not(feedbackIdentity(input.id)),
          sql`NOT EXISTS (SELECT 1 FROM jsonb_array_elements(${suggestionFeedbackEvents}) AS response WHERE response->>'kind' = 'undo' AND response->>'targetId' = ${input.targetId})`,
        ),
      )
      .returning({ status: suggestionStatus });
    signal.throwIfAborted();
    if (!row) {
      return conflict("The feedback changed. Refresh your suggestions.");
    }
    await publishAgentSuggestionsChangedSafely(owner);
    signal.throwIfAborted();
    return {
      status: 200 as const,
      body: { restored: row.status === "active" },
    };
  },
);

export const recordSuggestionFeedback$ = command(
  async (
    { set },
    owner: Owner,
    id: string,
    input: FeedbackRequest,
    signal: AbortSignal,
  ) => {
    if (input.kind !== "undo" && input.kind !== "reason") {
      return await set(
        recordInitialSuggestionFeedback$,
        owner,
        id,
        input,
        signal,
      );
    }
    const existing = await set(storedSuggestion$, owner, id, signal);
    const duplicate = existing?.state.feedbacks.find((feedback) => {
      return feedback.id === input.id;
    });
    if (duplicate && existing) {
      if (
        duplicate.kind !== input.kind ||
        duplicate.targetId !== input.targetId ||
        duplicate.note !== input.note
      ) {
        return conflict(
          "Feedback identity already exists with a different response.",
        );
      }
      return {
        status: 200 as const,
        body: { restored: existing.state.status === "active" },
      };
    }
    return await set(
      reviseSuggestionFeedback$,
      owner,
      id,
      { input, feedbacks: existing?.state.feedbacks ?? [] },
      signal,
    );
  },
);

function acceptedSuggestionMessageQuery(
  database: Db,
  owner: Owner,
  threadId: string,
  eventId: string,
) {
  return database
    .select({ document: canonicalChatEventUserMessage().as("document") })
    .from(chatEvents)
    .innerJoin(chatThreads, eq(chatThreads.id, chatEvents.chatThreadId))
    .where(
      and(
        eq(chatEvents.id, eventId),
        eq(chatEvents.chatThreadId, threadId),
        eq(chatThreads.userId, owner.userId),
        chatThreadOrganizationPredicate(owner.orgId),
      ),
    )
    .limit(1);
}

const acceptedSuggestionMessage$ = command(
  async (
    { set },
    owner: Owner,
    threadId: string,
    eventId: string,
    signal: AbortSignal,
  ) => {
    const [event] = await acceptedSuggestionMessageQuery(
      set(writeDb$),
      owner,
      threadId,
      eventId,
    );
    signal.throwIfAborted();
    return event?.document ?? null;
  },
);

export const validateSuggestionFollowup$ = command(
  async (
    { set },
    owner: Owner,
    input: {
      readonly threadId: string;
      readonly eventId: string;
      readonly document: UserMessageDocument;
    },
    signal: AbortSignal,
  ) => {
    const { threadId, eventId, document } = input;
    const feedbacks = suggestionFeedbacks(document);
    const ids = [
      ...new Set(
        feedbacks.map(({ context }) => {
          return context.suggestionId.toLowerCase();
        }),
      ),
    ];
    const database = set(writeDb$);
    const accepted = database
      .$with("accepted_suggestion_input")
      .as(acceptedSuggestionMessageQuery(database, owner, threadId, eventId));
    // An independent predicate lets PostgreSQL skip the card scan on replay.
    const cards = database
      .select()
      .from(feedItems)
      .where(
        and(
          suggestionOwner(owner),
          inArray(feedItems.id, ids),
          notExists(
            database
              .select({ document: accepted.document })
              .from(accepted)
              .where(sql`${accepted.document} <> 'null'::jsonb`),
          ),
        ),
      )
      .limit(ids.length)
      .as("suggestion_cards");
    const rows = await database
      .with(accepted)
      .select({
        acceptedDocument: accepted.document,
        suggestion: cards._.selectedFields,
      })
      .from(sql`(select 1) as suggestion_input`)
      .leftJoin(accepted, sql`true`)
      .leftJoin(cards, sql`true`);
    signal.throwIfAborted();
    // An accepted replay repairs its receipt from the saved message.
    const acceptedDocument = rows[0]?.acceptedDocument;
    if (acceptedDocument) {
      return { acceptedDocument };
    }
    const stored = new Map(
      rows.flatMap(({ suggestion }) => {
        return suggestion
          ? [[suggestion.id, suggestionRow(suggestion)] as const]
          : [];
      }),
    );
    for (const { context, part } of feedbacks) {
      const entry = stored.get(context.suggestionId.toLowerCase());
      const item =
        entry?.content && entry.state.status === "active" ? entry : null;
      // A saved quote is self-contained and can outlive its disposable card.
      // Retired or absent cards grant no new authority and keep their receipt.
      if (!item) {
        continue;
      }
      const submittedFiles = new Set(
        document.parts
          .filter((entry) => {
            return entry.type === "file";
          })
          .map((entry) => {
            return entry.fileId;
          }),
      );
      const savedQuote =
        item?.content.customOption.draft.draftUserMessage?.parts.find(
          (entry) => {
            return entry.type === "feedback";
          },
        );
      if (
        savedQuote?.type !== "feedback" ||
        savedQuote.quote !== part.quote ||
        (item.content.customOption.draft.draftAttachments ?? []).some(
          (file) => {
            return !submittedFiles.has(file.id);
          },
        ) ||
        customSuggestionContextVersion(item) !== context.contextVersion
      ) {
        return conflict(
          "This suggestion background has changed. Select its custom direction again to refresh the context, or remove the quote to continue with your own message. Your draft has been kept.",
        );
      }
    }
    return null;
  },
);

/** Recoverable on an explicit replay of the accepted input; never consumes on prepare. */
export const recordAcceptedSuggestionFollowup$ = command(
  async (
    { set },
    owner: Owner,
    {
      threadId,
      eventId,
      acceptedDocument,
    }: {
      readonly threadId: string;
      readonly eventId: string;
      readonly acceptedDocument?: UserMessageDocument;
    },
    signal: AbortSignal,
  ) => {
    const document =
      acceptedDocument ??
      (await set(acceptedSuggestionMessage$, owner, threadId, eventId, signal));
    if (!document) {
      throw new Error("Accepted suggestion input is unavailable");
    }
    for (const { context, part } of suggestionFeedbacks(document)) {
      await set(
        changeSuggestion$,
        owner,
        context.suggestionId,
        {
          status: "consumed",
          selectedOptionId: "custom",
          feedback: {
            ...feedbackInput("custom_sent", eventId),
            choice: serializeFeedbackNote(part.note, (template) => {
              return template.titleSnapshot;
            }),
          },
        },
        signal,
      );
    }
  },
);
