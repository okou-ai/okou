import { pageSignal$ } from "../../signals/page-signal.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  composerRoundControls$,
  composerVoiceOnly$,
  featureSwitches$,
  presentationColorThemes$,
} from "../../signals/external/feature-switch.ts";
import { AmbientPreview } from "./ambient-preview.tsx";
import { useGoogleDrivePickerMenuItem } from "./google-drive-picker-menu.tsx";

import { BuiltinTemplateError } from "./builtin-template-error.tsx";
import { useBuiltinTemplateCatalog } from "./use-builtin-template-catalog.ts";
import type { BuiltinTemplateCatalog } from "../../signals/external/builtin-template-catalog.ts";

import { formatChatEffort } from "./components/chat-effort-controls.tsx";

import { DocumentTemplatePreviewPage } from "./document-template-preview-page.tsx";

import type {
  ComposerVoiceInputStatus,
  ComposerVoicePendingAction,
} from "../../signals/okou-page/composer-voice-input.ts";
import { MAX_VOICE_MESSAGE_SAMPLES } from "../../signals/external/voice-draft-store.ts";
import type { VoiceLevelSample } from "../../signals/voice-io/voice-draft-capture.ts";
import { VOICE_DRAFT_PCM_SAMPLE_RATE } from "../../signals/voice-io/voice-draft-pcm.ts";
import {
  useComposerActions,
  useComposerPrimaryAction,
  type ComposerActions,
} from "./composer-actions.ts";
import {
  ComposerAddMenu,
  type ComposerAddMenuGroup,
} from "./composer-add-menu.tsx";

import type { HomeExploreKind } from "../../signals/okou-page/composer-home.ts";
import type { ComposerTask } from "../../signals/okou-page/composer-task-chips.ts";
import { ComposerTaskControls } from "./composer-create.tsx";
import { ComposerTools } from "./composer-tools.tsx";
import { useComposerCapabilities } from "./composer-capabilities.ts";
import { Collapsible } from "@base-ui/react/collapsible";
import { ComposerProjectRow } from "../projects/composer-project-picker.tsx";

import { useCustomTemplateRecommendations } from "./use-custom-template-recommendations.ts";
import { TemplateSuggestionCard } from "./composer-template-suggestion.tsx";
// TODO(#8609): split large components to comply with max-lines-per-function (128)
// oxlint-disable max-lines-per-function
import type { GenerationTemplateRequest } from "@okouai/api-contracts/contracts/chat-threads";

import type { UserTemplateKind } from "@okouai/api-contracts/contracts/user-templates";
import type { BuiltinPresentationTemplateItem as PresentationTemplateItem } from "@okouai/api-contracts/contracts/builtin-templates";
import { r2ImageTransformUrl } from "@okouai/core/r2-image-transform";
import {
  TabsContent,
  ElapsedTime,
  getShortcutLabel,
  IconButton,
  ScrollArea,
  ScrollBar,
} from "@okouai/ui";
import { Button, type ButtonProps } from "@okouai/ui/components/ui/button";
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
import { TooltipHint, TooltipProvider } from "@okouai/ui/components/ui/tooltip";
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
  Globe,
  Image as ImageIcon,
  Loader2,
  Mic,
  Paperclip,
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
import { ApiError } from "../../lib/api-error.ts";
import { StorageUploadError } from "../../lib/storage-upload-error.ts";
import {
  COMPOSER_VOICE_INPUT_ARIA_KEY_SHORTCUTS,
  COMPOSER_VOICE_INPUT_SHORTCUT,
} from "../../lib/composer-voice-input-shortcut.ts";

import {
  updateUserModelPreference$,
  userModels$,
} from "../../signals/external/user-models.ts";
import { isAutoSelectedModel } from "@okouai/core/auto-run-model";
import type { RestorableAttachment } from "../../signals/okou-page/chat-draft.ts";
import {
  readChatMessageFromClipboard,
  type ChatClipboardPayload,
} from "../../signals/okou-page/clipboard.ts";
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

import type { ComposerTemplateAttachment } from "../../signals/okou-page/tiptap-workflow-composer.ts";
import { shouldUseUserMessage } from "../../signals/okou-page/user-message-document-codec.ts";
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
import { mediaQuoteThumbnailUrl } from "../../lib/media-quote.ts";
import {
  ATTACHMENT_REMOVE_BADGE_CLASS,
  AttachmentChips,
  FILE_CHIP_CLASSES,
} from "./attachment-chips.tsx";
import { VoiceMessagePlayer } from "./voice-message-player.tsx";
import { ComposerModelPanel } from "./components/composer-model-panel.tsx";
import {
  selectedModelDisplayName,
  type ModelProviderSelection,
} from "./components/model-provider-picker.tsx";

import type { ComposerPasteEvent } from "./composer-input-types.ts";
import { ComposerNoticeTray } from "./composer-notice-tray.tsx";
import {
  TEMPLATE_PAGE_FILL,
  TemplateCategoryBody,
  type TemplatePage,
  TemplateCategoryFilter,
  TemplateSearchResults,
  templatePageQuery,
} from "./template-category-filter.tsx";
import { matchesTemplateQuery } from "./template-search.ts";
import {
  TemplateCoverImage,
  useAmbientClipEvents,
} from "./website-motion-preview.tsx";
import { ComposerRail } from "./composer-rail.tsx";
import {
  TEMPLATE_CARD,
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

import { CustomTemplatePreviewSlot } from "./custom-template-preview-slot.tsx";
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
  TemplatePictureGallery,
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

function PendingItemsStrip({ signals }: { signals: ComposerSignals }) {
  const { t } = useTranslation();
  const pendingEvents =
    useLastResolved(signals.queue.pendingEvents$) ??
    ([] satisfies readonly ComposerPendingEvent[]);
  const removeAutomationEvent = useSet(signals.queue.removeAutomationEvent$);
  const viewSignal = useViewSignal();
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
                removeAutomationEvent(item.id, viewSignal),
                Reason.DomCallback,
              );
            }}
          />
        );
      })}
    </div>
  );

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
// Presentation template previews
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

function resolvePresentationTemplateTheme(
  item: PresentationTemplateItem,
  savedThemeId: string | undefined,
): PresentationTemplateTheme {
  if (savedThemeId !== undefined) {
    const saved = PRESENTATION_TEMPLATE_THEME_OPTIONS.find((theme) => {
      return theme.id === savedThemeId;
    });
    if (saved !== undefined) {
      return saved;
    }
  }
  return findPresentationTemplateTheme(
    defaultPresentationTemplateThemeId(item),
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

const INITIAL_EAGER_THUMBNAIL_COUNT = 6;

function PresentationTemplateThemePlaceholder({
  theme,
  className,
}: {
  readonly theme: PresentationTemplateThemeOption;
  readonly className?: string;
}) {
  const [bg, surface, ink, , accent] = theme.colors;
  return (
    <div
      aria-hidden="true"
      data-template-theme-placeholder={theme.id}
      className={cn(
        "pointer-events-none absolute inset-0 flex flex-col justify-between p-[10%]",
        className,
      )}
      style={{ backgroundColor: bg }}
    >
      <span
        className="block h-[8%] w-[26%] rounded-full opacity-70 motion-safe:animate-pulse"
        style={{ backgroundColor: accent }}
      />
      <div className="flex flex-col gap-[8%] motion-safe:animate-pulse">
        <span
          className="block h-[10%] w-[72%] rounded-full opacity-20"
          style={{ backgroundColor: ink }}
        />
        <span
          className="block h-[10%] w-[48%] rounded-full opacity-15"
          style={{ backgroundColor: ink }}
        />
      </div>
      <span
        className="block h-[22%] w-full rounded-sm opacity-60 motion-safe:animate-pulse"
        style={{ backgroundColor: surface }}
      />
    </div>
  );
}

function PresentationTemplateHtmlFrame({
  html,
  title,
  dataTestId,
  className,
  loading,
  onFrameLoad,
  slideIndex,
}: {
  readonly html: string | null;
  readonly title: string;
  readonly dataTestId?: string;
  readonly className?: string;
  readonly loading?: "eager" | "lazy";
  readonly onFrameLoad: (
    frame: HTMLIFrameElement,
    slideIndex: number | undefined,
  ) => void;
  readonly slideIndex?: number;
}) {
  if (html === null) {
    return null;
  }
  return (
    <iframe
      key={html}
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
        onFrameLoad(event.currentTarget, slideIndex);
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
  const slideDocuments = useLoadable(
    signals.template.openedTemplateSlideDocuments$,
  );
  const onFrameLoad = useSet(signals.template.onOpenedTemplateFrameLoad$);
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
  const defaultThemeId = defaultPresentationTemplateThemeId(item);
  const selectedThemeId = visibleDetailPreview?.themeId ?? defaultThemeId;
  const selectedTheme = hasThemes
    ? findPresentationTemplateTheme(selectedThemeId)
    : undefined;
  const needsHtmlThumbnails =
    selectedTheme !== undefined && selectedTheme.id !== defaultThemeId;
  const selectedThemeCss = selectedTheme
    ? presentationTemplateThemeCss(selectedTheme)
    : "";
  const htmlPreviewFailed = slideDocuments.state === "hasError";
  const documents =
    slideDocuments.state === "hasData" &&
    slideDocuments.data?.embedUrl === item.embedUrl
      ? slideDocuments.data.slides
      : null;
  const detailSlideCount =
    documents?.length ?? presentationTemplateSlideCount(item);
  const activeSlideIndex = Math.min(
    visibleDetailPreview?.index ?? 0,
    detailSlideCount - 1,
  );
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
            onFrameLoad={onFrameLoad}
            activeSlideIndex={activeSlideIndex}
            slideCount={detailSlideCount}
            lowResolutionImage={detailLowResolutionImage}
            highResolutionImage={detailHighResolutionImage}
            placeholderTheme={
              needsHtmlThumbnails && activeSlideIndex > 0 && !htmlPreviewFailed
                ? selectedTheme
                : undefined
            }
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
              const useThemePlaceholder =
                slideIndex > 0 &&
                needsHtmlThumbnails &&
                !htmlPreviewFailed &&
                selectedTheme !== undefined;
              return (
                <>
                  {useThemePlaceholder ? (
                    <PresentationTemplateThemePlaceholder
                      theme={selectedTheme}
                    />
                  ) : (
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
                  )}
                  {needsHtmlThumbnails ? (
                    <PresentationTemplateHtmlFrame
                      html={documents?.[slideIndex]?.thumbnailHtml ?? null}
                      onFrameLoad={onFrameLoad}
                      loading={
                        slideIndex < INITIAL_EAGER_THUMBNAIL_COUNT
                          ? "eager"
                          : "lazy"
                      }
                      className="transition-opacity duration-150 motion-reduce:transition-none"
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
                  ) : null}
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
  onFrameLoad,
  activeSlideIndex,
  slideCount,
  lowResolutionImage,
  highResolutionImage,
  placeholderTheme,
  documents,
  hasBeats = false,
  onAdvanceBeat,
  onChange,
  onKeyDown,
}: {
  readonly title: string;
  readonly singleColumn?: boolean;
  readonly focusRef: RefCallback<HTMLDivElement>;
  readonly onFrameLoad: (
    frame: HTMLIFrameElement,
    slideIndex: number | undefined,
  ) => void;
  readonly activeSlideIndex: number;
  readonly slideCount: number;
  readonly lowResolutionImage: string;
  readonly highResolutionImage: string;
  readonly placeholderTheme?: PresentationTemplateThemeOption;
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
      {placeholderTheme !== undefined ? (
        <PresentationTemplateThemePlaceholder
          theme={placeholderTheme}
          className="z-20"
        />
      ) : (
        <ProgressiveTemplatePreviewImage
          dataTestId={`${title} detail image preview`}
          highResolutionUrl={highResolutionImage}
          lowResolutionUrl={lowResolutionImage}
        />
      )}
      {/* Only the active slide and its immediate neighbors stay mounted on the
          stage so stepping forward or back swaps frames that are already
          painted without holding every slide iframe in memory. */}
      {documents?.map((slideDocument, slideIndex) => {
        if (Math.abs(slideIndex - activeSlideIndex) > 1) {
          return null;
        }
        const active = slideIndex === activeSlideIndex;
        return (
          <PresentationTemplateHtmlFrame
            key={slideDocument.id}
            html={slideDocument.html}
            slideIndex={slideIndex}
            onFrameLoad={onFrameLoad}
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
      className="flex h-5 w-8 shrink-0 flex-col justify-between rounded p-1 ring-1 ring-inset ring-foreground/10"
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
  kind = "presentation",
}: {
  signals: ComposerSignals;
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
 * The presentation catalog as the shelf and the template page both offer it,
 * grouped into its category tabs.
 */
function usePresentationTemplatePanels() {
  const { t } = useTranslation();
  const { catalog, isLoading } = useBuiltinTemplateCatalog();
  const items = catalog?.presentations ?? [];
  const all = t(($) => {
    return $.documentTemplates.categories.all;
  });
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
  return { isLoading, catalogReady: catalog !== null, panels };
}

export function ComposerPresentationRecommendations({
  signals,
  page,
}: {
  readonly page: TemplatePage;
  readonly signals: ComposerSignals;
}) {
  const { t } = useTranslation();
  const query = templatePageQuery(page);
  const custom = useCustomTemplateRecommendations(
    signals,
    "presentation",
  ).filter((template) => {
    return matchesTemplateQuery(query, template.title);
  });
  const { isLoading, catalogReady, panels } = usePresentationTemplatePanels();
  const category = useGet(signals.taskChips.presentationCategory$);
  const selectCategory = useSet(signals.taskChips.selectPresentationCategory$);
  const activePanel =
    panels.find((panel) => {
      return panel.value === category;
    }) ?? panels[0]!;
  const all = activePanel.value === "all";
  const items = activePanel.items.filter((item) => {
    return matchesTemplateQuery(
      query,
      [item.title, item.englishTitle],
      [item.slug],
    );
  });
  const label = t(($) => {
    return $.chat.taskChips.presentationTemplates;
  });
  return (
    <div
      className={TEMPLATE_PAGE_FILL}
      role="group"
      aria-label={label}
      aria-busy={isLoading || undefined}
    >
      <BuiltinTemplateError />
      <TemplateCategoryFilter
        label={t(($) => {
          return $.ideation.categoryFilter;
        })}
        value={activePanel.value}
        onValueChange={selectCategory}
        categories={panels}
      >
        <TabsContent
          value={activePanel.value}
          className={cn(
            "@max-sm:[&_[data-rail-track]]:grid-cols-2",
            TEMPLATE_PAGE_FILL,
          )}
        >
          <TemplateCategoryBody>
            <TemplateSearchResults
              page={page}
              catalogReady={catalogReady}
              count={items.length + (all ? custom.length : 0)}
            >
              <PresentationRail
                signals={signals}
                items={items}
                custom={custom}
                all={all}
                isLoading={isLoading}
                searching={query !== ""}
              />
            </TemplateSearchResults>
          </TemplateCategoryBody>
        </TabsContent>
      </TemplateCategoryFilter>
    </div>
  );
}

function PresentationColorSwatches({
  item,
  theme,
  onPreview,
}: {
  readonly item: PresentationTemplateItem;
  readonly theme: PresentationTemplateThemeOption;
  readonly onPreview: () => void;
}) {
  const { t } = useTranslation();
  const label = t(($) => {
    return $.chat.taskChips.colorPlay;
  });
  return (
    <IconButton
      aria-label={[label, item.title].join(" · ")}
      aria-haspopup="dialog"
      className="h-7 w-full"
      onClick={onPreview}
    >
      <PresentationTemplateThemeSwatch item={item} theme={theme} />
    </IconButton>
  );
}

function ThemedPresentationTemplateCard({
  item,
  signals,
  onPreview,
  onSelect,
}: {
  readonly item: PresentationTemplateItem;
  readonly signals: ComposerSignals;
  readonly onPreview: () => void;
  readonly onSelect: (value: GenerationTemplateRequest) => void;
}) {
  const themeIdBySlug = useGet(
    signals.template.presentationTemplateThemeIdBySlug$,
    {
      equalityFn: (previous, next) => {
        return previous[item.slug] === next[item.slug];
      },
    },
  );
  const selectedTheme = resolvePresentationTemplateTheme(
    item,
    themeIdBySlug[item.slug],
  );
  return (
    <TemplateSuggestionCard
      title={item.title}
      captionAction={
        <PresentationColorSwatches
          item={item}
          theme={selectedTheme}
          onPreview={onPreview}
        />
      }
      previewTone={lightPresentationCovers.has(item.slug) ? "light" : "dark"}
      onPreview={onPreview}
      onSelect={() => {
        onSelect(
          toPresentationGenerationTemplate(
            item,
            presentationTemplateColorSystemId(selectedTheme.id),
          ),
        );
      }}
    >
      <TemplateCoverImage
        coverUrl={presentationTemplateCoverImage(item, selectedTheme)}
        ambient
      />
    </TemplateSuggestionCard>
  );
}

function PresentationRail({
  signals,
  items,
  custom,
  all,
  isLoading,
  searching,
}: {
  readonly signals: ComposerSignals;
  readonly items: readonly PresentationTemplateItem[];
  readonly custom: ReturnType<typeof useCustomTemplateRecommendations>;
  readonly all: boolean;
  readonly isLoading: boolean;
  readonly searching: boolean;
}) {
  const { t } = useTranslation();
  const selection = useComposerTemplateSelection(signals);
  const previewRecommendation = useSet(signals.template.previewRecommendation$);
  const colorThemesEnabled = useGet(presentationColorThemes$);
  const clipEvents = useAmbientClipEvents();
  const leading = all
    ? [
        // Importing answers no search, so a search sets it aside.
        ...(searching
          ? []
          : [<TemplateImportCard key="import" signals={signals} />]),
        ...custom.map((template) => {
          return (
            <TemplateSuggestionCard
              key={template.id}
              title={template.title}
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
            </TemplateSuggestionCard>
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
          const onPreview = () => {
            previewRecommendation({
              type: "presentation",
              select: (themeIdBySlug) => {
                return presentationTemplatePreviewSelection(
                  item,
                  themeIdBySlug,
                );
              },
            });
          };
          if (colorThemesEnabled && hasPresentationTemplateThemes(item)) {
            return (
              <ThemedPresentationTemplateCard
                key={item.slug}
                item={item}
                signals={signals}
                onPreview={onPreview}
                onSelect={selection.onChange}
              />
            );
          }
          const showcase = ambientShowcase(item);
          return (
            <TemplateSuggestionCard
              key={item.slug}
              title={item.title}
              previewEvents={showcase ? clipEvents : undefined}
              previewTone={
                lightPresentationCovers.has(item.slug) ? "light" : "dark"
              }
              onPreview={onPreview}
              onSelect={() => {
                selection.onChange(toPresentationGenerationTemplate(item));
              }}
            >
              <TemplateCoverImage
                coverUrl={presentationTemplateCoverImage(item)}
                previewVideoUrl={showcase?.clip}
                ambient
              />
              {showcase && all && (
                <span className="pointer-events-none absolute bottom-2 left-2 rounded-md bg-[rgb(0_0_0/0.55)] px-1.5 py-0.5 text-xs text-[#ffffff]">
                  {t(($) => {
                    return $.chat.taskChips.motionBadge;
                  })}
                </span>
              )}
            </TemplateSuggestionCard>
          );
        })),
  ];
  return (
    <ComposerRail
      page
      rail="templates:presentation"
      itemWidth={200}
      items={cards}
    />
  );
}

function BrandGuideGallery({
  signals,
  title,
  pages,
}: {
  readonly signals: ComposerSignals;
  readonly title: string;
  readonly pages: readonly string[];
}) {
  const index = useGet(signals.template.imagePage$);
  const select = useSet(signals.template.selectImagePage$);
  const startSwipe = useSet(signals.template.beginImageSwipe$);
  const endSwipe = useSet(signals.template.swipeImagePage$);
  const focus = useSet(signals.template.focusTemplatePreviewRef$);
  return (
    <div className={TEMPLATE_DETAIL_BODY}>
      <div className={TEMPLATE_DETAIL_GRID_SINGLE_COLUMN}>
        <TemplatePictureGallery
          title={title}
          pictures={pages}
          singleColumn
          requestedIndex={index}
          selectPage={select}
          focusRef={focus}
          onTouchStart={(event) => {
            startSwipe(
              event.touches.length === 1 ? event.touches.item(0) : null,
            );
          }}
          onTouchEnd={(event) => {
            endSwipe(
              event.touches.length === 0 ? event.changedTouches.item(0) : null,
            );
          }}
        />
      </div>
    </div>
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
  const image = useGet(signals.template.imagePreview$);
  const confirmImagePreview = useSet(
    signals.template.confirmImageTemplatePreview$,
  );
  const lifetime = useViewSignal();
  const showcase = previewItem && ambientShowcase(previewItem);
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
        height={showcase ? "content" : 760}
        contentClassName="flex flex-col gap-0 overflow-hidden p-0"
        aria-describedby={undefined}
      >
        {image ? (
          <>
            <DialogHeader className="shrink-0 px-6 py-5 pr-14">
              <DialogTitle className="truncate">
                {image.attachment.title}
              </DialogTitle>
            </DialogHeader>
            {image.pages ? (
              <BrandGuideGallery
                signals={signals}
                title={image.attachment.title}
                pages={image.pages}
              />
            ) : (
              <div className="flex min-h-0 flex-1 items-center justify-center bg-muted">
                {image.url ? (
                  <img
                    src={image.url}
                    alt={image.attachment.title}
                    className="size-full object-contain"
                  />
                ) : (
                  <ImageIcon aria-hidden />
                )}
              </div>
            )}
            <div
              className={
                image.pages
                  ? TEMPLATE_DETAIL_FOOTER
                  : "flex shrink-0 justify-end p-4"
              }
            >
              <Button
                onClick={() => {
                  detach(
                    confirmImagePreview(image, lifetime),
                    Reason.DomCallback,
                  );
                }}
              >
                {t(($) => {
                  return $.artifacts.templates.useThisTemplate;
                })}
              </Button>
            </div>
          </>
        ) : documentPreview ? (
          <DocumentTemplatePreviewPage
            signals={signals}
            item={documentPreview}
            onBack={close}
            onSelect={(item) => {
              onChange(toDocumentGenerationTemplate(item));
            }}
          />
        ) : previewItem && showcase ? (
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

function presentationTemplatePreviewSelection(
  item: PresentationTemplateItem,
  themeIdBySlug: Readonly<Record<string, string>>,
  slideIndex = 0,
) {
  if (!hasPresentationTemplateThemes(item)) {
    return {
      index: Math.max(0, Math.floor(slideIndex)),
      item,
      themeCss: "",
      themeId: defaultPresentationTemplateThemeId(item),
    };
  }
  const selectedTheme = resolvePresentationTemplateTheme(
    item,
    themeIdBySlug[item.slug],
  );
  return {
    index: Math.max(0, Math.floor(slideIndex)),
    item,
    themeCss: presentationTemplateThemeCss(selectedTheme),
    themeId: selectedTheme.id,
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
  const confirmTemplatePreview = useSet(
    signals.template.confirmTemplatePreviewSelection$,
  );
  const viewSignal = useViewSignal();
  const { catalog: builtinCatalog } = useBuiltinTemplateCatalog();
  const select = (value: GenerationTemplateRequest) => {
    // The dialog restores focus after its exit animation, later than insertion.
    detach(
      confirmTemplatePreview(
        value,
        selectedComposerTemplateAttachment(value, builtinCatalog),
        viewSignal,
      ),
      Reason.DomCallback,
    );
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

function MicButton({
  signals,
  shape,
  starting,
  onStart,
}: {
  signals: ComposerSignals;
  shape: ButtonProps["shape"];
  starting: boolean;
  onStart: () => void;
}) {
  const available = useGet(audioInputAvailable$);
  // The last resolved status keeps this control stable while a composer
  // target reads its stored draft; run$ awaits that read before acting.
  const voiceDraftStatus = useLastResolved(signals.voice.state$)?.status;
  const draftLoading = voiceDraftStatus === undefined;

  if (!available) {
    return null;
  }

  return (
    <TooltipHint
      delay={300}
      role="tooltip"
      side="top"
      className="flex flex-col items-center gap-1 py-1.5"
      render={
        <Button
          type="button"
          variant="quiet"
          size="icon-sm"
          iconSize="md"
          shape={shape}
          className={cn("relative shrink-0 @max-[20rem]/composer:w-7", {
            // Background draft checks should not dim the mic on thread
            // switches. A start dims it until the recording tray takes
            // over, which happens once the microphone begins opening.
            "disabled:opacity-100": draftLoading && !starting,
          })}
          data-composer-voice-toggle
          onClick={onStart}
          disabled={starting || draftLoading}
          aria-label={micButtonAriaLabel(starting)}
          aria-busy={starting}
          aria-keyshortcuts={COMPOSER_VOICE_INPUT_ARIA_KEY_SHORTCUTS}
        >
          <Mic />
        </Button>
      }
    >
      <span>{micButtonTooltip(starting)}</span>
      <kbd className="whitespace-nowrap font-sans text-xs opacity-70">
        {getShortcutLabel(COMPOSER_VOICE_INPUT_SHORTCUT)}
      </kbd>
    </TooltipHint>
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
  const voiceOnly = useGet(composerVoiceOnly$);
  const voiceLabel = t(($) => {
    return voiceOnly ? $.chat.voice.sendRecording : $.chat.voice.voiceOption;
  });
  return (
    <TooltipProvider delay={300}>
      <div className="flex shrink-0 items-center gap-1.5">
        {!voiceOnly && (
          <TooltipHint
            role="tooltip"
            side="top"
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
          >
            {t(($) => {
              return $.chat.voice.insertVoiceRecording;
            })}
          </TooltipHint>
        )}
        <TooltipHint
          role="tooltip"
          side="top"
          className="flex flex-col items-center gap-1 py-1.5"
          render={
            <Button
              type="button"
              variant="default"
              size={voiceOnly ? "icon-sm" : "sm"}
              iconSize={voiceOnly ? "md" : undefined}
              className="shrink-0"
              aria-label={voiceOnly ? voiceLabel : undefined}
              data-composer-voice-toggle
              aria-keyshortcuts={COMPOSER_VOICE_INPUT_ARIA_KEY_SHORTCUTS}
              disabled={voiceOnly ? voiceDisabled : textDisabled}
              onClick={voiceOnly ? onVoice : onText}
            >
              {voiceOnly ? (
                <ArrowUp aria-hidden="true" />
              ) : (
                t(($) => {
                  return $.chat.voice.textOption;
                })
              )}
            </Button>
          }
        >
          <span>
            {voiceOnly
              ? voiceLabel
              : t(($) => {
                  return $.chat.voice.transcribeToText;
                })}
          </span>
          <kbd className="whitespace-nowrap font-sans text-xs opacity-70">
            {getShortcutLabel(COMPOSER_VOICE_INPUT_SHORTCUT)}
          </kbd>
        </TooltipHint>
      </div>
    </TooltipProvider>
  );
}

function VoiceDraftRecordedTray({
  recordingAvailable,
  voiceMessage,
  textActionFailed,
  failure,
  onDiscard,
  onFinishVoice,
  onFinishText,
}: {
  recordingAvailable: boolean;
  voiceMessage: string | undefined;
  textActionFailed: boolean;
  failure: string | undefined;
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
          failure ??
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
          <Trash2 />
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
  | "starting"
  | "recording"
  | "transcribing"
  | "uploading"
  | "sending"
  | "discarding";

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
    case "sending": {
      return i18n.t(($) => {
        return $.chat.voice.sendingRecording;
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
        <TooltipHint
          delay={300}
          role="tooltip"
          side="top"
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
              <X />
            </Button>
          }
        >
          {discardLabel}
        </TooltipHint>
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

function voiceActionFailureMessage(
  action: ComposerVoicePendingAction | undefined,
  error: unknown,
): string | undefined {
  // API and storage uploads already present their own errors.
  if (
    !action ||
    error instanceof ApiError ||
    error instanceof StorageUploadError
  ) {
    return undefined;
  }
  if (action === "starting") {
    return error instanceof DOMException && error.name === "NotAllowedError"
      ? i18n.t(($) => {
          return $.chat.voice.microphoneAccessDenied;
        })
      : i18n.t(($) => {
          return $.chat.voice.startRecordingFailed;
        });
  }
  return action === "discarding"
    ? i18n.t(($) => {
        return $.chat.voice.discardRecordingFailed;
      })
    : i18n.t(($) => {
        return $.chat.voice.finishRecordingFailed;
      });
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
  children: (onStart: () => void, starting: boolean) => ReactNode;
}) {
  const capture = useGet(signals.voice.capture$);
  const invocation = useGet(signals.voice.invocation$);
  const [operation, runVoice] = useLoadableSet(signals.voice.run$);
  const [sendOperation, sendRecording] = useLoadableSet(
    signals.submission.sendRecording$,
  );
  const action = invocation?.action;
  const voiceOnly = useGet(composerVoiceOnly$);
  const current =
    voiceOnly && action === "uploading" ? sendOperation : operation;
  const failure =
    current.state === "hasError"
      ? voiceActionFailureMessage(action, current.error)
      : undefined;
  const starting = operation.state === "loading" && action === "starting";
  const status =
    sendOperation.state === "loading"
      ? "sending"
      : operation.state === "loading" && !starting
        ? "transcribing"
        : draftStatus;
  const voiceLevelSamples = useGet(signals.voice.voiceLevelSamples$);
  const signal = useViewSignal();
  const rootSignal = useGet(rootSignal$);
  const finishVoice = () => {
    if (voiceOnly) {
      detach(sendRecording(signal, rootSignal), Reason.DomCallback);
    } else {
      detach(runVoice("finish-voice", signal), Reason.DomCallback);
    }
  };

  if (status === undefined || status === "idle") {
    const onStart = () => {
      detach(runVoice("toggle", signal), Reason.DomCallback);
    };
    return (
      <>
        {failure && (
          <span role="alert" className="w-full text-xs text-destructive">
            {failure}
          </span>
        )}
        {children(onStart, starting)}
      </>
    );
  }
  if (status === "recorded" || status === "failed") {
    return (
      <VoiceDraftRecordedTray
        recordingAvailable={recordingAvailable}
        voiceMessage={voiceMessage}
        failure={failure}
        textActionFailed={
          operation.state === "hasError" && action === "transcribing"
        }
        onDiscard={() => {
          detach(runVoice("discard", signal), Reason.DomCallback);
        }}
        onFinishVoice={finishVoice}
        onFinishText={() => {
          detach(runVoice("finish-text", signal), Reason.DomCallback);
        }}
      />
    );
  }

  return (
    <VoiceDraftLiveTray
      phase={
        status === "sending"
          ? "sending"
          : voiceDraftLivePhase(
              status,
              capture !== null,
              invocation?.active ? invocation.action : null,
            )
      }
      startedAt={capture?.startedAt ?? null}
      recordedDurationMs={recordedDurationMs}
      samples={voiceLevelSamples}
      onDiscard={() => {
        detach(runVoice("discard", signal), Reason.DomCallback);
      }}
      onFinishVoice={finishVoice}
      onFinishText={() => {
        detach(runVoice("finish-text", signal), Reason.DomCallback);
      }}
    />
  );
}

/** Attachments, home capabilities and skill imports share the add menu. */
function useComposerAddMenuGroups(signals: ComposerSignals) {
  const { t } = useTranslation();
  const openFilePicker = useSet(signals.draft.openFilePicker$);
  const openSkillImportDialog = useSet(openSkillImportDialog$);
  const pageSignal = useGet(pageSignal$);
  const drivePicker = useGoogleDrivePickerMenuItem(signals);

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
  const groups: readonly ComposerAddMenuGroup[] = [
    [
      {
        id: "attach",
        Icon: Paperclip,
        label: t(($) => {
          return $.chat.attachments.attach;
        }),
        onSelect: () => {
          openFilePicker();
        },
      },
      drivePicker.item,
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
          detach(openSkillImportDialog(pageSignal), Reason.DomCallback);
        },
      },
    ],
  ];
  return { groups, error: drivePicker.error };
}

function ComposerAddMenuSlot({
  signals,
  shape,
}: {
  signals: ComposerSignals;
  shape: ButtonProps["shape"];
}) {
  const { groups, error } = useComposerAddMenuGroups(signals);
  const openPicker = useSet(signals.googleDrivePicker.open$);
  const viewSignal = useViewSignal();
  return (
    <>
      <ComposerAddMenu
        signals={signals.addMenu}
        groups={groups}
        shape={shape}
        onOpen={() => {
          // Load Drive accounts and Google SDKs once the menu can show them,
          // so the item click can still open authorization.
          detach(openPicker(viewSignal), Reason.DomCallback);
        }}
      />
      {error && (
        <span role="alert" className="text-xs text-destructive">
          {error}
        </span>
      )}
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
): RestorableAttachment[] {
  return attachments.filter(
    (attachment): attachment is typeof attachment & { readonly id: string } => {
      return attachment.id !== null;
    },
  );
}

function chatClipboardPayload(event: ComposerPasteEvent) {
  if (!event.clipboardData) {
    return;
  }
  const payload = readChatMessageFromClipboard(event.clipboardData);
  if (!payload) {
    return;
  }
  const message = composerMessage(payload);
  if (
    !message.userMessage &&
    message.attachments.length === 0 &&
    !shouldUseUserMessage(payload.userMessage)
  ) {
    return;
  }
  event.preventDefault();
  return message;
}

export function composerMessage(payload: ChatClipboardPayload) {
  const userMessage = shouldUseUserMessage(payload.userMessage)
    ? payload.userMessage
    : undefined;
  const persistedAttachments = toRestorableAttachments(payload.attachments);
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
  return {
    userMessage: hasInsertableUserMessagePart ? userMessage : undefined,
    text: payload.text,
    attachments: persistedAttachments,
  };
}

function useComposerDraftChange(signals: ComposerSignals): () => void {
  const saveDraft = useSet(signals.draft.save$);
  const viewSignal = useViewSignal();
  return () => {
    detach(saveDraft(viewSignal), Reason.DomCallback);
  };
}

function useComposerTemplateSelection(
  signals: ComposerSignals,
): ComposerTemplateSelection {
  const selectTemplateAndSave = useSet(signals.template.selectTemplateAndSave$);
  const viewSignal = useViewSignal();
  const { catalog: builtinCatalog } = useBuiltinTemplateCatalog();
  return {
    onChange(value) {
      // Chip presentation is pure; catalog resolution, insertion, task
      // selection and persistence are one page-owned business action.
      detach(
        selectTemplateAndSave(
          value,
          selectedComposerTemplateAttachment(value, builtinCatalog),
          viewSignal,
        ),
        Reason.DomCallback,
      );
    },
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
  const pasteMessage = useSet(signals.draft.pasteMessage$);
  const transferFiles = useSet(signals.draft.transferFiles$);
  const viewSignal = useViewSignal();
  const rootSignal = useGet(rootSignal$);
  const focusEditor = useSet(signals.editor.focus$);
  const handlePaste = (event: ComposerPasteEvent) => {
    const payload = chatClipboardPayload(event);
    if (payload) {
      detach(pasteMessage(payload, viewSignal), Reason.DomCallback);
      return;
    }
    const clipboard = event.clipboardData;
    if (!clipboard) {
      return;
    }
    const { files, skippedFolders } = readComposerTransfer(clipboard);
    if (skippedFolders && !files.length) {
      event.preventDefault();
      return;
    }
    const text = clipboard.getData("text/plain") || clipboard.getData("text");
    const transfer = transferFiles(
      { kind: "paste", files, text },
      rootSignal,
      viewSignal,
    );
    if (transfer || files.length) {
      event.preventDefault();
    }
    if (transfer) {
      detach(transfer, Reason.DomCallback);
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
  shape,
  onActivate,
}: {
  action: ComposerPrimaryAction;
  shape: ButtonProps["shape"];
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
        shape={shape}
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
      shape={shape}
      className="shrink-0"
      onClick={onActivate}
      disabled={action === "disabled"}
      aria-label={sendLabel}
    >
      <ArrowUp size={18} />
    </Button>
  );
  return (
    <TooltipHint
      delay={200}
      role="tooltip"
      side="top"
      className="flex flex-col items-center gap-1 py-1.5"
      render={<span className="inline-flex">{button}</span>}
    >
      <span>{sendLabel}</span>
      <kbd className="whitespace-nowrap font-sans text-xs opacity-70">
        {getShortcutLabel(sendMode === "enter" ? "enter" : "mod+enter")}
      </kbd>
    </TooltipHint>
  );
}

function ComposerSendControl({
  signals,
  actions,
  shape,
}: {
  signals: ComposerSignals;
  actions: ComposerActions;
  shape: ButtonProps["shape"];
}) {
  const action = useComposerPrimaryAction(signals, actions);
  const activatePrimaryAction = actions.submit;
  const rootSignal = useGet(rootSignal$);
  const activate = () => {
    if (action !== "disabled") {
      detach(activatePrimaryAction(action, rootSignal), Reason.DomCallback);
    }
  };
  return (
    <ComposerSendButton action={action} shape={shape} onActivate={activate} />
  );
}

function ModelConfigurationWarning({
  blocker,
}: {
  blocker: ComposerSubmitBlocker;
}) {
  return (
    <TooltipHint
      delay={200}
      side="top"
      className="max-w-xs text-xs leading-relaxed"
      render={
        <button
          type="button"
          onClick={blocker.onAction}
          aria-label={`${blocker.actionLabel}: ${blocker.message}`}
          className="inline-flex h-8 shrink-0 items-center gap-1.5 rounded-md px-2 @max-[20rem]/composer:w-6 @max-[20rem]/composer:px-1 text-xs font-medium text-amber-600 transition-colors hover:bg-amber-500/10 hover:text-amber-700 dark:text-amber-400 dark:hover:text-amber-300"
        >
          <AlertTriangle size={15} />
          <span className="hidden @min-[48rem]/composer:inline">
            {blocker.actionLabel}
          </span>
        </button>
      }
    >
      {blocker.message}
    </TooltipHint>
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
  const viewSignal = useViewSignal();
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
          detach(configureSelectedModel(viewSignal), Reason.DomCallback);
        },
      }}
    />
  );
}

// One quiet trigger for the model. It carries no fill of its own -- the
// composer's control row is a row of quiet controls.
function composerModelPickerTriggerClassName(
  iconOnly: boolean,
  shape: ButtonProps["shape"],
): string {
  return cn(
    "h-8 w-8 @max-[20rem]/composer:w-7 max-w-none justify-center gap-0 overflow-hidden border-transparent bg-transparent px-0 text-sm text-muted-foreground transition-colors",
    "[&>[data-slot=select-value]]:flex [&>[data-slot=select-value]]:items-center [&>[data-slot=select-value]]:justify-center",
    "[&>[data-slot=select-icon]]:hidden",
    !iconOnly &&
      "composer-wide:w-auto composer-wide:max-w-[14rem] composer-wide:justify-start composer-wide:gap-1.5 composer-wide:px-2 composer-wide:[&>[data-slot=select-value]]:justify-start composer-wide:[&>[data-slot=select-icon]]:block",
    !iconOnly && shape === "round" && "composer-wide:px-2.5",
    "hover:bg-state-hover hover:text-foreground data-popup-open:bg-state-hover data-popup-open:text-foreground",
    COMPOSER_CONTROL_FOCUS_CLASS,
  );
}

interface ComposerModelPickerControlsProps {
  signals: ComposerSignals;
  shape: ButtonProps["shape"];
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
  shape,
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
        model={signals.model}
        value={value}
        onChange={onChange}
        placeholder={t(($) => {
          return $.chat.composer.selectModel;
        })}
        triggerClassName={composerModelPickerTriggerClassName(iconOnly, shape)}
        triggerShape={shape}
        iconOnly={iconOnly}
        open={open}
        onOpenChange={setOpen}
      />
      <ComposerModelSlotDivider />
    </>
  );
}

function ComposerModelSlotDivider() {
  return (
    <div className="hidden h-5 w-px bg-divider/60 @min-[24rem]/composer:block composer-wide:mx-0.5" />
  );
}

/** The model slot of a member who can only run Auto; see the menu's note. */
function ComposerSubscriptionLinkingSlot({
  shape,
}: {
  shape: ButtonProps["shape"];
}) {
  const available = useSubscriptionLinkingAvailable();
  if (!available) {
    return null;
  }
  return (
    <>
      <SubscriptionLinkingComposerMenu shape={shape} />
      <ComposerModelSlotDivider />
    </>
  );
}

function ComposerModelPickerSlot({
  signals,
  shape,
  iconOnly,
}: {
  signals: ComposerSignals;
  shape: ButtonProps["shape"];
  iconOnly: boolean;
}) {
  const modelSelection = useLastLoadable(signals.model.modelSelection$);
  const lastModelSelection = useLastResolved(signals.model.modelSelection$);
  const selectedModelOauthAvailable =
    useLastResolved(signals.model.selectedModelOauthAvailable$) ?? true;
  const setModelSelection = useSet(signals.model.setModelSelection$);
  const viewSignal = useViewSignal();
  const models = useLastResolved(userModels$);
  const value =
    modelSelection.state === "hasData"
      ? modelSelection.data
      : (lastModelSelection ?? null);
  const modelPickerLoading = modelSelection.state === "loading";
  const onModelPickerChange = (selection: ModelProviderSelection | null) => {
    detach(setModelSelection(selection, viewSignal), Reason.DomCallback);
  };
  // Auto offers a choice only once a personal subscription adds models.
  const autoOnly =
    models === undefined ||
    models.models.every((runModel) => {
      return isAutoSelectedModel(runModel.id);
    });
  if (models !== undefined && autoOnly) {
    return <ComposerSubscriptionLinkingSlot shape={shape} />;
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
        shape={shape}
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
  const viewSignal = useViewSignal();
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
        viewSignal,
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
  const transferFiles = useSet(signals.draft.transferFiles$);
  const viewSignal = useViewSignal();
  const rootSignal = useGet(rootSignal$);

  return (
    <input
      data-composer-file-input=""
      type="file"
      className="hidden"
      aria-label={t(($) => {
        return $.chat.attachments.attach;
      })}
      multiple
      onChange={(event) => {
        const files = event.target.files;
        if (files) {
          detach(
            transferFiles(
              { kind: "select", files: Array.from(files) },
              rootSignal,
              viewSignal,
            ),
            Reason.DomCallback,
          );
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
  const viewSignal = useViewSignal();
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
        <div className="flex flex-wrap items-center gap-2 px-(--composer-content-inset,1rem) pt-(--composer-content-inset,1rem)">
          <div className="relative inline-flex items-center">
            <VoiceMessagePlayer
              key={voiceClipIds.join(",")}
              player={voicePlayer}
              variant="compact"
            />
            <IconTooltipButton
              type="button"
              onClick={() => {
                detach(clearVoiceClips(viewSignal), Reason.DomCallback);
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

function ComposerQuotedMedia({ signals }: { signals: ComposerSignals }) {
  const quotedMedia = useGet(signals.draft.quotedMedia$);
  const removeQuotedMedia = useSet(signals.draft.removeQuotedMedia$);
  const { t } = useTranslation();

  if (quotedMedia.length === 0) {
    return null;
  }
  return (
    <div
      data-composer-quoted-media=""
      className="flex flex-wrap gap-2 px-(--composer-content-inset,1rem) pt-(--composer-content-inset,1rem) empty:hidden"
    >
      {quotedMedia.map((item) => {
        const thumb = mediaQuoteThumbnailUrl(item);
        const Icon = item.kind === "site" ? Globe : ImageIcon;
        return (
          <div
            key={item.url}
            className="relative inline-flex items-center motion-safe:transition-[opacity,scale] motion-safe:duration-150 motion-safe:ease-out motion-safe:starting:scale-95 motion-safe:starting:opacity-0"
          >
            <span className={FILE_CHIP_CLASSES}>
              <span className="relative flex size-5 shrink-0 items-center justify-center overflow-hidden rounded bg-muted text-muted-foreground">
                <Icon className="size-3.5" />
                {thumb ? (
                  <img
                    src={thumb}
                    alt=""
                    aria-hidden="true"
                    className="absolute inset-0 h-full w-full object-cover"
                    onError={(event) => {
                      event.currentTarget.hidden = true;
                    }}
                  />
                ) : null}
              </span>
              <span className="min-w-0 truncate text-xs font-medium text-foreground">
                {item.label}
              </span>
            </span>
            <IconTooltipButton
              type="button"
              onClick={() => {
                removeQuotedMedia(item.url);
              }}
              className={ATTACHMENT_REMOVE_BADGE_CLASS}
              aria-label={t(
                ($) => {
                  return $.artifacts.attachments.remove;
                },
                { filename: item.label },
              )}
            >
              <X size={9} />
            </IconTooltipButton>
          </div>
        );
      })}
    </div>
  );
}

function ComposerAttachments({ signals }: { signals: ComposerSignals }) {
  const attachments = useGet(signals.draft.attachments$);
  const removeAttachment = useSet(signals.draft.removeAttachment$);
  const retryAttachment = useSet(signals.draft.retryAttachment$);
  const rootSignal = useGet(rootSignal$);
  const viewSignal = useViewSignal();

  if (attachments.length === 0) {
    return null;
  }
  return (
    <AttachmentChips
      attachments={attachments}
      onRetry={(attachment) => {
        detach(
          retryAttachment(attachment, rootSignal, viewSignal),
          Reason.DomCallback,
        );
      }}
      onRemove={(attachment) => {
        detach(removeAttachment(attachment, viewSignal), Reason.DomCallback);
      }}
    />
  );
}

function ComposerComputerDialog({ signals }: { signals: ComposerSignals }) {
  const open = useGet(signals.computer.computerUseDownloadDialogOpen$);
  const setOpen = useSet(signals.computer.setComputerUseDownloadDialogOpen$);
  return open ? (
    <ComputerUseDownloadDialog
      downloadUrl={OKOU_DESKTOP_DOWNLOAD_URL}
      open={open}
      onOpenChange={setOpen}
    />
  ) : null;
}

function ComposerIdleControls({
  signals,
  actions,
  task,
  shape,
  microphone,
}: {
  microphone: ReactNode;
  signals: ComposerSignals;
  shape: ButtonProps["shape"];
  actions: ComposerActions;
  task: ComposerTask | HomeExploreKind | null;
}) {
  const active = useGet(signals.activeProject$);
  const imageMode = useGet(signals.create.mode$) === "image";
  const switches = useLastResolved(featureSwitches$);
  const imageOptions =
    imageMode && !!switches?.[FeatureSwitchKey.ComposerImageCategories];
  return (
    <div
      className={cn(
        "min-w-0 flex-1 items-center text-muted-foreground composer-wide:flex composer-wide:gap-1.5",
        task ? "flex @min-[24rem]/composer:gap-1" : "contents",
      )}
    >
      <ComposerAddMenuSlot signals={signals} shape={shape} />
      <ComposerTemplatePreviewSlot signals={signals} />
      <ComposerComputerDialog signals={signals} />
      <ComposerProjectRow
        project={active}
        signals={signals}
        compact={task !== null}
        shape={shape}
      />
      {task && (
        <ComposerTaskControls
          task={task}
          signals={signals}
          imageOptions={imageOptions}
        >
          <ComposerTools signals={signals} />
        </ComposerTaskControls>
      )}
      <div
        className={cn(
          "ml-auto flex shrink-0 items-center gap-1 composer-wide:gap-2",
          task && "@max-[24rem]/composer:gap-0",
        )}
      >
        <ComposerModelPickerSlot
          signals={signals}
          shape={shape}
          iconOnly={imageMode}
        />
        {microphone}
        <ComposerSendControl
          signals={signals}
          actions={actions}
          shape={shape}
        />
      </div>
    </div>
  );
}

function composerFooterInsetClassName(
  voiceTray: boolean,
  task: boolean,
  shape: ButtonProps["shape"],
): string {
  if (voiceTray) {
    // The tray sits 12px from the card on three sides: the card's 24px
    // radius minus the tray's 12px keeps both corners concentric.
    return "p-3";
  }
  if (shape === "round") {
    // The same rule for a round 32px button: its 16px radius plus an 8px gap
    // is the card's radius.
    return "px-2 pb-2 pt-1";
  }
  return task
    ? "px-2 pb-4 pt-1 @max-[20rem]/composer:px-1 composer-wide:px-4"
    : "px-4 pb-4 pt-1";
}

function ComposerFooter({
  signals,
  actions,
  shape,
}: {
  signals: ComposerSignals;
  actions: ComposerActions;
  shape: ButtonProps["shape"];
}) {
  const selectedTask = useGet(signals.taskChips.task$);
  const homeTask = useGet(signals.taskChips.home.task$);
  const task = homeTask ?? selectedTask;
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
        "flex shrink-0 flex-wrap items-center gap-1 composer-wide:gap-2",
        composerFooterInsetClassName(
          activeVoiceDraftStatus !== null,
          task !== null,
          shape,
        ),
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
        {(onStart, starting) => {
          return (
            <ComposerIdleControls
              signals={signals}
              actions={actions}
              task={task}
              shape={shape}
              microphone={
                <MicButton
                  signals={signals}
                  shape={shape}
                  starting={starting}
                  onStart={onStart}
                />
              }
            />
          );
        }}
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
  const hasTemplateAttachment = useGet(signals.template.hasTemplateAttachment$);
  const dragOver = useGet(signals.draft.dragOver$);
  const setDragOver = useSet(signals.draft.setDragOver$);
  const transferFiles = useSet(signals.draft.transferFiles$);
  const viewSignal = useViewSignal();
  const rootSignal = useGet(rootSignal$);
  const layoutHeightClassNames = composerLayoutHeightClassNames(
    signals.editor,
    hasTemplateAttachment,
    layout,
  );
  // An in-card composer has a 12px radius, too tight for a round button.
  const round = useGet(composerRoundControls$) && layout !== "card";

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
        // The Add icon is drawn 10px inside its button, which sits 8px from
        // the card. The message and its attachments start on the same line.
        round && "[--composer-content-inset:--spacing(4.5)]",
        dragOver && "outline outline-2 outline-blue-400/60",
      )}
      onDrop={(event) => {
        if (!containsFiles(event.dataTransfer)) {
          return;
        }
        event.preventDefault();
        const { files } = readComposerTransfer(event.dataTransfer);
        detach(
          transferFiles({ kind: "drop", files }, rootSignal, viewSignal),
          Reason.DomCallback,
        );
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
          <ComposerQuotedMedia signals={signals} />
          <ComposerInputSlot
            signals={signals}
            actions={actions}
            minimumHeightClassName={layoutHeightClassNames.input}
          />
          {/* Voice trays share 8px/12px outer spacing so their surfaces stay
              aligned through handoff; the live tray's discard button sits in
              its own 4px start padding. */}
          <ComposerFooter
            key={signals.voice.key}
            signals={signals}
            actions={actions}
            shape={round ? "round" : "default"}
          />
        </div>
      </CardContent>
    </Card>
  );
}

function ComposerNotices({ signals }: { signals: ComposerSignals }) {
  const paidNotice = useComposerPaidToolNotice(signals);
  if (paidNotice) {
    return paidNotice;
  }
  return signals.model.temporaryModelNoticeEnabled ? (
    <ComposerTemporaryModelNotice signals={signals} inline={false} />
  ) : null;
}

export function ChatComposer({
  signals,
  showPendingItems = true,
  layout = "default",
  discovery,
}: ChatComposerProps) {
  const setLifecycleRef = useSet(signals.setLifecycleRef$);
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
        <ComposerNotices signals={signals} />
        {discovery}
        {showPendingItems && <PendingItemsStrip signals={signals} />}

        <ComposerCard signals={signals} layout={layout} />
      </div>
    </>
  );
}
