import { connectorAccountAuditSql } from "./audit-event-sql";
import { command, computed, type Computed } from "ccstate";
import type {
  ChatConnectorAccess,
  ConnectorAccountPolicyChoice,
} from "@okouai/api-contracts/contracts/chat-connector-access";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { connectors } from "@okouai/db/runtime/connector";
import { chatThreadConnectorSelections } from "@okouai/db/schema/chat-thread-connector-selection";
import { and, asc, eq, or, ne, sql } from "drizzle-orm";
import { object, uuid } from "zod";

import { parseRawRows } from "../../lib/db-raw-rows";
import { isForeignKeyViolation } from "../../lib/pg-errors";
import { nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import { settle } from "../utils";
import {
  approvalExpirySql,
  approveMemberConnectorAccountSql,
  connectorAccessSelectionTarget,
  connectorAccessThreadOwner,
  saveChatConnectorCurrentSql,
  type ChatConnectorAccessOwner,
} from "./chat-connector-access-sql";
import {
  connectorAccessAccountOwner,
  type ConnectorAccessOwner,
} from "./connector-access-owner";
import { synchronizeChatConnectorAutomationAccounts$ } from "./chat-connector-automation-accounts.service";
import {
  memberConnectorAccountAllowedSql,
  memberConnectorAccountAllowed,
} from "./member-connector-account-access";

function accountColumns() {
  return {
    connectionId: connectors.id,
    displayName: connectors.displayName,
    isDefault: connectors.isDefault,
  };
}

export function chatConnectorAccess(
  scope$: Computed<
    ChatConnectorAccessOwner | null | Promise<ChatConnectorAccessOwner | null>
  >,
) {
  return computed(async (get): Promise<ChatConnectorAccess | null> => {
    const owner = await get(scope$);
    if (!owner) {
      return null;
    }
    const db = get(db$);
    const [thread] = await db
      .select({ id: chatThreads.id })
      .from(chatThreads)

      .where(connectorAccessThreadOwner(owner))
      .limit(1);
    if (!thread) {
      return null;
    }
    const [accounts, selections] = await Promise.all([
      db
        .select({
          ...accountColumns(),
          enabled: memberConnectorAccountAllowedSql(),
        })
        .from(connectors)
        .where(connectorAccessAccountOwner(owner))
        .orderBy(asc(connectors.createdAt), asc(connectors.id)),
      db
        .select({ connectionId: chatThreadConnectorSelections.connectorId })
        .from(chatThreadConnectorSelections)
        .where(
          and(
            eq(chatThreadConnectorSelections.chatThreadId, owner.chatThreadId),
            connectorAccessSelectionTarget(owner.target),
          ),
        )
        .limit(1),
    ]);
    const allowed = accounts.filter((account) => {
      return account.enabled;
    });
    const current =
      allowed.find((account) => {
        return account.connectionId === selections[0]?.connectionId;
      }) ??
      allowed.find((account) => {
        return account.isDefault;
      }) ??
      allowed[0];
    return {
      target: owner.target,
      accounts: accounts.map((account) => {
        return {
          ...account,
          defaultEnabled: account.enabled,
          overrideEnabled: null,
        };
      }),
      currentConnectionId: current?.connectionId ?? null,
      available: allowed.length > 0,
    };
  });
}

function policyColumns() {
  return {
    connectionId: connectors.id,
    chatAccessAllowed: connectors.chatAccessAllowed,
    chatAccessExpiresAt: connectors.chatAccessExpiresAt,
  };
}

function accountPolicy(
  row: {
    readonly connectionId: string;
    readonly chatAccessAllowed: boolean;
    readonly chatAccessExpiresAt: Date | null;
  },
  at: Date,
) {
  return {
    connectionId: row.connectionId,
    allowed: row.chatAccessAllowed,
    enabled: memberConnectorAccountAllowed(row, at),
    expiresAt: row.chatAccessExpiresAt?.toISOString() ?? null,
  };
}

export function connectorAccountPolicies(
  scope$: Computed<ConnectorAccessOwner>,
) {
  return computed(async (get) => {
    const owner = get(scope$);
    const rows = await get(db$)
      .select(policyColumns())
      .from(connectors)
      .where(connectorAccessAccountOwner(owner))
      .orderBy(asc(connectors.createdAt), asc(connectors.id));
    const at = nowDate();
    return rows.map((row) => {
      return accountPolicy(row, at);
    });
  });
}

const policyDurationHours = {
  deny: null,
  "allow-always": null,
  "allow-1h": 1,
  "allow-24h": 24,
  "allow-7d": 168,
} satisfies Record<ConnectorAccountPolicyChoice, number | null>;

function approvalExpiry(at: Date) {
  return new Date(at.getTime() + policyDurationHours["allow-1h"] * 3_600_000);
}

export const grantMemberConnectorAccount$ = command(
  async (
    { set },
    owner: ConnectorAccessOwner,
    connectionId: string,
    signal: AbortSignal,
  ) => {
    const at = nowDate();
    const expiresAt = approvalExpirySql(approvalExpiry(at));
    const db = set(writeDb$);
    const [changed] = await db
      .update(connectors)
      .set({
        chatAccessAllowed: true,
        chatAccessExpiresAt: expiresAt,
        updatedAt: at,
      })
      .where(
        and(
          connectorAccessAccountOwner(owner),
          eq(connectors.id, connectionId),
          or(
            ne(connectors.chatAccessAllowed, true),
            sql`${connectors.chatAccessExpiresAt} IS DISTINCT FROM ${expiresAt}`,
          ),
        ),
      )
      .returning({
        ...policyColumns(),
        auditEventId: connectorAccountAuditSql("account.access_changed").as(
          "audit_event_id",
        ),
      });
    signal.throwIfAborted();
    const row =
      changed ??
      (
        await db
          .select(policyColumns())
          .from(connectors)
          .where(
            and(
              connectorAccessAccountOwner(owner),
              eq(connectors.id, connectionId),
            ),
          )
          .limit(1)
      )[0];
    signal.throwIfAborted();
    if (!row) {
      return null;
    }
    await set(synchronizeChatConnectorAutomationAccounts$, owner, signal);
    return accountPolicy(row, at);
  },
);

export const updateConnectorAccountPolicy$ = command(
  async (
    { set },
    owner: ConnectorAccessOwner,
    connectionId: string,
    policy: ConnectorAccountPolicyChoice,
    signal: AbortSignal,
  ) => {
    const at = nowDate();
    const hours = policyDurationHours[policy];
    const allowed = policy !== "deny";
    const expiresAt =
      hours === null ? null : new Date(at.getTime() + hours * 3_600_000);
    const db = set(writeDb$);
    const [changed] = await db
      .update(connectors)
      .set({
        chatAccessAllowed: allowed,
        chatAccessExpiresAt: expiresAt,
        updatedAt: at,
      })
      .where(
        and(
          connectorAccessAccountOwner(owner),
          eq(connectors.id, connectionId),
          or(
            ne(connectors.chatAccessAllowed, allowed),
            sql`${connectors.chatAccessExpiresAt} IS DISTINCT FROM ${sql.param(expiresAt, connectors.chatAccessExpiresAt)}::timestamp`,
          ),
        ),
      )
      .returning({
        ...policyColumns(),
        auditEventId: connectorAccountAuditSql("account.access_changed").as(
          "audit_event_id",
        ),
      });
    signal.throwIfAborted();
    const row =
      changed ??
      (
        await db
          .select(policyColumns())
          .from(connectors)
          .where(
            and(
              connectorAccessAccountOwner(owner),
              eq(connectors.id, connectionId),
            ),
          )
          .limit(1)
      )[0];
    signal.throwIfAborted();
    if (!row) {
      return null;
    }
    await set(synchronizeChatConnectorAutomationAccounts$, owner, signal);
    return accountPolicy(row, at);
  },
);

export const setChatConnectorCurrent$ = command(
  async (
    { set },
    owner: ChatConnectorAccessOwner,
    connectionId: string,
    signal: AbortSignal,
  ) => {
    const db = set(writeDb$);
    const saved = await settle(
      (async () => {
        return parseRawRows(
          object({ connector_id: uuid() }),
          await db.execute(saveChatConnectorCurrentSql(owner, connectionId)),
        );
      })(),
      signal,
    );
    if (!saved.ok) {
      // A concurrent deletion can win after the statement has read the account.
      if (
        owner.target.kind === "custom" &&
        isForeignKeyViolation(
          saved.error,
          "fk_chat_thread_connector_selections_custom_connector",
        )
      ) {
        return false;
      }
      throw saved.error;
    }
    if (saved.value.length === 0) {
      return false;
    }
    await set(synchronizeChatConnectorAutomationAccounts$, owner, signal);
    return true;
  },
);

export const approveMemberConnectorAccount$ = command(
  async (
    { set },
    owner: ChatConnectorAccessOwner,
    connectionId: string,
    signal: AbortSignal,
  ) => {
    const at = nowDate();
    const expiresAt = approvalExpiry(at);
    const selected = parseRawRows(
      object({ connector_id: uuid() }),
      await set(writeDb$).execute(
        approveMemberConnectorAccountSql(owner, connectionId, at, expiresAt),
      ),
    );
    signal.throwIfAborted();
    if (selected.length === 0) {
      return false;
    }
    await set(synchronizeChatConnectorAutomationAccounts$, owner, signal);
    return true;
  },
);
