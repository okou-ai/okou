import { parseRawRows } from "../../lib/db-raw-rows";
import { object, uuid } from "zod";
import { dispatchChatAction$ } from "./dispatch-chat-action";
import { setAuthContext$ } from "../auth/auth-context";
import { db$, writeDb$ } from "../external/db";
import { getMemberRoleAndUpdateCache$ } from "./auth.service";
import { loadChatAction$ } from "./chat-actions";
import { decisionWrite$ } from "./chat-action-continuation";
import {
  sql,
  and,
  asc,
  eq,
  exists,
  gt,
  gte,
  inArray,
  isNotNull,
  isNull,
  notExists,
  or,
} from "drizzle-orm";
import { getWalletSpend$ } from "./link-wallet.service";
import { command } from "ccstate";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import {
  linkWalletConnections,
  linkWalletSpends,
} from "@okouai/db/schema/link-wallet";
import { chatActionRequests as actions } from "@okouai/db/schema/chat-action-request";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { chatThreads } from "@okouai/db/schema/chat-thread";
import { now, nowDate } from "../../lib/time";
import { logger } from "../../lib/log";
import {
  publishChatActionResolvedSafely$,
  publishMemberSignal$,
} from "../external/realtime";
import { settle, tapError } from "../utils";
import { LinkWalletError } from "./link-wallet-provider.service";
import {
  isLinkApprovalConfigured,
  startLinkApprovalWorkflow,
} from "./link-approval-config.service";
import { walletApprovalPrompt } from "./link-wallet-continuation.service";

const L = logger("LinkApproval");
const FINAL_CHECK_GRACE_MS = 120_000;

// A purchase and its ledger survive the cutover. Only an issued Action
// can start or recover an automatic continuation in the original thread.
function pendingWalletAction() {
  return exists(
    new QueryBuilder()
      .select({ id: actions.id })
      .from(actions)
      .where(
        and(
          eq(actions.id, linkWalletSpends.id),
          eq(actions.orgId, linkWalletSpends.orgId),
          eq(actions.userId, linkWalletSpends.userId),
          eq(actions.chatThreadId, linkWalletSpends.approvalThreadId),
          eq(actions.schemaVersion, 1),
          eq(actions.actionType, "wallet.approval"),
          isNull(actions.outcome),
        ),
      ),
  );
}

const approvalToObserve$ = command(
  async ({ get }, spendId: string, signal: AbortSignal) => {
    if (!isLinkApprovalConfigured()) {
      return undefined;
    }
    const qb = new QueryBuilder();
    // Provenance is server-written at purchase creation, not supplied by Worker.
    const [row] = await get(db$)
      .select()
      .from(linkWalletSpends)
      .where(
        and(
          eq(linkWalletSpends.id, spendId),
          isNotNull(linkWalletSpends.approvalThreadId),
          pendingWalletAction(),
          isNotNull(linkWalletSpends.approvalRunId),
          gte(
            linkWalletSpends.expiresAt,
            new Date(now() - FINAL_CHECK_GRACE_MS),
          ),
          exists(
            qb
              .select({ id: chatEvents.id })
              .from(chatEvents)
              .innerJoin(
                chatThreads,
                eq(chatThreads.id, chatEvents.chatThreadId),
              )
              .where(
                and(
                  eq(
                    chatEvents.chatThreadId,
                    linkWalletSpends.approvalThreadId,
                  ),
                  eq(chatEvents.runId, linkWalletSpends.approvalRunId),
                  eq(chatEvents.orgId, linkWalletSpends.orgId),
                  eq(chatEvents.userId, linkWalletSpends.userId),
                  eq(chatThreads.id, linkWalletSpends.approvalThreadId),
                  eq(chatThreads.userId, linkWalletSpends.userId),
                  eq(chatThreads.orgId, linkWalletSpends.orgId),
                ),
              ),
          ),
          notExists(
            qb
              .select({ id: chatEvents.id })
              .from(chatEvents)
              .where(
                or(
                  eq(chatEvents.id, linkWalletSpends.id),
                  eq(chatEvents.revokesEventId, linkWalletSpends.id),
                ),
              ),
          ),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return row?.approvalThreadId
      ? { ...row, approvalThreadId: row.approvalThreadId }
      : undefined;
  },
);

const approvalFailureState$ = command(
  async (
    { get },
    row: typeof linkWalletSpends.$inferSelect,
    error: unknown,
    signal: AbortSignal,
  ): Promise<{ state: "waiting" | "done" }> => {
    if (
      error instanceof LinkWalletError &&
      [
        "WALLET_CONNECT_REQUIRED",
        "WALLET_RECONNECT_REQUIRED",
        "WALLET_AUTHORIZATION_CHANGED",
      ].includes(error.code)
    ) {
      // Retry recoverable authorization failures while the original grant is
      // still active; a revoked or replaced grant ends this approval watch.
      const [grant] = await get(db$)
        .select({ id: linkWalletConnections.id })
        .from(linkWalletConnections)
        .where(
          and(
            eq(linkWalletConnections.id, row.connectionId),
            eq(linkWalletConnections.orgId, row.orgId),
            eq(linkWalletConnections.userId, row.userId),
            eq(linkWalletConnections.authorizationId, row.authorizationId),
            isNull(linkWalletConnections.revokedAt),
          ),
        )
        .limit(1);
      signal.throwIfAborted();
      return { state: grant ? "waiting" : "done" };
    }
    if (
      error instanceof LinkWalletError &&
      [401, 403, 404, 409].includes(error.status)
    ) {
      return { state: "done" };
    }
    throw error;
  },
);

export const pollLinkApproval$ = command(
  async (
    { get, set },
    spendId: string,
    signal: AbortSignal,
  ): Promise<{ state: "waiting" | "done" }> => {
    const row = await set(approvalToObserve$, spendId, signal);
    signal.throwIfAborted();
    if (!row) {
      return { state: "done" };
    }
    const database = get(db$);
    const membership = await set(
      getMemberRoleAndUpdateCache$,
      row.orgId,
      row.userId,
      signal,
    );
    signal.throwIfAborted();
    if (membership.kind !== "member") {
      return { state: "done" };
    }
    const auth = {
      tokenType: "session" as const,
      orgId: row.orgId,
      userId: row.userId,
      orgRole: membership.role,
    };
    set(setAuthContext$, auth);
    const observed = await settle(
      set(
        getWalletSpend$,
        {
          orgId: row.orgId,
          userId: row.userId,
        },
        row.id,
        false,
        signal,
      ),
      signal,
    );
    signal.throwIfAborted();
    // The card must leave its waiting state at the deadline even when the
    // provider fails or an approved purchase is waiting for an active chat.
    if (now() >= row.expiresAt.getTime()) {
      await set(publishMemberSignal$, row, "wallet:changed", {
        orgId: row.orgId,
      });
      signal.throwIfAborted();
    }
    if (!observed.ok) {
      return await set(approvalFailureState$, row, observed.error, signal);
    }
    const spend = observed.value;
    if (spend.status !== "approved") {
      return {
        state:
          now() < row.expiresAt.getTime() &&
          ["check_status", "wait_for_user"].includes(spend.nextAction)
            ? "waiting"
            : "done",
      };
    }
    // Never interrupt the approving run or a user's manual continuation.
    const [active] = await database
      .select({ id: activeAgentRuns.runId })
      .from(activeAgentRuns)
      .where(
        and(
          eq(activeAgentRuns.chatThreadId, row.approvalThreadId),
          inArray(activeAgentRuns.status, ["pending", "running"]),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (active) {
      return { state: "waiting" };
    }
    const current = await set(loadChatAction$, row, row.id, signal);
    signal.throwIfAborted();
    if (
      current?.view.request.actionType !== "wallet.approval" ||
      current.row.chatThreadId !== row.approvalThreadId ||
      current.view.status !== "pending"
    ) {
      return { state: "done" };
    }
    const prompt = walletApprovalPrompt(row);
    const write = await set(
      decisionWrite$,
      { ...current.row, resumePrompt: prompt },
      { choice: "approve" },
      signal,
      {
        id: row.id,
        message: { version: 1, parts: [{ type: "text", text: prompt }] },
      },
    );
    signal.throwIfAborted();
    if (!write) {
      return { state: "done" };
    }
    const confirmed = sql`EXISTS (SELECT 1 FROM ${linkWalletSpends} s JOIN ${linkWalletConnections} c ON c.id=s.connection_id AND c.authorization_id=s.authorization_id
    WHERE s.id=${row.id} AND s.status='approved' AND s.approval_thread_id=${row.approvalThreadId} AND c.revoked_at IS NULL AND c.retired_at IS NULL)
    AND NOT EXISTS (SELECT 1 FROM ${chatEvents} WHERE id=${row.id} OR revokes_event_id=${row.id})`;
    const result = parseRawRows(
      object({ id: uuid() }),
      await set(writeDb$).execute(
        sql`WITH claimed AS (${write.claim(confirmed)})${write.continuation} SELECT id FROM claimed`,
      ),
    );
    signal.throwIfAborted();
    if (result.length) {
      await set(publishChatActionResolvedSafely$, row, {
        actionId: row.id,
        status: "approved",
      });
      signal.throwIfAborted();
      await set(dispatchChatAction$, row.orgId, row.approvalThreadId, signal);
    }
    signal.throwIfAborted();
    await set(publishMemberSignal$, row, "wallet:changed", {
      orgId: row.orgId,
    });
    signal.throwIfAborted();
    return { state: "done" };
  },
);

/** The spend row is the durable start intent; Cron does no provider polling. */
export const recoverLinkApprovalWorkflows$ = command(
  async ({ get }, signal: AbortSignal) => {
    if (!isLinkApprovalConfigured()) {
      return 0;
    }
    let after: string | undefined;
    let started = 0;
    // Keyset pages prevent long-lived pending requests starving newly created ones.
    for (;;) {
      const rows = await get(db$)
        .select()
        .from(linkWalletSpends)
        .where(
          and(
            isNotNull(linkWalletSpends.approvalThreadId),
            pendingWalletAction(),
            gt(
              linkWalletSpends.expiresAt,
              new Date(nowDate().getTime() - FINAL_CHECK_GRACE_MS),
            ),
            or(
              inArray(linkWalletSpends.status, [
                "pending_approval",
                "approved",
              ]),
              and(
                eq(linkWalletSpends.status, "requires_action"),
                eq(linkWalletSpends.actionResolution, "auto_resume"),
              ),
            ),
            after ? gt(linkWalletSpends.id, after) : undefined,
            notExists(
              new QueryBuilder()
                .select({ id: chatEvents.id })
                .from(chatEvents)
                .where(
                  or(
                    eq(chatEvents.id, linkWalletSpends.id),
                    eq(chatEvents.revokesEventId, linkWalletSpends.id),
                  ),
                ),
            ),
          ),
        )
        .orderBy(asc(linkWalletSpends.id))
        .limit(100);
      signal.throwIfAborted();
      for (const row of rows) {
        await tapError(
          startLinkApprovalWorkflow(
            { spendId: row.id, deadline: row.expiresAt.toISOString() },
            signal,
          ),
          (error) => {
            return L.warn("Link approval Workflow recovery failed", {
              spendId: row.id,
              error,
            });
          },
        );
        signal.throwIfAborted();
        started++;
      }
      if (rows.length < 100) {
        return started;
      }
      after = rows.at(-1)?.id;
    }
  },
);
