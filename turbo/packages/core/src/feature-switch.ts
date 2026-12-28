/**
 * Feature switch system
 *
 * Provides centralized feature flag management with user-identity based defaults
 * and per-user/org overrides. User IDs are stored as FNV-1a hashes to avoid
 * exposing plain-text identifiers in source code.
 *
 * Feature switches control default rollout only — never access restriction.
 * Every registered switch can be toggled by any user through overrides
 * (`POST /api/feature-switches` / Lab), and once enabled, any user can use the
 * feature. "Staff-only" in this registry only means enabled by default for
 * `STAFF_ORG_ID_HASHES` (`enabled: false` + `enabledOrgIdHashes: STAFF_ORG_ID_HASHES`),
 * not locking external users out. Do not add audience-restricted override fields
 * or extra `isStaffOrg()` gates on features controlled by a feature switch.
 */

import { FeatureSwitchKey } from "./feature-switch-key";
import {
  EXTERNAL_BETA_BATCH_1_ORG_ID_HASHES,
  STAFF_ORG_ID_FINGERPRINTS,
  STAFF_ORG_ID_HASHES,
  fnv1a,
} from "./identity-hash";

export interface FeatureSwitch {
  readonly maintainer: string;
  readonly description: string;
  readonly enabled: boolean;
  readonly enabledUserHashes?: readonly string[];
  readonly enabledOrgIdHashes?: readonly string[];
}

export interface FeatureSwitchMetadata {
  readonly maintainer: string;
  readonly description: string;
  readonly rolloutStage: FeatureSwitchRolloutStage;
}

export type FeatureSwitchRolloutStage =
  "released" | "beta" | "alpha" | "internal";

export interface FeatureSwitchContext {
  readonly userId?: string;
  readonly orgId?: string;
  readonly overrides?: Partial<Record<FeatureSwitchKey, boolean>>;
}

/**
 * Registry of all feature switches
 */
const FEATURE_SWITCHES: Record<FeatureSwitchKey, FeatureSwitch> = {
  [FeatureSwitchKey.DeveloperOnboarding]: {
    maintainer: "ming@okou.ai",
    description:
      "Offer subscription and local computer setup on the developer onboarding link.",
    enabled: true,
  },
  [FeatureSwitchKey.ForYouReflection]: {
    maintainer: "ethan@okou.ai",
    description:
      "With Proactive Suggestions on, let Okou write a personal reflection from Memory and show it when you finish For You.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.SessionRestore]: {
    maintainer: "liangyou@okou.ai",
    description:
      "Download the previous CLI session from a backup when the Runner cannot reuse it locally.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.LocalCodingAgents]: {
    maintainer: "ethan@okou.ai",
    description: "Open local coding agent sessions in the computer panel.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.WorkspaceComputers]: {
    maintainer: "ethan@okou.ai",
    description:
      "Separate remote devices from cloud computer usage and manage capacity in workspace settings.",
    enabled: true,
  },
  [FeatureSwitchKey.WorkspacePanelShortcut]: {
    maintainer: "ethan@okou.ai",
    description:
      "Collapse and restore the workspace panel with Command or Ctrl + Shift + B.",
    enabled: true,
  },
  [FeatureSwitchKey.KeepPanelOnNavigation]: {
    maintainer: "ethan@okou.ai",
    description: "Keep the side panel open when switching chats or pages.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.SmoothMailDraftExpansion]: {
    maintainer: "bingjie@okou.ai",
    description:
      "Wait for each email draft to load before expanding its row in a batch.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.ComposerVoiceOnly]: {
    maintainer: "ethan@okou.ai",
    description:
      "Keep recordings as audio and hide transcription in the chat composer.",
    enabled: false,
  },
  [FeatureSwitchKey.RealtimeDrafts]: {
    maintainer: "ethan@okou.ai",
    description: "Sync chat drafts across devices while typing.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.ImageModelGuidance]: {
    maintainer: "bingjie@okou.ai",
    description:
      "Show a short description of what each image model is suited for in the picker.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.ImageGenerationNativeCopy]: {
    maintainer: "bingjie@okou.ai",
    description:
      "Clarify native subscription fallback and off-state copy for built-in image generation in Settings and the composer picker.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.ComposerImageCategories]: {
    maintainer: "bingjie@okou.ai",
    description:
      "Browse posters, illustrations and custom image templates by category in the composer.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.HolidayTemplates]: {
    maintainer: "bingjie@okou.ai",
    description: "Open Christmas templates from the Create card.",
    enabled: true,
  },
  [FeatureSwitchKey.NewYear]: {
    maintainer: "bingjie@okou.ai",
    description: "Open New Year templates from the Create card.",
    enabled: true,
  },
  [FeatureSwitchKey.ComposerWebsiteCategories]: {
    maintainer: "bingjie@okou.ai",
    description:
      "Filter website examples by purpose, search them, and autoplay muted previews on visible cards.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.ChatForms]: {
    maintainer: "bingjie@okou.ai",
    description: "Let agents create inline forms and option cards in chat.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.ProjectGitStatus]: {
    maintainer: "ethan@okou.ai",
    description:
      "Show Git status under local projects and a shortcut to review changes in the chat header.",
    enabled: true,
  },
  [FeatureSwitchKey.ChatMediaQuote]: {
    maintainer: "bingjie@okou.ai",
    description: "Quote images and website cards in chat replies.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.ChatMediaGallery]: {
    maintainer: "yuma@okou.ai",
    description:
      "Show images and videos in place with a thumbnail gallery in chat replies.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.ImagePanelThumbnails]: {
    maintainer: "bingjie@okou.ai",
    description:
      "Select images from a thumbnail strip in the chat preview panel.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.ImagePreviewMode]: {
    maintainer: "ming@okou.ai",
    description:
      "Open chat images in a dialog or the sidebar and remember the last view.",
    enabled: false,
    enabledUserHashes: ["3723789b"],
  },
  [FeatureSwitchKey.ChatRunActivity]: {
    maintainer: "ethan@okou.ai",
    description:
      "Show live plans and subagent progress in the thinking popover, plus tasks and resources beside wide chats.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.RunEstimate]: {
    maintainer: "bingjie@okou.ai",
    description:
      "Show estimated time and credits while an Okou Auto artifact task runs.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.ArtifactThreePointTiming]: {
    maintainer: "bingjie@okou.ai",
    description:
      "Record versioned research, generation, and authenticated completion observations in Axiom.",
    enabled: true,
  },
  [FeatureSwitchKey.HostedSiteAccountSwitch]: {
    maintainer: "yuma@okou.ai",
    description:
      "Choose an account already signed in to this browser when a website denies access.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.ArtifactUploadFormat]: {
    maintainer: "bingjie@okou.ai",
    description:
      "Include file format and run identifiers in request logs for newly uploaded agent artifacts.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.TemplateUsage]: {
    maintainer: "bingjie@okou.ai",
    description: "Send committed template usage to PostHog.",
    enabled: true,
  },
  [FeatureSwitchKey.DesktopWebChat]: {
    maintainer: "lancy@okou.ai",
    description:
      "Open chat as the main Mac window and manage this Mac in Computer.",
    enabled: false,
  },
  [FeatureSwitchKey.DesktopOnboarding]: {
    maintainer: "lancy@okou.ai",
    description:
      "Connect a subscription and open a local project during Mac setup.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.DesktopComputers]: {
    maintainer: "lancy@okou.ai",
    description:
      "View and control other computers from the Computers tab in Okou Desktop.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.OkouChromeExtension]: {
    maintainer: "lancy@okou.ai",
    description:
      "Use Chrome profiles on a Mac through Okou Desktop with Computer Control.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.OkouAnimatedAvatar]: {
    maintainer: "tongx@okou.ai",
    description:
      "Draw Okou's avatar with the animated design-system avatar everywhere the default artwork appears.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.MarkdownHtmlPreview]: {
    maintainer: "bingjie@okou.ai",
    description:
      "Render static HTML, CSS, and SVG blocks in chat replies and Markdown reports, including PDF exports.",
    enabled: true,
  },
  [FeatureSwitchKey.FullBleedPresentationPreview]: {
    maintainer: "bingjie@okou.ai",
    description:
      "Fill the available preview area with Office presentation slides on shared pages and preview dialogs.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.SlashActions]: {
    maintainer: "tongx@okou.ai",
    description:
      "Lead the composer's slash menu with chat actions, and open Workflows and action settings as second-level lists.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.ChatReplyModelAvatar]: {
    maintainer: "ethan@okou.ai",
    description:
      "Show third-party logos on replies and model names beside the timer during and after each run.",
    enabled: true,
  },
  [FeatureSwitchKey.HideChatReplyAvatar]: {
    maintainer: "ethan@okou.ai",
    description: "Hide Okou’s avatar in chat replies on Web, iOS and Android.",
    enabled: false,
  },
  [FeatureSwitchKey.ChatExternalLinkCopy]: {
    maintainer: "bingjie@okou.ai",
    description:
      "Copy the destination of an external link in a chat reply on hover or keyboard focus.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.CollapseLongUserMessages]: {
    maintainer: "bingjie@okou.ai",
    description:
      "Collapse long messages you send in chat and expand them to read the full text.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.ChatReplyNameLine]: {
    maintainer: "tongx@okou.ai",
    description:
      "Open each chat reply with the agent's avatar and name inside the reading column, and pick messages to share from a checkbox column beside them.",
    enabled: false,
  },
  [FeatureSwitchKey.UnarchiveIntegrationReplies]: {
    maintainer: "yuma@okou.ai",
    description:
      "Bring archived chats back to the chat list when Okou replies through an integration. Muted chats stay archived.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.CloudBrowserPanel]: {
    maintainer: "tongx@okou.ai",
    description:
      "Show who is in control with Take over and Hand back, use a floating loading status instead of the permanent footer, and refine the start button.",
    enabled: false,
  },
  [FeatureSwitchKey.PresentationTemplatePage]: {
    maintainer: "tongx@okou.ai",
    description:
      "Open Create as a full page above the composer. Click a template to preview it or use the corner button to apply it.",
    enabled: true,
  },
  [FeatureSwitchKey.PresentationColorSwatches]: {
    maintainer: "bingjie@okou.ai",
    description:
      "Preview a presentation template by clicking its color swatches.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.PresentationColorThemeSync]: {
    maintainer: "bingjie@okou.ai",
    description:
      "Remember confirmed presentation color themes in local storage and sync template card covers, swatches, and direct selection.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.SubscriptionLinkingEntry]: {
    maintainer: "tongx@okou.ai",
    description:
      "Expose personal subscription linking in the composer model slot and the account menu.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.Dummy]: {
    maintainer: "ethan@okou.ai",
    description: "Test-only feature switch for flag system validation",
    enabled: true,
  },
  [FeatureSwitchKey.DocuSignConnector]: {
    maintainer: "yuma@okou.ai",
    description: "Enable the DocuSign e-signature connector",
    enabled: false,
  },
  [FeatureSwitchKey.AppStoreConnect]: {
    maintainer: "lancy@okou.ai",
    description:
      "Manage Apple app listings, TestFlight builds, reviews and releases.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.ChromeWebStoreOAuth]: {
    maintainer: "lancy@okou.ai",
    description: "Sign in with Google to manage Chrome Web Store extensions.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.PayPalConnector]: {
    maintainer: "yuma@okou.ai",
    description: "Enable the PayPal payments connector",
    enabled: false,
  },
  [FeatureSwitchKey.RampConnector]: {
    maintainer: "yuma@okou.ai",
    description: "Enable the Ramp spend management connector",
    enabled: false,
  },
  [FeatureSwitchKey.SpotifyConnector]: {
    maintainer: "yuma@okou.ai",
    description: "Enable the Spotify connector integration",
    enabled: false,
  },
  [FeatureSwitchKey.OkouDebug]: {
    maintainer: "ethan@okou.ai",
    description:
      "Reveal activity debug surfaces, activity log navigation, appended system prompts, Debug preferences, and Desktop Developer Tools. Debug preferences let members enable diagnostic logs for a limited time.",
    enabled: false,
  },
  [FeatureSwitchKey.Banking]: {
    maintainer: "yuma@okou.ai",
    description:
      "Enable the managed banking gateway and banking:read OKOU_TOKEN capability for Finicity-backed accounts, balances, and transactions.",
    enabled: false,
  },
  [FeatureSwitchKey.Lab]: {
    maintainer: "ethan@okou.ai",
    description: "Show the Lab page for viewing feature rollout stages",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.TestOauthConnector]: {
    maintainer: "liangyou@okou.ai",
    description:
      "Enable the test-oauth connector, a synthetic OAuth 2.0 provider used only for automated tests. Off in prod.",
    enabled: false,
  },
  [FeatureSwitchKey.GmailMcpConnector]: {
    maintainer: "yuma@okou.ai",
    description: "Connect Gmail through Google's official MCP server.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.GmailFilterScope]: {
    maintainer: "yuma@okou.ai",
    description:
      "Request filter access when connecting or reconnecting Gmail or Gmail MCP.",
    enabled: false,
  },
  [FeatureSwitchKey.GoogleOAuthRemediation]: {
    maintainer: "yuma@okou.ai",
    description:
      "Require Google's official MCP tools for Gmail agent actions only.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.ZoomConnector]: {
    maintainer: "yuma@okou.ai",
    description:
      "Enable the Zoom connector (OAuth 2.0) for meetings, past participants, and cloud recordings access",
    enabled: false,
  },
  [FeatureSwitchKey.RealAgentInPreview]: {
    maintainer: "ethan@okou.ai",
    description:
      "Send preview chat runs through real agent CLIs instead of preview mock runners.",
    enabled: false,
  },
  [FeatureSwitchKey.GeminiAntigravity]: {
    maintainer: "lancy@okou.ai",
    description: "Allow adding a personal Google AI subscription.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.LarkIntegration]: {
    maintainer: "yuma@okou.ai",
    description: "Enable Lark bot setup, account connections, and messaging.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.WechatIntegration]: {
    maintainer: "yuma@okou.ai",
    description:
      "Connect WeChat by QR code and chat with Okou in direct messages.",
    enabled: false,
    enabledOrgIdHashes: [...STAFF_ORG_ID_HASHES, "3043664c"],
  },
  [FeatureSwitchKey.FeishuIntegration]: {
    maintainer: "yuma@okou.ai",
    description:
      "Show the Feishu direct-message integration and Works page entry point.",
    enabled: false,
  },
  [FeatureSwitchKey.UsageSubscriptionTokens]: {
    maintainer: "ethan@okou.ai",
    description:
      "Rename Credit usage to Usage and show personal subscription token usage charts.",
    enabled: false,
    enabledOrgIdHashes: [
      ...STAFF_ORG_ID_HASHES,
      ...EXTERNAL_BETA_BATCH_1_ORG_ID_HASHES,
    ],
  },
};

interface ResolvedHashes {
  readonly userHash?: string;
  readonly orgIdHash?: string;
}

function evaluateSwitch(fs: FeatureSwitch, hashes: ResolvedHashes): boolean {
  if (fs.enabled) return true;
  if (hashes.userHash && fs.enabledUserHashes?.includes(hashes.userHash))
    return true;
  if (hashes.orgIdHash && fs.enabledOrgIdHashes?.includes(hashes.orgIdHash))
    return true;
  return false;
}

/**
 * Evaluate all feature switches at once for the given context.
 *
 * Computes identity hashes once and checks all switches synchronously.
 */
export function getAllFeatureStates(
  ctx?: FeatureSwitchContext,
): Record<FeatureSwitchKey, boolean> {
  const switches = Object.values(FEATURE_SWITCHES);
  const hashes: ResolvedHashes = {
    userHash:
      ctx?.userId &&
      switches.some((s) => {
        return s.enabledUserHashes?.length;
      })
        ? fnv1a(ctx.userId)
        : undefined,
    orgIdHash:
      ctx?.orgId &&
      switches.some((s) => {
        return s.enabledOrgIdHashes?.length;
      })
        ? fnv1a(ctx.orgId)
        : undefined,
  };

  const result = {} as Record<FeatureSwitchKey, boolean>;
  for (const key of Object.values(FeatureSwitchKey)) {
    result[key] = evaluateSwitch(FEATURE_SWITCHES[key], hashes);
  }

  if (ctx?.overrides) {
    for (const [key, value] of Object.entries(ctx.overrides)) {
      if (key in FEATURE_SWITCHES && value !== undefined) {
        result[key as FeatureSwitchKey] = value;
      }
    }
  }

  return result;
}

/**
 * Return the description for every feature switch.
 */
export function getFeatureSwitchDescriptions(): Record<
  FeatureSwitchKey,
  string | undefined
> {
  const result = {} as Record<FeatureSwitchKey, string | undefined>;
  for (const key of Object.values(FeatureSwitchKey)) {
    result[key] = FEATURE_SWITCHES[key].description;
  }
  return result;
}

function getFeatureSwitchRolloutStage(
  key: FeatureSwitchKey,
  featureSwitch: FeatureSwitch,
): FeatureSwitchRolloutStage {
  if (key.startsWith("_")) {
    return "internal";
  }
  if (featureSwitch.enabled) {
    return "released";
  }
  if (
    featureSwitch.enabledOrgIdHashes?.some((hash) => {
      return STAFF_ORG_ID_HASHES.includes(hash);
    })
  ) {
    return "beta";
  }
  return "alpha";
}

/** SQL can match the registry's staff rollout using PostgreSQL's native SHA-256. */
export function staffRolloutFingerprints(key: FeatureSwitchKey) {
  const hashes = FEATURE_SWITCHES[key].enabledOrgIdHashes;
  return STAFF_ORG_ID_FINGERPRINTS.filter(({ hash }) => {
    return hashes?.includes(hash);
  }).map(({ sha256 }) => {
    return sha256;
  });
}

/**
 * Return display metadata for every feature switch.
 */
export function getFeatureSwitchMetadata(): Record<
  FeatureSwitchKey,
  FeatureSwitchMetadata
> {
  const result = {} as Record<FeatureSwitchKey, FeatureSwitchMetadata>;
  for (const key of Object.values(FeatureSwitchKey)) {
    const featureSwitch = FEATURE_SWITCHES[key];
    result[key] = {
      maintainer: featureSwitch.maintainer,
      description: featureSwitch.description,
      rolloutStage: getFeatureSwitchRolloutStage(key, featureSwitch),
    };
  }
  return result;
}

/** Keep overrides for currently registered feature switches. */
export function filterFeatureSwitchOverrides(
  switches: Record<string, boolean>,
): Record<string, boolean> {
  const filtered: Record<string, boolean> = {};
  for (const [key, value] of Object.entries(switches)) {
    if (key in FEATURE_SWITCHES) {
      filtered[key] = value;
    }
  }
  return filtered;
}

/**
 * Check if a feature is enabled for the given context.
 *
 * `ctx` is required so callers must pass identity (userId/orgId) or an
 * explicit `{}`. A switch gated by `enabledUserHashes` / `enabledOrgIdHashes`
 * silently returns `false` when ctx omits identity, which has caused bugs.
 * Client-side callers should read the platform `featureSwitches$` signal
 * instead — it reads the server-evaluated enabled keys.
 */
export function isFeatureEnabled(
  key: FeatureSwitchKey,
  ctx: FeatureSwitchContext,
): boolean {
  const override = ctx.overrides?.[key];
  if (override !== undefined) {
    return override;
  }

  const featureSwitch = FEATURE_SWITCHES[key];
  if (featureSwitch.enabled) {
    return true;
  }
  if (ctx.userId && featureSwitch.enabledUserHashes?.length) {
    if (featureSwitch.enabledUserHashes.includes(fnv1a(ctx.userId)))
      return true;
  }
  if (ctx.orgId && featureSwitch.enabledOrgIdHashes?.length) {
    if (featureSwitch.enabledOrgIdHashes.includes(fnv1a(ctx.orgId)))
      return true;
  }
  return false;
}
