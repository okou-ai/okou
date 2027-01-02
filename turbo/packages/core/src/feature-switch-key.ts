/**
 * Feature switch keys
 *
 * Defines all available feature switch identifiers.
 */
export enum FeatureSwitchKey {
  DeveloperTaskOnboarding = "developerTaskOnboarding",
  WorkflowAsSkills = "workflowAsSkills",
  SessionRestore = "sessionRestore",
  WorkspaceMode = "workspaceMode",
  ThreadRecents = "threadRecents",
  ArtifactThreePointTiming = "_artifactThreePointTimingV2",
  DriveUploadReview = "driveUploadReview",
  ArtifactOpenInGoogleDrive = "artifactOpenInGoogleDrive",
  ArtifactMentionRanking = "artifactMentionRanking",
  ImageModelGuidance = "imageModelGuidance",
  DesktopWebChat = "desktopWebChat",
  DesktopComputers = "desktopComputers",
  DesktopApprovalPopup = "desktopApprovalPopup",
  OkouChromeExtension = "okouChromeExtension",
  OkouAnimatedAvatar = "okouAnimatedAvatar",
  Dummy = "_dummy",
  ChromeWebStoreOAuth = "chromeWebStoreOAuth",
  ConnectorApiProxy = "connectorApiProxy",
  DocuSignConnector = "docusignConnector",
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
  GrokSubscription = "_grokSubscription",
  SubscriptionLinkingEntry = "subscriptionLinkingEntry",
  SlashActions = "slashActions",
  HideChatReplyAvatar = "hideChatReplyAvatar",
  ChatExternalLinkCopy = "chatExternalLinkCopy",
  CollapseLongUserMessages = "collapseLongUserMessages",
  ChatReplyNameLine = "chatReplyNameLine",
  CloudBrowserPanel = "cloudBrowserPanel",
  UsageSubscriptionTokens = "usageSubscriptionTokens",
  ChatForms = "chatForms",
  ChatMediaQuote = "chatMediaQuote",
  ChatRunActivity = "chatRunActivity",
  RunEstimate = "runEstimate",
  FullBleedPresentationPreview = "fullBleedPresentationPreview",
  ComposerRoundControls = "composerRoundControls",
  IosComposerTemplates = "iosComposerTemplates",
  RootRecording = "rootRecording",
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
