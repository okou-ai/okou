import {
  getFrameworkForType,
  type ModelProviderListResponse,
  type PersonalSubscriptionProviderType,
  isPersonalSubscriptionProviderType,
  type ModelProviderResponse,
  type PublishedModelProviderResponse,
  publishedModelProviderTypeSchema,
} from "@okouai/api-contracts/contracts/model-providers";
import {
  getAllowedSecretNamesForType,
  isRuntimeModelProviderType,
  type RuntimeModelProviderType,
  getSecretNamesForAuthMethod,
} from "../../lib/model-provider-config";
import { PERSONAL_SUBSCRIPTION_PROVIDER_TYPES } from "@okouai/api-contracts/contracts/model-provider-types";
import type { FeatureSwitchContext } from "@okouai/core/feature-switch";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { modelProviderAuthSessions } from "@okouai/db/schema/model-provider-auth-session";
import { modelProviders } from "@okouai/db/schema/model-provider";
import {
  modelProviderAccounts,
  modelProviderAccountSecrets,
  modelProviderSubscriptionUsage,
} from "@okouai/db/schema/model-provider-account";
import { command, computed, type Computed } from "ccstate";
import {
  and,
  asc,
  count,
  desc,
  eq,
  exists,
  gt,
  inArray,
  isNull,
  ne,
  notInArray,
  or,
  sql,
  type SQL,
  notExists,
} from "drizzle-orm";
import { badRequestMessage, conflict, notFound } from "../../lib/error";
import { isUniqueViolation, safeSqlStateCode } from "../../lib/pg-errors";
import { nowDate } from "../../lib/time";
import { alias, QueryBuilder, type AnyPgColumn } from "drizzle-orm/pg-core";
import { db$, writeDb$ } from "../external/db";
import { publishPersonalModelProvidersChangedSafely$ } from "../external/realtime";
import { settle, throwIfAbort } from "../utils";
import {
  summaryUsageColumns,
  usageColumns,
  visibleUsage,
  type AccountRow,
  type SummaryUsageFields,
} from "./subscription-usage-storage";
import { fetchClaudeCodeProfileMetadata } from "./claude-code-profile.service";
import { loadUserFeatureSwitchContext$ } from "./feature-switches.service";
import {
  decryptStoredSecretValue,
  encryptStoredSecretValue,
} from "./crypto.utils";
import {
  deviceAuthSessionPublicationSql,
  type DeviceAuthSessionPublication,
} from "./model-provider-device-session-publication";
import {
  logicalProviderIdentityCondition,
  logicalProviderIdentityValues,
  claudeAccountIdentityToApply,
  claudeAccountIdentityValues,
  hasClaudeIdentity,
  type PersonalProviderAccountMetadata,
} from "./model-provider-account-identity";

const MAX_PERSONAL_PROVIDER_ACCOUNTS = 10;
const CODEX_TYPE = "codex-oauth-token";
const CLAUDE_CODE_TYPE = "claude-code-oauth-token";
const ANTIGRAVITY_TYPE = "antigravity";
const CODEX_ACCOUNT_ID_SECRET = "CHATGPT_ACCOUNT_ID";
const ACCOUNT_CONFLICT_MESSAGE =
  "The subscription account changed concurrently. Refresh and try again.";

type RuntimeSubscriptionProviderType = Extract<
  PersonalSubscriptionProviderType,
  RuntimeModelProviderType
>;

export function isRuntimeSubscriptionProviderType(
  type: string | null,
): type is RuntimeSubscriptionProviderType {
  return (
    isPersonalSubscriptionProviderType(type) && isRuntimeModelProviderType(type)
  );
}

type PublishedSubscriptionProviderType = Extract<
  PersonalSubscriptionProviderType,
  PublishedModelProviderResponse["type"]
>;

// Installed clients and type-based mutations retain the published set.
const accountTypes = {
  session: PERSONAL_SUBSCRIPTION_PROVIDER_TYPES,
  published: PERSONAL_SUBSCRIPTION_PROVIDER_TYPES.filter((type) => {
    return publishedModelProviderTypeSchema.safeParse(type).success;
  }),
} as const;
type AccountAccess = keyof typeof accountTypes;

export function isPublishedSubscriptionProviderType(
  type: string,
): type is PublishedSubscriptionProviderType {
  return accountTypes.published.some((candidate) => {
    return candidate === type;
  });
}

export function isPublishedAccount(
  account: ModelProviderResponse,
): account is PublishedModelProviderResponse {
  return isPublishedSubscriptionProviderType(account.type);
}

export type PersonalProviderAccountMutation =
  | { readonly kind: "add" }
  | { readonly kind: "replace-active" }
  | { readonly kind: "reconnect"; readonly accountId: string };

interface EncryptedAccountSecret {
  readonly name: string;
  readonly encryptedValue: string;
  readonly description: string;
}

/** Explicit projection: never read every `model_providers` column, so a
 * rolling deploy survives column drops on the logical provider row. */
const providerColumns = { id: modelProviders.id } as const;
type ProviderRow = { readonly id: string };
export type PersonalProviderAccountErrorResponse =
  | ReturnType<typeof badRequestMessage>
  | ReturnType<typeof notFound>
  | ReturnType<typeof conflict>;

/** Account writers rely on existing unique indexes (one active account per
 * provider, one row per upstream identity). A violation surfaces as 409. */
async function withAccountConflict<T>(
  write: Promise<T>,
): Promise<T | ReturnType<typeof conflict>> {
  const result = await settle(write);
  if (result.ok) {
    return result.value;
  }
  if (isUniqueViolation(result.error)) {
    return conflict(ACCOUNT_CONFLICT_MESSAGE);
  }
  throw result.error;
}

function normalizedText(value: string | null | undefined): string | null {
  const trimmed = value?.trim();
  return trimmed || null;
}

function normalizedEmail(value: string | null | undefined): string | null {
  return normalizedText(value)?.toLowerCase() ?? null;
}

export function accountResponse(account: AccountRow): ModelProviderResponse {
  const { type } = account;
  if (!isPersonalSubscriptionProviderType(type)) {
    throw new Error("Invalid personal subscription provider");
  }
  return {
    id: account.id,
    modelProviderId: account.modelProviderId,
    isActive: account.isActive,
    hideAccountIdentity: account.hideAccountIdentity,
    type,
    framework: getFrameworkForType(type),
    accountEmail: account.hideAccountIdentity ? null : account.accountEmail,
    // xAI supplies a verified subject even when it has no verified email.
    ...(type === "grok" &&
    !account.hideAccountIdentity &&
    !account.accountEmail &&
    account.externalAccountId
      ? { accountLabel: account.externalAccountId }
      : {}),
    workspaceName: account.hideAccountIdentity ? null : account.workspaceName,
    planType: account.planType,
    subscriptionResetSupported: type === CODEX_TYPE,
    needsReconnect: account.needsReconnect,
    lastRefreshErrorCode: account.lastRefreshErrorCode,
    createdAt: account.createdAt.toISOString(),
    updatedAt: account.updatedAt.toISOString(),
  };
}

function accountSummary(
  account: AccountRow,
  shared: SummaryUsageFields,
): PublishedModelProviderResponse {
  const claude = account.type === CLAUDE_CODE_TYPE;
  const summary = accountResponse({
    ...account,
    planType: shared.sharedPlanType ?? account.planType,
    workspaceName: shared.sharedWorkspaceName ?? account.workspaceName,
  });
  if (!isPublishedAccount(summary)) {
    throw new Error("Unpublished subscription in an installed client response");
  }
  return {
    ...summary,
    subscriptionResetPeriod: claude ? null : shared.subscriptionResetPeriod,
    subscriptionNextResetAt: claude
      ? null
      : (shared.subscriptionNextResetAt?.toISOString() ?? null),
  };
}

async function encryptAccountSecrets(
  type: PersonalSubscriptionProviderType,
  values: Readonly<Record<string, string>>,
  featureSwitchContext: FeatureSwitchContext,
  signal: AbortSignal,
): Promise<readonly EncryptedAccountSecret[]> {
  const encrypted: EncryptedAccountSecret[] = [];
  for (const [name, value] of Object.entries(values)) {
    encrypted.push({
      name,
      encryptedValue: await encryptStoredSecretValue(
        value,
        featureSwitchContext,
      ),
      description: `Personal ${type} account secret: ${name}`,
    });
    signal.throwIfAborted();
  }
  return encrypted;
}

export function connectedPersonalAccounts(
  member: { readonly orgId: string; readonly userId: string },
  accountId?: string,
) {
  return and(
    eq(modelProviderAccounts.orgId, member.orgId),
    eq(modelProviderAccounts.userId, member.userId),
    isNull(modelProviderAccounts.disconnectedAt),
    accountId === undefined
      ? undefined
      : eq(modelProviderAccounts.id, accountId),
  );
}

export function personalModelProviderAccountOrder() {
  return [
    modelProviderAccounts.type,
    desc(modelProviderAccounts.isActive),
    asc(modelProviderAccounts.createdAt),
    asc(modelProviderAccounts.id),
  ] as const;
}

export function personalModelProviderAccounts(
  scope$: Computed<{
    readonly orgId: string;
    readonly userId: string;
  }>,
) {
  return computed(async (get): Promise<ModelProviderListResponse> => {
    const accounts = await get(db$)
      .select({ account: modelProviderAccounts, ...summaryUsageColumns() })
      .from(modelProviderAccounts)
      .leftJoin(modelProviderSubscriptionUsage, visibleUsage())
      .where(
        and(
          connectedPersonalAccounts(get(scope$)),
          inArray(modelProviderAccounts.type, accountTypes.published),
        ),
      )
      .orderBy(...personalModelProviderAccountOrder());
    return {
      modelProviders: accounts.map(({ account, ...shared }) => {
        return accountSummary(account, shared);
      }),
    };
  });
}

function accountMetadataValues(args: {
  readonly type: PersonalSubscriptionProviderType;
  readonly metadata: PersonalProviderAccountMetadata | undefined;
  readonly secretValues: Readonly<Record<string, string>>;
}) {
  const externalAccountId =
    args.type === CODEX_TYPE
      ? normalizedText(
          args.metadata?.externalAccountId ??
            args.secretValues[CODEX_ACCOUNT_ID_SECRET],
        )
      : normalizedText(args.metadata?.externalAccountId);
  return {
    externalAccountId,
    accountEmail: normalizedEmail(args.metadata?.accountEmail),
    workspaceName: normalizedText(args.metadata?.workspaceName),
    tokenExpiresAt: args.metadata?.tokenExpiresAt ?? null,
    needsReconnect: false,
    lastRefreshErrorCode: null,
    // An absent Google plan should survive an update to the same identity.
    planType:
      normalizedText(args.metadata?.planType) ??
      (args.type === ANTIGRAVITY_TYPE ? undefined : null),
    updatedAt: nowDate(),
  };
}

function sameClaudeIdentity(
  account: AccountRow,
  email: string | null,
  workspaceName: string | null,
): boolean {
  return (
    email !== null &&
    workspaceName !== null &&
    normalizedEmail(account.accountEmail) === email &&
    normalizedText(account.workspaceName)?.toLowerCase() ===
      workspaceName.toLowerCase()
  );
}

function identityMatches(
  account: AccountRow,
  type: PersonalSubscriptionProviderType,
  metadata: ReturnType<typeof accountMetadataValues>,
): boolean {
  if (type === CODEX_TYPE) {
    return (
      metadata.externalAccountId !== null &&
      account.externalAccountId === metadata.externalAccountId
    );
  }
  if (account.externalAccountId && metadata.externalAccountId) {
    return account.externalAccountId === metadata.externalAccountId;
  }
  // Older OAuth connections recorded email/workspace before upstream UUIDs.
  // Match only that stored identity, never metadata from today's active row.
  return sameClaudeIdentity(
    account,
    metadata.accountEmail,
    metadata.workspaceName,
  );
}

function selectMutationTarget(args: {
  readonly accounts: readonly AccountRow[];
  readonly mode: PersonalProviderAccountMutation;
  readonly type: PersonalSubscriptionProviderType;
  readonly metadata: ReturnType<typeof accountMetadataValues>;
}): AccountRow | null | ReturnType<typeof notFound> {
  if (args.mode.kind === "reconnect") {
    const accountId = args.mode.accountId;
    const target = args.accounts.find((account) => {
      return account.id === accountId;
    });
    return target ?? notFound("Resource not found");
  }
  if (args.mode.kind === "replace-active") {
    return (
      args.accounts.find((account) => {
        return account.isActive;
      }) ?? null
    );
  }
  return (
    args.accounts.find((account) => {
      return identityMatches(account, args.type, args.metadata);
    }) ?? null
  );
}

function planAccountMutation(args: {
  readonly accounts: readonly AccountRow[];
  readonly type: PersonalSubscriptionProviderType;
  readonly authMethod: string | null;
  readonly mode: PersonalProviderAccountMutation;
  readonly metadata: ReturnType<typeof accountMetadataValues>;
}) {
  const connected = args.accounts.filter((account) => {
    return account.disconnectedAt === null;
  });
  const target = selectMutationTarget({ ...args, accounts: connected });
  if (target && "status" in target) {
    return target;
  }
  // Reconnecting to another upstream identity selects its existing row (even a
  // retained row), never overwrites the identity of the requested account.
  const selected =
    args.accounts.find((account) => {
      return identityMatches(account, args.type, args.metadata);
    }) ?? null;
  const replacing =
    args.mode.kind !== "add" && target && target.id !== selected?.id;
  if (
    (!selected || selected.disconnectedAt !== null) &&
    connected.length - (replacing ? 1 : 0) >= MAX_PERSONAL_PROVIDER_ACCOUNTS
  ) {
    return badRequestMessage(
      `A maximum of ${MAX_PERSONAL_PROVIDER_ACCOUNTS} ${args.type} accounts can be connected`,
    );
  }
  const active =
    connected.length === 0 ||
    target?.isActive === true ||
    selected?.isActive === true;
  return {
    selected,
    retiring: replacing ? target : null,
    values: {
      ...args.metadata,
      authMethod: args.authMethod,
      isActive: active,
      disconnectedAt: null,
    },
  };
}

type UpsertPersonalAccountArgs = {
  readonly authSession?: DeviceAuthSessionPublication;
  readonly orgId: string;
  readonly userId: string;
  readonly type: PersonalSubscriptionProviderType;
  readonly authMethod: string | null;
  readonly secretValues: Readonly<Record<string, string>>;
  readonly metadata?: PersonalProviderAccountMetadata;
  readonly mode: PersonalProviderAccountMutation;
  readonly featureSwitchContext: FeatureSwitchContext;
};

type UpsertPersonalAccountResult =
  | PersonalProviderAccountErrorResponse
  | {
      readonly account: AccountRow;
      readonly shared: SummaryUsageFields;
      readonly created: boolean;
    };

async function resolveConnectionIdentityMetadata(
  args: UpsertPersonalAccountArgs,
  signal: AbortSignal,
): Promise<PersonalProviderAccountMetadata | undefined> {
  const accessToken = args.secretValues.CLAUDE_CODE_OAUTH_TOKEN;
  if (
    args.type !== CLAUDE_CODE_TYPE ||
    !accessToken ||
    args.metadata !== undefined
  ) {
    return args.metadata;
  }
  const profile = await settle(
    fetchClaudeCodeProfileMetadata({ accessToken }, signal),
    signal,
  );
  signal.throwIfAborted();
  return profile.ok ? profile.value : undefined;
}

interface PreparedPersonalAccountPublication {
  readonly orgId: string;
  readonly userId: string;
  readonly type: PersonalSubscriptionProviderType;
  readonly providerId: string | null;
  readonly plan: ReturnType<typeof planAccountMutation>;
  readonly identities: readonly {
    readonly id: string;
    readonly values: ReturnType<typeof claudeAccountIdentityValues>;
  }[];
  readonly encryptedSecrets: readonly EncryptedAccountSecret[];
  readonly authSession?: DeviceAuthSessionPublication;
}

function preparedPersonalAccountPublication(
  args: Omit<UpsertPersonalAccountArgs, "metadata"> & {
    readonly metadata: ReturnType<typeof accountMetadataValues>;
    readonly encryptedSecrets: readonly EncryptedAccountSecret[];
    readonly identities: ReadonlyMap<
      string,
      PersonalProviderAccountMetadata
    > | null;
  },
  provider: ProviderRow | undefined,
  accounts: readonly AccountRow[],
) {
  const identities: PreparedPersonalAccountPublication["identities"][number][] =
    [];
  const hydrated = accounts.map((account) => {
    const metadata = claudeAccountIdentityToApply(account, args.identities);
    if (!metadata) {
      return account;
    }
    const values = claudeAccountIdentityValues(metadata);
    identities.push({ id: account.id, values });
    return { ...account, ...values };
  });
  return {
    publication: {
      orgId: args.orgId,
      userId: args.userId,
      type: args.type,
      providerId: provider?.id ?? null,
      plan: planAccountMutation({ ...args, accounts: hydrated }),
      identities,
      encryptedSecrets: args.encryptedSecrets,
      ...(args.authSession ? { authSession: args.authSession } : {}),
    } satisfies PreparedPersonalAccountPublication,
  };
}

function personalAccountIdentityPublicationValue(
  identities: PreparedPersonalAccountPublication["identities"],
  key: keyof ReturnType<typeof claudeAccountIdentityValues>,
  column: AnyPgColumn,
) {
  if (identities.length === 0) {
    return sql`${column}`;
  }
  const branches = identities.map((identity) => {
    return sql`WHEN ${identity.id}::uuid THEN ${sql.param(identity.values[key], column)}`;
  });
  return sql`CASE ${modelProviderAccounts.id}
    ${sql.join(branches, sql` `)} ELSE ${column} END`;
}

function hasLiveAccountRun(
  owner: Pick<AccountRow, "orgId" | "userId">,
  id: string | typeof modelProviderAccounts.id,
) {
  return exists(
    new QueryBuilder()
      .select({ id: activeAgentRuns.runId })
      .from(activeAgentRuns)
      .where(
        and(
          eq(activeAgentRuns.modelProviderId, id),
          eq(activeAgentRuns.orgId, owner.orgId),
          eq(activeAgentRuns.userId, owner.userId),
          inArray(activeAgentRuns.status, ["pending", "running"]),
        ),
      ),
  );
}

function retainedPersonalAccountPublicationCondition(
  account: AccountRow | null,
) {
  if (account === null) {
    return sql`false`;
  }
  return and(
    eq(modelProviderAccounts.id, account.id),
    isNull(modelProviderAccounts.disconnectedAt),
    hasLiveAccountRun(account, account.id),
  );
}

function personalAccountPublicationError(error: unknown) {
  if (safeSqlStateCode(error) !== "22P02" || !(error instanceof Error)) {
    return error;
  }
  const cause = error.cause;
  if (typeof cause !== "object" || cause === null || !("message" in cause)) {
    return error;
  }
  if (
    cause.message ===
    'invalid input syntax for type integer: "personal-account-publication:account:0"'
  ) {
    return new Error("Expected subscription account mutation to return");
  }
  if (
    cause.message ===
    'invalid input syntax for type integer: "personal-account-publication:consent:0"'
  ) {
    return new Error("Device authorization was cancelled or expired");
  }
  return error;
}

const publishedAccount = alias(
  modelProviderAccounts,
  "personal_publication_account",
);

function personalAccountOtherPublicationPlan(
  args: PreparedPersonalAccountPublication,
  providerId: SQL,
  retiredAt: Date,
) {
  const mutation = "status" in args.plan ? null : args.plan;
  const retained = retainedPersonalAccountPublicationCondition(
    mutation?.retiring ?? null,
  );
  const clearedActive = mutation?.values.isActive
    ? eq(modelProviderAccounts.isActive, true)
    : sql`false`;
  const backfilled =
    args.identities.length > 0
      ? inArray(
          modelProviderAccounts.id,
          args.identities.map((identity) => {
            return identity.id;
          }),
        )
      : sql`false`;
  return {
    values: {
      externalAccountId: personalAccountIdentityPublicationValue(
        args.identities,
        "externalAccountId",
        modelProviderAccounts.externalAccountId,
      ),
      accountEmail: personalAccountIdentityPublicationValue(
        args.identities,
        "accountEmail",
        modelProviderAccounts.accountEmail,
      ),
      workspaceName: personalAccountIdentityPublicationValue(
        args.identities,
        "workspaceName",
        modelProviderAccounts.workspaceName,
      ),
      isActive: sql`CASE WHEN (${retained}) OR (${clearedActive}) THEN false ELSE ${modelProviderAccounts.isActive} END`,
      subscriptionUsageCache: sql`CASE WHEN ${retained} THEN NULL ELSE ${modelProviderAccounts.subscriptionUsageCache} END`,
      disconnectedAt: sql`CASE WHEN ${retained} THEN ${sql.param(retiredAt, modelProviderAccounts.disconnectedAt)} ELSE ${modelProviderAccounts.disconnectedAt} END`,
      updatedAt: sql`CASE WHEN ${retained} THEN ${sql.param(retiredAt, modelProviderAccounts.updatedAt)} ELSE ${modelProviderAccounts.updatedAt} END`,
    },
    condition: and(
      eq(modelProviderAccounts.modelProviderId, providerId),
      mutation?.selected
        ? ne(modelProviderAccounts.id, mutation.selected.id)
        : undefined,
      or(retained, clearedActive, backfilled),
      mutation?.retiring
        ? or(ne(modelProviderAccounts.id, mutation.retiring.id), retained)
        : undefined,
    ),
  };
}

function personalAccountSecretPublicationPlan(
  args: PreparedPersonalAccountPublication,
  accountId: string,
  written: SQL,
) {
  const names = args.encryptedSecrets.map((secret) => {
    return secret.name;
  });
  const rows = args.encryptedSecrets.map((secret) => {
    return sql`(${secret.name}, ${secret.encryptedValue}, ${secret.description})`;
  });
  return {
    deleteWhere: and(
      eq(modelProviderAccountSecrets.modelProviderAccountId, accountId),
      names.length > 0
        ? notInArray(modelProviderAccountSecrets.name, names)
        : undefined,
      written,
    ),
    rows:
      rows.length === 0
        ? null
        : sql`SELECT
      gen_random_uuid(), ${accountId}::uuid, published.name, published.encrypted_value,
      published.description, now(), now()
      FROM (VALUES ${sql.join(rows, sql`, `)}) AS published(name, encrypted_value, description)
      WHERE ${written}`,
    conflict: {
      target: [
        modelProviderAccountSecrets.modelProviderAccountId,
        modelProviderAccountSecrets.name,
      ],
      set: {
        encryptedValue: sql`excluded.encrypted_value`,
        description: sql`excluded.description`,
        updatedAt: nowDate(),
      },
    },
  };
}

function personalAccountPublicationChecks(
  hasSecrets: boolean,
  hasConsent: boolean,
) {
  const builder = new QueryBuilder();
  const accounts = sql`(${builder.select({ value: count() }).from(sql`personal_publication_account`)})`;
  const removedSecrets = sql`(${builder.select({ value: count() }).from(sql`personal_publication_removed_secrets`)})`;
  const secrets = hasSecrets
    ? sql`(${builder.select({ value: count() }).from(sql`personal_publication_secrets`)})`
    : sql`0`;
  const consent = hasConsent
    ? sql`(${builder.select({ value: count() }).from(sql`personal_publication_consent`)})`
    : sql`1`;
  return {
    readyAt: sql`(SELECT clock_timestamp() FROM
      (SELECT ${accounts} + ${removedSecrets} + ${secrets} AS writes) AS publication_ready
      WHERE publication_ready.writes >= 0)`,
    checked: sql`CASE
      WHEN ${accounts} <> 1 THEN ('personal-account-publication:account:' || ${accounts})::integer
      WHEN ${consent} <> 1 THEN ('personal-account-publication:consent:' || ${consent})::integer
      ELSE 1 END = 1`,
  };
}

type PlannedPersonalAccountMutation = Extract<
  ReturnType<typeof planAccountMutation>,
  { readonly selected: AccountRow | null }
>;

function personalAccountMutationPublicationPlan(
  args: PreparedPersonalAccountPublication,
  mutation: PlannedPersonalAccountMutation,
  providerId: SQL,
) {
  const id = mutation.selected?.id ?? crypto.randomUUID();
  const values = {
    ...mutation.values,
    // Device sign-in exchanged the code on the server. A paste has not.
    subscriptionUsageCache:
      args.type === CODEX_TYPE && args.authSession
        ? { codexWorkspaceConfirmed: true }
        : null,
    atomGrantId: null,
  };
  return {
    id,
    values,
    existing: mutation.selected !== null,
    insert: {
      ...values,
      id,
      modelProviderId: providerId,
      orgId: args.orgId,
      userId: args.userId,
      type: args.type,
    },
    where: and(
      eq(modelProviderAccounts.id, id),
      eq(modelProviderAccounts.modelProviderId, providerId),
    ),
  };
}

function personalAccountRetirementPublicationCondition(
  account: AccountRow | null,
) {
  return and(
    account ? eq(modelProviderAccounts.id, account.id) : sql`false`,
    isNull(modelProviderAccounts.disconnectedAt),
    notExists(
      new QueryBuilder()
        .select({
          id: sql`personal_publication_other_accounts.id`.mapWith(
            modelProviderAccounts.id,
          ),
        })
        .from(sql`personal_publication_other_accounts`)
        .where(
          eq(
            sql`personal_publication_other_accounts.id`,
            modelProviderAccounts.id,
          ),
        ),
    ),
  );
}

function personalAccountPublicationResult(
  result:
    | {
        readonly ok: true;
        readonly value: readonly (SummaryUsageFields & {
          readonly account: AccountRow | null;
        })[];
      }
    | { readonly ok: false; readonly error: unknown },
  created: boolean,
): UpsertPersonalAccountResult {
  if (!result.ok) {
    throw personalAccountPublicationError(result.error);
  }
  const [row] = result.value;
  if (!row?.account) {
    throw new Error("Expected subscription account mutation to return");
  }
  const { account, ...shared } = row;
  return {
    account,
    shared,
    created,
  };
}

function personalProviderPublicationPlan(
  args: PreparedPersonalAccountPublication,
) {
  return {
    values: logicalProviderIdentityValues(args),
    where: and(
      logicalProviderIdentityCondition(args),
      args.providerId === null
        ? sql`false`
        : eq(modelProviders.id, args.providerId),
    ),
  };
}

function personalAccountConsentPlan(
  args: PreparedPersonalAccountPublication,
  accountId: string,
) {
  const checks = personalAccountPublicationChecks(
    args.encryptedSecrets.length > 0,
    args.authSession !== undefined,
  );
  return {
    checked: checks.checked,
    sql: deviceAuthSessionPublicationSql({
      ...args,
      modelProviderAccountId: accountId,
      publicationReadyAt: checks.readyAt,
    }),
  };
}

const commitPersonalAccountPublication$ = command(
  async (
    { set },
    args: PreparedPersonalAccountPublication,
  ): Promise<UpsertPersonalAccountResult> => {
    const db = set(writeDb$);
    const providerPlan = personalProviderPublicationPlan(args);
    const provider = db
      .$with("personal_publication_provider")
      .as(
        args.providerId === null
          ? db
              .insert(modelProviders)
              .values(providerPlan.values)
              .returning(providerColumns)
          : db
              .select(providerColumns)
              .from(modelProviders)
              .where(providerPlan.where),
      );
    const otherPlan = personalAccountOtherPublicationPlan(
      args,
      sql`(${db.select({ id: provider.id }).from(provider)})`,
      nowDate(),
    );
    const others = db
      .$with("personal_publication_other_accounts")
      .as(
        db
          .update(modelProviderAccounts)
          .set(otherPlan.values)
          .where(otherPlan.condition)
          .returning({ id: modelProviderAccounts.id }),
      );
    if ("status" in args.plan) {
      await db.with(provider, others).select().from(provider);
      return args.plan;
    }
    const mutation = args.plan;
    const deleted = db
      .$with("personal_publication_retired_account")
      .as(
        db
          .delete(modelProviderAccounts)
          .where(
            personalAccountRetirementPublicationCondition(mutation.retiring),
          )
          .returning({ id: modelProviderAccounts.id }),
      );
    const providerId = sql`(${db
      .select({ id: provider.id })
      .from(provider)
      .where(
        sql`(${db.select({ value: count() }).from(others)}) + (${db.select({ value: count() }).from(deleted)}) >= 0`,
      )})`;
    const accountPlan = personalAccountMutationPublicationPlan(
      args,
      mutation,
      providerId,
    );
    const accountId = accountPlan.id;
    const written = db
      .$with("personal_publication_account")
      .as(
        accountPlan.existing
          ? db
              .update(modelProviderAccounts)
              .set(accountPlan.values)
              .where(accountPlan.where)
              .returning()
          : db
              .insert(modelProviderAccounts)
              .values(accountPlan.insert)
              .returning(),
      );
    const secretPlan = personalAccountSecretPublicationPlan(
      args,
      accountId,
      exists(db.select({ id: written.id }).from(written)),
    );
    const removedSecrets = db
      .$with("personal_publication_removed_secrets")
      .as(
        db
          .delete(modelProviderAccountSecrets)
          .where(secretPlan.deleteWhere)
          .returning({ id: modelProviderAccountSecrets.id }),
      );
    const secrets =
      secretPlan.rows === null
        ? undefined
        : db
            .$with("personal_publication_secrets")
            .as(
              db
                .insert(modelProviderAccountSecrets)
                .select(secretPlan.rows)
                .onConflictDoUpdate(secretPlan.conflict)
                .returning({ id: modelProviderAccountSecrets.id }),
            );
    const consentPlan = personalAccountConsentPlan(args, accountId);
    const consentSql = consentPlan.sql;
    const consent =
      consentSql === undefined
        ? undefined
        : db
            .$with("personal_publication_consent", {
              id: modelProviderAuthSessions.id,
            })
            .as(consentSql);
    const result = await settle(
      db
        .with(
          provider,
          others,
          deleted,
          written,
          removedSecrets,
          ...(secrets ? [secrets] : []),
          ...(consent ? [consent] : []),
        )
        .select({ account: publishedAccount, ...summaryUsageColumns() })
        .from(sql`(SELECT 1) AS personal_publication_result`)
        .leftJoin(written, sql`true`)
        .leftJoin(modelProviderSubscriptionUsage, visibleUsage(written))
        .where(consentPlan.checked),
    );
    return personalAccountPublicationResult(result, !mutation.selected);
  },
);

export const storePersonalAccount$ = command(
  async (
    { get, set },
    args: UpsertPersonalAccountArgs,
    signal: AbortSignal,
  ): Promise<UpsertPersonalAccountResult> => {
    const allowedNames: readonly string[] = args.authMethod
      ? (getSecretNamesForAuthMethod(args.type, args.authMethod) ?? [])
      : getAllowedSecretNamesForType(args.type);
    if (
      Object.keys(args.secretValues).some((name) => {
        return !allowedNames.includes(name);
      })
    ) {
      return badRequestMessage("Unsupported secrets for subscription account");
    }
    const metadata = await resolveConnectionIdentityMetadata(args, signal);
    signal.throwIfAborted();
    const encryptedSecrets = await encryptAccountSecrets(
      args.type,
      args.secretValues,
      args.featureSwitchContext,
      signal,
    );
    const db = get(db$);
    const identities =
      args.type === CLAUDE_CODE_TYPE
        ? await set(prepareClaudeAccountIdentities$, args, signal)
        : null;
    signal.throwIfAborted();
    const rows = await db
      .select({
        provider: providerColumns,
        account: modelProviderAccounts,
      })
      .from(modelProviders)
      .leftJoin(
        modelProviderAccounts,
        eq(modelProviderAccounts.modelProviderId, modelProviders.id),
      )
      .where(logicalProviderIdentityCondition(args))
      .orderBy(asc(modelProviderAccounts.id));
    signal.throwIfAborted();
    const provider = rows[0]?.provider;
    const accounts = rows.flatMap((row) => {
      return row.account ? [row.account] : [];
    });
    const prepared = preparedPersonalAccountPublication(
      {
        ...args,
        encryptedSecrets,
        identities,
        metadata: accountMetadataValues({
          type: args.type,
          metadata,
          secretValues: args.secretValues,
        }),
      },
      provider,
      accounts,
    );
    const result = await withAccountConflict(
      set(commitPersonalAccountPublication$, prepared.publication),
    );
    signal.throwIfAborted();
    if (!("status" in result)) {
      await set(publishPersonalModelProvidersChangedSafely$, args);
      signal.throwIfAborted();
    }
    return result;
  },
);

export const upsertPersonalModelProviderAccount$ = command(
  async (
    { set },
    args: UpsertPersonalAccountArgs & {
      readonly type: PublishedSubscriptionProviderType;
    },
    signal: AbortSignal,
  ) => {
    const result = await set(storePersonalAccount$, args, signal);
    if ("status" in result) {
      return result;
    }
    return {
      provider: accountSummary(result.account, result.shared),
      created: result.created,
    };
  },
);

/** Profile identity for older Claude accounts is fetched outside any
 * transaction. */
const prepareClaudeAccountIdentities$ = command(
  async (
    { get },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly featureSwitchContext: FeatureSwitchContext;
    },
    signal: AbortSignal,
  ): Promise<ReadonlyMap<string, PersonalProviderAccountMetadata> | null> => {
    const rows = await get(db$)
      .select({
        account: modelProviderAccounts,
        encryptedValue: modelProviderAccountSecrets.encryptedValue,
      })
      .from(modelProviderAccounts)
      .innerJoin(
        modelProviderAccountSecrets,
        eq(
          modelProviderAccountSecrets.modelProviderAccountId,
          modelProviderAccounts.id,
        ),
      )
      .where(
        and(
          eq(modelProviderAccounts.orgId, args.orgId),
          eq(modelProviderAccounts.userId, args.userId),
          eq(modelProviderAccounts.type, CLAUDE_CODE_TYPE),
          isNull(modelProviderAccounts.disconnectedAt),
          eq(modelProviderAccountSecrets.name, "CLAUDE_CODE_OAUTH_TOKEN"),
        ),
      );
    signal.throwIfAborted();
    const identities = new Map<string, PersonalProviderAccountMetadata>();
    for (const row of rows) {
      if (hasClaudeIdentity(row.account)) {
        continue;
      }
      const accessToken = await decryptStoredSecretValue(
        row.encryptedValue,
        args.featureSwitchContext,
      );
      signal.throwIfAborted();
      const result = await settle(
        fetchClaudeCodeProfileMetadata({ accessToken }, signal),
        signal,
      );
      signal.throwIfAborted();
      if (result.ok && hasClaudeIdentity(result.value)) {
        identities.set(row.account.id, result.value);
      }
    }
    return identities.size === 0 ? null : identities;
  },
);

interface AccountSelection {
  readonly orgId: string;
  readonly userId: string;
  readonly id: string;
}

// A switch and a disconnect can overlap. Decide which account is active in
// the write statement, after any provider I/O. Both operations take the same
// row order so neither can lose its target after clearing the active sibling.
function selectionAccounts(provider: SQL, activationId?: string) {
  const builder = new QueryBuilder();
  const account = modelProviderAccounts;
  // Switching only touches the outgoing and incoming accounts. Disconnect
  // may need any connected sibling as the replacement.
  const candidates =
    activationId === undefined
      ? undefined
      : or(eq(account.id, activationId), eq(account.isActive, true));
  return builder.$with("selection_accounts").as(
    builder
      .select({
        id: account.id,
        isActive: account.isActive,
        needsReconnect: account.needsReconnect,
        createdAt: account.createdAt,
      })
      .from(account)
      .where(and(provider, isNull(account.disconnectedAt), candidates))
      .orderBy(asc(account.id))
      .for("no key update"),
  );
}

export const activateAccountRow$ = command(
  async (
    { set },
    args: AccountSelection,
    source: "settings" | "installed" | "cli",
    signal: AbortSignal,
  ) => {
    const db = set(writeDb$);
    const eligibleAccount = and(
      connectedPersonalAccounts(args, args.id),
      inArray(
        modelProviderAccounts.type,
        source === "installed"
          ? accountTypes.published
          : PERSONAL_SUBSCRIPTION_PROVIDER_TYPES,
      ),
    );
    const provider = db
      .select({ id: modelProviderAccounts.modelProviderId })
      .from(modelProviderAccounts)
      .where(eligibleAccount);
    const current = selectionAccounts(
      inArray(modelProviderAccounts.modelProviderId, provider),
      args.id,
    );
    const target = db
      .$with("activation_target")
      .as(
        db
          .select({ id: current.id })
          .from(current)
          .where(eq(current.id, args.id)),
      );
    const siblings = and(eq(current.isActive, true), ne(current.id, args.id));
    const changedAt = nowDate();
    const deactivated = db.$with("deactivated_accounts").as(
      db
        .update(modelProviderAccounts)
        .set({ isActive: false, updatedAt: changedAt })
        .where(
          and(
            exists(db.select().from(target)),
            inArray(
              modelProviderAccounts.id,
              db.select({ id: current.id }).from(current).where(siblings),
            ),
          ),
        )
        .returning({ id: modelProviderAccounts.id }),
    );
    const activated = db.$with("activated_account").as(
      db
        .update(modelProviderAccounts)
        .set({ isActive: true, updatedAt: changedAt })
        .where(
          and(
            eligibleAccount,
            exists(db.select().from(target)),
            // Release the unique active index entry before activating its successor.
            eq(
              db.select({ count: count() }).from(deactivated),
              db.select({ count: count() }).from(current).where(siblings),
            ),
          ),
        )
        .returning(),
    );
    const rows = await withAccountConflict(
      db
        .with(current, target, deactivated, activated)
        .select({
          account: alias(modelProviderAccounts, "activated_account"),
          shared: usageColumns(),
        })
        .from(target)
        .leftJoin(activated, eq(activated.id, target.id))
        .leftJoin(modelProviderSubscriptionUsage, visibleUsage(activated)),
    );
    signal.throwIfAborted();
    if ("status" in rows) {
      return rows;
    }
    const row = rows[0];
    if (!row) {
      // Settings PUT reconciles stale selections. POST addresses one exact ID.
      return source === "settings"
        ? conflict(ACCOUNT_CONFLICT_MESSAGE)
        : notFound("Resource not found");
    }
    const { account, shared } = row;
    if (!account) {
      return conflict(ACCOUNT_CONFLICT_MESSAGE);
    }
    await set(publishPersonalModelProvidersChangedSafely$, args);
    signal.throwIfAborted();
    return { account, shared };
  },
);

type PersonalAccountDisconnectSelection =
  | {
      readonly kind: "account";
      readonly id: string;
      readonly access: AccountAccess;
    }
  | {
      readonly kind: "provider";
      readonly type: PublishedSubscriptionProviderType;
    };

interface PersonalAccountDisconnection {
  readonly orgId: string;
  readonly userId: string;
  readonly selection: PersonalAccountDisconnectSelection;
}

function disconnectionIdentityValues(
  accounts: readonly AccountRow[],
  identities: ReadonlyMap<string, PersonalProviderAccountMetadata> | null,
) {
  const hydrated = accounts.flatMap((account) => {
    const metadata = claudeAccountIdentityToApply(account, identities);
    return metadata
      ? [{ id: account.id, values: claudeAccountIdentityValues(metadata) }]
      : [];
  });
  if (hydrated.length === 0) {
    return {};
  }
  return {
    externalAccountId: personalAccountIdentityPublicationValue(
      hydrated,
      "externalAccountId",
      modelProviderAccounts.externalAccountId,
    ),
    accountEmail: personalAccountIdentityPublicationValue(
      hydrated,
      "accountEmail",
      modelProviderAccounts.accountEmail,
    ),
    workspaceName: personalAccountIdentityPublicationValue(
      hydrated,
      "workspaceName",
      modelProviderAccounts.workspaceName,
    ),
  };
}

interface PreparedPersonalAccountDisconnection extends PersonalAccountDisconnection {
  readonly providerId: string;
  readonly accounts: readonly AccountRow[];
  readonly identities: ReadonlyMap<
    string,
    PersonalProviderAccountMetadata
  > | null;
}

function retainedAccountValues(
  input: PreparedPersonalAccountDisconnection,
  disconnectedAt: Date,
) {
  // Live Runs may still need the grant. Settings usage reads end at disconnect.
  return {
    ...disconnectionIdentityValues(input.accounts, input.identities),
    subscriptionUsageCache: null,
    isActive: false,
    disconnectedAt,
    updatedAt: disconnectedAt,
  };
}

const commitPersonalAccountDisconnection$ = command(
  async (
    { set },
    input: PreparedPersonalAccountDisconnection,
    signal: AbortSignal,
  ) => {
    const db = set(writeDb$);
    const { accounts, providerId } = input;
    const ids = accounts.map((account) => {
      return account.id;
    });
    const disconnectedAt = nowDate();
    const current = selectionAccounts(
      eq(modelProviderAccounts.modelProviderId, providerId),
    );
    const removing = db
      .select({ id: current.id })
      .from(current)
      .where(inArray(current.id, ids));
    const retained = db.$with("retained_accounts").as(
      db
        .update(modelProviderAccounts)
        .set(retainedAccountValues(input, disconnectedAt))
        .where(
          and(
            inArray(modelProviderAccounts.id, removing),
            hasLiveAccountRun(input, modelProviderAccounts.id),
          ),
        )
        .returning({ id: modelProviderAccounts.id }),
    );
    const deleted = db.$with("deleted_accounts").as(
      db
        .delete(modelProviderAccounts)
        .where(
          and(
            inArray(modelProviderAccounts.id, removing),
            notInArray(
              modelProviderAccounts.id,
              db.select({ id: retained.id }).from(retained),
            ),
          ),
        )
        .returning({ id: modelProviderAccounts.id }),
    );
    const removedActive =
      input.selection.kind === "account"
        ? exists(
            db
              .select()
              .from(current)
              .where(
                and(
                  eq(current.id, input.selection.id),
                  eq(current.isActive, true),
                ),
              ),
          )
        : sql`false`;
    const replacement = db.$with("replacement_account").as(
      db
        .select({ id: current.id })
        .from(current)
        .where(
          and(
            notInArray(current.id, ids),
            removedActive,
            // Consume both writes before acquiring the active-account index entry.
            gt(
              sql`${db.select({ count: count() }).from(retained)} + ${db.select({ count: count() }).from(deleted)}`,
              0,
            ),
          ),
        )
        .orderBy(
          asc(current.needsReconnect),
          asc(current.createdAt),
          asc(current.id),
        )
        .limit(1),
    );
    const promoted = db.$with("promoted_account").as(
      db
        .update(modelProviderAccounts)
        .set({ isActive: true, updatedAt: disconnectedAt })
        .where(
          and(
            inArray(
              modelProviderAccounts.id,
              db.select({ id: replacement.id }).from(replacement),
            ),
            isNull(modelProviderAccounts.disconnectedAt),
          ),
        )
        .returning({ id: modelProviderAccounts.id }),
    );
    const result = await withAccountConflict(
      (async () => {
        await db
          .with(current, retained, deleted, replacement, promoted)
          .delete(modelProviders)
          .where(
            and(
              eq(modelProviders.id, providerId),
              notExists(
                db
                  .select({ id: modelProviderAccounts.id })
                  .from(modelProviderAccounts)
                  .where(
                    and(
                      eq(modelProviderAccounts.modelProviderId, providerId),
                      notInArray(
                        modelProviderAccounts.id,
                        db.select({ id: deleted.id }).from(deleted),
                      ),
                    ),
                  ),
              ),
            ),
          );
        return undefined;
      })(),
    );
    signal.throwIfAborted();
    return result;
  },
);

/** Profile/KMS preparation precedes the atomic local disconnection. */
export const disconnectPersonalModelProviderAccounts$ = command(
  async (
    { set },
    args: PersonalAccountDisconnection,
    signal: AbortSignal,
  ): Promise<
    ReturnType<typeof notFound> | ReturnType<typeof conflict> | undefined
  > => {
    const db = set(writeDb$);
    const accounts = await db
      .select()
      .from(modelProviderAccounts)
      .where(
        and(
          eq(modelProviderAccounts.orgId, args.orgId),
          eq(modelProviderAccounts.userId, args.userId),
          isNull(modelProviderAccounts.disconnectedAt),
          args.selection.kind === "account"
            ? and(
                eq(modelProviderAccounts.id, args.selection.id),
                inArray(
                  modelProviderAccounts.type,
                  accountTypes[args.selection.access],
                ),
              )
            : eq(modelProviderAccounts.type, args.selection.type),
        ),
      )
      .orderBy(asc(modelProviderAccounts.id));
    signal.throwIfAborted();
    const first = accounts[0];
    if (!first) {
      return notFound("Resource not found");
    }
    const providerId = first.modelProviderId;
    let identities = null;
    if (first.type === CLAUDE_CODE_TYPE) {
      const featureSwitchContext = await set(
        loadUserFeatureSwitchContext$,
        args.orgId,
        args.userId,
        signal,
      );
      identities = await set(
        prepareClaudeAccountIdentities$,
        { ...args, featureSwitchContext },
        signal,
      );
    }
    signal.throwIfAborted();
    const result = await set(
      commitPersonalAccountDisconnection$,
      {
        ...args,
        accounts,
        identities,
        providerId,
      },
      signal,
    );
    signal.throwIfAborted();
    return result;
  },
);

/** Settings never receive retired credentials. Runtime retention requires the
 * exact owner, org and live run binding, including queued work. */
export function personalSubscriptionAccountAccessCondition(runId?: string) {
  const connected = isNull(modelProviderAccounts.disconnectedAt);
  return runId === undefined
    ? connected
    : or(
        connected,
        sql`EXISTS (
          SELECT 1 FROM ${activeAgentRuns}
          WHERE ${activeAgentRuns.runId} = ${runId}
            AND ${activeAgentRuns.orgId} = ${modelProviderAccounts.orgId}
            AND ${activeAgentRuns.userId} = ${modelProviderAccounts.userId}
            AND ${activeAgentRuns.modelProviderId} = ${modelProviderAccounts.id}
            AND ${activeAgentRuns.status} IN ('pending', 'running')
        )`,
      );
}

/** The caller executes the statement in its terminal transaction. A retained
 * account is deleted once no live run references it, then its logical provider
 * once no account references it. */
export function disconnectedPersonalAccountCleanupSql(
  runs: readonly {
    readonly orgId: string;
    readonly userId: string;
    readonly modelProviderId: string | null;
  }[],
): readonly SQL[] {
  const accounts = new Map(
    runs.flatMap((run) => {
      return run.modelProviderId ? [[run.modelProviderId, run] as const] : [];
    }),
  );
  if (accounts.size === 0) {
    return [];
  }
  const affectedAccounts =
    or(
      ...[...accounts].map(([accountId, run]) => {
        return and(
          eq(modelProviderAccounts.id, accountId),
          eq(modelProviderAccounts.orgId, run.orgId),
          eq(modelProviderAccounts.userId, run.userId),
        );
      }),
    ) ?? sql`false`;
  return [
    sql`WITH deleted_accounts AS (
      DELETE FROM ${modelProviderAccounts}
      WHERE ${affectedAccounts}
        AND ${modelProviderAccounts.disconnectedAt} IS NOT NULL
        AND NOT EXISTS (
          SELECT 1 FROM ${activeAgentRuns}
          WHERE ${activeAgentRuns.modelProviderId} = ${modelProviderAccounts.id}
            AND ${activeAgentRuns.orgId} = ${modelProviderAccounts.orgId}
            AND ${activeAgentRuns.userId} = ${modelProviderAccounts.userId}
            AND ${activeAgentRuns.status} IN ('pending', 'running')
        )
      RETURNING ${modelProviderAccounts.id},
        ${modelProviderAccounts.modelProviderId}
    )
    DELETE FROM ${modelProviders}
    WHERE ${modelProviders.id} IN (
      SELECT model_provider_id FROM deleted_accounts
    ) AND NOT EXISTS (
      SELECT 1 FROM ${modelProviderAccounts}
      WHERE ${modelProviderAccounts.modelProviderId} = ${modelProviders.id}
        AND NOT EXISTS (
          SELECT 1 FROM deleted_accounts
          WHERE deleted_accounts.id = ${modelProviderAccounts.id}
        )
    )`,
  ];
}

export interface PersonalSubscriptionAccountScope {
  readonly orgId: string;
  readonly userId: string;
  readonly accountId: string;
  readonly type: PersonalSubscriptionProviderType;
  readonly runId?: string;
}

export function personalSubscriptionAccountCondition(
  scope: PersonalSubscriptionAccountScope,
) {
  return and(
    eq(modelProviderAccounts.id, scope.accountId),
    eq(modelProviderAccounts.orgId, scope.orgId),
    eq(modelProviderAccounts.userId, scope.userId),
    eq(modelProviderAccounts.type, scope.type),
    personalSubscriptionAccountAccessCondition(scope.runId),
  );
}

export interface PersonalSubscriptionAccountCiphertexts {
  readonly account: AccountRow;
  readonly secrets: readonly {
    readonly name: string;
    readonly encryptedValue: string;
  }[];
}

/** Read the exact binding and its ciphertexts together before any KMS call. */
export const readPersonalSubscriptionAccountCiphertexts$ = command(
  async (
    { get },
    scope: PersonalSubscriptionAccountScope,
    signal: AbortSignal,
  ): Promise<PersonalSubscriptionAccountCiphertexts | null> => {
    signal.throwIfAborted();
    const rows = await get(db$)
      .select({
        account: modelProviderAccounts,
        secret: {
          name: modelProviderAccountSecrets.name,
          encryptedValue: modelProviderAccountSecrets.encryptedValue,
        },
      })
      .from(modelProviderAccounts)
      .leftJoin(
        modelProviderAccountSecrets,
        eq(
          modelProviderAccountSecrets.modelProviderAccountId,
          modelProviderAccounts.id,
        ),
      )
      .where(personalSubscriptionAccountCondition(scope));
    signal.throwIfAborted();
    const account = rows[0]?.account;
    if (!account) {
      return null;
    }
    return {
      account,
      secrets: rows.flatMap((row) => {
        return row.secret ? [row.secret] : [];
      }),
    };
  },
);

export class SubscriptionCredentialDecryptionError extends Error {
  constructor(
    readonly providerType: PersonalSubscriptionProviderType,
    cause: unknown,
  ) {
    super("Failed to decrypt personal subscription credentials", { cause });
  }
}

export async function decryptStoredSubscriptionCredentials(
  args: {
    readonly type: typeof CODEX_TYPE | typeof CLAUDE_CODE_TYPE;
    readonly secrets: PersonalSubscriptionAccountCiphertexts["secrets"];
    readonly featureSwitchContext: FeatureSwitchContext;
    readonly refreshedAccessToken?: string | undefined;
  },
  signal: AbortSignal,
): Promise<ReadonlyMap<string, string>> {
  // Secret names are unique per account. Join both decrypts even on failure.
  const credentials = args.secrets.filter(({ name }) => {
    return args.type === CODEX_TYPE
      ? name === CODEX_ACCOUNT_ID_SECRET ||
          (name === "CHATGPT_ACCESS_TOKEN" &&
            args.refreshedAccessToken === undefined)
      : name === "CLAUDE_CODE_OAUTH_TOKEN";
  });
  const decrypted = await Promise.allSettled(
    credentials.map(async (row) => {
      return [
        row.name,
        await decryptStoredSecretValue(
          row.encryptedValue,
          args.featureSwitchContext,
        ),
      ] as const;
    }),
  );
  signal.throwIfAborted();
  const values = new Map<string, string>();
  for (const result of decrypted) {
    if (result.status === "rejected") {
      throwIfAbort(result.reason);
      throw new SubscriptionCredentialDecryptionError(args.type, result.reason);
    }
    values.set(...result.value);
  }
  if (args.type === CODEX_TYPE && args.refreshedAccessToken !== undefined) {
    values.set("CHATGPT_ACCESS_TOKEN", args.refreshedAccessToken);
  }
  return values;
}

/** Read the stored access credentials together, without performing a refresh. */
export const readStoredSubscriptionCredentials$ = command(
  async (
    { set },
    args: PersonalSubscriptionAccountScope & {
      readonly type: typeof CODEX_TYPE | typeof CLAUDE_CODE_TYPE;
      readonly featureSwitchContext: FeatureSwitchContext;
    },
    signal: AbortSignal,
  ) => {
    const bundle = await set(
      readPersonalSubscriptionAccountCiphertexts$,
      args,
      signal,
    );
    if (!bundle) {
      return null;
    }
    const values = await decryptStoredSubscriptionCredentials(
      {
        type: args.type,
        secrets: bundle.secrets,
        featureSwitchContext: args.featureSwitchContext,
      },
      signal,
    );
    return { account: bundle.account, values };
  },
);
