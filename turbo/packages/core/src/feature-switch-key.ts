/**
 * Feature switch keys
 *
 * Defines all available feature switch identifiers.
 */
export enum FeatureSwitchKey {
  DeveloperTaskOnboarding = "developerTaskOnboarding",
  WorkflowAsSkills = "workflowAsSkills",
  UnifiedBuildHome = "unifiedBuildHome",
  SessionRestore = "sessionRestore",
  LocalCodingAgents = "localCodingAgents",
  WorkspaceMode = "workspaceMode",
  CustomShortcuts = "customShortcuts",
  ThreadRecents = "threadRecents",
  RealtimeDrafts = "realtimeDrafts",
  ArtifactThreePointTiming = "_artifactThreePointTimingV2",
  ArtifactUploadFormat = "_artifactUploadFormat",
  DriveUploadReview = "driveUploadReview",
  ArtifactOpenInGoogleDrive = "artifactOpenInGoogleDrive",
  ArtifactMentionRanking = "artifactMentionRanking",
  QwenImage35 = "qwenImage35",
  ApprovalPresentation = "approvalPresentation",
  ImageModelGuidance = "imageModelGuidance",
  ChallengeTemplates = "challengeTemplates",
  DesktopWebChat = "desktopWebChat",
  SandboxPeerServices = "sandboxPeerServices",
  DesktopComputers = "desktopComputers",
  OkouChromeExtension = "okouChromeExtension",
  OkouAnimatedAvatar = "okouAnimatedAvatar",
  Dummy = "_dummy",
  ChromeWebStoreOAuth = "chromeWebStoreOAuth",
  ConnectorApiProxy = "connectorApiProxy",
  DocuSignConnector = "docusignConnector",
  GooglePostmasterConnector = "googlePostmasterConnector",
  PayPalConnector = "payPalConnector",
  RampConnector = "rampConnector",
  SpotifyConnector = "spotifyConnector",
  OkouDebug = "_debug",
  Banking = "banking",
  Lab = "_lab",
  TestOauthConnector = "_testOauthConnector",
  GmailFilterScope = "_gmailFilterScope",
  GoogleOAuthRemediation = "_googleOAuthRemediation",
  GoogleCalendarOAuthRemediation = "_googleCalendarOAuthRemediation",
  GoogleContactsOAuthRemediation = "_googleContactsOAuthRemediation",
  RealAgentInPreview = "_realAgentInPreview",
  FeishuIntegration = "_feishuIntegration",
  TeamsFileConnector = "_teamsFileConnector",
  LarkIntegration = "larkIntegration",
  WechatIntegration = "wechatIntegration",
  GeminiAntigravity = "geminiAntigravity",
  GrokSubscription = "_grokSubscription",
  SubscriptionLinkingEntry = "subscriptionLinkingEntry",
  SlashActions = "slashActions",
  HideChatReplyAvatar = "hideChatReplyAvatar",
  ChatExternalLinkCopy = "chatExternalLinkCopy",
  CollapseLongUserMessages = "collapseLongUserMessages",
  ChatReplyNameLine = "chatReplyNameLine",
  CloudBrowserPanel = "cloudBrowserPanel",
  UsageSubscriptionTokens = "usageSubscriptionTokens",
  SubscriptionUsageReminder = "subscriptionUsageReminder",
  ChatForms = "chatForms",
  ChatMediaQuote = "chatMediaQuote",
  ImagePreviewMode = "imagePreviewMode",
  ChatRunActivity = "chatRunActivity",
  RunEstimate = "runEstimate",
  FullBleedPresentationPreview = "fullBleedPresentationPreview",
  ComposerRoundControls = "composerRoundControls",
  IosComposerTemplates = "iosComposerTemplates",
}

// Keep the new OAuth entry point and agent policy on the same rollout as
// the corresponding legacy connection until the service joins the shared one.
export function googleRemediationSwitch(source?: string): FeatureSwitchKey {
  switch (source) {
    case "google-calendar":
    case "google-workspace-calendar-mcp": {
      return FeatureSwitchKey.GoogleCalendarOAuthRemediation;
    }
    case "google-contacts":
    case "google-workspace-people-mcp": {
      return FeatureSwitchKey.GoogleContactsOAuthRemediation;
    }
    default: {
      return FeatureSwitchKey.GoogleOAuthRemediation;
    }
  }
}
