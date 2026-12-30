import { remoteBatchPath } from "@okouai/api-contracts/validators/remote-device-approval";
import { MCP_ELICITATION_PATH_PREFIX } from "@okouai/api-contracts/validators/mcp-elicitation";
import {
  CONNECTOR_PERMISSION_PATHS,
  INTEGRATION_SETTINGS_PATHS,
} from "@okouai/core/integration-routes";
import {
  HOSTED_SITE_AUTHORIZATION_PATH,
  HOSTED_SITE_ACCESS_PATH,
} from "@okouai/api-contracts/contracts/hosted-site-access";

export const ROUTES = {
  home: "/",
  forYou: "/for-you",
  workflows: "/workflows",
  workflowDetail: "/workflows/:workflowId",
  workflowDetailAutomations: "/workflows/:workflowId/automations",
  workflowDetailVisualization: "/workflows/:workflowId/visualization",
  workflowDetailInstructions: "/workflows/:workflowId/instructions",
  workflowDetailInfo: "/workflows/:workflowId/info",
  chat: "/chats/:threadId",
  project: "/projects/:projectId",
  prompt: "/prompt",
  works: "/works",
  artifacts: "/artifacts",
  artifactWindow: "/artifact-window",
  attachmentDownload: "/downloads/:source/:fileId",
  sharedArtifact: "/artifacts/:artifactShareId",
  legacySharedArtifact: "/share/artifacts/:artifactShareId",
  sharedThread: "/share/threads/:id",
  browser: "/browsers/:browserThreadId",
  mailDraftBatch: "/mail/drafts/batch",
  mailDraft: "/mail/drafts/:mailDraftId",
  subscriptionReset: "/subscriptions/:subscriptionId/reset",
  browserUserAction: "/browser/actions/:browserActionToken",
  browserAuthorize: "/browser/authorize/:requestToken",
  ideas: "/ideas",
  connectors: "/connectors",
  remoteBatch: remoteBatchPath,
  computers: "/computers",
  connectorPermissions: CONNECTOR_PERMISSION_PATHS.single,
  connectorPermissionsBatch: CONNECTOR_PERMISSION_PATHS.batch,
  me: "/me",
  bankingAccess: "/banking/access",
  elicitation: `${MCP_ELICITATION_PATH_PREFIX}/:elicitationRequestId`,
  connectorAccountMemberApproval:
    "/connectors/accounts/:approvalConnectionId/member-approval",
  bankingConnectReturn: "/banking/connect/return",
  bankingConnectReturnResult: "/banking/connect/return/:bankingConnectStatus",
  feishuOAuthCallback: "/connectors/feishu/callback",
  larkOAuthCallback: "/integrations/lark/callback",
  connectorOAuthReturn: "/connectors/oauth/return",
  connectorOAuthConfirm: "/connectors/oauth/confirm",
  connectorCallback: "/connectors/:connectorSlug/callback",
  connectorCallbackResult: "/connectors/:connectorSlug/callback/:status",
  connectorRedirecting: "/connectors/:connectorSlug/redirecting",
  directedConnect: "/connectors/:connectorSlug/connect",
  directedReconnect: "/connectors/:connectorSlug/reconnect/:connectionId",
  directedAuthorize: "/connectors/:connectorSlug/authorize",
  settings: "/settings",
  settingsBilling: "/settings/billing",
  settingsEmail: INTEGRATION_SETTINGS_PATHS.email,
  settingsAgentPhone: INTEGRATION_SETTINGS_PATHS.agentphone,
  settingsWhatsapp: INTEGRATION_SETTINGS_PATHS.whatsapp,
  settingsSlack: INTEGRATION_SETTINGS_PATHS.slack,
  settingsWechat: INTEGRATION_SETTINGS_PATHS.wechat,
  settingsDiscord: INTEGRATION_SETTINGS_PATHS.discord,
  settingsDiscordInstall: "/settings/discord/install",
  settingsTeams: INTEGRATION_SETTINGS_PATHS.teams,
  settingsTelegram: INTEGRATION_SETTINGS_PATHS.telegram,
  settingsFeishu: INTEGRATION_SETTINGS_PATHS.feishu,
  settingsLark: INTEGRATION_SETTINGS_PATHS.lark,
  settingsGithub: INTEGRATION_SETTINGS_PATHS.github,
  settingsFeishuSetup: "/settings/feishu/setup",
  settingsFeishuSetupBot: "/settings/feishu/setup/:installationId",
  settingsLarkSetup: "/settings/lark/setup",
  settingsLarkSetupBot: "/settings/lark/setup/:installationId",
  githubConnect: "/github/connect",
  telegramConnect: "/telegram/connect",
  // Stable public handoff from vm0-marketing into App onboarding.
  onboarding: "/onboarding",
  // Source-first onboarding. `/onboarding` itself renders its first step.
  onboardingSources: "/onboarding/sources",
  onboardingTeam: "/onboarding/team",
  onboardingExperience: "/onboarding/experience",
  onboardingSkills: "/onboarding/skills",
  onboardingSlack: "/onboarding/slack",
  onboardingCapabilities: "/onboarding/capabilities",
  onboardingReady: "/onboarding/ready",
  signIn: "/sign-in",
  signInCatchAll: "/sign-in{/*path}",
  signUp: "/sign-up",
  signUpCatchAll: "/sign-up{/*path}",
  oauthConsent: "/oauth-consent",
  hostedSiteAuthorize: HOSTED_SITE_AUTHORIZATION_PATH,
  hostedSiteAccess: HOSTED_SITE_ACCESS_PATH,
  legacySignInToken: "/sign-in-token",
  lab: "/_/lab",
  exportData: "/export",
  emailUnsubscribe: "/email/unsubscribe",
  skeleton: "/_/skeleton",
  error: "/_/error",
} as const;

export type RouteKey = keyof typeof ROUTES;
export type RoutePath = (typeof ROUTES)[RouteKey];

type WorkflowDetailRouteKey =
  | "workflowDetail"
  | "workflowDetailAutomations"
  | "workflowDetailVisualization"
  | "workflowDetailInstructions"
  | "workflowDetailInfo";

export function isWorkflowDetailRouteKey(
  route: RouteKey | null,
): route is WorkflowDetailRouteKey {
  return (
    route === "workflowDetail" ||
    route === "workflowDetailAutomations" ||
    route === "workflowDetailVisualization" ||
    route === "workflowDetailInstructions" ||
    route === "workflowDetailInfo"
  );
}
