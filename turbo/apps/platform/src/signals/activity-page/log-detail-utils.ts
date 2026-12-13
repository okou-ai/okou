import type { AgentEvent } from "../okou-page/log-types.ts";
import { i18n } from "../../i18n/index.ts";
import { normalizeCodexEventsForGrouping } from "./codex-activity-normalizer.ts";
import { isNonArrayRecord, isRecord } from "../utils.ts";

const MAX_STRINGIFY_DEPTH = 32;
const MAX_STRINGIFY_ARRAY_ITEMS = 100;
const MAX_STRINGIFY_OBJECT_FIELDS = 100;
const MAX_DEDUPE_DEPTH = 64;
const MAX_DEDUPE_VALUES = 20_000;
const MAX_DEDUPE_STRING_LENGTH = 1_000_000;

/**
 * Normalizes tool result content to a string.
 * The API may return non-string values that need to be converted.
 */
function normalizeToolResultContent(content: unknown): string {
  if (typeof content === "string") {
    return content;
  }
  if (content === null || content === undefined) {
    return "";
  }
  return stringifyUnknownValue(content);
}

function quoteJsonString(value: string): string {
  return JSON.stringify(value);
}

function stringifyPrimitiveJsonValue(value: unknown): string | undefined {
  if (value === null) {
    return "null";
  }
  if (typeof value === "string") {
    return quoteJsonString(value);
  }
  if (typeof value === "number") {
    return Number.isFinite(value) ? String(value) : "null";
  }
  if (typeof value === "boolean") {
    return String(value);
  }
  if (typeof value === "bigint") {
    return quoteJsonString(value.toString());
  }
  return undefined;
}

function stringifyArrayJsonValue(
  value: unknown[],
  seen: WeakSet<object>,
  depth: number,
): string {
  const items: string[] = [];
  const itemCount = Math.min(value.length, MAX_STRINGIFY_ARRAY_ITEMS);
  for (let index = 0; index < itemCount; index += 1) {
    const descriptor = Object.getOwnPropertyDescriptor(value, String(index));
    const item =
      descriptor && "value" in descriptor
        ? stringifyUnknownJsonValue(descriptor.value, seen, depth + 1)
        : undefined;
    items.push(item ?? "null");
  }
  if (value.length > MAX_STRINGIFY_ARRAY_ITEMS) {
    items.push(
      quoteJsonString(
        i18n.t(
          ($) => {
            return $.activity.events.moreItems;
          },
          { count: value.length - MAX_STRINGIFY_ARRAY_ITEMS },
        ),
      ),
    );
  }
  return `[${items.join(",")}]`;
}

function stringifyObjectJsonValue(
  value: object,
  seen: WeakSet<object>,
  depth: number,
): string {
  const entries: string[] = [];
  let inspectedFields = 0;
  for (const key in value) {
    if (!Object.prototype.hasOwnProperty.call(value, key)) {
      continue;
    }
    if (inspectedFields >= MAX_STRINGIFY_OBJECT_FIELDS) {
      entries.push(
        `${quoteJsonString("...")}:${quoteJsonString(
          i18n.t(($) => {
            return $.activity.events.truncated;
          }),
        )}`,
      );
      break;
    }
    inspectedFields += 1;
    const descriptor = Object.getOwnPropertyDescriptor(value, key);
    if (!descriptor || !("value" in descriptor)) {
      continue;
    }
    const serialized = stringifyUnknownJsonValue(
      descriptor.value,
      seen,
      depth + 1,
    );
    if (serialized !== undefined) {
      entries.push(`${quoteJsonString(key)}:${serialized}`);
    }
  }
  return `{${entries.join(",")}}`;
}

function stringifyUnknownJsonValue(
  value: unknown,
  seen: WeakSet<object>,
  depth = 0,
): string | undefined {
  const primitive = stringifyPrimitiveJsonValue(value);
  if (primitive !== undefined) {
    return primitive;
  }

  if (value === null || typeof value !== "object") {
    return undefined;
  }

  if (seen.has(value)) {
    return quoteJsonString("[Circular]");
  }

  if (value instanceof Date) {
    return Number.isFinite(value.getTime())
      ? quoteJsonString(value.toISOString())
      : "null";
  }

  if (depth >= MAX_STRINGIFY_DEPTH) {
    return quoteJsonString("[MaxDepth]");
  }

  seen.add(value);
  const serialized = Array.isArray(value)
    ? stringifyArrayJsonValue(value, seen, depth)
    : stringifyObjectJsonValue(value, seen, depth);
  seen.delete(value);
  return serialized;
}

export function stringifyUnknownValue(value: unknown): string {
  if (typeof value === "string") {
    return value;
  }
  if (typeof value === "number" || typeof value === "boolean") {
    return String(value);
  }
  if (typeof value === "bigint") {
    return value.toString();
  }
  if (typeof value === "undefined") {
    return "undefined";
  }
  if (typeof value === "symbol") {
    return value.description ? `Symbol(${value.description})` : "Symbol()";
  }
  if (typeof value === "function") {
    return "[function]";
  }
  return stringifyUnknownJsonValue(value, new WeakSet()) ?? "[unserializable]";
}

/**
 * Only parseInspectLog feeds this comparison, before framework normalization.
 * JSON trees have no holes, getters or cycles. A missing eventData is distinct
 * from null, and numbers retain signed zero and overflow. Skip comparison
 * entirely when an event exceeds any of the existing work limits.
 */
function eventDedupeKey(event: AgentEvent): string | null {
  let count = 0;
  function encode(value: unknown, depth: number): string | null {
    count++;
    if (depth > MAX_DEDUPE_DEPTH || count > MAX_DEDUPE_VALUES) {
      return null;
    }
    if (typeof value === "string") {
      return value.length > MAX_DEDUPE_STRING_LENGTH
        ? null
        : JSON.stringify(value);
    }
    if (!isRecord(value)) {
      return Object.is(value, -0) ? "-0" : String(value);
    }
    const items: string[] = [];
    if (Array.isArray(value)) {
      if (value.length > MAX_DEDUPE_VALUES) {
        return null;
      }
      for (const item of value) {
        const encoded = encode(item, depth + 1);
        if (encoded === null) {
          return null;
        }
        items.push(encoded);
      }
      return `[${items.join(",")}]`;
    }
    const keys = Object.keys(value);
    if (keys.length > MAX_DEDUPE_VALUES) {
      return null;
    }
    for (const key of keys.sort()) {
      const encoded = encode(value[key], depth + 1);
      if (encoded === null) {
        return null;
      }
      items.push(`${JSON.stringify(key)}:${encoded}`);
    }
    return `{${items.join(",")}}`;
  }
  return encode(event, 0);
}

// ============ EVENT GROUP TYPES ============

interface TodoItem {
  content: string;
  status: string;
}

export interface ToolOperation {
  toolUseId: string;
  toolName: string;
  keyParam: string;
  input: Record<string, unknown>;
  result?: {
    content: string;
    isError: boolean;
    durationMs?: number;
    bytes?: number;
  };
}

export interface EventGroup {
  type: "system" | "assistant" | "result" | "todo";
  sequenceNumber: number;
  createdAt: string;
  thinkingBlocks?: string[];
  textBefore?: string;
  toolOperations?: ToolOperation[];
  // For "todo" type: current state of all tasks
  todoState?: TodoItem[];
  eventData: unknown;
  // For task system events: child groups from sub-agent
  childGroups?: EventGroup[];
}

export function eventGroupKey(group: EventGroup): string {
  return `${group.type}-${group.sequenceNumber}-${group.createdAt}`;
}

interface GroupEventsIntoGroupsOptions {
  framework?: string | null;
}

/**
 * Returns true if an event group should be shown.
 *
 * Claude Code emits a result event that repeats the final assistant text, so
 * Text-only assistant groups immediately before a non-empty result are
 * hidden. Other frameworks keep the assistant group as-is.
 */
function isVisibleEventGroup(
  group: EventGroup,
  nextGroup: EventGroup | undefined,
  framework?: string | null,
): boolean {
  if (group.type !== "assistant") {
    return true;
  }
  if (!nextGroup || nextGroup.type !== "result") {
    return true;
  }
  if (framework !== "claude-code") {
    return true;
  }
  const result = isNonArrayRecord(nextGroup.eventData)
    ? nextGroup.eventData.result
    : undefined;
  if (typeof result !== "string" || result.trim().length === 0) {
    return true;
  }
  return (
    (group.thinkingBlocks?.length ?? 0) > 0 ||
    (group.toolOperations?.length ?? 0) > 0
  );
}

const FALLBACK_CONTENT_SEQUENCE_OFFSET_SCALE = 1_000_000;

// ============ EVENT GROUPING ============

interface ToolResultMeta {
  bytes?: number | null;
  durationMs?: number | null;
  fallbackToolName?: string;
  fallbackInput?: Record<string, unknown>;
}

interface GroupingEventData {
  subtype?: string;
  parent_tool_use_id?: string;
  message?: {
    content: unknown[] | null;
  };
  tool_use_result?: ToolResultMeta;
  tools?: string[];
  agents?: string[];
  slash_commands?: string[];
  result?: string | null;
  is_error?: boolean;
}

/**
 * Shape of task-related system event data (task_started, task_notification, task_progress).
 */
interface TaskEventData extends GroupingEventData {
  task_id: string;
  // Present in task_started
  tool_use_id?: string;
  description?: string;
  // Present in task_notification
  status?: string;
  summary?: string;
  // Augmented in-place when a notification is merged into a started event
  task_status?: string;
  task_summary?: string;
  task_completed_at?: string;
}

interface PendingToolUse {
  operation: ToolOperation;
  parentToolUseId?: string;
}

function stringValue(value: unknown): string | undefined {
  return typeof value === "string" ? value : undefined;
}

export function isTaskEventData(data: unknown): data is TaskEventData {
  return isNonArrayRecord(data) && typeof data.task_id === "string";
}

function toTaskEventData(data: TaskEventData): TaskEventData {
  const subtype = stringValue(data.subtype);
  const status = stringValue(data.status);
  const summary = stringValue(data.summary);
  const notificationStatus =
    subtype === "task_notification" ? status : undefined;
  const notificationSummary =
    subtype === "task_notification" ? summary : undefined;
  return {
    task_id: data.task_id,
    subtype,
    tool_use_id: stringValue(data.tool_use_id),
    description: stringValue(data.description),
    status,
    summary,
    task_status: stringValue(data.task_status) ?? notificationStatus,
    task_summary: stringValue(data.task_summary) ?? notificationSummary,
    task_completed_at: stringValue(data.task_completed_at),
  };
}

function toGroupingEventData(data: unknown): GroupingEventData {
  return isNonArrayRecord(data) ? (data as GroupingEventData) : {};
}

function getEventContents(eventData: GroupingEventData): unknown[] {
  const contents = eventData.message?.content;
  return Array.isArray(contents) ? contents : [];
}

export function toStringList(value: unknown): string[] {
  if (!Array.isArray(value)) {
    return [];
  }
  return value.filter((item): item is string => {
    return typeof item === "string";
  });
}

function toToolResultMeta(value: unknown): ToolResultMeta | undefined {
  if (!isNonArrayRecord(value)) {
    return undefined;
  }

  const meta: ToolResultMeta = {};
  if (
    typeof value.bytes === "number" &&
    Number.isFinite(value.bytes) &&
    value.bytes >= 0
  ) {
    meta.bytes = value.bytes;
  }
  if (
    typeof value.durationMs === "number" &&
    Number.isFinite(value.durationMs) &&
    value.durationMs >= 0
  ) {
    meta.durationMs = value.durationMs;
  }
  if (typeof value.fallbackToolName === "string") {
    meta.fallbackToolName = value.fallbackToolName;
  }
  if (isNonArrayRecord(value.fallbackInput)) {
    meta.fallbackInput = value.fallbackInput;
  }
  return meta;
}

/**
 * Equal sequence numbers are adjacent after sorting. Keep the first copy of
 * each distinct event in arrival order, then spread that run over the gap to
 * the next sequence. The common unique case needs no keys or counters.
 */
function orderedEvents(events: AgentEvent[]): AgentEvent[] {
  const sorted = [...events].sort((a, b) => {
    return a.sequenceNumber - b.sequenceNumber;
  });
  const ordered: AgentEvent[] = [];
  let i = 0;
  while (i < sorted.length) {
    const first = sorted[i]!;
    const start = ordered.length;
    ordered.push(first);
    i++;
    if (sorted[i]?.sequenceNumber !== first.sequenceNumber) {
      continue;
    }
    const seen = new Set([eventDedupeKey(first)]);
    while (sorted[i]?.sequenceNumber === first.sequenceNumber) {
      const event = sorted[i]!;
      i++;
      const key = eventDedupeKey(event);
      if (key !== null) {
        if (seen.has(key)) {
          continue;
        }
        seen.add(key);
      }
      ordered.push(event);
    }
    const next = sorted[i];
    const gap = next ? next.sequenceNumber - first.sequenceNumber : 1;
    const count = ordered.length - start;
    for (let index = 1; index < count; index++) {
      const event = ordered[start + index]!;
      ordered[start + index] = {
        ...event,
        sequenceNumber: event.sequenceNumber + (gap * index) / count,
      };
    }
  }
  return ordered;
}

/**
 * Extract the key parameter from tool input for display in summary
 */
function extractKeyParam(
  toolName: string,
  input: Record<string, unknown>,
): string {
  const name = toolName.toLowerCase();

  if (name === "bash" && typeof input.command === "string") {
    // Truncate long commands
    const cmd = input.command;
    return cmd.length > 60 ? `${cmd.slice(0, 57)}...` : cmd;
  }

  if (name === "webfetch" || name === "websearch") {
    if (typeof input.url === "string") {
      return input.url;
    }
    if (typeof input.query === "string") {
      return input.query;
    }
  }

  if (["read", "write", "edit", "glob", "grep"].includes(name)) {
    const filePath = input.file_path ?? input.path ?? input.pattern;
    if (typeof filePath === "string") {
      return filePath;
    }
  }

  if (name === "task" && typeof input.prompt === "string") {
    const prompt = input.prompt;
    return prompt.length > 60 ? `${prompt.slice(0, 57)}...` : prompt;
  }

  if (name === "skill" && typeof input.skill === "string") {
    return input.skill;
  }

  // Generic: try common parameter names
  for (const key of [
    "file_path",
    "path",
    "command",
    "url",
    "query",
    "pattern",
    "prompt",
  ]) {
    if (typeof input[key] === "string") {
      const val = input[key] as string;
      return val.length > 60 ? `${val.slice(0, 57)}...` : val;
    }
  }

  return "";
}

function fallbackToolUseId(
  prefix: "orphan" | "unknown",
  sequenceNumber: number,
  contentIndex: number,
): string {
  return `${prefix}-${sequenceNumber}-${contentIndex}`;
}

function registerPendingToolUse(
  pendingToolUses: Map<string, PendingToolUse[]>,
  operation: ToolOperation,
  parentToolUseId?: string,
): void {
  const pending = pendingToolUses.get(operation.toolUseId) ?? [];
  pending.push({ operation, parentToolUseId });
  pendingToolUses.set(operation.toolUseId, pending);
}

function takePendingToolUse(
  pendingToolUses: Map<string, PendingToolUse[]>,
  toolUseId: string,
  parentToolUseId: string | undefined,
): PendingToolUse | undefined {
  const pending = pendingToolUses.get(toolUseId);
  if (!pending) {
    return undefined;
  }

  const index =
    parentToolUseId === undefined
      ? 0
      : pending.findIndex((item) => {
          return item.parentToolUseId === parentToolUseId;
        });

  if (index === -1) {
    return undefined;
  }

  const [matched] = pending.splice(index, 1);
  if (pending.length === 0) {
    pendingToolUses.delete(toolUseId);
  }
  return matched;
}

function sequenceNumberWithContentOffset(params: {
  sequenceNumber: number;
  contentIndex: number;
  contentCount: number;
  nextSequenceNumber?: number;
}): number {
  const { sequenceNumber, contentIndex, contentCount, nextSequenceNumber } =
    params;
  const nextGap =
    nextSequenceNumber !== undefined ? nextSequenceNumber - sequenceNumber : 0;
  const hasBoundedGap = Number.isFinite(nextGap) && nextGap > 0;
  const offset = hasBoundedGap
    ? (nextGap * (contentIndex + 1)) / (contentCount + 1)
    : (contentIndex + 1) / FALLBACK_CONTENT_SEQUENCE_OFFSET_SCALE;
  return sequenceNumber + offset;
}

function parseAssistantContent(
  contents: readonly unknown[],
  sequenceNumber: number,
): {
  thinkingParts: string[];
  textParts: string[];
  toolOperations: ToolOperation[];
} {
  const thinkingParts: string[] = [];
  const textParts: string[] = [];
  const toolOperations: ToolOperation[] = [];

  for (const [contentIndex, content] of contents.entries()) {
    if (!isNonArrayRecord(content)) {
      continue;
    }
    if (content.type === "thinking") {
      if (typeof content.thinking === "string" && content.thinking) {
        thinkingParts.push(content.thinking);
      }
    } else if (content.type === "text") {
      if (typeof content.text === "string" && content.text) {
        textParts.push(content.text);
      }
    } else if (content.type === "tool_use" || content.type === "toolCall") {
      if (typeof content.name !== "string" || !content.name) {
        continue;
      }
      const rawInput =
        content.type === "toolCall" ? content.arguments : content.input;
      const input = isNonArrayRecord(rawInput) ? rawInput : {};
      const toolUseId =
        typeof content.id === "string" && content.id.length > 0
          ? content.id
          : fallbackToolUseId("unknown", sequenceNumber, contentIndex);
      toolOperations.push({
        toolUseId,
        toolName: content.name,
        keyParam: extractKeyParam(content.name, input),
        input,
      });
    }
  }

  return { thinkingParts, textParts, toolOperations };
}

/**
 * Extract the latest todo snapshot from a TodoWrite operation.
 */
function processTodoWrite(op: ToolOperation): TodoItem[] | null {
  if (op.toolName.toLowerCase() !== "todowrite") {
    return null;
  }
  const todos = op.input.todos;
  if (!Array.isArray(todos)) {
    return null;
  }

  return todos.map((todo) => {
    const item = isNonArrayRecord(todo) ? todo : {};
    const content =
      typeof item.content === "string"
        ? item.content
        : stringifyUnknownValue(todo);
    const status = typeof item.status === "string" ? item.status : "pending";
    return { content, status };
  });
}

interface GroupingContext {
  grouped: EventGroup[];
  pendingToolUses: Map<string, PendingToolUse[]>;
  pendingTasks: Map<string, EventGroup>;
  // Map from tool_use_id (that spawned the task) → task EventGroup
  // Used to route child events via parent_tool_use_id
  taskByToolUseId: Map<string, EventGroup>;
}

function processSystemEvent(event: AgentEvent, ctx: GroupingContext): void {
  const eventData = toGroupingEventData(event.eventData);
  const subtype = stringValue(eventData.subtype);

  if (subtype === "thinking_tokens") {
    return;
  }

  if (!isTaskEventData(event.eventData)) {
    ctx.grouped.push({
      type: "system",
      sequenceNumber: event.sequenceNumber,
      createdAt: event.createdAt,
      eventData,
    });
    return;
  }

  const taskData = toTaskEventData(event.eventData);
  const taskId = taskData.task_id;

  // Merge task_started + task_notification into a single row by task_id
  if (subtype === "task_started") {
    const group: EventGroup = {
      type: "system",
      sequenceNumber: event.sequenceNumber,
      createdAt: event.createdAt,
      eventData: taskData,
    };
    ctx.grouped.push(group);
    ctx.pendingTasks.set(taskId, group);
    if (taskData.tool_use_id) {
      ctx.taskByToolUseId.set(taskData.tool_use_id, group);
    }
    return;
  }

  if (subtype === "task_notification") {
    const pending = ctx.pendingTasks.get(taskId);
    if (pending) {
      // Merge notification into the existing task_started group
      const existingData = pending.eventData as TaskEventData;
      existingData.task_status = taskData.task_status;
      existingData.task_summary = taskData.task_summary;
      existingData.task_completed_at = event.createdAt;
      ctx.pendingTasks.delete(taskId);
      return;
    }
    // Orphan notification (no matching task_started) — fall through to standalone
  }

  // task_progress is a heartbeat signal. Ignore it even if it arrives late
  // after the matching task_notification closed the pending task.
  if (subtype === "task_progress") {
    return;
  }

  ctx.grouped.push({
    type: "system",
    sequenceNumber: event.sequenceNumber,
    createdAt: event.createdAt,
    eventData: taskData,
  });
}

function processResultEvent(event: AgentEvent, ctx: GroupingContext): void {
  ctx.grouped.push({
    type: "result",
    sequenceNumber: event.sequenceNumber,
    createdAt: event.createdAt,
    eventData: toGroupingEventData(event.eventData),
  });
}

/**
 * Find the parent task for a child event via parent_tool_use_id.
 * Returns the task EventGroup if found, null otherwise.
 */
function findParentTask(
  eventData: GroupingEventData,
  ctx: GroupingContext,
): EventGroup | null {
  const parentId = stringValue(eventData.parent_tool_use_id);
  if (!parentId) {
    return null;
  }
  return ctx.taskByToolUseId.get(parentId) ?? null;
}

function getTaskChildren(task: EventGroup): EventGroup[] {
  if (!task.childGroups) {
    task.childGroups = [];
  }
  return task.childGroups;
}

function processAssistantEvent(
  event: AgentEvent,
  eventData: GroupingEventData,
  ctx: GroupingContext,
  nextSequenceNumber: number | undefined,
): void {
  const task = findParentTask(eventData, ctx);
  const parentId = task ? stringValue(eventData.parent_tool_use_id) : undefined;
  const { thinkingParts, textParts, toolOperations } = parseAssistantContent(
    getEventContents(eventData),
    event.sequenceNumber,
  );
  // Only root TodoWrite operations get separate rows. A task keeps every
  // operation, including TodoWrite, inside its own assistant history.
  const todoWriteSnapshots: {
    operation: ToolOperation;
    todoState: TodoItem[];
  }[] = [];
  const tools = task
    ? toolOperations
    : toolOperations.filter((operation) => {
        const todoState = processTodoWrite(operation);
        if (!todoState) {
          return true;
        }
        todoWriteSnapshots.push({ operation, todoState });
        return false;
      });
  const hasText = thinkingParts.length > 0 || textParts.length > 0;
  if (hasText || tools.length > 0) {
    const groups = task ? getTaskChildren(task) : ctx.grouped;
    const last = groups.at(-1);
    if (!hasText && !todoWriteSnapshots.length && last?.type === "assistant") {
      last.toolOperations ??= [];
      last.toolOperations.push(...tools);
    } else {
      groups.push({
        type: "assistant",
        sequenceNumber: event.sequenceNumber,
        createdAt: event.createdAt,
        thinkingBlocks: thinkingParts.length ? thinkingParts : undefined,
        textBefore: textParts.length ? textParts.join("\n\n") : undefined,
        toolOperations: tools.length ? tools : undefined,
        eventData: event.eventData,
      });
    }
    for (const op of tools) {
      registerPendingToolUse(ctx.pendingToolUses, op, parentId);
    }
  }

  // Create standalone todo card for each TodoWrite
  for (const [todoIndex, snapshot] of todoWriteSnapshots.entries()) {
    const todoGroup: EventGroup = {
      type: "todo",
      sequenceNumber: sequenceNumberWithContentOffset({
        sequenceNumber: event.sequenceNumber,
        contentIndex: todoIndex,
        contentCount: todoWriteSnapshots.length,
        nextSequenceNumber,
      }),
      createdAt: event.createdAt,
      todoState: snapshot.todoState,
      toolOperations: [snapshot.operation],
      eventData: {},
    };
    ctx.grouped.push(todoGroup);
    registerPendingToolUse(ctx.pendingToolUses, snapshot.operation);
  }
}

function processUserEvent(
  event: AgentEvent,
  eventData: GroupingEventData,
  ctx: GroupingContext,
  nextSequenceNumber: number | undefined,
): void {
  // Child user events belong to a task — route orphan results there
  const parentTask = findParentTask(eventData, ctx);
  const target = parentTask ? getTaskChildren(parentTask) : ctx.grouped;

  const contents = getEventContents(eventData);
  const toolMeta = toToolResultMeta(eventData.tool_use_result);
  const toolResults = contents.flatMap((content, contentIndex) => {
    return isNonArrayRecord(content) && content.type === "tool_result"
      ? [{ content, contentIndex }]
      : [];
  });

  for (const [
    toolResultIndex,
    { content, contentIndex },
  ] of toolResults.entries()) {
    const toolUseId = stringValue(content.tool_use_id);
    const pending = toolUseId
      ? takePendingToolUse(
          ctx.pendingToolUses,
          toolUseId,
          stringValue(eventData.parent_tool_use_id),
        )
      : undefined;
    const result = {
      content: normalizeToolResultContent(content.content),
      isError: content.is_error === true,
      durationMs: toolMeta?.durationMs ?? undefined,
      bytes: toolMeta?.bytes ?? undefined,
    };
    if (pending) {
      pending.operation.result = result;
      continue;
    }

    // Only orphan results need a display id, sequence offset and fallback input.
    const name = toolMeta?.fallbackToolName;
    const input = toolMeta?.fallbackInput ?? {};
    target.push({
      type: "assistant",
      sequenceNumber: sequenceNumberWithContentOffset({
        sequenceNumber: event.sequenceNumber,
        contentIndex: toolResultIndex,
        contentCount: toolResults.length,
        nextSequenceNumber,
      }),
      createdAt: event.createdAt,
      toolOperations: [
        {
          toolUseId:
            toolUseId ??
            fallbackToolUseId("orphan", event.sequenceNumber, contentIndex),
          toolName:
            name ??
            i18n.t(($) => {
              return $.activity.events.unknownTool;
            }),
          keyParam: name ? extractKeyParam(name, input) : "",
          input,
          result,
        },
      ],
      eventData,
    });
  }
}

/**
 * Groups flat event array into group-centric structure.
 * - A tool-only event can extend the preceding assistant group
 * - Tool results are linked to their tool_use calls
 * - TodoWrite operations create standalone "todo" type cards
 * - System and Result events remain independent
 */
function groupEventsIntoGroups(
  events: AgentEvent[],
  options: GroupEventsIntoGroupsOptions = {},
): EventGroup[] {
  const ctx: GroupingContext = {
    grouped: [],
    pendingToolUses: new Map(),
    pendingTasks: new Map(),
    taskByToolUseId: new Map(),
  };

  const normalizedEvents = normalizeCodexEventsForGrouping(
    orderedEvents(events),
    options,
  );

  for (const [eventIndex, event] of normalizedEvents.entries()) {
    const nextSequenceNumber = normalizedEvents[eventIndex + 1]?.sequenceNumber;
    const eventData = toGroupingEventData(event.eventData);

    if (event.eventType === "system") {
      processSystemEvent(event, ctx);
    } else if (event.eventType === "result") {
      processResultEvent(event, ctx);
    } else if (event.eventType === "assistant") {
      processAssistantEvent(event, eventData, ctx, nextSequenceNumber);
    } else if (event.eventType === "user") {
      processUserEvent(event, eventData, ctx, nextSequenceNumber);
    }
  }

  return ctx.grouped;
}

export function groupVisibleGroups(
  events: AgentEvent[],
  options: GroupEventsIntoGroupsOptions = {},
): EventGroup[] {
  const allGroups = groupEventsIntoGroups(events, options);
  return allGroups.filter((group, index) => {
    return isVisibleEventGroup(group, allGroups[index + 1], options.framework);
  });
}

/** Search uses displayed groups, keeping child terms in presentation order. */
function appendSearchText(group: EventGroup, parts: string[]): void {
  parts.push(group.type);
  for (const block of group.thinkingBlocks ?? []) {
    parts.push(block);
  }
  if (group.textBefore) {
    parts.push(group.textBefore);
  }
  for (const op of group.toolOperations ?? []) {
    if (group.type === "todo") {
      if (op.result?.isError) {
        parts.push(op.result.content.trim() || `${op.toolName} failed`);
      }
      continue;
    }
    parts.push(op.toolName);
    if (op.keyParam) {
      parts.push(op.keyParam);
    }
    if (op.result?.content) {
      parts.push(op.result.content);
    }
  }
  for (const todo of group.todoState ?? []) {
    parts.push(todo.content, todo.status);
  }
  for (const child of group.childGroups ?? []) {
    appendSearchText(child, parts);
  }
  if (group.type === "result") {
    const { result } = toGroupingEventData(group.eventData);
    if (typeof result === "string") {
      parts.push(result);
    }
  } else if (group.type === "system") {
    appendSystemSearchText(group, parts);
  }
}

function appendSystemSearchText(group: EventGroup, parts: string[]): void {
  const eventData = toGroupingEventData(group.eventData);
  if (typeof eventData.subtype === "string" && eventData.subtype) {
    parts.push(eventData.subtype);
  }
  if (isTaskEventData(group.eventData)) {
    const description = stringValue(group.eventData.description);
    const taskSummary = stringValue(group.eventData.task_summary);
    if (description) {
      parts.push(description);
    }
    if (taskSummary) {
      parts.push(taskSummary);
    }
  }
  for (const name of toStringList(eventData.tools)) {
    parts.push(name);
  }
  for (const agent of toStringList(eventData.agents)) {
    parts.push(agent);
  }
  for (const cmd of toStringList(eventData.slash_commands)) {
    parts.push(`/${cmd}`);
  }
}

export function matchingEventGroups(
  groups: EventGroup[],
  searchTerm: string,
): EventGroup[] {
  if (!searchTerm) {
    return groups;
  }
  const term = searchTerm.toLowerCase();
  return groups.filter((group) => {
    const parts: string[] = [];
    appendSearchText(group, parts);
    return parts.join(" ").toLowerCase().includes(term);
  });
}
