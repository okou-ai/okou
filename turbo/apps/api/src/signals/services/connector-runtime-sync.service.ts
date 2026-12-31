import { workspaceMcpOnly } from "./google-workspace-access";
import { isGmailConnector } from "./connector-tool-policy";
import { loadUserFeatureSwitchContext$ } from "./feature-switches.service";
import { permissionGrantsToFirewallPolicies } from "@okouai/connectors/firewall-metadata/policy";
import { resolveBuiltinRuntimeConfiguration } from "./builtin-connector-runtime-configuration";
import type { ConnectorCheckChatAccount } from "@okouai/api-contracts/contracts/connector-check";
import { builtinAccountStatus } from "./connector-account-setup";
import { builtinRuntimeValueColumns } from "./builtin-connector-runtime-values";
import { connectorPermissionGrants } from "@okouai/db/schema/connector-permission-grant";
import { connectors } from "@okouai/db/runtime/connector";
import { and } from "drizzle-orm";
import { nowDate } from "../../lib/time";

import {
  activeMemberConnectorPermissionCondition,
  memberConnectorPermissionColumns,
} from "./member-connector-selection";
import type { ConnectorPermissionGrant } from "./execution-connector-permissions.service";
import {
  chatConnectorExecutionReadPlan,
  chatConnectorExecutionFromRows,
} from "./chat-connector-execution";
import {
  connectorRuntimeTargetKey,
  type ConnectorRuntimeCustomAbsentReason,
  type ConnectorRuntimeCustomUnresolvedReason,
  type ConnectorRuntimeSyncResult,
  type ConnectorRuntimeTarget,
  type ConnectorRuntimeTargetRegistration,
} from "@okouai/api-contracts/contracts/runners";
import type { FirewallApi } from "@okouai/connectors/firewall-types";
import { logger } from "../../lib/log";
import { db$ } from "../external/db";
import { command } from "ccstate";
import {
  resolveBuiltinConnectorCredentialAccess,
  resolveStoredBuiltinConnectorRuntimeMethod,
} from "./builtin-connector-credential-access.service";
import {
  connectorAccountTargetKey,
  connectorAccountTargetCondition,
  connectorAccountResolutionsFromRows,
  connectorAccountResolutionReadPlan,
  resolvedConnectorAccountIdsByTarget,
  type ConnectorAccountResolutionRequest,
} from "./connector-account-resolution.service";
import {
  getConnectorRuntimeMethod,
  type ConnectorRuntimeLookup,
  type ConnectorExecutionRuntimeSelection,
} from "./connector-catalog-runtime.service";
import {
  connectorCatalog,
  connectorCatalogEntries,
} from "@okouai/db/runtime/connector-catalog";
import {
  connectorCatalogSlugRuntimeFromRows,
  connectorRuntimeSlugSelectionReadPlan,
  connectorRuntimeSlugSelectionFromRows,
} from "./connector-catalog-slug-source.service";
import { currentCatalogSchema } from "./connector-catalog-columns";
import {
  buildCustomConnectorRuntimeContext,
  customConnectorRuntimeExecutionState,
  loadEffectiveCustomConnectorPermissionBundle,
  type CustomConnectorRuntimeDataRows,
} from "./connector-runtime-preparation.service";
import { customConnectorPermissionBundleDependencySlug } from "./custom-connector-permission-bundle.service";
import {
  customConnectorRuntimeDataFromRows,
  customConnectorInternalName,
} from "./custom-connector.service";
import { customConnectorRuntimeStorageSnapshot } from "./custom-connector-credential-access.service";
import {
  customRuntimeSnapshotReadQuery,
  customRuntimeSnapshotSectionsFromRows,
} from "./custom-runtime-snapshot-query";

import { readActiveNetworkPolicyRefreshes$ } from "./connector-network-policy-refresh.service";

const L = logger("connector-runtime-sync");

function nextMemberPermissionSync(
  rules: readonly ConnectorPermissionGrant[],
  name: string,
) {
  const expiry = rules
    .filter((rule) => {
      return rule.connectorSlug === name && rule.expiresAt !== null;
    })
    .map((rule) => {
      return rule.expiresAt;
    })
    .filter((at): at is Date => {
      return at !== null;
    })
    .sort((a, b) => {
      return a.getTime() - b.getTime();
    })[0];
  return expiry ? { nextSyncAt: expiry.toISOString() } : {};
}

interface ConnectorRuntimeScope {
  readonly orgId: string;
  readonly userId: string;
  readonly runId: string;
}

type ConnectorRuntimeBuiltinSyncResult = Extract<
  ConnectorRuntimeSyncResult,
  { readonly target: { readonly kind: "builtin" } }
>;

type BuiltinRuntimeTargetRegistration = Extract<
  ConnectorRuntimeTargetRegistration,
  { readonly kind: "builtin" }
>;

type ConnectorRuntimeCustomSyncResult = Extract<
  ConnectorRuntimeSyncResult,
  { readonly target: { readonly kind: "custom" } }
>;

type ResolvedConnectorRuntimeTarget =
  | {
      readonly kind: "builtin";
      readonly result: ConnectorRuntimeBuiltinSyncResult;
      readonly credentialResolution?: "network-boundary" | "none";
    }
  | {
      readonly kind: "custom";
      readonly result: ConnectorRuntimeCustomSyncResult;
      readonly customSnapshot:
        CustomConnectorRuntimeDataRows[number] | undefined;
    };

interface ConnectorRuntimeDiagnosticApi {
  readonly base: string;
  readonly usesAwsSigv4: boolean;
  readonly permissions: readonly {
    readonly name: string;
    readonly rules: readonly string[];
  }[];
}

export type ConnectorRuntimeDiagnosticResult =
  | {
      readonly target: Extract<
        ConnectorRuntimeTarget,
        { readonly kind: "builtin" }
      >;
      readonly state: "available";
      readonly credentialResolution?: "network-boundary" | "none";
      readonly baseUrlVars?: Readonly<Record<string, string>>;
      readonly networkPolicy: Extract<
        ConnectorRuntimeSyncResult,
        {
          readonly target: { readonly kind: "builtin" };
          readonly state: "available";
        }
      >["networkPolicy"];
    }
  | {
      readonly target: Extract<
        ConnectorRuntimeTarget,
        { readonly kind: "builtin" }
      >;
      readonly state: "unresolved";
      readonly reason: "connector-unavailable";
    }
  | {
      readonly target: Extract<
        ConnectorRuntimeTarget,
        { readonly kind: "builtin" }
      >;
      readonly state: "absent";
      readonly reason: "connector-unavailable";
    }
  | {
      readonly target: Extract<
        ConnectorRuntimeTarget,
        { readonly kind: "custom" }
      >;
      readonly state: "available";
      readonly label: string;
      readonly credentialResolution: "network-boundary" | "none";
      readonly apis: readonly ConnectorRuntimeDiagnosticApi[];
      readonly networkPolicy: Extract<
        ConnectorRuntimeSyncResult,
        {
          readonly target: { readonly kind: "custom" };
          readonly state: "available";
        }
      >["networkPolicy"];
    }
  | {
      readonly target: Extract<
        ConnectorRuntimeTarget,
        { readonly kind: "custom" }
      >;
      readonly state: "unresolved";
      readonly reason: ConnectorRuntimeCustomUnresolvedReason;
    }
  | {
      readonly target: Extract<
        ConnectorRuntimeTarget,
        { readonly kind: "custom" }
      >;
      readonly state: "absent";
      readonly reason: ConnectorRuntimeCustomAbsentReason;
    };

function customAbsentResult(
  target: Extract<ConnectorRuntimeTarget, { readonly kind: "custom" }>,
): ConnectorRuntimeCustomSyncResult {
  return {
    target,
    state: "absent",
    reason: "connector-unavailable",
  };
}

function customUnresolvedResult(
  target: Extract<ConnectorRuntimeTarget, { readonly kind: "custom" }>,
  reason: ConnectorRuntimeCustomUnresolvedReason,
): ConnectorRuntimeCustomSyncResult {
  return {
    target,
    state: "unresolved",
    reason,
  };
}

function builtinAbsentResult(
  target: Extract<ConnectorRuntimeTarget, { readonly kind: "builtin" }>,
): ConnectorRuntimeBuiltinSyncResult {
  return {
    target,
    state: "absent",
    reason: "connector-unavailable",
  };
}

function builtinUnresolvedResult(
  target: Extract<ConnectorRuntimeTarget, { readonly kind: "builtin" }>,
): ConnectorRuntimeBuiltinSyncResult {
  return {
    target,
    state: "unresolved",
    reason: "connector-unavailable",
  };
}

function authResolvesAtNetworkBoundary(auth: FirewallApi["auth"]): boolean {
  return (
    Object.keys(auth.headers ?? {}).length > 0 ||
    Object.keys(auth.query ?? {}).length > 0
  );
}

function builtinMcpCredentialResolution(args: {
  readonly snapshot: ConnectorRuntimeLookup | undefined;
  readonly registration: BuiltinRuntimeTargetRegistration;
  readonly credentialAvailable: boolean;
}): "network-boundary" | "none" | undefined {
  if (
    !args.snapshot ||
    !args.credentialAvailable ||
    !args.snapshot.serverFirewalls.isMcp(args.registration.connectorSlug)
  ) {
    return undefined;
  }
  const credentialed =
    args.snapshot.serverFirewalls
      .getRuntimeFirewall(args.registration.connectorSlug)
      ?.apis.some((api) => {
        return authResolvesAtNetworkBoundary(api.auth);
      }) ?? false;
  return credentialed ? "network-boundary" : "none";
}

const loadCustomSnapshot$ = command(
  async (
    { get },
    args: {
      readonly scope: Pick<ConnectorRuntimeScope, "orgId" | "userId">;
      readonly variablesOnly?: boolean;
      readonly registrations: readonly Extract<
        ConnectorRuntimeTargetRegistration,
        { readonly kind: "custom" }
      >[];
      readonly memberRules: readonly ConnectorPermissionGrant[];
    },
  ) => {
    const db = get(db$);
    const query = customRuntimeSnapshotReadQuery(args);
    const capture = db.$with("captured_custom_runtime_snapshot").as(query);
    const rows = await db.with(capture).select().from(capture);
    const sections = customRuntimeSnapshotSectionsFromRows(rows);
    const metadataConnectorSlugs = [
      ...new Set(
        sections.definitionRows.flatMap(({ connector }) => {
          if (connector.permissionBundleRef === null) {
            return [];
          }
          const dependency = customConnectorPermissionBundleDependencySlug(
            connector.permissionBundleRef,
          );
          return dependency === null ? [] : [dependency];
        }),
      ),
    ].sort();
    const connectorCatalogSelection = connectorCatalogSlugRuntimeFromRows(
      sections.catalogRows,
      { runtimeConnectorSlugs: [], metadataConnectorSlugs },
    );
    const accountResolutions = connectorAccountResolutionsFromRows({
      requests: args.registrations.flatMap((registration) => {
        return registration.sourceId === undefined
          ? []
          : [
              {
                target: {
                  kind: "custom" as const,
                  customConnectorId: registration.customConnectorId,
                },
                selection: {
                  kind: "exact" as const,
                  sourceId: registration.sourceId,
                },
              },
            ];
      }),
      exactRows: sections.accountRows,
      defaultRows: [],
    });
    const resolvedAccountIds =
      resolvedConnectorAccountIdsByTarget(accountResolutions);
    const memberConnectorIdsByCustomConnectorId = new Map<string, string>();
    for (const registration of args.registrations) {
      const customConnectorId = registration.customConnectorId;
      const memberConnectorId = resolvedAccountIds.get(
        connectorAccountTargetKey({ kind: "custom", customConnectorId }),
      );
      if (memberConnectorId) {
        memberConnectorIdsByCustomConnectorId.set(
          customConnectorId,
          memberConnectorId,
        );
      }
    }
    // Preserve the original clock point: after capture, immediately inside the
    // existing credential materializer, before strict definition normalization.
    const runtimeRows =
      sections.definitionRows.length === 0
        ? []
        : customConnectorRuntimeDataFromRows(
            sections.definitionRows,
            customConnectorRuntimeStorageSnapshot(
              sections.definitionRows.map(({ connector }) => {
                return {
                  id: connector.id,
                  authMode: connector.authMode,
                  storageVersion: connector.storageVersion,
                };
              }),
              sections.storageRows,
              memberConnectorIdsByCustomConnectorId,
            ),
          );
    const customTargets = new Map(
      runtimeRows.map((row) => {
        return [row.connector.id, row] as const;
      }),
    );
    return {
      connectorCatalogSelection,
      customTargets,
      accountResolutions,
      memberRules: args.memberRules,
      definitions: sections.definitionRows,
      accounts: sections.storageRows,
    };
  },
);

/** Resolve an exact member account with the same definitions and policy as
 * runtime sync. No Chat selection or encrypted field values enter this read. */
export const resolveCustomProxyTarget$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly customConnectorId: string;
      readonly connectionId: string;
      readonly memberRules: readonly ConnectorPermissionGrant[];
    },
    signal: AbortSignal,
  ) => {
    const { customConnectorId, connectionId, memberRules } = args;
    const snapshot = await set(loadCustomSnapshot$, {
      scope: args,
      variablesOnly: true,
      memberRules,
      registrations: [
        {
          kind: "custom",
          customConnectorId,
          sourceId: connectionId,
          baseUrlVars: {},
        },
      ],
    });
    signal.throwIfAborted();
    const current = snapshot.customTargets.get(customConnectorId);
    const accountUpdatedAt = snapshot.accounts.find((row) => {
      return row.id === connectionId;
    })?.updatedAt;
    const definitionUpdatedAt = snapshot.definitions.find((row) => {
      return row.connector.id === customConnectorId;
    })?.connector.updatedAt;
    if (
      !current ||
      current.credentialAccess.kind !== "current" ||
      !current.credentialAccess.runtimeAvailable ||
      !definitionUpdatedAt ||
      !accountUpdatedAt
    ) {
      return null;
    }
    if (current.connector.kind !== "http") {
      return { kind: "denied" as const };
    }
    const checkedAt = nowDate();
    const result = await resolveCustomTarget({
      customConnectorId,
      snapshot: {
        ...snapshot,
        memberRules: memberRules.filter((rule) => {
          return !rule.expiresAt || rule.expiresAt > checkedAt;
        }),
      },
    });
    signal.throwIfAborted();
    if (result.state !== "available") {
      return { kind: "denied" as const };
    }
    return {
      kind: "custom" as const,
      customConnectorId,
      definitionUpdatedAt,
      accountUpdatedAt,
      firewall: result.firewall.firewall,
      policy: result.networkPolicy,
      nextRefreshAt: result.nextSyncAt,
    };
  },
);

async function resolveCustomTarget(args: {
  readonly customConnectorId: string;
  readonly snapshot: {
    readonly connectorCatalogSelection: ReturnType<
      typeof connectorCatalogSlugRuntimeFromRows
    >;
    readonly customTargets: ReadonlyMap<
      string,
      CustomConnectorRuntimeDataRows[number]
    >;
    readonly accountResolutions: ReturnType<
      typeof connectorAccountResolutionsFromRows
    >;
    readonly memberRules: readonly ConnectorPermissionGrant[];
  };
}): Promise<ConnectorRuntimeCustomSyncResult> {
  const target = {
    kind: "custom" as const,
    customConnectorId: args.customConnectorId,
  };
  const accountResolution = args.snapshot.accountResolutions.get(
    connectorAccountTargetKey(target),
  );
  const custom = args.snapshot.customTargets.get(target.customConnectorId);
  if (!custom || accountResolution?.kind !== "resolved") {
    return customAbsentResult(target);
  }
  if (custom.credentialAccess.kind === "incompatible") {
    L.debug("Custom connector credential storage is incompatible", {
      customConnectorId: target.customConnectorId,
      memberConnectorId: custom.credentialAccess.memberConnectorId,
      expectedAuthMethod: custom.credentialAccess.expectedAuthMethod,
      storedAuthMethod: custom.credentialAccess.storedAuthMethod,
      expectedStorageVersion: custom.credentialAccess.expectedStorageVersion,
      storedStorageVersion: custom.credentialAccess.storedStorageVersion,
      definitionAuthMethod: custom.credentialAccess.definitionAuthMethod,
      definitionStorageVersion:
        custom.credentialAccess.definitionStorageVersion,
    });
    return customAbsentResult(target);
  }
  if (custom.credentialAccess.kind === "absent") {
    return customAbsentResult(target);
  }
  const permissionBundle = await loadEffectiveCustomConnectorPermissionBundle({
    row: custom,
    snapshot: args.snapshot.connectorCatalogSelection,
  });
  if (permissionBundle === undefined) {
    return customUnresolvedResult(target, "permission-bundle-unavailable");
  }

  const context = buildCustomConnectorRuntimeContext({
    rows: [custom],
    permissionBundlesByConnectorId: new Map([
      [target.customConnectorId, permissionBundle],
    ]),
    memberPermissionPolicies: permissionGrantsToFirewallPolicies(
      args.snapshot.memberRules,
    ),
  });
  const state = customConnectorRuntimeExecutionState({
    context,
    connectorId: target.customConnectorId,
  });
  const resolvedTarget = context.targets.find((candidate) => {
    return (
      candidate.kind === "custom" &&
      candidate.customConnectorId === target.customConnectorId
    );
  });
  if (!state || resolvedTarget?.kind !== "custom") {
    return customUnresolvedResult(target, "runtime-configuration-unavailable");
  }
  return {
    target,
    state: "available" as const,
    firewall: {
      ...state.firewall,
      sourceId: accountResolution.account.connectorId,
    },
    networkPolicy: state.networkPolicy,
    baseUrlVars: { ...resolvedTarget.baseUrlVars },
    accountBinding: {
      connectionId: accountResolution.account.connectorId,
      baseUrlVars: { ...resolvedTarget.baseUrlVars },
    },
    ...nextMemberPermissionSync(
      args.snapshot.memberRules,
      customConnectorInternalName(target.customConnectorId),
    ),
  };
}

function connectorAccountRequests(
  registrations: readonly ConnectorRuntimeTargetRegistration[],
  snapshot: ConnectorRuntimeLookup,
  unavailableTargets: ReadonlySet<string>,
): readonly ConnectorAccountResolutionRequest[] {
  return registrations.flatMap((registration) => {
    return registration.kind === "builtin" &&
      snapshot.connectors.has(registration.connectorSlug) &&
      !unavailableTargets.has(connectorRuntimeTargetKey(registration)) &&
      registration.sourceId !== undefined
      ? [
          {
            target: {
              kind: "builtin" as const,
              connectorSlug: registration.connectorSlug,
            },
            selection: {
              kind: "exact" as const,
              sourceId: registration.sourceId,
            },
          },
        ]
      : [];
  });
}

function resolveBuiltinTarget(args: {
  readonly registration: BuiltinRuntimeTargetRegistration;
  readonly scope: ConnectorRuntimeScope;
  readonly snapshot: ConnectorRuntimeLookup | undefined;
  readonly accounts: ReturnType<typeof connectorAccountResolutionsFromRows>;
  readonly refreshes: ReadonlyMap<
    string,
    Awaited<ReturnType<typeof readActiveNetworkPolicyRefreshes$.write>>[number]
  >;
}): ResolvedConnectorRuntimeTarget {
  const { registration, scope, snapshot } = args;
  const target = {
    kind: "builtin" as const,
    connectorSlug: registration.connectorSlug,
  };
  const accountResolution = args.accounts.get(
    connectorAccountTargetKey(target),
  );
  const credentialAccess =
    accountResolution?.kind === "resolved" && snapshot
      ? resolveBuiltinConnectorCredentialAccess({
          snapshot,
          stored: {
            authMethodId: accountResolution.account.authMethod,
            automaticAuthType: accountResolution.account.automaticAuthType,
            connectorId: accountResolution.account.connectorId,
            connectorSlug: registration.connectorSlug,
            orgId: scope.orgId,
            storageVersion: accountResolution.account.storageVersion,
            userId: scope.userId,
          },
        })
      : undefined;
  const refresh = args.refreshes.get(target.connectorSlug);
  const credentialResolution = builtinMcpCredentialResolution({
    snapshot,
    registration,
    credentialAvailable: credentialAccess?.kind === "ok",
  });
  return {
    kind: "builtin",
    ...(credentialResolution === undefined ? {} : { credentialResolution }),
    // A connector that left the catalog is treated as never authorized: the
    // Runner drops it, and a later catalog switch wakes the Run to restore it.
    result: !snapshot?.connectors.has(registration.connectorSlug)
      ? builtinAbsentResult(target)
      : refresh && credentialAccess?.kind === "ok"
        ? {
            target,
            state: "available",
            networkPolicy: refresh.networkPolicy,
            ...(registration.sourceId !== undefined
              ? {
                  accountBinding: {
                    connectionId: registration.sourceId,
                    baseUrlVars: { ...registration.baseUrlVars },
                  },
                }
              : {}),
            ...(refresh.nextRefreshAt
              ? { nextSyncAt: refresh.nextRefreshAt }
              : {}),
          }
        : builtinUnresolvedResult(target),
  };
}

interface ConnectorRuntimeTargetResolutionInput {
  readonly scope: ConnectorRuntimeScope;
  readonly targets: readonly ConnectorRuntimeTargetRegistration[];
}

type AllowedChatAccount = (
  slug: string,
) => ConnectorCheckChatAccount | undefined;

interface DiagnosticRuntimeContext {
  readonly workspaceMcpOnly: boolean;
  readonly includeRunAccount: boolean;
  readonly builtinCatalogSelection?: ConnectorExecutionRuntimeSelection;
}

const selectChatRuntimeAccounts$ = command(
  async (
    { get },
    args: ConnectorRuntimeTargetResolutionInput,
    diagnostic: boolean,
  ) => {
    const db = get(db$);
    const targets =
      diagnostic ||
      (args.targets.length === 1 && args.targets[0]?.kind === "builtin")
        ? args.targets
        : undefined;
    const memberRules = await db
      .select(memberConnectorPermissionColumns())
      .from(connectorPermissionGrants)
      .where(
        and(
          activeMemberConnectorPermissionCondition(args.scope, nowDate()),
          targets &&
            connectorAccountTargetCondition(targets, connectorPermissionGrants),
        ),
      );
    const unavailableTargets = new Set<string>();
    const read = chatConnectorExecutionReadPlan(
      {
        ...args.scope,
        kind: "run",
      },
      targets,
    ).as("chat_execution_accounts");
    const execution = chatConnectorExecutionFromRows(
      await db.select().from(read),
    );
    const selected = new Map(
      execution.selections.map((selection) => {
        return [
          connectorAccountTargetKey(selection.target),
          selection.connectionId,
        ];
      }),
    );
    args = {
      ...args,
      targets: args.targets.map((target) => {
        const connectionId = selected.get(connectorRuntimeTargetKey(target));
        if (!connectionId) {
          unavailableTargets.add(connectorRuntimeTargetKey(target));
          return target;
        }
        return { ...target, sourceId: connectionId };
      }),
    };
    return { ...args, memberRules, unavailableTargets };
  },
);

const loadBuiltinRuntimeCatalog$ = command(
  async (
    { get },
    builtinConnectorSlugs: readonly string[],
    builtinCatalogSelection?: ConnectorExecutionRuntimeSelection,
  ) => {
    if (builtinConnectorSlugs.length > 0 && !builtinCatalogSelection) {
      const db = get(db$);
      const plan = connectorRuntimeSlugSelectionReadPlan({
        connectorSlugs: builtinConnectorSlugs,
      });
      const rows = await db
        .select(plan.columns)
        .from(connectorCatalog)
        .leftJoin(connectorCatalogEntries, plan.join)
        .where(currentCatalogSchema);
      builtinCatalogSelection = connectorRuntimeSlugSelectionFromRows(
        plan.selection,
        rows,
      );
    }
    const catalogBuiltinConnectorSlugs = builtinConnectorSlugs.filter(
      (connectorSlug) => {
        return builtinCatalogSelection?.connectors.has(connectorSlug);
      },
    );
    if (catalogBuiltinConnectorSlugs.length < builtinConnectorSlugs.length) {
      L.warn("Registered connector runtime targets have no catalog entry", {
        connectorSlugs: builtinConnectorSlugs.filter((connectorSlug) => {
          return !builtinCatalogSelection?.connectors.has(connectorSlug);
        }),
      });
    }
    return {
      builtinCatalogSelection,
      catalogBuiltinConnectorSlugs,
    };
  },
);

const resolveBuiltinRuntimeRouting$ = command(
  async (
    { get },
    args: {
      readonly scope: ConnectorRuntimeScope;
      readonly targets: readonly ConnectorRuntimeTargetRegistration[];
      readonly snapshot: ConnectorRuntimeLookup;
      readonly unavailableTargets: ReadonlySet<string>;
      readonly includeRunAccount: boolean;
    },
  ) => {
    // These are exact IDs from live Chat selection. Resolve identity and
    // routing from the same version of each selected account.
    const plan = connectorAccountResolutionReadPlan({
      ...args.scope,
      requests: connectorAccountRequests(
        args.targets,
        args.snapshot,
        args.unavailableTargets,
      ),
    });
    const rows = plan.exactWhere
      ? await get(db$)
          .select({
            ...plan.columns,
            ...builtinRuntimeValueColumns(args.scope),
            ...(args.includeRunAccount
              ? {
                  inspection: {
                    displayName: connectors.displayName,
                    externalId: connectors.externalId,
                    externalUsername: connectors.externalUsername,
                    externalEmail: connectors.externalEmail,
                    reconnectReason: connectors.reconnectReason,
                  },
                }
              : {}),
          })
          .from(connectors)
          .where(plan.exactWhere)
      : [];
    const resolutions = connectorAccountResolutionsFromRows({
      requests: plan.requests,
      exactRows: rows,
      defaultRows: [],
    });
    const accounts = new Map(
      rows.map((row) => {
        return [row.connectorId, row];
      }),
    );
    const invalidTargets = new Set<string>();
    const targets = args.targets.map((registration) => {
      if (registration.kind !== "builtin") {
        return registration;
      }
      const account = resolutions.get(connectorRuntimeTargetKey(registration));
      if (account?.kind !== "resolved") {
        return registration;
      }
      const method = getConnectorRuntimeMethod({
        snapshot: args.snapshot,
        connectorSlug: registration.connectorSlug,
        authMethodId: account.account.authMethod,
      });
      if (!method) {
        return registration;
      }
      const values = accounts.get(account.account.connectorId);
      const configuration =
        values &&
        resolveBuiltinRuntimeConfiguration(
          method,
          values,
          args.snapshot.serverFirewalls,
        );
      if (!configuration || "reason" in configuration) {
        invalidTargets.add(connectorRuntimeTargetKey(registration));
        return registration;
      }
      return { ...registration, baseUrlVars: configuration.baseUrlVars ?? {} };
    });
    // Project just the winning account after the firewall has selected an owner.
    function allowedChatAccount(
      connectorSlug: string,
    ): ConnectorCheckChatAccount | undefined {
      const target = { kind: "builtin" as const, connectorSlug };
      const resolution = resolutions.get(connectorAccountTargetKey(target));
      if (resolution?.kind !== "resolved") {
        return undefined;
      }
      const row = accounts.get(resolution.account.connectorId);
      if (!row?.inspection) {
        return undefined;
      }
      const { reconnectReason, ...identity } = row.inspection;
      const method = resolveStoredBuiltinConnectorRuntimeMethod({
        snapshot: args.snapshot,
        stored: {
          connectorSlug,
          connectorId: row.connectorId,
          authMethodId: row.authMethod,
        },
      });
      const fields = new Set([
        ...row.secretNames.map((name) => {
          return `secret:${name}`;
        }),
        ...Object.keys(row.variableValues).map((name) => {
          return `variable:${name}`;
        }),
      ]);
      return {
        kind: "available",
        target,
        connectionId: row.connectorId,
        authMethod: row.authMethod,
        ...identity,
        ...builtinAccountStatus(
          { ...row, reconnectReason },
          method,
          nowDate(),
          fields,
        ),
      };
    }
    return { targets, invalidTargets, resolutions, allowedChatAccount };
  },
);

const resolveConnectorRuntimeTargetStates$ = command(
  async (
    { set },
    args: ConnectorRuntimeTargetResolutionInput,
    diagnostic?: DiagnosticRuntimeContext,
  ) => {
    const selected = await set(
      selectChatRuntimeAccounts$,
      args,
      diagnostic !== undefined,
    );
    args = { ...args, targets: selected.targets };
    const { memberRules, unavailableTargets } = selected;
    const builtinConnectorSlugs = args.targets.flatMap((target) => {
      return target.kind === "builtin" ? [target.connectorSlug] : [];
    });
    const customRegistrations = args.targets.flatMap((target) => {
      return target.kind === "custom" ? [target] : [];
    });
    const { builtinCatalogSelection, catalogBuiltinConnectorSlugs } = await set(
      loadBuiltinRuntimeCatalog$,
      builtinConnectorSlugs,
      diagnostic?.builtinCatalogSelection,
    );
    const restrictGmail =
      catalogBuiltinConnectorSlugs.some(isGmailConnector) &&
      (diagnostic?.workspaceMcpOnly ??
        workspaceMcpOnly(
          await set(
            loadUserFeatureSwitchContext$,
            args.scope.orgId,
            args.scope.userId,
          ),
        ));
    const builtinRefreshes = builtinCatalogSelection
      ? await set(readActiveNetworkPolicyRefreshes$, {
          workspaceMcpOnly: restrictGmail,
          connectorSlugs: catalogBuiltinConnectorSlugs,
          snapshot: builtinCatalogSelection,
          memberRules,
        })
      : [];
    let builtinAccountResolutions: ReturnType<
      typeof connectorAccountResolutionsFromRows
    > = new Map();
    let allowedChatAccount: AllowedChatAccount | undefined;
    if (builtinCatalogSelection) {
      const routing = await set(resolveBuiltinRuntimeRouting$, {
        includeRunAccount: diagnostic?.includeRunAccount === true,
        ...args,
        snapshot: builtinCatalogSelection,
        unavailableTargets,
      });
      if (diagnostic?.includeRunAccount) {
        allowedChatAccount = routing.allowedChatAccount;
      }
      builtinAccountResolutions = routing.resolutions;
      args = { ...args, targets: routing.targets };
      for (const key of routing.invalidTargets) {
        unavailableTargets.add(key);
      }
    }
    const customSnapshot =
      customRegistrations.length > 0
        ? await set(loadCustomSnapshot$, {
            scope: args.scope,
            registrations: customRegistrations,
            memberRules,
          })
        : undefined;
    const builtinBySlug = new Map(
      builtinRefreshes.map((refresh) => {
        return [refresh.connectorSlug, refresh] as const;
      }),
    );

    const resolvedTargets: ResolvedConnectorRuntimeTarget[] = [];
    for (const registration of args.targets) {
      if (unavailableTargets.has(connectorRuntimeTargetKey(registration))) {
        resolvedTargets.push(
          registration.kind === "builtin"
            ? {
                kind: "builtin",
                result: builtinAbsentResult({
                  kind: "builtin",
                  connectorSlug: registration.connectorSlug,
                }),
              }
            : {
                kind: "custom",
                result: customAbsentResult({
                  kind: "custom",
                  customConnectorId: registration.customConnectorId,
                }),
                customSnapshot: undefined,
              },
        );
        continue;
      }
      if (registration.kind === "custom") {
        if (!customSnapshot) {
          throw new Error("Custom connector runtime snapshot is unavailable");
        }
        resolvedTargets.push({
          kind: "custom",
          result: await resolveCustomTarget({
            customConnectorId: registration.customConnectorId,
            snapshot: customSnapshot,
          }),
          customSnapshot: customSnapshot.customTargets.get(
            registration.customConnectorId,
          ),
        });
        continue;
      }
      resolvedTargets.push(
        resolveBuiltinTarget({
          registration,
          scope: args.scope,
          snapshot: builtinCatalogSelection,
          accounts: builtinAccountResolutions,
          refreshes: builtinBySlug,
        }),
      );
    }
    logResolvedConnectorRuntimeTargets(args.targets, resolvedTargets);
    return { resolvedTargets, allowedChatAccount };
  },
);
function logResolvedConnectorRuntimeTargets(
  targets: readonly ConnectorRuntimeTargetRegistration[],
  resolvedTargets: readonly ResolvedConnectorRuntimeTarget[],
): void {
  const stateCounts = { available: 0, absent: 0, unresolved: 0 };
  for (const target of resolvedTargets) {
    stateCounts[target.result.state] += 1;
  }
  L.debug("Resolved connector runtime targets", {
    targetCount: targets.length,
    builtinTargetCount: targets.filter((target) => {
      return target.kind === "builtin";
    }).length,
    customTargetCount: targets.filter((target) => {
      return target.kind === "custom";
    }).length,
    availableCount: stateCounts.available,
    absentCount: stateCounts.absent,
    unresolvedCount: stateCounts.unresolved,
  });
}

export const resolveConnectorRuntimeTargets$ = command(
  async (
    { set },
    args: ConnectorRuntimeTargetResolutionInput,
  ): Promise<readonly ConnectorRuntimeSyncResult[]> => {
    const { resolvedTargets } = await set(
      resolveConnectorRuntimeTargetStates$,
      args,
    );
    return resolvedTargets.map((target) => {
      return target.result;
    });
  },
);

function diagnosticCustomCredentialResolution(
  result: Extract<
    ConnectorRuntimeSyncResult,
    {
      readonly target: { readonly kind: "custom" };
      readonly state: "available";
    }
  >,
): "network-boundary" | "none" {
  return result.firewall.firewall.apis.some((api) => {
    return authResolvesAtNetworkBoundary(api.auth);
  })
    ? "network-boundary"
    : "none";
}

export const resolveConnectorRuntimeDiagnosticTargets$ = command(
  async (
    { set },
    args: ConnectorRuntimeTargetResolutionInput,
    diagnostic: DiagnosticRuntimeContext,
  ): Promise<{
    readonly runtimes: readonly ConnectorRuntimeDiagnosticResult[];
    readonly allowedChatAccount?: AllowedChatAccount;
  }> => {
    if (args.targets.length === 0) {
      return { runtimes: [] };
    }
    const { resolvedTargets, allowedChatAccount } = await set(
      resolveConnectorRuntimeTargetStates$,
      args,
      diagnostic,
    );
    const runtimes = resolvedTargets.map((resolved) => {
      if (resolved.kind === "builtin") {
        const { result } = resolved;
        if (result.state !== "available") {
          return result;
        }
        return {
          target: result.target,
          state: result.state,
          networkPolicy: result.networkPolicy,
          ...(result.accountBinding
            ? { baseUrlVars: result.accountBinding.baseUrlVars }
            : {}),
          ...(resolved.credentialResolution !== undefined
            ? {
                credentialResolution: resolved.credentialResolution,
              }
            : {}),
        };
      }
      const { result } = resolved;
      if (result.state !== "available") {
        return result;
      }
      if (!resolved.customSnapshot) {
        throw new Error(
          `Missing custom connector diagnostic metadata: ${result.target.customConnectorId}`,
        );
      }
      return {
        target: result.target,
        state: result.state,
        label: resolved.customSnapshot.connector.displayName,
        credentialResolution: diagnosticCustomCredentialResolution(result),
        apis: result.firewall.firewall.apis.map((api) => {
          return {
            base: api.base,
            usesAwsSigv4: api.auth.awsSigv4 !== undefined,
            permissions: (api.permissions ?? []).map((permission) => {
              return { name: permission.name, rules: [...permission.rules] };
            }),
          };
        }),
        networkPolicy: result.networkPolicy,
      };
    });
    return { runtimes, allowedChatAccount };
  },
);
