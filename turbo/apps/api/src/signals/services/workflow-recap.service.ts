import { openRouterKey$ } from "./openrouter-key";
import { randomUUID } from "node:crypto";
import { command, computed } from "ccstate";
import { and, eq, sql, type SQL } from "drizzle-orm";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { chatEvents } from "@okouai/db/schema/chat-event";
import {
  formatWorkflowRecap,
  type WorkflowRecap,
} from "@okouai/api-contracts/validators/workflow-recap";
import { organizationAuthContext$ } from "../auth/auth-context";
import { db$, type Db } from "../external/db";
import { createUserFeatureSwitchContext } from "./feature-switches.service";
import { assistantEventIdForRunEvent } from "./assistant-event-id";
import {
  canonicalChatEventInputQueries,
  canonicalChatEventInsertSql,
} from "./chat-event-append.service";
import {
  generateWorkflowRecap,
  type RecapDefinition,
} from "./workflow-recap-generation.service";
import { prepareChatEvent } from "./chat-event.service";

const context$ = createUserFeatureSwitchContext(organizationAuthContext$);
const workflowRecapEnabled$ = computed(async (get) => {
  return isFeatureEnabled(FeatureSwitchKey.WorkflowRecap, await get(context$));
});

// The editing run may be in a different thread from the original automation.
// Derive the destination from the authenticated run, never a supplied chat ID.
const recapSource$ = computed(async (get) => {
  const auth = get(organizationAuthContext$);
  if (auth.tokenType !== "agent") {
    return null;
  }
  const [source] = await get(db$)
    .select({
      threadId: chatThreads.id,
      runId: activeAgentRuns.runId,
      userId: chatThreads.userId,
      orgId: chatThreads.orgId,
    })
    .from(activeAgentRuns)
    .innerJoin(chatThreads, eq(chatThreads.id, activeAgentRuns.chatThreadId))
    .where(
      and(
        eq(activeAgentRuns.runId, auth.runId),
        eq(activeAgentRuns.triggerSource, "web"),
        eq(activeAgentRuns.userId, auth.userId),
        eq(activeAgentRuns.orgId, auth.orgId),
        eq(chatThreads.orgId, auth.orgId),
        eq(chatThreads.userId, auth.userId),
        auth.chatThreadId ? eq(chatThreads.id, auth.chatThreadId) : undefined,
      ),
    )
    .limit(1);
  return source ?? null;
});

function recapDestination(
  source: {
    threadId: string;
    runId: string;
    userId: string;
    orgId: string;
  } | null,
  operationId: string | undefined,
) {
  if (!source) {
    return null;
  }
  const runEventId = "workflow-recap:" + (operationId ?? randomUUID());
  return {
    ...source,
    runEventId,
    eventId: assistantEventIdForRunEvent(source.runId, runEventId),
  };
}

export type RecapDestination = ReturnType<typeof recapDestination>;

export const prepareRecapWrite$ = command(
  async (
    { get },
    body: {
      recap?: WorkflowRecap;
      recapOperationId?: string;
      definition?: RecapDefinition;
    },
    signal: AbortSignal,
  ) => {
    // A supplied recap contains both views. Only an extra generation request
    // for an edit without one depends on the editor's switch.
    signal.throwIfAborted();
    const recap =
      body.recap ??
      (body.definition && (await get(workflowRecapEnabled$))
        ? await generateWorkflowRecap(
            await get(openRouterKey$),
            body.definition,
            signal,
          )
        : null);
    const source = recap ? await get(recapSource$) : null;
    signal.throwIfAborted();
    return {
      recap,
      recapTarget: recapDestination(source, body.recapOperationId),
    };
  },
);

// Admit the message only when the workflow write returned a row. Use the
// canonical sequence allocator in the same top-level statement as the save.
export function recapWriteCtes(
  db: Db,
  destination: RecapDestination,
  saved: SQL,
  workflow: {
    id: string;
    name: string;
    displayName: string | null;
    recap?: WorkflowRecap | null;
  },
) {
  if (!destination || !workflow.recap) {
    return [];
  }
  const { eventId, runId, runEventId, threadId } = destination;
  const { row } = prepareChatEvent({
    id: eventId,
    chatThreadId: threadId,
    runId,
    runEventId,
    eventType: "output.message",
    content: formatWorkflowRecap({
      version: 1,
      workflowId: workflow.id,
      name: workflow.name,
      displayName: workflow.displayName,
      recap: workflow.recap,
    }),
  });
  const queries = canonicalChatEventInputQueries(
    [row],
    sql`EXISTS (SELECT 1 FROM ${saved})`,
  );
  return [
    db.$with("input", {}).as(queries.input),
    db.$with("counts", {}).as(queries.counts),
    db.$with("reserved", {}).as(queries.reserved),
    db.$with("recap_event", {}).as(canonicalChatEventInsertSql("none")),
  ];
}

export function recapNotSent(destination: RecapDestination) {
  if (!destination) {
    return undefined;
  }
  return sql`NOT EXISTS (SELECT 1 FROM ${chatEvents} WHERE ${chatEvents.id} = ${destination.eventId})`;
}
