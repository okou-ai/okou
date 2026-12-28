/**
 * Feature switch keys
 *
 * Defines all available feature switch identifiers.
 */
export enum FeatureSwitchKey {
  DeveloperOnboarding = "developerOnboarding",
  SessionRestore = "sessionRestore",
  LocalCodingAgents = "localCodingAgents",
  WorkspaceComputers = "workspaceComputers",
  WorkspacePanelShortcut = "workspacePanelShortcut",
  KeepPanelOnNavigation = "keepPanelOnNavigation",
  SmoothMailDraftExpansion = "smoothMailDraftExpansion",
  ComposerVoiceOnly = "composerVoiceOnly",
  RealtimeDrafts = "realtimeDrafts",
  ForYouReflection = "forYouReflection",
  ArtifactThreePointTiming = "_artifactThreePointTimingV2",
  HostedSiteAccountSwitch = "hostedSiteAccountSwitch",
  ArtifactUploadFormat = "_artifactUploadFormat",
  ImageModelGuidance = "imageModelGuidance",
  ImageGenerationNativeCopy = "imageGenerationNativeCopy",
  ComposerImageCategories = "composerImageCategories",
  HolidayTemplates = "holidayTemplates",
  NewYear = "newyear",
  ComposerWebsiteCategories = "composerWebsiteCategories",
  DesktopWebChat = "desktopWebChat",
  DesktopOnboarding = "desktopOnboarding",
  DesktopComputers = "desktopComputers",
  RemoteAgentSessions = "remoteAgentSessions",
  OkouChromeExtension = "okouChromeExtension",
  OkouAnimatedAvatar = "okouAnimatedAvatar",
  Dummy = "_dummy",
  AppStoreConnect = "appStoreConnect",
  ChromeWebStoreOAuth = "chromeWebStoreOAuth",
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
  GoogleDriveOAuthRemediation = "_googleDriveOAuthRemediation",
  GoogleSlidesOAuthRemediation = "_googleSlidesOAuthRemediation",
  ZoomConnector = "zoomConnector",
  RealAgentInPreview = "_realAgentInPreview",
  FeishuIntegration = "_feishuIntegration",
  LarkIntegration = "larkIntegration",
  WechatIntegration = "wechatIntegration",
  GeminiAntigravity = "_geminiAntigravity",
  SubscriptionLinkingEntry = "subscriptionLinkingEntry",
  SlashActions = "slashActions",
  ChatReplyModelAvatar = "chatReplyModelAvatar",
  HideChatReplyAvatar = "hideChatReplyAvatar",
  ChatExternalLinkCopy = "chatExternalLinkCopy",
  CollapseLongUserMessages = "collapseLongUserMessages",
  ChatReplyNameLine = "chatReplyNameLine",
  UnarchiveIntegrationReplies = "unarchiveIntegrationReplies",
  CloudBrowserPanel = "cloudBrowserPanel",
  PresentationTemplatePage = "presentationTemplatePage",
  PresentationColorThemes = "presentationColorThemes",
  UsageSubscriptionTokens = "usageSubscriptionTokens",
  ChatForms = "chatForms",
  ProjectGitStatus = "projectGitStatus",
  ChatMediaQuote = "chatMediaQuote",
  ChatMediaGallery = "chatMediaGallery",
  ImagePanelThumbnails = "imagePanelThumbnails",
  ImagePreviewMode = "imagePreviewMode",
  ChatRunActivity = "chatRunActivity",
  RunEstimate = "runEstimate",
  FullBleedPresentationPreview = "fullBleedPresentationPreview",
}

// Use the same rollout for a service's OAuth entry point and its agent policy.
// Graduate one service at a time by removing its cases from this mapping.
export function googleRemediationSwitch(source?: string): FeatureSwitchKey {
  switch (source) {
    case "google-drive":
    case "google-workspace-drive-mcp": {
      return FeatureSwitchKey.GoogleDriveOAuthRemediation;
    }
    case "google-slides":
    case "google-workspace-slides-mcp": {
      return FeatureSwitchKey.GoogleSlidesOAuthRemediation;
    }
    default: {
      return FeatureSwitchKey.GoogleOAuthRemediation;
    }
  }
}
