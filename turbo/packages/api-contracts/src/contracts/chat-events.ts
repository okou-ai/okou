import { enum as zEnum, type infer as zInfer } from "zod";

/** Row-level event catalog for chat event schema V9. */
export const CHAT_EVENT_TYPES = [
  "input.prompt",
  "input.automation",
  "input.budget",
  "input.rejected",
  "output.message",
  "output.error",
  "run.completed",
  "run.failed",
  "run.cancelled",
  "control.interrupt",
  "control.revoke",
  "usage.recorded",
] as const;

/** Chat event context types stored in the chat_events.context_type column. */
export const CHAT_EVENT_CONTEXT_TYPES = [
  "web",
  "slack",
  "discord",
  "wechat",
  "feishu",
  "teams",
  "telegram",
  "agentphone",
  "email",
  "automation",
  "proactive",
  "agent_run",
] as const;

export const chatEventContextTypeSchema = zEnum(CHAT_EVENT_CONTEXT_TYPES);

export type ChatEventContextType = zInfer<typeof chatEventContextTypeSchema>;

export const chatEventTypeSchema = zEnum(CHAT_EVENT_TYPES);

export type ChatEventType = zInfer<typeof chatEventTypeSchema>;
export type ChatEventCompatibilityRole = "user" | "assistant";
export const CHAT_EVENT_USER_MESSAGE_TEXT_TYPES = [
  "input.prompt",
  "input.rejected",
] as const satisfies readonly ChatEventType[];

export const CHAT_EVENT_CONTENT_TEXT_TYPES = [
  "output.message",
  "output.error",
  "run.completed",
  "run.failed",
  "run.cancelled",
] as const satisfies readonly ChatEventType[];

const VALID_CHAT_EVENT_REVOCATION_TARGETS = {
  "input.prompt": ["input.prompt", "input.automation"],
  "input.automation": [],
  "input.budget": ["input.budget"],
  "input.rejected": ["input.prompt", "input.automation"],
  "output.message": [],
  "output.error": [],
  "run.completed": [],
  "run.failed": [],
  "run.cancelled": [],
  "control.interrupt": [],
  "control.revoke": [
    "input.prompt",
    "input.automation",
    "input.budget",
    "input.rejected",
  ],
  "usage.recorded": ["usage.recorded"],
} satisfies Record<ChatEventType, readonly ChatEventType[]>;

interface ChatEventFoldInput {
  readonly id?: string;
  readonly eventType: ChatEventType;
  readonly runId?: string | null;
  readonly interruptsRunId?: string;
  readonly revokesEventId?: string | null;
}

const CHAT_EVENT_COMPATIBILITY_ROLES = {
  "input.prompt": "user",
  "input.automation": "user",
  "input.budget": "user",
  "input.rejected": "user",
  "output.message": "assistant",
  "output.error": "assistant",
  "run.completed": "assistant",
  "run.failed": "assistant",
  "run.cancelled": "assistant",
  "control.interrupt": "user",
  "control.revoke": "user",
  "usage.recorded": "assistant",
} satisfies Record<ChatEventType, ChatEventCompatibilityRole>;

export function chatEventCompatibilityRole(
  eventType: ChatEventType,
): ChatEventCompatibilityRole {
  return CHAT_EVENT_COMPATIBILITY_ROLES[eventType];
}

export function isChatRunTerminalEventType(
  eventType: ChatEventType,
): eventType is "run.completed" | "run.failed" | "run.cancelled" {
  return (
    eventType === "run.completed" ||
    eventType === "run.failed" ||
    eventType === "run.cancelled"
  );
}

export function isChatInputEventType(
  eventType: ChatEventType,
): eventType is
  "input.prompt" | "input.automation" | "input.budget" | "input.rejected" {
  return (
    eventType === "input.prompt" ||
    eventType === "input.automation" ||
    eventType === "input.budget" ||
    eventType === "input.rejected"
  );
}

export function isChatUserMessageEventType(
  eventType: ChatEventType,
): eventType is "input.prompt" | "input.budget" | "input.rejected" {
  return (
    eventType === "input.prompt" ||
    eventType === "input.budget" ||
    eventType === "input.rejected"
  );
}

export function isChatEventContentTextType(
  eventType: ChatEventType,
): eventType is (typeof CHAT_EVENT_CONTENT_TEXT_TYPES)[number] {
  return (CHAT_EVENT_CONTENT_TEXT_TYPES as readonly ChatEventType[]).includes(
    eventType,
  );
}

export function isValidChatEventRevocation(
  sourceType: ChatEventType,
  targetType: ChatEventType,
): boolean {
  const targets: readonly ChatEventType[] =
    VALID_CHAT_EVENT_REVOCATION_TARGETS[sourceType];
  return targets.includes(targetType);
}

export function revokedChatEventIds(
  events: readonly ChatEventFoldInput[],
): Set<string> {
  return new Set(
    events.flatMap((event) => {
      return event.revokesEventId === undefined || event.revokesEventId === null
        ? []
        : [event.revokesEventId];
    }),
  );
}

export function terminatedChatRunIds(
  events: readonly ChatEventFoldInput[],
): Set<string> {
  const runIds = new Set<string>();
  for (const event of events) {
    if (event.eventType === "control.interrupt") {
      if (event.interruptsRunId !== undefined) {
        runIds.add(event.interruptsRunId);
      }
      continue;
    }
    if (
      event.runId !== undefined &&
      event.runId !== null &&
      isChatRunTerminalEventType(event.eventType)
    ) {
      runIds.add(event.runId);
    }
  }
  return runIds;
}
