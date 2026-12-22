import { initClient } from "@okouai/api-contracts/contracts/trpc-contract";
import type {
  ConnectorAuthMethodId,
  ConnectorSlug,
} from "@okouai/api-contracts/contracts/connector-identity";
import {
  CONNECTOR_ACCOUNT_LIST_MAX_LIMIT,
  connectorAccountsContract,
  type ConnectorAccountMutationIntent,
  type ConnectorAccountConnection,
  type ConnectorAccountInspectionResult,
  type ConnectorAccountSelection,
  type ConnectorAccountTarget,
} from "@okouai/api-contracts/contracts/connector-accounts";
import {
  connectedConnectorsContract,
  type ConnectedConnectors,
} from "@okouai/api-contracts/contracts/connected-connectors";
import {
  builtinConnectorManualGrantContract,
  builtinConnectorsSearchContract,
  connectorSkillContract,
} from "@okouai/api-contracts/contracts/connectors";
import {
  type PublicConnectorCatalogListResponse,
  type PublicConnectorCatalogPermissionDetail,
  connectorCatalogContract,
  type PublicConnectorCatalogStatusItem,
} from "@okouai/api-contracts/contracts/connector-catalog";
import {
  CONNECTOR_CHECK_AWS_CONTEXT_HEADER,
  CONNECTOR_CHECK_AWS_CONTEXT_INSUFFICIENT,
  connectorCheckContract,
  type ConnectorCheckChatAccount,
  type ConnectorCheckDiagnosticResult,
  type ConnectorCheckRequestBody,
  type ConnectorCheckTargetAwareUrlRequest,
} from "@okouai/api-contracts/contracts/connector-check";
import {
  type CreateCustomConnectorBody,
  type UpdateCustomConnectorBody,
  customConnectorByIdContract,
  customConnectorsContract,
  customConnectorListResponseSchema,
  customConnectorResponseSchema,
  type CustomConnectorResponse,
} from "@okouai/api-contracts/contracts/custom-connectors";
import {
  mcpConnectorOAuthReauthorizationResponseSchema,
  type McpConnectorOAuthReauthorizationResponse,
  mcpConnectorsContract,
  type McpConnector,
} from "@okouai/api-contracts/contracts/mcp-connectors";
import { handleManagementError } from "../../management-input";
import {
  getConnectorManagementConfig,
  parseConnectorManagementResponse,
} from "./connector-management";
import { getClientConfig, handleError } from "../core/client-factory";

export type ConnectorCatalogItem =
  PublicConnectorCatalogListResponse["connectors"][number];
export type ConnectorCatalogStatus = PublicConnectorCatalogStatusItem;
type ConnectorCatalogListResponse = PublicConnectorCatalogListResponse;
export type ConnectorCatalogPermissionDetail =
  PublicConnectorCatalogPermissionDetail;

export type ConnectorAccountConnectionsResult =
  | {
      readonly state: "available";
      readonly connections: readonly ConnectorAccountConnection[];
      readonly defaultConnection: ConnectorAccountConnection | null;
    }
  | { readonly state: "unavailable" };

export type BuiltinConnectorManualGrantAccountMutation = Extract<
  ConnectorAccountMutationIntent,
  { intent: "add" | "reconnect" }
>;

export async function listConnectedConnectors(): Promise<ConnectedConnectors> {
  const config = await getClientConfig();
  const client = initClient(connectedConnectorsContract, {
    ...config,
    validateResponse: true,
  });
  const result = await client.list({ headers: {} });
  if (result.status !== 200) {
    handleError(result, "Failed to read connected connector directory");
  }
  return result.body;
}

export async function listConnectorAccountConnections(
  target: ConnectorAccountTarget,
  search?: string,
  options: { readonly includeScopeMismatch?: boolean } = {},
): Promise<ConnectorAccountConnectionsResult> {
  const config = await getClientConfig();
  const client = initClient(connectorAccountsContract, {
    ...config,
    validateResponse: true,
  });
  const connections: ConnectorAccountConnection[] = [];
  let cursor: string | null = null;
  let defaultConnection: ConnectorAccountConnection | null = null;

  do {
    const paging = {
      limit: CONNECTOR_ACCOUNT_LIST_MAX_LIMIT,
      ...(cursor ? { cursor } : {}),
      ...(search ? { search } : {}),
    };
    const query =
      target.kind === "builtin"
        ? {
            ...paging,
            kind: "builtin" as const,
            connectorSlug: target.connectorSlug,
            ...(options.includeScopeMismatch
              ? { includeScopeMismatch: "true" as const }
              : {}),
          }
        : {
            ...paging,
            kind: "custom" as const,
            customConnectorId: target.customConnectorId,
          };
    const result = await client.connections({ headers: {}, query });
    if (result.status === 404) {
      return { state: "unavailable" };
    }
    if (result.status !== 200) {
      handleError(result, "Failed to list connector accounts");
    }
    if (cursor === null) defaultConnection = result.body.defaultConnection;
    connections.push(...result.body.connections);
    cursor = result.body.nextCursor;
  } while (cursor);

  return { state: "available", connections, defaultConnection };
}

export async function inspectConnectorAccounts(
  selections: readonly ConnectorAccountSelection[],
): Promise<readonly ConnectorAccountInspectionResult[]> {
  const config = await getClientConfig();
  const client = initClient(connectorAccountsContract, {
    ...config,
    validateResponse: true,
  });
  const result = await client.inspect({
    headers: {},
    query: { includeReconnectAction: "true" },
    body: { selections: [...selections] },
  });
  if (result.status === 200) {
    return result.body.results;
  }
  handleError(result, "Failed to inspect connector accounts for this run");
}

export async function searchConnectors(keyword: string, limit?: number) {
  const config = await getClientConfig();
  const client = initClient(builtinConnectorsSearchContract, {
    ...config,
    validateResponse: true,
  });
  const result = await client.search({
    headers: {},
    query: { keyword, limit, includeCustom: "true" },
  });
  if (result.status !== 200) handleError(result, "Failed to search connectors");
  return result.body;
}

export async function getConnectorSkill(slug: string) {
  const config = await getClientConfig();
  const client = initClient(connectorSkillContract, {
    ...config,
    validateResponse: true,
  });
  const result = await client.download({ headers: {}, query: { slug } });
  if (result.status === 200) return result.body;
  handleError(result, "Failed to download connector skill");
}

/**
 * Reads only the entries a command needs. An older API ignores the filter and
 * returns the whole catalog, so callers still select from the response.
 */
export async function listConnectorCatalog(
  filter: {
    readonly connectorSlugs?: readonly string[];
    readonly selector?: string;
    readonly generation?: string;
  } = {},
): Promise<ConnectorCatalogListResponse> {
  const { connectorSlugs, selector, generation } = filter;
  if (connectorSlugs?.length === 0) return { connectors: [] };
  const config = await getClientConfig();
  const client = initClient(connectorCatalogContract, config);

  const result = await client.list({
    headers: {},
    query: {
      connectorSlugs: connectorSlugs?.join(","),
      selector,
      generation,
    },
  });

  if (result.status === 200) {
    return result.body;
  }

  handleError(result, "Failed to list connector catalog");
}

export async function getConnectorCatalogDetail(
  connectorSlug: string,
): Promise<ConnectorCatalogStatus | null> {
  const config = await getClientConfig();
  const client = initClient(connectorCatalogContract, {
    ...config,
    validateResponse: true,
  });
  const result = await client.get({ params: { connectorSlug } });
  if (result.status === 404) return null;
  if (result.status !== 200)
    handleError(result, "Failed to read connector catalog detail");
  if (result.body.connector.slug !== connectorSlug) {
    throw new Error("Connector catalog response identity mismatch.");
  }
  return result.body.connector;
}

export interface ConnectorCheckWithContext {
  readonly allowedChatAccount?: ConnectorCheckChatAccount;
  readonly diagnostic: ConnectorCheckDiagnosticResult;
  readonly awsContextIncomplete: boolean;
}

export type ConnectorDiagnosticRequest =
  | ConnectorCheckTargetAwareUrlRequest
  | Extract<ConnectorCheckRequestBody, { readonly mode: "environment" }>;

export async function diagnoseConnectorCheckWithContext(
  request: ConnectorDiagnosticRequest,
  includeRunAccount = false,
): Promise<ConnectorCheckWithContext> {
  const config = await getClientConfig();
  const client = initClient(connectorCheckContract, {
    ...config,
    validateResponse: true,
  });

  const result = await client.check({
    query: includeRunAccount ? { includeRunAccount: "true" } : {},
    body: request,
  });

  if (result.status === 200) {
    const awsContextIncomplete =
      result.headers.get(CONNECTOR_CHECK_AWS_CONTEXT_HEADER) ===
      CONNECTOR_CHECK_AWS_CONTEXT_INSUFFICIENT;
    if (result.body.outcome === "resolved") {
      const { allowedChatAccount, ...diagnostic } = result.body;
      return { diagnostic, allowedChatAccount, awsContextIncomplete };
    }
    return { diagnostic: result.body, awsContextIncomplete };
  }

  handleError(result, "Failed to diagnose connector");
}

export async function diagnoseConnectorCheck(
  request: ConnectorDiagnosticRequest,
): Promise<ConnectorCheckDiagnosticResult> {
  return (await diagnoseConnectorCheckWithContext(request)).diagnostic;
}

export async function connectBuiltinConnectorManualGrant(
  connectorSlug: ConnectorSlug,
  authMethod: ConnectorAuthMethodId,
  account: BuiltinConnectorManualGrantAccountMutation,
  values: Record<string, string>,
) {
  const config = await getConnectorManagementConfig();
  const client = initClient(builtinConnectorManualGrantContract, config);

  const result = await client.connect({
    params: { connectorSlug },
    body: {
      account,
      authMethod,
      values,
    },
  });

  if (result.status === 200) {
    return parseConnectorManagementResponse(
      builtinConnectorManualGrantContract.connect.responses[200],
      result.body,
    );
  }

  handleManagementError(result, "Failed to connect connector account");
}

export async function listCustomConnectors(): Promise<
  CustomConnectorResponse[]
> {
  const config = await getConnectorManagementConfig();
  const client = initClient(customConnectorsContract, config);

  const result = await client.list({ headers: {} });
  if (result.status === 200) {
    return parseConnectorManagementResponse(
      customConnectorListResponseSchema,
      result.body,
    ).connectors;
  }

  handleManagementError(result, "Failed to list custom connectors");
}

export async function listRunMcpConnectors(
  signal?: AbortSignal,
): Promise<McpConnector[]> {
  const config = await getClientConfig();
  const client = initClient(mcpConnectorsContract, {
    ...config,
    validateResponse: true,
  });
  const result = await client.list({ headers: {}, fetchOptions: { signal } });
  if (result.status === 200) {
    return result.body.connectors;
  }
  handleError(result, "Failed to list MCP connectors for this run");
}

export async function reauthorizeRunMcpConnectorOAuth(
  target: ConnectorAccountTarget,
  scopes: readonly string[],
  signal: AbortSignal,
): Promise<McpConnectorOAuthReauthorizationResponse> {
  const config = await getClientConfig();
  const client = initClient(mcpConnectorsContract, config);
  const result = await client.reauthorizeOAuth({
    headers: {},
    body: { target, scopes: [...scopes] },
    fetchOptions: { signal },
  });
  if (result.status === 200) {
    return mcpConnectorOAuthReauthorizationResponseSchema.parse(result.body);
  }
  handleError(result, "Failed to reauthorize MCP OAuth scopes");
}

export async function createCustomConnector(
  body: CreateCustomConnectorBody,
): Promise<CustomConnectorResponse> {
  const config = await getConnectorManagementConfig();
  const client = initClient(customConnectorsContract, config);

  const result = await client.create({ body, headers: {} });
  if (result.status === 201) {
    return parseConnectorManagementResponse(
      customConnectorResponseSchema,
      result.body,
    );
  }

  handleManagementError(result, "Failed to create custom connector");
}

export async function getCustomConnector(
  id: string,
): Promise<CustomConnectorResponse | null> {
  const config = await getConnectorManagementConfig();
  const client = initClient(customConnectorByIdContract, config);

  const result = await client.get({ params: { id }, headers: {} });
  if (result.status === 200) {
    const connector = parseConnectorManagementResponse(
      customConnectorResponseSchema,
      result.body,
    );
    if (connector.id !== id)
      throw new Error("Custom connector response identity mismatch.");
    return connector;
  }
  if (result.status === 404) {
    return null;
  }

  handleManagementError(result, "Failed to get custom connector");
}

export async function updateCustomConnector(
  id: string,
  body: UpdateCustomConnectorBody,
): Promise<CustomConnectorResponse> {
  const config = await getConnectorManagementConfig();
  const client = initClient(customConnectorByIdContract, config);

  const result = await client.update({ params: { id }, body, headers: {} });
  if (result.status === 200) {
    const connector = parseConnectorManagementResponse(
      customConnectorResponseSchema,
      result.body,
    );
    if (connector.id !== id)
      throw new Error("Custom connector response identity mismatch.");
    return connector;
  }

  handleManagementError(result, "Failed to update custom connector");
}

export async function deleteCustomConnector(id: string): Promise<void> {
  const client = initClient(
    customConnectorByIdContract,
    await getConnectorManagementConfig(),
  );
  const result = await client.delete({ params: { id }, headers: {} });
  if (result.status !== 204) {
    handleManagementError(result, "Failed to delete custom connector");
  }
}

export async function shareCustomConnector(
  id: string,
  mode: NonNullable<CustomConnectorResponse["access"]>["mode"],
): Promise<void> {
  const client = initClient(
    customConnectorByIdContract,
    await getConnectorManagementConfig(),
  );
  const result = await client.share({
    params: { id },
    headers: {},
    body: { mode },
  });
  if (result.status !== 204)
    handleManagementError(result, "Failed to change custom connector access");
}
