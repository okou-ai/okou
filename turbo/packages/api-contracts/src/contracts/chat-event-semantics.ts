import {
  chatEventCompatibilityRole,
  isChatInputEventType,
} from "./chat-events";
import type { ClientChatEvent as PersistedChatEvent } from "./chat-threads";

type UnsequencedChatEvent<T> = T extends unknown
  ? Omit<T, "seqId"> & { readonly seqId?: never }
  : never;

// Local optimistic events use the same business shape without server ordering.
// Persisted-only callers retain their required seqId through the overload below.
type ChatEvent = (
  PersistedChatEvent | UnsequencedChatEvent<PersistedChatEvent>
) & {
  readonly optimisticUserMessageAssociation?: "run" | "queue";
};

export function isRecallControlEvent(
  event: ChatEvent,
): event is Extract<ChatEvent, { eventType: "control.revoke" }> {
  return event.eventType === "control.revoke";
}

export function isUsageEvent(
  event: ChatEvent,
): event is Extract<ChatEvent, { eventType: "usage.recorded" }> {
  return event.eventType === "usage.recorded";
}

export function isInterruptControlEvent(
  event: ChatEvent,
): event is Extract<ChatEvent, { eventType: "control.interrupt" }> {
  return event.eventType === "control.interrupt";
}

function createInterruptedAssistantProjection(
  event: Extract<ChatEvent, { eventType: "control.interrupt" }>,
  runId: string,
): ChatEvent {
  const { interruptsRunId, ...rest } = event;
  void interruptsRunId;
  return {
    ...rest,
    eventType: "run.cancelled" as const,
    content: "Run cancelled",
    runId,
    runLifecycleEvent: "cancelled",
  };
}

export function isInterruptedAssistantCancellation(
  event: ChatEvent,
  interruptedRunIds: ReadonlySet<string>,
): boolean {
  const runId = event.runId;
  return (
    runId !== undefined &&
    event.eventType === "run.cancelled" &&
    interruptedRunIds.has(runId)
  );
}

export interface SemanticChatEventState<TEvent extends ChatEvent = ChatEvent> {
  readonly event: TEvent;
  readonly isQueued: boolean;
  readonly inputCreatedAt?: string;
  /** The first input a delivery replacement chain started from. */
  readonly inputOriginId?: string;
  readonly inputOriginSeqId?: number;
}

export interface SemanticChatEventGroup<
  T extends SemanticChatEventState = SemanticChatEventState,
> {
  readonly role: "user" | "assistant";
  readonly events: T[];
}

export interface SemanticChatGroups<
  T extends SemanticChatEventState = SemanticChatEventState,
> {
  readonly activeGroups: SemanticChatEventGroup<T>[];
  readonly allGroups: SemanticChatEventGroup<T>[];
}

function isHiddenSemanticChatEvent(
  event: ChatEvent,
  context: {
    readonly interruptedRunIds: ReadonlySet<string>;
    readonly automationInputIds: ReadonlySet<string>;
    readonly replacedIds: ReadonlySet<string>;
  },
): boolean {
  return (
    isRecallControlEvent(event) ||
    event.eventType === "input.budget" ||
    isInterruptedAssistantCancellation(event, context.interruptedRunIds) ||
    (event.eventType === "input.rejected" &&
      event.revokesEventId !== undefined &&
      context.automationInputIds.has(event.revokesEventId)) ||
    context.replacedIds.has(event.id)
  );
}

/** Derive visible semantic events from a complete ordered canonical history. */
export function semanticChatEventsFromChatEvents(
  events: readonly PersistedChatEvent[],
): SemanticChatEventState<PersistedChatEvent>[];
export function semanticChatEventsFromChatEvents(
  events: readonly ChatEvent[],
): SemanticChatEventState[];
export function semanticChatEventsFromChatEvents(
  events: readonly ChatEvent[],
): SemanticChatEventState[] {
  const interruptedRunIds = new Set<string>();
  const replacedIds = new Set<string>();
  const automationInputIds = new Set<string>();
  const origins = new Map<string, ChatEvent>();
  for (const event of events) {
    if (isInterruptControlEvent(event) && event.interruptsRunId) {
      interruptedRunIds.add(event.interruptsRunId);
    }
    if (event.revokesEventId) {
      replacedIds.add(event.revokesEventId);
    }
    if (event.eventType === "input.automation") {
      automationInputIds.add(event.id);
    }

    // Resolve submission times and origins before hiding replaced inputs.
    // Delivery appends a new event, but does not start another user-facing work
    // interval or another user turn.
    if (isChatInputEventType(event.eventType)) {
      const previous = event.revokesEventId
        ? origins.get(event.revokesEventId)
        : undefined;
      origins.set(event.id, previous ?? event);
    }
  }

  return events.flatMap((event): SemanticChatEventState[] => {
    if (
      isHiddenSemanticChatEvent(event, {
        interruptedRunIds,
        automationInputIds,
        replacedIds,
      })
    ) {
      return [];
    }
    if (isInterruptControlEvent(event) && event.interruptsRunId) {
      return [
        {
          event: createInterruptedAssistantProjection(
            event,
            event.interruptsRunId,
          ),
          isQueued: false,
        },
      ];
    }

    // User prompts always stay in the conversation, even before a run picks
    // them up. Only automation events without a run wait in the queue bar.
    const origin = origins.get(event.id);
    const isQueued =
      event.eventType === "input.automation" &&
      event.runId === undefined &&
      event.optimisticUserMessageAssociation !== "run";
    return [
      {
        event,
        isQueued,
        inputCreatedAt: origin?.createdAt,
        inputOriginId: origin?.id,
        inputOriginSeqId: origin?.seqId,
      },
    ];
  });
}

// Delivery can be confirmed after the answer is persisted. Only completion
// tells us that no later answer will follow those trailing prompts. Keep the
// earlier phases intact and move the answer only past prompts submitted first.
function placeFinalReplyAfterSteers<T extends SemanticChatEventState>(
  turn: T[],
) {
  let index = turn.length - 1;
  while (turn[index]?.event.eventType === "input.prompt") {
    index--;
  }
  const reply = turn[index];
  if (
    reply?.event.eventType !== "output.message" ||
    reply.event.seqId === undefined
  ) {
    return;
  }
  for (let i = index + 1; i < turn.length; i++) {
    const prompt = turn[i]!;
    if (
      prompt.inputOriginSeqId === undefined ||
      prompt.inputOriginSeqId >= reply.event.seqId
    ) {
      break;
    }
    turn[i - 1] = prompt;
    turn[i] = reply;
  }
}

export function orderSemanticEventsByRunTurn<T extends SemanticChatEventState>(
  events: readonly T[],
): T[] {
  const turns: T[][] = [];
  const byRun = new Map<string, T[]>();
  for (const item of events) {
    const runId = item.event.runId;
    const turn = runId === undefined ? undefined : byRun.get(runId);
    if (turn) {
      if (item.event.eventType === "run.completed") {
        placeFinalReplyAfterSteers(turn);
      }
      turn.push(item);
    } else {
      const next = [item];
      turns.push(next);
      if (runId !== undefined) {
        byRun.set(runId, next);
      }
    }
  }
  return turns.flat();
}

function groupSemanticEvents<T extends SemanticChatEventState>(
  events: readonly T[],
): SemanticChatEventGroup<T>[] {
  const groups: SemanticChatEventGroup<T>[] = [];
  let assistantRunId: string | undefined;
  for (const item of events) {
    const { runId, eventType } = item.event;
    const role = chatEventCompatibilityRole(eventType);
    const current = groups.at(-1);
    if (
      current?.role !== role ||
      (role === "assistant" &&
        assistantRunId !== undefined &&
        runId !== undefined &&
        runId !== assistantRunId)
    ) {
      groups.push({ role, events: [item] });
      assistantRunId = runId;
    } else {
      current.events.push(item);
      assistantRunId ??= runId;
    }
  }
  return groups;
}

export function groupSemanticChatEvents<T extends SemanticChatEventState>(
  semanticEvents: readonly T[],
): SemanticChatGroups<T> {
  const activeEvents: T[] = [];
  const queuedEvents: T[] = [];
  for (const semanticEvent of semanticEvents) {
    if (isUsageEvent(semanticEvent.event)) {
      continue;
    }
    if (
      chatEventCompatibilityRole(semanticEvent.event.eventType) === "user" &&
      semanticEvent.isQueued
    ) {
      queuedEvents.push(semanticEvent);
      continue;
    }
    activeEvents.push(semanticEvent);
  }
  const activeGroups = groupSemanticEvents(
    orderSemanticEventsByRunTurn(activeEvents),
  );
  return {
    activeGroups,
    allGroups: [...activeGroups, ...groupSemanticEvents(queuedEvents)],
  };
}
