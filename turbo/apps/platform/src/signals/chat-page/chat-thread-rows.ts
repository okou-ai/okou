import {
  command,
  computed,
  state,
  type Command,
  type Computed,
  type State,
} from "ccstate";
import {
  chatThreadDateDividers,
  type ChatDateDivider,
  type ChatDateDividerFormats,
} from "../../lib/chat-thread-date-dividers.ts";
import { equalArrays } from "../../lib/equality.ts";
import {
  monthDayFormat$,
  monthDayYearFormat$,
  relativeTimeFormat$,
} from "../locale-formatters.ts";
import type { ChatEventGroup, EnrichedChatEvent } from "./chat-event.ts";
import {
  isRenderableAssistantEvent,
  rendersUserBubble,
} from "./chat-event-display.ts";
import { chatEventGroupKeys } from "./chat-event-group-keys.ts";
import type { ThreadScrollPosition } from "./chat-thread-scroll.ts";
import {
  modelChangesByEventId,
  sameRunModelChange,
  type RunModelChange,
} from "./run-model-changes.ts";
import {
  buildRunWorkFolding,
  type RunWorkSection,
} from "./run-work-folding.ts";

/**
 * One rendered transcript row: a group after queued input left for the queue
 * bar and run work folded behind its anchor, plus the row-level facts that
 * depend on its neighbours.
 */
export interface ChatThreadRowModel {
  readonly group: ChatEventGroup;
  readonly runWorkSection: RunWorkSection | null;
  readonly statusTailCount: number;
  /** The previous row on screen ends with a user bubble to stack against. */
  readonly stackFirstOnPrevious: boolean;
  /** The run status row (thinking or finished) renders in this row. */
  readonly holdsStatusRow: boolean;
  readonly animateAvatar: boolean;
  readonly dateDividers: ReadonlyMap<string, ChatDateDivider>;
  readonly modelChanges: ReadonlyMap<string, RunModelChange>;
}

export interface ChatThreadRowSignals {
  readonly model$: Computed<ChatThreadRowModel>;
  /** The row's folded run work is open, by the reader or the held position. */
  readonly runWorkExpanded$: Computed<boolean>;
  readonly toggleRunWorkExpanded$: Command<void, [string]>;
}

interface ChatThreadRow extends ChatThreadRowSignals {
  readonly internalModel$: State<ChatThreadRowModel>;
}

interface ChatThreadRowDraft {
  readonly key: string;
  readonly model: ChatThreadRowModel;
}

type RunWorkArtifactCard = RunWorkSection["remainingArtifactCards"][number];

/** Rows without the status row read these instead of the run's status. */
export const idleThinkingIndicatorsShown$ = computed((): Promise<boolean> => {
  return Promise.resolve(false);
});

export const idleRunFinished$ = computed((): Promise<boolean> => {
  return Promise.resolve(false);
});

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return[].model.group.question.grant.duration$
function buildChatThreadRowDrafts(
  activeGroups: readonly ChatEventGroup[],
  pageByEvent: ReadonlyMap<string, number> | undefined,
  dateDividerFormats: ChatDateDividerFormats,
  includesTail: boolean,
  hasLaterReply: boolean,
): ChatThreadRowDraft[] {
  const modelChanges = modelChangesByEventId(activeGroups);
  const runWorkFolding = buildRunWorkFolding(
    activeGroups,
    pageByEvent,
    includesTail,
  );
  const groups = runWorkFolding.visibleGroups;
  const { sectionsByAnchorEventId } = runWorkFolding;
  const { statusRowOwnerId, tailGroup, tailCount } = runWorkFolding;
  let latestAssistant: ChatEventGroup | undefined;
  let previousBubble = false;
  const stackOnPrevious: boolean[] = [];
  // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return[].userMessageRenderDocument.voicePlayer.elapsed$
  const timelineEvents = groups.flatMap((group) => {
    stackOnPrevious.push(previousBubble);
    if (group.role === "user") {
      // Workflow cards alone do not break a visible bubble stack.
      if (!group.events.some(rendersUserBubble)) {
        return [];
      }
      previousBubble = true;
      return group.events;
    }
    const first =
      group.events.find(isRenderableAssistantEvent) ??
      (sectionsByAnchorEventId.has(group.beginEventId)
        ? group.events[0]
        : undefined);
    if (!hasLaterReply && (first || group.beginEventId === statusRowOwnerId)) {
      latestAssistant = group;
    }
    // A bookkeeping-only row doesn't break the stack.
    if (!first) {
      return [];
    }
    previousBubble = false;
    return [first];
  });
  const dateDividers = chatThreadDateDividers(
    timelineEvents,
    dateDividerFormats,
  );
  const keys = chatEventGroupKeys(groups, runWorkFolding);
  // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.model.group.question.grant.duration$
  return groups.map((group, index) => {
    return {
      key: keys[index]!,
      model: {
        group,
        runWorkSection: sectionsByAnchorEventId.get(group.beginEventId) ?? null,
        statusTailCount: group === tailGroup ? tailCount : 0,
        stackFirstOnPrevious: stackOnPrevious[index]!,
        holdsStatusRow: group.beginEventId === statusRowOwnerId,
        animateAvatar: group === latestAssistant,
        dateDividers,
        modelChanges,
      },
    };
  });
}

// ---------------------------------------------------------------------------
// Structural sharing: a rebuilt row keeps every object whose fields are
// unchanged, so a row whose content did not change keeps its model identity.
// ---------------------------------------------------------------------------

function sameFields(previous: object, next: object): boolean {
  const nextFields = new Map(Object.entries(next));
  const previousFields = Object.entries(previous);
  return (
    previousFields.length === nextFields.size &&
    previousFields.every(([key, value]) => {
      return nextFields.has(key) && Object.is(nextFields.get(key), value);
    })
  );
}

function sameArtifactCard(
  previous: RunWorkArtifactCard,
  next: RunWorkArtifactCard,
): boolean {
  const { tree: previousTree, ...previousFields } = previous;
  const { tree: nextTree, ...nextFields } = next;
  return (
    sameFields(previousFields, nextFields) &&
    equalArrays(previousTree.children, nextTree.children)
  );
}

function reuseItems<T>(
  previous: readonly T[] | undefined,
  next: readonly T[],
): readonly T[] {
  return previous !== undefined && equalArrays(previous, next)
    ? previous
    : next;
}

function reconcileMap<T>(
  previous: ReadonlyMap<string, T> | undefined,
  next: ReadonlyMap<string, T>,
  sameValue: (previous: T, next: T) => boolean,
): ReadonlyMap<string, T> {
  if (previous === undefined || previous.size !== next.size) {
    return next;
  }
  for (const [key, value] of next) {
    const previousValue = previous.get(key);
    if (previousValue === undefined || !sameValue(previousValue, value)) {
      return next;
    }
  }
  return previous;
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return<ReadonlyMap>.userMessageRenderDocument.voicePlayer.elapsed$
function rowEventsById(
  models: readonly ChatThreadRowModel[],
): ReadonlyMap<string, EnrichedChatEvent> {
  const events = new Map<string, EnrichedChatEvent>();
  for (const model of models) {
    for (const event of model.group.events) {
      events.set(event.id, event);
    }
    for (const event of model.runWorkSection?.hiddenEvents ?? []) {
      events.set(event.id, event);
    }
  }
  return events;
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.userMessageRenderDocument.voicePlayer.elapsed$
function reuseEvent(
  previousEvents: ReadonlyMap<string, EnrichedChatEvent>,
  event: EnrichedChatEvent,
): EnrichedChatEvent {
  const previous = previousEvents.get(event.id);
  return previous !== undefined && sameFields(previous, event)
    ? previous
    : event;
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.question.grant.duration$
function reconcileGroup(
  previous: ChatEventGroup | undefined,
  next: ChatEventGroup,
  previousEvents: ReadonlyMap<string, EnrichedChatEvent>,
): ChatEventGroup {
  // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.userMessageRenderDocument.voicePlayer.elapsed$
  const events = next.events.map((event) => {
    return reuseEvent(previousEvents, event);
  });
  const candidate =
    previous !== undefined && equalArrays(previous.events, events)
      ? { ...next, events: previous.events }
      : { ...next, events };
  return previous !== undefined && sameFields(previous, candidate)
    ? previous
    : candidate;
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.hiddenEvents[].userMessageRenderDocument.voicePlayer.elapsed$
function reconcileRunWorkSection(
  previous: RunWorkSection | null | undefined,
  next: RunWorkSection | null,
  previousEvents: ReadonlyMap<string, EnrichedChatEvent>,
): RunWorkSection | null {
  if (next === null) {
    return null;
  }
  // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.userMessageRenderDocument.voicePlayer.elapsed$
  const hiddenEvents = next.hiddenEvents.map((event) => {
    return reuseEvent(previousEvents, event);
  });
  const remainingArtifactCards = next.remainingArtifactCards.map(
    (card, index) => {
      const previousCard = previous?.remainingArtifactCards[index];
      return previousCard !== undefined && sameArtifactCard(previousCard, card)
        ? previousCard
        : card;
    },
  );
  const candidate: RunWorkSection = {
    ...next,
    hiddenEvents: reuseItems(previous?.hiddenEvents, hiddenEvents),
    remainingActionCards: reuseItems(
      previous?.remainingActionCards,
      next.remainingActionCards,
    ),
    remainingArtifactCards: reuseItems(
      previous?.remainingArtifactCards,
      remainingArtifactCards,
    ),
  };
  return previous && sameFields(previous, candidate) ? previous : candidate;
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.group.question.grant.duration$
function reconcileRowModel(
  previous: ChatThreadRowModel | undefined,
  next: ChatThreadRowModel,
  previousEvents: ReadonlyMap<string, EnrichedChatEvent>,
): ChatThreadRowModel {
  const candidate: ChatThreadRowModel = {
    ...next,
    group: reconcileGroup(previous?.group, next.group, previousEvents),
    runWorkSection: reconcileRunWorkSection(
      previous?.runWorkSection,
      next.runWorkSection,
      previousEvents,
    ),
  };
  return previous !== undefined && sameFields(previous, candidate)
    ? previous
    : candidate;
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.internalModel$
function createChatThreadRow(
  model: ChatThreadRowModel,
  scrollTargetEventId$: Computed<string | null>,
): ChatThreadRow {
  const internalModel$ = state(model);
  // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.group.question.grant.duration$
  const model$ = computed((get) => {
    return get(internalModel$);
  });
  const expandedKey$ = state<string | null>(null);
  const toggleRunWorkExpanded$ = command(({ get, set }, key: string) => {
    set(expandedKey$, get(expandedKey$) === key ? null : key);
  });
  const runWorkExpanded$ = computed((get): boolean => {
    const section = get(model$).runWorkSection;
    if (section === null) {
      return false;
    }
    if (get(expandedKey$) === section.key) {
      return true;
    }
    // A held reading position inside folded work keeps that work open.
    const targetEventId = get(scrollTargetEventId$);
    return (
      targetEventId !== null &&
      section.hiddenEvents.some((event) => {
        return event.id === targetEventId;
      })
    );
  });
  return { internalModel$, model$, runWorkExpanded$, toggleRunWorkExpanded$ };
}

/**
 * The render window's rows with stable signal identities. Rows are derived
 * from the window in `computed`; `syncVisibleRows$` reconciles that
 * derivation into the rows, so the list changes when rows are added, removed
 * or reordered, and each row changes only when its own content does.
 *
 * The render window syncs after every write that changes it or its prepared
 * resources. Retained rows keep their identity when the window slides.
 */
// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.visibleRows$.result[].model$.result.group.question.grant.duration$
export function createChatThreadRows({
  syncRun$,
  includesTail$,
  hasLaterReply$,
  pageByEvent$,
  renderedGroups$,
  threadScrollPosition$,
}: {
  readonly syncRun$: Command<void, [boolean]>;
  readonly includesTail$: Computed<boolean>;
  readonly hasLaterReply$: Computed<boolean>;
  readonly pageByEvent$: Computed<ReadonlyMap<string, number> | undefined>;
  readonly renderedGroups$: Computed<readonly ChatEventGroup[]>;
  readonly threadScrollPosition$: Computed<ThreadScrollPosition | null>;
}) {
  // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return[].model.group.question.grant.duration$
  const rowDrafts$ = computed((get): ChatThreadRowDraft[] => {
    return buildChatThreadRowDrafts(
      get(renderedGroups$),
      get(pageByEvent$),
      {
        relative: get(relativeTimeFormat$),
        monthDay: get(monthDayFormat$),
        monthDayYear: get(monthDayYearFormat$),
      },
      get(includesTail$),
      get(hasLaterReply$),
    );
  });
  const scrollTargetEventId$ = computed((get): string | null => {
    return get(threadScrollPosition$)?.targetEventId ?? null;
  });
  const internalRowsByKey$ = state<ReadonlyMap<string, ChatThreadRow>>(
    new Map(),
  );
  const internalVisibleRows$ = state<readonly ChatThreadRow[]>([]);
  // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return[].model$.result.group.question.grant.duration$
  const visibleRows$ = computed((get): readonly ChatThreadRowSignals[] => {
    return get(internalVisibleRows$);
  });

  const syncVisibleRows$ = command(({ get, set }): void => {
    const drafts = get(rowDrafts$);
    const previousRows = get(internalVisibleRows$);
    // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.group.question.grant.duration$
    const previousModels = previousRows.map((row) => {
      return get(row.internalModel$);
    });
    const previousEvents = rowEventsById(previousModels);
    // Every draft shares the window's divider and model-change maps.
    const firstDraft = drafts[0]?.model;
    const dateDividers =
      firstDraft === undefined
        ? undefined
        : reconcileMap(
            previousModels[0]?.dateDividers,
            firstDraft.dateDividers,
            sameFields,
          );
    const modelChanges =
      firstDraft === undefined
        ? undefined
        : reconcileMap(
            previousModels[0]?.modelChanges,
            firstDraft.modelChanges,
            sameRunModelChange,
          );
    const rowsByKey = get(internalRowsByKey$);

    // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.internalModel$
    const rows = drafts.map(({ key, model }) => {
      const existing = rowsByKey.get(key);
      const previous = existing ? get(existing.internalModel$) : undefined;
      const next = reconcileRowModel(
        previous,
        {
          ...model,
          dateDividers: dateDividers ?? model.dateDividers,
          modelChanges: modelChanges ?? model.modelChanges,
        },
        previousEvents,
      );
      if (!existing) {
        return createChatThreadRow(next, scrollTargetEventId$);
      }
      if (next !== previous) {
        set(existing.internalModel$, next);
      }
      return existing;
    });
    if (!equalArrays(previousRows, rows)) {
      set(
        internalRowsByKey$,
        new Map(
          // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return[].internalModel$
          drafts.map(({ key }, i) => {
            return [key, rows[i]!] as const;
          }),
        ),
      );
      set(internalVisibleRows$, rows);
    }
    // A queued input can acquire a run without changing any visible row keys.
    set(syncRun$, get(includesTail$));
  });

  return { visibleRows$, syncVisibleRows$ };
}
