import chalk from "chalk";
import { isIntegrationManagedCustomConnector } from "@okouai/api-contracts/contracts/custom-connectors";
import type { ConnectorAccountTarget } from "@okouai/api-contracts/contracts/connector-accounts";
import type { CustomConnectorResponse } from "@okouai/api-contracts/contracts/custom-connectors";
import type { ConnectorCatalogItem } from "../../lib/api/domains/connectors";
import type { ConnectedConnectors } from "@okouai/api-contracts/contracts/connected-connectors";
import { connectorInspectionType } from "./inspection";

interface CatalogConnectorDiscoveryDefinition {
  readonly kind: "catalog";
  readonly slug: string;
  readonly label: string;
}

interface CustomConnectorDiscoveryDefinition {
  readonly kind: "custom";
  readonly slug: string;
  readonly label: string;
  readonly customConnector: Pick<CustomConnectorResponse, "id" | "kind">;
  readonly integrationManaged: boolean;
}

export type ConnectorDiscoveryDefinition =
  CatalogConnectorDiscoveryDefinition | CustomConnectorDiscoveryDefinition;

export type ConnectorDiscoveryItem =
  | (CatalogConnectorDiscoveryDefinition & {
      readonly catalogConnector: ConnectorCatalogItem;
    })
  | (CustomConnectorDiscoveryDefinition & {
      readonly customConnector: CustomConnectorResponse;
    });

/** Managed accounts remain addressable for status and reauthorization. */
export function isListedCustomConnector(connector: CustomConnectorResponse) {
  return !isIntegrationManagedCustomConnector(connector);
}

export function connectorDiscoveryItems(
  catalogConnectors: readonly ConnectorCatalogItem[],
  customConnectors: readonly CustomConnectorResponse[],
): readonly ConnectorDiscoveryItem[] {
  return [
    ...catalogConnectors.map((connector): ConnectorDiscoveryItem => {
      return {
        kind: "catalog",
        slug: connector.slug,
        label: connector.label,
        catalogConnector: connector,
      };
    }),
    ...customConnectors.map((connector): ConnectorDiscoveryItem => {
      return {
        kind: "custom",
        slug: connector.slug,
        label: connector.displayName,
        customConnector: connector,
        integrationManaged: isIntegrationManagedCustomConnector(connector),
      };
    }),
  ];
}

export function connectorDiscoveryTarget(
  connector: ConnectorDiscoveryDefinition,
): ConnectorAccountTarget {
  return connector.kind === "catalog"
    ? { kind: "builtin", connectorSlug: connector.slug }
    : { kind: "custom", customConnectorId: connector.customConnector.id };
}

export function connectorHasSavedAccounts(
  connector: ConnectorDiscoveryDefinition,
  directory: ConnectedConnectors,
): boolean {
  return connector.kind === "catalog"
    ? directory.builtinConnectors.some((item) => {
        return item.slug === connector.slug;
      })
    : directory.customConnectors.some((item) => {
        return item.id === connector.customConnector.id;
      });
}

export function renderConnectorDiscoveryConnectedAsCell(
  connector: ConnectorDiscoveryDefinition,
  directory: ConnectedConnectors,
): string {
  return connectorHasSavedAccounts(connector, directory)
    ? "saved accounts (inspect status)"
    : chalk.dim("(no saved accounts)");
}

export function connectorDiscoveryJson(
  connector: ConnectorDiscoveryDefinition,
  directory: ConnectedConnectors,
) {
  const target = connectorDiscoveryTarget(connector);
  return {
    target,
    connectorType: connectorInspectionType(
      target,
      connector.kind === "custom" ? connector.customConnector : null,
    ),
    slug: connector.slug,
    label: connector.label,
    kind: connector.kind === "catalog" ? "builtin" : "custom",
    ...(connector.kind === "custom"
      ? { id: connector.customConnector.id }
      : {}),
    integrationManaged:
      connector.kind === "custom" && connector.integrationManaged,
    hasSavedAccounts: connectorHasSavedAccounts(connector, directory),
  };
}
