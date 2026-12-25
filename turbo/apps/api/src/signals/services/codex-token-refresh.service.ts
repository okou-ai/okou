import {
  getChatgptRefreshSecretName,
  getChatgptSecretName,
  isChatgptRefreshError,
  isTerminalChatgptRefreshErrorCode,
  refreshChatgptToken,
} from "@okouai/connectors/auth-providers/model-providers/codex-oauth/oauth";
import { isOAuthProviderHttpError } from "@okouai/connectors/auth-providers/oauth/error";
import type { FeatureSwitchContext } from "@okouai/core/feature-switch";
import {
  modelProviderAccounts,
  modelProviderAccountSecrets,
} from "@okouai/db/schema/model-provider-account";
import { command } from "ccstate";
import {
  and,
  asc,
  eq,
  inArray,
  isNull,
  ne,
  or,
  sql,
  type SQL,
} from "drizzle-orm";

import { optionalEnv } from "../../lib/env";
import { logger } from "../../lib/log";
import { deadlineAfter, now } from "../../lib/time";
import { rootSignal$ } from "../context/root";
import { db$ } from "../external/db";
import {
  publishPersonalModelProvidersChangedSafely$,
  type RealtimeMember,
} from "../external/realtime";
import { settle } from "../utils";
import { readJwtExp } from "./codex-auth-json-parser";
import { decryptStoredSecretValue } from "./crypto.utils";
import {
  SubscriptionCredentialDecryptionError,
  personalSubscriptionAccountCiphertextsFromRows,
  personalSubscriptionAccountCiphertextsReadPlan,
  personalSubscriptionCredentialValues,
  type PersonalSubscriptionAccountCiphertexts,
} from "./model-provider-account.service";
import { OAUTH_REFRESH_TIMEOUT_MS } from "./oauth-refresh-failure.service";
import {
  markPersonalSubscriptionGrantRejected$,
  persistPersonalSubscriptionRefresh$,
  runSubscriptionQuery$,
  type PersonalSubscriptionSecretWrite,
} from "./personal-subscription-refresh-persistence.service";

const L = logger("codex-token-refresh");

export const CODEX_ACCOUNT_TYPE = "codex-oauth-token" as const;
const CODEX_FORCE_REFRESH_COOLDOWN_MS = 2 * 60 * 1000;
const FALLBACK_ACCESS_TOKEN_TTL_MS = 15 * 60 * 1000;

export interface CodexRefreshAccountRow {
  readonly id: string;
  readonly orgId: string;
  readonly userId: string;
  readonly externalAccountId: string | null;
  readonly accountEmail: string | null;
  readonly tokenExpiresAt: Date | null;
  readonly needsReconnect: boolean;
  readonly encryptedRefreshToken: string | null;
}

export interface CodexRefreshGroupMember {
  readonly id: string;
  readonly orgId: string;
  readonly userId: string;
  readonly runId?: string;
  readonly needsReconnect: boolean;
  readonly encryptedRefreshToken: string;
}

export interface RejectedCodexAccount {
  readonly orgId: string;
  readonly userId: string;
  readonly id: string;
  readonly runId?: string;
  readonly expectedRefreshSecretEncryptedValue: string | null;
}

export interface CodexGroupRefreshOutcome {
  readonly kind: "refreshed" | "rejected" | "failed";
  readonly refreshed: number;
  readonly updatedAccounts: number;
  readonly updatedAccountIds: ReadonlySet<string>;
  readonly reconnectMarked: number;
  readonly markedAccountIds: ReadonlySet<string>;
  readonly failedGroups: number;
  readonly changedMembers: readonly RealtimeMember[];
  readonly accessToken: string | null;
  readonly tokenExpiresAt: Date | null;
}

export type CodexOnDemandRefreshResult =
  | {
      readonly kind: "available";
      readonly refreshed: boolean;
      readonly tokenExpiresAt: Date | null;
      readonly values: ReadonlyMap<string, string>;
    }
  | { readonly kind: "reconnect-required" }
  | { readonly kind: "refresh-failed" }
  | { readonly kind: "unavailable" };

interface CodexAccountScope {
  readonly orgId: string;
  readonly userId: string;
  readonly accountId: string;
  readonly runId?: string;
}

export function codexIdentityMatchCondition(
  accounts: readonly {
    readonly externalAccountId: string | null;
    readonly accountEmail: string | null;
  }[],
): SQL | null {
  const externalAccountIds = [
    ...new Set(
      accounts.flatMap((account) => {
        const trimmed = account.externalAccountId?.trim();
        return trimmed ? [trimmed] : [];
      }),
    ),
  ];
  const normalizedEmails = [
    ...new Set(
      accounts.flatMap((account) => {
        const trimmed = account.accountEmail?.trim().toLowerCase();
        return trimmed ? [trimmed] : [];
      }),
    ),
  ];
  const predicates: SQL[] = [];
  if (externalAccountIds.length > 0) {
    predicates.push(
      inArray(modelProviderAccounts.externalAccountId, externalAccountIds),
    );
  }
  if (normalizedEmails.length > 0) {
    predicates.push(
      inArray(
        sql`lower(${modelProviderAccounts.accountEmail})`,
        normalizedEmails,
      ),
    );
  }
  const [first, second] = predicates;
  if (!first) {
    return null;
  }
  return second ? (or(first, second) ?? first) : first;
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

function isWithinRefreshCooldown(
  account: PersonalSubscriptionAccountCiphertexts["account"],
  nowMs: number,
): boolean {
  const lastRefreshedAtMs = account.subscriptionUsageCache?.lastRefreshedAtMs;
  if (
    typeof lastRefreshedAtMs !== "number" ||
    !Number.isFinite(lastRefreshedAtMs)
  ) {
    return false;
  }
  const elapsedMs = nowMs - lastRefreshedAtMs;
  if (elapsedMs < 0 || elapsedMs >= CODEX_FORCE_REFRESH_COOLDOWN_MS) {
    return false;
  }
  return (
    account.tokenExpiresAt !== null && account.tokenExpiresAt.getTime() > nowMs
  );
}

async function decryptRequestedCodexSecrets(
  secrets: readonly {
    readonly name: string;
    readonly encryptedValue: string;
  }[],
  requestedNames: readonly string[],
  featureSwitchContext: FeatureSwitchContext,
  signal: AbortSignal,
): Promise<Map<string, string>> {
  const requestedSet = new Set(requestedNames);
  const matchingRows = secrets.filter((row) => {
    return requestedSet.has(row.name);
  });
  const decrypted = await settle(
    personalSubscriptionCredentialValues(matchingRows, featureSwitchContext),
    signal,
  );
  signal.throwIfAborted();
  if (!decrypted.ok) {
    throw new SubscriptionCredentialDecryptionError(
      CODEX_ACCOUNT_TYPE,
      decrypted.error,
    );
  }
  return new Map(decrypted.value);
}

export const publishChangedCodexMembers$ = command(
  async (
    { set },
    members: readonly RealtimeMember[],
    signal: AbortSignal,
  ): Promise<void> => {
    const uniqueMembers = new Map<string, RealtimeMember>();
    for (const member of members) {
      uniqueMembers.set(JSON.stringify([member.orgId, member.userId]), member);
    }
    for (const member of uniqueMembers.values()) {
      signal.throwIfAborted();
      await set(publishPersonalModelProvidersChangedSafely$, member);
      signal.throwIfAborted();
    }
  },
);

export const markCodexAccountsRejected$ = command(
  async (
    { set },
    args: {
      readonly accounts: readonly RejectedCodexAccount[];
      readonly errorCode: string | null;
    },
    signal: AbortSignal,
  ): Promise<{
    readonly reconnectMarked: number;
    readonly markedAccountIds: ReadonlySet<string>;
    readonly changedMembers: readonly RealtimeMember[];
  }> => {
    const refreshSecretName = getChatgptRefreshSecretName();
    const accessSecretName = getChatgptSecretName();
    let reconnectMarked = 0;
    const markedAccountIds = new Set<string>();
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
          ...(account.runId === undefined ? {} : { runId: account.runId }),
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
      markedAccountIds.add(account.id);
      if (marked.disconnectedAt === null) {
        changedMembers.push({ orgId: account.orgId, userId: account.userId });
      }
    }
    return { reconnectMarked, markedAccountIds, changedMembers };
  },
);

const persistCodexGroupRefresh$ = command(
  async (
    { set },
    args: {
      readonly members: readonly CodexRefreshGroupMember[];
      readonly tokenExpiresAt: Date;
      readonly secretWrites: readonly PersonalSubscriptionSecretWrite[];
      readonly featureSwitchContext: FeatureSwitchContext;
    },
    signal: AbortSignal,
  ): Promise<{
    readonly updatedAccounts: number;
    readonly updatedAccountIds: ReadonlySet<string>;
    readonly changedMembers: readonly RealtimeMember[];
  }> => {
    const refreshSecretName = getChatgptRefreshSecretName();
    let updatedAccounts = 0;
    const updatedAccountIds = new Set<string>();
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
          ...(member.runId === undefined ? {} : { runId: member.runId }),
          expectedRefreshSecret: {
            name: refreshSecretName,
            encryptedValue: member.encryptedRefreshToken,
          },
          requireNotNeedsReconnect: false,
          clearReconnectState: true,
          tokenExpiresAt: args.tokenExpiresAt,
          secretWrites: args.secretWrites,
          featureSwitchContext: args.featureSwitchContext,
        },
        signal,
      );
      signal.throwIfAborted();
      if (!persisted) {
        continue;
      }
      updatedAccounts += 1;
      updatedAccountIds.add(member.id);
      if (persisted.disconnectedAt === null) {
        changedMembers.push({ orgId: member.orgId, userId: member.userId });
      }
    }
    return { updatedAccounts, updatedAccountIds, changedMembers };
  },
);

export const refreshCodexGroup$ = command(
  async (
    { set },
    args: {
      readonly clientId: string;
      readonly refreshToken: string;
      readonly members: readonly CodexRefreshGroupMember[];
      readonly featureSwitchContext: FeatureSwitchContext;
    },
    signal: AbortSignal,
  ): Promise<CodexGroupRefreshOutcome> => {
    const startedAtMs = now();
    const attemptSignal = AbortSignal.any([
      signal,
      deadlineAfter(OAUTH_REFRESH_TIMEOUT_MS),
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
        const accountsToMark = args.members
          .filter((member) => {
            return !member.needsReconnect;
          })
          .map((member) => {
            return {
              orgId: member.orgId,
              userId: member.userId,
              id: member.id,
              ...(member.runId === undefined ? {} : { runId: member.runId }),
              expectedRefreshSecretEncryptedValue: member.encryptedRefreshToken,
            };
          });
        const rejected = await set(
          markCodexAccountsRejected$,
          {
            accounts: accountsToMark,
            errorCode: terminalErrorCode,
          },
          signal,
        );
        return {
          kind: "rejected",
          refreshed: 0,
          updatedAccounts: 0,
          updatedAccountIds: new Set(),
          reconnectMarked: rejected.reconnectMarked,
          markedAccountIds: rejected.markedAccountIds,
          failedGroups: 0,
          changedMembers: rejected.changedMembers,
          accessToken: null,
          tokenExpiresAt: null,
        };
      }
      L.warn("Codex token refresh failed", {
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
        kind: "failed",
        refreshed: 0,
        updatedAccounts: 0,
        updatedAccountIds: new Set(),
        reconnectMarked: 0,
        markedAccountIds: new Set(),
        failedGroups: 1,
        changedMembers: [],
        accessToken: null,
        tokenExpiresAt: null,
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
        featureSwitchContext: args.featureSwitchContext,
      },
      signal,
    );
    return {
      kind: "refreshed",
      refreshed: 1,
      updatedAccounts: persisted.updatedAccounts,
      updatedAccountIds: persisted.updatedAccountIds,
      reconnectMarked: 0,
      markedAccountIds: new Set(),
      failedGroups: 0,
      changedMembers: persisted.changedMembers,
      accessToken: refreshResult.value.accessToken,
      tokenExpiresAt,
    };
  },
);

const readCodexAccountCiphertexts$ = command(
  async (
    { get },
    args: CodexAccountScope,
    signal: AbortSignal,
  ): Promise<PersonalSubscriptionAccountCiphertexts | null> => {
    const plan = personalSubscriptionAccountCiphertextsReadPlan({
      orgId: args.orgId,
      userId: args.userId,
      type: CODEX_ACCOUNT_TYPE,
      sourceId: args.accountId,
      ...(args.runId === undefined ? {} : { runId: args.runId }),
    });
    const read = get(db$)
      .select(plan.columns)
      .from(plan.from)
      .leftJoin(plan.join.table, plan.join.on)
      .where(plan.where);
    const rows = await get(runSubscriptionQuery$)(read, signal);
    signal.throwIfAborted();
    return personalSubscriptionAccountCiphertextsFromRows(rows);
  },
);

const loadOnDemandCodexSiblingMembers$ = command(
  async (
    { get },
    args: {
      readonly triggeringAccount: PersonalSubscriptionAccountCiphertexts["account"];
      readonly plaintextRefreshToken: string;
      readonly featureSwitchContext: FeatureSwitchContext;
    },
    signal: AbortSignal,
  ): Promise<readonly CodexRefreshGroupMember[]> => {
    const identityMatch = codexIdentityMatchCondition([args.triggeringAccount]);
    if (!identityMatch) {
      return [];
    }
    const read = get(db$)
      .select({
        id: modelProviderAccounts.id,
        orgId: modelProviderAccounts.orgId,
        userId: modelProviderAccounts.userId,
        needsReconnect: modelProviderAccounts.needsReconnect,
        encryptedRefreshToken: modelProviderAccountSecrets.encryptedValue,
      })
      .from(modelProviderAccounts)
      .innerJoin(
        modelProviderAccountSecrets,
        and(
          eq(
            modelProviderAccountSecrets.modelProviderAccountId,
            modelProviderAccounts.id,
          ),
          eq(modelProviderAccountSecrets.name, getChatgptRefreshSecretName()),
        ),
      )
      .where(
        and(
          eq(modelProviderAccounts.type, CODEX_ACCOUNT_TYPE),
          isNull(modelProviderAccounts.disconnectedAt),
          ne(modelProviderAccounts.id, args.triggeringAccount.id),
          identityMatch,
        ),
      )
      .orderBy(asc(modelProviderAccounts.id));
    const candidates = await get(runSubscriptionQuery$)(read, signal);
    signal.throwIfAborted();

    const matchingSiblings: CodexRefreshGroupMember[] = [];
    for (const candidate of candidates) {
      signal.throwIfAborted();
      const decrypted = await settle(
        decryptStoredSecretValue(
          candidate.encryptedRefreshToken,
          args.featureSwitchContext,
        ),
        signal,
      );
      signal.throwIfAborted();
      if (!decrypted.ok) {
        L.warn("Failed to decrypt sibling Codex refresh token", {
          accountId: candidate.id,
          orgId: candidate.orgId,
          error:
            decrypted.error instanceof Error
              ? decrypted.error.message
              : String(decrypted.error),
        });
        continue;
      }
      if (decrypted.value.trim() !== args.plaintextRefreshToken) {
        continue;
      }
      matchingSiblings.push({
        id: candidate.id,
        orgId: candidate.orgId,
        userId: candidate.userId,
        needsReconnect: candidate.needsReconnect,
        encryptedRefreshToken: candidate.encryptedRefreshToken,
      });
    }
    return matchingSiblings;
  },
);

const reloadAfterCodexCasLoss$ = command(
  async (
    { set },
    args: {
      readonly scope: CodexAccountScope;
      readonly expectedRefreshSecretEncryptedValue: string | null;
      readonly featureSwitchContext: FeatureSwitchContext;
      readonly requestedSecretNames?: readonly string[];
    },
    signal: AbortSignal,
  ): Promise<CodexOnDemandRefreshResult> => {
    const current = await set(readCodexAccountCiphertexts$, args.scope, signal);
    if (!current) {
      return { kind: "unavailable" };
    }
    if (current.account.needsReconnect) {
      return { kind: "reconnect-required" };
    }
    const refreshSecretName = getChatgptRefreshSecretName();
    const accessSecretName = getChatgptSecretName();
    const currentRefreshSecret = current.secrets.find((row) => {
      return row.name === refreshSecretName;
    });
    const currentAccessSecret = current.secrets.find((row) => {
      return row.name === accessSecretName;
    });
    const grantChanged =
      args.expectedRefreshSecretEncryptedValue === null
        ? currentRefreshSecret !== undefined
        : currentRefreshSecret?.encryptedValue !==
          args.expectedRefreshSecretEncryptedValue;
    if (!grantChanged || !currentAccessSecret) {
      return { kind: "refresh-failed" };
    }
    if (!args.requestedSecretNames) {
      return {
        kind: "available",
        refreshed: false,
        tokenExpiresAt: current.account.tokenExpiresAt,
        values: new Map(),
      };
    }
    const values = await decryptRequestedCodexSecrets(
      current.secrets,
      args.requestedSecretNames,
      args.featureSwitchContext,
      signal,
    );
    if (
      args.requestedSecretNames.includes(accessSecretName) &&
      !values.get(accessSecretName)?.trim()
    ) {
      return { kind: "refresh-failed" };
    }
    return {
      kind: "available",
      refreshed: false,
      tokenExpiresAt: current.account.tokenExpiresAt,
      values,
    };
  },
);

const markMissingCodexRefreshToken$ = command(
  async (
    { set },
    args: {
      readonly scope: CodexAccountScope;
      readonly expectedRefreshSecretEncryptedValue: string | null;
      readonly featureSwitchContext: FeatureSwitchContext;
      readonly requestedSecretNames?: readonly string[];
    },
    signal: AbortSignal,
  ): Promise<CodexOnDemandRefreshResult> => {
    const rejected = await set(
      markCodexAccountsRejected$,
      {
        accounts: [
          {
            orgId: args.scope.orgId,
            userId: args.scope.userId,
            id: args.scope.accountId,
            ...(args.scope.runId === undefined
              ? {}
              : { runId: args.scope.runId }),
            expectedRefreshSecretEncryptedValue:
              args.expectedRefreshSecretEncryptedValue,
          },
        ],
        errorCode: null,
      },
      signal,
    );
    await set(publishChangedCodexMembers$, rejected.changedMembers, signal);
    if (rejected.markedAccountIds.has(args.scope.accountId)) {
      return { kind: "reconnect-required" };
    }
    return await set(reloadAfterCodexCasLoss$, args, signal);
  },
);

const executeOnDemandCodexRefresh$ = command(
  async (
    { set },
    args: {
      readonly scope: CodexAccountScope;
      readonly ciphertexts: PersonalSubscriptionAccountCiphertexts;
      readonly clientId: string;
      readonly encryptedRefreshToken: string;
      readonly plaintextRefreshToken: string;
      readonly featureSwitchContext: FeatureSwitchContext;
      readonly requestedSecretNames?: readonly string[];
    },
    signal: AbortSignal,
  ): Promise<CodexOnDemandRefreshResult> => {
    const siblings = await set(
      loadOnDemandCodexSiblingMembers$,
      {
        triggeringAccount: args.ciphertexts.account,
        plaintextRefreshToken: args.plaintextRefreshToken,
        featureSwitchContext: args.featureSwitchContext,
      },
      signal,
    );
    const members: CodexRefreshGroupMember[] = [
      {
        id: args.scope.accountId,
        orgId: args.scope.orgId,
        userId: args.scope.userId,
        ...(args.scope.runId === undefined ? {} : { runId: args.scope.runId }),
        needsReconnect: args.ciphertexts.account.needsReconnect,
        encryptedRefreshToken: args.encryptedRefreshToken,
      },
      ...siblings,
    ];
    const outcome = await set(
      refreshCodexGroup$,
      {
        clientId: args.clientId,
        refreshToken: args.plaintextRefreshToken,
        members,
        featureSwitchContext: args.featureSwitchContext,
      },
      signal,
    );
    await set(publishChangedCodexMembers$, outcome.changedMembers, signal);

    if (outcome.kind === "failed") {
      return { kind: "refresh-failed" };
    }
    if (outcome.kind === "rejected") {
      if (outcome.markedAccountIds.has(args.scope.accountId)) {
        return { kind: "reconnect-required" };
      }
      return await set(
        reloadAfterCodexCasLoss$,
        {
          scope: args.scope,
          expectedRefreshSecretEncryptedValue: args.encryptedRefreshToken,
          featureSwitchContext: args.featureSwitchContext,
          ...(args.requestedSecretNames === undefined
            ? {}
            : { requestedSecretNames: args.requestedSecretNames }),
        },
        signal,
      );
    }
    if (!outcome.updatedAccountIds.has(args.scope.accountId)) {
      return await set(
        reloadAfterCodexCasLoss$,
        {
          scope: args.scope,
          expectedRefreshSecretEncryptedValue: args.encryptedRefreshToken,
          featureSwitchContext: args.featureSwitchContext,
          ...(args.requestedSecretNames === undefined
            ? {}
            : { requestedSecretNames: args.requestedSecretNames }),
        },
        signal,
      );
    }
    if (!args.requestedSecretNames) {
      return {
        kind: "available",
        refreshed: true,
        tokenExpiresAt: outcome.tokenExpiresAt,
        values: new Map(),
      };
    }
    const accessSecretName = getChatgptSecretName();
    const otherRequestedNames = args.requestedSecretNames.filter((name) => {
      return name !== accessSecretName;
    });
    const values =
      otherRequestedNames.length > 0
        ? await decryptRequestedCodexSecrets(
            args.ciphertexts.secrets,
            otherRequestedNames,
            args.featureSwitchContext,
            signal,
          )
        : new Map<string, string>();
    if (
      args.requestedSecretNames.includes(accessSecretName) &&
      outcome.accessToken !== null
    ) {
      values.set(accessSecretName, outcome.accessToken);
    }
    return {
      kind: "available",
      refreshed: true,
      tokenExpiresAt: outcome.tokenExpiresAt,
      values,
    };
  },
);

async function resolveCooldownCodexResult(
  args: {
    readonly ciphertexts: PersonalSubscriptionAccountCiphertexts;
    readonly featureSwitchContext: FeatureSwitchContext;
    readonly requestedSecretNames?: readonly string[];
  },
  signal: AbortSignal,
): Promise<CodexOnDemandRefreshResult | null> {
  const accessSecretName = getChatgptSecretName();
  const accessSecret = args.ciphertexts.secrets.find((row) => {
    return row.name === accessSecretName;
  });
  if (
    accessSecret === undefined ||
    !isWithinRefreshCooldown(args.ciphertexts.account, now())
  ) {
    return null;
  }
  if (!args.requestedSecretNames) {
    return {
      kind: "available",
      refreshed: false,
      tokenExpiresAt: args.ciphertexts.account.tokenExpiresAt,
      values: new Map(),
    };
  }
  const values = await decryptRequestedCodexSecrets(
    args.ciphertexts.secrets,
    args.requestedSecretNames,
    args.featureSwitchContext,
    signal,
  );
  if (
    args.requestedSecretNames.includes(accessSecretName) &&
    !values.get(accessSecretName)?.trim()
  ) {
    return null;
  }
  return {
    kind: "available",
    refreshed: false,
    tokenExpiresAt: args.ciphertexts.account.tokenExpiresAt,
    values,
  };
}

/**
 * Refresh a single Codex personal subscription binding on demand (firewall
 * `forceRefresh: true` or terminal `invalid_credentials` completion), rotating
 * every connected sibling sharing the same plaintext refresh token under pure
 * ciphertext CAS and root-signal ownership.
 */
export const refreshCodexAccountOnDemand$ = command(
  async (
    { get, set },
    args: CodexAccountScope & {
      readonly featureSwitchContext: FeatureSwitchContext;
      readonly requestedSecretNames?: readonly string[];
    },
    signal: AbortSignal,
  ): Promise<CodexOnDemandRefreshResult> => {
    const scope: CodexAccountScope = {
      orgId: args.orgId,
      userId: args.userId,
      accountId: args.accountId,
      ...(args.runId === undefined ? {} : { runId: args.runId }),
    };
    const ciphertexts = await set(readCodexAccountCiphertexts$, scope, signal);
    if (!ciphertexts) {
      return { kind: "unavailable" };
    }
    if (ciphertexts.account.needsReconnect) {
      return { kind: "reconnect-required" };
    }

    const cooledDown = await resolveCooldownCodexResult(
      {
        ciphertexts,
        featureSwitchContext: args.featureSwitchContext,
        ...(args.requestedSecretNames === undefined
          ? {}
          : { requestedSecretNames: args.requestedSecretNames }),
      },
      signal,
    );
    if (cooledDown) {
      return cooledDown;
    }

    const refreshSecretName = getChatgptRefreshSecretName();
    const refreshSecret = ciphertexts.secrets.find((row) => {
      return row.name === refreshSecretName;
    });
    const rootSignal = get(rootSignal$);
    if (!refreshSecret) {
      const outcome = await set(
        markMissingCodexRefreshToken$,
        {
          scope,
          expectedRefreshSecretEncryptedValue: null,
          featureSwitchContext: args.featureSwitchContext,
          ...(args.requestedSecretNames === undefined
            ? {}
            : { requestedSecretNames: args.requestedSecretNames }),
        },
        rootSignal,
      );
      signal.throwIfAborted();
      return outcome;
    }

    const decryptedRefresh = await settle(
      decryptStoredSecretValue(
        refreshSecret.encryptedValue,
        args.featureSwitchContext,
      ),
      signal,
    );
    signal.throwIfAborted();
    if (!decryptedRefresh.ok) {
      throw new SubscriptionCredentialDecryptionError(
        CODEX_ACCOUNT_TYPE,
        decryptedRefresh.error,
      );
    }
    const plaintextRefreshToken = decryptedRefresh.value.trim();
    if (!plaintextRefreshToken) {
      const outcome = await set(
        markMissingCodexRefreshToken$,
        {
          scope,
          expectedRefreshSecretEncryptedValue: refreshSecret.encryptedValue,
          featureSwitchContext: args.featureSwitchContext,
          ...(args.requestedSecretNames === undefined
            ? {}
            : { requestedSecretNames: args.requestedSecretNames }),
        },
        rootSignal,
      );
      signal.throwIfAborted();
      return outcome;
    }

    const clientId = optionalEnv("CODEX_OAUTH_CLIENT_ID")?.trim();
    if (!clientId) {
      L.warn(
        "CODEX_OAUTH_CLIENT_ID is not configured; skipping on-demand Codex refresh",
        {
          accountId: args.accountId,
          orgId: args.orgId,
        },
      );
      return { kind: "refresh-failed" };
    }

    // Upstream token exchange and DB publication follow the API root lifecycle
    // so a rotated refresh token is persisted even if the HTTP caller aborts.
    const outcome = await set(
      executeOnDemandCodexRefresh$,
      {
        scope,
        ciphertexts,
        clientId,
        encryptedRefreshToken: refreshSecret.encryptedValue,
        plaintextRefreshToken,
        featureSwitchContext: args.featureSwitchContext,
        ...(args.requestedSecretNames === undefined
          ? {}
          : { requestedSecretNames: args.requestedSecretNames }),
      },
      rootSignal,
    );
    signal.throwIfAborted();
    return outcome;
  },
);
