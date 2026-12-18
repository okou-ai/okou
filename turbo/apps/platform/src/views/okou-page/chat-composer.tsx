import { AmbientPreview } from "./ambient-preview.tsx";
import { computersEnabled$ } from "../../signals/computers.ts";
import { useGoogleDrivePickerMenuItem } from "./google-drive-picker-menu.tsx";
import { ChatConnectorAccountDialogs } from "./chat-connector-account-dialogs.tsx";
import { authenticatedSessionKey$ } from "../../signals/auth.ts";
import { ComposerRemoteDevicesMenu } from "./composer-remote-devices.tsx";
import { useBuiltinTemplateCatalog } from "./use-builtin-template-catalog.ts";
import type { BuiltinTemplateCatalog } from "../../signals/external/builtin-template-catalog.ts";

import { formatChatEffort } from "./components/chat-effort-controls.tsx";
import { ConnectorPermissionsDialog } from "./components/settings/connector-permissions-dialog.tsx";
import { DocumentTemplatePreviewPage } from "./document-template-preview-page.tsx";

import type {
  ComposerVoiceInputStatus,
  ComposerVoicePendingAction,
} from "../../signals/okou-page/composer-voice-input.ts";
import { MAX_VOICE_MESSAGE_SAMPLES } from "../../signals/external/voice-draft-store.ts";
import type { VoiceLevelSample } from "../../signals/voice-io/voice-draft-capture.ts";
import { VOICE_DRAFT_PCM_SAMPLE_RATE } from "../../signals/voice-io/voice-draft-pcm.ts";
import {
  startComposerSubmission,
  useComposerActions,
  useComposerPrimaryAction,
  type ComposerActions,
} from "./composer-actions.ts";
import {
  ComposerAddMenu,
  type ComposerAddMenuGroup,
} from "./composer-add-menu.tsx";
import {
  useComposerConnectorActions,
  type ComposerConnectorActions,
} from "./composer-connector-actions.ts";
import { ComposerTaskControls } from "./composer-create.tsx";
import { ComposerTools } from "./composer-tools.tsx";
import { useComposerCapabilities } from "./composer-capabilities.ts";
import { Collapsible } from "@base-ui/react/collapsible";
import { ComposerProjectRow } from "../projects/composer-project-picker.tsx";
import {
  ComposerProjectControl,
  useComposerProjectMenuItem,
} from "../projects/composer-project.tsx";
import { useCustomTemplateRecommendations } from "./use-custom-template-recommendations.ts";
import { ComposerTemplateSuggestion } from "./composer-template-suggestion.tsx";
// TODO(#8609): split large components to comply with max-lines-per-function (128)
// oxlint-disable max-lines-per-function
import type {
  GenerationTemplateRequest,
  UserMessageDocument,
} from "@okouai/api-contracts/contracts/chat-threads";
import type { PublicConnectorCatalogDiscoveryResponse } from "@okouai/api-contracts/contracts/connector-catalog";
import type { CustomConnectorResponse } from "@okouai/api-contracts/contracts/custom-connectors";
import type { UserTemplateKind } from "@okouai/api-contracts/contracts/user-templates";
import type { BuiltinPresentationTemplateItem as PresentationTemplateItem } from "@okouai/api-contracts/contracts/builtin-templates";
import { r2ImageTransformUrl } from "@okouai/core/r2-image-transform";
import {
  TabsContent,
  ElapsedTime,
  getShortcutLabel,
  ScrollArea,
  ScrollBar,
} from "@okouai/ui";
import { Button } from "@okouai/ui/components/ui/button";
import { Card, CardContent } from "@okouai/ui/components/ui/card";
import {
  Dialog,
  DialogContent,
  DialogHeader,
  DialogTitle,
} from "@okouai/ui/components/ui/dialog";
import {
  Popover,
  PopoverContent,
  PopoverTrigger,
} from "@okouai/ui/components/ui/popover";
import { toast } from "@okouai/ui/components/ui/sonner";
import {
  Tooltip,
  TooltipContent,
  TooltipProvider,
  TooltipTrigger,
} from "@okouai/ui/components/ui/tooltip";
import { cn } from "@okouai/ui/lib/utils";
import {
  useGet,
  useLastLoadable,
  useLastResolved,
  useLoadable,
  useSet,
} from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import {
  AlertTriangle,
  ArrowUp,
  AudioLines,
  Bolt,
  ChevronDown,
  ListClock,
  Download,
  Image as ImageIcon,
  Loader2,
  Mic,
  Paperclip,
  Plug,
  Plus,
  Square,
  Trash2,
  X,
} from "lucide-react";
import type {
  KeyboardEvent as ReactKeyboardEvent,
  ReactNode,
  RefCallback,
} from "react";
import { useTranslation } from "react-i18next";
import { i18n } from "../../i18n/index.ts";
import { MAX_ATTACHMENT_UPLOAD_BYTES } from "@okouai/core/upload-limits";
import {
  COMPOSER_VOICE_INPUT_ARIA_KEY_SHORTCUTS,
  COMPOSER_VOICE_INPUT_SHORTCUT,
} from "../../lib/composer-voice-input-shortcut.ts";
import { ensurePushSubscription$ } from "../../lib/push-notifications.ts";
import type { PlatformConnectorCatalogStatusItem } from "../../signals/connector-domain.ts";
import { withConnectorCompletion } from "../../signals/external/connectors.ts";
import {
  updateUserModelPreference$,
  userModels$,
} from "../../signals/external/user-models.ts";
import { isAutoSelectedModel } from "@okouai/core/auto-run-model";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";
import type { RestorableAttachment } from "../../signals/okou-page/chat-draft.ts";
import { readChatMessageFromClipboard } from "../../signals/okou-page/clipboard.ts";
import type {
  ComposerPendingEvent,
  ComposerPrimaryAction,
  ComposerSignals,
} from "../../signals/okou-page/composer-signals.ts";
import { OKOU_DESKTOP_DOWNLOAD_URL } from "../../signals/okou-page/computer-use-hosts.ts";
import { resolveDefaultModelSelection } from "../../signals/okou-page/model-default-selection.ts";
import { preferredChatReasoningEffort } from "../../signals/okou-page/model-reasoning-effort.ts";
import {
  DOCUMENT_TEMPLATE_IMPORT_ACCEPT,
  PRESENTATION_TEMPLATE_IMPORT_ACCEPT,
  IMAGE_TEMPLATE_IMPORT_ACCEPT,
  importPresentationTemplateDeck$,
} from "../../signals/okou-page/presentation-template-import.ts";
import {
  defaultBuiltinConnectorAccountOptions,
  defaultCustomConnectorAccountOptions,
  type DefaultConnectorAccountMutationOptions,
  type CustomConnectorAccountMutationOptions,
} from "../../signals/okou-page/settings/connector-account-dialogs.ts";
import { connectCustomConnectorAuthorizationAndContinue$ } from "../../signals/okou-page/settings/connector-connect-continuation.ts";

import type { ComposerTemplateAttachment } from "../../signals/okou-page/tiptap-workflow-composer.ts";
import { shouldUseUserMessage } from "../../signals/okou-page/user-message-document-codec.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { pastedTextFile$ } from "../../signals/pasted-text.ts";
import { rootSignal$ } from "../../signals/root-signal.ts";
import { sendMode$ } from "../../signals/send-mode.ts";
import { openSkillImportDialog$ } from "../../signals/skill-import/skill-import-dialog.ts";
import { Reason, detach } from "../../signals/utils.ts";
import { audioInputAvailable$ } from "../../signals/voice-io/voice-io-stt.ts";
import { IconTooltipButton } from "../components/icon-tooltip.tsx";
import {
  SubscriptionLinkingComposerMenu,
  useSubscriptionLinkingAvailable,
} from "./subscription-linking.tsx";
import {
  ATTACHMENT_REMOVE_BADGE_CLASS,
  AttachmentChips,
} from "./attachment-chips.tsx";
import { VoiceMessagePlayer } from "./voice-message-player.tsx";
import { ComposerModelPanel } from "./components/composer-model-panel.tsx";
import {
  selectedModelDisplayName,
  type ModelProviderSelection,
} from "./components/model-provider-picker.tsx";
import { ConnectModal } from "./components/settings/add-connection-dialog.tsx";
import { CustomConnectorConnectDialog } from "./components/settings/custom-connector-connect-dialog.tsx";

import type { ConnectorConnectHandlers } from "./components/settings/launch-connector-connect.ts";

import type { ComposerPasteEvent } from "./composer-input-types.ts";
import { ComposerNoticeTray } from "./composer-notice-tray.tsx";
import { CapabilityTrayBody } from "./capability-tray-body.tsx";
import {
  CATEGORY_FILTER_BODY,
  TemplateCategoryFilter,
} from "./template-category-filter.tsx";
import { TemplateCoverImage } from "./website-motion-preview.tsx";
import { bindAmbientClip$ } from "../../signals/okou-page/website-motion-preview.ts";
import { ComposerRail } from "./composer-rail.tsx";
import {
  TEMPLATE_CARD,
  TemplateCard,
  TemplateCardFace,
  templateCardSkeletons,
} from "./template-card.tsx";
import {
  ambientShowcase,
  defaultPresentationTemplateThemeId,
  hasPresentationTemplateThemes,
  lightPresentationCovers,
  presentationTemplateColorSystemId,
  toDocumentGenerationTemplate,
  toPresentationGenerationTemplate,
} from "./composer-template-catalog.ts";
import { ConnectorDirectoryDialog } from "./connector-directory-dialog.tsx";
import { CustomTemplatePreviewSlot } from "./custom-template-preview-slot.tsx";
import { ImageAnnotationEditor } from "./image-annotation-editor.tsx";
import { useComposerPaidToolNotice } from "./paid-tool-notice.tsx";
import { ComputerUseDownloadDialog } from "./computer-use-download-dialog.tsx";
import {
  contrastRatio,
  previewTextColorOn,
  safePreviewGround,
} from "./presentation-html-preview.ts";
import { SCROLL_FADE_Y_WHEN_OVERFLOWING } from "./scroll-fade.ts";
import {
  TEMPLATE_DETAIL_BODY,
  TEMPLATE_DETAIL_FOOTER,
  TEMPLATE_DETAIL_GRID,
  TEMPLATE_DETAIL_GRID_SINGLE_COLUMN,
  TEMPLATE_DETAIL_STAGE,
  TEMPLATE_DETAIL_STAGE_SINGLE_COLUMN,
  TemplateDetailFilmstrip,
  TemplateDetailSideColumn,
  TemplateDetailStageControls,
} from "./template-detail-layout.tsx";
import { TiptapWorkflowComposer } from "./tiptap-workflow-composer.tsx";
import { VoiceLevelWaveform } from "./voice-level-waveform.tsx";
import { ShimmerText } from "./shimmer-text.tsx";
import { WebsiteTemplatePreviewDialogSlot } from "./website-template-preview-dialog.tsx";

const COMPOSER_CONTROL_FOCUS_CLASS =
  "focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring focus-visible:ring-offset-2 focus-visible:ring-offset-background";

// ---------------------------------------------------------------------------
// Props
// ---------------------------------------------------------------------------

/**
 * `home` keeps the start page's two-line field wherever the composer sits.
 * `card` embeds the composer in a card row: the caret starts on the quote's left
 * edge, and a quote reserves one line for its note instead of a 96px field.
 */
export type ComposerLayout = "default" | "home" | "card";

interface ChatComposerProps {
  readonly signals: ComposerSignals;
  readonly showPendingItems?: boolean;
  readonly layout?: ComposerLayout;
  readonly discovery?: ReactNode;
}

interface ComposerTemplateSelection {
  readonly onChange: (value: GenerationTemplateRequest) => void;
}

interface ComposerSubmitBlocker {
  readonly message: string;
  readonly actionLabel: string;
  readonly onAction: () => void;
}

const TEMPLATE_CARD_PREVIEW_SIZE = { width: 480, height: 270 } as const;
const TEMPLATE_DETAIL_THUMBNAIL_PREVIEW_SIZE = {
  width: 224,
  height: 126,
} as const;
const PRESENTATION_GALLERY_PREVIEW_BASE_URL =
  "https://static.okou.io/web/assets/presentation-gallery/2026-07-04";
const PRESENTATION_GALLERY_PREVIEW_BASE_URL_OVERRIDES: Readonly<
  Record<string, string | undefined>
> = {
  chalkboard:
    "https://static.okou.io/web/assets/presentation-gallery/2026-12-16",
  "precision-minimal":
    "https://static.okou.io/web/assets/presentation-gallery/2026-12-16",
  "bold-signal":
    "https://static.okou.io/web/assets/presentation-gallery/2026-12-16",
  "editorial-luxury":
    "https://static.okou.io/web/assets/presentation-gallery/2026-12-16",
};
const SELECTED_TEMPLATE_CHIP_PREVIEW_SIZE = {
  width: 40,
  height: 40,
  fit: "cover",
} as const;
type TemplatePreviewImageSize = Parameters<typeof r2ImageTransformUrl>[1];

// ---------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------

// ---------------------------------------------------------------------------
// Pending automations — separate card stacked behind the composer with a
// vertical-only stagger. The composer card sits on top (z-10) and covers the
// strip's bottom edge so it reads as one tucked-behind queue layer.
// ---------------------------------------------------------------------------

function ComposerStripRow({
  text,
  onRemove,
}: {
  text: string;
  onRemove: () => void;
}) {
  const { t } = useTranslation();
  const itemAriaLabel = t(($) => {
    return $.chat.queue.pendingAutomationEvent;
  });
  const aboutAriaLabel = t(($) => {
    return $.chat.queue.aboutAutomationEvent;
  });
  const itemTitle = t(($) => {
    return $.chat.queue.automationEvent;
  });
  const itemDescription = t(($) => {
    return $.chat.queue.automationEventDescription;
  });
  return (
    <div
      role="listitem"
      aria-label={itemAriaLabel}
      className="group flex items-center gap-2 rounded-md pl-2 pr-1 py-1.5 text-sm text-muted-foreground transition-colors hover:bg-state-hover"
    >
      <Popover>
        <PopoverTrigger
          render={
            <button
              type="button"
              className="shrink-0 rounded-md p-1 text-emerald-800 transition-colors hover:bg-state-selected-hover focus-visible:bg-state-selected-hover focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
              aria-label={aboutAriaLabel}
            >
              <Bolt size={16} aria-hidden="true" />
            </button>
          }
        />
        <PopoverContent
          side="top"
          align="start"
          className="w-80 rounded-lg p-3"
        >
          <p className="text-xs font-semibold text-foreground">{itemTitle}</p>
          <p className="mt-1 text-xs text-muted-foreground">
            {itemDescription}
          </p>
          <div className="mt-2 max-h-48 overflow-y-auto whitespace-pre-wrap break-words rounded-md bg-muted/50 px-2.5 py-2 text-sm text-foreground">
            {text}
          </div>
        </PopoverContent>
      </Popover>
      <span className="min-w-0 flex-1 truncate">{text}</span>
      <IconTooltipButton
        type="button"
        className="shrink-0 rounded-lg p-1.5 text-muted-foreground/45 transition-colors hover:bg-state-selected-hover hover:text-sidebar-foreground focus-visible:bg-state-selected-hover focus-visible:text-sidebar-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
        onClick={onRemove}
        aria-label={t(($) => {
          return $.chat.queue.skipAutomationEvent;
        })}
      >
        <X size={16} />
      </IconTooltipButton>
    </div>
  );
}

function PendingItemsStrip({
  signals,
  picker,
}: {
  signals: ComposerSignals;
  picker: boolean;
}) {
  const { t } = useTranslation();
  const pendingEvents =
    useLastResolved(signals.queue.pendingEvents$) ??
    ([] satisfies readonly ComposerPendingEvent[]);
  const removeAutomationEvent = useSet(signals.queue.removeAutomationEvent$);
  const pageSignal = useGet(pageSignal$);
  if (pendingEvents.length === 0) {
    return null;
  }
  const eventLabel = t(
    ($) => {
      return $.chat.queue.event;
    },
    {
      count: pendingEvents.length,
    },
  );
  const label = t(
    ($) => {
      return $.chat.queue.itemsWaiting;
    },
    { items: eventLabel },
  );
  const list = (
    <div className="max-h-[200px] overflow-y-auto px-2 pt-1" role="list">
      {pendingEvents.map((item) => {
        return (
          <ComposerStripRow
            key={item.id}
            text={
              item.text ||
              t(($) => {
                return $.chat.queue.automationEvent;
              })
            }
            onRemove={() => {
              detach(
                removeAutomationEvent(item.id, pageSignal),
                Reason.DomCallback,
              );
            }}
          />
        );
      })}
    </div>
  );
  if (!picker) {
    return (
      <div className="relative z-0 mx-5 -mb-6 overflow-hidden rounded-xl bg-gray-50 pb-7 dark:bg-gray-100">
        <div className="px-5 pt-3 pb-2">
          <p className="text-sm text-muted-foreground">{label}</p>
        </div>
        {list}
      </div>
    );
  }
  return (
    <Collapsible.Root className="relative mx-3 -mb-6 min-w-0 rounded-2xl bg-gray-50 pb-6 dark:bg-gray-100">
      <Collapsible.Panel className="border-b border-divider pb-1">
        {list}
      </Collapsible.Panel>
      <div className="flex min-w-0 items-center gap-1 px-2 py-1">
        <Collapsible.Trigger
          render={<Button variant="quiet" size="sm" />}
          aria-label={label}
          className="group ml-auto shrink-0 gap-1 text-muted-foreground"
        >
          <ListClock aria-hidden />
          <span className="hidden composer-wide:inline">{label}</span>
          <span className="composer-wide:hidden">{pendingEvents.length}</span>
          <ChevronDown
            aria-hidden
            className="size-3 group-data-[panel-open]:rotate-180"
          />
        </Collapsible.Trigger>
      </div>
    </Collapsible.Root>
  );
}

// ---------------------------------------------------------------------------
// Connector sub-components
// ---------------------------------------------------------------------------

function presentationTemplateSlideCount(
  item: PresentationTemplateItem,
): number {
  return Math.max(item.slideCount, 1);
}

function presentationTemplateThemedCardPreviewSource(
  item: PresentationTemplateItem,
  theme: PresentationTemplateThemeOption | undefined,
): string {
  if (theme === undefined) {
    return item.cardPreviewImage;
  }
  return item.cardPreviewImagesByTheme[theme.id] ?? item.cardPreviewImage;
}

function presentationTemplateCoverImage(
  item: PresentationTemplateItem,
  theme?: PresentationTemplateThemeOption,
  size: TemplatePreviewImageSize = TEMPLATE_CARD_PREVIEW_SIZE,
): string {
  return r2ImageTransformUrl(
    presentationTemplateThemedCardPreviewSource(item, theme),
    size,
  );
}

function presentationTemplateGallerySlideUrl(
  item: PresentationTemplateItem,
  index: number,
): string {
  const safeIndex = Math.max(
    0,
    Math.min(index, presentationTemplateSlideCount(item) - 1),
  );
  const slideNumber = String(safeIndex + 1).padStart(3, "0");
  const baseUrl =
    PRESENTATION_GALLERY_PREVIEW_BASE_URL_OVERRIDES[item.slug] ??
    PRESENTATION_GALLERY_PREVIEW_BASE_URL;
  return `${baseUrl}/${item.slug}/slide-${slideNumber}.webp`;
}

function presentationTemplateDetailSlideImageSource(
  item: PresentationTemplateItem,
  index: number,
  theme: PresentationTemplateThemeOption | undefined,
  htmlPreviewFailed: boolean,
): string {
  if (index === 0) {
    return presentationTemplateThemedCardPreviewSource(item, theme);
  }
  if (htmlPreviewFailed) {
    return presentationTemplateGallerySlideUrl(item, index);
  }
  return (
    item.previewImages[index] ??
    presentationTemplateGallerySlideUrl(item, index)
  );
}

interface PresentationTemplateThemeOption {
  readonly id: string;
  readonly group: "multi-accent" | "single-accent";
  readonly colors: readonly [
    bg: string,
    surface: string,
    ink: string,
    inkSoft: string,
    accent: string,
    support1: string,
    support2: string,
    support3: string,
    placeholder: string,
  ];
}

const PRESENTATION_TEMPLATE_THEME_OPTIONS = [
  {
    id: "prism",
    group: "multi-accent",
    colors: [
      "#FFFFFF",
      "#F7F7FA",
      "#1A1726",
      "#5C5870",
      "#7257E6",
      "#FF6B4A",
      "#AEE63E",
      "#3FA9F5",
      "#ECECF2",
    ],
  },
  {
    id: "carnival",
    group: "multi-accent",
    colors: [
      "#FFFDF7",
      "#FFFFFF",
      "#221C14",
      "#5E564A",
      "#FF7A1A",
      "#E5388E",
      "#F5B73E",
      "#1FB6A6",
      "#EFEADF",
    ],
  },
  {
    id: "pop-art",
    group: "multi-accent",
    colors: [
      "#111016",
      "#1B1A22",
      "#F4F2FA",
      "#A09CB0",
      "#3D7BFF",
      "#FF3D9A",
      "#C6FF4A",
      "#FF7A1A",
      "#26242E",
    ],
  },
  {
    id: "warm-sand",
    group: "single-accent",
    colors: [
      "#FFFDF8",
      "#FFFFFF",
      "#262626",
      "#5A5A5A",
      "#F19B3A",
      "#8DACE5",
      "#DDB8D9",
      "#516049",
      "#ECECEC",
    ],
  },
  {
    id: "bauhaus-primary",
    group: "single-accent",
    colors: [
      "#F5F1E6",
      "#FFFFFF",
      "#1A1A1A",
      "#4A4A4A",
      "#E63327",
      "#2C5BD6",
      "#F2B705",
      "#1A1A1A",
      "#E2DDD0",
    ],
  },
  {
    id: "nordic-frost",
    group: "single-accent",
    colors: [
      "#FBFCFD",
      "#FFFFFF",
      "#1F2933",
      "#5B6B7B",
      "#3E8EDE",
      "#7BC6C9",
      "#B8C4D0",
      "#1F2933",
      "#E8EDF1",
    ],
  },
  {
    id: "forest-editorial",
    group: "single-accent",
    colors: [
      "#F7F6F1",
      "#FFFFFF",
      "#1E2B22",
      "#4F5C52",
      "#5B7553",
      "#C97B4A",
      "#E4DFD0",
      "#1E2B22",
      "#E6E8E1",
    ],
  },
  {
    id: "coral-studio",
    group: "single-accent",
    colors: [
      "#FFF9F6",
      "#FFFFFF",
      "#3A2A26",
      "#6E5B55",
      "#FF6F5E",
      "#FFB199",
      "#2BB3A3",
      "#3A2A26",
      "#F0E7E2",
    ],
  },
  {
    id: "slate-corporate",
    group: "single-accent",
    colors: [
      "#FFFFFF",
      "#F6F8FB",
      "#16243B",
      "#5A6678",
      "#2F5BD0",
      "#6E8BB8",
      "#F0A03A",
      "#16243B",
      "#E9EDF3",
    ],
  },
  {
    id: "terracotta-clay",
    group: "single-accent",
    colors: [
      "#FBF4EC",
      "#FFFFFF",
      "#3B2A20",
      "#6B5546",
      "#C36A3F",
      "#D9A441",
      "#7A7A52",
      "#EAD9C6",
      "#ECE0D2",
    ],
  },
  {
    id: "berry-pop",
    group: "single-accent",
    colors: [
      "#FFFAFC",
      "#FFFFFF",
      "#2E1A2C",
      "#6A5566",
      "#D63A8E",
      "#8E5BD0",
      "#F4B8D4",
      "#2E1A2C",
      "#F0E6EC",
    ],
  },
  {
    id: "citrus-fresh",
    group: "single-accent",
    colors: [
      "#FFFFFB",
      "#FFFFFF",
      "#232318",
      "#5C5C4E",
      "#FF8A1E",
      "#FFD23E",
      "#8FB339",
      "#4FA3A3",
      "#EDEDE3",
    ],
  },
  {
    id: "mauve-dusk",
    group: "single-accent",
    colors: [
      "#FAF7FB",
      "#FFFFFF",
      "#2B2533",
      "#635B70",
      "#9C7BB8",
      "#8AA0C9",
      "#E0B6C9",
      "#2B2533",
      "#ECE7F0",
    ],
  },
  {
    id: "mono-ink",
    group: "single-accent",
    colors: [
      "#FFFFFF",
      "#FAFAFA",
      "#0A0A0A",
      "#6B6B6B",
      "#E5392E",
      "#0A0A0A",
      "#BFBFBF",
      "#0A0A0A",
      "#EEEEEE",
    ],
  },
  {
    id: "sunset-maroon",
    group: "single-accent",
    colors: [
      "#FFF7F2",
      "#FFFFFF",
      "#3A1F22",
      "#6E4A4C",
      "#F26B3A",
      "#E0457B",
      "#F2A93B",
      "#3A1F22",
      "#F0E2DA",
    ],
  },
  {
    id: "mint-tech",
    group: "single-accent",
    colors: [
      "#FBFFFD",
      "#FFFFFF",
      "#1B2A26",
      "#56655F",
      "#16B981",
      "#4FA3E0",
      "#9AE6C8",
      "#3A4A45",
      "#E6F0EB",
    ],
  },
  {
    id: "midnight-mono",
    group: "single-accent",
    colors: [
      "#121316",
      "#1C1E22",
      "#F2F2F0",
      "#A0A3A8",
      "#C6FF4A",
      "#6B7280",
      "#3A3D44",
      "#C6FF4A",
      "#2A2C31",
    ],
  },
  {
    id: "ocean-deep",
    group: "single-accent",
    colors: [
      "#0E2A33",
      "#143840",
      "#EAF6F4",
      "#9DB8B8",
      "#38C7B4",
      "#5A93A8",
      "#1F4A52",
      "#38C7B4",
      "#1B454E",
    ],
  },
  {
    id: "gold-luxe",
    group: "single-accent",
    colors: [
      "#16140F",
      "#211E16",
      "#F3EEE2",
      "#ADA48E",
      "#C9A24B",
      "#8A6E3A",
      "#3A352A",
      "#C9A24B",
      "#2A271E",
    ],
  },
] as const satisfies readonly PresentationTemplateThemeOption[];

type PresentationTemplateTheme =
  (typeof PRESENTATION_TEMPLATE_THEME_OPTIONS)[number];

const PRESENTATION_TEMPLATE_THEME_NAMES = {
  "bauhaus-primary": () => {
    return i18n.t(($) => {
      return $.artifacts.templates.themeNames.bauhausPrimary;
    });
  },
  "berry-pop": () => {
    return i18n.t(($) => {
      return $.artifacts.templates.themeNames.berryPop;
    });
  },
  carnival: () => {
    return i18n.t(($) => {
      return $.artifacts.templates.themeNames.carnival;
    });
  },
  "citrus-fresh": () => {
    return i18n.t(($) => {
      return $.artifacts.templates.themeNames.citrusFresh;
    });
  },
  "coral-studio": () => {
    return i18n.t(($) => {
      return $.artifacts.templates.themeNames.coralStudio;
    });
  },
  "forest-editorial": () => {
    return i18n.t(($) => {
      return $.artifacts.templates.themeNames.forestEditorial;
    });
  },
  "gold-luxe": () => {
    return i18n.t(($) => {
      return $.artifacts.templates.themeNames.goldLuxe;
    });
  },
  "mauve-dusk": () => {
    return i18n.t(($) => {
      return $.artifacts.templates.themeNames.mauveDusk;
    });
  },
  "midnight-mono": () => {
    return i18n.t(($) => {
      return $.artifacts.templates.themeNames.midnightMono;
    });
  },
  "mint-tech": () => {
    return i18n.t(($) => {
      return $.artifacts.templates.themeNames.mintTech;
    });
  },
  "mono-ink": () => {
    return i18n.t(($) => {
      return $.artifacts.templates.themeNames.monoInk;
    });
  },
  "nordic-frost": () => {
    return i18n.t(($) => {
      return $.artifacts.templates.themeNames.nordicFrost;
    });
  },
  "ocean-deep": () => {
    return i18n.t(($) => {
      return $.artifacts.templates.themeNames.oceanDeep;
    });
  },
  "pop-art": () => {
    return i18n.t(($) => {
      return $.artifacts.templates.themeNames.popArt;
    });
  },
  prism: () => {
    return i18n.t(($) => {
      return $.artifacts.templates.themeNames.prism;
    });
  },
  "slate-corporate": () => {
    return i18n.t(($) => {
      return $.artifacts.templates.themeNames.slateCorporate;
    });
  },
  "sunset-maroon": () => {
    return i18n.t(($) => {
      return $.artifacts.templates.themeNames.sunsetMaroon;
    });
  },
  "terracotta-clay": () => {
    return i18n.t(($) => {
      return $.artifacts.templates.themeNames.terracottaClay;
    });
  },
  "warm-sand": () => {
    return i18n.t(($) => {
      return $.artifacts.templates.themeNames.warmSand;
    });
  },
} satisfies Record<PresentationTemplateTheme["id"], () => string>;

function presentationTemplateThemeName(
  theme: PresentationTemplateTheme,
): string {
  return PRESENTATION_TEMPLATE_THEME_NAMES[theme.id]();
}

function findPresentationTemplateTheme(
  themeId: string,
): PresentationTemplateTheme {
  return (
    PRESENTATION_TEMPLATE_THEME_OPTIONS.find((theme) => {
      return theme.id === themeId;
    }) ?? PRESENTATION_TEMPLATE_THEME_OPTIONS[0]!
  );
}

function presentationTemplateThemePreviewSwatches(
  theme: PresentationTemplateThemeOption,
): readonly { readonly color: string; readonly id: string }[] {
  const background = theme.colors[0];
  const accents = theme.colors.slice(4, 8);
  return [
    { id: "background", color: background },
    ...accents.slice(0, 3).map((accent, accentIndex) => {
      return { id: `accent-${accentIndex + 1}`, color: accent };
    }),
  ];
}

function isPresentationTemplateSupport2SwatchSlug(slug: string): boolean {
  return (
    slug === "playful-launch-presentation" ||
    slug === "crayon-learning-deck" ||
    slug === "mosaic-geometric-pitch"
  );
}

function presentationTemplateAccentSwatchColor(
  item: PresentationTemplateItem,
  theme: PresentationTemplateThemeOption,
): { readonly color: string; readonly id: string } {
  if (item.slug === "landing-consulting-deck") {
    return { id: "support-1", color: theme.colors[5] };
  }
  if (isPresentationTemplateSupport2SwatchSlug(item.slug)) {
    return { id: "support-2", color: theme.colors[6] };
  }
  return { id: "accent", color: theme.colors[4] };
}

function presentationTemplateThemeCss(
  theme: PresentationTemplateThemeOption,
): string {
  const [bg, surface, ink, soft, accent, s1, s2, s3, ph] = theme.colors;
  const accents = [accent, s1, s2, s3] as const;
  const accentVariables = accents
    .map((accent, index) => {
      const [ground, text] = safePreviewGround(accent);
      return `--g${index}:${ground};--t${index}:${text};`;
    })
    .join("");
  return `
    :root {
      --bg:${bg};
      --surface:${surface};
      --ink:${ink};
      --soft:${soft};
      --ph:${ph};
      --accent:${accent};
      --s1:${s1};
      --s2:${s2};
      --s3:${s3};
      --oa:${previewTextColorOn(accent)};
      --o1:${previewTextColorOn(s1)};
      --o2:${previewTextColorOn(s2)};
      --o3:${previewTextColorOn(s3)};
      --ka:${contrastRatio(accent, bg) >= 4.5 ? accent : ink};
      --kad:${contrastRatio(accent, ink) >= 4.5 ? accent : bg};
      --k1:${contrastRatio(s1, bg) >= 4.5 ? s1 : ink};
      --k2:${contrastRatio(s2, bg) >= 4.5 ? s2 : ink};
      --k3:${contrastRatio(s3, bg) >= 4.5 ? s3 : ink};
      ${accentVariables}
    }
    #sw {
      display: none !important;
    }
  `;
}

function startProgressiveTemplatePreviewImageLoad(
  lowResolutionImage: HTMLImageElement,
): void {
  const highResolutionImage =
    lowResolutionImage.parentElement?.querySelector<HTMLImageElement>(
      '[data-template-preview-image="high"]',
    );
  if (highResolutionImage === null || highResolutionImage === undefined) {
    return;
  }

  const highResolutionUrl = highResolutionImage.dataset.src;
  if (
    highResolutionUrl === undefined ||
    highResolutionImage.getAttribute("src") === highResolutionUrl
  ) {
    return;
  }
  delete highResolutionImage.dataset.loaded;
  highResolutionImage.src = highResolutionUrl;
}

function ProgressiveTemplatePreviewImage({
  dataTestId,
  highResolutionUrl,
  lowResolutionUrl,
}: {
  readonly dataTestId?: string;
  readonly highResolutionUrl: string;
  readonly lowResolutionUrl: string;
}) {
  const hasHighResolutionImage = lowResolutionUrl !== highResolutionUrl;
  const imageClassName =
    "pointer-events-none absolute inset-0 z-20 h-full w-full object-cover";

  return (
    <>
      <img
        src={lowResolutionUrl}
        alt=""
        aria-hidden="true"
        data-template-preview-image="low"
        data-testid={dataTestId}
        className={imageClassName}
        loading="eager"
        decoding="async"
        fetchPriority="high"
        onLoad={(event) => {
          if (hasHighResolutionImage) {
            startProgressiveTemplatePreviewImageLoad(event.currentTarget);
          }
        }}
        onError={(event) => {
          if (hasHighResolutionImage) {
            startProgressiveTemplatePreviewImageLoad(event.currentTarget);
          }
        }}
      />
      {hasHighResolutionImage ? (
        <img
          src={undefined}
          data-template-preview-image="high"
          data-src={highResolutionUrl}
          alt=""
          aria-hidden="true"
          className={cn(
            imageClassName,
            "opacity-0 transition-opacity duration-150 data-[loaded=true]:opacity-100",
          )}
          loading="eager"
          decoding="async"
          fetchPriority="high"
          onLoad={(event) => {
            const highResolutionImage = event.currentTarget;
            highResolutionImage.dataset.loaded = "true";
          }}
        />
      ) : null}
    </>
  );
}

function PresentationTemplateHtmlFrame({
  html,
  title,
  dataTestId,
  className,
  loading,
  frameRef,
  slideIndex,
}: {
  readonly html: string | null;
  readonly title: string;
  readonly dataTestId?: string;
  readonly className?: string;
  readonly loading?: "eager" | "lazy";
  readonly frameRef?: RefCallback<HTMLIFrameElement>;
  readonly slideIndex?: number;
}) {
  if (html === null) {
    return null;
  }
  return (
    <iframe
      key={html}
      ref={frameRef}
      title={title}
      data-testid={dataTestId}
      data-slide-index={slideIndex}
      srcDoc={html}
      sandbox="allow-same-origin"
      tabIndex={-1}
      loading={loading}
      className={cn(
        "pointer-events-none absolute inset-0 h-full w-full border-0 bg-background opacity-0 data-[loaded=true]:opacity-100",
        className,
      )}
      onLoad={(event) => {
        event.currentTarget.dataset.loaded = "true";
      }}
    />
  );
}

function templateDetailPreviewMatchesItem(
  preview: {
    readonly embedUrl: string;
    readonly slug: string;
  } | null,
  item: PresentationTemplateItem,
): boolean {
  return preview?.slug === item.slug && preview.embedUrl === item.embedUrl;
}

function TemplatePreviewPage({
  item,
  onSelect,
  signals,
}: {
  item: PresentationTemplateItem;
  onSelect: (item: PresentationTemplateItem, colorSystemId?: string) => void;
  signals: ComposerSignals;
}) {
  const { t } = useTranslation();
  const focusPreview = useSet(signals.template.focusTemplatePreviewRef$);
  const detailPreview = useGet(signals.template.openedTemplateSelection$);
  const template = useLoadable(signals.template.openedTemplate$);
  const slideDocuments = useLoadable(
    signals.template.openedTemplateSlideDocuments$,
  );
  const setFrameRef = useSet(signals.template.setOpenedTemplateFrameRef$);
  const activeSlideHasBeats = useGet(
    signals.template.openedTemplateActiveSlideHasBeats$,
  );
  const advanceBeat = useSet(signals.template.advanceOpenedTemplateBeat$);
  const setTheme = useSet(signals.template.setPresentationTemplateTheme$);
  const selectDetailPreview = useSet(signals.template.selectOpenedTemplate$);
  const visibleDetailPreview = templateDetailPreviewMatchesItem(
    detailPreview,
    item,
  )
    ? detailPreview
    : null;
  const hasThemes = hasPresentationTemplateThemes(item);
  const selectedThemeId =
    visibleDetailPreview?.themeId ?? defaultPresentationTemplateThemeId(item);
  const selectedTheme = hasThemes
    ? findPresentationTemplateTheme(selectedThemeId)
    : undefined;
  const selectedThemeCss = selectedTheme
    ? presentationTemplateThemeCss(selectedTheme)
    : "";
  const loadedTemplate =
    template.state === "hasData" && template.data?.item.slug === item.slug
      ? template.data
      : null;
  const detailSlideCount =
    loadedTemplate?.draft.slides.length ?? presentationTemplateSlideCount(item);
  const activeSlideIndex = Math.min(
    visibleDetailPreview?.index ?? 0,
    detailSlideCount - 1,
  );
  const htmlPreviewFailed =
    template.state === "hasError" || slideDocuments.state === "hasError";
  const documents =
    slideDocuments.state === "hasData" ? slideDocuments.data : null;
  const detailImageSource = presentationTemplateDetailSlideImageSource(
    item,
    activeSlideIndex,
    selectedTheme,
    htmlPreviewFailed,
  );
  const detailLowResolutionImage = r2ImageTransformUrl(
    detailImageSource,
    TEMPLATE_DETAIL_THUMBNAIL_PREVIEW_SIZE,
  );
  const detailHighResolutionImage = detailImageSource;
  const selectDetailSlide = (index: number) => {
    selectDetailPreview({
      item,
      index: Math.max(0, Math.min(detailSlideCount - 1, index)),
      themeCss: selectedThemeCss,
      themeId: selectedTheme?.id ?? defaultPresentationTemplateThemeId(item),
    });
  };

  const selectDetailTheme = (theme: PresentationTemplateThemeOption) => {
    selectDetailPreview({
      item,
      index: activeSlideIndex,
      themeCss: presentationTemplateThemeCss(theme),
      themeId: theme.id,
    });
  };
  const handleDetailSlideKeyDown = (event: ReactKeyboardEvent<HTMLElement>) => {
    if (event.defaultPrevented) {
      return;
    }
    if (event.key === "ArrowLeft" && activeSlideIndex > 0) {
      event.preventDefault();
      selectDetailSlide(activeSlideIndex - 1);
    }
    if (event.key === "ArrowRight" && activeSlideIndex < detailSlideCount - 1) {
      event.preventDefault();
      selectDetailSlide(activeSlideIndex + 1);
    }
  };

  return (
    <>
      <DialogHeader
        data-presentation-template-detail-header=""
        className="flex h-[68px] shrink-0 justify-center px-6 pr-14 text-left duration-200 motion-reduce:animate-none"
      >
        <DialogTitle className="flex min-w-0 max-w-full items-center justify-start gap-1.5 text-left text-base leading-none">
          <span className="shrink-0 text-muted-foreground">
            {t(($) => {
              return $.artifacts.templates.template;
            })}
          </span>
          <span className="shrink-0 text-muted-foreground">/</span>
          <span className="block min-w-0 truncate leading-none">
            {item.title}
          </span>
        </DialogTitle>
      </DialogHeader>
      <div className={TEMPLATE_DETAIL_BODY}>
        <div
          className={
            hasThemes
              ? TEMPLATE_DETAIL_GRID
              : TEMPLATE_DETAIL_GRID_SINGLE_COLUMN
          }
        >
          <TemplateDetailStage
            title={item.title}
            singleColumn={!hasThemes}
            focusRef={focusPreview}
            frameRef={setFrameRef}
            activeSlideIndex={activeSlideIndex}
            slideCount={detailSlideCount}
            lowResolutionImage={detailLowResolutionImage}
            highResolutionImage={detailHighResolutionImage}
            documents={documents}
            hasBeats={activeSlideHasBeats}
            onAdvanceBeat={(delta) => {
              advanceBeat({ delta, slideCount: detailSlideCount });
            }}
            onChange={selectDetailSlide}
            onKeyDown={handleDetailSlideKeyDown}
          />
          <TemplateDetailFilmstrip
            slideCount={Math.min(detailSlideCount, 15)}
            activeSlideIndex={activeSlideIndex}
            onChange={selectDetailSlide}
            onKeyDown={handleDetailSlideKeyDown}
            renderThumbnail={(slideIndex) => {
              return (
                <>
                  <img
                    src={r2ImageTransformUrl(
                      presentationTemplateDetailSlideImageSource(
                        item,
                        slideIndex,
                        selectedTheme,
                        htmlPreviewFailed,
                      ),
                      TEMPLATE_DETAIL_THUMBNAIL_PREVIEW_SIZE,
                    )}
                    alt=""
                    loading="lazy"
                    className="absolute inset-0 h-full w-full object-cover"
                  />
                  <PresentationTemplateHtmlFrame
                    html={documents?.[slideIndex]?.html ?? null}
                    frameRef={setFrameRef}
                    loading="lazy"
                    title={t(
                      ($) => {
                        return $.artifacts.templates.slideThumbnail;
                      },
                      {
                        title: item.title,
                        slideNumber: slideIndex + 1,
                      },
                    )}
                  />
                </>
              );
            }}
          />
          {selectedTheme === undefined ? null : (
            <TemplateDetailSideColumn>
              <TemplateDetailThemeList
                item={item}
                selectedTheme={selectedTheme}
                onSelect={selectDetailTheme}
              />
            </TemplateDetailSideColumn>
          )}
        </div>
      </div>
      <div className={TEMPLATE_DETAIL_FOOTER}>
        <Button
          type="button"
          size="lg"
          aria-label={t(
            ($) => {
              return $.artifacts.templates.selectTemplate;
            },
            {
              title: item.title,
            },
          )}
          onClick={() => {
            if (selectedTheme) {
              setTheme(item.slug, selectedTheme.id);
              onSelect(
                item,
                presentationTemplateColorSystemId(selectedTheme.id),
              );
            } else {
              onSelect(item);
            }
          }}
        >
          {t(($) => {
            return $.artifacts.templates.useThisTemplate;
          })}
        </Button>
      </div>
    </>
  );
}

function TemplateDetailStage({
  title,
  singleColumn = false,
  focusRef,
  frameRef,
  activeSlideIndex,
  slideCount,
  lowResolutionImage,
  highResolutionImage,
  documents,
  hasBeats = false,
  onAdvanceBeat,
  onChange,
  onKeyDown,
}: {
  readonly title: string;
  readonly singleColumn?: boolean;
  readonly focusRef: RefCallback<HTMLDivElement>;
  readonly frameRef: RefCallback<HTMLIFrameElement>;
  readonly activeSlideIndex: number;
  readonly slideCount: number;
  readonly lowResolutionImage: string;
  readonly highResolutionImage: string;
  readonly documents:
    readonly { readonly id: string; readonly html: string }[] | null;
  readonly hasBeats?: boolean;
  readonly onAdvanceBeat?: (delta: 1 | -1) => void;
  readonly onChange: (index: number) => void;
  readonly onKeyDown: (event: ReactKeyboardEvent<HTMLElement>) => void;
}) {
  const { t } = useTranslation();
  return (
    <div
      ref={focusRef}
      role="group"
      aria-label={t(
        ($) => {
          return $.artifacts.templates.slidePreview;
        },
        { title },
      )}
      tabIndex={0}
      onKeyDown={onKeyDown}
      onClick={(event) => {
        if (
          !hasBeats ||
          onAdvanceBeat === undefined ||
          event.defaultPrevented ||
          event.metaKey ||
          event.ctrlKey ||
          event.altKey ||
          (event.target instanceof Element &&
            event.target.closest("button,a,input,select,textarea") !== null)
        ) {
          return;
        }
        onAdvanceBeat(event.shiftKey ? -1 : 1);
      }}
      className={
        singleColumn
          ? TEMPLATE_DETAIL_STAGE_SINGLE_COLUMN
          : TEMPLATE_DETAIL_STAGE
      }
    >
      <ProgressiveTemplatePreviewImage
        dataTestId={`${title} detail image preview`}
        highResolutionUrl={highResolutionImage}
        lowResolutionUrl={lowResolutionImage}
      />
      {/* Every slide stays loaded on the stage and only the active one shows,
          so stepping through slides swaps frames that are already painted
          rather than loading a new one over the default-theme image. */}
      {documents?.map((slideDocument, slideIndex) => {
        const active = slideIndex === activeSlideIndex;
        return (
          <PresentationTemplateHtmlFrame
            key={slideDocument.id}
            html={slideDocument.html}
            slideIndex={slideIndex}
            frameRef={frameRef}
            title={
              active
                ? t(
                    ($) => {
                      return $.artifacts.templates.htmlPreview;
                    },
                    { title },
                  )
                : t(
                    ($) => {
                      return $.artifacts.templates.slideThumbnail;
                    },
                    {
                      title,
                      slideNumber: slideIndex + 1,
                    },
                  )
            }
            dataTestId={active ? `${title} detail HTML preview` : undefined}
            className={cn(
              "z-40 transition-opacity duration-200 motion-reduce:transition-none",
              !active && "invisible",
            )}
          />
        );
      })}
      <TemplateDetailStageControls
        activeSlideIndex={activeSlideIndex}
        slideCount={slideCount}
        onChange={onChange}
      />
    </div>
  );
}

// A theme reads as a small page: its ground, one line of its ink, and its
// accent dots. Light and dark grounds separate at a glance, which a split
// square of ground and accent could not show when 13 of 16 grounds are white.
function PresentationTemplateThemeSwatch({
  item,
  theme,
}: {
  readonly item: PresentationTemplateItem;
  readonly theme: PresentationTemplateThemeOption;
}) {
  const accents =
    theme.group === "multi-accent"
      ? presentationTemplateThemePreviewSwatches(theme).slice(1)
      : [presentationTemplateAccentSwatchColor(item, theme)];
  return (
    <span
      aria-hidden
      className="flex h-5 w-8 shrink-0 flex-col justify-between rounded p-1 ring-1 ring-inset ring-black/10"
      style={{ backgroundColor: theme.colors[0] }}
    >
      <span
        className="block h-0.5 w-1/2 rounded-full"
        style={{ backgroundColor: theme.colors[2] }}
      />
      <span className="flex gap-0.5">
        {accents.map((accent) => {
          return (
            <span
              key={accent.id}
              className="size-1.5 rounded-full"
              style={{ backgroundColor: accent.color }}
            />
          );
        })}
      </span>
    </span>
  );
}

function TemplateDetailThemeOptions({
  item,
  label,
  themes,
  selectedTheme,
  onSelect,
}: {
  readonly item: PresentationTemplateItem;
  readonly label: string;
  readonly themes: readonly PresentationTemplateTheme[];
  readonly selectedTheme: PresentationTemplateTheme;
  readonly onSelect: (theme: PresentationTemplateThemeOption) => void;
}) {
  const { t } = useTranslation();
  return (
    <div>
      <p className="px-2 pb-1 pt-1 text-xs text-muted-foreground">{label}</p>
      <div className="grid grid-cols-2 gap-x-1 lg:grid-cols-1">
        {themes.map((theme) => {
          const active = theme.id === selectedTheme.id;
          const name = presentationTemplateThemeName(theme);
          return (
            <button
              key={theme.id}
              type="button"
              aria-label={t(
                ($) => {
                  return $.artifacts.templates.selectStyle;
                },
                { style: name },
              )}
              aria-pressed={active}
              onClick={() => {
                onSelect(theme);
              }}
              className={cn(
                "flex h-9 min-w-0 items-center gap-2.5 rounded-lg px-2 text-left text-sm text-foreground transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-ring",
                active
                  ? "bg-state-selected hover:bg-state-selected-hover"
                  : "hover:bg-state-hover",
              )}
            >
              <PresentationTemplateThemeSwatch item={item} theme={theme} />
              <span className="min-w-0 truncate">{name}</span>
            </button>
          );
        })}
      </div>
    </div>
  );
}

function TemplateDetailThemeList({
  item,
  selectedTheme,
  onSelect,
}: {
  readonly item: PresentationTemplateItem;
  readonly selectedTheme: PresentationTemplateTheme;
  readonly onSelect: (theme: PresentationTemplateThemeOption) => void;
}) {
  const { t } = useTranslation();
  const groups = [
    {
      group: "multi-accent",
      label: t(($) => {
        return $.artifacts.templates.multiAccent;
      }),
    },
    {
      group: "single-accent",
      label: t(($) => {
        return $.artifacts.templates.singleAccent;
      }),
    },
  ] as const;
  return (
    <>
      <p className="px-2 text-sm font-medium text-foreground">
        {t(($) => {
          return $.artifacts.templates.theme;
        })}
      </p>
      <ScrollArea.Root className="group relative mt-2 min-h-0 flex-1">
        <ScrollArea.Viewport
          focusable={false}
          className={cn("h-full", SCROLL_FADE_Y_WHEN_OVERFLOWING)}
        >
          <ScrollArea.Content className="flex flex-col gap-2 pb-1">
            {groups.map(({ group, label }) => {
              return (
                <TemplateDetailThemeOptions
                  key={group}
                  item={item}
                  label={label}
                  themes={PRESENTATION_TEMPLATE_THEME_OPTIONS.filter(
                    (theme) => {
                      return theme.group === group;
                    },
                  )}
                  selectedTheme={selectedTheme}
                  onSelect={onSelect}
                />
              );
            })}
          </ScrollArea.Content>
        </ScrollArea.Viewport>
        <ScrollBar />
      </ScrollArea.Root>
    </>
  );
}

/**
 * Hands the chosen file to the composer, which attaches it, sends it, and
 * navigates into the new thread. Importing is the ordinary chat path with the
 * message written for the user, not a separate upload flow.
 *
 * The import owns the root signal, like the ordinary send and upload controls:
 * from the new-thread composer it outlives the page it started on. A page
 * signal is aborted by the very navigation this send performs, which would kill
 * the in-flight thread create and the run that follows it, leaving a thread the
 * user can see but the server never recorded.
 */
export function TemplateImportCard({
  signals,
  onImported,
  kind = "presentation",
}: {
  signals: ComposerSignals;
  onImported: () => void;
  kind?: UserTemplateKind;
}) {
  const { t } = useTranslation();
  const rootSignal = useGet(rootSignal$);
  const importTemplate = useSet(importPresentationTemplateDeck$);
  const labels = {
    presentation: t(($) => {
      return $.artifacts.templates.importDeck;
    }),
    document: t(($) => {
      return $.artifacts.templates.importDocument;
    }),
    illustration: t(($) => {
      return $.artifacts.templates.importImage;
    }),
  };
  const hints = {
    presentation: t(($) => {
      return $.artifacts.templates.importDeckHint;
    }),
    document: t(($) => {
      return $.artifacts.templates.importDocumentHint;
    }),
    illustration: t(($) => {
      return $.artifacts.templates.importImageHint;
    }),
  };
  const accepts = {
    presentation: PRESENTATION_TEMPLATE_IMPORT_ACCEPT,
    document: DOCUMENT_TEMPLATE_IMPORT_ACCEPT,
    illustration: IMAGE_TEMPLATE_IMPORT_ACCEPT,
  };
  const label = labels[kind];
  const ratio =
    kind === "illustration"
      ? "aspect-[4/5]"
      : kind === "document"
        ? "aspect-[4/3]"
        : "aspect-video";
  const input = (
    <input
      type="file"
      className="sr-only"
      accept={accepts[kind]}
      aria-label={label}
      onChange={(event) => {
        const file = event.currentTarget.files?.[0];
        // Clear the input so choosing the same file again still fires.
        event.currentTarget.value = "";
        if (!file) {
          return;
        }
        onImported();
        detach(
          importTemplate({ signals, file }, rootSignal),
          Reason.DomCallback,
        );
      }}
    />
  );
  return (
    <label
      data-presentation-template-import={
        kind === "presentation" ? "" : undefined
      }
      className={cn(
        TEMPLATE_CARD,
        "ring-offset-background has-[:focus-visible]:ring-2 has-[:focus-visible]:ring-ring has-[:focus-visible]:ring-offset-2",
      )}
    >
      <TemplateCardFace title={label} ratio={ratio} className="bg-muted/40">
        <span className="flex flex-col items-center justify-center gap-1.5 px-2 text-muted-foreground transition-colors duration-150 group-hover/tile:text-foreground">
          <Plus className="size-8" strokeWidth={1.5} aria-hidden />
          <span className="max-w-full truncate text-xs">{hints[kind]}</span>
        </span>
      </TemplateCardFace>
      {input}
    </label>
  );
}

/**
 * On the shelf a card selects its template and its corner previews it. On the
 * template page a card opens its preview, and its corner offers Use instead.
 */
function ComposerPresentationSuggestion({
  title,
  previewTone,
  children,
  onSelect,
  onPreview,
  page,
}: {
  readonly previewTone?: "light" | "dark";
  readonly title: string;
  readonly children: ReactNode;
  readonly onSelect: () => void;
  readonly onPreview: () => void;
  readonly page: boolean;
}) {
  return (
    <ComposerTemplateSuggestion
      title={title}
      onPreview={page ? undefined : onPreview}
      onUse={page ? onSelect : undefined}
      previewTone={previewTone}
    >
      <TemplateCard
        title={title}
        label={title}
        ratio="aspect-video"
        opensDialog={page}
        onSelect={page ? onPreview : onSelect}
      >
        {children}
      </TemplateCard>
    </ComposerTemplateSuggestion>
  );
}

/**
 * The presentation catalog as the shelf and the template page both offer it:
 * the new templates and their categories under `NewTemplate`, otherwise the
 * earlier templates in one list.
 */
export function usePresentationTemplatePanels() {
  const { t } = useTranslation();
  const { catalog, isLoading } = useBuiltinTemplateCatalog();
  const switches = useLastResolved(featureSwitches$);
  const categorized = switches?.[FeatureSwitchKey.NewTemplate] ?? false;
  const items = catalog?.presentations ?? [];
  const all = t(($) => {
    return $.documentTemplates.categories.all;
  });
  if (!categorized) {
    const visible = items.filter((item) => {
      return (
        !item.slug.startsWith("ambient-") &&
        !item.slug.startsWith("cmf-") &&
        ![
          "chalkboard",
          "mediterranean",
          "precision-minimal",
          "bold-signal",
          "editorial-luxury",
        ].includes(item.slug)
      );
    });
    return {
      categorized,
      isLoading,
      items: visible,
      panels: [{ value: "all", label: all, items: visible }],
    };
  }
  const panels = [
    {
      value: "all",
      label: all,
      items,
    },
    {
      value: "motion",
      label: t(($) => {
        return $.chat.taskChips.inMotion;
      }),
      items: items.filter((item) => {
        return item.slug.startsWith("ambient-");
      }),
    },
    {
      value: "colors",
      label: t(($) => {
        return $.chat.taskChips.colorPlay;
      }),
      items: items.filter(hasPresentationTemplateThemes),
    },
    {
      value: "signature",
      label: t(($) => {
        return $.chat.taskChips.signatureStyles;
      }),
      items: items.filter((item) => {
        return (
          !item.slug.startsWith("ambient-") &&
          !hasPresentationTemplateThemes(item)
        );
      }),
    },
  ].filter((panel) => {
    return panel.value === "all" || panel.items.length > 0;
  });
  return { categorized, isLoading, items, panels };
}

export function ComposerPresentationRecommendations({
  signals,
  under,
}: {
  readonly signals: ComposerSignals;
  readonly under?: "edge" | "title" | undefined;
}) {
  const { t } = useTranslation();
  const custom = useCustomTemplateRecommendations(signals, "presentation");
  const { categorized, isLoading, items, panels } =
    usePresentationTemplatePanels();
  const label = t(($) => {
    return $.chat.taskChips.presentationTemplates;
  });
  if (!categorized) {
    return (
      <CapabilityTrayBody under={under}>
        <div
          className="flex min-w-0 flex-col gap-3"
          role="group"
          aria-label={label}
          aria-busy={isLoading || undefined}
        >
          <PresentationRail
            signals={signals}
            items={items}
            custom={custom}
            all
            isLoading={isLoading}
          />
        </div>
      </CapabilityTrayBody>
    );
  }
  return (
    <div
      className="flex min-w-0 flex-col"
      role="group"
      aria-label={label}
      aria-busy={isLoading || undefined}
    >
      <TemplateCategoryFilter
        label={t(($) => {
          return $.ideation.categoryFilter;
        })}
        defaultValue="all"
        categories={panels}
      >
        {panels.map((panel) => {
          const all = panel.value === "all";
          return (
            <TabsContent
              key={panel.value}
              value={panel.value}
              className="min-w-0 @max-sm:[&_[data-rail-track]]:grid-cols-2"
            >
              <CapabilityTrayBody className={CATEGORY_FILTER_BODY}>
                <PresentationRail
                  signals={signals}
                  items={panel.items}
                  custom={custom}
                  all={all}
                  categorized
                  isLoading={isLoading}
                />
              </CapabilityTrayBody>
            </TabsContent>
          );
        })}
      </TemplateCategoryFilter>
    </div>
  );
}

/**
 * The template page's grid: the same columns the tray's window wraps the
 * shelf into. Covers paint immediately without the rail's opacity-0 stagger so
 * opening the full page never flashes blank.
 */
const TEMPLATE_PAGE_GRID =
  "grid min-w-0 grid-cols-[repeat(auto-fill,minmax(176px,1fr))] gap-x-3 gap-y-4 @max-sm:grid-cols-2";

export function PresentationRail({
  signals,
  items,
  custom,
  all,
  categorized = false,
  isLoading,
  layout = "rail",
}: {
  readonly signals: ComposerSignals;
  readonly items: readonly PresentationTemplateItem[];
  readonly custom: ReturnType<typeof useCustomTemplateRecommendations>;
  readonly all: boolean;
  readonly categorized?: boolean;
  readonly isLoading: boolean;
  readonly layout?: "rail" | "page";
}) {
  const page = layout === "page";
  const { t } = useTranslation();
  const selection = useComposerTemplateSelection(signals);
  const previewRecommendation = useSet(signals.template.previewRecommendation$);
  const previewOpen = useGet(signals.template.templatePreviewOpen$);
  const presentationSelection =
    usePresentationTemplatePreviewSelection(signals);
  const setMode = useSet(signals.create.setMode$);
  const bindClip = useSet(bindAmbientClip$);
  const leading = all
    ? [
        <TemplateImportCard
          key="import"
          signals={signals}
          onImported={() => {
            setMode(null);
          }}
        />,
        ...custom.map((template) => {
          return (
            <ComposerPresentationSuggestion
              key={template.id}
              title={template.title}
              page={page}
              onPreview={() => {
                previewRecommendation({
                  type: "custom",
                  templateId: template.id,
                  kind: "presentation",
                });
              }}
              onSelect={() => {
                selection.onChange({
                  type: "custom",
                  selection: { userTemplateId: template.id },
                });
              }}
            >
              {template.coverUrl ? (
                <img
                  src={template.coverUrl}
                  alt=""
                  loading="lazy"
                  className="absolute inset-0 h-full w-full object-cover"
                />
              ) : (
                <span className="absolute inset-0 flex items-center justify-center">
                  <ImageIcon size={24} aria-hidden />
                </span>
              )}
            </ComposerPresentationSuggestion>
          );
        }),
      ]
    : [];
  const cards = [
    ...leading,
    ...(isLoading
      ? templateCardSkeletons({
          columns: 4,
          leadingCount: leading.length,
          ratio: "aspect-video",
        })
      : items.map((item) => {
          const showcase = categorized ? ambientShowcase(item) : undefined;
          return (
            <ComposerPresentationSuggestion
              key={item.slug}
              title={item.title}
              page={page}
              previewTone={
                lightPresentationCovers.has(item.slug) ? "light" : "dark"
              }
              onPreview={() => {
                previewRecommendation({
                  type: "presentation",
                  selection: presentationSelection(item),
                });
              }}
              onSelect={() => {
                selection.onChange(toPresentationGenerationTemplate(item));
              }}
            >
              <TemplateCoverImage
                coverUrl={presentationTemplateCoverImage(item)}
                previewVideoUrl={previewOpen ? undefined : showcase?.clip}
                hoverVideoRef={bindClip}
              />
              {showcase && all && (
                <span className="pointer-events-none absolute bottom-2 left-2 rounded-md bg-[rgb(0_0_0/0.55)] px-1.5 py-0.5 text-xs text-[#ffffff]">
                  {t(($) => {
                    return $.chat.taskChips.motionBadge;
                  })}
                </span>
              )}
            </ComposerPresentationSuggestion>
          );
        })),
  ];
  if (page) {
    return (
      <div data-slot="template-page-grid" className={TEMPLATE_PAGE_GRID}>
        {cards.map((card, index) => {
          return (
            <div
              key={`template-page-item-${String(index)}`}
              className="min-w-0"
            >
              {card}
            </div>
          );
        })}
      </div>
    );
  }
  return (
    <ComposerRail rail="templates:presentation" itemWidth={200} items={cards} />
  );
}

function BuiltInTemplatePreviewDialog({
  signals,
  onChange,
}: {
  readonly signals: ComposerSignals;
  readonly onChange: (value: GenerationTemplateRequest) => void;
}) {
  const { t } = useTranslation();
  const open = useGet(signals.template.templatePreviewOpen$);
  const close = useSet(signals.template.closeTemplatePreview$);
  const completeClose = useSet(signals.template.completeTemplatePreviewClose$);
  const finalFocus = useSet(signals.template.templatePreviewFinalFocus$);
  const previewItem = useGet(signals.template.openedTemplateItem$);
  const documentPreview = useGet(signals.template.documentPreview$);
  const switches = useLastLoadable(featureSwitches$);
  const showcase = previewItem && ambientShowcase(previewItem);
  // Do not start the per-slide loader while the player's switch resolves.
  if (showcase && switches.state === "loading") {
    return null;
  }
  const live =
    switches.state === "hasData" && switches.data[FeatureSwitchKey.NewTemplate];
  return (
    <Dialog
      open={open}
      onOpenChange={(next) => {
        if (!next) {
          close();
        }
      }}
      onOpenChangeComplete={(next) => {
        if (!next) {
          completeClose();
        }
      }}
    >
      <DialogContent
        finalFocus={finalFocus}
        closeLabel={t(($) => {
          return $.artifacts.actions.close;
        })}
        maxWidth="6xl"
        height={showcase && live ? "content" : 760}
        contentClassName="flex flex-col gap-0 overflow-hidden p-0"
        aria-describedby={undefined}
      >
        {documentPreview ? (
          <DocumentTemplatePreviewPage
            signals={signals}
            item={documentPreview}
            onBack={close}
            onSelect={(item) => {
              onChange(toDocumentGenerationTemplate(item));
            }}
          />
        ) : previewItem && showcase && live ? (
          <AmbientPreview
            key={previewItem.slug}
            item={previewItem}
            signals={signals}
            showcase={showcase}
            onSelect={() => {
              onChange(toPresentationGenerationTemplate(previewItem));
            }}
          />
        ) : previewItem ? (
          <TemplatePreviewPage
            item={previewItem}
            onSelect={(item, colorSystemId) => {
              onChange(toPresentationGenerationTemplate(item, colorSystemId));
            }}
            signals={signals}
          />
        ) : null}
      </DialogContent>
    </Dialog>
  );
}

function usePresentationTemplatePreviewSelection(signals: ComposerSignals) {
  const themeIdBySlug = useGet(
    signals.template.presentationTemplateThemeIdBySlug$,
  );
  return (item: PresentationTemplateItem, slideIndex = 0) => {
    if (!hasPresentationTemplateThemes(item)) {
      return {
        index: Math.max(0, Math.floor(slideIndex)),
        item,
        themeCss: "",
        themeId: defaultPresentationTemplateThemeId(item),
      };
    }
    const selectedTheme = findPresentationTemplateTheme(
      themeIdBySlug[item.slug] ?? defaultPresentationTemplateThemeId(item),
    );
    return {
      index: Math.max(0, Math.floor(slideIndex)),
      item,
      themeCss: presentationTemplateThemeCss(selectedTheme),
      themeId: selectedTheme.id,
    };
  };
}

function selectedComposerTemplateAttachment(
  value: GenerationTemplateRequest | undefined,
  builtinCatalog: BuiltinTemplateCatalog | null,
): ComposerTemplateAttachment | undefined {
  if (value?.type === "document") {
    const item = builtinCatalog?.findDocument(
      value.selection.documentTemplateId,
    );
    return item
      ? { type: "document", title: item.title, category: "document" }
      : undefined;
  }
  const presentationItem =
    value?.type === "presentation"
      ? builtinCatalog?.findPresentationByTemplateId(value.selection.templateId)
      : undefined;
  if (presentationItem && value?.type === "presentation") {
    const selectedTheme = hasPresentationTemplateThemes(presentationItem)
      ? findPresentationTemplateTheme(
          value.selection.colorSystemId?.replace("color-system:", "") ??
            defaultPresentationTemplateThemeId(presentationItem),
        )
      : undefined;
    return {
      type: "presentation",
      title: presentationItem.title,
      category: "slides",
      previewImageUrl: presentationTemplateCoverImage(
        presentationItem,
        selectedTheme,
        SELECTED_TEMPLATE_CHIP_PREVIEW_SIZE,
      ),
    };
  }
  return undefined;
}

/** Only the selected detail mounts; it owns focus and its exit completion. */
function MountedComposerTemplatePreviewSlot({
  signals,
}: {
  signals: ComposerSignals;
}) {
  const kind = useGet(signals.template.templatePreviewKind$);
  const close = useSet(signals.template.closeTemplatePreview$);
  const setFinalFocus = useSet(signals.template.setTemplatePreviewFinalFocus$);
  const selection = useComposerTemplateSelection(signals);
  const select = (value: GenerationTemplateRequest) => {
    // The dialog restores focus after its exit animation, later than insertion.
    setFinalFocus(signals.editor.editor.view.dom);
    selection.onChange(value);
    close();
  };
  if (kind === "custom") {
    return (
      <CustomTemplatePreviewSlot
        signals={signals}
        onSelect={(template) => {
          select({
            type: "custom",
            selection: { userTemplateId: template.id },
          });
        }}
      />
    );
  }
  if (kind === "website") {
    return <WebsiteTemplatePreviewDialogSlot signals={signals} />;
  }
  return <BuiltInTemplatePreviewDialog signals={signals} onChange={select} />;
}

function ComposerTemplatePreviewSlot({
  signals,
}: {
  signals: ComposerSignals;
}) {
  const mounted = useGet(signals.template.templatePreviewMounted$);
  if (!mounted) {
    return null;
  }
  return <MountedComposerTemplatePreviewSlot signals={signals} />;
}

/**
 * The composer's connector entry. The trigger is a static mark so the composer
 * waits until the popover is open to load the Chat's connector access.
 */
function ConnectorsPopoverButton({
  signals,
  onOpenAddDialog,
}: {
  signals: ComposerSignals;
  onOpenAddDialog: () => void;
}) {
  const { t } = useTranslation();
  const sidebar = useLastResolved(computersEnabled$);
  const session = useGet(authenticatedSessionKey$);
  const popoverOpen = useGet(signals.connector.popoverOpen$);
  const setPopoverOpen = useSet(signals.connector.setPopoverOpen$);
  const setTriggerRef = useSet(signals.connector.setTriggerRef$);
  const triggerElement = useGet(signals.connector.triggerElement$);
  const downloadDialogOpen = useGet(
    signals.computer.computerUseDownloadDialogOpen$,
  );
  const setDownloadDialogOpen = useSet(
    signals.computer.setComputerUseDownloadDialogOpen$,
  );
  if (sidebar && signals.threadId && !signals.editor.forwardComposer) {
    return downloadDialogOpen ? (
      <ComputerUseDownloadDialog
        downloadUrl={OKOU_DESKTOP_DOWNLOAD_URL}
        open={downloadDialogOpen}
        onOpenChange={setDownloadDialogOpen}
      />
    ) : null;
  }
  return (
    <Popover open={popoverOpen} onOpenChange={setPopoverOpen}>
      <TooltipProvider delay={300}>
        <Tooltip>
          <PopoverTrigger
            ref={setTriggerRef}
            render={
              <TooltipTrigger
                render={
                  <Button
                    type="button"
                    variant="quiet"
                    size="icon-sm"
                    iconSize="md"
                    className="shrink-0"
                    aria-label={t(($) => {
                      return $.chat.connectors.title;
                    })}
                  >
                    <Plug size={18} />
                  </Button>
                }
              />
            }
          />
          <TooltipContent side="top" className="text-xs">
            {t(($) => {
              return $.chat.connectors.title;
            })}
          </TooltipContent>
        </Tooltip>
      </TooltipProvider>
      <PopoverContent
        side="top"
        align="start"
        aria-label={t(($) => {
          return $.chat.connectors.title;
        })}
        collisionAvoidance={{ fallbackAxisSide: "none" }}
        positionerClassName="max-sm:inset-x-2! max-sm:top-auto! max-sm:bottom-[max(.5rem,var(--okou-safe-b,0px),var(--okou-keyboard-scroll-reserve,0px))]! max-sm:transform-none!"
        className="flex h-96 max-h-[var(--available-height)] w-80 max-w-[var(--available-width)] flex-col overflow-hidden p-0 max-sm:max-h-[calc(100dvh-.5rem-max(.5rem,var(--okou-safe-b,0px),var(--okou-keyboard-scroll-reserve,0px)))] max-sm:w-full max-sm:max-w-none"
      >
        {popoverOpen && (
          <ComposerRemoteDevicesMenu
            key={session}
            signals={signals}
            onOpenAddDialog={onOpenAddDialog}
          />
        )}
      </PopoverContent>
      {downloadDialogOpen && (
        <ComputerUseDownloadDialog
          downloadUrl={OKOU_DESKTOP_DOWNLOAD_URL}
          open={downloadDialogOpen}
          onOpenChange={setDownloadDialogOpen}
          finalFocus={() => {
            return triggerElement;
          }}
        />
      )}
    </Popover>
  );
}

// ---------------------------------------------------------------------------
// Voice input mic button
// ---------------------------------------------------------------------------

function micButtonAriaLabel(starting: boolean): string {
  if (starting) {
    return i18n.t(($) => {
      return $.chat.voice.starting;
    });
  }
  return i18n.t(($) => {
    return $.chat.voice.input;
  });
}

function micButtonTooltip(starting: boolean): string {
  if (starting) {
    return i18n.t(($) => {
      return $.chat.voice.openingMicrophone;
    });
  }
  return i18n.t(($) => {
    return $.chat.voice.input;
  });
}

function MicButton({ signals }: { signals: ComposerSignals }) {
  const available = useGet(audioInputAvailable$);
  // The last resolved status keeps this control stable while a composer
  // target reads its stored draft; run$ awaits that read before acting.
  const voiceDraftStatus = useLastResolved(signals.voice.state$)?.status;
  const [operation, runVoice] = useLoadableSet(signals.voice.run$);
  const starting = operation.state === "loading";

  const signal = useGet(pageSignal$);
  const draftLoading = voiceDraftStatus === undefined;

  if (!available) {
    return null;
  }

  const handleClick = () => {
    detach(runVoice("toggle", signal), Reason.DomCallback);
  };

  return (
    <TooltipProvider delay={300}>
      <Tooltip>
        <TooltipTrigger
          render={
            <Button
              type="button"
              variant="quiet"
              size="icon-sm"
              iconSize="md"
              className={cn("relative shrink-0", {
                // Background draft checks should not dim the mic on thread
                // switches. A start dims it until the recording tray takes
                // over, which happens once the microphone begins opening.
                "disabled:opacity-100": draftLoading && !starting,
              })}
              data-composer-voice-toggle
              onClick={handleClick}
              disabled={starting || draftLoading}
              aria-label={micButtonAriaLabel(starting)}
              aria-busy={starting}
              aria-keyshortcuts={COMPOSER_VOICE_INPUT_ARIA_KEY_SHORTCUTS}
            >
              <Mic size={18} />
            </Button>
          }
        />
        <TooltipContent
          role="tooltip"
          side="top"
          className="flex flex-col items-center gap-1 py-1.5"
        >
          <span>{micButtonTooltip(starting)}</span>
          <kbd className="whitespace-nowrap font-sans text-xs opacity-70">
            {getShortcutLabel(COMPOSER_VOICE_INPUT_SHORTCUT)}
          </kbd>
        </TooltipContent>
      </Tooltip>
    </TooltipProvider>
  );
}

/** `0:12`, `1:05`: the clock a recording reads in, without a leading zero. */
function formatVoiceClock(totalSeconds: number): string {
  const minutes = Math.floor(totalSeconds / 60);
  const seconds = (totalSeconds % 60).toString().padStart(2, "0");
  return `${minutes}:${seconds}`;
}

function formatVoiceRecordingDuration(elapsedTime: number): string {
  return formatVoiceClock(Math.floor(elapsedTime / 1000));
}

const VOICE_MESSAGE_MAX_DURATION_MS =
  (MAX_VOICE_MESSAGE_SAMPLES / VOICE_DRAFT_PCM_SAMPLE_RATE) * 1000;
/** A voice message's last minute counts down in place of its clock. */
const VOICE_MESSAGE_TIME_LEFT_NOTICE_MS = 60_000;
const VOICE_MESSAGE_TIME_LEFT_WARNING_MS = 10_000;

function formatVoiceMessageClock(elapsedTime: number): ReactNode {
  const remaining = VOICE_MESSAGE_MAX_DURATION_MS - elapsedTime;
  if (remaining > VOICE_MESSAGE_TIME_LEFT_NOTICE_MS) {
    return formatVoiceRecordingDuration(elapsedTime);
  }
  const timeLeft = i18n.t(
    ($) => {
      return $.chat.voice.timeLeft;
    },
    {
      time: formatVoiceClock(Math.max(0, Math.ceil(remaining / 1000))),
    },
  );
  return remaining <= VOICE_MESSAGE_TIME_LEFT_WARNING_MS ? (
    <span className="text-destructive">{timeLeft}</span>
  ) : (
    timeLeft
  );
}

const VOICE_DRAFT_TRAY_CLASS = "min-h-12 rounded-xl bg-state-hover";

function VoiceDraftActionButtons({
  voiceDisabled,
  textDisabled,
  onVoice,
  onText,
}: {
  voiceDisabled: boolean;
  textDisabled: boolean;
  onVoice: () => void;
  onText: () => void;
}) {
  const { t } = useTranslation();
  const voiceLabel = t(($) => {
    return $.chat.voice.voiceOption;
  });
  return (
    <TooltipProvider delay={300}>
      <div className="flex shrink-0 items-center gap-1.5">
        <Tooltip>
          <TooltipTrigger
            render={
              // A compact composer cannot hold both labelled actions beside the
              // clock, so Attach audio keeps its glyph and the label returns
              // once the composer is wide.
              <Button
                type="button"
                variant="outline"
                size="sm"
                className="w-8 shrink-0 gap-1.5 bg-background px-0 composer-wide:w-auto composer-wide:px-3"
                aria-label={voiceLabel}
                disabled={voiceDisabled}
                onClick={onVoice}
              >
                <AudioLines size={14} aria-hidden="true" />
                <span className="hidden composer-wide:inline">
                  {voiceLabel}
                </span>
              </Button>
            }
          />
          <TooltipContent role="tooltip" side="top">
            {t(($) => {
              return $.chat.voice.insertVoiceRecording;
            })}
          </TooltipContent>
        </Tooltip>
        <Tooltip>
          <TooltipTrigger
            render={
              <Button
                type="button"
                variant="default"
                size="sm"
                className="shrink-0"
                data-composer-voice-toggle
                aria-keyshortcuts={COMPOSER_VOICE_INPUT_ARIA_KEY_SHORTCUTS}
                disabled={textDisabled}
                onClick={onText}
              >
                {t(($) => {
                  return $.chat.voice.textOption;
                })}
              </Button>
            }
          />
          <TooltipContent
            role="tooltip"
            side="top"
            className="flex flex-col items-center gap-1 py-1.5"
          >
            <span>
              {t(($) => {
                return $.chat.voice.transcribeToText;
              })}
            </span>
            <kbd className="whitespace-nowrap font-sans text-xs opacity-70">
              {getShortcutLabel(COMPOSER_VOICE_INPUT_SHORTCUT)}
            </kbd>
          </TooltipContent>
        </Tooltip>
      </div>
    </TooltipProvider>
  );
}

function VoiceDraftRecordedTray({
  recordingAvailable,
  voiceMessage,
  textActionFailed,
  onDiscard,
  onFinishVoice,
  onFinishText,
}: {
  recordingAvailable: boolean;
  voiceMessage: string | undefined;
  textActionFailed: boolean;
  onDiscard: () => void;
  onFinishVoice: () => void;
  onFinishText: () => void;
}) {
  const { t } = useTranslation();
  const textDisabled =
    !recordingAvailable || textActionFailed || voiceMessage !== undefined;
  return (
    <div
      className={cn(
        "flex w-full items-center gap-3 px-3 py-2",
        VOICE_DRAFT_TRAY_CLASS,
      )}
      data-composer-voice-tray
    >
      <span
        role="status"
        className="min-w-0 flex-1 text-sm text-muted-foreground"
      >
        {voiceMessage ??
          (recordingAvailable
            ? t(($) => {
                return $.chat.voice.recordingSaved;
              })
            : t(($) => {
                return $.chat.voice.restoreFailed;
              }))}
      </span>
      {recordingAvailable && (
        <Button
          type="button"
          variant="quiet"
          size="icon-sm"
          aria-label={t(($) => {
            return $.chat.voice.removeDraft;
          })}
          onClick={onDiscard}
        >
          <Trash2 size={16} />
        </Button>
      )}
      <VoiceDraftActionButtons
        voiceDisabled={!recordingAvailable}
        textDisabled={textDisabled}
        onVoice={onFinishVoice}
        onText={onFinishText}
      />
    </div>
  );
}

type VoiceDraftLivePhase =
  "starting" | "recording" | "transcribing" | "uploading" | "discarding";

function voiceDraftLiveStatus(phase: VoiceDraftLivePhase): string {
  switch (phase) {
    case "starting": {
      return i18n.t(($) => {
        return $.chat.voice.openingMicrophone;
      });
    }
    case "transcribing": {
      return i18n.t(($) => {
        return $.chat.voice.transcribing;
      });
    }
    case "uploading": {
      return i18n.t(($) => {
        return $.chat.voice.uploadingRecording;
      });
    }
    case "discarding": {
      return i18n.t(($) => {
        return $.chat.voice.discarding;
      });
    }
    case "recording": {
      return "";
    }
  }
}

/**
 * One tray from the moment the microphone starts opening until the recording
 * is handled. Phases change colours and slot contents in place, so the strip
 * and every control keep their position and nothing remounts.
 */
function VoiceDraftLiveTray({
  phase,
  startedAt,
  recordedDurationMs,
  samples,
  onDiscard,
  onFinishVoice,
  onFinishText,
}: {
  phase: VoiceDraftLivePhase;
  /** The live clock's origin; null until the microphone delivers audio. */
  startedAt: number | null;
  /** What the clock holds once recording has stopped. */
  recordedDurationMs: number;
  samples: readonly VoiceLevelSample[];
  onDiscard: () => void;
  onFinishVoice: () => void;
  onFinishText: () => void;
}) {
  const { t } = useTranslation();
  const recording = phase === "recording";
  const handling = phase !== "starting" && !recording;
  const clockClassName = cn(
    "min-w-10 shrink-0 whitespace-nowrap text-sm tabular-nums transition-colors duration-300",
    recording ? "text-foreground" : "text-muted-foreground",
  );
  const discardLabel = t(($) => {
    return $.chat.voice.discardRecording;
  });
  return (
    <div
      className={cn(
        "flex w-full items-center gap-2 py-2 ps-1 pe-2",
        VOICE_DRAFT_TRAY_CLASS,
      )}
      data-composer-voice-tray
    >
      <div
        className={cn(
          "shrink-0 transition-opacity duration-200",
          handling && "pointer-events-none opacity-0",
        )}
        inert={handling}
      >
        <TooltipProvider delay={300}>
          <Tooltip>
            <TooltipTrigger
              render={
                <Button
                  type="button"
                  variant="quiet"
                  size="icon-sm"
                  className="text-muted-foreground"
                  aria-label={discardLabel}
                  disabled={!recording}
                  onClick={onDiscard}
                >
                  <X size={16} />
                </Button>
              }
            />
            <TooltipContent role="tooltip" side="top">
              {discardLabel}
            </TooltipContent>
          </Tooltip>
        </TooltipProvider>
      </div>
      <span
        className={cn(
          "size-2 shrink-0 rounded-full transition-colors duration-300",
          recording
            ? "bg-destructive motion-safe:animate-pulse"
            : "bg-muted-foreground/40",
        )}
        aria-hidden="true"
      />
      {recording && startedAt !== null ? (
        <ElapsedTime startTime={startedAt} className={clockClassName}>
          {formatVoiceMessageClock}
        </ElapsedTime>
      ) : (
        <time
          dateTime={`PT${Math.floor(recordedDurationMs / 1000)}S`}
          className={clockClassName}
        >
          {formatVoiceRecordingDuration(recordedDurationMs)}
        </time>
      )}
      <VoiceLevelWaveform
        samples={samples}
        live={recording}
        frozen={handling}
      />
      {/* The controls and the handling status share one cell, so the strip
          keeps its width when one replaces the other. The cell gives way
          after the waveform, and the status truncates inside it, so a narrow
          composer keeps the tray's trailing inset. */}
      <div className="ml-auto grid min-w-0 grid-cols-1 grid-rows-1 items-center justify-items-end *:col-start-1 *:row-start-1">
        <div
          className={cn(
            "transition-opacity duration-200",
            handling && "pointer-events-none opacity-0",
          )}
          inert={handling}
        >
          <VoiceDraftActionButtons
            voiceDisabled={!recording}
            textDisabled={!recording}
            onVoice={onFinishVoice}
            onText={onFinishText}
          />
        </div>
        <div
          role="status"
          className={cn(
            "max-w-full pe-1 text-sm font-medium",
            !handling && "sr-only",
          )}
        >
          {handling ? (
            <ShimmerText>{voiceDraftLiveStatus(phase)}</ShimmerText>
          ) : (
            voiceDraftLiveStatus(phase)
          )}
        </div>
      </div>
    </div>
  );
}

function voiceDraftLivePhase(
  status: ComposerVoiceInputStatus,
  capturing: boolean,
  pendingAction: ComposerVoicePendingAction | null,
): VoiceDraftLivePhase {
  if (status === "recording") {
    return capturing ? "recording" : "starting";
  }
  if (status === "discarding" || pendingAction === "discarding") {
    return "discarding";
  }
  return pendingAction === "uploading" ? "uploading" : "transcribing";
}

function VoiceDraftFooter({
  signals,
  status: draftStatus,
  recordingAvailable,
  recordedDurationMs,
  voiceMessage,
  children,
}: {
  signals: ComposerSignals;
  status: ComposerVoiceInputStatus | undefined;
  recordingAvailable: boolean;
  recordedDurationMs: number;
  voiceMessage: string | undefined;
  children: ReactNode;
}) {
  const capture = useGet(signals.voice.capture$);
  const pendingAction = useGet(signals.voice.pendingAction$);
  const [operation, runVoice] = useLoadableSet(signals.voice.run$);
  const status = operation.state === "loading" ? "transcribing" : draftStatus;

  const voiceLevelSamples = useGet(signals.voice.voiceLevelSamples$);
  const signal = useGet(pageSignal$);

  if (status === undefined || status === "idle") {
    return children;
  }
  if (status === "recorded" || status === "failed") {
    return (
      <VoiceDraftRecordedTray
        recordingAvailable={recordingAvailable}
        voiceMessage={voiceMessage}
        textActionFailed={
          operation.state === "hasError" && pendingAction === "transcribing"
        }
        onDiscard={() => {
          detach(runVoice("discard", signal), Reason.DomCallback);
        }}
        onFinishVoice={() => {
          detach(runVoice("finish-voice", signal), Reason.DomCallback);
        }}
        onFinishText={() => {
          detach(runVoice("finish-text", signal), Reason.DomCallback);
        }}
      />
    );
  }

  return (
    <VoiceDraftLiveTray
      phase={voiceDraftLivePhase(status, capture !== null, pendingAction)}
      startedAt={capture?.startedAt ?? null}
      recordedDurationMs={recordedDurationMs}
      samples={voiceLevelSamples}
      onDiscard={() => {
        detach(runVoice("discard", signal), Reason.DomCallback);
      }}
      onFinishVoice={() => {
        detach(runVoice("finish-voice", signal), Reason.DomCallback);
      }}
      onFinishText={() => {
        detach(runVoice("finish-text", signal), Reason.DomCallback);
      }}
    />
  );
}

/** Attachments, home capabilities and skill imports share the add menu. */
function useComposerAddMenuGroups(
  signals: ComposerSignals,
): readonly ComposerAddMenuGroup[] {
  const { t } = useTranslation();
  const fileInput = useGet(signals.draft.composerFileInput$);
  const openSkillImportDialog = useSet(openSkillImportDialog$);
  const drivePicker = useGoogleDrivePickerMenuItem(signals);
  const project = useComposerProjectMenuItem(signals);
  const picker = useLastResolved(computersEnabled$) === true;
  const capabilities = useComposerCapabilities(signals);
  const capabilityItem = (capability: (typeof capabilities)[number]) => {
    return {
      ...capability,
      onSelect: () => {
        capability.run();
        // The capability panel keeps the draft's caret, not the menu trigger.
        return false as const;
      },
    };
  };
  return [
    [
      {
        id: "attach",
        Icon: Paperclip,
        label: t(($) => {
          return $.chat.attachments.attach;
        }),
        onSelect: () => {
          fileInput?.showPicker();
        },
      },
      drivePicker,
      ...(!picker && project ? [project] : []),
    ],
    [
      capabilityItem(capabilities[0]),
      ...capabilities.slice(1).map(capabilityItem),
    ],
    [
      {
        id: "import-skills",
        Icon: Download,
        label: t(($) => {
          return $.workflows.skillImport.action;
        }),
        onSelect: () => {
          openSkillImportDialog();
        },
      },
    ],
  ];
}

function ComposerAddMenuSlot({ signals }: { signals: ComposerSignals }) {
  const groups = useComposerAddMenuGroups(signals);
  const openPicker = useSet(signals.googleDrivePicker.open$);
  const pageSignal = useGet(pageSignal$);
  return (
    <>
      <ComposerAddMenu
        signals={signals.addMenu}
        groups={groups}
        onOpen={() => {
          // Load Drive accounts and Google SDKs once the menu can show them,
          // so the item click can still open authorization.
          detach(openPicker(pageSignal), Reason.DomCallback);
        }}
      />
      {/* Menu.Item owns keyboard activation through showPicker(). Keep its
          input outside the popup so selection survives the menu closing. */}
      <ComposerFileInput signals={signals} />
    </>
  );
}

function toRestorableAttachments(
  attachments: readonly {
    id: string | null;
    url: string;
    filename: string;
    contentType: string;
    size: number;
  }[],
  userMessage: UserMessageDocument | undefined,
): RestorableAttachment[] {
  const filePartById = new Map(
    (userMessage?.parts ?? []).flatMap((part) => {
      return part.type === "file" ? [[part.fileId, part] as const] : [];
    }),
  );
  return attachments
    .filter(
      (
        attachment,
      ): attachment is typeof attachment & { readonly id: string } => {
        return attachment.id !== null;
      },
    )
    .map((attachment) => {
      const part = filePartById.get(attachment.id);
      return {
        id: attachment.id,
        url: attachment.url,
        filename: attachment.filename,
        contentType: attachment.contentType,
        size: attachment.size,
        ...(part?.annotatedFileId
          ? { annotatedFileId: part.annotatedFileId }
          : {}),
        ...(part?.annotations ? { annotations: part.annotations } : {}),
      };
    });
}

function restoreChatClipboardPayload({
  event,
  insertPromptMarkdown,
  insertUserMessage,
  restoreAttachments,
  onDraftChange,
}: {
  event: ComposerPasteEvent;
  insertPromptMarkdown: (value: string) => void;
  insertUserMessage: (value: UserMessageDocument) => void;
  restoreAttachments: (attachments: RestorableAttachment[]) => void;
  onDraftChange: (() => void) | undefined;
}): boolean {
  if (!event.clipboardData) {
    return false;
  }
  const payload = readChatMessageFromClipboard(event.clipboardData);
  if (!payload) {
    return false;
  }
  const userMessage = shouldUseUserMessage(payload.userMessage)
    ? payload.userMessage
    : undefined;
  const persistedAttachments = toRestorableAttachments(
    payload.attachments,
    userMessage,
  );
  if (!userMessage && persistedAttachments.length === 0) {
    return false;
  }

  event.preventDefault();
  const hasInsertableUserMessagePart = userMessage?.parts.some((part) => {
    return (
      part.type === "text" ||
      part.type === "chat_thread" ||
      part.type === "artifact" ||
      part.type === "remote_device" ||
      part.type === "workspace_file" ||
      part.type === "workspace_skill" ||
      part.type === "feedback" ||
      part.type === "template"
    );
  });
  if (userMessage && hasInsertableUserMessagePart) {
    insertUserMessage(userMessage);
  } else if (payload.text) {
    insertPromptMarkdown(payload.text);
  }
  if (persistedAttachments.length > 0) {
    // Restoration owns persistence once availability and annotated copies have
    // settled. Do not race it with a save of the temporary placeholders.
    restoreAttachments(persistedAttachments);
  } else {
    onDraftChange?.();
  }
  return true;
}

function useComposerDraftChange(signals: ComposerSignals): () => void {
  const saveDraft = useSet(signals.draft.save$);
  const pageSignal = useGet(pageSignal$);
  return () => {
    detach(saveDraft(pageSignal), Reason.DomCallback);
  };
}

function useComposerTemplateSelection(
  signals: ComposerSignals,
): ComposerTemplateSelection {
  const selectTemplateAndSave = useSet(signals.template.selectTemplateAndSave$);
  const pageSignal = useGet(pageSignal$);
  const { catalog: builtinCatalog } = useBuiltinTemplateCatalog();
  return {
    onChange(value) {
      // Chip presentation is pure; catalog resolution, insertion, task
      // selection and persistence are one page-owned business action.
      detach(
        selectTemplateAndSave(
          value,
          selectedComposerTemplateAttachment(value, builtinCatalog),
          pageSignal,
        ),
        Reason.DomCallback,
      );
    },
  };
}

function useComposerFileUpload(
  signals: ComposerSignals,
): (file: File) => boolean {
  const uploadAttachment = useSet(signals.draft.uploadAttachment$);
  const rootSignal = useGet(rootSignal$);
  const { t } = useTranslation();
  return (file) => {
    if (file.size > MAX_ATTACHMENT_UPLOAD_BYTES) {
      toast.error(
        t(
          ($) => {
            return $.chat.attachments.fileTooLarge;
          },
          { filename: file.name },
        ),
      );
      return false;
    }
    detach(uploadAttachment(file, rootSignal), Reason.DomCallback);
    return true;
  };
}

interface ComposerLayoutHeightClassNames {
  readonly input: string;
  readonly shell: string;
}

// The idle footer is 52px tall and an active voice footer is 72px tall. Keep
// the shell stable and let its flexible input region absorb that 20px change.
// A template chip reserves the same additional 38px in both footer modes.
function composerLayoutHeightClassNames(
  { singleLineOnMobile, forwardComposer }: ComposerSignals["editor"],
  hasTemplateAttachment: boolean,
  layout: ComposerLayout,
): ComposerLayoutHeightClassNames {
  // The start page defaults to the compact shell at every width. Most first
  // messages are a line or two, and a field several lines deep reads as a
  // demand for a long message rather than an invitation. The page centres the
  // composer, so every pixel of empty field is also taken from the room the
  // slash and mention menus open into. The input still grows with the draft.
  // The forward dialog shares these signals and is not that page, so it keeps
  // the dialog's shell. The capability home keeps the compact shell for the
  // same reason, including when it fronts an empty chat, whose thread signals
  // would otherwise take the conversation's responsive shell.
  const home = layout === "home";
  const responsive = !home && singleLineOnMobile;
  const startPage = home || (!responsive && !forwardComposer);
  if (hasTemplateAttachment) {
    return responsive
      ? {
          input: "min-h-[86px] composer-wide:min-h-[114px]",
          shell: "min-h-[158px] composer-wide:min-h-[186px]",
        }
      : startPage
        ? {
            input: "min-h-[86px]",
            shell: "min-h-[158px]",
          }
        : {
            input: "min-h-[114px]",
            shell: "min-h-[186px]",
          };
  }
  return responsive
    ? {
        input: "min-h-12 composer-wide:min-h-[76px]",
        shell: "min-h-[120px] composer-wide:min-h-[148px]",
      }
    : startPage
      ? {
          input: "min-h-12",
          shell: "min-h-[120px]",
        }
      : {
          input: "min-h-[76px]",
          shell: "min-h-[148px]",
        };
}

function ComposerInputSlot({
  signals,
  actions,
  minimumHeightClassName,
}: {
  signals: ComposerSignals;
  actions: ComposerActions;
  minimumHeightClassName: string;
}) {
  const notifyDraftChanged = useComposerDraftChange(signals);
  const restoreAttachments = useSet(signals.draft.restorePastedAttachments$);
  const pageSignal = useGet(pageSignal$);
  const focusEditor = useSet(signals.editor.focus$);
  const insertPromptMarkdown = useSet(signals.editor.insertPromptMarkdown$);
  const insertUserMessage = useSet(signals.editor.insertUserMessage$);
  const pastedTextFile = useSet(pastedTextFile$);
  const uploadFile = useComposerFileUpload(signals);
  const handlePaste = (event: ComposerPasteEvent) => {
    if (
      restoreChatClipboardPayload({
        event,
        insertPromptMarkdown,
        insertUserMessage,
        restoreAttachments: (attachments) => {
          detach(
            restoreAttachments(attachments, pageSignal),
            Reason.DomCallback,
          );
        },
        onDraftChange: notifyDraftChanged,
      })
    ) {
      return;
    }
    const clipboardData = event.clipboardData;
    if (!clipboardData) {
      return;
    }
    const { files, skippedFolders } = readComposerTransfer(clipboardData);
    const plainText =
      clipboardData.getData("text/plain") || clipboardData.getData("text");
    const textFile = pastedTextFile(
      plainText,
      skippedFolders || files.length > 0,
    );
    if (textFile && uploadFile(textFile)) {
      // The attachment owns this paste; leave the editor and its selection intact.
      event.preventDefault();
      notifyDraftChanged();
      return;
    }
    if (!files.length && !skippedFolders) {
      return;
    }
    // Consume folder-only pastes too, so the editor cannot insert a local path.
    event.preventDefault();
    if (!files.length) {
      return;
    }
    if (plainText) {
      insertPromptMarkdown(plainText);
    }
    let uploaded = false;
    for (const file of files) {
      uploaded = uploadFile(file) || uploaded;
    }
    if (uploaded || plainText) {
      notifyDraftChanged();
    }
  };

  return (
    <div
      className={cn("min-h-0 flex-1", minimumHeightClassName)}
      data-slot="chat-composer-input"
      onClick={(event) => {
        const target = event.target;
        if (
          target instanceof Node &&
          event.currentTarget.contains(target) &&
          !signals.editor.editor.view.dom.contains(target)
        ) {
          focusEditor();
        }
      }}
    >
      <TiptapWorkflowComposer
        signals={signals}
        onDraftChange={notifyDraftChanged}
        actions={actions}
        onPaste={handlePaste}
      />
    </div>
  );
}

// Stop while an empty composer is mid-run; otherwise Send.
function ComposerSendButton({
  action,
  onActivate,
}: {
  action: ComposerPrimaryAction;
  onActivate: () => void;
}) {
  const { t } = useTranslation();
  const sendModeLoadable = useLastLoadable(sendMode$);
  const sendMode =
    sendModeLoadable.state === "hasData" ? sendModeLoadable.data : "enter";
  if (action === "stop") {
    return (
      <Button
        showTooltip
        size="icon-sm"
        variant="interrupt"
        className="shrink-0"
        onClick={onActivate}
        aria-label={t(($) => {
          return $.chat.actions.stop;
        })}
      >
        <Square />
      </Button>
    );
  }
  const sendLabel = t(($) => {
    return $.chat.actions.send;
  });
  const button = (
    <Button
      size="icon-sm"
      className="shrink-0"
      onClick={onActivate}
      disabled={action === "disabled"}
      aria-label={sendLabel}
    >
      <ArrowUp size={18} />
    </Button>
  );
  return (
    <TooltipProvider delay={200}>
      <Tooltip>
        <TooltipTrigger
          render={<span className="inline-flex">{button}</span>}
        />
        <TooltipContent
          role="tooltip"
          side="top"
          className="flex flex-col items-center gap-1 py-1.5"
        >
          <span>{sendLabel}</span>
          <kbd className="whitespace-nowrap font-sans text-xs opacity-70">
            {getShortcutLabel(sendMode === "enter" ? "enter" : "mod+enter")}
          </kbd>
        </TooltipContent>
      </Tooltip>
    </TooltipProvider>
  );
}

function ComposerSendControl({
  signals,
  actions,
}: {
  signals: ComposerSignals;
  actions: ComposerActions;
}) {
  const action = useComposerPrimaryAction(signals, actions);
  const activatePrimaryAction = actions.submit;
  const ensurePushSubscription = useSet(ensurePushSubscription$);
  const rootSignal = useGet(rootSignal$);
  const activate = () => {
    if (action === "stop") {
      detach(activatePrimaryAction(action, rootSignal), Reason.DomCallback);
      return;
    }
    startComposerSubmission(
      {
        action,
        activate: (signal) => {
          return activatePrimaryAction(action, signal);
        },
        ensurePushSubscription,
      },
      rootSignal,
    );
  };
  return <ComposerSendButton action={action} onActivate={activate} />;
}

function ModelConfigurationWarning({
  blocker,
}: {
  blocker: ComposerSubmitBlocker;
}) {
  return (
    <TooltipProvider delay={200}>
      <Tooltip>
        <TooltipTrigger
          render={
            <button
              type="button"
              onClick={blocker.onAction}
              aria-label={`${blocker.actionLabel}: ${blocker.message}`}
              className="inline-flex h-8 shrink-0 items-center gap-1.5 rounded-md px-2 text-xs font-medium text-amber-600 transition-colors hover:bg-amber-500/10 hover:text-amber-700 dark:text-amber-400 dark:hover:text-amber-300"
            >
              <AlertTriangle size={15} />
              <span className="hidden composer-wide:inline">
                {blocker.actionLabel}
              </span>
            </button>
          }
        />
        <TooltipContent side="top" className="max-w-xs text-xs leading-relaxed">
          {blocker.message}
        </TooltipContent>
      </Tooltip>
    </TooltipProvider>
  );
}

function ComposerModelConfigurationWarning({
  signals,
  selection,
  oauthAvailable,
}: {
  signals: ComposerSignals;
  selection: ModelProviderSelection | null;
  oauthAvailable: boolean;
}) {
  const { t } = useTranslation();
  const configureSelectedModel = useSet(signals.model.configureSelectedModel$);
  const pageSignal = useGet(pageSignal$);
  if (selection === null || oauthAvailable) {
    return null;
  }
  return (
    <ModelConfigurationWarning
      blocker={{
        message: t(($) => {
          return $.chat.composer.selectedModelUnavailable;
        }),
        actionLabel: t(($) => {
          return $.chat.composer.configureModel;
        }),
        onAction: () => {
          detach(configureSelectedModel(pageSignal), Reason.DomCallback);
        },
      }}
    />
  );
}

// One quiet trigger for the model. It carries no fill of its own -- the
// composer's control row is a row of quiet controls.
function composerModelPickerTriggerClassName(iconOnly: boolean): string {
  return cn(
    "h-8 w-8 max-w-none justify-center gap-0 overflow-hidden border-transparent bg-transparent px-0 text-sm text-muted-foreground transition-colors",
    "[&>[data-slot=select-value]]:flex [&>[data-slot=select-value]]:items-center [&>[data-slot=select-value]]:justify-center",
    "[&>[data-slot=select-icon]]:hidden",
    !iconOnly &&
      "composer-wide:w-auto composer-wide:max-w-[14rem] composer-wide:justify-start composer-wide:gap-1 composer-wide:px-2 composer-wide:[&>[data-slot=select-value]]:justify-start composer-wide:[&>[data-slot=select-icon]]:block",
    "hover:bg-state-hover hover:text-foreground data-popup-open:bg-state-hover data-popup-open:text-foreground",
    COMPOSER_CONTROL_FOCUS_CLASS,
  );
}

interface ComposerModelPickerControlsProps {
  signals: ComposerSignals;
  value: ModelProviderSelection;
  iconOnly: boolean;
  onChange: (selection: ModelProviderSelection | null) => void;
}

/**
 * The composer chooses only the chat model and how it runs. Images follow the
 * member's settings, so the panel offers no media model. Effort and Fast live
 * in the same panel.
 */
function ComposerModelPickerControls({
  signals,
  value,
  iconOnly,
  onChange,
}: ComposerModelPickerControlsProps) {
  const { t } = useTranslation();
  const open = useGet(signals.model.modelPickerOpen$);
  const setOpen = useSet(signals.model.setModelPickerOpen$);
  return (
    <>
      <ComposerModelPanel
        value={value}
        onChange={onChange}
        placeholder={t(($) => {
          return $.chat.composer.selectModel;
        })}
        triggerClassName={composerModelPickerTriggerClassName(iconOnly)}
        iconOnly={iconOnly}
        open={open}
        onOpenChange={setOpen}
      />
      <ComposerModelSlotDivider />
    </>
  );
}

function ComposerModelSlotDivider() {
  return <div className="mx-0 h-5 w-px bg-divider/60 composer-wide:mx-0.5" />;
}

/** The model slot of a member who can only run Auto; see the menu's note. */
function ComposerSubscriptionLinkingSlot() {
  const available = useSubscriptionLinkingAvailable();
  if (!available) {
    return null;
  }
  return (
    <>
      <SubscriptionLinkingComposerMenu />
      <ComposerModelSlotDivider />
    </>
  );
}

function ComposerModelPickerSlot({
  signals,
  iconOnly,
}: {
  signals: ComposerSignals;
  iconOnly: boolean;
}) {
  const modelSelection = useLastLoadable(signals.model.modelSelection$);
  const lastModelSelection = useLastResolved(signals.model.modelSelection$);
  const selectedModelOauthAvailable =
    useLastResolved(signals.model.selectedModelOauthAvailable$) ?? true;
  const setModelSelection = useSet(signals.model.setModelSelection$);
  const pageSignal = useGet(pageSignal$);
  const models = useLastResolved(userModels$);
  const value =
    modelSelection.state === "hasData"
      ? modelSelection.data
      : (lastModelSelection ?? null);
  const modelPickerLoading = modelSelection.state === "loading";
  const onModelPickerChange = (selection: ModelProviderSelection | null) => {
    detach(setModelSelection(selection, pageSignal), Reason.DomCallback);
  };
  // Auto offers a choice only once a personal subscription adds models.
  const autoOnly =
    models === undefined ||
    models.models.every((runModel) => {
      return isAutoSelectedModel(runModel.id);
    });
  if (models !== undefined && autoOnly) {
    return <ComposerSubscriptionLinkingSlot />;
  }
  if (modelPickerLoading || value === null || autoOnly) {
    return null;
  }

  return (
    <>
      <ComposerModelConfigurationWarning
        signals={signals}
        selection={value}
        oauthAvailable={selectedModelOauthAvailable}
      />
      <ComposerModelPickerControls
        signals={signals}
        value={value}
        iconOnly={iconOnly}
        onChange={onModelPickerChange}
      />
    </>
  );
}

function ComposerModelScopeCard({
  inline,
  label,
  model,
  updating,
  onUseForFutureChats,
}: {
  inline: boolean;
  label: string;
  model: string;
  updating: boolean;
  onUseForFutureChats: (() => void) | undefined;
}) {
  const { t } = useTranslation();
  const action = onUseForFutureChats && (
    <Button
      type="button"
      variant="ghost"
      size="sm"
      className="ml-auto shrink-0 text-xs font-medium text-foreground"
      disabled={updating}
      aria-busy={updating}
      onClick={onUseForFutureChats}
    >
      {updating && <Loader2 className="animate-spin" aria-hidden="true" />}
      {t(($) => {
        return inline
          ? $.chat.composer.setAsDefault
          : $.chat.composer.useForFutureChats;
      })}
    </Button>
  );
  if (inline) {
    const scope = t(($) => {
      return $.chat.composer.thisChatOnly;
    });
    return (
      <div
        role="group"
        aria-label={label}
        aria-live="polite"
        aria-atomic="true"
        className="ml-auto flex min-w-0 shrink-0 max-w-[65%] items-center text-xs text-muted-foreground"
      >
        <div className="hidden min-w-0 items-center composer-scope-inline:flex">
          <span className="hidden truncate composer-wide:block" title={model}>
            {model}
          </span>
          <span
            className="hidden shrink-0 px-1 composer-wide:inline"
            aria-hidden
          >
            ·
          </span>
          <span className="shrink-0">{scope}</span>
          {action}
        </div>
        <Popover>
          <PopoverTrigger
            render={
              <Button
                variant="quiet"
                size="sm"
                className="min-w-0 gap-1 px-2 text-xs composer-scope-inline:hidden"
              />
            }
          >
            <span className="truncate">{scope}</span>
            <ChevronDown aria-hidden />
          </PopoverTrigger>
          <PopoverContent
            side="top"
            align="end"
            aria-label={label}
            className="flex w-auto max-w-[var(--available-width)] flex-col gap-1 p-3 text-sm"
          >
            <span className="font-medium">{model}</span>
            <span className="text-xs text-muted-foreground">
              {onUseForFutureChats
                ? scope
                : t(($) => {
                    return $.chat.composer.ultrafastTemporary;
                  })}
            </span>
            {action}
          </PopoverContent>
        </Popover>
      </div>
    );
  }
  return (
    <ComposerNoticeTray role="group" label={label}>
      <span className="min-w-0 max-w-full text-muted-foreground">
        <span>
          {t(($) => {
            return $.chat.composer.temporarilySwitchTo;
          })}
        </span>{" "}
        <span>{model}</span>
      </span>
      {action}
    </ComposerNoticeTray>
  );
}

function runServiceTier(
  selection: ModelProviderSelection | null | undefined,
): "priority" | "ultrafast" | null {
  return selection?.codexServiceTier === "fast"
    ? "priority"
    : (selection?.codexServiceTier ?? null);
}

function ComposerTemporaryModelNotice({
  inline,
  signals,
}: {
  inline: boolean;
  signals: ComposerSignals;
}) {
  const { t } = useTranslation();
  const selection = useLastResolved(signals.model.modelSelection$);
  const models = useLastResolved(userModels$);
  const [updateLoadable, updatePreference] = useLoadableSet(
    updateUserModelPreference$,
  );
  const pageSignal = useGet(pageSignal$);
  const defaultSelection = resolveDefaultModelSelection(models);
  const selectionServiceTier = runServiceTier(selection);
  const defaultServiceTier = runServiceTier(defaultSelection);
  const modelChanged =
    selection?.selectedModel !== defaultSelection?.selectedModel;
  const serviceTierChanged = selectionServiceTier !== defaultServiceTier;
  const effort = preferredChatReasoningEffort(selection, models);
  const defaultEffort = preferredChatReasoningEffort(defaultSelection, models);
  const effortChanged = effort !== defaultEffort;
  // Compare only against a resolved default; until models load the
  // fixed Auto fallback would misreport the member's saved preference.
  if (
    !selection ||
    !defaultSelection ||
    models === undefined ||
    (!modelChanged && !serviceTierChanged && !effortChanged)
  ) {
    return null;
  }
  const updating = updateLoadable.state === "loading";
  const modelName = selectedModelDisplayName(models, selection.selectedModel);
  const runSpeedLabel = t(($) => {
    if (selectionServiceTier === "ultrafast") {
      return $.settings.models.picker.ultrafast;
    }
    return selectionServiceTier === "priority"
      ? $.settings.models.picker.fast
      : $.settings.models.picker.standard;
  });
  const scopedModelLabel = [
    modelName,
    serviceTierChanged ? runSpeedLabel : undefined,
    effortChanged && effort ? formatChatEffort(effort) : undefined,
  ]
    .filter(Boolean)
    .join(" · ");
  const useForFutureChats = () => {
    if (updating || selectionServiceTier === "ultrafast") {
      return;
    }
    const { selectedModel } = selection;
    detach(
      updatePreference(
        {
          selectedModel,
          serviceTier: selectionServiceTier,
          ...(effort === undefined || selectedModel === null
            ? {}
            : {
                modelSettingsPatch: {
                  model: selectedModel,
                  effort,
                },
              }),
        },
        pageSignal,
      ),
      Reason.DomCallback,
    );
  };
  return (
    <ComposerModelScopeCard
      inline={inline}
      label={t(($) => {
        return $.chat.composer.modelForThisChat;
      })}
      model={scopedModelLabel}
      updating={updating}
      onUseForFutureChats={
        selectionServiceTier === "ultrafast" ? undefined : useForFutureChats
      }
    />
  );
}

// ---------------------------------------------------------------------------
// Main composer
// ---------------------------------------------------------------------------

function ComposerFileInput({ signals }: { signals: ComposerSignals }) {
  const { t } = useTranslation();
  const setFileInput = useSet(signals.draft.setComposerFileInput$);
  const uploadFile = useComposerFileUpload(signals);
  const notifyDraftChanged = useComposerDraftChange(signals);

  return (
    <input
      ref={setFileInput}
      type="file"
      className="hidden"
      aria-label={t(($) => {
        return $.chat.attachments.attach;
      })}
      multiple
      onChange={(event) => {
        const files = event.target.files;
        let uploaded = false;
        if (files) {
          for (const file of files) {
            uploaded = uploadFile(file) || uploaded;
          }
        }
        if (uploaded) {
          notifyDraftChanged();
        }
        event.target.value = "";
      }}
    />
  );
}

function ComposerVoiceDraft({ signals }: { signals: ComposerSignals }) {
  const voicePlayer = useGet(signals.draft.voicePlayer$);
  const voiceClipIds = useGet(signals.draft.voiceClipIds$);
  const clearVoiceClips = useSet(signals.draft.clearVoiceClips$);
  const notifyDraftChanged = useComposerDraftChange(signals);
  const { t } = useTranslation();

  if (!voicePlayer) {
    return null;
  }
  return (
    // The row opens to its height instead of pushing the composer up at once.
    <div
      data-slot="composer-voice-draft"
      className="grid grid-rows-[1fr] transition-[grid-template-rows,opacity] duration-200 ease-[cubic-bezier(0.32,0.72,0,1)] motion-safe:starting:grid-rows-[0fr] motion-safe:starting:opacity-0"
    >
      <div className="min-h-0 overflow-hidden">
        {/* 16px on top as well as at the start, matching the card corner. */}
        <div className="flex flex-wrap items-center gap-2 px-4 pt-4">
          <div className="relative inline-flex items-center">
            <VoiceMessagePlayer
              key={voiceClipIds.join(",")}
              player={voicePlayer}
              variant="compact"
            />
            <IconTooltipButton
              type="button"
              onClick={() => {
                clearVoiceClips();
                notifyDraftChanged();
              }}
              className={ATTACHMENT_REMOVE_BADGE_CLASS}
              aria-label={t(($) => {
                return $.chat.voice.removeDraft;
              })}
            >
              <X size={9} />
            </IconTooltipButton>
          </div>
        </div>
      </div>
    </div>
  );
}

function ComposerOptionsFeedbackBar({ signals }: { signals: ComposerSignals }) {
  const { t } = useTranslation();
  const context = useGet(signals.optionsFeedback.context$);
  const clear = useSet(signals.optionsFeedback.clear$);

  if (!context) {
    return null;
  }

  return (
    <div className="px-4 pt-3">
      <div
        data-testid="composer-options-feedback-chip"
        className="inline-flex max-w-full items-center gap-1.5 rounded-lg border border-border/70 bg-muted/40 px-2.5 py-1 text-xs text-foreground"
      >
        <span className="truncate font-medium">{context.title}</span>
        <span aria-hidden="true" className="shrink-0 text-muted-foreground">
          ·
        </span>
        <span className="truncate text-muted-foreground">
          {context.optionLabel}
        </span>
        <button
          type="button"
          onClick={() => {
            clear();
          }}
          aria-label={t(($) => {
            return $.chat.options.clearFeedbackContext;
          })}
          className="ml-0.5 inline-flex size-4 shrink-0 items-center justify-center rounded text-muted-foreground transition-colors hover:bg-state-hover hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
        >
          <X className="size-3" aria-hidden="true" />
        </button>
      </div>
    </div>
  );
}

function ComposerAttachments({ signals }: { signals: ComposerSignals }) {
  const attachments = useGet(signals.draft.attachments$);
  const removeAttachment = useSet(signals.draft.removeAttachment$);
  const notifyDraftChanged = useComposerDraftChange(signals);

  if (attachments.length === 0) {
    return null;
  }
  return (
    <AttachmentChips
      attachments={attachments}
      previewHost={signals}
      onRemove={(attachment) => {
        removeAttachment(attachment);
        notifyDraftChanged();
      }}
    />
  );
}

function ComposerConnectorConnectDialogs({
  selectedConnector,
  selectedConnectorAccountOptions,
  selectedCustomConnector,
  selectedCustomConnectorAccountOptions,
  connectHostKey,
  onBuiltinClose,
}: {
  readonly selectedConnector: PlatformConnectorCatalogStatusItem | undefined;
  readonly selectedConnectorAccountOptions: DefaultConnectorAccountMutationOptions | null;
  readonly selectedCustomConnector: CustomConnectorResponse | undefined;
  readonly selectedCustomConnectorAccountOptions: CustomConnectorAccountMutationOptions | null;
  /** The composer's registration as the origin of its connections. */
  readonly connectHostKey: string;
  readonly onBuiltinClose: () => void;
}) {
  return (
    <>
      {selectedConnector && selectedConnectorAccountOptions ? (
        <ConnectModal
          item={selectedConnector}
          accountOptions={selectedConnectorAccountOptions}
          onClose={onBuiltinClose}
          origin={{ kind: "composer", hostKey: connectHostKey }}
        />
      ) : null}
      {selectedCustomConnector && selectedCustomConnectorAccountOptions ? (
        <CustomConnectorConnectDialog
          connector={selectedCustomConnector}
          accountOptions={selectedCustomConnectorAccountOptions}
          origin={{ kind: "composer", hostKey: connectHostKey }}
        />
      ) : null}
    </>
  );
}

function composerDirectoryBrowseData(
  browse: PublicConnectorCatalogDiscoveryResponse | null | undefined,
  items: readonly PlatformConnectorCatalogStatusItem[],
) {
  return {
    categoryCounts: browse?.categoryConnectorCounts,
    chipCatalog: browse?.connectors.map(withConnectorCompletion) ?? items,
  };
}

function ComposerConnectorsSlot({
  signals,
  actions,
}: {
  signals: ComposerSignals;
  actions: ComposerConnectorActions;
}) {
  const dialogsOpen = useGet(signals.connector.dialogsOpen$);
  const triggerElement = useGet(signals.connector.triggerElement$);
  const permissions = useGet(signals.connector.chatAccess.permissions$);
  const permissionSignals = useGet(
    signals.connector.chatAccess.permissionSignals$,
  );
  const openAddConnectorsDialog = useSet(
    signals.connector.openAddConnectorsDialog$,
  );
  return (
    <>
      <ConnectorsPopoverButton
        signals={signals}
        onOpenAddDialog={openAddConnectorsDialog}
      />
      <ChatConnectorAccountDialogs signals={signals} />
      {permissions && permissionSignals && (
        <ConnectorPermissionsDialog
          finalFocus={permissions.trigger ?? triggerElement}
          entry={permissions}
          signals={permissionSignals}
        />
      )}
      {dialogsOpen && (
        <ComposerConnectorDialogsSlot signals={signals} actions={actions} />
      )}
    </>
  );
}

/**
 * The add, directory and connect dialogs. Mounted only while one is open,
 * because they need the connector catalog.
 */
function ComposerConnectorDialogsSlot({
  signals,
  actions,
}: {
  signals: ComposerSignals;
  actions: ComposerConnectorActions;
}) {
  const addDialogCatalog = useLastResolved(signals.connector.addDialogCatalog$);
  const addDialogBrowseCatalog = useLastResolved(
    signals.connector.addDialogBrowseCatalog$,
  );
  const addDialogCatalogItems =
    useLastResolved(signals.connector.addDialogCatalogItems$) ?? [];
  const addDialogCustomConnectors =
    useLastResolved(signals.connector.addDialogCustomConnectors$) ?? [];
  const customConnectorState = useLoadable(
    signals.connector.addDialogCustomConnectors$,
  ).state;
  const directoryBrowse = composerDirectoryBrowseData(
    addDialogBrowseCatalog,
    addDialogCatalogItems,
  );
  const connectorUi = useGet(signals.connector.connectorUiState$);
  const updateConnectorUi = useSet(signals.connector.updateConnectorUiState$);
  const openConnectorPermissions = useSet(
    signals.connector.openConnectorPermissions$,
  );
  const directoryFinalFocus = useSet(signals.connector.directoryFinalFocus$);

  const pageSignal = useGet(pageSignal$);
  const selectedCustomConnectorId = connectorUi.selectedCustomConnectorId;
  const selectedCustomConnector = addDialogCustomConnectors.find(
    (connector) => {
      return connector.id === selectedCustomConnectorId;
    },
  );

  const selectedConnector = connectorUi.selectedConnector ?? undefined;
  const selectedConnectorAccountOptions =
    defaultBuiltinConnectorAccountOptions(selectedConnector);
  const selectedCustomConnectorAccountOptions =
    defaultCustomConnectorAccountOptions(selectedCustomConnector);
  const [customAuthorization, connectCustomAuthorization] = useLoadableSet(
    connectCustomConnectorAuthorizationAndContinue$,
  );
  const customAuthorizing = customAuthorization.state === "loading";
  const connectCustom = (connector: CustomConnectorResponse) => {
    const accountOptions = defaultCustomConnectorAccountOptions(connector);
    if (!accountOptions) {
      return;
    }
    if (connector.authMode === "oauth" || connector.authMode === "automatic") {
      detach(
        connectCustomAuthorization(
          {
            connector,
            account: accountOptions.account,
            origin: {
              kind: "composer",
              hostKey: signals.connectorCompletion.connectHostKey,
            },
          },
          pageSignal,
        ),
        Reason.DomCallback,
      );
      return;
    }
    updateConnectorUi({
      showAddDialog: false,
      selectedCustomConnectorId: connector.id,
    });
  };

  const connectorConnectHandlers = (
    connector: PlatformConnectorCatalogStatusItem,
  ): ConnectorConnectHandlers => {
    const connectorSlug = connector.slug;
    const accountOptions = defaultBuiltinConnectorAccountOptions(connector);
    const origin = {
      kind: "composer",
      hostKey: signals.connectorCompletion.connectHostKey,
    } as const;
    return {
      openModal: () => {
        updateConnectorUi({
          showAddDialog: false,
          selectedConnectorSlug: connectorSlug,
          selectedConnector: connector,
        });
      },
      connectBrowserAuth: async (authMethod) => {
        if (!accountOptions) {
          return;
        }
        await actions.connectBrowserAuth(
          {
            connectorSlug,
            method: authMethod,
            options: {
              connectorLabel: connector.label,
              connectorIcon: connector.icon,
              ...accountOptions,
            },
            origin,
          },
          pageSignal,
        );
      },
      connectNoAuth: async (authMethod) => {
        if (!accountOptions) {
          return;
        }
        await actions.connectNoAuth(
          {
            connectorSlug,
            authMethod,
            origin,
            options: {
              connectorLabel: connector.label,
              ...accountOptions,
            },
          },
          pageSignal,
        );
      },
    };
  };

  return (
    <>
      <ComposerConnectorConnectDialogs
        selectedConnector={selectedConnector}
        selectedConnectorAccountOptions={selectedConnectorAccountOptions}
        selectedCustomConnector={selectedCustomConnector}
        selectedCustomConnectorAccountOptions={
          selectedCustomConnectorAccountOptions
        }
        connectHostKey={signals.connectorCompletion.connectHostKey}
        onBuiltinClose={() => {
          updateConnectorUi({
            selectedConnectorSlug: null,
            selectedConnector: null,
          });
        }}
      />
      {connectorUi.showAddDialog && (
        <ConnectorDirectoryDialog
          finalFocus={directoryFinalFocus}
          state={connectorUi}
          onUpdateState={updateConnectorUi}
          categoryCounts={directoryBrowse.categoryCounts}
          loading={addDialogCatalog === undefined || addDialogCatalog === null}
          chipCatalog={directoryBrowse.chipCatalog}
          connectors={addDialogCatalogItems}
          customConnectors={addDialogCustomConnectors}
          customConnectorState={customConnectorState}
          connecting={actions.connecting || customAuthorizing}
          isConnectorConnecting={actions.isConnectorConnecting}
          connectHandlers={connectorConnectHandlers}
          onConnectCustom={connectCustom}
          onConfigurePermissions={(connectorSlug) => {
            const connector = addDialogCatalogItems.find((item) => {
              return item.slug === connectorSlug;
            });
            if (!connector) {
              return;
            }
            openConnectorPermissions({
              slug: connector.slug,
              label: connector.label,
              icon: connector.icon,
              hasPermissions: connector.permissionSummary.hasPermissions,
            });
          }}
          onClose={() => {
            return updateConnectorUi({
              showAddDialog: false,
            });
          }}
        />
      )}
    </>
  );
}

function ComposerIdleControls({
  signals,
  actions,
  connectorActions,
}: {
  signals: ComposerSignals;
  actions: ComposerActions;
  connectorActions: ComposerConnectorActions;
}) {
  const picker = useLastResolved(computersEnabled$) === true;
  const active = useGet(signals.activeProject$);
  const imageMode = useGet(signals.create.mode$) === "image";
  return (
    <>
      {/* A narrow composer lays these out as the footer's own items, at the
          footer's 4px gap, so the task row can order itself above them. */}
      <div className="contents text-muted-foreground composer-wide:flex composer-wide:min-w-0 composer-wide:items-center composer-wide:gap-1.5">
        <ComposerAddMenuSlot signals={signals} />
        <ComposerTemplatePreviewSlot signals={signals} />
        <ComposerConnectorsSlot signals={signals} actions={connectorActions} />
        {picker ? (
          <ComposerProjectRow project={active} signals={signals} />
        ) : (
          <ComposerProjectControl signals={signals} />
        )}
        <ComposerTaskControls projectPicker={picker} signals={signals}>
          <ComposerTools signals={signals} />
        </ComposerTaskControls>
      </div>
      <div className="ml-auto flex shrink-0 items-center gap-1 composer-wide:gap-2">
        <ComposerModelPickerSlot signals={signals} iconOnly={imageMode} />
        <MicButton signals={signals} />
        <ComposerSendControl signals={signals} actions={actions} />
      </div>
    </>
  );
}

function ComposerFooter({
  signals,
  children,
}: {
  signals: ComposerSignals;
  children: ReactNode;
}) {
  const { t } = useTranslation();
  const voiceDraftLoadable = useLastLoadable(signals.voice.state$);
  const voiceDraft =
    voiceDraftLoadable.state === "hasData"
      ? voiceDraftLoadable.data
      : undefined;
  const capture = useGet(signals.voice.capture$);
  // The tray takes over while the microphone is still opening, so a start
  // never waits on the device with nothing to show for it.
  const captureStarting = useGet(signals.voice.captureStarting$);
  const status =
    capture || captureStarting
      ? "recording"
      : voiceDraftLoadable.state === "hasError"
        ? "failed"
        : voiceDraft?.status === "recording"
          ? "recorded"
          : voiceDraft?.status;
  const activeVoiceDraftStatus: Exclude<
    ComposerVoiceInputStatus,
    "idle"
  > | null = status !== undefined && status !== "idle" ? status : null;
  return (
    <div
      className={cn(
        // One row that wraps. A control that does not fit takes the next line
        // instead of pressing on the one beside it, so the footer has no width
        // at which it has to be told to squeeze its gaps and padding shut.
        "flex shrink-0 flex-wrap items-center gap-1 composer-wide:gap-2",
        // The tray sits 12px from the card on three sides: the card's 24px
        // radius minus the tray's 12px keeps both corners concentric.
        activeVoiceDraftStatus ? "p-3" : "px-4 pb-4 pt-1",
      )}
    >
      <VoiceDraftFooter
        signals={signals}
        status={status}
        recordingAvailable={Boolean(voiceDraft?.recording)}
        recordedDurationMs={
          ((voiceDraft?.recording?.sampleCount ?? 0) /
            VOICE_DRAFT_PCM_SAMPLE_RATE) *
          1000
        }
        voiceMessage={
          voiceDraftLoadable.state === "hasError"
            ? t(($) => {
                return $.chat.voice.storageFailed;
              })
            : voiceDraft?.message
        }
      >
        {children}
      </VoiceDraftFooter>
    </div>
  );
}

function readComposerTransfer(data: DataTransfer) {
  const items = Array.from(data.items).filter((item) => {
    return item.kind === "file";
  });
  if (!items.length) {
    return { files: Array.from(data.files), skippedFolders: false };
  }

  const files: File[] = [];
  let skippedFolders = false;
  for (const item of items) {
    // getAsFile() can return a file-like placeholder for a directory.
    if (item.webkitGetAsEntry?.()?.isDirectory) {
      skippedFolders = true;
      continue;
    }
    const file = item.getAsFile();
    if (file) {
      files.push(file);
    }
  }
  if (skippedFolders) {
    toast.error(
      i18n.t(($) => {
        return $.chat.attachments.foldersUnsupported;
      }),
    );
  }
  return { files, skippedFolders };
}

function containsFiles(dataTransfer: DataTransfer): boolean {
  return (
    dataTransfer.types.includes("Files") ||
    Array.from(dataTransfer.items).some((item) => {
      return item.kind === "file";
    })
  );
}

function ComposerCard({
  signals,
  layout,
}: {
  signals: ComposerSignals;
  layout: ComposerLayout;
}) {
  const actions = useComposerActions(signals);
  const connectorActions = useComposerConnectorActions();
  const hasTemplateAttachment = useGet(signals.template.hasTemplateAttachment$);
  const dragOver = useGet(signals.draft.dragOver$);
  const setDragOver = useSet(signals.draft.setDragOver$);
  const uploadFile = useComposerFileUpload(signals);
  const notifyDraftChanged = useComposerDraftChange(signals);
  const layoutHeightClassNames = composerLayoutHeightClassNames(
    signals.editor,
    hasTemplateAttachment,
    layout,
  );

  return (
    <Card
      data-slot="chat-composer-card"
      surface="composer"
      className={cn(
        "z-10",
        "[@media(display-mode:standalone)]:[[data-chat-composer]_&]:scroll-mb-4",
        // In a card the composer is an in-card surface and takes its radius.
        layout === "card" &&
          "rounded-surface-compact [&_.ProseMirror_p]:pl-0 [&_[data-feedback-item]]:min-h-0",
        dragOver && "outline outline-2 outline-blue-400/60",
      )}
      onDrop={(event) => {
        if (!containsFiles(event.dataTransfer)) {
          return;
        }
        event.preventDefault();
        setDragOver(false);
        const { files } = readComposerTransfer(event.dataTransfer);
        let uploaded = false;
        for (const file of files) {
          uploaded = uploadFile(file) || uploaded;
        }
        if (uploaded) {
          notifyDraftChanged();
        }
      }}
      onDragOver={(event) => {
        if (!containsFiles(event.dataTransfer)) {
          return;
        }
        event.preventDefault();
        setDragOver(true);
      }}
      onDragLeave={(event) => {
        if (!event.currentTarget.contains(event.relatedTarget as Node)) {
          setDragOver(false);
        }
      }}
    >
      <CardContent className="overflow-hidden rounded-[inherit] p-0">
        <div
          ref={actions.bind}
          className={cn("flex flex-col", layoutHeightClassNames.shell)}
        >
          <ComposerVoiceDraft signals={signals} />
          <ComposerAttachments signals={signals} />
          <ComposerOptionsFeedbackBar signals={signals} />
          <ComposerInputSlot
            signals={signals}
            actions={actions}
            minimumHeightClassName={layoutHeightClassNames.input}
          />
          {/* Voice trays share 8px/12px outer spacing so their surfaces stay
              aligned through handoff; the live tray's discard button sits in
              its own 4px start padding. */}
          <ComposerFooter key={signals.voice.key} signals={signals}>
            <ComposerIdleControls
              signals={signals}
              actions={actions}
              connectorActions={connectorActions}
            />
          </ComposerFooter>
        </div>
      </CardContent>
    </Card>
  );
}

export function ChatComposer({
  signals,
  showPendingItems = true,
  layout = "default",
  discovery,
}: ChatComposerProps) {
  const picker = useLastResolved(computersEnabled$) === true;
  const setLifecycleRef = useSet(signals.setLifecycleRef$);
  const paidNotice = useComposerPaidToolNotice(signals);
  const modelNotice =
    !paidNotice && signals.model.temporaryModelNoticeEnabled ? (
      <ComposerTemporaryModelNotice signals={signals} inline={false} />
    ) : null;
  return (
    <>
      {/* The composer group's width, named once. The card is not the container
          itself: the model-scope notice and the pending-items strip are its
          siblings at exactly this width, and a control that reads a width it is
          not inside reads the window instead. */}
      <div
        ref={setLifecycleRef}
        className="@container/composer relative flex w-full min-w-0 flex-col"
      >
        {paidNotice}
        {modelNotice}
        {picker && discovery}
        {showPendingItems && (
          <PendingItemsStrip signals={signals} picker={picker} />
        )}
        {!picker && discovery}
        <ComposerCard signals={signals} layout={layout} />
        <ImageAnnotationEditor signals={signals.imageAnnotation} />
      </div>
    </>
  );
}
