import { runnerRemoteAuditRoutes } from "./routes/runner-remote-audit";
import { auditEventsRoutes } from "./routes/audit-events";
import { artifactAccessRoutes } from "./routes/artifact-access";
import { larkOfficialReadRoutes } from "./routes/lark-official-read";
import { larkOfficialEventsRoutes } from "./routes/lark-official-events";
import { larkOfficialRoutes } from "./routes/lark-official";
import { phoneUseRoutes } from "./routes/phone-use";
import { integrationsEmailRoutes } from "./routes/integrations-email";
import { integrationsEmailUploadCompleteRoutes } from "./routes/integrations-email-upload-complete";
import { integrationsEmailSessionRoutes } from "./routes/integrations-email-session";
import { prefillRoutes } from "./routes/prefills";
import { marketingHandoffsRoutes } from "./routes/marketing-handoffs";
import { integrationsWechatFileRoutes } from "./routes/integrations-wechat-files";
import { integrationsWechatMessagesRoutes } from "./routes/integrations-wechat-messages";
import type { RouteEntry } from "./route-entry";
import { composerDraftRoutes } from "./routes/composer-draft";
import { feedRoutes } from "./routes/feed";
import { instructionsRoutes } from "./routes/instructions";
import { artifactCatalogRoutes } from "./routes/artifact-catalog";
import { artifactMentionCandidatesRoutes } from "./routes/artifact-mention-candidates";
import { artifactFavoritesRoutes } from "./routes/artifact-favorites";
import { artifactDownloadRoutes } from "./routes/artifact-downloads";
import { artifactReferenceRoutes } from "./routes/artifact-references";
import { artifactOgRoutes } from "./routes/artifact-og";
import { authMeRoutes } from "./routes/auth-me";
import { bankingRoutes } from "./routes/banking";
import { linkApprovalWorkflowRoutes } from "./routes/link-approval-workflow";
import { walletRoutes } from "./routes/wallet";
import { billingAutoRechargeRoutes } from "./routes/billing-auto-recharge";
import { billingCheckoutRoutes } from "./routes/billing-checkout";
import { billingConcurrencyCheckoutRoutes } from "./routes/billing-concurrency-checkout";
import { billingConcurrencySubscriptionRoutes } from "./routes/billing-concurrency-subscriptions";
import { billingCreditCheckoutRoutes } from "./routes/billing-credit-checkout";
import { billingDowngradeRoutes } from "./routes/billing-downgrade";
import { billingInvoicesRoutes } from "./routes/billing-invoices";
import { billingPortalRoutes } from "./routes/billing-portal";
import { billingFeedbackRoutes } from "./routes/billing-feedback";
import { billingRestoreRoutes } from "./routes/billing-restore";
import { billingStatusRoutes } from "./routes/billing-status";
import { billingUsagePackCreditsRoutes } from "./routes/billing-usage-pack-credits";
import { tailscaleRoutes } from "./routes/tailscale";
import { browserRoutes } from "./routes/browser";
import { browserAuthorizationRoutes } from "./routes/browser-authorization";
import { browserUserActionRoutes } from "./routes/browser-user-actions";
import { buildInfoRoutes } from "./routes/build-info";
import { builtInGenerationRoutes } from "./routes/built-in-generation";
import { chatEventsRoutes } from "./routes/chat-events";
import { chatRemoteAccessRoutes } from "./routes/chat-remote-access";
import { projectChatRoutes } from "./routes/project-chat";
import { projectRoutes } from "./routes/projects";
import { chatThreadRoutes } from "./routes/chat-threads";
import { antigravityDeviceAuthRoutes } from "./routes/antigravity-device-auth";
import { claudeCodeDeviceAuthRoutes } from "./routes/claude-code-device-auth";
import { cliAuthRoutes } from "./routes/cli-auth";
import { cloudflareAccessRoutes } from "./routes/cloudflare-access";
import { codexDeviceAuthRoutes } from "./routes/codex-device-auth";
import { computerUseRoutes } from "./routes/computer-use";
import { computerUseAuthorizationRoutes } from "./routes/computer-use-authorization";
import { vncAuthorizationRoutes } from "./routes/vnc-authorization";
import { sshAuthorizationRoutes } from "./routes/ssh-authorization";
import { desktopShellAuthorizationRoutes } from "./routes/desktop-shell-authorization";
import { connectorAccountRoutes } from "./routes/connector-accounts";
import { chatConnectorAccessRoutes } from "./routes/chat-connector-access";
import { runConnectorAccountRoutes } from "./routes/run-connector-accounts";
import { remoteDevicesRoutes } from "./routes/remote-devices";
import { workspacesRoutes } from "./routes/workspaces";
import { connectorPermissionsRoutes } from "./routes/connector-permissions";
import { connectorCatalogRoutes } from "./routes/connector-catalog";
import { connectorCheckRoutes } from "./routes/connector-check";
import { connectedConnectorsRoutes } from "./routes/connected-connectors";
import { remotesRoutes } from "./routes/remotes";
import { builtinConnectorsRoutes } from "./routes/connectors";
import { builtinConnectorsAutomaticRoutes } from "./routes/connectors-automatic";
import { builtinConnectorsExternalCodeRoutes } from "./routes/connectors-external-code";
import { builtinConnectorsOauthDeviceAuthRoutes } from "./routes/connectors-oauth-device-auth";
import { builtinConnectorsSlugCallbackRoutes } from "./routes/connectors-slug-callback";
import { cronBrowserReconcileRoutes } from "./routes/cron-browser-reconcile";
import { cronCleanupSandboxesRoutes } from "./routes/cron-cleanup-sandboxes";
import { cronCleanupXResourceReadsRoutes } from "./routes/cron-cleanup-x-resource-reads";
import { cronCompactChatThreadSnapshotsRoutes } from "./routes/cron-compact-chat-thread-snapshots";
import { cronCompactUsageEventsRoutes } from "./routes/cron-compact-usage-events";
import { cronComputerUseScreenshotCleanupRoutes } from "./routes/cron-computer-use-screenshot-cleanup";
import { cronConnectorCatalogRoutes } from "./routes/cron-connector-catalog";
import { cronConnectorOauthStateCleanupRoutes } from "./routes/cron-connector-oauth-state-cleanup";
import { cronCleanupSuggestionsRoutes } from "./routes/cron-cleanup-suggestions";
import { cronProactiveRoutes } from "./routes/cron-proactive";
import { cronExecuteWorkflowAutomationsRoutes } from "./routes/cron-execute-workflow-automations";
import { cronMonitorChatEventQueueRoutes } from "./routes/cron-monitor-chat-event-queue";
import { cronCleanupBackgroundJobsRoutes } from "./routes/cron-cleanup-background-jobs";
import { cronProcessBackgroundJobsRoutes } from "./routes/cron-process-background-jobs";
import { cronCheckMailBouncesRoutes } from "./routes/cron-check-mail-bounces";
import { cronProcessGmailSendQueueRoutes } from "./routes/cron-process-gmail-send-queue";
import { cronProcessMarketingRewardJobsRoutes } from "./routes/cron-process-marketing-reward-jobs";
import { cronProcessUserExportsRoutes } from "./routes/cron-process-user-exports";
import { cronReconcileImageGenerationsRoutes } from "./routes/cron-reconcile-image-generations";
import { cronProcessUsageEventsRoutes } from "./routes/cron-process-usage-events";
import { cronProjectChatEventSearchRoutes } from "./routes/cron-project-chat-event-search";
import { cronPruneMemoryVersionsRoutes } from "./routes/cron-prune-memory-versions";
import { cronPruneStoragePresignedUrlsRoutes } from "./routes/cron-prune-storage-presigned-urls";
import { cronReconcileBillingEntitlementsRoutes } from "./routes/cron-reconcile-billing-entitlements";
import { cronRefreshCodexTokensRoutes } from "./routes/cron-refresh-codex-tokens";
import { cronRenewGmailWatchesRoutes } from "./routes/cron-renew-gmail-watches";
import { cronRenewGoogleCalendarWatchesRoutes } from "./routes/cron-renew-google-calendar-watches";
import { cronRenewGoogleFormsWatchesRoutes } from "./routes/cron-renew-google-forms-watches";
import { cronRenewGoogleWorkspaceEventSubscriptionsRoutes } from "./routes/cron-renew-google-workspace-event-subscriptions";
import { cronRetainChatEventsRoutes } from "./routes/cron-retain-chat-events";
import { cronSnapshotChatEventsRoutes } from "./routes/cron-snapshot-chat-events";
import { cronSteerRunTimeBudgetRoutes } from "./routes/cron-steer-run-time-budget";
import { cronSyncSkillsRoutes } from "./routes/cron-sync-skills";
import { cronTelegramCleanupRoutes } from "./routes/cron-telegram-cleanup";
import { customConnectorsRoutes } from "./routes/custom-connectors";
import { desktopUpdateRoutes } from "./routes/desktop-updates";
import { androidUpdateRoutes } from "./routes/android-updates";
import { wechatReceiverRoutes } from "./routes/wechat-receiver";
import { integrationsWechatRoutes } from "./routes/integrations-wechat";
import { discordGatewayRoutes } from "./routes/discord-gateway";
import { discordInteractionsRoutes } from "./routes/discord-interactions";
import { discordOauthRoutes } from "./routes/discord-oauth";
import { emailInboundRoutes } from "./routes/email-inbound";
import { emailSubscriptionRoutes } from "./routes/email-subscription";
import { notificationsRoutes } from "./routes/notifications";
import { emailUnsubscribeRoutes } from "./routes/email-unsubscribe";
import { featureSwitchesRoutes } from "./routes/feature-switches";
import { featureGuidesRoutes } from "./routes/feature-guides";
import { feishuBrowserConnectRoutes } from "./routes/feishu-browser-connect";
import { feishuConnectRoutes } from "./routes/feishu-connect";
import { feishuEventsRoutes } from "./routes/feishu-events";
import { feishuOauthRoutes } from "./routes/feishu-oauth";
import { getStartedRoutes } from "./routes/get-started";
import { marketingRewardSettlementRoutes } from "./routes/marketing-reward-settlement";
import { marketingRewardNotificationRoutes } from "./routes/marketing-reward-notification";
import { friendReferralRoutes } from "./routes/friend-referrals";
import { githubOauthRoutes } from "./routes/github-oauth";
import { googleDrivePickerRoutes } from "./routes/google-drive-picker";
import { healthRoutes } from "./routes/health";
import { hostRoutes } from "./routes/host";
import { imageIoGenerateRoutes } from "./routes/image-io-generate";
import { integrationsWhatsappRoutes } from "./routes/integrations-whatsapp";
import { integrationsHeartbeatRoutes } from "./routes/integrations-heartbeat";
import { integrationsAgentPhoneRoutes } from "./routes/integrations-agentphone";
import { integrationsDiscordRoutes } from "./routes/integrations-discord";
import { integrationsDiscordFileRoutes } from "./routes/integrations-discord-files";
import { integrationsDiscordMessageRoutes } from "./routes/integrations-discord-message";
import { integrationsDiscordReadRoutes } from "./routes/integrations-discord-read";
import { integrationsFeishuFileRoutes } from "./routes/integrations-feishu-files";
import { integrationsFeishuMessageRoutes } from "./routes/integrations-feishu-message";
import { integrationsGithubRoutes } from "./routes/integrations-github";
import { integrationsGithubDownloadFileRoutes } from "./routes/integrations-github-download-file";
import { integrationsGithubUploadCompleteRoutes } from "./routes/integrations-github-upload-complete";
import { integrationsGithubUploadInitRoutes } from "./routes/integrations-github-upload-init";
import { integrationsPhoneDownloadFileRoutes } from "./routes/integrations-phone-download-file";
import { integrationsPhoneMessageRoutes } from "./routes/integrations-phone-message";
import { integrationsPhoneUploadCompleteRoutes } from "./routes/integrations-phone-upload-complete";
import { integrationsPhoneUploadInitRoutes } from "./routes/integrations-phone-upload-init";
import { integrationsSlackRoutes } from "./routes/integrations-slack";
import { integrationsSlackMessageRoutes } from "./routes/integrations-slack-message";
import { integrationsSlackReadRoutes } from "./routes/integrations-slack-read";
import { integrationsSlackUploadCompleteRoutes } from "./routes/integrations-slack-upload-complete";
import { integrationsSlackUploadInitRoutes } from "./routes/integrations-slack-upload-init";
import { integrationsSlackUploadMaterializeRoutes } from "./routes/integrations-slack-upload-materialize";
import { integrationsTeamsDownloadFileRoutes } from "./routes/integrations-teams-download-file";
import { integrationsTeamsMessageRoutes } from "./routes/integrations-teams-message";
import { integrationsTeamsUploadCompleteRoutes } from "./routes/integrations-teams-upload-complete";
import { integrationsTeamsUploadInitRoutes } from "./routes/integrations-teams-upload-init";
import { integrationsTelegramRoutes } from "./routes/integrations-telegram";
import { integrationsTelegramMessageRoutes } from "./routes/integrations-telegram-message";
import { integrationsTelegramUploadCompleteRoutes } from "./routes/integrations-telegram-upload-complete";
import { integrationsTelegramUploadInitRoutes } from "./routes/integrations-telegram-upload-init";
import { mailRoutes } from "./routes/mail";
import { mcpConnectorsRoutes } from "./routes/mcp-connectors";
import { mcpOAuthClientMetadataRoutes } from "./routes/mcp-oauth-client-metadata";
import { mcpServerRoutes } from "./routes/mcp-server";
import { meModelProviderAccountRoutes } from "./routes/me-model-provider-accounts";
import { meModelProvidersDeleteRoutes } from "./routes/me-model-providers-delete";
import {
  meModelProvidersListRoutes,
  meThirdPartySubscriptionsListRoutes,
} from "./routes/me-model-providers-list";
import { meModelProvidersResetSubscriptionRoutes } from "./routes/me-model-providers-reset-subscription";
import { meModelProvidersUpsertRoutes } from "./routes/me-model-providers-upsert";
import { modelCatalogRoutes } from "./routes/model-catalog";
import { builtinTemplatesRoutes } from "./routes/builtin-templates";
import { modelsV2Routes } from "./routes/models";
import { morningBriefPreferenceRoutes } from "./routes/morning-brief-preference";
import { proactiveSuggestionsRoutes } from "./routes/proactive-preferences";
import { onboardingCompleteRoutes } from "./routes/onboarding-complete";
import { onboardingDraftRoutes } from "./routes/onboarding-draft";
import { onboardingRecommendationRoutes } from "./routes/onboarding-recommendations";
import { onboardingSourcesRoutes } from "./routes/onboarding-sources";
import { onboardingStatusRoutes } from "./routes/onboarding-status";
import { orgDeleteRoutes } from "./routes/org-delete";
import { orgInviteRoutes } from "./routes/org-invite";
import { orgLogoRoutes } from "./routes/org-logo";
import { orgMembersRoutes } from "./routes/org-members";
import { orgMembershipRequestsRoutes } from "./routes/org-membership-requests";
import { orgReadRoutes } from "./routes/org-read";
import { orgOpenrouterPresetRoutes } from "./routes/org-openrouter-preset";
import { paidToolsRoutes } from "./routes/paid-tools";
import { presentationTemplatesRoutes } from "./routes/presentation-templates";
import { androidPushRegistrationsRoutes } from "./routes/android-push-registrations";
import { androidNotificationsRoutes } from "./routes/android-notifications";
import { iosLiveActivitiesRoutes } from "./routes/ios-live-activities";
import { iosPushRegistrationsRoutes } from "./routes/ios-push-registrations";
import { iosNotificationsRoutes } from "./routes/ios-notifications";
import { pushSubscriptionsRoutes } from "./routes/push-subscriptions";
import { realtimeTokenRoutes } from "./routes/realtime-token";
import { registryResourceDownloadRoutes } from "./routes/registry-resources-download";
import { runModelsRoutes } from "./routes/run-models";
import { runPhaseTimingRoutes } from "./routes/run-phase-timing";
import { runnerBrowserRoutes } from "./routes/runner-browser";
import { runnerCancellationRoutes } from "./routes/runner-cancellation";
import { runnerSshRoutes } from "./routes/runner-ssh";
import { runnerVncRoutes } from "./routes/runner-vnc";
import { runnersRoutes } from "./routes/runners";
import { runsRoutes } from "./routes/runs";
import { runsCancelRoutes } from "./routes/runs-cancel";
import { sharedThreadRoutes } from "./routes/shared-threads";
import { chatThreadPdfFilenameRoutes } from "./routes/chat-thread-pdf-filename";
import { skillImportRoutes } from "./routes/skill-import";
import { slackChannelsRoutes } from "./routes/slack-channels";
import { slackCommandsRoutes } from "./routes/slack-commands";
import { slackConnectRoutes } from "./routes/slack-connect";
import { slackEventsRoutes } from "./routes/slack-events";
import { slackInteractiveRoutes } from "./routes/slack-interactive";
import { slackOauthRoutes } from "./routes/slack-oauth";
import { sshAccessRoutes } from "./routes/ssh-access";
import { sshConnectionsRoutes } from "./routes/ssh-connections";
import { teamsBotRoutes } from "./routes/teams-bot";
import { teamsBrowserConnectRoutes } from "./routes/teams-browser-connect";
import { teamsConnectRoutes } from "./routes/teams-connect";
import { teamsOauthRoutes } from "./routes/teams-oauth";
import { uploadsCompleteRoutes } from "./routes/uploads-complete";
import { uploadsMultipartRoutes } from "./routes/uploads-multipart";
import { uploadsPrepareRoutes } from "./routes/uploads-prepare";
import { usageMembersRoutes } from "./routes/usage-members";
import { usageRecordRoutes } from "./routes/usage-record";
import { usageSubscriptionTokensRoutes } from "./routes/usage-subscription-tokens";
import { userExportRoutes } from "./routes/user-export";
import { userModelPreferenceRoutes } from "./routes/user-model-preference";
import { userPreferencesRoutes } from "./routes/user-preferences";
import { userTemplatesRoutes } from "./routes/user-templates";
import { vncAccessRoutes } from "./routes/vnc-access";
import { vncConnectionsRoutes } from "./routes/vnc-connections";
import { voiceIoPolishRoutes } from "./routes/voice-io-polish";
import { voiceIoQuotaRoutes } from "./routes/voice-io-quota";
import { transcribeRoutes } from "./routes/transcribe";
import { voiceIoTranscribeRoutes } from "./routes/voice-io-transcribe";
import { webFileUrlRoutes } from "./routes/web-file-url";

import { dataRouterHistoryRoutes } from "./routes/data-router-history";
import { webhooksAgentDataRequestRoutes } from "./routes/webhooks-agent-data-request";
import { webhooksAgentCompleteRoutes } from "./routes/webhooks-agent-complete";
import { webhooksRunMemoryArchiveRoutes } from "./routes/webhooks-run-memory-archive";
import { webhooksAgentEventsRoutes } from "./routes/webhooks-agent-events";
import { webhooksAgentGmailDraftUpdatedRoutes } from "./routes/webhooks-agent-gmail-draft-updated";
import { webhooksAgentFirewallAuthRoutes } from "./routes/webhooks-agent-firewall-auth";
import { webhooksAgentHealthUsageTelemetryRoutes } from "./routes/webhooks-agent-health-usage-telemetry";
import { webhooksAgentSessionOutputRoutes } from "./routes/webhooks-agent-session-output";
import { webhooksAgentStorageRoutes } from "./routes/webhooks-agent-storage";
import { runnersStartupRoutes } from "./routes/runners-startup";
import { webhooksBuiltInGenerationRoutes } from "./routes/webhooks-built-in-generations";
import { webhooksClerkRoutes } from "./routes/webhooks-clerk";
import { webhooksGithubRoutes } from "./routes/webhooks-github";
import { webhooksGmailRoutes } from "./routes/webhooks-gmail";
import { webhooksGoogleCalendarRoutes } from "./routes/webhooks-google-calendar";
import { webhooksGoogleFormsRoutes } from "./routes/webhooks-google-forms";
import { webhooksGoogleWorkspaceEventsRoutes } from "./routes/webhooks-google-workspace-events";
import { webhooksNotionRoutes } from "./routes/webhooks-notion";
import { webhooksStripeRoutes } from "./routes/webhooks-stripe";
import { webhooksStripeConnectRoutes } from "./routes/webhooks-stripe-connect";
import { webhooksWorkflowAutomationsRoutes } from "./routes/webhooks-workflow-automations";
import { welcomeChatThreadRoutes } from "./routes/welcome-chat-threads";
import { workflowAutomationsRoutes } from "./routes/workflow-automations";
import { workflowsRoutes } from "./routes/workflows";

export const ROUTES: readonly RouteEntry[] = [
  ...runnersStartupRoutes,
  ...getStartedRoutes,
  ...marketingRewardSettlementRoutes,
  ...marketingRewardNotificationRoutes,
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
  ...cronProcessMarketingRewardJobsRoutes,
  ...cronProcessUserExportsRoutes,
  ...cronCleanupBackgroundJobsRoutes,
  ...cronReconcileImageGenerationsRoutes,
  ...webhooksClerkRoutes,
  ...webhooksBuiltInGenerationRoutes,
  ...webhooksGithubRoutes,
  ...webhooksGmailRoutes,
  ...webhooksGoogleFormsRoutes,
  ...webhooksGoogleCalendarRoutes,
  ...webhooksGoogleWorkspaceEventsRoutes,
  ...webhooksNotionRoutes,
  ...webhooksWorkflowAutomationsRoutes,
  ...webhooksStripeRoutes,
  ...webhooksStripeConnectRoutes,
  ...webhooksAgentHealthUsageTelemetryRoutes,
  ...webhooksAgentCompleteRoutes,
  ...webhooksRunMemoryArchiveRoutes,
  ...webhooksAgentDataRequestRoutes,
  ...dataRouterHistoryRoutes,
  ...webhooksAgentEventsRoutes,
  ...webhooksAgentGmailDraftUpdatedRoutes,
  ...webhooksAgentSessionOutputRoutes,
  ...webhooksAgentFirewallAuthRoutes,
  ...webhooksAgentStorageRoutes,
  ...builtinConnectorsAutomaticRoutes,
  ...walletRoutes,
  ...linkApprovalWorkflowRoutes,
  ...builtinConnectorsSlugCallbackRoutes,
  ...cronCompactChatThreadSnapshotsRoutes,
  ...cronProjectChatEventSearchRoutes,
  ...cronSnapshotChatEventsRoutes,
  ...cronRetainChatEventsRoutes,
  ...cronCompactUsageEventsRoutes,
  ...cronCleanupSandboxesRoutes,
  ...cronCleanupXResourceReadsRoutes,
  ...cronConnectorCatalogRoutes,
  ...cronConnectorOauthStateCleanupRoutes,
  ...cronCleanupSuggestionsRoutes,
  ...cronExecuteWorkflowAutomationsRoutes,
  ...cronProactiveRoutes,
  ...cronMonitorChatEventQueueRoutes,
  ...cronRenewGmailWatchesRoutes,
  ...cronRenewGoogleFormsWatchesRoutes,
  ...cronRenewGoogleCalendarWatchesRoutes,
  ...cronRenewGoogleWorkspaceEventSubscriptionsRoutes,
  ...cronProcessUsageEventsRoutes,
  ...cronReconcileBillingEntitlementsRoutes,
  ...cronRefreshCodexTokensRoutes,
  ...cronPruneStoragePresignedUrlsRoutes,
  ...cronPruneMemoryVersionsRoutes,
  ...cronComputerUseScreenshotCleanupRoutes,
  ...cronBrowserReconcileRoutes,
  ...cronSteerRunTimeBudgetRoutes,
  ...cronSyncSkillsRoutes,
  ...cronTelegramCleanupRoutes,
  ...emailUnsubscribeRoutes,
  ...composerDraftRoutes,
  ...feedRoutes,
  ...instructionsRoutes,
  ...artifactCatalogRoutes,
  ...artifactMentionCandidatesRoutes,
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
  ...computerUseAuthorizationRoutes,
  ...desktopShellAuthorizationRoutes,
  ...sshAuthorizationRoutes,
  ...vncAuthorizationRoutes,
  ...computerUseRoutes,
  ...phoneUseRoutes,
  ...codexDeviceAuthRoutes,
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
  ...workspacesRoutes,
  ...auditEventsRoutes,
  ...runnerRemoteAuditRoutes,
  ...connectorPermissionsRoutes,
  ...customConnectorsRoutes,
  ...emailInboundRoutes,
  ...integrationsEmailRoutes,
  ...integrationsEmailUploadCompleteRoutes,
  ...integrationsEmailSessionRoutes,
  ...featureSwitchesRoutes,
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
  ...sshConnectionsRoutes,
  ...vncConnectionsRoutes,
  ...chatRemoteAccessRoutes,
  ...vncAccessRoutes,
  ...runnerVncRoutes,
  ...cloudflareAccessRoutes,
  ...tailscaleRoutes,
  ...sshAccessRoutes,
  ...runnerSshRoutes,
  ...runnerBrowserRoutes,
  ...browserRoutes,
  ...browserAuthorizationRoutes,
  ...browserUserActionRoutes,
  ...modelCatalogRoutes,
  ...modelsV2Routes,
  ...builtinTemplatesRoutes,
  ...runModelsRoutes,
  ...runPhaseTimingRoutes,
  ...meModelProvidersDeleteRoutes,
  ...meModelProviderAccountRoutes,
  ...meModelProvidersListRoutes,
  ...meThirdPartySubscriptionsListRoutes,
  ...meModelProvidersResetSubscriptionRoutes,
  ...meModelProvidersUpsertRoutes,
  ...voiceIoQuotaRoutes,
  ...voiceIoPolishRoutes,
  ...transcribeRoutes,
  ...voiceIoTranscribeRoutes,
  ...webFileUrlRoutes,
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
  ...iosLiveActivitiesRoutes,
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
  ...larkOfficialReadRoutes,
  ...larkOfficialRoutes,
  ...feishuConnectRoutes,
  ...larkOfficialEventsRoutes,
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
  ...marketingHandoffsRoutes,
  ...prefillRoutes,
  ...uploadsPrepareRoutes,
  ...presentationTemplatesRoutes,
  ...userTemplatesRoutes,
  ...registryResourceDownloadRoutes,
  ...usageMembersRoutes,
  ...usageRecordRoutes,
  ...usageSubscriptionTokensRoutes,
  ...runnersRoutes,
  ...runnerCancellationRoutes,
];
