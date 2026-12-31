import { chatActionsContract } from "../contracts/chat-actions";
import { array } from "zod";
import { builtinTemplatesContract } from "../contracts/builtin-templates";
import { userTemplatesContract } from "../contracts/user-templates";
import { feedContract } from "../contracts/feed";
import { composerDraftContract } from "../contracts/composer-draft";
import { artifactCatalogContract } from "../contracts/artifact-catalog";
import { artifactMentionCandidatesContract } from "../contracts/artifact-mention-candidates";
import { artifactReferencesContract } from "../contracts/artifact-references";
import { connectorSyncContract } from "../contracts/connector-sync";
import { artifactSyncContract } from "../contracts/artifact-sync";
import { bankingWorkspaceContract } from "../contracts/banking";
import {
  billingStatusContract,
  billingUsagePackCreditsContract,
} from "../contracts/billing";
import {
  browserAuthorizationRequestsContract,
  browserContract,
} from "../contracts/browser";
import { browserUserActionsContract } from "../contracts/browser-user-actions";
import { chatEventsContract } from "../contracts/chat-event-send";
import { chatConnectorAccessContract } from "../contracts/chat-connector-access";
import { chatInputStatusContract } from "../contracts/chat-input-status";
import { chatRemoteAccessContract } from "../contracts/chat-remote-access";
import { chatThreadActivitySummaryContract } from "../contracts/chat-thread-activity-summary";
import { chatThreadFollowupContract } from "../contracts/chat-thread-followup";
import {
  chatThreadArchiveContract,
  chatThreadArtifactFileSchema,
  chatThreadArtifactRunSchema,
  chatSearchContract,
  chatThreadArtifactsContract,
  chatThreadByIdContract,
  chatThreadComputerUseHostContract,
  chatThreadConnectorSelectionContract,
  chatThreadDraftContract,
  chatThreadEventsContract,
  chatThreadMarkAllReadContract,
  chatThreadMarkReadContract,
  chatThreadMarkUnreadContract,
  chatThreadMetadataContract,
  chatThreadModelSelectionContract,
  chatThreadMuteContract,
  chatThreadPinContract,
  chatThreadPinOrderContract,
  chatThreadRenameContract,
  chatThreadUnpinContract,
  chatThreadUsageContract,
  chatThreadsContract,
} from "../contracts/chat-threads";
import { claudeCodeDeviceAuthContract } from "../contracts/claude-code-device-auth";
import { codexDeviceAuthContract } from "../contracts/codex-device-auth";
import { connectedConnectorsContract } from "../contracts/connected-connectors";
import {
  computerUseAuthorizationRequestsContract,
  computerUseHostsContract,
} from "../contracts/computer-use";
import { connectorAccountsContract } from "../contracts/connector-accounts";
import { connectorPermissionsContract } from "../contracts/connector-permissions";
import { connectorCatalogContract } from "../contracts/connector-catalog";
import { builtinConnectorsSlugCallbackContract } from "../contracts/connectors-slug-callback";
import { connectorOAuthCompletionContract } from "../contracts/connector-oauth-completion";
import {
  builtinConnectorAutomaticContract,
  builtinConnectorExternalCodeSessionContract,
  builtinConnectorManualGrantContract,
  builtinConnectorNoAuthGrantContract,
  builtinConnectorOauthDeviceAuthSessionContract,
  builtinConnectorOauthStartContract,
  builtinConnectorOpenIdStartContract,
} from "../contracts/connectors";
import {
  customConnectorByIdContract,
  customConnectorOAuth2Contract,
  customConnectorValuesContract,
  customConnectorsContract,
} from "../contracts/custom-connectors";
import { desktopShellAuthorizationContract } from "../contracts/desktop-shell-authorization";
import { mailContract } from "../contracts/mail";
import { mcpConnectorsContract } from "../contracts/mcp-connectors";
import { mcpElicitationConsumedSchema } from "../contracts/mcp-elicitation-schemas";
import { sharedThreadVisibilityContract } from "../contracts/shared-thread-visibility";
import { sshAuthorizationContract } from "../contracts/ssh-authorization";
import { featureSwitchesContract } from "../contracts/feature-switches";
import { hostContract } from "../contracts/host";
import { iosNotificationsContract } from "../contracts/ios-notifications";
import { instructionsContract } from "../contracts/instructions";
import { iosLiveActivitiesContract } from "../contracts/ios-live-activities";
import { iosPushRegistrationsContract } from "../contracts/ios-push-registrations";
import { modelCatalogContract } from "../contracts/model-catalog";
import { modelsV2Contract } from "../contracts/models";
import { nodeTunnelContract } from "../contracts/node-tunnel";
import { orgContract } from "../contracts/org-routes";
import {
  personalModelProviderAccountsByIdContract,
  personalSubscriptionsContract,
} from "../contracts/personal-model-providers";
import { platformRealtimeTokenContract } from "../contracts/realtime";
import { projectsContract } from "../contracts/projects";
import { remoteDeviceSyncContract } from "../contracts/remote-device-sync";
import { remoteDevicesContract } from "../contracts/remote-devices";
import { remotesContract } from "../contracts/remotes";
import { runModelsMainContract } from "../contracts/run-models";
import { runConnectorAccountsContract } from "../contracts/run-connector-accounts";
import { thirdPartySubscriptionsMainContract } from "../contracts/third-party-subscriptions";
import { uploadsContract } from "../contracts/uploads";
import { userModelPreferenceContract } from "../contracts/user-model-preference";
import { vncAuthorizationContract } from "../contracts/vnc-authorization";
import { vncConnectionsContract } from "../contracts/vnc-connections";
import { walletUserContract } from "../contracts/wallet";
import { webFilesContract } from "../contracts/web-files";
import { voiceIoQuotaContract } from "../contracts/voice-io-quota";
import { voiceIoTranscribeContract } from "../contracts/voice-io-transcribe";
import { voiceIoPolishSegmentsContract } from "../contracts/voice-io-polish";
import {
  workflowAutomationsContract,
  workflowsCollectionContract,
  workflowsDetailContract,
} from "../contracts/workflows";
import { iosUpgradeRequiredSchema } from "../contracts/ios-client-compatibility";
import type { RuntimeApiRouteBinding, RuntimeApiRouteLike } from "./routes";

const chatThreadArtifactsList = chatThreadArtifactsContract.list;
// The native route returns the file inventory without Drive enrichment.
const iosChatThreadArtifactFileSchema = chatThreadArtifactFileSchema.omit({
  googleDriveConnectionId: true,
  googleDriveSync: true,
});
const iosChatThreadArtifactsResponseSchema =
  chatThreadArtifactsList.responses[200].extend({
    runs: array(
      chatThreadArtifactRunSchema.extend({
        files: array(iosChatThreadArtifactFileSchema),
      }),
    ),
  });

/** iOS API consumption inventory, including dynamic chat actions and connector auth.
 * Add route references when adding calls in ios/Packages/ChatData or the App.
 * Wire DTO generation is independent; this gate protects installed Codable readers.
 */
export const iosClientContracts: readonly {
  readonly id: string;
  readonly route: RuntimeApiRouteLike & {
    readonly responses: Readonly<Record<number, unknown>>;
  };
}[] = [
  {
    id: "ios.builtinTemplatesContract.get",
    route: builtinTemplatesContract.get,
  },
  { id: "ios.userTemplatesContract.list", route: userTemplatesContract.list },
  { id: "ios.instructionsContract.get", route: instructionsContract.get },
  { id: "ios.instructionsContract.update", route: instructionsContract.update },
  { id: "ios.composerDraftContract.sync", route: composerDraftContract.sync },
  { id: "ios.composerDraftContract.get", route: composerDraftContract.get },
  { id: "ios.composerDraftContract.patch", route: composerDraftContract.patch },
  // Installed iOS builds still decode the empty catalog and mention lists.
  // Keep both contracts until the supported floors require directory readers.
  {
    id: "ios.artifactCatalogContract.list",
    route: artifactCatalogContract.list,
  },
  {
    id: "ios.artifactMentionCandidatesContract.search",
    route: artifactMentionCandidatesContract.search,
  },
  {
    id: "ios.artifactReferencesContract.byUrl",
    route: artifactReferencesContract.byUrl,
  },
  {
    id: "ios.artifactReferencesContract.resolve",
    route: artifactReferencesContract.resolve,
  },
  { id: "ios.connectorSyncContract.read", route: connectorSyncContract.read },
  { id: "ios.artifactSyncContract.read", route: artifactSyncContract.read },
  { id: "ios.feedContract.reflection", route: feedContract.reflection },
  { id: "ios.feedContract.summary", route: feedContract.summary },
  { id: "ios.feedContract.list", route: feedContract.list },
  { id: "ios.feedContract.markRead", route: feedContract.markRead },
  { id: "ios.feedContract.consume", route: feedContract.consume },
  { id: "ios.feedContract.feedback", route: feedContract.feedback },
  { id: "ios.feedContract.dismiss", route: feedContract.dismiss },
  {
    id: "ios.workflowAutomationsContract.get",
    route: workflowAutomationsContract.get,
  },
  {
    id: "ios.workflowAutomationsContract.enable",
    route: workflowAutomationsContract.enable,
  },
  { id: "ios.billingStatusContract.get", route: billingStatusContract.get },
  {
    id: "ios.billingUsagePackCreditsContract.get",
    route: billingUsagePackCreditsContract.get,
  },
  {
    id: "ios.browserAuthorizationRequestsContract.get",
    route: browserAuthorizationRequestsContract.get,
  },
  {
    id: "ios.browserAuthorizationRequestsContract.apply",
    route: browserAuthorizationRequestsContract.apply,
  },
  {
    id: "ios.computerUseHostsContract.get",
    route: computerUseHostsContract.get,
  },
  {
    id: "ios.computerUseAuthorizationRequestsContract.get",
    route: computerUseAuthorizationRequestsContract.get,
  },
  {
    id: "ios.computerUseAuthorizationRequestsContract.apply",
    route: computerUseAuthorizationRequestsContract.apply,
  },
  {
    id: "ios.chatConnectorAccessContract.accountDefaults",
    route: chatConnectorAccessContract.accountDefaults,
  },
  {
    id: "ios.chatConnectorAccessContract.accountPolicies",
    route: chatConnectorAccessContract.accountPolicies,
  },
  {
    id: "ios.chatConnectorAccessContract.updateAccountPolicy",
    route: chatConnectorAccessContract.updateAccountPolicy,
  },
  {
    id: "ios.chatConnectorAccessContract.memberOverview",
    route: chatConnectorAccessContract.memberOverview,
  },
  {
    id: "ios.chatConnectorAccessContract.approveAccount",
    route: chatConnectorAccessContract.approveAccount,
  },
  { id: "ios.chatInputStatusContract.get", route: chatInputStatusContract.get },
  {
    id: "ios.chatConnectorAccessContract.overview",
    route: chatConnectorAccessContract.overview,
  },
  {
    id: "ios.chatConnectorAccessContract.overviewTarget",
    route: chatConnectorAccessContract.overviewTarget,
  },
  {
    id: "ios.chatConnectorAccessContract.updateAccountDefault",
    route: chatConnectorAccessContract.updateAccountDefault,
  },
  {
    id: "ios.chatConnectorAccessContract.getThread",
    route: chatConnectorAccessContract.getThread,
  },
  {
    id: "ios.chatConnectorAccessContract.setThreadOverride",
    route: chatConnectorAccessContract.setThreadOverride,
  },
  {
    id: "ios.chatConnectorAccessContract.setThreadCurrent",
    route: chatConnectorAccessContract.setThreadCurrent,
  },
  { id: "ios.chatEventsContract.send", route: chatEventsContract.send },
  {
    id: "ios.chatRemoteAccessContract.clearThreadOverride",
    route: chatRemoteAccessContract.clearThreadOverride,
  },
  {
    id: "ios.chatRemoteAccessContract.listThreadAccess",
    route: chatRemoteAccessContract.listThreadAccess,
  },
  {
    id: "ios.chatRemoteAccessContract.setThreadOverride",
    route: chatRemoteAccessContract.setThreadOverride,
  },
  {
    id: "ios.chatThreadActivitySummaryContract.summarize",
    route: chatThreadActivitySummaryContract.summarize,
  },
  {
    id: "ios.chatThreadFollowupContract.suggest",
    route: chatThreadFollowupContract.suggest,
  },
  {
    id: "ios.chatThreadArchiveContract.archive",
    route: chatThreadArchiveContract.archive,
  },
  {
    id: "ios.chatThreadArchiveContract.unarchive",
    route: chatThreadArchiveContract.unarchive,
  },
  {
    id: "ios.chatThreadArtifactsContract.list",
    route: {
      ...chatThreadArtifactsList,
      responses: {
        ...chatThreadArtifactsList.responses,
        200: iosChatThreadArtifactsResponseSchema,
      },
    },
  },
  { id: "ios.chatThreadByIdContract.get", route: chatThreadByIdContract.get },
  {
    id: "ios.chatThreadByIdContract.patch",
    route: chatThreadByIdContract.patch,
  },
  {
    id: "ios.chatThreadByIdContract.delete",
    route: chatThreadByIdContract.delete,
  },
  {
    id: "ios.chatThreadComputerUseHostContract.update",
    route: chatThreadComputerUseHostContract.update,
  },
  {
    id: "ios.chatThreadConnectorSelectionContract.get",
    route: chatThreadConnectorSelectionContract.get,
  },
  {
    id: "ios.chatThreadConnectorSelectionContract.update",
    route: chatThreadConnectorSelectionContract.update,
  },
  {
    id: "ios.chatThreadConnectorSelectionContract.clear",
    route: chatThreadConnectorSelectionContract.clear,
  },
  { id: "ios.chatThreadDraftContract.get", route: chatThreadDraftContract.get },
  {
    id: "ios.chatThreadDraftContract.readComposer",
    route: chatThreadDraftContract.readComposer,
  },
  {
    id: "ios.chatThreadDraftContract.syncComposer",
    route: chatThreadDraftContract.syncComposer,
  },
  {
    id: "ios.chatThreadDraftContract.saveComposer",
    route: chatThreadDraftContract.saveComposer,
  },
  {
    id: "ios.chatThreadEventsContract.catchUp",
    route: chatThreadEventsContract.catchUp,
  },
  {
    id: "ios.chatThreadEventsContract.rows",
    route: chatThreadEventsContract.rows,
  },
  {
    id: "ios.chatThreadEventsContract.snapshot",
    route: chatThreadEventsContract.snapshot,
  },
  {
    id: "ios.chatThreadMarkAllReadContract.markAllRead",
    route: chatThreadMarkAllReadContract.markAllRead,
  },
  {
    id: "ios.chatThreadMarkReadContract.markRead",
    route: chatThreadMarkReadContract.markRead,
  },
  {
    id: "ios.chatThreadMarkUnreadContract.markUnread",
    route: chatThreadMarkUnreadContract.markUnread,
  },
  {
    id: "ios.chatThreadMetadataContract.get",
    route: chatThreadMetadataContract.get,
  },
  {
    id: "ios.chatThreadModelSelectionContract.update",
    route: chatThreadModelSelectionContract.update,
  },
  { id: "ios.chatThreadMuteContract.mute", route: chatThreadMuteContract.mute },
  {
    id: "ios.chatThreadMuteContract.unmute",
    route: chatThreadMuteContract.unmute,
  },
  { id: "ios.chatThreadPinContract.pin", route: chatThreadPinContract.pin },
  {
    id: "ios.chatThreadPinOrderContract.reorder",
    route: chatThreadPinOrderContract.reorder,
  },
  {
    id: "ios.chatThreadRenameContract.rename",
    route: chatThreadRenameContract.rename,
  },
  {
    id: "ios.chatThreadUnpinContract.unpin",
    route: chatThreadUnpinContract.unpin,
  },
  {
    id: "ios.chatThreadUsageContract.read",
    route: chatThreadUsageContract.read,
  },
  { id: "ios.chatThreadsContract.create", route: chatThreadsContract.create },
  { id: "ios.chatThreadsContract.drafts", route: chatThreadsContract.drafts },
  { id: "ios.chatThreadsContract.events", route: chatThreadsContract.events },
  {
    id: "ios.chatThreadsContract.indicators",
    route: chatThreadsContract.indicators,
  },
  {
    id: "ios.chatThreadsContract.snapshot",
    route: chatThreadsContract.snapshot,
  },
  {
    id: "ios.claudeCodeDeviceAuthContract.cancel",
    route: claudeCodeDeviceAuthContract.cancel,
  },
  {
    id: "ios.claudeCodeDeviceAuthContract.complete",
    route: claudeCodeDeviceAuthContract.complete,
  },
  {
    id: "ios.claudeCodeDeviceAuthContract.start",
    route: claudeCodeDeviceAuthContract.start,
  },
  {
    id: "ios.codexDeviceAuthContract.cancel",
    route: codexDeviceAuthContract.cancel,
  },
  {
    id: "ios.codexDeviceAuthContract.complete",
    route: codexDeviceAuthContract.complete,
  },
  {
    id: "ios.codexDeviceAuthContract.start",
    route: codexDeviceAuthContract.start,
  },
  {
    id: "ios.connectedConnectorsContract.list",
    route: connectedConnectorsContract.list,
  },
  {
    id: "ios.connectorAccountsContract.connection",
    route: connectorAccountsContract.connection,
  },
  {
    id: "ios.connectorAccountsContract.connections",
    route: connectorAccountsContract.connections,
  },
  {
    id: "ios.connectorAccountsContract.scopeDiff",
    route: connectorAccountsContract.scopeDiff,
  },
  {
    id: "ios.connectorAccountsContract.inspect",
    route: connectorAccountsContract.inspect,
  },
  {
    id: "ios.connectorAccountsContract.rename",
    route: connectorAccountsContract.rename,
  },
  {
    id: "ios.connectorAccountsContract.deletionImpact",
    route: connectorAccountsContract.deletionImpact,
  },
  {
    id: "ios.connectorAccountsContract.delete",
    route: connectorAccountsContract.delete,
  },
  {
    id: "ios.connectorAccountsContract.oauthCompletion",
    route: connectorAccountsContract.oauthCompletion,
  },
  {
    id: "ios.connectorAccountsContract.setDefault",
    route: connectorAccountsContract.setDefault,
  },
  {
    id: "ios.connectorPermissionsContract.get",
    route: connectorPermissionsContract.get,
  },
  {
    id: "ios.connectorPermissionsContract.apply",
    route: connectorPermissionsContract.apply,
  },
  {
    id: "ios.mcpConnectorsContract.toolForm",
    route: mcpConnectorsContract.toolForm,
  },
  {
    id: "ios.mcpConnectorsContract.answerToolForm",
    route: {
      ...mcpConnectorsContract.answerToolForm,
      // Native fields submit only validated scalars and string lists.
      body: mcpConnectorsContract.answerToolForm.body.extend({
        answer: mcpElicitationConsumedSchema.shape.answer,
      }),
    },
  },
  {
    id: "ios.connectorCatalogContract.discovery",
    route: connectorCatalogContract.discovery,
  },
  {
    id: "ios.connectorCatalogContract.get",
    route: connectorCatalogContract.get,
  },
  {
    id: "ios.connectorCatalogContract.permissions",
    route: connectorCatalogContract.permissions,
  },
  {
    id: "ios.builtinConnectorAutomaticContract.start",
    route: builtinConnectorAutomaticContract.start,
  },
  {
    id: "ios.builtinConnectorExternalCodeSessionContract.complete",
    route: builtinConnectorExternalCodeSessionContract.complete,
  },
  {
    id: "ios.builtinConnectorExternalCodeSessionContract.create",
    route: builtinConnectorExternalCodeSessionContract.create,
  },
  {
    id: "ios.builtinConnectorManualGrantContract.connect",
    route: builtinConnectorManualGrantContract.connect,
  },
  {
    id: "ios.builtinConnectorNoAuthGrantContract.connect",
    route: builtinConnectorNoAuthGrantContract.connect,
  },
  {
    id: "ios.builtinConnectorOauthDeviceAuthSessionContract.create",
    route: builtinConnectorOauthDeviceAuthSessionContract.create,
  },
  {
    id: "ios.builtinConnectorOauthDeviceAuthSessionContract.poll",
    route: builtinConnectorOauthDeviceAuthSessionContract.poll,
  },
  {
    id: "ios.builtinConnectorOauthStartContract.start",
    route: builtinConnectorOauthStartContract.start,
  },
  // iOS 0.105.0 (325) still calls this route for provider app results (#60266).
  {
    id: "ios.builtinConnectorsSlugCallbackContract.callback",
    route: builtinConnectorsSlugCallbackContract.callback,
  },
  {
    id: "ios.connectorOAuthCompletionContract.complete",
    route: connectorOAuthCompletionContract.complete,
  },
  {
    id: "ios.builtinConnectorOpenIdStartContract.start",
    route: builtinConnectorOpenIdStartContract.start,
  },
  {
    id: "ios.customConnectorByIdContract.get",
    route: customConnectorByIdContract.get,
  },
  {
    id: "ios.customConnectorOAuth2Contract.start",
    route: customConnectorOAuth2Contract.start,
  },
  {
    id: "ios.customConnectorValuesContract.set",
    route: customConnectorValuesContract.set,
  },
  {
    id: "ios.customConnectorsContract.list",
    route: customConnectorsContract.list,
  },
  { id: "ios.featureSwitchesContract.get", route: featureSwitchesContract.get },
  {
    id: "ios.featureSwitchesContract.enabled",
    route: featureSwitchesContract.enabled,
  },
  { id: "ios.hostContract.sitePreview", route: hostContract.sitePreview },
  {
    id: "ios.iosNotificationsContract.prefetch",
    route: iosNotificationsContract.prefetch,
  },
  {
    id: "ios.iosNotificationsContract.reconcile",
    route: iosNotificationsContract.reconcile,
  },
  // Retain the retired routes in the compatibility inventory until the
  // supported iOS floor excludes builds calling /api/ios-live-activities.
  {
    id: "ios.iosLiveActivitiesContract.register",
    route: iosLiveActivitiesContract.register,
  },
  {
    id: "ios.iosLiveActivitiesContract.end",
    route: iosLiveActivitiesContract.end,
  },
  {
    id: "ios.iosPushRegistrationsContract.register",
    route: iosPushRegistrationsContract.register,
  },
  {
    id: "ios.iosPushRegistrationsContract.unregister",
    route: iosPushRegistrationsContract.unregister,
  },
  {
    id: "ios.chatSearchContract.search",
    route: chatSearchContract.search,
  },
  { id: "ios.modelCatalogContract.get", route: modelCatalogContract.get },
  { id: "ios.modelsV2Contract.list", route: modelsV2Contract.list },
  {
    id: "ios.nodeTunnelContract.authorizeStream",
    route: nodeTunnelContract.authorizeStream,
  },
  {
    id: "ios.nodeTunnelContract.connectV3",
    route: nodeTunnelContract.connectV3,
  },
  {
    id: "ios.nodeTunnelContract.pairStream",
    route: nodeTunnelContract.pairStream,
  },
  { id: "ios.orgContract.get", route: orgContract.get },
  { id: "ios.orgContract.reverification", route: orgContract.reverification },
  {
    id: "ios.personalModelProviderAccountsByIdContract.activate",
    route: personalModelProviderAccountsByIdContract.activate,
  },
  {
    id: "ios.personalModelProviderAccountsByIdContract.delete",
    route: personalModelProviderAccountsByIdContract.delete,
  },
  {
    id: "ios.personalModelProviderAccountsByIdContract.resetSubscriptionUsage",
    route: personalModelProviderAccountsByIdContract.resetSubscriptionUsage,
  },
  // Retain the legacy route in the compatibility inventory until the supported
  // iOS floor excludes builds calling POST /api/realtime/token.
  {
    id: "ios.platformRealtimeTokenContract.create",
    route: platformRealtimeTokenContract.create,
  },
  {
    id: "ios.platformRealtimeTokenContract.get",
    route: platformRealtimeTokenContract.get,
  },
  { id: "ios.projectsContract.list", route: projectsContract.list },
  { id: "ios.projectsContract.skills", route: projectsContract.skills },
  { id: "ios.projectsContract.snapshot", route: projectsContract.snapshot },
  { id: "ios.projectsContract.events", route: projectsContract.events },
  { id: "ios.projectsContract.create", route: projectsContract.create },
  { id: "ios.projectsContract.update", route: projectsContract.update },
  { id: "ios.projectsContract.delete", route: projectsContract.delete },
  { id: "ios.projectsContract.membership", route: projectsContract.membership },
  {
    id: "ios.chatActionsContract.get",
    route: chatActionsContract.get,
  },
  {
    id: "ios.chatActionsContract.decide",
    route: chatActionsContract.decide,
  },
  {
    id: "ios.remoteDeviceSyncContract.read",
    route: remoteDeviceSyncContract.read,
  },
  {
    id: "ios.remoteDevicesContract.directory",
    route: remoteDevicesContract.list,
  },
  {
    id: "ios.remoteDevicesContract.rename",
    route: remoteDevicesContract.rename,
  },
  {
    id: "ios.remoteDevicesContract.delete",
    route: remoteDevicesContract.delete,
  },
  {
    id: "ios.remoteDevicesContract.approveBatch",
    route: remoteDevicesContract.approveBatch,
  },
  {
    id: "ios.remoteDevicesContract.setServiceAccess",
    route: remoteDevicesContract.setServiceAccess,
  },
  {
    id: "ios.remoteDevicesContract.setAccess",
    route: remoteDevicesContract.setAccess,
  },
  {
    id: "ios.remoteDevicesContract.approveConnection",
    route: remoteDevicesContract.approveConnection,
  },
  { id: "ios.remotesContract.overview", route: remotesContract.overview },
  { id: "ios.runModelsMainContract.list", route: runModelsMainContract.list },
  {
    id: "ios.runConnectorAccountsContract.approve",
    route: runConnectorAccountsContract.approve,
  },
  {
    id: "ios.runConnectorAccountsContract.approveMember",
    route: runConnectorAccountsContract.approveMember,
  },
  {
    id: "ios.thirdPartySubscriptionsMainContract.list",
    route: thirdPartySubscriptionsMainContract.list,
  },
  {
    id: "ios.uploadsContract.abortMultipart",
    route: uploadsContract.abortMultipart,
  },
  { id: "ios.uploadsContract.complete", route: uploadsContract.complete },
  {
    id: "ios.uploadsContract.completeMultipart",
    route: uploadsContract.completeMultipart,
  },
  { id: "ios.uploadsContract.prepare", route: uploadsContract.prepare },
  {
    id: "ios.uploadsContract.preparePrivate",
    route: uploadsContract.preparePrivate,
  },
  { id: "ios.uploadsContract.voice", route: uploadsContract.voice },
  {
    id: "ios.userModelPreferenceContract.get",
    route: userModelPreferenceContract.get,
  },
  {
    id: "ios.userModelPreferenceContract.update",
    route: userModelPreferenceContract.update,
  },
  { id: "ios.vncConnectionsContract.list", route: vncConnectionsContract.list },
  {
    id: "ios.webFilesContract.gmailAttachmentAccess",
    route: webFilesContract.gmailAttachmentAccess,
  },
  {
    id: "ios.webFilesContract.continueWithGmailAttachments",
    route: webFilesContract.continueWithGmailAttachments,
  },
  { id: "ios.webFilesContract.fileUrl", route: webFilesContract.fileUrl },
  { id: "ios.voiceIoQuotaContract.get", route: voiceIoQuotaContract.get },
  {
    id: "ios.voiceIoTranscribeContract.segment",
    route: voiceIoTranscribeContract.segment,
  },
  {
    id: "ios.voiceIoPolishSegmentsContract.post",
    route: voiceIoPolishSegmentsContract.post,
  },
  {
    id: "ios.workflowsCollectionContract.list",
    route: workflowsCollectionContract.list,
  },
  {
    id: "ios.workflowsCollectionContract.composer",
    route: workflowsCollectionContract.composer,
  },
  {
    id: "ios.workflowsCollectionContract.recent",
    route: workflowsCollectionContract.recent,
  },
  {
    id: "ios.workflowsCollectionContract.recordRecentUse",
    route: workflowsCollectionContract.recordRecentUse,
  },
  {
    id: "ios.workflowsCollectionContract.importRecent",
    route: workflowsCollectionContract.importRecent,
  },
  { id: "ios.workflowsDetailContract.get", route: workflowsDetailContract.get },
  {
    id: "ios.sshAuthorizationContract.get",
    route: sshAuthorizationContract.get,
  },
  {
    id: "ios.sshAuthorizationContract.approve",
    route: sshAuthorizationContract.approve,
  },
  {
    id: "ios.sshAuthorizationContract.revoke",
    route: sshAuthorizationContract.revoke,
  },
  {
    id: "ios.desktopShellAuthorizationContract.get",
    route: desktopShellAuthorizationContract.get,
  },
  {
    id: "ios.desktopShellAuthorizationContract.approve",
    route: desktopShellAuthorizationContract.approve,
  },
  {
    id: "ios.desktopShellAuthorizationContract.deny",
    route: desktopShellAuthorizationContract.deny,
  },
  {
    id: "ios.desktopShellAuthorizationContract.revoke",
    route: desktopShellAuthorizationContract.revoke,
  },
  { id: "ios.mailContract.getBatch", route: mailContract.getBatch },
  { id: "ios.mailContract.reviewBatch", route: mailContract.reviewBatch },
  { id: "ios.mailContract.getDraft", route: mailContract.getDraft },
  { id: "ios.mailContract.sendDraft", route: mailContract.sendDraft },
  {
    id: "ios.mailContract.sendReviewedDraft",
    route: mailContract.sendReviewedDraft,
  },
  {
    id: "ios.mailContract.trashReviewedDraft",
    route: mailContract.trashReviewedDraft,
  },
  {
    id: "ios.mailContract.readReviewedDraft",
    route: mailContract.readReviewedDraft,
  },
  { id: "ios.mailContract.sendDrafts", route: mailContract.sendDrafts },
  { id: "ios.mailContract.deleteDraft", route: mailContract.deleteDraft },
  {
    id: "ios.sharedThreadVisibilityContract.get",
    route: sharedThreadVisibilityContract.get,
  },
  {
    id: "ios.sharedThreadVisibilityContract.update",
    route: sharedThreadVisibilityContract.update,
  },
  {
    id: "ios.sharedThreadVisibilityContract.create",
    route: sharedThreadVisibilityContract.create,
  },
  {
    id: "ios.bankingWorkspaceContract.accessRequestStatus",
    route: bankingWorkspaceContract.accessRequestStatus,
  },
  {
    id: "ios.bankingWorkspaceContract.createConnectSession",
    route: bankingWorkspaceContract.createConnectSession,
  },
  {
    id: "ios.bankingWorkspaceContract.saveGrant",
    route: bankingWorkspaceContract.saveGrant,
  },
  {
    id: "ios.bankingWorkspaceContract.revokeGrant",
    route: bankingWorkspaceContract.revokeGrant,
  },
  { id: "ios.browserContract.get", route: browserContract.get },
  { id: "ios.browserContract.open", route: browserContract.open },
  {
    id: "ios.browserContract.leaseByThread",
    route: browserContract.leaseByThread,
  },
  {
    id: "ios.browserUserActionsContract.get",
    route: browserUserActionsContract.get,
  },
  {
    id: "ios.browserUserActionsContract.preflight",
    route: browserUserActionsContract.preflight,
  },
  {
    id: "ios.browserUserActionsContract.apply",
    route: browserUserActionsContract.apply,
  },
  {
    id: "ios.browserUserActionsContract.cancel",
    route: browserUserActionsContract.cancel,
  },
  {
    id: "ios.personalSubscriptionsContract.get",
    route: personalSubscriptionsContract.get,
  },
  {
    id: "ios.vncAuthorizationContract.get",
    route: vncAuthorizationContract.get,
  },
  {
    id: "ios.vncAuthorizationContract.approve",
    route: vncAuthorizationContract.approve,
  },
  {
    id: "ios.vncAuthorizationContract.revoke",
    route: vncAuthorizationContract.revoke,
  },
  {
    id: "ios.walletUserContract.connectStatus",
    route: walletUserContract.connectStatus,
  },
  {
    id: "ios.walletUserContract.spendStatus",
    route: walletUserContract.spendStatus,
  },
];

export const iosRouteBindings: readonly RuntimeApiRouteBinding[] =
  iosClientContracts.map(({ id, route }) => {
    return {
      id,
      owner: "ios",
      // The global compatibility middleware can answer 426 before route matching.
      route: {
        ...route,
        responses: { ...route.responses, 426: iosUpgradeRequiredSchema },
      },
    };
  });
