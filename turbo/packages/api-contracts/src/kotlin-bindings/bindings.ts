import { chatActionsContract } from "../contracts/chat-actions";
import {
  array,
  boolean,
  discriminatedUnion,
  enum as zEnum,
  literal,
  object,
  record,
  string,
  union,
  url,
  uuid,
  type ZodType,
} from "zod";
import type {
  NoBodyMarker,
  TypeMarker,
  ResponseWithBody,
} from "../contracts/trpc-contract";
import { orgContract } from "../contracts/org-routes";
import { orgMembersContract } from "../contracts/org-member-routes";
import { runsQueueContract } from "../contracts/run-routes";
import {
  computerUseHostsContract,
  computerUseSessionHostsContract,
  deviceNodeContract,
} from "../contracts/computer-use";
import { userPreferencesContract } from "../contracts/user-preferences";
import { emailSubscriptionContract } from "../contracts/email-subscription";
import { apiErrorSchema } from "../contracts/api-error";
import { androidUpgradeRequiredSchema } from "../contracts/android-client-compatibility";
import { androidUpdatesContract } from "../contracts/android-updates";
import { androidPushRegistrationsContract } from "../contracts/android-push-registrations";
import { androidNotificationsContract } from "../contracts/android-notifications";
import { voiceIoQuotaContract } from "../contracts/voice-io-quota";
import { voiceIoTranscribeContract } from "../contracts/voice-io-transcribe";
import { voiceIoPolishSegmentsContract } from "../contracts/voice-io-polish";
import { uploadsContract } from "../contracts/uploads";
import { webFilesContract } from "../contracts/web-files";
import {
  chatThreadsContract,
  chatSearchContract,
  chatThreadSnapshotArchiveSchema,
  chatThreadEventsContract,
  chatThreadUsageContract,
  chatEventUsagePayloadSchema,
  chatThreadByIdContract,
  chatThreadMetadataContract,
  chatThreadMarkAllReadContract,
  chatThreadMarkReadContract,
  chatThreadMarkUnreadContract,
  chatThreadMuteContract,
  chatThreadArchiveContract,
  chatThreadRenameContract,
  chatThreadModelSelectionContract,
  chatThreadPinContract,
  chatThreadUnpinContract,
  chatThreadPinOrderContract,
  chatThreadDraftContract,
} from "../contracts/chat-threads";
import { composerDraftContract } from "../contracts/composer-draft";
import { builtinTemplatesContract } from "../contracts/builtin-templates";
import { userTemplatesContract } from "../contracts/user-templates";
import { chatEventRowSchema } from "../contracts/chat-event-rows";
import { projectsContract } from "../contracts/projects";
import { projectSnapshotArchiveSchema } from "../validators/projects";
import { instructionsContract } from "../contracts/instructions";
import {
  chatEventsContract,
  chatNormalSendBodyShape,
} from "../contracts/chat-event-send";
import { chatThreadActivitySummaryContract } from "../contracts/chat-thread-activity-summary";
import { chatThreadFollowupContract } from "../contracts/chat-thread-followup";
import { chatResponseFeedbackContract } from "../contracts/chat-response-feedback";
import { chatInputStatusContract } from "../contracts/chat-input-status";
import { remoteDevicesContract } from "../contracts/remote-devices";
import { nodeTunnelContract } from "../contracts/node-tunnel";
import { onboardingStatusContract } from "../contracts/onboarding";
import { platformRealtimeTokenContract } from "../contracts/realtime";
import { sessionOutputDeltaSchema } from "../validators/realtime";
import {
  modelsV2Contract,
  v2ModelPreferenceSchema,
  v2ModelsResponseSchema,
} from "../contracts/models";
import {
  imageModelPreferenceSchema,
  userModelPreferenceContract,
} from "../contracts/user-model-preference";
import { paidToolsContract } from "../contracts/paid-tools";
import { featureSwitchesContract } from "../contracts/feature-switches";
import { feedContract } from "../contracts/feed";
import { morningBriefPreferenceContract } from "../contracts/morning-brief-preference";
import { proactiveSuggestionsContract } from "../contracts/proactive-suggestions";
import { thirdPartySubscriptionsMainContract } from "../contracts/third-party-subscriptions";
import {
  billingStatusContract,
  billingUsagePackCreditsContract,
} from "../contracts/billing";
import { usageSubscriptionTokensContract } from "../contracts/usage-subscription-tokens";
import { usageRecordContract } from "../contracts/usage-record";
import { usageMembersContract } from "../contracts/usage";
import { remoteDeviceSyncContract } from "../contracts/remote-device-sync";
import { artifactSyncContract } from "../contracts/artifact-sync";
import { artifactAccessContract } from "../contracts/artifact-access";
import { sharedThreadVisibilityContract } from "../contracts/shared-thread-visibility";
import {
  artifactCatalogContract,
  artifactDetailSchema,
  artifactSummarySchema,
} from "../contracts/artifact-catalog";
import { artifactFavoritesContract } from "../contracts/artifact-favorites";
import { artifactMentionCandidatesContract } from "../contracts/artifact-mention-candidates";
import { chatRelationsContract } from "../contracts/chat-relations";
import { artifactDownloadsContract } from "../contracts/artifact-downloads";
import { artifactReferencesContract } from "../contracts/artifact-references";
import { hostContract } from "../contracts/host";
import { codexDeviceAuthContract } from "../contracts/codex-device-auth";
import { claudeCodeDeviceAuthContract } from "../contracts/claude-code-device-auth";
import { antigravityDeviceAuthContract } from "../contracts/antigravity-device-auth";
import {
  personalModelProviderAccountsByIdContract,
  personalSubscriptionsContract,
} from "../contracts/personal-model-providers";
import { connectedConnectorsContract } from "../contracts/connected-connectors";
import {
  chatThreadWorkflowScheduleAutomationSchema,
  eventAutomationSummarySchema,
  gmailNewMessageEventConfigSchema,
  workflowAutomationsContract,
  workflowAutomationSummarySchema,
  workflowScheduleAutomationSummarySchema,
  workflowSummarySchema,
  workflowsCollectionContract,
  workflowsDetailContract,
  workflowVisibilityContract,
} from "../contracts/workflows";
import { skillImportSessionsContract } from "../contracts/skill-import";
import { connectorCatalogContract } from "../contracts/connector-catalog";
import {
  connectorOAuthBindingRequestSchema,
  connectorOAuthCompletionContract,
} from "../contracts/connector-oauth-completion";
import { connectorAccountsContract } from "../contracts/connector-accounts";
import { chatConnectorAccessContract } from "../contracts/chat-connector-access";
import { connectorPermissionsContract } from "../contracts/connector-permissions";
import {
  browserAuthorizationRequestsContract,
  browserContract,
  browserSessionSchema,
} from "../contracts/browser";
import { browserUserActionsContract } from "../contracts/browser-user-actions";
import { walletUserContract } from "../contracts/wallet";
import { bankingWorkspaceContract } from "../contracts/banking";
import {
  mcpConnectorsContract,
  toolConfirmationPayloadSchema,
} from "../contracts/mcp-connectors";
import {
  mailContract,
  mailDraftSchema,
  mailProviderSchema,
} from "../contracts/mail";
import {
  mailReviewDraftSchema,
  mailReviewItemSchema,
} from "../validators/mail";
import {
  builtinConnectorAutomaticContract,
  builtinConnectorExternalCodeSessionContract,
  builtinConnectorManualGrantContract,
  builtinConnectorNoAuthGrantContract,
  builtinConnectorOauthDeviceAuthSessionContract,
  builtinConnectorOauthStartContract,
  builtinConnectorOpenIdStartContract,
} from "../contracts/connectors";
import { builtinConnectorsSlugCallbackContract } from "../contracts/connectors-slug-callback";
import {
  customConnectorAuthModeSchema,
  customConnectorByIdContract,
  customConnectorFieldSchema,
  customConnectorHeaderInjectionSchema,
  customConnectorOAuth2Contract,
  customConnectorOAuthConfigInputSchema,
  customConnectorOAuthConfigSchema,
  customConnectorOAuthPkceMethodSchema,
  customConnectorOAuthProviderAdapterSchema,
  customConnectorOAuthTokenEndpointAuthMethodSchema,
  customConnectorQueryInjectionSchema,
  customConnectorsContract,
  customConnectorValuesContract,
} from "../contracts/custom-connectors";
import { customConnectorIconDataUrlSchema } from "../validators/custom-connector-icon";
import { customConnectorAccessModeSchema } from "../validators/custom-connectors";

export type KotlinApiDomain =
  | "common"
  | "core"
  | "artifacts"
  | "banking"
  | "browser"
  | "connectors"
  | "mail"
  | "push"
  | "remote-devices"
  | "settings"
  | "workflows";

export interface KotlinRouteBinding {
  readonly authenticated?: boolean;
  readonly domain?: KotlinApiDomain;
  readonly name: string;
  readonly response: string;
  /** A distinct JSON body alongside HTTP 200. Decode by status before reading either DTO. */
  readonly alternateResponse?: {
    readonly status: 201 | 202;
    readonly type: string;
  };
  readonly request?: string;
  /** Native query projection when the canonical route accepts additional provider parameters. */
  readonly querySchema?: ZodType;
  readonly route: {
    readonly method: string;
    readonly path: string;
    readonly body?: ZodType | NoBodyMarker | TypeMarker<FormData>;
    readonly contentType?: string;
    readonly headers?: unknown;
    readonly query?: ZodType;
    readonly pathParams?: ZodType;
    readonly responses: Readonly<
      Record<number, ZodType | NoBodyMarker | ResponseWithBody>
    >;
  };
}

const chatReadBindings = [
  {
    name: "chatSnapshot",
    response: "ChatSnapshot",
    route: chatThreadsContract.snapshot,
  },
  {
    name: "chatEvents",
    response: "ChatEvents",
    route: chatThreadsContract.events,
  },
  {
    name: "indicators",
    response: "Indicators",
    route: chatThreadsContract.indicators,
  },
  {
    name: "chatDraftIndex",
    response: "ChatDraftIndex",
    route: chatThreadsContract.drafts,
  },
  {
    name: "projectSnapshot",
    response: "ProjectSnapshot",
    route: projectsContract.snapshot,
  },
  {
    name: "projectEvents",
    response: "ProjectEvents",
    route: projectsContract.events,
  },
] satisfies readonly KotlinRouteBinding[];

const historyReadBindings = [
  {
    name: "relatedCreatedChats",
    response: "RelatedCreatedChats",
    route: chatRelationsContract.children,
  },
  {
    name: "relatedCommunicatingChats",
    response: "RelatedCommunicatingChats",
    route: chatRelationsContract.communications,
  },
  {
    name: "historyCatchUp",
    request: "HistoryCatchUpRequest",
    response: "HistoryCatchUp",
    route: chatThreadEventsContract.catchUp,
  },
  {
    name: "historySnapshot",
    response: "HistorySnapshot",
    route: chatThreadEventsContract.snapshot,
  },
  {
    name: "historyRows",
    response: "HistoryRows",
    route: chatThreadEventsContract.rows,
  },
  {
    name: "chatThreadUsage",
    request: "ChatThreadUsageRequest",
    response: "ChatThreadUsage",
    route: chatThreadUsageContract.read,
  },
  {
    name: "threadDetail",
    response: "ThreadDetail",
    route: chatThreadByIdContract.get,
  },
  {
    name: "markRead",
    response: "ReadState",
    route: chatThreadMarkReadContract.markRead,
  },
] satisfies readonly KotlinRouteBinding[];

const connectorOauthCallbackQuerySchema = object({
  code: builtinConnectorsSlugCallbackContract.callback.query.shape.code.unwrap(),
  state:
    builtinConnectorsSlugCallbackContract.callback.query.shape.state.unwrap(),
  responseMode:
    builtinConnectorsSlugCallbackContract.callback.query.shape.responseMode.unwrap(),
});

const connectorBindings = [
  {
    name: "connectorDiscovery",
    domain: "connectors",
    response: "ConnectorDiscovery",
    route: connectorCatalogContract.discovery,
  },
  {
    name: "connectorDetail",
    domain: "connectors",
    response: "ConnectorDetail",
    route: connectorCatalogContract.get,
  },
  {
    name: "connectorPermissions",
    domain: "connectors",
    response: "ConnectorPermissions",
    route: connectorCatalogContract.permissions,
  },
  {
    name: "memberConnectorOverview",
    domain: "connectors",
    response: "ConnectorOverview",
    route: chatConnectorAccessContract.memberOverview,
  },
  {
    name: "connectorAccountPolicies",
    domain: "connectors",
    response: "ConnectorAccountPolicies",
    route: chatConnectorAccessContract.accountPolicies,
  },
  {
    name: "connectorAccountPolicyUpdate",
    domain: "connectors",
    response: "ConnectorAccountPolicy",
    request: "ConnectorAccountPolicyRequest",
    route: chatConnectorAccessContract.updateAccountPolicy,
  },
  {
    name: "approveConnectorAccount",
    domain: "connectors",
    response: "ConnectorAccountPolicy",
    request: "ApproveConnectorAccountRequest",
    route: chatConnectorAccessContract.approveAccount,
  },
  {
    name: "connectorPermissionGrants",
    domain: "connectors",
    response: "ConnectorPermissionGrants",
    route: connectorPermissionsContract.get,
  },
  {
    name: "patchConnectorPermissionGrants",
    domain: "connectors",
    request: "ConnectorPermissionPatch",
    response: "ConnectorPermissionGrants",
    route: connectorPermissionsContract.apply,
  },
  {
    name: "connectorAccounts",
    domain: "connectors",
    response: "ConnectorAccounts",
    route: connectorAccountsContract.connections,
  },
  {
    name: "connectorAccount",
    domain: "connectors",
    response: "ConnectorAccount",
    route: connectorAccountsContract.connection,
  },
  {
    name: "connectorAccountScopeDiff",
    domain: "connectors",
    response: "ConnectorAccountScopeDiff",
    route: connectorAccountsContract.scopeDiff,
  },
  {
    name: "connectorAccountInspect",
    domain: "connectors",
    response: "ConnectorAccountInspection",
    request: "ConnectorAccountInspectionRequest",
    route: connectorAccountsContract.inspect,
  },
  {
    name: "connectorAccountRename",
    domain: "connectors",
    response: "ConnectorAccount",
    request: "ConnectorAccountRenameRequest",
    route: connectorAccountsContract.rename,
  },
  {
    name: "connectorAccountImpact",
    domain: "connectors",
    response: "ConnectorAccountImpact",
    route: connectorAccountsContract.deletionImpact,
  },
  {
    name: "connectorAccountDelete",
    domain: "connectors",
    response: "ConnectorAccountDeletion",
    request: "ConnectorAccountTargetRequest",
    route: connectorAccountsContract.delete,
  },
  {
    name: "connectorOauthCompletion",
    domain: "connectors",
    response: "ConnectorOauthCompletion",
    route: connectorAccountsContract.oauthCompletion,
  },
  {
    name: "connectorOauthStart",
    domain: "connectors",
    response: "ConnectorOauthStart",
    request: "ConnectorOauthStartRequest",
    route: builtinConnectorOauthStartContract.start,
  },
  {
    name: "connectorOauthCallback",
    domain: "connectors",
    response: "ConnectorOauthCallback",
    querySchema: connectorOauthCallbackQuerySchema,
    route: builtinConnectorsSlugCallbackContract.callback,
  },
  {
    name: "completeConnectorOauth",
    domain: "connectors",
    response: "ConnectorOauthCallback",
    request: "CompleteConnectorOauthRequest",
    route: connectorOAuthCompletionContract.complete,
  },
  {
    name: "connectorOpenIdStart",
    domain: "connectors",
    response: "ConnectorOauthStart",
    request: "ConnectorOpenIdStartRequest",
    route: builtinConnectorOpenIdStartContract.start,
  },
  {
    name: "connectorAutomaticStart",
    domain: "connectors",
    response: "ConnectorAutomaticStart",
    request: "ConnectorAutomaticStartRequest",
    route: builtinConnectorAutomaticContract.start,
  },
  {
    name: "connectorNoAuth",
    domain: "connectors",
    response: "ConnectorGrant",
    request: "ConnectorNoAuthRequest",
    route: builtinConnectorNoAuthGrantContract.connect,
  },
  {
    name: "connectorManual",
    domain: "connectors",
    response: "ConnectorGrant",
    request: "ConnectorManualRequest",
    route: builtinConnectorManualGrantContract.connect,
  },
  {
    name: "connectorDeviceStart",
    domain: "connectors",
    response: "ConnectorDeviceStart",
    request: "ConnectorDeviceStartRequest",
    route: builtinConnectorOauthDeviceAuthSessionContract.create,
  },
  {
    name: "connectorDevicePoll",
    domain: "connectors",
    response: "ConnectorDevicePoll",
    request: "ConnectorDevicePollRequest",
    route: builtinConnectorOauthDeviceAuthSessionContract.poll,
  },
  {
    name: "connectorExternalStart",
    domain: "connectors",
    response: "ConnectorExternalStart",
    request: "ConnectorExternalStartRequest",
    route: builtinConnectorExternalCodeSessionContract.create,
  },
  {
    name: "connectorExternalComplete",
    domain: "connectors",
    response: "ConnectorExternalComplete",
    request: "ConnectorExternalCompleteRequest",
    route: builtinConnectorExternalCodeSessionContract.complete,
  },
] as const satisfies readonly KotlinRouteBinding[];

const accountAuthBindings = [
  ["Codex", codexDeviceAuthContract],
  ["Claude", claudeCodeDeviceAuthContract],
  ["GoogleAi", antigravityDeviceAuthContract],
] as const;

const accountAuthRoutes = accountAuthBindings.flatMap(
  ([provider, contract]) => {
    return (["start", "complete", "cancel"] as const).map((action) => {
      const name = `${action}${provider}AccountAuth`;
      const type = name.charAt(0).toUpperCase() + name.slice(1);
      return {
        domain: "settings",
        name,
        request: `${type}Request`,
        response: `${type}Result`,
        route: contract[action],
      } as const;
    });
  },
);

/** Only routes used by the installed native client, not every Web contract. */
export const kotlinRouteBindings: readonly KotlinRouteBinding[] = [
  {
    domain: "browser",
    name: "browserUserAction",
    response: "BrowserUserActionResponse",
    route: browserUserActionsContract.get,
  },
  {
    domain: "browser",
    name: "preflightBrowserUserAction",
    request: "BrowserUserActionEmptyRequest",
    response: "BrowserUserActionResponse",
    route: browserUserActionsContract.preflight,
  },
  {
    domain: "browser",
    name: "prepareBrowserUserActionFileUpload",
    request: "BrowserUserActionFileUploadPrepareRequest",
    response: "BrowserUserActionFileUploadPrepareResponse",
    route: browserUserActionsContract.prepareFileUpload,
  },
  {
    domain: "browser",
    name: "applyBrowserUserAction",
    request: "BrowserUserActionApplyRequest",
    response: "BrowserUserActionResponse",
    route: browserUserActionsContract.apply,
  },
  {
    domain: "browser",
    name: "cancelBrowserUserAction",
    request: "BrowserUserActionEmptyRequest",
    response: "BrowserUserActionResponse",
    route: browserUserActionsContract.cancel,
  },
  {
    domain: "banking",
    name: "bankingStatus",
    response: "BankingWorkspaceStatus",
    route: bankingWorkspaceContract.accessRequestStatus,
  },
  {
    domain: "banking",
    name: "createBankingConnectSession",
    request: "CreateBankingConnectSessionRequest",
    response: "BankingConnectSession",
    route: bankingWorkspaceContract.createConnectSession,
  },
  {
    domain: "banking",
    name: "saveBankingGrant",
    request: "SaveBankingGrantRequest",
    response: "BankingWorkspaceStatus",
    route: bankingWorkspaceContract.saveGrant,
  },
  {
    domain: "banking",
    name: "revokeBankingGrant",
    request: "RevokeBankingGrantRequest",
    response: "BankingWorkspaceStatus",
    route: bankingWorkspaceContract.revokeGrant,
  },
  {
    domain: "connectors",
    name: "mcpToolForm",
    response: "McpToolConfirmation",
    route: mcpConnectorsContract.toolForm,
  },
  {
    domain: "connectors",
    name: "answerMcpToolForm",
    request: "McpToolAnswerRequest",
    response: "McpToolCallback",
    route: mcpConnectorsContract.answerToolForm,
  },
  {
    domain: "mail",
    name: "gmailAttachmentAccess",
    response: "GmailAttachmentAccess",
    route: webFilesContract.gmailAttachmentAccess,
  },
  {
    domain: "mail",
    name: "continueWithGmailAttachments",
    request: "GmailAttachmentApproval",
    response: "GmailAttachmentConnect",
    alternateResponse: { status: 201, type: "GmailAttachmentReceipt" },
    route: webFilesContract.continueWithGmailAttachments,
  },
  {
    domain: "mail",
    name: "mailDraft",
    response: "MailDraftResponse",
    route: mailContract.getDraft,
  },
  {
    domain: "mail",
    name: "mailDraftBatch",
    response: "MailDraftBatch",
    route: mailContract.getBatch,
  },
  {
    domain: "mail",
    name: "reviewMailDraftBatch",
    response: "ResponseBody",
    route: mailContract.reviewBatch,
  },
  {
    domain: "mail",
    name: "sendReviewedDraft",
    request: "ReviewedSendRequest",
    response: "MailDraftResponse",
    alternateResponse: { status: 202, type: "GmailApproval" },
    route: mailContract.sendReviewedDraft,
  },
  {
    domain: "mail",
    name: "trashReviewedDraft",
    request: "ReviewedSendRequest",
    response: "MailDraftResponse",
    alternateResponse: { status: 202, type: "GmailApproval" },
    route: mailContract.trashReviewedDraft,
  },
  {
    domain: "mail",
    name: "readReviewedDraft",
    request: "ReviewedSendRequest",
    response: "MailDraftResponse",
    alternateResponse: { status: 202, type: "GmailApproval" },
    route: mailContract.readReviewedDraft,
  },
  {
    domain: "mail",
    name: "sendMailDraft",
    response: "MailDraftResponse",
    route: mailContract.sendDraft,
  },
  {
    domain: "mail",
    name: "sendMailDrafts",
    request: "SendMailDraftsRequest",
    response: "SendMailDraftsResponse",
    route: mailContract.sendDrafts,
  },
  {
    domain: "mail",
    name: "deleteMailDraft",
    response: "Unit",
    route: mailContract.deleteDraft,
  },
  {
    domain: "mail",
    name: "mailDraftPart",
    response: "ResponseBody",
    route: mailContract.getAttachment,
  },
  {
    domain: "browser",
    name: "browserSession",
    response: "BrowserSessionResponse",
    route: browserContract.get,
  },
  {
    domain: "browser",
    name: "browserAuthorizationRequest",
    response: "BrowserAuthorizationRequest",
    route: browserAuthorizationRequestsContract.get,
  },
  {
    domain: "browser",
    name: "applyBrowserAuthorizationRequest",
    request: "ApplyBrowserAuthorizationRequest",
    response: "BrowserAuthorizationResult",
    route: browserAuthorizationRequestsContract.apply,
  },
  ...connectorBindings,
  {
    domain: "artifacts",
    name: "syncArtifacts",
    response: "ArtifactSyncPage",
    route: artifactSyncContract.read,
  },
  {
    domain: "artifacts",
    name: "artifactCatalog",
    response: "ArtifactCatalog",
    route: artifactCatalogContract.list,
  },
  {
    domain: "artifacts",
    name: "searchArtifactMentions",
    response: "ArtifactMentionResults",
    route: artifactMentionCandidatesContract.search,
  },
  {
    domain: "artifacts",
    name: "artifactDetail",
    response: "ArtifactDetail",
    route: artifactCatalogContract.get,
  },
  {
    domain: "artifacts",
    name: "deleteArtifact",
    response: "ArtifactDeleted",
    route: artifactCatalogContract.delete,
  },
  {
    domain: "artifacts",
    name: "artifactFavorites",
    response: "ArtifactFavorites",
    route: artifactFavoritesContract.list,
  },
  {
    domain: "artifacts",
    name: "artifactFavoriteStatus",
    response: "ArtifactFavoriteStatus",
    route: artifactFavoritesContract.status,
  },
  {
    domain: "artifacts",
    name: "resolveArtifactFavorite",
    response: "ArtifactFavoriteResolution",
    route: artifactFavoritesContract.resolve,
  },
  {
    domain: "artifacts",
    name: "favoriteArtifact",
    response: "ArtifactFavorited",
    request: "ArtifactFavoriteRequest",
    route: artifactFavoritesContract.create,
  },
  {
    domain: "artifacts",
    name: "unfavoriteArtifact",
    response: "ArtifactUnfavorited",
    route: artifactFavoritesContract.remove,
  },
  {
    domain: "artifacts",
    name: "favoriteArtifactDetail",
    response: "FavoriteArtifactDetail",
    route: artifactFavoritesContract.get,
  },
  {
    domain: "artifacts",
    name: "resolveArtifactReference",
    response: "ArtifactReference",
    route: artifactReferencesContract.resolve,
  },
  {
    domain: "artifacts",
    name: "artifactDownload",
    response: "ArtifactDownload",
    route: artifactDownloadsContract.download,
  },
  {
    domain: "artifacts",
    name: "artifactSitePreview",
    response: "ArtifactSitePreview",
    route: hostContract.sitePreview,
  },
  {
    domain: "artifacts",
    name: "artifactVisibility",
    response: "ArtifactVisibility",
    route: artifactAccessContract.getVisibility,
  },
  {
    domain: "artifacts",
    name: "updateArtifactVisibility",
    response: "ArtifactVisibility",
    request: "ArtifactVisibilityUpdate",
    route: artifactAccessContract.updateVisibility,
  },
  {
    name: "createConversationShare",
    response: "ConversationShareCreated",
    request: "CreateConversationShareRequest",
    route: sharedThreadVisibilityContract.create,
  },
  {
    name: "conversationShareVisibility",
    response: "ConversationShareVisibility",
    route: sharedThreadVisibilityContract.get,
  },
  {
    name: "updateConversationShareVisibility",
    response: "ConversationShareVisibility",
    request: "UpdateConversationShareVisibilityRequest",
    route: sharedThreadVisibilityContract.update,
  },
  {
    domain: "artifacts",
    name: "artifactSiteUrl",
    response: "ArtifactSiteUrl",
    route: hostContract.siteUrl,
  },
  {
    domain: "workflows",
    name: "connectedConnectors",
    response: "ConnectedConnectors",
    route: connectedConnectorsContract.list,
  },
  {
    domain: "workflows",
    name: "workflows",
    response: "Workflows",
    route: workflowsCollectionContract.list,
  },
  {
    domain: "workflows",
    name: "composerWorkflows",
    response: "ComposerWorkflows",
    route: workflowsCollectionContract.composer,
  },
  {
    domain: "workflows",
    name: "recentComposerWorkflows",
    response: "RecentComposerWorkflows",
    route: workflowsCollectionContract.recent,
  },
  {
    domain: "workflows",
    name: "recordComposerWorkflowUse",
    request: "RecordComposerWorkflowUseRequest",
    response: "RecordedComposerWorkflowUse",
    route: workflowsCollectionContract.recordRecentUse,
  },
  {
    domain: "workflows",
    name: "workflow",
    response: "WorkflowDetail",
    route: workflowsDetailContract.get,
  },
  {
    domain: "workflows",
    name: "updateWorkflow",
    request: "UpdateWorkflowRequest",
    response: "WorkflowDetail",
    route: workflowsDetailContract.update,
  },
  {
    domain: "workflows",
    name: "deleteWorkflow",
    response: "Unit",
    route: workflowsDetailContract.delete,
  },
  {
    domain: "workflows",
    name: "workflowAccess",
    response: "WorkflowAccess",
    route: workflowVisibilityContract.getAccess,
  },
  {
    domain: "workflows",
    name: "updateWorkflowAccess",
    request: "UpdateWorkflowAccessRequest",
    response: "WorkflowAccess",
    route: workflowVisibilityContract.updateAccess,
  },
  {
    domain: "workflows",
    name: "createSkillImportSession",
    request: "CreateSkillImportSessionRequest",
    response: "SkillImportSession",
    route: skillImportSessionsContract.create,
  },
  {
    domain: "workflows",
    name: "importedSkills",
    response: "ImportedSkills",
    route: skillImportSessionsContract.listSkills,
  },
  {
    domain: "workflows",
    name: "reviewGmailTrigger",
    response: "GmailTriggerReview",
    route: workflowAutomationsContract.reviewGmailTrigger,
  },
  {
    domain: "workflows",
    name: "confirmGmailTrigger",
    request: "GmailTriggerConfirmation",
    response: "GmailTriggerReceipt",
    route: workflowAutomationsContract.confirmGmailTrigger,
  },
  {
    domain: "workflows",
    name: "chatWorkflowAutomations",
    response: "ChatWorkflowAutomations",
    route: workflowAutomationsContract.listForChatThread,
  },
  {
    domain: "workflows",
    name: "runWorkflowAutomation",
    response: "WorkflowRunResponse",
    route: workflowAutomationsContract.run,
  },
  {
    domain: "workflows",
    name: "workspaceWorkflowAutomations",
    response: "WorkspaceWorkflowAutomations",
    route: workflowAutomationsContract.listWorkspace,
  },
  {
    domain: "workflows",
    name: "workflowAutomation",
    response: "WorkflowAutomation",
    route: workflowAutomationsContract.get,
  },
  {
    domain: "workflows",
    name: "createWorkflowAutomation",
    request: "CreateWorkflowAutomationRequest",
    response: "WorkflowAutomation",
    route: workflowAutomationsContract.create,
  },
  {
    domain: "workflows",
    name: "updateWorkflowAutomation",
    request: "UpdateWorkflowAutomationRequest",
    response: "WorkflowAutomation",
    route: workflowAutomationsContract.update,
  },
  {
    domain: "workflows",
    name: "deleteWorkflowAutomation",
    response: "Unit",
    route: workflowAutomationsContract.delete,
  },
  {
    domain: "workflows",
    name: "enableWorkflowAutomation",
    response: "WorkflowAutomation",
    route: workflowAutomationsContract.enable,
  },
  {
    domain: "workflows",
    name: "disableWorkflowAutomation",
    response: "WorkflowAutomation",
    route: workflowAutomationsContract.disable,
  },
  {
    name: "searchChatMessages",
    response: "ChatMessageSearchResponse",
    route: chatSearchContract.search,
  },
  {
    name: "builtinTemplates",
    response: "BuiltinTemplates",
    route: builtinTemplatesContract.get,
  },
  {
    name: "userTemplates",
    response: "UserTemplates",
    route: userTemplatesContract.list,
  },
  {
    name: "workspaceDraft",
    response: "ComposerDraft",
    route: composerDraftContract.get,
  },
  {
    name: "threadDraft",
    response: "ThreadDraft",
    route: chatThreadDraftContract.get,
  },
  {
    name: "saveWorkspaceDraft",
    request: "SaveWorkspaceDraft",
    response: "Unit",
    route: composerDraftContract.patch,
  },
  {
    name: "syncWorkspaceDraft",
    request: "SaveWorkspaceDraft",
    response: "DraftReceipt",
    route: composerDraftContract.sync,
  },
  {
    name: "saveThreadDraft",
    request: "SaveThreadDraft",
    response: "Unit",
    route: chatThreadByIdContract.patch,
  },
  {
    name: "syncThreadDraft",
    request: "SaveThreadDraft",
    response: "DraftReceipt",
    route: chatThreadDraftContract.sync,
  },
  {
    name: "commitThreadDraftIfUnchanged",
    request: "ConditionalThreadDraft",
    response: "DraftReceipt",
    route: chatThreadDraftContract.syncComposer,
  },
  {
    domain: "settings",
    name: "userModels",
    response: "UserModels",
    route: modelsV2Contract.list,
  },
  {
    domain: "settings",
    name: "updateDefaultModelPreference",
    request: "UpdateDefaultModelPreference",
    response: "DefaultModelPreference",
    route: userModelPreferenceContract.update,
  },
  {
    domain: "settings",
    name: "updateImageModelPreference",
    request: "UpdateImageModelPreference",
    response: "DefaultModelPreference",
    route: userModelPreferenceContract.updateImageModel,
  },
  {
    domain: "settings",
    name: "paidToolPreferences",
    response: "PaidToolPreferences",
    route: paidToolsContract.get,
  },
  {
    domain: "settings",
    name: "updatePaidTool",
    request: "UpdatePaidTool",
    response: "PaidToolUpdate",
    route: paidToolsContract.update,
  },
  {
    domain: "settings",
    name: "emailSubscription",
    response: "EmailSubscription",
    route: emailSubscriptionContract.get,
  },
  {
    domain: "settings",
    name: "updateEmailSubscription",
    request: "UpdateEmailSubscriptionRequest",
    response: "EmailSubscriptionUpdate",
    route: emailSubscriptionContract.update,
  },
  {
    domain: "settings",
    name: "featureSwitches",
    response: "FeatureSwitches",
    route: featureSwitchesContract.get,
  },
  {
    domain: "settings",
    name: "enabledFeatureSwitches",
    response: "EnabledFeatureSwitches",
    route: featureSwitchesContract.enabled,
  },
  {
    domain: "settings",
    name: "labFeatureSwitches",
    response: "LabFeatureSwitches",
    route: featureSwitchesContract.lab,
  },
  {
    domain: "settings",
    name: "updateFeatureSwitches",
    request: "UpdateFeatureSwitchesRequest",
    response: "FeatureSwitches",
    route: featureSwitchesContract.update,
  },
  {
    domain: "settings",
    name: "resetFeatureSwitches",
    response: "DeletedFeatureSwitches",
    route: featureSwitchesContract.delete,
  },
  {
    domain: "settings",
    name: "morningBriefPreference",
    response: "MorningBriefPreference",
    route: morningBriefPreferenceContract.get,
  },
  {
    domain: "settings",
    name: "updateMorningBriefPreference",
    request: "SetMorningBriefPreference",
    response: "MorningBriefPreference",
    route: morningBriefPreferenceContract.update,
  },
  {
    domain: "settings",
    name: "proactiveSuggestionsPreference",
    response: "ProactiveSuggestionsPreference",
    route: proactiveSuggestionsContract.get,
  },
  {
    domain: "settings",
    name: "updateProactiveSuggestionsWithFeed",
    request: "SetProactiveSuggestionsPreference",
    response: "ProactiveSuggestionsPreference",
    route: proactiveSuggestionsContract.updateWithFeed,
  },
  {
    domain: "settings",
    name: "forYouSources",
    response: "ForYouSources",
    route: feedContract.sources,
  },
  {
    domain: "settings",
    name: "updateForYouSources",
    request: "UpdateForYouSources",
    response: "ForYouSources",
    route: feedContract.updateSources,
  },
  {
    name: "forYouReflection",
    response: "ForYouReflection",
    route: feedContract.reflection,
  },
  {
    name: "forYouSummary",
    response: "ForYouSummary",
    querySchema: object({}),
    route: feedContract.summary,
  },
  {
    name: "forYouCards",
    response: "ForYouCards",
    querySchema: object({}),
    route: feedContract.list,
  },
  {
    name: "markForYouRead",
    response: "ForYouRead",
    route: feedContract.markRead,
  },
  {
    name: "forYouConsume",
    request: "ForYouConsumeRequest",
    response: "ForYouConsumedCard",
    route: feedContract.consume,
  },
  {
    name: "forYouFeedback",
    request: "ForYouFeedbackRequest",
    response: "ForYouFeedbackResult",
    route: feedContract.feedback,
  },
  { name: "dismissForYouEvent", response: "Unit", route: feedContract.dismiss },
  {
    name: "chatThreadMetadata",
    response: "ChatThreadMetadata",
    route: chatThreadMetadataContract.get,
  },
  {
    domain: "settings",
    name: "recoverySubscriptions",
    response: "RecoverySubscriptions",
    route: thirdPartySubscriptionsMainContract.list,
  },
  {
    domain: "settings",
    name: "personalSubscription",
    response: "RecoverySubscriptionsSubscriptionsItem",
    route: personalSubscriptionsContract.get,
  },
  {
    domain: "settings",
    name: "recoveryBilling",
    response: "RecoveryBilling",
    route: billingStatusContract.get,
  },
  {
    name: "walletConnectStatus",
    request: "WalletConnectStatusRequest",
    response: "WalletConnectStatus",
    route: walletUserContract.connectStatus,
  },
  {
    name: "walletSpendStatus",
    request: "WalletSpendStatusRequest",
    response: "WalletSpendStatus",
    route: walletUserContract.spendStatus,
  },
  {
    domain: "settings",
    name: "usagePackCredits",
    response: "UsagePackCredits",
    route: billingUsagePackCreditsContract.get,
  },
  {
    domain: "settings",
    name: "subscriptionTokenUsage",
    response: "UsageSubscriptionTokens",
    route: usageSubscriptionTokensContract.get,
  },
  ...accountAuthRoutes,
  {
    domain: "settings",
    name: "disconnectModelAccount",
    response: "Unit",
    route: personalModelProviderAccountsByIdContract.delete,
  },
  {
    domain: "settings",
    name: "usageRecord",
    response: "UsageRecord",
    route: usageRecordContract.get,
  },
  {
    domain: "settings",
    name: "usageMembers",
    response: "UsageMembers",
    route: usageMembersContract.get,
  },
  {
    domain: "settings",
    name: "activateModelAccount",
    request: "ActivateModelAccountRequest",
    response: "ActivatedModelAccount",
    route: personalModelProviderAccountsByIdContract.activate,
  },
  {
    domain: "settings",
    name: "resetSubscription",
    request: "ResetSubscriptionRequest",
    response: "ResetSubscriptionResult",
    route: personalModelProviderAccountsByIdContract.resetSubscriptionUsage,
  },
  {
    name: "androidUpdates",
    response: "AndroidUpdates",
    authenticated: false,
    route: androidUpdatesContract.get,
  },
  {
    name: "registerAndroidPush",
    domain: "push",
    request: "RegisterAndroidPushRequest",
    response: "Unit",
    route: androidPushRegistrationsContract.register,
  },
  {
    name: "unregisterAndroidPush",
    domain: "push",
    request: "UnregisterAndroidPushRequest",
    response: "Unit",
    route: androidPushRegistrationsContract.unregister,
  },
  {
    name: "reconcileAndroidNotifications",
    domain: "push",
    request: "ReconcileAndroidNotificationsRequest",
    response: "ReconcileAndroidNotificationsResponse",
    route: androidNotificationsContract.reconcile,
  },
  {
    name: "createThread",
    request: "CreateThreadRequest",
    response: "CreatedThread",
    route: chatThreadsContract.create,
  },
  {
    name: "sendInput",
    request: "SendRequest",
    response: "AcceptedInput",
    route: chatEventsContract.send,
  },
  {
    name: "summarizeRunActivity",
    request: "RunActivityRequest",
    response: "RunActivitySummary",
    route: chatThreadActivitySummaryContract.summarize,
  },
  {
    name: "suggestFollowup",
    request: "FollowupSuggestionRequest",
    response: "FollowupSuggestion",
    route: chatThreadFollowupContract.suggest,
  },
  {
    name: "inputStatus",
    response: "InputStatus",
    route: chatInputStatusContract.get,
  },
  {
    name: "connectComputer",
    domain: "remote-devices",
    request: "ConnectComputerRequest",
    response: "ComputerConnection",
    route: nodeTunnelContract.connectV3,
  },
  {
    name: "authorizeComputerStream",
    domain: "remote-devices",
    request: "ComputerStreamRequest",
    response: "ComputerStreamGrant",
    route: nodeTunnelContract.authorizeStream,
  },
  {
    name: "getChatAction",
    response: "ChatActionView",
    route: chatActionsContract.get,
  },
  {
    name: "decideChatAction",
    request: "ChatActionDecision",
    response: "ChatActionView",
    route: chatActionsContract.decide,
    alternateResponse: { status: 202, type: "ChatActionHandoff" },
  },
  {
    name: "syncRemoteDevices",
    domain: "remote-devices",
    response: "RemoteDeviceSyncPage",
    route: remoteDeviceSyncContract.read,
  },
  {
    name: "remoteDeviceDirectory",
    domain: "remote-devices",
    response: "RemoteDeviceDirectory",
    route: remoteDevicesContract.list,
  },
  {
    name: "remoteDeviceReleases",
    domain: "remote-devices",
    response: "RemoteDeviceReleases",
    route: remoteDevicesContract.releases,
  },
  {
    name: "updateRemoteDevice",
    domain: "remote-devices",
    request: "UpdateRemoteDeviceRequest",
    response: "Unit",
    route: remoteDevicesContract.update,
  },
  {
    name: "renameRemoteDevice",
    domain: "remote-devices",
    request: "RenameRemoteDeviceRequest",
    response: "RemoteDevice",
    route: remoteDevicesContract.rename,
  },
  {
    name: "deleteRemoteDevice",
    domain: "remote-devices",
    response: "Unit",
    route: remoteDevicesContract.delete,
  },
  {
    name: "setRemoteDeviceSharing",
    domain: "remote-devices",
    request: "SetRemoteDeviceSharingRequest",
    response: "Unit",
    route: remoteDevicesContract.setSharing,
  },
  {
    name: "approveRemoteBatch",
    domain: "remote-devices",
    request: "ApproveRemoteBatchRequest",
    response: "Unit",
    route: remoteDevicesContract.approveBatch,
  },
  {
    name: "setRemoteDeviceServiceAccess",
    domain: "remote-devices",
    request: "SetRemoteDeviceServiceAccessRequest",
    response: "Unit",
    route: remoteDevicesContract.setServiceAccess,
  },
  {
    name: "computerUseHost",
    domain: "remote-devices",
    response: "ComputerUseHostStatus",
    route: computerUseHostsContract.get,
  },
  {
    name: "nodeTunnelKeys",
    domain: "remote-devices",
    authenticated: false,
    response: "NodeTunnelKeys",
    route: nodeTunnelContract.keys,
  },
  {
    name: "registerNodeHost",
    domain: "remote-devices",
    request: "RegisterNodeHostRequest",
    response: "NodeHostRegistration",
    route: deviceNodeContract.register,
  },
  {
    name: "syncNodeHostState",
    domain: "remote-devices",
    request: "SyncNodeHostStateRequest",
    response: "NodeHostState",
    route: deviceNodeContract.state,
  },
  {
    name: "nodeHostRealtimeToken",
    domain: "remote-devices",
    request: "NodeHostEndpointRequest",
    response: "NodeHostRealtimeToken",
    route: deviceNodeContract.realtimeToken,
  },
  {
    name: "nodeHostV3Access",
    domain: "remote-devices",
    request: "NodeHostV3AccessRequest",
    response: "NodeHostV3Access",
    route: computerUseSessionHostsContract.v3Access,
  },
  {
    name: "unregisterNodeHost",
    domain: "remote-devices",
    request: "NodeHostEndpointRequest",
    response: "NodeHostStopResponse",
    route: deviceNodeContract.unregister,
  },
  {
    name: "orgMembers",
    response: "OrgMembers",
    route: orgMembersContract.members,
  },
  {
    name: "runsQueue",
    response: "RunsQueue",
    route: runsQueueContract.getQueue,
  },
  {
    name: "onboardingStatus",
    response: "OnboardingStatus",
    route: onboardingStatusContract.getStatus,
  },
  {
    domain: "settings",
    name: "personalInstructions",
    response: "PersonalInstructions",
    route: instructionsContract.get,
  },
  {
    domain: "settings",
    name: "updatePersonalInstructions",
    response: "PersonalInstructions",
    request: "UpdateInstructionsRequest",
    route: instructionsContract.update,
  },
  { name: "organization", response: "Organization", route: orgContract.get },
  {
    name: "reverification",
    response: "ReverificationStatus",
    route: orgContract.reverification,
  },
  {
    name: "realtimeJwt",
    response: "RealtimeJwt",
    route: platformRealtimeTokenContract.get,
  },
  {
    domain: "settings",
    name: "preferences",
    response: "UserPreferences",
    route: userPreferencesContract.get,
  },
  {
    domain: "settings",
    name: "initializePreferences",
    response: "UserPreferences",
    request: "InitializePreferencesRequest",
    route: userPreferencesContract.initialize,
  },
  {
    domain: "settings",
    name: "updatePreferences",
    response: "UserPreferences",
    request: "UpdatePreferencesRequest",
    route: userPreferencesContract.update,
  },
  ...chatReadBindings,
  ...historyReadBindings,
  {
    name: "chatResponseFeedback",
    response: "ChatResponseFeedbackList",
    route: chatResponseFeedbackContract.list,
  },
  {
    name: "saveChatResponseFeedback",
    request: "ChatResponseFeedbackRequest",
    response: "ChatResponseFeedback",
    route: chatResponseFeedbackContract.upsert,
  },
  {
    name: "removeChatResponseFeedback",
    response: "Unit",
    route: chatResponseFeedbackContract.remove,
  },
  {
    name: "markAllRead",
    request: "MarkAllReadRequest",
    response: "Unit",
    route: chatThreadMarkAllReadContract.markAllRead,
  },
  {
    name: "markUnread",
    response: "ReadState",
    route: chatThreadMarkUnreadContract.markUnread,
  },
  {
    name: "muteThread",
    response: "Unit",
    route: chatThreadMuteContract.mute,
  },
  {
    name: "unmuteThread",
    response: "Unit",
    route: chatThreadMuteContract.unmute,
  },
  {
    name: "archiveThread",
    response: "Unit",
    route: chatThreadArchiveContract.archive,
  },
  {
    name: "unarchiveThread",
    response: "Unit",
    route: chatThreadArchiveContract.unarchive,
  },
  {
    name: "renameThread",
    request: "RenameThreadRequest",
    response: "Unit",
    route: chatThreadRenameContract.rename,
  },
  {
    name: "voiceQuota",
    response: "VoiceQuota",
    route: voiceIoQuotaContract.get,
  },
  {
    name: "transcribeVoice",
    request: "MultipartBody",
    response: "VoiceTranscript",
    route: voiceIoTranscribeContract.segment,
  },
  {
    name: "polishVoice",
    request: "PolishVoiceRequest",
    response: "PolishedVoice",
    route: voiceIoPolishSegmentsContract.post,
  },
  {
    name: "uploadVoicePackets",
    request: "VoicePacketRequest",
    response: "VoicePacketReceipt",
    route: uploadsContract.voice,
  },
  {
    name: "prepareChatUpload",
    request: "PrepareChatUploadRequest",
    response: "PrepareChatUploadResult",
    route: uploadsContract.prepare,
  },
  {
    name: "completeChatUpload",
    request: "CompleteChatUploadRequest",
    response: "CompleteChatUploadResult",
    route: uploadsContract.complete,
  },
  {
    name: "completeChatMultipartUpload",
    request: "CompleteChatMultipartUploadRequest",
    response: "CompleteChatMultipartUploadResult",
    route: uploadsContract.completeMultipart,
  },
  {
    name: "abortChatMultipartUpload",
    request: "AbortChatMultipartUploadRequest",
    response: "AbortChatMultipartUploadResult",
    route: uploadsContract.abortMultipart,
  },
  {
    name: "chatUploadedFile",
    response: "ChatUploadedFile",
    route: webFilesContract.fileUrl,
  },
  {
    name: "setThreadModel",
    request: "SetThreadModelRequest",
    response: "Unit",
    route: chatThreadModelSelectionContract.update,
  },
  {
    name: "createProject",
    request: "CreateProjectRequest",
    response: "ProjectRecord",
    route: projectsContract.create,
  },
  {
    name: "projectDetail",
    response: "ProjectRecord",
    route: projectsContract.get,
  },
  {
    name: "projectSkills",
    response: "ProjectSkills",
    route: projectsContract.skills,
  },
  {
    name: "renameProject",
    request: "RenameProjectRequest",
    response: "ProjectRecord",
    route: projectsContract.update,
  },
  {
    name: "reorderProject",
    request: "ReorderProjectRequest",
    response: "Unit",
    route: projectsContract.reorder,
  },
  {
    name: "moveThreadToProject",
    request: "MoveThreadToProjectRequest",
    response: "ProjectMembership",
    route: projectsContract.membership,
  },
  {
    name: "deleteProject",
    request: "DeleteProjectRequest",
    response: "Unit",
    route: projectsContract.delete,
  },
  {
    name: "deleteThread",
    response: "Unit",
    route: chatThreadByIdContract.delete,
  },
  {
    name: "pinThread",
    response: "Unit",
    route: chatThreadPinContract.pin,
  },
  {
    name: "unpinThread",
    response: "Unit",
    route: chatThreadUnpinContract.unpin,
  },
  {
    name: "reorderPinnedThread",
    request: "ReorderPinnedThreadRequest",
    response: "Unit",
    route: chatThreadPinOrderContract.reorder,
  },
  {
    name: "customConnectors",
    domain: "connectors",
    response: "CustomConnectors",
    route: customConnectorsContract.list,
  },
  {
    name: "customConnectorCreate",
    domain: "connectors",
    request: "CustomConnectorCreateRequest",
    response: "CustomConnector",
    route: customConnectorsContract.create,
  },
  {
    name: "customConnectorGet",
    domain: "connectors",
    response: "CustomConnector",
    route: customConnectorByIdContract.get,
  },
  {
    name: "customConnectorUpdate",
    domain: "connectors",
    request: "CustomConnectorUpdateRequest",
    response: "CustomConnector",
    route: customConnectorByIdContract.update,
  },
  {
    name: "customConnectorShare",
    domain: "connectors",
    request: "CustomConnectorShareRequest",
    response: "Unit",
    route: customConnectorByIdContract.share,
  },
  {
    name: "customConnectorDelete",
    domain: "connectors",
    response: "Unit",
    route: customConnectorByIdContract.delete,
  },
  {
    name: "customConnectorOauthStart",
    domain: "connectors",
    request: "CustomConnectorOauthStartRequest",
    response: "CustomConnectorOauthStart",
    route: customConnectorOAuth2Contract.start,
  },
  {
    name: "customConnectorValuesSet",
    domain: "connectors",
    request: "CustomConnectorValuesRequest",
    response: "CustomConnectorValues",
    route: customConnectorValuesContract.set,
  },
];

export interface KotlinTypeBinding {
  readonly domain?: KotlinApiDomain;
  readonly name: string;
  readonly schema: ZodType;
  readonly direction: "input" | "output";
  /** Native response projection. Route validation still uses the full schema. */
  readonly readSchema?: ZodType;
  /**
   * Raw envelopes retain all JSON members for their consumer. Sensitive responses
   * use regular classes so toString never prints credentials.
   */
  readonly representation?: "raw-object" | "sensitive";
  /** Reuse this input schema in request DTOs while preserving request encoding. */
  readonly reusableInput?: boolean;
  /** Reuse precisely this output shape when the same schema appears inside another DTO. */
  readonly reusableOutput?: boolean;
  readonly unionFields?: readonly string[];
  /** Response fields where explicit null and omission have distinct meanings. */
  readonly preserveOptionalNullable?: readonly string[];
}

const chatSendTypeBindings = [
  // Keep the existing native editor types as both send variants use these schemas.
  {
    name: "SendRequestVariant1RunOptions",
    schema: chatNormalSendBodyShape.runOptions.unwrap(),
    direction: "input",
    reusableInput: true,
  },
  {
    name: "SendRequestVariant1UserMessage",
    schema: chatNormalSendBodyShape.userMessage,
    direction: "input",
    reusableInput: true,
  },
  {
    name: "SendRequest",
    schema: chatEventsContract.send.body,
    direction: "input",
  },
  {
    name: "AcceptedInput",
    schema: chatEventsContract.send.responses[201],
    direction: "output",
  },
] as const satisfies readonly KotlinTypeBinding[];

const connectorTypeBindings: KotlinTypeBinding[] = connectorBindings.flatMap(
  (binding): KotlinTypeBinding[] => {
    const response = {
      name: binding.response,
      domain: binding.domain,
      schema: binding.route.responses[200],
      direction: "output",
    } as const;
    if (!("request" in binding)) {
      return [response];
    }
    return [
      response,
      {
        name: binding.request,
        domain: binding.domain,
        schema: binding.route.body,
        direction: "input",
      },
    ];
  },
);

// Chat rows add the owning workflow inline to the same schedule and event
// variants. Share the native union with workflow detail and the directory.
const chatWorkflowSchema =
  chatThreadWorkflowScheduleAutomationSchema.shape.workflow;
const chatOwner = { workflow: chatWorkflowSchema.optional() };
const automationReadSchema = union([
  workflowScheduleAutomationSummarySchema.extend(chatOwner),
  ...eventAutomationSummarySchema.options.map((rule) => {
    return rule.extend(chatOwner);
  }),
]);

const customConnectorKindSchema = zEnum(["http", "mcp"]);

const customConnectorAccessReadSchema = object({
  mode: customConnectorAccessModeSchema,
  owner: boolean(),
});

const customConnectorReadSchema = object({
  id: uuid(),
  updatedAt: string(),
  slug: string(),
  displayName: string(),
  kind: customConnectorKindSchema,
  endpoint: string().optional(),
  prefixTemplates: array(string()),
  access: customConnectorAccessReadSchema.optional(),
  iconDataUrl: customConnectorIconDataUrlSchema.nullable().optional(),
  authMode: customConnectorAuthModeSchema,
  fields: array(customConnectorFieldSchema),
  headerInjections: array(customConnectorHeaderInjectionSchema),
  queryInjections: array(customConnectorQueryInjectionSchema),
  oauthConfig: customConnectorOAuthConfigSchema.optional(),
  connected: boolean().optional(),
  connectedAccountId: uuid().optional(),
  missingRequiredFields: array(string()).optional(),
  configuredFieldKeys: array(string()).optional(),
});

const customConnectorTypeBindings: readonly KotlinTypeBinding[] = [
  {
    name: "CustomConnectorKind",
    domain: "connectors",
    schema: customConnectorKindSchema,
    direction: "output",
    reusableOutput: true,
  },
  {
    name: "CustomConnectorAccessMode",
    domain: "connectors",
    schema: customConnectorAccessModeSchema,
    direction: "output",
    reusableOutput: true,
  },
  {
    name: "CustomConnectorAccess",
    domain: "connectors",
    schema: customConnectorAccessReadSchema,
    direction: "output",
    reusableOutput: true,
  },
  {
    name: "CustomConnectorAuthMode",
    domain: "connectors",
    schema: customConnectorAuthModeSchema,
    direction: "output",
    reusableOutput: true,
  },
  {
    name: "CustomConnectorField",
    domain: "connectors",
    schema: customConnectorFieldSchema,
    direction: "output",
    reusableOutput: true,
  },
  {
    name: "CustomConnectorHeaderInjection",
    domain: "connectors",
    schema: customConnectorHeaderInjectionSchema,
    direction: "output",
    reusableOutput: true,
  },
  {
    name: "CustomConnectorQueryInjection",
    domain: "connectors",
    schema: customConnectorQueryInjectionSchema,
    direction: "output",
    reusableOutput: true,
  },
  {
    name: "CustomConnectorOauthProviderAdapter",
    domain: "connectors",
    schema: customConnectorOAuthProviderAdapterSchema,
    direction: "output",
    reusableOutput: true,
  },
  {
    name: "CustomConnectorOauthTokenEndpointAuthMethod",
    domain: "connectors",
    schema: customConnectorOAuthTokenEndpointAuthMethodSchema,
    direction: "output",
    reusableOutput: true,
  },
  {
    name: "CustomConnectorOauthPkceMethod",
    domain: "connectors",
    schema: customConnectorOAuthPkceMethodSchema,
    direction: "output",
    reusableOutput: true,
  },
  {
    name: "CustomConnectorOauthConfig",
    domain: "connectors",
    schema: customConnectorOAuthConfigSchema,
    direction: "output",
    reusableOutput: true,
  },
  {
    name: "CustomConnector",
    domain: "connectors",
    schema: customConnectorByIdContract.get.responses[200],
    readSchema: customConnectorReadSchema,
    direction: "output",
    reusableOutput: true,
  },
  {
    name: "CustomConnectors",
    domain: "connectors",
    schema: customConnectorsContract.list.responses[200],
    readSchema: object({
      connectors: array(customConnectorReadSchema),
    }),
    direction: "output",
  },
  {
    name: "CustomConnectorAuthModeInput",
    domain: "connectors",
    schema: customConnectorAuthModeSchema,
    direction: "input",
    reusableInput: true,
  },
  {
    name: "CustomConnectorFieldInput",
    domain: "connectors",
    schema: customConnectorFieldSchema,
    direction: "input",
    reusableInput: true,
  },
  {
    name: "CustomConnectorHeaderInjectionInput",
    domain: "connectors",
    schema: customConnectorHeaderInjectionSchema,
    direction: "input",
    reusableInput: true,
  },
  {
    name: "CustomConnectorQueryInjectionInput",
    domain: "connectors",
    schema: customConnectorQueryInjectionSchema,
    direction: "input",
    reusableInput: true,
  },
  {
    name: "CustomConnectorOauthProviderAdapterInput",
    domain: "connectors",
    schema: customConnectorOAuthProviderAdapterSchema,
    direction: "input",
    reusableInput: true,
  },
  {
    name: "CustomConnectorOauthTokenEndpointAuthMethodInput",
    domain: "connectors",
    schema: customConnectorOAuthTokenEndpointAuthMethodSchema,
    direction: "input",
    reusableInput: true,
  },
  {
    name: "CustomConnectorOauthPkceMethodInput",
    domain: "connectors",
    schema: customConnectorOAuthPkceMethodSchema,
    direction: "input",
    reusableInput: true,
  },
  {
    name: "CustomConnectorOauthConfigInput",
    domain: "connectors",
    schema: customConnectorOAuthConfigInputSchema,
    direction: "input",
    reusableInput: true,
  },
  {
    name: "CustomConnectorCreateRequest",
    domain: "connectors",
    schema: customConnectorsContract.create.body,
    direction: "input",
  },
  {
    name: "CustomConnectorUpdateRequest",
    domain: "connectors",
    schema: customConnectorByIdContract.update.body,
    direction: "input",
  },
  {
    name: "CustomConnectorShareRequest",
    domain: "connectors",
    schema: customConnectorByIdContract.share.body,
    direction: "input",
  },
  {
    name: "ConnectorOAuthBindingRequest",
    domain: "connectors",
    schema: connectorOAuthBindingRequestSchema,
    direction: "input",
    reusableInput: true,
  },
  {
    name: "CustomConnectorOauthStartRequest",
    domain: "connectors",
    schema: customConnectorOAuth2Contract.start.body,
    direction: "input",
  },
  {
    name: "CustomConnectorOauthStart",
    domain: "connectors",
    schema: customConnectorOAuth2Contract.start.responses[200],
    readSchema: discriminatedUnion("result", [
      object({
        result: literal("authorization"),
        authorizationUrl: url(),
        connectionId: uuid().optional(),
        oauthAttemptId: uuid(),
      }),
      object({
        result: literal("connected"),
        connector: customConnectorReadSchema,
        connectionId: uuid(),
      }),
    ]),
    direction: "output",
  },
  {
    name: "CustomConnectorValuesRequest",
    domain: "connectors",
    schema: customConnectorValuesContract.set.body,
    direction: "input",
  },
  {
    name: "CustomConnectorValues",
    domain: "connectors",
    schema: customConnectorValuesContract.set.responses[200],
    readSchema: customConnectorReadSchema.extend({
      connectionId: uuid(),
    }),
    direction: "output",
  },
];

// The subscription list owns account data. Completion only needs a receipt.
const accountAuthTypes = accountAuthRoutes.flatMap(
  ({ request, response, domain, route }): KotlinTypeBinding[] => {
    const schema = route.responses[200];
    return [
      { name: request, domain, direction: "input", schema: route.body },
      {
        name: response,
        domain,
        direction: "output",
        schema,
        readSchema:
          "options" in schema
            ? object({
                status: union([
                  schema.options[0].shape.status,
                  schema.options[1].shape.status,
                ]),
                errorMessage: schema.options[0].shape.errorMessage.optional(),
              })
            : "provider" in schema.shape
              ? object({ status: schema.shape.status })
              : schema,
      },
    ];
  },
);

// Catalog reads and preference saves return the same member preference.
const modelPreferenceReadSchema = v2ModelPreferenceSchema
  .pick({
    selectedModel: true,
    serviceTier: true,
    modelSettings: true,
    updatedAt: true,
  })
  // Image catalog changes must remain decodable by the chat-model picker.
  .extend({
    selectedImageModel: string().nullish(),
    selectedExpandedImageModel: string().nullish(),
  });

// Project the favorite detail intersection onto the three preview resource shapes.
const [
  fileDetail,
  imageDetail,
  avatarDetail,
  siteDetail,
  deckDetail,
  threadDetail,
] = artifactDetailSchema.options;
const favoriteDetailBase = fileDetail
  .pick({
    id: true,
    title: true,
    createdAt: true,
    updatedAt: true,
    thumbnail: true,
    sourceChatThreadId: true,
  })
  .extend({ isOwner: boolean() });

const threadDraftFields = chatThreadByIdContract.patch.body.shape;

const directoryDevice =
  remoteDevicesContract.list.responses[200].shape.devices.element;

export const kotlinTypeBindings: readonly KotlinTypeBinding[] = [
  ...accountAuthTypes,
  ...customConnectorTypeBindings,
  {
    domain: "browser",
    name: "BrowserUserActionResponse",
    schema: browserUserActionsContract.get.responses[200],
    direction: "output",
  },
  {
    domain: "browser",
    name: "BrowserUserActionEmptyRequest",
    schema: browserUserActionsContract.preflight.body,
    direction: "input",
  },
  {
    domain: "browser",
    name: "BrowserUserActionFileUploadPrepareRequest",
    schema: browserUserActionsContract.prepareFileUpload.body,
    direction: "input",
  },
  {
    domain: "browser",
    name: "BrowserUserActionFileUploadPrepareResponse",
    schema: browserUserActionsContract.prepareFileUpload.responses[200],
    direction: "output",
  },
  {
    domain: "browser",
    name: "BrowserUserActionApplyRequest",
    schema: browserUserActionsContract.apply.body,
    direction: "input",
  },
  {
    domain: "banking",
    name: "BankingWorkspaceStatus",
    schema: bankingWorkspaceContract.accessRequestStatus.responses[200],
    direction: "output",
  },
  {
    domain: "banking",
    name: "CreateBankingConnectSessionRequest",
    schema: bankingWorkspaceContract.createConnectSession.body,
    direction: "input",
  },
  {
    domain: "banking",
    name: "BankingConnectSession",
    schema: bankingWorkspaceContract.createConnectSession.responses[200],
    direction: "output",
  },
  {
    domain: "banking",
    name: "SaveBankingGrantRequest",
    schema: bankingWorkspaceContract.saveGrant.body,
    direction: "input",
  },
  {
    domain: "banking",
    name: "RevokeBankingGrantRequest",
    schema: bankingWorkspaceContract.revokeGrant.body,
    direction: "input",
  },
  {
    domain: "connectors",
    name: "McpToolConfirmationPayload",
    schema: toolConfirmationPayloadSchema,
    representation: "raw-object",
    direction: "output",
  },
  {
    domain: "connectors",
    name: "McpToolCallback",
    schema: mcpConnectorsContract.answerToolForm.responses[200],
    direction: "output",
    reusableOutput: true,
  },
  {
    domain: "connectors",
    name: "McpToolConfirmation",
    schema: mcpConnectorsContract.toolForm.responses[200],
    direction: "output",
  },
  {
    domain: "connectors",
    name: "McpToolAnswerContent",
    schema:
      mcpConnectorsContract.answerToolForm.body.shape.answer.options[0].shape
        .content,
    representation: "raw-object",
    direction: "input",
  },
  {
    domain: "connectors",
    name: "McpToolAnswerRequest",
    schema: mcpConnectorsContract.answerToolForm.body,
    direction: "input",
  },
  {
    domain: "browser",
    name: "BrowserSessionResponse",
    schema: browserContract.get.responses[200],
    readSchema: browserContract.get.responses[200]
      .pick({ browser: true })
      .extend({
        browser: discriminatedUnion("status", [
          browserSessionSchema.options[0].pick({
            status: true,
            name: true,
            screenshotUrl: true,
          }),
          browserSessionSchema.options[1].pick({
            status: true,
            name: true,
            screenshotUrl: true,
          }),
        ]),
      }),
    direction: "output",
  },
  {
    domain: "mail",
    name: "MailDraftBatch",
    schema: mailContract.getBatch.responses[200],
    direction: "output",
  },
  {
    domain: "mail",
    name: "MailReviewDraft",
    schema: mailReviewDraftSchema,
    direction: "output",
    reusableOutput: true,
  },
  {
    domain: "mail",
    name: "MailReviewItem",
    schema: mailReviewItemSchema,
    direction: "output",
  },
  {
    domain: "mail",
    name: "MailDraftResponseMailDraft",
    schema: mailDraftSchema,
    readSchema: mailDraftSchema.options[0]
      .pick({
        from: true,
        fromName: true,
        to: true,
        cc: true,
        bcc: true,
        subject: true,
        body: true,
        bodyHtml: true,
        inlineImages: true,
        accessStatus: true,
        reconnectConnectionId: true,
        status: true,
        detailAvailable: true,
        bounces: true,
        attachments: true,
        gmailDraftId: true,
        gmailAttachmentMetadata: true,
        gmailReview: true,
        gmailThreadId: true,
        gmailMessageId: true,
      })
      .partial({
        gmailDraftId: true,
        gmailThreadId: true,
        gmailMessageId: true,
      })
      .extend({
        provider: mailProviderSchema,
        outlookWebLink: mailDraftSchema.options[1].shape.outlookWebLink,
      }),
    direction: "output",
    reusableOutput: true,
  },
  {
    name: "ChatActionView",
    schema: chatActionsContract.get.responses[200],
    direction: "output",
    readSchema: chatActionsContract.get.responses[200]
      .omit({ expiresAt: true })
      .extend({
        request: object({
          actionType: string(),
          arguments: object({
            draftId: string().optional(),
            batchId: string().optional(),
          }).optional(),
        }),
        dialog: chatActionsContract.get.responses[200].shape.dialog.extend({
          actions: array(
            object({ id: string(), durations: array(string()).optional() }),
          ),
        }),
      }),
  },
  {
    name: "ChatActionFormContent",
    schema:
      chatActionsContract.decide.body.options[3].shape.answer.options[0].shape
        .content,
    representation: "raw-object",
    direction: "input",
  },
  {
    name: "ChatActionDecision",
    schema: chatActionsContract.decide.body,
    direction: "input",
  },
  {
    name: "ChatActionHandoff",
    schema: chatActionsContract.decide.responses[202],
    direction: "output",
  },
  {
    domain: "mail",
    name: "MailDraftResponse",
    schema: mailContract.getDraft.responses[200],
    readSchema: mailContract.getDraft.responses[200].omit({
      mailDraftUrl: true,
    }),
    direction: "output",
  },
  {
    domain: "mail",
    name: "GmailAttachmentAccess",
    schema: webFilesContract.gmailAttachmentAccess.responses[200],
    direction: "output",
  },
  {
    domain: "mail",
    name: "GmailAttachmentApproval",
    schema: webFilesContract.continueWithGmailAttachments.body,
    direction: "input",
  },
  {
    domain: "mail",
    name: "GmailAttachmentConnect",
    schema: webFilesContract.continueWithGmailAttachments.responses[200],
    direction: "output",
    reusableOutput: true,
  },
  {
    domain: "mail",
    name: "GmailAttachmentReceipt",
    schema: webFilesContract.continueWithGmailAttachments.responses[201],
    direction: "output",
  },
  {
    domain: "mail",
    name: "ReviewedSendRequest",
    schema: mailContract.sendReviewedDraft.body,
    direction: "input",
  },
  {
    domain: "mail",
    name: "GmailApproval",
    schema: mailContract.sendReviewedDraft.responses[202],
    readSchema: object({
      requestId: uuid(),
      payload: object({
        v: literal(1),
        source: string(),
        message: string(),
        requestedSchema: object({
          type: string(),
          properties: record(
            string(),
            object({
              type: string(),
              title: string().optional(),
              description: string().optional(),
              enum: array(string()).optional(),
              enumNames: array(string()).optional(),
              oneOf: array(
                object({ const: string(), title: string() }),
              ).optional(),
            }),
          ),
        }),
      }),
    }),
    direction: "output",
  },
  {
    domain: "mail",
    name: "SendMailDraftsRequest",
    schema: mailContract.sendDrafts.body,
    direction: "input",
  },
  {
    domain: "mail",
    name: "SendMailDraftsResponse",
    schema: mailContract.sendDrafts.responses[200],
    readSchema: mailContract.sendDrafts.responses[200].extend({
      results: mailContract.sendDrafts.responses[200].shape.results.element
        .omit({ message: true })
        .array(),
    }),
    direction: "output",
  },
  {
    domain: "browser",
    name: "BrowserAuthorizationRequest",
    schema: browserAuthorizationRequestsContract.get.responses[200],
    direction: "output",
  },
  {
    domain: "browser",
    name: "ApplyBrowserAuthorizationRequest",
    schema: browserAuthorizationRequestsContract.apply.body,
    direction: "input",
  },
  {
    domain: "browser",
    name: "BrowserAuthorizationResult",
    schema: browserAuthorizationRequestsContract.apply.responses[200],
    direction: "output",
  },
  ...new Map(
    connectorTypeBindings.map((binding) => {
      return [binding.name, binding] as const;
    }),
  ).values(),
  {
    domain: "artifacts",
    name: "ArtifactCatalogArtifactsItem",
    schema: artifactSummarySchema,
    direction: "output",
    reusableOutput: true,
  },
  {
    domain: "artifacts",
    name: "ArtifactSyncPage",
    schema: artifactSyncContract.read.responses[200],
    direction: "output",
  },
  {
    domain: "artifacts",
    name: "ArtifactCatalog",
    schema: artifactCatalogContract.list.responses[200],
    direction: "output",
  },
  {
    domain: "artifacts",
    name: "ArtifactMentionResults",
    schema: artifactMentionCandidatesContract.search.responses[200],
    direction: "output",
  },
  {
    domain: "artifacts",
    name: "ArtifactDetail",
    schema: artifactCatalogContract.get.responses[200],
    direction: "output",
  },
  {
    domain: "artifacts",
    name: "ArtifactDeleted",
    schema: artifactCatalogContract.delete.responses[200],
    direction: "output",
  },
  {
    domain: "artifacts",
    name: "ArtifactFavorites",
    schema: artifactFavoritesContract.list.responses[200],
    direction: "output",
  },
  {
    domain: "artifacts",
    name: "ArtifactFavoriteStatus",
    schema: artifactFavoritesContract.status.responses[200],
    direction: "output",
  },
  {
    domain: "artifacts",
    name: "ArtifactFavoriteResolution",
    schema: artifactFavoritesContract.resolve.responses[200],
    direction: "output",
  },
  {
    domain: "artifacts",
    name: "ArtifactFavoriteRequest",
    schema: artifactFavoritesContract.create.body,
    direction: "input",
  },
  {
    domain: "artifacts",
    name: "ArtifactFavorited",
    schema: artifactFavoritesContract.create.responses[200],
    direction: "output",
  },
  {
    domain: "artifacts",
    name: "ArtifactUnfavorited",
    schema: artifactFavoritesContract.remove.responses[200],
    direction: "output",
  },
  {
    domain: "artifacts",
    name: "FavoriteArtifactDetail",
    schema: artifactFavoritesContract.get.responses[200],
    readSchema: union([
      favoriteDetailBase.extend({
        kind: zEnum([
          fileDetail.shape.kind.value,
          imageDetail.shape.kind.value,
          avatarDetail.shape.kind.value,
        ]),
        sourceUrl: fileDetail.shape.sourceUrl,
        file: fileDetail.shape.file,
      }),
      favoriteDetailBase.extend({
        kind: zEnum([siteDetail.shape.kind.value, deckDetail.shape.kind.value]),
        site: siteDetail.shape.site,
      }),
      favoriteDetailBase.extend({
        kind: threadDetail.shape.kind,
        sharedThreadId: threadDetail.shape.sharedThreadId,
      }),
    ]),
    unionFields: ["id", "title", "createdAt", "updatedAt", "isOwner"],
    direction: "output",
  },
  {
    domain: "artifacts",
    name: "ArtifactReference",
    schema: artifactReferencesContract.resolve.responses[200],
    direction: "output",
  },
  {
    domain: "artifacts",
    name: "ArtifactDownload",
    schema: artifactDownloadsContract.download.responses[200],
    direction: "output",
  },
  {
    domain: "artifacts",
    name: "ArtifactSitePreview",
    schema: hostContract.sitePreview.responses[200],
    direction: "output",
  },
  {
    domain: "artifacts",
    name: "ArtifactVisibility",
    schema: artifactAccessContract.getVisibility.responses[200],
    direction: "output",
  },
  {
    domain: "artifacts",
    name: "ArtifactVisibilityUpdate",
    schema: artifactAccessContract.updateVisibility.body,
    direction: "input",
  },
  {
    name: "ConversationShareCreated",
    schema: sharedThreadVisibilityContract.create.responses[201],
    direction: "output",
  },
  {
    name: "CreateConversationShareRequest",
    schema: sharedThreadVisibilityContract.create.body,
    direction: "input",
  },
  {
    name: "ConversationShareVisibility",
    schema: sharedThreadVisibilityContract.get.responses[200],
    direction: "output",
  },
  {
    name: "UpdateConversationShareVisibilityRequest",
    schema: sharedThreadVisibilityContract.update.body,
    direction: "input",
  },
  {
    domain: "artifacts",
    name: "ArtifactSiteUrl",
    schema: hostContract.siteUrl.responses[200],
    direction: "output",
  },
  {
    domain: "workflows",
    name: "ConnectedConnectors",
    schema: connectedConnectorsContract.list.responses[200],
    direction: "output",
  },
  {
    domain: "workflows",
    name: "WorkflowSummary",
    schema: workflowSummarySchema,
    direction: "output",
    reusableOutput: true,
  },
  {
    domain: "workflows",
    name: "WorkflowAutomationRuleOrigin",
    schema: workflowScheduleAutomationSummarySchema.shape.official.unwrap(),
    direction: "output",
    reusableOutput: true,
  },
  {
    domain: "workflows",
    name: "ChatWorkflow",
    schema: chatWorkflowSchema,
    direction: "output",
    reusableOutput: true,
  },
  {
    domain: "workflows",
    name: "WorkflowAutomationVariant3EventConfigMatch",
    schema: gmailNewMessageEventConfigSchema.shape.match.unwrap(),
    direction: "output",
    reusableOutput: true,
  },
  {
    domain: "workflows",
    name: "WorkflowAutomation",
    schema: workflowAutomationsContract.enable.responses[200],
    readSchema: automationReadSchema,
    direction: "output",
    reusableOutput: true,
    unionFields: [
      "id",
      "enabled",
      "chatThreadId",
      "nextRunAt",
      "lastRunAt",
      "official",
      "workflow",
    ],
  },
  {
    domain: "workflows",
    name: "GmailTriggerReview",
    schema: workflowAutomationsContract.reviewGmailTrigger.responses[200],
    direction: "output",
  },
  {
    domain: "workflows",
    name: "GmailTriggerConfirmation",
    schema: workflowAutomationsContract.confirmGmailTrigger.body,
    direction: "input",
  },
  {
    domain: "workflows",
    name: "GmailTriggerReceipt",
    schema: workflowAutomationsContract.confirmGmailTrigger.responses[201],
    direction: "output",
  },
  {
    domain: "workflows",
    name: "ChatWorkflowAutomations",
    schema: workflowAutomationsContract.listForChatThread.responses[200],
    readSchema: array(workflowAutomationSummarySchema),
    direction: "output",
  },
  {
    domain: "workflows",
    name: "WorkflowRunResponse",
    schema: workflowAutomationsContract.run.responses[201],
    direction: "output",
  },
  {
    domain: "workflows",
    name: "Workflows",
    schema: workflowsCollectionContract.list.responses[200],
    direction: "output",
  },
  {
    domain: "workflows",
    name: "ComposerWorkflows",
    schema: workflowsCollectionContract.composer.responses[200],
    direction: "output",
  },
  {
    domain: "workflows",
    name: "RecentComposerWorkflows",
    schema: workflowsCollectionContract.recent.responses[200],
    direction: "output",
  },
  {
    domain: "workflows",
    name: "RecordComposerWorkflowUseRequest",
    schema: workflowsCollectionContract.recordRecentUse.body,
    direction: "input",
  },
  {
    domain: "workflows",
    name: "RecordedComposerWorkflowUse",
    schema: workflowsCollectionContract.recordRecentUse.responses[200],
    direction: "output",
  },
  {
    domain: "workflows",
    name: "WorkflowDetail",
    schema: workflowsDetailContract.get.responses[200],
    direction: "output",
  },
  {
    domain: "workflows",
    name: "UpdateWorkflowRequest",
    schema: workflowsDetailContract.update.body,
    direction: "input",
  },
  {
    domain: "workflows",
    name: "WorkflowAccess",
    schema: workflowVisibilityContract.getAccess.responses[200],
    direction: "output",
  },
  {
    domain: "workflows",
    name: "UpdateWorkflowAccessRequest",
    schema: workflowVisibilityContract.updateAccess.body,
    direction: "input",
  },
  {
    domain: "workflows",
    name: "CreateSkillImportSessionRequest",
    schema: skillImportSessionsContract.create.body,
    direction: "input",
  },
  {
    domain: "workflows",
    name: "SkillImportSession",
    representation: "sensitive",
    schema: skillImportSessionsContract.create.responses[200],
    direction: "output",
  },
  {
    domain: "workflows",
    name: "ImportedSkills",
    schema: skillImportSessionsContract.listSkills.responses[200],
    direction: "output",
  },
  {
    domain: "workflows",
    name: "WorkspaceWorkflowAutomations",
    schema: workflowAutomationsContract.listWorkspace.responses[200],
    direction: "output",
  },
  {
    domain: "workflows",
    name: "CreateWorkflowAutomationRequest",
    schema: workflowAutomationsContract.create.body,
    direction: "input",
  },
  {
    domain: "workflows",
    name: "UpdateWorkflowAutomationRequest",
    schema: workflowAutomationsContract.update.body,
    direction: "input",
  },
  {
    name: "ChatMessageSearchResponse",
    schema: chatSearchContract.search.responses[200],
    direction: "output",
  },
  {
    name: "CreateProjectRequest",
    schema: projectsContract.create.body,
    direction: "input",
  },
  {
    name: "RenameProjectRequest",
    schema: projectsContract.update.body,
    direction: "input",
  },
  {
    name: "ReorderProjectRequest",
    schema: projectsContract.reorder.body,
    direction: "input",
  },
  {
    name: "ProjectRecord",
    schema: projectsContract.update.responses[200],
    direction: "output",
  },
  {
    name: "ProjectSkills",
    schema: projectsContract.skills.responses[200],
    direction: "output",
  },
  {
    name: "MoveThreadToProjectRequest",
    schema: projectsContract.membership.body,
    direction: "input",
  },
  {
    name: "ProjectMembership",
    schema: projectsContract.membership.responses[200],
    direction: "output",
  },
  {
    name: "DeleteProjectRequest",
    schema: projectsContract.delete.body,
    direction: "input",
  },
  {
    name: "VoiceQuota",
    schema: voiceIoQuotaContract.get.responses[200],
    direction: "output",
  },
  {
    name: "VoiceTranscript",
    schema: voiceIoTranscribeContract.segment.responses[200],
    direction: "output",
  },
  {
    name: "PolishVoiceRequest",
    schema: voiceIoPolishSegmentsContract.post.body,
    direction: "input",
  },
  {
    name: "PolishedVoice",
    schema: voiceIoPolishSegmentsContract.post.responses[200],
    direction: "output",
  },
  {
    name: "VoicePacketRequest",
    schema: uploadsContract.voice.body,
    direction: "input",
  },
  {
    name: "VoicePacketReceipt",
    schema: uploadsContract.voice.responses[200],
    direction: "output",
  },
  {
    name: "PrepareChatUploadRequest",
    schema: uploadsContract.prepare.body,
    direction: "input",
  },
  {
    name: "PrepareChatUploadResult",
    schema: uploadsContract.prepare.responses[200],
    direction: "output",
  },
  {
    name: "CompleteChatUploadRequest",
    schema: uploadsContract.complete.body,
    direction: "input",
  },
  {
    name: "CompleteChatUploadResult",
    schema: uploadsContract.complete.responses[200],
    direction: "output",
  },
  {
    name: "CompleteChatMultipartUploadRequest",
    schema: uploadsContract.completeMultipart.body,
    direction: "input",
  },
  {
    name: "CompleteChatMultipartUploadResult",
    schema: uploadsContract.completeMultipart.responses[200],
    direction: "output",
  },
  {
    name: "AbortChatMultipartUploadRequest",
    schema: uploadsContract.abortMultipart.body,
    direction: "input",
  },
  {
    name: "AbortChatMultipartUploadResult",
    schema: uploadsContract.abortMultipart.responses[200],
    direction: "output",
  },
  {
    name: "ChatUploadedFile",
    schema: webFilesContract.fileUrl.responses[200],
    direction: "output",
  },
  {
    name: "RenameThreadRequest",
    schema: chatThreadRenameContract.rename.body,
    direction: "input",
  },
  {
    name: "SetThreadModelRequest",
    schema: chatThreadModelSelectionContract.update.body,
    direction: "input",
  },
  {
    name: "ReorderPinnedThreadRequest",
    schema: chatThreadPinOrderContract.reorder.body,
    direction: "input",
  },
  {
    name: "BuiltinTemplates",
    schema: builtinTemplatesContract.get.responses[200],
    direction: "output",
  },
  {
    name: "UserTemplates",
    schema: userTemplatesContract.list.responses[200],
    direction: "output",
  },
  {
    name: "ComposerDraft",
    schema: composerDraftContract.get.responses[200],
    direction: "output",
    representation: "raw-object",
  },
  {
    name: "ThreadDraft",
    schema: chatThreadDraftContract.get.responses[200],
    direction: "output",
    representation: "raw-object",
  },
  {
    name: "DraftReceipt",
    schema: composerDraftContract.sync.responses[200],
    direction: "output",
  },
  {
    name: "SaveWorkspaceDraft",
    schema: composerDraftContract.patch.body,
    direction: "input",
  },
  // The composer PUT and the existing draft routes share all nested input models.
  {
    name: "SaveThreadDraftSuggestionPreset",
    schema: threadDraftFields.suggestionPreset.unwrap(),
    direction: "input",
    reusableInput: true,
  },
  {
    name: "SaveThreadDraftSync",
    schema: threadDraftFields.sync.unwrap(),
    direction: "input",
    reusableInput: true,
  },
  {
    name: "SaveThreadDraftDraftUserMessage",
    schema: threadDraftFields.draftUserMessage.unwrap(),
    direction: "input",
    reusableInput: true,
  },
  {
    name: "SaveThreadDraftDraftAttachmentsItem",
    schema: threadDraftFields.draftAttachments.unwrap().unwrap().element,
    direction: "input",
    reusableInput: true,
  },
  {
    name: "SaveThreadDraft",
    schema: chatThreadByIdContract.patch.body,
    direction: "input",
  },
  {
    name: "ConditionalThreadDraft",
    schema: chatThreadDraftContract.syncComposer.body,
    direction: "input",
  },
  {
    domain: "settings",
    name: "UserModels",
    schema: modelsV2Contract.list.responses[200],
    readSchema: v2ModelsResponseSchema.extend({
      preference: modelPreferenceReadSchema,
    }),
    direction: "output",
  },
  {
    domain: "settings",
    name: "DefaultModelPreference",
    schema: userModelPreferenceContract.update.responses[200],
    readSchema: modelPreferenceReadSchema,
    direction: "output",
  },
  {
    domain: "settings",
    name: "UpdateDefaultModelPreference",
    schema: userModelPreferenceContract.update.body,
    direction: "input",
  },
  {
    domain: "settings",
    name: "UpdateImageModelPreference",
    schema: imageModelPreferenceSchema,
    direction: "input",
  },
  {
    domain: "settings",
    name: "PaidToolPreferences",
    schema: paidToolsContract.get.responses[200],
    direction: "output",
  },
  {
    domain: "settings",
    name: "UpdatePaidTool",
    schema: paidToolsContract.update.body,
    direction: "input",
  },
  {
    domain: "settings",
    name: "PaidToolUpdate",
    schema: paidToolsContract.update.responses[200],
    direction: "output",
  },
  {
    domain: "settings",
    name: "EmailSubscription",
    schema: emailSubscriptionContract.get.responses[200],
    direction: "output",
  },
  {
    domain: "settings",
    name: "UpdateEmailSubscriptionRequest",
    schema: emailSubscriptionContract.update.body,
    direction: "input",
  },
  {
    domain: "settings",
    name: "EmailSubscriptionUpdate",
    schema: emailSubscriptionContract.update.responses[200],
    direction: "output",
  },
  {
    domain: "settings",
    name: "FeatureSwitches",
    schema: featureSwitchesContract.get.responses[200],
    readSchema: featureSwitchesContract.get.responses[200].pick({
      effectiveSwitches: true,
    }),
    direction: "output",
  },
  {
    domain: "settings",
    name: "EnabledFeatureSwitches",
    schema: featureSwitchesContract.enabled.responses[200],
    direction: "output",
  },
  {
    domain: "settings",
    name: "LabFeatureSwitches",
    schema: featureSwitchesContract.lab.responses[200],
    direction: "output",
  },
  {
    domain: "settings",
    name: "UpdateFeatureSwitchesRequest",
    schema: featureSwitchesContract.update.body,
    direction: "input",
  },
  {
    domain: "settings",
    name: "DeletedFeatureSwitches",
    schema: featureSwitchesContract.delete.responses[200],
    direction: "output",
  },
  {
    domain: "settings",
    name: "MorningBriefPreference",
    schema: morningBriefPreferenceContract.get.responses[200],
    direction: "output",
  },
  {
    domain: "settings",
    name: "SetMorningBriefPreference",
    schema: morningBriefPreferenceContract.update.body,
    direction: "input",
  },
  {
    domain: "settings",
    name: "ProactiveSuggestionsPreference",
    schema: proactiveSuggestionsContract.get.responses[200],
    direction: "output",
  },
  {
    domain: "settings",
    name: "SetProactiveSuggestionsPreference",
    schema: proactiveSuggestionsContract.updateWithFeed.body,
    direction: "input",
  },
  {
    domain: "settings",
    name: "ForYouSources",
    schema: feedContract.sources.responses[200],
    direction: "output",
  },
  {
    domain: "settings",
    name: "UpdateForYouSources",
    schema: feedContract.updateSources.body,
    direction: "input",
  },
  {
    name: "ForYouReflection",
    schema: feedContract.reflection.responses[200],
    direction: "output",
  },
  {
    name: "ForYouSummary",
    schema: feedContract.summary.responses[200],
    readSchema: feedContract.summary.responses[200].pick({ unreadCount: true }),
    direction: "output",
  },
  {
    name: "ForYouCardSnapshot",
    schema: feedContract.list.responses[200].shape.items.element,
    representation: "raw-object",
    direction: "output",
  },
  {
    name: "ForYouReceiptSnapshot",
    schema: feedContract.list.responses[200].shape.receipts.unwrap().element,
    representation: "raw-object",
    direction: "output",
  },
  {
    name: "ForYouCards",
    schema: feedContract.list.responses[200],
    readSchema: feedContract.list.responses[200].pick({
      items: true,
      receipts: true,
    }),
    direction: "output",
  },
  {
    name: "ForYouRead",
    schema: feedContract.markRead.responses[200],
    direction: "output",
  },
  {
    name: "ForYouSignedSnapshot",
    schema: feedContract.consume.body.shape.snapshot.unwrap(),
    representation: "raw-object",
    direction: "input",
  },
  {
    name: "ForYouConsumeRequest",
    schema: feedContract.consume.body,
    direction: "input",
  },
  {
    name: "ForYouConsumedCard",
    schema: feedContract.consume.responses[200],
    representation: "raw-object",
    direction: "output",
  },
  {
    name: "ForYouFeedbackRequest",
    schema: feedContract.feedback.body,
    direction: "input",
  },
  {
    name: "ForYouFeedbackResult",
    schema: feedContract.feedback.responses[200],
    representation: "raw-object",
    direction: "output",
  },
  {
    name: "ChatThreadMetadata",
    schema: chatThreadMetadataContract.get.responses[200],
    readSchema: chatThreadMetadataContract.get.responses[200].pick({
      id: true,
      title: true,
      hidden: true,
    }),
    direction: "output",
  },
  {
    domain: "settings",
    name: "RecoverySubscriptionsSubscriptionsItem",
    schema: personalSubscriptionsContract.get.responses[200],
    direction: "output",
    preserveOptionalNullable: ["subscriptionCredits"],
    reusableOutput: true,
  },
  {
    domain: "settings",
    name: "RecoverySubscriptions",
    schema: thirdPartySubscriptionsMainContract.list.responses[200],
    direction: "output",
  },
  {
    domain: "settings",
    name: "RecoveryBilling",
    schema: billingStatusContract.get.responses[200],
    direction: "output",
  },
  {
    name: "WalletConnectStatusRequest",
    schema: walletUserContract.connectStatus.body,
    direction: "input",
  },
  {
    name: "WalletConnectStatus",
    schema: walletUserContract.connectStatus.responses[200],
    direction: "output",
  },
  {
    name: "WalletSpendStatusRequest",
    schema: walletUserContract.spendStatus.body,
    direction: "input",
  },
  {
    name: "WalletSpendStatus",
    schema: walletUserContract.spendStatus.responses[200],
    direction: "output",
  },
  {
    domain: "settings",
    name: "UsagePackCredits",
    schema: billingUsagePackCreditsContract.get.responses[200],
    direction: "output",
  },
  {
    domain: "settings",
    name: "UsageSubscriptionTokens",
    schema: usageSubscriptionTokensContract.get.responses[200],
    direction: "output",
  },
  {
    domain: "settings",
    name: "UsageRecord",
    schema: usageRecordContract.get.responses[200],
    direction: "output",
  },
  {
    domain: "settings",
    name: "UsageMembers",
    schema: usageMembersContract.get.responses[200],
    direction: "output",
  },
  {
    domain: "settings",
    name: "ActivateModelAccountRequest",
    schema: personalModelProviderAccountsByIdContract.activate.body,
    direction: "input",
  },
  {
    domain: "settings",
    name: "ActivatedModelAccount",
    schema: personalModelProviderAccountsByIdContract.activate.responses[200],
    readSchema:
      personalModelProviderAccountsByIdContract.activate.responses[200].pick({
        id: true,
        isActive: true,
      }),
    direction: "output",
  },
  {
    domain: "settings",
    name: "ResetSubscriptionRequest",
    schema:
      personalModelProviderAccountsByIdContract.resetSubscriptionUsage.body,
    direction: "input",
  },
  {
    domain: "settings",
    name: "ResetSubscriptionResult",
    schema:
      personalModelProviderAccountsByIdContract.resetSubscriptionUsage
        .responses[200],
    direction: "output",
  },
  {
    domain: "common",
    name: "SessionOutputDelta",
    schema: sessionOutputDeltaSchema,
    direction: "output",
  },
  {
    name: "HistoryCatchUpRequest",
    schema: chatThreadEventsContract.catchUp.body,
    direction: "input",
  },
  {
    name: "ChatThreadUsageRequest",
    schema: chatThreadUsageContract.read.body,
    direction: "input",
  },
  {
    name: "ChatResponseFeedbackRequest",
    schema: chatResponseFeedbackContract.upsert.body,
    direction: "input",
  },
  {
    name: "ChatResponseFeedback",
    schema: chatResponseFeedbackContract.upsert.responses[200],
    direction: "output",
    reusableOutput: true,
  },
  {
    name: "ChatResponseFeedbackList",
    schema: chatResponseFeedbackContract.list.responses[200],
    direction: "output",
  },
  {
    name: "SettledRunUsage",
    schema: chatEventUsagePayloadSchema,
    direction: "output",
    reusableOutput: true,
  },
  {
    name: "MarkAllReadRequest",
    schema: chatThreadMarkAllReadContract.markAllRead.body,
    direction: "input",
  },
  {
    name: "RealtimeJwt",
    schema: platformRealtimeTokenContract.get.responses[200],
    direction: "output",
  },
  {
    name: "AndroidUpdates",
    schema: androidUpdatesContract.get.responses[200],
    direction: "output",
  },
  {
    name: "RegisterAndroidPushRequest",
    domain: "push",
    schema: androidPushRegistrationsContract.register.body,
    direction: "input",
  },
  {
    name: "UnregisterAndroidPushRequest",
    domain: "push",
    schema: androidPushRegistrationsContract.unregister.body,
    direction: "input",
  },
  {
    name: "ReconcileAndroidNotificationsRequest",
    domain: "push",
    schema: androidNotificationsContract.reconcile.body,
    direction: "input",
  },
  {
    name: "ReconcileAndroidNotificationsResponse",
    domain: "push",
    schema: androidNotificationsContract.reconcile.responses[200],
    direction: "output",
  },
  {
    name: "CreateThreadRequest",
    schema: chatThreadsContract.create.body,
    direction: "input",
  },
  {
    name: "CreatedThread",
    schema: chatThreadsContract.create.responses[201],
    direction: "output",
  },
  ...chatSendTypeBindings,
  {
    name: "RunActivityRequest",
    schema: chatThreadActivitySummaryContract.summarize.body,
    direction: "input",
  },
  {
    name: "RunActivitySummary",
    schema: chatThreadActivitySummaryContract.summarize.responses[200],
    direction: "output",
  },
  {
    name: "FollowupSuggestionRequest",
    schema: chatThreadFollowupContract.suggest.body,
    direction: "input",
  },
  {
    name: "FollowupSuggestion",
    schema: chatThreadFollowupContract.suggest.responses[200],
    direction: "output",
  },
  {
    name: "InputStatus",
    schema: chatInputStatusContract.get.responses[200],
    direction: "output",
  },
  {
    name: "ConnectComputerRequest",
    domain: "remote-devices",
    schema: nodeTunnelContract.connectV3.body,
    direction: "input",
  },
  {
    name: "ComputerConnection",
    domain: "remote-devices",
    schema: nodeTunnelContract.connectV3.responses[200],
    direction: "output",
  },
  {
    name: "ComputerStreamRequest",
    domain: "remote-devices",
    schema: nodeTunnelContract.authorizeStream.body,
    direction: "input",
  },
  {
    name: "ComputerStreamGrant",
    domain: "remote-devices",
    schema: nodeTunnelContract.authorizeStream.responses[200],
    direction: "output",
  },
  {
    name: "RemoteDeviceDirectoryDevicesItemConnectionsItemKind",
    domain: "remote-devices",
    schema: directoryDevice.shape.connections.element.shape.kind,
    direction: "output",
    reusableOutput: true,
  },
  {
    name: "RemoteDeviceDirectoryDevicesItemSharing",
    domain: "remote-devices",
    schema: directoryDevice.shape.sharing.unwrap(),
    direction: "output",
    reusableOutput: true,
  },
  {
    name: "RemoteDeviceDirectoryDevicesItemServicesItem",
    domain: "remote-devices",
    schema: directoryDevice.shape.services.unwrap().element,
    direction: "output",
    reusableOutput: true,
  },
  {
    name: "RemoteDeviceDirectoryDevicesItemSoftware",
    domain: "remote-devices",
    schema: directoryDevice.shape.software.unwrap(),
    direction: "output",
    reusableOutput: true,
  },
  {
    name: "RemoteDeviceDirectoryDevicesItemResourcePolicy",
    domain: "remote-devices",
    schema: directoryDevice.shape.resourcePolicy.unwrap(),
    direction: "output",
    reusableOutput: true,
  },
  {
    name: "RemoteDeviceDirectoryDevicesItem",
    domain: "remote-devices",
    schema: directoryDevice,
    direction: "output",
    reusableOutput: true,
  },
  {
    name: "RemoteDeviceSyncPage",
    domain: "remote-devices",
    schema: remoteDeviceSyncContract.read.responses[200],
    direction: "output",
  },
  {
    name: "RemoteDeviceDirectory",
    domain: "remote-devices",
    schema: remoteDevicesContract.list.responses[200],
    direction: "output",
  },
  {
    name: "RemoteDeviceReleases",
    domain: "remote-devices",
    schema: remoteDevicesContract.releases.responses[200],
    direction: "output",
  },
  {
    name: "UpdateRemoteDeviceRequest",
    domain: "remote-devices",
    schema: remoteDevicesContract.update.body,
    direction: "input",
  },
  {
    name: "RenameRemoteDeviceRequest",
    domain: "remote-devices",
    schema: remoteDevicesContract.rename.body,
    direction: "input",
  },
  {
    name: "SetRemoteDeviceSharingRequest",
    domain: "remote-devices",
    schema: remoteDevicesContract.setSharing.body,
    direction: "input",
  },
  {
    name: "ApproveRemoteBatchRequest",
    domain: "remote-devices",
    schema: remoteDevicesContract.approveBatch.body,
    direction: "input",
  },
  {
    name: "SetRemoteDeviceServiceAccessRequest",
    domain: "remote-devices",
    schema: remoteDevicesContract.setServiceAccess.body,
    direction: "input",
  },
  {
    name: "RemoteDevice",
    domain: "remote-devices",
    schema: remoteDevicesContract.rename.responses[200],
    direction: "output",
  },
  {
    name: "ComputerUseHostStatus",
    domain: "remote-devices",
    schema: computerUseHostsContract.get.responses[200],
    readSchema: computerUseHostsContract.get.responses[200].pick({
      id: true,
      displayName: true,
      appVersion: true,
      osVersion: true,
      status: true,
      lastSeenAt: true,
    }),
    direction: "output",
  },
  {
    name: "NodeTunnelKeys",
    domain: "remote-devices",
    schema: nodeTunnelContract.keys.responses[200],
    direction: "output",
  },
  {
    name: "RegisterNodeHostRequest",
    domain: "remote-devices",
    schema: deviceNodeContract.register.body,
    direction: "input",
  },
  {
    name: "NodeHostRegistration",
    domain: "remote-devices",
    schema: deviceNodeContract.register.responses[200],
    direction: "output",
  },
  {
    name: "SyncNodeHostStateRequest",
    domain: "remote-devices",
    schema: deviceNodeContract.state.body,
    direction: "input",
  },
  {
    name: "NodeHostState",
    domain: "remote-devices",
    schema: deviceNodeContract.state.responses[200],
    direction: "output",
  },
  {
    name: "NodeHostEndpointRequest",
    domain: "remote-devices",
    schema: deviceNodeContract.realtimeToken.body,
    direction: "input",
  },
  {
    name: "NodeHostRealtimeToken",
    domain: "remote-devices",
    schema: deviceNodeContract.realtimeToken.responses[200],
    direction: "output",
  },
  {
    name: "NodeHostV3AccessRequest",
    domain: "remote-devices",
    schema: computerUseSessionHostsContract.v3Access.body,
    direction: "input",
  },
  {
    name: "NodeHostV3Access",
    domain: "remote-devices",
    schema: computerUseSessionHostsContract.v3Access.responses[200],
    direction: "output",
  },
  {
    name: "NodeHostStopResponse",
    domain: "remote-devices",
    schema: deviceNodeContract.unregister.responses[200],
    direction: "output",
  },
  {
    name: "OrgMembers",
    schema: orgMembersContract.members.responses[200],
    readSchema: orgMembersContract.members.responses[200].pick({
      members: true,
    }),
    direction: "output",
  },
  {
    name: "RunsQueue",
    schema: runsQueueContract.getQueue.responses[200],
    direction: "output",
  },
  {
    name: "OnboardingStatus",
    schema: onboardingStatusContract.getStatus.responses[200],
    direction: "output",
  },
  {
    domain: "settings",
    name: "PersonalInstructions",
    schema: instructionsContract.get.responses[200],
    direction: "output",
  },
  {
    domain: "settings",
    name: "UpdateInstructionsRequest",
    schema: instructionsContract.update.body,
    direction: "input",
  },
  {
    name: "ReverificationStatus",
    schema: orgContract.reverification.responses[200],
    direction: "output",
  },
  {
    name: "Organization",
    schema: orgContract.get.responses[200],
    direction: "output",
  },
  {
    domain: "settings",
    name: "UserPreferences",
    schema: userPreferencesContract.get.responses[200],
    direction: "output",
  },
  {
    domain: "settings",
    name: "InitializePreferencesRequest",
    schema: userPreferencesContract.initialize.body,
    direction: "input",
  },
  {
    domain: "settings",
    name: "UpdatePreferencesRequest",
    schema: userPreferencesContract.update.body,
    direction: "input",
  },
  {
    name: "ApiError",
    domain: "common",
    schema: apiErrorSchema,
    direction: "output",
  },
  {
    name: "AndroidUpgradeRequired",
    domain: "common",
    schema: androidUpgradeRequiredSchema,
    direction: "output",
  },
  ...chatReadBindings.map(({ response, route }) => {
    return {
      name: response,
      schema: route.responses[200]!,
      direction: "output" as const,
    };
  }),
  ...historyReadBindings.map(({ response, route }) => {
    return {
      name: response,
      schema: route.responses[200]!,
      direction: "output" as const,
    };
  }),
  {
    name: "RawHistoryRow",
    schema: chatEventRowSchema,
    direction: "output",
    representation: "raw-object",
  },
  {
    name: "ChatArchive",
    schema: chatThreadSnapshotArchiveSchema,
    direction: "input",
  },
  {
    name: "ProjectArchive",
    schema: projectSnapshotArchiveSchema,
    direction: "input",
  },
];
