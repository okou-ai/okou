/**
 * MSW Request Handlers
 *
 * This file aggregates all API mock handlers.
 * Import handlers from individual files and combine them here.
 */

import { http, HttpResponse } from "msw";
import { now } from "../../lib/time.ts";
import { resetAblySubscriptions } from "../ably.ts";
import { chatThreadHandlers } from "./api-chat-threads.ts";
import { apiAuditEventsHandlers } from "./api-audit-events.ts";
import { apiBillingHandlers, resetMockBilling } from "./api-billing.ts";
import { apiBuildInfoHandlers } from "./api-build-info.ts";
import {
  apiConnectorsHandlers,
  resetMockConnectors,
} from "./api-connectors.ts";
import {
  apiEmailSubscriptionHandlers,
  resetMockEmailSubscription,
} from "./api-email-subscription.ts";
import {
  apiFeatureSwitchesHandlers,
  resetMockFeatureSwitches,
} from "./api-feature-switches.ts";
import { apiFeatureGuidesHandlers } from "./api-feature-guides.ts";
import { apiGetStartedHandlers } from "./api-get-started.ts";
import { apiHostHandlers } from "./api-host.ts";
import {
  apiIntegrationsAgentPhoneHandlers,
  resetMockAgentPhoneIntegration,
} from "./api-integrations-agentphone.ts";
import { apiIntegrationsDiscordHandlers } from "./api-integrations-discord.ts";
import { apiIntegrationsEmailHandlers } from "./api-integrations-email.ts";
import {
  apiIntegrationsGithubHandlers,
  resetMockGithubIntegration,
} from "./api-integrations-github.ts";
import {
  apiIntegrationsSlackConnectHandlers,
  resetMockSlackConnect,
} from "./api-integrations-slack-connect.ts";
import {
  apiIntegrationsSlackOrgHandlers,
  resetMockSlackOrgIntegration,
} from "./api-integrations-slack-org.ts";
import {
  apiIntegrationsTeamsHandlers,
  resetMockTeamsIntegration,
} from "./api-integrations-teams.ts";
import {
  apiIntegrationsTelegramHandlers,
  resetMockTelegramIntegration,
} from "./api-integrations-telegram.ts";
import { apiAcquisitionEventsHandlers } from "./api-acquisition-events.ts";
import { apiModelCatalogHandlers } from "./api-model-catalog.ts";
import { apiBuiltinTemplatesHandlers } from "./api-builtin-templates.ts";
import { apiModelsV2Handlers } from "./api-models.ts";
import {
  apiMorningBriefPreferenceHandlers,
  resetMockMorningBriefPreference,
} from "./api-morning-brief-preference.ts";
import {
  apiOnboardingHandlers,
  resetMockOnboardingStatus,
} from "./api-onboarding.ts";
import {
  apiOrgMembersHandlers,
  resetMockOrgMembers,
} from "./api-org-members.ts";
import { apiOrgHandlers, resetMockOrg, resetMockOrgLogo } from "./api-org.ts";
import { apiPaidToolsHandlers, resetMockPaidTools } from "./api-paid-tools.ts";
import {
  apiPersonalModelProvidersHandlers,
  resetMockPersonalModelProviders,
} from "./api-personal-model-providers.ts";
import { apiPresentationTemplatesHandlers } from "./api-presentation-templates.ts";
import { apiProjectsHandlers } from "./api-projects.ts";
import { apiRealtimeHandlers } from "./api-realtime.ts";
import {
  apiAvailableRunModelsHandlers,
  resetMockAvailableRunModels,
} from "./api-run-models.ts";
import { apiRunsHandlers } from "./api-runs.ts";
import { apiSkillImportHandlers } from "./api-skill-import.ts";
import {
  apiUsageRecordHandlers,
  resetMockUsageRecord,
} from "./api-usage-record.ts";
import { apiUsageHandlers, resetMockUsageMembers } from "./api-usage.ts";
import {
  apiUserModelPreferenceHandlers,
  resetMockUserModelPreference,
} from "./api-user-model-preference.ts";
import {
  apiUserPreferencesHandlers,
  resetMockUserPreferences,
} from "./api-user-preferences.ts";
import {
  apiUserTemplatesHandlers,
  resetMockUserTemplates,
} from "./api-user-templates.ts";
import { apiVoiceIoHandlers } from "./api-voice-io.ts";
import { apiWalletHandlers } from "./api-wallet.ts";
import { apiWebFilesHandlers } from "./api-web-files.ts";
import { apiWorkflowsHandlers, resetMockWorkflows } from "./api-workflows.ts";
import { chatThreadEmojiHandlers } from "./chat-thread-emoji.ts";
import { clerkLocalizationHandlers } from "./clerk-localizations.ts";
import { localeResourceHandlers } from "./locale-resources.ts";
import { resetMockWorkflowAutomations } from "./workflow-automations-store.ts";
import {
  apiProactiveSuggestionsHandlers,
  resetMockProactiveSuggestions,
} from "./api-proactive-suggestions.ts";

export const handlers = [
  ...apiHostHandlers,
  ...apiAcquisitionEventsHandlers,
  ...clerkLocalizationHandlers,
  ...localeResourceHandlers,
  ...chatThreadEmojiHandlers,
  ...apiBuildInfoHandlers,
  ...apiAuditEventsHandlers,
  ...apiConnectorsHandlers,
  ...apiOrgHandlers,
  ...apiOrgMembersHandlers,
  ...apiUsageHandlers,
  ...apiUsageRecordHandlers,
  ...apiModelCatalogHandlers,
  ...apiModelsV2Handlers,
  ...apiBuiltinTemplatesHandlers,
  ...apiAvailableRunModelsHandlers,
  ...apiPersonalModelProvidersHandlers,
  ...apiPresentationTemplatesHandlers,
  ...apiProjectsHandlers,
  ...apiUserTemplatesHandlers,
  ...apiIntegrationsSlackOrgHandlers,
  ...apiIntegrationsTelegramHandlers,
  ...apiIntegrationsTeamsHandlers,
  ...apiIntegrationsDiscordHandlers,
  ...apiIntegrationsEmailHandlers,
  ...apiIntegrationsAgentPhoneHandlers,
  ...apiIntegrationsGithubHandlers,
  ...chatThreadHandlers,
  ...apiWorkflowsHandlers,
  ...apiSkillImportHandlers,
  ...apiRunsHandlers,
  ...apiUserPreferencesHandlers,
  ...apiPaidToolsHandlers,
  ...apiMorningBriefPreferenceHandlers,
  ...apiProactiveSuggestionsHandlers,
  ...apiEmailSubscriptionHandlers,
  ...apiUserModelPreferenceHandlers,
  ...apiOnboardingHandlers,
  ...apiBillingHandlers,
  ...apiIntegrationsSlackConnectHandlers,
  ...apiFeatureSwitchesHandlers,
  ...apiGetStartedHandlers,
  ...apiFeatureGuidesHandlers,
  ...apiRealtimeHandlers,
  http.get("https://static.okou.io/service-status/v1.json", () => {
    return HttpResponse.json({
      checkedAt: now(),
      summary: {
        page: { url: "https://status.okou.ai", status: "UP" },
        activeIncidents: [],
        activeMaintenances: [],
      },
    });
  }),
  ...apiVoiceIoHandlers,
  ...apiWalletHandlers,
  ...apiWebFilesHandlers,
];

export function resetAllMockHandlers(): void {
  resetMockConnectors();
  resetMockSlackOrgIntegration();
  resetMockTelegramIntegration();
  resetMockTeamsIntegration();
  resetMockAgentPhoneIntegration();
  resetMockGithubIntegration();
  resetMockUserPreferences();
  resetMockPaidTools();
  resetMockMorningBriefPreference();
  resetMockProactiveSuggestions();
  resetMockEmailSubscription();
  resetMockUserModelPreference();
  resetMockAvailableRunModels();
  resetMockFeatureSwitches();
  resetMockPersonalModelProviders();
  resetMockUserTemplates();
  resetMockBilling();
  resetMockSlackConnect();
  resetAblySubscriptions();
  resetMockOrg();
  resetMockOrgLogo();
  resetMockOrgMembers();
  resetMockUsageMembers();
  resetMockUsageRecord();
  resetMockWorkflowAutomations();
  resetMockWorkflows();
  resetMockOnboardingStatus();
}
