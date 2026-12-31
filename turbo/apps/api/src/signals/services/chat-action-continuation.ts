import { alias } from "drizzle-orm/pg-core";
import { env } from "../../lib/env";
import { canonicalChatEventContent } from "./canonical-chat-event-read.service";
import type { UserMessageInputDocument } from "@okouai/api-contracts/contracts/chat-threads";
import { webChatContextId } from "./web-chat-queue-context.service";
import { command } from "ccstate";
import { and, eq, sql, type SQL } from "drizzle-orm";
import { chatActionInputId } from "@okouai/api-contracts/validators/chat-action-input";
import { chatActionRequests as actions } from "@okouai/db/schema/chat-action-request";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { chatSlackContext } from "@okouai/db/schema/chat-slack-context";
import { slackChatThreadRoutes } from "@okouai/db/schema/slack-chat-thread-route";
import { slackOrgConnections } from "@okouai/db/schema/slack-org-connection";
import { slackOrgInstallations } from "@okouai/db/schema/slack-org-installation";
import { queuedChatThreads } from "@okouai/db/schema/queued-chat-thread";
import type { ChatActionDecision } from "@okouai/api-contracts/contracts/chat-actions";
import { nowDate } from "../../lib/time";
import { canonicalChatEventAppendCtes } from "./chat-event-append.service";
import { resolveEnqueuedChatInputModel$ } from "./chat-input-model.service";
import { queuedChatThreadEnqueuePlan } from "./queued-chat-thread.service";
import { db$ } from "../external/db";

export type ActionRow = typeof actions.$inferSelect;
export type ActionOwner = Pick<ActionRow, "orgId" | "userId">;

// Bind the review to an approval link published by the issuing Run.
export const publishedChatAction$ = command(
  async (
    { get },
    {
      threadId,
      id,
      sourceInputEventId,
    }: { threadId: string; id: string; sourceInputEventId: string },
    signal: AbortSignal,
  ) => {
    const input = alias(chatEvents, "action_origin");
    const url = new URL("/actions/" + id, env("APP_URL")).href;
    const outputs = await get(db$)
      .select({ content: canonicalChatEventContent() })
      .from(chatEvents)
      .innerJoin(
        input,
        and(
          eq(input.runId, chatEvents.runId),
          eq(input.chatThreadId, chatEvents.chatThreadId),
        ),
      )
      .where(
        and(
          eq(input.id, sourceInputEventId),
          eq(chatEvents.chatThreadId, threadId),
          eq(chatEvents.eventType, "output.message"),
        ),
      );
    signal.throwIfAborted();
    if (
      !outputs.some((output) => {
        return output.content?.split("\n").some((line) => {
          const value = line.trim();
          return (
            value === url || /^\[[^\]]+\]\(([^)]+)\)$/u.exec(value)?.[1] === url
          );
        });
      })
    ) {
      return;
    }
    return url;
  },
);

export function ownerCondition(owner: ActionOwner, id: string) {
  return and(
    eq(actions.id, id),
    eq(actions.orgId, owner.orgId),
    eq(actions.userId, owner.userId),
  );
}

export function sourceQuery(
  row: Pick<
    ActionRow,
    "orgId" | "userId" | "chatThreadId" | "sourceInputEventId"
  >,
) {
  return sql`SELECT e.context_type,e.context_id FROM ${chatEvents} e JOIN ${chatThreads} t ON t.id=e.chat_thread_id
 WHERE e.id=${row.sourceInputEventId}::uuid AND e.chat_thread_id=${row.chatThreadId}::uuid
 AND t.user_id=${row.userId} AND t.org_id=${row.orgId} AND NOT t.archived
 AND e.user_id=t.user_id AND e.org_id=t.org_id AND e.event_type IN ('input.prompt','input.automation','input.budget')
 AND NOT EXISTS (SELECT 1 FROM ${chatEvents} rev WHERE rev.revokes_event_id=e.id)`;
}

// Re-resolve the installation, account and physical thread on the deciding
// statement. A deleted route must not silently turn a Slack input into Web.
function slackSource(row: ActionRow, context: SQL) {
  return sql`SELECT s.* FROM ${chatSlackContext} s
 JOIN ${slackChatThreadRoutes} r ON r.chat_thread_id=s.chat_thread_id
 AND r.channel_id=s.channel_id AND r.thread_ts=coalesce(s.route_thread_ts,s.thread_ts) AND r.user_id=${row.userId}
 JOIN ${slackOrgConnections} c ON c.id=r.connection_id AND c.user_id=r.user_id AND c.slack_user_id=s.sender_user_id AND c.slack_workspace_id=s.workspace_id
 AND (c.org_id IS NULL OR c.org_id=${row.orgId})
 JOIN ${slackOrgInstallations} i ON i.slack_workspace_id=s.workspace_id AND i.bot_user_id=s.bot_user_id
 WHERE s.id=${context}::uuid AND s.chat_thread_id=${row.chatThreadId}::uuid
 AND EXISTS (SELECT 1 FROM (${sourceQuery(row)}) src WHERE src.context_type='slack' AND src.context_id=s.id)`;
}

export interface ActionWrite {
  readonly claim: (guard: SQL, facts?: SQL) => SQL;
  readonly continuation: SQL;
}

export function supportsActionContinuation(
  contextType: typeof chatEvents.$inferSelect.contextType,
) {
  return contextType === "web" || contextType === "slack";
}

function wasDenied(decision: ChatActionDecision) {
  const denied =
    decision.choice === "deny" ||
    (decision.choice === "respond" && decision.answer.action !== "accept");
  return denied;
}

// The business statement supplies its own live resource predicate and writes
// only from "claimed". Sequence reservation, queue wakeup and the receipt share
// the same statement, including when the caller disconnects after submission.
export const decisionWrite$ = command(
  async (
    { get, set },
    row: ActionRow,
    decision: ChatActionDecision,
    signal: AbortSignal,
    receipt?: { id?: string; message: UserMessageInputDocument },
  ): Promise<ActionWrite | undefined> => {
    const denied = wasDenied(decision);
    const explicit = decision.choice === "continue";
    const resume =
      explicit ||
      row.resumeOn === "decided" ||
      (!denied && row.resumeOn === "approved");
    const eventId = resume ? (receipt?.id ?? chatActionInputId(row.id)) : null;
    const threadId = row.chatThreadId;
    // Even a decision with no follow-up must come from a live Slack route.
    let guard = threadId
      ? sql`EXISTS (SELECT 1 FROM (${sourceQuery(row)}) origin
        WHERE origin.context_type <> 'slack'
          OR EXISTS (${slackSource(row, sql`origin.context_id`)}))`
      : sql`TRUE`;
    let continuation = sql.empty();
    if (eventId) {
      if (!threadId || !row.sourceInputEventId) {
        return;
      }
      const [source] = await get(db$)
        .select({ type: chatEvents.contextType, id: chatEvents.contextId })
        .from(chatEvents)
        .where(
          and(
            eq(chatEvents.id, row.sourceInputEventId),
            eq(chatEvents.chatThreadId, threadId),
          ),
        );
      signal.throwIfAborted();
      if (!source || !supportsActionContinuation(source.type)) {
        return;
      }
      const text = continuationText(row, denied);
      const at = nowDate();
      let context = sql.empty();
      if (source.type === "slack") {
        if (!source.id) {
          return;
        }
        const route = slackSource(row, sql`${source.id}`);
        guard = sql`EXISTS (${route})`;
        context = sql`action_slack AS (
      INSERT INTO ${chatSlackContext} (id,chat_thread_id,channel_id,workspace_id,message_ts,bot_user_id,message_text,sender_display_name,sender_user_id,channel_type,thread_ts,route_thread_ts,conversation_context,message_files,message_assets,mention_display_names)
      SELECT ${eventId}::uuid,s.chat_thread_id,s.channel_id,s.workspace_id,${(at.getTime() / 1000).toFixed(6)},s.bot_user_id,${text},s.sender_display_name,s.sender_user_id,s.channel_type,s.thread_ts,s.route_thread_ts,'','[]'::jsonb,'[]'::jsonb,'{}'::jsonb
      FROM (${route}) s CROSS JOIN claimed RETURNING id),`;
      } else {
        guard = sql`EXISTS (SELECT 1 FROM (${sourceQuery(row)}) src WHERE src.context_type='web')`;
      }
      const model = await set(
        resolveEnqueuedChatInputModel$,
        { orgId: row.orgId, userId: row.userId, threadId },
        signal,
      );
      signal.throwIfAborted();
      const queue = queuedChatThreadEnqueuePlan({
        chatThreadId: threadId,
        orgId: row.orgId,
      });
      continuation = sql`, ${context} ${canonicalChatEventAppendCtes(
        [
          {
            id: eventId,
            chatThreadId: threadId,
            eventType: "input.prompt",
            payload: {
              userMessage: receipt?.message ?? {
                version: 1,
                parts: [{ type: "text", text }],
              },
            },
            modelSelection: model.modelSelection,
            contextType: source.type,
            contextId: source.type === "slack" ? eventId : webChatContextId(),
            createdAt: at,
          },
        ],
        "none",
        source.type === "slack"
          ? sql`EXISTS (SELECT 1 FROM action_slack)`
          : sql`EXISTS (SELECT 1 FROM claimed)`,
      )},
   action_queued AS (
    INSERT INTO ${queuedChatThreads} (chat_thread_id,org_id,queued_at)
    SELECT ${threadId}::uuid,${row.orgId},${sql.param(queue.values.queuedAt, queuedChatThreads.queuedAt)} FROM inserted
    ON CONFLICT (chat_thread_id) DO UPDATE SET queued_at=${queue.conflict.set.queuedAt}
   )`;
    }
    return {
      claim(resource, facts) {
        const completed =
          [
            "drive.upload",
            "email.review",
            "wallet.approval",
            "connector.connect",
            "channel.connect",
          ].includes(row.actionType) && !denied;
        const receipt = completionReceipt(row.actionType);
        const result = sql`resolved_at=${nowDate().toISOString()}::timestamptz,
          outcome=${denied ? "denied" : completed ? "completed" : "approved"},
          result=${JSON.stringify(completed ? { receipt } : decision)}::jsonb${facts ? sql` || ${facts}` : sql``},
          continuation_event_id=${eventId}::uuid`;
        const eligible =
          explicit && row.actionType === "google.workspace"
            ? sql`outcome='approved' AND resume_on='explicit' AND continuation_event_id IS NULL`
            : explicit
              ? sql`outcome IS NULL AND resume_on='explicit' AND continuation_event_id IS NULL`
              : sql`outcome IS NULL`;
        return sql`UPDATE ${actions} SET ${result}
   WHERE ${ownerCondition(row, row.id)} AND schema_version=1 AND expires_at>${nowDate().toISOString()}::timestamptz
   AND ${eligible}
   AND ${guard} AND (${resource}) RETURNING id`;
      },
      continuation,
    };
  },
);

function completionReceipt(type: string) {
  switch (type) {
    case "drive.upload": {
      return "uploaded";
    }
    case "email.review": {
      return "sent";
    }
    case "wallet.approval": {
      return "approved";
    }
    default: {
      return "connected";
    }
  }
}

function continuationText(row: ActionRow, denied: boolean) {
  return row.actionType === "mcp.elicitation" && row.resumePrompt
    ? row.resumePrompt
    : denied
      ? "The user denied the request. No access was granted."
      : (row.resumePrompt ?? "The request was approved. Continue the task.");
}
