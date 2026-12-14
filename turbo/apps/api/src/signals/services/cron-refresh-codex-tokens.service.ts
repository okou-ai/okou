import {
  getChatgptRefreshSecretName,
  getChatgptSecretName,
  isChatgptRefreshError,
  isTerminalChatgptRefreshErrorCode,
  refreshChatgptToken,
} from "@okouai/connectors/auth-providers/model-providers/codex-oauth/oauth";
import { isOAuthProviderHttpError } from "@okouai/connectors/auth-providers/oauth/error";
import type { ModelProviderSubscriptionUsageCache } from "@okouai/db/jsonb-contracts/model-provider-account";
import {
  modelProviderAccounts,
  modelProviderAccountSecrets,
} from "@okouai/db/schema/model-provider-account";
import { command } from "ccstate";
import { and, asc, eq, inArray, isNull, lte, or, sql } from "drizzle-orm";

import { optionalEnv } from "../../lib/env";
import { logger } from "../../lib/log";
import { now } from "../../lib/time";
import { db$ } from "../external/db";
import { publishPersonalModelProvidersChangedSafely } from "../external/realtime";
import { settle } from "../utils";
import { readJwtExp } from "./codex-auth-json-parser";
import { decryptStoredSecretValue } from "./crypto.utils";
import {
  markPersonalSubscriptionGrantRejected$,
  persistPersonalSubscriptionRefresh$,
  type PersonalSubscriptionSecretWrite,
} from "./personal-subscription-refresh-persistence.service";
import {
  CODEX_EARLY_REFRESH_COOLDOWN_MS,
  isCodexEarlyRefreshDue,
} from "./subscription-usage-cache";

const L = logger("cron-refresh-codex-tokens");

const CODEX_ACCOUNT_TYPE = "codex-oauth-token" as const;
const CODEX_TOKEN_REFRESH_HORIZON_MS = 24 * 60 * 60 * 1000;
const OAUTH_REFRESH_TIMEOUT_MS = 15_000;
const FALLBACK_ACCESS_TOKEN_TTL_MS = 15 * 60 * 1000;

interface CodexRefreshAccountRow {
  readonly id: string;
  readonly orgId: string;
  readonly userId: string;
  readonly tokenExpiresAt: Date | null;
  readonly subscriptionUsageCache: ModelProviderSubscriptionUsageCache | null;
}

interface CodexRefreshGroupMember extends CodexRefreshAccountRow {
  readonly encryptedRefreshToken: string;
}

interface MissingRefreshAccount {
  readonly account: CodexRefreshAccountRow;
  readonly expectedRefreshSecretEncryptedValue: string | null;
}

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

function accountNeedsExpiryRefresh(
  account: CodexRefreshAccountRow,
  refreshBefore: Date,
): boolean {
  return (
    account.tokenExpiresAt === null ||
    account.tokenExpiresAt.getTime() <= refreshBefore.getTime()
  );
}

function accountNeedsRefresh(
  account: CodexRefreshAccountRow,
  refreshBefore: Date,
  nowMs: number,
): boolean {
  return (
    accountNeedsExpiryRefresh(account, refreshBefore) ||
    isCodexEarlyRefreshDue(account.subscriptionUsageCache, nowMs)
  );
}

function resolveRefreshedTokenExpiresAt(args: {
  readonly startedAtMs: number;
  readonly accessToken: string;
  readonly expiresIn?: number;
}): Date {
  if (
    typeof args.expiresIn === "number" &&
    Number.isFinite(args.expiresIn) &&
    args.expiresIn > 0
  ) {
    return new Date(args.startedAtMs + args.expiresIn * 1000);
  }
  const jwtExp = readJwtExp(args.accessToken);
  if (jwtExp !== null && Number.isFinite(jwtExp) && jwtExp > 0) {
    return new Date(jwtExp * 1000);
  }
  return new Date(args.startedAtMs + FALLBACK_ACCESS_TOKEN_TTL_MS);
}

function buildCodexRefreshSecretWrites(args: {
  readonly accessToken: string;
  readonly refreshToken: string | null;
}): readonly PersonalSubscriptionSecretWrite[] {
  const accessTokenSecretName = getChatgptSecretName();
  const refreshTokenSecretName = getChatgptRefreshSecretName();
  const writes: PersonalSubscriptionSecretWrite[] = [
    {
      name: accessTokenSecretName,
      value: args.accessToken,
      description: `Personal ${CODEX_ACCOUNT_TYPE} account secret: ${accessTokenSecretName}`,
    },
  ];
  const rotatedRefreshToken = args.refreshToken?.trim();
  if (rotatedRefreshToken) {
    writes.push({
      name: refreshTokenSecretName,
      value: rotatedRefreshToken,
      description: `Personal ${CODEX_ACCOUNT_TYPE} account secret: ${refreshTokenSecretName}`,
    });
  }
  return writes;
}

async function groupCodexAccountsByRefreshToken(
  args: {
    readonly accounts: readonly CodexRefreshAccountRow[];
    readonly encryptedRefreshByAccountId: ReadonlyMap<string, string>;
    readonly refreshBefore: Date;
    readonly nowMs: number;
  },
  signal: AbortSignal,
) {
  const groupsByRefreshToken = new Map<string, CodexRefreshGroupMember[]>();
  const missingRefreshDueAccounts: MissingRefreshAccount[] = [];
  let decryptFailures = 0;

  for (const account of args.accounts) {
    signal.throwIfAborted();
    const isDue = accountNeedsRefresh(account, args.refreshBefore, args.nowMs);
    const encryptedRefreshToken = args.encryptedRefreshByAccountId.get(
      account.id,
    );
    if (!encryptedRefreshToken) {
      if (isDue) {
        missingRefreshDueAccounts.push({
          account,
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
          account,
          expectedRefreshSecretEncryptedValue: encryptedRefreshToken,
        });
      }
      continue;
    }

    const members = groupsByRefreshToken.get(plaintextRefreshToken) ?? [];
    members.push({ ...account, encryptedRefreshToken });
    groupsByRefreshToken.set(plaintextRefreshToken, members);
  }

  return { groupsByRefreshToken, missingRefreshDueAccounts, decryptFailures };
}

const markMissingCodexRefreshAccounts$ = command(
  async (
    { set },
    accounts: readonly MissingRefreshAccount[],
    signal: AbortSignal,
  ): Promise<{
    readonly reconnectMarked: number;
    readonly changedUserIds: readonly string[];
  }> => {
    const refreshSecretName = getChatgptRefreshSecretName();
    const accessSecretName = getChatgptSecretName();
    let reconnectMarked = 0;
    const changedUserIds: string[] = [];
    for (const missing of accounts) {
      signal.throwIfAborted();
      const marked = await set(
        markPersonalSubscriptionGrantRejected$,
        {
          orgId: missing.account.orgId,
          userId: missing.account.userId,
          accountId: missing.account.id,
          type: CODEX_ACCOUNT_TYPE,
          refreshSecretName,
          expectedRefreshSecretEncryptedValue:
            missing.expectedRefreshSecretEncryptedValue,
          accessTokenSecretName: accessSecretName,
          errorCode: null,
        },
        signal,
      );
      signal.throwIfAborted();
      if (!marked) {
        continue;
      }
      reconnectMarked += 1;
      if (marked.disconnectedAt === null) {
        changedUserIds.push(missing.account.userId);
      }
    }
    return { reconnectMarked, changedUserIds };
  },
);

const markCodexGroupRejected$ = command(
  async (
    { set },
    args: {
      readonly members: readonly CodexRefreshGroupMember[];
      readonly errorCode: string;
    },
    signal: AbortSignal,
  ): Promise<{
    readonly reconnectMarked: number;
    readonly changedUserIds: readonly string[];
  }> => {
    const refreshSecretName = getChatgptRefreshSecretName();
    const accessSecretName = getChatgptSecretName();
    let reconnectMarked = 0;
    const changedUserIds: string[] = [];
    for (const member of args.members) {
      signal.throwIfAborted();
      const marked = await set(
        markPersonalSubscriptionGrantRejected$,
        {
          orgId: member.orgId,
          userId: member.userId,
          accountId: member.id,
          type: CODEX_ACCOUNT_TYPE,
          refreshSecretName,
          expectedRefreshSecretEncryptedValue: member.encryptedRefreshToken,
          accessTokenSecretName: accessSecretName,
          errorCode: args.errorCode,
        },
        signal,
      );
      signal.throwIfAborted();
      if (!marked) {
        continue;
      }
      reconnectMarked += 1;
      if (marked.disconnectedAt === null) {
        changedUserIds.push(member.userId);
      }
    }
    return { reconnectMarked, changedUserIds };
  },
);

const persistCodexGroupRefresh$ = command(
  async (
    { set },
    args: {
      readonly members: readonly CodexRefreshGroupMember[];
      readonly tokenExpiresAt: Date;
      readonly secretWrites: readonly PersonalSubscriptionSecretWrite[];
      readonly earlyRefreshRetryAfterMs?: number;
    },
    signal: AbortSignal,
  ): Promise<{
    readonly updatedAccounts: number;
    readonly changedUserIds: readonly string[];
  }> => {
    const refreshSecretName = getChatgptRefreshSecretName();
    let updatedAccounts = 0;
    const changedUserIds: string[] = [];
    for (const member of args.members) {
      signal.throwIfAborted();
      const persisted = await set(
        persistPersonalSubscriptionRefresh$,
        {
          orgId: member.orgId,
          userId: member.userId,
          accountId: member.id,
          type: CODEX_ACCOUNT_TYPE,
          expectedRefreshSecret: {
            name: refreshSecretName,
            encryptedValue: member.encryptedRefreshToken,
          },
          requireNotNeedsReconnect: true,
          clearReconnectState: false,
          tokenExpiresAt: args.tokenExpiresAt,
          secretWrites: args.secretWrites,
          subscriptionUsageCacheUpdate: {
            kind: "clear-codex-auth-recovery",
            ...(args.earlyRefreshRetryAfterMs !== undefined
              ? { earlyRefreshRetryAfterMs: args.earlyRefreshRetryAfterMs }
              : {}),
          },
          featureSwitchContext: {},
        },
        signal,
      );
      signal.throwIfAborted();
      if (!persisted) {
        continue;
      }
      updatedAccounts += 1;
      if (persisted.disconnectedAt === null) {
        changedUserIds.push(member.userId);
      }
    }
    return { updatedAccounts, changedUserIds };
  },
);

function resolveTerminalCodexRefreshErrorCode(error: unknown): string | null {
  if (
    isChatgptRefreshError(error) &&
    isTerminalChatgptRefreshErrorCode(error.code)
  ) {
    return error.code;
  }
  if (
    isOAuthProviderHttpError(error) &&
    error.status === 400 &&
    error.oauthError === "invalid_grant"
  ) {
    return "invalid_grant";
  }
  return null;
}

const refreshCodexGroup$ = command(
  async (
    { set },
    args: {
      readonly clientId: string;
      readonly refreshToken: string;
      readonly members: readonly CodexRefreshGroupMember[];
      readonly earlyRefreshOnly: boolean;
    },
    signal: AbortSignal,
  ): Promise<{
    readonly refreshed: number;
    readonly updatedAccounts: number;
    readonly reconnectMarked: number;
    readonly failedGroups: number;
    readonly changedUserIds: readonly string[];
  }> => {
    const startedAtMs = now();
    const attemptSignal = AbortSignal.any([
      signal,
      AbortSignal.timeout(OAUTH_REFRESH_TIMEOUT_MS),
    ]);
    const refreshResult = await settle(
      refreshChatgptToken(args.clientId, args.refreshToken, attemptSignal),
      signal,
    );
    signal.throwIfAborted();

    if (!refreshResult.ok) {
      const { error } = refreshResult;
      const terminalErrorCode = resolveTerminalCodexRefreshErrorCode(error);
      if (terminalErrorCode) {
        const rejected = await set(
          markCodexGroupRejected$,
          {
            members: args.members,
            errorCode: terminalErrorCode,
          },
          signal,
        );
        return {
          refreshed: 0,
          updatedAccounts: 0,
          reconnectMarked: rejected.reconnectMarked,
          failedGroups: 0,
          changedUserIds: rejected.changedUserIds,
        };
      }
      L.warn("Scheduled Codex token refresh failed", {
        accountCount: args.members.length,
        ...(isChatgptRefreshError(error)
          ? {
              errorCode: error.code,
              upstreamErrorCode: error.upstreamCode,
            }
          : isOAuthProviderHttpError(error)
            ? {
                httpStatus: error.status,
                upstreamErrorCode: error.oauthError ?? null,
              }
            : {}),
        error: error instanceof Error ? error.message : String(error),
      });
      return {
        refreshed: 0,
        updatedAccounts: 0,
        reconnectMarked: 0,
        failedGroups: 1,
        changedUserIds: [],
      };
    }

    const tokenExpiresAt = resolveRefreshedTokenExpiresAt({
      startedAtMs,
      accessToken: refreshResult.value.accessToken,
      expiresIn: refreshResult.value.expiresIn,
    });
    const secretWrites = buildCodexRefreshSecretWrites({
      accessToken: refreshResult.value.accessToken,
      refreshToken: refreshResult.value.refreshToken,
    });
    const persisted = await set(
      persistCodexGroupRefresh$,
      {
        members: args.members,
        tokenExpiresAt,
        secretWrites,
        ...(args.earlyRefreshOnly
          ? {
              earlyRefreshRetryAfterMs:
                startedAtMs + CODEX_EARLY_REFRESH_COOLDOWN_MS,
            }
          : {}),
      },
      signal,
    );
    return {
      refreshed: 1,
      updatedAccounts: persisted.updatedAccounts,
      reconnectMarked: 0,
      failedGroups: 0,
      changedUserIds: persisted.changedUserIds,
    };
  },
);

const loadConnectedCodexAccountsWithRefreshSecrets$ = command(
  async (
    { get },
    refreshBefore: Date,
    signal: AbortSignal,
  ): Promise<{
    readonly accounts: readonly CodexRefreshAccountRow[];
    readonly encryptedRefreshByAccountId: ReadonlyMap<string, string>;
  } | null> => {
    const db = get(db$);
    const [dueAccount] = await db
      .select({ id: modelProviderAccounts.id })
      .from(modelProviderAccounts)
      .where(
        and(
          eq(modelProviderAccounts.type, CODEX_ACCOUNT_TYPE),
          eq(modelProviderAccounts.needsReconnect, false),
          isNull(modelProviderAccounts.disconnectedAt),
          or(
            isNull(modelProviderAccounts.tokenExpiresAt),
            lte(modelProviderAccounts.tokenExpiresAt, refreshBefore),
            sql`${modelProviderAccounts.subscriptionUsageCache}->>'codexRefreshRequestedAtMs' IS NOT NULL`,
          ),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!dueAccount) {
      return null;
    }

    // Load every connected Codex account so sibling rows sharing the same
    // refresh token rotate together even if their tokenExpiresAt values differ.
    const accounts = await db
      .select({
        id: modelProviderAccounts.id,
        orgId: modelProviderAccounts.orgId,
        userId: modelProviderAccounts.userId,
        tokenExpiresAt: modelProviderAccounts.tokenExpiresAt,
        subscriptionUsageCache: modelProviderAccounts.subscriptionUsageCache,
      })
      .from(modelProviderAccounts)
      .where(
        and(
          eq(modelProviderAccounts.type, CODEX_ACCOUNT_TYPE),
          eq(modelProviderAccounts.needsReconnect, false),
          isNull(modelProviderAccounts.disconnectedAt),
        ),
      )
      .orderBy(
        asc(modelProviderAccounts.tokenExpiresAt),
        asc(modelProviderAccounts.id),
      );
    signal.throwIfAborted();
    if (accounts.length === 0) {
      return null;
    }

    const refreshSecretRows = await db
      .select({
        modelProviderAccountId:
          modelProviderAccountSecrets.modelProviderAccountId,
        encryptedValue: modelProviderAccountSecrets.encryptedValue,
      })
      .from(modelProviderAccountSecrets)
      .where(
        and(
          inArray(
            modelProviderAccountSecrets.modelProviderAccountId,
            accounts.map((account) => {
              return account.id;
            }),
          ),
          eq(modelProviderAccountSecrets.name, getChatgptRefreshSecretName()),
        ),
      );
    signal.throwIfAborted();

    return {
      accounts,
      encryptedRefreshByAccountId: new Map(
        refreshSecretRows.map((row) => {
          return [row.modelProviderAccountId, row.encryptedValue] as const;
        }),
      ),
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

    const nowMs = now();
    const refreshBefore = new Date(nowMs + CODEX_TOKEN_REFRESH_HORIZON_MS);
    const loaded = await set(
      loadConnectedCodexAccountsWithRefreshSecrets$,
      refreshBefore,
      signal,
    );
    if (!loaded) {
      return emptyResult();
    }

    const { groupsByRefreshToken, missingRefreshDueAccounts, decryptFailures } =
      await groupCodexAccountsByRefreshToken(
        {
          accounts: loaded.accounts,
          encryptedRefreshByAccountId: loaded.encryptedRefreshByAccountId,
          refreshBefore,
          nowMs,
        },
        signal,
      );

    const changedUserIds = new Set<string>();
    const missingOutcome = await set(
      markMissingCodexRefreshAccounts$,
      missingRefreshDueAccounts,
      signal,
    );
    let reconnectMarked = missingOutcome.reconnectMarked;
    for (const userId of missingOutcome.changedUserIds) {
      changedUserIds.add(userId);
    }

    const dueGroups = [...groupsByRefreshToken.entries()].filter(
      ([, members]) => {
        return members.some((member) => {
          return accountNeedsRefresh(member, refreshBefore, nowMs);
        });
      },
    );

    let refreshed = 0;
    let updatedAccounts = 0;
    let failedGroups = decryptFailures;

    for (const [refreshToken, members] of dueGroups) {
      signal.throwIfAborted();
      const earlyRefreshOnly = !members.some((member) => {
        return accountNeedsExpiryRefresh(member, refreshBefore);
      });
      const outcome = await set(
        refreshCodexGroup$,
        { clientId, refreshToken, members, earlyRefreshOnly },
        signal,
      );
      refreshed += outcome.refreshed;
      updatedAccounts += outcome.updatedAccounts;
      reconnectMarked += outcome.reconnectMarked;
      failedGroups += outcome.failedGroups;
      for (const userId of outcome.changedUserIds) {
        changedUserIds.add(userId);
      }
    }

    for (const userId of changedUserIds) {
      signal.throwIfAborted();
      await publishPersonalModelProvidersChangedSafely(userId);
      signal.throwIfAborted();
    }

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
