import {
  getChatgptRefreshSecretName,
  getChatgptSecretName,
  isChatgptRefreshError,
  isTerminalChatgptRefreshErrorCode,
  refreshChatgptToken,
} from "@okouai/connectors/auth-providers/model-providers/codex-oauth/oauth";
import { isOAuthProviderHttpError } from "@okouai/connectors/auth-providers/oauth/error";
import { modelProviderAccounts } from "@okouai/db/runtime/model-provider-account";
import { modelProviderAccountSecrets } from "@okouai/db/schema/model-provider-account";
import { command } from "ccstate";
import { and, asc, eq, isNull, lte, or } from "drizzle-orm";

import { optionalEnv } from "../../lib/env";
import { logger } from "../../lib/log";
import { now, nowDate } from "../../lib/time";
import { db$ } from "../external/db";
import {
  type RealtimeMember,
  publishPersonalModelProvidersChangedSafely$,
} from "../external/realtime";
import { settle } from "../utils";
import { readJwtExp } from "./codex-auth-json-parser";
import { decryptStoredSecretValue } from "./crypto.utils";
import {
  markPersonalSubscriptionGrantRejected$,
  persistPersonalSubscriptionRefresh$,
  type PersonalSubscriptionSecretWrite,
} from "./personal-subscription-refresh-persistence.service";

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
  readonly encryptedRefreshToken: string | null;
}

interface CodexRefreshGroupMember extends CodexRefreshAccountRow {
  readonly encryptedRefreshToken: string;
}

interface RejectedCodexAccount {
  readonly orgId: string;
  readonly userId: string;
  readonly id: string;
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

function accountNeedsRefresh(
  account: CodexRefreshAccountRow,
  refreshBefore: Date,
): boolean {
  return (
    account.tokenExpiresAt === null ||
    account.tokenExpiresAt.getTime() <= refreshBefore.getTime()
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
    readonly refreshBefore: Date;
  },
  signal: AbortSignal,
) {
  const groupsByRefreshToken = new Map<string, CodexRefreshGroupMember[]>();
  const missingRefreshDueAccounts: RejectedCodexAccount[] = [];
  let decryptFailures = 0;

  for (const account of args.accounts) {
    signal.throwIfAborted();
    const isDue = accountNeedsRefresh(account, args.refreshBefore);
    const { encryptedRefreshToken } = account;
    if (!encryptedRefreshToken) {
      if (isDue) {
        missingRefreshDueAccounts.push({
          ...account,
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
          ...account,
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

const markCodexAccountsRejected$ = command(
  async (
    { set },
    args: {
      readonly accounts: readonly RejectedCodexAccount[];
      readonly errorCode: string | null;
    },
    signal: AbortSignal,
  ): Promise<{
    readonly reconnectMarked: number;
    readonly changedMembers: readonly RealtimeMember[];
  }> => {
    const refreshSecretName = getChatgptRefreshSecretName();
    const accessSecretName = getChatgptSecretName();
    let reconnectMarked = 0;
    const changedMembers: RealtimeMember[] = [];
    for (const account of args.accounts) {
      signal.throwIfAborted();
      const marked = await set(
        markPersonalSubscriptionGrantRejected$,
        {
          orgId: account.orgId,
          userId: account.userId,
          accountId: account.id,
          type: CODEX_ACCOUNT_TYPE,
          refreshSecretName,
          expectedRefreshSecretEncryptedValue:
            account.expectedRefreshSecretEncryptedValue,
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
        changedMembers.push({ orgId: account.orgId, userId: account.userId });
      }
    }
    return { reconnectMarked, changedMembers };
  },
);

const persistCodexGroupRefresh$ = command(
  async (
    { set },
    args: {
      readonly members: readonly CodexRefreshGroupMember[];
      readonly tokenExpiresAt: Date;
      readonly secretWrites: readonly PersonalSubscriptionSecretWrite[];
    },
    signal: AbortSignal,
  ): Promise<{
    readonly updatedAccounts: number;
    readonly changedMembers: readonly RealtimeMember[];
  }> => {
    const refreshSecretName = getChatgptRefreshSecretName();
    let updatedAccounts = 0;
    const changedMembers: RealtimeMember[] = [];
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
        changedMembers.push({ orgId: member.orgId, userId: member.userId });
      }
    }
    return { updatedAccounts, changedMembers };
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
    },
    signal: AbortSignal,
  ): Promise<{
    readonly refreshed: number;
    readonly updatedAccounts: number;
    readonly reconnectMarked: number;
    readonly failedGroups: number;
    readonly changedMembers: readonly RealtimeMember[];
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
          markCodexAccountsRejected$,
          {
            accounts: args.members.map((member) => {
              return {
                ...member,
                expectedRefreshSecretEncryptedValue:
                  member.encryptedRefreshToken,
              };
            }),
            errorCode: terminalErrorCode,
          },
          signal,
        );
        return {
          refreshed: 0,
          updatedAccounts: 0,
          reconnectMarked: rejected.reconnectMarked,
          failedGroups: 0,
          changedMembers: rejected.changedMembers,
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
        changedMembers: [],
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
      },
      signal,
    );
    return {
      refreshed: 1,
      updatedAccounts: persisted.updatedAccounts,
      reconnectMarked: 0,
      failedGroups: 0,
      changedMembers: persisted.changedMembers,
    };
  },
);

const loadConnectedCodexAccountsWithRefreshSecrets$ = command(
  async (
    { get },
    refreshBefore: Date,
    signal: AbortSignal,
  ): Promise<readonly CodexRefreshAccountRow[] | null> => {
    const db = get(db$);
    const activeCodex = and(
      eq(modelProviderAccounts.type, CODEX_ACCOUNT_TYPE),
      eq(modelProviderAccounts.needsReconnect, false),
      isNull(modelProviderAccounts.disconnectedAt),
    );
    const [dueAccount] = await db
      .select({ id: modelProviderAccounts.id })
      .from(modelProviderAccounts)
      .where(
        and(
          activeCodex,
          or(
            isNull(modelProviderAccounts.tokenExpiresAt),
            lte(modelProviderAccounts.tokenExpiresAt, refreshBefore),
          ),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!dueAccount) {
      return null;
    }

    // Load every connected Codex account and its refresh secret in one query so
    // sibling rows sharing a refresh token rotate together.
    const accounts = await db
      .select({
        id: modelProviderAccounts.id,
        orgId: modelProviderAccounts.orgId,
        userId: modelProviderAccounts.userId,
        tokenExpiresAt: modelProviderAccounts.tokenExpiresAt,
        encryptedRefreshToken: modelProviderAccountSecrets.encryptedValue,
      })
      .from(modelProviderAccounts)
      .leftJoin(
        modelProviderAccountSecrets,
        and(
          eq(
            modelProviderAccountSecrets.modelProviderAccountId,
            modelProviderAccounts.id,
          ),
          eq(modelProviderAccountSecrets.name, getChatgptRefreshSecretName()),
        ),
      )
      .where(activeCodex)
      .orderBy(
        asc(modelProviderAccounts.tokenExpiresAt),
        asc(modelProviderAccounts.id),
      );
    signal.throwIfAborted();
    return accounts.length > 0 ? accounts : null;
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
    const accounts = await set(
      loadConnectedCodexAccountsWithRefreshSecrets$,
      refreshBefore,
      signal,
    );
    if (!accounts) {
      return emptyResult();
    }

    const { groupsByRefreshToken, missingRefreshDueAccounts, decryptFailures } =
      await groupCodexAccountsByRefreshToken(
        { accounts, refreshBefore },
        signal,
      );

    const changedMembers = new Map<string, RealtimeMember>();
    const missingOutcome = await set(
      markCodexAccountsRejected$,
      { accounts: missingRefreshDueAccounts, errorCode: null },
      signal,
    );
    let reconnectMarked = missingOutcome.reconnectMarked;
    for (const member of missingOutcome.changedMembers) {
      changedMembers.set(JSON.stringify([member.orgId, member.userId]), member);
    }

    const dueGroups = [...groupsByRefreshToken.entries()].filter(
      ([, members]) => {
        return members.some((member) => {
          return accountNeedsRefresh(member, refreshBefore);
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
        { clientId, refreshToken, members },
        signal,
      );
      refreshed += outcome.refreshed;
      updatedAccounts += outcome.updatedAccounts;
      reconnectMarked += outcome.reconnectMarked;
      failedGroups += outcome.failedGroups;
      for (const member of outcome.changedMembers) {
        changedMembers.set(
          JSON.stringify([member.orgId, member.userId]),
          member,
        );
      }
    }

    for (const member of changedMembers.values()) {
      signal.throwIfAborted();
      await set(publishPersonalModelProvidersChangedSafely$, member);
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
