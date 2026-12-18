import type { ContentBundle } from "@okouai/api-contracts/contracts/content-bundle";
import {
  connectorSlugSchema,
  type ConnectorSlug,
} from "@okouai/api-contracts/contracts/connector-identity";
import type {
  CustomConnectorExecutionDefinitionRow,
  CustomConnectorExecutionDefinition,
  CustomConnectorExecutionOAuthConfig,
} from "./custom-connector-definition-selection";
import { customConnectorDefinitionForRun } from "./custom-connector.service";

interface SelectedCustomConnector {
  readonly customConnectorId: string;
  readonly connectorSlug: string;
  readonly skillPublication: { readonly bundle: ContentBundle | null } | null;
  readonly permissionBundleRef: string | null;
  readonly isMcp: boolean;
}

export interface RunConnectorScope {
  readonly allowedConnectorSlugs: readonly ConnectorSlug[];
  readonly allowedCustomConnectorIds: readonly string[];
}

export interface ExecutionConnectorSelection {
  readonly scope: RunConnectorScope;
  readonly customConnectors: readonly SelectedCustomConnector[];
  readonly customConnectorDefinitions: readonly CustomConnectorExecutionDefinition[];
}

export function executionConnectorSelectionFromRows(
  accounts: readonly { readonly connectorSlug: string | null }[],
  customRows: readonly SelectedDefinitionRow[],
): ExecutionConnectorSelection {
  const builtinSlugs = new Set<string>();
  for (const { connectorSlug } of accounts) {
    if (connectorSlug !== null) {
      builtinSlugs.add(connectorSlug);
    }
  }
  const allowedConnectorSlugs = [...builtinSlugs]
    .flatMap((connectorSlug) => {
      const parsed = connectorSlugSchema.safeParse(connectorSlug);
      return parsed.success ? [parsed.data] : [];
    })
    .sort();
  const customConnectors: SelectedCustomConnector[] = [];
  const customConnectorDefinitions: CustomConnectorExecutionDefinition[] = [];
  for (const { connector, oauthConfig, skillPublication } of customRows) {
    const definition = customConnectorDefinitionForRun(connector, oauthConfig);
    if (!definition) {
      continue;
    }
    customConnectorDefinitions.push(definition);
    customConnectors.push({
      customConnectorId: connector.id,
      connectorSlug: connector.slug,
      skillPublication,
      permissionBundleRef: connector.permissionBundleRef,
      isMcp: definition.kind === "mcp",
    });
  }
  customConnectors.sort((a, b) => {
    return a.customConnectorId.localeCompare(b.customConnectorId);
  });
  return {
    scope: {
      allowedConnectorSlugs,
      allowedCustomConnectorIds: customConnectors.map((connector) => {
        return connector.customConnectorId;
      }),
    },
    customConnectors,
    customConnectorDefinitions,
  };
}

type SelectedDefinitionRow = {
  readonly connector: CustomConnectorExecutionDefinitionRow;
  readonly skillPublication: SelectedCustomConnector["skillPublication"];
  readonly oauthConfig: CustomConnectorExecutionOAuthConfig | null;
};
