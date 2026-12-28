import { getChatgptRefreshSecretName } from "@okouai/connectors/auth-providers/model-providers/codex-oauth/oauth";
import {
  modelProviderAccounts,
  modelProviderAccountSecrets,
} from "@okouai/db/schema/model-provider-account";
import { command } from "ccstate";
import { and, asc, eq, isNull, lte, notInArray, or, sql } from "drizzle-orm";

import { optionalEnv } from "../../lib/env";
import { logger } from "../../lib/log";
import { nowDate } from "../../lib/time";
import { db$ } from "../external/db";
import type { RealtimeMember } from "../external/realtime";
import { settle } from "../utils";
import {
  CODEX_ACCOUNT_TYPE,
  codexIdentityMatchCondition,
  markCodexAccountsRejected$,
  publishChangedCodexMembers$,
  refreshCodexGroup$,
  type CodexRefreshAccountRow,
  type CodexRefreshGroupMember,
  type RejectedCodexAccount,
} from "./codex-token-refresh.service";
import { decryptStoredSecretValue } from "./crypto.utils";

const L = logger("cron-refresh-codex-tokens");

const CODEX_TOKEN_REFRESH_HORIZON_MS = 24 * 60 * 60 * 1000;

export interface RefreshCodexTokensResult {
  readonly checked: number;
  readonly groups: number;
  readonly refreshed: number;
  readonly updatedAccounts: number;
  readonly reconnectMarked: number;
  readonly failedGroups: number;
}

function emptyResult(): RefreshCodexTokensResult {
  return {
    checked: 0,
    groups: 0,
    refreshed: 0,
    updatedAccounts: 0,
    reconnectMarked: 0,
    failedGroups: 0,
  };
}

const codexRefreshAccountColumns = Object.freeze({
  id: modelProviderAccounts.id,
  orgId: modelProviderAccounts.orgId,
  userId: modelProviderAccounts.userId,
  externalAccountId: modelProviderAccounts.externalAccountId,
  accountEmail: modelProviderAccounts.accountEmail,
  tokenExpiresAt: modelProviderAccounts.tokenExpiresAt,
  needsReconnect: modelProviderAccounts.needsReconnect,
  encryptedRefreshToken: modelProviderAccountSecrets.encryptedValue,
});

async function groupCodexAccountsByRefreshToken(
  args: {
    readonly accounts: readonly CodexRefreshAccountRow[];
    readonly dueAccountIds: ReadonlySet<string>;
  },
  signal: AbortSignal,
) {
  const groupsByRefreshToken = new Map<string, CodexRefreshGroupMember[]>();
  const missingRefreshDueAccounts: RejectedCodexAccount[] = [];
  let decryptFailures = 0;

  for (const account of args.accounts) {
    signal.throwIfAborted();
    const isDue = args.dueAccountIds.has(account.id);
    const { encryptedRefreshToken } = account;
    if (!encryptedRefreshToken) {
      if (isDue) {
        missingRefreshDueAccounts.push({
          orgId: account.orgId,
          userId: account.userId,
          id: account.id,
          expectedRefreshSecretEncryptedValue: null,
        });
      }
      continue;
    }

    const decrypted = await settle(
      decryptStoredSecretValue(encryptedRefreshToken),
      signal,
    );
    signal.throwIfAborted();
    if (!decrypted.ok) {
      L.warn("Failed to decrypt Codex refresh token", {
        accountId: account.id,
        orgId: account.orgId,
        error:
          decrypted.error instanceof Error
            ? decrypted.error.message
            : String(decrypted.error),
      });
      if (isDue) {
        decryptFailures += 1;
      }
      continue;
    }

    const plaintextRefreshToken = decrypted.value.trim();
    if (!plaintextRefreshToken) {
      if (isDue) {
        missingRefreshDueAccounts.push({
          orgId: account.orgId,
          userId: account.userId,
          id: account.id,
          expectedRefreshSecretEncryptedValue: encryptedRefreshToken,
        });
      }
      continue;
    }

    const members = groupsByRefreshToken.get(plaintextRefreshToken) ?? [];
    members.push({
      id: account.id,
      orgId: account.orgId,
      userId: account.userId,
      needsReconnect: account.needsReconnect,
      encryptedRefreshToken,
    });
    groupsByRefreshToken.set(plaintextRefreshToken, members);
  }

  return { groupsByRefreshToken, missingRefreshDueAccounts, decryptFailures };
}

const loadScopedCodexAccountsWithRefreshSecrets$ = command(
  async (
    { get },
    refreshBefore: Date,
    signal: AbortSignal,
  ): Promise<{
    readonly accounts: readonly CodexRefreshAccountRow[];
    readonly dueAccountIds: ReadonlySet<string>;
  } | null> => {
    const db = get(db$);
    const connectedCodex = and(
      eq(modelProviderAccounts.type, CODEX_ACCOUNT_TYPE),
      isNull(modelProviderAccounts.disconnectedAt),
    );
    const activeCodex = and(
      connectedCodex,
      eq(modelProviderAccounts.needsReconnect, false),
    );
    const refreshSecretName = getChatgptRefreshSecretName();
    const dueAccounts = await db
      .select(codexRefreshAccountColumns)
      .from(modelProviderAccounts)
      .leftJoin(
        modelProviderAccountSecrets,
        and(
          eq(
            modelProviderAccountSecrets.modelProviderAccountId,
            modelProviderAccounts.id,
          ),
          eq(modelProviderAccountSecrets.name, refreshSecretName),
        ),
      )
      .where(
        and(
          activeCodex,
          or(
            isNull(modelProviderAccounts.tokenExpiresAt),
            lte(modelProviderAccounts.tokenExpiresAt, refreshBefore),
          ),
        ),
      )
      .orderBy(
        sql`${modelProviderAccounts.tokenExpiresAt} ASC NULLS FIRST`,
        asc(modelProviderAccounts.id),
      );
    signal.throwIfAborted();
    if (dueAccounts.length === 0) {
      return null;
    }

    const dueIds = dueAccounts.map((account) => {
      return account.id;
    });
    const dueAccountIds = new Set(dueIds);
    const dueWithRefreshToken = dueAccounts.filter((account) => {
      return account.encryptedRefreshToken !== null;
    });
    const identityMatch = codexIdentityMatchCondition(dueWithRefreshToken);
    if (!identityMatch) {
      return { accounts: dueAccounts, dueAccountIds };
    }

    // Load connected same-identity candidate siblings (including bindings marked
    // needsReconnect from an earlier race) so unrelated non-due bindings are
    // never fetched or KMS-decrypted while shared refresh tokens rotate and heal
    // together across organizations.
    const siblingAccounts = await db
      .select(codexRefreshAccountColumns)
      .from(modelProviderAccounts)
      .innerJoin(
        modelProviderAccountSecrets,
        and(
          eq(
            modelProviderAccountSecrets.modelProviderAccountId,
            modelProviderAccounts.id,
          ),
          eq(modelProviderAccountSecrets.name, refreshSecretName),
        ),
      )
      .where(
        and(
          connectedCodex,
          notInArray(modelProviderAccounts.id, dueIds),
          identityMatch,
        ),
      )
      .orderBy(
        sql`${modelProviderAccounts.tokenExpiresAt} ASC NULLS FIRST`,
        asc(modelProviderAccounts.id),
      );
    signal.throwIfAborted();
    return {
      accounts: [...dueAccounts, ...siblingAccounts],
      dueAccountIds,
    };
  },
);

export const refreshCodexTokens$ = command(
  async ({ set }, signal: AbortSignal): Promise<RefreshCodexTokensResult> => {
    const clientId = optionalEnv("CODEX_OAUTH_CLIENT_ID")?.trim();
    if (!clientId) {
      L.warn("CODEX_OAUTH_CLIENT_ID is not configured; skipping Codex refresh");
      return emptyResult();
    }

    const refreshBefore = new Date(
      nowDate().getTime() + CODEX_TOKEN_REFRESH_HORIZON_MS,
    );
    const loaded = await set(
      loadScopedCodexAccountsWithRefreshSecrets$,
      refreshBefore,
      signal,
    );
    if (!loaded) {
      return emptyResult();
    }

    const { accounts, dueAccountIds } = loaded;
    const { groupsByRefreshToken, missingRefreshDueAccounts, decryptFailures } =
      await groupCodexAccountsByRefreshToken(
        { accounts, dueAccountIds },
        signal,
      );

    const changedMembers: RealtimeMember[] = [];
    const missingOutcome = await set(
      markCodexAccountsRejected$,
      { accounts: missingRefreshDueAccounts, errorCode: null },
      signal,
    );
    let reconnectMarked = missingOutcome.reconnectMarked;
    changedMembers.push(...missingOutcome.changedMembers);

    const dueGroups = [...groupsByRefreshToken.entries()].filter(
      ([, members]) => {
        return members.some((member) => {
          return dueAccountIds.has(member.id);
        });
      },
    );

    let refreshed = 0;
    let updatedAccounts = 0;
    let failedGroups = decryptFailures;

    for (const [refreshToken, members] of dueGroups) {
      signal.throwIfAborted();
      const outcome = await set(
        refreshCodexGroup$,
        { clientId, refreshToken, members, featureSwitchContext: {} },
        signal,
      );
      refreshed += outcome.refreshed;
      updatedAccounts += outcome.updatedAccounts;
      reconnectMarked += outcome.reconnectMarked;
      failedGroups += outcome.failedGroups;
      changedMembers.push(...outcome.changedMembers);
    }

    await set(publishChangedCodexMembers$, changedMembers, signal);

    const checked =
      missingRefreshDueAccounts.length +
      dueGroups.reduce((total, [, members]) => {
        return total + members.length;
      }, 0);

    return {
      checked,
      groups: dueGroups.length,
      refreshed,
      updatedAccounts,
      reconnectMarked,
      failedGroups,
    };
  },
);
