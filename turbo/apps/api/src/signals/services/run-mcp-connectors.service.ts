import { organizationAuthContext$ } from "../auth/auth-context";
import {
  chatConnectorExecutionReadPlan,
  chatConnectorExecutionFromRows,
} from "./chat-connector-execution";
import {
  workspaceMcpService,
  workspaceMcpOnly,
  canForwardGmail,
} from "./google-workspace-access";
import { isOriginalGoogleOAuthClient } from "./connector-oauth-request.service";
import { createUserFeatureSwitchContext } from "./feature-switches.service";
import { customConnectorVisibleTo } from "./custom-connector-access";
import { computed, type Computed } from "ccstate";
import type { McpConnector } from "@okouai/api-contracts/contracts/mcp-connectors";
import {
  connectorAccountTargetKey,
  type ConnectorAccountConnection,
} from "@okouai/api-contracts/contracts/connector-accounts";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { orgCustomConnectorOauthConfigs } from "@okouai/db/schema/org-custom-connector-oauth-config";
import { orgCustomConnectors } from "@okouai/db/schema/org-custom-connector";
import { connectors } from "@okouai/db/runtime/connector";
import { and, eq, gt, inArray, isNull, or, sql } from "drizzle-orm";
import { pgTextDecoder } from "../../lib/db-structured-result";
import { connectorPermissionGrants as grants } from "@okouai/db/schema/connector-permission-grant";
import { permissionGrantsToFirewallPolicies } from "@okouai/connectors/firewall-metadata/policy";
import {
  allowedMcpTools,
  needsGmailAttachmentCheck,
} from "./connector-tool-policy";
import { productAllowsTool } from "@okouai/connectors/connector-catalog/artifacts/tool-policy";

import { db$, type ReadonlyDb } from "../external/db";
import { createImmutableConnectorRuntimeSelection } from "./connector-catalog-entries.service";
import { nowDate } from "../../lib/time";
import { getConnectorRuntimeConnector } from "./connector-catalog-runtime.service";
import { builtinConnectorCredentialStatusWithMethod } from "./connector-credential-status.service";
import { builtinConnectorCredentialStorageIsCompatible } from "./builtin-connector-credential-access.service";
import { resolveBuiltinRuntimeConfiguration } from "./builtin-connector-runtime-configuration";
import { builtinRuntimeValueColumns } from "./builtin-connector-runtime-values";
import {
  customConnectorExecutionDefinitionSelection,
  customConnectorExecutionOAuthSelection,
} from "./custom-connector-definition-selection";
import { currentCustomConnectorStoredValues } from "./custom-connector-credential-access.service";
import { parseCustomMcpEndpoint } from "./custom-mcp-endpoint";
import { connectorAccountsByIds } from "./connector-account-lifecycle.service";
import {
  customConnectorDefinitionForRun,
  customConnectorIsConnected,
  customConnectorMissingRequiredFieldKeys,
} from "./custom-connector.service";

type McpRuntimeConnector = Omit<
  McpConnector,
  | "connectionStatus"
  | "reconnectReason"
  | "missingRequiredFields"
  | "configuredFieldKeys"
>;

interface RunMcpConnectorScope {
  readonly orgId: string;
  readonly userId: string;
  readonly runId: string;
  readonly customAccounts: ReadonlyMap<string, string>;
  readonly builtinAccounts: ReadonlyMap<string, string>;
}

async function readToolOverrides(
  db: ReadonlyDb,
  { orgId, userId }: RunMcpConnectorScope,
  slugs: string[],
) {
  if (!slugs.length) {
    return null;
  }
  const rows = await db
    .select({
      connectorSlug: sql`${grants.connectorSlug}`.mapWith(pgTextDecoder),
      permission: grants.permission,
      action: grants.action,
    })
    .from(grants)
    .where(
      and(
        eq(grants.orgId, orgId),
        eq(grants.userId, userId),
        inArray(grants.connectorSlug, slugs),
        or(isNull(grants.expiresAt), gt(grants.expiresAt, nowDate())),
      ),
    );
  return permissionGrantsToFirewallPolicies(rows);
}

function builtinMcpAccounts(scope$: Computed<Promise<RunMcpConnectorScope>>) {
  return computed(async (get) => {
    const args = await get(scope$);
    const { builtinAccounts } = args;
    if (builtinAccounts.size === 0) {
      return [];
    }
    const rows = await get(db$)
      .select({
        id: connectors.id,
        slug: connectors.connectorSlug,
        authMethod: connectors.authMethod,
        oauthClientId: connectors.oauthClientId,
        automaticAuthType: connectors.automaticAuthType,
        storageVersion: connectors.storageVersion,
        needsReconnect: connectors.needsReconnect,
        tokenExpiresAt: connectors.tokenExpiresAt,
        ...builtinRuntimeValueColumns(args),
      })
      .from(activeAgentRuns)
      .innerJoin(
        connectors,
        and(
          eq(connectors.orgId, args.orgId),
          eq(connectors.userId, args.userId),
          inArray(connectors.id, [...builtinAccounts.values()]),
        ),
      )
      .where(
        and(
          eq(activeAgentRuns.runId, args.runId),
          eq(activeAgentRuns.orgId, args.orgId),
          eq(activeAgentRuns.userId, args.userId),
        ),
      );
    return rows.flatMap((row) => {
      if (
        row.slug === "gmail" &&
        !isOriginalGoogleOAuthClient(row.oauthClientId)
      ) {
        return [];
      }
      return row.slug !== null && builtinAccounts.get(row.slug) === row.id
        ? [{ ...row, slug: row.slug }]
        : [];
    });
  });
}

function builtinMcpConnectors(
  scope$: Computed<Promise<RunMcpConnectorScope>>,
): Computed<Promise<readonly McpRuntimeConnector[]>> {
  const admitted$ = builtinMcpAccounts(scope$);
  const features$ = createUserFeatureSwitchContext(scope$);
  const catalogRequest$ = computed(async (get) => {
    const admitted = await get(admitted$);
    return admitted.length === 0
      ? null
      : {
          requestedConnectorSlugs: admitted.map((row) => {
            return row.slug;
          }),
        };
  });
  const catalog$ = createImmutableConnectorRuntimeSelection(catalogRequest$);
  return computed(async (get) => {
    const snapshot = await get(catalog$);
    if (!snapshot) {
      return [];
    }
    const admitted = await get(admitted$);
    // Reuse the Run's connector list for CLI hints. No tool input is needed
    // to list tools, choose a server, or call an already allowed tool.
    const restricted = admitted.flatMap(({ slug }) => {
      return getConnectorRuntimeConnector(snapshot, slug)?.services.some(
        (service) => {
          return service.toolPermissions !== undefined;
        },
      )
        ? [slug]
        : [];
    });
    const googleFeatures = admitted.some(({ slug }) => {
      return slug === "gmail" || workspaceMcpService(slug) !== undefined;
    })
      ? await get(features$)
      : undefined;
    const remediation =
      googleFeatures !== undefined && workspaceMcpOnly(googleFeatures);
    const overrides = await readToolOverrides(
      get(db$),
      await get(scope$),
      restricted,
    );
    // An admitted account whose connector left the catalog is omitted below,
    // as if it had never been authorized.
    return admitted.flatMap((row): McpRuntimeConnector[] => {
      if (
        workspaceMcpService(row.slug) &&
        (!googleFeatures || !workspaceMcpOnly(googleFeatures, row.slug))
      ) {
        return [];
      }
      const connector = getConnectorRuntimeConnector(snapshot, row.slug);
      const runtimeMethod = connector?.methods.get(row.authMethod);
      // Filter expected unavailable capabilities before resolving credentials.
      // Neither a current default nor another available method can replace this
      // exact account admitted to the Run.
      if (
        connector === undefined ||
        !connector.services.length ||
        runtimeMethod?.executable !== true ||
        !builtinConnectorCredentialStorageIsCompatible({
          runtimeMethod,
          automaticAuthType: row.automaticAuthType,
          storageVersion: row.storageVersion,
        })
      ) {
        return [];
      }
      const configuration = resolveBuiltinRuntimeConfiguration(
        runtimeMethod,
        row,
        snapshot.serverFirewalls,
      );
      if ("reason" in configuration) {
        return [];
      }
      const runtimeAvailable =
        builtinConnectorCredentialStatusWithMethod({
          method: runtimeMethod.method,
          automaticAuthType: row.automaticAuthType,
          storedNeedsReconnect: row.needsReconnect,
          tokenExpiresAt: row.tokenExpiresAt,
          now: nowDate(),
        }) === "available";
      return connector.services.map((mcp): McpRuntimeConnector => {
        const rules = overrides?.[row.slug]?.policies;
        const forward = canForwardGmail(row.slug, mcp, googleFeatures, rules);
        return {
          target: { kind: "builtin", connectorSlug: row.slug },
          server: mcp.id,
          ...(mcp.toolPermissions
            ? {
                toolPermissions: {
                  presets: Object.keys(mcp.toolPermissions)
                    .filter((name) => {
                      return (
                        productAllowsTool(row.slug, name, {
                          enabled: forward,
                          endpoint: mcp.endpoint,
                        }) &&
                        !(
                          remediation &&
                          needsGmailAttachmentCheck(row.slug, name)
                        )
                      );
                    })
                    .sort(),
                  allowed: [
                    ...allowedMcpTools(
                      row.slug,
                      mcp.toolPermissions,
                      rules,
                      remediation,
                    ),
                    ...(forward ? ["forward"] : []),
                  ].sort(),
                },
              }
            : {}),
          connectionId: row.id,
          slug: row.slug,
          displayName: connector.catalogConnector.label,
          transport: mcp.transport,
          endpoint: mcp.endpoint,
          runtimeAvailable,
        };
      });
    });
  });
}

function runMcpAccountMetadata(
  scope$: Computed<Promise<RunMcpConnectorScope>>,
) {
  const accountScope$ = computed(async (get) => {
    const args = await get(scope$);
    return {
      orgId: args.orgId,
      userId: args.userId,
      connectionIds: [
        ...args.builtinAccounts.values(),
        ...args.customAccounts.values(),
      ],
    };
  });
  const accounts$ = connectorAccountsByIds(accountScope$);
  return computed(async (get) => {
    return new Map(
      (await get(accounts$)).map((account) => {
        return [account.id, account];
      }),
    );
  });
}

function withAccountMetadata(
  connector: McpRuntimeConnector,
  account: ConnectorAccountConnection | undefined,
): McpConnector {
  // A successful exact-ID read can establish deletion. Keep the Run's
  // admitted identity and existing runtime result, including no-auth MCP.
  if (!account) {
    return {
      ...connector,
      connectionStatus: "reconnect-required",
      reconnectReason: "account_unavailable",
      missingRequiredFields: [],
      configuredFieldKeys: [],
    };
  }
  if (
    connectorAccountTargetKey(account.target) !==
    connectorAccountTargetKey(connector.target)
  ) {
    throw new Error(
      "Run MCP account target does not match its admitted connector",
    );
  }
  return {
    ...connector,
    connectionStatus: account.connectionStatus,
    reconnectReason: account.reconnectReason,
    missingRequiredFields: account.missingRequiredFields,
    configuredFieldKeys: account.configuredFieldKeys,
  };
}

function runCustomMcpScope(scope$: Computed<Promise<RunMcpConnectorScope>>) {
  return computed(async (get) => {
    const args = await get(scope$);
    return {
      orgId: args.orgId,
      userId: args.userId,
      runId: args.runId,
      memberConnectorIdsByCustomConnectorId: args.customAccounts,
      connectorIds: [...args.customAccounts.keys()],
    };
  });
}

function customMcpDefinitions(
  customScope$: ReturnType<typeof runCustomMcpScope>,
) {
  return computed(async (get) => {
    const args = await get(customScope$);
    const { connectorIds } = args;
    if (connectorIds.length === 0) {
      return [];
    }
    const rows = await get(db$)
      .select({
        connector: {
          ...customConnectorExecutionDefinitionSelection(),
          orgId: orgCustomConnectors.orgId,
        },
        oauthConfig: customConnectorExecutionOAuthSelection(),
      })
      .from(activeAgentRuns)
      .innerJoin(
        orgCustomConnectors,
        and(
          eq(orgCustomConnectors.orgId, activeAgentRuns.orgId),
          customConnectorVisibleTo(activeAgentRuns.userId),
          inArray(orgCustomConnectors.id, connectorIds),
        ),
      )
      .leftJoin(
        orgCustomConnectorOauthConfigs,
        and(
          eq(
            orgCustomConnectorOauthConfigs.connectorId,
            orgCustomConnectors.id,
          ),
          eq(orgCustomConnectorOauthConfigs.orgId, orgCustomConnectors.orgId),
        ),
      )
      .where(
        and(
          eq(activeAgentRuns.runId, args.runId),
          eq(activeAgentRuns.orgId, args.orgId),
          eq(activeAgentRuns.userId, args.userId),
          eq(orgCustomConnectors.enabled, true),
          eq(orgCustomConnectors.mcpTransport, "streamable-http"),
        ),
      )
      .orderBy(orgCustomConnectors.slug);
    return rows.flatMap(({ connector, oauthConfig }) => {
      const definition = customConnectorDefinitionForRun(
        connector,
        oauthConfig,
      );
      if (
        definition?.kind !== "mcp" ||
        "error" in parseCustomMcpEndpoint(definition.endpoint)
      ) {
        return [];
      }
      return [definition];
    });
  });
}

function runMcpConnectorList(
  scope$: Computed<Promise<RunMcpConnectorScope>>,
): Computed<Promise<readonly McpConnector[]>> {
  const builtin$ = builtinMcpConnectors(scope$);
  const customScope$ = runCustomMcpScope(scope$);
  const customDefinitions$ = customMcpDefinitions(customScope$);
  const storageScope$ = computed(async (get) => {
    const args = await get(customScope$);
    const rows = await get(customDefinitions$);
    const definitions = rows.flatMap((connector) => {
      return connector.authMode === "none"
        ? []
        : [
            {
              id: connector.id,
              authMode: connector.authMode,
              storageVersion: connector.storageVersion,
            },
          ];
    });
    return {
      orgId: args.orgId,
      userId: args.userId,
      definitions,
      memberConnectorIdsByCustomConnectorId:
        args.memberConnectorIdsByCustomConnectorId,
    };
  });
  const storage$ = currentCustomConnectorStoredValues(storageScope$);
  const enrich$ = runMcpAccountMetadata(scope$);

  return computed(async (get): Promise<readonly McpConnector[]> => {
    const builtin = await get(builtin$);
    const accounts = await get(enrich$);
    const enrich = (connector: McpRuntimeConnector): McpConnector => {
      return withAccountMetadata(
        connector,
        accounts.get(connector.connectionId),
      );
    };
    const { connectorIds, memberConnectorIdsByCustomConnectorId } =
      await get(customScope$);
    if (connectorIds.length === 0) {
      return builtin.map(enrich);
    }
    const rows = await get(customDefinitions$);
    const storage = await get(storage$);
    const custom = rows.map((connector): McpRuntimeConnector => {
      const connectionId = memberConnectorIdsByCustomConnectorId.get(
        connector.id,
      );
      if (connectionId === undefined) {
        throw new Error("Run MCP connector is missing its admitted account");
      }
      const access = storage.accesses.get(connector.id);
      if (connector.authMode !== "none" && !access) {
        throw new Error("Expected MCP connector credential access");
      }
      const valueMarkers = storage.values.flatMap((value) => {
        return value.connectorId === connector.id
          ? [
              {
                connectorId: connector.id,
                authMode: connector.authMode,
                storageVersion: connector.storageVersion,
                kind: value.kind,
                key: value.key,
              },
            ]
          : [];
      });
      const runtimeAvailable = customConnectorIsConnected({
        row: connector,
        connectedAccountId:
          connector.authMode === "none"
            ? connectionId
            : access?.kind === "current" && access.connected
              ? access.memberConnectorId
              : null,
        missingRequiredFields: customConnectorMissingRequiredFieldKeys({
          fields: connector.fields,
          markers: valueMarkers,
        }),
      });
      return {
        target: { kind: "custom", customConnectorId: connector.id },
        connectionId,
        slug: connector.slug,
        displayName: connector.displayName,
        transport: connector.transport,
        endpoint: connector.endpoint,
        runtimeAvailable,
      };
    });
    return [...builtin, ...custom].map(enrich);
  });
}

export const runMcpAuth$ = computed((get) => {
  const auth = get(organizationAuthContext$);
  if (auth.tokenType !== "agent") {
    throw new Error("Run MCP connector route requires agent authentication");
  }
  return auth;
});
export const runMcpScope$ = computed(async (get) => {
  const { orgId, userId, runId } = get(runMcpAuth$);
  const query = chatConnectorExecutionReadPlan({
    orgId,
    userId,
    kind: "run",
    runId,
  }).as("mcp_chat_accounts");
  const execution = chatConnectorExecutionFromRows(
    await get(db$).select().from(query),
  );
  const builtinAccounts = new Map<string, string>();
  const customAccounts = new Map<string, string>();
  for (const { target, connectionId } of execution.selections) {
    if (target.kind === "builtin") {
      builtinAccounts.set(target.connectorSlug, connectionId);
    } else {
      customAccounts.set(target.customConnectorId, connectionId);
    }
  }
  return { orgId, userId, runId, builtinAccounts, customAccounts };
});
const builtinMcpScope$ = computed(async (get) => {
  const scope = await get(runMcpScope$);
  return { ...scope, customAccounts: new Map<string, string>() };
});
export const runMcpConnectors$ = runMcpConnectorList(runMcpScope$);
export const builtinMcpConnectors$ = runMcpConnectorList(builtinMcpScope$);
