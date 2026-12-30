import type { ChatAction } from "@okouai/api-contracts/validators/chat-actions";
import { gmailAction$ } from "../services/gmail-actions";
import { command } from "ccstate";
import { and, eq, gt } from "drizzle-orm";
import { alias } from "drizzle-orm/pg-core";
import { email, object, uuid } from "zod";
import {
  gmailAutomationEventConfigSchema,
  type GmailAutomationEventConfig,
  type GmailTriggerMailbox,
} from "@okouai/api-contracts/contracts/workflows";
import {
  gmailTriggerId,
  gmailTriggerLink,
} from "@okouai/api-contracts/validators/gmail-trigger";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { workflows } from "@okouai/db/schema/workflow";
import { workflowAutomations } from "@okouai/db/runtime/workflow-automation";
import { gmailWatchStates } from "@okouai/db/schema/gmail-event";
import { nowDate } from "../../lib/time";
import { organizationAuthContext$ } from "../auth/auth-context";
import { writeDb$ } from "../external/db";
import { canonicalChatEventContent } from "../services/canonical-chat-event-read.service";
import { chatThreadOrganizationCondition } from "../services/chat-thread-organization.service";
import { gmailTriggerAccounts$ } from "../services/gmail-trigger-mailbox.service";
import { userWorkflowCondition } from "../services/workflow-visibility";
import { safeJsonParse } from "../utils";

export function gmailTriggerInput(eventConfig: GmailAutomationEventConfig) {
  return eventConfig.event === "new_message"
    ? ({ kind: "event", eventType: "gmail-new-message", eventConfig } as const)
    : ({
        kind: "event",
        eventType: "gmail-label-applied",
        eventConfig,
      } as const);
}

export function triggerMailboxAddress(
  mailboxes: readonly GmailTriggerMailbox[],
  connectorId: string | null,
) {
  return mailboxes.find((item) => {
    return item.id === connectorId;
  })?.email;
}

const target = object({
  workflowId: uuid(),
  mailbox: email().optional(),
  eventConfig: gmailAutomationEventConfigSchema,
});
const receipt = alias(chatEvents, "gmail_trigger_receipt");

function triggerTarget(
  threadId: string,
  source: { content: string | null; submitted: string | null } | undefined,
  action: { request: ChatAction; url: string } | undefined,
) {
  const sourceUrl =
    action?.request.actionType === "gmail.trigger"
      ? action.url
      : source?.content && gmailTriggerLink(source.content, threadId);
  if (!sourceUrl || source?.submitted) {
    return null;
  }
  const params = new URLSearchParams(
    sourceUrl.slice(sourceUrl.indexOf("?") + 1),
  );
  const parsed = target.safeParse(
    action?.request.actionType === "gmail.trigger"
      ? action.request.arguments
      : {
          workflowId: params.get("workflowId"),
          mailbox: params.get("mailbox") ?? undefined,
          eventConfig: safeJsonParse(params.get("config") ?? ""),
        },
  );
  if (
    !parsed.success ||
    (!action && params.size !== (parsed.data.mailbox ? 3 : 2))
  ) {
    return null;
  }
  return { ...parsed.data, sourceUrl };
}

// A link is a proposal, never consent. Load its exact filters and workflow
// from the owner's assistant output, even after an OAuth round trip.
export const loadGmailTriggerCard$ = command(
  async (
    { get, set },
    { threadId, sourceEventId }: { threadId: string; sourceEventId: string },
    signal: AbortSignal,
  ) => {
    const auth = get(organizationAuthContext$);
    const { orgId, userId } = auth;
    const id = gmailTriggerId(threadId, sourceEventId);
    const db = set(writeDb$);
    const [source] = await db
      .select({ content: canonicalChatEventContent(), submitted: receipt.id })
      .from(chatEvents)
      .innerJoin(chatThreads, eq(chatThreads.id, chatEvents.chatThreadId))
      .leftJoin(
        receipt,
        and(
          eq(receipt.id, id),
          eq(receipt.chatThreadId, threadId),
          eq(receipt.eventType, "input.prompt"),
        ),
      )
      .where(
        and(
          eq(chatThreads.id, threadId),
          eq(chatThreads.userId, userId),
          chatThreadOrganizationCondition(orgId),
          eq(chatEvents.id, sourceEventId),
          eq(chatEvents.eventType, "output.message"),
        ),
      );
    signal.throwIfAborted();
    const action = await set(gmailAction$, threadId, sourceEventId, signal);
    signal.throwIfAborted();
    const proposal = triggerTarget(threadId, source, action);
    if (!proposal) {
      return null;
    }
    const { workflowId, mailbox, eventConfig, sourceUrl } = proposal;
    const [workflow] = await db
      .select({
        name: workflows.name,
        displayName: workflows.displayName,
        description: workflows.description,
        existing: workflowAutomations.id,
        watchedConnectorId: gmailWatchStates.connectorId,
      })
      .from(workflows)
      .leftJoin(
        workflowAutomations,
        and(
          eq(workflowAutomations.id, id),
          eq(workflowAutomations.workflowId, workflowId),
          eq(workflowAutomations.ownerUserId, userId),
          eq(workflowAutomations.orgId, orgId),
        ),
      )
      .leftJoin(
        gmailWatchStates,
        and(
          eq(
            gmailWatchStates.connectorId,
            workflowAutomations.eventConnectorId,
          ),
          eq(workflowAutomations.enabled, true),
          eq(gmailWatchStates.needsRewatch, false),
          gt(gmailWatchStates.watchExpirationAt, nowDate()),
        ),
      )
      .where(
        and(
          eq(workflows.orgId, orgId),
          eq(workflows.id, workflowId),
          userWorkflowCondition(userId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    // Never report success during watch setup or its compensating rollback.
    if (!workflow || (workflow.existing && !workflow.watchedConnectorId)) {
      return null;
    }
    const accounts = await set(gmailTriggerAccounts$, auth, signal);
    if (!accounts) {
      return null;
    }
    const mailboxes = accounts.mailboxes.filter((item) => {
      return !mailbox || item.email.toLowerCase() === mailbox.toLowerCase();
    });
    if (
      !mailboxes.length &&
      accounts.rows.some((row) => {
        return !mailbox || row.email?.toLowerCase() === mailbox.toLowerCase();
      })
    ) {
      return null;
    }
    return {
      workflowId,
      action: action?.row,
      id,
      preview: {
        sourceUrl,
        workflowName: workflow.displayName ?? workflow.name,
        workflowDescription: workflow.description ?? undefined,
        eventConfig,
        mailbox:
          mailbox ??
          triggerMailboxAddress(mailboxes, workflow.watchedConnectorId),
        mailboxes,
        created: !!workflow.existing,
      },
    };
  },
);
