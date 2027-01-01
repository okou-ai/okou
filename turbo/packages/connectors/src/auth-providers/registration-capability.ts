import type { ConnectorAuthProviderMethodContract } from "./provider-capabilities";

export type ConnectorAuthProviderRegistryCapability = {
  readonly grant?:
    "auth-code" | "device-auth" | "openid-auth" | "external-code";
  readonly access?: "refresh-token";
  readonly revoke?: "token-revoke";
};

export const CONNECTOR_GENERIC_AUTH_CAPABILITY_VERSIONS = {
  manualGrant: 1,
  staticAccess: 1,
  noneRevoke: 1,
} as const;

export interface ConnectorAuthProviderRegistrationCapability {
  readonly connectorSlug: string;
  readonly authMethodId: string;
  readonly handlers: ConnectorAuthProviderRegistryCapability;
  readonly contract: ConnectorAuthProviderMethodContract;
  readonly requiredConfigurationNames: readonly string[];
}
