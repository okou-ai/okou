import { performance } from "node:perf_hooks";
import type {
  ConnectorAccountSelection,
  ConnectorAccountTarget,
} from "@okouai/api-contracts/contracts/connector-accounts";
import type { ConnectorSlug } from "@okouai/api-contracts/contracts/connector-identity";
import { isIntegrationManagedCustomConnectorProviderAdapter } from "@okouai/api-contracts/contracts/custom-connectors";
import {
  resolveBuiltinRuntimeConfiguration,
  type BuiltinRuntimeConfiguration,
  type BuiltinRuntimeValues,
  type BuiltinTargetTiming,
} from "./builtin-connector-runtime-configuration";
import { computed, type Computed } from "ccstate";

import { badRequestMessage } from "../../lib/error";
import { logger } from "../../lib/log";
import { now, nowDate } from "../../lib/time";
import { joinAll, safeSync } from "../utils";
import type {
  AgentRunContextSignals,
  BootstrapConnectorAccount,
  BootstrapConnectorObservation,
} from "./agent-run-context.signals";
import type {
  ApiDispatchTimingCollector,
  ApiDispatchTimingDimensions,
} from "./api-dispatch-timing.service";
import {
  type BuiltinConnectorCredentialAccess,
  resolveBuiltinConnectorCredentialAccess,
} from "./builtin-connector-credential-access.service";
import {
  connectorAccountTargetKey,
  connectorAccountTargetFromRow,
} from "./connector-account-resolution.service";
import {
  type ConnectorRuntimeMethod,
  type ConnectorExecutionRuntimeSelection,
  connectorScopeForRuntimeSnapshot,
  getConnectorRuntimeConnector,
} from "./connector-catalog-runtime.service";
import {
  builtinConnectorRuntimeCredentialStatusWithMethod,
  type ConnectorCredentialStatus,
} from "./connector-credential-status.service";
import {
  buildCustomConnectorRuntimeContext,
  type CustomConnectorRuntimeContext,
  type CustomConnectorRuntimeDataRows,
  loadEffectiveCustomConnectorPermissionBundle,
  resolveCustomConnectorBaseUrlVars,
} from "./connector-runtime-preparation.service";
import {
  customConnectorAccountAuthMethodIsCompatible,
  customConnectorCredentialAccesses,
} from "./custom-connector-credential-access.service";
import {
  CUSTOM_CONNECTOR_OAUTH_ACCESS_TOKEN_SECRET_NAME,
  CUSTOM_CONNECTOR_OAUTH_REFRESH_TOKEN_SECRET_NAME,
  customConnectorManualAuthReferencesMemberField,
  customConnectorMissingRequiredFieldKeys,
  customConnectorValueMarkerKey,
} from "./custom-connector.service";
import { countBucket } from "./dispatch-count-bucket";
import type { RunConnectorScope } from "./execution-connector-selection";
import type { ConnectorSourceSnapshot } from "./execution-connector-sources.service";
import { memberConnectorAccountAllowed } from "./member-connector-account-access";
import type { PickedThreadInputEvent } from "./thread-run-prompt/types";

const log = logger("api:thread-connected-accounts");

type DispatchTiming$ = Computed<ApiDispatchTimingCollector>;

export type ConnectedAccountsError = ReturnType<typeof badRequestMessage>;

type SelectedStoredConnectorAccount = Pick<
  StoredConnectorMaterializationSnapshotRow,
  | "connectorId"
  | "connectorSlug"
  | "userId"
  | "needsReconnect"
  | "externalEmail"
  | "displayName"
>;

function isConnectedAccountsError(
  value: unknown,
): value is ConnectedAccountsError {
  return typeof value === "object" && value !== null && "status" in value;
}

/** Connector accounts selected for one picked event's execution identity. */
export interface ConnectedAccounts {
  readonly connectorSelection$: Computed<
    Promise<RunConnectorSelection | ConnectedAccountsError>
  >;
  readonly connectorSnapshot$: Computed<
    Promise<RunConnectorContextSnapshot | ConnectedAccountsError>
  >;
  readonly threadSelections$: Computed<
    Promise<readonly ConnectorAccountSelection[]>
  >;
  readonly selectedStoredConnectorAccounts$: Computed<
    Promise<readonly SelectedStoredConnectorAccount[]>
  >;
}

/**
 * Selects the Chat's allowed connector accounts and materializes their runtime snapshot.
 */
export function createConnectedAccountsSignals(
  execution: AgentRunContextSignals,
  pickedEvent$: Computed<Promise<PickedThreadInputEvent | null>>,
  dispatchTiming$: DispatchTiming$,
): ConnectedAccounts {
  const inputs = createConnectorInputSignals(
    pickedEvent$,
    execution,
    dispatchTiming$,
  );
  const accounts = createThreadAccountSignals(inputs);
  const materialized = createConnectorMaterialization(
    execution,
    inputs,
    accounts,
  );
  return {
    connectorSelection$: materialized.connectorSelection$,
    connectorSnapshot$: materialized.connectorSnapshot$,
    threadSelections$: accounts.threadSelections$,
    selectedStoredConnectorAccounts$:
      materialized.selectedStoredConnectorAccounts$,
  };
}

function createConnectorMaterialization(
  execution: AgentRunContextSignals,
  inputs: ConnectorInputSignals,
  accounts: ThreadAccountSignals,
) {
  const prepared = createConnectorPreparationSignals(inputs, accounts);
  const storedRows = createStoredConnectorRowSignals(
    execution,
    accounts,
    prepared,
  );
  const stored = createStoredConnectorSnapshotSignals(inputs, storedRows);
  const customStorage = createCustomConnectorStorageSignals(
    execution,
    inputs,
    accounts,
  );
  const custom = createCustomConnectorContextSignals(
    execution,
    inputs,
    accounts,
    prepared,
    customStorage,
  );
  const { connectorInput$ } = inputs;
  const { preparation$ } = prepared;
  const { storedConnectorSnapshot$ } = stored;
  const { customConnectorContext$ } = custom;
  const connectorSnapshot$ = computed(
    async (
      get,
    ): Promise<RunConnectorContextSnapshot | ConnectedAccountsError> => {
      const { timing } = await get(connectorInput$);
      const startedAt = performance.now();
      return await (async () => {
        const [preparation, storedConnectorSnapshot, customConnectorContext] =
          await Promise.all([
            get(preparation$),
            get(storedConnectorSnapshot$),
            get(customConnectorContext$),
          ]);
        if (isConnectedAccountsError(preparation)) {
          return preparation;
        }
        if (isConnectedAccountsError(storedConnectorSnapshot)) {
          return storedConnectorSnapshot;
        }
        if (isConnectedAccountsError(customConnectorContext)) {
          return customConnectorContext;
        }
        return {
          storedConnectorSnapshot,
          customConnectorContext,
        };
      })().finally(() => {
        timing.recordDuration(
          "api_dispatch_prepare_context_load_connector_contexts",
          "nested",
          performance.now() - startedAt,
          now(),
        );
      });
    },
  );
  return {
    connectorSelection$: prepared.connectorSelection$,
    connectorSnapshot$,
    selectedStoredConnectorAccounts$: stored.selectedStoredConnectorAccounts$,
  };
}

type ConnectorInputSignals = ReturnType<typeof createConnectorInputSignals>;

function createChatAccountInputSignals(
  execution: Pick<AgentRunContextSignals, "connectors$">,
) {
  return computed(async (get) => {
    const snapshot = await get(execution.connectors$);
    const at = nowDate();
    return snapshot.connectorAccounts
      .filter((account) => {
        return memberConnectorAccountAllowed(account, at);
      })
      .sort((a, b) => {
        return (
          a.createdAt.getTime() - b.createdAt.getTime() ||
          a.connectorId.localeCompare(b.connectorId)
        );
      });
  });
}

function createConnectorInputSignals(
  pickedEvent$: Computed<Promise<PickedThreadInputEvent | null>>,
  execution: AgentRunContextSignals,
  dispatchTiming$: DispatchTiming$,
) {
  const connectorInput$ = computed(async (get) => {
    const [event, sources] = await Promise.all([
      get(pickedEvent$),
      get(execution.threadConnectorSources$),
    ]);
    if (!event) {
      throw new Error("Connected accounts require a picked event");
    }
    return {
      threadSelectionRows: sources?.selections ?? [],
      hasThreadSources: sources !== null,
      timing: get(dispatchTiming$),
    };
  });
  const effectiveAccounts$ = createChatAccountInputSignals(execution);
  const connectorScope$ = computed(async (get): Promise<RunConnectorScope> => {
    const { scope } = await get(execution.memberConnectorSelection$);
    const accounts = await get(effectiveAccounts$);
    const builtin = new Set(
      accounts.flatMap((row) => {
        return row.connectorSlug === null ? [] : [row.connectorSlug];
      }),
    );
    const custom = new Set(
      accounts.flatMap((row) => {
        return row.customConnectorId === null ? [] : [row.customConnectorId];
      }),
    );
    return {
      allowedConnectorSlugs: scope.allowedConnectorSlugs.filter((slug) => {
        return builtin.has(slug);
      }),
      allowedCustomConnectorIds: scope.allowedCustomConnectorIds.filter(
        (id) => {
          return custom.has(id);
        },
      ),
    };
  });
  const connectorCatalog$ = computed(
    async (get): Promise<RunConnectorCatalogSelection> => {
      const [scope, catalog] = await Promise.all([
        get(connectorScope$),
        get(execution.catalog$),
      ]);
      return runConnectorCatalogSelection(scope, catalog);
    },
  );
  const customConnectorDefinitions$ = computed(async (get) => {
    const { timing } = await get(connectorInput$);
    const startedAt = performance.now();
    return await (async () => {
      return await get(execution.customConnectorDefinitions$);
    })().finally(() => {
      timing.recordDuration(
        "api_dispatch_prepare_context_load_custom_connector_rows",
        "nested",
        performance.now() - startedAt,
        now(),
      );
    });
  });
  return {
    connectorInput$,
    connectorScope$,
    connectorCatalog$,
    customConnectorDefinitions$,
    effectiveAccounts$,
  };
}

type ThreadAccountSignals = ReturnType<typeof createThreadAccountSignals>;

function createThreadAccountSignals(inputs: ConnectorInputSignals) {
  const { connectorInput$, connectorScope$, effectiveAccounts$ } = inputs;
  const threadSelections$ = computed(
    async (get): Promise<readonly ConnectorAccountSelection[]> => {
      const { threadSelectionRows: rows, hasThreadSources } =
        await get(connectorInput$);
      if (!hasThreadSources) {
        return [];
      }
      const scope = await get(connectorScope$);
      return rows
        .map((row) => {
          return {
            connectionId: row.connectorId,
            target: connectorAccountTargetFromRow(row),
          };
        })
        .filter((selection) => {
          return runConnectorTargetIsAuthorized(scope, selection.target);
        });
    },
  );
  const selectedConnectionByTarget$ = computed(
    async (
      get,
    ): Promise<ReadonlyMap<string, string> | ConnectedAccountsError> => {
      const [input, selections, accountRows, scope] = await joinAll([
        get(connectorInput$),
        get(threadSelections$),
        get(effectiveAccounts$),
        get(connectorScope$),
      ]);
      if (!input.hasThreadSources) {
        return badRequestMessage("Chat thread is no longer available");
      }
      const byId = new Map(
        accountRows.map((row) => {
          return [row.connectorId, row];
        }),
      );
      const selected = new Map<string, string>();
      for (const selection of selections) {
        const row = byId.get(selection.connectionId);
        const key = connectorAccountTargetKey(selection.target);
        if (
          row !== undefined &&
          connectorAccountTargetKey(connectorAccountTargetFromRow(row)) ===
            key &&
          (row.customConnectorId === null ||
            (row.customDefinitionId !== null &&
              !isIntegrationManagedCustomConnectorProviderAdapter(
                row.providerAdapter,
              )))
        ) {
          selected.set(key, selection.connectionId);
        }
      }
      const defaults = new Map<string, string>();
      for (const row of accountRows) {
        const target = connectorAccountTargetFromRow(row);
        if (!runConnectorTargetIsAuthorized(scope, target)) {
          continue;
        }
        const key = connectorAccountTargetKey(target);
        if (!selected.has(key) && (!defaults.has(key) || row.isDefault)) {
          defaults.set(key, row.connectorId);
        }
      }
      for (const [key, connectionId] of defaults) {
        selected.set(key, connectionId);
      }
      return selected;
    },
  );
  return { threadSelections$, selectedConnectionByTarget$ };
}

type ConnectorPreparationSignals = ReturnType<
  typeof createConnectorPreparationSignals
>;

function createConnectorPreparationSignals(
  inputs: ConnectorInputSignals,
  accounts: ThreadAccountSignals,
) {
  const { connectorScope$, connectorCatalog$ } = inputs;
  const { selectedConnectionByTarget$ } = accounts;
  const connectorSelection$ = computed(
    async (get): Promise<RunConnectorSelection | ConnectedAccountsError> => {
      const [connectorCatalogSelection, selectedConnections] = await joinAll([
        get(connectorCatalog$),
        get(selectedConnectionByTarget$),
      ]);
      if (isConnectedAccountsError(selectedConnections)) {
        return selectedConnections;
      }
      const scope = await get(connectorScope$);
      const connectorScope =
        connectorCatalogSelection.kind === "scoped"
          ? connectorScopeForRuntimeSnapshot(
              scope,
              connectorCatalogSelection.selection,
            )
          : scope;
      return {
        connectorCatalogSelection,
        connectorScope,
        readyAt: performance.now(),
      };
    },
  );
  const preparation$ = computed(
    async (get): Promise<RunConnectorPreparation | ConnectedAccountsError> => {
      const selection = await get(connectorSelection$);
      if (isConnectedAccountsError(selection)) {
        return selection;
      }
      const { connectorCatalogSelection, connectorScope } = selection;
      if (connectorCatalogSelection.kind === "empty") {
        return { stored: null, custom: null };
      }
      const connectorCatalogSnapshot = connectorCatalogSelection.selection;
      // Thread runs always carry the Okou token, so MCP connectors stay allowed.
      const allowedConnectorSlugs = [
        ...new Set(connectorScope.allowedConnectorSlugs),
      ];
      return {
        stored:
          allowedConnectorSlugs.length === 0
            ? null
            : {
                allowedConnectorSlugs,
                connectorCatalogSnapshot,
              },
        custom:
          connectorScope.allowedCustomConnectorIds.length === 0
            ? null
            : {
                allowedCustomConnectorIds:
                  connectorScope.allowedCustomConnectorIds,
                connectorCatalogSnapshot,
              },
      };
    },
  );
  return { connectorSelection$, preparation$ };
}

type StoredConnectorRowSignals = ReturnType<
  typeof createStoredConnectorRowSignals
>;

function createStoredConnectorRowSignals(
  execution: Pick<AgentRunContextSignals, "connectors$">,
  accounts: ThreadAccountSignals,
  prepared: ConnectorPreparationSignals,
) {
  const { selectedConnectionByTarget$ } = accounts;
  const { preparation$ } = prepared;
  const storedConnectorRows$ = computed(
    async (
      get,
    ): Promise<readonly StoredConnectorMaterializationSnapshotRow[]> => {
      const bootstrap = await get(execution.connectors$);
      const byId = new Map(
        bootstrap.connectorSources.flatMap((result) => {
          return result.kind === "available"
            ? [[result.snapshot.source.sourceId, result.snapshot] as const]
            : [];
        }),
      );
      return bootstrap.connectorAccounts.flatMap((row) => {
        const source = byId.get(row.connectorId);
        return row.connectorSlug !== null && source
          ? [
              {
                ...row,
                connectorSlug: row.connectorSlug,
                secretNames: source.credentialNames,
                variableValues: source.variables,
              },
            ]
          : [];
      });
    },
  );
  const selectedStoredConnectorRows$ = computed(async (get) => {
    const [preparation, rows, selectedConnections] = await Promise.all([
      get(preparation$),
      get(storedConnectorRows$),
      get(selectedConnectionByTarget$),
    ]);
    if (isConnectedAccountsError(preparation)) {
      return preparation;
    }
    if (isConnectedAccountsError(selectedConnections)) {
      return selectedConnections;
    }
    const args = preparation.stored;
    if (!args) {
      return null;
    }
    const allowedById = new Map(
      allowedStoredConnectorRows(
        rows,
        args.allowedConnectorSlugs,
        args.connectorCatalogSnapshot,
        nowDate(),
      ).map((runtime) => {
        return [runtime.access.connectorId, runtime] as const;
      }),
    );
    const selectedIds = new Set(
      args.allowedConnectorSlugs.flatMap((connectorSlug) => {
        const id = selectedConnections.get(
          connectorAccountTargetKey({ kind: "builtin", connectorSlug }),
        );
        return id && allowedById.has(id) ? [id] : [];
      }),
    );
    return rows.flatMap((row) => {
      const runtime = selectedIds.has(row.connectorId)
        ? allowedById.get(row.connectorId)
        : undefined;
      return runtime
        ? [
            {
              stored: row,
              runtime,
              firewalls: args.connectorCatalogSnapshot.serverFirewalls,
            },
          ]
        : [];
    });
  });
  return { selectedStoredConnectorRows$ };
}

function createStoredConnectorSnapshotSignals(
  inputs: ConnectorInputSignals,
  storedRows: StoredConnectorRowSignals,
) {
  const { connectorInput$ } = inputs;
  const { selectedStoredConnectorRows$ } = storedRows;
  const storedConnectorSnapshot$ = computed(
    async (
      get,
    ): Promise<
      StoredConnectorMaterializationSnapshot | null | ConnectedAccountsError
    > => {
      const selected = await get(selectedStoredConnectorRows$);
      if (!selected || isConnectedAccountsError(selected)) {
        return selected;
      }
      return materializeStoredConnectorSnapshotRows(
        selected,
        (await get(connectorInput$)).timing,
      );
    },
  );
  const selectedStoredConnectorAccounts$ = computed(
    async (get): Promise<readonly SelectedStoredConnectorAccount[]> => {
      const snapshot = await get(storedConnectorSnapshot$);
      return snapshot && !isConnectedAccountsError(snapshot)
        ? snapshot.bindingSets.map(({ account }) => {
            return account;
          })
        : [];
    },
  );
  return { selectedStoredConnectorAccounts$, storedConnectorSnapshot$ };
}

type CustomConnectorStorageSignals = ReturnType<
  typeof createCustomConnectorStorageSignals
>;

function createCustomConnectorStorageSignals(
  execution: Pick<AgentRunContextSignals, "connectors$">,
  inputs: ConnectorInputSignals,
  accounts: ThreadAccountSignals,
) {
  const { connectorInput$, connectorScope$ } = inputs;
  const { selectedConnectionByTarget$ } = accounts;
  const customConnectorSources$ = computed(async (get) => {
    const [selectedConnections, scope] = await Promise.all([
      get(selectedConnectionByTarget$),
      get(connectorScope$),
    ]);
    const ids = new Set(
      isConnectedAccountsError(selectedConnections)
        ? []
        : scope.allowedCustomConnectorIds.flatMap((customConnectorId) => {
            const id = selectedConnections.get(
              connectorAccountTargetKey({ kind: "custom", customConnectorId }),
            );
            return id ? [id] : [];
          }),
    );
    const context = await get(execution.connectors$);
    return {
      sources: context.connectorSources.filter((result) => {
        const source =
          result.kind === "available" ? result.snapshot.source : result.source;
        return source.kind === "custom" && ids.has(source.sourceId);
      }),
      observation: context.observation,
      requestedCustomCount: scope.allowedCustomConnectorIds.length,
    };
  });
  const customConnectorSelectionRows$ = computed(
    async (get): Promise<readonly CustomConnectorSelectionRow[]> => {
      const { timing } = await get(connectorInput$);
      const startedAt = now();
      const result = await get(customConnectorSources$);
      const finishedAt = now();
      safeSync(() => {
        const dimensions = connectorContextTimingDimensions(result);
        timing.recordElapsed(
          "api_dispatch_prepare_context_load_custom_connector_value_rows",
          "nested",
          startedAt,
          finishedAt,
          dimensions,
        );
        recordConnectorContextObservation(
          timing,
          result.observation,
          dimensions,
        );
      });
      const projectionStartedAt = performance.now();
      const rows = result.sources.flatMap((source) => {
        return source.kind === "available"
          ? customConnectorSourceSelectionRows(source.snapshot)
          : [];
      });
      safeSync(() => {
        timing.recordDuration(
          "api_dispatch_prepare_context_project_custom_connector_value_rows",
          "nested",
          performance.now() - projectionStartedAt,
          now(),
          connectorContextTimingDimensions(result),
        );
      });
      return rows;
    },
  );
  return { customConnectorSelectionRows$ };
}

function createCustomConnectorContextSignals(
  execution: AgentRunContextSignals,
  inputs: ConnectorInputSignals,
  accounts: ThreadAccountSignals,
  prepared: ConnectorPreparationSignals,
  customStorage: CustomConnectorStorageSignals,
) {
  const { connectorInput$, customConnectorDefinitions$ } = inputs;
  const { selectedConnectionByTarget$ } = accounts;
  const { preparation$ } = prepared;
  const { customConnectorSelectionRows$ } = customStorage;
  const customConnectorContext$ = computed(
    async (
      get,
    ): Promise<CustomConnectorRuntimeContext | ConnectedAccountsError> => {
      const [preparation, connectors, storageRows, selectedConnections] =
        await Promise.all([
          get(preparation$),
          get(customConnectorDefinitions$),
          get(customConnectorSelectionRows$),
          get(selectedConnectionByTarget$),
        ]);
      if (isConnectedAccountsError(preparation)) {
        return preparation;
      }
      if (isConnectedAccountsError(selectedConnections)) {
        return selectedConnections;
      }
      if (!preparation.custom) {
        return emptyCustomConnectorRuntimeContext();
      }
      const { allowedCustomConnectorIds, connectorCatalogSnapshot } =
        preparation.custom;
      const allowedIds = new Set(allowedCustomConnectorIds);
      const rows = connectors.flatMap((connector) => {
        if (!allowedIds.has(connector.id)) {
          return [];
        }
        const row = customConnectorRuntimeRow({
          connector,
          storageRows,
          candidateId: selectedConnections.get(
            connectorAccountTargetKey({
              kind: "custom",
              customConnectorId: connector.id,
            }),
          ),
        });
        return customConnectorNewRunRowIsAdmissible(row) &&
          resolveCustomConnectorBaseUrlVars(row) !== undefined
          ? [row]
          : [];
      });
      const [bundleEntries, memberPermissionPolicies] = await Promise.all([
        Promise.all(
          rows.map(async (row) => {
            return [
              row.connector.id,
              await loadEffectiveCustomConnectorPermissionBundle({
                row,
                snapshot: connectorCatalogSnapshot,
              }),
            ] as const;
          }),
        ),
        get(execution.permissionPolicies$),
      ]);
      const permissionBundlesByConnectorId = new Map(bundleEntries);
      return (await get(connectorInput$)).timing.measureSync(
        "api_dispatch_prepare_context_build_custom_connector_firewalls",
        "nested",
        () => {
          // Active targets call the shared builder directly so credential loss
          // does not remove their pinned firewall. Only new runs apply the
          // admissibility gate above.
          return buildCustomConnectorRuntimeContext({
            rows,
            permissionBundlesByConnectorId,
            memberPermissionPolicies,
          });
        },
      );
    },
  );
  return { customConnectorContext$ };
}

/** The bootstrap connector catalog, explicit about an empty scope. */
function runConnectorCatalogSelection(
  scope: RunConnectorScope,
  catalog: ConnectorExecutionRuntimeSelection | null,
): RunConnectorCatalogSelection {
  if (
    scope.allowedConnectorSlugs.length === 0 &&
    scope.allowedCustomConnectorIds.length === 0
  ) {
    return { kind: "empty" };
  }
  if (!catalog) {
    throw new Error("Scoped connector catalog is missing from bootstrap");
  }
  return { kind: "scoped", selection: catalog };
}

interface CustomConnectorSelectionRow {
  readonly connection: Parameters<
    typeof customConnectorCredentialAccesses
  >[1][number];
  readonly values: CustomConnectorRuntimeDataRows[number]["values"];
}

function customConnectorSourceSelectionRows(
  snapshot: ConnectorSourceSnapshot,
): readonly CustomConnectorSelectionRow[] {
  const { source, connection, customBinding: binding } = snapshot;
  if (source.kind !== "custom" || !binding) {
    return [];
  }
  const base = {
    id: source.sourceId,
    customConnectorId: source.customConnectorId,
    storedAuthMethod: connection.authMethod,
    storedStorageVersion: connection.storageVersion,
    storedNeedsReconnect: connection.needsReconnect,
    tokenExpiresAt: connection.tokenExpiresAt,
    definitionAuthMethod: binding.definitionAuthMode,
    definitionMcpTransport: binding.definitionMcpTransport,
    definitionStorageVersion: binding.definitionStorageVersion,
    hasAccessToken: snapshot.credentialNames.includes(
      CUSTOM_CONNECTOR_OAUTH_ACCESS_TOKEN_SECRET_NAME,
    ),
    hasRefreshToken: snapshot.credentialNames.includes(
      CUSTOM_CONNECTOR_OAUTH_REFRESH_TOKEN_SECRET_NAME,
    ),
    hasAutomaticOAuthBinding: binding.hasAutomaticOAuthBinding,
  };
  // Saved values only count for a compatible auth method at the exact current
  // definition storage version; secrets never apply to unauthenticated access.
  const current =
    customConnectorAccountAuthMethodIsCompatible(
      binding.definitionAuthMode,
      connection.authMethod,
    ) && connection.storageVersion === binding.definitionStorageVersion;
  const values = current
    ? [
        ...(connection.authMethod === "none"
          ? []
          : snapshot.credentialNames.map((name) => {
              return {
                connectorId: source.customConnectorId,
                kind: "secret" as const,
                key: name,
              };
            })),
        ...Object.entries(snapshot.variables).map(([key, value]) => {
          return {
            connectorId: source.customConnectorId,
            kind: "variable" as const,
            key,
            value,
          };
        }),
      ]
    : [];
  return [{ connection: base, values }];
}

function emptyCustomConnectorRuntimeContext(): CustomConnectorRuntimeContext {
  return {
    firewalls: [],
    reservedSecretAliases: undefined,
    permissionPolicies: undefined,
    targets: [],
    customConnectorIdByFirewallName: {},
    customConnectorSourceIdByFirewallName: {},
  };
}

interface StoredConnectorRuntimeRow {
  readonly automaticAuthType: "none" | "oauth" | null;
  readonly access: BuiltinConnectorCredentialAccess;
  readonly connectorSlug: ConnectorSlug;
  readonly runtimeMethod: ConnectorRuntimeMethod;
  readonly isMcp: boolean;
  readonly mcpOnly: boolean;
  readonly needsReconnect: boolean;
  readonly tokenExpiresAt: Date | null;
}

interface StoredConnectorRuntimeRowCandidate {
  readonly automaticAuthType: "none" | "oauth" | null;
  readonly connectorId: string;
  readonly connectorSlug: string;
  readonly authMethod: string;
  readonly needsReconnect: boolean;
  readonly orgId: string;
  readonly storageVersion: number;
  readonly tokenExpiresAt: Date | null;
  readonly userId: string;
}

interface StoredConnectorMaterializationSnapshotRow
  extends
    StoredConnectorRuntimeRowCandidate,
    BuiltinRuntimeValues,
    Pick<BootstrapConnectorAccount, "externalEmail" | "displayName"> {}

export interface ConnectorEnvBindingSet extends BuiltinRuntimeConfiguration {
  readonly connectorSlug: ConnectorSlug;
  readonly account: SelectedStoredConnectorAccount;
  readonly secretNames: readonly string[];
  readonly isMcp: boolean;
  readonly mcpOnly: boolean;
}

export interface StoredConnectorMaterializationSnapshot {
  readonly bindingSets: readonly ConnectorEnvBindingSet[];
  readonly timing: BuiltinTargetTiming;
}

function allowedStoredConnectorRows(
  rows: readonly StoredConnectorRuntimeRowCandidate[],
  allowedConnectorSlugs: readonly ConnectorSlug[],
  snapshot: ConnectorExecutionRuntimeSelection,
  now: Date,
): readonly StoredConnectorRuntimeRow[] {
  const validRows = rows.flatMap((row) => {
    const accessResult = resolveBuiltinConnectorCredentialAccess({
      snapshot,
      stored: {
        automaticAuthType: row.automaticAuthType,
        authMethodId: row.authMethod,
        connectorId: row.connectorId,
        connectorSlug: row.connectorSlug,
        orgId: row.orgId,
        storageVersion: row.storageVersion,
        userId: row.userId,
      },
    });
    if (accessResult.kind !== "ok") {
      return [];
    }
    const { access } = accessResult;
    const connector = getConnectorRuntimeConnector(snapshot, row.connectorSlug);
    return [
      {
        access,
        connectorSlug: access.runtimeMethod.connectorSlug,
        automaticAuthType: row.automaticAuthType,
        runtimeMethod: access.runtimeMethod,
        isMcp: connector?.isMcp === true,
        mcpOnly: connector?.mcpOnly === true,
        needsReconnect: row.needsReconnect,
        tokenExpiresAt: row.tokenExpiresAt,
      },
    ];
  });
  return validRows.filter((row) => {
    return (
      allowedConnectorSlugs.includes(row.connectorSlug) &&
      storedConnectorRuntimeCredentialStatus(row, now) === "available"
    );
  });
}

function storedConnectorRuntimeCredentialStatus(
  row: StoredConnectorRuntimeRow,
  now: Date,
): ConnectorCredentialStatus {
  return builtinConnectorRuntimeCredentialStatusWithMethod({
    method: row.runtimeMethod.method,
    automaticAuthType: row.automaticAuthType,
    storedNeedsReconnect: row.needsReconnect,
    tokenExpiresAt: row.tokenExpiresAt,
    now,
  });
}

function materializeStoredConnectorSnapshotRows(
  entries: readonly {
    readonly stored: StoredConnectorMaterializationSnapshotRow;
    readonly runtime: StoredConnectorRuntimeRow;
    readonly firewalls: ConnectorExecutionRuntimeSelection["serverFirewalls"];
  }[],
  timing?: ApiDispatchTimingCollector,
): StoredConnectorMaterializationSnapshot | null {
  const startedAt = now();
  const result = safeSync(() => {
    const targetTiming = { metadataLookupMs: 0, baseUrlValidationMs: 0 };
    const bindingSets: ConnectorEnvBindingSet[] = [];
    for (const { stored, runtime, firewalls } of entries) {
      const configuration = resolveBuiltinRuntimeConfiguration(
        runtime.runtimeMethod,
        stored,
        firewalls,
        targetTiming,
      );
      if ("reason" in configuration) {
        log.warn("Connector excluded from Run admission", {
          connectorSlug: runtime.connectorSlug,
          sourceId: stored.connectorId,
          reason: configuration.reason,
        });
        continue;
      }
      bindingSets.push({
        ...configuration,
        account: stored,
        secretNames: stored.secretNames.filter((name) => {
          return configuration.runtimeBindings.some(({ source }) => {
            return source.kind === "connector-secret" && source.name === name;
          });
        }),
        connectorSlug: runtime.connectorSlug,
        isMcp: runtime.isMcp,
        mcpOnly: runtime.mcpOnly,
      });
    }
    return { bindingSets, timing: targetTiming };
  });
  if ("error" in result) {
    timing?.recordElapsed(
      "api_dispatch_prepare_context_materialize_stored_connector_snapshot",
      "nested",
      startedAt,
      now(),
      {
        stored_connector_candidate_count_bucket: countBucket(entries.length),
      },
    );
    throw result.error;
  }
  const snapshot = result.ok;
  timing?.recordElapsed(
    "api_dispatch_prepare_context_materialize_stored_connector_snapshot",
    "nested",
    startedAt,
    now(),
    {
      stored_connector_candidate_count_bucket: countBucket(entries.length),
      stored_connector_count_bucket: countBucket(snapshot.bindingSets.length),
      stored_connector_secret_count_bucket: countBucket(
        snapshot.bindingSets.reduce((count, entry) => {
          return count + entry.secretNames.length;
        }, 0),
      ),
    },
  );
  return snapshot;
}

function customConnectorRequiredMemberCredentialsAreComplete(
  row: CustomConnectorRuntimeDataRows[number],
): boolean {
  return (
    customConnectorMissingRequiredFieldKeys({
      fields: row.connector.fields,
      markers: row.values,
    }).length === 0
  );
}

function customConnectorNewRunRowIsAdmissible(
  row: CustomConnectorRuntimeDataRows[number],
): boolean {
  return (
    row.credentialAccess.kind === "current" &&
    row.credentialAccess.runtimeAvailable &&
    (row.connector.authMode !== "manual" ||
      customConnectorManualAuthReferencesMemberField(row.connector)) &&
    customConnectorRequiredMemberCredentialsAreComplete(row)
  );
}

function connectorContextTimingDimensions(args: {
  readonly observation: BootstrapConnectorObservation | undefined;
  readonly requestedCustomCount: number;
  readonly sources: readonly unknown[];
}): ApiDispatchTimingDimensions {
  const observation = args.observation;
  return {
    connector_context_schema: "shared_v2",
    connector_value_rows_semantics: "shared_context_wait_v1",
    connector_context_requested_custom_count_bucket: countBucket(
      args.requestedCustomCount,
    ),
    connector_context_candidate_custom_count_bucket: countBucket(
      args.sources.length,
    ),
    connector_context_observation: !observation
      ? "missing"
      : observation.foldedIntoPublication
        ? observation.materialize && observation.sources
          ? "folded"
          : "partial"
        : observation.query && observation.materialize && observation.sources
          ? "complete"
          : "partial",
    ...(observation
      ? {
          connector_context_returned_row_count_bucket: countBucket(
            observation.returnedRowCount,
          ),
          connector_context_account_count_bucket: countBucket(
            observation.accountCount,
          ),
          connector_context_custom_account_count_bucket: countBucket(
            observation.customAccountCount,
          ),
          connector_context_stored_value_count_bucket: countBucket(
            observation.storedValueCount,
          ),
          connector_context_pool_capture: observation.foldedIntoPublication
            ? "folded"
            : observation.acquisitions.length === 1
              ? "single"
              : observation.acquisitions.length === 0
                ? "missing"
                : "multiple",
        }
      : {}),
  };
}

function recordConnectorContextObservation(
  timing: ApiDispatchTimingCollector,
  observation: BootstrapConnectorObservation | undefined,
  dimensions: ApiDispatchTimingDimensions,
): void {
  if (!observation) {
    return;
  }
  const stages = [
    [
      "api_dispatch_prepare_context_connector_context_environment_query",
      observation.query,
    ],
    [
      "api_dispatch_prepare_context_connector_context_environment_materialize",
      observation.materialize,
    ],
    [
      "api_dispatch_prepare_context_connector_context_sources_materialize",
      observation.sources,
    ],
  ] as const;
  for (const [actionType, duration] of stages) {
    if (duration) {
      timing.recordDuration(
        actionType,
        "nested",
        duration.durationMs,
        duration.finishedAt,
        dimensions,
      );
    }
  }
  // This canonical statement should acquire exactly one client. Do not invent
  // zero wait or combine multiple acquisition intervals if coverage differs.
  const [acquisition] = observation.acquisitions;
  if (observation.acquisitions.length === 1 && acquisition) {
    timing.recordDuration(
      "api_dispatch_prepare_context_connector_context_pool_acquire",
      "nested",
      acquisition.durationMs,
      acquisition.finishedAt,
      { ...dimensions, connector_context_pool_acquire_path: acquisition.path },
    );
  }
}

export interface RunConnectorSelection {
  readonly connectorCatalogSelection: RunConnectorCatalogSelection;
  readonly connectorScope: RunConnectorScope;
  readonly readyAt: number;
}

export interface RunConnectorContextSnapshot {
  readonly storedConnectorSnapshot: StoredConnectorMaterializationSnapshot | null;
  readonly customConnectorContext: CustomConnectorRuntimeContext;
}

interface RunConnectorPreparation {
  readonly stored: {
    readonly allowedConnectorSlugs: readonly ConnectorSlug[];
    readonly connectorCatalogSnapshot: ConnectorExecutionRuntimeSelection;
  } | null;
  readonly custom: {
    readonly allowedCustomConnectorIds: readonly string[];
    readonly connectorCatalogSnapshot: ConnectorExecutionRuntimeSelection;
  } | null;
}

function runConnectorTargetIsAuthorized(
  scope: RunConnectorScope,
  target: ConnectorAccountTarget,
): boolean {
  // The scope already contains only validated slugs. Ignore stale identities.
  return target.kind === "builtin"
    ? scope.allowedConnectorSlugs.includes(target.connectorSlug)
    : scope.allowedCustomConnectorIds.includes(target.customConnectorId);
}

function customConnectorRuntimeRow(args: {
  readonly connector: CustomConnectorRuntimeDataRows[number]["connector"];
  readonly candidateId: string | undefined;
  readonly storageRows: readonly CustomConnectorSelectionRow[];
}): CustomConnectorRuntimeDataRows[number] {
  const { connector, candidateId } = args;
  const declaredFields = new Set(
    connector.fields.map(customConnectorValueMarkerKey),
  );
  const accesses = customConnectorCredentialAccesses(
    [connector],
    args.storageRows.map((row) => {
      return row.connection;
    }),
    new Map(candidateId ? [[connector.id, candidateId]] : []),
  );
  const credentialAccess = accesses.get(connector.id);
  if (!credentialAccess) {
    throw new Error("Expected custom connector credential access");
  }
  return {
    connector,
    credentialAccess,
    values:
      credentialAccess.kind === "current"
        ? args.storageRows.flatMap((row) => {
            return row.connection.id === credentialAccess.memberConnectorId
              ? row.values.filter((value) => {
                  return (
                    value.connectorId === connector.id &&
                    declaredFields.has(customConnectorValueMarkerKey(value))
                  );
                })
              : [];
          })
        : [],
  };
}

export type RunConnectorCatalogSelection =
  | { readonly kind: "empty" }
  | {
      readonly kind: "scoped";
      readonly selection: ConnectorExecutionRuntimeSelection;
    };
