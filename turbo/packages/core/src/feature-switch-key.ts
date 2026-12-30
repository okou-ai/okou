/**
 * Feature switch keys
 *
 * Defines all available feature switch identifiers.
 */
export enum FeatureSwitchKey {
  DeveloperOnboarding = "developerOnboarding",
  UnifiedBuildHome = "unifiedBuildHome",
  SessionRestore = "sessionRestore",
  LocalCodingAgents = "localCodingAgents",
  KeepPanelOnNavigation = "keepPanelOnNavigation",
  WorkspaceSidebar = "workspaceSidebar",
  WorkspacePanelToggle = "workspacePanelToggle",
  ThreadRecents = "threadRecents",
  SmoothMailDraftExpansion = "smoothMailDraftExpansion",
  ComposerVoiceOnly = "composerVoiceOnly",
  RealtimeDrafts = "realtimeDrafts",
  ArtifactThreePointTiming = "_artifactThreePointTimingV2",
  ArtifactUploadFormat = "_artifactUploadFormat",
  ArtifactOpenInGoogleDrive = "artifactOpenInGoogleDrive",
  ImageModelGuidance = "imageModelGuidance",
  ComposerImageCategories = "composerImageCategories",
  ChallengeTemplates = "challengeTemplates",
  HolidayTemplates = "holidayTemplates",
  NewYear = "newyear",
  ComposerWebsiteCategories = "composerWebsiteCategories",
  DesktopWebChat = "desktopWebChat",
  DesktopComputers = "desktopComputers",
  RemoteAgentSessions = "remoteAgentSessions",
  OkouChromeExtension = "okouChromeExtension",
  OkouAnimatedAvatar = "okouAnimatedAvatar",
  Dummy = "_dummy",
  AppStoreConnect = "appStoreConnect",
  ChromeWebStoreOAuth = "chromeWebStoreOAuth",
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
  GoogleDriveOAuthRemediation = "_googleDriveOAuthRemediation",
  GoogleSlidesOAuthRemediation = "_googleSlidesOAuthRemediation",
  GoogleDocsOAuthRemediation = "_googleDocsOAuthRemediation",
  GoogleSheetsOAuthRemediation = "_googleSheetsOAuthRemediation",
  ZoomConnector = "zoomConnector",
  RealAgentInPreview = "_realAgentInPreview",
  FeishuIntegration = "_feishuIntegration",
  LarkIntegration = "larkIntegration",
  WechatIntegration = "wechatIntegration",
  GeminiAntigravity = "_geminiAntigravity",
  SubscriptionLinkingEntry = "subscriptionLinkingEntry",
  SlashActions = "slashActions",
  HideChatReplyAvatar = "hideChatReplyAvatar",
  ChatExternalLinkCopy = "chatExternalLinkCopy",
  CollapseLongUserMessages = "collapseLongUserMessages",
  ChatReplyNameLine = "chatReplyNameLine",
  CloudBrowserPanel = "cloudBrowserPanel",
  PresentationTemplatePage = "presentationTemplatePage",
  PresentationColorThemes = "presentationColorThemes",
  UsageSubscriptionTokens = "usageSubscriptionTokens",
  ChatForms = "chatForms",
  ChatMediaQuote = "chatMediaQuote",
  ChatMediaGallery = "chatMediaGallery",
  ImagePanelThumbnails = "imagePanelThumbnails",
  ImagePreviewMode = "imagePreviewMode",
  ChatRunActivity = "chatRunActivity",
  RunEstimate = "runEstimate",
  FullBleedPresentationPreview = "fullBleedPresentationPreview",
  ComposerRoundControls = "composerRoundControls",
  IosComposerTemplates = "iosComposerTemplates",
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
    case "google-docs":
    case "google-workspace-docs-mcp": {
      return FeatureSwitchKey.GoogleDocsOAuthRemediation;
    }
    case "google-sheets":
    case "google-workspace-sheets-mcp": {
      return FeatureSwitchKey.GoogleSheetsOAuthRemediation;
    }
    default: {
      return FeatureSwitchKey.GoogleOAuthRemediation;
    }
  }
}
