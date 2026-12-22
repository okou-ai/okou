import { command, computed } from "ccstate";
import { and, asc, eq, exists, isNotNull, or, isNull, sql } from "drizzle-orm";
import { v5 as uuidv5 } from "uuid";
import {
  getSuggestionExpiresAt,
  suggestionSchema,
} from "@okouai/api-contracts/contracts/feed";
import type { OnboardingIndustry } from "@okouai/api-contracts/contracts/onboarding";
import {
  DEFAULT_USER_LOCALE,
  userLocaleSchema,
  type UserLocale,
} from "@okouai/api-contracts/validators/user-preferences";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import type { OnboardingSuggestionSource } from "@okouai/db/jsonb-contracts/onboarding-draft";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { connectors } from "@okouai/db/runtime/connector";
import { orgMembersMetadata } from "@okouai/db/runtime/org-members-metadata";
import {
  chatEventManualInputPredicate,
  chatEvents,
} from "@okouai/db/schema/chat-event";
import { feedItems } from "@okouai/db/schema/feed-item";
import { feedPreferences } from "@okouai/db/schema/feed-preference";
import { nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import { publishAgentSuggestionsChangedSafely } from "../external/realtime";
import { settle } from "../utils";
import { canonicalChatEventUserMessage } from "./canonical-chat-event-read.service";
import { userFeatureSwitchContext } from "./feature-switches.service";
import {
  isWorkspaceConnector,
  workspaceMcpOnly,
} from "./google-workspace-access";
import { memberConnectorAccountAllowedSql } from "./member-connector-account-access";
import { onboardingDraft } from "./onboarding-draft.service";
import { completedOnboardingCard } from "./onboarding-recommendation.service";
import {
  onboardingCardPreferences,
  onboardingCardSources,
  repeatsTask,
  type OnboardingCard,
} from "./onboarding-suggestion-context";
import { onboardingPreset } from "./onboarding-suggestion-copy";
import type { ProactiveScheduleOwner } from "./proactive-member-preferences.service";

interface Candidate {
  readonly card: OnboardingCard;
  readonly sources: readonly OnboardingSuggestionSource[];
  readonly threadId: string | null;
}

function firstManualTask(owner: ProactiveScheduleOwner) {
  return computed(async (get) => {
    const [task] = await get(db$)
      .select({ id: chatThreads.id, message: canonicalChatEventUserMessage() })
      .from(chatEvents)
      .innerJoin(chatThreads, eq(chatThreads.id, chatEvents.chatThreadId))
      .where(
        and(
          eq(chatEvents.orgId, owner.orgId),
          eq(chatEvents.userId, owner.userId),
          chatEventManualInputPredicate(
            chatEvents.eventType,
            chatEvents.contextType,
            chatEvents.userId,
            chatEvents.orgId,
          ),
          eq(chatEvents.eventType, "input.prompt"),
          isNotNull(chatEvents.runId),
          eq(chatThreads.orgId, owner.orgId),
          eq(chatThreads.userId, owner.userId),
          eq(chatThreads.hidden, false),
          eq(chatThreads.archived, false),
        ),
      )
      .orderBy(asc(chatEvents.createdAt), asc(chatEvents.id))
      .limit(1);
    const text = task?.message?.parts
      .flatMap((part) => {
        return part.type === "text" ? [part.text] : [];
      })
      .join(" ");
    return { threadId: task?.id ?? null, text: text ?? "" };
  });
}

type AvailableSource = OnboardingSuggestionSource & { readonly label: string };

function choosePreset(
  locale: UserLocale,
  selected: Exclude<OnboardingIndustry, "other"> | null,
  source: AvailableSource | undefined,
  threadId: string | null,
  tasks: readonly string[],
): Candidate {
  if (selected) {
    const card = onboardingPreset(locale, selected);
    if (!repeatsTask(card, tasks)) {
      return { card, sources: [], threadId: null };
    }
  }
  if (source) {
    const card = onboardingPreset(locale, { tool: source.label });
    if (card.title.length <= 120 && !repeatsTask(card, tasks)) {
      return { card, sources: [source], threadId: null };
    }
  }
  if (threadId) {
    return {
      card: onboardingPreset(locale, "followUp"),
      sources: [],
      threadId,
    };
  }
  return {
    card: onboardingPreset(locale, "starter"),
    sources: [],
    threadId: null,
  };
}

function stillAuthorized(
  sources: readonly OnboardingSuggestionSource[],
  available: readonly AvailableSource[],
  restrictWorkspace: boolean,
) {
  return (
    sources.length > 0 &&
    sources.every((source) => {
      return (
        !(isWorkspaceConnector(source.slug) && restrictWorkspace) &&
        available.some((current) => {
          return (
            current.id === source.id &&
            current.slug === source.slug &&
            current.revision === source.revision
          );
        })
      );
    })
  );
}

function matchingJob(
  owner: ProactiveScheduleOwner,
  industry: OnboardingIndustry | undefined,
) {
  const draft$ = onboardingDraft(owner);
  return computed(async (get) => {
    const answers = (await get(draft$))?.answers;
    const field = industry ?? answers?.industry;
    const jobId =
      answers?.industry === field ? answers?.recommendationJobId : null;
    const result =
      jobId && field
        ? await get(completedOnboardingCard(owner, jobId, field))
        : null;
    const edited = answers?.startingPromptDraft ?? "";
    const range = answers?.startingPromptOutput;
    // Saved drafts include output instructions, even though the editor displays
    // them as a separate format choice. Compare both the task and the full text.
    const prompts = [edited];
    if (range && range.start <= range.end && range.end <= edited.length) {
      prompts.push(edited.slice(0, range.start) + edited.slice(range.end));
    }
    return {
      selected: field === "other" ? null : (field ?? null),
      prompts,
      result,
    };
  });
}

function firstSuggestion(
  owner: ProactiveScheduleOwner,
  industry?: OnboardingIndustry,
) {
  const switches$ = userFeatureSwitchContext(owner.orgId, owner.userId);
  const preferences$ = onboardingCardPreferences(owner);
  const job$ = matchingJob(owner, industry);
  const task$ = firstManualTask(owner);
  const sources$ = onboardingCardSources(owner);
  return computed(async (get): Promise<Candidate | null> => {
    const features = await get(switches$);
    if (!isFeatureEnabled(FeatureSwitchKey.OnboardingForYou, features)) {
      return null;
    }
    const preferences = await get(preferences$);
    if (!preferences.enabled || preferences.delivery === false) {
      return null;
    }
    const { selected, prompts, result } = await get(job$);
    const task = await get(task$);
    const tasks = [...prompts, task.text, result?.firstPrompt ?? ""];
    // An unavailable catalog must not suppress an industry or task suggestion.
    const sources =
      result?.draft || !selected ? await settle(get(sources$)) : null;
    const available = sources?.ok ? sources.value : [];
    const generated = result?.draft;
    if (
      generated &&
      !repeatsTask(generated, tasks) &&
      stillAuthorized(generated.sources, available, workspaceMcpOnly(features))
    ) {
      return { card: generated, sources: generated.sources, threadId: null };
    }
    const locale =
      result?.locale ??
      userLocaleSchema.parse(preferences.locale ?? DEFAULT_USER_LOCALE);
    return choosePreset(locale, selected, available[0], task.threadId, tasks);
  });
}

// Same identity namespace as "okou feed identity". Visibility, expiry and
// consumption are owned by the normal suggestion lifecycle.
const SUGGESTION_NAMESPACE = "a91f53c8-1e9d-54d6-a3f9-9cda27e35e48";

function buildSuggestion(
  owner: ProactiveScheduleOwner,
  { card, threadId }: Candidate,
) {
  const timestamp = nowDate().toISOString();
  return suggestionSchema.parse({
    id: uuidv5(
      `onboarding:${owner.orgId}:${owner.userId}:first-suggestion`,
      SUGGESTION_NAMESPACE,
    ),
    type: "suggestion",
    priority: 0,
    state: { status: "active", selectedOptionId: null, feedbacks: [] },
    createdAt: timestamp,
    updatedAt: timestamp,
    expiresAt: new Date(
      getSuggestionExpiresAt({ updatedAt: timestamp }),
    ).toISOString(),
    content: {
      title: card.title,
      rationale: card.rationale,
      options: [
        {
          id: "prepare",
          label: card.label,
          description: "",
          threadId,
          draft: {
            draftUserMessage: {
              version: 1,
              parts: [{ type: "text", text: card.prompt }],
            },
            draftAttachments: null,
          },
        },
      ],
      customOption: {
        id: "custom",
        threadId,
        draft: {
          draftUserMessage: {
            version: 1,
            parts: [{ type: "feedback", quote: card.rationale, note: [] }],
          },
          draftAttachments: null,
        },
      },
    },
  });
}

export const deliverFirstSuggestion$ = command(
  async (
    { get, set },
    owner: ProactiveScheduleOwner,
    industry: OnboardingIndustry | undefined,
    signal: AbortSignal,
  ) => {
    const candidate = await get(firstSuggestion(owner, industry));
    signal.throwIfAborted();
    if (!candidate) {
      return;
    }
    const db = set(writeDb$);
    const item = buildSuggestion(owner, candidate);
    const member = orgMembersMetadata;
    // Recheck both delivery preferences and the exact source grants in the
    // publishing statement. A retry must never replace an existing receipt.
    const inserted = await db
      .insert(feedItems)
      .select(
        db
          .select({
            orgId: member.orgId,
            userId: member.userId,
            id: sql`${item.id}::uuid`.mapWith(feedItems.id).as("id"),
            type: sql`'suggestion'`.mapWith(feedItems.type).as("type"),
            priority: sql`${item.priority}::int`
              .mapWith(feedItems.priority)
              .as("priority"),
            content: sql`${sql.param(item.content, feedItems.content)}::jsonb`
              .mapWith(feedItems.content)
              .as("content"),
            state: sql`${sql.param(item.state, feedItems.state)}::jsonb`
              .mapWith(feedItems.state)
              .as("state"),
            createdAt: sql`${item.createdAt}::timestamptz`
              .mapWith(feedItems.createdAt)
              .as("created_at"),
            updatedAt: sql`${item.updatedAt}::timestamptz`
              .mapWith(feedItems.updatedAt)
              .as("updated_at"),
            expiresAt: sql`${item.expiresAt}::timestamptz`
              .mapWith(feedItems.expiresAt)
              .as("expires_at"),
            readAt: sql`null::timestamptz`
              .mapWith(feedItems.readAt)
              .as("read_at"),
          })
          .from(member)
          .leftJoin(
            feedPreferences,
            and(
              eq(feedPreferences.orgId, member.orgId),
              eq(feedPreferences.userId, member.userId),
            ),
          )
          .where(
            and(
              eq(member.orgId, owner.orgId),
              eq(member.userId, owner.userId),
              eq(member.proactiveSuggestionsEnabled, true),
              or(
                isNull(feedPreferences.suggestions),
                eq(feedPreferences.suggestions, true),
              ),
              ...candidate.sources.map((source) => {
                return exists(
                  db
                    .select({ id: connectors.id })
                    .from(connectors)
                    .where(
                      and(
                        eq(connectors.id, source.id),
                        eq(connectors.orgId, member.orgId),
                        eq(connectors.userId, member.userId),
                        eq(connectors.connectorSlug, source.slug),
                        eq(connectors.isDefault, true),
                        eq(connectors.needsReconnect, false),
                        eq(sql`${connectors.updatedAt}::text`, source.revision),
                        memberConnectorAccountAllowedSql(),
                      ),
                    ),
                );
              }),
            ),
          ),
      )
      .onConflictDoNothing();
    signal.throwIfAborted();
    if (inserted.rowCount) {
      await publishAgentSuggestionsChangedSafely(owner);
      signal.throwIfAborted();
    }
  },
);
