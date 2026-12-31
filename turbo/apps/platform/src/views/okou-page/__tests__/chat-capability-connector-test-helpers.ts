import { catalogFixture } from "../../../mocks/handlers/connector-account-fixtures.ts";
import type {
  PublicConnectorCatalogAuthMethodDetail,
  PublicConnectorCatalogStatusItem,
} from "@okouai/api-contracts/contracts/connector-catalog";
import type {
  ConnectorAuthMethodId,
  ConnectorSlug,
} from "@okouai/api-contracts/contracts/connector-identity";

const CONNECTOR_CONNECTION_ID = "e0000000-0000-4000-a000-000000000901";

export function browserAuthMethod(
  id: ConnectorAuthMethodId = "oauth",
): PublicConnectorCatalogAuthMethodDetail {
  return {
    id,
    label: "Provider sign-in",
    description: "Sign in with the provider to continue.",
    grantKind: "auth-code",
    supportsRefresh: true,
    manualFields: [],
    startOptions: [],
  };
}

export function noAuthMethod(
  id: ConnectorAuthMethodId = "public",
): PublicConnectorCatalogAuthMethodDetail {
  return {
    id,
    label: "No authorization",
    description: "Enable this connector without an account.",
    grantKind: "none",
    supportsRefresh: false,
    manualFields: [],
    startOptions: [],
  };
}

export function catalogConnector(args: {
  readonly slug: ConnectorSlug;
  readonly label: string;
  readonly method: PublicConnectorCatalogAuthMethodDetail;
  readonly hasAccount?: boolean;
  readonly reconnectRequired?: boolean;
  readonly connectionId?: string;
  readonly tokenExpiresAt?: string | null;
}): PublicConnectorCatalogStatusItem {
  const hasAccount = args.hasAccount ?? false;
  const reconnectRequired = args.reconnectRequired ?? false;
  return catalogFixture({
    slug: args.slug,
    label: args.label,
    description: `${args.label} workspace service`,
    icon: {
      url: `https://icons.example.test/${args.slug}.svg`,
      invertInDarkMode: false,
    },
    category: "Productivity",
    generation: [],
    tags: [],
    authMethods: [args.method],
    permissionSummary: {
      hasPermissions: false,
      permissionCount: 0,
      hasCategories: false,
      hasDefaultPolicyOverrides: false,
    },
    singleAuthCodeAuthMethodId:
      args.method.grantKind === "auth-code" ? args.method.id : null,
    connectNotice: null,
    account: hasAccount
      ? {
          id: args.connectionId ?? CONNECTOR_CONNECTION_ID,
          authMethod: args.method.id,
          externalUsername: "workspace-user",
          externalEmail: "workspace@example.test",
          reconnectReason: reconnectRequired
            ? "authorization_expired_or_revoked"
            : null,
          connectionStatus: reconnectRequired
            ? "reconnect-required"
            : "connected",
          tokenExpiresAt: args.tokenExpiresAt ?? null,
        }
      : undefined,
  });
}
