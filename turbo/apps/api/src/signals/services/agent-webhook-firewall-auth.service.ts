import { isGmailConnector } from "@okouai/connectors/connector-catalog/artifacts/tool-policy";
import {
  isLegacyWorkspaceConnector,
  workspaceMcpService,
  permitsGmailEndpoint,
  workspaceMcpOnly,
} from "./google-workspace-access";
import {
  RUN_ACCESS_SECRETS,
  RunAccountUnavailable,
  RunTokenRefreshError,
  resolveRunAccessToken$,
} from "./run-subscription-credential.service";
import { getChatgptSecretName } from "@okouai/connectors/auth-providers/model-providers/codex-oauth/oauth";
import { refreshCodexAccountOnDemand$ } from "./codex-token-refresh.service";
import { rootSignal$ } from "../context/root";
import {
  featureSwitchContextFromRows,
  userFeatureSwitchRowCondition,
} from "./feature-switch-scope";
import { userFeatureSwitches } from "@okouai/db/schema/user-feature-switches";
import { Buffer } from "node:buffer";
import { isDeepStrictEqual } from "node:util";
import {
  SubscriptionCredentialDecryptionError,
  isPersonalSubscriptionProviderType,
  personalSubscriptionAccountCiphertextsReadPlan,
  personalSubscriptionAccountCiphertextsFromRows,
  personalSubscriptionCredentialValues,
  type PersonalSubscriptionAccountCiphertexts,
  type PersonalSubscriptionCredentialScope,
  type PersonalSubscriptionCredentialBundle,
} from "./model-provider-account.service";
import {
  isFetchNetworkError,
  isRetryableOAuthRefreshResponse,
  isTransientOAuthRefreshFailure,
} from "./oauth-refresh-failure.service";

import { delay } from "signal-timers";

import type {
  ConnectorAuthMethodId,
  ConnectorSlug,
} from "@okouai/api-contracts/contracts/connector-identity";
import type { ConnectorCredentialReconnectReason } from "@okouai/api-contracts/contracts/connector-schemas";
import {
  getModelProviderEnvBindings,
  getSecretNameForType,
  MODEL_PROVIDER_TYPES,
} from "../../lib/model-provider-config";
import {
  modelProviderTypeSchema,
  type ModelProviderType,
} from "@okouai/api-contracts/contracts/model-providers";
import type { SecretConnectorMetadata } from "@okouai/api-contracts/contracts/runners";
import { refreshConnectorAuthProviderAccessTokenWithMethod } from "@okouai/connectors/auth-providers";
import { isOAuthProviderHttpError } from "@okouai/connectors/auth-providers/oauth/error";
import { isGoogleOAuthConnectorSlug } from "@okouai/connectors/auth-providers/oauth/google";
import {
  isProviderHttpError,
  isProviderResponseError,
  ProviderConfigurationError,
} from "@okouai/connectors/auth-providers/provider-error";
import {
  connectorAuthMethodAccessMetadata,
  connectorAuthMethodRuntimeMetadata,
  connectorRefreshMetadataHasRefreshableSecret,
  getConnectorRuntimeBindingPlatformSecretName,
  getConnectorRuntimeBindingSecretName,
  type ConnectorAuthClient,
  type ConnectorAuthMethodAccessMetadata,
  type ConnectorAuthMethodRuntimeMetadata,
  type ConnectorRefreshTokenInputMetadata,
} from "@okouai/connectors/connector-auth-method";
import {
  AUTOMATIC_MCP_RUNTIME_ACCESS_TOKEN_SECRET_NAME,
  automaticMcpRuntimeFirewallAuthKind,
} from "@okouai/connectors/connector-catalog/artifacts/mcp-auth";
import { mcpEndpointFirewallBase } from "@okouai/connectors/connector-catalog/artifacts/mcp-endpoint";
import {
  parseBasicAuthTemplates,
  replaceBasicAuthTemplates,
  type BasicAuthTemplateArg,
  type BasicAuthTemplateMatch,
} from "@okouai/connectors/firewall-types";
import type { FeatureSwitchContext } from "@okouai/core/feature-switch";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { builtInModelKeys } from "@okouai/db/schema/built-in-model-key";
import {
  AUTO_RUN_KEY_VENDORS,
  AUTO_RUN_PROVIDER,
} from "@okouai/core/auto-run-model";
import {
  connectorCatalog,
  connectorCatalogEntries,
} from "@okouai/db/runtime/connector-catalog";
import type { FirewallMcpRequest } from "@okouai/api-contracts/contracts/webhooks";
import { admitMcpFirewallRequest$ } from "./connector-mcp-firewall.service";
import { runnerCredentialsAllowed } from "./connector-tool-route";
import { connectors } from "@okouai/db/runtime/connector";
import { secrets as secretsTable } from "@okouai/db/schema/secret";
import { variables as variablesTable } from "@okouai/db/schema/variable";
import { and, eq, inArray, sql } from "drizzle-orm";

import { command } from "ccstate";
import { pgTextDecoder } from "../../lib/db-structured-result";
import { connectorOAuthSettings } from "../../lib/connector-oauth-settings";
import { env, optionalEnv } from "../../lib/env";
import { resolveConnectorOAuthClient } from "./connector-oauth-request.service";
import { badRequestMessage, insufficientCredits } from "../../lib/error";
import { logger } from "../../lib/log";
import { nowDate } from "../../lib/time";
import type { FirewallAuth } from "../../types/auth";
import { db$, writeDb$, type ReadonlyDb } from "../external/db";
import { settle, settleIncludingAbort, throwIfAbort } from "../utils";
import {
  markConnectorCredentialNeedsReconnectAfterRefreshFailure$,
  persistConnectorRefresh$,
} from "./builtin-connector-credential-runtime.service";
import { resolveBuiltinConnectorAutomaticMcpCredential } from "./builtin-connector-automatic-oauth.service";
import {
  builtinConnectorCredentialSecretReadCondition,
  builtinConnectorCredentialVariableReadCondition,
  resolveBuiltinConnectorCredentialAccess,
  type BuiltinConnectorCredentialAccess,
} from "./builtin-connector-credential-access.service";
import {
  readConnectorAccountResolutions,
  type ConnectorAccountResolutionRequest,
} from "./connector-account-resolution.service";
import type { ConnectorRuntimeMethod } from "./connector-catalog-runtime.service";
import { currentCatalogSchema } from "./connector-catalog-columns";
import {
  connectorRuntimeAuthSelectionReadPlan,
  connectorRuntimeAuthSelectionFromRows,
  type ConnectorRuntimeAuthSelection,
} from "./connector-catalog-slug-source.service";
import {
  connectorRuntimeCredentialStatusForAccess,
  type ConnectorCredentialStatus,
} from "./connector-credential-status.service";
import { decryptStoredSecretValue } from "./crypto.utils";
import {
  CustomConnectorOAuth2TokenRefreshError,
  resolveCurrentCustomConnectorOAuth2AccessToken$,
} from "./custom-connector-oauth2.service";
import { CUSTOM_CONNECTOR_OAUTH_ACCESS_TOKEN_RUNTIME_KEY } from "./custom-connector.service";
import {
  readCurrentCustomConnectorAuthRefs$,
  type CurrentCustomConnectorAuthRef,
} from "./custom-connector-firewall-credentials.service";

import {
  bindDataRouterBilling$,
  dataRouterBillingTarget,
} from "./data-router-receipt.service";
import { readLegacyDataRouterCredits$ } from "./data-router-billing.service";
import { resolveOrgCreditAvailability$ } from "./run-admission.service";

type AccessSecretSource = SecretConnectorMetadata["sourceType"];
type FirewallAuthFailureReason = "upstream_provider" | "reconnect_required";
const NORMAL_BILLABLE_FIREWALL_LEASE_SECONDS = 30;
const LOW_BILLABLE_FIREWALL_LEASE_SECONDS = 5;
const BUILTIN_MCP_AUTH_LEASE_SECONDS = 30;
const LOW_BILLABLE_FIREWALL_CREDIT_THRESHOLD = 1000;
const DATA_ROUTER_RUN_BUDGET_DIVISOR = 10;
const DATA_ROUTER_RUN_BUDGET_MIN_CREDITS = 500;
const FREE_DATA_ROUTER_PLAN_KEY = "limited-free-1";
const FREE_DATA_ROUTER_RUN_CREDIT_LIMIT = 1000;
const REFRESH_TIMEOUT_ERROR_CODE = "oauth_refresh_timeout";
const ACTIVE_FIREWALL_AUTH_RUN_STATUSES = ["pending", "running"] as const;

export interface FirewallAuthBody {
  readonly mcpRequest?: FirewallMcpRequest;
  readonly authHeaders: Record<string, string>;
  readonly authBase?: string;
  readonly authQuery?: Record<string, string>;
  readonly authAwsSigv4?: FirewallAwsSigv4AuthConfig;
  readonly secretConnectorMap?: Record<string, string>;
  readonly secretConnectorMetadataMap?: Record<string, SecretConnectorMetadata>;
  readonly vars?: Record<string, string>;
  readonly firewallBillable?: boolean;
  readonly dataRouterReceipts?: true;
  readonly forceRefresh?: boolean;
  readonly matchedFirewall?: {
    readonly name: string;
    readonly apiId: string;
    readonly base?: string;
    readonly connectorSlug?: ConnectorSlug;
    readonly customConnectorId?: string;
    readonly sourceId?: string;
    readonly routingVariables: Record<string, string>;
  };
}

interface FirewallAwsSigv4AuthConfig {
  readonly accessKeyId: string;
  readonly secretAccessKey: string;
  readonly sessionToken?: string;
}

interface RefreshResult {
  readonly expiresAt: number | null;
  readonly refreshedConnectors: readonly string[];
  readonly refreshedSecrets: readonly string[];
  readonly failedConnectors: readonly string[];
  readonly unavailableConnectors: readonly string[];
  readonly failureReason?: FirewallAuthFailureReason;
}

interface RefreshExecutionResult {
  readonly accessSourceKey: string;
  readonly status: "current" | "refreshed" | "failed" | "source-missing";
  readonly failureReason?: FirewallAuthFailureReason;
}

interface ReferencedAuthKeys {
  readonly secrets: Set<string>;
  readonly vars: Set<string>;
}

interface FirewallAuthResolutionContext {
  readonly body: FirewallAuthBody;
  readonly referenced: ReferencedAuthKeys;
  readonly vars: Record<string, string>;
  readonly connectorAccessBySlug: ReadonlyMap<
    string,
    BuiltinConnectorAccessState
  >;
}

type PersonalSubscriptionCredentialReadArgs =
  PersonalSubscriptionCredentialScope;

async function decryptPersonalSubscriptionBundle(
  ciphertexts: PersonalSubscriptionAccountCiphertexts | null,
  args: PersonalSubscriptionCredentialReadArgs,
): Promise<PersonalSubscriptionCredentialBundle> {
  if (!ciphertexts) {
    return null;
  }
  const values = await settle(
    personalSubscriptionCredentialValues(
      ciphertexts.secrets,
      args.featureSwitchContext,
    ),
  );
  if (!values.ok) {
    throw new SubscriptionCredentialDecryptionError(args.type, values.error);
  }
  return { account: ciphertexts.account, values: values.value };
}

async function readPersonalSubscriptionBundle(
  db: ReadonlyDb,
  args: PersonalSubscriptionCredentialReadArgs,
): Promise<PersonalSubscriptionCredentialBundle> {
  if (!args.sourceId) {
    return null;
  }
  const plan = personalSubscriptionAccountCiphertextsReadPlan({
    ...args,
    sourceId: args.sourceId,
  });
  const rows = await db
    .select(plan.columns)
    .from(plan.from)
    .leftJoin(plan.join.table, plan.join.on)
    .where(plan.where);
  return decryptPersonalSubscriptionBundle(
    personalSubscriptionAccountCiphertextsFromRows(rows),
    args,
  );
}

async function readFirewallFeatureSwitchContext(
  db: ReadonlyDb,
  orgId: string,
  userId: string,
): Promise<FeatureSwitchContext> {
  const rows = await db
    .select({
      userId: userFeatureSwitches.userId,
      switches: userFeatureSwitches.switches,
    })
    .from(userFeatureSwitches)
    .where(userFeatureSwitchRowCondition(orgId, userId));
  return featureSwitchContextFromRows(orgId, userId, rows);
}

async function readDecryptedBuiltinConnectorSecrets(
  db: ReadonlyDb,
  groups: readonly {
    readonly access: BuiltinConnectorCredentialAccess;
    readonly names: readonly string[];
  }[],
  featureSwitchContext: FeatureSwitchContext,
): Promise<ReadonlyMap<string, string>> {
  if (groups.length === 0) {
    return new Map();
  }
  // Keep multi-secret credentials (for example AWS SigV4) on one statement
  // snapshot so a same-method replacement cannot combine two stored states.
  const rows = await db
    .select({
      name: secretsTable.name,
      encryptedValue: secretsTable.encryptedValue,
    })
    .from(secretsTable)
    .where(builtinConnectorCredentialSecretReadCondition({ groups }));
  const values = new Map<string, string>();
  for (const row of rows) {
    values.set(
      row.name,
      await decryptStoredSecretValue(row.encryptedValue, featureSwitchContext),
    );
  }
  return values;
}

function activeFirewallRunWhere(auth: FirewallAuth) {
  return and(
    eq(activeAgentRuns.runId, auth.runId),
    eq(activeAgentRuns.orgId, auth.orgId),
    eq(activeAgentRuns.userId, auth.userId),
  );
}

interface PreparedCustomFirewallAuth {
  readonly kind: "custom";
  readonly authRefs: readonly CurrentCustomConnectorAuthRef[];
  readonly currentSecrets: Record<string, string>;
  readonly featureSwitchContext: FeatureSwitchContext;
  readonly customConnectorId: string;
  readonly routingVariables: Record<string, string>;
}

interface PreparedRunSubscriptionFirewallAuth {
  readonly kind: "run-subscription";
  readonly provider: keyof typeof RUN_ACCESS_SECRETS;
  readonly accountId: string;
  readonly featureSwitchContext: FeatureSwitchContext;
}

function runSubscriptionProvider(secrets: ReadonlySet<string>) {
  return (["antigravity", "grok"] as const).find((type) => {
    return secrets.has(RUN_ACCESS_SECRETS[type]);
  });
}

interface DeferredCodexRuntimeGroup {
  readonly providerKey: string;
  readonly userId: string;
  readonly sourceId: string;
  readonly outputs: readonly { readonly key: string; readonly name: string }[];
}

interface PreparedNonCustomFirewallAuth {
  readonly kind: "non-custom";
  readonly builtinMcpExpiresAt: number | null;
  readonly subscriptionExpiresAt: number | null;
  readonly deferredCodexGroups: readonly DeferredCodexRuntimeGroup[];
  readonly connectorCatalogSnapshot: ConnectorRuntimeAuthSelection;
  readonly featureSwitchContext: FeatureSwitchContext;
  readonly secrets: Record<string, string>;
  readonly context: FirewallAuthResolutionContext;
}

interface PreparedBuiltinConnectorAutomaticFirewallAuth {
  readonly kind: "connector-automatic";
  readonly catalogAuth: "none" | "oauth";
  readonly connectorSlug: string;
  readonly connectorId: string;
  readonly authMethodId: string;
  readonly expiresAt: number | null;
}

type PreparedFirewallAuth =
  | PreparedRunSubscriptionFirewallAuth
  | PreparedCustomFirewallAuth
  | PreparedBuiltinConnectorAutomaticFirewallAuth
  | PreparedNonCustomFirewallAuth;

type MissingResolvedSecretFailure =
  | { readonly kind: "connector-not-configured" }
  | {
      readonly kind: "token-access-resolution";
      readonly secretConnectorMap: Record<string, string> | undefined;
    };

interface ResolvedFirewallAuthMaterial {
  readonly secrets: Record<string, string>;
  readonly vars: Record<string, string>;
  readonly expiresAt: number | null;
  readonly refreshedConnectors: readonly string[];
  readonly refreshedSecrets: readonly string[];
  readonly missingSecretFailure: MissingResolvedSecretFailure;
}

type FirewallAuthPreparation<TPrepared extends PreparedFirewallAuth> =
  | { readonly ok: true; readonly prepared: TPrepared }
  | { readonly ok: false; readonly response: ResolveFirewallAuthResult };

type FirewallAuthMaterialResolution =
  | { readonly ok: true; readonly material: ResolvedFirewallAuthMaterial }
  | { readonly ok: false; readonly response: ResolveFirewallAuthResult };

interface ResolveResult {
  readonly status: 200;
  readonly body: {
    readonly mcpAdmitted?: true;
    readonly headers: Record<string, string>;
    readonly base?: string;
    readonly query?: Record<string, string>;
    readonly awsSigv4?: FirewallAwsSigv4AuthConfig;
    readonly expiresAt: number | null;
    readonly resolvedSecrets: readonly string[];
    readonly refreshedConnectors: readonly string[];
    readonly refreshedSecrets: readonly string[];
  };
}

type ResolveFirewallAuthErrorResult =
  | ReturnType<typeof badRequestMessage>
  | {
      readonly status: 402 | 403 | 424 | 502;
      readonly body: {
        readonly error: {
          readonly message: string;
          readonly code: string;
          readonly connectors?: readonly string[];
          readonly failureReason?: FirewallAuthFailureReason;
        };
      };
    };

type ResolveFirewallAuthResult = ResolveResult | ResolveFirewallAuthErrorResult;

type PreparedFirewallAuthRequest =
  | {
      readonly ok: true;
      readonly referenced: ReferencedAuthKeys;
      readonly prepared: PreparedFirewallAuth;
      readonly billableExpiresAt: number | undefined;
    }
  | { readonly ok: false; readonly response: ResolveFirewallAuthResult };

function firewallAuthError(
  status: 402 | 403 | 424 | 502,
  error: {
    readonly message: string;
    readonly code: string;
    readonly connectors?: readonly string[];
    readonly failureReason?: FirewallAuthFailureReason;
  },
): ResolveFirewallAuthErrorResult {
  return { status, body: { error } };
}

function connectorNotConfigured(): ResolveFirewallAuthErrorResult {
  return firewallAuthError(424, {
    message: "Connector not configured",
    code: "CONNECTOR_NOT_CONFIGURED",
  });
}

function forbiddenModelProviderOwner(): ResolveFirewallAuthErrorResult {
  return firewallAuthError(403, {
    message: "Invalid model-provider secret owner",
    code: "FORBIDDEN",
  });
}

function forbiddenTerminalRun(): ResolveFirewallAuthErrorResult {
  return firewallAuthError(403, {
    message: "Agent run is no longer active",
    code: "FORBIDDEN",
  });
}

function forbiddenProactiveDataRouter(): ResolveFirewallAuthErrorResult {
  return firewallAuthError(403, {
    message: "Data Router is disabled for proactive runs",
    code: "FORBIDDEN",
  });
}

function dataRouterBillingUnavailable(): ResolveFirewallAuthErrorResult {
  return firewallAuthError(502, {
    message: "Data Router credit balance check failed. Try again shortly.",
    code: "TOKEN_ACCESS_RESOLUTION_FAILED",
    failureReason: "upstream_provider",
  });
}

function dataRouterRunCreditBudget(
  spendableCredits: number,
  planKey: string,
): number {
  const shareBudget = Math.min(
    spendableCredits,
    Math.max(
      DATA_ROUTER_RUN_BUDGET_MIN_CREDITS,
      Math.floor(spendableCredits / DATA_ROUTER_RUN_BUDGET_DIVISOR),
    ),
  );
  return planKey === FREE_DATA_ROUTER_PLAN_KEY
    ? Math.min(FREE_DATA_ROUTER_RUN_CREDIT_LIMIT, shareBudget)
    : shareBudget;
}

function dataRouterRunLimitMessage(budget: number, planKey: string): string {
  if (planKey === FREE_DATA_ROUTER_PLAN_KEY) {
    return `Free plan limit reached: up to ${budget} Data Router credits for this run. Deliver the results already gathered and do not retry. Upgrade to Pro for higher limits.`;
  }
  return `Data Router per-run credit limit reached: up to ${budget} Data Router credits for this run. Deliver the results already gathered and do not retry.`;
}

// Both the Run claim and the host must support signed receipts.
function negotiatedDataRouterTarget(body: FirewallAuthBody) {
  return body.dataRouterReceipts &&
    body.authHeaders["X-Okou-Data-Usage"] === "v1"
    ? dataRouterBillingTarget()
    : null;
}

function isDataRouterSecretRequest(
  body: FirewallAuthBody,
  referenced: ReferencedAuthKeys,
): boolean {
  return (
    referenced.secrets.has("OKOU_DATA_TOKEN") &&
    body.matchedFirewall === undefined &&
    !Object.hasOwn(body.secretConnectorMap ?? {}, "OKOU_DATA_TOKEN") &&
    !Object.hasOwn(body.secretConnectorMetadataMap ?? {}, "OKOU_DATA_TOKEN")
  );
}

function tokenRefreshFailed(
  failedAccessSourceKeys: readonly string[],
  failureReason?: FirewallAuthFailureReason,
): ResolveFirewallAuthErrorResult {
  const accessSourceList = failedAccessSourceKeys.join(", ");
  return firewallAuthError(502, {
    message:
      failureReason === "upstream_provider"
        ? `Access token refresh failed for: ${accessSourceList}. The upstream provider may be temporarily unavailable.`
        : `Access token expired and refresh failed for: ${accessSourceList}. The connector may need to be reconnected.`,
    code: "TOKEN_REFRESH_FAILED",
    connectors: failedAccessSourceKeys,
    ...(failureReason ? { failureReason } : {}),
  });
}

function connectorReconnectRequired(
  failedConnectorSlugs: readonly string[],
): ResolveFirewallAuthErrorResult {
  return firewallAuthError(502, {
    message: `Connector credential requires reconnect for: ${failedConnectorSlugs.join(", ")}.`,
    code: "TOKEN_REFRESH_FAILED",
    connectors: failedConnectorSlugs,
    failureReason: "reconnect_required",
  });
}

function tokenAccessResolutionFailed(
  failedAccessSourceKeys: readonly string[],
): ResolveFirewallAuthErrorResult {
  return firewallAuthError(502, {
    message: `Token access resolution failed for: ${failedAccessSourceKeys.join(", ")}. The connector may need to be reconnected.`,
    code: "TOKEN_ACCESS_RESOLUTION_FAILED",
    connectors: failedAccessSourceKeys,
  });
}

function mergeExpiresAt(
  expiresAt: number | null,
  additionalExpiresAt: number | undefined,
): number | null {
  if (additionalExpiresAt === undefined) {
    return expiresAt;
  }
  if (expiresAt === null) {
    return additionalExpiresAt;
  }
  return Math.min(expiresAt, additionalExpiresAt);
}

type BillableFirewallCacheExpiry =
  | { readonly expiresAt?: number; readonly routerScope?: string }
  | ResolveFirewallAuthErrorResult;

function isManagedBuiltInModelFirewallRequest(body: FirewallAuthBody): boolean {
  if (body.matchedFirewall !== undefined) {
    return false;
  }
  const referenced = collectReferencedKeys(
    body.authHeaders,
    body.authBase,
    body.authQuery,
    body.authAwsSigv4,
  );
  const managedSecretName = MODEL_PROVIDER_TYPES[AUTO_RUN_PROVIDER].secretName;
  return (
    referenced.secrets.size === 1 &&
    referenced.secrets.has(managedSecretName) &&
    !Object.hasOwn(body.secretConnectorMap ?? {}, managedSecretName) &&
    !Object.hasOwn(body.secretConnectorMetadataMap ?? {}, managedSecretName)
  );
}

export const resolveBillableFirewallCacheExpiry$ = command(
  async (
    { set },
    params: {
      readonly auth: FirewallAuth;
      readonly body: FirewallAuthBody;
    },
    signal: AbortSignal,
  ): Promise<BillableFirewallCacheExpiry> => {
    if (params.body.firewallBillable !== true) {
      return {};
    }
    const db = set(writeDb$);
    const [run] = await db
      .select({
        threadId: activeAgentRuns.chatThreadId,
        status: activeAgentRuns.status,
        triggerSource: activeAgentRuns.triggerSource,
      })
      .from(activeAgentRuns)
      .where(activeFirewallRunWhere(params.auth))
      .limit(1);
    signal.throwIfAborted();
    if (!run || !firewallAuthRunIsActive(run.status)) {
      return forbiddenTerminalRun();
    }
    const isDataRouterRequest = isDataRouterSecretRequest(
      params.body,
      collectReferencedKeys(
        params.body.authHeaders,
        params.body.authBase,
        params.body.authQuery,
        params.body.authAwsSigv4,
      ),
    );
    if (isDataRouterRequest && run.triggerSource === "proactive") {
      return forbiddenProactiveDataRouter();
    }
    const availability = await set(resolveOrgCreditAvailability$, {
      orgId: params.auth.orgId,
      userId: params.auth.userId,
    });
    signal.throwIfAborted();
    if (!availability || availability.status !== "active") {
      return insufficientCredits();
    }
    if (
      run.triggerSource === "proactive" &&
      isManagedBuiltInModelFirewallRequest(params.body)
    ) {
      return {
        expiresAt: currentSecond() + NORMAL_BILLABLE_FIREWALL_LEASE_SECONDS,
      };
    }
    const spendableCredits =
      availability.usagePackCredits +
      Math.max(availability.spendableCredits, 0);
    if (spendableCredits <= 0) {
      return insufficientCredits();
    }
    if (isDataRouterRequest) {
      const budget = dataRouterRunCreditBudget(
        spendableCredits,
        availability.planKey,
      );
      const target = negotiatedDataRouterTarget(params.body);
      const binding = await set(
        bindDataRouterBilling$,
        {
          runId: params.auth.runId,
          orgId: params.auth.orgId,
          userId: params.auth.userId,
          threadId: run.threadId,
        },
        target !== null,
        signal,
      );
      signal.throwIfAborted();
      if (binding.ref && !target) {
        return dataRouterBillingUnavailable();
      }
      const spent = binding.ref
        ? { ok: true as const, value: binding.credits }
        : await settleIncludingAbort(
            set(readLegacyDataRouterCredits$, params.auth.runId, signal),
          );
      signal.throwIfAborted();
      if (!spent.ok) {
        L.warn(
          `[${params.auth.runId}] Failed to verify Data Router run spend`,
          { error: spent.error },
        );
        return dataRouterBillingUnavailable();
      }
      if (spent.value >= budget) {
        return insufficientCredits(
          dataRouterRunLimitMessage(budget, availability.planKey),
        );
      }
      return {
        ...(binding.ref ? { routerScope: `${target}.${binding.ref}` } : {}),
        expiresAt: currentSecond() + LOW_BILLABLE_FIREWALL_LEASE_SECONDS,
      };
    }
    const leaseSeconds =
      spendableCredits <= LOW_BILLABLE_FIREWALL_CREDIT_THRESHOLD
        ? LOW_BILLABLE_FIREWALL_LEASE_SECONDS
        : NORMAL_BILLABLE_FIREWALL_LEASE_SECONDS;
    return { expiresAt: currentSecond() + leaseSeconds };
  },
);

interface RefreshAccessTokenArgs {
  readonly accessSourceKey: string;
  readonly orgId: string;
  readonly userId: string;
  readonly connectorAccessBySlug: ReadonlyMap<
    string,
    BuiltinConnectorAccessState
  >;
  readonly featureSwitchContext: FeatureSwitchContext;
  readonly connectorSecrets: Record<string, string>;
  readonly accessEnvVars: readonly string[];
  readonly forceRefresh: boolean;
}

type RefreshInputSource =
  | {
      readonly kind: "secret";
      readonly name: string;
    }
  | {
      readonly kind: "variable";
      readonly name: string;
    };

interface RefreshTokenContext {
  readonly inputSources: Readonly<Record<string, RefreshInputSource>>;
  readonly outputTargets: Readonly<Record<string, RefreshOutputTarget>>;
  readonly runtimeOutputSecrets: Readonly<Record<string, string>>;
}

interface RefreshState extends RefreshStateRow {
  readonly outputValues: Readonly<Record<string, string | null>>;
  readonly inputValues: Readonly<Record<string, string | null>>;
}

interface RefreshStateRow {
  readonly oauthClientId: string | null;
  readonly stateRevision: string | null;
  readonly authMethod: string | null;
  readonly connectorId: string | null;
  readonly storageVersion: number | null;
  readonly tokenExpiresAt: Date | null;
  readonly needsReconnect: boolean;
  readonly reconnectReason: string | null;
}

interface ValidatedRefreshOutput {
  readonly target: RefreshOutputTarget;
  readonly value: string;
}

type RefreshOutputTarget =
  | {
      readonly kind: "secret";
      readonly name: string;
    }
  | {
      readonly kind: "connector-variable";
      readonly name: string;
    };

type PreparedRefreshTokenContext = {
  readonly connectorId: string;
  readonly connectorSlug: ConnectorSlug;
  readonly authMethodId: ConnectorAuthMethodId;
  readonly runtimeMethod: ConnectorRuntimeMethod;
  readonly context: RefreshTokenContext;
};

type RefreshAccessTokenResult =
  | {
      readonly ok: true;
      readonly status: "current" | "refreshed";
      readonly secrets: Readonly<Record<string, string>>;
    }
  | {
      readonly ok: false;
      readonly sourceMissing?: true;
      readonly failureReason?: FirewallAuthFailureReason;
    };

interface RefreshExpiredTokensArgs {
  readonly connectorCatalogSnapshot: ConnectorRuntimeAuthSelection;
  readonly auth: FirewallAuth;
  readonly orgId: string;
  readonly featureSwitchContext: FeatureSwitchContext;
  readonly secrets: Record<string, string>;
  readonly secretConnectorMap: Record<string, string>;
  readonly secretConnectorMetadataMap?:
    Record<string, SecretConnectorMetadata> | undefined;
  readonly referencedKeys: Set<string>;
  readonly connectorAccessBySlug: ReadonlyMap<
    string,
    BuiltinConnectorAccessState
  >;
  readonly forceRefresh: boolean;
}

interface RefreshBatchContext {
  readonly connectorCatalogSnapshot: ConnectorRuntimeAuthSelection;
  readonly auth: FirewallAuth;
  readonly orgId: string;
  readonly userId: string;
  readonly secrets: Record<string, string>;
  readonly forceRefresh: boolean;
  readonly connectorAccessBySlug: ReadonlyMap<
    string,
    BuiltinConnectorAccessState
  >;
  readonly envVarsByAccessSource: Map<string, readonly string[]>;
  readonly featureSwitchContext: FeatureSwitchContext;
}

interface RefreshSourceState {
  readonly tokenExpiresAt: number | null;
  readonly needsReconnect: boolean;
}

interface BuiltinConnectorAccessState extends RefreshSourceState {
  readonly access: BuiltinConnectorCredentialAccess;
  readonly connectorId: string;
  readonly authMethod: ConnectorAuthMethodId;
  readonly storageVersion: number;
  readonly runtimeMethod: ConnectorRuntimeMethod;
  readonly accessMetadata: ConnectorAuthMethodAccessMetadata;
  readonly runtimeMetadata: ConnectorAuthMethodRuntimeMetadata;
}

interface BasicArgContext extends BasicAuthTemplateArg {
  readonly secrets: Record<string, string>;
  readonly vars: Record<string, string>;
  readonly resolvedKeys: Set<string>;
}

const L = logger("webhook:firewall-auth");
const CONNECTOR_SECRET_REF_PREFIX = "$secrets.";
const REFRESH_BUFFER_SECS = 60;
const DEFAULT_ACCESS_TOKEN_EXPIRES_IN_SECS = 15 * 60;
const TEMPLATE_RE = /\$\{\{\s*(secrets|vars)\.([a-zA-Z_][a-zA-Z0-9_]*)\s*\}\}/g;

function inferAccessSourceType(accessSourceKey: string): AccessSecretSource {
  return modelProviderTypeForProviderKey(accessSourceKey)
    ? "model-provider"
    : "connector";
}

function modelProviderTypeForProviderKey(
  providerKey: string,
): ModelProviderType | undefined {
  const parsedProviderType = modelProviderTypeSchema.safeParse(providerKey);
  return parsedProviderType.success ? parsedProviderType.data : undefined;
}

function assertModelProviderOwner(
  userId: string,
  sourceUserId?: string,
): string {
  if (sourceUserId !== userId) {
    throw new Error("Personal subscription credential owner mismatch");
  }
  return userId;
}

function resolveRefreshMetadata(
  accessSourceKey: string,
  metadata: SecretConnectorMetadata | undefined,
): SecretConnectorMetadata {
  const sourceType =
    metadata?.sourceType ?? inferAccessSourceType(accessSourceKey);
  return {
    sourceType,
    sourceUserId:
      sourceType === "model-provider" ? metadata?.sourceUserId : undefined,
    sourceId:
      sourceType === "model-provider" || sourceType === "connector"
        ? metadata?.sourceId
        : undefined,
    metadataKey:
      sourceType === "model-provider"
        ? (metadata?.metadataKey ??
          modelProviderTypeForProviderKey(accessSourceKey))
        : undefined,
  };
}

function modelProviderTypeForMetadata(
  providerKey: string,
  metadata: SecretConnectorMetadata,
): ModelProviderType | undefined {
  const providerType =
    metadata.metadataKey ?? modelProviderTypeForProviderKey(providerKey);
  const parsedProviderType = providerType
    ? modelProviderTypeSchema.safeParse(providerType)
    : undefined;
  return parsedProviderType?.success ? parsedProviderType.data : undefined;
}

function refreshFailureReasonFromError(
  error: unknown,
  refreshTimedOut: boolean,
): FirewallAuthFailureReason | undefined {
  if (refreshTimedOut) {
    return "upstream_provider";
  }
  if (isOAuthProviderHttpError(error) && error.oauthError === "invalid_grant") {
    return "reconnect_required";
  }
  if (isTransientOAuthRefreshFailure(error)) {
    return "upstream_provider";
  }
  return undefined;
}

function refreshErrorCodeFromError(
  error: unknown,
  refreshTimedOut: boolean,
): string | null {
  if (refreshTimedOut) {
    return REFRESH_TIMEOUT_ERROR_CODE;
  }
  if (
    isOAuthProviderHttpError(error) &&
    isReconnectRequiredRefreshErrorCode(error.oauthError)
  ) {
    return error.oauthError ?? null;
  }
  return null;
}

function classifyRefreshFailure(error: unknown): {
  readonly errorCode: string | null;
  readonly failureReason: FirewallAuthFailureReason | undefined;
} {
  const refreshTimedOut = isProviderTimeoutError(error);
  return {
    errorCode: refreshErrorCodeFromError(error, refreshTimedOut),
    failureReason: refreshFailureReasonFromError(error, refreshTimedOut),
  };
}

function refreshFailureDiagnostic(error: unknown): {
  readonly errorKind:
    | "timeout"
    | "oauth_http"
    | "provider_http"
    | "provider_response"
    | "network"
    | "other";
  readonly providerStatus: number | null;
} {
  if (isProviderTimeoutError(error)) {
    return { errorKind: "timeout", providerStatus: null };
  }
  if (isOAuthProviderHttpError(error)) {
    return { errorKind: "oauth_http", providerStatus: error.status };
  }
  if (isProviderHttpError(error)) {
    return { errorKind: "provider_http", providerStatus: error.status };
  }
  if (isProviderResponseError(error)) {
    return { errorKind: "provider_response", providerStatus: null };
  }
  if (isFetchNetworkError(error)) {
    return { errorKind: "network", providerStatus: null };
  }
  return { errorKind: "other", providerStatus: null };
}

function connectorReconnectReasonFromRefreshFailure(
  error: unknown,
  failureReason: FirewallAuthFailureReason | undefined,
): ConnectorCredentialReconnectReason | null {
  if (
    failureReason !== "reconnect_required" ||
    !isOAuthProviderHttpError(error) ||
    error.oauthError !== "invalid_grant"
  ) {
    return null;
  }
  if (error.oauthErrorSubtype === "invalid_rapt") {
    return "provider_session_expired";
  }
  if (!error.oauthErrorSubtype) {
    return "authorization_expired_or_revoked";
  }
  return null;
}

function isProviderTimeoutError(error: unknown): boolean {
  return error instanceof Error && error.name === "TimeoutError";
}

function isReconnectRequiredRefreshErrorCode(
  errorCode: string | null | undefined,
): boolean {
  return errorCode === "invalid_grant";
}

function isExpiredAwsSigninRefreshState(
  prepared: PreparedRefreshTokenContext,
  state: RefreshState,
): boolean {
  // Reconnect clears this reason when it replaces the credentials.
  // Other needsReconnect states retain their existing refresh/recovery policy.
  return (
    prepared.connectorSlug === "aws" &&
    state.authMethod === "cli" &&
    state.needsReconnect &&
    state.reconnectReason === "credential_expired"
  );
}

function modelProviderRuntimeSecretName(args: {
  readonly key: string;
  readonly providerKey: string;
  readonly metadata: SecretConnectorMetadata;
}): string | undefined {
  const providerType = modelProviderTypeForMetadata(
    args.providerKey,
    args.metadata,
  );
  if (!providerType) {
    return undefined;
  }

  const providerSecretName = getSecretNameForType(providerType);
  if (providerSecretName && args.key === providerSecretName) {
    return providerSecretName;
  }

  const valueRef = getModelProviderEnvBindings(providerType)?.[args.key];
  if (valueRef?.startsWith(CONNECTOR_SECRET_REF_PREFIX)) {
    return valueRef.slice(CONNECTOR_SECRET_REF_PREFIX.length);
  }
  return undefined;
}

function refreshableRuntimeSecretNameForConnector(args: {
  readonly key: string;
  readonly connectorSlug: string;
  readonly connectorAccessBySlug: ReadonlyMap<
    string,
    BuiltinConnectorAccessState
  >;
}): string | undefined {
  const connectorAccess = args.connectorAccessBySlug.get(args.connectorSlug);
  if (!connectorAccess) {
    return undefined;
  }
  const secretName = getConnectorRuntimeBindingSecretName(
    connectorAccess.runtimeMetadata,
    args.key,
  );
  return secretName &&
    connectorRefreshMetadataHasRefreshableSecret(
      connectorAccess.accessMetadata,
      secretName,
    )
    ? secretName
    : undefined;
}

function runtimeOutputSecretsForConnector(args: {
  readonly connectorSlug: string;
  readonly accessEnvVars: readonly string[];
  readonly connectorAccessBySlug: ReadonlyMap<
    string,
    BuiltinConnectorAccessState
  >;
}): Record<string, string> {
  return Object.fromEntries(
    args.accessEnvVars.flatMap((key) => {
      const secretName = refreshableRuntimeSecretNameForConnector({
        key,
        connectorSlug: args.connectorSlug,
        connectorAccessBySlug: args.connectorAccessBySlug,
      });
      return secretName ? [[key, secretName]] : [];
    }),
  );
}

const getCurrentAccessSecrets$ = command(async function getCurrentAccessSecrets(
  { get },
  args: {
    readonly accessSourceKey: string;
    readonly accessEnvVars: readonly string[];
    readonly connectorAccessBySlug: ReadonlyMap<
      string,
      BuiltinConnectorAccessState
    >;
    readonly featureSwitchContext: FeatureSwitchContext;
  },
): Promise<Record<string, string | null>> {
  const runtimeOutputSecrets = runtimeOutputSecretsForConnector({
    connectorSlug: args.accessSourceKey,
    accessEnvVars: args.accessEnvVars,
    connectorAccessBySlug: args.connectorAccessBySlug,
  });
  const secretNames = [...new Set(Object.values(runtimeOutputSecrets))];
  const access = args.connectorAccessBySlug.get(args.accessSourceKey)?.access;
  const values =
    access && secretNames.length > 0
      ? await readDecryptedBuiltinConnectorSecrets(
          get(db$),
          [{ access, names: secretNames }],
          args.featureSwitchContext,
        )
      : new Map<string, string>();
  return Object.fromEntries(
    Object.entries(runtimeOutputSecrets).map(([envName, secretName]) => {
      return [envName, values.get(secretName) ?? null];
    }),
  );
});

const loadBuiltinConnectorAccessStates$ = command(
  async function loadBuiltinConnectorAccessStates(
    { get },
    orgId: string,
    userId: string,
    requests: readonly ConnectorAccountResolutionRequest[],
    snapshot: ConnectorRuntimeAuthSelection,
  ): Promise<Map<string, BuiltinConnectorAccessState>> {
    const result = new Map<string, BuiltinConnectorAccessState>();
    if (requests.length === 0) {
      return result;
    }
    const accountResolutions = await readConnectorAccountResolutions(get(db$), {
      orgId,
      userId,
      requests,
    });
    for (const resolution of accountResolutions.values()) {
      if (resolution.kind !== "resolved") {
        continue;
      }
      const { account } = resolution;
      if (account.target.kind !== "builtin") {
        continue;
      }
      const connectorSlug = account.target.connectorSlug;
      const accessResult = resolveBuiltinConnectorCredentialAccess({
        snapshot,
        stored: {
          authMethodId: account.authMethod,
          connectorId: account.connectorId,
          connectorSlug,
          orgId,
          storageVersion: account.storageVersion,
          userId,
        },
      });
      if (accessResult.kind !== "ok") {
        continue;
      }
      const { access } = accessResult;
      const runtimeMethod = access.runtimeMethod;
      result.set(connectorSlug, {
        access,
        connectorId: account.connectorId,
        authMethod: runtimeMethod.authMethodId,
        storageVersion: access.storageVersion,
        runtimeMethod,
        accessMetadata: connectorAuthMethodAccessMetadata(runtimeMethod.method),
        runtimeMetadata: connectorAuthMethodRuntimeMetadata(
          runtimeMethod.method,
        ),
        tokenExpiresAt: account.tokenExpiresAt
          ? Math.floor(account.tokenExpiresAt.getTime() / 1000)
          : null,
        needsReconnect: account.needsReconnect ?? false,
      });
    }
    return result;
  },
);

function refreshInputSourceFromConnectorMetadata(
  metadata: ConnectorRefreshTokenInputMetadata,
): RefreshInputSource {
  return metadata.source.kind === "connector-secret"
    ? { kind: "secret", name: metadata.source.name }
    : { kind: "variable", name: metadata.source.name };
}

function prepareRefreshTokenContext(
  args: RefreshAccessTokenArgs,
): PreparedRefreshTokenContext | null {
  const connectorSlug = args.accessSourceKey;
  const runtimeOutputSecrets = runtimeOutputSecretsForConnector({
    connectorSlug,
    accessEnvVars: args.accessEnvVars,
    connectorAccessBySlug: args.connectorAccessBySlug,
  });
  if (Object.keys(runtimeOutputSecrets).length === 0) {
    return null;
  }

  const connectorAccess = args.connectorAccessBySlug.get(connectorSlug);
  if (connectorAccess?.accessMetadata.kind !== "refresh-token") {
    L.debug(`${connectorSlug} does not use refresh-token access, skipping`);
    return null;
  }
  const accessMetadata = connectorAccess.accessMetadata;
  return {
    connectorId: connectorAccess.connectorId,
    connectorSlug: connectorAccess.runtimeMethod.connectorSlug,
    authMethodId: connectorAccess.runtimeMethod.authMethodId,
    runtimeMethod: connectorAccess.runtimeMethod,
    context: {
      inputSources: Object.fromEntries(
        Object.entries(accessMetadata.inputs).map(([inputName, metadata]) => {
          return [inputName, refreshInputSourceFromConnectorMetadata(metadata)];
        }),
      ),
      outputTargets: Object.fromEntries(
        Object.entries(accessMetadata.outputs).map(([outputName, metadata]) => {
          return [
            outputName,
            metadata.target.kind === "connector-secret"
              ? { kind: "secret", name: metadata.target.name }
              : metadata.target,
          ];
        }),
      ),
      runtimeOutputSecrets,
    },
  };
}

function tokenExpiresAtNeedsRefresh(tokenExpiresAt: Date | null): boolean {
  if (tokenExpiresAt === null) {
    return true;
  }
  const expiresAtSeconds = Math.floor(tokenExpiresAt.getTime() / 1000);
  return expiresAtSeconds <= currentSecond() + REFRESH_BUFFER_SECS;
}

function currentSecond(): number {
  return Math.floor(nowDate().getTime() / 1000);
}

function missingRefreshInputNames(state: RefreshState): readonly string[] {
  return Object.entries(state.inputValues).flatMap(([name, value]) => {
    return value ? [] : [name];
  });
}

function requiredRuntimeOutputSecretNames(
  context: RefreshTokenContext,
): readonly string[] {
  return [...new Set(Object.values(context.runtimeOutputSecrets))];
}

function nonNullRuntimeOutputValues(args: {
  readonly context: RefreshTokenContext;
  readonly state: RefreshState;
}): Record<string, string> | null {
  const nonNullValues: Record<string, string> = {};
  for (const [envName, secretName] of Object.entries(
    args.context.runtimeOutputSecrets,
  )) {
    const value = args.state.outputValues[secretName] ?? null;
    if (value === null) {
      return null;
    }
    nonNullValues[envName] = value;
  }
  return nonNullValues;
}

function shouldUseCurrentAccess(args: {
  readonly refreshArgs: Pick<
    RefreshAccessTokenArgs,
    "forceRefresh" | "connectorSecrets"
  >;
  readonly context: RefreshTokenContext;
  readonly state: RefreshState;
}): boolean {
  const outputValues = nonNullRuntimeOutputValues({
    context: args.context,
    state: args.state,
  });
  if (
    !outputValues ||
    tokenExpiresAtNeedsRefresh(args.state.tokenExpiresAt) ||
    args.state.needsReconnect
  ) {
    return false;
  }
  if (!args.refreshArgs.forceRefresh) {
    return true;
  }

  // A forced refresh still serves the stored credential when the sandbox's
  // snapshot is stale relative to it.
  for (const [envName, outputValue] of Object.entries(outputValues)) {
    const snapshotValue = args.refreshArgs.connectorSecrets[envName];
    if (snapshotValue !== undefined && snapshotValue !== outputValue) {
      return true;
    }
  }
  return false;
}

const loadBuiltinFirewallRefreshState$ = command(
  async function loadBuiltinFirewallRefreshState(
    { get },
    args: RefreshAccessTokenArgs,
    context: RefreshTokenContext,
  ): Promise<RefreshState | null> {
    const db = get(db$);
    const outputs = requiredRuntimeOutputSecretNames(context);
    const inputs = Object.entries(context.inputSources);
    const access = args.connectorAccessBySlug.get(args.accessSourceKey)?.access;
    if (!access) {
      return null;
    }
    // Inputs and the revision used for publication share one statement snapshot.
    const bindings = db
      .select({
        kind: sql`'secret'`.mapWith(pgTextDecoder).as("refresh_kind"),
        name: secretsTable.name,
        value: sql`${secretsTable.encryptedValue}`
          .mapWith(pgTextDecoder)
          .as("refresh_value"),
      })
      .from(secretsTable)
      .where(
        builtinConnectorCredentialSecretReadCondition({
          groups: [
            {
              access,
              names: [
                ...outputs,
                ...inputs.flatMap(([, source]) => {
                  return source.kind === "secret" ? [source.name] : [];
                }),
              ],
            },
          ],
        }),
      )
      .unionAll(
        db
          .select({
            kind: sql`'variable'`.mapWith(pgTextDecoder).as("refresh_kind"),
            name: variablesTable.name,
            value: sql`${variablesTable.value}`
              .mapWith(pgTextDecoder)
              .as("refresh_value"),
          })
          .from(variablesTable)
          .where(
            builtinConnectorCredentialVariableReadCondition({
              groups: [
                {
                  access,
                  names: inputs.flatMap(([, source]) => {
                    return source.kind === "variable" ? [source.name] : [];
                  }),
                },
              ],
            }),
          ),
      )
      .as("refresh_values");
    const rows = await db
      .select({
        account: {
          authMethod: connectors.authMethod,
          oauthClientId: connectors.oauthClientId,
          connectorId: connectors.id,
          storageVersion: connectors.storageVersion,
          stateRevision: sql`${connectors.updatedAt}::text`.mapWith(
            pgTextDecoder,
          ),
          tokenExpiresAt: connectors.tokenExpiresAt,
          needsReconnect: connectors.needsReconnect,
          reconnectReason: connectors.reconnectReason,
        },
        binding: {
          kind: bindings.kind,
          name: bindings.name,
          value: bindings.value,
        },
      })
      .from(connectors)
      .leftJoinLateral(bindings, sql`true`)
      .where(
        and(
          eq(connectors.id, access.connectorId),
          eq(connectors.orgId, args.orgId),
          eq(connectors.userId, args.userId),
          eq(connectors.connectorSlug, args.accessSourceKey),
        ),
      );
    const account = rows[0]?.account;
    if (!account) {
      return null;
    }
    const values = new Map<string, string>();
    for (const { binding } of rows) {
      if (binding?.name && binding.kind !== null && binding.value !== null) {
        values.set(
          `${binding.kind}:${binding.name}`,
          binding.kind === "secret"
            ? await decryptStoredSecretValue(
                binding.value,
                args.featureSwitchContext,
              )
            : binding.value,
        );
      }
    }
    return {
      ...account,
      outputValues: Object.fromEntries(
        outputs.map((name) => {
          return [name, values.get(`secret:${name}`) ?? null];
        }),
      ),
      inputValues: Object.fromEntries(
        inputs.map(([name, source]) => {
          return [name, values.get(`${source.kind}:${source.name}`) ?? null];
        }),
      ),
    };
  },
);

function connectorRefreshPublication(
  prepared: PreparedRefreshTokenContext,
  state: RefreshState,
) {
  if (state.stateRevision === null || state.storageVersion === null) {
    throw new Error("Connector refresh requires an account revision");
  }
  return {
    connectorId: prepared.connectorId,
    connectorSlug: prepared.connectorSlug,
    runtimeMethod: prepared.runtimeMethod,
    stateRevision: state.stateRevision,
    storageVersion: state.storageVersion,
  };
}

const markRefreshSuccess$ = command(async function markRefreshSuccess(
  { get, set },
  args: RefreshAccessTokenArgs,
  prepared: PreparedRefreshTokenContext,
  state: RefreshState,
  refresh: {
    readonly validatedOutputs: readonly ValidatedRefreshOutput[];
    readonly outputs: Readonly<Record<string, string | undefined>>;
    readonly expiresIn?: number;
    readonly scopes?: readonly string[];
  },
): Promise<Record<string, string> | null> {
  const persisted = await set(
    persistConnectorRefresh$,
    {
      connection: connectorRefreshPublication(prepared, state),
      orgId: args.orgId,
      userId: args.userId,
      outputs: refresh.outputs,
      expiresIn: refresh.expiresIn,
      featureSwitchContext: args.featureSwitchContext,
      defaultExpiresInMs: DEFAULT_ACCESS_TOKEN_EXPIRES_IN_SECS * 1000,
      ...(refresh.scopes === undefined ? {} : { scopes: refresh.scopes }),
    },
    get(rootSignal$),
  );
  if (persisted.kind === "connection-changed") {
    return null;
  }
  return Object.fromEntries(
    refresh.validatedOutputs.flatMap(({ target, value }) => {
      return target.kind === "secret" ? [[target.name, value]] : [];
    }),
  );
});

const markRefreshFailure$ = command(async function markRefreshFailure(
  { get, set },
  args: RefreshAccessTokenArgs,
  prepared: PreparedRefreshTokenContext,
  state: RefreshState,
  failure: {
    readonly failureReason: FirewallAuthFailureReason | undefined;
    readonly connectorReconnectReason: ConnectorCredentialReconnectReason | null;
  },
): Promise<boolean> {
  // A transient outage changed no credential or authority.
  if (failure.failureReason === "upstream_provider") {
    return true;
  }

  return await set(
    markConnectorCredentialNeedsReconnectAfterRefreshFailure$,
    {
      connection: connectorRefreshPublication(prepared, state),
      orgId: args.orgId,
      userId: args.userId,
      reconnectReason: failure.connectorReconnectReason,
    },
    get(rootSignal$),
  );
});

const resolveRefreshPublicationLost$ = command(
  async function resolveRefreshPublicationLost(
    { set },
    args: RefreshAccessTokenArgs,
    prepared: PreparedRefreshTokenContext,
  ): Promise<RefreshAccessTokenResult> {
    const state = currentPreparedRefreshState({
      refreshArgs: args,
      prepared,
      state: await set(
        loadBuiltinFirewallRefreshState$,
        args,
        prepared.context,
      ),
    });
    if (!state) {
      return { ok: false, sourceMissing: true };
    }
    if (state.needsReconnect) {
      return { ok: false, failureReason: "reconnect_required" };
    }
    if (
      tokenExpiresAtNeedsRefresh(state.tokenExpiresAt) ||
      nonNullRuntimeOutputValues({ context: prepared.context, state }) === null
    ) {
      return { ok: false, failureReason: "upstream_provider" };
    }
    return currentRefreshAccessResult({
      accessSourceKey: args.accessSourceKey,
      context: prepared.context,
      state,
    });
  },
);

// Refresh-failure diagnostics follow one rule: a `reconnect_required` outcome
// is already visible as persisted reconnect state, so it writes no log. An
// `upstream_provider` outcome is logged as one warning after bounded recovery
// finishes.
function refreshFailureUpdate(
  args: RefreshAccessTokenArgs,
  retry: {
    readonly error: unknown;
    readonly attempted: boolean;
    readonly attemptCount: number;
    readonly firstProviderStatus: number | null;
  },
): {
  readonly failureReason: FirewallAuthFailureReason | undefined;
  readonly connectorReconnectReason: ConnectorCredentialReconnectReason | null;
} {
  const { error } = retry;
  const connectorAccess = args.connectorAccessBySlug.get(args.accessSourceKey);
  if (
    args.accessSourceKey === "aws" &&
    connectorAccess?.authMethod === "cli" &&
    isOAuthProviderHttpError(error) &&
    error.status === 401 &&
    error.providerErrorCode === "TOKEN_EXPIRED"
  ) {
    return {
      failureReason: "reconnect_required",
      connectorReconnectReason: "credential_expired",
    };
  }
  const { errorCode, failureReason } = classifyRefreshFailure(error);
  if (failureReason === "upstream_provider") {
    L.warn(`${args.accessSourceKey} token refresh failed`, {
      accessSourceKey: args.accessSourceKey,
      orgId: args.orgId,
      userId: args.userId,
      errorCode,
      failureReason,
      ...refreshFailureDiagnostic(error),
      retryAttempted: retry.attempted,
      attemptCount: retry.attemptCount,
      firstProviderStatus: retry.firstProviderStatus,
    });
  }
  return {
    failureReason,
    connectorReconnectReason: connectorReconnectReasonFromRefreshFailure(
      error,
      failureReason,
    ),
  };
}

interface ProviderRefreshArgs {
  readonly prepared: PreparedRefreshTokenContext;
  readonly authClient: ConnectorAuthClient | undefined;
  readonly inputs: Readonly<Record<string, string>>;
}

function refreshPreparedConnectorAccessToken(
  args: ProviderRefreshArgs,
  signal: AbortSignal,
) {
  return refreshConnectorAuthProviderAccessTokenWithMethod(
    {
      oauthSettings: connectorOAuthSettings(),
      connectorSlug: args.prepared.connectorSlug,
      authMethodId: args.prepared.authMethodId,
      method: args.prepared.runtimeMethod.method,
      ...(args.authClient ? { authClient: args.authClient } : {}),
      inputs: args.inputs,
    },
    signal,
  );
}

function preparedRefreshSourceMatchesState(
  args: RefreshAccessTokenArgs,
  prepared: PreparedRefreshTokenContext,
  state: RefreshState,
): boolean {
  return (
    args.accessSourceKey === prepared.connectorSlug &&
    state.connectorId === prepared.connectorId &&
    state.authMethod === prepared.authMethodId &&
    state.storageVersion === prepared.runtimeMethod.method.storage.version
  );
}

function currentPreparedRefreshState(args: {
  readonly refreshArgs: RefreshAccessTokenArgs;
  readonly prepared: PreparedRefreshTokenContext;
  readonly state: RefreshState | null;
}): RefreshState | null {
  if (!args.state) {
    return null;
  }
  return preparedRefreshSourceMatchesState(
    args.refreshArgs,
    args.prepared,
    args.state,
  )
    ? args.state
    : null;
}

function currentRefreshAccessResult(args: {
  readonly accessSourceKey: string;
  readonly context: RefreshTokenContext;
  readonly state: RefreshState;
}): RefreshAccessTokenResult {
  const currentSecrets = nonNullRuntimeOutputValues({
    context: args.context,
    state: args.state,
  });
  if (!currentSecrets) {
    throw new Error(
      `${args.accessSourceKey} current refresh outputs disappeared unexpectedly`,
    );
  }
  return {
    ok: true,
    status: "current",
    secrets: currentSecrets,
  };
}

function refreshInputsFromState(args: {
  readonly accessSourceKey: string;
  readonly state: RefreshState;
}): Record<string, string> {
  const refreshInputs: Record<string, string> = {};
  for (const [name, value] of Object.entries(args.state.inputValues)) {
    if (value === null) {
      throw new Error(`${args.accessSourceKey} refresh input ${name} missing`);
    }
    refreshInputs[name] = value;
  }
  return refreshInputs;
}

function runtimeSecretsFromRefreshResult(args: {
  readonly accessSourceKey: string;
  readonly context: RefreshTokenContext;
  readonly returnedSecretValues: Readonly<Record<string, string>>;
}): Record<string, string> {
  const refreshedSecrets: Record<string, string> = {};
  for (const [envName, secretName] of Object.entries(
    args.context.runtimeOutputSecrets,
  )) {
    const value = args.returnedSecretValues[secretName];
    if (value === undefined) {
      throw new Error(
        `${args.accessSourceKey} token refresh did not return runtime secret ${secretName}`,
      );
    }
    refreshedSecrets[envName] = value;
  }
  return refreshedSecrets;
}

function validateRefreshResultOutputs(args: {
  readonly context: RefreshTokenContext;
  readonly result: {
    readonly outputs: Readonly<Record<string, string | undefined>>;
  };
}): readonly ValidatedRefreshOutput[] | null {
  const returnedSecretValues = new Set<string>();
  const outputs: ValidatedRefreshOutput[] = [];
  for (const [outputName, value] of Object.entries(args.result.outputs)) {
    if (value === undefined) {
      continue;
    }
    const target = args.context.outputTargets[outputName];
    if (!target) {
      return null;
    }
    if (target.kind === "secret") {
      returnedSecretValues.add(target.name);
    }
    outputs.push({ target, value });
  }

  for (const secretName of requiredRuntimeOutputSecretNames(args.context)) {
    if (!returnedSecretValues.has(secretName)) {
      return null;
    }
  }
  return outputs;
}

const refreshStoredAccessToken$ = command(
  async function refreshStoredAccessToken(
    { set },
    args: {
      readonly refreshArgs: RefreshAccessTokenArgs;
      readonly prepared: PreparedRefreshTokenContext;
    },
  ): Promise<RefreshAccessTokenResult> {
    const state = currentPreparedRefreshState({
      refreshArgs: args.refreshArgs,
      prepared: args.prepared,
      state: await set(
        loadBuiltinFirewallRefreshState$,
        args.refreshArgs,
        args.prepared.context,
      ),
    });
    if (!state) {
      return { ok: false, sourceMissing: true };
    }

    if (isExpiredAwsSigninRefreshState(args.prepared, state)) {
      return { ok: false, failureReason: "reconnect_required" };
    }

    if (
      shouldUseCurrentAccess({
        refreshArgs: args.refreshArgs,
        context: args.prepared.context,
        state,
      })
    ) {
      return currentRefreshAccessResult({
        accessSourceKey: args.refreshArgs.accessSourceKey,
        context: args.prepared.context,
        state,
      });
    }

    if (missingRefreshInputNames(state).length > 0) {
      const marked = await set(
        markRefreshFailure$,
        args.refreshArgs,
        args.prepared,
        state,
        {
          failureReason: "reconnect_required",
          connectorReconnectReason: null,
        },
      );
      return marked
        ? { ok: false, failureReason: "reconnect_required" }
        : set(resolveRefreshPublicationLost$, args.refreshArgs, args.prepared);
    }

    return set(refreshPreparedStoredAccessToken$, {
      refreshArgs: args.refreshArgs,
      prepared: args.prepared,
      state,
    });
  },
);

const GOOGLE_OAUTH_REFRESH_MAX_ATTEMPTS = 3;

async function refreshPreparedAccessTokenWithRecovery(
  args: ProviderRefreshArgs,
  signal: AbortSignal,
) {
  const maxAttempts = isGoogleOAuthConnectorSlug(args.prepared.connectorSlug)
    ? GOOGLE_OAUTH_REFRESH_MAX_ATTEMPTS
    : 1;
  let attemptCount = 1;
  let firstProviderStatus: number | null = null;
  let refreshResult = await settle(
    refreshPreparedConnectorAccessToken(args, signal),
  );
  while (
    !refreshResult.ok &&
    attemptCount < maxAttempts &&
    !signal.aborted &&
    (isRetryableOAuthRefreshResponse(refreshResult.error) ||
      isFetchNetworkError(refreshResult.error))
  ) {
    if (attemptCount === 1 && isOAuthProviderHttpError(refreshResult.error)) {
      firstProviderStatus = refreshResult.error.status;
    }
    const retryDelay = await settleIncludingAbort(
      delay(250 * attemptCount, { signal }),
    );
    if (!retryDelay.ok) {
      const abortError = signal.aborted ? signal.reason : retryDelay.error;
      throwIfAbort(abortError);
      if (isProviderTimeoutError(abortError)) {
        refreshResult = { ok: false, error: abortError };
      }
      break;
    }
    if (signal.aborted) {
      throwIfAbort(signal.reason);
      if (isProviderTimeoutError(signal.reason)) {
        refreshResult = { ok: false, error: signal.reason };
      }
      break;
    }
    attemptCount += 1;
    refreshResult = await settle(
      refreshPreparedConnectorAccessToken(args, signal),
    );
  }
  const retryAttempted = attemptCount > 1;
  return { refreshResult, retryAttempted, attemptCount, firstProviderStatus };
}

const refreshPreparedStoredAccessToken$ = command(
  async function refreshPreparedStoredAccessToken(
    { get, set },
    args: {
      readonly refreshArgs: RefreshAccessTokenArgs;
      readonly prepared: PreparedRefreshTokenContext;
      readonly state: RefreshState;
    },
  ): Promise<RefreshAccessTokenResult> {
    const { refreshArgs, prepared, state } = args;

    // The grant may have changed since the Run started. Use the same
    // statement snapshot for the refresh token and its issuing client.
    const authClient = resolveConnectorOAuthClient(prepared.runtimeMethod, {
      oauthClientId: state.oauthClientId,
    });
    if (prepared.runtimeMethod.method.client && !authClient) {
      return { ok: false };
    }
    const refreshSignal = get(rootSignal$);
    const inputs = refreshInputsFromState({
      accessSourceKey: refreshArgs.accessSourceKey,
      state,
    });
    const { refreshResult, retryAttempted, attemptCount, firstProviderStatus } =
      await refreshPreparedAccessTokenWithRecovery(
        { prepared, authClient, inputs },
        refreshSignal,
      );
    if (!refreshResult.ok) {
      if (refreshResult.error instanceof ProviderConfigurationError) {
        return { ok: false, sourceMissing: true };
      }
      const failure = refreshFailureUpdate(refreshArgs, {
        error: refreshResult.error,
        attempted: retryAttempted,
        attemptCount,
        firstProviderStatus,
      });
      const marked = await set(
        markRefreshFailure$,
        refreshArgs,
        prepared,
        state,
        failure,
      );
      return marked
        ? {
            ok: false,
            ...(failure.failureReason
              ? { failureReason: failure.failureReason }
              : {}),
          }
        : set(resolveRefreshPublicationLost$, refreshArgs, prepared);
    }

    const validatedOutputs = validateRefreshResultOutputs({
      context: prepared.context,
      result: refreshResult.value,
    });
    if (!validatedOutputs) {
      L.warn(`${refreshArgs.accessSourceKey} token refresh output invalid`, {
        accessSourceKey: refreshArgs.accessSourceKey,
        orgId: refreshArgs.orgId,
        userId: refreshArgs.userId,
        errorCode: null,
        failureReason: "upstream_provider",
        errorKind: "provider_response",
        providerStatus: null,
        retryAttempted,
        attemptCount,
      });
      return { ok: false, failureReason: "upstream_provider" };
    }

    const persistedSecrets = await set(
      markRefreshSuccess$,
      refreshArgs,
      prepared,
      state,
      {
        ...refreshResult.value,
        validatedOutputs,
      },
    );
    if (persistedSecrets === null) {
      return set(resolveRefreshPublicationLost$, refreshArgs, prepared);
    }
    const refreshedSecrets = runtimeSecretsFromRefreshResult({
      accessSourceKey: refreshArgs.accessSourceKey,
      context: prepared.context,
      returnedSecretValues: persistedSecrets,
    });
    Object.assign(
      refreshArgs.connectorSecrets,
      persistedSecrets,
      refreshedSecrets,
    );
    L.debug(
      `${refreshArgs.accessSourceKey} access token refreshed successfully`,
    );
    return {
      ok: true,
      status: "refreshed",
      secrets: refreshedSecrets,
    };
  },
);

// Refresh uses the API lifecycle and completes credential publication before
// callers observe cancellation. Keep that lifetime independent of their signal.
const refreshAccessTokenForSource$ = command(
  async function refreshAccessTokenForSource(
    { set },
    args: RefreshAccessTokenArgs,
  ): Promise<RefreshAccessTokenResult> {
    const prepared = prepareRefreshTokenContext(args);
    if (!prepared) {
      return { ok: false };
    }
    return await set(refreshStoredAccessToken$, {
      refreshArgs: args,
      prepared,
    });
  },
);

function referencedMappedSecretEntries(args: {
  readonly referencedKeys: ReadonlySet<string>;
  readonly secretConnectorMap: Record<string, string> | undefined;
  readonly secretConnectorMetadataMap:
    Record<string, SecretConnectorMetadata> | undefined;
}) {
  if (!args.secretConnectorMap) {
    return [];
  }
  const entries: {
    readonly key: string;
    readonly accessSourceKey: string;
    readonly metadata: SecretConnectorMetadata;
  }[] = [];
  for (const key of args.referencedKeys) {
    const accessSourceKey = getOwnConnectorOwner(args.secretConnectorMap, key);
    if (!accessSourceKey) {
      continue;
    }
    entries.push({
      key,
      accessSourceKey,
      metadata: resolveRefreshMetadata(
        accessSourceKey,
        args.secretConnectorMetadataMap?.[key],
      ),
    });
  }
  return entries;
}

function buildMetadataByAccessSource(
  refreshable: Map<string, string>,
  secretConnectorMetadataMap:
    Record<string, SecretConnectorMetadata> | undefined,
): Map<string, SecretConnectorMetadata> {
  const metadataByAccessSource = new Map<string, SecretConnectorMetadata>();
  for (const [key, accessSourceKey] of refreshable) {
    const metadata = secretConnectorMetadataMap?.[key];
    if (metadata && !metadataByAccessSource.has(accessSourceKey)) {
      metadataByAccessSource.set(accessSourceKey, metadata);
    }
  }
  return metadataByAccessSource;
}

function hasForbiddenModelProviderOwner(
  auth: FirewallAuth,
  secretConnectorMap: Record<string, string>,
  secretConnectorMetadataMap:
    Record<string, SecretConnectorMetadata> | undefined,
  referencedKeys: Set<string>,
): boolean {
  for (const {
    key,
    accessSourceKey: providerKey,
    metadata,
  } of referencedMappedSecretEntries({
    referencedKeys,
    secretConnectorMap,
    secretConnectorMetadataMap,
  })) {
    if (metadata.sourceType !== "model-provider") {
      continue;
    }
    const ownerUserId = metadata.sourceUserId;
    if (
      ownerUserId !== auth.userId ||
      !metadata.sourceId ||
      !isPersonalSubscriptionProviderType(metadata.metadataKey ?? providerKey)
    ) {
      L.warn(`[${auth.runId}] Rejected forbidden model-provider owner`, {
        ownerUserId,
        providerKey,
        secretKey: key,
      });
      return true;
    }
  }
  return false;
}

const emptyRefreshResult = Object.freeze({
  expiresAt: null,
  refreshedConnectors: [],
  refreshedSecrets: [],
  failedConnectors: [],
  unavailableConnectors: [],
}) satisfies RefreshResult;

function buildRefreshableMap(
  secretConnectorMap: Record<string, string>,
  secretConnectorMetadataMap:
    Record<string, SecretConnectorMetadata> | undefined,
  connectorAccessBySlug: ReadonlyMap<string, BuiltinConnectorAccessState>,
  referencedKeys: Set<string>,
): Map<string, string> {
  const refreshable = new Map<string, string>();
  for (const {
    key,
    accessSourceKey,
    metadata,
  } of referencedMappedSecretEntries({
    referencedKeys,
    secretConnectorMap,
    secretConnectorMetadataMap,
  })) {
    if (
      metadata.sourceType === "connector" &&
      refreshableRuntimeSecretNameForConnector({
        key,
        connectorSlug: accessSourceKey,
        connectorAccessBySlug,
      })
    ) {
      refreshable.set(key, accessSourceKey);
    }
  }
  return refreshable;
}

function getOwnConnectorOwner(
  secretConnectorMap: Record<string, string> | undefined,
  key: string,
): string | undefined {
  return secretConnectorMap && Object.hasOwn(secretConnectorMap, key)
    ? secretConnectorMap[key]
    : undefined;
}

function connectorRuntimeSecretName(
  key: string,
  connectorAccess: BuiltinConnectorAccessState,
): string | undefined {
  return connectorAccess.accessMetadata.kind === "none"
    ? undefined
    : getConnectorRuntimeBindingSecretName(
        connectorAccess.runtimeMetadata,
        key,
      );
}

function connectorRuntimePlatformSecretName(
  key: string,
  connectorAccess: BuiltinConnectorAccessState,
): string | undefined {
  return connectorAccess.accessMetadata.kind === "none"
    ? undefined
    : getConnectorRuntimeBindingPlatformSecretName(
        connectorAccess.runtimeMetadata,
        key,
      );
}

interface ModelProviderRuntimeSecretForApiArgs {
  readonly runId?: string;
  readonly orgId: string;
  readonly userId: string;
  readonly key: string;
  readonly providerKey: string;
  readonly metadata: SecretConnectorMetadata;
  readonly featureSwitchContext: FeatureSwitchContext;
}

interface ResolvedModelProviderRuntimeSecretLookup {
  readonly metadata: SecretConnectorMetadata;
  readonly sourceId: string;
  readonly providerType: ModelProviderType;
  readonly secretName: string;
  readonly userId: string;
}

function resolveModelProviderRuntimeSecretLookup(
  args: ModelProviderRuntimeSecretForApiArgs,
): ResolvedModelProviderRuntimeSecretLookup | null {
  const metadata = resolveRefreshMetadata(args.providerKey, args.metadata);
  if (metadata.sourceType !== "model-provider") {
    return null;
  }
  const providerType = modelProviderTypeForMetadata(args.providerKey, metadata);
  const secretName = modelProviderRuntimeSecretName({
    key: args.key,
    providerKey: args.providerKey,
    metadata,
  });
  if (!providerType || !secretName || !metadata.sourceId) {
    return null;
  }

  return {
    metadata,
    sourceId: metadata.sourceId,
    providerType,
    secretName,
    userId: assertModelProviderOwner(args.userId, metadata.sourceUserId),
  };
}

function syncPlatformRuntimeSecrets(args: {
  readonly secrets: Record<string, string>;
  readonly secretConnectorMap: Record<string, string> | undefined;
  readonly secretConnectorMetadataMap:
    Record<string, SecretConnectorMetadata> | undefined;
  readonly referencedKeys: Set<string>;
  readonly connectorAccessBySlug: ReadonlyMap<
    string,
    BuiltinConnectorAccessState
  >;
}): void {
  for (const {
    key,
    accessSourceKey,
    metadata,
  } of referencedMappedSecretEntries(args)) {
    if (metadata.sourceType !== "platform-secret") {
      continue;
    }
    const connectorAccess = args.connectorAccessBySlug.get(accessSourceKey);
    const platformSecretName =
      connectorAccess &&
      connectorRuntimePlatformSecretName(key, connectorAccess);
    const value = platformSecretName
      ? optionalEnv(platformSecretName)
      : undefined;
    if (value === undefined || value.trim().length === 0) {
      delete args.secrets[key];
    } else {
      args.secrets[key] = value;
    }
  }
}

const syncFirewallRuntimeSecrets$ = command(
  async function syncFirewallRuntimeSecrets(
    { get, set },
    args: {
      readonly auth: FirewallAuth;
      readonly body: FirewallAuthBody;
      readonly orgId: string;
      readonly secrets: Record<string, string>;
      readonly referencedKeys: Set<string>;
      readonly connectorAccessBySlug: ReadonlyMap<
        string,
        BuiltinConnectorAccessState
      >;
      readonly featureSwitchContext: FeatureSwitchContext;
    },
  ): Promise<{
    readonly expiresAt: number | null;
    readonly reconnectRequiredProviderKeys: readonly string[];
    readonly deferredCodexGroups: readonly DeferredCodexRuntimeGroup[];
  }> {
    if (args.body.secretConnectorMap) {
      const lookups = referencedMappedSecretEntries({
        secretConnectorMap: args.body.secretConnectorMap,
        secretConnectorMetadataMap: args.body.secretConnectorMetadataMap,
        referencedKeys: args.referencedKeys,
      }).flatMap(({ key, accessSourceKey, metadata }) => {
        if (metadata.sourceType !== "connector") {
          return [];
        }
        const connectorAccess = args.connectorAccessBySlug.get(accessSourceKey);
        if (!connectorAccess) {
          return [];
        }
        const secretName = connectorRuntimeSecretName(key, connectorAccess);
        if (
          !secretName ||
          (connectorAccess.accessMetadata.kind === "refresh-token" &&
            connectorRefreshMetadataHasRefreshableSecret(
              connectorAccess.accessMetadata,
              secretName,
            ))
        ) {
          return [];
        }
        return [{ access: connectorAccess.access, key, secretName }];
      });
      if (lookups.length > 0) {
        const namesByConnectorId = new Map<
          string,
          {
            readonly access: BuiltinConnectorCredentialAccess;
            readonly names: Set<string>;
          }
        >();
        for (const lookup of lookups) {
          const existing = namesByConnectorId.get(lookup.access.connectorId);
          if (existing) {
            existing.names.add(lookup.secretName);
          } else {
            namesByConnectorId.set(lookup.access.connectorId, {
              access: lookup.access,
              names: new Set([lookup.secretName]),
            });
          }
        }
        const valuesByName = await readDecryptedBuiltinConnectorSecrets(
          get(db$),
          [...namesByConnectorId.values()].map((group) => {
            return { access: group.access, names: [...group.names] };
          }),
          args.featureSwitchContext,
        );
        for (const { key, secretName } of lookups) {
          const value = valuesByName.get(secretName);
          if (value === undefined) {
            delete args.secrets[key];
          } else {
            args.secrets[key] = value;
          }
        }
      }
    }
    const syncedSubscriptions = args.body.secretConnectorMap
      ? await set(syncPersonalSubscriptionRuntimeBundles$, {
          runId: args.auth.runId,
          orgId: args.orgId,
          userId: args.auth.userId,
          secrets: args.secrets,
          secretConnectorMap: args.body.secretConnectorMap,
          secretConnectorMetadataMap: args.body.secretConnectorMetadataMap,
          referencedKeys: args.referencedKeys,
          featureSwitchContext: args.featureSwitchContext,
          forceRefresh: args.body.forceRefresh === true,
        })
      : {
          expiresAt: null,
          reconnectRequiredProviderKeys: [],
          deferredCodexGroups: [],
        };
    syncPlatformRuntimeSecrets({
      secrets: args.secrets,
      secretConnectorMap: args.body.secretConnectorMap,
      secretConnectorMetadataMap: args.body.secretConnectorMetadataMap,
      referencedKeys: args.referencedKeys,
      connectorAccessBySlug: args.connectorAccessBySlug,
    });
    return syncedSubscriptions;
  },
);

function canResolveMissingAccessSecret(args: {
  readonly key: string;
  readonly secretConnectorMap: Record<string, string> | undefined;
  readonly secretConnectorMetadataMap:
    Record<string, SecretConnectorMetadata> | undefined;
  readonly connectorAccessBySlug: ReadonlyMap<
    string,
    BuiltinConnectorAccessState
  >;
}): boolean {
  const accessSourceKey = getOwnConnectorOwner(
    args.secretConnectorMap,
    args.key,
  );
  if (!accessSourceKey) {
    return false;
  }
  const refreshMetadata = resolveRefreshMetadata(
    accessSourceKey,
    args.secretConnectorMetadataMap?.[args.key],
  );
  if (refreshMetadata.sourceType !== "connector") {
    return false;
  }
  return (
    refreshableRuntimeSecretNameForConnector({
      key: args.key,
      connectorSlug: accessSourceKey,
      connectorAccessBySlug: args.connectorAccessBySlug,
    }) !== undefined
  );
}

function referencedConnectorSlugs(args: {
  readonly secretConnectorMap: Record<string, string> | undefined;
  readonly secretConnectorMetadataMap:
    Record<string, SecretConnectorMetadata> | undefined;
  readonly referencedKeys: Set<string>;
}): readonly string[] {
  const connectorSlugs = new Set<string>();
  for (const { accessSourceKey, metadata } of referencedMappedSecretEntries(
    args,
  )) {
    if (
      metadata.sourceType === "connector" ||
      metadata.sourceType === "platform-secret"
    ) {
      connectorSlugs.add(accessSourceKey);
    }
  }
  return [...connectorSlugs];
}

function connectorAccessCredentialStatus(
  connectorAccess: BuiltinConnectorAccessState,
  nowSeconds: number,
): ConnectorCredentialStatus {
  if (connectorAccess.runtimeMethod.method.grant.kind === "none") {
    return "available";
  }
  return connectorRuntimeCredentialStatusForAccess({
    storedNeedsReconnect: connectorAccess.needsReconnect,
    tokenExpiresAt:
      connectorAccess.tokenExpiresAt === null
        ? null
        : new Date(connectorAccess.tokenExpiresAt * 1000),
    now: new Date(nowSeconds * 1000),
    isRefreshable: connectorAccess.accessMetadata.kind === "refresh-token",
  });
}

function connectorSlugsWithReconnectRequiredStatus(args: {
  readonly secretConnectorMap: Record<string, string> | undefined;
  readonly secretConnectorMetadataMap:
    Record<string, SecretConnectorMetadata> | undefined;
  readonly referencedKeys: Set<string>;
  readonly connectorAccessBySlug: ReadonlyMap<
    string,
    BuiltinConnectorAccessState
  >;
}): readonly string[] {
  const nowSeconds = currentSecond();
  const reconnectRequiredConnectorSlugs = new Set<string>();
  for (const {
    key,
    accessSourceKey,
    metadata,
  } of referencedMappedSecretEntries(args)) {
    if (
      metadata.sourceType !== "connector" &&
      metadata.sourceType !== "platform-secret"
    ) {
      continue;
    }
    const connectorAccess = args.connectorAccessBySlug.get(accessSourceKey);
    const isAvailableKey =
      connectorAccess !== undefined &&
      (metadata.sourceType === "platform-secret"
        ? connectorRuntimePlatformSecretName(key, connectorAccess) !== undefined
        : connectorRuntimeSecretName(key, connectorAccess) !== undefined);
    if (
      isAvailableKey &&
      connectorAccessCredentialStatus(connectorAccess, nowSeconds) ===
        "reconnect-required"
    ) {
      reconnectRequiredConnectorSlugs.add(accessSourceKey);
    }
  }
  return [...reconnectRequiredConnectorSlugs];
}

function firewallAuthReferencedConnectorSlugs(args: {
  readonly body: FirewallAuthBody;
  readonly referencedSecretKeys: Set<string>;
}): readonly string[] {
  const matchedConnectorSlug = args.body.matchedFirewall?.connectorSlug;
  return [
    ...new Set([
      ...referencedConnectorSlugs({
        secretConnectorMap: args.body.secretConnectorMap,
        secretConnectorMetadataMap: args.body.secretConnectorMetadataMap,
        referencedKeys: args.referencedSecretKeys,
      }),
      ...(matchedConnectorSlug === undefined ? [] : [matchedConnectorSlug]),
    ]),
  ];
}

function builtinConnectorAccountRequestsForMetadata(args: {
  readonly connectorSlugs: readonly string[];
  readonly metadataByAccessSource: ReadonlyMap<string, SecretConnectorMetadata>;
}): readonly ConnectorAccountResolutionRequest[] {
  return args.connectorSlugs.flatMap((connectorSlug) => {
    const metadata = resolveRefreshMetadata(
      connectorSlug,
      args.metadataByAccessSource.get(connectorSlug),
    );
    return metadata.sourceId === undefined
      ? []
      : [
          {
            target: { kind: "builtin" as const, connectorSlug },
            selection: {
              kind: "exact" as const,
              sourceId: metadata.sourceId,
            },
          },
        ];
  });
}

function builtinConnectorSourceIdsForFirewall(args: {
  readonly body: FirewallAuthBody;
  readonly referencedSecretKeys: ReadonlySet<string>;
  readonly connectorSlug: string;
}): ReadonlySet<string> {
  const sourceIds = new Set<string>();
  const matchedFirewall = args.body.matchedFirewall;
  if (
    matchedFirewall?.connectorSlug === args.connectorSlug &&
    matchedFirewall.sourceId !== undefined
  ) {
    sourceIds.add(matchedFirewall.sourceId);
  }
  for (const { accessSourceKey, metadata } of referencedMappedSecretEntries({
    referencedKeys: args.referencedSecretKeys,
    secretConnectorMap: args.body.secretConnectorMap,
    secretConnectorMetadataMap: args.body.secretConnectorMetadataMap,
  })) {
    if (
      accessSourceKey === args.connectorSlug &&
      metadata.sourceType === "connector" &&
      metadata.sourceId !== undefined
    ) {
      sourceIds.add(metadata.sourceId);
    }
  }
  return sourceIds;
}

function builtinConnectorAccountRequestsForFirewall(args: {
  readonly body: FirewallAuthBody;
  readonly referencedSecretKeys: ReadonlySet<string>;
}): readonly ConnectorAccountResolutionRequest[] {
  return firewallAuthReferencedConnectorSlugs({
    body: args.body,
    referencedSecretKeys: new Set(args.referencedSecretKeys),
  }).flatMap((connectorSlug) => {
    const sourceIds = builtinConnectorSourceIdsForFirewall({
      ...args,
      connectorSlug,
    });
    const [sourceId] = sourceIds;
    return sourceIds.size === 1 && sourceId !== undefined
      ? [
          {
            target: { kind: "builtin" as const, connectorSlug },
            selection: { kind: "exact" as const, sourceId },
          },
        ]
      : [];
  });
}

function matchedBuiltinConnectorVariableAliases(args: {
  readonly connectorSlug: ConnectorSlug | undefined;
  readonly connectorAccessBySlug: ReadonlyMap<
    string,
    BuiltinConnectorAccessState
  >;
}): ReadonlySet<string> {
  if (args.connectorSlug === undefined) {
    return new Set();
  }
  const runtimeBindings =
    args.connectorAccessBySlug.get(args.connectorSlug)?.runtimeMetadata
      .runtimeBindings ?? [];
  return new Set(
    runtimeBindings.flatMap((binding) => {
      return binding.source.kind === "connector-variable"
        ? [binding.envName]
        : [];
    }),
  );
}

function hasMissingFirewallVariables(args: {
  readonly vars: Readonly<Record<string, string>>;
  readonly referencedVariableKeys: ReadonlySet<string>;
  readonly matchedConnectorSlug: ConnectorSlug | undefined;
  readonly connectorAccessBySlug: ReadonlyMap<
    string,
    BuiltinConnectorAccessState
  >;
}): boolean {
  const connectorVariableAliases = matchedBuiltinConnectorVariableAliases({
    connectorSlug: args.matchedConnectorSlug,
    connectorAccessBySlug: args.connectorAccessBySlug,
  });
  return [...args.referencedVariableKeys].some((key) => {
    return !Object.hasOwn(args.vars, key) && !connectorVariableAliases.has(key);
  });
}

function matchesBuiltinMcpService(
  snapshot: ConnectorRuntimeAuthSelection,
  body: FirewallAuthBody,
): boolean {
  const match = body.matchedFirewall;
  if (!match?.connectorSlug) {
    return false;
  }
  if (!match.base) {
    return snapshot.serverFirewalls.isMcp(match.connectorSlug);
  }
  return (
    snapshot.connectors
      .get(match.connectorSlug)
      ?.services.some(({ endpoint }) => {
        return mcpEndpointFirewallBase(endpoint) === match.base;
      }) ?? false
  );
}

/** MCP aliases are local to the explicitly matched account, never global Run
 * secret owners. A caller-owned alias or another connector's alias must not
 * override this account's proxy credentials. */
function bindMatchedBuiltinMcpSecrets(args: {
  readonly body: FirewallAuthBody;
  readonly connectorCatalogSnapshot: ConnectorRuntimeAuthSelection;
  readonly connectorAccessBySlug: ReadonlyMap<
    string,
    BuiltinConnectorAccessState
  >;
  readonly referencedSecretKeys: ReadonlySet<string>;
}): FirewallAuthBody | undefined {
  const connectorSlug = args.body.matchedFirewall?.connectorSlug;
  if (
    connectorSlug === undefined ||
    !matchesBuiltinMcpService(args.connectorCatalogSnapshot, args.body)
  ) {
    return args.body;
  }
  const access = args.connectorAccessBySlug.get(connectorSlug);
  if (!access) {
    return undefined;
  }
  const secretConnectorMap: Record<string, string> = {};
  const secretConnectorMetadataMap: Record<string, SecretConnectorMetadata> =
    {};
  for (const binding of access.runtimeMetadata.runtimeBindings) {
    if (!args.referencedSecretKeys.has(binding.envName)) {
      continue;
    }
    if (binding.source.kind === "connector-secret") {
      secretConnectorMap[binding.envName] = connectorSlug;
      secretConnectorMetadataMap[binding.envName] = {
        sourceType: "connector",
        sourceId: access.connectorId,
      };
    } else if (binding.source.kind === "platform-secret") {
      secretConnectorMap[binding.envName] = connectorSlug;
      secretConnectorMetadataMap[binding.envName] = {
        sourceType: "platform-secret",
      };
    }
  }
  if (
    [...args.referencedSecretKeys].some((key) => {
      return !Object.hasOwn(secretConnectorMap, key);
    })
  ) {
    return undefined;
  }
  return { ...args.body, secretConnectorMap, secretConnectorMetadataMap };
}

const prepareFirewallConnectorBindings$ = command(
  async function prepareFirewallConnectorBindings(
    { set },
    args: {
      readonly connectorCatalogSnapshot: ConnectorRuntimeAuthSelection;
      readonly auth: FirewallAuth;
      readonly body: FirewallAuthBody;
      readonly orgId: string;
      readonly referenced: ReferencedAuthKeys;
    },
  ): Promise<
    | {
        readonly ok: true;
        readonly body: FirewallAuthBody;
        readonly connectorAccessBySlug: ReadonlyMap<
          string,
          BuiltinConnectorAccessState
        >;
      }
    | { readonly ok: false; readonly response: ResolveFirewallAuthResult }
  > {
    const referenced = args.referenced;
    const matchedConnectorSlug = args.body.matchedFirewall?.connectorSlug;
    const connectorAccessBySlug = await set(
      loadBuiltinConnectorAccessStates$,
      args.orgId,
      args.auth.userId,
      builtinConnectorAccountRequestsForFirewall({
        body: args.body,
        referencedSecretKeys: referenced.secrets,
      }),
      args.connectorCatalogSnapshot,
    );
    if (
      matchedConnectorSlug !== undefined &&
      !connectorAccessBySlug.has(matchedConnectorSlug)
    ) {
      return { ok: false, response: connectorNotConfigured() };
    }
    if (
      matchedConnectorSlug !== undefined &&
      matchesBuiltinMcpService(args.connectorCatalogSnapshot, args.body)
    ) {
      const matchedAccess = connectorAccessBySlug.get(matchedConnectorSlug);
      if (
        matchedAccess &&
        connectorAccessCredentialStatus(matchedAccess, currentSecond()) ===
          "reconnect-required"
      ) {
        return {
          ok: false,
          response: connectorReconnectRequired([matchedConnectorSlug]),
        };
      }
    }
    const body = bindMatchedBuiltinMcpSecrets({
      body: args.body,
      connectorCatalogSnapshot: args.connectorCatalogSnapshot,
      connectorAccessBySlug,
      referencedSecretKeys: referenced.secrets,
    });
    if (!body) {
      return { ok: false, response: connectorNotConfigured() };
    }
    if (
      body.secretConnectorMap &&
      hasForbiddenModelProviderOwner(
        args.auth,
        body.secretConnectorMap,
        body.secretConnectorMetadataMap,
        referenced.secrets,
      )
    ) {
      return { ok: false, response: forbiddenModelProviderOwner() };
    }
    return { ok: true, body, connectorAccessBySlug };
  },
);

const prepareFirewallAuthResolutionContext$ = command(
  async function prepareFirewallAuthResolutionContext(
    { set },
    args: {
      readonly connectorCatalogSnapshot: ConnectorRuntimeAuthSelection;
      readonly auth: FirewallAuth;
      readonly body: FirewallAuthBody;
      readonly orgId: string;
      readonly featureSwitchContext: FeatureSwitchContext;
      readonly secrets: Record<string, string>;
      readonly referenced: ReferencedAuthKeys;
    },
  ): Promise<
    | {
        readonly ok: true;
        readonly context: FirewallAuthResolutionContext;
        readonly subscriptionExpiresAt: number | null;
        readonly deferredCodexGroups: readonly DeferredCodexRuntimeGroup[];
      }
    | { readonly ok: false; readonly response: ResolveFirewallAuthResult }
  > {
    const referenced = args.referenced;
    const vars = args.body.vars ?? {};
    const matchedConnectorSlug = args.body.matchedFirewall?.connectorSlug;
    const bindings = await set(prepareFirewallConnectorBindings$, args);
    if (!bindings.ok) {
      return bindings;
    }
    const { body, connectorAccessBySlug } = bindings;
    if (
      referencedMappedSecretEntries({
        secretConnectorMap: body.secretConnectorMap,
        secretConnectorMetadataMap: body.secretConnectorMetadataMap,
        referencedKeys: referenced.secrets,
      }).some(({ key, accessSourceKey, metadata }) => {
        if (metadata.sourceType === "model-provider") {
          return (
            modelProviderRuntimeSecretName({
              key,
              providerKey: accessSourceKey,
              metadata,
            }) === undefined
          );
        }
        const connectorAccess = connectorAccessBySlug.get(accessSourceKey);
        if (!connectorAccess) {
          return true;
        }
        return metadata.sourceType === "platform-secret"
          ? connectorRuntimePlatformSecretName(key, connectorAccess) ===
              undefined
          : connectorRuntimeSecretName(key, connectorAccess) === undefined;
      })
    ) {
      return { ok: false, response: connectorNotConfigured() };
    }
    const reconnectRequiredConnectorSlugs =
      connectorSlugsWithReconnectRequiredStatus({
        secretConnectorMap: body.secretConnectorMap,
        secretConnectorMetadataMap: body.secretConnectorMetadataMap,
        referencedKeys: referenced.secrets,
        connectorAccessBySlug,
      });
    if (reconnectRequiredConnectorSlugs.length > 0) {
      return {
        ok: false,
        response: connectorReconnectRequired(reconnectRequiredConnectorSlugs),
      };
    }
    const syncedSubscriptions = await set(syncFirewallRuntimeSecrets$, {
      auth: args.auth,
      body,
      orgId: args.orgId,
      secrets: args.secrets,
      referencedKeys: referenced.secrets,
      connectorAccessBySlug,
      featureSwitchContext: args.featureSwitchContext,
    });
    if (syncedSubscriptions.reconnectRequiredProviderKeys.length > 0) {
      return {
        ok: false,
        response: connectorReconnectRequired(
          syncedSubscriptions.reconnectRequiredProviderKeys,
        ),
      };
    }
    const deferredCodexSecretKeys = new Set(
      syncedSubscriptions.deferredCodexGroups.flatMap((group) => {
        return group.outputs.map((output) => {
          return output.key;
        });
      }),
    );
    const hasMissingSecrets = [...referenced.secrets].some((key) => {
      return (
        !Object.hasOwn(args.secrets, key) &&
        !deferredCodexSecretKeys.has(key) &&
        !canResolveMissingAccessSecret({
          key,
          secretConnectorMap: body.secretConnectorMap,
          secretConnectorMetadataMap: body.secretConnectorMetadataMap,
          connectorAccessBySlug,
        })
      );
    });
    const hasMissingVars = hasMissingFirewallVariables({
      vars,
      referencedVariableKeys: referenced.vars,
      matchedConnectorSlug,
      connectorAccessBySlug,
    });
    if (hasMissingSecrets || hasMissingVars) {
      return { ok: false, response: connectorNotConfigured() };
    }

    return {
      ok: true,
      context: {
        body,
        referenced,
        vars,
        connectorAccessBySlug,
      },
      subscriptionExpiresAt: syncedSubscriptions.expiresAt,
      deferredCodexGroups: syncedSubscriptions.deferredCodexGroups,
    };
  },
);

function matchedVariableReadPlan(
  runtimeMetadata: ConnectorAuthMethodRuntimeMetadata,
  referencedVars: ReadonlySet<string>,
) {
  const referencedBindings = runtimeMetadata.runtimeBindings.filter(
    (binding) => {
      return (
        binding.source.kind === "connector-variable" &&
        referencedVars.has(binding.envName)
      );
    },
  );
  const storageNames = [
    ...new Set(
      referencedBindings.flatMap((binding) => {
        return binding.source.kind === "connector-variable"
          ? [binding.source.name]
          : [];
      }),
    ),
  ];
  return { referencedBindings, storageNames };
}

function matchedVariablesFromRows(
  rows: readonly { readonly name: string; readonly value: string }[],
  body: FirewallAuthBody,
  matchedFirewall: NonNullable<FirewallAuthBody["matchedFirewall"]>,
  referencedBindings: ConnectorAuthMethodRuntimeMetadata["runtimeBindings"],
): Record<string, string> | undefined {
  const currentValuesByName = new Map(
    rows.map((row) => {
      return [row.name, row.value] as const;
    }),
  );
  const vars = { ...body.vars };
  for (const binding of referencedBindings) {
    if (binding.source.kind !== "connector-variable") {
      continue;
    }
    const currentValue = currentValuesByName.get(binding.source.name);
    if (currentValue === undefined) {
      return undefined;
    }
    const pinnedValue = matchedFirewall.routingVariables[binding.envName];
    vars[binding.envName] = pinnedValue ?? currentValue;
  }
  return vars;
}

function hasMissingResolvedSecrets(
  secrets: Record<string, string>,
  referencedKeys: Set<string>,
): boolean {
  return [...referencedKeys].some((key) => {
    return !Object.hasOwn(secrets, key);
  });
}

function missingResolvedConnectorOwners(args: {
  readonly secrets: Record<string, string>;
  readonly referencedKeys: Set<string>;
  readonly secretConnectorMap: Record<string, string> | undefined;
}): readonly string[] {
  const owners = new Set<string>();
  for (const key of args.referencedKeys) {
    if (Object.hasOwn(args.secrets, key)) {
      continue;
    }
    owners.add(args.secretConnectorMap?.[key] ?? key);
  }
  return [...owners].sort();
}

function missingResolvedSecretsResponse(args: {
  readonly secrets: Record<string, string>;
  readonly referencedKeys: Set<string>;
  readonly failure: MissingResolvedSecretFailure;
}): ResolveFirewallAuthResult | undefined {
  if (!hasMissingResolvedSecrets(args.secrets, args.referencedKeys)) {
    return undefined;
  }
  if (args.failure.kind === "connector-not-configured") {
    return connectorNotConfigured();
  }
  return tokenAccessResolutionFailed(
    missingResolvedConnectorOwners({
      secrets: args.secrets,
      referencedKeys: args.referencedKeys,
      secretConnectorMap: args.failure.secretConnectorMap,
    }),
  );
}

function firewallAuthRunIsActive(
  status: typeof activeAgentRuns.$inferSelect.status,
): boolean {
  return (
    status !== null &&
    ACTIVE_FIREWALL_AUTH_RUN_STATUSES.some((activeStatus) => {
      return status === activeStatus;
    })
  );
}

/** Final admission owns its single statement. Credential/provider work has
 * finished; no transaction handle or callback is passed in from preparation. */
export const admitPreparedFirewallAuthResponse$ = command(
  async (
    { set },
    args: {
      readonly auth: FirewallAuth;
      readonly body: FirewallAuthBody;
      readonly response: ResolveFirewallAuthResult;
    },
    signal: AbortSignal,
  ): Promise<ResolveFirewallAuthResult> => {
    const response = args.response;
    if (response.status !== 200) {
      return response;
    }
    const db = set(writeDb$);
    const [run] = await db
      .select({ status: activeAgentRuns.status })
      .from(activeAgentRuns)
      .where(activeFirewallRunWhere(args.auth))
      .for("update")
      .limit(1);
    signal.throwIfAborted();
    if (!run || !firewallAuthRunIsActive(run.status)) {
      return forbiddenTerminalRun();
    }
    const { mcpRequest, matchedFirewall } = args.body;
    if (!mcpRequest) {
      // Decryption, refresh and final Run admission can outlast the host deadline.
      const { expiresAt, resolvedSecrets } = response.body;
      if (expiresAt !== null && expiresAt <= currentSecond()) {
        const provider = runSubscriptionProvider(new Set(resolvedSecrets));
        if (provider) {
          return tokenRefreshFailed([provider], "upstream_provider");
        }
      }
      return response;
    }
    const allowed = await set(
      admitMcpFirewallRequest$,
      args.auth,
      matchedFirewall,
      mcpRequest,
      signal,
    );
    if (!allowed) {
      return firewallAuthError(403, {
        code: "FORBIDDEN",
        message: "MCP credential or confirmation is unavailable",
      });
    }
    return {
      status: 200 as const,
      body: { ...response.body, mcpAdmitted: true as const },
    };
  },
);

const prepareNonCustomFirewallSecrets$ = command(
  async function prepareNonCustomFirewallSecrets(
    { get },
    args: {
      readonly auth: FirewallAuth;
      readonly orgId: string;
      readonly body: FirewallAuthBody;
      readonly referenced: ReferencedAuthKeys;
    },
  ): Promise<
    | {
        readonly ok: true;
        readonly prepared: {
          readonly featureSwitchContext: FeatureSwitchContext;
          readonly secrets: Record<string, string>;
        };
      }
    | { readonly ok: false; readonly response: ResolveFirewallAuthResult }
  > {
    const db = get(db$);
    const { auth, orgId, body, referenced } = args;
    const featureSwitchContext = await readFirewallFeatureSwitchContext(
      db,
      orgId,
      auth.userId,
    );
    const secrets: Record<string, string> = {};
    const managedSecretName =
      MODEL_PROVIDER_TYPES[AUTO_RUN_PROVIDER].secretName;
    if (
      referenced.secrets.has(managedSecretName) &&
      body.matchedFirewall === undefined &&
      !Object.hasOwn(body.secretConnectorMap ?? {}, managedSecretName) &&
      !Object.hasOwn(body.secretConnectorMetadataMap ?? {}, managedSecretName)
    ) {
      // The host requests a name; only the authenticated Run selects the key.
      // Mapped account/connector names keep their own credential authority.
      const [key] = await db
        .select({ apiKey: builtInModelKeys.apiKey })
        .from(activeAgentRuns)
        .innerJoin(
          builtInModelKeys,
          eq(builtInModelKeys.id, activeAgentRuns.builtInModelKeyId),
        )
        .where(
          and(
            eq(activeAgentRuns.runId, auth.runId),
            eq(activeAgentRuns.orgId, auth.orgId),
            eq(activeAgentRuns.userId, auth.userId),
            eq(activeAgentRuns.modelProvider, "built-in"),
            eq(activeAgentRuns.modelRuntimeProvider, AUTO_RUN_PROVIDER),
            inArray(builtInModelKeys.vendor, [...AUTO_RUN_KEY_VENDORS]),
          ),
        )
        .limit(1);
      if (!key?.apiKey.trim()) {
        return { ok: false, response: connectorNotConfigured() };
      }
      secrets[managedSecretName] = key.apiKey;
    }
    if (isDataRouterSecretRequest(body, referenced)) {
      const url = env("OKOU_DATA_ROUTER_URL");
      const token = env("OKOU_DATA_TOKEN");
      if (!url || !token) {
        return { ok: false, response: connectorNotConfigured() };
      }
      secrets.OKOU_DATA_TOKEN = token;
    }
    return {
      ok: true,
      prepared: { featureSwitchContext, secrets },
    };
  },
);

function accessSourceKeysNeedingRefresh(args: {
  readonly accessSourceKeys: readonly string[];
  readonly sourceStateMap: ReadonlyMap<string, RefreshSourceState>;
  readonly forceRefresh: boolean;
}): readonly string[] {
  const nowSeconds = currentSecond();
  return args.accessSourceKeys.filter((accessSourceKey) => {
    if (args.forceRefresh) {
      return true;
    }
    const sourceState = args.sourceStateMap.get(accessSourceKey);
    return (
      !sourceState ||
      sourceState.needsReconnect ||
      sourceState.tokenExpiresAt === null ||
      sourceState.tokenExpiresAt <= nowSeconds + REFRESH_BUFFER_SECS
    );
  });
}

function buildEnvVarsByAccessSource(
  refreshable: Map<string, string>,
): Map<string, readonly string[]> {
  const envVarsByAccessSource = new Map<string, string[]>();
  for (const [envVar, accessSourceKey] of refreshable) {
    const envVars = envVarsByAccessSource.get(accessSourceKey) ?? [];
    envVars.push(envVar);
    envVarsByAccessSource.set(accessSourceKey, envVars);
  }
  return envVarsByAccessSource;
}

const refreshSelectedTokens$ = command(async function refreshSelectedTokens(
  { set },
  context: RefreshBatchContext,
  accessSourceKeys: readonly string[],
): Promise<readonly RefreshExecutionResult[]> {
  return await Promise.all(
    accessSourceKeys.map(
      async (accessSourceKey): Promise<RefreshExecutionResult> => {
        L.debug(
          `[${context.auth.runId}] Refreshing expired ${accessSourceKey} token`,
        );
        const refreshResult = await set(refreshAccessTokenForSource$, {
          accessSourceKey,
          orgId: context.orgId,
          userId: context.userId,
          connectorSecrets: context.secrets,
          accessEnvVars:
            context.envVarsByAccessSource.get(accessSourceKey) ?? [],
          forceRefresh: context.forceRefresh,
          connectorAccessBySlug: context.connectorAccessBySlug,
          featureSwitchContext: context.featureSwitchContext,
        });
        if (!refreshResult.ok) {
          if (refreshResult.sourceMissing) {
            return { accessSourceKey, status: "source-missing" };
          }
          return {
            accessSourceKey,
            status: "failed",
            ...(refreshResult.failureReason
              ? { failureReason: refreshResult.failureReason }
              : {}),
          };
        }
        Object.assign(context.secrets, refreshResult.secrets);
        return { accessSourceKey, status: refreshResult.status };
      },
    ),
  );
});

function clearAccessSourceEnvVars(
  context: RefreshBatchContext,
  accessSourceKey: string,
): void {
  for (const envVar of context.envVarsByAccessSource.get(accessSourceKey) ??
    []) {
    delete context.secrets[envVar];
  }
}

const syncSkippedTokens$ = command(async function syncSkippedTokens(
  { set },
  context: RefreshBatchContext,
  skippedAccessSourceKeys: readonly string[],
): Promise<readonly RefreshExecutionResult[]> {
  const results: RefreshExecutionResult[] = [];
  const currentTokens = await Promise.all(
    skippedAccessSourceKeys.map(async (accessSourceKey) => {
      const sourceState = context.connectorAccessBySlug.get(accessSourceKey);
      if (!sourceState) {
        return { accessSourceKey, sourceMissing: true as const };
      }
      if (sourceState.needsReconnect) {
        return {
          accessSourceKey,
          failureReason: "reconnect_required" as const,
        };
      }
      return {
        accessSourceKey,
        tokens: await set(getCurrentAccessSecrets$, {
          accessSourceKey,
          accessEnvVars:
            context.envVarsByAccessSource.get(accessSourceKey) ?? [],
          connectorAccessBySlug: context.connectorAccessBySlug,
          featureSwitchContext: context.featureSwitchContext,
        }),
      };
    }),
  );
  for (const entry of currentTokens) {
    if ("sourceMissing" in entry) {
      clearAccessSourceEnvVars(context, entry.accessSourceKey);
      results.push({
        accessSourceKey: entry.accessSourceKey,
        status: "source-missing",
      });
      continue;
    }
    if ("failureReason" in entry) {
      clearAccessSourceEnvVars(context, entry.accessSourceKey);
      results.push({
        accessSourceKey: entry.accessSourceKey,
        status: "failed",
        failureReason: entry.failureReason,
      });
      continue;
    }
    const missingEnvVars = Object.entries(entry.tokens).flatMap(
      ([envName, token]) => {
        return token ? [] : [envName];
      },
    );
    if (missingEnvVars.length > 0) {
      L.warn(
        `[${context.auth.runId}] No DB token for skipped access source ${entry.accessSourceKey}; marking access unresolved`,
        { missingEnvVars },
      );
      clearAccessSourceEnvVars(context, entry.accessSourceKey);
      continue;
    }
    Object.assign(context.secrets, entry.tokens);
  }
  return results;
});

function summarizeRefreshResults(
  refreshResults: readonly RefreshExecutionResult[],
  envVarsByAccessSource: Map<string, readonly string[]>,
): Pick<
  RefreshResult,
  | "failedConnectors"
  | "unavailableConnectors"
  | "refreshedConnectors"
  | "refreshedSecrets"
  | "failureReason"
> {
  const refreshedConnectors: string[] = [];
  const failedConnectors: string[] = [];
  const unavailableConnectors: string[] = [];
  const failureReasons = new Set<FirewallAuthFailureReason | undefined>();
  for (const result of refreshResults) {
    if (result.status === "refreshed") {
      refreshedConnectors.push(result.accessSourceKey);
    } else if (result.status === "failed") {
      failedConnectors.push(result.accessSourceKey);
      failureReasons.add(result.failureReason);
    } else if (result.status === "source-missing") {
      unavailableConnectors.push(result.accessSourceKey);
    }
  }
  const refreshedSecrets = refreshedConnectors
    .flatMap((accessSourceKey) => {
      return envVarsByAccessSource.get(accessSourceKey) ?? [];
    })
    .sort();
  const failureReason =
    failureReasons.size === 1 ? [...failureReasons][0] : undefined;

  return {
    refreshedConnectors,
    refreshedSecrets,
    failedConnectors,
    unavailableConnectors,
    ...(failureReason ? { failureReason } : {}),
  };
}

function earliestAccessSourceExpiry(
  accessSourceKeys: readonly string[],
  finalSourceStateMap: ReadonlyMap<string, RefreshSourceState>,
): number | null {
  let earliestExpiry: number | null = null;
  for (const accessSourceKey of accessSourceKeys) {
    const expiry = finalSourceStateMap.get(accessSourceKey)?.tokenExpiresAt;
    if (expiry !== undefined && expiry !== null) {
      earliestExpiry =
        earliestExpiry === null ? expiry : Math.min(earliestExpiry, expiry);
    }
  }
  return earliestExpiry;
}

function unusableRefreshLifetimeResults(
  accessSourceKeys: readonly string[],
  sourceStateMap: ReadonlyMap<string, RefreshSourceState>,
  refreshResults: readonly RefreshExecutionResult[],
): readonly RefreshExecutionResult[] {
  const results: RefreshExecutionResult[] = [];
  const nowSeconds = currentSecond();
  for (const accessSourceKey of accessSourceKeys) {
    const expiry = sourceStateMap.get(accessSourceKey)?.tokenExpiresAt;
    if (
      expiry !== undefined &&
      expiry !== null &&
      expiry <= nowSeconds + REFRESH_BUFFER_SECS &&
      !refreshResults.some((result) => {
        return (
          result.accessSourceKey === accessSourceKey &&
          (result.status === "failed" || result.status === "source-missing")
        );
      })
    ) {
      // Rotation is already persisted. Fail closed if this bounded refresh
      // still cannot provide a positive effective lifetime; do not loop.
      results.push({
        accessSourceKey,
        status: "failed",
        failureReason: "upstream_provider",
      });
    }
  }
  return results;
}

const refreshExpiredTokens$ = command(async function refreshExpiredTokens(
  { set },
  args: RefreshExpiredTokensArgs,
): Promise<RefreshResult> {
  const refreshable = buildRefreshableMap(
    args.secretConnectorMap,
    args.secretConnectorMetadataMap,
    args.connectorAccessBySlug,
    args.referencedKeys,
  );
  if (refreshable.size === 0) {
    return emptyRefreshResult;
  }

  const accessSourceKeys = [...new Set(refreshable.values())];
  const metadataByAccessSource = buildMetadataByAccessSource(
    refreshable,
    args.secretConnectorMetadataMap,
  );
  const toRefresh = accessSourceKeysNeedingRefresh({
    accessSourceKeys,
    sourceStateMap: args.connectorAccessBySlug,
    forceRefresh: args.forceRefresh,
  });
  const envVarsByAccessSource = buildEnvVarsByAccessSource(refreshable);

  const context: RefreshBatchContext = {
    connectorCatalogSnapshot: args.connectorCatalogSnapshot,
    auth: args.auth,
    orgId: args.orgId,
    userId: args.auth.userId,
    secrets: args.secrets,
    forceRefresh: args.forceRefresh,
    connectorAccessBySlug: args.connectorAccessBySlug,
    envVarsByAccessSource,
    featureSwitchContext: args.featureSwitchContext,
  };
  const selectedRefreshResults = await set(
    refreshSelectedTokens$,
    context,
    toRefresh,
  );
  const skippedAccessSourceKeys = accessSourceKeys.filter((accessSourceKey) => {
    return !toRefresh.includes(accessSourceKey);
  });
  const skippedConnectorAccessBySlug =
    skippedAccessSourceKeys.length === 0
      ? context.connectorAccessBySlug
      : await set(
          loadBuiltinConnectorAccessStates$,
          args.orgId,
          args.auth.userId,
          builtinConnectorAccountRequestsForMetadata({
            connectorSlugs: skippedAccessSourceKeys,
            metadataByAccessSource,
          }),
          args.connectorCatalogSnapshot,
        );
  const skippedResults = await set(
    syncSkippedTokens$,
    {
      ...context,
      connectorAccessBySlug: skippedConnectorAccessBySlug,
    },
    skippedAccessSourceKeys,
  );
  const refreshResults = [...selectedRefreshResults, ...skippedResults];

  const hasCurrentOrRefreshed = refreshResults.some((result) => {
    return result.status === "current" || result.status === "refreshed";
  });
  const finalSourceStateMap = new Map([
    ...args.connectorAccessBySlug,
    ...(hasCurrentOrRefreshed
      ? await set(
          loadBuiltinConnectorAccessStates$,
          args.orgId,
          args.auth.userId,
          builtinConnectorAccountRequestsForMetadata({
            connectorSlugs: accessSourceKeys,
            metadataByAccessSource,
          }),
          args.connectorCatalogSnapshot,
        )
      : skippedConnectorAccessBySlug),
  ]);

  const expiresAt = earliestAccessSourceExpiry(
    accessSourceKeys,
    finalSourceStateMap,
  );
  return {
    // Stop every Run's cache at the same boundary that triggers refresh.
    expiresAt: expiresAt === null ? null : expiresAt - REFRESH_BUFFER_SECS,
    ...summarizeRefreshResults(
      [
        ...refreshResults,
        ...unusableRefreshLifetimeResults(
          accessSourceKeys,
          finalSourceStateMap,
          refreshResults,
        ),
      ],
      envVarsByAccessSource,
    ),
  };
});

function collectReferencedKeys(
  authHeaders: Record<string, string>,
  authBase?: string,
  authQuery?: Record<string, string>,
  authAwsSigv4?: FirewallAwsSigv4AuthConfig,
): ReferencedAuthKeys {
  const secretKeys = new Set<string>();
  const varKeys = new Set<string>();
  const addKey = (namespace: string, key: string): void => {
    if (namespace === "secrets") {
      secretKeys.add(key);
    } else if (namespace === "vars") {
      varKeys.add(key);
    }
  };

  for (const template of Object.values(authHeaders)) {
    collectHeaderReferencedKeys(template, addKey);
  }

  if (authBase) {
    collectSimpleReferencedKeys(authBase, addKey);
  }

  if (authQuery) {
    for (const template of Object.values(authQuery)) {
      collectSimpleReferencedKeys(template, addKey);
    }
  }
  if (authAwsSigv4) {
    for (const template of Object.values(authAwsSigv4)) {
      if (template) {
        collectSimpleReferencedKeys(template, addKey);
      }
    }
  }

  return { secrets: secretKeys, vars: varKeys };
}

function collectHeaderReferencedKeys(
  template: string,
  addKey: (namespace: string, key: string) => void,
): void {
  const basicMatches = parseBasicAuthTemplates(template);
  collectSimpleReferencesOutsideBasicTemplates(template, basicMatches, addKey);

  for (const match of basicMatches) {
    if (match.first.namespace && match.first.key) {
      addKey(match.first.namespace, match.first.key);
    }
    if (match.second.namespace && match.second.key) {
      addKey(match.second.namespace, match.second.key);
    }
  }
}

function collectSimpleReferencesOutsideBasicTemplates(
  template: string,
  basicMatches: readonly BasicAuthTemplateMatch[],
  addKey: (namespace: string, key: string) => void,
): void {
  let basicMatchIndex = 0;
  for (const match of template.matchAll(TEMPLATE_RE)) {
    if (!match[1] || !match[2] || match.index === undefined) {
      continue;
    }
    while (
      basicMatchIndex < basicMatches.length &&
      basicMatches[basicMatchIndex]!.end <= match.index
    ) {
      basicMatchIndex += 1;
    }
    const basicMatch = basicMatches[basicMatchIndex];
    if (
      basicMatch &&
      match.index >= basicMatch.start &&
      match.index < basicMatch.end
    ) {
      continue;
    }
    addKey(match[1], match[2]);
  }
}

function collectSimpleReferencedKeys(
  template: string,
  addKey: (namespace: string, key: string) => void,
): void {
  for (const match of template.matchAll(TEMPLATE_RE)) {
    if (match[1] && match[2]) {
      addKey(match[1], match[2]);
    }
  }
}

function resolveBasicArg(context: BasicArgContext): string {
  if (context.literal !== undefined) {
    return context.literal;
  }
  if (!context.namespace || !context.key) {
    return "";
  }
  if (context.namespace === "secrets") {
    context.resolvedKeys.add(context.key);
    return getOwnValue(context.secrets, context.key) ?? "";
  }
  return getOwnValue(context.vars, context.key) ?? "";
}

function getOwnValue(
  values: Record<string, string>,
  key: string,
): string | undefined {
  return Object.hasOwn(values, key) ? values[key] : undefined;
}

interface ResolveTemplatesArgs {
  readonly authHeaders: Record<string, string>;
  readonly secrets: Record<string, string>;
  readonly vars: Record<string, string>;
  readonly authBase?: string;
  readonly authQuery?: Record<string, string>;
  readonly authAwsSigv4?: FirewallAwsSigv4AuthConfig;
}

export function resolveTemplates(args: ResolveTemplatesArgs): {
  readonly headers: Record<string, string>;
  readonly resolvedSecrets: readonly string[];
  readonly base?: string;
  readonly query?: Record<string, string>;
  readonly awsSigv4?: FirewallAwsSigv4AuthConfig;
} {
  const resolvedKeys = new Set<string>();

  const resolveSimple = (template: string): string => {
    return template.replace(
      TEMPLATE_RE,
      (_match, namespace: string, key: string) => {
        if (namespace === "secrets") {
          resolvedKeys.add(key);
          return getOwnValue(args.secrets, key) ?? "";
        }
        return getOwnValue(args.vars, key) ?? "";
      },
    );
  };

  const headers: Record<string, string> = {};
  for (const [name, template] of Object.entries(args.authHeaders)) {
    let resolved = replaceBasicAuthTemplates(template, (match) => {
      const user = resolveBasicArg({
        ...match.first,
        secrets: args.secrets,
        vars: args.vars,
        resolvedKeys,
      });
      const pass = resolveBasicArg({
        ...match.second,
        secrets: args.secrets,
        vars: args.vars,
        resolvedKeys,
      });
      return `Basic ${Buffer.from(`${user}:${pass}`).toString("base64")}`;
    });
    resolved = resolveSimple(resolved);
    headers[name] = resolved;
  }

  const base = args.authBase ? resolveSimple(args.authBase) : undefined;
  const query = args.authQuery
    ? Object.fromEntries(
        Object.entries(args.authQuery).map(([key, value]) => {
          return [key, resolveSimple(value)];
        }),
      )
    : undefined;
  const awsSigv4 = args.authAwsSigv4
    ? ({
        accessKeyId: resolveSimple(args.authAwsSigv4.accessKeyId),
        secretAccessKey: resolveSimple(args.authAwsSigv4.secretAccessKey),
        ...(args.authAwsSigv4.sessionToken
          ? { sessionToken: resolveSimple(args.authAwsSigv4.sessionToken) }
          : {}),
      } satisfies FirewallAwsSigv4AuthConfig)
    : undefined;

  return {
    headers,
    resolvedSecrets: [...resolvedKeys].sort(),
    base,
    query,
    awsSigv4,
  };
}

function hasEmptyAwsSigv4Credential(
  credentials: FirewallAwsSigv4AuthConfig | undefined,
): boolean {
  return (
    credentials !== undefined &&
    (credentials.accessKeyId === "" ||
      credentials.secretAccessKey === "" ||
      credentials.sessionToken === "")
  );
}

type CurrentCustomConnectorSecretsResolution =
  | {
      readonly kind: "available";
      readonly secrets: Record<string, string>;
      readonly expiresAt: number | null;
      readonly refreshedConnectors: readonly string[];
      readonly refreshedSecrets: readonly string[];
    }
  | { readonly kind: "unavailable" }
  | { readonly kind: "reconnect-required" }
  | { readonly kind: "refresh-failed" };

function isCurrentCustomConnectorOAuthAccessTokenRef(
  ref: CurrentCustomConnectorAuthRef,
): boolean {
  return (
    ref.kind === "secret" &&
    ref.encryptedValue === null &&
    ref.key === CUSTOM_CONNECTOR_OAUTH_ACCESS_TOKEN_RUNTIME_KEY
  );
}

const prepareCurrentCustomConnectorFirewallAuth$ = command(
  async (
    { get, set },
    args: {
      readonly auth: FirewallAuth;
      readonly body: FirewallAuthBody;
      readonly orgId: string;
      readonly referenced: ReferencedAuthKeys;
      readonly customConnectorId: string;
      readonly sourceId: string;
      readonly routingVariables: Record<string, string>;
    },
  ): Promise<FirewallAuthPreparation<PreparedCustomFirewallAuth>> => {
    const db = get(db$);
    // The trusted host already matched this request against its effective
    // firewall. Runtime sync owns firewall changes; auth resolves only the
    // referenced values from the connector's current credential storage. Every
    // referenced value must resolve even when its connector field is optional.
    const authRefsResolution = await set(readCurrentCustomConnectorAuthRefs$, {
      orgId: args.orgId,
      userId: args.auth.userId,
      customConnectorId: args.customConnectorId,
      sourceId: args.sourceId,
    });
    if (authRefsResolution.kind === "unavailable") {
      return { ok: false, response: connectorNotConfigured() };
    }
    const authRefs = authRefsResolution.authRefs;
    const refsByAlias = new Map(
      authRefs.map((ref) => {
        return [ref.secretName, ref] as const;
      }),
    );
    if (
      [...args.referenced.secrets].some((alias) => {
        return !refsByAlias.has(alias);
      })
    ) {
      return { ok: false, response: connectorNotConfigured() };
    }
    if (!authRefsResolution.runtimeAvailable) {
      return {
        ok: false,
        response: connectorReconnectRequired([args.customConnectorId]),
      };
    }
    if (hasMissingResolvedSecrets(args.body.vars ?? {}, args.referenced.vars)) {
      return { ok: false, response: connectorNotConfigured() };
    }

    const featureSwitchContext = await readFirewallFeatureSwitchContext(
      db,
      args.auth.orgId,
      args.auth.userId,
    );
    const currentSecrets: Record<string, string> = {};
    for (const alias of args.referenced.secrets) {
      const ref = refsByAlias.get(alias);
      if (!ref) {
        return { ok: false, response: connectorNotConfigured() };
      }
      if (ref.kind === "variable") {
        if (ref.value !== null) {
          currentSecrets[alias] = ref.value;
        }
        continue;
      }
      if (isCurrentCustomConnectorOAuthAccessTokenRef(ref)) {
        continue;
      }
      if (ref.encryptedValue) {
        currentSecrets[alias] = await decryptStoredSecretValue(
          ref.encryptedValue,
          featureSwitchContext,
        );
      }
    }
    const hasMissingNonRefreshableSecret = [...args.referenced.secrets].some(
      (alias) => {
        const ref = refsByAlias.get(alias);
        return (
          ref !== undefined &&
          !isCurrentCustomConnectorOAuthAccessTokenRef(ref) &&
          !Object.hasOwn(currentSecrets, alias)
        );
      },
    );
    if (hasMissingNonRefreshableSecret) {
      return { ok: false, response: connectorNotConfigured() };
    }
    return {
      ok: true,
      prepared: {
        kind: "custom",
        authRefs,
        currentSecrets,
        featureSwitchContext,
        customConnectorId: args.customConnectorId,
        routingVariables: args.routingVariables,
      },
    };
  },
);

const resolveCurrentCustomConnectorSecrets$ = command(
  async (
    { get, set },
    args: {
      readonly auth: FirewallAuth;
      readonly prepared: PreparedCustomFirewallAuth;
      readonly forceRefresh: boolean;
      readonly referencedSecretKeys: ReadonlySet<string>;
    },
  ): Promise<CurrentCustomConnectorSecretsResolution> => {
    const refsByAlias = new Map(
      args.prepared.authRefs.map((ref) => {
        return [ref.secretName, ref] as const;
      }),
    );
    const currentSecrets = { ...args.prepared.currentSecrets };
    let expiresAt: number | null = null;
    const refreshedConnectors: string[] = [];
    const refreshedSecrets: string[] = [];
    for (const alias of args.referencedSecretKeys) {
      const ref = refsByAlias.get(alias);
      if (!ref) {
        return { kind: "unavailable" };
      }
      if (!isCurrentCustomConnectorOAuthAccessTokenRef(ref)) {
        continue;
      }
      const accessToken = await settle(
        set(
          resolveCurrentCustomConnectorOAuth2AccessToken$,
          {
            orgId: args.auth.orgId,
            userId: args.auth.userId,
            customConnectorId: args.prepared.customConnectorId,
            memberConnectorId: ref.memberConnectorId,
            featureContext: args.prepared.featureSwitchContext,
            forceRefresh: args.forceRefresh,
          },
          get(rootSignal$),
        ),
      );
      if (!accessToken.ok) {
        if (
          accessToken.error instanceof CustomConnectorOAuth2TokenRefreshError
        ) {
          return { kind: "refresh-failed" };
        }
        throw accessToken.error;
      }
      if (accessToken.value.kind === "unavailable") {
        return { kind: "unavailable" };
      }
      if (accessToken.value.kind === "reconnect-required") {
        return { kind: "reconnect-required" };
      }
      const encryptedValue = accessToken.value.encryptedAccessToken;
      expiresAt = accessToken.value.tokenExpiresAt
        ? Math.floor(accessToken.value.tokenExpiresAt.getTime() / 1000)
        : null;
      if (accessToken.value.status === "refreshed") {
        refreshedConnectors.push(args.prepared.customConnectorId);
        refreshedSecrets.push(alias);
      }
      currentSecrets[alias] = await decryptStoredSecretValue(
        encryptedValue,
        args.prepared.featureSwitchContext,
      );
    }
    return {
      kind: "available",
      secrets: currentSecrets,
      expiresAt,
      refreshedConnectors,
      refreshedSecrets,
    };
  },
);

function applyCustomConnectorRoutingVariables(args: {
  readonly currentSecrets: Record<string, string>;
  readonly authRefs: readonly CurrentCustomConnectorAuthRef[];
  readonly routingVariables: Record<string, string>;
}): Record<string, string> {
  const secrets = { ...args.currentSecrets };
  for (const ref of args.authRefs) {
    const pinnedValue = args.routingVariables[ref.key];
    if (
      ref.kind !== "variable" ||
      !Object.hasOwn(secrets, ref.secretName) ||
      pinnedValue === undefined
    ) {
      continue;
    }
    secrets[ref.secretName] = pinnedValue;
  }
  return secrets;
}

function requestedAutomaticMcpCatalogAuth(args: {
  readonly snapshot: ConnectorRuntimeAuthSelection;
  readonly body: FirewallAuthBody;
}): "none" | "oauth" | "mismatch" | null {
  const connectorSlug = args.body.matchedFirewall?.connectorSlug;
  const matchedBase = args.body.matchedFirewall?.base;
  if (connectorSlug === undefined || matchedBase === undefined) {
    return null;
  }
  if (!matchesBuiltinMcpService(args.snapshot, args.body)) {
    return null;
  }
  const currentCatalogApi = args.snapshot.serverFirewalls
    .getRuntimeFirewall(connectorSlug)
    ?.apis.find((api) => {
      return api.base === matchedBase;
    });
  const catalogAuth = automaticMcpRuntimeFirewallAuthKind(
    currentCatalogApi?.auth,
  );
  if (catalogAuth === null) {
    return null;
  }
  const requestedAuth = {
    ...(Object.keys(args.body.authHeaders).length === 0
      ? {}
      : { headers: args.body.authHeaders }),
    ...(args.body.authBase === undefined ? {} : { base: args.body.authBase }),
    ...(args.body.authQuery === undefined
      ? {}
      : { query: args.body.authQuery }),
    ...(args.body.authAwsSigv4 === undefined
      ? {}
      : { awsSigv4: args.body.authAwsSigv4 }),
  };
  return isDeepStrictEqual(requestedAuth, currentCatalogApi?.auth)
    ? catalogAuth
    : "mismatch";
}

const readFirewallConnectorCatalog$ = command(
  async ({ get }, body: FirewallAuthBody) => {
    const db = get(db$);

    const firewallSlug = body.matchedFirewall?.connectorSlug;
    const catalogPlan = connectorRuntimeAuthSelectionReadPlan({
      connectorSlugs: Object.values(body.secretConnectorMap ?? {}),
      firewallConnectorSlugs: firewallSlug === undefined ? [] : [firewallSlug],
    });
    return connectorRuntimeAuthSelectionFromRows(
      await db
        .select(catalogPlan.columns)
        .from(connectorCatalog)
        .leftJoin(connectorCatalogEntries, catalogPlan.join)
        .where(currentCatalogSchema),
      catalogPlan.requestedConnectorSlugs,
      catalogPlan.firewallConnectorSlugs,
    );
  },
);

async function rejectsFirewallSources(
  admitted: boolean,
  db: ReadonlyDb,
  args: {
    readonly body: FirewallAuthBody;
    readonly auth: FirewallAuth;
    readonly orgId: string;
  },
  sources: readonly string[],
) {
  if (!admitted) {
    return true;
  }
  const standalone = sources.find((slug) => {
    return workspaceMcpService(slug) !== undefined;
  });
  if (standalone) {
    // A stale Run must lose access on rollback, even with a prior tool grant.
    return (
      sources.some((slug) => {
        return slug !== standalone;
      }) ||
      args.body.matchedFirewall?.connectorSlug !== standalone ||
      workspaceMcpService(standalone)?.endpoint !==
        args.body.mcpRequest?.endpoint ||
      !workspaceMcpOnly(
        await readFirewallFeatureSwitchContext(
          db,
          args.orgId,
          args.auth.userId,
        ),
        standalone,
      )
    );
  }
  const legacyGmail = sources.some((slug) => {
    return (
      isGmailConnector(slug) &&
      (slug !== args.body.matchedFirewall?.connectorSlug ||
        !permitsGmailEndpoint(args.body.mcpRequest?.endpoint))
    );
  });
  if (!legacyGmail && !sources.some(isLegacyWorkspaceConnector)) {
    return false;
  }
  const context = await readFirewallFeatureSwitchContext(
    db,
    args.orgId,
    args.auth.userId,
  );
  return (
    (legacyGmail && workspaceMcpOnly(context)) ||
    sources.some((slug) => {
      return (
        isLegacyWorkspaceConnector(slug) && workspaceMcpOnly(context, slug)
      );
    })
  );
}

/**
 * Every slug this request can resolve is the matched firewall or an access
 * source named by the secret map; only the matched slug needs firewall rules.
 */
const prepareNonCustomFirewallAuth$ = command(
  async function prepareNonCustomFirewallAuth(
    { get, set },
    args: {
      readonly auth: FirewallAuth;
      readonly body: FirewallAuthBody;
      readonly orgId: string;
      readonly referenced: ReferencedAuthKeys;
    },
  ): Promise<
    FirewallAuthPreparation<
      | PreparedNonCustomFirewallAuth
      | PreparedBuiltinConnectorAutomaticFirewallAuth
    >
  > {
    const db = get(db$);
    const connectorSlug = args.body.matchedFirewall?.connectorSlug;
    const { body } = args;
    const connectorCatalogSnapshot = await set(
      readFirewallConnectorCatalog$,
      body,
    );
    const sources = firewallAuthReferencedConnectorSlugs({
      body,
      referencedSecretKeys: args.referenced.secrets,
    });
    const admitted = sources.every((slug) => {
      const match = connectorSlug === slug ? body.matchedFirewall : undefined;
      // The MCP account and any saved answer are checked at final admission.
      if (match && body.mcpRequest) {
        return true;
      }
      return runnerCredentialsAllowed(connectorCatalogSnapshot, slug, match);
    });
    if (await rejectsFirewallSources(admitted, db, args, sources)) {
      return { ok: false, response: connectorNotConfigured() };
    }
    const requestedAutomaticMcpAuth = requestedAutomaticMcpCatalogAuth({
      snapshot: connectorCatalogSnapshot,
      body: args.body,
    });
    // Account deletion or reconnect must end cached MCP credential authorization,
    // including static credentials whose provider token has no expiry. Start
    // the lease before reading the account so slow resolution cannot extend it.
    const builtinMcpExpiresAt =
      connectorSlug !== undefined &&
      matchesBuiltinMcpService(connectorCatalogSnapshot, args.body)
        ? currentSecond() + BUILTIN_MCP_AUTH_LEASE_SECONDS
        : null;
    if (
      connectorSlug !== undefined &&
      builtinMcpExpiresAt !== null &&
      requestedAutomaticMcpAuth !== null
    ) {
      const sourceId = args.body.matchedFirewall?.sourceId;
      if (sourceId === undefined) {
        return { ok: false, response: connectorNotConfigured() };
      }
      const [account] = await db
        .select({
          id: connectors.id,
          authMethod: connectors.authMethod,
        })
        .from(connectors)
        .where(
          and(
            eq(connectors.id, sourceId),
            eq(connectors.connectorSlug, connectorSlug),
            eq(connectors.orgId, args.orgId),
            eq(connectors.userId, args.auth.userId),
          ),
        )
        .limit(1);
      if (
        account &&
        connectorCatalogSnapshot.connectors
          .get(connectorSlug)
          ?.methods.get(account.authMethod)?.method.grant.kind === "automatic"
      ) {
        if (requestedAutomaticMcpAuth === "mismatch") {
          return { ok: false, response: connectorNotConfigured() };
        }
        return {
          ok: true,
          prepared: {
            kind: "connector-automatic",
            catalogAuth: requestedAutomaticMcpAuth,
            connectorSlug,
            connectorId: account.id,
            authMethodId: account.authMethod,
            expiresAt: builtinMcpExpiresAt,
          },
        };
      }
    }
    const secretPreparation = await set(prepareNonCustomFirewallSecrets$, args);
    if (!secretPreparation.ok) {
      return secretPreparation;
    }
    const { featureSwitchContext, secrets } = secretPreparation.prepared;
    const prepared = await set(prepareFirewallAuthResolutionContext$, {
      connectorCatalogSnapshot,
      auth: args.auth,
      body: args.body,
      orgId: args.orgId,
      featureSwitchContext,
      secrets,
      referenced: args.referenced,
    });
    if (!prepared.ok) {
      return { ok: false, response: prepared.response };
    }
    return {
      ok: true,
      prepared: {
        kind: "non-custom",
        builtinMcpExpiresAt:
          connectorSlug !== undefined &&
          prepared.context.connectorAccessBySlug.get(connectorSlug)
            ?.runtimeMethod.method.grant.kind !== "none"
            ? builtinMcpExpiresAt
            : null,
        subscriptionExpiresAt: prepared.subscriptionExpiresAt,
        deferredCodexGroups: prepared.deferredCodexGroups,
        connectorCatalogSnapshot,
        featureSwitchContext,
        secrets,
        context: prepared.context,
      },
    };
  },
);

const resolveCustomFirewallAuthMaterial$ = command(
  async (
    { set },
    args: {
      readonly auth: FirewallAuth;
      readonly body: FirewallAuthBody;
      readonly referenced: ReferencedAuthKeys;
      readonly prepared: PreparedCustomFirewallAuth;
    },
  ): Promise<FirewallAuthMaterialResolution> => {
    const currentSecrets = await set(resolveCurrentCustomConnectorSecrets$, {
      auth: args.auth,
      prepared: args.prepared,
      forceRefresh: args.body.forceRefresh === true,
      referencedSecretKeys: args.referenced.secrets,
    });
    if (currentSecrets.kind === "unavailable") {
      return { ok: false, response: connectorNotConfigured() };
    }
    if (currentSecrets.kind === "refresh-failed") {
      return {
        ok: false,
        response: tokenRefreshFailed(
          [args.prepared.customConnectorId],
          "upstream_provider",
        ),
      };
    }
    if (currentSecrets.kind === "reconnect-required") {
      return {
        ok: false,
        response: connectorReconnectRequired([args.prepared.customConnectorId]),
      };
    }
    const effectiveSecrets = applyCustomConnectorRoutingVariables({
      currentSecrets: currentSecrets.secrets,
      authRefs: args.prepared.authRefs,
      routingVariables: args.prepared.routingVariables,
    });
    return {
      ok: true,
      material: {
        secrets: effectiveSecrets,
        vars: args.body.vars ?? {},
        expiresAt: currentSecrets.expiresAt,
        refreshedConnectors: currentSecrets.refreshedConnectors,
        refreshedSecrets: currentSecrets.refreshedSecrets,
        missingSecretFailure: { kind: "connector-not-configured" },
      },
    };
  },
);

const readMatchedFirewallVariables$ = command(
  async (
    { get },
    variableBody: FirewallAuthBody,
    variableContext: FirewallAuthResolutionContext,
  ): Promise<Record<string, string> | undefined> => {
    const variableDb = get(db$);

    const matchedFirewall = variableBody.matchedFirewall;
    if (matchedFirewall?.connectorSlug === undefined) {
      return variableBody.vars ?? {};
    }
    const connectorSlug = matchedFirewall.connectorSlug;
    const connectorAccess =
      variableContext.connectorAccessBySlug.get(connectorSlug);
    if (connectorAccess === undefined) {
      return undefined;
    }
    const { referencedBindings, storageNames } = matchedVariableReadPlan(
      connectorAccess.runtimeMetadata,
      variableContext.referenced.vars,
    );
    const rows =
      storageNames.length === 0
        ? []
        : await variableDb
            .select({
              name: variablesTable.name,
              value: variablesTable.value,
            })
            .from(variablesTable)
            .where(
              builtinConnectorCredentialVariableReadCondition({
                groups: [
                  {
                    access: connectorAccess.access,
                    names: storageNames,
                  },
                ],
              }),
            );
    return matchedVariablesFromRows(
      rows,
      variableBody,
      matchedFirewall,
      referencedBindings,
    );
  },
);

const resolveDeferredCodexFirewallGroups$ = command(
  async function resolveDeferredCodexFirewallGroups(
    { set },
    args: {
      readonly auth: FirewallAuth;
      readonly prepared: PreparedNonCustomFirewallAuth;
    },
    signal: AbortSignal,
  ): Promise<{
    readonly expiresAt: number | null;
    readonly refreshedConnectors: readonly string[];
    readonly refreshedSecrets: readonly string[];
    readonly failedConnectors: readonly string[];
    readonly reconnectRequiredConnectors: readonly string[];
    readonly unavailableConnectors: readonly string[];
  }> {
    const accessSecretName = getChatgptSecretName();
    let expiresAt: number | null = null;
    const refreshedConnectors: string[] = [];
    const refreshedSecrets: string[] = [];
    const failedConnectors: string[] = [];
    const reconnectRequiredConnectors: string[] = [];
    const unavailableConnectors: string[] = [];

    for (const group of args.prepared.deferredCodexGroups) {
      signal.throwIfAborted();
      const result = await set(
        refreshCodexAccountOnDemand$,
        {
          orgId: args.auth.orgId,
          userId: group.userId,
          accountId: group.sourceId,
          runId: args.auth.runId,
          featureSwitchContext: args.prepared.featureSwitchContext,
          requestedSecretNames: group.outputs.map((output) => {
            return output.name;
          }),
        },
        signal,
      );
      if (result.kind === "unavailable") {
        unavailableConnectors.push(group.providerKey);
        break;
      }
      if (result.kind === "reconnect-required") {
        reconnectRequiredConnectors.push(group.providerKey);
        continue;
      }
      if (result.kind === "refresh-failed") {
        failedConnectors.push(group.providerKey);
        continue;
      }
      expiresAt = mergeExpiresAt(
        expiresAt,
        result.tokenExpiresAt
          ? Math.floor(result.tokenExpiresAt.getTime() / 1000)
          : undefined,
      );
      for (const output of group.outputs) {
        const value = result.values.get(output.name);
        if (value?.trim()) {
          args.prepared.secrets[output.key] = value;
        } else {
          delete args.prepared.secrets[output.key];
        }
      }
      if (result.refreshed) {
        refreshedConnectors.push(group.providerKey);
        refreshedSecrets.push(
          ...group.outputs
            .filter((output) => {
              return output.name === accessSecretName;
            })
            .map((output) => {
              return output.key;
            }),
        );
      }
    }

    return {
      expiresAt,
      refreshedConnectors,
      refreshedSecrets,
      failedConnectors,
      reconnectRequiredConnectors,
      unavailableConnectors,
    };
  },
);

const resolveNonCustomFirewallAuthMaterial$ = command(
  async function resolveNonCustomFirewallAuthMaterial(
    { set },
    args: {
      readonly auth: FirewallAuth;
      readonly body: FirewallAuthBody;
      readonly prepared: PreparedNonCustomFirewallAuth;
    },
    signal: AbortSignal,
  ): Promise<FirewallAuthMaterialResolution> {
    const { connectorAccessBySlug, referenced } = args.prepared.context;
    let expiresAt = mergeExpiresAt(
      args.prepared.builtinMcpExpiresAt,
      args.prepared.subscriptionExpiresAt ?? undefined,
    );
    const refreshedConnectors: string[] = [];
    const refreshedSecrets: string[] = [];
    const failedConnectors: string[] = [];
    const reconnectRequiredConnectors: string[] = [];
    const unavailableConnectors: string[] = [];
    let failureReason: FirewallAuthFailureReason | undefined;

    if (args.body.secretConnectorMap) {
      const result = await set(refreshExpiredTokens$, {
        connectorCatalogSnapshot: args.prepared.connectorCatalogSnapshot,
        auth: args.auth,
        secrets: args.prepared.secrets,
        secretConnectorMap: args.body.secretConnectorMap,
        secretConnectorMetadataMap: args.body.secretConnectorMetadataMap,
        referencedKeys: referenced.secrets,
        connectorAccessBySlug,
        orgId: args.auth.orgId,
        featureSwitchContext: args.prepared.featureSwitchContext,
        forceRefresh: args.body.forceRefresh ?? false,
      });
      signal.throwIfAborted();
      expiresAt = mergeExpiresAt(expiresAt, result.expiresAt ?? undefined);
      refreshedConnectors.push(...result.refreshedConnectors);
      refreshedSecrets.push(...result.refreshedSecrets);
      failedConnectors.push(...result.failedConnectors);
      unavailableConnectors.push(...result.unavailableConnectors);
      failureReason = result.failureReason;
    }

    if (
      unavailableConnectors.length === 0 &&
      failedConnectors.length === 0 &&
      args.prepared.deferredCodexGroups.length > 0
    ) {
      const codexResult = await set(
        resolveDeferredCodexFirewallGroups$,
        { auth: args.auth, prepared: args.prepared },
        signal,
      );
      expiresAt = mergeExpiresAt(expiresAt, codexResult.expiresAt ?? undefined);
      refreshedConnectors.push(...codexResult.refreshedConnectors);
      refreshedSecrets.push(...codexResult.refreshedSecrets);
      reconnectRequiredConnectors.push(
        ...codexResult.reconnectRequiredConnectors,
      );
      unavailableConnectors.push(...codexResult.unavailableConnectors);
      if (codexResult.failedConnectors.length > 0) {
        failedConnectors.push(...codexResult.failedConnectors);
        failureReason ??= "upstream_provider";
      }
    }

    if (unavailableConnectors.length > 0) {
      return { ok: false, response: connectorNotConfigured() };
    }
    if (reconnectRequiredConnectors.length > 0) {
      return {
        ok: false,
        response: connectorReconnectRequired(
          [...new Set(reconnectRequiredConnectors)].sort(),
        ),
      };
    }
    if (failedConnectors.length > 0) {
      return {
        ok: false,
        response: tokenRefreshFailed(failedConnectors, failureReason),
      };
    }
    const missingSecretsResponse = missingResolvedSecretsResponse({
      secrets: args.prepared.secrets,
      referencedKeys: referenced.secrets,
      failure: {
        kind: "token-access-resolution",
        secretConnectorMap: args.body.secretConnectorMap,
      },
    });
    if (missingSecretsResponse) {
      return { ok: false, response: missingSecretsResponse };
    }
    const vars = await set(
      readMatchedFirewallVariables$,
      args.body,
      args.prepared.context,
    );
    signal.throwIfAborted();
    if (vars === undefined) {
      return { ok: false, response: connectorNotConfigured() };
    }
    return {
      ok: true,
      material: {
        secrets: args.prepared.secrets,
        vars,
        expiresAt,
        refreshedConnectors,
        refreshedSecrets,
        missingSecretFailure: {
          kind: "token-access-resolution",
          secretConnectorMap: args.body.secretConnectorMap,
        },
      },
    };
  },
);

const resolveRunSubscriptionFirewallAuthMaterial$ = command(
  async (
    { set },
    auth: FirewallAuth,
    body: FirewallAuthBody,
    prepared: PreparedRunSubscriptionFirewallAuth,
    signal: AbortSignal,
  ): Promise<FirewallAuthMaterialResolution> => {
    const { provider } = prepared;
    const secret = RUN_ACCESS_SECRETS[provider];
    const grant = await settle(
      set(
        resolveRunAccessToken$,
        {
          type: provider,
          orgId: auth.orgId,
          userId: auth.userId,
          accountId: prepared.accountId,
          runId: auth.runId,
          forceRefresh: body.forceRefresh === true,
          featureSwitchContext: prepared.featureSwitchContext,
        },
        signal,
      ),
      signal,
    );
    signal.throwIfAborted();
    if (!grant.ok) {
      if (grant.error instanceof RunAccountUnavailable) {
        return {
          ok: false,
          response:
            grant.error.reason === "reconnect_required"
              ? connectorReconnectRequired([provider])
              : connectorNotConfigured(),
        };
      }
      if (grant.error instanceof RunTokenRefreshError) {
        return {
          ok: false,
          response: tokenRefreshFailed([provider], "upstream_provider"),
        };
      }
      throw grant.error;
    }
    return {
      ok: true,
      material: {
        secrets: { [secret]: grant.value.accessToken },
        vars: {},
        expiresAt: grant.value.refreshAt,
        refreshedConnectors: grant.value.refreshed ? [provider] : [],
        refreshedSecrets: grant.value.refreshed ? [secret] : [],
        missingSecretFailure: { kind: "connector-not-configured" },
      },
    };
  },
);

const resolveFirewallAuthMaterial$ = command(
  async (
    { get, set },
    args: {
      readonly auth: FirewallAuth;
      readonly body: FirewallAuthBody;
      readonly referenced: ReferencedAuthKeys;
      readonly prepared: PreparedFirewallAuth;
    },
    signal: AbortSignal,
  ): Promise<FirewallAuthMaterialResolution> => {
    if (args.prepared.kind === "connector-automatic") {
      if (args.prepared.catalogAuth === "none") {
        return {
          ok: true,
          material: {
            secrets: {},
            vars: {},
            expiresAt: null,
            refreshedConnectors: [],
            refreshedSecrets: [],
            missingSecretFailure: { kind: "connector-not-configured" },
          },
        };
      }
      const refreshSignal = get(rootSignal$);
      const resolved = await settleIncludingAbort(
        set(
          resolveBuiltinConnectorAutomaticMcpCredential,
          {
            orgId: args.auth.orgId,
            userId: args.auth.userId,
            connectorId: args.prepared.connectorId,
            connectorSlug: args.prepared.connectorSlug,
            authMethodId: args.prepared.authMethodId,
            forceRefresh: args.body.forceRefresh,
          },
          refreshSignal,
        ),
      );
      signal.throwIfAborted();
      if (!resolved.ok) {
        if (isProviderTimeoutError(resolved.error)) {
          return {
            ok: false,
            response: tokenRefreshFailed(
              [args.prepared.connectorSlug],
              "upstream_provider",
            ),
          };
        }
        throw resolved.error;
      }
      const credential = resolved.value;
      if (credential.kind === "unavailable") {
        return {
          ok: false,
          response:
            credential.reason === "temporary"
              ? tokenRefreshFailed(
                  [args.prepared.connectorSlug],
                  "upstream_provider",
                )
              : credential.reason === "reconnect"
                ? connectorReconnectRequired([args.prepared.connectorSlug])
                : connectorNotConfigured(),
        };
      }
      return {
        ok: true,
        material: {
          secrets:
            credential.kind === "oauth"
              ? {
                  [AUTOMATIC_MCP_RUNTIME_ACCESS_TOKEN_SECRET_NAME]:
                    credential.accessToken,
                }
              : {},
          vars: {},
          expiresAt:
            credential.kind === "oauth"
              ? mergeExpiresAt(
                  args.prepared.expiresAt,
                  credential.tokenExpiresAt === null
                    ? undefined
                    : Math.floor(credential.tokenExpiresAt.getTime() / 1000),
                )
              : null,
          refreshedConnectors: [],
          refreshedSecrets: [],
          missingSecretFailure: { kind: "connector-not-configured" },
        },
      };
    }
    if (args.prepared.kind === "run-subscription") {
      return await set(
        resolveRunSubscriptionFirewallAuthMaterial$,
        args.auth,
        args.body,
        args.prepared,
        signal,
      );
    }
    if (args.prepared.kind === "custom") {
      const resolution = await set(resolveCustomFirewallAuthMaterial$, {
        ...args,
        prepared: args.prepared,
      });
      signal.throwIfAborted();
      return resolution;
    }
    const resolution = await set(
      resolveNonCustomFirewallAuthMaterial$,
      {
        auth: args.auth,
        body: args.prepared.context.body,
        prepared: args.prepared,
      },
      signal,
    );
    signal.throwIfAborted();
    return resolution;
  },
);

function missingResolvedFirewallAuthResponse(args: {
  readonly material: ResolvedFirewallAuthMaterial;
  readonly referenced: ReferencedAuthKeys;
}): ResolveFirewallAuthResult | undefined {
  const missingSecretsResponse = missingResolvedSecretsResponse({
    secrets: args.material.secrets,
    referencedKeys: args.referenced.secrets,
    failure: args.material.missingSecretFailure,
  });
  if (missingSecretsResponse) {
    return missingSecretsResponse;
  }
  return hasMissingResolvedSecrets(args.material.vars, args.referenced.vars)
    ? connectorNotConfigured()
    : undefined;
}

function finalizeFirewallAuth(args: {
  readonly body: FirewallAuthBody;
  readonly referenced: ReferencedAuthKeys;
  readonly material: ResolvedFirewallAuthMaterial;
  readonly billableExpiresAt: number | undefined;
}): ResolveFirewallAuthResult {
  const missingResponse = missingResolvedFirewallAuthResponse(args);
  if (missingResponse) {
    return missingResponse;
  }
  const resolved = resolveTemplates({
    authHeaders: args.body.authHeaders,
    secrets: args.material.secrets,
    vars: args.material.vars,
    authBase: args.body.authBase,
    authQuery: args.body.authQuery,
    authAwsSigv4: args.body.authAwsSigv4,
  });
  if (hasEmptyAwsSigv4Credential(resolved.awsSigv4)) {
    return connectorNotConfigured();
  }
  return {
    status: 200,
    body: {
      headers: resolved.headers,
      base: resolved.base,
      query: resolved.query,
      awsSigv4: resolved.awsSigv4,
      expiresAt: mergeExpiresAt(
        args.material.expiresAt,
        args.billableExpiresAt,
      ),
      resolvedSecrets: resolved.resolvedSecrets,
      refreshedConnectors: args.material.refreshedConnectors,
      refreshedSecrets: args.material.refreshedSecrets,
    },
  };
}

function matchedConnectorSourceConflicts(args: {
  readonly body: FirewallAuthBody;
  readonly referencedSecretKeys: ReadonlySet<string>;
}): boolean {
  return firewallAuthReferencedConnectorSlugs({
    body: args.body,
    referencedSecretKeys: new Set(args.referencedSecretKeys),
  }).some((connectorSlug) => {
    return (
      builtinConnectorSourceIdsForFirewall({
        ...args,
        connectorSlug,
      }).size > 1
    );
  });
}

function rejectInvalidFirewallAuthRequest(
  triggerSource: typeof activeAgentRuns.$inferSelect.triggerSource,
  body: FirewallAuthBody,
  referenced: ReferencedAuthKeys,
): ResolveFirewallAuthErrorResult | null {
  if (
    isDataRouterSecretRequest(body, referenced) &&
    triggerSource === "proactive"
  ) {
    return forbiddenProactiveDataRouter();
  }
  if (
    matchedConnectorSourceConflicts({
      body,
      referencedSecretKeys: referenced.secrets,
    })
  ) {
    return badRequestMessage(
      "Matched connector source does not match secret metadata",
    );
  }
  return null;
}

const prepareFirewallAuthRequest$ = command(
  async function prepareFirewallAuthRequest(
    { get, set },
    auth: FirewallAuth,
    body: FirewallAuthBody,
    billableCacheExpiry: BillableFirewallCacheExpiry,
  ): Promise<PreparedFirewallAuthRequest> {
    const db = get(db$);
    const matchedFirewall = body.matchedFirewall;
    const customConnectorId = matchedFirewall?.customConnectorId;
    const referenced = collectReferencedKeys(
      body.authHeaders,
      body.authBase,
      body.authQuery,
      body.authAwsSigv4,
    );
    const [run] = await db
      .select({
        orgId: activeAgentRuns.orgId,
        status: activeAgentRuns.status,
        triggerSource: activeAgentRuns.triggerSource,
        modelProvider: activeAgentRuns.modelProvider,
        modelProviderId: activeAgentRuns.modelProviderId,
        modelProviderCredentialScope:
          activeAgentRuns.modelProviderCredentialScope,
      })
      .from(activeAgentRuns)
      .where(activeFirewallRunWhere(auth))
      .limit(1);
    if (!run || !firewallAuthRunIsActive(run.status)) {
      return { ok: false, response: forbiddenTerminalRun() };
    }
    const orgId = run.orgId;
    const rejection = rejectInvalidFirewallAuthRequest(
      run.triggerSource,
      body,
      referenced,
    );
    if (rejection) {
      return { ok: false, response: rejection };
    }
    let preparation: FirewallAuthPreparation<PreparedFirewallAuth>;
    const provider = runSubscriptionProvider(referenced.secrets);
    if (provider) {
      // Model firewall rules are installed by the trusted Runner. The request
      // identifies an alias only; account authority comes from the Run row.
      const authHeader = `Bearer \${{ secrets.${RUN_ACCESS_SECRETS[provider]} }}`;
      if (
        run.modelProvider !== provider ||
        (provider === "grok" &&
          run.modelProviderCredentialScope !== "member") ||
        !run.modelProviderId ||
        body.matchedFirewall !== undefined ||
        body.authHeaders.Authorization !== authHeader ||
        Object.keys(body.authHeaders).length !== 1 ||
        body.authBase !== undefined ||
        body.authQuery !== undefined ||
        body.authAwsSigv4 !== undefined
      ) {
        return { ok: false, response: connectorNotConfigured() };
      }
      preparation = {
        ok: true,
        prepared: {
          kind: "run-subscription",
          provider,
          accountId: run.modelProviderId,
          featureSwitchContext: await readFirewallFeatureSwitchContext(
            db,
            orgId,
            auth.userId,
          ),
        },
      };
    } else if (customConnectorId) {
      const sourceId = matchedFirewall.sourceId;
      if (sourceId === undefined) {
        return { ok: false, response: connectorNotConfigured() };
      }
      preparation = await set(prepareCurrentCustomConnectorFirewallAuth$, {
        auth,
        body,
        orgId,
        referenced,
        customConnectorId,
        sourceId,
        routingVariables: matchedFirewall.routingVariables,
      });
    } else {
      preparation = await set(prepareNonCustomFirewallAuth$, {
        auth,
        body,
        orgId,
        referenced,
      });
    }
    if (!preparation.ok) {
      return { ok: false, response: preparation.response };
    }
    if ("status" in billableCacheExpiry) {
      return { ok: false, response: billableCacheExpiry };
    }
    return {
      ok: true,
      referenced,
      prepared: preparation.prepared,
      billableExpiresAt: billableCacheExpiry.expiresAt,
    };
  },
);

const resolveFirewallAuth$ = command(
  async (
    { set },
    args: {
      readonly auth: FirewallAuth;
      readonly body: FirewallAuthBody;
      readonly billableCacheExpiry: BillableFirewallCacheExpiry;
    },
    signal: AbortSignal,
  ): Promise<ResolveFirewallAuthResult> => {
    const { auth, body, billableCacheExpiry } = args;
    const db = set(writeDb$);
    const preparation = await set(
      prepareFirewallAuthRequest$,
      auth,
      body,
      billableCacheExpiry,
    );
    signal.throwIfAborted();
    if (!preparation.ok) {
      return preparation.response;
    }
    const resolution = await set(
      resolveFirewallAuthMaterial$,
      {
        auth,
        body,
        referenced: preparation.referenced,
        prepared: preparation.prepared,
      },
      signal,
    );
    signal.throwIfAborted();
    if (!resolution.ok) {
      // A terminal transition can remove the final retained credential while the
      // complete bundle is reloaded after refresh. Preserve terminal-run guidance.
      const [run] = await db
        .select({ status: activeAgentRuns.status })
        .from(activeAgentRuns)
        .where(activeFirewallRunWhere(auth))
        .limit(1);
      signal.throwIfAborted();
      return !run || !firewallAuthRunIsActive(run.status)
        ? forbiddenTerminalRun()
        : resolution.response;
    }
    const result = finalizeFirewallAuth({
      body,
      referenced: preparation.referenced,
      material: resolution.material,
      billableExpiresAt: preparation.billableExpiresAt,
    });
    if (
      result.status === 200 &&
      !("status" in billableCacheExpiry) &&
      billableCacheExpiry.routerScope
    ) {
      const token = resolution.material.secrets.OKOU_DATA_TOKEN;
      if (!token || result.body.headers.Authorization !== `Bearer ${token}`) {
        return connectorNotConfigured();
      }
      // A Router predating receipts must reject this authentication scheme
      // before executing a paid call.
      return {
        ...result,
        body: {
          ...result.body,
          headers: {
            ...result.body.headers,
            Authorization: `Okou-Data-v1 ${billableCacheExpiry.routerScope}.${token}`,
          },
        },
      };
    }
    return result;
  },
);

/** Produces credential material only. The route must invoke
 * admitPreparedFirewallAuthResponse$ before returning a successful response. */
export const prepareFirewallAuthResponse$ = command(
  async (
    { set },
    auth: FirewallAuth,
    body: FirewallAuthBody,
    billableCacheExpiry: BillableFirewallCacheExpiry,
    signal: AbortSignal,
  ): Promise<ResolveFirewallAuthResult> => {
    const resolved = await settle(
      set(resolveFirewallAuth$, { auth, body, billableCacheExpiry }, signal),
    );
    signal.throwIfAborted();
    if (resolved.ok) {
      return resolved.value;
    }
    if (resolved.error instanceof SubscriptionCredentialDecryptionError) {
      return tokenAccessResolutionFailed([resolved.error.providerType]);
    }
    throw resolved.error;
  },
);

function personalSubscriptionRuntimeGroups(args: {
  readonly runId?: string;
  readonly orgId: string;
  readonly userId: string;
  readonly secrets: Record<string, string>;
  readonly secretConnectorMap: Record<string, string> | undefined;
  readonly secretConnectorMetadataMap:
    Record<string, SecretConnectorMetadata> | undefined;
  readonly referencedKeys: Set<string>;
  readonly featureSwitchContext: FeatureSwitchContext;
}) {
  const groups = new Map<
    string,
    {
      readonly providerKey: string;
      readonly type: "claude-code-oauth-token" | "codex-oauth-token";
      readonly userId: string;
      readonly sourceId: string;
      readonly outputs: { readonly key: string; readonly name: string }[];
    }
  >();
  for (const {
    key,
    accessSourceKey: providerKey,
    metadata,
  } of referencedMappedSecretEntries(args)) {
    if (metadata.sourceType !== "model-provider") {
      continue;
    }
    const type = modelProviderTypeForMetadata(providerKey, metadata);
    const name = modelProviderRuntimeSecretName({ key, providerKey, metadata });
    // Run-bound Bearer credentials are resolved separately from mapped secrets.
    if (
      !type ||
      !isPersonalSubscriptionProviderType(type) ||
      type === "antigravity" ||
      !name ||
      !metadata.sourceId
    ) {
      continue;
    }
    const userId = assertModelProviderOwner(args.userId, metadata.sourceUserId);
    const groupKey = JSON.stringify([type, userId, metadata.sourceId]);
    const group = groups.get(groupKey) ?? {
      providerKey,
      type,
      userId,
      sourceId: metadata.sourceId,
      outputs: [],
    };
    group.outputs.push({ key, name });
    groups.set(groupKey, group);
  }
  return groups.values();
}

const syncPersonalSubscriptionRuntimeBundles$ = command(
  async function syncPersonalSubscriptionRuntimeBundles(
    { get },
    args: {
      readonly runId?: string;
      readonly orgId: string;
      readonly userId: string;
      readonly secrets: Record<string, string>;
      readonly secretConnectorMap: Record<string, string> | undefined;
      readonly secretConnectorMetadataMap:
        Record<string, SecretConnectorMetadata> | undefined;
      readonly referencedKeys: Set<string>;
      readonly featureSwitchContext: FeatureSwitchContext;
      readonly forceRefresh?: boolean;
    },
  ): Promise<{
    readonly expiresAt: number | null;
    readonly reconnectRequiredProviderKeys: readonly string[];
    readonly deferredCodexGroups: readonly DeferredCodexRuntimeGroup[];
  }> {
    const db = get(db$);
    let expiresAt: number | null = null;
    const reconnectRequiredProviderKeys = new Set<string>();
    const deferredCodexGroups: DeferredCodexRuntimeGroup[] = [];
    const accessSecretName = getChatgptSecretName();
    for (const group of personalSubscriptionRuntimeGroups(args)) {
      if (
        args.forceRefresh === true &&
        group.type === "codex-oauth-token" &&
        group.outputs.some((output) => {
          return output.name === accessSecretName;
        })
      ) {
        for (const output of group.outputs) {
          delete args.secrets[output.key];
        }
        deferredCodexGroups.push({
          providerKey: group.providerKey,
          userId: group.userId,
          sourceId: group.sourceId,
          outputs: group.outputs,
        });
        continue;
      }
      const bundle = await readPersonalSubscriptionBundle(db, {
        orgId: args.orgId,
        userId: group.userId,
        type: group.type,
        sourceId: group.sourceId,
        runId: args.runId,
        featureSwitchContext: args.featureSwitchContext,
      });
      if (bundle?.account.needsReconnect) {
        reconnectRequiredProviderKeys.add(group.providerKey);
      }
      expiresAt = mergeExpiresAt(
        expiresAt,
        bundle?.account.tokenExpiresAt
          ? Math.floor(bundle.account.tokenExpiresAt.getTime() / 1000)
          : undefined,
      );
      for (const output of group.outputs) {
        const value = bundle?.values.get(output.name);
        if (value?.trim() && !bundle?.account.needsReconnect) {
          args.secrets[output.key] = value;
        } else {
          delete args.secrets[output.key];
        }
      }
    }
    return {
      expiresAt,
      reconnectRequiredProviderKeys: [...reconnectRequiredProviderKeys].sort(),
      deferredCodexGroups,
    };
  },
);

/** Read stored token, account ID and ancillary credentials together.
 * Scheduled cron owns Codex token refresh; callers assume stored tokens are fresh. */
export const resolveCurrentPersonalSubscriptionBundleForApi$ = command(
  async function resolveCurrentPersonalSubscriptionBundleForApi(
    { get },
    args: ModelProviderRuntimeSecretForApiArgs,
    signal: AbortSignal,
  ) {
    if (!args.metadata.sourceId) {
      return { status: "unavailable" as const, reconnectState: null };
    }
    const lookup = resolveModelProviderRuntimeSecretLookup(args);
    if (!lookup || !isPersonalSubscriptionProviderType(lookup.providerType)) {
      throw new Error("Expected a personal subscription credential lookup");
    }
    const bundleArgs = {
      orgId: args.orgId,
      userId: lookup.userId,
      type: lookup.providerType,
      sourceId: lookup.sourceId,
      runId: args.runId,
      featureSwitchContext: args.featureSwitchContext,
    };
    const bundle = await readPersonalSubscriptionBundle(get(db$), bundleArgs);
    signal.throwIfAborted();
    if (
      bundle &&
      !bundle.account.needsReconnect &&
      bundle.values.get(lookup.secretName)?.trim()
    ) {
      return {
        status: "available" as const,
        account: bundle.account,
        values: bundle.values,
      };
    }
    return {
      status: "unavailable" as const,
      reconnectState: bundle
        ? {
            needsReconnect: bundle.account.needsReconnect,
            lastRefreshErrorCode: bundle.account.lastRefreshErrorCode,
          }
        : null,
    };
  },
);
