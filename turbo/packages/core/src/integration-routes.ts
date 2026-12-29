// App Worker also loads this route table directly in Node. Keep it free of runtime imports.
/** Public App destinations; each provider owns its query and authorization state. */
// An older App Worker can still serve the catalog during promotion or rollback.
const artifactCatalogPath = "/artifacts";
const domainConnectReturnParam = "domain-connect-return";
export const DOMAIN_CONNECT_RETURN_PATH = `${artifactCatalogPath}?${domainConnectReturnParam}=1`;

export function isDomainConnectReturn(url: URL): boolean {
  return (
    url.pathname === artifactCatalogPath &&
    url.searchParams.get(domainConnectReturnParam) === "1"
  );
}

export const CONNECTOR_PERMISSION_PATHS = {
  single: "/connectors/permissions",
  batch: "/connectors/permissions/batch",
} as const;

export const INTEGRATION_SETTINGS_PATHS = {
  email: "/settings/email",
  agentphone: "/settings/agentphone",
  whatsapp: "/settings/whatsapp",
  slack: "/settings/slack",
  discord: "/settings/discord",
  teams: "/settings/teams",
  telegram: "/settings/telegram",
  wechat: "/settings/wechat",
  feishu: "/settings/feishu",
  lark: "/settings/lark",
  github: "/settings/github",
} as const;

export type IntegrationChannel = keyof typeof INTEGRATION_SETTINGS_PATHS;

export const INTEGRATION_CHANNELS = Object.keys(
  INTEGRATION_SETTINGS_PATHS,
) as IntegrationChannel[];

export const INTEGRATION_OAUTH_CALLBACK_PATHS = {
  slack: "/connectors/slack/callback",
  teams: "/connectors/microsoft-365/callback",
  github: "/connectors/github/callback",
} as const;

export type IntegrationOAuthProvider =
  keyof typeof INTEGRATION_OAUTH_CALLBACK_PATHS;

export function integrationOAuthCallbackProvider(
  pathname: string,
  searchParams: URLSearchParams,
): IntegrationOAuthProvider | null {
  const integration = searchParams.get("integration");
  if (
    integration !== "slack" &&
    integration !== "teams" &&
    integration !== "github"
  ) {
    return null;
  }
  return pathname.toLowerCase().replace(/\/$/u, "") ===
    INTEGRATION_OAUTH_CALLBACK_PATHS[integration]
    ? integration
    : null;
}
