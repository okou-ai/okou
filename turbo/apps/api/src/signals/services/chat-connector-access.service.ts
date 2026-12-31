import { connectorMutation } from "./connector-mutation";
import type { UserPermissionGrantExpiresIn } from "@okouai/api-contracts/validators/user-permission-grants";
import { connectorAccountAuditSql } from "./audit-event-sql";
import { command, computed, type Computed } from "ccstate";
import type { ConnectorAccountPolicyChoice } from "@okouai/api-contracts/contracts/chat-connector-access";
import { connectors } from "@okouai/db/runtime/connector";
import { and, asc, eq, or, ne, sql, type SQL } from "drizzle-orm";
import { object, uuid } from "zod";

import { parseRawRows } from "../../lib/db-raw-rows";
import { isForeignKeyViolation } from "../../lib/pg-errors";
import { nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import { settle } from "../utils";
import {
  approvalExpirySql,
  saveChatConnectorCurrentSql,
  type ChatConnectorAccessOwner,
} from "./chat-connector-access-sql";
import {
  connectorAccessAccountOwner,
  type ConnectorAccessOwner,
} from "./connector-access-owner";
import { synchronizeChatConnectorAutomationAccounts$ } from "./chat-connector-automation-accounts.service";
import { memberConnectorAccountAllowed } from "./member-connector-account-access";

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

const applyConnectorAccountPolicy$ = command(
  async (
    { set },
    args: {
      readonly owner: ConnectorAccessOwner;
      readonly connectionId: string;
      readonly allowed: boolean;
      readonly expiresAt: Date | SQL | null;
      readonly expiresDistinct: SQL;
      readonly at: Date;
    },
    signal: AbortSignal,
  ) => {
    const db = set(writeDb$);
    const [changed] = await db
      .update(connectors)
      .set({
        chatAccessAllowed: args.allowed,
        chatAccessExpiresAt: args.expiresAt,
        updatedAt: args.at,
      })
      .where(
        and(
          connectorAccessAccountOwner(args.owner),
          eq(connectors.id, args.connectionId),
          or(
            ne(connectors.chatAccessAllowed, args.allowed),
            args.expiresDistinct,
          ),
        ),
      )
      .returning({
        streamSeq: connectorMutation().as("stream_seq"),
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
              connectorAccessAccountOwner(args.owner),
              eq(connectors.id, args.connectionId),
            ),
          )
          .limit(1)
      )[0];
    signal.throwIfAborted();
    if (!row) {
      return null;
    }
    await set(synchronizeChatConnectorAutomationAccounts$, args.owner, signal);
    return accountPolicy(row, args.at);
  },
);

export const grantMemberConnectorAccount$ = command(
  async (
    { set },
    owner: ConnectorAccessOwner,
    connectionId: string,
    duration: UserPermissionGrantExpiresIn,
    signal: AbortSignal,
  ) => {
    const at = nowDate();
    const hours = policyDurationHours[`allow-${duration}`];
    const expiresAt =
      hours === null
        ? sql`NULL::timestamp`
        : approvalExpirySql(new Date(at.getTime() + hours * 3_600_000));
    return await set(
      applyConnectorAccountPolicy$,
      {
        owner,
        connectionId,
        allowed: true,
        expiresAt,
        expiresDistinct: sql`${connectors.chatAccessExpiresAt} IS DISTINCT FROM ${expiresAt}`,
        at,
      },
      signal,
    );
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
    const expiresAt =
      hours === null ? null : new Date(at.getTime() + hours * 3_600_000);
    return await set(
      applyConnectorAccountPolicy$,
      {
        owner,
        connectionId,
        allowed: policy !== "deny",
        expiresAt,
        expiresDistinct: sql`${connectors.chatAccessExpiresAt} IS DISTINCT FROM ${sql.param(expiresAt, connectors.chatAccessExpiresAt)}::timestamp`,
        at,
      },
      signal,
    );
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
        isForeignKeyViolation(
          saved.error,
          owner.target.kind === "builtin"
            ? "fk_chat_thread_connector_selections_connector_slug"
            : "fk_chat_thread_connector_selections_custom_connector",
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
