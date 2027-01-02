import type { PermissionDirectoryRow } from "@okouai/api-contracts/contracts/connector-sync";
import { mockAccountDirectory } from "../../../mocks/handlers/connector-sync-fixtures.ts";
import {
  catalogFixture,
  connectorFixtureAccount,
} from "../../../mocks/handlers/connector-account-fixtures.ts";
import { connectedConnectorsContract } from "@okouai/api-contracts/contracts/connected-connectors";
import type {
  PublicConnectorCatalogPermissionDetail,
  PublicConnectorCatalogStatusItem,
} from "@okouai/api-contracts/contracts/connector-catalog";
import type { ConnectorSlug } from "@okouai/api-contracts/contracts/connector-identity";

import type { TestContext } from "../../../signals/__tests__/test-helpers.ts";

export function catalogConnectorFixture(
  slug: ConnectorSlug,
  label: string,
  options: {
    readonly permissionCount?: number;
  } = {},
): PublicConnectorCatalogStatusItem {
  return catalogFixture({
    slug,
    label,
    description: `${label} connected service`,
    icon: {
      url: `https://assets.test/${slug}.svg`,
      invertInDarkMode: false,
    },
    category: "productivity",
    generation: [],
    tags: [],
    authMethods: [
      {
        id: "oauth",
        label: "OAuth",
        description: null,
        grantKind: "auth-code",
        supportsRefresh: true,
        manualFields: [],
        startOptions: [],
      },
    ],
    permissionSummary: {
      hasPermissions: true,
      permissionCount: options.permissionCount ?? 1,
      hasCategories: false,
      hasDefaultPolicyOverrides: false,
    },
    singleAuthCodeAuthMethodId: "oauth",
    connectNotice: null,
    account: {
      id: crypto.randomUUID(),
      authMethod: "oauth",
      externalUsername: null,
      externalEmail: null,
      reconnectReason: null,
      connectionStatus: "connected",
      scopeMismatch: false,
      tokenExpiresAt: null,
    },
  });
}

/** Serves saved connector membership independently of default-account readiness. */
export function mockConnectorOverview(
  testContextValue: TestContext,
  connectors: readonly PublicConnectorCatalogStatusItem[],
  options: {
    readonly readGrants?: () => PermissionDirectoryRow[];
  } = {},
): void {
  mockAccountDirectory(
    testContextValue,
    () => {
      return connectors.flatMap((item) => {
        return connectorFixtureAccount(item) ?? [];
      });
    },
    undefined,
    options.readGrants,
  );
  testContextValue.mocks.api(
    connectedConnectorsContract.list,
    ({ respond }) => {
      const connected = connectors.filter((connector) => {
        return connectorFixtureAccount(connector) !== undefined;
      });
      return respond(200, {
        builtinConnectors: connected.map((connector) => {
          return {
            slug: connector.slug,
            label: connector.label,
            icon: connector.icon,
            hasPermissions: connector.permissionSummary.hasPermissions,
          };
        }),
        customConnectors: [],
        builtinCatalog: connected,
      });
    },
  );
}

export function permissionMetadataFixture(
  connectorSlug: ConnectorSlug,
  label: string,
  permissions: readonly string[],
  options: {
    readonly categories?: Record<string, string> | null;
    readonly displayOrder?: readonly string[];
    readonly permissionDefault?: "allow" | "ask" | "deny";
    readonly unknownPolicy?: "allow" | "ask" | "deny";
  } = {},
): PublicConnectorCatalogPermissionDetail {
  const categories = options.categories;
  return {
    connectorSlug,
    label,
    icon: {
      url: `https://assets.test/${connectorSlug}.svg`,
      invertInDarkMode: false,
    },
    permissionCount: permissions.length,
    permissions: permissions.map((name) => {
      return { name, description: `${name} permission` };
    }),
    categories:
      categories === undefined || categories === null
        ? null
        : {
            categories,
            displayOrder: [...(options.displayOrder ?? [])],
          },
    defaultPolicy: {
      permissionDefault: options.permissionDefault ?? "deny",
      unknownPolicy: options.unknownPolicy ?? "deny",
    },
  };
}
