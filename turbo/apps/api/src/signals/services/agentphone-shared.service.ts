import {
  getAgentPhoneConversationParticipants,
  isAgentPhoneApiError,
} from "../external/agentphone-client";
import { agentphoneMessages } from "@okouai/db/schema/agentphone-message";
import { agentphoneMessageVisibility } from "@okouai/db/schema/agentphone-message-visibility";
import { agentphoneUserLinks } from "@okouai/db/schema/agentphone-user-link";
import { whatsappUserLinks } from "@okouai/db/schema/whatsapp";
import { agentphoneChatThreadRoutes } from "@okouai/db/schema/agentphone-chat-thread-route";
import { command } from "ccstate";
import { and, desc, eq, inArray, sql } from "drizzle-orm";
import { createHash } from "node:crypto";

import { optionalEnv } from "../../lib/env";
import { nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import { settle } from "../utils";

export type AgentPhoneChannel = "imessage" | "sms" | "mms" | "whatsapp";
export type AgentPhoneUserLink = typeof agentphoneUserLinks.$inferSelect;

export function agentPhoneRouteLinkColumn(channel?: AgentPhoneChannel) {
  return channel === "whatsapp"
    ? agentphoneChatThreadRoutes.whatsappUserLinkId
    : agentphoneChatThreadRoutes.agentphoneUserLinkId;
}

export function agentPhoneGroupRouteKey(conversationId: string): string {
  return `group:${createHash("sha256")
    .update(JSON.stringify([conversationId]))
    .digest("hex")}`;
}

export function agentPhoneGroupMessageRouteKey(
  conversationId: string,
  messageId: string,
): string {
  return `group:${createHash("sha256")
    .update(JSON.stringify([conversationId, messageId]))
    .digest("hex")}`;
}

export function agentPhoneGroupReplyRouteKey(
  conversationId: string,
  messageId: string,
): string {
  return `group-reply:${createHash("sha256")
    .update(JSON.stringify([conversationId, messageId]))
    .digest("hex")}`;
}

// Record the accepted provider message before observing caller cancellation.
export const recordAgentPhoneGroupReplyRoute$ = command(
  async (
    { set },
    args: {
      readonly userLinkId: string;
      readonly conversationId: string;
      readonly messageId: string;
      readonly chatThreadId: string;
      readonly rootMessageId: string;
    },
  ): Promise<void> => {
    // Replies to the group's main conversation start a separate thread.
    if (args.rootMessageId === agentPhoneGroupRouteKey(args.conversationId)) {
      return;
    }
    await set(writeDb$)
      .insert(agentphoneChatThreadRoutes)
      .values({
        agentphoneUserLinkId: args.userLinkId,
        rootMessageId: agentPhoneGroupMessageRouteKey(
          args.conversationId,
          args.messageId,
        ),
        conversationId: args.conversationId,
        chatThreadId: args.chatThreadId,
        createdAt: nowDate(),
      })
      .onConflictDoNothing({
        target: [
          agentphoneChatThreadRoutes.agentphoneUserLinkId,
          agentphoneChatThreadRoutes.rootMessageId,
        ],
      });
  },
);

export function agentPhoneUserLinksForChannel(channel: AgentPhoneChannel) {
  return channel === "whatsapp" ? whatsappUserLinks : agentphoneUserLinks;
}

export function agentPhoneMessageLinkColumn(channel: AgentPhoneChannel) {
  return channel === "whatsapp"
    ? agentphoneMessages.whatsappUserLinkId
    : agentphoneMessages.agentphoneUserLinkId;
}

export function agentPhoneReplyChunks(
  body: string,
  channel: AgentPhoneChannel,
): readonly string[] {
  if (channel !== "whatsapp") {
    return [body];
  }
  const characters = Array.from(body);
  const chunks: string[] = [];
  for (let offset = 0; offset < characters.length; offset += 4096) {
    chunks.push(characters.slice(offset, offset + 4096).join(""));
  }
  return chunks.length ? chunks : [body];
}

/** AgentPhone requires to_number for every send. Group replies use the
 * provider's group id; a member's handle would create a separate DM. */
export function agentPhoneReplyDestination(target: {
  readonly isGroup: boolean;
  readonly groupId: string | null | undefined;
  readonly phoneHandle: string;
}): string {
  if (target.isGroup) {
    if (!target.groupId?.startsWith("grp_")) {
      throw new Error("AgentPhone group reply is missing a provider group id");
    }
    return target.groupId;
  }
  return target.phoneHandle;
}

const AGENTPHONE_EMAIL_HANDLE_PATTERN = /^[^@\s]+@[^@\s]+\.[^@\s]+$/u;
const AGENTPHONE_PHONE_HANDLE_PATTERN = /^\+[1-9]\d{7,14}$/u;

/** Handle that addresses the assistant in a group conversation. */
const AGENTPHONE_MENTION_PATTERN = /(^|\s)@okou\b/iu;
// Native iMessage mentions can arrive as display names without an at-sign or
// mention metadata. Treat only an opening name followed by a separator as an
// address, keeping embedded names, domains and longer names as group chatter.
const AGENTPHONE_OPENING_NAME_PATTERN = /^\s*okou(?=$|[\s,，:：!！?？])/iu;

/** Whether free-form message text addresses the assistant by handle or name. */
export function isAgentPhoneMentionText(value: string): boolean {
  return (
    AGENTPHONE_MENTION_PATTERN.test(value) ||
    AGENTPHONE_OPENING_NAME_PATTERN.test(value)
  );
}

export function isAgentPhoneChannel(value: string): value is AgentPhoneChannel {
  return (
    value === "imessage" ||
    value === "sms" ||
    value === "mms" ||
    value === "whatsapp"
  );
}

export function normalizeAgentPhoneHandle(
  handle: string,
  channel: AgentPhoneChannel,
): string {
  const trimmed = handle.trim();
  if (channel === "imessage" && AGENTPHONE_EMAIL_HANDLE_PATTERN.test(trimmed)) {
    return trimmed.toLowerCase();
  }
  return trimmed.replace(/[^\d+]/gu, "");
}

/**
 * Channel implied by an already-normalized linked handle. Email handles only
 * exist on iMessage; phone numbers keep the SMS normalization.
 */
export function agentPhoneChannelForLinkedHandle(
  handle: string,
): AgentPhoneChannel {
  return AGENTPHONE_EMAIL_HANDLE_PATTERN.test(handle) ? "imessage" : "sms";
}

export function isValidAgentPhoneHandle(
  handle: string,
  channel: AgentPhoneChannel,
): boolean {
  if (channel === "imessage" && AGENTPHONE_EMAIL_HANDLE_PATTERN.test(handle)) {
    return true;
  }
  return AGENTPHONE_PHONE_HANDLE_PATTERN.test(handle);
}

export function describeAgentPhoneHandleShape(
  handle: string,
): "email" | "phone" | "other" {
  const trimmed = handle.trim();
  if (AGENTPHONE_EMAIL_HANDLE_PATTERN.test(trimmed)) {
    return "email";
  }
  if (/^\+?\d+$/u.test(trimmed)) {
    return "phone";
  }
  return "other";
}

/** Keep the phone recipient even when no Okou account is linked at send time. */
export interface AgentPhoneMessageVisibilityRecipient {
  readonly phoneHandle: string;
  readonly orgId: string | null;
  readonly userId: string | null;
}

export const resolveAgentPhoneParticipantVisibilityRecipients$ = command(
  async (
    { get },
    participants: readonly string[],
    signal: AbortSignal,
  ): Promise<readonly AgentPhoneMessageVisibilityRecipient[]> => {
    const normalizedHandles = [
      ...new Set(
        participants
          .map((handle) => {
            return normalizeAgentPhoneHandle(handle, "imessage");
          })
          .filter((handle) => {
            return isValidAgentPhoneHandle(handle, "imessage");
          }),
      ),
    ];
    if (normalizedHandles.length === 0) {
      return [];
    }

    const links = await get(db$)
      .select({
        phoneHandle: agentphoneUserLinks.phoneHandle,
        orgId: agentphoneUserLinks.orgId,
        userId: agentphoneUserLinks.userId,
      })
      .from(agentphoneUserLinks)
      .where(inArray(agentphoneUserLinks.phoneHandle, normalizedHandles));

    signal.throwIfAborted();
    const byHandle = new Map(
      links.map((link) => {
        return [link.phoneHandle, link] as const;
      }),
    );
    return normalizedHandles.map((phoneHandle) => {
      return (
        byHandle.get(phoneHandle) ?? { phoneHandle, orgId: null, userId: null }
      );
    });
  },
);

export function isAgentPhoneProviderNetworkError(error: unknown): boolean {
  return (
    isAgentPhoneApiError(error) ||
    error instanceof TypeError ||
    error instanceof SyntaxError
  );
}

export function isAgentPhoneDefinitiveRejection(error: unknown) {
  return (
    isAgentPhoneApiError(error) &&
    error.status >= 400 &&
    error.status < 500 &&
    error.status !== 408 &&
    error.code !== "DELIVERY_UNCONFIRMED"
  );
}

export const loadAgentPhoneUserLink$ = command(
  async (
    { get },
    args: { readonly userId: string; readonly orgId: string },
    signal: AbortSignal,
  ) => {
    const [userLink] = await get(db$)
      .select()
      .from(agentphoneUserLinks)
      .where(
        and(
          eq(agentphoneUserLinks.userId, args.userId),
          eq(agentphoneUserLinks.orgId, args.orgId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return userLink ?? null;
  },
);

export const resolveAgentPhoneDirectAgent$ = command(
  async (
    { get },
    args: {
      readonly userLinkId: string;
      readonly phoneHandle: string;
      readonly userChannel: AgentPhoneChannel;
      readonly requestedAgentId?: string;
    },
    signal: AbortSignal,
  ): Promise<string | null> => {
    const [message] = await get(db$)
      .select({ agentphoneAgentId: agentphoneMessages.agentphoneAgentId })
      .from(agentphoneMessages)
      .where(
        and(
          eq(agentphoneMessages.agentphoneUserLinkId, args.userLinkId),
          args.requestedAgentId
            ? eq(agentphoneMessages.agentphoneAgentId, args.requestedAgentId)
            : undefined,
          eq(
            agentphoneMessages.phoneHandle,
            normalizeAgentPhoneHandle(args.phoneHandle, args.userChannel),
          ),
        ),
      )
      .orderBy(desc(agentphoneMessages.createdAt))
      .limit(1);
    signal.throwIfAborted();
    return args.requestedAgentId &&
      args.requestedAgentId === optionalEnv("AGENTPHONE_AGENT_ID")
      ? args.requestedAgentId
      : (message?.agentphoneAgentId ?? null);
  },
);

export const resolveAgentPhoneConversationVisibilityRecipients$ = command(
  async (
    { set },
    conversationId: string,
    signal: AbortSignal,
  ): Promise<readonly AgentPhoneMessageVisibilityRecipient[]> => {
    const result = await settle(
      getAgentPhoneConversationParticipants({ conversationId }, signal),
      signal,
    );
    if (!result.ok) {
      if (isAgentPhoneProviderNetworkError(result.error)) {
        return [];
      }
      throw result.error;
    }
    return await set(
      resolveAgentPhoneParticipantVisibilityRecipients$,
      result.value,
      signal,
    );
  },
);

// The provider has already sent this message. Finish archival once entered,
// even if the caller is cancelled while the database statement is in flight.
export const storeOutboundAgentPhoneMessage$ = command(
  async (
    { set },
    params: {
      readonly agentphoneMessageId: string;
      readonly conversationId: string | null;
      readonly groupId?: string | null;
      readonly agentphoneAgentId: string;
      readonly userLinkId?: string | null;
      readonly phoneHandle: string;
      readonly fromNumber: string;
      readonly toNumber: string;
      readonly body: string | undefined;
      readonly channel: string | null;
      readonly userChannel: AgentPhoneChannel;
      readonly mediaUrl?: string | null;
      readonly visibilityRecipients: readonly AgentPhoneMessageVisibilityRecipient[];
    },
  ): Promise<void> => {
    const isGroup = Boolean(params.groupId);
    const visibilityRecipients = params.visibilityRecipients;
    if (isGroup && visibilityRecipients.length === 0) {
      return;
    }
    const db = set(writeDb$);
    const insert = db
      .insert(agentphoneMessages)
      .values({
        agentphoneMessageId: params.agentphoneMessageId,
        conversationId: params.conversationId,
        groupId: params.groupId ?? null,
        agentphoneAgentId: params.agentphoneAgentId,
        agentphoneUserLinkId:
          params.userChannel === "whatsapp"
            ? null
            : (params.userLinkId ?? null),
        whatsappUserLinkId:
          params.userChannel === "whatsapp"
            ? (params.userLinkId ?? null)
            : null,
        phoneHandle: normalizeAgentPhoneHandle(
          params.phoneHandle,
          params.userChannel,
        ),
        fromNumber: normalizeAgentPhoneHandle(params.fromNumber, "sms"),
        toNumber: params.toNumber.startsWith("grp_")
          ? params.toNumber
          : normalizeAgentPhoneHandle(params.toNumber, params.userChannel),
        direction: "outbound",
        channel: params.channel ?? "unknown",
        body: params.body ?? null,
        mediaUrl: params.mediaUrl ?? null,
        isBot: true,
        receivedAt: nowDate(),
        participantHandles: isGroup
          ? visibilityRecipients.map((recipient) => {
              return recipient.phoneHandle;
            })
          : [],
      })
      .onConflictDoNothing();
    if (!isGroup) {
      await insert;
      return;
    }

    const linkedRecipients = visibilityRecipients.flatMap((recipient) => {
      return recipient.orgId !== null && recipient.userId !== null
        ? [sql`(${recipient.orgId}, ${recipient.userId})`]
        : [];
    });
    if (linkedRecipients.length === 0) {
      await insert;
      return;
    }
    const message = db
      .$with("inserted_message")
      .as(insert.returning({ id: agentphoneMessages.id }));
    const recipients = sql.join(linkedRecipients, sql`, `);
    // Only this statement's inserted message grants access. A duplicate provider
    // id produces no rows, and a visibility failure rolls back the message too.
    await db
      .with(message)
      .insert(agentphoneMessageVisibility)
      .select(
        sql`SELECT ${message.id}, recipient.org_id, recipient.user_id
        FROM ${message}
        CROSS JOIN (VALUES ${recipients}) AS recipient(org_id, user_id)`,
      )
      .onConflictDoNothing();
  },
);

export function markdownToImessagePlain(markdown: string): string {
  if (markdown.length === 0) {
    return markdown;
  }

  let text = markdown;
  text = text.replace(
    /```[^\n]*\n?([\s\S]*?)\n?```/g,
    (_match, content: string) => {
      return content;
    },
  );
  text = text.replace(
    /!\[([^\]]*)\]\(([^)\s]+)(?:\s+"[^"]*")?\)/g,
    (_match, alt: string, url: string) => {
      const label = alt.trim();
      return label ? `${label}\n${url}` : url;
    },
  );
  text = text.replace(
    /\[([^\]]+)\]\(([^)\s]+)(?:\s+"[^"]*")?\)/g,
    (_match, label: string, url: string) => {
      const trimmed = label.trim();
      if (!trimmed || trimmed === url) {
        return url;
      }
      return `${trimmed}\n${url}`;
    },
  );
  text = text.replace(/\*\*([^\n*]+)\*\*/g, "$1");
  text = text.replace(/__([^\n_]+)__/g, "$1");
  text = text.replace(/\*([^\n*]+)\*/g, "$1");
  text = text.replace(/(^|[^A-Za-z0-9_])_([^\n_]+)_(?![A-Za-z0-9_])/g, "$1$2");
  text = text.replace(/`([^`\n]+)`/g, "$1");
  text = text.replace(/~~([^\n~]+)~~/g, "$1");
  text = text.replace(/^[ \t]{0,3}#{1,6}[ \t]+/gm, "");
  text = text.replace(/^(.+)\n[=-]{2,}[ \t]*$/gm, "$1");
  text = text.replace(/^([ \t]*)[-*+][ \t]+/gm, "$1- ");
  text = text.replace(/^[ \t]*>[ \t]?/gm, "");
  text = text.replace(/\n{3,}/g, "\n\n");
  return text.trim();
}
