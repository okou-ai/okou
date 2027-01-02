import { command } from "ccstate";
import { and, desc, eq, sql } from "drizzle-orm";
import { object, uuid } from "zod";
import { chatActionRequests as actions } from "@okouai/db/schema/chat-action-request";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { mailDrafts, mailDraftBatches } from "@okouai/db/schema/mail-draft";
import { parseRawRows } from "../../lib/db-raw-rows";
import { writeDb$ } from "../external/db";
import { publishChatActionResolvedSafely$ } from "../external/realtime";
import { decisionWrite$ } from "./chat-action-continuation";
import { dispatchChatAction$ } from "./dispatch-chat-action";

// Called only after the provider accepted a send. Reads, queueing for later,
// closing a review, and partial batch sends must not report a completed batch.
export const mailSendReceipt$ = command(
  async (
    { set },
    draft: { id: string; chatThreadId: string },
    signal: AbortSignal,
  ) => {
    const db = set(writeDb$);
    const receipt = sql`EXISTS (SELECT 1 FROM ${mailDrafts} d JOIN ${chatThreads} t ON t.id=d.chat_thread_id
  WHERE d.id=${draft.id}::uuid AND d.chat_thread_id=${draft.chatThreadId}::uuid AND d.status='sent'
  AND d.sent_at IS NOT NULL AND d.sent_at>=${actions.createdAt} AND t.user_id=${actions.userId} AND t.org_id=${actions.orgId})`;
    const eligible = and(
      eq(actions.actionType, "email.review"),
      eq(actions.schemaVersion, 1),
      receipt,
    );
    const completed = await db
      .update(actions)
      .set({
        outcome: "completed",
        resolvedAt: sql`statement_timestamp()`,
        result: { receipt: "sent" },
      })
      .where(
        and(
          eligible,
          sql`outcome IS NULL AND expires_at>statement_timestamp() AND resume_on='never' AND (
    arguments->>'draftId'=${draft.id} OR EXISTS (
     SELECT 1 FROM ${mailDraftBatches} b WHERE b.id::text=arguments->>'batchId' AND b.chat_thread_id=${draft.chatThreadId}
     AND ${draft.id}::uuid=ANY(b.mail_draft_ids) AND NOT EXISTS (
      SELECT 1 FROM unnest(b.mail_draft_ids) item WHERE NOT EXISTS (
        SELECT 1 FROM ${mailDrafts} member WHERE member.id=item AND member.chat_thread_id=b.chat_thread_id AND member.status='sent'
      ))) )`,
        ),
      )
      .returning({
        id: actions.id,
        orgId: actions.orgId,
        userId: actions.userId,
      });
    signal.throwIfAborted();
    for (const item of completed) {
      await set(publishChatActionResolvedSafely$, item, {
        actionId: item.id,
        status: "completed",
      });
    }
    const [row] = await db
      .select()
      .from(actions)
      .where(
        and(
          eligible,
          eq(actions.chatThreadId, draft.chatThreadId),
          eq(actions.resumeOn, "approved"),
          sql`arguments->>'draftId'=${draft.id}`,
        ),
      )
      .orderBy(desc(actions.createdAt))
      .limit(1);
    signal.throwIfAborted();
    if (!row || row.outcome) {
      return;
    }
    const write = await set(decisionWrite$, row, { choice: "approve" }, signal);
    signal.throwIfAborted();
    if (!write) {
      return;
    }
    const [saved] = parseRawRows(
      object({ id: uuid() }),
      await db.execute(
        sql`WITH claimed AS (${write.claim(receipt)})${write.continuation} SELECT id FROM claimed`,
      ),
    );
    signal.throwIfAborted();
    if (saved) {
      await set(publishChatActionResolvedSafely$, row, {
        actionId: row.id,
        status: "approved",
      });
      signal.throwIfAborted();
      await set(dispatchChatAction$, row.orgId, draft.chatThreadId, signal);
    }
  },
);
