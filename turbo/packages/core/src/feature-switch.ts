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
import { STAFF_ORG_ID_HASHES, fnv1a } from "./identity-hash";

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
  [FeatureSwitchKey.ChannelAppDownloads]: {
    maintainer: "yuma@okou.ai",
    description: "Show the iOS and macOS app download entries in Channels.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.AuditEvents]: {
    maintainer: "yuma@okou.ai",
    description:
      "Review your connector and remote device audit history in the current workspace.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.ComposerPlaceholder]: {
    maintainer: "bingjie@okou.ai",
    description: "Show a default prompt in the empty web chat composer.",
    enabled: true,
  },
  [FeatureSwitchKey.ComposerImageModelPicker]: {
    maintainer: "bingjie@okou.ai",
    description:
      "Choose the default image generation model from the chat composer.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.ComposerTrayCategories]: {
    maintainer: "bingjie@okou.ai",
    description:
      "Drop the composer tray's capability tabs: Create and Workflow show their kinds as tabs only when opened as a whole, document templates browse by category, and website examples by purpose.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.ComposerVoiceMessages]: {
    maintainer: "ethan@okou.ai",
    description:
      "Use recordings as chat attachments instead of dictation for everyone in this workspace.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.RemoteSharing]: {
    maintainer: "ethan@okou.ai",
    description:
      "Share standalone nodes with workspace members and manage per-member access.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.WebTerminal]: {
    maintainer: "ethan@okou.ai",
    description:
      "Open persistent local shells on computers you own or that are shared with you.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.NodeOwnerAccess]: {
    maintainer: "ethan@okou.ai",
    description:
      "Let owners connect to their computers and inspect live resources independently of agent permissions.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.NodeWebRtc]: {
    maintainer: "ethan@okou.ai",
    description:
      "Race a direct WebRTC connection with Pipe for authorized node tunnels.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.RemoteServicePermissions]: {
    maintainer: "ethan@okou.ai",
    description:
      "Manage computer permissions separately for each remote service.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.RemoteHostStatus]: {
    maintainer: "ethan@okou.ai",
    description:
      "Show computer availability and Ably latency in Remote access.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.BrowserRemoteDesktop]: {
    maintainer: "ethan@okou.ai",
    description:
      "View and control the desktop of an approved computer from the browser.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.LiveAgentContext]: {
    maintainer: "ethan@okou.ai",
    description:
      "Show tokens, generation speed and context beside the thinking indicator during a run. Requires Sandbox nodes.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.SandboxNode]: {
    maintainer: "ethan@okou.ai",
    description:
      "Register this Sandbox as a node with an Agent service and selected local ports.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.MarkdownTableReader]: {
    maintainer: "ethan@okou.ai",
    description:
      "Expand wide Markdown tables into a dialog that can also show them as nested bullet lists.",
    enabled: true,
  },
  [FeatureSwitchKey.ArtifactThreePointTiming]: {
    maintainer: "bingjie@okou.ai",
    description:
      "Record versioned research, generation, and authenticated completion observations in Axiom.",
    enabled: true,
  },
  [FeatureSwitchKey.PhoneUse]: {
    maintainer: "lancy@okou.ai",
    description: "Internal cloud-controlled iOS device automation.",
    enabled: false,
  },
  [FeatureSwitchKey.ChatConnectionsSidebar]: {
    maintainer: "ethan@okou.ai",
    description: "Manage connectors and remote devices in the chat sidebar.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.MailBatchSend]: {
    maintainer: "bingjie@okou.ai",
    description: "Review and send multiple email drafts in one card.",
    enabled: false,
    enabledUserHashes: ["032a75d8"],
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.MailBounceStatus]: {
    maintainer: "bingjie@okou.ai",
    description: "Check emails sent through Gmail for bounced recipients.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.McpFormElicitation]: {
    maintainer: "liangyou@okou.ai",
    description: "Answer MCP tool forms in chat or on a standalone page.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.PresentationDeliveryActions]: {
    maintainer: "bingjie@okou.ai",
    description:
      "Show follow-up actions on delivered PowerPoint presentations.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.ChatResponseFeedback]: {
    maintainer: "bingjie@okou.ai",
    description:
      "Rate assistant responses and save optional feedback in your chats.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.ChatFollowupV2]: {
    maintainer: "ethan@okou.ai",
    description:
      "Use tail-preserving context extraction, structured turn signals, explicit none suppression, and JSON-schema output for chat follow-up suggestions.",
    enabled: true,
  },
  [FeatureSwitchKey.ChatThreadFork]: {
    maintainer: "ethan@okou.ai",
    description:
      "Start a new chat from a conversation menu or a specific reply.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.HideEmptyForYou]: {
    maintainer: "ethan@okou.ai",
    description: "Show For you in the chat list only when the feed has cards.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.ChatListAllFilter]: {
    maintainer: "ethan@okou.ai",
    description:
      "Show unarchived chats by default and include archived Projects and chats in All.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.ProjectArchive]: {
    maintainer: "ethan@okou.ai",
    description: "Archive and restore Projects from their row menu.",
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
      "Render static HTML, CSS, and SVG blocks in Markdown reports and preserve them in PDF exports.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.MarkdownFootnotes]: {
    maintainer: "bingjie@okou.ai",
    description:
      "Render Markdown footnote references and definitions in chats, document previews, and PDF exports.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.ArtifactLinkHoverCard]: {
    maintainer: "ethan@okou.ai",
    description:
      "Show an upward hover card with quick preview, copy, share, and download actions on chat artifact links.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.ChatDirectDownloadUnsupportedFiles]: {
    maintainer: "ethan@okou.ai",
    description:
      "Download unsupported chat files and ZIP archives directly on click instead of opening the sidebar.",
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
  [FeatureSwitchKey.ChatReplyNameLine]: {
    maintainer: "tongx@okou.ai",
    description:
      "Open each chat reply with the agent's avatar and name inside the reading column, and pick messages to share from a checkbox column beside them.",
    enabled: false,
  },
  [FeatureSwitchKey.CloudBrowserPanel]: {
    maintainer: "tongx@okou.ai",
    description:
      "Show who is in control with Take over and Hand back, use a floating loading status instead of the permanent footer, and refine the start button.",
    enabled: false,
  },
  [FeatureSwitchKey.ToolsSettingsCards]: {
    maintainer: "ming@okou.ai",
    description:
      "Show Settings > Tools as two-column connector-style cards, with the image model as a pill on the image generation card.",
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
      "Reveal activity debug surfaces, activity log navigation, appended system prompts, Debug preferences, and Desktop Developer Tools. New runs stream every agent event for diagnostics.",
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
  [FeatureSwitchKey.CodexSubscriptionUltrafast]: {
    maintainer: "ethan@okou.ai",
    description: "Offer Ultrafast on supported personal Codex routes.",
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
  [FeatureSwitchKey.WhatsappIntegration]: {
    maintainer: "yuma@okou.ai",
    description:
      "Connect WhatsApp to Okou through the shared AgentPhone number.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.LarkOfficialBot]: {
    maintainer: "yuma@okou.ai",
    description: "Connect to the Okou Official Lark bot.",
    enabled: false,
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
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
    enabledOrgIdHashes: STAFF_ORG_ID_HASHES,
  },
  [FeatureSwitchKey.StrictModelProviderFirewall]: {
    maintainer: "ethan@okou.ai",
    description:
      "Restrict Codex and Antigravity sandbox proxy rules to minimal runtime endpoint allowlists.",
    enabled: true,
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
