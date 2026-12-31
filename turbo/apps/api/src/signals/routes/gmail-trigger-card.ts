import { gmailAction$ } from "../services/gmail-actions";
import { command } from "ccstate";
import { and, eq, gt } from "drizzle-orm";

import type {
  GmailAutomationEventConfig,
  GmailTriggerMailbox,
} from "@okouai/api-contracts/contracts/workflows";
import { gmailTriggerId } from "@okouai/api-contracts/validators/gmail-trigger";

import { workflows } from "@okouai/db/schema/workflow";
import { workflowAutomations } from "@okouai/db/runtime/workflow-automation";
import { gmailWatchStates } from "@okouai/db/schema/gmail-event";
import { nowDate } from "../../lib/time";
import { organizationAuthContext$ } from "../auth/auth-context";
import { writeDb$ } from "../external/db";

import { gmailTriggerAccounts$ } from "../services/gmail-trigger-mailbox.service";
import { userWorkflowCondition } from "../services/workflow-visibility";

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
    const action = await set(gmailAction$, threadId, sourceEventId, signal);
    signal.throwIfAborted();
    if (action?.request.actionType !== "gmail.trigger") {
      return null;
    }
    const { workflowId, mailbox, eventConfig } = action.request.arguments;
    const sourceUrl = action.url;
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
      action: action.row,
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
