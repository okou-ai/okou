import type { PublicConnectorCatalogAuthMethodSummary } from "@okouai/api-contracts/contracts/connector-catalog";
import type {
  ConnectorCatalogStatus,
  ConnectorCatalogItem,
} from "../../lib/api/domains/connectors";
import { findConnectorBySelector } from "./connector-selector";

export type PublicConnectorStatus = ConnectorCatalogStatus;

export function findConnectorStatusItem<T extends ConnectorCatalogItem>(
  connectors: readonly T[],
  connectorSlug: string,
): T | null {
  return (
    findConnectorBySelector(connectors, connectorSlug, (connector) => {
      return { kind: "builtin", slug: connector.slug, label: connector.label };
    }) ?? null
  );
}

export function availableConnectorSlugs(
  connectors: readonly ConnectorCatalogItem[],
): string {
  return connectors
    .map((connector) => {
      return connector.slug;
    })
    .join(", ");
}

export function resolveManualGrantAuthMethod(
  connector: ConnectorCatalogItem,
  rawAuthMethod: string | undefined,
): PublicConnectorCatalogAuthMethodSummary {
  if (rawAuthMethod) {
    const authMethod = connector.authMethods.find((method) => {
      return method.id === rawAuthMethod;
    });
    if (!authMethod) {
      throw new Error(
        `${connector.slug} connector does not have ${rawAuthMethod} auth method`,
        {
          cause: new Error(
            `Available auth methods: ${connector.authMethods
              .map((method) => {
                return method.id;
              })
              .join(", ")}`,
          ),
        },
      );
    }

    if (authMethod.grantKind === "manual") {
      return authMethod;
    }

    throw new Error(
      `${connector.slug} ${authMethod.id} auth method does not use a manual grant`,
    );
  }

  const manualAuthMethods = connector.authMethods.filter((method) => {
    return method.grantKind === "manual";
  });
  const authMethod = manualAuthMethods[0];
  if (manualAuthMethods.length === 1 && authMethod) {
    return authMethod;
  }
  if (manualAuthMethods.length === 0) {
    throw new Error(`${connector.slug} connector does not use a manual grant`);
  }

  throw new Error(
    `${connector.slug} connector has multiple manual grant auth methods`,
    {
      cause: new Error(
        `Pass --auth-method ${manualAuthMethods
          .map((method) => {
            return method.id;
          })
          .join("|")}`,
      ),
    },
  );
}
