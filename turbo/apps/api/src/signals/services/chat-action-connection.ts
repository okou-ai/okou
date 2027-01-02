import { command } from "ccstate";
import { connectorOauthCompletions } from "@okouai/db/schema/connector-oauth-state";
import { and, eq, exists, gt, isNull, sql } from "drizzle-orm";
import { object, uuid } from "zod";
import { chatActionRequests as actions } from "@okouai/db/schema/chat-action-request";
import { connectors } from "@okouai/db/runtime/connector";
import { orgCustomConnectors } from "@okouai/db/schema/org-custom-connector";
import { chatActionSchema } from "@okouai/api-contracts/contracts/chat-actions";
import { writeDb$ } from "../external/db";
import { publishChatActionResolvedSafely$ } from "../external/realtime";
import { parseRawRows } from "../../lib/db-raw-rows";
import { nowDate } from "../../lib/time";
import { decisionWrite$, type ActionOwner } from "./chat-action-continuation";
import { dispatchChatAction$ } from "./dispatch-chat-action";

// Resume from the provider receipt, never from a redirect, page close or
// polling result. An abandoned or superseded attempt cannot resume a chat.
export const completeConnectionAction$ = command(
  async (
    { set },
    receipt: ActionOwner & { attemptId: string; connectionId: string },
    signal: AbortSignal,
  ) => {
    const db = set(writeDb$);
    const completed = await db
      .update(actions)
      .set({
        outcome: "completed",
        resolvedAt: sql`statement_timestamp()`,
        result: { receipt: receipt.connectionId },
      })
      .where(
        and(
          eq(actions.orgId, receipt.orgId),
          eq(actions.userId, receipt.userId),
          eq(actions.actionType, "connector.authorize"),
          sql`${actions.arguments}->>'attemptId' = ${receipt.attemptId}`,
          exists(
            db
              .select({ id: connectorOauthCompletions.id })
              .from(connectorOauthCompletions)
              .where(
                and(
                  eq(connectorOauthCompletions.id, receipt.attemptId),
                  eq(connectorOauthCompletions.orgId, receipt.orgId),
                  eq(connectorOauthCompletions.userId, receipt.userId),
                  eq(
                    connectorOauthCompletions.connectionId,
                    receipt.connectionId,
                  ),
                  gt(connectorOauthCompletions.expiresAt, nowDate()),
                ),
              ),
          ),
          eq(actions.providerAttemptId, receipt.attemptId),
          eq(actions.schemaVersion, 1),
          isNull(actions.outcome),
          gt(actions.expiresAt, nowDate()),
        ),
      )
      .returning({ id: actions.id });
    signal.throwIfAborted();
    for (const item of completed) {
      await set(publishChatActionResolvedSafely$, receipt, {
        actionId: item.id,
        status: "completed",
      });
    }
    const [row] = await db
      .select()
      .from(actions)
      .where(
        and(
          eq(actions.orgId, receipt.orgId),
          eq(actions.userId, receipt.userId),
          eq(actions.actionType, "connector.connect"),
          eq(actions.providerAttemptId, receipt.attemptId),
          eq(actions.schemaVersion, 1),
          isNull(actions.outcome),
          gt(actions.expiresAt, nowDate()),
        ),
      );
    signal.throwIfAborted();
    if (!row) {
      return;
    }
    const request = chatActionSchema.safeParse({
      actionType: row.actionType,
      arguments: row.arguments,
    }).data;
    if (request?.actionType !== "connector.connect") {
      return;
    }
    const { connectorSlug, connectionId } = request.arguments;
    if (connectionId && receipt.connectionId !== connectionId) {
      return;
    }
    const write = await set(decisionWrite$, row, { choice: "approve" }, signal);
    signal.throwIfAborted();
    if (!write) {
      return;
    }
    const live = sql`provider_attempt_id=${receipt.attemptId} AND EXISTS (
  SELECT 1 FROM ${connectors} c LEFT JOIN ${orgCustomConnectors} custom ON custom.id=c.custom_connector_id AND custom.org_id=c.org_id
  WHERE c.id=${receipt.connectionId} AND c.user_id=${row.userId} AND c.org_id=${row.orgId} AND NOT c.needs_reconnect
  AND (c.connector_slug=${connectorSlug} OR custom.slug=${connectorSlug} OR 'custom:'||custom.id::text=${connectorSlug}))`;
    const [saved] = parseRawRows(
      object({ id: uuid() }),
      await db.execute(
        sql`WITH claimed AS (${write.claim(live)})${write.continuation} SELECT id FROM claimed`,
      ),
    );
    signal.throwIfAborted();
    if (saved) {
      await set(publishChatActionResolvedSafely$, row, {
        actionId: row.id,
        status: "approved",
      });
      signal.throwIfAborted();
      if (row.chatThreadId && row.resumeOn === "approved") {
        await set(dispatchChatAction$, row.orgId, row.chatThreadId, signal);
      }
    }
  },
);
