import { command, computed, type Computed } from "ccstate";
import { and, eq, isNull } from "drizzle-orm";
import {
  chatEmailContext,
  emailChannelMessages,
  emailUserLinks,
} from "@okouai/db/schema/email-integration";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { db$ } from "../external/db";
import {
  chatEventContextJoinCondition,
  chatEventLaunchWhere,
  chatThreadOwnerJoinCondition,
  createQueuedDelivery,
  type IntegrationLaunchSource,
} from "./channel-chat-delivery.service";
import type { PickedThreadInputEvent } from "./thread-run-prompt/types";
import type { EmailDeliveryTarget } from "./email-chat-callback-payload";

const emailLaunchContextColumns = Object.freeze({
  messageText: chatEmailContext.messageText,
  emailMessageId: chatEmailContext.emailMessageId,
  userLinkId: emailUserLinks.id,
  emailAddress: emailUserLinks.emailAddress,
  subject: emailChannelMessages.subject,
  messageId: emailChannelMessages.messageId,
  inReplyTo: emailChannelMessages.inReplyTo,
  references: emailChannelMessages.references,
  chatThreadId: chatEmailContext.chatThreadId,
});

function emailUserLinkJoinCondition(args: {
  readonly userId: string;
  readonly orgId: string;
}) {
  return and(
    eq(emailUserLinks.id, chatEmailContext.userLinkId),
    eq(emailUserLinks.userId, args.userId),
    eq(emailUserLinks.orgId, args.orgId),
    isNull(emailUserLinks.disconnectedAt),
  );
}

function createEmailQueuedContext(args: IntegrationLaunchSource) {
  return computed(async (get) => {
    const [row] = await get(db$)
      .select(emailLaunchContextColumns)
      .from(chatEvents)
      .innerJoin(
        chatEmailContext,
        chatEventContextJoinCondition(
          chatEmailContext.id,
          chatEmailContext.chatThreadId,
        ),
      )
      .innerJoin(
        emailChannelMessages,
        eq(emailChannelMessages.id, chatEmailContext.emailMessageId),
      )
      .innerJoin(chatThreads, chatThreadOwnerJoinCondition(args))
      .innerJoin(emailUserLinks, emailUserLinkJoinCondition(args))
      .where(chatEventLaunchWhere(args, "email"))
      .limit(1);
    return row ?? null;
  });
}

function emailDeliveryFromContext(
  row: EmailDeliveryTarget,
): EmailDeliveryTarget {
  return {
    emailMessageId: row.emailMessageId,
    userLinkId: row.userLinkId,
  };
}

export function createEmailQueuedDelivery(args: IntegrationLaunchSource) {
  return createQueuedDelivery(
    createEmailQueuedContext(args),
    emailDeliveryFromContext,
  );
}

export const loadEmailActivePrompt$ = command(
  async ({ get }, args: IntegrationLaunchSource) => {
    const row = await get(createEmailQueuedContext(args));
    if (!row) {
      return null;
    }
    return {
      prompt: row.messageText,
      emailSource: {
        emailAddress: row.emailAddress,
        messageId: row.messageId,
        messageText: row.messageText,
        subject: row.subject,
        inReplyTo: row.inReplyTo,
        references: row.references,
        chatThreadId: row.chatThreadId,
      },
    };
  },
);

export function createEmailThreadContext(
  pickedEvent$: Computed<Promise<PickedThreadInputEvent | null>>,
  orgId: string,
) {
  return computed(async (get) => {
    const event = await get(pickedEvent$);
    if (event?.contextType !== "email") {
      return null;
    }
    if (!event.contextId) {
      throw new Error("Email input is missing its canonical context identity");
    }
    const owner = { userId: event.userId, orgId };
    const [row] = await get(db$)
      .select(emailLaunchContextColumns)
      .from(chatEmailContext)
      .innerJoin(emailUserLinks, emailUserLinkJoinCondition(owner))
      .innerJoin(
        emailChannelMessages,
        eq(emailChannelMessages.id, chatEmailContext.emailMessageId),
      )
      .innerJoin(
        chatThreads,
        chatThreadOwnerJoinCondition(owner, chatEmailContext.chatThreadId),
      )
      .where(
        and(
          eq(chatEmailContext.id, event.contextId),
          eq(chatEmailContext.chatThreadId, event.chatThreadId),
        ),
      )
      .limit(1);
    return row ?? null;
  });
}
