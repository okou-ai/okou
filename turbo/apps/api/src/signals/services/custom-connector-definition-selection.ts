import { orgCustomConnectors } from "@okouai/db/schema/org-custom-connector";
import { orgCustomConnectorOauthConfigs } from "@okouai/db/schema/org-custom-connector-oauth-config";
import type {
  CustomConnectorHttpRow,
  CustomConnectorMcpRow,
  CustomConnectorOAuthConfigRow,
} from "./custom-connector.service";

export type CustomConnectorExecutionOAuthConfig = Pick<
  CustomConnectorOAuthConfigRow,
  "providerAdapter"
>;

type ExecutionDefinitionFields =
  | "iconDataUrl"
  | "enabled"
  | "createdBy"
  | "createdAt"
  | "updatedAt"
  | "skillMarkdown"
  | "oauthConfig";

/** Run admission needs only the OAuth provider adapter. Skills are fetched on demand. */
export type CustomConnectorExecutionDefinition =
  | (Omit<CustomConnectorHttpRow, ExecutionDefinitionFields> & {
      readonly oauthConfig: CustomConnectorExecutionOAuthConfig | null;
    })
  | (Omit<
      CustomConnectorMcpRow,
      ExecutionDefinitionFields | "permissionBundleRef"
    > & { readonly oauthConfig: CustomConnectorExecutionOAuthConfig | null });

export function customConnectorDefinitionSelection() {
  return {
    id: orgCustomConnectors.id,
    orgId: orgCustomConnectors.orgId,
    slug: orgCustomConnectors.slug,
    displayName: orgCustomConnectors.displayName,
    iconDataUrl: orgCustomConnectors.iconDataUrl,
    prefixTemplates: orgCustomConnectors.prefixTemplates,
    fields: orgCustomConnectors.fields,
    headerInjections: orgCustomConnectors.headerInjections,
    queryInjections: orgCustomConnectors.queryInjections,
    authMode: orgCustomConnectors.authMode,
    enabled: orgCustomConnectors.enabled,
    permissionBundleRef: orgCustomConnectors.permissionBundleRef,
    mcpEndpoint: orgCustomConnectors.mcpEndpoint,
    mcpTransport: orgCustomConnectors.mcpTransport,
    skillMarkdown: orgCustomConnectors.skillMarkdown,
    storageVersion: orgCustomConnectors.storageVersion,
    accessMode: orgCustomConnectors.accessMode,
    createdBy: orgCustomConnectors.createdBy,
    createdAt: orgCustomConnectors.createdAt,
    updatedAt: orgCustomConnectors.updatedAt,
  } as const;
}

export type CustomConnectorDefinitionRow = Pick<
  typeof orgCustomConnectors.$inferSelect,
  Exclude<
    keyof ReturnType<typeof customConnectorDefinitionSelection>,
    "accessMode"
  >
>;

export function customConnectorExecutionDefinitionSelection() {
  return {
    id: orgCustomConnectors.id,
    slug: orgCustomConnectors.slug,
    displayName: orgCustomConnectors.displayName,
    prefixTemplates: orgCustomConnectors.prefixTemplates,
    fields: orgCustomConnectors.fields,
    headerInjections: orgCustomConnectors.headerInjections,
    queryInjections: orgCustomConnectors.queryInjections,
    authMode: orgCustomConnectors.authMode,
    permissionBundleRef: orgCustomConnectors.permissionBundleRef,
    mcpEndpoint: orgCustomConnectors.mcpEndpoint,
    mcpTransport: orgCustomConnectors.mcpTransport,
    storageVersion: orgCustomConnectors.storageVersion,
  } as const;
}

export function customConnectorExecutionOAuthSelection() {
  return { providerAdapter: orgCustomConnectorOauthConfigs.providerAdapter };
}

export type CustomConnectorExecutionDefinitionRow = Omit<
  CustomConnectorDefinitionRow,
  ExecutionDefinitionFields
>;
