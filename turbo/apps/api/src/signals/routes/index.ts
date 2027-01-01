import { cronChatActionReceiptsRoutes } from "./cron-chat-action-receipts";
import { auditEventsRoutes } from "./audit-events";
import { artifactAccessRoutes } from "./artifact-access";
import { integrationsEmailRoutes } from "./integrations-email";
import { integrationsEmailUploadCompleteRoutes } from "./integrations-email-upload-complete";
import { integrationsEmailSessionRoutes } from "./integrations-email-session";
import { prefillRoutes } from "./prefills";
import { integrationsWechatFileRoutes } from "./integrations-wechat-files";
import { integrationsWechatMessagesRoutes } from "./integrations-wechat-messages";
import type { RouteEntry } from "../route-entry";
import { composerDraftRoutes } from "./composer-draft";
import { feedRoutes } from "./feed";
import { instructionsRoutes } from "./instructions";
import { artifactCatalogRoutes } from "./artifact-catalog";
import { artifactFavoritesRoutes } from "./artifact-favorites";
import { artifactDownloadRoutes } from "./artifact-downloads";
import { artifactReferenceRoutes } from "./artifact-references";
import { artifactOgRoutes } from "./artifact-og";
import { authMeRoutes } from "./auth-me";
import { bankingRoutes } from "./banking";
import { linkApprovalWorkflowRoutes } from "./link-approval-workflow";
import { walletRoutes } from "./wallet";
import { billingAutoRechargeRoutes } from "./billing-auto-recharge";
import { billingCheckoutRoutes } from "./billing-checkout";
import { billingConcurrencyCheckoutRoutes } from "./billing-concurrency-checkout";
import { billingConcurrencySubscriptionRoutes } from "./billing-concurrency-subscriptions";
import { billingCreditCheckoutRoutes } from "./billing-credit-checkout";
import { billingDowngradeRoutes } from "./billing-downgrade";
import { billingInvoicesRoutes } from "./billing-invoices";
import { billingPortalRoutes } from "./billing-portal";
import { billingFeedbackRoutes } from "./billing-feedback";
import { billingRestoreRoutes } from "./billing-restore";
import { billingStatusRoutes } from "./billing-status";
import { billingUsagePackCreditsRoutes } from "./billing-usage-pack-credits";
import { browserRoutes } from "./browser";
import { browserUserActionRoutes } from "./browser-user-actions";
import { buildInfoRoutes } from "./build-info";
import { builtInGenerationRoutes } from "./built-in-generation";
import { chatEventsRoutes } from "./chat-events";
import { projectChatRoutes } from "./project-chat";
import { projectRoutes } from "./projects";
import { chatThreadRoutes } from "./chat-threads";
import {
  antigravityDeviceAuthRoutes,
  claudeCodeDeviceAuthRoutes,
  codexDeviceAuthRoutes,
  grokDeviceAuthRoutes,
} from "./model-provider-device-auth";
import { cliAuthRoutes } from "./cli-auth";
import { computerUseRoutes } from "./computer-use";
import { nodeTunnelRoutes } from "./node-tunnel";
import { connectorAccountRoutes } from "./connector-accounts";
import { chatConnectorAccessRoutes } from "./chat-connector-access";
import { runConnectorAccountRoutes } from "./run-connector-accounts";
import { retiredIosApprovalRoutes } from "./retired-ios-approvals";
import { chatActionsRoutes } from "./chat-actions";
import { remoteDevicesRoutes } from "./remote-devices";
import { workspacesRoutes } from "./workspaces";
import { connectorPermissionsRoutes } from "./connector-permissions";
import { connectorCatalogRoutes } from "./connector-catalog";
import { connectorCheckRoutes } from "./connector-check";
import { connectedConnectorsRoutes } from "./connected-connectors";
import { remotesRoutes } from "./remotes";
import { builtinConnectorsRoutes } from "./connectors";
import { builtinConnectorsAutomaticRoutes } from "./connectors-automatic";
import { builtinConnectorsExternalCodeRoutes } from "./connectors-external-code";
import { builtinConnectorsOauthDeviceAuthRoutes } from "./connectors-oauth-device-auth";
import { builtinConnectorsSlugCallbackRoutes } from "./connectors-slug-callback";
import { connectorOAuthCompletionRoutes } from "./connector-oauth-completion";
import { cronBrowserReconcileRoutes } from "./cron-browser-reconcile";
import { cronCleanupSandboxesRoutes } from "./cron-cleanup-sandboxes";
import { cronCleanupXResourceReadsRoutes } from "./cron-cleanup-x-resource-reads";
import { cronCompactChatThreadSnapshotsRoutes } from "./cron-compact-chat-thread-snapshots";
import { cronRunEstimatesRoutes } from "./cron-run-estimates";
import { cronCompactUsageEventsRoutes } from "./cron-compact-usage-events";
import { cronConnectorCatalogRoutes } from "./cron-connector-catalog";
import { cronConnectorOauthStateCleanupRoutes } from "./cron-connector-oauth-state-cleanup";
import { cronCleanupSuggestionsRoutes } from "./cron-cleanup-suggestions";
import { cronProactiveRoutes } from "./cron-proactive";
import { cronExecuteWorkflowAutomationsRoutes } from "./cron-execute-workflow-automations";
import { cronMonitorChatEventQueueRoutes } from "./cron-monitor-chat-event-queue";
import { cronCleanupBackgroundJobsRoutes } from "./cron-cleanup-background-jobs";
import { cronProcessBackgroundJobsRoutes } from "./cron-process-background-jobs";
import { cronCheckMailBouncesRoutes } from "./cron-check-mail-bounces";
import { cronProcessGmailSendQueueRoutes } from "./cron-process-gmail-send-queue";
import { cronProcessGetStartedTasksRoutes } from "./cron-process-get-started-tasks";
import { cronProcessUserExportsRoutes } from "./cron-process-user-exports";
import { cronProcessUsageEventsRoutes } from "./cron-process-usage-events";
import { cronProjectChatEventSearchRoutes } from "./cron-project-chat-event-search";
import { cronPruneMemoryVersionsRoutes } from "./cron-prune-memory-versions";
import { cronPruneStoragePresignedUrlsRoutes } from "./cron-prune-storage-presigned-urls";
import { cronReconcileBillingEntitlementsRoutes } from "./cron-reconcile-billing-entitlements";
import { cronRefreshCodexTokensRoutes } from "./cron-refresh-codex-tokens";
import { cronRenewGmailWatchesRoutes } from "./cron-renew-gmail-watches";
import { cronRenewGoogleCalendarWatchesRoutes } from "./cron-renew-google-calendar-watches";
import { cronRenewGoogleFormsWatchesRoutes } from "./cron-renew-google-forms-watches";
import { cronRenewGoogleWorkspaceEventSubscriptionsRoutes } from "./cron-renew-google-workspace-event-subscriptions";
import { cronRetainChatEventsRoutes } from "./cron-retain-chat-events";
import { cronSnapshotChatEventsRoutes } from "./cron-snapshot-chat-events";
import { cronSteerRunTimeBudgetRoutes } from "./cron-steer-run-time-budget";
import { cronTelegramCleanupRoutes } from "./cron-telegram-cleanup";
import { customConnectorsRoutes } from "./custom-connectors";
import { desktopUpdateRoutes } from "./desktop-updates";
import { androidUpdateRoutes } from "./android-updates";
import { wechatReceiverRoutes } from "./wechat-receiver";
import { integrationsWechatRoutes } from "./integrations-wechat";
import { discordGatewayRoutes } from "./discord-gateway";
import { discordInteractionsRoutes } from "./discord-interactions";
import { discordOauthRoutes } from "./discord-oauth";
import { emailInboundRoutes } from "./email-inbound";
import { emailSubscriptionRoutes } from "./email-subscription";
import { notificationsRoutes } from "./notifications";
import { emailUnsubscribeRoutes } from "./email-unsubscribe";
import { featureSwitchesRoutes } from "./feature-switches";
import { appBootstrapRoutes } from "./app-bootstrap";
import { syncFrontierRoutes } from "./sync-frontier";
import { featureGuidesRoutes } from "./feature-guides";
import { feishuBrowserConnectRoutes } from "./feishu-browser-connect";
import { feishuConnectRoutes } from "./feishu-connect";
import { feishuEventsRoutes } from "./feishu-events";
import { feishuOauthRoutes } from "./feishu-oauth";
import { getStartedRoutes } from "./get-started";
import { friendReferralRoutes } from "./friend-referrals";
import { githubOauthRoutes } from "./github-oauth";
import { googleDrivePickerRoutes } from "./google-drive-picker";
import { healthRoutes } from "./health";
import { hostRoutes } from "./host";
import { imageIoGenerateRoutes } from "./image-io-generate";
import { integrationsWhatsappRoutes } from "./integrations-whatsapp";
import { integrationsHeartbeatRoutes } from "./integrations-heartbeat";
import { integrationsAgentPhoneRoutes } from "./integrations-agentphone";
import { integrationsDiscordRoutes } from "./integrations-discord";
import { integrationsDiscordFileRoutes } from "./integrations-discord-files";
import { integrationsDiscordMessageRoutes } from "./integrations-discord-message";
import { integrationsDiscordReadRoutes } from "./integrations-discord-read";
import { integrationsFeishuFileRoutes } from "./integrations-feishu-files";
import { integrationsFeishuMessageRoutes } from "./integrations-feishu-message";
import { integrationsGithubRoutes } from "./integrations-github";
import { integrationsGithubDownloadFileRoutes } from "./integrations-github-download-file";
import { integrationsGithubUploadCompleteRoutes } from "./integrations-github-upload-complete";
import { integrationsGithubUploadInitRoutes } from "./integrations-github-upload-init";
import { integrationsPhoneDownloadFileRoutes } from "./integrations-phone-download-file";
import { integrationsPhoneMessageRoutes } from "./integrations-phone-message";
import { integrationsPhoneUploadCompleteRoutes } from "./integrations-phone-upload-complete";
import { integrationsPhoneUploadInitRoutes } from "./integrations-phone-upload-init";
import { integrationsSlackRoutes } from "./integrations-slack";
import { integrationsSlackMessageRoutes } from "./integrations-slack-message";
import { integrationsSlackReadRoutes } from "./integrations-slack-read";
import { integrationsSlackUploadCompleteRoutes } from "./integrations-slack-upload-complete";
import { integrationsSlackUploadInitRoutes } from "./integrations-slack-upload-init";
import { integrationsSlackUploadMaterializeRoutes } from "./integrations-slack-upload-materialize";
import { integrationsTeamsDownloadFileRoutes } from "./integrations-teams-download-file";
import { integrationsTeamsMessageRoutes } from "./integrations-teams-message";
import { integrationsTeamsUploadCompleteRoutes } from "./integrations-teams-upload-complete";
import { integrationsTeamsUploadInitRoutes } from "./integrations-teams-upload-init";
import { integrationsTelegramRoutes } from "./integrations-telegram";
import { integrationsTelegramMessageRoutes } from "./integrations-telegram-message";
import { integrationsTelegramUploadCompleteRoutes } from "./integrations-telegram-upload-complete";
import { integrationsTelegramUploadInitRoutes } from "./integrations-telegram-upload-init";
import { mailRoutes } from "./mail";
import { mcpConnectorsRoutes } from "./mcp-connectors";
import { mcpOAuthClientMetadataRoutes } from "./mcp-oauth-client-metadata";
import { mcpServerRoutes } from "./mcp-server";
import { meModelProviderAccountRoutes } from "./me-model-provider-accounts";
import { meModelProvidersDeleteRoutes } from "./me-model-providers-delete";
import {
  meModelProvidersListRoutes,
  meThirdPartySubscriptionsListRoutes,
} from "./me-model-providers-list";
import { meModelProvidersResetSubscriptionRoutes } from "./me-model-providers-reset-subscription";
import { meModelProvidersUpsertRoutes } from "./me-model-providers-upsert";
import { modelCatalogRoutes } from "./model-catalog";
import { builtinTemplatesRoutes } from "./builtin-templates";
import { modelsV2Routes } from "./models";
import { morningBriefPreferenceRoutes } from "./morning-brief-preference";
import { proactiveSuggestionsRoutes } from "./proactive-preferences";
import { onboardingCompleteRoutes } from "./onboarding-complete";
import { onboardingDraftRoutes } from "./onboarding-draft";
import { onboardingRecommendationRoutes } from "./onboarding-recommendations";
import { onboardingSourcesRoutes } from "./onboarding-sources";
import { onboardingStatusRoutes } from "./onboarding-status";
import { orgDeleteRoutes } from "./org-delete";
import { orgInviteRoutes } from "./org-invite";
import { orgLogoRoutes } from "./org-logo";
import { orgMembersRoutes } from "./org-members";
import { orgMembershipRequestsRoutes } from "./org-membership-requests";
import { orgReadRoutes } from "./org-read";
import { orgOpenrouterPresetRoutes } from "./org-openrouter-preset";
import { paidToolsRoutes } from "./paid-tools";
import { presentationTemplatesRoutes } from "./presentation-templates";
import { androidPushRegistrationsRoutes } from "./android-push-registrations";
import { androidNotificationsRoutes } from "./android-notifications";
import { iosPushRegistrationsRoutes } from "./ios-push-registrations";
import { iosNotificationsRoutes } from "./ios-notifications";
import { pushSubscriptionsRoutes } from "./push-subscriptions";
import { realtimeTokenRoutes } from "./realtime-token";
import { registryResourceDownloadRoutes } from "./registry-resources-download";
import { runModelsRoutes } from "./run-models";
import { runInnerVoiceRoutes } from "./run-inner-voice";
import { runResourceRoutes } from "./run-resources";
import { runPhaseTimingRoutes } from "./run-phase-timing";
import { runnerBrowserRoutes } from "./runner-browser";
import { runnerCancellationRoutes } from "./runner-cancellation";
import { runnerSessionBackupRoutes } from "./runner-session-backups";
import { runnersRoutes } from "./runners";
import { runsRoutes } from "./runs";
import { runsCancelRoutes } from "./runs-cancel";
import { sharedThreadRoutes } from "./shared-threads";
import { chatThreadPdfFilenameRoutes } from "./chat-thread-pdf-filename";
import { skillImportRoutes } from "./skill-import";
import { slackChannelsRoutes } from "./slack-channels";
import { slackCommandsRoutes } from "./slack-commands";
import { slackConnectRoutes } from "./slack-connect";
import { slackEventsRoutes } from "./slack-events";
import { slackInteractiveRoutes } from "./slack-interactive";
import { slackOauthRoutes } from "./slack-oauth";
import { teamsBotRoutes } from "./teams-bot";
import { teamsBrowserConnectRoutes } from "./teams-browser-connect";
import { teamsConnectRoutes } from "./teams-connect";
import { teamsOauthRoutes } from "./teams-oauth";
import { uploadsCompleteRoutes } from "./uploads-complete";
import { uploadsMultipartRoutes } from "./uploads-multipart";
import { uploadsVoiceRoutes } from "./uploads-voice";
import { uploadsPrepareRoutes } from "./uploads-prepare";
import { usageMembersRoutes } from "./usage-members";
import { usageRecordRoutes } from "./usage-record";
import { usageSubscriptionTokensRoutes } from "./usage-subscription-tokens";
import { userExportRoutes } from "./user-export";
import { userModelPreferenceRoutes } from "./user-model-preference";
import { userPreferencesRoutes } from "./user-preferences";
import { userTemplatesRoutes } from "./user-templates";
import { transcribeRoutes } from "./transcribe";
import { gmailRunAttachmentRoutes } from "./gmail-run-attachments";
import { webFileUrlRoutes } from "./web-file-url";

import { dataRouterHistoryRoutes } from "./data-router-history";
import { webhooksAgentDataRequestRoutes } from "./webhooks-agent-data-request";
import { webhooksAgentCompleteRoutes } from "./webhooks-agent-complete";
import { webhooksRunMemoryArchiveRoutes } from "./webhooks-run-memory-archive";
import { webhooksAgentEventsRoutes } from "./webhooks-agent-events";
import { webhooksAgentGmailDraftUpdatedRoutes } from "./webhooks-agent-gmail-draft-updated";
import { webhooksAgentFirewallAuthRoutes } from "./webhooks-agent-firewall-auth";
import { webhooksAgentHealthUsageRoutes } from "./webhooks-agent-health-usage";
import { webhooksAgentStorageRoutes } from "./webhooks-agent-storage";
import { webhooksSubscriptionUsageRoutes } from "./webhooks-subscription-usage";
import { runnersStartupRoutes } from "./runners-startup";
import { webhooksBuiltInGenerationRoutes } from "./webhooks-built-in-generations";
import { webhooksClerkRoutes } from "./webhooks-clerk";
import { webhooksGithubRoutes } from "./webhooks-github";
import { webhooksGmailRoutes } from "./webhooks-gmail";
import { webhooksGoogleCalendarRoutes } from "./webhooks-google-calendar";
import { webhooksGoogleFormsRoutes } from "./webhooks-google-forms";
import { webhooksGoogleWorkspaceEventsRoutes } from "./webhooks-google-workspace-events";
import { serviceStatusRoutes } from "./service-status";
import { webhooksNotionRoutes } from "./webhooks-notion";
import { webhooksStripeRoutes } from "./webhooks-stripe";
import { webhooksStripeConnectRoutes } from "./webhooks-stripe-connect";
import { webhooksWorkflowAutomationsRoutes } from "./webhooks-workflow-automations";
import { welcomeChatThreadRoutes } from "./welcome-chat-threads";
import { workflowAutomationsRoutes } from "./workflow-automations";
import { workflowsRoutes } from "./workflows";

export const ROUTES: readonly RouteEntry[] = [
  ...runnersStartupRoutes,
  ...getStartedRoutes,
  ...friendReferralRoutes,
  ...healthRoutes,
  ...buildInfoRoutes,
  ...authMeRoutes,
  ...cliAuthRoutes,
  ...desktopUpdateRoutes,
  ...androidUpdateRoutes,
  ...githubOauthRoutes,
  ...userExportRoutes,
  ...cronProcessBackgroundJobsRoutes,
  ...cronCheckMailBouncesRoutes,
  ...cronProcessGmailSendQueueRoutes,
  ...cronProcessGetStartedTasksRoutes,
  ...cronProcessUserExportsRoutes,
  ...cronCleanupBackgroundJobsRoutes,
  ...webhooksClerkRoutes,
  ...webhooksBuiltInGenerationRoutes,
  ...webhooksGithubRoutes,
  ...webhooksGmailRoutes,
  ...webhooksGoogleFormsRoutes,
  ...webhooksGoogleCalendarRoutes,
  ...webhooksGoogleWorkspaceEventsRoutes,
  ...serviceStatusRoutes,
  ...webhooksNotionRoutes,
  ...webhooksWorkflowAutomationsRoutes,
  ...webhooksStripeRoutes,
  ...webhooksStripeConnectRoutes,
  ...webhooksAgentHealthUsageRoutes,
  ...webhooksAgentCompleteRoutes,
  ...webhooksRunMemoryArchiveRoutes,
  ...webhooksAgentDataRequestRoutes,
  ...dataRouterHistoryRoutes,
  ...webhooksAgentEventsRoutes,
  ...webhooksAgentGmailDraftUpdatedRoutes,
  ...webhooksAgentFirewallAuthRoutes,
  ...webhooksAgentStorageRoutes,
  ...webhooksSubscriptionUsageRoutes,
  ...builtinConnectorsAutomaticRoutes,
  ...walletRoutes,
  ...linkApprovalWorkflowRoutes,
  ...builtinConnectorsSlugCallbackRoutes,
  ...connectorOAuthCompletionRoutes,
  ...cronCompactChatThreadSnapshotsRoutes,
  ...cronProjectChatEventSearchRoutes,
  ...cronSnapshotChatEventsRoutes,
  ...cronRetainChatEventsRoutes,
  ...cronCompactUsageEventsRoutes,
  ...cronRunEstimatesRoutes,
  ...cronCleanupSandboxesRoutes,
  ...cronCleanupXResourceReadsRoutes,
  ...cronConnectorCatalogRoutes,
  ...cronConnectorOauthStateCleanupRoutes,
  ...cronCleanupSuggestionsRoutes,
  ...cronExecuteWorkflowAutomationsRoutes,
  ...cronProactiveRoutes,
  ...cronMonitorChatEventQueueRoutes,
  ...cronChatActionReceiptsRoutes,
  ...cronRenewGmailWatchesRoutes,
  ...cronRenewGoogleFormsWatchesRoutes,
  ...cronRenewGoogleCalendarWatchesRoutes,
  ...cronRenewGoogleWorkspaceEventSubscriptionsRoutes,
  ...cronProcessUsageEventsRoutes,
  ...cronReconcileBillingEntitlementsRoutes,
  ...cronRefreshCodexTokensRoutes,
  ...cronPruneStoragePresignedUrlsRoutes,
  ...cronPruneMemoryVersionsRoutes,
  ...cronBrowserReconcileRoutes,
  ...cronSteerRunTimeBudgetRoutes,
  ...cronTelegramCleanupRoutes,
  ...emailUnsubscribeRoutes,
  ...composerDraftRoutes,
  ...feedRoutes,
  ...instructionsRoutes,
  ...artifactCatalogRoutes,
  ...artifactFavoritesRoutes,
  ...billingAutoRechargeRoutes,
  ...billingCheckoutRoutes,
  ...billingConcurrencyCheckoutRoutes,
  ...billingConcurrencySubscriptionRoutes,
  ...billingCreditCheckoutRoutes,
  ...billingDowngradeRoutes,
  ...billingInvoicesRoutes,
  ...billingPortalRoutes,
  ...billingFeedbackRoutes,
  ...billingRestoreRoutes,
  ...billingStatusRoutes,
  ...billingUsagePackCreditsRoutes,
  ...bankingRoutes,
  ...projectRoutes,
  ...projectChatRoutes,
  ...chatThreadRoutes,
  ...welcomeChatThreadRoutes,
  ...chatEventsRoutes,
  ...sharedThreadRoutes,
  ...chatThreadPdfFilenameRoutes,
  ...antigravityDeviceAuthRoutes,
  ...claudeCodeDeviceAuthRoutes,
  ...computerUseRoutes,
  ...nodeTunnelRoutes,
  ...codexDeviceAuthRoutes,
  ...grokDeviceAuthRoutes,
  ...connectorCatalogRoutes,
  ...connectedConnectorsRoutes,
  ...remotesRoutes,
  ...connectorCheckRoutes,
  ...builtinConnectorsExternalCodeRoutes,
  ...builtinConnectorsOauthDeviceAuthRoutes,
  ...builtinConnectorsRoutes,
  ...connectorAccountRoutes,
  ...chatConnectorAccessRoutes,
  ...runConnectorAccountRoutes,
  ...remoteDevicesRoutes,
  ...chatActionsRoutes,
  ...retiredIosApprovalRoutes,
  ...workspacesRoutes,
  ...auditEventsRoutes,
  ...connectorPermissionsRoutes,
  ...customConnectorsRoutes,
  ...emailInboundRoutes,
  ...integrationsEmailRoutes,
  ...integrationsEmailUploadCompleteRoutes,
  ...integrationsEmailSessionRoutes,
  ...featureSwitchesRoutes,
  ...appBootstrapRoutes,
  ...featureGuidesRoutes,
  ...hostRoutes,
  ...artifactAccessRoutes,
  ...artifactReferenceRoutes,
  ...artifactOgRoutes,
  ...artifactDownloadRoutes,
  ...builtInGenerationRoutes,
  ...imageIoGenerateRoutes,
  ...mailRoutes,
  ...mcpConnectorsRoutes,
  ...mcpOAuthClientMetadataRoutes,
  ...mcpServerRoutes,
  ...runnerBrowserRoutes,
  ...browserRoutes,
  ...browserUserActionRoutes,
  ...modelCatalogRoutes,
  ...modelsV2Routes,
  ...builtinTemplatesRoutes,
  ...runModelsRoutes,
  ...runPhaseTimingRoutes,
  ...runInnerVoiceRoutes,
  ...runResourceRoutes,
  ...meModelProvidersDeleteRoutes,
  ...meModelProviderAccountRoutes,
  ...meModelProvidersListRoutes,
  ...meThirdPartySubscriptionsListRoutes,
  ...meModelProvidersResetSubscriptionRoutes,
  ...meModelProvidersUpsertRoutes,
  ...transcribeRoutes,
  ...webFileUrlRoutes,
  ...gmailRunAttachmentRoutes,
  ...realtimeTokenRoutes,
  ...runsRoutes,
  ...runsCancelRoutes,
  ...onboardingCompleteRoutes,
  ...onboardingDraftRoutes,
  ...onboardingRecommendationRoutes,
  ...onboardingStatusRoutes,
  ...onboardingSourcesRoutes,
  ...orgInviteRoutes,
  ...orgDeleteRoutes,
  ...orgLogoRoutes,
  ...orgMembersRoutes,
  ...orgMembershipRequestsRoutes,
  ...orgReadRoutes,
  ...orgOpenrouterPresetRoutes,
  ...googleDrivePickerRoutes,
  ...pushSubscriptionsRoutes,
  ...androidPushRegistrationsRoutes,
  ...androidNotificationsRoutes,
  ...iosPushRegistrationsRoutes,
  ...iosNotificationsRoutes,
  ...userPreferencesRoutes,
  ...paidToolsRoutes,
  ...userModelPreferenceRoutes,
  ...morningBriefPreferenceRoutes,
  ...proactiveSuggestionsRoutes,
  ...emailSubscriptionRoutes,
  ...notificationsRoutes,
  ...workflowsRoutes,
  ...workflowAutomationsRoutes,
  ...skillImportRoutes,
  ...integrationsGithubRoutes,
  ...slackConnectRoutes,
  ...slackOauthRoutes,
  ...discordOauthRoutes,
  ...discordInteractionsRoutes,
  ...slackCommandsRoutes,
  ...slackEventsRoutes,
  ...integrationsWechatRoutes,
  ...integrationsWechatMessagesRoutes,
  ...integrationsWechatFileRoutes,
  ...wechatReceiverRoutes,
  ...discordGatewayRoutes,
  ...slackInteractiveRoutes,
  ...feishuBrowserConnectRoutes,
  ...feishuConnectRoutes,
  ...feishuEventsRoutes,
  ...feishuOauthRoutes,
  ...teamsBrowserConnectRoutes,
  ...teamsBotRoutes,
  ...teamsConnectRoutes,
  ...teamsOauthRoutes,
  ...integrationsAgentPhoneRoutes,
  ...integrationsHeartbeatRoutes,
  ...integrationsWhatsappRoutes,
  ...integrationsPhoneDownloadFileRoutes,
  ...integrationsPhoneMessageRoutes,
  ...integrationsPhoneUploadCompleteRoutes,
  ...integrationsPhoneUploadInitRoutes,
  ...integrationsGithubDownloadFileRoutes,
  ...integrationsGithubUploadCompleteRoutes,
  ...integrationsGithubUploadInitRoutes,
  ...integrationsFeishuFileRoutes,
  ...integrationsDiscordFileRoutes,
  ...integrationsSlackRoutes,
  ...integrationsDiscordRoutes,
  ...integrationsSlackMessageRoutes,
  ...integrationsSlackReadRoutes,
  ...integrationsDiscordReadRoutes,
  ...integrationsDiscordMessageRoutes,
  ...integrationsFeishuMessageRoutes,
  ...integrationsSlackUploadCompleteRoutes,
  ...integrationsSlackUploadInitRoutes,
  ...integrationsSlackUploadMaterializeRoutes,
  ...integrationsTeamsDownloadFileRoutes,
  ...integrationsTeamsMessageRoutes,
  ...integrationsTeamsUploadCompleteRoutes,
  ...integrationsTeamsUploadInitRoutes,
  ...slackChannelsRoutes,
  ...integrationsTelegramRoutes,
  ...integrationsTelegramMessageRoutes,
  ...integrationsTelegramUploadCompleteRoutes,
  ...integrationsTelegramUploadInitRoutes,
  ...uploadsCompleteRoutes,
  ...uploadsMultipartRoutes,
  ...prefillRoutes,
  ...uploadsPrepareRoutes,
  ...uploadsVoiceRoutes,
  ...presentationTemplatesRoutes,
  ...userTemplatesRoutes,
  ...registryResourceDownloadRoutes,
  ...usageMembersRoutes,
  ...usageRecordRoutes,
  ...usageSubscriptionTokensRoutes,
  ...runnersRoutes,
  ...runnerCancellationRoutes,
  ...runnerSessionBackupRoutes,
  ...syncFrontierRoutes,
];
