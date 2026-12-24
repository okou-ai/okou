import type { Element, Root } from "hast";
import {
  chatEventCompatibilityRole,
  isChatInputEventType,
  isChatRunTerminalEventType,
} from "@okouai/api-contracts/contracts/chat-events";
import { readWorkflowRecap } from "@okouai/api-contracts/validators/workflow-recap";
import {
  chatEventDisplayError,
  isRenderableAssistantEvent,
} from "./chat-event-display.ts";
import type { ChatEventGroup, EnrichedChatEvent } from "./chat-event.ts";
import { isCancelledRunEvent } from "./chat-run-lifecycle.ts";
import type { MarkdownCardRef } from "./markdown-card-ref.ts";

export interface RunWorkSection {
  readonly key: string;
  readonly stepCount: number;
  /** Messages at the start of the group, before any status tail. */
  readonly resultCount: number;
  readonly hiddenEvents: readonly EnrichedChatEvent[];
  readonly remainingActionCards: readonly Element[];
  readonly remainingArtifactCards: readonly RunWorkArtifactCard[];
  readonly startTime: number;
  readonly endTime?: number;
}

type RunWorkArtifactCard = Extract<
  MarkdownCardRef,
  { readonly kind: "artifact" }
> & { readonly label?: string; readonly tree: Root };

export interface RunWorkFolding {
  readonly visibleGroups: ChatEventGroup[];
  readonly sectionsByAnchorEventId: Map<string, RunWorkSection>;
  readonly statusRowOwnerId: string | null;
  readonly tailGroup: ChatEventGroup | undefined;
  readonly tailCount: number;
}

function isRunWorkAssistantOutput(event: EnrichedChatEvent): boolean {
  return !isCancelledRunEvent(event) && isRenderableAssistantEvent(event);
}

function isRunWorkMessage(event: EnrichedChatEvent): boolean {
  return event.eventType === "output.message";
}

function artifactNodeText(node: Element): string {
  return node.children
    .map((child) => {
      if (child.type === "text") {
        return child.value;
      }
      return child.type === "element" ? artifactNodeText(child) : "";
    })
    .join("");
}

function artifactNodeLabel(node: Element): string | undefined {
  const label =
    node.tagName === "img" && typeof node.properties.alt === "string"
      ? node.properties.alt
      : artifactNodeText(node);
  const normalized = label.trim().replace(/\s+/g, " ");
  return normalized || undefined;
}

function artifactCardsInTree(
  tree: Root | undefined,
): readonly RunWorkArtifactCard[] {
  if (tree === undefined) {
    return [];
  }
  const cards: RunWorkArtifactCard[] = [];
  const visit = (node: Root | Element): void => {
    if (node.type === "element" && node.data?.card?.kind === "artifact") {
      const label = artifactNodeLabel(node);
      cards.push({
        ...node.data.card,
        ...(label === undefined ? {} : { label }),
        tree: { type: "root", children: [node] },
      });
      return;
    }
    for (const child of node.children) {
      if (child.type === "element") {
        visit(child);
      }
    }
  };
  visit(tree);
  return cards;
}

function foldedActionKey(
  card: MarkdownCardRef | undefined,
  url: string,
): string {
  // A repeated approval can have different callback wording in the final reply.
  return card?.kind === "remote-device-approval"
    ? `remote-device-approval:${card.signals.action.actionId}`
    : url;
}

// Only standalone card slots carry a URL. Keep the parsed nodes so the
// original controls, signals and any fallback link survive folding.
function remainingActionCards(
  messages: readonly EnrichedChatEvent[],
  results: readonly EnrichedChatEvent[],
): readonly Element[] {
  if (messages.length === results.length) {
    return [];
  }
  const cards = new Map<string, Element>();
  for (const message of messages) {
    for (const node of message.tree?.children ?? []) {
      if (node.type === "element" && node.data?.cardUrl !== undefined) {
        cards.set(foldedActionKey(node.data.card, node.data.cardUrl), node);
      }
    }
  }
  for (const result of results) {
    for (const node of result.tree?.children ?? []) {
      if (node.type === "element" && node.data?.cardUrl !== undefined) {
        cards.delete(foldedActionKey(node.data.card, node.data.cardUrl));
      }
    }
  }
  return [...cards.values()];
}

function remainingArtifactCards(
  outputMessages: readonly EnrichedChatEvent[],
): readonly RunWorkArtifactCard[] {
  if (outputMessages.length < 2) {
    return [];
  }
  const seenUrls = new Set(
    artifactCardsInTree(outputMessages.at(-1)?.tree).map((card) => {
      return card.signals.url;
    }),
  );
  const remaining: RunWorkArtifactCard[] = [];
  for (let i = 0; i < outputMessages.length - 1; i++) {
    for (const card of artifactCardsInTree(outputMessages[i]!.tree)) {
      const { url } = card.signals;
      if (!seenUrls.has(url)) {
        seenUrls.add(url);
        remaining.push(card);
      }
    }
  }
  return remaining;
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return[].question.grant.duration$
function groupEventsForRunWorkDisplay(
  events: readonly EnrichedChatEvent[],
  sections: ReadonlyMap<string, RunWorkSection>,
  pageByEvent: ReadonlyMap<string, number> | undefined,
): ChatEventGroup[] {
  const groups: ChatEventGroup[] = [];
  let lastGroupHoldsAnchor = false;
  for (const event of events) {
    const role = chatEventCompatibilityRole(event.eventType);
    const isAnchor = sections.has(event.id);
    const last = groups[groups.length - 1];
    // A group built around a work anchor renders that anchor, the work folded
    // behind it and its run's status tail. An event with no run identity
    // belongs to no run, so folding it in after the anchor would leave it with
    // nowhere to render. Runless output is a turn of its own: it opens its own
    // group, and keeps this run's work history and run identity off itself.
    const forceStandalone =
      isAnchor || (event.runId === undefined && lastGroupHoldsAnchor);

    // Hidden status events can leave adjacent prompts on different pages.
    // A page measures the full height of every row that starts on it.
    if (
      !forceStandalone &&
      last?.role === role &&
      pageByEvent?.get(last.beginEventId) === pageByEvent?.get(event.id)
    ) {
      last.events.push(event);
      continue;
    }

    groups.push({
      beginEventId: event.id,
      runModel: event.runModel,
      role,
      events: [event],
    });
    lastGroupHoldsAnchor = isAnchor;
  }
  return groups;
}

function firstRunIdForEvents(
  events: readonly EnrichedChatEvent[],
): string | undefined {
  return events.find((event) => {
    return event.runId !== undefined;
  })?.runId;
}

// Only annotate the fresh display groups. Usage belongs to the last visible
// response, feedback to the last message of a run with persisted text.
function markRunActions(
  groups: readonly ChatEventGroup[],
  feedback: Set<string>,
  sections: ReadonlyMap<string, RunWorkSection>,
): void {
  const usage = new Set<string>();
  for (let index = groups.length - 1; index >= 0; index--) {
    const group = groups[index]!;
    if (group.role !== "assistant") {
      continue;
    }
    const runId = firstRunIdForEvents(group.events);
    if (runId === undefined) {
      continue;
    }
    if (
      !usage.has(runId) &&
      (sections.has(group.beginEventId) ||
        group.events.some(isRenderableAssistantEvent))
    ) {
      group.showRunUsage = true;
      usage.add(runId);
    }
    if (feedback.has(runId) && group.events.some(isRunWorkMessage)) {
      group.responseFeedbackRunId = runId;
      feedback.delete(runId);
    }
  }
}

// A run work unit is one run's contiguous events, or one runless event.
interface RunPhase {
  readonly runId: string | undefined;
  readonly events: EnrichedChatEvent[];
  readonly unitStart: number;
  startTime: number | null;
  endTime: number | undefined;
}

function eventTime(phase: RunPhase, event: EnrichedChatEvent): number | null {
  const timestamp = Date.parse(event.inputCreatedAt ?? event.createdAt);
  return Number.isNaN(timestamp) ? null : Math.max(timestamp, phase.unitStart);
}

// Steering can split a run into several phases. Resolve saves across the run
// before choosing anchors, so older cards also stay out of history and shares.
function indexRunMessages(groups: readonly ChatEventGroup[]) {
  const feedback = new Set<string>();
  const latestRecaps = new Map<string, string>();
  const recaps = new Map<string, "visible" | "superseded">();
  for (const group of groups) {
    for (const event of group.events) {
      if (
        event.eventType !== "output.message" ||
        event.runId === undefined ||
        !event.content
      ) {
        continue;
      }
      if (event.seqId !== undefined) {
        feedback.add(event.runId);
      }
      const recap = readWorkflowRecap(event.content);
      if (!recap) {
        continue;
      }
      recaps.set(event.id, "visible");
      if (recap.workflowId !== undefined) {
        const key = `${event.runId}:${recap.workflowId}`;
        const previous = latestRecaps.get(key);
        if (previous !== undefined) {
          recaps.set(previous, "superseded");
        }
        latestRecaps.set(key, event.id);
      }
    }
  }
  return { feedback, recaps };
}

/** Each input starts a phase. Steering keeps the contiguous run's original clock. */
// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return[].events[].userMessageRenderDocument.voicePlayer.elapsed$
function runPhases(
  groups: readonly ChatEventGroup[],
  recaps: ReadonlyMap<string, "visible" | "superseded">,
): RunPhase[] {
  const phases: RunPhase[] = [];
  for (const group of groups) {
    for (const event of group.events) {
      if (recaps.get(event.id) === "superseded") {
        continue;
      }
      const runId =
        event.runId ??
        (event.eventType === "control.interrupt"
          ? event.interruptsRunId
          : undefined);
      const last = phases.at(-1);
      const current =
        runId !== undefined && last?.runId === runId ? last : undefined;
      let phase = current;
      if (!phase || isChatInputEventType(event.eventType)) {
        phase = {
          runId,
          events: [],
          unitStart: current?.unitStart ?? Date.parse(event.createdAt),
          startTime: null,
          endTime: undefined,
        };
        phases.push(phase);
      }
      phase.events.push(event);
      phase.startTime ??= eventTime(phase, event);
      if (
        event.runId !== undefined &&
        isChatRunTerminalEventType(event.eventType)
      ) {
        phase.endTime = eventTime(phase, event) ?? undefined;
      }
    }
  }
  boundPhasesByNextInput(phases);
  return phases;
}

function boundPhasesByNextInput(phases: readonly RunPhase[]): void {
  // A later input bounds the previous work even if a terminal arrives late.
  let nextInputTime: number | undefined;
  for (let i = phases.length - 1; i >= 0; i--) {
    const phase = phases[i]!;
    if (nextInputTime !== undefined) {
      phase.endTime =
        phase.endTime === undefined
          ? nextInputTime
          : Math.min(phase.endTime, nextInputTime);
    }
    const first = phase.events[0]!;
    if (isChatInputEventType(first.eventType)) {
      nextInputTime = eventTime(phase, first) ?? undefined;
    }
  }
}

function hasOnlyQuestion(event: EnrichedChatEvent): boolean {
  return (
    !!event.tree?.data?.question &&
    event.tree.children.every((node) => {
      return node.type === "text" && !node.value.trim();
    })
  );
}

function isStatusEvent(event: EnrichedChatEvent): boolean {
  return (
    isRenderableAssistantEvent(event) && Boolean(chatEventDisplayError(event))
  );
}

interface StatusTail {
  readonly events: readonly EnrichedChatEvent[];
  readonly question?: ChatEventGroup["question"];
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.currentTail.question.grant.duration$
function phaseContent(phase: readonly EnrichedChatEvent[]) {
  let latestQuestion: EnrichedChatEvent | undefined;
  const events = phase.filter((event) => {
    if (event.tree?.data?.question) {
      latestQuestion = event;
      return !hasOnlyQuestion(event);
    }
    return true;
  });
  const messages = events.filter(isRunWorkMessage);
  const anchor = messages.at(-1);
  const anchorIndex = anchor === undefined ? -1 : events.indexOf(anchor);
  const errors = events.slice(anchorIndex + 1).filter(isStatusEvent);
  // A question without prose still needs a row. Otherwise keep the
  // answer as the anchor and attach only the controls below its actions.
  const currentTail: StatusTail =
    errors.length || !latestQuestion
      ? { events: errors }
      : {
          events: anchor ? [] : [latestQuestion],
          question: latestQuestion.tree?.data?.question,
        };
  return { events, messages, anchor, anchorIndex, errors, currentTail };
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.question.grant.duration$
function attachStatusTail(groups: ChatEventGroup[], tail: StatusTail) {
  const group = groups.at(-1);
  if (group && tail.question) {
    group.question = tail.question;
  }
  return tail.events.length || tail.question ? group : undefined;
}

function statusRowOwner(
  groups: readonly ChatEventGroup[],
  anchorId: string | undefined,
  sections: ReadonlyMap<string, RunWorkSection>,
): string | null {
  if (anchorId !== undefined) {
    if (sections.has(anchorId)) {
      return anchorId;
    }
    const owner = groups.find((group) => {
      return group.events.some((event) => {
        return event.id === anchorId;
      });
    });
    if (owner) {
      return owner.beginEventId;
    }
  }
  const last = groups.at(-1);
  return last?.role === "assistant" ? last.beginEventId : null;
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.visibleGroups[].question.grant.duration$
export function buildRunWorkFolding(
  groups: readonly ChatEventGroup[],
  pageByEvent: ReadonlyMap<string, number> | undefined,
  includesTail = true,
): RunWorkFolding {
  const { feedback, recaps } = indexRunMessages(groups);
  const visibleEvents: EnrichedChatEvent[] = [];
  const sectionsByAnchorEventId = new Map<string, RunWorkSection>();
  let tail: StatusTail = { events: [] };
  let statusAnchor: string | undefined;
  for (const { runId, events: phase, startTime, endTime } of runPhases(
    groups,
    recaps,
  )) {
    const first = phase[0]!;
    const input = isChatInputEventType(first.eventType);
    const { events, messages, anchor, anchorIndex, errors, currentTail } =
      phaseContent(phase);
    if (includesTail && (input || phase.some(isRenderableAssistantEvent))) {
      statusAnchor = anchor?.id;
      tail = currentTail;
    }
    if (runId === undefined || !anchor || startTime === null) {
      for (const event of events) {
        if (!errors.includes(event)) {
          visibleEvents.push(event);
        }
      }
      continue;
    }
    if (input) {
      visibleEvents.push(first);
    }
    // Keep saved cards and the final reply in one answer. Work history
    // belongs above the first result, even when the confirmation arrives later.
    const results = messages.filter((message) => {
      return message === anchor || recaps.has(message.id);
    });
    visibleEvents.push(...results);
    sectionsByAnchorEventId.set(results[0]!.id, {
      key: `${runId}:${first.id}`,
      stepCount: messages.length - results.length,
      resultCount: results.length,
      hiddenEvents: events.slice(0, anchorIndex).filter((event) => {
        return !results.includes(event) && isRunWorkAssistantOutput(event);
      }),
      remainingActionCards: remainingActionCards(messages, results),
      remainingArtifactCards: remainingArtifactCards(messages),
      startTime,
      ...(endTime === undefined ? {} : { endTime }),
    });
  }
  // Attach the one current tail before the optional pending placeholder.
  visibleEvents.push(...tail.events);
  const visibleGroups = groupEventsForRunWorkDisplay(
    visibleEvents,
    sectionsByAnchorEventId,
    pageByEvent,
  );
  markRunActions(visibleGroups, feedback, sectionsByAnchorEventId);
  const tailGroup = attachStatusTail(visibleGroups, tail);
  const pendingGroup = groups.at(-1);
  if (pendingGroup?.events.length === 0) {
    visibleGroups.push(pendingGroup);
  }
  return {
    visibleGroups,
    sectionsByAnchorEventId,
    tailGroup,
    tailCount: tail.events.length,
    statusRowOwnerId:
      includesTail && !tailGroup
        ? statusRowOwner(visibleGroups, statusAnchor, sectionsByAnchorEventId)
        : null,
  };
}
