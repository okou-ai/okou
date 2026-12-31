import type { BankingWorkspaceStatus } from "@okouai/api-contracts/contracts/banking";
import {
  bankingAccounts,
  bankingAgentEnablements,
  bankingConnections,
  bankingConnectSessions,
} from "@okouai/db/schema/banking";
import { command } from "ccstate";
import { chatActionRequests as actions } from "@okouai/db/schema/chat-action-request";
import {
  and,
  exists,
  lte,
  desc,
  eq,
  isNull,
  or,
  type InferSelectModel,
} from "drizzle-orm";

import { nowDate } from "../../lib/time";
import { db$, type ReadonlyDb } from "../external/db";

export interface BankingOwner {
  readonly orgId: string;
  readonly userId: string;
}

type UserErrorStatus = 400 | 403 | 404 | 409 | 502 | 503;

export interface UserErrorResponse {
  readonly status: UserErrorStatus;
  readonly body: {
    readonly error: {
      readonly code: string;
      readonly message: string;
    };
  };
}

type BankingConnectionRow = InferSelectModel<typeof bankingConnections>;

const PROVIDER = "finicity";

export function bankingConnectionCondition(owner: BankingOwner) {
  return and(
    eq(bankingConnections.orgId, owner.orgId),
    eq(bankingConnections.userId, owner.userId),
    eq(bankingConnections.provider, PROVIDER),
    isNull(bankingConnections.revokedAt),
    isNull(bankingConnections.deletedAt),
    or(
      eq(bankingConnections.status, "active"),
      eq(bankingConnections.status, "repair_required"),
    ),
  );
}

export const findBankingConnection$ = command(
  async (
    { get },
    owner: BankingOwner,
  ): Promise<BankingConnectionRow | null> => {
    const db = get(db$);
    const [connection] = await db
      .select()
      .from(bankingConnections)
      .where(bankingConnectionCondition(owner))
      .limit(1);

    return connection ?? null;
  },
);

function matchingAction(
  db: ReadonlyDb,
  owner: BankingOwner,
  actionId?: string,
) {
  return actionId
    ? exists(
        db
          .select({ id: actions.id })
          .from(actions)
          .where(
            and(
              eq(actions.id, actionId),
              eq(actions.orgId, owner.orgId),
              eq(actions.userId, owner.userId),
              eq(actions.actionType, "bank.access"),
              lte(actions.createdAt, bankingAgentEnablements.updatedAt),
            ),
          ),
      )
    : undefined;
}

export const bankingManagementStatusBody$ = command(
  async (
    { get, set },
    owner: BankingOwner,
    actionId?: string,
  ): Promise<BankingWorkspaceStatus> => {
    const db = get(db$);

    const connection = await set(findBankingConnection$, owner);
    if (!connection) {
      return { connection: null, session: null, grant: null };
    }

    const [accountRows, sessionRows, grantRows] = await Promise.all([
      db
        .select()
        .from(bankingAccounts)
        .where(
          and(
            eq(bankingAccounts.connectionId, connection.id),
            eq(bankingAccounts.orgId, owner.orgId),
            eq(bankingAccounts.userId, owner.userId),
            eq(bankingAccounts.enabled, true),
          ),
        ),
      db
        .select()
        .from(bankingConnectSessions)
        .where(
          and(
            eq(bankingConnectSessions.orgId, owner.orgId),
            eq(bankingConnectSessions.userId, owner.userId),
            eq(bankingConnectSessions.connectionId, connection.id),
          ),
        )
        .orderBy(desc(bankingConnectSessions.createdAt))
        .limit(1),
      db
        .select()
        .from(bankingAgentEnablements)
        .where(
          and(
            eq(bankingAgentEnablements.orgId, owner.orgId),
            eq(bankingAgentEnablements.userId, owner.userId),
            eq(bankingAgentEnablements.connectionId, connection.id),
            matchingAction(db, owner, actionId),
          ),
        )
        .limit(1),
    ]);
    const session = sessionRows[0] ?? null;

    const accountIdByProviderId = new Map(
      accountRows.map((account) => {
        return [account.providerAccountId, account.id] as const;
      }),
    );
    const grant = grantRows[0];
    const grantStatus = grant
      ? grant.revokedAt
        ? "revoked"
        : !grant.expiresAt || grant.expiresAt.getTime() <= nowDate().getTime()
          ? "expired"
          : "active"
      : null;
    const repairInstitutions = new Map<
      string,
      {
        readonly institutionLoginId: string;
        readonly institutionName: string | null;
      }
    >();
    for (const account of accountRows) {
      if (account.repairRequiredAt && account.institutionLoginId) {
        repairInstitutions.set(account.institutionLoginId, {
          institutionLoginId: account.institutionLoginId,
          institutionName: account.institutionName,
        });
      }
    }

    return {
      connection: {
        id: connection.id,
        status: repairInstitutions.size > 0 ? "repair_required" : "active",
        accounts: accountRows.map((account) => {
          return {
            id: account.id,
            name: account.displayName,
            institutionName: account.institutionName,
            type: account.accountType,
            last4: account.accountNumberLast4,
            repairRequired: account.repairRequiredAt !== null,
          };
        }),
        repairInstitutions: [...repairInstitutions.values()],
      },
      session: session
        ? {
            id: session.id,
            mode: session.mode,
            status: session.status,
            institutionLoginId: session.institutionLoginId,
          }
        : null,
      grant:
        grant && grantStatus
          ? {
              status: grantStatus,
              accountIds: grant.accountProviderIds.flatMap((providerId) => {
                const accountId = accountIdByProviderId.get(providerId);
                return accountId ? [accountId] : [];
              }),
              purpose: grant.purpose,
              expiresAt: grant.expiresAt?.toISOString() ?? null,
            }
          : null,
    };
  },
);
