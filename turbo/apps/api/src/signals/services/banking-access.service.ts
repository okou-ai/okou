import { command } from "ccstate";
import {
  and,
  eq,
  gt,
  inArray,
  isNull,
  or,
  type InferSelectModel,
} from "drizzle-orm";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import {
  bankingAccessAuditEvents,
  bankingAccounts,
  bankingAgentEnablements,
  bankingConnections,
  type BankingOperationScope,
} from "@okouai/db/schema/banking";
import type { AgentAuthContext } from "../../types/auth";
import { nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import type { BankingErrorResponse } from "./banking.service";

const PROVIDER = "finicity";
export type BankingAuth = Extract<AgentAuthContext, { readonly orgId: string }>;

export type BankingAccountRow = InferSelectModel<typeof bankingAccounts>;

interface AuthorizedBankingAccess {
  readonly connectionId: string;
  readonly providerCustomerId: string;
  readonly runId: string;
  readonly accounts: readonly BankingAccountRow[];
  readonly account?: BankingAccountRow;
}

type BankingAccessResult =
  | { readonly ok: true; readonly access: AuthorizedBankingAccess }
  | { readonly ok: false; readonly response: BankingErrorResponse };

interface BankingGrantContext {
  readonly connectionId: string;
  readonly providerCustomerId: string;
  readonly accountProviderIds: readonly string[];
  readonly operationScopes: readonly BankingOperationScope[];
  readonly allowAutomationRuns: boolean;
}

function forbidden(message: string): BankingErrorResponse {
  return {
    status: 403,
    body: { error: { code: "BANKING_ACCESS_DENIED", message } },
  };
}
function isUnattendedTriggerSource(triggerSource: string | null): boolean {
  return (
    triggerSource === "proactive" ||
    triggerSource === "automation-schedule" ||
    triggerSource === "automation-event"
  );
}

/** Authorization and audits finish before their gateway observes cancellation. */
export const recordBankingAudit$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly runId: string;
      readonly action: BankingOperationScope;
      readonly status: "allowed" | "denied";
      readonly connectionId?: string;
      readonly providerAccountId?: string;
      readonly failureCode?: string;
    },
  ): Promise<void> => {
    const db = set(writeDb$);

    await db.insert(bankingAccessAuditEvents).values({
      orgId: args.orgId,
      userId: args.userId,
      runId: args.runId,
      connectionId: args.connectionId ?? null,
      providerAccountId: args.providerAccountId ?? null,
      action: args.action,
      status: args.status,
      failureCode: args.failureCode ?? null,
    });
  },
);

function bankingRunColumns() {
  return {
    runId: activeAgentRuns.runId,
    triggerSource: activeAgentRuns.triggerSource,
  };
}

function bankingRunPredicate(auth: BankingAuth) {
  return and(
    eq(activeAgentRuns.runId, auth.runId),
    eq(activeAgentRuns.orgId, auth.orgId),
    eq(activeAgentRuns.userId, auth.userId),
  );
}

function bankingGrantColumns() {
  return {
    connectionId: bankingConnections.id,
    providerCustomerId: bankingConnections.providerCustomerId,
    accountProviderIds: bankingAgentEnablements.accountProviderIds,
    operationScopes: bankingAgentEnablements.operationScopes,
    allowAutomationRuns: bankingAgentEnablements.allowAutomationRuns,
  };
}

function bankingGrantPredicate(auth: BankingAuth, nowValue: Date) {
  return and(
    eq(bankingConnections.orgId, auth.orgId),
    eq(bankingConnections.userId, auth.userId),
    eq(bankingConnections.provider, PROVIDER),
    or(
      eq(bankingConnections.status, "active"),
      eq(bankingConnections.status, "repair_required"),
    ),
    isNull(bankingConnections.revokedAt),
    isNull(bankingConnections.deletedAt),
    or(
      isNull(bankingConnections.consentExpiresAt),
      gt(bankingConnections.consentExpiresAt, nowValue),
    ),
    eq(bankingAgentEnablements.orgId, auth.orgId),
    eq(bankingAgentEnablements.userId, auth.userId),
    isNull(bankingAgentEnablements.revokedAt),
    gt(bankingAgentEnablements.expiresAt, nowValue),
  );
}

const denyBankingAccess$ = command(
  async (
    { set },
    auth: BankingAuth,
    action: BankingOperationScope,
    providerAccountId: string | undefined,
    args: {
      readonly failureCode: string;
      readonly message: string;
      readonly connectionId?: string;
    },
  ): Promise<BankingAccessResult> => {
    await set(recordBankingAudit$, {
      orgId: auth.orgId,
      userId: auth.userId,
      runId: auth.runId,
      action,
      status: "denied",
      connectionId: args.connectionId,
      providerAccountId,
      failureCode: args.failureCode,
    });
    return {
      ok: false,
      response: forbidden(args.message),
    };
  },
);

function bankingAccountsPredicate(
  auth: BankingAuth,
  grant: BankingGrantContext,
) {
  return and(
    eq(bankingAccounts.connectionId, grant.connectionId),
    eq(bankingAccounts.orgId, auth.orgId),
    eq(bankingAccounts.userId, auth.userId),
    eq(bankingAccounts.enabled, true),
    isNull(bankingAccounts.repairRequiredAt),
    inArray(bankingAccounts.providerAccountId, grant.accountProviderIds),
  );
}

export const authorizeBankingAccess$ = command(
  async (
    { get, set },
    auth: BankingAuth,
    action: BankingOperationScope,
    providerAccountId: string | undefined,
  ): Promise<BankingAccessResult> => {
    const db = get(db$);
    const [run] = await db
      .select(bankingRunColumns())
      .from(activeAgentRuns)
      .where(bankingRunPredicate(auth))
      .limit(1);
    if (!run) {
      return await set(denyBankingAccess$, auth, action, providerAccountId, {
        failureCode: "RUN_NOT_FOUND",
        message: "Banking access requires a current Okou run",
      });
    }

    const nowValue = nowDate();
    const grants = await db
      .select(bankingGrantColumns())
      .from(bankingConnections)
      .innerJoin(
        bankingAgentEnablements,
        eq(bankingAgentEnablements.connectionId, bankingConnections.id),
      )
      .where(bankingGrantPredicate(auth, nowValue));
    const [connection] = grants;
    if (!connection) {
      return await set(denyBankingAccess$, auth, action, providerAccountId, {
        failureCode: "NO_ACTIVE_GRANT",
        message: "Banking is not enabled for this member",
      });
    }

    const scoped = grants.filter((row) => {
      return row.operationScopes.includes(action);
    });
    if (scoped.length === 0) {
      return await set(denyBankingAccess$, auth, action, providerAccountId, {
        connectionId: connection.connectionId,
        failureCode: "SCOPE_NOT_ALLOWED",
        message: `Banking operation is not enabled: ${action}`,
      });
    }

    const eligible = isUnattendedTriggerSource(run.triggerSource)
      ? scoped.filter((row) => {
          return row.allowAutomationRuns;
        })
      : scoped;
    if (eligible.length === 0) {
      // Historical audit rows persist the former "SCHEDULE_NOT_ALLOWED" code;
      // nothing filters on the literal, so new denials emit the automation name.
      return await set(denyBankingAccess$, auth, action, providerAccountId, {
        connectionId: connection.connectionId,
        failureCode: "AUTOMATION_NOT_ALLOWED",
        message: "Banking is not enabled for automation runs",
      });
    }

    // The provider connection is unique per member. Combine only accounts
    // from grants that independently permit this action and trigger.
    const grant = {
      ...connection,
      accountProviderIds: [
        ...new Set(
          eligible.flatMap((row) => {
            return row.accountProviderIds;
          }),
        ),
      ],
    };
    if (
      providerAccountId &&
      !grant.accountProviderIds.includes(providerAccountId)
    ) {
      return await set(denyBankingAccess$, auth, action, providerAccountId, {
        connectionId: grant.connectionId,
        failureCode: "ACCOUNT_NOT_ALLOWED",
        message: "Banking account is not enabled for this member",
      });
    }

    if (grant.accountProviderIds.length === 0) {
      return {
        ok: true,
        access: {
          connectionId: grant.connectionId,
          providerCustomerId: grant.providerCustomerId,
          runId: run.runId,
          accounts: [],
        },
      };
    }

    const accounts: readonly BankingAccountRow[] = await db
      .select()
      .from(bankingAccounts)
      .where(bankingAccountsPredicate(auth, grant));
    const account = providerAccountId
      ? accounts.find((row) => {
          return row.providerAccountId === providerAccountId;
        })
      : undefined;
    if (providerAccountId && !account) {
      return await set(denyBankingAccess$, auth, action, providerAccountId, {
        connectionId: grant.connectionId,
        failureCode: "ACCOUNT_NOT_ACTIVE",
        message: "Banking account is not active",
      });
    }

    return {
      ok: true,
      access: {
        connectionId: grant.connectionId,
        providerCustomerId: grant.providerCustomerId,
        runId: run.runId,
        accounts,
        account,
      },
    };
  },
);
