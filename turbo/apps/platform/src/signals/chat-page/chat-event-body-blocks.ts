import { isChatEventContentTextType } from "@okouai/api-contracts/contracts/chat-events";
import { eventBodyPlan } from "./parse-body-blocks.ts";
import type { ChatActionContext } from "./chat-action-context.ts";
import type { ChatEvent } from "./chat-event-types.ts";

/** A provisional message can still gain more bytes at its current URL tail. */
export function isTransientOutputMessage(event: ChatEvent): boolean {
  return event.eventType === "output.message" && event.seqId === undefined;
}

/**
 * The raw assistant body a markdown tree is parsed from, or null when the event
 * does not use markdown rendering. Cheap relative to planning: the
 * visibility-driven ensure pass runs on every scroll capture, so the
 * unchanged-content skip has to cost a lookup, not a card scan.
 */
export function chatEventTreeContent(event: ChatEvent): string | null {
  if (!isChatEventContentTextType(event.eventType)) {
    return null;
  }
  const content = event.content ?? "";
  return /\S/.test(content) ? content : null;
}

export function planChatEventBody(
  body: {
    readonly content: string;
    readonly requireUrlTerminator: boolean;
    readonly mailDraftBatchEnabled: boolean;
  },
  eventId: string,
  chatActionContext: ChatActionContext,
) {
  return eventBodyPlan(body.content, {
    requireUrlTerminator: body.requireUrlTerminator,
    chatActionContext: { ...chatActionContext, eventId },
    mailDraftBatchEnabled: body.mailDraftBatchEnabled,
  });
}

export function chatEventTreePlan(
  event: ChatEvent,
  chatActionContext: ChatActionContext,
) {
  const content = chatEventTreeContent(event);
  if (content === null) {
    return null;
  }
  const body = {
    content,
    requireUrlTerminator: isTransientOutputMessage(event),
    mailDraftBatchEnabled: false,
  };
  return { content, ...planChatEventBody(body, event.id, chatActionContext) };
}
