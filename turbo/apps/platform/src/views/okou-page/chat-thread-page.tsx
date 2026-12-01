import type { ChatRunReference } from "@okouai/api-contracts/contracts/chat-run-reference";
import {
  ChatShareHeaderControls,
  useChatShareRefresh,
} from "./chat-share-selection-controls.tsx";
import {
  ChatComposerFooter,
  ChatPageHeader,
  ChatPageLayout,
} from "./chat-page-layout.tsx";
import { ProjectReference } from "../projects/project-reference.tsx";
import {
  MessageShareMenu,
  SharedThreadAudiencePicker,
  SharedThreadShareMenu,
} from "./shared-thread-share-menu.tsx";
import type { SharedThreadAudience } from "@okouai/api-contracts/contracts/shared-thread-visibility";
import type { SharedThreadVisibilitySignals } from "../../signals/shared-thread-visibility.ts";
import { emptyChatRunUsage$ } from "../../signals/chat-page/chat-run-usage.ts";
import { ExternalSourceMessageAnnotation } from "./external-source-message-annotation.tsx";
import { RemoteDeviceApprovalLinkDialog } from "./remote-device-approval-card.tsx";
import { ChatResourcesButton } from "./chat-resources.tsx";
import { ChatPanelEmptyState } from "./chat-panel-empty-state.tsx";
import { CapabilityHomeContent } from "./capability-home-page.tsx";
import { ChatHeaderIconButton } from "./chat-header-icon-button.tsx";
import { MessagePdfAction } from "./message-pdf-action.tsx";
import { VisualizationPreferencesChip } from "./visualization-preferences-chip.tsx";
import type { ThinkingMessage } from "@okouai/api-contracts/contracts/chat-thread-activity-summary";
import { ScrollArea } from "@base-ui/react/scroll-area";
import { Toolbar } from "@base-ui/react/toolbar";
import { Field } from "@base-ui/react/field";
import type {
  FormEvent,
  MouseEvent as ReactMouseEvent,
  ReactNode,
  UIEvent as ReactUIEvent,
} from "react";
import {
  useGet,
  useLoadable,
  useSet,
  useLastLoadable,
  useLastResolved,
} from "ccstate-react";
import type { TFunction } from "i18next";
import type { ChatDateDivider } from "../../lib/chat-thread-date-dividers.ts";
import { useTranslation } from "react-i18next";
import {
  formatAppNumber,
  formatChatTimestamp,
  formatLocalizedNumber,
  resolvedAppLocale,
} from "../../i18n/format.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { hideAppSkeletonOnContentReadyRef$ } from "../../signals/app-skeleton.ts";
import {
  runUsagePopoverOpenRunId$,
  setRunUsagePopoverOpenRunId$,
} from "../../signals/chat-page/run-usage-popover.ts";
import {
  AlertCircle,
  Coffee,
  Flag,
  Hand,
  Heart,
  Leaf,
  Lightbulb,
  Plane,
  Smile,
  Trophy,
  Image,
  ChartLine,
  Video,
  Sparkles,
  NotebookPen,
  Presentation,
  File,
  Copy,
  Check,
  SwatchBook,
  ArrowDown,
  ArrowUpRight,
  ChevronRight,
  Link as LinkIcon,
  Coins,
  Loader2,
  Play,
  MessageCircle,
  Mail,
  SmilePlus,
  Package,
  Route,
  Search,
  X,
  Clock,
  Hourglass,
  Share2,
  type LucideIcon,
} from "lucide-react";
import {
  cn,
  getShortcutLabel,
  getShortcutParts,
  Button,
  CopyButton,
  Checkbox,
  Input,
  Skeleton,
  ScrollBar,
  Dialog,
  DialogContent,
  DialogClose,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
  DialogTrigger,
  Popover,
  PopoverContent,
  PopoverTrigger,
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
  Tooltip,
  TooltipContent,
  TooltipProvider,
  TooltipTrigger,
  ElapsedTime,
  LazySpinner,
  ThinkingMessages,
  useMediaQuery,
  buttonVariants,
  surfaceVariants,
} from "@okouai/ui";
import { RUN_ERROR_GUIDANCE } from "@okouai/api-contracts/contracts/errors";
import {
  knownRunFailureReasonSchema,
  normalizeRunFailureReason,
  type KnownRunFailureReason,
} from "@okouai/api-contracts/contracts/run-failure-reasons";
import type {
  ChatEventUsagePayload,
  ChatRecommendedFollowup,
  GenerationTemplateRequest,
  UserMessageDocument,
  UserMessagePart,
} from "@okouai/api-contracts/contracts/chat-threads";
import { isChatEventContentTextType } from "@okouai/api-contracts/contracts/chat-events";
import {
  messageDocumentToDisplayText,
  messageDocumentToPrompt,
} from "../../signals/okou-page/user-message-document-codec.ts";
import { generationTemplateKind } from "@okouai/core/generation-template-kind";
import type {
  ChatThreadWorkflowAutomation,
  WorkflowSchedule,
} from "@okouai/api-contracts/contracts/workflows";
import {
  modelCatalog$,
  type ModelCatalog,
} from "../../signals/external/model-catalog.ts";
import {
  emptyAutomationsImg,
  emptyChatImg,
  thinkingBrandMotionImg,
} from "./platform-assets.ts";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  DesktopChatThreadMoreMenu,
  ChatThreadMutedButton,
} from "./chat-thread-header-actions.tsx";
import { isMobileTextInputDevice } from "../../lib/visual-viewport-keyboard.ts";
import { Markdown, MarkdownEventBody } from "../components/markdown.tsx";
import { hasChatEventBodyContent } from "../../signals/chat-page/chat-event-body-blocks.ts";
import { i18n } from "../../i18n/index.ts";
import { artifactFallbackSubtitle } from "./artifact-display.ts";
import { useLoadableSet } from "ccstate-react/experimental";
import {
  CHAT_INLINE_IMAGE_PREVIEW_CLASS,
  CHAT_INLINE_VIDEO_ATTACHMENT_PREVIEW_CLASS,
  ChatImagePreviewLink,
  ChatVideoPreviewButton,
} from "./chat-body-cards.tsx";
import { detach, Reason } from "../../signals/utils.ts";
import {
  ChatConversationLandingHighlight,
  ChatConversationLocator,
} from "./chat-conversation-locator.tsx";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";
import { isStandalonePwa } from "../../lib/keyboard-dismiss-gesture.ts";
import {
  captureChatWorkHistoryExpanded,
  captureRecommendedFollowupSelected,
  captureRecommendedFollowupsShown,
} from "../../lib/posthog.ts";
import { buildCreditUsageDisplayRows } from "../../lib/credit-usage-display.ts";
import {
  FileAttachmentChip,
  PreviewableAudioAttachmentChip,
  PreviewableFileAttachmentChip,
} from "./attachment-chips.tsx";
import { ArtifactDownloadMenu } from "./artifact-actions.tsx";
import { McpMark } from "./components/mcp-mark.tsx";
import { classifyChatAttachment } from "../../signals/chat-page/parse-body-blocks.ts";
import type {
  ArtifactKind,
  ArtifactSignals,
} from "../../signals/chat-page/artifact-card-signals.ts";
import {
  activeChatConnectorAction$,
  closeChatConnectorActionConnectDialog$,
} from "../../signals/chat-page/connector-action-block.ts";
import {
  asInputChatEvent,
  chatEventDisplayError,
  isRenderableAssistantEvent,
  isWorkflowUserMessage,
  rendersUserBubble,
} from "../../signals/chat-page/chat-event-display.ts";
import {
  fastModeEnabled,
  type RunModelChange,
} from "../../signals/chat-page/run-model-changes.ts";
import {
  toggleRunWorkExpanded$,
  type RunWorkSection,
} from "../../signals/chat-page/run-work-folding.ts";
import {
  idleRunFinished$,
  idleThinkingIndicatorsShown$,
  type ChatThreadRowSignals,
} from "../../signals/chat-page/chat-thread-rows.ts";
import { chatEventRenderKey } from "../../signals/chat-page/chat-event-group-keys.ts";
import {
  chatGroupForSharing,
  shareableEventFromChatEvent,
  type SharedThreadSelectionPhase,
} from "../../signals/chat-page/chat-thread-sharing.ts";
import { ConnectModal } from "./components/settings/add-connection-dialog.tsx";
import { useConnectorAccountLabel } from "./components/settings/use-connector-account-label.ts";
import { CustomConnectorConnectDialog } from "./components/settings/custom-connector-connect-dialog.tsx";
import {
  defaultBuiltinConnectorAccountOptions,
  defaultCustomConnectorAccountOptions,
} from "../../signals/okou-page/settings/connector-account-dialogs.ts";
import { customConnectors$ } from "../../signals/okou-page/settings/custom-connectors.ts";
import {
  openImageLightbox$ as openAttachmentImageLightbox$,
  openVideoLightbox$ as openAttachmentVideoLightbox$,
} from "../../signals/okou-page/attachment-chips.ts";
import { openMarkdownArtifact$ } from "../../signals/okou-page/markdown-artifact-preview.ts";
import type { ChatClipboardAttachment } from "../../signals/okou-page/clipboard.ts";
import { toast } from "@okouai/ui/components/ui/sonner";
import type {
  HeaderAutomationSignals,
  HeaderWorkflowAutomationEntry,
} from "../../signals/chat-page/header-automation-menu.ts";
import {
  activeThreadSidebar$,
  openThreadAutomations$,
} from "../../signals/chat-page/thread-sidebar-coordinator.ts";
import type { ThreadSidebarSignals } from "../../signals/chat-page/thread-sidebar.ts";
import { ThreadSidebarSlot } from "./thread-sidebar.tsx";
import { openQueueDrawer$ } from "../../signals/queue-page/queue-drawer-state.ts";
import {
  closeChatThreadEmojiMenu$,
  emojiMenuThreadId$,
  emojiMenuTitle$,
  openChatThreadEmojiMenu$,
} from "../../signals/okou-page/sidebar-state.ts";
import { Link } from "../router/link.tsx";
import { ROUTES } from "../../signals/route-paths.ts";
import {
  atTimeInTimezone,
  cronWallTimeInTimezone,
} from "../../signals/okou-page/cron.ts";
import {
  buildGmailLabelAppliedEventConfig,
  buildGmailNewMessageEventConfig,
  formatWorkflowIntervalSeconds,
  GMAIL_TEXT_FIELDS,
  getWorkflowIntervalSecondOptions,
  gmailMatcherDefaultValue,
} from "../workflows-page/workflow-shared.tsx";
import {
  WorkflowAutomationCard,
  type WorkflowAutomationCardRow,
} from "../workflows-page/workflow-automation-card.tsx";
import {
  renameChatThread$,
  type EnrichedChatEvent,
  type ChatEventGroup,
  type UserMessageFeedbackNoteRenderPart,
  type UserMessageRenderDocument,
  type UserMessageRenderPart,
} from "../../signals/chat-page/chat-event.ts";
import type { ChatInputEvent } from "../../signals/chat-page/chat-event-types.ts";
import { optimisticEventIds$ } from "../../signals/chat-page/optimistic-chat-events.ts";
import {
  AUTO_SELECTED_MODEL,
  sameSelectedModel,
} from "@okouai/core/auto-run-model";
import type { ChatRunModelSelection } from "../../signals/chat-page/chat-event-state.ts";
import type { AssistantErrorRecovery } from "../../signals/chat-page/assistant-error-recovery.ts";
import { localizedRunError } from "../../lib/run-error.ts";
import { PlainTextWithLinks } from "../components/plain-text-with-links.tsx";
import {
  ChatThreadLinkChip,
  STRUCTURED_INLINE_REFERENCE_CONTAINER_CLASS,
  STRUCTURED_INLINE_REFERENCE_CLASS,
  STRUCTURED_INLINE_LINK_REFERENCE_CLASS,
} from "../components/chat-thread-link-chip.tsx";
import type {
  PresentationDeliverySource,
  RecommendedFollowupSource,
} from "../../signals/chat-page/chat-event-projection-signals.ts";
import { parsePresentationDelivery } from "@okouai/api-contracts/contracts/presentation-delivery";
import { userMessageFileAttachments } from "../../signals/chat-page/user-message-files.ts";
import type {
  ChatPanelSignals,
  ThinkingIndicators,
} from "../../signals/chat-page/chat-panel-signals.ts";
import {
  applyChatThreadEmoji,
  removeChatThreadEmoji,
  CHAT_THREAD_EMOJI_OPTIONS,
} from "../../signals/chat-page/chat-thread-title.ts";
import {
  chatThreadEmojiActiveCategory$,
  chatThreadEmojiGroups$,
  chatThreadEmojiPendingJump$,
  chatThreadEmojiPreview$,
  chatThreadEmojiQuery$,
  filterChatThreadEmojiGroups,
  setChatThreadEmojiActiveCategory$,
  setChatThreadEmojiPendingJump$,
  setChatThreadEmojiPreview$,
  setChatThreadEmojiQuery$,
  type ChatThreadEmojiItem,
} from "../../signals/chat-page/chat-thread-emoji.ts";
import { openRenameChatThreadDialogForThreadId$ } from "../../signals/chat-page/chat-thread-rename.ts";
import { ChatComposer } from "./chat-composer.tsx";
import { ComposerCapabilityTray } from "./composer-capability-tray.tsx";
import {
  ModelProviderPicker,
  type ModelProviderSelection,
} from "./components/model-provider-picker.tsx";
import { ChatFeedbackSelection } from "./chat-feedback-selection.tsx";
import { formatSubscriptionUsageReset } from "./subscription-usage-format.ts";
import { AvatarFromUrl } from "./sidebar-shared.tsx";
import { MyOkouAvatarButton } from "./my-okou-avatar-button.tsx";
import { SIDEBAR_DESKTOP_MEDIA_QUERY } from "./sidebar-breakpoint.ts";
import {
  openSettingsBillingPlansDialog$,
  openSettingsDialogAt$,
} from "../../signals/okou-page/settings/settings-dialog.ts";
import { isOrgAdmin$ } from "../../signals/org.ts";
import {
  billingStatusAsync$,
  creditPurchaseOrigin$,
  type CreditCheckoutSelection,
  startCreditCheckout$,
} from "../../signals/okou-page/billing.ts";
import { orgPlanCapabilitiesFromBilling } from "../../signals/okou-page/org-plan-capabilities.ts";
import {
  currentLeftPane$,
  currentRightPane$,
} from "../../signals/chat-page/chat-thread-panes.ts";
import type { ChatThreadPaneState } from "../../signals/chat-page/chat-thread-pane-state.ts";
import {
  chatThreadContainerElement$,
  setChatKeyboardScrollRoot$,
} from "../../signals/chat-page/chat-keyboard.ts";
import { ChatNoticeCard } from "./components/chat-notice-card.tsx";
import { ChatCardDetails } from "./components/chat-card-details.tsx";
import { IconTooltipButton } from "../components/icon-tooltip.tsx";
import {
  ChatAssistantMessageBody,
  ChatUserMessageBubble,
  CHAT_THREAD_ASSISTANT_MESSAGE_ACTIONS_CLASS,
  CHAT_THREAD_ASSISTANT_MESSAGE_ACTIONS_ROW_CLASS,
  CHAT_THREAD_ASSISTANT_MESSAGE_GROUP_CLASS,
  CHAT_THREAD_ASSISTANT_MESSAGE_ROW_CLASS,
  CHAT_THREAD_ASSISTANT_NAME_LINE_CLASS,
  CHAT_THREAD_ASSISTANT_RESPONSE_COLUMN_CLASS,
  CHAT_THREAD_CONTENT_MAIN_CLASS,
  CHAT_THREAD_MESSAGE_LIST_CLASS,
  CHAT_THREAD_MESSAGE_ROW_GAP_CLASS,
  CHAT_THREAD_MESSAGE_STACK_PULL_CLASS,
  CHAT_THREAD_NAME_LINE_ASSISTANT_MESSAGE_ROW_CLASS,
  CHAT_THREAD_NAME_LINE_USER_MESSAGE_ROW_CLASS,
  CHAT_THREAD_RESPONSE_FLUSH_CLASS,
  CHAT_THREAD_RESPONSE_LINE_CLASS,
  CHAT_THREAD_RESPONSE_LEADING_ICON_CLASS,
  CHAT_THREAD_RESPONSE_SUPPORTING_TEXT_CLASS,
  CHAT_THREAD_RESPONSE_COMPACT_STACK_CLASS,
  CHAT_THREAD_RESPONSE_STACK_CLASS,
  CHAT_THREAD_WORK_HISTORY_MARKDOWN_CLASS,
  CHAT_THREAD_WORK_HISTORY_TEXT_CLASS,
  CHAT_THREAD_USER_MESSAGE_ACTIONS_CLASS,
  CHAT_THREAD_USER_MESSAGE_ROW_CLASS,
} from "./chat-message-surface.tsx";
import { VoiceMessagePlayer } from "./voice-message-player.tsx";
import { SCROLL_FADE_Y_END } from "./scroll-fade.ts";
import { assistantName$ } from "../../signals/branding.ts";

type RecommendedFollowup = ChatRecommendedFollowup;

type UserMessageAnnotationRenderPart = Extract<
  UserMessageRenderPart,
  { readonly type: "source" | "automation" }
>;

type UserMessageHiddenPart = Extract<
  UserMessageRenderPart["part"],
  {
    readonly type: "source" | "automation" | "model";
  }
>;

function isUserMessageHiddenPart(
  part: UserMessageRenderPart["part"],
): part is UserMessageHiddenPart {
  return (
    part.type === "source" ||
    part.type === "automation" ||
    part.type === "model"
  );
}

function runModelDisplayName(
  t: TFunction<"common">,
  selection: ChatRunModelSelection,
  catalog: ModelCatalog | undefined,
): string {
  const model =
    catalog?.displayName(selection.selectedModel) ?? selection.selectedModel;
  if (selection.serviceTier === "ultrafast") {
    return t(
      ($) => {
        return $.chat.run.ultrafastModelName;
      },
      { model },
    );
  }
  return fastModeEnabled(selection)
    ? t(
        ($) => {
          return $.chat.run.fastModelName;
        },
        { model },
      )
    : model;
}

function userMessageAnnotationRenderPart(
  document: UserMessageRenderDocument | undefined,
): UserMessageAnnotationRenderPart | undefined {
  return document?.parts.find(
    (renderPart): renderPart is UserMessageAnnotationRenderPart => {
      return renderPart.type === "source" || renderPart.type === "automation";
    },
  );
}

export function AutomationMenuButton({
  thread,
  ariaLabel,
}: {
  thread: ChatPanelSignals;
  ariaLabel?: string;
}) {
  const { t } = useTranslation();
  const reloadAutomations = useSet(thread.headerAutomations.reloadAutomations$);
  const openAutomationSidebar = useSet(openThreadAutomations$);
  const sidebarTarget = useGet(thread.sidebar.target$);

  return (
    <ChatHeaderIconButton
      thread={thread}
      icon={<Clock size={18} />}
      label={
        ariaLabel ??
        t(($) => {
          return $.chat.automations.title;
        })
      }
      tooltip={t(($) => {
        return $.chat.automations.open;
      })}
      usage={{
        kind: "sidebar",
        pressed: sidebarTarget?.type === "automations",
        onClick: () => {
          reloadAutomations();
          openAutomationSidebar(thread);
        },
      }}
    />
  );
}

export function ChatThreadHeaderTitle({
  thread,
}: {
  thread: ChatPanelSignals;
}) {
  const threadTitle = useGet(thread.threadTitle$)?.trim() ?? "";
  const threadTitleEmoji = useGet(thread.threadTitleEmoji$);
  const threadTitleText = useGet(thread.threadTitleText$);
  const optimisticCreateUnsettled = useGet(thread.optimisticCreateUnsettled$);
  const openRenameChatThreadDialog = useSet(
    openRenameChatThreadDialogForThreadId$,
  );
  const pageSignal = useGet(pageSignal$);

  function openRenameDialog(event: ReactMouseEvent<HTMLSpanElement>) {
    event.preventDefault();
    detach(
      openRenameChatThreadDialog(thread.threadId, pageSignal),
      Reason.DomCallback,
    );
  }

  return (
    <div className="flex min-w-0 items-center gap-2">
      {!optimisticCreateUnsettled && (
        <ChatThreadEmojiMenuButton
          threadId={thread.threadId}
          title={threadTitle}
          emoji={threadTitleEmoji}
        />
      )}
      {threadTitleText && (
        <span
          className="min-w-0 truncate text-sm font-medium text-foreground"
          data-testid="chat-thread-header-title"
          onDoubleClick={
            optimisticCreateUnsettled ? undefined : openRenameDialog
          }
        >
          {threadTitleText}
        </span>
      )}
    </div>
  );
}

function ChatThreadHeader({ thread }: { thread: ChatPanelSignals }) {
  const isDesktop = useMediaQuery(SIDEBAR_DESKTOP_MEDIA_QUERY);
  // Only mount one emoji picker for the thread's shared menu state.
  return isDesktop ? <DesktopChatThreadHeader thread={thread} /> : null;
}

export function SettledChatThreadActions({
  thread,
  children,
}: {
  thread: ChatPanelSignals;
  children: ReactNode;
}) {
  return useGet(thread.optimisticCreateUnsettled$) ? null : children;
}

function DesktopChatThreadHeader({ thread }: { thread: ChatPanelSignals }) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const sharingPhase = useGet(thread.sharing.phase$);
  const startSharing = useSet(thread.sharing.start$);
  const shareRefresh = useChatShareRefresh();
  if (sharingPhase !== "idle") {
    return (
      <ChatPageHeader>
        <ChatShareHeaderControls
          sharing={thread.sharing}
          refreshed={shareRefresh}
        />
      </ChatPageHeader>
    );
  }

  return (
    <ChatPageHeader>
      <div className="flex min-w-0 items-center gap-2 pr-3">
        <ChatThreadHeaderTitle thread={thread} />
        <SettledChatThreadActions thread={thread}>
          <ChatThreadMutedButton thread={thread} />
        </SettledChatThreadActions>
      </div>
      <SettledChatThreadActions thread={thread}>
        <div className="flex shrink-0 items-center gap-0.5">
          <ChatHeaderIconButton
            thread={thread}
            icon={<Share2 size={18} />}
            label={t(($) => {
              return $.chat.sharing.start;
            })}
            usage={{
              kind: "action",
              onClick: () => {
                detach(
                  startSharing(pageSignal),
                  Reason.DomCallback,
                  "start shared thread selection",
                );
              },
            }}
          />
          <ChatResourcesButton thread={thread} />
          <DesktopChatThreadMoreMenu thread={thread} />
        </div>
      </SettledChatThreadActions>
    </ChatPageHeader>
  );
}

function useChatThreadEmojiMenuActions({
  threadId,
  title,
}: {
  threadId: string;
  title: string | null | undefined;
}) {
  const emojiMenuThreadId = useGet(emojiMenuThreadId$);
  const emojiMenuTitle = useGet(emojiMenuTitle$);
  const openChatThreadEmojiMenu = useSet(openChatThreadEmojiMenu$);
  const closeChatThreadEmojiMenu = useSet(closeChatThreadEmojiMenu$);
  const renameChatThread = useSet(renameChatThread$);
  const pageSignal = useGet(pageSignal$);
  const open = emojiMenuThreadId === threadId;

  function closeMenu() {
    closeChatThreadEmojiMenu();
  }

  function selectEmoji(nextEmoji: string) {
    const activeThreadId = emojiMenuThreadId;
    if (!activeThreadId) {
      return;
    }
    detach(
      (async () => {
        await renameChatThread(
          {
            threadId: activeThreadId,
            title: applyChatThreadEmoji(emojiMenuTitle ?? title, nextEmoji),
          },
          pageSignal,
        );
        closeMenu();
      })(),
      Reason.DomCallback,
    );
  }

  function clearEmoji() {
    const activeThreadId = emojiMenuThreadId;
    if (!activeThreadId) {
      return;
    }
    const nextTitle = removeChatThreadEmoji(emojiMenuTitle ?? title);
    if (!nextTitle) {
      closeMenu();
      return;
    }
    detach(
      (async () => {
        await renameChatThread(
          { threadId: activeThreadId, title: nextTitle },
          pageSignal,
        );
        closeMenu();
      })(),
      Reason.DomCallback,
    );
  }

  return { open, openChatThreadEmojiMenu, closeMenu, selectEmoji, clearEmoji };
}

function ChatThreadEmojiMenuButton({
  emoji,
  threadId,
  title,
}: {
  emoji: string | null | undefined;
  threadId: string;
  title: string | null | undefined;
}) {
  const { t } = useTranslation();
  const chatThreadContainerElement = useSet(chatThreadContainerElement$);
  const { open, openChatThreadEmojiMenu, closeMenu, selectEmoji, clearEmoji } =
    useChatThreadEmojiMenuActions({ threadId, title });
  const setEmojiQuery = useSet(setChatThreadEmojiQuery$);
  const setEmojiActiveCategory = useSet(setChatThreadEmojiActiveCategory$);
  const setEmojiPendingJump = useSet(setChatThreadEmojiPendingJump$);
  const setEmojiPreview = useSet(setChatThreadEmojiPreview$);

  return (
    <TooltipProvider delay={200}>
      <Popover
        open={open}
        onOpenChange={(nextOpen) => {
          if (nextOpen) {
            setEmojiQuery("");
            setEmojiActiveCategory(null);
            setEmojiPendingJump(null);
            setEmojiPreview(null);
            openChatThreadEmojiMenu({ threadId, title });
          } else {
            closeMenu();
          }
        }}
      >
        <Tooltip>
          <TooltipTrigger
            render={
              <PopoverTrigger
                render={
                  <Button
                    type="button"
                    aria-label={t(($) => {
                      return $.chat.thread.changeIcon;
                    })}
                    aria-keyshortcuts="Shift+F2"
                    variant="quiet"
                    size="icon-xs"
                    iconSize="md"
                    className="shrink-0"
                  >
                    {emoji ? (
                      <span
                        aria-hidden="true"
                        className="font-family-emoji text-base leading-none"
                      >
                        {emoji}
                      </span>
                    ) : (
                      <SmilePlus size={18} aria-hidden="true" />
                    )}
                  </Button>
                }
              />
            }
          />
          <TooltipContent
            role="tooltip"
            side="bottom"
            className="flex flex-col items-center gap-1 py-1.5"
          >
            <span>
              {t(($) => {
                return $.chat.thread.icon;
              })}
            </span>
            <kbd className="whitespace-nowrap font-sans text-xs opacity-70">
              {getShortcutLabel("shift+f2")}
            </kbd>
          </TooltipContent>
        </Tooltip>
        <PopoverContent
          align="start"
          className="w-80 p-0"
          finalFocus={() => {
            // An open header replaced at a breakpoint keeps the new picker's focus.
            if (!open) {
              // Restore the keyboard root after the portal has detached.
              queueMicrotask(() => {
                chatThreadContainerElement(threadId)?.focus({
                  preventScroll: true,
                });
              });
            }
            return false;
          }}
        >
          <ChatThreadEmojiPicker
            hasEmoji={Boolean(emoji)}
            onSelect={selectEmoji}
            onRemove={clearEmoji}
          />
        </PopoverContent>
      </Popover>
    </TooltipProvider>
  );
}

function useFrequentlyUsedEmoji(): ChatThreadEmojiItem[] {
  const { t } = useTranslation();
  const labels = [
    t(($) => {
      return $.chat.thread.emoji.done;
    }),
    t(($) => {
      return $.chat.thread.emoji.urgent;
    }),
    t(($) => {
      return $.chat.thread.emoji.no;
    }),
    t(($) => {
      return $.chat.thread.emoji.risk;
    }),
    t(($) => {
      return $.chat.thread.emoji.idea;
    }),
    t(($) => {
      return $.chat.thread.emoji.question;
    }),
    t(($) => {
      return $.chat.thread.emoji.waiting;
    }),
    t(($) => {
      return $.chat.thread.emoji.watching;
    }),
    t(($) => {
      return $.chat.thread.emoji.shipped;
    }),
  ];
  return CHAT_THREAD_EMOJI_OPTIONS.map((option, index) => {
    return { emoji: option.emoji, name: labels[index] ?? option.emoji };
  });
}

// unicode-emoji-json ships the CLDR group names, so key the rail icons off the
// same strings the sections are titled with.
function chatThreadEmojiCategoryIcon(group: string): LucideIcon {
  switch (group) {
    case "People & Body": {
      return Hand;
    }
    case "Animals & Nature": {
      return Leaf;
    }
    case "Food & Drink": {
      return Coffee;
    }
    case "Travel & Places": {
      return Plane;
    }
    case "Activities": {
      return Trophy;
    }
    case "Objects": {
      return Lightbulb;
    }
    case "Symbols": {
      return Heart;
    }
    case "Flags": {
      return Flag;
    }
    default: {
      return Smile;
    }
  }
}

const CHAT_THREAD_EMOJI_FREQUENT_CATEGORY = "frequently-used";

interface ChatThreadEmojiCategory {
  key: string;
  label: string;
  icon: LucideIcon;
  items: ChatThreadEmojiItem[];
  showShortcutDigits: boolean;
  // The emoji dataset names an emoji the way a shortcode does; the frequently
  // used row names it the way this product does ("Done", "Urgent"), which is
  // translated and must not be dressed up as a shortcode.
  shortcodeNames: boolean;
}

function chatThreadEmojiDisplayName(
  name: string,
  shortcodeNames: boolean,
): string {
  return shortcodeNames ? `:${name.replace(/\s+/g, "_")}:` : name;
}

function chatThreadEmojiSectionId(key: string): string {
  return `chat-thread-emoji-section-${encodeURIComponent(key)}`;
}

// The category whose title is pinned right now: the last section that has
// already reached the top of the feed.
function pinnedChatThreadEmojiCategory(feed: HTMLElement): string | null {
  const sections = Array.from(
    feed.querySelectorAll<HTMLElement>("[data-chat-thread-emoji-section]"),
  );
  let pinned: string | null = null;
  for (const section of sections) {
    if (section.offsetTop > feed.scrollTop + 1) {
      break;
    }
    pinned = section.dataset.chatThreadEmojiSection ?? null;
  }
  return pinned;
}

// Where the feed lands when it jumps to a section. A short final category
// cannot scroll all the way to its own offset, so clamp to the last reachable
// position: the jump and the arrival check have to agree on the same number.
function chatThreadEmojiScrollTarget(
  feed: HTMLElement,
  section: HTMLElement,
): number {
  return Math.min(section.offsetTop, feed.scrollHeight - feed.clientHeight);
}

// Returns whether the feed will actually move. A jump that scrolls nowhere
// emits no scroll event, so the caller must not wait for one.
function scrollChatThreadEmojiCategoryIntoView(key: string): boolean {
  const section = document.getElementById(chatThreadEmojiSectionId(key));
  const feed = section?.closest<HTMLElement>("[data-chat-thread-emoji-feed]");
  if (!section || !feed || typeof feed.scrollTo !== "function") {
    return false;
  }
  const top = chatThreadEmojiScrollTarget(feed, section);
  if (Math.abs(top - feed.scrollTop) <= 1) {
    return false;
  }
  feed.scrollTo({ top, behavior: "smooth" });
  return true;
}

function chatThreadEmojiCategories(
  frequentLabel: string,
  frequentItems: ChatThreadEmojiItem[],
  groups: { name: string; emojis: ChatThreadEmojiItem[] }[] | null,
): ChatThreadEmojiCategory[] {
  return [
    {
      key: CHAT_THREAD_EMOJI_FREQUENT_CATEGORY,
      label: frequentLabel,
      icon: Clock,
      items: frequentItems,
      showShortcutDigits: true,
      shortcodeNames: false,
    },
    ...(groups ?? []).map((group) => {
      return {
        key: group.name,
        label: group.name,
        icon: chatThreadEmojiCategoryIcon(group.name),
        items: group.emojis,
        showShortcutDigits: false,
        shortcodeNames: true,
      };
    }),
  ];
}

function ChatThreadEmojiCategoryRail({
  categories,
  onSelect,
}: {
  categories: ChatThreadEmojiCategory[];
  onSelect: (key: string) => void;
}) {
  const { t } = useTranslation();
  // Held here rather than in the picker so that following the feed re-renders
  // the rail alone, not the ~1,900 emoji buttons below it.
  const activeCategory = useGet(chatThreadEmojiActiveCategory$);
  const selectedCategory =
    activeCategory ?? CHAT_THREAD_EMOJI_FREQUENT_CATEGORY;

  // These buttons scroll one continuous feed. Toolbar owns keyboard focus;
  // the pinned section owns the current-location indicator independently.
  return (
    <Toolbar.Root
      aria-label={t(($) => {
        return $.chat.thread.emojiCategories;
      })}
      // 7px top and bottom keeps the buttons clear of the popover edge and of
      // the divider; the active bar then sits inside the bottom gap.
      className="flex gap-0.5 border-b border-border px-2 py-[7px]"
    >
      {categories.map((category) => {
        const CategoryIcon = category.icon;
        const selected = category.key === selectedCategory;
        return (
          <Toolbar.Button
            key={category.key}
            type="button"
            aria-current={selected ? "location" : undefined}
            aria-controls={chatThreadEmojiSectionId(category.key)}
            aria-label={category.label}
            className={cn(
              "relative flex h-8 flex-1 items-center justify-center rounded-lg transition-colors hover:bg-state-hover hover:text-foreground focus-visible:bg-state-hover focus-visible:text-foreground",
              selected ? "text-foreground" : "text-muted-foreground",
            )}
            onClick={() => {
              onSelect(category.key);
            }}
          >
            <CategoryIcon size={16} aria-hidden="true" />
            {selected && (
              <span
                aria-hidden="true"
                // -8px == the row's 7px bottom padding plus its 1px border, so
                // the bar seats on the divider instead of floating above it.
                className="absolute -bottom-2 h-0.5 w-4 rounded-t-sm bg-primary"
              />
            )}
          </Toolbar.Button>
        );
      })}
    </Toolbar.Root>
  );
}

function ChatThreadEmojiPicker({
  hasEmoji,
  onSelect,
  onRemove,
}: {
  hasEmoji: boolean;
  onSelect: (emoji: string) => void;
  onRemove: () => void;
}) {
  const { t } = useTranslation();
  const query = useGet(chatThreadEmojiQuery$);
  const setQuery = useSet(setChatThreadEmojiQuery$);
  const groups = useLastResolved(chatThreadEmojiGroups$) ?? null;
  const frequentlyUsedEmoji = useFrequentlyUsedEmoji();
  const setActiveCategory = useSet(setChatThreadEmojiActiveCategory$);
  const setPendingJump = useSet(setChatThreadEmojiPendingJump$);

  const isSearching = query.trim().length > 0;
  const searchResults =
    isSearching && groups ? filterChatThreadEmojiGroups(groups, query) : [];

  const categories = chatThreadEmojiCategories(
    t(($) => {
      return $.chat.thread.frequentlyUsed;
    }),
    frequentlyUsedEmoji,
    groups,
  );
  function jumpToCategory(key: string): void {
    if (isSearching) {
      setQuery("");
    }
    setActiveCategory(key);
    // The sections may only mount once the query clears, so scroll on the next
    // frame rather than against the pre-clear layout. Only hold the highlight
    // when the feed really moves — otherwise no scroll event would arrive to
    // release the hold and the rail would stop following the feed for good.
    window.requestAnimationFrame(() => {
      setPendingJump(scrollChatThreadEmojiCategoryIntoView(key) ? key : null);
    });
  }

  return (
    <div className="flex flex-col">
      <ChatThreadEmojiCategoryRail
        categories={categories}
        onSelect={jumpToCategory}
      />
      <div
        // The gap below the field belongs to this row, because a search hides
        // the sections and puts a bare result grid under it. 12px here plus
        // the title's own pt-1 puts the first title the same 16px below the
        // field as every later title sits below the grid above it.
        className="flex items-center gap-2 px-2 pb-3 pt-2"
      >
        <div className="relative flex-1">
          <Search
            size={15}
            className="pointer-events-none absolute left-2.5 top-1/2 -translate-y-1/2 text-muted-foreground"
            aria-hidden="true"
          />
          <Input
            aria-label={t(($) => {
              return $.chat.thread.searchEmoji;
            })}
            placeholder={t(($) => {
              return $.chat.thread.searchEmoji;
            })}
            value={query}
            autoFocus
            onChange={(event) => {
              setQuery(event.target.value);
            }}
            className="h-8 pl-8"
          />
        </div>
        {hasEmoji && (
          <button
            type="button"
            className="shrink-0 rounded-md px-2 py-1 text-xs text-muted-foreground transition-colors hover:bg-state-hover hover:text-foreground"
            onClick={onRemove}
          >
            {t(($) => {
              return $.chat.actions.remove;
            })}
          </button>
        )}
      </div>
      <ChatThreadEmojiFeed
        categories={categories}
        searchResults={isSearching ? searchResults : null}
        onSelect={onSelect}
      />
      <ChatThreadEmojiPreview />
    </div>
  );
}

// Names whichever emoji the pointer or keyboard is on, so the grid stays a
// grid of glyphs and the reader still gets a label for the one in question.
function ChatThreadEmojiPreview() {
  const { t } = useTranslation();
  const preview = useGet(chatThreadEmojiPreview$);

  return (
    <div className="flex h-10 shrink-0 items-center gap-2 border-t border-border px-2">
      {preview ? (
        <>
          <span
            aria-hidden="true"
            className="font-family-emoji text-lg leading-none"
          >
            {preview.emoji}
          </span>
          <span className="truncate text-xs font-medium text-muted-foreground">
            {preview.name}
          </span>
        </>
      ) : (
        <span className="text-xs text-muted-foreground/70">
          {t(($) => {
            return $.chat.thread.pickEmoji;
          })}
        </span>
      )}
    </div>
  );
}

function ChatThreadEmojiFeed({
  categories,
  searchResults,
  onSelect,
}: {
  categories: ChatThreadEmojiCategory[];
  searchResults: ChatThreadEmojiItem[] | null;
  onSelect: (emoji: string) => void;
}) {
  const { t } = useTranslation();
  const setActiveCategory = useSet(setChatThreadEmojiActiveCategory$);
  const pendingJump = useGet(chatThreadEmojiPendingJump$);
  const setPendingJump = useSet(setChatThreadEmojiPendingJump$);
  const setPreview = useSet(setChatThreadEmojiPreview$);

  // One delegated listener on the feed rather than a pair on each of the ~1,900
  // buttons. Pointer and keyboard both report through it.
  function previewEmojiUnder(target: EventTarget): void {
    if (!(target instanceof Element)) {
      return;
    }
    const button = target.closest<HTMLElement>("[data-chat-thread-emoji]");
    const emoji = button?.dataset.chatThreadEmoji;
    const name = button?.dataset.chatThreadEmojiName;
    setPreview(emoji && name ? { emoji, name } : null);
  }

  function handleScroll(event: ReactUIEvent<HTMLDivElement>): void {
    const feed = event.currentTarget;
    if (pendingJump !== null) {
      const target = feed.querySelector<HTMLElement>(
        `[data-chat-thread-emoji-section="${pendingJump}"]`,
      );
      // Release the hold once the jump lands, and also when its section is no
      // longer around to land on, so the hold can never outlive the jump.
      if (
        !target ||
        Math.abs(chatThreadEmojiScrollTarget(feed, target) - feed.scrollTop) <=
          1
      ) {
        setPendingJump(null);
      }
      return;
    }
    setActiveCategory(pinnedChatThreadEmojiCategory(feed));
  }

  // Scrolling by hand aborts an in-flight smooth scroll, so the jump will never
  // reach its target: hand the feed back the highlight immediately.
  function releasePendingJump(): void {
    if (pendingJump !== null) {
      setPendingJump(null);
    }
  }

  return (
    <div
      data-chat-thread-emoji-feed=""
      // relative so each section's offsetTop is measured against the feed.
      className="relative max-h-72 overflow-y-auto px-2 pb-2"
      onScroll={handleScroll}
      onWheel={releasePendingJump}
      onTouchStart={releasePendingJump}
      onPointerDown={releasePendingJump}
      onMouseOver={(event) => {
        previewEmojiUnder(event.target);
      }}
      onFocus={(event) => {
        previewEmojiUnder(event.target);
      }}
      onMouseLeave={() => {
        setPreview(null);
      }}
    >
      {searchResults !== null ? (
        searchResults.length > 0 ? (
          <ChatThreadEmojiGrid items={searchResults} onSelect={onSelect} />
        ) : (
          <p className="px-1 py-6 text-center text-xs text-muted-foreground">
            {t(($) => {
              return $.chat.thread.noEmojiFound;
            })}
          </p>
        )
      ) : (
        categories.map((category) => {
          return (
            <ChatThreadEmojiSection
              key={category.key}
              categoryKey={category.key}
              label={category.label}
              items={category.items}
              onSelect={onSelect}
              showShortcutDigits={category.showShortcutDigits}
              shortcodeNames={category.shortcodeNames}
            />
          );
        })
      )}
    </div>
  );
}

function ChatThreadEmojiSection({
  categoryKey,
  label,
  items,
  onSelect,
  showShortcutDigits = false,
  shortcodeNames = true,
}: {
  categoryKey: string;
  label: string;
  items: ChatThreadEmojiItem[];
  onSelect: (emoji: string) => void;
  showShortcutDigits?: boolean;
  shortcodeNames?: boolean;
}) {
  const { t } = useTranslation();
  // Ctrl+Shift is a shared prefix for every digit shortcut, so surface it once
  // as a quiet hint next to the label rather than repeating it on each emoji.
  // getShortcutParts keeps the modifiers OS-aware (⌃⇧ on Mac, Ctrl+Shift else).
  const shortcutHint = showShortcutDigits
    ? `${formatModifierPrefix(getShortcutParts("ctrl+shift"))} + ${t(($) => {
        return $.chat.shortcuts.number;
      })}`
    : null;
  return (
    <div
      id={chatThreadEmojiSectionId(categoryKey)}
      data-chat-thread-emoji-section={categoryKey}
      // The pinned title's fade has to sit below its text, so the space that
      // separates it from the previous grid cannot come from the sticky box
      // itself. Carry it here instead, at twice the 8px left under the label,
      // so the title reads as a heading for its own grid and not as a caption
      // for the one above it. The first section has no grid above it — the
      // search row already spaces it off the field.
      className="mt-3 first:mt-0"
    >
      <div
        // Fade to transparent at the lower edge so emoji dissolve as they
        // scroll under the pinned title instead of colliding with it. The
        // fade has to live below the text, so pb-2 doubles as the gap to the
        // grid; from-75% keeps the whole label — descenders included — on the
        // solid part of that 28px box rather than over the fading part.
        className="sticky top-0 z-10 flex items-baseline justify-between gap-2 bg-gradient-to-b from-popover from-75% to-transparent pb-2 pt-1"
      >
        <span className="text-xs font-medium text-muted-foreground">
          {label}
        </span>
        {shortcutHint && (
          <span className="text-[11px] text-muted-foreground/70">
            {shortcutHint}
          </span>
        )}
      </div>
      <ChatThreadEmojiGrid
        items={items}
        onSelect={onSelect}
        showShortcutDigits={showShortcutDigits}
        shortcodeNames={shortcodeNames}
      />
    </div>
  );
}

// Join modifier keycap labels the way each platform reads them: Mac symbols
// run together (⌃⇧), word labels are joined with "+" (Ctrl+Shift).
function formatModifierPrefix(modifiers: string[]): string {
  const usesWords = /[A-Za-z]/.test(modifiers[0] ?? "");
  return modifiers.join(usesWords ? "+" : "");
}

function ChatThreadEmojiGrid({
  items,
  onSelect,
  showShortcutDigits = false,
  shortcodeNames = true,
}: {
  items: ChatThreadEmojiItem[];
  onSelect: (emoji: string) => void;
  showShortcutDigits?: boolean;
  shortcodeNames?: boolean;
}) {
  // Nine columns so the nine frequently-used digit shortcuts sit on a single
  // row; every other emoji group uses the same width to stay aligned.
  return (
    <div className="grid grid-cols-9 gap-0.5">
      {items.map((item, index) => {
        // Ctrl+Shift+1-9 set the first nine "frequently used" icons. Keep a
        // faint digit in the corner and reveal the full combo on hover so the
        // shortcut is discoverable without cluttering the grid.
        const shortcutDigit =
          showShortcutDigits && index < 9 ? index + 1 : null;
        const shortcutLabel =
          shortcutDigit !== null
            ? getShortcutLabel(`ctrl+shift+${shortcutDigit}`)
            : undefined;
        return (
          <button
            key={`${item.name}-${item.emoji}`}
            type="button"
            aria-label={item.name}
            data-chat-thread-emoji={item.emoji}
            data-chat-thread-emoji-name={chatThreadEmojiDisplayName(
              item.name,
              shortcodeNames,
            )}
            aria-description={shortcutLabel}
            // The focus ring is inset because the feed scrolls: an offset ring
            // on the outer columns and on the first and last rows would be
            // clipped by the feed's own overflow box.
            className="relative flex aspect-square items-center justify-center rounded-md text-xl leading-none transition-colors hover:bg-state-hover focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-ring"
            onClick={() => {
              onSelect(item.emoji);
            }}
          >
            <span aria-hidden="true" className="font-family-emoji">
              {item.emoji}
            </span>
            {shortcutDigit !== null && (
              <span
                aria-hidden="true"
                className="pointer-events-none absolute bottom-0 right-0.5 text-[9px] leading-none text-muted-foreground/60"
              >
                {shortcutDigit}
              </span>
            )}
          </button>
        );
      })}
    </div>
  );
}

function formatHeaderWorkflowAutomationRun(value: string | null): string {
  if (!value) {
    return i18n.t(($) => {
      return $.chat.automations.noRuns;
    });
  }
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) {
    return i18n.t(($) => {
      return $.chat.automations.noRuns;
    });
  }
  return date.toLocaleString(i18n.resolvedLanguage, {
    dateStyle: "medium",
    timeStyle: "short",
  });
}

function formatHeaderWorkflowAutomationNextRun(value: string | null): string {
  if (!value) {
    return i18n.t(($) => {
      return $.chat.automations.noUpcomingRun;
    });
  }
  return formatHeaderWorkflowAutomationRun(value);
}

function formatHeaderClockTime(hour: number, minute: number): string {
  return new Intl.DateTimeFormat(i18n.resolvedLanguage, {
    hour: "numeric",
    minute: "2-digit",
  }).format(new Date(2020, 0, 1, hour, minute));
}

function formatHeaderIntervalSeconds(seconds: number): string {
  if (seconds % 3600 === 0) {
    const hours = seconds / 3600;
    return i18n.t(
      ($) => {
        return $.chat.automations.everyHour;
      },
      { count: hours },
    );
  }
  if (seconds % 60 === 0) {
    const minutes = seconds / 60;
    return i18n.t(
      ($) => {
        return $.chat.automations.everyMinute;
      },
      { count: minutes },
    );
  }
  return i18n.t(
    ($) => {
      return $.chat.automations.everySecond;
    },
    { count: seconds },
  );
}

function headerCronRuleLabel(
  cronExpression: string,
  sourceTimezone: string,
  displayTimezone: string,
): string {
  const [minutePart, hourPart, dayOfMonth = "*", , dayOfWeek = "*"] =
    cronExpression.split(" ");
  const minute = Number(minutePart);
  const hour = Number(hourPart);
  if (!Number.isFinite(hour) || !Number.isFinite(minute)) {
    return i18n.t(
      ($) => {
        return $.chat.automations.cronWithTimezone;
      },
      {
        expression: cronExpression,
        timezone: sourceTimezone,
      },
    );
  }
  const converted = cronWallTimeInTimezone(
    hour,
    minute,
    sourceTimezone,
    displayTimezone,
  );
  const time = formatHeaderClockTime(converted.hour, converted.minute);
  if (dayOfMonth !== "*") {
    return i18n.t(
      ($) => {
        return $.chat.automations.monthlyAt;
      },
      {
        day: dayOfMonth,
        time,
      },
    );
  }
  if (dayOfWeek === "1-5") {
    return i18n.t(
      ($) => {
        return $.chat.automations.weekdayAt;
      },
      { time },
    );
  }
  if (dayOfWeek !== "*") {
    const days = dayOfWeek
      .split(",")
      .map((day) => {
        const weekday = Number(day);
        return Number.isInteger(weekday) && weekday >= 0 && weekday <= 6
          ? new Intl.DateTimeFormat(i18n.resolvedLanguage, {
              weekday: "long",
            }).format(new Date(2020, 0, 5 + weekday))
          : undefined;
      })
      .filter(Boolean)
      .join(", ");
    return days
      ? i18n.t(
          ($) => {
            return $.chat.automations.weeklyOnAt;
          },
          { days, time },
        )
      : i18n.t(
          ($) => {
            return $.chat.automations.weeklyAt;
          },
          { time },
        );
  }
  return i18n.t(
    ($) => {
      return $.chat.automations.dailyAt;
    },
    { time },
  );
}

function headerWorkflowAutomationRule(
  automation: HeaderWorkflowAutomationEntry,
): string {
  const source = automation.automation;
  if (source.kind !== "schedule") {
    return automation.summary;
  }
  const schedule = source.schedule;
  if (schedule.type === "loop") {
    return formatHeaderIntervalSeconds(schedule.intervalSeconds);
  }
  if (schedule.type === "once") {
    const { date, hour, minute } = atTimeInTimezone(
      schedule.atTime,
      automation.timezone,
    );
    return i18n.t(
      ($) => {
        return $.chat.automations.onceAt;
      },
      {
        date,
        time: formatHeaderClockTime(hour, minute),
      },
    );
  }
  return headerCronRuleLabel(
    schedule.cronExpression,
    schedule.timezone,
    automation.timezone,
  );
}

type HeaderGmailNewMessageAutomation = Extract<
  ChatThreadWorkflowAutomation,
  { readonly eventType: "gmail-new-message" }
>;
type HeaderGmailTextField = keyof NonNullable<
  HeaderGmailNewMessageAutomation["eventConfig"]["match"]
>;
type HeaderGmailTextMatcher = NonNullable<
  NonNullable<
    HeaderGmailNewMessageAutomation["eventConfig"]["match"]
  >[HeaderGmailTextField]
>;

function quotedAutomationValue(value: string): string {
  return `"${value}"`;
}

function headerGmailFieldLabel(field: HeaderGmailTextField): string {
  switch (field) {
    case "from": {
      return i18n.t(($) => {
        return $.chat.automations.gmail.from;
      });
    }
    case "subject": {
      return i18n.t(($) => {
        return $.chat.automations.gmail.subject;
      });
    }
    case "body": {
      return i18n.t(($) => {
        return $.chat.automations.gmail.body;
      });
    }
    case "to": {
      return i18n.t(($) => {
        return $.chat.automations.gmail.to;
      });
    }
    case "cc": {
      return i18n.t(($) => {
        return $.chat.automations.gmail.cc;
      });
    }
  }
}

function headerGmailMatcherParts(
  field: HeaderGmailTextField,
  matcher: HeaderGmailTextMatcher,
): string[] {
  const fieldLabel = headerGmailFieldLabel(field);
  const parts: string[] = [];
  if (matcher.contains) {
    parts.push(
      i18n.t(
        ($) => {
          return $.chat.automations.matchSummary.contains;
        },
        {
          field: fieldLabel,
          value: quotedAutomationValue(matcher.contains),
        },
      ),
    );
  }
  if (matcher.containsAny) {
    parts.push(
      i18n.t(
        ($) => {
          return $.chat.automations.matchSummary.containsAny;
        },
        {
          field: fieldLabel,
          values: matcher.containsAny.map(quotedAutomationValue).join(", "),
        },
      ),
    );
  }
  if (matcher.doesNotContain) {
    parts.push(
      i18n.t(
        ($) => {
          return $.chat.automations.matchSummary.doesNotContain;
        },
        {
          field: fieldLabel,
          value: quotedAutomationValue(matcher.doesNotContain),
        },
      ),
    );
  }
  if (matcher.doesNotContainAny) {
    parts.push(
      i18n.t(
        ($) => {
          return $.chat.automations.matchSummary.doesNotContainAny;
        },
        {
          field: fieldLabel,
          values: matcher.doesNotContainAny
            .map(quotedAutomationValue)
            .join(", "),
        },
      ),
    );
  }
  return parts;
}

function headerGmailMatchSummary(
  config: HeaderGmailNewMessageAutomation["eventConfig"],
): string {
  const parts: string[] = config.threadId
    ? [
        i18n.t(
          ($) => {
            return $.chat.automations.matchSummary.threadIdIs;
          },
          {
            value: quotedAutomationValue(config.threadId),
          },
        ),
      ]
    : [];
  if (config.match) {
    for (const { field } of GMAIL_TEXT_FIELDS) {
      const matcher = config.match[field];
      if (matcher) {
        parts.push(...headerGmailMatcherParts(field, matcher));
      }
    }
  }
  return parts.length > 0
    ? parts.join("; ")
    : i18n.t(($) => {
        return $.chat.automations.matchSummary.allInboundMessages;
      });
}

function headerAutomationFilterSummary(
  values: readonly string[] | undefined,
  fallback: string,
): string {
  return values?.join(", ") ?? fallback;
}

function headerNotionParentPageSummary(
  title: string | null | undefined,
): string {
  return title
    ? i18n.t(
        ($) => {
          return $.chat.automations.matchSummary.parentPage;
        },
        {
          value: quotedAutomationValue(title),
        },
      )
    : i18n.t(($) => {
        return $.chat.automations.matchSummary.configuredParentPage;
      });
}

function headerNotionDatabaseSummary(title: string | null | undefined): string {
  return title
    ? i18n.t(
        ($) => {
          return $.chat.automations.matchSummary.database;
        },
        {
          value: quotedAutomationValue(title),
        },
      )
    : i18n.t(($) => {
        return $.chat.automations.matchSummary.configuredDatabase;
      });
}

function headerNotionPageSummary(title: string | null | undefined): string {
  return title
    ? i18n.t(
        ($) => {
          return $.chat.automations.matchSummary.page;
        },
        {
          value: quotedAutomationValue(title),
        },
      )
    : i18n.t(($) => {
        return $.chat.automations.matchSummary.configuredPage;
      });
}

function headerWorkflowAutomationMatchSummary(
  automation: ChatThreadWorkflowAutomation,
): string | null {
  if (automation.kind !== "event") {
    return null;
  }
  switch (automation.eventType) {
    case "gmail-label-applied": {
      return i18n.t(
        ($) => {
          return $.chat.automations.matchSummary.label;
        },
        {
          value: quotedAutomationValue(automation.eventConfig.labelName),
        },
      );
    }
    case "github-pull-request": {
      return `${automation.eventConfig.repository} · ${automation.eventConfig.action}`;
    }
    case "gmail-new-message": {
      return headerGmailMatchSummary(automation.eventConfig);
    }
    case "github-workflow-run-completed":
    case "github-workflow-job-completed": {
      return headerAutomationFilterSummary(
        automation.eventConfig.filters.conclusions,
        i18n.t(($) => {
          return $.chat.automations.matchSummary.anyResult;
        }),
      );
    }
    case "github-pull-request-review-submitted": {
      return headerAutomationFilterSummary(
        automation.eventConfig.filters.reviewStates,
        i18n.t(($) => {
          return $.chat.automations.matchSummary.anyReview;
        }),
      );
    }
    case "github-deployment-status-created": {
      return headerAutomationFilterSummary(
        automation.eventConfig.filters.states,
        i18n.t(($) => {
          return $.chat.automations.matchSummary.anyDeploymentState;
        }),
      );
    }
    case "github-issue-comment-created": {
      return headerAutomationFilterSummary(
        automation.eventConfig.filters.commentPrefixes,
        i18n.t(($) => {
          return $.chat.automations.matchSummary.anyComment;
        }),
      );
    }
    case "google-calendar-event-created":
    case "google-calendar-event-updated":
    case "google-calendar-event-cancelled": {
      return i18n.t(
        ($) => {
          return $.chat.automations.matchSummary.calendar;
        },
        {
          value: quotedAutomationValue(automation.eventConfig.calendarId),
        },
      );
    }
    case "google-meet-transcript-generated": {
      return i18n.t(($) => {
        return $.chat.automations.matchSummary.meetingsYouOrganize;
      });
    }
    case "notion-child-page-created": {
      return headerNotionParentPageSummary(
        automation.eventConfig.parentPage.title,
      );
    }
    case "notion-database-item-created": {
      return headerNotionDatabaseSummary(
        automation.eventConfig.dataSource.title,
      );
    }
    case "notion-page-content-updated": {
      if (automation.eventConfig.scope.type === "page") {
        return headerNotionPageSummary(automation.eventConfig.scope.page.title);
      }
      return headerNotionDatabaseSummary(
        automation.eventConfig.scope.dataSource.title,
      );
    }
    default: {
      return null;
    }
  }
}

function headerWorkflowAutomationRows(
  automation: HeaderWorkflowAutomationEntry,
): readonly WorkflowAutomationCardRow[] {
  const rows: WorkflowAutomationCardRow[] = [
    {
      label: i18n.t(($) => {
        return $.chat.automations.status;
      }),
      value: automation.enabled
        ? i18n.t(($) => {
            return $.chat.automations.active;
          })
        : i18n.t(($) => {
            return $.chat.automations.disabled;
          }),
    },
    {
      label:
        automation.automation.kind === "schedule"
          ? i18n.t(($) => {
              return $.chat.automations.schedule;
            })
          : i18n.t(($) => {
              return $.chat.automations.automation;
            }),
      value: headerWorkflowAutomationRule(automation),
    },
    {
      label: i18n.t(($) => {
        return $.chat.automations.lastRun;
      }),
      value: formatHeaderWorkflowAutomationRun(automation.automation.lastRunAt),
    },
  ];
  if (automation.automation.kind === "schedule") {
    rows.push({
      label: i18n.t(($) => {
        return $.chat.automations.nextRun;
      }),
      value: formatHeaderWorkflowAutomationNextRun(
        automation.automation.nextRunAt,
      ),
    });
  }
  const matchSummary = headerWorkflowAutomationMatchSummary(
    automation.automation,
  );
  if (matchSummary) {
    rows.splice(1, 0, {
      label: i18n.t(($) => {
        return $.chat.automations.match;
      }),
      value: matchSummary,
    });
  }
  return rows;
}

function HeaderWorkflowAutomationCard({
  automation,
  headerAutomations,
  threadSidebar,
}: {
  automation: HeaderWorkflowAutomationEntry;
  headerAutomations: HeaderAutomationSignals;
  threadSidebar: ThreadSidebarSignals;
}) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const editor = useGet(threadSidebar.editingAutomation$);
  const closeEditor = useSet(threadSidebar.closeEditingAutomation$);
  const setEditingAutomation = useSet(threadSidebar.setEditingAutomation$);
  const [runningLoadable, runNow] = useLoadableSet(headerAutomations.runNow$);
  const running = runningLoadable.state === "loading";
  const title =
    automation.workflowDisplayName?.trim() || automation.workflowName;
  const rows = headerWorkflowAutomationRows(automation);
  const editing = editor?.automation.id === automation.id;

  return (
    <div className="min-w-0">
      <div className="mb-2 flex min-w-0 items-center justify-between gap-3">
        <p className="min-w-0 truncate text-sm font-normal leading-snug text-muted-foreground">
          {title}
        </p>
        <Link
          pathname={ROUTES.workflowDetailAutomations}
          options={{
            pathParams: {
              workflowId: automation.workflowId,
            },
          }}
          className="inline-flex h-7 shrink-0 items-center gap-1 rounded-md px-1.5 text-xs font-medium text-muted-foreground transition-colors hover:bg-state-hover hover:text-foreground"
        >
          {t(($) => {
            return $.chat.actions.view;
          })}
          <ArrowUpRight size={12} />
        </Link>
      </div>
      <WorkflowAutomationCard
        rows={rows}
        dimmed={!automation.enabled}
        actions={
          <>
            {!automation.automation.official &&
            (automation.automation.kind === "schedule" ||
              (automation.automation.kind === "event" &&
                (automation.automation.eventType === "gmail-new-message" ||
                  automation.automation.eventType ===
                    "gmail-label-applied"))) ? (
              <button
                type="button"
                className="rounded-md px-1 py-1 text-sm font-medium text-muted-foreground underline-offset-4 transition-colors hover:text-foreground hover:underline"
                onClick={() => {
                  setEditingAutomation(automation.automation);
                }}
              >
                {t(($) => {
                  return $.chat.actions.edit;
                })}
              </button>
            ) : null}
            {!automation.automation.official ? (
              <Button
                type="button"
                variant="neutral"
                size="sm"
                className="ml-auto h-8 shrink-0 gap-1.5 rounded-lg px-3 text-xs font-medium"
                disabled={running}
                onClick={() => {
                  detach(
                    runNow(automation.id, pageSignal),
                    Reason.DomCallback,
                    "run header workflow automation now",
                  );
                }}
              >
                {running ? (
                  <Loader2 size={13} className="animate-spin" />
                ) : (
                  <Play size={13} />
                )}
                {running
                  ? t(($) => {
                      return $.chat.automations.starting;
                    })
                  : t(($) => {
                      return $.chat.automations.runNow;
                    })}
              </Button>
            ) : null}
          </>
        }
      />
      <HeaderWorkflowAutomationEditDialog
        automation={
          editor?.automation.id === automation.id
            ? editor.automation
            : automation.automation
        }
        headerAutomations={headerAutomations}
        displayTimezone={automation.timezone}
        open={editing}
        onOpenChange={(open) => {
          if (open) {
            setEditingAutomation(automation.automation);
          } else {
            closeEditor(editor);
          }
        }}
      />
    </div>
  );
}

function HeaderWorkflowAutomationEditDialog({
  automation,
  headerAutomations,
  displayTimezone,
  open,
  onOpenChange,
}: {
  readonly automation: ChatThreadWorkflowAutomation;
  readonly headerAutomations: HeaderAutomationSignals;
  readonly displayTimezone: string;
  readonly open: boolean;
  readonly onOpenChange: (open: boolean) => void;
}) {
  const { t } = useTranslation();
  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent
        maxWidth={
          automation.kind === "event" &&
          automation.eventType === "gmail-new-message"
            ? "2xl"
            : "lg"
        }
      >
        <DialogHeader>
          <DialogTitle>
            {t(($) => {
              return $.chat.automations.edit;
            })}
          </DialogTitle>
          <DialogDescription>
            {t(($) => {
              return $.chat.automations.editDescription;
            })}
          </DialogDescription>
        </DialogHeader>
        {automation.kind === "schedule" ? (
          <HeaderScheduleAutomationEditForm
            automation={automation}
            headerAutomations={headerAutomations}
            displayTimezone={displayTimezone}
            onCancel={() => {
              onOpenChange(false);
            }}
          />
        ) : null}
        {automation.kind === "event" &&
        automation.eventType === "gmail-new-message" ? (
          <HeaderGmailNewMessageAutomationEditForm
            automation={automation}
            headerAutomations={headerAutomations}
            onCancel={() => {
              onOpenChange(false);
            }}
          />
        ) : null}
        {automation.kind === "event" &&
        automation.eventType === "gmail-label-applied" ? (
          <HeaderGmailLabelAutomationEditForm
            automation={automation}
            headerAutomations={headerAutomations}
            onCancel={() => {
              onOpenChange(false);
            }}
          />
        ) : null}
      </DialogContent>
    </Dialog>
  );
}

function localDateTimeInputValue(value: string): string {
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) {
    return "";
  }
  const year = date.getFullYear();
  const month = String(date.getMonth() + 1).padStart(2, "0");
  const day = String(date.getDate()).padStart(2, "0");
  const hour = String(date.getHours()).padStart(2, "0");
  const minute = String(date.getMinutes()).padStart(2, "0");
  return `${year}-${month}-${day}T${hour}:${minute}`;
}

function scheduleFromHeaderAutomationForm(
  automation: Extract<ChatThreadWorkflowAutomation, { kind: "schedule" }>,
  form: FormData,
): WorkflowSchedule | null {
  const schedule = automation.schedule;
  if (schedule.type === "loop") {
    const intervalSeconds = Number(form.get("intervalSeconds"));
    return Number.isInteger(intervalSeconds) && intervalSeconds > 0
      ? { type: "loop", intervalSeconds }
      : null;
  }
  if (schedule.type === "once") {
    const rawAtTime = String(form.get("atTime") ?? "");
    if (!rawAtTime) {
      return null;
    }
    const atTime = new Date(rawAtTime);
    return Number.isNaN(atTime.getTime())
      ? null
      : {
          type: "once",
          atTime: atTime.toISOString(),
          timezone: schedule.timezone,
        };
  }
  const cronExpression = String(form.get("cronExpression") ?? "").trim();
  return cronExpression
    ? {
        type: "cron",
        cronExpression,
        timezone: schedule.timezone,
      }
    : null;
}

function HeaderScheduleAutomationEditForm({
  automation,
  headerAutomations,
  displayTimezone,
  onCancel,
}: {
  readonly automation: Extract<
    ChatThreadWorkflowAutomation,
    { kind: "schedule" }
  >;
  readonly headerAutomations: HeaderAutomationSignals;
  readonly displayTimezone: string;
  readonly onCancel: () => void;
}) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const [updateLoadable, updateAutomation] = useLoadableSet(
    headerAutomations.save$,
  );
  const saving = updateLoadable.state === "loading";
  const schedule = automation.schedule;

  return (
    <form
      className="flex flex-col gap-4"
      onSubmit={(event: FormEvent<HTMLFormElement>) => {
        event.preventDefault();
        const scheduleValue = scheduleFromHeaderAutomationForm(
          automation,
          new FormData(event.currentTarget),
        );
        if (!scheduleValue) {
          return;
        }
        detach(
          updateAutomation(
            { automationId: automation.id, schedule: scheduleValue },
            pageSignal,
          ),
          Reason.DomCallback,
          "update header workflow schedule automation",
        );
      }}
    >
      {schedule.type === "loop" ? (
        <HeaderIntervalField
          disabled={saving}
          defaultIntervalSeconds={schedule.intervalSeconds}
        />
      ) : null}
      {schedule.type === "once" ? (
        <label className="flex flex-col gap-1 text-xs text-muted-foreground">
          {t(($) => {
            return $.chat.automations.runAt;
          })}
          <Input
            name="atTime"
            aria-label={t(($) => {
              return $.chat.automations.runAt;
            })}
            type="datetime-local"
            defaultValue={localDateTimeInputValue(schedule.atTime)}
            disabled={saving}
          />
          <span>
            {t(
              ($) => {
                return $.chat.automations.displaysIn;
              },
              {
                timezone: displayTimezone,
              },
            )}
          </span>
        </label>
      ) : null}
      {schedule.type === "cron" ? (
        <label className="flex flex-col gap-1 text-xs text-muted-foreground">
          {t(($) => {
            return $.chat.automations.cronExpression;
          })}
          <Input
            name="cronExpression"
            aria-label={t(($) => {
              return $.chat.automations.cronExpression;
            })}
            defaultValue={schedule.cronExpression}
            disabled={saving}
          />
          <span>
            {t(
              ($) => {
                return $.chat.automations.runsIn;
              },
              {
                timezone: schedule.timezone,
              },
            )}
          </span>
        </label>
      ) : null}
      <HeaderAutomationEditFooter saving={saving} onCancel={onCancel} />
    </form>
  );
}

function HeaderAutomationEditFooter({
  saving,
  onCancel,
}: {
  saving: boolean;
  onCancel: () => void;
}) {
  const { t } = useTranslation();
  return (
    <DialogFooter>
      <Button
        type="button"
        variant="outline"
        disabled={saving}
        onClick={onCancel}
      >
        {t(($) => {
          return $.chat.actions.cancel;
        })}
      </Button>
      <Button type="submit" disabled={saving}>
        {saving ? <Loader2 size={14} className="animate-spin" /> : null}
        {t(($) => {
          return $.chat.automations.save;
        })}
      </Button>
    </DialogFooter>
  );
}

function HeaderIntervalField({
  disabled,
  defaultIntervalSeconds,
}: {
  readonly disabled: boolean;
  readonly defaultIntervalSeconds: number;
}) {
  const { t } = useTranslation();
  const intervalItems = getWorkflowIntervalSecondOptions(
    defaultIntervalSeconds,
  ).map((seconds) => {
    return {
      value: String(seconds),
      label: formatWorkflowIntervalSeconds(seconds),
    };
  });
  return (
    <label className="flex flex-col gap-1 text-xs text-muted-foreground">
      {t(($) => {
        return $.chat.automations.every;
      })}
      <Select
        items={intervalItems}
        name="intervalSeconds"
        defaultValue={String(defaultIntervalSeconds)}
        disabled={disabled}
      >
        <SelectTrigger
          className="h-9 w-full"
          aria-label={t(($) => {
            return $.chat.automations.every;
          })}
        >
          <SelectValue />
        </SelectTrigger>
        <SelectContent>
          {intervalItems.map((item) => {
            return (
              <SelectItem key={item.value} value={item.value}>
                {item.label}
              </SelectItem>
            );
          })}
        </SelectContent>
      </Select>
    </label>
  );
}

function HeaderGmailThreadIdFields({
  threadId,
  disabled,
}: {
  readonly threadId: string | null | undefined;
  readonly disabled: boolean;
}) {
  const { t } = useTranslation();
  if (!threadId) {
    return null;
  }
  return (
    <div className="grid grid-cols-3 gap-2">
      <Input
        aria-label={t(($) => {
          return $.chat.automations.gmail.threadIdField;
        })}
        value={t(($) => {
          return $.chat.automations.gmail.threadId;
        })}
        readOnly
        disabled
      />
      <Input
        aria-label={t(($) => {
          return $.chat.automations.gmail.threadIdOperator;
        })}
        value={t(($) => {
          return $.chat.automations.gmail.is;
        })}
        readOnly
        disabled
      />
      <Input
        name="threadId"
        aria-label={t(($) => {
          return $.chat.automations.gmail.threadIdValue;
        })}
        defaultValue={threadId}
        disabled={disabled}
        required
      />
    </div>
  );
}

function HeaderGmailTextMatcherFields({
  eventConfig,
  disabled,
}: {
  readonly eventConfig: HeaderGmailNewMessageAutomation["eventConfig"];
  readonly disabled: boolean;
}) {
  const { t } = useTranslation();
  return (
    <div className="grid gap-3 sm:grid-cols-2">
      {GMAIL_TEXT_FIELDS.map(({ field }) => {
        const label = headerGmailFieldLabel(field);
        return (
          <div key={field} className="grid grid-cols-3 gap-2">
            <Input
              name={`${field}Contains`}
              aria-label={t(
                ($) => {
                  return $.chat.automations.gmail.contains;
                },
                { field: label },
              )}
              defaultValue={gmailMatcherDefaultValue(
                eventConfig,
                field,
                "contains",
              )}
              disabled={disabled}
              placeholder={t(
                ($) => {
                  return $.chat.automations.gmail.contains;
                },
                { field: label },
              )}
            />
            <Input
              name={`${field}ContainsAny`}
              aria-label={t(
                ($) => {
                  return $.chat.automations.gmail.containsAny;
                },
                { field: label },
              )}
              defaultValue={gmailMatcherDefaultValue(
                eventConfig,
                field,
                "containsAny",
              )}
              disabled={disabled}
              placeholder={t(
                ($) => {
                  return $.chat.automations.gmail.containsAny;
                },
                { field: label },
              )}
            />
            <Input
              name={`${field}DoesNotContain`}
              aria-label={t(
                ($) => {
                  return $.chat.automations.gmail.doesNotContain;
                },
                { field: label },
              )}
              defaultValue={gmailMatcherDefaultValue(
                eventConfig,
                field,
                "doesNotContain",
              )}
              disabled={disabled}
              placeholder={t(
                ($) => {
                  return $.chat.automations.gmail.doesNotContain;
                },
                { field: label },
              )}
            />
          </div>
        );
      })}
    </div>
  );
}

function HeaderGmailNewMessageAutomationEditForm({
  automation,
  headerAutomations,
  onCancel,
}: {
  readonly automation: Extract<
    ChatThreadWorkflowAutomation,
    { eventType: "gmail-new-message" }
  >;
  readonly headerAutomations: HeaderAutomationSignals;
  readonly onCancel: () => void;
}) {
  const pageSignal = useGet(pageSignal$);
  const [updateLoadable, updateAutomation] = useLoadableSet(
    headerAutomations.save$,
  );
  const saving = updateLoadable.state === "loading";

  return (
    <form
      className="flex flex-col gap-4"
      onSubmit={(event: FormEvent<HTMLFormElement>) => {
        event.preventDefault();
        const form = new FormData(event.currentTarget);
        detach(
          updateAutomation(
            {
              automationId: automation.id,
              eventConfig: buildGmailNewMessageEventConfig(
                form,
                automation.eventConfig,
              ),
            },
            pageSignal,
          ),
          Reason.DomCallback,
          "update header workflow Gmail automation",
        );
      }}
    >
      <HeaderGmailThreadIdFields
        threadId={automation.eventConfig.threadId}
        disabled={saving}
      />
      <HeaderGmailTextMatcherFields
        eventConfig={automation.eventConfig}
        disabled={saving}
      />
      <HeaderAutomationEditFooter saving={saving} onCancel={onCancel} />
    </form>
  );
}

function HeaderGmailLabelAutomationEditForm({
  automation,
  headerAutomations,
  onCancel,
}: {
  readonly automation: Extract<
    ChatThreadWorkflowAutomation,
    { eventType: "gmail-label-applied" }
  >;
  readonly headerAutomations: HeaderAutomationSignals;
  readonly onCancel: () => void;
}) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const [updateLoadable, updateAutomation] = useLoadableSet(
    headerAutomations.save$,
  );
  const saving = updateLoadable.state === "loading";

  return (
    <form
      className="flex flex-col gap-4"
      onSubmit={(event: FormEvent<HTMLFormElement>) => {
        event.preventDefault();
        const eventConfig = buildGmailLabelAppliedEventConfig(
          new FormData(event.currentTarget),
        );
        if (!eventConfig) {
          return;
        }
        detach(
          updateAutomation(
            { automationId: automation.id, eventConfig },
            pageSignal,
          ),
          Reason.DomCallback,
          "update header workflow Gmail label automation",
        );
      }}
    >
      <label className="flex flex-col gap-1 text-xs text-muted-foreground">
        {t(($) => {
          return $.chat.automations.gmail.labelName;
        })}
        <Input
          name="labelName"
          aria-label={t(($) => {
            return $.chat.automations.gmail.labelName;
          })}
          required
          defaultValue={automation.eventConfig.labelName}
          disabled={saving}
          placeholder={t(($) => {
            return $.chat.automations.gmail.labelPlaceholder;
          })}
        />
      </label>
      <HeaderAutomationEditFooter saving={saving} onCancel={onCancel} />
    </form>
  );
}
function HeaderAutomationSidebar({
  thread,
  onClose,
}: {
  thread: ChatPanelSignals;
  onClose: () => void;
}) {
  const { t } = useTranslation();
  const workflowAutomations$ = thread.headerAutomations.automations$;
  const workflowAutomationsLoadable = useLastLoadable(workflowAutomations$);
  const lastResolvedAutomations = useLastResolved(workflowAutomations$);
  const workflowAutomations =
    workflowAutomationsLoadable.state === "hasData"
      ? workflowAutomationsLoadable.data
      : (lastResolvedAutomations ?? []);
  const isEmpty = workflowAutomations.length === 0;
  const loading = isEmpty && workflowAutomationsLoadable.state === "loading";
  // A failed refresh keeps the last list; only a failed first read is shown.
  const failed =
    workflowAutomationsLoadable.state === "hasError" &&
    lastResolvedAutomations === undefined;

  return (
    <aside
      aria-label={t(($) => {
        return $.chat.automations.title;
      })}
      className="flex h-full w-full min-h-0 flex-col border-l border-border/60 bg-background xl:border-l-0"
      data-testid="automation-sidebar"
    >
      <div className="flex min-h-14 shrink-0 items-center gap-3 border-b border-border/60 px-4 py-2">
        <div className="min-w-0 flex-1">
          <div className="truncate text-sm font-medium text-foreground">
            {t(($) => {
              return $.chat.automations.title;
            })}
          </div>
        </div>
        <Button
          showTooltip
          type="button"
          onClick={onClose}
          aria-label={t(($) => {
            return $.chat.automations.close;
          })}
          variant="quiet"
          size="icon-sm"
        >
          <X size={16} />
        </Button>
      </div>

      <div className="min-h-0 flex-1 overflow-y-auto px-4 py-4">
        {loading ? (
          <div className="grid gap-3">
            <Skeleton className="h-36 rounded-lg" />
            <Skeleton className="h-36 rounded-lg" />
          </div>
        ) : failed ? (
          <div
            role="alert"
            className="flex h-full items-center justify-center px-6 text-center text-sm text-muted-foreground"
          >
            {t(($) => {
              return $.chat.automations.loadFailed;
            })}
          </div>
        ) : isEmpty ? (
          <ChatPanelEmptyState
            image={emptyAutomationsImg}
            title={t(($) => {
              return $.chat.automations.emptyTitle;
            })}
            description={t(($) => {
              return $.chat.automations.emptyDescription;
            })}
            className="h-full justify-center px-6"
          />
        ) : (
          <div className="grid gap-3">
            {workflowAutomations.map((automation) => {
              return (
                <HeaderWorkflowAutomationCard
                  key={automation.id}
                  automation={automation}
                  headerAutomations={thread.headerAutomations}
                  threadSidebar={thread.sidebar}
                />
              );
            })}
          </div>
        )}
      </div>
    </aside>
  );
}

// ---------------------------------------------------------------------------
// SessionChatPage — real conversation backed by agent runs
// ---------------------------------------------------------------------------

function ChatThreadAppSkeletonHandoff({
  thread,
}: {
  thread: ChatPanelSignals;
}) {
  const initialEventsReady = useGet(thread.initialEventsReady$);
  const hideAppSkeletonOnContentReadyRef = useSet(
    hideAppSkeletonOnContentReadyRef$,
  );
  if (!initialEventsReady) {
    return null;
  }
  return <span ref={hideAppSkeletonOnContentReadyRef} hidden />;
}

function ChatThread({
  isMain,
  thread,
}: {
  isMain?: boolean;
  thread: ChatPanelSignals;
}) {
  const { t } = useTranslation();
  const setContainerRef = useSet(
    isMain ? thread.setMainContainerRef$ : thread.setContainerRef$,
  );

  return (
    <section
      aria-label={t(($) => {
        return $.chat.thread.ariaLabel;
      })}
      className="flex min-w-0 basis-0 flex-1 flex-col min-h-0 bg-transparent focus:outline-none"
      data-chat-thread-container-id={thread.threadId}
      ref={setContainerRef}
      tabIndex={-1}
    >
      <ChatThreadContent thread={thread} />
      {isMain ? <ChatThreadAppSkeletonHandoff thread={thread} /> : null}
    </section>
  );
}

function MissingChatThread({ threadId }: { threadId: string }) {
  const { t } = useTranslation();
  return (
    <section
      aria-label={t(($) => {
        return $.chat.thread.ariaLabel;
      })}
      className="flex min-w-0 basis-0 flex-1 flex-col min-h-0 bg-transparent focus:outline-none"
      data-chat-thread-container-id={threadId}
      tabIndex={-1}
    >
      <ChatThreadNotFound />
    </section>
  );
}

function ChatThreadPane({
  isMain,
  pane,
}: {
  isMain?: boolean;
  pane: Exclude<ChatThreadPaneState, null>;
}) {
  return pane.kind === "thread" ? (
    <ChatThread
      key={pane.thread.threadId}
      isMain={isMain}
      thread={pane.thread}
    />
  ) : (
    <MissingChatThread threadId={pane.threadId} />
  );
}

function ChatThreadArea({
  leftPane,
  rightPane,
}: {
  leftPane: ChatThreadPaneState;
  rightPane: ChatThreadPaneState;
}) {
  const setKeyboardScrollRoot = useSet(setChatKeyboardScrollRoot$);

  return (
    <div
      ref={setKeyboardScrollRoot}
      className="flex w-full flex-1 min-w-0 min-h-0 bg-transparent"
    >
      {leftPane && <ChatThreadPane isMain pane={leftPane} />}
      {rightPane && (
        <>
          <div className="w-px shrink-0 bg-divider/60" aria-hidden="true" />
          <ChatThreadPane pane={rightPane} />
        </>
      )}
    </div>
  );
}

function ThreadAutomationsSidebarSlot({
  thread,
}: {
  thread: ChatPanelSignals;
}) {
  const close = useSet(thread.sidebar.close$);
  return <HeaderAutomationSidebar thread={thread} onClose={close} />;
}

export function ChatThreadSidebarPane() {
  const active = useGet(activeThreadSidebar$);
  if (!active) {
    return null;
  }
  return active.target.type === "automations" ? (
    <ThreadAutomationsSidebarSlot thread={active.thread} />
  ) : (
    <ThreadSidebarSlot thread={active.thread} target={active.target} />
  );
}

export function ChatThreadPage() {
  const leftPane = useGet(currentLeftPane$);
  const rightPane = useGet(currentRightPane$);
  return (
    <>
      <ChatThreadArea leftPane={leftPane} rightPane={rightPane} />
      <ChatConnectorActionConnectModal />
      <RemoteDeviceApprovalLinkDialog />
    </>
  );
}

const DEFAULT_THINKING_INDICATORS: ThinkingIndicators = Object.freeze({
  kind: "thinking",
  runId: null,
  messages: [],
});

type RunStatusRow = "thinking-indicators" | "finished";

// Only the row holding the status row reads the run's status. A status tail
// event (such as a run error) leaves no row holding it.
function runStatusRow(
  thinkingIndicatorsShown: boolean,
  runFinished: boolean,
): RunStatusRow | undefined {
  if (thinkingIndicatorsShown) {
    return "thinking-indicators";
  }
  return runFinished ? "finished" : undefined;
}

function ChatThreadRenderedEventGroups({
  thread,
}: {
  thread: ChatPanelSignals;
}) {
  const rows = useGet(thread.visibleRows$);
  const layout = useGet(thread.transcriptPages.layout$);
  const bindPages = useSet(thread.transcriptPages.containerOnRef$);
  const bindPage = useSet(thread.transcriptPages.pageOnRef$);
  const renderRow = (row: ChatThreadRowSignals) => {
    return (
      <ChatThreadRow key={row.model$.toString()} row={row} thread={thread} />
    );
  };
  return (
    <>
      {layout ? (
        <div ref={bindPages}>
          <div
            aria-hidden
            data-transcript-spacer="before"
            style={{ height: layout.before }}
          />
          {layout.pages.map((page, i) => {
            return (
              <div
                key={page.key}
                ref={bindPage}
                data-transcript-page={page.key}
                className={cn(
                  "flex flex-col",
                  CHAT_THREAD_MESSAGE_ROW_GAP_CLASS,
                  (i < layout.pages.length - 1 || layout.after > 0) && "pb-6",
                )}
              >
                {layout.rows[i]!.map(renderRow)}
              </div>
            );
          })}
          <div
            aria-hidden
            data-transcript-spacer="after"
            style={{ height: layout.after }}
          />
        </div>
      ) : (
        rows.map(renderRow)
      )}
    </>
  );
}

function ChatThreadEmptyState({ thread }: { thread: ChatPanelSignals }) {
  const { t } = useTranslation();
  const initialEventsReady = useGet(thread.initialEventsReady$);
  const hasEvents = useLastResolved(thread.hasEvents$);
  if (!initialEventsReady || hasEvents !== false) {
    return null;
  }
  return (
    <div className="flex-1 flex flex-col items-center justify-center py-16 gap-3">
      <img
        src={emptyChatImg}
        alt=""
        role="presentation"
        loading="lazy"
        className="h-24 w-36 object-contain"
      />
      <p className="text-sm text-muted-foreground">
        {t(($) => {
          return $.chat.thread.empty;
        })}
      </p>
    </div>
  );
}

function ChatThreadEventsMain({ thread }: { thread: ChatPanelSignals }) {
  const showTranscript = useGet(thread.initialEventsReady$);
  const scrollContentOnRef = useSet(thread.scrollContentOnRef$);

  return (
    <main className={CHAT_THREAD_CONTENT_MAIN_CLASS}>
      <div
        ref={scrollContentOnRef}
        data-message-container
        className={cn(
          CHAT_THREAD_MESSAGE_LIST_CLASS,
          // Preserve the mounted layout for scroll restoration while loading.
          !showTranscript && "invisible",
        )}
      >
        <ChatThreadEmptyState thread={thread} />
        <ChatThreadRenderedEventGroups thread={thread} />
        <ChatThreadNextRunModelNotice thread={thread} />
      </div>
    </main>
  );
}

function ChatThreadNextRunModelNotice({
  thread,
}: {
  thread: ChatPanelSignals;
}) {
  const runningSelection = useLastResolved(
    thread.composer.model.runningModelSelection$,
  );
  return runningSelection ? (
    <ActiveRunModelNotice thread={thread} runningSelection={runningSelection} />
  ) : null;
}

function ActiveRunModelNotice({
  thread,
  runningSelection,
}: {
  thread: ChatPanelSignals;
  runningSelection: ChatRunModelSelection;
}) {
  const { t } = useTranslation();
  const selectedSelection = useLastResolved(
    thread.composer.model.modelSelection$,
  );
  const catalog = useLastResolved(modelCatalog$);
  if (!selectedSelection) {
    return null;
  }

  // Selected identity is separate from a Run's immutable captured runtime.
  const selectedRunSelection: ChatRunModelSelection = {
    selectedModel: selectedSelection.selectedModel ?? AUTO_SELECTED_MODEL,
    ...(selectedSelection.codexServiceTier === "fast"
      ? { serviceTier: "priority" as const }
      : { serviceTier: selectedSelection.codexServiceTier }),
  };
  let label: string;
  if (
    !sameSelectedModel(
      selectedRunSelection.selectedModel,
      runningSelection.selectedModel,
    )
  ) {
    label = t(
      ($) => {
        return $.chat.run.selectedModelAppliesAfterCurrentRun;
      },
      { model: runModelDisplayName(t, selectedRunSelection, catalog) },
    );
  } else if (
    selectedRunSelection.serviceTier !== runningSelection.serviceTier &&
    (selectedRunSelection.serviceTier === "ultrafast" ||
      runningSelection.serviceTier === "ultrafast")
  ) {
    label = t(
      ($) => {
        return $.chat.run.selectedModelAppliesAfterCurrentRun;
      },
      {
        model: runModelDisplayName(t, selectedRunSelection, catalog),
      },
    );
  } else if (
    fastModeEnabled(selectedRunSelection) !== fastModeEnabled(runningSelection)
  ) {
    label = fastModeEnabled(selectedRunSelection)
      ? t(($) => {
          return $.chat.run.fastModeWillBeOn;
        })
      : t(($) => {
          return $.chat.run.fastModeWillBeOff;
        });
  } else {
    return null;
  }
  return <RunSectionDividerRow label={label} announce />;
}

function createRunWorkSectionControl(
  section: RunWorkSection | null,
  expanded: boolean,
  onToggle: (key: string) => void,
): RunWorkSectionControl | undefined {
  if (section === null) {
    return undefined;
  }
  const { key, ...control } = section;
  return {
    ...control,
    expanded,
    onToggle: () => {
      if (!expanded) {
        captureChatWorkHistoryExpanded({
          workStatus: section.endTime === undefined ? "active" : "completed",
        });
      }
      onToggle(key);
    },
  };
}

// One transcript row. It renders again only when its own row model, folded
// work state or run status changes; the list renders for added, removed or
// reordered rows.
function ChatThreadRow({
  row,
  thread,
}: {
  row: ChatThreadRowSignals;
  thread: ChatPanelSignals;
}) {
  const {
    group,
    runWorkSection,
    statusTailEvents,
    stackFirstOnPrevious,
    holdsStatusRow,
    animateAvatar,
    dateDividers,
    modelChanges,
  } = useGet(row.model$);
  const runWorkExpanded = useGet(row.runWorkExpanded$);
  const toggleRunWorkExpanded = useSet(toggleRunWorkExpanded$);
  // Before the first result, or when the summary request fails, show the
  // default thinking row. A resolved false means the thread is idle.
  const thinkingIndicatorsShown =
    useLastResolved(
      holdsStatusRow
        ? thread.thinkingIndicatorsShown$
        : idleThinkingIndicatorsShown$,
    ) ?? true;
  const runFinished =
    useLastResolved(holdsStatusRow ? thread.runFinished$ : idleRunFinished$) ??
    false;
  const statusRow = holdsStatusRow
    ? runStatusRow(thinkingIndicatorsShown, runFinished)
    : undefined;
  const firstAssistantEvent =
    group.events.find(isRenderableAssistantEvent) ?? group.events[0];
  const assistantDate =
    group.role === "assistant" && firstAssistantEvent !== undefined
      ? dateDividers.get(firstAssistantEvent.id)
      : undefined;
  return (
    <div className="contents">
      {assistantDate ? <ChatThreadDateDivider divider={assistantDate} /> : null}
      <SelectablePagedGroupRow
        group={group}
        animateAvatar={animateAvatar}
        thread={thread}
        modelChanges={modelChanges}
        stackFirstOnPrevious={stackFirstOnPrevious}
        dateDividers={dateDividers}
        runWorkSection={createRunWorkSectionControl(
          runWorkSection,
          runWorkExpanded,
          toggleRunWorkExpanded,
        )}
        statusRow={statusRow}
        statusTailEvents={statusTailEvents}
      />
    </div>
  );
}

function firstRunIdForEvents(
  events: readonly EnrichedChatEvent[],
): string | undefined {
  return events.find((event) => {
    return event.runId !== undefined;
  })?.runId;
}

function formatCompactDuration(totalSeconds: number): string {
  if (totalSeconds < 60) {
    return i18n.t(
      ($) => {
        return $.chat.run.duration.secondsShort;
      },
      {
        count: totalSeconds,
      },
    );
  }
  const totalMinutes = Math.round(totalSeconds / 60);
  if (totalMinutes < 60) {
    return i18n.t(
      ($) => {
        return $.chat.run.duration.minutesShort;
      },
      {
        count: totalMinutes,
      },
    );
  }
  const totalHours = Math.floor(totalMinutes / 60);
  const remainingMinutes = totalMinutes % 60;
  if (remainingMinutes === 0) {
    return i18n.t(
      ($) => {
        return $.chat.run.duration.hoursShort;
      },
      { count: totalHours },
    );
  }
  return i18n.t(
    ($) => {
      return $.chat.run.duration.hoursMinutesShort;
    },
    { hours: totalHours, minutes: remainingMinutes },
  );
}

const RUN_SECTION_LABEL_CLASS =
  "min-w-0 max-w-full shrink-0 break-words font-serif text-sm leading-5 italic text-muted-foreground/50";
const RUN_SECTION_ROW_CLASS =
  "grid grid-cols-1 @[900px]:grid-cols-[36px_minmax(0,1fr)] @[900px]:gap-2.5 @[900px]:-ml-[46px] @[900px]:items-start";

function ChatThreadDateDivider({ divider }: { divider: ChatDateDivider }) {
  if (divider.label === null) {
    return null;
  }
  return (
    <div
      role="separator"
      aria-label={divider.label}
      data-chat-date-divider
      className="flex min-h-5 items-center gap-3"
    >
      <div aria-hidden className="h-px min-w-0 flex-1 bg-divider/40" />
      <time
        dateTime={divider.createdAt}
        title={new Date(divider.createdAt).toLocaleDateString(
          resolvedAppLocale(),
          { dateStyle: "full" },
        )}
        className={cn(RUN_SECTION_LABEL_CLASS, "whitespace-nowrap")}
      >
        {divider.label}
      </time>
      <div aria-hidden className="h-px min-w-0 flex-1 bg-divider/40" />
    </div>
  );
}

function RunSectionDivider({
  label,
  labelPosition = "left",
  className,
}: {
  label: string;
  labelPosition?: "left" | "right";
  className?: string;
}) {
  return (
    <div
      className={cn(
        "flex min-h-5 items-center gap-2",
        CHAT_THREAD_RESPONSE_LINE_CLASS,
        labelPosition === "right" && "flex-row-reverse",
        className,
      )}
    >
      <p
        className={cn(
          RUN_SECTION_LABEL_CLASS,
          labelPosition === "right" && "text-right",
        )}
      >
        {label}
      </p>
      <div role="separator" className="h-px flex-1 bg-divider/40" />
    </div>
  );
}

function RunSectionDividerRow({
  label,
  announce = false,
}: {
  label: string;
  announce?: boolean;
}) {
  const nameLine =
    useLastResolved(featureSwitches$)?.[FeatureSwitchKey.ChatReplyNameLine] ===
    true;
  return (
    <div
      role={announce ? "status" : undefined}
      aria-live={announce ? "polite" : undefined}
      className={nameLine ? undefined : RUN_SECTION_ROW_CLASS}
    >
      {nameLine ? null : <div className="hidden @[900px]:block" />}
      <div className="min-w-0">
        <RunSectionDivider label={label} labelPosition="right" />
      </div>
    </div>
  );
}

function ModelChangeDividerRow({ change }: { change: RunModelChange }) {
  const { t } = useTranslation();
  const catalog = useLastResolved(modelCatalog$);
  return <RunSectionDividerRow label={modelChangeLabel(t, change, catalog)} />;
}

function modelChangeLabel(
  t: TFunction<"common">,
  change: RunModelChange,
  catalog: ModelCatalog | undefined,
): string {
  if (change.kind === "speed") {
    return t(
      ($) => {
        return $.chat.run.speedChangedTo;
      },
      {
        speed: change.ultrafast
          ? t(($) => {
              return $.settings.models.picker.ultrafast;
            })
          : change.fast
            ? t(($) => {
                return $.settings.models.picker.fast;
              })
            : t(($) => {
                return $.settings.models.picker.standard;
              }),
      },
    );
  }
  return change.kind === "model"
    ? t(
        ($) => {
          return $.chat.run.modelChangedTo;
        },
        { model: runModelDisplayName(t, change.selection, catalog) },
      )
    : change.enabled
      ? t(($) => {
          return $.chat.run.fastModeOn;
        })
      : t(($) => {
          return $.chat.run.fastModeOff;
        });
}

function FoldedModelChangeDivider({ change }: { change: RunModelChange }) {
  const { t } = useTranslation();
  const catalog = useLastResolved(modelCatalog$);
  return (
    <RunSectionDivider
      label={modelChangeLabel(t, change, catalog)}
      labelPosition="right"
    />
  );
}

function RunWorkSectionRow({
  startTime,
  endTime,
  stepCount,
  collapsible,
  expanded,
  onToggle,
}: {
  startTime: number;
  endTime?: number;
  stepCount: number;
  collapsible: boolean;
  expanded: boolean;
  onToggle: () => void;
}) {
  const { t } = useTranslation();
  const content = (
    <>
      <span className={CHAT_THREAD_RESPONSE_LEADING_ICON_CLASS}>
        <Hourglass aria-hidden />
      </span>
      <span
        className={cn(
          "inline-flex min-w-0 items-center gap-1",
          CHAT_THREAD_RESPONSE_SUPPORTING_TEXT_CLASS,
        )}
      >
        <ElapsedTime startTime={startTime} endTime={endTime}>
          {(elapsedTime) => {
            const duration = formatCompactDuration(
              Math.max(1, Math.round(elapsedTime / 1000)),
            );
            return endTime === undefined
              ? t(
                  ($) => {
                    return $.chat.run.workingFor;
                  },
                  { duration },
                )
              : t(
                  ($) => {
                    return $.chat.run.workedFor;
                  },
                  { duration },
                );
          }}
        </ElapsedTime>
        {stepCount > 0 ? (
          <>
            <span aria-hidden>·</span>
            <span>
              {t(
                ($) => {
                  return $.activity.events.steps;
                },
                {
                  count: stepCount,
                  formattedCount: formatAppNumber(stepCount),
                },
              )}
            </span>
          </>
        ) : null}
      </span>
      {collapsible ? (
        <ChevronRight
          aria-hidden
          size={16}
          className={cn(
            "ml-1 shrink-0 text-muted-foreground/70 transition-transform",
            expanded && "rotate-90",
          )}
        />
      ) : null}
    </>
  );
  const className = cn(
    "inline-flex min-h-9 w-fit items-center gap-0 rounded-lg pr-1 font-normal text-muted-foreground",
    CHAT_THREAD_RESPONSE_LINE_CLASS,
  );
  return (
    <div
      data-chat-run-work
      data-chat-selection-actions-disabled
      className="flex min-h-9 items-center"
    >
      {collapsible ? (
        <Button
          type="button"
          variant="quiet"
          size="xs"
          aria-expanded={expanded}
          aria-label={t(($) => {
            return expanded
              ? $.chat.run.collapseWorkHistory
              : $.chat.run.expandWorkHistory;
          })}
          onClick={onToggle}
          data-chat-run-work-range
          // The hover surface needs an inset on the side its glyph starts on,
          // otherwise the hourglass sits flush against the left edge while the
          // chevron keeps `pr-1`. The negative margin spends that inset on the
          // overhang, so the glyph still starts on the response column.
          className={cn(className, "h-auto p-0 pl-1.5 pr-1 -ml-1.5")}
        >
          {content}
        </Button>
      ) : (
        <div className={className}>{content}</div>
      )}
    </div>
  );
}

function ChatThreadSkeletonOverlay({ thread }: { thread: ChatPanelSignals }) {
  const initialEventsReady = useGet(thread.initialEventsReady$);
  if (initialEventsReady) {
    return null;
  }

  // The transcript hides its content while loading. Keep this placeholder
  // transparent so the workspace's pane-sized gradient remains continuous.
  return (
    <div
      data-chat-skeleton
      className="absolute inset-0 overflow-hidden pointer-events-none"
    >
      <main className={CHAT_THREAD_CONTENT_MAIN_CLASS}>
        <div
          className={cn(
            "opacity-0 animate-chat-skeleton-reveal",
            CHAT_THREAD_MESSAGE_LIST_CLASS,
          )}
        >
          <ChatSkeleton />
        </div>
      </main>
    </div>
  );
}

function ChatThreadEventsPane({ thread }: { thread: ChatPanelSignals }) {
  const latestTurnScrollRoom =
    useLastResolved(featureSwitches$)?.[
      FeatureSwitchKey.ChatLatestTurnScrollRoom
    ];
  const scrollContainerOnRef = useSet(thread.scrollContainerOnRef$);
  const loadEarlierGroupsAfterScroll = useSet(
    thread.loadEarlierGroupsAfterScroll$,
  );
  const pageSignal = useGet(pageSignal$);
  const standalonePwa = isStandalonePwa();

  const handleScroll = () => {
    detach(loadEarlierGroupsAfterScroll(pageSignal), Reason.DomCallback);
  };

  // This scroll area isolates its local overlays. The masked viewport contains
  // transcript layers; the later skeleton and locator use DOM paint order.
  // Raise only scroll-to-bottom above the expanded locator's hit area, which
  // can overlap the button in narrow split panes.
  return (
    <ScrollArea.Root className="flex-1 min-h-0 isolate">
      <ScrollArea.Viewport
        ref={scrollContainerOnRef}
        data-slot="scroll-area-viewport"
        data-scroll-container
        tabIndex={-1}
        onScroll={handleScroll}
        className={cn(
          "absolute inset-0 focus:outline-none",
          SCROLL_FADE_Y_END,
          latestTurnScrollRoom && "[container-type:size]",
          standalonePwa && "overscroll-contain",
        )}
      >
        <ScrollArea.Content>
          <ChatThreadEventsMain thread={thread} />
        </ScrollArea.Content>
      </ScrollArea.Viewport>
      <ScrollBar data-testid="chat-message-scrollbar" />
      <ChatThreadSkeletonOverlay thread={thread} />
      <ScrollToBottomButton thread={thread} />
      <ChatConversationLocator thread={thread} />
    </ScrollArea.Root>
  );
}

function ChatThreadNotFound() {
  const { t } = useTranslation();
  return (
    <main
      data-chat-thread-not-found
      className="flex min-h-0 flex-1 items-center justify-center px-6 py-16 text-center"
    >
      <h1 className="text-lg font-semibold text-foreground">
        {t(($) => {
          return $.chat.thread.notFound;
        })}
      </h1>
    </main>
  );
}

function ChatThreadFeedbackSlot({ thread }: { thread: ChatPanelSignals }) {
  const sharingPhase = useGet(thread.sharing.phase$);
  if (sharingPhase !== "idle") {
    return null;
  }
  return <ChatFeedbackSelection feedback={thread.feedback} />;
}

function ChatThreadContent({ thread }: { thread: ChatPanelSignals }) {
  const exists = useGet(thread.threadExists$);
  if (!exists) {
    return <ChatThreadNotFound />;
  }

  return <ChatThreadBody thread={thread} />;
}

function useEmptyThreadReady(thread: ChatPanelSignals) {
  const ready = useGet(thread.initialEventsReady$);
  const hasEvents = useLastResolved(thread.hasEvents$);
  return ready && hasEvents === false;
}

function ChatThreadMainContent({
  thread,
  children,
}: {
  thread: ChatPanelSignals;
  children: ReactNode;
}) {
  const empty = useEmptyThreadReady(thread);
  const sharingPhase = useGet(thread.sharing.phase$);
  return empty && sharingPhase === "idle" ? (
    <CapabilityHomeContent signals={thread.composer} />
  ) : (
    children
  );
}

function ChatThreadBody({ thread }: { thread: ChatPanelSignals }) {
  return (
    <>
      <ChatPageLayout
        header={<ChatThreadHeader thread={thread} />}
        footer={<ChatThreadBottomBar thread={thread} />}
      >
        <ChatThreadMainContent thread={thread}>
          <ChatThreadEventsPane thread={thread} />
        </ChatThreadMainContent>
      </ChatPageLayout>
      <ChatThreadFeedbackSlot thread={thread} />
    </>
  );
}

function SharedThreadCreatedLink({
  thread,
  shareUrl,
}: {
  readonly thread: ChatPanelSignals;
  readonly shareUrl: string;
}) {
  const { t } = useTranslation();
  const visibility = useGet(thread.sharing.visibility$);
  return (
    <div className="flex flex-col gap-2 composer-wide:flex-row composer-wide:items-center">
      <Input
        readOnly
        value={shareUrl}
        aria-label={t(($) => {
          return $.chat.sharing.shareLink;
        })}
        className="min-w-0 flex-1"
      />
      {visibility ? (
        <div className="grid gap-2 composer-wide:flex composer-wide:shrink-0 composer-wide:items-center">
          <SharedThreadShareMenu session={visibility} showLabel refreshed />
          <SharedThreadCopyLinkButton session={visibility} />
        </div>
      ) : null}
    </div>
  );
}

function SharedThreadCopyLinkButton({
  session,
}: {
  readonly session: SharedThreadVisibilitySignals;
}) {
  const { t } = useTranslation();
  const copied = useGet(session.copied$);
  const copy = useSet(session.copy$);
  const pageSignal = useGet(pageSignal$);
  return (
    <Button
      onClick={() => {
        detach(copy(pageSignal), Reason.DomCallback, "copy shared thread link");
      }}
    >
      {copied ? <Check size={16} /> : <Copy size={16} />}
      {t(($) => {
        return copied
          ? $.artifacts.sharing.copied
          : $.artifacts.sharing.copyLink;
      })}
    </Button>
  );
}

/** Sharing sits where the composer was, on the shared page surface. Its
 * standard 20px radius is concentric with the controls it holds: their 8px
 * plus the card's 12px padding. */
function ChatShareCard({ children }: { readonly children: ReactNode }) {
  return (
    <ChatComposerFooter>
      <div className="@container/composer">
        <div
          data-slot="chat-share-card"
          className={surfaceVariants({ className: "p-3 composer-wide:pl-4" })}
        >
          {children}
        </div>
      </div>
    </ChatComposerFooter>
  );
}

function ChatShareFooter({ thread }: { readonly thread: ChatPanelSignals }) {
  const { t } = useTranslation();
  const selectedCount = useGet(thread.sharing.selectedCount$);
  const sharedThreadId = useGet(thread.sharing.createdSharedThreadId$);
  const audience = useGet(thread.sharing.audience$);
  const changeAudience = useSet(thread.sharing.changeAudience$);
  const pageSignal = useGet(pageSignal$);
  const [createLoadable, createSharedThread] = useLoadableSet(
    thread.sharing.create$,
  );
  const creating = createLoadable.state === "loading";
  const shareUrl = sharedThreadId
    ? `${window.location.origin}/share/threads/${sharedThreadId}`
    : null;
  return (
    <ChatShareCard>
      {shareUrl ? (
        <SharedThreadCreatedLink
          key={shareUrl}
          thread={thread}
          shareUrl={shareUrl}
        />
      ) : (
        <div className="flex flex-col gap-3 composer-wide:flex-row composer-wide:items-center">
          <div className="min-w-0 flex-1">
            {/* The header carries the count. Until something is chosen this
                says what to do; after that, who can change access. */}
            <p className="text-sm text-muted-foreground">
              {t(($) => {
                return selectedCount === 0
                  ? $.chat.sharing.selectPrompt
                  : $.chat.sharing.accessNote;
              })}
            </p>
            {createLoadable.state === "hasError" ? (
              <p className="mt-0.5 text-xs text-destructive">
                {t(($) => {
                  return $.chat.sharing.createFailed;
                })}
              </p>
            ) : null}
          </div>
          <div className="grid gap-2 composer-wide:flex composer-wide:shrink-0 composer-wide:items-center">
            <SharedThreadAudiencePicker
              audience={audience}
              disabled={creating}
              refreshed
              onChange={changeAudience}
            />
            <Button
              disabled={selectedCount === 0 || creating}
              onClick={() => {
                detach(
                  createSharedThread(pageSignal),
                  Reason.DomCallback,
                  "create shared thread",
                );
              }}
            >
              {creating ? (
                <Loader2 size={16} className="animate-spin" />
              ) : (
                <LinkIcon size={16} />
              )}
              {t(($) => {
                return $.chat.sharing.createLink;
              })}
            </Button>
          </div>
        </div>
      )}
    </ChatShareCard>
  );
}

function LegacySharedThreadCreatedLink({
  thread,
  shareUrl,
}: {
  readonly thread: ChatPanelSignals;
  readonly shareUrl: string;
}) {
  const { t } = useTranslation();
  const visibility = useGet(thread.sharing.visibility$);
  const close = useSet(thread.sharing.close$);
  const pageSignal = useGet(pageSignal$);
  return (
    <div className="flex flex-col gap-2 sm:flex-row sm:items-center">
      <Input
        readOnly
        value={shareUrl}
        aria-label={t(($) => {
          return $.chat.sharing.shareLink;
        })}
        className="min-w-0 flex-1"
      />
      <div className="flex shrink-0 items-center gap-2">
        {visibility && <SharedThreadShareMenu session={visibility} showLabel />}
        <Button
          variant="outline"
          onClick={() => {
            detach(
              close(pageSignal),
              Reason.DomCallback,
              "close shared thread selection",
            );
          }}
        >
          {t(($) => {
            return $.chat.sharing.close;
          })}
        </Button>
      </div>
    </div>
  );
}

function LegacyChatShareFooter({
  thread,
}: {
  readonly thread: ChatPanelSignals;
}) {
  const { t } = useTranslation();
  const selectedCount = useGet(thread.sharing.selectedCount$);
  const sharedThreadId = useGet(thread.sharing.createdSharedThreadId$);
  const audience = useGet(thread.sharing.audience$);
  const changeAudience = useSet(thread.sharing.changeAudience$);
  const pageSignal = useGet(pageSignal$);
  const [createLoadable, createSharedThread] = useLoadableSet(
    thread.sharing.create$,
  );
  const creating = createLoadable.state === "loading";
  const shareUrl = sharedThreadId
    ? `${window.location.origin}/share/threads/${sharedThreadId}`
    : null;
  return (
    <footer className="relative shrink-0 border-t border-border/60 px-4 py-3 sm:px-6">
      <div className="mx-auto flex w-full max-w-[900px] flex-col gap-2">
        {shareUrl ? (
          <LegacySharedThreadCreatedLink
            key={shareUrl}
            thread={thread}
            shareUrl={shareUrl}
          />
        ) : (
          <div className="flex items-center justify-between gap-3">
            <div className="min-w-0">
              <p className="text-sm font-medium text-foreground">
                {t(
                  ($) => {
                    return $.chat.sharing.selectedCount;
                  },
                  { count: selectedCount },
                )}
              </p>
              <p className="mt-0.5 text-xs text-muted-foreground">
                {t(($) => {
                  return $.chat.sharing.visibilityDescription;
                })}
              </p>
              {createLoadable.state === "hasError" ? (
                <p className="mt-0.5 text-xs text-destructive">
                  {t(($) => {
                    return $.chat.sharing.createFailed;
                  })}
                </p>
              ) : null}
            </div>
            <div className="flex shrink-0 items-center gap-2">
              <SharedThreadAudiencePicker
                audience={audience}
                disabled={creating}
                onChange={changeAudience}
              />
              <Button
                disabled={selectedCount === 0 || creating}
                onClick={() => {
                  detach(
                    createSharedThread(pageSignal),
                    Reason.DomCallback,
                    "create shared thread",
                  );
                }}
              >
                {creating ? (
                  <Loader2 size={16} className="animate-spin" />
                ) : (
                  <Share2 size={16} />
                )}
                {t(($) => {
                  return $.chat.sharing.create;
                })}
              </Button>
            </div>
          </div>
        )}
      </div>
    </footer>
  );
}

function ChatThreadBottomBar({
  thread,
}: {
  readonly thread: ChatPanelSignals;
}) {
  const phase = useGet(thread.sharing.phase$);
  const refreshed = useChatShareRefresh();
  if (phase === "idle") {
    return <ChatThreadComposer thread={thread} />;
  }
  return refreshed ? (
    <ChatShareFooter thread={thread} />
  ) : (
    <LegacyChatShareFooter thread={thread} />
  );
}

function ScrollToBottomButton({ thread }: { thread: ChatPanelSignals }) {
  const { t } = useTranslation();
  const awayFromBottom = useGet(thread.awayFromBottom$);
  const scrollToBottom = useSet(thread.scrollToBottom$);
  const pageSignal = useGet(pageSignal$);
  // The thinking row sits at the end of the transcript, so a reader scrolled
  // away from it cannot see that the thread is still working. The button
  // carries that state instead, for exactly as long as the row would show.
  const working = useLastResolved(thread.thinkingIndicatorsShown$) === true;

  if (!awayFromBottom) {
    return null;
  }

  return (
    <IconTooltipButton
      type="button"
      data-scroll-to-bottom
      data-working={working ? "" : undefined}
      aria-label={t(($) => {
        return $.chat.thread.scrollToBottom;
      })}
      onClick={() => {
        detach(scrollToBottom(pageSignal), Reason.DomCallback);
      }}
      className="absolute bottom-4 left-1/2 z-20 flex h-9 w-9 -translate-x-1/2 items-center justify-center rounded-full border border-border bg-background text-muted-foreground shadow-md transition-colors hover:bg-background-hover hover:text-foreground"
    >
      {working ? <ScrollToBottomWorkingDots /> : <ArrowDown size={18} />}
    </IconTooltipButton>
  );
}

const SCROLL_TO_BOTTOM_WORKING_DOT_DELAYS = ["0ms", "160ms", "320ms"] as const;

// Three dots span the arrow's 18px, so the button keeps its size and the mark
// its optical weight when the run finishes and the arrow returns.
function ScrollToBottomWorkingDots() {
  return (
    <span aria-hidden className="flex items-center gap-[3px]">
      {SCROLL_TO_BOTTOM_WORKING_DOT_DELAYS.map((delay) => {
        return (
          <span
            key={delay}
            data-scroll-to-bottom-working-dot
            style={{ animationDelay: delay }}
            className="size-1 rounded-full bg-current motion-safe:animate-working-dot"
          />
        );
      })}
    </span>
  );
}

function RecommendedFollowupIcon({
  followup,
}: {
  followup: RecommendedFollowup;
}) {
  if (followup.kind === "workflow") {
    return <Route size={16} />;
  }
  if (followup.kind === "email") {
    return <Mail size={16} />;
  }
  if (followup.kind !== "generate") {
    return <MessageCircle size={16} />;
  }

  if (followup.generationType === "image") {
    return <Image size={16} />;
  }
  if (followup.generationType === "presentation") {
    return <ChartLine size={16} />;
  }
  if (followup.generationType === "website") {
    return <LinkIcon size={16} />;
  }
  return <Package size={16} />;
}

function recommendedFollowupShownKey(
  source: RecommendedFollowupSource,
): string {
  return [
    source.eventId,
    source.followups.length,
    ...source.followups.map((followup) => {
      return `${followup.kind}:${followup.generationType ?? ""}`;
    }),
  ].join("|");
}

function reportRecommendedFollowupsShown(
  element: HTMLDivElement | null,
  source: RecommendedFollowupSource,
  threadId: string,
  layout: "rows" | "quick-reply-rail" | "presentation-actions",
): void {
  if (!element) {
    return;
  }

  const shownKey = recommendedFollowupShownKey(source);
  if (element.dataset.followupsShownKey === shownKey) {
    return;
  }
  element.dataset.followupsShownKey = shownKey;

  captureRecommendedFollowupsShown({
    threadId,
    messageId: source.eventId,
    layout,
    followups: source.followups,
  });
}

function RecommendedFollowupList({
  thread,
  source,
}: {
  thread: ChatPanelSignals;
  source: RecommendedFollowupSource;
}) {
  const { t } = useTranslation();
  // Quick replies only on actual mobile/touch text-entry devices, mirroring the
  // composer auto-focus heuristic. A desktop window dragged narrow must still
  // render the flat list, so container width is not the deciding factor.
  const showFollowupCards = isMobileTextInputDevice();
  const layout = showFollowupCards ? "quick-reply-rail" : "rows";
  const selectOrAppendComposerText = useSet(
    thread.composer.editor.selectOrAppendText$,
  );
  const handleRecommendedFollowupsRef = (element: HTMLDivElement | null) => {
    reportRecommendedFollowupsShown(element, source, thread.threadId, layout);
  };

  const handleSelect = (
    followup: RecommendedFollowup,
    followupIndex: number,
  ) => {
    captureRecommendedFollowupSelected({
      threadId: thread.threadId,
      messageId: source.eventId,
      layout,
      followupIndex,
      followupCount: source.followups.length,
      followup,
    });
    selectOrAppendComposerText(followup.prompt);
  };

  return (
    <div
      ref={handleRecommendedFollowupsRef}
      role="group"
      aria-label={t(($) => {
        return $.chat.run.keepGoing;
      })}
      // The layout is decided by the device, not by width, so it is not
      // observable through a media query. Tests and e2e read this instead of
      // the styling classes.
      data-followup-layout={layout}
      className={cn(
        // The flat list pulls out by the row buttons' own px-2 so its text
        // aligns with the message column. The rail carries a deeper inner
        // offset of its own, so it stays flush with the column and the
        // composer instead of pulling out to meet them.
        showFollowupCards
          ? "flex items-stretch gap-2 overflow-x-auto overscroll-x-contain [scrollbar-width:none] [&::-webkit-scrollbar]:hidden"
          : "-mx-2",
      )}
    >
      {source.followups.map((followup, followupIndex) => {
        return (
          <button
            key={followup.prompt}
            type="button"
            className={cn(
              "group flex text-left transition-colors",
              // A quick reply sizes to its own text, so a short suggestion
              // stays small and more than one fits on screen. The rail equalises
              // their heights, which is why the contents align to the top: a
              // one-line reply has to start on the same line as its two-line
              // neighbour rather than float in the middle of the taller box.
              //
              // `active:` rather than `hover:` carries the press: Tailwind gates
              // `hover:` behind `(hover: hover)`, which is exactly the devices
              // this branch never runs on. Rest already sits on the hover layer,
              // so hover and press each take the next step up the ladder.
              showFollowupCards
                ? "max-w-[min(17rem,72%)] shrink-0 items-start gap-1.5 rounded-surface bg-state-hover px-4 py-3 hover:bg-state-selected active:bg-state-pressed focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring/50"
                : "min-h-8 w-full items-center gap-0 rounded-lg px-2 py-1 hover:bg-state-hover",
            )}
            onClick={() => {
              handleSelect(followup, followupIndex);
            }}
          >
            <span
              className={cn(
                "text-muted-foreground transition-colors group-hover:text-foreground",
                // A quick reply drops the 28px response rail, but keeps the
                // icons for generation and setup requests so their intent
                // stays visible. `h-6` is one line box, so the glyph centres
                // on the first line of a wrapped suggestion instead of on
                // the whole text block.
                showFollowupCards
                  ? "inline-flex h-6 shrink-0 items-center justify-center"
                  : CHAT_THREAD_RESPONSE_LEADING_ICON_CLASS,
                showFollowupCards && followup.kind === "talk" && "hidden",
              )}
            >
              <RecommendedFollowupIcon followup={followup} />
            </span>
            <span
              className={cn(
                "min-w-0 flex-1 break-words group-hover:text-foreground",
                CHAT_THREAD_RESPONSE_SUPPORTING_TEXT_CLASS,
                // Prompt length is unbounded server-side, so a runaway
                // suggestion is clamped rather than allowed to grow the rail.
                // Two lines is also the rail's ceiling: every card matches the
                // tallest one, so this bounds the whole block.
                showFollowupCards && "line-clamp-2",
              )}
            >
              {followup.prompt}
            </span>
            <ArrowUpRight
              aria-hidden
              size={16}
              className={cn(
                "pointer-events-none ml-3 shrink-0 text-muted-foreground/60 opacity-0 transition-colors group-hover:text-foreground group-hover:opacity-100",
                showFollowupCards && "hidden",
              )}
            />
          </button>
        );
      })}
    </div>
  );
}

function RunPresentationDeliveryActions({
  thread,
  runId,
}: {
  readonly thread: ChatPanelSignals;
  readonly runId?: string;
}) {
  const deliveriesByRun = useGet(thread.presentationDeliveriesByRun$);
  const sharingPhase = useGet(thread.sharing.phase$);
  const switches = useLastResolved(featureSwitches$);
  if (
    !switches?.[FeatureSwitchKey.PresentationDeliveryActions] ||
    !runId ||
    sharingPhase !== "idle"
  ) {
    return null;
  }
  const deliveries = deliveriesByRun.get(runId);
  return deliveries?.map((delivery) => {
    return (
      <PresentationDeliveryActions
        key={delivery.eventId}
        thread={thread}
        delivery={delivery}
      />
    );
  });
}

function PresentationDeliveryActions({
  thread,
  delivery,
}: {
  readonly thread: ChatPanelSignals;
  readonly delivery: PresentationDeliverySource;
}) {
  const { t } = useTranslation();
  const selectOrAppendComposerText = useSet(
    thread.composer.editor.selectOrAppendText$,
  );
  const icons = { animation: Sparkles, notes: NotebookPen, video: Video };
  const labels = {
    animation: t(($) => {
      return $.chat.presentationActions.animation;
    }),
    notes: t(($) => {
      return $.chat.presentationActions.notes;
    }),
    video: t(($) => {
      return $.chat.presentationActions.video;
    }),
  };
  const instructions = {
    animation:
      "Add slide transitions and native object animations. Keep each numbered item's number and text synchronized, preserve editability and existing speaker notes, and verify the modified PowerPoint.",
    notes:
      "Add a speaker script in the notes of each slide. Preserve the slide design and existing animation and verify that notes are attached to the correct slides.",
    video:
      "Export this deck to a playable MP4 with timed slide changes. Preserve its existing transitions and object animations using an actual presentation playback or export. Verify playback before publishing.",
  };
  const { eventId, presentation } = delivery;
  const actions = (["notes", "animation", "video"] as const).filter(
    (action) => {
      return !presentation.completedActions.includes(action);
    },
  );
  if (actions.length === 0) {
    return null;
  }
  const followups = actions.map((action): ChatRecommendedFollowup => {
    return { kind: "talk", prompt: labels[action] };
  });
  return (
    <div
      data-presentation-delivery-actions={presentation.fileId}
      className="w-fit max-w-full rounded-2xl border border-border/70 bg-muted/30 p-3"
      ref={(element) => {
        reportRecommendedFollowupsShown(
          element,
          { eventId, followups },
          thread.threadId,
          "presentation-actions",
        );
      }}
    >
      <div className="flex min-w-0 items-center gap-3 px-1 pb-3 pt-1">
        <div className="flex size-10 shrink-0 items-center justify-center rounded-xl bg-orange-100 text-orange-800 dark:bg-orange-950 dark:text-orange-300">
          <Presentation size={20} aria-hidden />
        </div>
        <div className="min-w-0 flex-1">
          <div
            className="truncate text-sm font-semibold"
            title={presentation.filename}
          >
            {presentation.filename.replace(/\.pptx$/iu, "")}
          </div>
          <div className="mt-0.5 text-xs text-muted-foreground">
            {presentation.filename.split(".").at(-1)?.toUpperCase()}
          </div>
        </div>
        <ArtifactDownloadMenu
          filename={presentation.filename}
          url={presentation.url}
          showGoogleDriveAction={false}
        />
      </div>
      <div
        role="group"
        aria-label={presentation.filename}
        className="flex flex-wrap gap-1.5"
      >
        {actions.map((action, index) => {
          const Icon = icons[action];
          const extension = action === "video" ? "mp4" : "pptx";
          return (
            <Button
              key={action}
              type="button"
              size="sm"
              variant="secondary"
              className="rounded-full"
              onClick={() => {
                captureRecommendedFollowupSelected({
                  threadId: thread.threadId,
                  messageId: eventId,
                  layout: "presentation-actions",
                  followupIndex: index,
                  followupCount: actions.length,
                  followup: { kind: "talk" },
                });
                selectOrAppendComposerText(
                  [
                    `${labels[action]} · ${presentation.url}`,
                    instructions[action],
                    `After verifying the result, deliver it with \`okou web upload-file -f <result.${extension}> --presentation-action ${action} --presentation-source ${eventId}\`.`,
                  ].join("\n\n"),
                );
              }}
            >
              <Icon aria-hidden />
              {labels[action]}
            </Button>
          );
        })}
      </div>
    </div>
  );
}

function ThreadComposerCapabilityTray({
  thread,
}: {
  thread: ChatPanelSignals;
}) {
  return useEmptyThreadReady(thread) ? null : (
    <ComposerCapabilityTray signals={thread.composer} />
  );
}

function ChatThreadComposer({ thread }: { readonly thread: ChatPanelSignals }) {
  const composerLayoutRef = useSet(thread.composerLayoutOnRef$);
  // The pane's canvas runs behind the composer the way it runs behind the
  // header. A fill of its own can only match a flat canvas, and a gradient
  // palette's is not one, so the footer stays transparent and the transcript's
  // own edge fade handles the boundary above it.
  return (
    <ChatComposerFooter ref={composerLayoutRef}>
      <ChatComposer
        signals={thread.composer}
        layout="home"
        discovery={<ThreadComposerCapabilityTray thread={thread} />}
      />
    </ChatComposerFooter>
  );
}

// ---------------------------------------------------------------------------
// Skeleton placeholder while session loads
// ---------------------------------------------------------------------------

function ChatEventSkeletonPair({ compact = false }: { compact?: boolean }) {
  const nameLine =
    useLastResolved(featureSwitches$)?.[FeatureSwitchKey.ChatReplyNameLine] ===
    true;
  return (
    <>
      {/* User bubble skeleton */}
      <div
        data-chat-event-skeleton="user"
        aria-hidden
        className="flex justify-end"
      >
        <Skeleton
          className={cn("h-10 rounded-xl", compact ? "w-[45%]" : "w-[60%]")}
        />
      </div>
      {/* Assistant bubble skeleton */}
      <div
        data-chat-event-skeleton="assistant"
        aria-hidden
        className={
          nameLine
            ? CHAT_THREAD_NAME_LINE_ASSISTANT_MESSAGE_ROW_CLASS
            : CHAT_THREAD_ASSISTANT_MESSAGE_ROW_CLASS
        }
      >
        {nameLine ? (
          <div className={CHAT_THREAD_ASSISTANT_NAME_LINE_CLASS}>
            <Skeleton className="size-7 shrink-0 rounded-lg" />
            <Skeleton className="h-3 w-16 rounded-lg" />
          </div>
        ) : (
          <Skeleton className="h-7 w-7 @[900px]:h-9 @[900px]:w-9 shrink-0 @[900px]:mt-0.5 rounded-xl" />
        )}
        <div className="flex flex-col gap-2">
          <Skeleton
            className={cn("h-4 rounded-lg", compact ? "w-[85%]" : "w-[90%]")}
          />
          <Skeleton
            className={cn("h-4 rounded-lg", compact ? "w-[60%]" : "w-[75%]")}
          />
          {!compact && <Skeleton className="h-4 w-[40%] rounded-lg" />}
        </div>
      </div>
    </>
  );
}

function ChatSkeleton() {
  return (
    <>
      <ChatEventSkeletonPair />
      <ChatEventSkeletonPair compact />
    </>
  );
}

// ---------------------------------------------------------------------------
// Thinking indicator — shown the entire time a run is active
// ---------------------------------------------------------------------------

interface ServerThinkingLabel {
  readonly id: string;
  readonly messages: readonly ThinkingMessage[];
}

function ShimmerText({
  ariaLabel,
  children,
  className,
}: {
  readonly ariaLabel?: string;
  readonly children: ReactNode;
  readonly className?: string;
}) {
  return (
    <p
      className={cn(
        // The bright band lives in the label's own background gradient, so the
        // only thing that moves is the gradient's paint origin; nothing here
        // moves a box that holds glyphs. `contain: paint` keeps the per-frame
        // repaint inside the label. The `-webkit-` clip stays beside
        // `bg-clip-text` because Tailwind emits only the unprefixed property.
        // Chromium treats the two as aliases, so dropping the prefixed one is
        // a browser-support decision rather than a styling change.
        "h-auto min-w-0 flex-1 animate-shimmer truncate bg-shimmer-text bg-clip-text [background-size:200%_100%] [-webkit-background-clip:text] [-webkit-text-fill-color:transparent] [contain:paint]",
        CHAT_THREAD_RESPONSE_SUPPORTING_TEXT_CLASS,
        className,
      )}
      aria-label={ariaLabel}
    >
      {children}
    </p>
  );
}

function ThinkingLabel({
  isQueued,
  thinkingLabel,
  serverThinkingLabel,
}: {
  isQueued: boolean;
  thinkingLabel: string;
  serverThinkingLabel?: ServerThinkingLabel;
}) {
  const { t } = useTranslation();
  const openQueueDrawer = useSet(openQueueDrawer$);

  // The server holds input without a run. The queue drawer shows the org's
  // slot usage by member and how to add slots.
  if (isQueued) {
    const waitingIn = t(($) => {
      return $.chat.run.waitingIn;
    });
    const queueEllipsis = t(($) => {
      return $.chat.run.queueEllipsis;
    });
    return (
      <ShimmerText>
        {waitingIn}{" "}
        <button
          type="button"
          onClick={() => {
            openQueueDrawer();
          }}
          className="underline underline-offset-2"
        >
          {queueEllipsis}
        </button>
      </ShimmerText>
    );
  }

  if (serverThinkingLabel) {
    return (
      <ShimmerText>
        <ThinkingMessages
          key={serverThinkingLabel.id}
          messages={serverThinkingLabel.messages}
          fallback={thinkingLabel}
          intervalMs={5000}
        />
      </ShimmerText>
    );
  }

  return <ShimmerText>{thinkingLabel}</ShimmerText>;
}

function ThinkingLoader() {
  return (
    <span
      aria-hidden
      data-thinking-loader="spinner"
      className="inline-flex size-4 shrink-0 items-center justify-center"
    >
      <img
        src={thinkingBrandMotionImg}
        alt=""
        // The 48px asset has a 4px inset. A 17px canvas makes its visible
        // mark match the perceived size of the 16px line icons.
        className="size-[17px] max-w-none shrink-0"
      />
    </span>
  );
}

function InlineThinkingRow({
  isQueued,
  thinkingLabel,
  serverThinkingLabel,
}: {
  isQueued: boolean;
  thinkingLabel: string;
  serverThinkingLabel?: ServerThinkingLabel;
}) {
  return (
    <div
      className={cn(
        "flex items-center gap-0 h-5",
        CHAT_THREAD_RESPONSE_LINE_CLASS,
      )}
    >
      <span className={CHAT_THREAD_RESPONSE_LEADING_ICON_CLASS}>
        <ThinkingLoader />
      </span>
      <ThinkingLabel
        isQueued={isQueued}
        thinkingLabel={thinkingLabel}
        serverThinkingLabel={serverThinkingLabel}
      />
    </div>
  );
}

function RunStatusRowContent({
  thread,
  statusRow,
}: {
  thread: ChatPanelSignals;
  statusRow: RunStatusRow;
}) {
  return statusRow === "finished" ? (
    <FinishedStatusRow thread={thread} />
  ) : (
    <ThinkingIndicatorRow thread={thread} />
  );
}

function ThinkingIndicatorRow({ thread }: { thread: ChatPanelSignals }) {
  const thinkingLabel = useGet(thread.thinkingPhrase$);
  // Before the first result, or when the summary request fails, show the
  // default thinking label.
  const indicators =
    useLastResolved(thread.thinkingIndicators$) ?? DEFAULT_THINKING_INDICATORS;
  const isQueued = indicators.kind === "queued";
  const serverThinkingLabel =
    indicators.kind === "thinking" && indicators.messages.length > 0
      ? { id: indicators.runId ?? "", messages: indicators.messages }
      : undefined;
  return (
    <div
      {...(isQueued ? {} : { "data-thinking-indicator": true })}
      data-role="assistant-thinking"
      className="animate-thinking-in min-w-0"
    >
      <InlineThinkingRow
        isQueued={isQueued}
        thinkingLabel={thinkingLabel}
        serverThinkingLabel={serverThinkingLabel}
      />
    </div>
  );
}

function FinishedStatusRow({ thread }: { thread: ChatPanelSignals }) {
  const switches = useLastResolved(featureSwitches$);
  const source = useGet(thread.composer.recommendedFollowupSource$);
  const showPresentationActions =
    source?.hasPresentationActions &&
    switches?.[FeatureSwitchKey.PresentationDeliveryActions];
  return (
    // Completed content also mounts when reopening a historical thread. Keep it
    // opaque so the PWA page-transition snapshot and the live page agree.
    <div data-role="assistant-thinking" className="min-w-0">
      <FinishedRunRow
        thread={thread}
        source={
          switches?.[FeatureSwitchKey.FollowupPlaceholder] === false &&
          !showPresentationActions
            ? source
            : null
        }
      />
    </div>
  );
}

function FinishedRunRow({
  thread,
  source,
}: {
  thread: ChatPanelSignals;
  source: RecommendedFollowupSource | null;
}) {
  const { t } = useTranslation();
  const donePhrase =
    useLastResolved(thread.donePhrase$) ??
    t(($) => {
      return $.chat.run.done.default;
    });
  const runFinishedAt = useLastResolved(thread.latestRunFinishCreatedAt$);
  const label =
    source && runFinishedAt
      ? t(
          ($) => {
            return $.chat.run.keepGoingAt;
          },
          {
            timestamp: formatChatTimestamp(runFinishedAt),
          },
        )
      : source
        ? t(($) => {
            return $.chat.run.keepGoing;
          })
        : donePhrase;

  return (
    <div className={CHAT_THREAD_RESPONSE_COMPACT_STACK_CLASS}>
      <RunSectionDivider
        label={label}
        className={CHAT_THREAD_RESPONSE_FLUSH_CLASS}
      />
      {source ? (
        <RecommendedFollowupList thread={thread} source={source} />
      ) : null}
    </div>
  );
}

function ChatConnectorActionConnectModal() {
  const active = useGet(activeChatConnectorAction$);

  if (!active) {
    return null;
  }

  return <ActiveChatConnectorActionConnectModal />;
}

function ActiveChatConnectorActionConnectModal() {
  const active = useGet(activeChatConnectorAction$);
  const close = useSet(closeChatConnectorActionConnectDialog$);
  const customConnectors = useLastResolved(customConnectors$);
  const accountLabelOf = useConnectorAccountLabel();

  if (!active) {
    return null;
  }

  if (active.kind === "custom") {
    const connector = customConnectors?.find((candidate) => {
      return candidate.slug === active.connectorSlug;
    });
    const accountOptions = connector
      ? defaultCustomConnectorAccountOptions(connector)
      : null;
    return connector && accountOptions ? (
      <CustomConnectorConnectDialog
        connector={connector}
        accountOptions={accountOptions}
        origin={{ kind: "chat-action" }}
      />
    ) : null;
  }

  if (active.kind === "catalog-reconnect") {
    return (
      <ConnectModal
        item={active.catalogItem}
        accountLabel={accountLabelOf(active.account)}
        accountMode={{
          kind: "reconnect",
          connectionId: active.account.id,
          authMethod: active.account.authMethod,
        }}
        accountOptions={{
          account: { intent: "reconnect", connectionId: active.account.id },
        }}
        onClose={close}
        origin={{ kind: "chat-action" }}
      />
    );
  }

  const accountOptions = defaultBuiltinConnectorAccountOptions(
    active.catalogItem,
  );
  if (!accountOptions) {
    return null;
  }
  const reconnectAuthMethod =
    accountOptions.account.intent === "reconnect"
      ? active.catalogItem.connection?.authMethod
      : undefined;

  return (
    <ConnectModal
      item={active.catalogItem}
      accountOptions={accountOptions}
      reconnectAuthMethod={reconnectAuthMethod}
      onClose={close}
      origin={{ kind: "chat-action" }}
    />
  );
}

function isImageFilename(filename: string): boolean {
  return /\.(png|jpe?g|gif|webp|svg|bmp|avif|heic|heif|tiff?|psd)$/i.test(
    filename,
  );
}

const CREDITS_PER_DOLLAR = 1000;
const FREE_CREDIT_TOP_UP_OPTIONS = [5000, 10_000] as const;
const CREDIT_TOP_UP_OPTIONS = [100_000, 200_000, 300_000] as const;

function formatCreditsUsd(credits: number): string {
  const dollars = credits / CREDITS_PER_DOLLAR;
  return dollars.toLocaleString(i18n.resolvedLanguage, {
    style: "currency",
    currency: "USD",
    maximumFractionDigits: Number.isInteger(dollars) ? 0 : 2,
  });
}

function customCreditsFromForm(form: HTMLFormElement | null): number | null {
  const element = form?.elements.namedItem("customUsd");
  if (!(element instanceof HTMLInputElement)) {
    return null;
  }

  const usd = Number(element.value);
  const credits = usd * CREDITS_PER_DOLLAR;
  if (!Number.isInteger(credits) || credits < 1000 || credits > 10_000_000) {
    return null;
  }
  return credits;
}

/** Actions remain reachable in one row without growing the transcript frame. */
const CHAT_NOTICE_ACTION_SLOT_CLASS =
  "flex h-9 w-full shrink-0 items-center gap-2 overflow-x-auto overflow-y-hidden [scrollbar-width:none] [&::-webkit-scrollbar]:hidden @[640px]:w-auto @[640px]:max-w-[60%]";

const ERROR_CARD_ACTION_CLASS = "h-8 shrink-0 whitespace-nowrap text-center";

function creditsAvailableCopy(): {
  readonly headline: string;
  readonly helper: string;
} {
  return {
    headline: i18n.t(($) => {
      return $.chat.billing.creditsAvailable;
    }),
    helper: i18n.t(($) => {
      return $.chat.billing.creditsAdded;
    }),
  };
}

function insufficientCreditsCopy(params: {
  readonly canBuyCredits: boolean;
  readonly freePlan: boolean;
  readonly roleResolved: boolean;
  readonly canManageBilling: boolean;
}): { readonly headline: string; readonly helper: string } {
  const headline = params.canBuyCredits
    ? i18n.t(($) => {
        return $.chat.billing.outOfCredits;
      })
    : i18n.t(($) => {
        return $.chat.billing.upgradeToRun;
      });
  if (!params.roleResolved) {
    return {
      headline,
      helper: i18n.t(($) => {
        return $.chat.billing.checkingPermissions;
      }),
    };
  }
  if (!params.canManageBilling) {
    return {
      headline,
      helper: !params.canBuyCredits
        ? i18n.t(($) => {
            return $.chat.billing.askAdminUpgrade;
          })
        : i18n.t(($) => {
            return $.chat.billing.askAdminCredits;
          }),
    };
  }
  if (params.canBuyCredits && params.freePlan) {
    return {
      headline,
      helper: i18n.t(($) => {
        return $.chat.billing.addCreditsOrUpgrade;
      }),
    };
  }
  return {
    headline,
    helper: !params.canBuyCredits
      ? i18n.t(($) => {
          return $.chat.billing.upgradeToContinue;
        })
      : i18n.t(($) => {
          return $.chat.billing.addCreditsToContinue;
        }),
  };
}

function CreditCheckoutActions({
  freePlan,
  preparing,
  handleCreditClick,
}: {
  readonly freePlan: boolean;
  readonly preparing: boolean;
  readonly handleCreditClick: (
    selection: CreditCheckoutSelection,
    newTab: boolean,
  ) => void;
}) {
  const { t } = useTranslation();
  const topUpOptions = freePlan
    ? FREE_CREDIT_TOP_UP_OPTIONS
    : CREDIT_TOP_UP_OPTIONS;
  const submitCustomCredits = (
    form: HTMLFormElement | null,
    newTab: boolean,
  ) => {
    if (preparing) {
      return;
    }
    const credits = customCreditsFromForm(form);
    if (credits === null) {
      toast.error(
        t(($) => {
          return $.chat.billing.customAmountError;
        }),
      );
      return;
    }
    handleCreditClick({ credits, customAmount: true }, newTab);
  };

  return (
    <div className="flex h-9 shrink-0 items-center gap-2">
      <div className="flex h-9 shrink-0 items-center gap-2">
        {topUpOptions.map((credits) => {
          return (
            <Button
              key={credits}
              type="button"
              onClick={(event) => {
                handleCreditClick({ credits }, event.metaKey || event.ctrlKey);
              }}
              disabled={preparing}
              variant={freePlan ? "outline" : "default"}
              size="sm"
              className="disabled:opacity-60"
            >
              {formatCreditsUsd(credits)}
            </Button>
          );
        })}
        {!freePlan && (
          <details
            className="group flex"
            onToggle={(event) => {
              if (event.currentTarget.open) {
                event.currentTarget.querySelector("input")?.focus();
              }
            }}
          >
            <summary
              role="button"
              className={cn(
                buttonVariants({ size: "sm", variant: "outline" }),
                "list-none group-open:hidden [&::-webkit-details-marker]:hidden",
              )}
            >
              {t(($) => {
                return $.chat.billing.custom;
              })}
            </summary>
            <form
              className="flex items-center gap-2"
              onSubmit={(event) => {
                event.preventDefault();
                submitCustomCredits(event.currentTarget, false);
              }}
            >
              <div className="relative">
                <span className="pointer-events-none absolute inset-y-0 left-2 flex items-center text-sm text-muted-foreground">
                  $
                </span>
                <Input
                  type="text"
                  inputMode="numeric"
                  name="customUsd"
                  defaultValue="100"
                  onInput={(event) => {
                    event.currentTarget.value =
                      event.currentTarget.value.replace(/\D/g, "");
                  }}
                  aria-label={t(($) => {
                    return $.chat.billing.customDollarAmount;
                  })}
                  className="h-8 w-24 pr-2 pl-5"
                />
              </div>
              <Button
                type="button"
                onClick={(event) => {
                  submitCustomCredits(
                    event.currentTarget.form,
                    event.metaKey || event.ctrlKey,
                  );
                }}
                disabled={preparing}
                variant="default"
                size="sm"
                className="disabled:opacity-60"
              >
                {preparing
                  ? t(($) => {
                      return $.billing.common.preparing;
                    })
                  : t(($) => {
                      return $.chat.billing.buy;
                    })}
              </Button>
            </form>
          </details>
        )}
      </div>
    </div>
  );
}

function CreditRecoveryActions({
  freePlan,
  canTopUp,
  showProUpgrade,
}: {
  readonly freePlan: boolean;
  readonly canTopUp: boolean;
  readonly showProUpgrade: boolean;
}) {
  const { t } = useTranslation();
  const [creditCheckoutLoadable, creditCheckout] =
    useLoadableSet(startCreditCheckout$);
  const openBillingPlans = useSet(openSettingsBillingPlansDialog$);
  const pageSignal = useGet(pageSignal$);
  const creditPurchaseOrigin = useGet(creditPurchaseOrigin$);
  const creditCheckoutPreparing =
    creditCheckoutLoadable.state === "loading" ||
    creditPurchaseOrigin === "chat";

  const handleUpgradeClick = () => {
    detach(openBillingPlans(pageSignal), Reason.DomCallback);
  };

  const handleCreditClick = (
    selection: CreditCheckoutSelection,
    newTab: boolean,
  ) => {
    detach(
      creditCheckout(selection, newTab, "chat", pageSignal),
      Reason.DomCallback,
    );
  };

  return (
    <>
      {canTopUp && (
        <CreditCheckoutActions
          freePlan={freePlan}
          preparing={creditCheckoutPreparing}
          handleCreditClick={handleCreditClick}
        />
      )}
      {showProUpgrade && (
        <Button
          type="button"
          onClick={handleUpgradeClick}
          disabled={creditCheckoutPreparing}
          variant="default"
          size="sm"
          className={cn(ERROR_CARD_ACTION_CLASS, "disabled:opacity-60")}
        >
          {t(($) => {
            return $.chat.billing.upgradeToPro;
          })}
        </Button>
      )}
    </>
  );
}

function InsufficientCreditsCard({ error }: { readonly error: string }) {
  const billingLoadable = useLoadable(billingStatusAsync$);

  const billingResolved = billingLoadable.state === "hasData";
  const credits = billingResolved ? billingLoadable.data.credits : null;
  const freePlan =
    billingResolved && billingLoadable.data.tier === "limited-free-1";
  const requiresPro = freePlan && error.trim().toLowerCase() === "pro_required";
  const canBuyCredits = billingResolved
    ? orgPlanCapabilitiesFromBilling(billingLoadable.data).canBuyCredits
    : false;
  const isAdminLoadable = useLastLoadable(isOrgAdmin$);
  const roleResolved = isAdminLoadable.state === "hasData";
  const canManageBilling = roleResolved ? isAdminLoadable.data : false;
  const canTopUp = canBuyCredits && !requiresPro;
  const hasAvailableCredits = canTopUp && credits !== null && credits > 0;
  const showProUpgrade = freePlan || !canTopUp;
  // Credits on hand leave the reserved action slot empty, the way this notice
  // has always read once a purchase lands.
  const canShowBillingAction =
    billingResolved && canManageBilling && !hasAvailableCredits;

  // Credits arriving while the card is on screen replaces this copy and the
  // action inside the element below, rather than swapping the element itself:
  // `docs/chat.md#chat-cards` keeps the mounted card's box in layout through every
  // asynchronous state change.
  const { headline, helper, icon } = hasAvailableCredits
    ? { ...creditsAvailableCopy(), icon: null }
    : {
        ...insufficientCreditsCopy({
          canBuyCredits: canTopUp,
          freePlan,
          roleResolved: billingResolved && roleResolved,
          canManageBilling: billingResolved && canManageBilling,
        }),
        icon: (
          <Coins
            aria-hidden="true"
            size={16}
            className="mt-1 shrink-0 text-brand-text"
          />
        ),
      };

  return (
    <>
      <div className="flex h-full min-w-0 flex-col justify-between gap-3 p-3 @[640px]:flex-row @[640px]:items-center">
        <div className="flex min-w-0 items-start gap-2.5 @[640px]:flex-1">
          {icon}
          <div className="min-w-0">
            <p
              title={headline}
              className={cn(
                "h-6 truncate text-[0.9375rem] font-medium leading-6",
                hasAvailableCredits
                  ? "text-emerald-700 dark:text-emerald-300"
                  : "text-foreground",
              )}
            >
              {headline}
            </p>
            <p
              title={helper}
              className={cn(
                "mt-0.5 text-sm text-muted-foreground",
                freePlan
                  ? "line-clamp-2 h-9 leading-tight"
                  : "h-5 truncate leading-5",
              )}
            >
              {helper}
            </p>
          </div>
        </div>
        <div className={CHAT_NOTICE_ACTION_SLOT_CLASS}>
          {canShowBillingAction && (
            <CreditRecoveryActions
              freePlan={freePlan}
              canTopUp={canTopUp}
              showProUpgrade={showProUpgrade}
            />
          )}
        </div>
      </div>
    </>
  );
}

function isBillingRecoveryError(error: string): boolean {
  const normalized = error.trim().toLowerCase();
  return normalized === "insufficient_credits" || normalized === "pro_required";
}

function assistantRecoveryResetTexts(
  recovery: AssistantErrorRecovery,
): readonly string[] {
  const resetTexts = recovery.resetWindows.flatMap((window) => {
    if (!window.resetAt) {
      return [];
    }
    const formatted = formatSubscriptionUsageReset(window.resetAt);
    if (!formatted) {
      return [];
    }
    if (recovery.resetWindows.length === 1) {
      return [
        "fallbackText" in formatted
          ? formatted.fallbackText
          : formatted.absoluteResetText,
      ];
    }
    const time =
      "fallbackText" in formatted ? window.resetAt : formatted.absoluteText;
    return [
      i18n.t(
        ($) => {
          return window.limitWindow === "five-hour"
            ? $.chat.errors.recovery.fiveHourReset
            : $.chat.errors.recovery.weeklyReset;
        },
        { time },
      ),
    ];
  });
  if (resetTexts.length > 0) {
    return resetTexts;
  }
  if (!recovery.retryLabel) {
    return [];
  }
  return [
    i18n.t(
      ($) => {
        return $.chat.errors.recovery.resetsAt;
      },
      { time: recovery.retryLabel },
    ),
  ];
}

function AssistantRecoveryActionSpinner({ loading }: { loading: boolean }) {
  return loading ? <Loader2 size={16} className="animate-spin" /> : null;
}

function hasAssistantRecoveryModelPicker(
  recovery: AssistantErrorRecovery,
): boolean {
  return (
    recovery.kind === "subscription-error" ||
    recovery.kind === "usage-limit" ||
    recovery.kind === "model-capacity" ||
    recovery.kind === "model-unavailable" ||
    recovery.kind === "safety-policy-refusal" ||
    (recovery.kind === "provider-retryable" &&
      recovery.failureReason !== "guest_root_filesystem_full" &&
      recovery.failureReason !== "guest_home_filesystem_full" &&
      recovery.failureReason !== "guest_memory_oom_killed" &&
      recovery.failureReason !== "codex_access_program_unavailable")
  );
}

/**
 * The retry reads the thread's persisted model, so the card's actions wait for
 * the selection write this picker starts. `onSelect` is owned by the actions
 * row, which disables its buttons while the write is pending.
 */
function AssistantRecoveryModelPicker({
  recovery,
  thread,
  onSelect,
}: {
  readonly recovery: AssistantErrorRecovery;
  readonly thread: ChatPanelSignals;
  readonly onSelect: (selection: ModelProviderSelection) => void;
}) {
  const { t } = useTranslation();
  const modelSelection =
    useLastResolved(thread.composer.model.modelSelection$) ?? null;
  if (!hasAssistantRecoveryModelPicker(recovery)) {
    return null;
  }
  const handleModelSelection = (
    selection: ModelProviderSelection | null,
  ): void => {
    if (!selection) {
      return;
    }
    onSelect(selection);
  };
  return (
    <ModelProviderPicker
      value={modelSelection}
      onChange={handleModelSelection}
      placeholder={t(($) => {
        return $.chat.errors.recovery.selectModel;
      })}
      triggerClassName="h-8 w-auto min-w-24 max-w-36 bg-background text-sm"
    />
  );
}

function AssistantRecoveryDestinationAction({
  recovery,
}: {
  readonly recovery: AssistantErrorRecovery;
}) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const openSettings = useSet(openSettingsDialogAt$);
  if (recovery.kind === "provider-settings") {
    return (
      <Button
        type="button"
        size="sm"
        variant="neutral"
        className={ERROR_CARD_ACTION_CLASS}
        onClick={() => {
          detach(openSettings("model", pageSignal), Reason.DomCallback);
        }}
      >
        {t(($) => {
          return $.runErrors.actions.openModelSettings;
        })}
      </Button>
    );
  }
  if (recovery.kind === "new-chat-required") {
    return (
      <Link
        pathname="/"
        className={cn(
          buttonVariants({ size: "sm", variant: "neutral" }),
          ERROR_CARD_ACTION_CLASS,
        )}
      >
        {t(($) => {
          return $.chat.errors.recovery.newChat;
        })}
      </Link>
    );
  }
  if (recovery.kind === "terms-acceptance-required") {
    return (
      <a
        href="https://claude.ai"
        target="_blank"
        rel="noopener noreferrer"
        className={cn(
          buttonVariants({ size: "sm", variant: "neutral" }),
          ERROR_CARD_ACTION_CLASS,
        )}
      >
        {t(($) => {
          return $.chat.errors.recovery.openClaude;
        })}
      </a>
    );
  }
  return null;
}

function AssistantRecoveryActions({
  recovery,
  thread,
}: {
  recovery: AssistantErrorRecovery;
  thread: ChatPanelSignals;
}) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const [retryLoadable, retry] = useLoadableSet(thread.retryAssistantError$);
  const [resetLoadable, resetAndRetry] = useLoadableSet(
    thread.resetCodexSubscriptionAndRetry$,
  );
  const [selectModelLoadable, selectModel] = useLoadableSet(
    thread.composer.model.setModelSelection$,
  );
  const retrying = retryLoadable.state === "loading";
  const resetting = resetLoadable.state === "loading";
  const selectingModel = selectModelLoadable.state === "loading";
  const actionsDisabled = retrying || resetting || selectingModel;
  const resetAction = recovery.actions.resetAndTryAgain;
  const hasRetryAction = recovery.actions.tryAgain !== null;
  const continueAction =
    recovery.kind === "execution-timeout" ||
    recovery.kind === "autonomy-budget-exhausted" ||
    recovery.kind === "output-token-limit";

  return (
    <div className="flex h-9 shrink-0 items-center justify-end gap-2">
      <AssistantRecoveryModelPicker
        recovery={recovery}
        thread={thread}
        onSelect={(selection) => {
          detach(selectModel(selection, pageSignal), Reason.DomCallback);
        }}
      />
      {hasRetryAction && (
        <Button
          type="button"
          size="sm"
          variant="neutral"
          className={ERROR_CARD_ACTION_CLASS}
          disabled={actionsDisabled}
          onClick={() => {
            detach(retry(pageSignal), Reason.DomCallback);
          }}
        >
          <AssistantRecoveryActionSpinner loading={retrying} />
          {continueAction
            ? t(($) => {
                return $.chat.errors.recovery.continue;
              })
            : t(($) => {
                return $.chat.errors.recovery.tryAgain;
              })}
        </Button>
      )}
      {resetAction && (
        <Button
          type="button"
          size="sm"
          variant="outline"
          className={ERROR_CARD_ACTION_CLASS}
          disabled={actionsDisabled}
          onClick={() => {
            detach(resetAndRetry(pageSignal), Reason.DomCallback);
          }}
        >
          <AssistantRecoveryActionSpinner loading={resetting} />
          {t(
            ($) => {
              return $.chat.errors.recovery.resetUsageRemaining;
            },
            { value: formatLocalizedNumber(resetAction.resetsRemaining) },
          )}
        </Button>
      )}
      <AssistantRecoveryDestinationAction recovery={recovery} />
    </div>
  );
}

/**
 * The contents of one error card, chosen by the caller and handed to the single
 * `AssistantErrorCard` element it keeps mounted. `docs/chat.md#chat-cards` requires
 * the sized element itself to survive every asynchronous state change: the
 * failure-recovery classification lands after the transcript has already
 * scrolled, and replacing the card component at that moment removes its box
 * from layout for one pass, which makes WebKit clamp the transcript's scroll
 * offset by the card's own height. Equal heights do not prevent that; only the
 * retained element does.
 */
interface AssistantErrorCardContent {
  readonly icon: LucideIcon;
  readonly title: string;
  readonly description: ReactNode;
  readonly descriptionTitle?: string;
  readonly details?: ReactNode;
  readonly actions?: ReactNode;
  readonly reserveActions?: boolean;
  readonly testId?: string;
}

/** Classification changes only bounded copy and actions inside the fixed frame. */
function AssistantErrorCard({
  icon: Icon,
  title,
  description,
  descriptionTitle,
  details,
  actions,
  reserveActions = false,
  testId,
  pending = false,
}: AssistantErrorCardContent & { readonly pending?: boolean }) {
  const hasDescription = Boolean(description);
  const accessibleDescription =
    descriptionTitle ??
    (typeof description === "string" ? description : undefined);
  return (
    <div
      role="status"
      data-testid={pending ? "assistant-error-card-loading" : testId}
      className="flex h-full w-full min-w-0 flex-col justify-between gap-3 p-3 text-foreground @[640px]:flex-row @[640px]:items-center"
    >
      <div className="flex min-w-0 items-start gap-2.5 @[640px]:flex-1">
        {pending ? (
          <Loader2
            size={16}
            className="mt-1 shrink-0 animate-spin text-muted-foreground"
          />
        ) : (
          <Icon size={16} className="mt-1 shrink-0 text-brand-text" />
        )}
        <div className="min-w-0">
          <div
            title={pending ? undefined : title}
            className={cn(
              "h-6 truncate text-[0.9375rem] font-medium leading-6",
              pending && "invisible",
            )}
            aria-hidden={pending ? true : undefined}
          >
            {title}
          </div>
          {hasDescription && (
            <div
              data-testid="assistant-error-description"
              className={cn(
                "mt-0.5 h-5 truncate text-sm leading-5 text-muted-foreground",
                pending && "invisible",
              )}
              title={pending ? undefined : accessibleDescription}
              aria-description={pending ? undefined : accessibleDescription}
              aria-hidden={pending ? true : undefined}
            >
              {description}
            </div>
          )}
        </div>
      </div>
      {pending ? (
        reserveActions ? (
          <div className={CHAT_NOTICE_ACTION_SLOT_CLASS} />
        ) : null
      ) : actions !== undefined || details !== undefined ? (
        <div className={CHAT_NOTICE_ACTION_SLOT_CLASS}>
          {actions}
          {details !== undefined ? (
            <ChatCardDetails title={title}>{details}</ChatCardDetails>
          ) : null}
        </div>
      ) : null}
    </div>
  );
}

type StructuredFailureTitle = () => string;

function inputTooLargeTitle(): string {
  return i18n.t(($) => {
    return $.chat.errors.recovery.inputTooLargeTitle;
  });
}

function filesystemFullTitle(): string {
  return i18n.t(($) => {
    return $.chat.errors.recovery.filesystemFullTitle;
  });
}

function genericFailureTitle(): string {
  return i18n.t(($) => {
    return $.chat.errors.genericTitle;
  });
}

const STRUCTURED_FAILURE_TITLES = Object.freeze({
  unknown: genericFailureTitle,
  finalization_failed: genericFailureTitle,
  session_history_limit: () => {
    return i18n.t(($) => {
      return $.chat.errors.recovery.sessionHistoryTitle;
    });
  },
  guest_root_filesystem_full: filesystemFullTitle,
  guest_home_filesystem_full: filesystemFullTitle,
  guest_memory_oom_killed: () => {
    return i18n.t(($) => {
      return $.chat.errors.genericTitle;
    });
  },
  execution_timeout: () => {
    return i18n.t(($) => {
      return $.chat.errors.recovery.timeoutTitle;
    });
  },
  insufficient_credits: () => {
    return i18n.t(($) => {
      return $.chat.billing.outOfCredits;
    });
  },
  provider_insufficient_credits: () => {
    return i18n.t(($) => {
      return $.chat.errors.recovery.providerBalanceTitle;
    });
  },
  invalid_api_key: () => {
    return i18n.t(($) => {
      return $.chat.errors.recovery.invalidApiKeyTitle;
    });
  },
  invalid_credentials: () => {
    return i18n.t(($) => {
      return $.chat.errors.recovery.invalidCredentialsTitle;
    });
  },
  terms_acceptance_required: () => {
    return i18n.t(($) => {
      return $.chat.errors.recovery.termsTitle;
    });
  },
  account_verification_required: () => {
    return i18n.t(($) => {
      return $.chat.errors.recovery.accountVerificationTitle;
    });
  },
  context_window_exceeded: () => {
    return i18n.t(($) => {
      return $.chat.errors.recovery.contextWindowTitle;
    });
  },
  input_too_large: inputTooLargeTitle,
  provider_image_too_large: inputTooLargeTitle,
  output_token_limit: () => {
    return i18n.t(($) => {
      return $.chat.errors.recovery.outputLimitTitle;
    });
  },
  provider_rate_limited: () => {
    return i18n.t(($) => {
      return $.chat.errors.recovery.providerRateLimitedTitle;
    });
  },
  provider_overloaded: () => {
    return i18n.t(($) => {
      return $.chat.errors.recovery.capacityTitle;
    });
  },
  provider_stream_timeout: () => {
    return i18n.t(($) => {
      return $.chat.errors.recovery.providerStreamTimeoutTitle;
    });
  },
  provider_request_timeout: () => {
    return i18n.t(($) => {
      return $.chat.errors.recovery.providerStreamTimeoutTitle;
    });
  },
  provider_queue_timeout: () => {
    return i18n.t(($) => {
      return $.chat.errors.recovery.providerQueueTimeoutTitle;
    });
  },
  codex_access_program_unavailable: () => {
    return i18n.t(($) => {
      return $.chat.errors.recovery.accessProgramTitle;
    });
  },
  provider_server_error: () => {
    return i18n.t(($) => {
      return $.chat.errors.recovery.providerServerErrorTitle;
    });
  },
  provider_bad_request: () => {
    return i18n.t(($) => {
      return $.chat.errors.recovery.providerBadRequestTitle;
    });
  },
  firewall_auth_failed: () => {
    return i18n.t(($) => {
      return $.chat.errors.genericTitle;
    });
  },
  response_connection_lost: () => {
    return i18n.t(($) => {
      return $.chat.errors.recovery.connectionLostTitle;
    });
  },
  safety_policy_refusal: () => {
    return i18n.t(($) => {
      return $.chat.errors.recovery.safetyTitle;
    });
  },
  reconnect_required: () => {
    return i18n.t(($) => {
      return $.chat.errors.recovery.reconnectTitle;
    });
  },
  unsupported_model: () => {
    return i18n.t(($) => {
      return $.chat.errors.recovery.unavailableTitle;
    });
  },
  provider_model_restricted: () => {
    return i18n.t(($) => {
      return $.chat.errors.recovery.unavailableTitle;
    });
  },
  usage_limit: () => {
    return i18n.t(($) => {
      return $.chat.errors.recovery.usageFallbackTitle;
    });
  },
} satisfies Record<KnownRunFailureReason, StructuredFailureTitle>);

function structuredFailureTitle(reason: KnownRunFailureReason): string {
  return STRUCTURED_FAILURE_TITLES[reason]();
}

type StructuredFailureDescription = (t: TFunction<"common">) => string;

const FAILURE_DESCRIPTIONS = Object.freeze({
  transient: (t: TFunction<"common">) => {
    return t(($) => {
      return $.runErrors.transient;
    });
  },
  newChat: (t: TFunction<"common">) => {
    return t(($) => {
      return $.chat.errors.recovery.newChatDescription;
    });
  },
  filesystemFull: (t: TFunction<"common">) => {
    return t(($) => {
      return $.chat.errors.recovery.filesystemFullDescription;
    });
  },
  timeout: (t: TFunction<"common">) => {
    return t(($) => {
      return $.chat.errors.recovery.timeoutDescription;
    });
  },
  providerBalance: (t: TFunction<"common">) => {
    return t(($) => {
      return $.chat.errors.recovery.providerBalanceDescription;
    });
  },
  providerConnection: (t: TFunction<"common">) => {
    return t(($) => {
      return $.chat.errors.recovery.providerConnectionDescription;
    });
  },
  terms: (t: TFunction<"common">) => {
    return t(($) => {
      return $.chat.errors.recovery.termsDescription;
    });
  },
  inputTooLarge: (t: TFunction<"common">) => {
    return t(($) => {
      return $.chat.errors.recovery.inputTooLargeDescription;
    });
  },
  outputLimit: (t: TFunction<"common">) => {
    return t(($) => {
      return $.chat.errors.recovery.outputLimitDescription;
    });
  },
  capacity: (t: TFunction<"common">) => {
    return t(($) => {
      return $.chat.errors.recovery.capacityDescription;
    });
  },
  accessProgram: (t: TFunction<"common">) => {
    return t(($) => {
      return $.chat.errors.recovery.accessProgramDescription;
    });
  },
  safety: (t: TFunction<"common">) => {
    return t(($) => {
      return $.chat.errors.recovery.safetyDescription;
    });
  },
  unavailable: (t: TFunction<"common">) => {
    return t(($) => {
      return $.chat.errors.recovery.unavailableDescription;
    });
  },
  usage: (t: TFunction<"common">) => {
    return t(($) => {
      return $.chat.errors.recovery.usageDescription;
    });
  },
});

const STRUCTURED_FAILURE_DESCRIPTIONS = Object.freeze({
  unknown: FAILURE_DESCRIPTIONS.transient,
  finalization_failed: FAILURE_DESCRIPTIONS.transient,
  session_history_limit: FAILURE_DESCRIPTIONS.newChat,
  guest_root_filesystem_full: FAILURE_DESCRIPTIONS.filesystemFull,
  guest_home_filesystem_full: FAILURE_DESCRIPTIONS.filesystemFull,
  guest_memory_oom_killed: (t: TFunction<"common">) => {
    return t(($) => {
      return $.runErrors.transient;
    });
  },
  execution_timeout: FAILURE_DESCRIPTIONS.timeout,
  insufficient_credits: () => {
    return "";
  },
  provider_insufficient_credits: FAILURE_DESCRIPTIONS.providerBalance,
  invalid_api_key: FAILURE_DESCRIPTIONS.providerConnection,
  invalid_credentials: FAILURE_DESCRIPTIONS.providerConnection,
  terms_acceptance_required: FAILURE_DESCRIPTIONS.terms,
  account_verification_required: (t: TFunction<"common">) => {
    return t(($) => {
      return $.chat.errors.recovery.accountVerificationDescription;
    });
  },
  context_window_exceeded: FAILURE_DESCRIPTIONS.newChat,
  input_too_large: FAILURE_DESCRIPTIONS.inputTooLarge,
  provider_image_too_large: FAILURE_DESCRIPTIONS.inputTooLarge,
  output_token_limit: FAILURE_DESCRIPTIONS.outputLimit,
  provider_rate_limited: FAILURE_DESCRIPTIONS.capacity,
  provider_overloaded: FAILURE_DESCRIPTIONS.capacity,
  provider_stream_timeout: FAILURE_DESCRIPTIONS.capacity,
  provider_request_timeout: FAILURE_DESCRIPTIONS.capacity,
  provider_queue_timeout: FAILURE_DESCRIPTIONS.capacity,
  codex_access_program_unavailable: FAILURE_DESCRIPTIONS.accessProgram,
  provider_server_error: FAILURE_DESCRIPTIONS.capacity,
  provider_bad_request: (t: TFunction<"common">) => {
    return t(($) => {
      return $.chat.errors.recovery.providerBadRequestDescription;
    });
  },
  firewall_auth_failed: (t: TFunction<"common">) => {
    return t(($) => {
      return $.runErrors.transient;
    });
  },
  response_connection_lost: FAILURE_DESCRIPTIONS.capacity,
  safety_policy_refusal: FAILURE_DESCRIPTIONS.safety,
  reconnect_required: FAILURE_DESCRIPTIONS.providerConnection,
  unsupported_model: FAILURE_DESCRIPTIONS.unavailable,
  provider_model_restricted: (t: TFunction<"common">) => {
    return t(($) => {
      return $.runErrors.modelUnavailable;
    });
  },
  usage_limit: FAILURE_DESCRIPTIONS.usage,
} satisfies Record<KnownRunFailureReason, StructuredFailureDescription>);

function structuredFailureDescription(
  reason: KnownRunFailureReason,
  t: TFunction<"common">,
): string {
  return STRUCTURED_FAILURE_DESCRIPTIONS[reason](t);
}

const GENERIC_FAILURE_REASONS: ReadonlySet<KnownRunFailureReason> = new Set([
  "unknown",
  "finalization_failed",
  "firewall_auth_failed",
]);

function structuredFailureIcon(reason: KnownRunFailureReason): LucideIcon {
  if (
    reason === "execution_timeout" ||
    reason === "output_token_limit" ||
    reason === "provider_rate_limited" ||
    reason === "provider_stream_timeout" ||
    reason === "provider_request_timeout" ||
    reason === "provider_queue_timeout" ||
    reason === "usage_limit"
  ) {
    return Clock;
  }
  if (reason === "safety_policy_refusal") {
    return Hand;
  }
  if (
    GENERIC_FAILURE_REASONS.has(reason) ||
    reason === "invalid_api_key" ||
    reason === "invalid_credentials" ||
    reason === "reconnect_required" ||
    reason === "terms_acceptance_required" ||
    reason === "account_verification_required" ||
    reason === "context_window_exceeded" ||
    reason === "input_too_large" ||
    reason === "provider_image_too_large" ||
    reason === "session_history_limit"
  ) {
    return AlertCircle;
  }
  return Coffee;
}

function structuredFailureHasActions(reason: KnownRunFailureReason): boolean {
  return (
    !GENERIC_FAILURE_REASONS.has(reason) &&
    reason !== "insufficient_credits" &&
    reason !== "account_verification_required" &&
    reason !== "input_too_large" &&
    reason !== "provider_image_too_large"
  );
}

function assistantRecoveryTitle(
  recovery: AssistantErrorRecovery,
  t: TFunction<"common">,
): string {
  if (recovery.kind === "subscription-error") {
    return t(($) => {
      return $.chat.errors.genericTitle;
    });
  }
  if (recovery.kind === "autonomy-budget-exhausted") {
    return t(($) => {
      return $.chat.errors.recovery.autonomyLimitTitle;
    });
  }
  if (
    recovery.kind === "usage-limit" &&
    recovery.failureReason === null &&
    recovery.framework !== null
  ) {
    const framework =
      recovery.framework === "codex"
        ? t(($) => {
            return $.chat.errors.recovery.codex;
          })
        : t(($) => {
            return $.chat.errors.recovery.claudeCode;
          });
    return t(
      ($) => {
        return $.chat.errors.recovery.usageTitle;
      },
      { framework },
    );
  }
  if (recovery.failureReason) {
    return structuredFailureTitle(recovery.failureReason);
  }
  if (recovery.kind === "execution-timeout") {
    return t(($) => {
      return $.chat.errors.recovery.timeoutTitle;
    });
  }
  if (recovery.kind === "model-unavailable") {
    return t(($) => {
      return $.chat.errors.recovery.unavailableTitle;
    });
  }
  if (recovery.kind === "model-capacity") {
    return t(($) => {
      return $.chat.errors.recovery.capacityTitle;
    });
  }
  return t(($) => {
    return $.chat.errors.recovery.usageFallbackTitle;
  });
}

function assistantRecoverySourceDescription(
  recovery: AssistantErrorRecovery,
  t: TFunction<"common">,
): string | null {
  if (recovery.personalSubscription === null) {
    return null;
  }
  if (recovery.personalSubscription === "disconnected") {
    return t(($) => {
      return $.chat.errors.recovery.personalAccountDisconnected;
    });
  }
  return recovery.accountLabel
    ? t(
        ($) => {
          return $.chat.errors.recovery.personalAccount;
        },
        { account: recovery.accountLabel },
      )
    : null;
}

interface AssistantRecoveryDescription {
  readonly content: ReactNode;
  readonly title: string;
}

function textAssistantRecoveryDescription(
  text: string,
): AssistantRecoveryDescription {
  return { content: text, title: text };
}

function assistantRecoveryDescription(
  recovery: AssistantErrorRecovery,
  t: TFunction<"common">,
): AssistantRecoveryDescription {
  if (recovery.kind === "usage-limit") {
    const sourceDescription = assistantRecoverySourceDescription(recovery, t);
    const resetTexts = assistantRecoveryResetTexts(recovery);
    const details = [sourceDescription, ...resetTexts].filter(
      (part): part is string => {
        return Boolean(part);
      },
    );
    if (details.length === 0) {
      return textAssistantRecoveryDescription(
        t(($) => {
          return $.chat.errors.recovery.usageDescription;
        }),
      );
    }
    return {
      title: details.join(" · "),
      content: (
        <>
          {details.map((detail, index) => {
            return (
              <span key={detail}>
                {index > 0 ? " · " : ""}
                <span>{detail}</span>
              </span>
            );
          })}
        </>
      ),
    };
  }
  if (recovery.kind === "subscription-error") {
    return textAssistantRecoveryDescription(
      localizedRunError(recovery.providerMessage),
    );
  }
  if (recovery.failureReason) {
    return textAssistantRecoveryDescription(
      structuredFailureDescription(recovery.failureReason, t),
    );
  }
  if (recovery.kind === "execution-timeout") {
    return textAssistantRecoveryDescription(
      t(($) => {
        return $.chat.errors.recovery.timeoutDescription;
      }),
    );
  }
  if (recovery.kind === "autonomy-budget-exhausted") {
    return textAssistantRecoveryDescription(
      t(($) => {
        return $.chat.errors.recovery.autonomyLimitDescription;
      }),
    );
  }
  if (recovery.kind === "model-unavailable") {
    return textAssistantRecoveryDescription(
      t(($) => {
        return $.chat.errors.recovery.unavailableDescription;
      }),
    );
  }
  if (recovery.kind === "model-capacity") {
    return textAssistantRecoveryDescription(
      t(($) => {
        return $.chat.errors.recovery.capacityDescription;
      }),
    );
  }
  return textAssistantRecoveryDescription("");
}

function assistantRecoveryIcon(recovery: AssistantErrorRecovery): LucideIcon {
  if (recovery.kind === "autonomy-budget-exhausted") {
    return Hand;
  }
  if (recovery.failureReason) {
    return structuredFailureIcon(recovery.failureReason);
  }
  return recovery.kind === "usage-limit" ||
    recovery.kind === "execution-timeout"
    ? Clock
    : Coffee;
}

function assistantErrorRecoveryContent(
  recovery: AssistantErrorRecovery,
  thread: ChatPanelSignals,
  t: TFunction<"common">,
): AssistantErrorCardContent {
  const hasActions =
    recovery.kind !== "input-too-large" &&
    (recovery.failureReason === null ||
      structuredFailureHasActions(recovery.failureReason));
  const description = assistantRecoveryDescription(recovery, t);
  return {
    icon: assistantRecoveryIcon(recovery),
    title: assistantRecoveryTitle(recovery, t),
    description: description.content,
    descriptionTitle: description.title,
    ...(recovery.kind === "usage-limit"
      ? { details: <p>{description.title}</p> }
      : {}),
    ...(hasActions
      ? {
          actions: (
            <AssistantRecoveryActions recovery={recovery} thread={thread} />
          ),
        }
      : {}),
    reserveActions: hasActions,
    testId: "assistant-error-recovery",
  };
}

/** Owns the settings command so the card's contents stay hook-free. */
function ModelSettingsButton() {
  const { t } = useTranslation();
  const openSettings = useSet(openSettingsDialogAt$);
  const pageSignal = useGet(pageSignal$);

  return (
    <Button
      type="button"
      size="sm"
      variant="neutral"
      className={ERROR_CARD_ACTION_CLASS}
      onClick={() => {
        detach(openSettings("model", pageSignal), Reason.DomCallback);
      }}
    >
      {t(($) => {
        return $.chat.errors.noModelProviderAction;
      })}
    </Button>
  );
}

function noModelProviderErrorContent(
  t: TFunction<"common">,
): AssistantErrorCardContent {
  return {
    icon: AlertCircle,
    title: t(($) => {
      return $.chat.errors.genericTitle;
    }),
    description: t(($) => {
      return $.chat.errors.noModelProviderPrefix;
    }),
    actions: <ModelSettingsButton />,
    reserveActions: true,
  };
}

/**
 * Returns null for the billing errors that own a different card. That choice
 * reads the failure text the card mounts with, so it cannot change while the
 * card is on screen: the recovery classification never claims
 * `insufficient_credits` or `pro_required`.
 */
function isLegacyUsageLimitError(
  error: string,
  failureReason: string | undefined,
): boolean {
  if (failureReason !== undefined) {
    return failureReason === "usage_limit";
  }
  return (
    /you(?:'|’)ve hit your (?:usage|session|weekly|5[- ]hour|opus(?:\s+[\w.-]+)?|sonnet(?:\s+[\w.-]+)?|haiku(?:\s+[\w.-]+)?) limit\b/iu.test(
      error,
    ) || /\bclaude(?: code)? (?:rate|usage) limit reached\b/iu.test(error)
  );
}

function assistantErrorFallbackContent(
  error: string,
  failureReason: string | undefined,
  t: TFunction<"common">,
): AssistantErrorCardContent | null {
  const knownReason = knownRunFailureReasonSchema.safeParse(failureReason);
  if (
    (failureReason === undefined && isBillingRecoveryError(error)) ||
    (knownReason.success && knownReason.data === "insufficient_credits")
  ) {
    return null;
  }

  if (knownReason.success) {
    return {
      icon: structuredFailureIcon(knownReason.data),
      title: structuredFailureTitle(knownReason.data),
      description: structuredFailureDescription(knownReason.data, t),
      reserveActions: structuredFailureHasActions(knownReason.data),
    };
  }

  if (error.trim().toLowerCase() === "run cancelled") {
    return {
      icon: Hand,
      title: t(($) => {
        return $.chat.errors.runCancelled;
      }),
      description: "",
    };
  }

  const noProviderGuidance = RUN_ERROR_GUIDANCE.NO_MODEL_PROVIDER;
  const isNoModelProvider =
    noProviderGuidance !== undefined &&
    error.toLowerCase().includes(noProviderGuidance.title.toLowerCase());

  if (isNoModelProvider) {
    return noModelProviderErrorContent(t);
  }

  const incompatibleGuidance = RUN_ERROR_GUIDANCE.PROVIDER_INCOMPATIBLE;
  const isProviderIncompatible =
    (incompatibleGuidance !== undefined &&
      error.toLowerCase().includes(incompatibleGuidance.title.toLowerCase())) ||
    error.includes("Cannot continue session") ||
    error.includes("Invalid signature in thinking block");

  if (isProviderIncompatible) {
    return {
      icon: AlertCircle,
      title: t(($) => {
        return $.chat.errors.genericTitle;
      }),
      description: t(($) => {
        return $.chat.errors.providerIncompatiblePrefix;
      }),
      actions: (
        <Link
          pathname="/"
          className={cn(
            buttonVariants({ size: "sm", variant: "neutral" }),
            ERROR_CARD_ACTION_CLASS,
          )}
        >
          {t(($) => {
            return $.chat.errors.providerIncompatibleAction;
          })}
        </Link>
      ),
      reserveActions: true,
    };
  }

  const description = localizedRunError(error);
  const showDetails = /[\r\n]/u.test(description) || description.length > 240;
  const legacyUsageLimit = isLegacyUsageLimitError(error, failureReason);
  return {
    icon: AlertCircle,
    title: t(($) => {
      return $.chat.errors.genericTitle;
    }),
    // Keep multiline and unusually long diagnostics in the read-only dialog;
    // the notice row should remain a compact recovery surface.
    description: showDetails ? "" : description,
    ...(showDetails
      ? {
          details: (
            <Markdown className="!text-muted-foreground" source={description} />
          ),
        }
      : {}),
    reserveActions: showDetails || legacyUsageLimit,
  };
}

function AssistantErrorContent({
  error,
  eventId,
  failureReason,
  thread,
}: {
  error: string;
  eventId: string;
  failureReason: string | undefined;
  thread: ChatPanelSignals;
}) {
  // A paused run has no asynchronous description or actions to reserve space for.
  const paused =
    failureReason === undefined &&
    error.trim().toLowerCase() === "run cancelled";
  return (
    <ChatNoticeCard
      data-testid="assistant-error-card-shell"
      className={paused ? "h-auto @[640px]:h-auto" : undefined}
    >
      <AssistantErrorState
        error={error}
        eventId={eventId}
        failureReason={failureReason}
        thread={thread}
      />
    </ChatNoticeCard>
  );
}

function AssistantErrorState({
  error,
  eventId,
  failureReason,
  thread,
}: {
  error: string;
  eventId: string;
  failureReason: string | undefined;
  thread: ChatPanelSignals;
}) {
  const { t } = useTranslation();
  // `useLastLoadable` reports `loading` only for the first classification and
  // keeps the settled value across later recomputations, so the spinner marks
  // the one read the reader has to wait through instead of flashing on every
  // appended event.
  const loadable = useLastLoadable(thread.assistantErrorRecovery$);
  const pendingEventId = useLastResolved(thread.assistantErrorRecoveryEventId$);
  const fallback = assistantErrorFallbackContent(error, failureReason, t);
  if (fallback === null) {
    return <InsufficientCreditsCard error={error} />;
  }
  const resolved = loadable.state === "hasData" ? loadable.data : null;
  const recovery = resolved?.sourceEventId === eventId ? resolved : null;
  // The classification resolves after the first paint and selects contents,
  // not a component: choosing between two card components here would remove
  // the mounted card and move the transcript by its height.
  const content = recovery
    ? assistantErrorRecoveryContent(recovery, thread, t)
    : fallback;
  return (
    <AssistantErrorCard
      {...content}
      pending={loadable.state === "loading" && pendingEventId === eventId}
    />
  );
}

function AssistantNameLine() {
  const name = useGet(assistantName$);
  return <span className={CHAT_THREAD_ASSISTANT_NAME_LINE_CLASS}>{name}</span>;
}

// ---------------------------------------------------------------------------
// Paged event rendering — renders from prepared row signals (flat data,
// no signal-based run loops).
// ---------------------------------------------------------------------------

function PagedGroupRow({
  group,
  thread,
  modelChanges,
  animateAvatar,
  stackFirstOnPrevious = false,
  dateDividers,
  runWorkSection,
  statusRow,
  statusTailEvents,
}: {
  group: ChatEventGroup;
  thread: ChatPanelSignals;
  modelChanges: ReadonlyMap<string, RunModelChange>;
  animateAvatar: boolean;
  stackFirstOnPrevious?: boolean;
  dateDividers: ReadonlyMap<string, ChatDateDivider>;
  runWorkSection?: RunWorkSectionControl;
  statusRow?: RunStatusRow;
  statusTailEvents?: readonly EnrichedChatEvent[];
}) {
  if (group.role === "user") {
    return (
      <PagedUserGroup
        group={group}
        thread={thread}
        modelChanges={modelChanges}
        stackFirstOnPrevious={stackFirstOnPrevious}
        dateDividers={dateDividers}
      />
    );
  }
  return (
    <PagedAssistantGroup
      animateAvatar={animateAvatar}
      group={group}
      thread={thread}
      modelChanges={modelChanges}
      runWorkSection={runWorkSection}
      statusRow={statusRow}
      statusTailEvents={statusTailEvents}
    />
  );
}

function shareGroupDates(
  group: ChatEventGroup,
  dateDividers: ReadonlyMap<string, ChatDateDivider>,
  sharing: boolean,
) {
  const firstEventId = group.events[0]?.id;
  const leadingDate =
    sharing && group.role === "user" && firstEventId
      ? dateDividers.get(firstEventId)
      : undefined;
  const contentDates = leadingDate
    ? new Map(
        [...dateDividers].filter(([id]) => {
          return id !== firstEventId;
        }),
      )
    : dateDividers;
  return { leadingDate, contentDates };
}

function RefreshedSelectablePagedGroupRow({
  group,
  thread,
  modelChanges,
  animateAvatar,
  stackFirstOnPrevious,
  dateDividers,
  runWorkSection,
  statusRow,
  statusTailEvents,
}: Parameters<typeof PagedGroupRow>[0]) {
  const { t } = useTranslation();
  const phase = useGet(thread.sharing.phase$);
  const selectedEventIds = useGet(thread.sharing.selectedEventIds$);
  const toggle = useSet(thread.sharing.toggle$);
  const nameLine =
    useLastResolved(featureSwitches$)?.[FeatureSwitchKey.ChatReplyNameLine] ===
    true;
  const sharing = phase !== "idle";
  const displayGroup = sharing ? chatGroupForSharing(group) : group;
  const events = displayGroup.events.flatMap((event) => {
    const shareable = shareableEventFromChatEvent(event);
    return shareable ? [shareable] : [];
  });
  const { leadingDate, contentDates } = shareGroupDates(
    displayGroup,
    dateDividers,
    sharing && events.length > 0,
  );
  const content = (
    <PagedGroupRow
      animateAvatar={animateAvatar}
      group={displayGroup}
      thread={thread}
      modelChanges={modelChanges}
      stackFirstOnPrevious={sharing ? false : stackFirstOnPrevious}
      dateDividers={contentDates}
      runWorkSection={sharing ? undefined : runWorkSection}
      statusRow={sharing ? undefined : statusRow}
      statusTailEvents={sharing ? undefined : statusTailEvents}
    />
  );
  if (phase === "idle" || events.length === 0) {
    return content;
  }
  const selectedCount = events.filter((event) => {
    return selectedEventIds.has(event.id);
  }).length;
  const hasSelection = selectedCount > 0;
  const allSelected = selectedCount === events.length;
  const indeterminate = hasSelection && !allSelected;

  const toggleGroup = () => {
    if (phase !== "selecting") {
      return;
    }
    const result = toggle(group.beginEventId, events);
    if (result === "too-large") {
      toast.error(
        t(($) => {
          return $.chat.sharing.tooLarge;
        }),
      );
    }
  };

  const aliasEventIds =
    group.role === "assistant"
      ? [
          ...group.events,
          ...(runWorkSection
            ? runWorkSection.hiddenGroups.flatMap((hiddenGroup) => {
                return hiddenGroup.events;
              })
            : []),
        ]
          .map((event) => {
            return event.id;
          })
          .join(" ")
      : undefined;
  const selection = {
    allSelected,
    indeterminate,
    selecting: phase === "selecting",
    onToggle: toggleGroup,
  };
  // Preserve the message list's rhythm inside this group, including the gaps
  // that back-to-back user bubbles stack into.
  const messages = (
    <div
      className={cn("flex min-w-0 flex-col", CHAT_THREAD_MESSAGE_ROW_GAP_CLASS)}
    >
      {content}
    </div>
  );

  return (
    <>
      {leadingDate ? <ChatThreadDateDivider divider={leadingDate} /> : null}
      <div
        data-chat-share-selectable-group
        data-chat-scroll-anchor-alias-event-ids={aliasEventIds}
        data-selected={hasSelection || undefined}
        className={shareGroupClassName({
          nameLine,
          role: group.role,
          phase,
          hasSelection,
        })}
        onClick={(event) => {
          if (phase === "selecting" && isShareGroupSelectionClick(event)) {
            toggleGroup();
          }
        }}
      >
        <ShareGroupSelectionColumn role={group.role} {...selection} />
        <div className={cn("min-w-0", !nameLine && "@[900px]:pl-[46px]")}>
          {messages}
        </div>
      </div>
    </>
  );
}

/** Extend the checkbox's hit area while embedded controls, text selection,
 * and checkbox keyboard activation retain their own behavior. */
function isShareGroupSelectionClick(event: ReactMouseEvent<HTMLDivElement>) {
  if (
    event.defaultPrevented ||
    !(event.target instanceof Element) ||
    !event.currentTarget.contains(event.target)
  ) {
    return false;
  }
  const control = event.target.closest(
    "a, button, input, select, textarea, label, summary, audio, video, [role=button], [role=link], [tabindex], [contenteditable], [data-chat-share-selection]",
  );
  if (control && event.currentTarget.contains(control)) {
    return false;
  }
  const selection = event.currentTarget.ownerDocument.getSelection();
  return !(
    selection &&
    !selection.isCollapsed &&
    selection.rangeCount > 0 &&
    selection.getRangeAt(0).intersectsNode(event.currentTarget)
  );
}

function shareGroupClassName({
  nameLine,
  role,
  phase,
  hasSelection,
}: {
  readonly nameLine: boolean;
  readonly role: ChatEventGroup["role"];
  readonly phase: SharedThreadSelectionPhase;
  readonly hasSelection: boolean;
}): string {
  return cn(
    "group/share-group relative -mx-2 -my-1 grid grid-cols-[1.75rem_minmax(0,1fr)] gap-2 rounded-xl px-2 py-1.5 transition-colors",
    // Keep the checkbox outside the reading column only once the pane
    // has enough gutter for it and, in the avatar layout, the avatar.
    nameLine
      ? "@[960px]:-mr-3 @[960px]:-ml-[54px] @[960px]:grid-cols-[2.25rem_minmax(0,1fr)] @[960px]:gap-2.5 @[960px]:pr-3"
      : "@[1060px]:-mr-3 @[1060px]:-ml-[100px] @[1060px]:grid-cols-[2.25rem_minmax(0,1fr)] @[1060px]:gap-2.5 @[1060px]:pr-3",
    // Sharing offers no per-message action, so a user message drops the
    // action row under its bubble. Every group then sits the same 16px
    // from the next, and the tint hugs the bubble.
    role === "user" && "[&_[data-chat-user-message-actions]]:hidden",
    // Keep the warm surface tint when adding hover feedback to a selection.
    "data-selected:bg-secondary-hover",
    phase === "selecting" && "cursor-default",
    phase === "selecting" &&
      (hasSelection
        ? "data-selected:hover:bg-state-hover-overlay"
        : "hover:bg-secondary"),
  );
}

function SelectablePagedGroupRow(props: Parameters<typeof PagedGroupRow>[0]) {
  return useChatShareRefresh() ? (
    <RefreshedSelectablePagedGroupRow {...props} />
  ) : (
    <LegacySelectablePagedGroupRow {...props} />
  );
}

function LegacySelectablePagedGroupRow({
  group,
  thread,
  modelChanges,
  animateAvatar,
  stackFirstOnPrevious,
  dateDividers,
  runWorkSection,
  statusRow,
  statusTailEvents,
}: Parameters<typeof PagedGroupRow>[0]) {
  const { t } = useTranslation();
  const phase = useGet(thread.sharing.phase$);
  const selectedEventIds = useGet(thread.sharing.selectedEventIds$);
  const toggle = useSet(thread.sharing.toggle$);
  const nameLine =
    useLastResolved(featureSwitches$)?.[FeatureSwitchKey.ChatReplyNameLine] ===
    true;
  const sharing = phase !== "idle";
  const displayGroup = sharing ? chatGroupForSharing(group) : group;
  const content = (
    <PagedGroupRow
      animateAvatar={animateAvatar}
      group={displayGroup}
      thread={thread}
      modelChanges={modelChanges}
      stackFirstOnPrevious={sharing ? false : stackFirstOnPrevious}
      dateDividers={dateDividers}
      runWorkSection={sharing ? undefined : runWorkSection}
      statusRow={sharing ? undefined : statusRow}
      statusTailEvents={sharing ? undefined : statusTailEvents}
    />
  );
  const events = displayGroup.events.flatMap((event) => {
    const shareable = shareableEventFromChatEvent(event);
    return shareable ? [shareable] : [];
  });
  if (phase === "idle" || events.length === 0) {
    return content;
  }
  const selectedCount = events.filter((event) => {
    return selectedEventIds.has(event.id);
  }).length;
  const allSelected = selectedCount === events.length;
  const indeterminate = selectedCount > 0 && !allSelected;

  const toggleGroup = () => {
    if (phase !== "selecting") {
      return;
    }
    const result = toggle(group.beginEventId, events);
    if (result === "too-large") {
      toast.error(
        t(($) => {
          return $.chat.sharing.tooLarge;
        }),
      );
    }
  };

  const aliasEventIds =
    group.role === "assistant"
      ? [
          ...group.events,
          ...(runWorkSection
            ? runWorkSection.hiddenGroups.flatMap((hiddenGroup) => {
                return hiddenGroup.events;
              })
            : []),
        ]
          .map((event) => {
            return event.id;
          })
          .join(" ")
      : undefined;
  const selection = {
    allSelected,
    indeterminate,
    selecting: phase === "selecting",
    onToggle: toggleGroup,
  };
  // Preserve the message list's rhythm inside this group, including the gaps
  // that back-to-back user bubbles stack into.
  const messages = (
    <div
      className={cn("flex min-w-0 flex-col", CHAT_THREAD_MESSAGE_ROW_GAP_CLASS)}
    >
      {content}
    </div>
  );

  if (nameLine) {
    return (
      <div
        data-chat-share-selectable-group
        data-chat-scroll-anchor-alias-event-ids={aliasEventIds}
        data-selected={allSelected || undefined}
        className={cn(
          // The padding the tint needs is spent by the negative margin, so
          // the group keeps the height it has outside sharing.
          "relative -mx-2 -my-1.5 grid grid-cols-[1.75rem_minmax(0,1fr)] gap-2 rounded-xl px-2 py-1.5 transition-colors",
          // Once the gutter has room, the selection column sits outside the
          // reading column, so starting a share does not move the transcript.
          // The 900px column is centred in 24px of padding, so the 54px gutter
          // clears the scroll viewport's edge only from a 960px container.
          "@[960px]:-mr-3 @[960px]:-ml-[54px] @[960px]:grid-cols-[2.25rem_minmax(0,1fr)] @[960px]:gap-2.5 @[960px]:pr-3",
          "data-selected:bg-state-selected",
          phase === "selecting" &&
            (allSelected
              ? "[@media(hover:hover)]:has-[[data-chat-share-selection]:hover]:bg-state-selected-hover"
              : "[@media(hover:hover)]:has-[[data-chat-share-selection]:hover]:bg-state-hover"),
        )}
      >
        {/* The selection column owns selection. Message content stays
            outside it so text selection, links, and message actions keep
            their owners. */}
        <LegacyShareGroupSelectionColumn role={group.role} {...selection} />
        {messages}
      </div>
    );
  }

  return (
    <div
      data-chat-share-selectable-group
      data-chat-scroll-anchor-alias-event-ids={aliasEventIds}
      className="relative -my-1 flex flex-col gap-2 rounded-lg py-1"
    >
      {/* The full-width label owns selection. Message content stays outside
          it so text selection, links, and message actions keep their owners. */}
      <ShareGroupLabelRow {...selection} />
      {messages}
    </div>
  );
}

interface ShareGroupSelectionProps {
  allSelected: boolean;
  indeterminate: boolean;
  selecting: boolean;
  onToggle: () => void;
}

function shareGroupSelectionLabel(
  t: TFunction<"common">,
  allSelected: boolean,
): string {
  return t(($) => {
    return allSelected
      ? $.chat.sharing.deselectGroup
      : $.chat.sharing.selectGroup;
  });
}

function shareGroupCheckboxHoverClass({
  allSelected,
  indeterminate,
  selecting,
}: Omit<ShareGroupSelectionProps, "onToggle">): string | false {
  return (
    selecting &&
    !allSelected &&
    !indeterminate &&
    "group-hover/share-selection:border-foreground group-hover/share-selection:bg-state-hover-overlay"
  );
}

function ShareGroupSelectionColumn({
  role,
  ...props
}: ShareGroupSelectionProps & { role: ChatEventGroup["role"] }) {
  const { t } = useTranslation();
  const { allSelected, indeterminate, selecting, onToggle } = props;
  return (
    <Field.Root
      data-chat-share-selection
      className="group/share-selection relative flex justify-center"
    >
      {/* The label covers the whole column, including the row's padding,
          and keeps its text for assistive technology only. */}
      <Field.Label className="absolute -inset-y-1.5 -left-2 -right-2 cursor-default data-disabled:pointer-events-none @[960px]:-right-2.5">
        <span className="sr-only">
          {shareGroupSelectionLabel(t, allSelected)}
        </span>
      </Field.Label>
      {/* Centred on the group's first line: the name line of a reply, or the
          first text line of a bubble. Sticky, so a long reply keeps its
          checkbox in view. */}
      <span
        className={cn(
          "sticky top-2 flex items-center",
          role === "assistant"
            ? "h-8"
            : "h-[calc(1lh+1.5rem)] text-[0.9375rem] leading-[1.7]",
        )}
      >
        <Checkbox
          checked={allSelected}
          indeterminate={indeterminate}
          // Once the link exists the selection is the record of what was
          // shared: read-only, at full strength rather than faded as disabled.
          readOnly={!selecting}
          className="h-5 w-5 border-1 border-control-border"
          onCheckedChange={onToggle}
        />
      </span>
    </Field.Root>
  );
}

function ShareGroupLabelRow(props: ShareGroupSelectionProps) {
  const { t } = useTranslation();
  const { allSelected, indeterminate, selecting, onToggle } = props;
  return (
    <Field.Root
      className="group/share-selection relative"
      disabled={!selecting}
    >
      <Field.Label
        className={cn(
          buttonVariants({ variant: "quiet", size: "lg" }),
          "w-full justify-start pr-10 pl-3 data-disabled:pointer-events-none data-disabled:opacity-50",
        )}
      >
        {shareGroupSelectionLabel(t, allSelected)}
      </Field.Label>
      <Checkbox
        checked={allSelected}
        indeterminate={indeterminate}
        disabled={!selecting}
        className={cn(
          "absolute top-1/2 right-3 h-5 w-5 -translate-y-1/2 border-muted-foreground",
          shareGroupCheckboxHoverClass(props),
        )}
        onCheckedChange={onToggle}
      />
    </Field.Root>
  );
}

function LegacyShareGroupSelectionColumn({
  role,
  ...props
}: ShareGroupSelectionProps & { role: ChatEventGroup["role"] }) {
  const { t } = useTranslation();
  const { allSelected, indeterminate, selecting, onToggle } = props;
  return (
    <Field.Root
      data-chat-share-selection
      className="group/share-selection relative flex justify-center"
      disabled={!selecting}
    >
      {/* The label covers the whole column, including the row's padding,
          and keeps its text for assistive technology only. */}
      <Field.Label className="absolute -inset-y-1.5 -left-2 -right-2 cursor-default data-disabled:pointer-events-none @[960px]:-right-2.5">
        <span className="sr-only">
          {shareGroupSelectionLabel(t, allSelected)}
        </span>
      </Field.Label>
      {/* Centred on the group's first line: the name line of a reply, or the
          first text line of a bubble. Sticky, so a long reply keeps its
          checkbox in view. */}
      <span
        className={cn(
          "sticky top-2 flex items-center",
          role === "assistant"
            ? "h-8"
            : "h-[calc(1lh+1.5rem)] text-[0.9375rem] leading-[1.7]",
        )}
      >
        <Checkbox
          checked={allSelected}
          indeterminate={indeterminate}
          disabled={!selecting}
          className={cn(
            "h-5 w-5 border-muted-foreground",
            shareGroupCheckboxHoverClass(props),
          )}
          onCheckedChange={onToggle}
        />
      </span>
    </Field.Root>
  );
}

function PagedUserGroup({
  group,
  thread,
  modelChanges,
  stackFirstOnPrevious = false,
  dateDividers,
}: {
  group: ChatEventGroup;
  thread: ChatPanelSignals;
  modelChanges: ReadonlyMap<string, RunModelChange>;
  stackFirstOnPrevious?: boolean;
  dateDividers: ReadonlyMap<string, ChatDateDivider>;
}) {
  return (
    <>
      {group.events.map((event, index) => {
        const dateDivider = dateDividers.get(event.id);
        const modelChange = modelChanges.get(event.id);
        const previousEvent = group.events[index - 1];
        // Anything the user sent back to back is one thing they said, so the
        // whole run closes up — including the message the run started from and
        // the first correction after it, which is the seam this rule used to
        // leave wide. Adjacency is the whole condition on purpose. Anything
        // that belongs between two messages — a model change, or a message that
        // renders as its own card rather than a bubble — ends the stack.
        const stackedOnPrevious =
          dateDivider === undefined &&
          modelChange === undefined &&
          rendersUserBubble(event) &&
          (previousEvent !== undefined
            ? rendersUserBubble(previousEvent)
            : stackFirstOnPrevious);
        return (
          <div key={chatEventRenderKey(event)} className="contents">
            {dateDivider ? (
              <ChatThreadDateDivider divider={dateDivider} />
            ) : null}
            {modelChange === undefined ? null : (
              <ModelChangeDividerRow change={modelChange} />
            )}
            <PagedUserMessage
              event={event}
              thread={thread}
              stackedOnPrevious={stackedOnPrevious}
            />
          </div>
        );
      })}
    </>
  );
}

interface ResolvedMessageAttachment {
  readonly id: string | null;
  readonly filename: string;
  readonly url: string;
  readonly contentType: string | undefined;
  readonly isImage: boolean;
  readonly kind: ReturnType<typeof classifyChatAttachment>;
  readonly signals: ArtifactSignals;
}

type OpenMessageImagePreview = (attachment: ResolvedMessageAttachment) => void;

function userMessageRenderAttachments(
  document: UserMessageRenderDocument | undefined,
): ResolvedMessageAttachment[] {
  return (document?.parts ?? []).flatMap((renderPart) => {
    if (renderPart.type !== "file") {
      return [];
    }
    const { part, signals } = renderPart;
    return [
      {
        id: part.fileId,
        filename: part.filenameSnapshot,
        url: signals.url,
        contentType: part.contentType,
        isImage:
          signals.kind === "image" || isImageFilename(part.filenameSnapshot),
        kind: signals.kind,
        signals,
      },
    ];
  });
}

function clipboardAttachmentsFromUserMessage(
  document: UserMessageDocument,
  attachments: readonly ChatClipboardAttachment[],
): ChatClipboardAttachment[] {
  const attachmentById = new Map(
    attachments.flatMap((attachment) => {
      return attachment.id ? [[attachment.id, attachment] as const] : [];
    }),
  );
  return document.parts.flatMap((part) => {
    if (part.type !== "file") {
      return [];
    }
    const attachment = attachmentById.get(part.fileId);
    return attachment
      ? [
          {
            id: attachment.id,
            url: attachment.url,
            filename: attachment.filename,
            contentType: attachment.contentType,
            size: attachment.size,
          },
        ]
      : [];
  });
}

// Images and videos render as thumbnails, every other attachment as a chip.
// The two shapes never share a row, so they are grouped before rendering.
function isMediaAttachment(attachment: ResolvedMessageAttachment): boolean {
  return attachment.isImage || attachment.kind === "video";
}

function MessageAttachment({
  threadId,
  attachment: a,
  onImageClick,
}: {
  threadId: string;
  attachment: ResolvedMessageAttachment;
  onImageClick: OpenMessageImagePreview;
}) {
  const pageSignal = useGet(pageSignal$);
  const { t } = useTranslation();
  const openVideoLightbox = useSet(openAttachmentVideoLightbox$);

  if (a.isImage) {
    return (
      <ChatImagePreviewLink
        alt={a.filename}
        ariaLabel={t(
          ($) => {
            return $.chat.attachments.previewFile;
          },
          {
            filename: a.filename,
          },
        )}
        load={a.signals.previewImageLoad}
        imageClassName="block h-full w-full object-contain"
        linkClassName={CHAT_INLINE_IMAGE_PREVIEW_CLASS}
        onPreview={() => {
          onImageClick(a);
        }}
        placeholderClassName="h-full w-full"
        resourceUrl$={a.signals.linkUrl$}
        thumbnailUrl$={a.signals.thumbnailUrl$}
        url={a.url}
      />
    );
  }
  if (a.kind === "video") {
    return (
      <ChatVideoPreviewButton
        resourceUrl$={a.signals.resourceUrl$}
        posterLoad={a.signals.previewImageLoad}
        previewImageUrl$={a.signals.previewImageUrl$}
        ariaLabel={t(
          ($) => {
            return $.chat.attachments.previewFile;
          },
          {
            filename: a.filename,
          },
        )}
        buttonClassName={CHAT_INLINE_VIDEO_ATTACHMENT_PREVIEW_CLASS}
        filename={a.filename}
        onPreview={() => {
          openVideoLightbox(
            {
              threadId,
              url: a.url,
              filename: a.filename,
              contentType: a.signals.contentType,
              preview: a.signals,
              shareAvailable: false,
            },
            pageSignal,
          );
        }}
        posterClassName="h-full w-full"
        videoClassName="h-full w-full object-contain"
      />
    );
  }
  if (
    a.kind === "markdown" ||
    a.kind === "text" ||
    a.kind === "json" ||
    a.kind === "csv" ||
    a.kind === "pdf" ||
    a.kind === "html"
  ) {
    return (
      <PreviewableFileAttachmentChip
        threadId={threadId}
        filename={a.filename}
        url={a.url}
        kind={a.kind}
        preview={a.signals}
        shareAvailable={false}
        text$={a.signals.text$}
      />
    );
  }
  if (a.kind === "audio") {
    return (
      <PreviewableAudioAttachmentChip
        threadId={threadId}
        filename={a.filename}
        url={a.url}
        contentType={a.contentType}
        preview={a.signals}
        shareAvailable={false}
      />
    );
  }
  return (
    <FileAttachmentChip
      threadId={threadId}
      filename={a.filename}
      url={a.url}
      contentType={a.contentType}
      preview={a.signals}
      shareAvailable={false}
    />
  );
}

function UserMessageAttachmentRow({
  threadId,
  attachments,
  onImageClick,
  testId,
  children,
}: {
  threadId: string;
  attachments: ResolvedMessageAttachment[];
  onImageClick: OpenMessageImagePreview;
  testId: string;
  children?: ReactNode;
}) {
  if (attachments.length === 0 && !children) {
    return null;
  }

  return (
    <div
      className="flex flex-wrap items-center justify-end gap-2"
      data-testid={testId}
    >
      {attachments.map((a) => {
        return (
          <MessageAttachment
            key={a.id ?? a.url}
            threadId={threadId}
            attachment={a}
            onImageClick={onImageClick}
          />
        );
      })}
      {children}
    </div>
  );
}

function UserMessageAttachments({
  threadId,
  attachments,
  onImageClick,
  voicePlayer,
  hasBody,
}: {
  threadId: string;
  attachments: ReturnType<typeof userMessageRenderAttachments>;
  onImageClick: OpenMessageImagePreview;
  voicePlayer: UserMessageRenderDocument["voicePlayer"];
  hasBody: boolean;
}) {
  if (attachments.length === 0 && (!voicePlayer || !hasBody)) {
    return voicePlayer ? <VoiceMessagePlayer player={voicePlayer} /> : null;
  }

  // Keep the gap to the bubble or actions inside the attachment's hover surface.
  return (
    <div
      data-slot="chat-user-message-attachments"
      className="pb-2 flex max-w-[85%] flex-col items-end gap-2 self-end"
    >
      <UserMessageAttachmentRow
        threadId={threadId}
        attachments={attachments.filter(isMediaAttachment)}
        onImageClick={onImageClick}
        testId="message-media-attachments"
      />
      <UserMessageAttachmentRow
        threadId={threadId}
        attachments={attachments.filter((a) => {
          return !isMediaAttachment(a);
        })}
        onImageClick={onImageClick}
        testId="message-file-attachments"
      >
        {voicePlayer ? (
          <VoiceMessagePlayer player={voicePlayer} variant="compact" />
        ) : null}
      </UserMessageAttachmentRow>
    </div>
  );
}

function RunLogsAction({ runId }: { runId: string }) {
  const { t } = useTranslation();
  return (
    <TooltipProvider delay={300}>
      <Tooltip>
        <TooltipTrigger
          render={
            <Link
              pathname="/activities/:activityRunId"
              options={{ pathParams: { activityRunId: runId } }}
              aria-label={t(($) => {
                return $.chat.run.viewLogs;
              })}
              className={cn(
                buttonVariants({
                  variant: "quiet",
                  size: "icon-xs",
                  iconSize: "sm",
                }),
                "text-muted-foreground/60",
              )}
            >
              <ChartLine />
            </Link>
          }
        />
        <TooltipContent side="bottom">
          {t(($) => {
            return $.chat.run.viewActivityLogs;
          })}
        </TooltipContent>
      </Tooltip>
    </TooltipProvider>
  );
}

// The row below a user message is part of that message's frame, not a thing the
// copy button brings with it. It stays even when there is no button to show —
// a message nobody can copy, or a mode that offers no per-message action — so
// the burst spacing that is measured against it does not collapse.
function UserMessageActions({
  showCopy,
  runId,
  onCopy,
}: {
  showCopy: boolean;
  runId: string | undefined;
  onCopy: () => Promise<boolean>;
}) {
  const { t } = useTranslation();
  const showActivityLogs =
    useLastResolved(featureSwitches$)?.[FeatureSwitchKey.OkouDebug] === true;
  return (
    <div
      data-chat-user-message-actions
      className={CHAT_THREAD_USER_MESSAGE_ACTIONS_CLASS}
    >
      {showActivityLogs && runId && <RunLogsAction runId={runId} />}
      {showCopy ? (
        <CopyButton
          copyAction={onCopy}
          render={({ onClick, ref }, { copied }) => {
            return (
              <Button
                ref={ref}
                type="button"
                variant="quiet"
                size="icon-xs"
                iconSize="sm"
                showTooltip
                onClick={onClick}
                className="text-muted-foreground/60"
                aria-label={t(($) => {
                  return $.chat.actions.copyMessage;
                })}
              >
                {copied ? <Check /> : <Copy />}
              </Button>
            );
          }}
        />
      ) : null}
    </div>
  );
}

function generationTemplateTypeLabel(
  value: GenerationTemplateRequest | undefined,
): string | null {
  if (!value) {
    return null;
  }
  switch (generationTemplateKind(value)) {
    case "document": {
      return i18n.t(($) => {
        return $.documentTemplates.title;
      });
    }
    case "avatar": {
      return i18n.t(($) => {
        return $.artifacts.templates.avatar;
      });
    }
    case "video": {
      return i18n.t(($) => {
        return $.chat.templates.categories.video;
      });
    }
    case "illustration": {
      return i18n.t(($) => {
        return $.chat.templates.categories.illustration;
      });
    }
    case "workflow": {
      return i18n.t(($) => {
        return $.chat.templates.categories.workflow;
      });
    }
    case "website": {
      return i18n.t(($) => {
        return $.chat.templates.categories.website;
      });
    }
    case "custom": {
      // The catalog's own name, the same word the picker tab uses. What a
      // custom template produces lives on its row, which this label cannot
      // read, so naming the catalog is the honest answer here.
      return i18n.t(($) => {
        return $.templates.custom;
      });
    }
    case "presentation": {
      return i18n.t(($) => {
        return $.chat.templates.categories.presentation;
      });
    }
  }
}

function MessageAnnotation({
  renderPart,
}: {
  renderPart: UserMessageAnnotationRenderPart;
}) {
  const { t } = useTranslation();
  const className =
    "mb-1.5 inline-flex h-7 max-w-[85%] items-center gap-1.5 self-end " +
    "rounded-md px-1.5 text-xs font-medium text-muted-foreground";
  if (renderPart.type === "automation") {
    const { part } = renderPart;
    const content = (
      <>
        <Route size={15} className="shrink-0" />
        <span className="min-w-0 truncate">{part.workflowName}</span>
      </>
    );
    if (part.workflowId !== undefined) {
      const workflowTitle =
        part.workflowName.trim() ||
        t(($) => {
          return $.chat.templates.categories.workflow;
        });
      return (
        <Link
          pathname={ROUTES.workflowDetailAutomations}
          options={{ pathParams: { workflowId: part.workflowId } }}
          aria-label={t(
            ($) => {
              return $.chat.workflows.open;
            },
            { title: workflowTitle },
          )}
          className={`${className} transition-colors hover:bg-state-hover hover:text-foreground`}
        >
          {content}
        </Link>
      );
    }
    return (
      <div
        aria-label={t(
          ($) => {
            return $.chat.workflows.named;
          },
          {
            title: part.workflowName,
          },
        )}
        className={className}
      >
        {content}
      </div>
    );
  }
  if (renderPart.kind === "mcp") {
    const label = renderPart.part.clientName ?? "MCP";
    return (
      <div className={className}>
        <McpMark size={15} />
        <span className="min-w-0 truncate">{label}</span>
      </div>
    );
  }
  return (
    <SourceMessageAnnotation renderPart={renderPart} className={className} />
  );
}

function SourceMessageAnnotation({
  renderPart,
  className,
}: {
  renderPart: Extract<
    UserMessageAnnotationRenderPart,
    { type: "source"; kind: "chat" | "external" }
  >;
  className: string;
}) {
  if (renderPart.kind === "chat") {
    return (
      <ChatRunSourceMessageAnnotation
        part={renderPart.part}
        className={className}
      />
    );
  }
  return (
    <ExternalSourceMessageAnnotation
      part={renderPart.part}
      className={className}
    />
  );
}

function ChatRunSourceMessageAnnotation({
  part,
  className,
}: {
  part: ChatRunReference;
  className: string;
}) {
  const { t } = useTranslation();
  return (
    <Link
      pathname={ROUTES.chat}
      options={{
        pathParams: { threadId: part.threadId },
        hash: `run-${part.runId}`,
      }}
      aria-label={t(
        ($) => {
          return $.chat.thread.openNamedChat;
        },
        { title: part.titleSnapshot },
      )}
      className={`${className} transition-colors hover:bg-state-hover hover:text-foreground`}
    >
      <AvatarFromUrl
        avatarUrl={undefined}
        alt=""
        className="size-4 shrink-0 overflow-hidden rounded-full object-cover object-top"
        size={16}
      />
      <span className="min-w-0 truncate">{part.titleSnapshot}</span>
    </Link>
  );
}

// File chips carry their own border, so they need more breathing room from the
// surrounding sentence than a borderless inline mention does.
const INLINE_FILE_REFERENCE_SPACING_CLASS = "mx-1";

function UserMessageTemplateReference({
  part,
}: {
  part: Extract<UserMessagePart, { type: "template" }>;
}) {
  const typeLabel = generationTemplateTypeLabel(part.template);
  const label = `${typeLabel ?? part.template.type} · ${part.titleSnapshot}`;
  return (
    <span className={STRUCTURED_INLINE_REFERENCE_CONTAINER_CLASS}>
      <span
        data-structured-template-reference=""
        aria-description={label}
        className={STRUCTURED_INLINE_REFERENCE_CLASS}
      >
        <SwatchBook size={13} className="shrink-0 text-selected-foreground" />
        <span className="min-w-0 truncate">{part.titleSnapshot}</span>
      </span>
    </span>
  );
}

function UserMessageFileReference({
  threadId,
  part,
  signals,
}: {
  threadId: string;
  part: Extract<UserMessagePart, { type: "file" }>;
  signals: ArtifactSignals;
}) {
  const pageSignal = useGet(pageSignal$);
  const { t } = useTranslation();
  const openVideoLightbox = useSet(openAttachmentVideoLightbox$);
  let reference: ReactNode;
  if (signals.kind === "video") {
    reference = (
      <ChatVideoPreviewButton
        resourceUrl$={signals.resourceUrl$}
        posterLoad={signals.previewImageLoad}
        previewImageUrl$={signals.previewImageUrl$}
        ariaLabel={t(
          ($) => {
            return $.chat.attachments.previewFile;
          },
          {
            filename: part.filenameSnapshot,
          },
        )}
        buttonClassName={CHAT_INLINE_VIDEO_ATTACHMENT_PREVIEW_CLASS}
        filename={part.filenameSnapshot}
        onPreview={() => {
          openVideoLightbox(
            {
              threadId,
              url: signals.url,
              filename: part.filenameSnapshot,
              contentType: part.contentType,
              preview: signals,
              shareAvailable: false,
            },
            pageSignal,
          );
        }}
        posterClassName="h-full w-full"
        videoClassName="h-full w-full object-contain"
      />
    );
  } else if (
    signals.kind === "markdown" ||
    signals.kind === "text" ||
    signals.kind === "json" ||
    signals.kind === "csv" ||
    signals.kind === "pdf" ||
    signals.kind === "html"
  ) {
    reference = (
      <PreviewableFileAttachmentChip
        threadId={threadId}
        filename={part.filenameSnapshot}
        url={signals.url}
        kind={signals.kind}
        preview={signals}
        shareAvailable={false}
      />
    );
  } else if (signals.kind === "audio") {
    reference = (
      <PreviewableAudioAttachmentChip
        threadId={threadId}
        filename={part.filenameSnapshot}
        url={signals.url}
        contentType={part.contentType}
        preview={signals}
        shareAvailable={false}
      />
    );
  } else {
    reference = (
      <FileAttachmentChip
        threadId={threadId}
        contentType={part.contentType}
        filename={part.filenameSnapshot}
        preview={signals}
        shareAvailable={false}
        url={signals.url}
      />
    );
  }
  return (
    <span
      className={`${INLINE_FILE_REFERENCE_SPACING_CLASS} inline-flex align-middle`}
    >
      {reference}
    </span>
  );
}

function UserMessageFeedbackNote({
  note,
}: {
  note: readonly UserMessageFeedbackNoteRenderPart[];
}) {
  const partOccurrences = new Map<string, number>();
  return (
    <div>
      {note.map((renderPart) => {
        const identity = JSON.stringify(renderPart.part);
        const occurrence = (partOccurrences.get(identity) ?? 0) + 1;
        partOccurrences.set(identity, occurrence);
        const key = `${identity}:${String(occurrence)}`;
        if (renderPart.type === "chat_thread") {
          return (
            <ChatThreadLinkChip
              key={key}
              threadId={renderPart.part.threadId}
              title={renderPart.part.titleSnapshot}
            />
          );
        }
        if (renderPart.type === "project") {
          return (
            <ProjectReference
              key={key}
              part={renderPart.part}
              className={STRUCTURED_INLINE_LINK_REFERENCE_CLASS}
            />
          );
        }
        if (renderPart.type === "template") {
          return (
            <UserMessageTemplateReference key={key} part={renderPart.part} />
          );
        }
        return (
          <PlainTextWithLinks
            key={key}
            text={renderPart.part.text}
            chatThreadChips
          />
        );
      })}
    </div>
  );
}

type UserMessageFeedbackRenderPart = Extract<
  UserMessageRenderPart,
  { type: "feedback" }
>;

function equalFeedbackSources(
  left: UserMessageFeedbackRenderPart["part"]["source"],
  right: UserMessageFeedbackRenderPart["part"]["source"],
): boolean {
  if (left === undefined || right === undefined) {
    return left === right;
  }
  if (left.type === "artifact") {
    return (
      right.type === "artifact" &&
      left.fileId === right.fileId &&
      left.filenameSnapshot === right.filenameSnapshot &&
      left.artifactId === right.artifactId
    );
  }
  return (
    right.type === "mail" &&
    left.id === right.id &&
    left.status === right.status &&
    left.sentId === right.sentId
  );
}

function userMessageFeedbackHeading(
  parts: readonly UserMessageFeedbackRenderPart[],
  chatRunSourceTitle: string | undefined,
): string {
  const source = parts[0]?.part.source;
  if (chatRunSourceTitle && source?.type !== "artifact") {
    return parts.length === 1
      ? i18n.t(
          ($) => {
            return $.chat.feedback.forwardPartHeading;
          },
          { title: chatRunSourceTitle },
        )
      : i18n.t(
          ($) => {
            return $.chat.feedback.forwardPartsHeading;
          },
          { count: parts.length, title: chatRunSourceTitle },
        );
  }
  if (!source) {
    return parts.length === 1
      ? i18n.t(($) => {
          return $.chat.feedback.partHeading;
        })
      : i18n.t(
          ($) => {
            return $.chat.feedback.partsHeading;
          },
          {
            count: parts.length,
          },
        );
  }
  const description =
    source.type === "artifact"
      ? source.filenameSnapshot
      : source.status === "draft"
        ? i18n.t(($) => {
            return $.chat.feedback.emailDraftDescription;
          })
        : i18n.t(($) => {
            return $.chat.feedback.sentEmailDescription;
          });
  return parts.length === 1
    ? i18n.t(
        ($) => {
          return $.chat.feedback.sourcePartHeading;
        },
        { description },
      )
    : i18n.t(
        ($) => {
          return $.chat.feedback.sourcePartsHeading;
        },
        {
          count: parts.length,
          description,
        },
      );
}

function UserMessageFeedbackGroup({
  parts,
  chatRunSourceTitle,
}: {
  parts: readonly UserMessageFeedbackRenderPart[];
  chatRunSourceTitle: string | undefined;
}) {
  const partOccurrences = new Map<string, number>();
  let firstPart = true;
  return (
    <div data-structured-feedback-group="" className="space-y-3">
      <div>
        {parts[0]?.suggestionContext
          ? i18n.t(($) => {
              return $.chat.agentSuggestions.label;
            })
          : userMessageFeedbackHeading(parts, chatRunSourceTitle)}
      </div>
      {parts.map((renderPart) => {
        const identity = JSON.stringify(renderPart.part);
        const occurrence = (partOccurrences.get(identity) ?? 0) + 1;
        partOccurrences.set(identity, occurrence);
        const showDivider = !firstPart;
        firstPart = false;
        return (
          <div key={`${identity}:${String(occurrence)}`} className="space-y-3">
            {showDivider ? (
              <div
                data-structured-feedback-divider=""
                className="border-t border-border-on-fill"
              />
            ) : null}
            <blockquote
              data-structured-feedback-quote=""
              className="border-l-2 border-border-on-fill pl-3 text-muted-foreground"
            >
              {renderPart.suggestionContext
                ? `${renderPart.suggestionContext.titleSnapshot}\n${renderPart.suggestionContext.rationaleSnapshot}`
                : renderPart.part.quote}
            </blockquote>
            <UserMessageFeedbackNote note={renderPart.note} />
          </div>
        );
      })}
    </div>
  );
}

type UserMessageContentRenderPart = Exclude<
  UserMessageRenderPart,
  {
    readonly type: "source" | "automation" | "model";
  }
>;
type UserMessageStandaloneRenderPart = Exclude<
  UserMessageContentRenderPart,
  { readonly type: "feedback" }
>;

function UserMessagePartView({
  threadId,
  renderPart,
}: {
  threadId: string;
  renderPart: UserMessageStandaloneRenderPart;
}): ReactNode {
  if (renderPart.type === "text") {
    return <PlainTextWithLinks text={renderPart.part.text} chatThreadChips />;
  }
  if (renderPart.type === "chat_thread") {
    return (
      <ChatThreadLinkChip
        threadId={renderPart.part.threadId}
        title={renderPart.part.titleSnapshot}
      />
    );
  }
  if (renderPart.type === "project") {
    return (
      <ProjectReference
        part={renderPart.part}
        className={STRUCTURED_INLINE_LINK_REFERENCE_CLASS}
      />
    );
  }
  if (renderPart.type === "template") {
    return <UserMessageTemplateReference part={renderPart.part} />;
  }
  if (renderPart.type === "file") {
    return (
      <UserMessageFileReference
        threadId={threadId}
        part={renderPart.part}
        signals={renderPart.signals}
      />
    );
  }
  void (renderPart satisfies never);
  return null;
}

function UserMessageView({
  threadId,
  document,
  elevatedFileIds,
}: {
  threadId: string;
  document: UserMessageRenderDocument;
  elevatedFileIds: ReadonlySet<string>;
}) {
  const partOccurrences = new Map<string, number>();
  const chatRunSourceTitle = document.parts.find((renderPart) => {
    return renderPart.type === "source" && renderPart.kind === "chat";
  })?.part.titleSnapshot;
  const bodyParts = document.parts.filter(
    (renderPart): renderPart is UserMessageContentRenderPart => {
      return (
        !isUserMessageHiddenPart(renderPart.part) &&
        !isElevatedUserMessagePart(renderPart, elevatedFileIds)
      );
    },
  );
  if (bodyParts.length === 0 && !document.visualizationPreferences) {
    return null;
  }
  const renderedParts: ReactNode[] = [];
  let index = 0;
  while (index < bodyParts.length) {
    const renderPart = bodyParts[index];
    if (!renderPart) {
      break;
    }
    if (renderPart.type === "feedback") {
      const feedbackParts: UserMessageFeedbackRenderPart[] = [renderPart];
      let nextIndex = index + 1;
      while (nextIndex < bodyParts.length) {
        const candidate = bodyParts[nextIndex];
        if (
          candidate?.type !== "feedback" ||
          !equalFeedbackSources(renderPart.part.source, candidate.part.source)
        ) {
          break;
        }
        feedbackParts.push(candidate);
        nextIndex += 1;
      }
      renderedParts.push(
        <UserMessageFeedbackGroup
          key={`feedback:${String(index)}`}
          parts={feedbackParts}
          chatRunSourceTitle={chatRunSourceTitle}
        />,
      );
      index = nextIndex;
      continue;
    }
    const identity = JSON.stringify(renderPart.part);
    const occurrence = (partOccurrences.get(identity) ?? 0) + 1;
    partOccurrences.set(identity, occurrence);
    renderedParts.push(
      <UserMessagePartView
        key={`${identity}:${String(occurrence)}`}
        threadId={threadId}
        renderPart={renderPart}
      />,
    );
    index += 1;
  }
  return (
    <div data-structured-user-message="" className="whitespace-pre-wrap">
      {renderedParts}
      {document.visualizationPreferences ? (
        <div className={renderedParts.length > 0 ? "mt-2" : undefined}>
          <VisualizationPreferencesChip
            preferences={document.visualizationPreferences}
          />
        </div>
      ) : null}
    </div>
  );
}

function isElevatedUserMessagePart(
  renderPart: UserMessageRenderPart,
  elevatedFileIds: ReadonlySet<string>,
): boolean {
  return (
    renderPart.type === "file" && elevatedFileIds.has(renderPart.part.fileId)
  );
}

function UserMessageContent({
  threadId,
  document,
  attachments,
  onImageClick,
  leading,
}: {
  threadId: string;
  document: UserMessageRenderDocument;
  attachments: ReturnType<typeof userMessageRenderAttachments>;
  onImageClick: OpenMessageImagePreview;
  /** Sits directly left of the bubble, for example the pending spinner. */
  leading?: ReactNode;
}) {
  // Attachments read as their own object, so they all sit above the bubble
  // instead of interrupting the sentence they were dropped into. Attachments
  // without an id cannot be matched to a document part, so they stay inline.
  const elevatedAttachments = attachments.filter((attachment) => {
    return attachment.id !== null;
  });
  const elevatedFileIds = new Set(
    elevatedAttachments.flatMap((attachment) => {
      return attachment.id ? [attachment.id] : [];
    }),
  );
  const hasBody =
    document.visualizationPreferences !== undefined ||
    document.parts.some((renderPart) => {
      return (
        !isUserMessageHiddenPart(renderPart.part) &&
        !isElevatedUserMessagePart(renderPart, elevatedFileIds)
      );
    });

  return (
    <>
      <UserMessageAttachments
        threadId={threadId}
        attachments={elevatedAttachments}
        voicePlayer={document.voicePlayer}
        hasBody={hasBody}
        onImageClick={onImageClick}
      />
      {hasBody ? (
        // The bubble gets its own full-width row so `leading` can sit against
        // its left edge while the bubble's `max-w-[85%]` still resolves against
        // the whole message width.
        <div className="flex w-full items-start justify-end gap-2">
          {leading}
          <ChatUserMessageBubble>
            <div className="px-4 py-3">
              <UserMessageView
                threadId={threadId}
                document={document}
                elevatedFileIds={elevatedFileIds}
              />
            </div>
          </ChatUserMessageBubble>
        </div>
      ) : null}
    </>
  );
}

function UserMessageTextActions({
  event,
  text,
  thread,
}: {
  event: EnrichedChatEvent & ChatInputEvent;
  text: string;
  thread: ChatPanelSignals;
}) {
  const copyEvent = useSet(thread.copyEvent$);
  const pageSignal = useGet(pageSignal$);
  const sharingPhase = useGet(thread.sharing.phase$);
  if (sharingPhase !== "idle") {
    return null;
  }

  return (
    <UserMessageActions
      showCopy
      runId={event.runId}
      onCopy={() => {
        return copyEvent({ text, attachments: [] }, pageSignal);
      }}
    />
  );
}

function WorkflowUserMessage({
  event,
  thread,
  scrollRoomClass,
}: {
  event: EnrichedChatEvent & ChatInputEvent;
  thread: ChatPanelSignals;
  scrollRoomClass: string | undefined;
}) {
  const turnOnRef = useSet(thread.locator.turnOnRef$);
  const nameLine =
    useLastResolved(featureSwitches$)?.[FeatureSwitchKey.ChatReplyNameLine] ===
    true;
  const renderPart = userMessageAnnotationRenderPart(
    event.userMessageRenderDocument,
  );
  if (renderPart?.type !== "automation") {
    return null;
  }
  const { part } = renderPart;
  const workflowBody =
    messageDocumentToDisplayText(event.userMessage)?.trim() ||
    part.automationBrief?.trim();
  const body = workflowBody ? (
    <ChatUserMessageBubble className="whitespace-pre-wrap transition-colors duration-150">
      <div className="px-4 py-3">{workflowBody}</div>
    </ChatUserMessageBubble>
  ) : null;

  return (
    <div
      data-role="user"
      data-chat-scroll-anchor-event-id={event.id}
      data-turn-created-at={event.createdAt}
      className={cn("relative group/user-message", scrollRoomClass)}
      ref={turnOnRef}
    >
      <ChatConversationLandingHighlight thread={thread} eventId={event.id} />
      <div
        className={
          nameLine
            ? CHAT_THREAD_NAME_LINE_USER_MESSAGE_ROW_CLASS
            : CHAT_THREAD_USER_MESSAGE_ROW_CLASS
        }
      >
        {nameLine ? null : (
          <div className="hidden @[900px]:block @[900px]:w-9 @[900px]:h-9 @[900px]:shrink-0" />
        )}
        <div className="flex w-full flex-col items-end">
          <MessageAnnotation renderPart={renderPart} />
          {body}
          {workflowBody ? (
            <UserMessageTextActions
              event={event}
              text={workflowBody}
              thread={thread}
            />
          ) : null}
        </div>
      </div>
    </div>
  );
}

function resolvePagedUserMessageRendering({
  renderDocument,
}: {
  renderDocument: UserMessageRenderDocument | undefined;
}) {
  const canonicalUserMessage = renderDocument?.document;
  const userMessageAttachments = canonicalUserMessage
    ? userMessageFileAttachments(canonicalUserMessage)
    : undefined;
  const copyText = canonicalUserMessage
    ? (messageDocumentToPrompt(canonicalUserMessage) ?? "")
    : "";
  const clipboardAttachments = canonicalUserMessage
    ? clipboardAttachmentsFromUserMessage(
        canonicalUserMessage,
        userMessageAttachments ?? [],
      )
    : [];

  return {
    canonicalUserMessage,
    clipboardAttachments,
    copyText,
  };
}

function inputPromptRunAnchor(inputEvent: ChatInputEvent | undefined) {
  return inputEvent?.eventType === "input.prompt" && inputEvent.runId
    ? `run-${inputEvent.runId}`
    : undefined;
}

/**
 * The message is still page-local until a persistent event with the same id
 * replaces it, so the spinner subscribes on its own instead of making the whole
 * message row re-render on every optimistic change.
 */
function OptimisticSpinner({ eventId }: { eventId: string }) {
  const optimisticEventIds = useGet(optimisticEventIds$);
  // The slot repeats the bubble's own padding and line metrics so the spinner
  // centers on the first line of text however many lines the message wraps to.
  // It stays reserved when the message is confirmed, so the bubble never
  // reflows.
  return (
    <div
      aria-hidden
      className="flex shrink-0 py-3 text-[0.9375rem] leading-[1.7]"
    >
      <span className="flex h-[1.7em] w-3.5 items-center">
        {optimisticEventIds.has(eventId) ? (
          <LazySpinner
            size={14}
            data-optimistic-user-message
            className="text-muted-foreground"
          />
        ) : null}
      </span>
    </div>
  );
}

function useLatestTurnScrollRoomClass(
  thread: ChatPanelSignals,
  eventId: string,
) {
  const enabled =
    useLastResolved(featureSwitches$)?.[
      FeatureSwitchKey.ChatLatestTurnScrollRoom
    ];
  const latestUserTurnId = useGet(thread.locator.latestUserTurnId$);
  // Extend scrollable overflow from the prompt without changing the height
  // of its row or virtual page. The inset matches the transcript's py-4.
  return enabled && latestUserTurnId === eventId
    ? "after:pointer-events-none after:absolute after:top-0 after:start-0 after:h-[calc(100cqb-1rem)] after:w-px"
    : undefined;
}

function PagedUserMessage({
  event,
  thread,
  stackedOnPrevious = false,
}: {
  event: EnrichedChatEvent;
  thread: ChatPanelSignals;
  stackedOnPrevious?: boolean;
}) {
  const turnOnRef = useSet(thread.locator.turnOnRef$);
  const inputEvent = asInputChatEvent(event);
  const renderDocument = event.userMessageRenderDocument;
  const { canonicalUserMessage, clipboardAttachments, copyText } =
    resolvePagedUserMessageRendering({
      renderDocument,
    });
  const pageSignal = useGet(pageSignal$);
  const openImageLightbox = useSet(openAttachmentImageLightbox$);
  const openLightbox: OpenMessageImagePreview = (attachment) => {
    openImageLightbox(
      {
        threadId: thread.threadId,
        sourceEventId: event.id,
        url: attachment.url,
        filename: attachment.filename,
        contentType: attachment.signals.contentType,
        preview: attachment.signals,
        // The user's own attachment, not a published artifact: previewing it
        // offers no sharing controls.
        shareAvailable: false,
      },
      pageSignal,
    );
  };
  const copyEvent = useSet(thread.copyEvent$);
  const sharingPhase = useGet(thread.sharing.phase$);
  const nameLine =
    useLastResolved(featureSwitches$)?.[FeatureSwitchKey.ChatReplyNameLine] ===
    true;
  const scrollRoomClass = useLatestTurnScrollRoomClass(thread, event.id);
  // Under `chatReplyNameLine` a selected group is tinted, so sharing drops the
  // empty copy row together with the pull measured against it.
  const collapseForSharing = nameLine && sharingPhase !== "idle";
  const allAttachments = userMessageRenderAttachments(renderDocument);
  const canCopy =
    canonicalUserMessage !== undefined ||
    copyText.trim().length > 0 ||
    clipboardAttachments.length > 0;

  const handleCopy = () => {
    return copyEvent(
      {
        text: copyText,
        attachments: clipboardAttachments,
        ...(canonicalUserMessage ? { userMessage: canonicalUserMessage } : {}),
      },
      pageSignal,
    );
  };

  if (isWorkflowUserMessage(event)) {
    return (
      <WorkflowUserMessage
        event={event}
        thread={thread}
        scrollRoomClass={scrollRoomClass}
      />
    );
  }

  const nonContentRenderPart = userMessageAnnotationRenderPart(renderDocument);
  const annotationPart =
    nonContentRenderPart?.type === "source" ? nonContentRenderPart : undefined;
  const pulled = stackedOnPrevious && !collapseForSharing;
  return (
    <div
      id={inputPromptRunAnchor(inputEvent)}
      ref={turnOnRef}
      data-role="user"
      data-chat-scroll-anchor-event-id={event.id}
      data-turn-created-at={event.createdAt}
      data-chat-user-message-stacked={pulled || undefined}
      className={cn(
        "relative group/user-message",
        scrollRoomClass,
        pulled && CHAT_THREAD_MESSAGE_STACK_PULL_CLASS,
      )}
    >
      <ChatConversationLandingHighlight thread={thread} eventId={event.id} />
      <div
        className={
          nameLine
            ? CHAT_THREAD_NAME_LINE_USER_MESSAGE_ROW_CLASS
            : CHAT_THREAD_USER_MESSAGE_ROW_CLASS
        }
      >
        {nameLine ? null : (
          <div className="hidden @[900px]:block @[900px]:w-9 @[900px]:h-9 @[900px]:shrink-0" />
        )}
        <div className="flex flex-col items-end w-full">
          {annotationPart ? (
            <MessageAnnotation renderPart={annotationPart} />
          ) : null}
          {renderDocument ? (
            <>
              <UserMessageContent
                threadId={thread.threadId}
                document={renderDocument}
                attachments={allAttachments}
                onImageClick={openLightbox}
                leading={<OptimisticSpinner eventId={event.id} />}
              />
              {/* The row belongs to the bubble, not to the button inside it.
                  Sharing hides the button and a message nobody can copy has
                  none, and in both cases the next message in the burst is
                  still pulled up by the height this row holds. */}
              {collapseForSharing ? null : (
                <UserMessageActions
                  showCopy={canCopy && sharingPhase === "idle"}
                  runId={
                    sharingPhase === "idle" ? inputEvent?.runId : undefined
                  }
                  onCopy={handleCopy}
                />
              )}
            </>
          ) : null}
        </div>
      </div>
    </div>
  );
}

type RunWorkSectionControl = Omit<RunWorkSection, "key"> & {
  readonly expanded: boolean;
  readonly onToggle: () => void;
};

type PagedAssistantGroupProps = {
  readonly animateAvatar: boolean;
  readonly group: ChatEventGroup;
  readonly thread: ChatPanelSignals;
  readonly modelChanges: ReadonlyMap<string, RunModelChange>;
  readonly runWorkSection?: RunWorkSectionControl;
  readonly statusRow?: RunStatusRow;
  readonly statusTailEvents?: readonly EnrichedChatEvent[];
};

type PagedAssistantHistoryItem =
  | {
      readonly kind: "assistant";
      readonly event: EnrichedChatEvent;
    }
  | {
      readonly kind: "model-change";
      readonly eventId: string;
      readonly change: RunModelChange;
    };

type PagedAssistantTimelineItem =
  | PagedAssistantHistoryItem
  | {
      readonly kind: "run-work";
      readonly control: RunWorkSectionControl;
      readonly historyItems: readonly PagedAssistantHistoryItem[];
    }
  | {
      readonly kind: "run-work-main";
      readonly event: EnrichedChatEvent;
    };

function assistantTimelineItems(
  events: readonly EnrichedChatEvent[],
): PagedAssistantHistoryItem[] {
  return events.filter(isRenderableAssistantEvent).map((event) => {
    return { kind: "assistant", event };
  });
}

function foldedRunWorkTimelineItems(
  groups: readonly ChatEventGroup[],
  modelChanges: ReadonlyMap<string, RunModelChange>,
): PagedAssistantHistoryItem[] {
  return groups.flatMap((group) => {
    return group.events.flatMap((event): PagedAssistantHistoryItem[] => {
      const change = modelChanges.get(event.id);
      if (change !== undefined) {
        return [{ kind: "model-change", eventId: event.id, change }];
      }
      return isRenderableAssistantEvent(event)
        ? [{ kind: "assistant", event }]
        : [];
    });
  });
}

function buildPagedAssistantTimeline({
  group,
  modelChanges,
  runWorkSection,
}: Pick<
  PagedAssistantGroupProps,
  "group" | "modelChanges" | "runWorkSection"
>): PagedAssistantTimelineItem[] {
  const items: PagedAssistantTimelineItem[] = [];
  if (runWorkSection === undefined) {
    items.push(...assistantTimelineItems(group.events));
    return items;
  }

  const anchorIndex = group.events.findIndex((event) => {
    return event.id === runWorkSection.anchorEventId;
  });
  if (anchorIndex === -1) {
    items.push(...assistantTimelineItems(group.events));
    return items;
  }

  const historyItems: PagedAssistantHistoryItem[] = [];
  const showAllHistory = runWorkSection.expanded || !runWorkSection.collapsible;
  if (showAllHistory) {
    historyItems.push(
      ...foldedRunWorkTimelineItems(runWorkSection.hiddenGroups, modelChanges),
    );
  }
  historyItems.push(
    ...assistantTimelineItems(group.events.slice(0, anchorIndex)),
  );
  items.push({ kind: "run-work", control: runWorkSection, historyItems });
  const anchorEvent = group.events[anchorIndex];
  if (anchorEvent !== undefined) {
    items.push({
      kind: "run-work-main",
      event: anchorEvent,
    });
  }
  return items;
}

function PagedAssistantTimeline({
  items,
  thread,
  mainActions,
  workHistory = false,
}: {
  items: readonly PagedAssistantTimelineItem[];
  thread: ChatPanelSignals;
  mainActions?: ReactNode;
  workHistory?: boolean;
}) {
  return items.map((item) => {
    if (item.kind === "model-change") {
      return (
        <FoldedModelChangeDivider key={item.eventId} change={item.change} />
      );
    }
    if (item.kind === "run-work") {
      return (
        <div
          key="run-work:history"
          data-chat-run-work-history
          className={CHAT_THREAD_RESPONSE_COMPACT_STACK_CLASS}
        >
          <RunWorkSectionRow
            startTime={item.control.startTime}
            endTime={item.control.endTime}
            stepCount={item.control.stepCount}
            collapsible={item.control.collapsible}
            expanded={item.control.expanded}
            onToggle={item.control.onToggle}
          />
          {item.historyItems.length === 0 ? null : (
            <div
              data-chat-run-work-history-list
              className={cn(
                "ml-2 w-[calc(100%-0.5rem)] border-l border-border/70 pl-[15px]",
                CHAT_THREAD_RESPONSE_COMPACT_STACK_CLASS,
              )}
            >
              <PagedAssistantTimeline
                items={item.historyItems}
                thread={thread}
                workHistory
              />
            </div>
          )}
        </div>
      );
    }
    if (item.kind === "run-work-main") {
      return (
        <div
          key={item.event.id}
          data-chat-run-work-main
          className={CHAT_THREAD_RESPONSE_STACK_CLASS}
        >
          <PagedAssistantEventItem event={item.event} thread={thread} />
          {mainActions}
        </div>
      );
    }
    return (
      <PagedAssistantEventItem
        key={item.event.id}
        event={item.event}
        thread={thread}
        workHistory={workHistory}
      />
    );
  });
}

function PagedRunWorkAssistantContent({
  group,
  thread,
  modelChanges,
  runWorkSection,
  statusRow,
  statusTailEvents,
}: Pick<
  PagedAssistantGroupProps,
  | "group"
  | "thread"
  | "modelChanges"
  | "runWorkSection"
  | "statusRow"
  | "statusTailEvents"
>) {
  const timelineItems = buildPagedAssistantTimeline({
    group: {
      ...group,
      events: group.events.filter((event) => {
        return !statusTailEvents?.includes(event);
      }),
    },
    modelChanges,
    runWorkSection,
  });
  const mainEvent = runWorkSection
    ? group.events.find((event) => {
        return event.id === runWorkSection.anchorEventId;
      })
    : undefined;
  const mainActions =
    mainEvent !== undefined ? (
      <PagedGroupActions
        group={group}
        content={mainEvent.content ?? ""}
        thread={thread}
        shareEvents={[mainEvent]}
        relatedArtifacts={runWorkSection?.remainingArtifactCards}
        embedded
      />
    ) : undefined;

  return (
    <>
      <PagedAssistantTimeline
        items={timelineItems}
        thread={thread}
        mainActions={mainActions}
      />
      {(statusTailEvents?.length ?? 0) > 0 || statusRow !== undefined ? (
        <div
          data-chat-run-status-tail
          className={CHAT_THREAD_RESPONSE_STACK_CLASS}
        >
          {statusTailEvents?.length ? (
            statusTailEvents.map((event) => {
              return (
                <PagedAssistantEventItem
                  key={event.id}
                  event={event}
                  thread={thread}
                />
              );
            })
          ) : statusRow !== undefined ? (
            <RunStatusRowContent thread={thread} statusRow={statusRow} />
          ) : null}
        </div>
      ) : null}
    </>
  );
}

function PagedAssistantGroup({
  group,
  thread,
  modelChanges,
  animateAvatar,
  runWorkSection,
  statusRow,
  statusTailEvents,
}: PagedAssistantGroupProps) {
  const turnOnRef = useSet(thread.locator.turnOnRef$);
  const switches = useLastResolved(featureSwitches$);
  const nameLine = switches?.[FeatureSwitchKey.ChatReplyNameLine] === true;
  const hasRenderableEvent = group.events.some((event) => {
    return isRenderableAssistantEvent(event);
  });
  if (!hasRenderableEvent && !runWorkSection && statusRow === undefined) {
    return null;
  }

  const groupElementId = `chat-event-group-${group.beginEventId}`;
  const runId = firstRunIdForEvents(group.events);
  const fullContent = group.events
    .filter((event) => {
      return (
        event.eventType !== "output.followups" ||
        !parsePresentationDelivery(event.content)
      );
    })
    .map((m) => {
      return m.content;
    })
    .filter(Boolean)
    .join("\n\n");
  const usesRunWorkPresentation =
    runWorkSection !== undefined ||
    statusRow !== undefined ||
    (statusTailEvents?.length ?? 0) > 0;

  return (
    <div
      id={groupElementId}
      ref={turnOnRef}
      data-role="assistant"
      data-chat-run-id={runId}
      data-turn-created-at={group.events[0]?.createdAt}
      className={CHAT_THREAD_ASSISTANT_MESSAGE_GROUP_CLASS}
    >
      <ChatConversationLandingHighlight
        thread={thread}
        eventId={
          runWorkSection?.anchorEventId ??
          group.events.find(isRenderableAssistantEvent)?.id
        }
      />
      <div
        className={
          nameLine
            ? CHAT_THREAD_NAME_LINE_ASSISTANT_MESSAGE_ROW_CLASS
            : CHAT_THREAD_ASSISTANT_MESSAGE_ROW_CLASS
        }
      >
        {nameLine ? (
          <AssistantNameLine />
        ) : (
          <MyOkouAvatarButton
            size={36}
            animated={animateAvatar}
            className="size-7 @[900px]:size-9"
          />
        )}
        <div
          className={cn(
            "relative",
            CHAT_THREAD_RESPONSE_STACK_CLASS,
            !nameLine && CHAT_THREAD_ASSISTANT_RESPONSE_COLUMN_CLASS,
          )}
        >
          {usesRunWorkPresentation ? (
            <PagedRunWorkAssistantContent
              group={group}
              thread={thread}
              modelChanges={modelChanges}
              runWorkSection={runWorkSection}
              statusRow={statusRow}
              statusTailEvents={statusTailEvents}
            />
          ) : (
            <PagedAssistantTimeline
              items={buildPagedAssistantTimeline({
                group,
                modelChanges,
                runWorkSection: undefined,
              })}
              thread={thread}
            />
          )}
          <RunPresentationDeliveryActions thread={thread} runId={runId} />
        </div>
      </div>
      {!usesRunWorkPresentation ? (
        <PagedGroupActions
          group={group}
          content={fullContent}
          thread={thread}
          shareEvents={group.events}
        />
      ) : null}
    </div>
  );
}

function PagedAssistantEventItem({
  event,
  thread,
  workHistory = false,
}: {
  event: EnrichedChatEvent;
  thread: ChatPanelSignals;
  workHistory?: boolean;
}) {
  const error = chatEventDisplayError(event);
  if (error) {
    return (
      <div
        className={cn(
          "min-w-0 text-[0.9375rem] leading-[1.7] [overflow-wrap:anywhere]",
          workHistory && CHAT_THREAD_WORK_HISTORY_TEXT_CLASS,
        )}
        data-chat-scroll-anchor-event-id={event.id}
        data-chat-run-id={event.runId}
      >
        <AssistantErrorContent
          error={error}
          eventId={event.id}
          failureReason={
            event.eventType === "run.failed"
              ? normalizeRunFailureReason(event.failureReason)
              : undefined
          }
          thread={thread}
        />
      </div>
    );
  }

  if (
    (isChatEventContentTextType(event.eventType) && event.content) ||
    hasChatEventBodyContent(event)
  ) {
    return (
      <ChatAssistantMessageBody
        className={cn(
          CHAT_THREAD_RESPONSE_LINE_CLASS,
          CHAT_THREAD_RESPONSE_FLUSH_CLASS,
          workHistory && CHAT_THREAD_WORK_HISTORY_TEXT_CLASS,
        )}
        data-chat-scroll-anchor-event-id={event.id}
        data-chat-run-id={event.runId}
      >
        <MarkdownEventBody
          chatBubble
          className={
            workHistory ? CHAT_THREAD_WORK_HISTORY_MARKDOWN_CLASS : undefined
          }
          tree={event.tree}
          mediaPreview
        />
      </ChatAssistantMessageBody>
    );
  }

  return null;
}

function formatCredits(value: number): string {
  return value.toLocaleString(i18n.resolvedLanguage);
}

function UsageChip({
  usage,
  title,
  ariaLabel,
  open,
  setOpen,
}: {
  usage: ChatEventUsagePayload;
  title: string;
  ariaLabel: string;
  open: boolean;
  setOpen: (open: boolean) => void;
}) {
  const total = formatCredits(usage.totalCredits);
  const catalog = useLastResolved(modelCatalog$);
  const displayRows = buildCreditUsageDisplayRows(
    usage.breakdown.flatMap((kindBreakdown) => {
      return kindBreakdown.providers.map((providerBreakdown) => {
        return {
          kind: kindBreakdown.kind,
          provider: providerBreakdown.provider,
          credits: Math.max(0, providerBreakdown.credits),
        };
      });
    }),
    catalog,
  );

  return (
    <Popover open={open} onOpenChange={setOpen}>
      <PopoverTrigger
        render={
          <button
            type="button"
            className="inline-flex h-7 items-center gap-1 rounded-md px-1.5 text-xs font-medium text-muted-foreground/70 hover:bg-state-hover hover:text-foreground transition-colors duration-150"
            aria-label={`${ariaLabel} ${total}`}
          >
            <Coins size={16} />
            <span>{total}</span>
          </button>
        }
      />
      <PopoverContent side="bottom" align="start" className="w-72 p-3">
        <div className="flex items-center justify-between gap-3 text-sm font-medium">
          <span>{title}</span>
          <span>{total}</span>
        </div>
        <div className="mt-3 flex flex-col gap-1.5">
          {displayRows.map((row) => {
            return (
              <div
                key={row.key}
                className="flex items-center justify-between gap-3 text-xs"
              >
                <span className="min-w-0 truncate text-muted-foreground">
                  {row.label}
                </span>
                <span className="shrink-0 text-foreground">
                  {formatCredits(row.credits)}
                </span>
              </div>
            );
          })}
        </div>
      </PopoverContent>
    </Popover>
  );
}

function RunUsageChip({
  runId,
  thread,
}: {
  runId: string;
  thread: ChatPanelSignals;
}) {
  const { t } = useTranslation();
  const openRunId = useGet(runUsagePopoverOpenRunId$);
  const setOpenRunId = useSet(setRunUsagePopoverOpenRunId$);
  const runUsage = useGet(thread.visibleRunUsageSignals$).find((run) => {
    return run.runId === runId;
  });
  const usage = useLastResolved(runUsage?.usage$ ?? emptyChatRunUsage$);
  if (usage === undefined) {
    return null;
  }

  return (
    <UsageChip
      usage={usage}
      title={t(($) => {
        return $.chat.run.creditUsage;
      })}
      ariaLabel={t(($) => {
        return $.chat.run.creditUsage;
      })}
      open={openRunId === runId}
      setOpen={(open) => {
        setOpenRunId(open ? runId : null);
      }}
    />
  );
}

type RelatedArtifactCard =
  RunWorkSectionControl["remainingArtifactCards"][number];

function relatedArtifactDisplayName(card: RelatedArtifactCard): string {
  const label = card.label?.trim();
  if (label && label !== card.signals.url) {
    return label;
  }
  const { filename, kind, url } = card.signals;
  if (filename !== url || kind !== "html") {
    return filename;
  }
  return URL.canParse(url) ? new URL(url).hostname || filename : filename;
}

function relatedArtifactHost(url: string): string | null {
  return URL.canParse(url) ? new URL(url).hostname || null : null;
}

function RelatedArtifactIcon({ kind }: { readonly kind: ArtifactKind }) {
  const Icon = kind === "image" ? Image : kind === "video" ? Video : File;
  return (
    <span className="flex size-9 shrink-0 items-center justify-center rounded-lg bg-nested-fill text-muted-foreground transition-colors group-hover/artifact:text-foreground">
      <Icon aria-hidden size={16} />
    </span>
  );
}

function RelatedArtifactRow({ card }: { readonly card: RelatedArtifactCard }) {
  const pageSignal = useGet(pageSignal$);
  const { t } = useTranslation();
  const openArtifact = useSet(openMarkdownArtifact$);
  const name = relatedArtifactDisplayName(card);
  const host = relatedArtifactHost(card.signals.url);
  const kind = artifactFallbackSubtitle(
    card.signals.kind,
    card.signals.filename,
  );
  const row = (
    <Button
      type="button"
      variant="quiet"
      className="group/artifact h-auto w-full justify-start gap-3 rounded-xl px-3 py-2.5 text-left font-normal"
      aria-label={t(
        ($) => {
          return $.chat.attachments.previewFile;
        },
        { filename: name },
      )}
      data-chat-run-related-artifact-url={card.signals.url}
      onClick={() => {
        detach(openArtifact(card, pageSignal), Reason.DomCallback);
      }}
    >
      <RelatedArtifactIcon kind={card.signals.kind} />
      <span className="min-w-0 flex-1">
        <span className="block truncate text-sm font-medium text-foreground">
          {name}
        </span>
        <span className="mt-0.5 block truncate text-xs text-muted-foreground">
          {kind}
          {host ? ` · ${host}` : ""}
        </span>
      </span>
      <ChevronRight
        aria-hidden
        size={16}
        className="shrink-0 text-muted-foreground/60"
      />
    </Button>
  );
  const previewAction = <DialogClose render={row} />;
  if (card.signals.kind !== "markdown") {
    return previewAction;
  }
  return (
    <div className="flex min-w-0 items-center gap-1">
      <div className="min-w-0 flex-1">{previewAction}</div>
      <ArtifactDownloadMenu
        ariaLabel={t(($) => {
          return $.artifacts.actions.downloadOptions;
        })}
        previewKind="markdown"
        filename={card.signals.filename}
        showGoogleDriveAction={false}
        url={card.signals.url}
      />
    </div>
  );
}

function RelatedArtifactsDialog({
  cards,
}: {
  readonly cards: RunWorkSectionControl["remainingArtifactCards"];
}) {
  const { t } = useTranslation();
  if (cards.length === 0) {
    return null;
  }
  const title = t(($) => {
    return $.chat.run.relatedArtifacts;
  });
  const formattedCount = formatAppNumber(cards.length);
  const triggerLabel = t(
    ($) => {
      return $.chat.run.relatedArtifactCount;
    },
    {
      count: cards.length,
      formattedCount,
    },
  );
  return (
    <Dialog>
      <TooltipProvider delay={300}>
        <Tooltip>
          <TooltipTrigger
            render={
              <DialogTrigger
                render={
                  <Button
                    type="button"
                    variant="quiet"
                    size="xs"
                    iconSize="sm"
                    className="gap-1.5 px-2 text-xs text-muted-foreground/60 tabular-nums"
                    aria-label={triggerLabel}
                    data-testid="chat-run-related-artifacts-trigger"
                  >
                    <Package />
                    <span>{triggerLabel}</span>
                  </Button>
                }
              />
            }
          />
          <TooltipContent side="bottom">{title}</TooltipContent>
        </Tooltip>
      </TooltipProvider>
      <DialogContent
        aria-describedby={undefined}
        smMaxWidth="xl"
        contentClassName="flex flex-col overflow-hidden gap-0 p-0"
        data-testid="chat-run-related-artifacts-dialog"
      >
        <DialogHeader className="shrink-0 px-5 pb-4 pt-5 pr-12">
          <DialogTitle className="flex items-center gap-2 text-base font-semibold">
            <span>{title}</span>
            <span className="inline-flex min-w-5 items-center justify-center rounded-full bg-gray-50 px-1.5 py-0.5 text-[11px] font-medium tabular-nums text-muted-foreground">
              {formattedCount}
            </span>
          </DialogTitle>
        </DialogHeader>
        <div className="min-h-0 flex-1 overflow-y-auto border-t border-border/60 p-2">
          {cards.map((card) => {
            return <RelatedArtifactRow key={card.signals.url} card={card} />;
          })}
        </div>
      </DialogContent>
    </Dialog>
  );
}

function PagedGroupPrimaryActions({
  firstRunId,
  hasContent,
  showRunUsage,
  thread,
  onCopy,
  onShare,
  shareCopied,
  pdfAction,
  relatedArtifacts,
}: {
  firstRunId: string | undefined;
  hasContent: boolean;
  showRunUsage: boolean;
  thread: ChatPanelSignals;
  onCopy: () => Promise<boolean>;
  onShare: ((audience: SharedThreadAudience) => void) | undefined;
  shareCopied: boolean;
  pdfAction?: ReactNode;
  relatedArtifacts?: RunWorkSectionControl["remainingArtifactCards"];
}) {
  const { t } = useTranslation();
  return (
    <div
      className={cn(
        "flex items-center gap-1",
        // Icon buttons keep their 28px hit target centered around the 16px
        // glyph. Let the target overhang so the visible glyph, not its box,
        // starts on the response column.
        hasContent && "-ml-1.5",
      )}
      data-testid="chat-event-actions"
    >
      {hasContent && (
        <CopyButton
          copyAction={onCopy}
          render={({ onClick, ref }, { copied }) => {
            return (
              <TooltipProvider delay={300}>
                <Tooltip>
                  <TooltipTrigger
                    render={
                      <Button
                        ref={ref}
                        type="button"
                        variant="quiet"
                        size="icon-xs"
                        iconSize="sm"
                        onClick={onClick}
                        className="text-muted-foreground/60"
                        aria-label={t(($) => {
                          return $.chat.actions.copyMessage;
                        })}
                      >
                        {copied ? <Check /> : <Copy />}
                      </Button>
                    }
                  />
                  <TooltipContent side="bottom">
                    {copied
                      ? t(($) => {
                          return $.chat.actions.copied;
                        })
                      : t(($) => {
                          return $.chat.actions.copyMessage;
                        })}
                  </TooltipContent>
                </Tooltip>
              </TooltipProvider>
            );
          }}
        />
      )}
      {onShare && <MessageShareMenu onShare={onShare} copied={shareCopied} />}
      {pdfAction}
      {relatedArtifacts ? (
        <RelatedArtifactsDialog cards={relatedArtifacts} />
      ) : null}
      {showRunUsage && firstRunId && (
        <RunUsageChip runId={firstRunId} thread={thread} />
      )}
    </div>
  );
}

function PagedGroupActions({
  group,
  content,
  thread,
  shareEvents,
  relatedArtifacts,
  embedded = false,
}: {
  group: ChatEventGroup;
  content: string;
  thread: ChatPanelSignals;
  /** The assistant events this action bar shares, with their user prompt. */
  shareEvents: readonly EnrichedChatEvent[];
  relatedArtifacts?: RunWorkSectionControl["remainingArtifactCards"];
  embedded?: boolean;
}) {
  const pageSignal = useGet(pageSignal$);
  const copyEvent = useSet(thread.copyEvent$);
  const shareMessage = useSet(thread.sharing.shareMessage$);
  const copiedMessageEventId = useGet(thread.sharing.copiedMessageEventId$);
  const sharingPhase = useGet(thread.sharing.phase$);
  const switches = useLastResolved(featureSwitches$);
  if (sharingPhase !== "idle") {
    return null;
  }

  const firstRunId = group.events.find((m) => {
    return m.runId;
  })?.runId;
  const hasContent = content.length > 0;

  const handleCopy = () => {
    return copyEvent({ text: content, attachments: [] }, pageSignal);
  };
  // Only persisted output messages can be shared; streaming text has no seqId.
  const persistedMessages = shareEvents.filter(
    (event): event is EnrichedChatEvent & { readonly content: string } => {
      return (
        event.eventType === "output.message" &&
        event.seqId !== undefined &&
        typeof event.content === "string" &&
        event.content.length > 0
      );
    },
  );
  const shareEventIds = persistedMessages.map((event) => {
    return event.id;
  });
  const pdfContents = persistedMessages.map((event) => {
    return event.content;
  });
  const handleShare =
    shareEventIds.length > 0
      ? (audience: SharedThreadAudience) => {
          detach(
            shareMessage(shareEventIds, audience, pageSignal),
            Reason.DomCallback,
            "share chat message",
          );
        }
      : undefined;

  const actions = (
    <div className={CHAT_THREAD_ASSISTANT_MESSAGE_ACTIONS_CLASS}>
      <PagedGroupPrimaryActions
        firstRunId={firstRunId}
        hasContent={hasContent}
        showRunUsage={group.showRunUsage ?? false}
        thread={thread}
        onCopy={handleCopy}
        onShare={handleShare}
        shareCopied={copiedMessageEventId === shareEventIds[0]}
        pdfAction={
          hasContent &&
          handleShare &&
          persistedMessages.every((event) => {
            return event.tree !== undefined;
          }) ? (
            <MessagePdfAction
              key={JSON.stringify([shareEventIds, pdfContents])}
              threadId={thread.threadId}
              eventIds={shareEventIds}
              contents={pdfContents}
              trees={persistedMessages.flatMap((event) => {
                return event.tree ? [event.tree] : [];
              })}
            />
          ) : undefined
        }
        relatedArtifacts={relatedArtifacts}
      />
    </div>
  );
  if (embedded || switches?.[FeatureSwitchKey.ChatReplyNameLine]) {
    return actions;
  }
  return (
    <div className={CHAT_THREAD_ASSISTANT_MESSAGE_ACTIONS_ROW_CLASS}>
      <div className="hidden @[900px]:block" />
      {actions}
    </div>
  );
}
