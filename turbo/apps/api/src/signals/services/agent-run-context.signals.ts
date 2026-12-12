import { permissionGrantsToFirewallPolicies } from "@okouai/connectors/firewall-metadata/policy";
import type { FirewallPolicies } from "@okouai/connectors/firewall-types";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { connectors } from "@okouai/db/runtime/connector";
import { customConnectorAccountOauthBindings } from "@okouai/db/schema/custom-connector-account-oauth-binding";
import { secrets } from "@okouai/db/schema/secret";
import { command, computed, type Computed } from "ccstate";
import { performance } from "node:perf_hooks";
import {
  array,
  boolean,
  object,
  record,
  string,
  unknown as zUnknown,
} from "zod";
import { pgInt8ToBigIntSchema } from "../../lib/db-raw-rows";
import {
  withPgPoolAcquisitionCapture,
  type PgPoolAcquisition,
  type PgPoolAcquisitionCapture,
} from "../../lib/db-instrumentation";
import {
  nullableDriverValueDecoder,
  zodDriverValueDecoder,
} from "../../lib/db-structured-result";
import { waitUntil } from "../context/wait-until";
import { safeSync, settle } from "../utils";
import {
  connectorSourceSnapshotsFromRows,
  type ConnectorSourceIdentity,
  type ConnectorSourceResult,
  type ConnectorSourceRow,
} from "./execution-connector-sources.service";
import type { MemberModelRouteContext } from "./effective-model-route.service";
import type { ModelCatalog } from "./model-catalog.service";
import {
  modelFactsFromSnapshot,
  type MemberModelBootstrap,
  type OrgModelBootstrap,
  type RunOrgMetadata,
} from "./model-bootstrap.service";
import {
  createManagedModelKeys,
  createModelPricing,
} from "./model-source-context.service";
import { variables } from "@okouai/db/schema/variable";
import { and, eq, isNull, isNotNull, or, sql } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { availableIdleDbConnections, db$ } from "../external/db";

import {
  bootstrapConnectorCatalogEntriesColumn,
  bootstrapConnectorCatalogIdentityColumn,
  bootstrapConnectorCatalogIdentityCte,
  bootstrapMemberCatalogSlugsCte,
  createRunConnectorCatalogCapture,
  currentRunCatalogBootstrapCapture,
} from "./connector-catalog-entries.service";
import { warmRunCatalogSnapshot$ } from "./connector-catalog-run-snapshot.service";
import { buildAgentRunVariables } from "./agent-run-variables";
import type { PaidToolId } from "@okouai/api-contracts/contracts/paid-tools";
import { createAuthorizedConnectors } from "./authorized-connectors.service";
import type { ConnectorExecutionRuntimeSelection } from "./connector-catalog-runtime.service";
import type { CustomConnectorExecutionDefinition } from "./custom-connector-definition-selection";
import { customConnectorPermissionBundleDependencySlug } from "./custom-connector-permission-bundle.service";
import type { ExecutionConnectorSelection } from "./execution-connector-selection";
import type { ConnectorMember } from "./member-connector-selection";
import {
  memberConnectorContextColumns,
  createExecutionConnectorContext,
} from "./execution-connector-context";
import type { ConnectorPermissionGrant } from "./execution-connector-permissions.service";
import {
  contextJsonProjection,
  contextJsonRows,
  contextProjectionSchema,
} from "./context-rowset";
import type { ExecutionSnapshotTimingObserver } from "./execution-global-model-context.service";
import {
  createExecutionPackageSources,
  executionPackageSourcesSchema,
  executionPackageSourcesSql,
} from "./execution-package-sources";
import { createExecutionOrgMemberContext } from "./execution-org-member-context.signals";
import type { ExecutionMemberMetadata } from "./execution-member-metadata.service";
import {
  type ExecutionOrgPlan,
  type ExecutionOrgRows,
  executionExpiredCredits,
  executionOrgMetadata,
  executionOrgPlan,
  executionOrgPresetPricingCategories,
  executionOrgSlots,
} from "./execution-org-context.service";
import { ORG_SENTINEL_USER_ID } from "./feature-switch-scope";

import { now, nowDate } from "../../lib/time";
import { threadConnectorSourcesColumn } from "./thread-connector-sources.service";
import {
  executionCreditBalance,
  type ExecutionCreditBalance,
} from "./execution-credit-balance.service";
import {
  cappedBaseConcurrencyLimit,
  totalConcurrencyLimit,
} from "./org-concurrency-entitlements.service";
import { createRunTemplateSources } from "./run-template-sources.service";
import { usagePricingByKey } from "./built-in-route-pricing";

export interface BootstrapFeatureSwitchContext {
  readonly userId: string;
  readonly orgId: string;
  readonly email?: string;
  readonly overrides: Partial<Record<FeatureSwitchKey, boolean>>;
}

type ChatRunContextIdentity = Pick<
  AgentRunContextSignals,
  "userId" | "orgId" | "chatThreadId"
>;

const globalModelOwner = Symbol("agentRunGlobalModelOwner");

/** The only cross-graph read-only signal interface; no state or commands. */
export interface AgentRunContextSignals {
  readonly [globalModelOwner]: ReturnType<
    typeof createExecutionOrgMemberContext
  >["globalModels"];
  readonly userId: string;
  readonly orgId: string;
  readonly chatThreadId: string;
  readonly executionPackageSources$: ReturnType<
    typeof createExecutionPackageSources
  >;
  readonly orgRows$: Computed<Promise<ExecutionOrgRows>>;
  readonly orgMetadata$: Computed<Promise<RunOrgMetadata | null>>;
  readonly plan$: Computed<Promise<ExecutionOrgPlan | null>>;
  readonly concurrencyCapacity$: Computed<Promise<number>>;
  readonly credits$: Computed<Promise<ExecutionCreditBalance | null>>;
  readonly modelFacts$: Computed<Promise<OrgModelBootstrap>>;
  readonly modelCatalog$: Computed<Promise<ModelCatalog>>;
  readonly memberModels$: Computed<Promise<MemberModelBootstrap>>;
  readonly memberRoutes$: Computed<Promise<MemberModelRouteContext>>;
  readonly managedModelKeys$: ReturnType<typeof createManagedModelKeys>;
  readonly modelPricing$: ReturnType<typeof createModelPricing>;
  readonly memberMetadata$: Computed<Promise<ExecutionMemberMetadata>>;
  readonly threadConnectorSources$: Computed<
    Promise<BootstrapEnvironmentSnapshot["threadSources"]>
  >;
  /** Request candidate rows are consumed only by this exact picked input. */
  readonly requestTemplateInputId$: Computed<Promise<string | undefined>>;
  readonly requestTemplateSources$: ReturnType<typeof createRunTemplateSources>;
  readonly memberConnectorSelection$: Computed<
    Promise<ExecutionConnectorSelection>
  >;
  /** The member's connector permission grants, expanded into firewall policies. */
  readonly permissionPolicies$: Computed<Promise<FirewallPolicies | null>>;
  readonly runVariables$: Computed<Promise<Record<string, string>>>;
  readonly authorizedConnectors$: ReturnType<typeof createAuthorizedConnectors>;
  readonly permissionGrants$: Computed<
    Promise<readonly ConnectorPermissionGrant[]>
  >;
  readonly featureSwitches$: Computed<Promise<BootstrapFeatureSwitchContext>>;
  readonly disabledPaidTools$: Computed<Promise<readonly PaidToolId[]>>;
  readonly customConnectorDefinitions$: Computed<
    Promise<readonly CustomConnectorExecutionDefinition[]>
  >;
  readonly catalog$: Computed<
    Promise<ConnectorExecutionRuntimeSelection | null>
  >;
  readonly connectors$: Computed<Promise<BootstrapConnectorData>>;
}

interface ConnectorContextDuration {
  readonly durationMs: number;
  readonly finishedAt: number;
}

interface BootstrapEnvironmentObservation {
  readonly query: ConnectorContextDuration | undefined;
  readonly materialize: ConnectorContextDuration | undefined;
  readonly acquisitions: readonly PgPoolAcquisition[];
  readonly returnedRowCount: number;
  readonly accountCount: number;
  readonly customAccountCount: number;
  readonly storedValueCount: number;
}

export interface BootstrapConnectorObservation extends BootstrapEnvironmentObservation {
  readonly sources: ConnectorContextDuration | undefined;
}

function connectorContextDuration(
  startedAt: number,
): ConnectorContextDuration | undefined {
  const result = safeSync(() => {
    return {
      durationMs: Math.max(0, performance.now() - startedAt),
      finishedAt: now(),
    };
  });
  return "ok" in result ? result.ok : undefined;
}

function bootstrapEnvironmentObservation(args: {
  readonly query: ConnectorContextDuration | undefined;
  readonly materialize: ConnectorContextDuration | undefined;
  readonly acquisitions: readonly PgPoolAcquisition[];
  readonly returnedRowCount: number;
  readonly accounts: readonly Pick<ConnectorSourceRow, "customConnectorId">[];
  readonly storedValueCount: number;
}): BootstrapEnvironmentObservation | undefined {
  const result = safeSync(() => {
    return {
      query: args.query,
      materialize: args.materialize,
      acquisitions: [...args.acquisitions],
      returnedRowCount: args.returnedRowCount,
      accountCount: args.accounts.length,
      customAccountCount: args.accounts.filter((account) => {
        return account.customConnectorId !== null;
      }).length,
      storedValueCount: args.storedValueCount,
    };
  });
  return "ok" in result ? result.ok : undefined;
}

export interface BootstrapConnectorData {
  readonly observation: BootstrapConnectorObservation | undefined;
  readonly connectorAccounts: readonly BootstrapConnectorAccount[];
  readonly connectorSources: readonly ConnectorSourceResult[];
}

function catalogMetadataSlugs(selection: ExecutionConnectorSelection) {
  return selection.customConnectors.flatMap((connector) => {
    const ref = connector.permissionBundleRef;
    const dependency =
      ref === null ? null : customConnectorPermissionBundleDependencySlug(ref);
    return dependency === null ? [] : [dependency];
  });
}

export interface BootstrapConnectorAccount extends ConnectorSourceRow {
  readonly externalEmail: string | null;
  readonly displayName: string | null;
  readonly connectorId: string;
  readonly isDefault: boolean;
  readonly chatAccessAllowed: boolean;
  readonly chatAccessExpiresAt: Date | null;
  readonly createdAt: Date;
  readonly automaticAuthType: "none" | "oauth" | null;
  readonly connectorStateRevision: bigint;
  readonly orgId: string;
  readonly userId: string;
  readonly customDefinitionId: string | null;
  readonly providerAdapter:
    | NonNullable<
        CustomConnectorExecutionDefinition["oauthConfig"]
      >["providerAdapter"]
    | null;
}

interface RunContextRequestInputs {
  readonly inputId: string;
  readonly newThread: boolean;
  readonly requireVisibleThread?: boolean;
  readonly presentationIds: readonly string[];
  readonly userTemplateIds: readonly string[];
  readonly observeExecutionSnapshotTiming?: ExecutionSnapshotTimingObserver;
}

/** Compose the authoritative read definitions once per execution identity. */
export function createAgentRunContextSignals(
  identity: ChatRunContextIdentity,
  requestInputs: RunContextRequestInputs,
) {
  const scope = {
    ...identity,
    chatThreadId: identity.chatThreadId.toLowerCase(),
  };
  return createIdentityContext(scope, undefined, requestInputs);
}

/** Reuse by each group's authority key before wiring dependent computeds. */
export function matchAgentRunContextSignals(
  supplied: AgentRunContextSignals | undefined,
  identity: ChatRunContextIdentity,
): AgentRunContextSignals {
  const { userId, orgId } = identity;
  const chatThreadId = identity.chatThreadId.toLowerCase();
  if (
    supplied?.orgId === orgId &&
    supplied.userId === userId &&
    supplied.chatThreadId === chatThreadId
  ) {
    return supplied;
  }
  return createIdentityContext({ userId, orgId, chatThreadId }, supplied)
    .context;
}

function capturedFeatureSwitchContext(
  scope: { readonly orgId: string; readonly userId: string },
  member: ExecutionMemberMetadata,
  overrides: BootstrapFeatureSwitchContext["overrides"],
): BootstrapFeatureSwitchContext {
  return {
    userId: scope.userId,
    orgId: scope.orgId,
    email: member.profile?.email ?? undefined,
    overrides,
  };
}

function createOrgContextReferences(
  scope: ChatRunContextIdentity,
  supplied?: AgentRunContextSignals,
  requestInputs?: RunContextRequestInputs,
) {
  const { orgId, userId } = scope;
  const sharedOrg = supplied?.orgId === orgId ? supplied : undefined;
  const sharedMember = sharedOrg?.userId === userId ? sharedOrg : undefined;
  const memberContext = createExecutionOrgMemberContext(scope, {
    includeOrg: sharedOrg === undefined,
    sharedGlobalModels: supplied?.[globalModelOwner],
    existingThreadId:
      requestInputs && !requestInputs.newThread
        ? scope.chatThreadId
        : undefined,
    requireVisibleThread: requestInputs?.requireVisibleThread,
    observeTiming: requestInputs?.observeExecutionSnapshotTiming,
  });
  return { sharedOrg, sharedMember, memberContext };
}

function createOrgContext(
  scope: ChatRunContextIdentity,
  supplied?: AgentRunContextSignals,
  requestInputs?: RunContextRequestInputs,
) {
  const { orgId } = scope;
  const { sharedOrg, sharedMember, memberContext } = createOrgContextReferences(
    scope,
    supplied,
    requestInputs,
  );
  const globalReferences = memberContext.globalModels;
  // Unshared member sources ride on the member statement read before enqueue.
  const providers = sharedMember ?? {
    memberModels$: memberContext.memberModels$,
  };
  const memberModels$ = providers.memberModels$;
  const modelSources = {
    memberRoutes$:
      sharedMember?.memberRoutes$ ??
      computed(async (get) => {
        return (await get(memberModels$)).member;
      }),
    managedModelKeys$: globalReferences.managedModelKeys$,
  };
  const orgRows$ = sharedOrg?.orgRows$ ?? memberContext.orgRows$;
  const orgMetadata$ =
    sharedOrg?.orgMetadata$ ??
    computed(async (get) => {
      return executionOrgMetadata(await get(orgRows$));
    });
  const modelPricing$ =
    sharedOrg?.modelPricing$ ??
    computed(async (get) => {
      const [globalPricing, org] = await Promise.all([
        get(globalReferences.modelPricing$),
        get(orgMetadata$),
      ]);
      const preset = org?.openrouterPreset ?? null;
      if (preset === null) {
        return globalPricing;
      }
      const categories = executionOrgPresetPricingCategories(
        await get(orgRows$),
      );
      return usagePricingByKey([
        ...Array.from(globalPricing.values()).filter((price) => {
          return price.provider !== preset;
        }),
        ...categories.map((category) => {
          return { kind: "model", provider: preset, category };
        }),
      ]);
    });
  const plan$ =
    sharedOrg?.plan$ ??
    computed(async (get) => {
      return executionOrgPlan(await get(orgRows$), orgId);
    });
  const concurrencyCapacity$ =
    sharedOrg?.concurrencyCapacity$ ??
    computed(async (get) => {
      const [plan, rows] = await Promise.all([get(plan$), get(orgRows$)]);
      const limit = totalConcurrencyLimit({
        baseLimit: cappedBaseConcurrencyLimit(plan?.baseConcurrencyLimit ?? 0),
        paidSlots: executionOrgSlots(rows),
      });
      return Number.isFinite(limit) ? limit : 0;
    });
  const modelCatalog$ = globalReferences.catalog$;
  const modelFacts$ =
    sharedOrg?.modelFacts$ ??
    computed(async (get) => {
      const [capabilities, org, catalog] = await Promise.all([
        get(plan$),
        get(orgMetadata$),
        get(modelCatalog$),
      ]);
      return modelFactsFromSnapshot(orgId, capabilities, org, catalog);
    });
  return {
    memberContext,
    sharedMember,
    orgRows$,
    orgMetadata$,
    plan$,
    concurrencyCapacity$,
    modelFacts$,
    globalReferences,
    memberModels$,
    modelSources: {
      ...modelSources,
      modelPricing$,
      modelCatalog$:
        sharedOrg?.modelCatalog$ ??
        computed(async (get) => {
          return (await get(modelFacts$)).catalog;
        }),
    },
  };
}

function createRequestInputSources(
  scope: ConnectorMember,
  requestInputs: RunContextRequestInputs | undefined,
  sharedMember: AgentRunContextSignals | undefined,
  foldedExecutionPackageSources$:
    AgentRunContextSignals["executionPackageSources$"] | undefined,
) {
  if (sharedMember) {
    return {
      requestTemplateInputId$: sharedMember.requestTemplateInputId$,
      requestTemplateSources$: sharedMember.requestTemplateSources$,
    };
  }
  const requestTemplateInputId$ = computed(() => {
    return Promise.resolve(requestInputs?.inputId);
  });
  const requestTemplateSources$ = createRunTemplateSources(
    computed(async (get) => {
      if (!requestInputs) {
        return null;
      }
      const { presentationIds, userTemplateIds } = requestInputs;
      // At pickup both queries can start in the same turn. Let the shared
      // environment release its client first when there is only one.
      if (
        (presentationIds.length || userTemplateIds.length) &&
        foldedExecutionPackageSources$ &&
        availableIdleDbConnections() < 2
      ) {
        await get(foldedExecutionPackageSources$);
      }
      return {
        userId: scope.userId,
        orgId: scope.orgId,
        presentationIds,
        userTemplateIds,
      };
    }),
  );
  return {
    requestTemplateInputId$,
    requestTemplateSources$,
  };
}

function createIdentityContext(
  scope: ChatRunContextIdentity,
  supplied?: AgentRunContextSignals,
  requestInputs?: RunContextRequestInputs,
) {
  const {
    memberContext,
    sharedMember,
    orgRows$,
    orgMetadata$,
    plan$,
    concurrencyCapacity$,
    modelFacts$,
    globalReferences,
    memberModels$,
    modelSources,
  } = createOrgContext(scope, supplied, requestInputs);
  const memberMetadata$ =
    sharedMember?.memberMetadata$ ?? memberContext.metadata$;
  const credits$ =
    sharedMember?.credits$ ??
    computed(async (get): Promise<ExecutionCreditBalance | null> => {
      const [org, rows, pack] = await Promise.all([
        get(orgMetadata$),
        get(orgRows$),
        get(memberContext.packCredits$),
      ]);
      return executionCreditBalance(org, executionExpiredCredits(rows), pack);
    });
  const featureSwitchContext$ = sharedMember
    ? sharedMember.featureSwitches$
    : computed(async (get): Promise<BootstrapFeatureSwitchContext> => {
        const [member, overrides] = await Promise.all([
          get(memberMetadata$),
          get(memberContext.overrides$),
        ]);
        return capturedFeatureSwitchContext(scope, member, overrides);
      });
  const { foldedExecutionPackageSources$, ...connectorContext } =
    createConnectorContext(
      scope,
      requestInputs?.newThread ?? false,
      requestInputs !== undefined,
    );
  const disabledPaidTools$ =
    sharedMember?.disabledPaidTools$ ?? memberContext.disabledPaidTools$;
  const context: AgentRunContextSignals = {
    [globalModelOwner]: globalReferences,
    ...scope,
    orgRows$,
    orgMetadata$,
    plan$,
    concurrencyCapacity$,
    credits$,
    modelFacts$,
    memberModels$,
    ...modelSources,
    memberMetadata$,
    ...createRequestInputSources(
      scope,
      requestInputs,
      sharedMember,
      foldedExecutionPackageSources$,
    ),
    executionPackageSources$:
      sharedMember?.executionPackageSources$ ??
      foldedExecutionPackageSources$ ??
      createExecutionPackageSources(scope),
    ...connectorContext,
    featureSwitches$: featureSwitchContext$,
    disabledPaidTools$,
  };
  return {
    context,
    existingThread$: memberContext.existingThread$,
    globalModelCatalog$: globalReferences.catalog$,
  };
}

/**
 * Trigger the launch groups during send preparation or once a pick has capacity.
 * Cached failures remain authoritative.
 */
export const preloadAgentRunContext$ = command(
  (
    { get, set },
    signals: AgentRunContextSignals,
    signal: AbortSignal,
  ): void => {
    signal.throwIfAborted();
    // Start the execution snapshot before launch-only prefetches.
    // Normal sends have already captured the organization/member and Chat row.
    // All nodes start in this turn; the starter awaits none of them.
    waitUntil(settle(get(signals.modelFacts$)));
    const catalogRead = get(signals.catalog$);
    waitUntil(
      settle(
        (async () => {
          const catalog = await catalogRead;
          if (catalog !== null) {
            const { schemaVersion, catalogDigest } = catalog.catalogIdentity;
            await set(warmRunCatalogSnapshot$, {
              schemaVersion,
              hash: catalogDigest,
            });
          }
        })(),
      ),
    );
    const nodes: readonly Computed<Promise<unknown>>[] = [
      signals.authorizedConnectors$,
      signals.connectors$,
      signals.requestTemplateSources$,
      signals.orgRows$,
      signals.orgMetadata$,
      signals.plan$,
      signals.concurrencyCapacity$,
      signals.credits$,
      signals.modelCatalog$,
      signals.memberModels$,
      signals.memberRoutes$,
      signals.memberMetadata$,
      signals.featureSwitches$,
      signals.disabledPaidTools$,
      signals.managedModelKeys$,
    ];
    for (const node of nodes) {
      waitUntil(settle(get(node)));
    }
  },
);

function bootstrapConnectorSnapshot(
  userId: string,
  orgId: string,
  snapshot: BootstrapEnvironmentSnapshot,
  definitions: readonly CustomConnectorExecutionDefinition[],
) {
  const startedAt = performance.now();
  const byId = new Map(
    definitions.map((definition) => {
      return [definition.id, definition];
    }),
  );
  const accounts = snapshot.accounts.map((row): BootstrapConnectorAccount => {
    const definition =
      row.customConnectorId === null
        ? undefined
        : byId.get(row.customConnectorId);
    return {
      ...row,
      connectorId: row.id,
      customOrgId: definition?.orgId ?? null,
      customEnabled: definition !== undefined,
      customDefinitionId: definition?.id ?? null,
      providerAdapter: definition?.oauthConfig?.providerAdapter ?? null,
      definitionAuthMode: definition?.authMode ?? null,
      definitionStorageVersion: definition?.storageVersion ?? null,
      definitionMcpTransport:
        definition?.kind === "mcp" ? definition.transport : null,
    };
  });
  const sources = accounts.flatMap((row): ConnectorSourceIdentity[] => {
    return row.customConnectorId !== null
      ? [
          {
            kind: "custom",
            customConnectorId: row.customConnectorId,
            sourceId: row.id,
          },
        ]
      : row.connectorSlug !== null
        ? [
            {
              kind: "builtin",
              connectorSlug: row.connectorSlug,
              sourceId: row.id,
            },
          ]
        : [];
  });
  const result = {
    accounts,
    sources: connectorSourceSnapshotsFromRows(
      { userId, orgId, sources },
      accounts,
      snapshot.values,
    ),
  };
  const duration = connectorContextDuration(startedAt);
  const observation = safeSync(() => {
    return snapshot.observation
      ? { ...snapshot.observation, sources: duration }
      : undefined;
  });
  return {
    ...result,
    observation: "ok" in observation ? observation.ok : undefined,
  };
}

const bootstrapVariablesDecoder = zodDriverValueDecoder(
  array(
    object({
      name: string(),
      value: string(),
      isOrg: boolean(),
    }),
  ),
);
const bootstrapConnectorVariablesDecoder = zodDriverValueDecoder(
  record(string(), string()),
);
const bootstrapCredentialNamesDecoder = zodDriverValueDecoder(array(string()));

const bootstrapConnectorAccountColumns = Object.freeze({
  id: connectors.id,
  externalEmail: connectors.externalEmail,
  displayName: connectors.displayName,
  connectorSlug: connectors.connectorSlug,
  customConnectorId: connectors.customConnectorId,
  isDefault: connectors.isDefault,
  chatAccessAllowed: connectors.chatAccessAllowed,
  chatAccessExpiresAt: connectors.chatAccessExpiresAt,
  createdAt: connectors.createdAt,
  automaticAuthType: connectors.automaticAuthType,
  needsReconnect: connectors.needsReconnect,
  authMethod: connectors.authMethod,
  storageVersion: connectors.storageVersion,
  tokenExpiresAt: connectors.tokenExpiresAt,
});

type BootstrapEnvironmentSnapshot =
  ReturnType<typeof createAgentEnvironment> extends Computed<Promise<infer T>>
    ? T
    : never;

const bootstrapAccountRowsDecoder = zodDriverValueDecoder(
  array(
    object({
      account: contextProjectionSchema(bootstrapConnectorAccountColumns).and(
        object({
          connectorStateRevision: pgInt8ToBigIntSchema,
        }),
      ),
      connectorVariables: record(string(), string()).nullable(),
      credentialNames: array(string()).nullable(),
      hasAutomaticOAuthBinding: boolean(),
    }),
  ),
);

function bootstrapConnectorAccountRows(
  userId: string,
  orgId: string,
  connectorVariableSnapshot: ReturnType<
    typeof bootstrapConnectorVariableSnapshot
  >,
  credentialSnapshot: ReturnType<typeof bootstrapCredentialSnapshot>,
) {
  return new QueryBuilder()
    .select({
      payload: sql`jsonb_build_object(
        'account', ${contextJsonProjection(bootstrapConnectorAccountColumns)} || jsonb_build_object(
          'connectorStateRevision', (EXTRACT(EPOCH FROM ${connectors.updatedAt}) * 1000000)::bigint::text
        ),
        'connectorVariables', ${connectorVariableSnapshot.values},
        'credentialNames', ${credentialSnapshot.values},
        'hasAutomaticOAuthBinding', ${customConnectorAccountOauthBindings.connectorAccountId} IS NOT NULL
      )`
        .mapWith(zodDriverValueDecoder(zUnknown()))
        .as("payload"),
    })
    .from(connectors)
    .leftJoin(
      connectorVariableSnapshot,
      eq(connectorVariableSnapshot.connectorId, connectors.id),
    )
    .leftJoin(
      credentialSnapshot,
      eq(credentialSnapshot.connectorId, connectors.id),
    )
    .leftJoin(
      customConnectorAccountOauthBindings,
      and(
        eq(
          customConnectorAccountOauthBindings.connectorAccountId,
          connectors.id,
        ),
        eq(
          customConnectorAccountOauthBindings.customConnectorId,
          connectors.customConnectorId,
        ),
      ),
    )
    .where(and(eq(connectors.orgId, orgId), eq(connectors.userId, userId)));
}

/** Accounts, definitions, bindings, values, grants and Chat settings share one observation. */
function createAgentEnvironment(
  member: ChatRunContextIdentity,
  newThread: boolean,
  includeExecutionPackages: boolean,
) {
  return computed(async (get) => {
    const { userId, orgId } = member;
    const db = get(db$);
    const catalogBootstrap = currentRunCatalogBootstrapCapture();
    const variableRows = bootstrapVariableRows(userId, orgId);
    const variableSnapshot = bootstrapVariableSnapshot(variableRows);
    const connectorVariableSnapshot =
      bootstrapConnectorVariableSnapshot(variableRows);
    const credentialSnapshot = bootstrapCredentialSnapshot(userId, orgId);
    const catalogIdentity = bootstrapConnectorCatalogIdentityCte();
    const catalogSlugs = bootstrapMemberCatalogSlugsCte(member);
    const accountRows = bootstrapConnectorAccountRows(
      userId,
      orgId,
      connectorVariableSnapshot,
      credentialSnapshot,
    );
    // Scalar rowsets keep the envelope at one row, without multiplying selection
    // or permission payloads by the member's number of accounts.
    const statement = db
      .with(
        variableRows,
        variableSnapshot,
        connectorVariableSnapshot,
        credentialSnapshot,
        catalogIdentity,
        catalogSlugs,
      )
      .select({
        variableValues: variableSnapshot.values,
        accountRows: contextJsonRows(accountRows).mapWith(
          bootstrapAccountRowsDecoder,
        ),
        ...memberConnectorContextColumns(member, nowDate()),
        executionPackages: (includeExecutionPackages
          ? executionPackageSourcesSql(member)
          : sql`NULL`
        ).mapWith(
          zodDriverValueDecoder(executionPackageSourcesSchema.nullable()),
        ),
        threadSources: threadConnectorSourcesColumn(member, newThread),
        catalogIdentity:
          bootstrapConnectorCatalogIdentityColumn(catalogIdentity),
        catalogEntries: bootstrapConnectorCatalogEntriesColumn({
          catalogIdentity,
          candidateSlugs: catalogSlugs,
          capture: catalogBootstrap,
        }),
      })
      .from(variableSnapshot);
    const acquisitionCapture: PgPoolAcquisitionCapture = { acquisitions: [] };
    const queryStartedAt = performance.now();
    const resultRows = await withPgPoolAcquisitionCapture(
      acquisitionCapture,
      async () => {
        return await statement;
      },
    );
    const query = connectorContextDuration(queryStartedAt);
    const materializeStartedAt = performance.now();
    const [first] = resultRows;
    if (!first) {
      throw new Error("Bootstrap environment aggregate returned no row");
    }
    const rows = first.accountRows;
    const snapshot = {
      variables: first.variableValues ?? [],
      accounts: rows.map((row) => {
        return {
          ...row.account,
          orgId,
          userId,
          hasAutomaticOAuthBinding: row.hasAutomaticOAuthBinding,
        };
      }),
      values: {
        variables: rows.flatMap((row) => {
          return Object.entries(row.connectorVariables ?? {}).map(
            ([name, value]) => {
              return { sourceId: row.account.id, name, value };
            },
          );
        }),
        credentials: rows.flatMap((row) => {
          return (row.credentialNames ?? []).map((name) => {
            return { name, sourceId: row.account.id };
          });
        }),
      },
    };
    const materialize = connectorContextDuration(materializeStartedAt);
    return {
      ...snapshot,
      custom: first.custom,
      executionPackages: first.executionPackages,
      permissions: first.permissions,
      threadSources: first.threadSources,
      catalogIdentity: first.catalogIdentity,
      catalogEntries: first.catalogEntries,
      catalogBootstrap,
      observation: bootstrapEnvironmentObservation({
        query,
        materialize,
        acquisitions: acquisitionCapture.acquisitions,
        returnedRowCount: resultRows.length,
        accounts: snapshot.accounts,
        storedValueCount:
          snapshot.values.variables.length + snapshot.values.credentials.length,
      }),
    };
  });
}

function bootstrapVariableRows(userId: string, orgId: string) {
  const db = new QueryBuilder();
  return db.$with("bootstrap_variables").as(
    db
      .select({
        name: variables.name,
        value: variables.value,
        userId: variables.userId,
        connectorId: variables.connectorId,
      })
      .from(variables)
      .where(
        and(
          eq(variables.orgId, orgId),
          or(
            and(
              eq(variables.type, "user"),
              or(
                eq(variables.userId, ORG_SENTINEL_USER_ID),
                eq(variables.userId, userId),
              ),
            ),
            and(eq(variables.type, "connector"), eq(variables.userId, userId)),
          ),
        ),
      ),
  );
}

function bootstrapVariableSnapshot(
  rows: ReturnType<typeof bootstrapVariableRows>,
) {
  const db = new QueryBuilder();
  return db.$with("bootstrap_user_variables").as(
    db
      .select({
        values: sql`jsonb_agg(jsonb_build_object(
        'name', ${rows.name}, 'value', ${rows.value},
        'isOrg', ${eq(rows.userId, ORG_SENTINEL_USER_ID)}
      ))`
          .mapWith(nullableDriverValueDecoder(bootstrapVariablesDecoder))
          .as("user_variable_values"),
      })
      .from(rows)
      .where(isNull(rows.connectorId)),
  );
}

function bootstrapConnectorVariableSnapshot(
  rows: ReturnType<typeof bootstrapVariableRows>,
) {
  const db = new QueryBuilder();
  return db.$with("bootstrap_connector_variables").as(
    db
      .select({
        connectorId: rows.connectorId,
        values: sql`jsonb_object_agg(${rows.name}, ${rows.value})`
          .mapWith(
            nullableDriverValueDecoder(bootstrapConnectorVariablesDecoder),
          )
          .as("connector_variable_values"),
      })
      .from(rows)
      .where(isNotNull(rows.connectorId))
      .groupBy(rows.connectorId),
  );
}

function bootstrapCredentialSnapshot(userId: string, orgId: string) {
  const db = new QueryBuilder();
  return db.$with("bootstrap_credentials").as(
    db
      .select({
        connectorId: secrets.connectorId,
        values: sql`jsonb_agg(${secrets.name})`
          .mapWith(nullableDriverValueDecoder(bootstrapCredentialNamesDecoder))
          .as("credential_names"),
      })
      .from(secrets)
      .where(
        and(
          eq(secrets.orgId, orgId),
          eq(secrets.userId, userId),
          eq(secrets.type, "connector"),
        ),
      )
      .groupBy(secrets.connectorId),
  );
}

/** Connector groups share one environment statement and one catalog capture. */
function createConnectorContext(
  member: ChatRunContextIdentity,
  newThread: boolean,
  includeExecutionPackages: boolean,
) {
  const environmentSnapshot$ = createAgentEnvironment(
    member,
    newThread,
    includeExecutionPackages,
  );
  const foldedExecutionPackageSources$ = includeExecutionPackages
    ? computed(async (get) => {
        const snapshot = await get(environmentSnapshot$);
        if (snapshot.executionPackages === null) {
          throw new Error(
            "Normal send environment is missing execution packages",
          );
        }
        return {
          result: { ok: true as const, value: snapshot.executionPackages },
          // The environment observation owns the SQL and pool acquisition.
          durationMs: 0,
          finishedAt: snapshot.observation?.query?.finishedAt ?? now(),
        };
      })
    : undefined;
  const threadConnectorSources$ = computed(async (get) => {
    return (await get(environmentSnapshot$)).threadSources;
  });
  const runVariables$ = computed(async (get) => {
    const snapshot = await get(environmentSnapshot$);
    return buildAgentRunVariables({ variables: snapshot.variables });
  });
  const { connectorSelection$, permissionGrants$ } =
    createExecutionConnectorContext(environmentSnapshot$, member.orgId);
  const customConnectorDefinitions$ = computed(async (get) => {
    return (await get(connectorSelection$)).customConnectorDefinitions;
  });
  const connectorSnapshot$ = computed(async (get) => {
    const { userId, orgId } = member;
    const [snapshot, definitions] = await Promise.all([
      get(environmentSnapshot$),
      get(customConnectorDefinitions$),
    ]);
    return bootstrapConnectorSnapshot(userId, orgId, snapshot, definitions);
  });
  const requested$ = computed(async (get) => {
    const [snapshot, selection] = await Promise.all([
      get(environmentSnapshot$),
      get(connectorSelection$),
    ]);
    const { scope } = selection;
    if (
      scope.allowedConnectorSlugs.length === 0 &&
      scope.allowedCustomConnectorIds.length === 0
    ) {
      return null;
    }
    return {
      runtimeConnectorSlugs: scope.allowedConnectorSlugs,
      metadataConnectorSlugs: catalogMetadataSlugs(selection),
      capturedCatalog: snapshot.catalogIdentity,
      prefetchedCatalog: {
        ...snapshot.catalogBootstrap,
        rows: snapshot.catalogEntries,
      },
    };
  });
  const catalogCapture$ = createRunConnectorCatalogCapture(requested$);
  const catalog$ = computed(async (get) => {
    return (await get(catalogCapture$))?.catalog ?? null;
  });
  const authorizedConnectors$ = createAuthorizedConnectors(
    connectorSelection$,
    catalogCapture$,
  );
  const connectors$ = computed(async (get): Promise<BootstrapConnectorData> => {
    const snapshot = await get(connectorSnapshot$);
    return {
      connectorAccounts: snapshot.accounts,
      connectorSources: snapshot.sources,
      observation: snapshot.observation,
    };
  });
  const permissionPolicies$ = computed(async (get) => {
    const grants = await get(permissionGrants$);
    return permissionGrantsToFirewallPolicies(
      grants.map(({ connectorSlug, permission, action }) => {
        return { connectorSlug, permission, action };
      }),
    );
  });
  return {
    threadConnectorSources$,
    foldedExecutionPackageSources$,
    runVariables$,
    memberConnectorSelection$: connectorSelection$,
    authorizedConnectors$,
    permissionGrants$,
    customConnectorDefinitions$,
    catalog$,
    connectors$,
    permissionPolicies$,
  };
}
