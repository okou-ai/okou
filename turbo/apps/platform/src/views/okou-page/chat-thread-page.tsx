import {
  readDeviceReceipt,
  type DeviceReceipt,
} from "@okouai/api-contracts/validators/chat-action-input";
import {
  DeviceApprovalMessage,
  type DeviceApprovalSummary,
  useDeviceApprovalSummary,
} from "./device-approval-message.tsx";
import { LocalAgentReference } from "./local-agent-reference.tsx";
import { desktopMenu } from "./desktop-menu.ts";
import { useClosePanel } from "./use-panel-actions.ts";
import { MainTabs } from "./main-tabs.tsx";
import { ThreadPanelHeader } from "./workspace-panel-header.tsx";
import type { ToolPanel } from "../../signals/chat-page/tool-panel.ts";
import {
  useAttachmentLink,
  useOpenAttachmentPreview,
} from "./attachment-link.ts";
import { RunActivity } from "./run-activity.tsx";
import { queueData$ } from "../../signals/queue-page/queue-signals.ts";
import { ThinkingUsageRow } from "./agent-context.tsx";
import {
  chatRunReferenceHash,
  type ChatRunReference,
} from "@okouai/api-contracts/contracts/chat-run-reference";
import { ChatShareHeaderControls } from "./chat-share-selection-controls.tsx";
import {
  ChatComposerFooter,
  ChatPageActions,
  ChatPageLayout,
} from "./chat-page-layout.tsx";
import { DeviceReference } from "./device-reference.tsx";
import { ProjectReference } from "../projects/project-reference.tsx";
import {
  MessageShareMenu,
  SharedThreadAudiencePicker,
  SharedThreadShareMenu,
} from "./shared-thread-share-menu.tsx";
import type { SharedThreadAudience } from "@okouai/api-contracts/contracts/shared-thread-visibility";
import type { SharedThreadVisibilitySignals } from "../../signals/shared-thread-visibility.ts";
import {
  emptyChatRunEstimate$,
  emptyChatRunUsage$,
} from "../../signals/chat-page/chat-run-usage.ts";
import { ExternalSourceMessageAnnotation } from "./external-source-message-annotation.tsx";
import { PayAsYouGoDialog } from "./pay-as-you-go-dialog.tsx";
import { ChatResourcesButton } from "./chat-resources.tsx";
import { ChatPanelEmptyState } from "./chat-panel-empty-state.tsx";
import { isCreateTask } from "./create-template-page.tsx";
import { CapabilityHomeContent } from "./capability-home-page.tsx";
import { ChatHeaderIconButton } from "./chat-header-icon-button.tsx";
import { RunEstimateChip } from "./run-estimate-chip.tsx";
import {
  ExportMessagePdfClick,
  MessagePdfAction,
} from "./message-pdf-action.tsx";
import { VisualizationPreferencesChip } from "./visualization-preferences-chip.tsx";
import type { ThinkingMessage } from "@okouai/api-contracts/contracts/chat-thread-activity-summary";
import { Toolbar } from "@base-ui/react/toolbar";
import { Field } from "@base-ui/react/field";
import type {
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
  fullDateFormat$,
  mediumDateTimeFormat$,
  monthDayTimeFormat$,
  numberFormat$,
  timeFormat$,
  usdFormat$,
  usdWholeFormat$,
  weekdayLongFormat$,
  zonedDateTimeFormat$,
} from "../../signals/locale-formatters.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { rootSignal$ } from "../../signals/root-signal.ts";
import { RefreshButton } from "../components/refresh-button.tsx";
import { hideAppSkeletonOnContentReadyRef$ } from "../../signals/app-skeleton.ts";
import {
  runUsagePopoverOpenRunId$,
  setRunUsagePopoverOpenRunId$,
} from "../../signals/chat-page/run-usage-popover.ts";
import {
  AlertCircle,
  RotateCw,
  Coffee,
  Flag,
  Globe,
  Hand,
  Heart,
  Leaf,
  Lightbulb,
  Plane,
  Smile,
  Trophy,
  Image,
  Video,
  File,
  Copy,
  GitFork,
  Split,
  Check,
  ChartLine,
  SwatchBook,
  ArrowDown,
  ArrowUpRight,
  ChevronDown,
  ChevronRight,
  Link as LinkIcon,
  Coins,
  Loader2,
  Play,
  SmilePlus,
  Package,
  Route,
  Search,
  Clock,
  Hourglass,
  Share2,
  NotepadText,
  SplinePointer,
  Clapperboard,
  type LucideIcon,
} from "lucide-react";
import {
  Panel,
  PanelBody,
  PanelTitle,
  cn,
  getShortcutLabel,
  getShortcutParts,
  Button,
  CopyButton,
  Checkbox,
  Input,
  Skeleton,
  ScrollArea,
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
  TooltipHint,
  ElapsedTime,
  LazySpinner,
  ThinkingMessages,
  buttonVariants,
  inlineReferenceVariants,
  surfaceVariants,
  toggleFilterClassName,
  toggleFilterRestClassName,
} from "@okouai/ui";
import { RUN_ERROR_GUIDANCE } from "@okouai/api-contracts/contracts/errors";
import {
  normalizeRunFailureReason,
  type KnownRunFailureReason,
} from "@okouai/api-contracts/contracts/run-failure-reasons";
import type {
  ChatEventUsagePayload,
  ChatRecommendedFollowup,
  GenerationTemplateRequest,
  FeedbackNotePart,
  UserMessageDocument,
  UserMessagePart,
} from "@okouai/api-contracts/contracts/chat-threads";
import { answerText } from "../../signals/chat-page/chat-question-answer.ts";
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
import type { V2ModelsResponse } from "@okouai/api-contracts/contracts/models";
import {
  userModelDisplayName,
  userModelIconType,
  userModelShortName,
  userModels$,
} from "../../signals/external/user-models.ts";
import {
  emptyAutomationsImg,
  emptyChatImg,
  thinkingBrandMotionImg,
} from "./platform-assets.ts";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  ChatComputersAction,
  ProjectGitAction,
  DesktopChatThreadMoreMenu,
  ChatThreadMutedButton,
} from "./chat-thread-header-actions.tsx";
import { ElicitationActionCard } from "./elicitation-action-card.tsx";
import { Markdown, MarkdownEventBody } from "../components/markdown.tsx";
import {
  mediaQuotes,
  mediaQuoteThumbnailUrl,
  type MediaQuote,
} from "../../lib/media-quote.ts";
import { QuotedMathText } from "../components/math-formula.tsx";
import { i18n } from "../../i18n/index.ts";
import type enUSCommon from "../../i18n/locales/en-US/common.json";
import { artifactFallbackSubtitle } from "./artifact-display.ts";
import { useLoadableSet } from "ccstate-react/experimental";
import { MessageMediaPreview } from "./chat-body-cards.tsx";
import { detach, isAbortError, Reason } from "../../signals/utils.ts";
import {
  ChatConversationLandingHighlight,
  ChatConversationLocator,
} from "./chat-conversation-locator.tsx";
import {
  chatReplyLayout$,
  workflowAsSkills$,
  featureSwitches$,
  workspaceModeEnabled$,
} from "../../signals/external/feature-switch.ts";
import { desktopWorkspaceMode$ } from "../../signals/okou-page/workspace-sidebar-mode.ts";
import { resolveRunDebugUrl } from "../../lib/platform-host.ts";
import { isStandalonePwa } from "../../lib/keyboard-dismiss-gesture.ts";
import {
  captureChatWorkHistoryExpanded,
  captureRecommendedFollowupSelected,
} from "../../lib/posthog.ts";
import { buildCreditUsageDisplayRows } from "../../lib/credit-usage-display.ts";
import { FileAttachmentChip } from "./attachment-chips.tsx";
import { ArtifactDownloadMenu } from "./artifact-actions.tsx";
import { McpMark } from "./components/mcp-mark.tsx";
import type { ArtifactKind } from "../../signals/chat-page/artifact-card-signals.ts";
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
import type { RunWorkSection } from "../../signals/chat-page/run-work-folding.ts";
import {
  idleRunFinished$,
  idleThinkingIndicatorsShown$,
  type ChatThreadRowSignals,
} from "../../signals/chat-page/chat-thread-rows.ts";
import { sameTranscriptLayout } from "../../signals/chat-page/chat-transcript-pages.ts";
import { chatEventRenderKey } from "../../signals/chat-page/chat-event-group-keys.ts";
import {
  chatGroupsForSharing,
  shareableEventFromChatEvent,
  type SharedThreadSelectionPhase,
} from "../../signals/chat-page/chat-thread-sharing.ts";
import { ConnectModal } from "./components/settings/add-connection-dialog.tsx";
import { useConnectorAccountLabel } from "./components/settings/use-connector-account-label.ts";
import {
  CustomConnectorConnectDialog,
  CustomReconnectDialog,
} from "./components/settings/custom-connector-connect-dialog.tsx";
import {
  defaultBuiltinConnectorAccountOptions,
  defaultCustomConnectorAccountOptions,
} from "../../signals/okou-page/settings/connector-account-dialogs.ts";
import { openMarkdownArtifact$ } from "../../signals/okou-page/markdown-artifact-preview.ts";
import type {
  ChatClipboardAttachment,
  ChatClipboardPayload,
} from "../../signals/okou-page/clipboard.ts";
import { toast } from "@okouai/ui/components/ui/sonner";
import type {
  HeaderAutomationSignals,
  HeaderWorkflowAutomationEntry,
} from "../../signals/chat-page/header-automation-menu.ts";
import {
  openQueuePanel$,
  threadToolLocation$,
  openThreadAutomations$,
} from "../../signals/chat-page/panel-coordinator.ts";
import type { ThreadPanelSignals } from "../../signals/chat-page/thread-panel.ts";
import {
  closeChatThreadEmojiMenu$,
  emojiMenu$,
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
  GMAIL_TEXT_FIELD_NAMES,
  WorkflowIntervalField,
  decomposeIntervalSeconds,
  gmailTextFieldLabel,
  localDateTimeInputValue,
  readIntervalSchedule,
  readOnceSchedule,
  gmailMatcherDefaultValue,
  workflowAutomationMatchSummary,
  workflowOccurrenceLabel,
} from "../workflows-page/workflow-shared.tsx";
import {
  WorkflowAutomationCard,
  type WorkflowAutomationCardRow,
} from "../workflows-page/workflow-automation-card.tsx";
import type {
  EnrichedChatEvent,
  ChatEventGroup,
  UserMessageRenderDocument,
  UserMessageRenderPart,
} from "../../signals/chat-page/chat-event.ts";
import type { ChatInputEvent } from "../../signals/chat-page/chat-event-types.ts";
import { retryUserMessage$ } from "../../signals/chat-page/send-raw-event.ts";
import { userMessageDelivery$ } from "../../signals/chat-page/optimistic-chat-events.ts";
import {
  AUTO_SELECTED_MODEL,
  sameSelectedModel,
} from "@okouai/core/auto-run-model";
import type { ChatRunModelSelection } from "../../signals/chat-page/chat-event-state.ts";
import {
  type AssistantErrorRecovery,
  structuredFailureHasActions,
  isBillingRecoveryError,
  isLegacyUsageLimitError,
} from "../../signals/chat-page/assistant-error-recovery.ts";
import { localizedRunError } from "../../lib/run-error.ts";
import { PlainTextWithLinks } from "../components/plain-text-with-links.tsx";
import {
  ChatThreadLinkChip,
  STRUCTURED_INLINE_REFERENCE_CONTAINER_CLASS,
  STRUCTURED_INLINE_REFERENCE_CLASS,
  STRUCTURED_INLINE_LINK_REFERENCE_CLASS,
} from "../components/chat-thread-link-chip.tsx";
import { reportRecommendedFollowupsShown } from "./recommended-followup-source.ts";
import {
  defaultPresentationActions,
  emptyPresentationActions$,
} from "../../signals/chat-page/markdown-artifacts.ts";
import type { PresentationDeliveryAction } from "@okouai/api-contracts/contracts/presentation-delivery";
import {
  canonicalUserMessageFileUrl,
  userMessageFileParts,
} from "../../signals/chat-page/user-message-files.ts";
import type {
  ChatPanelSignals,
  ThinkingIndicators,
} from "../../signals/chat-page/chat-panel-signals.ts";
import { fixedShortcuts } from "@okouai/api-contracts/validators/keyboard-shortcuts";
import {
  ariaShortcut,
  numberedShortcutBinding,
  numberedShortcutModifiers,
} from "../../lib/global-keyboard-shortcuts.ts";
import { CHAT_THREAD_EMOJI_OPTIONS } from "../../signals/chat-page/chat-thread-title.ts";
import {
  chatThreadEmojiActiveCategory$,
  chatThreadEmojiGroups$,
  chatThreadEmojiPendingJump$,
  chatThreadEmojiPreview$,
  chatThreadEmojiQuery$,
  chatThreadEmojiScrollTarget,
  chatThreadEmojiSectionId,
  filterChatThreadEmojiGroups,
  jumpToChatThreadEmojiCategory$,
  setChatThreadEmojiActiveCategory$,
  setChatThreadEmojiPendingJump$,
  setChatThreadEmojiPreview$,
  setChatThreadEmojiQuery$,
  type ChatThreadEmojiItem,
} from "../../signals/chat-page/chat-thread-emoji.ts";
import {
  changeThreadEmoji$,
  openRenameChatThreadDialogForThreadId$,
} from "../../signals/chat-page/chat-thread-rename.ts";
import { ChatComposer, composerMessage } from "./chat-composer.tsx";
import { ComposerCapabilityTray } from "./composer-capability-tray.tsx";
import { RAIL_ITEM_ENTER, railItemEnterDelay } from "./composer-rail.tsx";
import {
  ModelProviderPicker,
  useExplicitModelSelectionChange,
  type ModelProviderSelection,
} from "./components/model-provider-picker.tsx";
import { ChatFeedbackSelection } from "./chat-feedback-selection.tsx";
import {
  ChatResponseFeedbackActions,
  ChatResponseFeedbackDialog,
} from "./chat-response-feedback.tsx";
import { formatSubscriptionUsageReset } from "./subscription-usage-format.ts";
import { SidebarReveal } from "./sidebar.tsx";
import { AvatarFromUrl } from "./sidebar-shared.tsx";
import { OkouMessageAvatar } from "../components/okou-message-avatar.tsx";
import { ProviderIcon } from "./components/settings/provider-icons.tsx";
import { MyOkouAvatarButton } from "./my-okou-avatar-button.tsx";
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
  unloadRightThread$,
  currentRightThread$,
} from "../../signals/chat-page/chat-thread-panes.ts";
import {
  sideChatVisible$,
  type ChatThreadPaneState,
} from "../../signals/chat-page/chat-thread-pane-state.ts";
import { chatListBindings$ } from "../../signals/chat-page/chat-list-bindings.ts";
import { ChatNoticeCard } from "./components/chat-notice-card.tsx";
import { ChatCardDetails } from "./components/chat-card-details.tsx";
import { IconTooltip, IconTooltipButton } from "../components/icon-tooltip.tsx";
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
  CHAT_THREAD_RESPONSE_LINE_HEIGHT_CLASS,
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
import { ShimmerText } from "./shimmer-text.tsx";
import { SCROLL_FADE_Y_END } from "./scroll-fade.ts";
import { assistantName$ } from "../../signals/branding.ts";

type UserMessageAnnotationRenderPart = Extract<
  UserMessageRenderPart,
  { readonly type: "source" | "automation" }
>;

function runModelDisplayName(
  t: TFunction<"common">,
  selection: ChatRunModelSelection,
  models: V2ModelsResponse | undefined,
): string {
  const model = userModelDisplayName(models, selection.selectedModel);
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
  const openAutomationSidebar = useSet(openThreadAutomations$);
  const sidebarTarget = useGet(threadToolLocation$);

  return (
    <ChatHeaderIconButton
      thread={thread}
      icon={<Clock />}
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
        pressed:
          sidebarTarget.threadId === thread.threadId &&
          sidebarTarget.type === "automations",
        onClick: () => {
          openAutomationSidebar(thread.threadId);
        },
      }}
    />
  );
}

export function ChatThreadHeaderTitle({
  thread,
  readOnly = false,
  emptyTitle,
}: {
  thread: ChatPanelSignals;
  readOnly?: boolean;
  emptyTitle?: string;
}) {
  const threadTitle = useGet(thread.threadTitle$)?.trim() ?? "";
  const threadTitleEmoji = useGet(thread.threadTitleEmoji$);
  const threadTitleText = useGet(thread.threadTitleText$);
  const optimisticCreateUnsettled = useGet(thread.optimisticCreateUnsettled$);
  const editable = !readOnly && !optimisticCreateUnsettled;
  const title = readOnly ? threadTitle : threadTitleText || emptyTitle;
  const openRenameChatThreadDialog = useSet(
    openRenameChatThreadDialogForThreadId$,
  );
  const viewSignal = useViewSignal();

  function openRenameDialog(event: ReactMouseEvent<HTMLSpanElement>) {
    event.preventDefault();
    detach(
      openRenameChatThreadDialog(thread.threadId, viewSignal),
      Reason.DomCallback,
    );
  }

  return (
    <div className="flex min-w-0 items-center gap-2">
      {editable && (
        <ChatThreadEmojiMenuButton
          threadId={thread.threadId}
          title={threadTitle}
          emoji={threadTitleEmoji}
        />
      )}
      {title && (
        <PanelTitle
          render={<span />}
          className="text-foreground mac-window:[app-region:no-drag]"
          data-testid="chat-thread-header-title"
          onDoubleClick={editable ? openRenameDialog : undefined}
        >
          {title}
        </PanelTitle>
      )}
    </div>
  );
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

function ChatThreadHeader({ thread }: { thread: ChatPanelSignals }) {
  const side = useGet(currentRightThread$) === thread;
  const unified = useGet(desktopWorkspaceMode$);
  const shareOnly = useGet(workspaceModeEnabled$) && side;
  const close = useSet(unloadRightThread$);
  const { t } = useTranslation();
  const viewSignal = useViewSignal();
  const sharingPhase = useGet(thread.sharing.phase$);
  const startSharing = useSet(thread.sharing.start$);
  if (sharingPhase !== "idle") {
    return <ChatShareHeaderControls sharing={thread.sharing} />;
  }

  return (
    <>
      <div className="flex min-w-0 items-center gap-2 pr-3 mac-window:pr-0">
        {!side && <SidebarReveal />}
        {side ? (
          <ChatThreadHeaderTitle thread={thread} readOnly={shareOnly} />
        ) : (
          <MainTabs>
            <ChatThreadHeaderTitle
              thread={thread}
              emptyTitle={
                unified
                  ? t(($) => {
                      return $.chat.newChat;
                    })
                  : undefined
              }
            />
          </MainTabs>
        )}
        {!shareOnly && (
          <SettledChatThreadActions thread={thread}>
            <ChatThreadMutedButton thread={thread} />
          </SettledChatThreadActions>
        )}
      </div>
      <ChatPageActions onClose={side ? close : undefined}>
        <SettledChatThreadActions thread={thread}>
          <ChatHeaderIconButton
            thread={thread}
            icon={<Share2 />}
            label={t(($) => {
              return $.chat.sharing.start;
            })}
            usage={{
              kind: "action",
              onClick: () => {
                detach(
                  startSharing(viewSignal),
                  Reason.DomCallback,
                  "start shared thread selection",
                );
              },
            }}
          />
          {!shareOnly && (
            <>
              <ChatResourcesButton thread={thread} />
              <ProjectGitAction thread={thread} />
              {!unified && <ChatComputersAction thread={thread} />}
              <DesktopChatThreadMoreMenu thread={thread} />
            </>
          )}
        </SettledChatThreadActions>
      </ChatPageActions>
    </>
  );
}

function useChatThreadEmojiMenuActions(threadId: string) {
  const menu = useGet(emojiMenu$);
  const openChatThreadEmojiMenu = useSet(openChatThreadEmojiMenu$);
  const closeMenu = useSet(closeChatThreadEmojiMenu$);
  const [change, changeEmoji] = useLoadableSet(changeThreadEmoji$);
  const viewSignal = useViewSignal();
  const open = menu?.threadId === threadId;
  function selectEmoji(emoji: string | null) {
    if (open && change.state !== "loading") {
      detach(changeEmoji(threadId, emoji, viewSignal), Reason.DomCallback);
    }
  }
  return {
    open,
    openChatThreadEmojiMenu,
    closeMenu,
    selectEmoji,
    clearEmoji: () => {
      selectEmoji(null);
    },
    busy: change.state === "loading",
  };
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
  const {
    open,
    openChatThreadEmojiMenu,
    closeMenu,
    selectEmoji,
    clearEmoji,
    busy,
  } = useChatThreadEmojiMenuActions(threadId);

  return (
    <Popover
      open={open}
      onOpenChange={(nextOpen) => {
        if (nextOpen) {
          openChatThreadEmojiMenu({ threadId, title });
        } else {
          closeMenu();
        }
      }}
    >
      <TooltipHint
        delay={200}
        role="tooltip"
        side="bottom"
        className="flex flex-col items-center gap-1 py-1.5"
        render={
          <PopoverTrigger
            render={
              <Button
                type="button"
                aria-label={t(($) => {
                  return $.chat.thread.changeIcon;
                })}
                aria-keyshortcuts={ariaShortcut(fixedShortcuts.changeIcon)}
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
                  <SmilePlus aria-hidden="true" />
                )}
              </Button>
            }
          />
        }
      >
        <span>
          {t(($) => {
            return $.chat.thread.icon;
          })}
        </span>
        <kbd className="whitespace-nowrap font-sans text-xs opacity-70">
          {getShortcutLabel(fixedShortcuts.changeIcon)}
        </kbd>
      </TooltipHint>
      <PopoverContent align="start" className="w-80 p-0" aria-busy={busy}>
        <ChatThreadEmojiPicker
          hasEmoji={Boolean(emoji)}
          onSelect={selectEmoji}
          onRemove={clearEmoji}
        />
      </PopoverContent>
    </Popover>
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
  const viewSignal = useViewSignal();
  const query = useGet(chatThreadEmojiQuery$);
  const setQuery = useSet(setChatThreadEmojiQuery$);
  const groups = useLastResolved(chatThreadEmojiGroups$) ?? null;
  const frequentlyUsedEmoji = useFrequentlyUsedEmoji();
  const jumpToCategory = useSet(jumpToChatThreadEmojiCategory$);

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

  return (
    <div className="flex flex-col">
      <ChatThreadEmojiCategoryRail
        categories={categories}
        onSelect={(key) => {
          jumpToCategory(key, viewSignal);
        }}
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
        <span className="text-xs text-muted-foreground">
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
    ? `${formatModifierPrefix(getShortcutParts(numberedShortcutModifiers.threadIcon))} + ${t(
        ($) => {
          return $.chat.shortcuts.number;
        },
      )}`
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
          <span className="text-[11px] text-muted-foreground">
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
            ? getShortcutLabel(
                numberedShortcutBinding({
                  group: "threadIcon",
                  digit: shortcutDigit,
                }),
              )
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
                className="pointer-events-none absolute bottom-0 right-0.5 text-[9px] leading-none text-muted-foreground"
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

interface HeaderAutomationFormats {
  readonly dateTime: Intl.DateTimeFormat;
  readonly time: Intl.DateTimeFormat;
  readonly weekday: Intl.DateTimeFormat;
}

function formatHeaderWorkflowAutomationRun(
  value: string | null,
  dateTimeFormat: Intl.DateTimeFormat,
): string {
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
  return dateTimeFormat.format(date);
}

function formatHeaderWorkflowAutomationNextRun(
  value: string | null,
  dateTimeFormat: Intl.DateTimeFormat,
): string {
  if (!value) {
    return i18n.t(($) => {
      return $.chat.automations.noUpcomingRun;
    });
  }
  return formatHeaderWorkflowAutomationRun(value, dateTimeFormat);
}

function formatHeaderClockTime(
  hour: number,
  minute: number,
  timeFormat: Intl.DateTimeFormat,
): string {
  return timeFormat.format(new Date(2020, 0, 1, hour, minute));
}

function formatHeaderIntervalSeconds(seconds: number): string {
  const { unit, count } = decomposeIntervalSeconds(seconds);
  return i18n.t(
    ($) => {
      return unit === "hour"
        ? $.chat.automations.everyHour
        : unit === "minute"
          ? $.chat.automations.everyMinute
          : $.chat.automations.everySecond;
    },
    { count },
  );
}

function headerCronRuleLabel(
  cronExpression: string,
  sourceTimezone: string,
  displayTimezone: string,
  formats: HeaderAutomationFormats,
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
  const time = formatHeaderClockTime(
    converted.hour,
    converted.minute,
    formats.time,
  );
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
          ? formats.weekday.format(new Date(2020, 0, 5 + weekday))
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
  entry: HeaderWorkflowAutomationEntry,
  formats: HeaderAutomationFormats,
): string {
  const { automation, timezone } = entry;
  if (automation.kind !== "schedule") {
    return entry.summary;
  }
  const schedule = automation.schedule;
  if (schedule.type === "loop") {
    return formatHeaderIntervalSeconds(schedule.intervalSeconds);
  }
  if (schedule.type === "once") {
    const { date, hour, minute } = atTimeInTimezone(schedule.atTime, timezone);
    return i18n.t(
      ($) => {
        return $.chat.automations.onceAt;
      },
      {
        date,
        time: formatHeaderClockTime(hour, minute, formats.time),
      },
    );
  }
  return headerCronRuleLabel(
    schedule.cronExpression,
    schedule.timezone,
    timezone,
    formats,
  );
}

type HeaderGmailNewMessageAutomation = Extract<
  ChatThreadWorkflowAutomation,
  { readonly eventType: "gmail-new-message" }
>;

function headerWorkflowAutomationMatchSummary(
  automation: ChatThreadWorkflowAutomation,
): string | null {
  if (automation.kind !== "event") {
    return null;
  }
  if (automation.eventType === "github-pull-request") {
    return `${automation.eventConfig.repository} · ${automation.eventConfig.action}`;
  }
  const githubValues =
    automation.eventType === "github-workflow-run-completed" ||
    automation.eventType === "github-workflow-job-completed"
      ? automation.eventConfig.filters.conclusions
      : automation.eventType === "github-pull-request-review-submitted"
        ? automation.eventConfig.filters.reviewStates
        : automation.eventType === "github-deployment-status-created"
          ? automation.eventConfig.filters.states
          : automation.eventType === "github-issue-comment-created"
            ? automation.eventConfig.filters.commentPrefixes
            : undefined;
  if (
    automation.eventType === "github-workflow-run-completed" ||
    automation.eventType === "github-workflow-job-completed" ||
    automation.eventType === "github-pull-request-review-submitted" ||
    automation.eventType === "github-deployment-status-created" ||
    automation.eventType === "github-issue-comment-created"
  ) {
    if (githubValues) {
      return githubValues.join(", ");
    }
    const eventType = automation.eventType;
    return i18n.t(($) => {
      return eventType === "github-pull-request-review-submitted"
        ? $.chat.automations.matchSummary.anyReview
        : eventType === "github-deployment-status-created"
          ? $.chat.automations.matchSummary.anyDeploymentState
          : eventType === "github-issue-comment-created"
            ? $.chat.automations.matchSummary.anyComment
            : $.chat.automations.matchSummary.anyResult;
    });
  }
  return workflowAutomationMatchSummary(automation, "chat");
}

function headerWorkflowAutomationRows(
  entry: HeaderWorkflowAutomationEntry,
  formats: HeaderAutomationFormats,
): readonly WorkflowAutomationCardRow[] {
  const { automation } = entry;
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
        automation.kind === "schedule"
          ? i18n.t(($) => {
              return $.chat.automations.schedule;
            })
          : i18n.t(($) => {
              return $.chat.automations.automation;
            }),
      value: headerWorkflowAutomationRule(entry, formats),
    },
    {
      label: i18n.t(($) => {
        return $.chat.automations.lastRun;
      }),
      value:
        automation.kind === "schedule" && automation.lastRunTimeUnknown
          ? i18n.t(($) => {
              return $.workflows.automations.schedule.timeUnknown;
            })
          : formatHeaderWorkflowAutomationRun(
              automation.lastRunAt,
              formats.dateTime,
            ),
    },
  ];
  if (automation.kind === "schedule") {
    if (automation.lastOccurrence) {
      const { triggeredAt } = automation.lastOccurrence;
      rows.push({
        label: i18n.t(($) => {
          return $.workflows.automations.schedule.lastTrigger;
        }),
        value: `${formatHeaderWorkflowAutomationRun(triggeredAt, formats.dateTime)} · ${workflowOccurrenceLabel(automation.lastOccurrence)}`,
      });
    }
    rows.push({
      label: i18n.t(($) => {
        return $.chat.automations.nextRun;
      }),
      value: formatHeaderWorkflowAutomationNextRun(
        automation.nextRunAt,
        formats.dateTime,
      ),
    });
  }
  const matchSummary = headerWorkflowAutomationMatchSummary(automation);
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
  entry,
  headerAutomations,
  threadPanel,
}: {
  entry: HeaderWorkflowAutomationEntry;
  headerAutomations: HeaderAutomationSignals;
  threadPanel: ThreadPanelSignals;
}) {
  const { t } = useTranslation();
  const viewSignal = useViewSignal();
  const editor = useGet(threadPanel.editingAutomation$);
  const closeEditor = useSet(threadPanel.closeEditingAutomation$);
  const setEditingAutomation = useSet(threadPanel.setEditingAutomation$);
  const [runningLoadable, runNow] = useLoadableSet(headerAutomations.runNow$);
  const dateTimeFormat = useGet(mediumDateTimeFormat$);
  const timeFormat = useGet(timeFormat$);
  const weekdayFormat = useGet(weekdayLongFormat$);
  const running = runningLoadable.state === "loading";
  const { automation } = entry;
  const title =
    automation.workflow.displayName?.trim() || automation.workflow.name;
  const rows = headerWorkflowAutomationRows(entry, {
    dateTime: dateTimeFormat,
    time: timeFormat,
    weekday: weekdayFormat,
  });
  const editing = editor?.automation.id === automation.id;
  const editable = editableHeaderAutomation(automation);
  const edited = editing
    ? editableHeaderAutomation(editor.automation)
    : editable;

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
              workflowId: automation.workflow.id,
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
            {!automation.official && editable ? (
              <button
                type="button"
                className="rounded-md px-1 py-1 text-sm font-medium text-muted-foreground underline-offset-4 transition-colors hover:text-foreground hover:underline"
                onClick={() => {
                  setEditingAutomation(automation);
                }}
              >
                {t(($) => {
                  return $.chat.actions.edit;
                })}
              </button>
            ) : null}
            {!automation.official ? (
              <Button
                type="button"
                variant="neutral"
                size="sm"
                className="ml-auto h-8 shrink-0 gap-1.5 rounded-lg px-3 text-xs font-medium"
                disabled={running}
                onClick={() => {
                  detach(
                    runNow(automation.id, viewSignal),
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
      {edited ? (
        <HeaderAutomationEditDialog
          automation={edited}
          headerAutomations={headerAutomations}
          displayTimezone={entry.timezone}
          open={editing}
          onOpenChange={(open) => {
            if (open) {
              setEditingAutomation(automation);
            } else {
              closeEditor(editor);
            }
          }}
        />
      ) : null}
    </div>
  );
}

function editableHeaderAutomation(automation: ChatThreadWorkflowAutomation) {
  return automation.kind === "schedule" ||
    automation.eventType === "gmail-new-message" ||
    automation.eventType === "gmail-label-applied"
    ? automation
    : null;
}

interface HeaderAutomationEditorProps {
  readonly automation: NonNullable<ReturnType<typeof editableHeaderAutomation>>;
  readonly headerAutomations: HeaderAutomationSignals;
  readonly displayTimezone: string;
}

function HeaderAutomationEditDialog({
  open,
  onOpenChange,
  ...props
}: HeaderAutomationEditorProps & {
  readonly open: boolean;
  readonly onOpenChange: (open: boolean) => void;
}) {
  const { automation } = props;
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
        <HeaderAutomationEditForm
          {...props}
          onCancel={() => {
            onOpenChange(false);
          }}
        />
      </DialogContent>
    </Dialog>
  );
}

function scheduleFromHeaderAutomationForm(
  automation: Extract<ChatThreadWorkflowAutomation, { kind: "schedule" }>,
  form: FormData,
): WorkflowSchedule | null {
  const schedule = automation.schedule;
  if (schedule.type === "loop") {
    return readIntervalSchedule(form);
  }
  if (schedule.type === "once") {
    return readOnceSchedule(form, schedule.timezone);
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

function HeaderAutomationEditForm({
  automation,
  headerAutomations,
  displayTimezone,
  onCancel,
}: HeaderAutomationEditorProps & { readonly onCancel: () => void }) {
  const { t } = useTranslation();
  const viewSignal = useViewSignal();
  const [loadable, updateAutomation] = useLoadableSet(headerAutomations.save$);
  const saving = loadable.state === "loading";
  return (
    <>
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
      <form
        className="flex flex-col gap-4"
        onSubmit={(event) => {
          event.preventDefault();
          const form = new FormData(event.currentTarget);
          const automationId = automation.id;
          if (automation.kind === "schedule") {
            const schedule = scheduleFromHeaderAutomationForm(automation, form);
            if (schedule) {
              detach(
                updateAutomation({ automationId, schedule }, viewSignal),
                Reason.DomCallback,
                "update header workflow schedule automation",
              );
            }
            return;
          }
          const label = automation.eventType === "gmail-label-applied";
          const eventConfig = label
            ? buildGmailLabelAppliedEventConfig(form)
            : buildGmailNewMessageEventConfig(form, automation.eventConfig);
          if (eventConfig) {
            detach(
              updateAutomation({ automationId, eventConfig }, viewSignal),
              Reason.DomCallback,
              label
                ? "update header workflow Gmail label automation"
                : "update header workflow Gmail automation",
            );
          }
        }}
      >
        {automation.kind === "schedule" ? (
          <HeaderScheduleFields
            schedule={automation.schedule}
            saving={saving}
            displayTimezone={displayTimezone}
          />
        ) : automation.eventType === "gmail-new-message" ? (
          <>
            <HeaderGmailThreadIdFields
              threadId={automation.eventConfig.threadId}
              disabled={saving}
            />
            <HeaderGmailTextMatcherFields
              eventConfig={automation.eventConfig}
              disabled={saving}
            />
          </>
        ) : (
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
        )}
        <HeaderAutomationEditFooter saving={saving} onCancel={onCancel} />
      </form>
    </>
  );
}

function HeaderScheduleFields({
  schedule,
  saving,
  displayTimezone,
}: {
  readonly schedule: WorkflowSchedule;
  readonly saving: boolean;
  readonly displayTimezone: string;
}) {
  const { t } = useTranslation();
  if (schedule.type === "loop") {
    return (
      <WorkflowIntervalField
        label={t(($) => {
          return $.chat.automations.every;
        })}
        disabled={saving}
        defaultIntervalSeconds={schedule.intervalSeconds}
      />
    );
  }
  const once = schedule.type === "once";
  const label = t(($) => {
    return once ? $.chat.automations.runAt : $.chat.automations.cronExpression;
  });
  return (
    <label className="flex flex-col gap-1 text-xs text-muted-foreground">
      {label}
      <Input
        name={once ? "atTime" : "cronExpression"}
        aria-label={label}
        type={once ? "datetime-local" : undefined}
        defaultValue={
          once
            ? localDateTimeInputValue(schedule.atTime)
            : schedule.cronExpression
        }
        disabled={saving}
      />
      <span>
        {t(
          ($) => {
            return once
              ? $.chat.automations.displaysIn
              : $.chat.automations.runsIn;
          },
          { timezone: once ? displayTimezone : schedule.timezone },
        )}
      </span>
    </label>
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

const HEADER_GMAIL_MATCHER_INPUTS = [
  { key: "contains", suffix: "Contains" },
  { key: "containsAny", suffix: "ContainsAny" },
  { key: "doesNotContain", suffix: "DoesNotContain" },
] as const;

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
      {GMAIL_TEXT_FIELD_NAMES.map((field) => {
        const chatLabel = gmailTextFieldLabel(field, true);
        return (
          <div key={field} className="grid grid-cols-3 gap-2">
            {HEADER_GMAIL_MATCHER_INPUTS.map(({ key, suffix }) => {
              const label = t(
                ($) => {
                  return key === "contains"
                    ? $.chat.automations.gmail.contains
                    : key === "containsAny"
                      ? $.chat.automations.gmail.containsAny
                      : $.chat.automations.gmail.doesNotContain;
                },
                { field: chatLabel },
              );
              return (
                <Input
                  key={key}
                  name={`${field}${suffix}`}
                  aria-label={label}
                  defaultValue={gmailMatcherDefaultValue(
                    eventConfig,
                    field,
                    key,
                  )}
                  disabled={disabled}
                  placeholder={label}
                />
              );
            })}
          </div>
        );
      })}
    </div>
  );
}

function HeaderAutomationSidebar({
  thread,
  onClose,
}: {
  thread: ToolPanel;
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
    <Panel
      aria-label={t(($) => {
        return $.chat.automations.title;
      })}
      data-testid="automation-sidebar"
    >
      <ThreadPanelHeader
        title={t(($) => {
          return $.chat.automations.title;
        })}
        closeLabel={t(($) => {
          return $.chat.automations.close;
        })}
        onClose={onClose}
      />
      <PanelBody
        className="px-4 py-4"
        contentClassName={isEmpty && !loading ? "grid" : undefined}
      >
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
            className="min-h-full justify-center px-6"
          />
        ) : (
          <div className="grid gap-3">
            {workflowAutomations.map((entry) => {
              return (
                <HeaderWorkflowAutomationCard
                  key={entry.automation.id}
                  entry={entry}
                  headerAutomations={thread.headerAutomations}
                  threadPanel={thread.panel}
                />
              );
            })}
          </div>
        )}
      </PanelBody>
    </Panel>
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

const chatPaneClassName = "flex-1 bg-transparent focus:outline-none";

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
    <Panel
      render={<section />}
      aria-label={t(($) => {
        return $.chat.thread.ariaLabel;
      })}
      className={chatPaneClassName}
      data-chat-thread-container-id={thread.threadId}
      ref={setContainerRef}
      tabIndex={-1}
    >
      <ChatResponseFeedbackDialog signals={thread.responseFeedback}>
        <ChatThreadContent thread={thread} isMain={isMain} />
      </ChatResponseFeedbackDialog>
      {isMain ? <ChatThreadAppSkeletonHandoff thread={thread} /> : null}
    </Panel>
  );
}

function ChatThreadPane({
  isMain,
  pane,
}: {
  isMain?: boolean;
  pane: ChatThreadPaneState;
}) {
  const { t } = useTranslation();
  const close = useSet(unloadRightThread$);
  if (pane?.kind === "thread") {
    return (
      <ChatThread
        key={pane.thread.threadId}
        isMain={isMain}
        thread={pane.thread}
      />
    );
  }

  // Keep the window controls available without displaying a previous chat.
  const title = t(($) => {
    return $.chat.thread.ariaLabel;
  });
  return (
    <Panel
      render={<section />}
      aria-label={title}
      aria-busy={!pane}
      className={chatPaneClassName}
      data-chat-thread-container-id={pane?.threadId}
      tabIndex={-1}
    >
      {!isMain && <ThreadPanelHeader title={title} onClose={close} />}
      {pane && <ChatThreadNotFound isMain={isMain} />}
    </Panel>
  );
}

export function SideChatPanel() {
  const pane = useGet(currentRightPane$);
  const current = useGet(sideChatVisible$);
  return <ChatThreadPane pane={current ? pane : null} />;
}

export function ThreadAutomationsSidebarSlot({
  thread,
}: {
  thread: ToolPanel;
}) {
  const close = useClosePanel(thread.panel.close$);
  return <HeaderAutomationSidebar thread={thread} onClose={close} />;
}

export function ChatThreadPage() {
  const leftPane = useGet(currentLeftPane$);
  const setKeyboardScrollRoot = useSet(useGet(chatListBindings$).keyboardRoot$);
  return (
    <>
      <div
        ref={setKeyboardScrollRoot}
        className="flex w-full flex-1 min-w-0 min-h-0 bg-transparent"
      >
        {leftPane && <ChatThreadPane isMain pane={leftPane} />}
      </div>
      <ChatConnectorActionConnectModal />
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
function useRunStatusRow(
  thread: ChatPanelSignals | undefined,
): RunStatusRow | undefined {
  // Before the first result, or when the summary request fails, show the
  // default thinking row. A resolved false means the thread is idle.
  const thinkingIndicatorsShown =
    useLastResolved(
      thread?.thinkingIndicatorsShown$ ?? idleThinkingIndicatorsShown$,
    ) ?? true;
  const runFinished = useGet(thread?.runFinished$ ?? idleRunFinished$);
  if (!thread) {
    return undefined;
  }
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
  const layout = useGet(thread.transcriptPages.layout$, {
    equalityFn: sameTranscriptLayout,
  });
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
  if (!useEmptyThreadReady(thread)) {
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
  const runningSelection = useGet(thread.composer.model.runningModelSelection$);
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
  const models = useLastResolved(userModels$);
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
      { model: runModelDisplayName(t, selectedRunSelection, models) },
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
        model: runModelDisplayName(t, selectedRunSelection, models),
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
  runId: string | undefined,
  expanded: boolean,
  onToggle: (key: string) => void,
): RunWorkSectionControl | undefined {
  if (section === null) {
    return undefined;
  }
  const { key, ...control } = section;
  return {
    ...control,
    runId,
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

// The row owns its model and folded work state. The list renders for added,
// removed or reordered rows.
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
    statusTailCount,
    stackFirstOnPrevious,
    holdsStatusRow,
    animateAvatar,
    dateDividers,
    modelChanges,
  } = useGet(row.model$);
  const runWorkExpanded = useGet(row.runWorkExpanded$);
  const toggleRunWorkExpanded = useSet(row.toggleRunWorkExpanded$);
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
          firstRunIdForEvents(group.events),
          runWorkExpanded,
          toggleRunWorkExpanded,
        )}
        holdsStatusRow={holdsStatusRow}
        statusTailEvents={
          statusTailCount ? group.events.slice(-statusTailCount) : undefined
        }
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
  "min-w-0 max-w-full shrink-0 break-words font-serif text-sm leading-5 italic text-muted-foreground";
const RUN_SECTION_ROW_CLASS =
  "grid grid-cols-1 transcript-wide:grid-cols-[36px_minmax(0,1fr)] transcript-wide:gap-2.5 transcript-wide:-ml-[46px] transcript-wide:items-start";

function ChatThreadDateDivider({ divider }: { divider: ChatDateDivider }) {
  const fullDateFormat = useGet(fullDateFormat$);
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
        title={fullDateFormat.format(new Date(divider.createdAt))}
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
  const { avatarColumn } = useGet(chatReplyLayout$);
  return (
    <div
      role={announce ? "status" : undefined}
      aria-live={announce ? "polite" : undefined}
      className={avatarColumn ? RUN_SECTION_ROW_CLASS : undefined}
    >
      {avatarColumn && <div className="hidden transcript-wide:block" />}
      <div className="min-w-0">
        <RunSectionDivider label={label} labelPosition="right" />
      </div>
    </div>
  );
}

function ModelChangeDividerRow({ change }: { change: RunModelChange }) {
  const { t } = useTranslation();
  const models = useLastResolved(userModels$);
  return <RunSectionDividerRow label={modelChangeLabel(t, change, models)} />;
}

function modelChangeLabel(
  t: TFunction<"common">,
  change: RunModelChange,
  models: V2ModelsResponse | undefined,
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
        { model: runModelDisplayName(t, change.selection, models) },
      )
    : change.enabled
      ? t(($) => {
          return $.chat.run.fastModeOn;
        })
      : t(($) => {
          return $.chat.run.fastModeOff;
        });
}

function ModelWorkSectionRow({
  model,
  section,
}: {
  model: string;
  section: RunWorkSectionControl;
}) {
  const models = useLastResolved(userModels$);
  const iconType = userModelIconType(models, model);
  return (
    <RunWorkSectionRow
      {...section}
      modelName={userModelShortName(models, model)}
      modelIcon={
        iconType && iconType !== "built-in" ? (
          <span
            role="img"
            aria-label={userModelDisplayName(models, model)}
            className="inline-flex"
          >
            <ProviderIcon type={iconType} className="size-4" />
          </span>
        ) : undefined
      }
    />
  );
}

function RunWorkSectionRow({
  modelName,
  modelIcon,
  startTime,
  endTime,
  stepCount,
  expanded,
  onToggle,
}: RunWorkSectionControl & {
  modelName?: string;
  modelIcon?: ReactNode;
}) {
  const collapsible = stepCount > 0;
  const showModel = modelName !== undefined;
  const { t } = useTranslation();
  const numberFormat = useGet(numberFormat$);
  const content = (
    <>
      <span className={CHAT_THREAD_RESPONSE_LEADING_ICON_CLASS}>
        {modelIcon ?? <Hourglass aria-hidden />}
      </span>
      <span
        className={cn(
          "min-w-0",
          showModel
            ? "text-left text-balance whitespace-normal [overflow-wrap:anywhere]"
            : "inline-flex items-center gap-1",
          CHAT_THREAD_RESPONSE_SUPPORTING_TEXT_CLASS,
        )}
      >
        <ElapsedTime
          className="tabular-nums"
          startTime={startTime}
          endTime={endTime}
        >
          {(elapsedTime) => {
            const duration = formatCompactDuration(
              Math.max(1, Math.round(elapsedTime / 1000)),
            );
            const working = endTime === undefined;
            if (showModel) {
              return t(
                ($) => {
                  return working
                    ? $.chat.run.modelWorkingFor
                    : $.chat.run.modelWorkedFor;
                },
                { model: modelName, duration },
              );
            }
            return t(
              ($) => {
                return working ? $.chat.run.workingFor : $.chat.run.workedFor;
              },
              { duration },
            );
          }}
        </ElapsedTime>
        {collapsible ? (
          <span className={showModel ? "whitespace-nowrap" : "contents"}>
            <span aria-hidden className={showModel ? "mx-1" : undefined}>
              ·
            </span>
            <span>
              {t(
                ($) => {
                  return $.activity.events.steps;
                },
                {
                  count: stepCount,
                  formattedCount: numberFormat.format(stepCount),
                },
              )}
            </span>
          </span>
        ) : null}
      </span>
      {collapsible ? (
        <ChevronRight
          aria-hidden
          size={16}
          className={cn(
            "ml-1 shrink-0 text-muted-foreground transition-transform",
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
          // otherwise the icon sits flush against the left edge while the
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
  const scrollContainerOnRef = useSet(thread.scrollContainerOnRef$);
  const loadEarlierGroupsAfterScroll = useSet(
    thread.loadEarlierGroupsAfterScroll$,
  );
  const viewSignal = useViewSignal();
  const standalonePwa = isStandalonePwa();

  const handleScroll = () => {
    detach(loadEarlierGroupsAfterScroll(viewSignal), Reason.DomCallback);
  };

  // This scroll area isolates its local overlays. The masked viewport contains
  // transcript layers; the later skeleton and locator use DOM paint order.
  // Raise only scroll-to-bottom above the expanded locator's hit area, which
  // can overlap the button in narrow split panes.
  return (
    <ScrollArea.Root className="flex-1 min-h-0 isolate">
      <ScrollArea.Viewport
        ref={scrollContainerOnRef}
        data-scroll-container
        tabIndex={-1}
        onScroll={handleScroll}
        className={cn(
          "absolute inset-0",
          SCROLL_FADE_Y_END,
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

function ChatThreadNotFound({ isMain }: { isMain?: boolean }) {
  const { t } = useTranslation();
  const desktop = useGet(desktopWorkspaceMode$);
  const message = (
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
  if (!desktop || !isMain) {
    return message;
  }
  return (
    <ChatPageLayout
      header={
        <>
          <SidebarReveal />
          <MainTabs />
          <ChatPageActions>{null}</ChatPageActions>
        </>
      }
      footer={null}
    >
      {message}
    </ChatPageLayout>
  );
}

export function ChatThreadFeedbackSlot({
  thread,
}: {
  thread: ChatPanelSignals;
}) {
  const sharingPhase = useGet(thread.sharing.phase$);
  if (sharingPhase !== "idle") {
    return null;
  }
  return <ChatFeedbackSelection feedback={thread.feedback} />;
}

function ChatThreadContent({
  thread,
  isMain,
}: {
  thread: ChatPanelSignals;
  isMain?: boolean;
}) {
  const exists = useGet(thread.threadExists$);
  const ready = useGet(thread.initialEventsReady$);
  const events = useLoadable(thread.initialEventsRequest$);
  const contentReady = useSet(hideAppSkeletonOnContentReadyRef$);
  const { t } = useTranslation();
  if (!exists) {
    return <ChatThreadNotFound isMain={isMain} />;
  }
  // Rows can be ready before the read receipt checks thread indicators.
  // A workspace switch also cancels the old archive while the new draft loads.
  if (!ready && events.state === "hasError" && !isAbortError(events.error)) {
    return (
      <main
        ref={contentReady}
        role="alert"
        className="flex min-h-0 flex-1 flex-col items-center justify-center gap-3 px-6 text-center"
      >
        <h1 className="text-lg font-semibold">
          {t(($) => {
            return $.global.errors.loadFailed;
          })}
        </h1>
        <RefreshButton />
      </main>
    );
  }

  return <ChatThreadBody thread={thread} />;
}

function useEmptyThreadReady(thread: ChatPanelSignals) {
  const ready = useGet(thread.initialEventsReady$);
  const hasEvents = useGet(thread.hasEvents$);
  return ready && !hasEvents;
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
  const menu = useGet(thread.composer.taskChips.home.menuTask$);
  if (empty && sharingPhase === "idle") {
    return <CapabilityHomeContent signals={thread.composer} />;
  }
  // Keep the transcript mounted at its reading position while the catalog
  // occupies the same space. The composer below remains the thread's own.
  const browsing = isCreateTask(menu);
  return (
    <div
      className={
        browsing ? "relative flex min-h-0 flex-1 flex-col" : "contents"
      }
    >
      <div
        inert={browsing}
        className={
          browsing ? "invisible flex min-h-0 flex-1 flex-col" : "contents"
        }
      >
        {children}
      </div>
      {browsing && (
        <div className="absolute inset-0 flex flex-col">
          <CapabilityHomeContent signals={thread.composer} />
        </div>
      )}
    </div>
  );
}

function ChatThreadBody({ thread }: { thread: ChatPanelSignals }) {
  return (
    <>
      <ChatPageLayout
        divided
        header={<ChatThreadHeader thread={thread} />}
        footer={<ChatThreadBottomBar thread={thread} />}
      >
        <ChatThreadMainContent thread={thread}>
          <ChatThreadEventsPane thread={thread} />
          <RunActivity thread={thread} />
        </ChatThreadMainContent>
      </ChatPageLayout>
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
          <SharedThreadShareMenu session={visibility} showLabel />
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
  const viewSignal = useViewSignal();
  return (
    <Button
      onClick={() => {
        detach(copy(viewSignal), Reason.DomCallback, "copy shared thread link");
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
  const viewSignal = useViewSignal();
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
              onChange={changeAudience}
            />
            <Button
              disabled={selectedCount === 0 || creating}
              onClick={() => {
                detach(
                  createSharedThread(viewSignal),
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

function ChatThreadBottomBar({
  thread,
}: {
  readonly thread: ChatPanelSignals;
}) {
  const phase = useGet(thread.sharing.phase$);
  if (phase === "idle") {
    return <ChatThreadComposer thread={thread} />;
  }
  return <ChatShareFooter thread={thread} />;
}

function ScrollToBottomButton({ thread }: { thread: ChatPanelSignals }) {
  const { t } = useTranslation();
  const awayFromBottom = useGet(thread.awayFromBottom$);
  const scrollToBottom = useSet(thread.scrollToBottom$);
  const viewSignal = useViewSignal();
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
        detach(scrollToBottom(viewSignal), Reason.DomCallback);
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

/**
 * Delivered-deck chips wear the filter pill's frame (hairline, muted ink that
 * reaches full ink on hover) so they sit below the reply instead of out-weighing
 * it, and rise 36px on a coarse pointer.
 */
const PRESENTATION_ACTION_CHIP_CLASS = cn(
  toggleFilterClassName,
  toggleFilterRestClassName,
  "max-w-full pointer-coarse:h-9 active:bg-state-pressed [&_svg]:size-4 [&_svg]:shrink-0",
);
const PRESENTATION_ACTION_ROW_CLASS =
  "col-start-1 row-start-1 flex flex-wrap gap-2";
const PRESENTATION_ACTION_ICONS = {
  animation: SplinePointer,
  notes: NotepadText,
  video: Clapperboard,
} satisfies Record<PresentationDeliveryAction, LucideIcon>;

function PresentationSuggestions({
  thread,
  eventId,
  actions,
}: {
  readonly thread: ChatPanelSignals;
  readonly eventId: string;
  readonly actions: readonly PresentationDeliveryAction[] | undefined;
}) {
  const { t } = useTranslation();
  const selectOrAppendComposerText = useSet(
    thread.composer.editor.selectOrAppendText$,
  );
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
  return (
    // The default set stays mounted, invisible, in the same grid cell as the
    // real chips: the row is as tall as the largest possible result from its
    // first frame, so inspection resolving never moves the thread or tucks the
    // last chip under the composer's fade, whatever it returns.
    <div className="grid">
      <div
        aria-hidden="true"
        className={cn(PRESENTATION_ACTION_ROW_CLASS, "invisible")}
      >
        {defaultPresentationActions.map((action) => {
          const Icon = PRESENTATION_ACTION_ICONS[action];
          return (
            <span key={action} className={PRESENTATION_ACTION_CHIP_CLASS}>
              <Icon aria-hidden />
              <span className="min-w-0 truncate leading-5">
                {labels[action]}
              </span>
            </span>
          );
        })}
      </div>
      {actions ? (
        <PresentationSuggestionChips
          thread={thread}
          eventId={eventId}
          actions={actions}
          labels={labels}
          onSelect={(prompt) => {
            selectOrAppendComposerText(prompt, { landed: true });
          }}
        />
      ) : null}
    </div>
  );
}

function PresentationSuggestionChips({
  thread,
  eventId,
  actions,
  labels,
  onSelect,
}: {
  readonly thread: ChatPanelSignals;
  readonly eventId: string;
  readonly actions: readonly PresentationDeliveryAction[];
  readonly labels: Readonly<Record<PresentationDeliveryAction, string>>;
  readonly onSelect: (prompt: string) => void;
}) {
  const { t } = useTranslation();
  const prompts = {
    ...labels,
    video: t(($) => {
      return $.chat.presentationActions.videoPrompt;
    }),
  };
  const followups = actions.map((action): ChatRecommendedFollowup => {
    return { kind: "talk", prompt: prompts[action] };
  });
  return (
    <div
      role="group"
      aria-label={t(($) => {
        return $.chat.run.keepGoing;
      })}
      className={PRESENTATION_ACTION_ROW_CLASS}
      ref={(element) => {
        reportRecommendedFollowupsShown(
          element,
          { eventId, followups },
          thread.threadId,
          "presentation-actions",
          actions,
        );
      }}
    >
      {actions.map((action, index) => {
        const Icon = PRESENTATION_ACTION_ICONS[action];
        return (
          <button
            key={action}
            type="button"
            className={cn(PRESENTATION_ACTION_CHIP_CLASS, RAIL_ITEM_ENTER)}
            style={{ animationDelay: railItemEnterDelay(index) }}
            onClick={() => {
              captureRecommendedFollowupSelected({
                threadId: thread.threadId,
                messageId: eventId,
                layout: "presentation-actions",
                followupIndex: index,
                followupCount: actions.length,
                followup: { kind: "talk" },
                presentationAction: action,
              });
              onSelect(prompts[action]);
            }}
          >
            <Icon aria-hidden />
            <span className="min-w-0 truncate leading-5">{labels[action]}</span>
          </button>
        );
      })}
    </div>
  );
}

function ThreadComposerCapabilityTray({
  thread,
}: {
  thread: ChatPanelSignals;
}) {
  const menu = useGet(thread.composer.taskChips.home.menuTask$);
  return useEmptyThreadReady(thread) || isCreateTask(menu) ? null : (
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
  const { avatarColumn } = useGet(chatReplyLayout$);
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
          avatarColumn
            ? CHAT_THREAD_ASSISTANT_MESSAGE_ROW_CLASS
            : CHAT_THREAD_NAME_LINE_ASSISTANT_MESSAGE_ROW_CLASS
        }
      >
        {avatarColumn ? (
          <Skeleton
            className={cn(
              REPLY_AVATAR_SIZE_CLASS,
              "shrink-0 transcript-wide:mt-0.5 rounded-xl",
            )}
          />
        ) : (
          <div className={CHAT_THREAD_ASSISTANT_NAME_LINE_CLASS}>
            <Skeleton className="size-7 shrink-0 rounded-lg" />
            <Skeleton className="h-3 w-16 rounded-lg" />
          </div>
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

function ComputerQueueLabel() {
  const { t } = useTranslation();
  const usage = useLastResolved(queueData$)?.concurrency;
  const openQueuePanel = useSet(openQueuePanel$);
  const full = usage && usage.limit > 0 && usage.available === 0;
  return (
    <p
      className={cn(
        CHAT_THREAD_RESPONSE_SUPPORTING_TEXT_CLASS,
        "flex min-w-0 items-center gap-1",
      )}
    >
      <ShimmerText as="span" className="flex-initial">
        {t(($) => {
          return full ? $.computers.busy : $.computers.waiting;
        })}
      </ShimmerText>
      <span aria-hidden>·</span>
      <button
        type="button"
        onClick={() => {
          openQueuePanel();
        }}
        className="shrink-0 underline underline-offset-2"
      >
        {t(($) => {
          return $.computers.members;
        })}
      </button>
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
  if (isQueued) {
    return <ComputerQueueLabel />;
  }
  return (
    <ShimmerText
      as="span"
      className={cn(CHAT_THREAD_RESPONSE_SUPPORTING_TEXT_CLASS, "flex-initial")}
    >
      {serverThinkingLabel ? (
        <ThinkingMessages
          key={serverThinkingLabel.id}
          messages={serverThinkingLabel.messages.map(({ id, text }) => {
            return { id, text: text.replace(/[.。…]+$/u, "") + "..." };
          })}
          fallback={thinkingLabel}
          intervalMs={5000}
        />
      ) : (
        thinkingLabel
      )}
    </ShimmerText>
  );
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
  thread,
  isQueued,
  thinkingLabel,
  serverThinkingLabel,
}: {
  thread: ChatPanelSignals;
  isQueued: boolean;
  thinkingLabel: string;
  serverThinkingLabel?: ServerThinkingLabel;
}) {
  const className = cn(
    CHAT_THREAD_RESPONSE_LINE_CLASS,
    "flex w-full items-center gap-0 py-0 text-start",
  );
  const content = (
    <>
      <span className={CHAT_THREAD_RESPONSE_LEADING_ICON_CLASS}>
        <ThinkingLoader />
      </span>
      <ThinkingLabel
        isQueued={isQueued}
        thinkingLabel={thinkingLabel}
        serverThinkingLabel={serverThinkingLabel}
      />
    </>
  );
  return isQueued ? (
    <div className={className}>{content}</div>
  ) : (
    <ThinkingUsageRow className={className} activity={thread.agentActivity}>
      {content}
    </ThinkingUsageRow>
  );
}

function RunStatusRowContent({
  thread,
  statusRow,
  finalEvent,
}: {
  thread: ChatPanelSignals;
  statusRow: RunStatusRow;
  finalEvent: EnrichedChatEvent | undefined;
}) {
  return statusRow === "finished" ? (
    <FinishedStatusRow thread={thread} finalEvent={finalEvent} />
  ) : (
    <ThinkingIndicatorRow thread={thread} />
  );
}

function ThinkingIndicatorRow({ thread }: { thread: ChatPanelSignals }) {
  const thinkingLabel = useGet(thread.thinkingPhrase$);
  // Before the first result, or when the summary request fails, show the
  // default thinking label.
  const indicators =
    useLastResolved(thread.agentActivity.summary$) ??
    DEFAULT_THINKING_INDICATORS;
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
        thread={thread}
        isQueued={isQueued}
        thinkingLabel={thinkingLabel}
        serverThinkingLabel={serverThinkingLabel}
      />
    </div>
  );
}

function FinishedStatusRow({
  thread,
  finalEvent,
}: {
  thread: ChatPanelSignals;
  finalEvent: EnrichedChatEvent | undefined;
}) {
  const sharingPhase = useGet(thread.sharing.phase$);
  const presentationActions$ = finalEvent?.tree?.data?.presentationActions$;
  const showPresentationActions =
    sharingPhase === "idle" && presentationActions$ !== undefined;
  const presentationActionsLoadable = useLoadable(
    showPresentationActions ? presentationActions$ : emptyPresentationActions$,
  );
  const presentationActions =
    presentationActionsLoadable.state === "hasData"
      ? presentationActionsLoadable.data
      : presentationActionsLoadable.state === "hasError"
        ? defaultPresentationActions
        : undefined;
  return (
    // Completed content also mounts when reopening a historical thread. Keep it
    // opaque so the PWA page-transition snapshot and the live page agree.
    <div data-role="assistant-thinking" className="min-w-0">
      <FinishedRunRow
        thread={thread}
        presentationEventId={
          showPresentationActions ? finalEvent?.id : undefined
        }
        presentationActions={presentationActions}
      />
    </div>
  );
}

function FinishedRunRow({
  thread,
  presentationEventId,
  presentationActions,
}: {
  thread: ChatPanelSignals;
  presentationEventId: string | undefined;
  presentationActions: readonly PresentationDeliveryAction[] | undefined;
}) {
  const { t } = useTranslation();
  const donePhrase =
    useLastResolved(thread.donePhrase$) ??
    t(($) => {
      return $.chat.run.done.default;
    });
  const runFinishedAt = useLastResolved(thread.latestRunFinishCreatedAt$);
  const monthDayTimeFormat = useGet(monthDayTimeFormat$);
  const hasSuggestions = Boolean(presentationEventId);
  const label =
    hasSuggestions && runFinishedAt
      ? t(
          ($) => {
            return $.chat.run.keepGoingAt;
          },
          {
            timestamp: monthDayTimeFormat.format(new Date(runFinishedAt)),
          },
        )
      : hasSuggestions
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
      {presentationEventId ? (
        <PresentationSuggestions
          thread={thread}
          eventId={presentationEventId}
          actions={presentationActions}
        />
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
  const accountLabelOf = useConnectorAccountLabel();

  if (!active) {
    return null;
  }

  if (active.kind === "custom-reconnect") {
    return <CustomReconnectDialog action={active} />;
  }

  if (active.kind === "custom") {
    const { connector, account } = active;
    const accountOptions = defaultCustomConnectorAccountOptions(
      connector,
      account,
    );
    return accountOptions ? (
      <CustomConnectorConnectDialog
        connector={connector}
        accountMode={
          account
            ? { kind: "reconnect", connectionId: account.id, account }
            : { kind: "add" }
        }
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

function CreditsUsd({ credits }: { readonly credits: number }) {
  const usdFormat = useGet(usdFormat$);
  const usdWholeFormat = useGet(usdWholeFormat$);
  const dollars = credits / CREDITS_PER_DOLLAR;
  return (Number.isInteger(dollars) ? usdWholeFormat : usdFormat).format(
    dollars,
  );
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
  "flex h-9 w-full shrink-0 items-center gap-2 overflow-x-auto overflow-y-hidden [scrollbar-width:none] @[640px]:w-auto @[640px]:max-w-[60%]";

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

function TopUpOptionButton({
  credits,
  freePlan,
  preparing,
  handleCreditClick,
  handleComparePlans,
}: {
  readonly credits: number;
  readonly freePlan: boolean;
  readonly preparing: boolean;
  readonly handleCreditClick: (
    selection: CreditCheckoutSelection,
    newTab: boolean,
  ) => void;
  readonly handleComparePlans: () => void;
}) {
  if (freePlan) {
    return (
      <PayAsYouGoDialog
        credits={credits}
        onContinue={(newTab) => {
          handleCreditClick({ credits }, newTab);
        }}
        onComparePlans={handleComparePlans}
        trigger={
          <Button
            type="button"
            disabled={preparing}
            variant="outline"
            size="sm"
            className="disabled:opacity-60"
          >
            <CreditsUsd credits={credits} />
          </Button>
        }
      />
    );
  }
  return (
    <Button
      type="button"
      onClick={(event) => {
        handleCreditClick({ credits }, event.metaKey || event.ctrlKey);
      }}
      disabled={preparing}
      variant="default"
      size="sm"
      className="disabled:opacity-60"
    >
      <CreditsUsd credits={credits} />
    </Button>
  );
}

function CreditCheckoutActions({
  freePlan,
  preparing,
  handleCreditClick,
  handleComparePlans,
}: {
  readonly freePlan: boolean;
  readonly preparing: boolean;
  readonly handleCreditClick: (
    selection: CreditCheckoutSelection,
    newTab: boolean,
  ) => void;
  readonly handleComparePlans: () => void;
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
            <TopUpOptionButton
              key={credits}
              credits={credits}
              freePlan={freePlan}
              preparing={preparing}
              handleCreditClick={handleCreditClick}
              handleComparePlans={handleComparePlans}
            />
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
  const viewSignal = useViewSignal();
  const creditPurchaseOrigin = useGet(creditPurchaseOrigin$);
  const creditCheckoutPreparing =
    creditCheckoutLoadable.state === "loading" ||
    creditPurchaseOrigin === "chat";

  const handleUpgradeClick = () => {
    detach(
      openBillingPlans("chat_insufficient_credits", viewSignal),
      Reason.DomCallback,
    );
  };

  const handleCreditClick = (
    selection: CreditCheckoutSelection,
    newTab: boolean,
  ) => {
    detach(
      creditCheckout(selection, newTab, "chat", viewSignal),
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
          handleComparePlans={handleUpgradeClick}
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
          <div className="min-w-0 mac-window:select-text">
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

/** Formatters for the reset times in an assistant recovery description. */
interface AssistantRecoveryResetFormats {
  readonly date: Intl.DateTimeFormat;
  readonly number: Intl.NumberFormat;
}

function assistantRecoveryResetTexts(
  recovery: AssistantErrorRecovery,
  resetFormats: AssistantRecoveryResetFormats,
): readonly string[] {
  const resetTexts = recovery.resetWindows.flatMap((window) => {
    if (!window.resetAt) {
      return [];
    }
    const formatted = formatSubscriptionUsageReset(
      window.resetAt,
      resetFormats.date,
      resetFormats.number,
    );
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
      recovery.failureReason !== "sandbox_dns_readiness_failed" &&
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
  disabled,
}: {
  readonly disabled: boolean;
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
      disabled={disabled}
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
  const viewSignal = useViewSignal();
  const openSettings = useSet(openSettingsDialogAt$);
  if (recovery.kind === "provider-settings") {
    return (
      <Button
        type="button"
        size="sm"
        variant="neutral"
        className={ERROR_CARD_ACTION_CLASS}
        onClick={() => {
          detach(openSettings("model", viewSignal), Reason.DomCallback);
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
  const rootSignal = useGet(rootSignal$);
  const numberFormat = useGet(numberFormat$);
  const [retryLoadable, retry] = useLoadableSet(thread.retryAssistantError$);
  const [resetLoadable, resetAndRetry] = useLoadableSet(
    thread.resetCodexSubscriptionAndRetry$,
  );
  const { select: selectModel, selecting: selectingModel } =
    useExplicitModelSelectionChange(thread.composer.model);
  const retrying = retryLoadable.state === "loading";
  const resetting = resetLoadable.state === "loading";
  const actionsDisabled = retrying || resetting || selectingModel;
  const resetAction = recovery.actions.resetAndTryAgain;
  const continueAction =
    recovery.kind === "execution-timeout" ||
    recovery.kind === "autonomy-budget-exhausted" ||
    recovery.kind === "output-token-limit";

  return (
    <div className="flex h-9 shrink-0 items-center justify-end gap-2">
      <AssistantRecoveryModelPicker
        recovery={recovery}
        thread={thread}
        onSelect={selectModel}
        disabled={actionsDisabled}
      />
      {recovery.actions.tryAgain && (
        <Button
          type="button"
          size="sm"
          variant="neutral"
          className={ERROR_CARD_ACTION_CLASS}
          disabled={actionsDisabled}
          onClick={() => {
            detach(retry(rootSignal), Reason.DomCallback);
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
            detach(resetAndRetry(rootSignal), Reason.DomCallback);
          }}
        >
          <AssistantRecoveryActionSpinner loading={resetting} />
          {t(
            ($) => {
              return $.chat.errors.recovery.resetUsageRemaining;
            },
            { value: numberFormat.format(resetAction.resetsRemaining) },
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
  readonly wrapDescription?: boolean;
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
  wrapDescription,
  details,
  actions,
  reserveActions,
  testId,
  pending,
}: AssistantErrorCardContent & { readonly pending?: boolean }) {
  const hasDescription = Boolean(description);
  const accessibleDescription =
    descriptionTitle ??
    (typeof description === "string" ? description : undefined);
  return (
    <div
      role="status"
      data-testid={pending ? "assistant-error-card-loading" : testId}
      className={cn(
        "flex w-full min-w-0 flex-col justify-between gap-3 p-3 text-foreground @[640px]:flex-row @[640px]:items-center",
        !wrapDescription && "h-full",
      )}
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
        <div className="min-w-0 mac-window:select-text">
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
                "mt-0.5 text-sm leading-5 text-muted-foreground",
                wrapDescription ? "text-balance" : "h-5 truncate",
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

function genericFailureTitle(): string {
  return i18n.t(($) => {
    return $.chat.errors.genericTitle;
  });
}

type RecoveryKey = keyof typeof enUSCommon.chat.errors.recovery;

function recoveryTitle(key: Extract<RecoveryKey, `${string}Title`>) {
  return i18n.t(($) => {
    return $.chat.errors.recovery[key];
  });
}

function recoveryDescription(
  t: TFunction<"common">,
  key: Extract<RecoveryKey, `${string}Description`>,
) {
  return t(($) => {
    return $.chat.errors.recovery[key];
  });
}

type FailureCard = (t: TFunction<"common">) => AssistantErrorCardContent;

function recoveryCard(
  icon: LucideIcon,
  title: Extract<RecoveryKey, `${string}Title`>,
  description: Extract<RecoveryKey, `${string}Description`>,
): FailureCard {
  return (t) => {
    return {
      icon,
      title: recoveryTitle(title),
      description: recoveryDescription(t, description),
    };
  };
}

function transientFailure(icon: LucideIcon): FailureCard {
  return (t) => {
    return {
      icon,
      title: genericFailureTitle(),
      description: t(($) => {
        return $.runErrors.transient;
      }),
    };
  };
}

const genericFailure = recoveryCard(
  AlertCircle,
  "interruptedTitle",
  "interruptedDescription",
);
const filesystemFull = recoveryCard(
  Coffee,
  "filesystemFullTitle",
  "filesystemFullDescription",
);
const inputTooLarge = recoveryCard(
  AlertCircle,
  "inputTooLargeTitle",
  "inputTooLargeDescription",
);
const providerTimeout = recoveryCard(
  Clock,
  "providerStreamTimeoutTitle",
  "capacityDescription",
);

/** One presentation per reason. Translate at render time for the current locale. */
const failureCards = Object.freeze({
  unknown: genericFailure,
  finalization_failed: genericFailure,
  heartbeat_failed: genericFailure,
  provider_stream_error: genericFailure,
  session_history_limit: recoveryCard(
    AlertCircle,
    "sessionHistoryTitle",
    "newChatDescription",
  ),
  guest_root_filesystem_full: filesystemFull,
  guest_home_filesystem_full: filesystemFull,
  guest_memory_oom_killed: transientFailure(Coffee),
  sandbox_dns_readiness_failed: transientFailure(Coffee),
  execution_timeout: recoveryCard(Clock, "timeoutTitle", "timeoutDescription"),
  insufficient_credits: () => {
    return {
      icon: Coffee,
      title: i18n.t(($) => {
        return $.chat.billing.outOfCredits;
      }),
      description: "",
    };
  },
  provider_insufficient_credits: recoveryCard(
    Coffee,
    "providerBalanceTitle",
    "providerBalanceDescription",
  ),
  invalid_api_key: recoveryCard(
    AlertCircle,
    "invalidApiKeyTitle",
    "providerConnectionDescription",
  ),
  invalid_credentials: recoveryCard(
    AlertCircle,
    "invalidCredentialsTitle",
    "providerConnectionDescription",
  ),
  terms_acceptance_required: recoveryCard(
    AlertCircle,
    "termsTitle",
    "termsDescription",
  ),
  account_verification_required: recoveryCard(
    AlertCircle,
    "accountVerificationTitle",
    "accountVerificationDescription",
  ),
  google_account_verification_required: recoveryCard(
    AlertCircle,
    "googleAccountVerificationTitle",
    "googleAccountVerificationDescription",
  ),
  context_window_exceeded: recoveryCard(
    AlertCircle,
    "contextWindowTitle",
    "newChatDescription",
  ),
  input_too_large: inputTooLarge,
  provider_image_too_large: inputTooLarge,
  output_token_limit: recoveryCard(
    Clock,
    "outputLimitTitle",
    "outputLimitDescription",
  ),
  provider_rate_limited: recoveryCard(
    Clock,
    "providerRateLimitedTitle",
    "capacityDescription",
  ),
  provider_overloaded: recoveryCard(
    Coffee,
    "capacityTitle",
    "capacityDescription",
  ),
  provider_stream_timeout: providerTimeout,
  provider_request_timeout: providerTimeout,
  provider_queue_timeout: recoveryCard(
    Clock,
    "providerQueueTimeoutTitle",
    "capacityDescription",
  ),
  codex_access_program_unavailable: recoveryCard(
    Coffee,
    "accessProgramTitle",
    "accessProgramDescription",
  ),
  provider_server_error: recoveryCard(
    Coffee,
    "providerServerErrorTitle",
    "capacityDescription",
  ),
  provider_bad_request: recoveryCard(
    Coffee,
    "providerBadRequestTitle",
    "providerBadRequestDescription",
  ),
  firewall_auth_failed: genericFailure,
  response_connection_lost: recoveryCard(
    Coffee,
    "connectionLostTitle",
    "capacityDescription",
  ),
  safety_policy_refusal: recoveryCard(Hand, "safetyTitle", "safetyDescription"),
  reconnect_required: recoveryCard(
    AlertCircle,
    "reconnectTitle",
    "providerConnectionDescription",
  ),
  unsupported_model: recoveryCard(
    Coffee,
    "unavailableTitle",
    "unavailableDescription",
  ),
  provider_model_restricted: (t) => {
    return {
      icon: Coffee,
      title: recoveryTitle("unavailableTitle"),
      description: t(($) => {
        return $.runErrors.modelUnavailable;
      }),
    };
  },
  usage_limit: recoveryCard(Clock, "usageFallbackTitle", "usageDescription"),
} satisfies Record<KnownRunFailureReason, FailureCard>);

function structuredFailureContent(
  reason: KnownRunFailureReason,
  t: TFunction<"common">,
): AssistantErrorCardContent {
  return failureCards[reason](t);
}

function assistantRecoveryFrameworkLabel(
  framework: NonNullable<AssistantErrorRecovery["framework"]>,
  t: TFunction<"common">,
): string {
  switch (framework) {
    case "codex": {
      return t(($) => {
        return $.chat.errors.recovery.codex;
      });
    }
    case "claude-code": {
      return t(($) => {
        return $.chat.errors.recovery.claudeCode;
      });
    }
    case "antigravity": {
      return t(($) => {
        return $.settings.models.antigravity.title;
      });
    }
  }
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

function assistantRecoveryCopy(
  recovery: AssistantErrorRecovery,
  t: TFunction<"common">,
  resetFormats: AssistantRecoveryResetFormats,
): AssistantErrorCardContent {
  if (recovery.kind === "usage-limit") {
    const title =
      recovery.failureReason === null && recovery.framework !== null
        ? t(
            ($) => {
              return $.chat.errors.recovery.usageTitle;
            },
            {
              framework: assistantRecoveryFrameworkLabel(recovery.framework, t),
            },
          )
        : recoveryTitle("usageFallbackTitle");
    const sourceDescription = assistantRecoverySourceDescription(recovery, t);
    const resetTexts = assistantRecoveryResetTexts(recovery, resetFormats);
    const details = [sourceDescription, ...resetTexts].filter(
      (part): part is string => {
        return Boolean(part);
      },
    );
    const descriptionTitle = details.length
      ? details.join(" · ")
      : recoveryDescription(t, "usageDescription");
    return {
      icon: Clock,
      title,
      descriptionTitle,
      details: <p>{descriptionTitle}</p>,
      description:
        details.length === 0 ? (
          descriptionTitle
        ) : (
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
  if (recovery.failureReason !== null) {
    return structuredFailureContent(recovery.failureReason, t);
  }
  switch (recovery.kind) {
    case "subscription-error": {
      return {
        icon: Coffee,
        title: genericFailureTitle(),
        description: localizedRunError(recovery.providerMessage),
      };
    }
    case "autonomy-budget-exhausted": {
      return {
        icon: Hand,
        title: t(($) => {
          return $.chat.errors.recovery.autonomyLimitTitle;
        }),
        description: t(($) => {
          return $.chat.errors.recovery.autonomyLimitDescription;
        }),
      };
    }
    case "execution-timeout": {
      return structuredFailureContent("execution_timeout", t);
    }
    case "model-unavailable": {
      return structuredFailureContent("unsupported_model", t);
    }
    case "model-capacity": {
      return structuredFailureContent("provider_overloaded", t);
    }
  }
}

function assistantErrorRecoveryContent(
  recovery: AssistantErrorRecovery,
  thread: ChatPanelSignals,
  t: TFunction<"common">,
  resetFormats: AssistantRecoveryResetFormats,
): AssistantErrorCardContent {
  const hasActions = recovery.kind !== "input-too-large";
  return {
    ...assistantRecoveryCopy(recovery, t, resetFormats),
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
  const viewSignal = useViewSignal();

  return (
    <Button
      type="button"
      size="sm"
      variant="neutral"
      className={ERROR_CARD_ACTION_CLASS}
      onClick={() => {
        detach(openSettings("model", viewSignal), Reason.DomCallback);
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

function legacyErrorContent(
  error: string,
  t: TFunction<"common">,
): AssistantErrorCardContent {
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
  const legacyUsageLimit = isLegacyUsageLimitError(error);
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
  failureReason: KnownRunFailureReason | undefined;
  thread: ChatPanelSignals;
}) {
  // These notices have no asynchronous actions, so their copy can set the height.
  const interrupted =
    failureReason !== undefined &&
    failureCards[failureReason] === genericFailure;
  const paused =
    failureReason === undefined &&
    error.trim().toLowerCase() === "run cancelled";
  return (
    <ChatNoticeCard
      data-testid="assistant-error-card-shell"
      className={paused || interrupted ? "h-auto @[640px]:h-auto" : undefined}
    >
      <AssistantErrorState
        wrapDescription={interrupted}
        error={error}
        eventId={eventId}
        failureReason={failureReason}
        thread={thread}
      />
    </ChatNoticeCard>
  );
}

function AssistantErrorState({
  wrapDescription,
  error,
  eventId,
  failureReason,
  thread,
}: {
  wrapDescription: boolean;
  error: string;
  eventId: string;
  failureReason: KnownRunFailureReason | undefined;
  thread: ChatPanelSignals;
}) {
  const { t } = useTranslation();
  // `useLastLoadable` reports `loading` only for the first classification and
  // keeps the settled value across later recomputations, so the spinner marks
  // the one read the reader has to wait through instead of flashing on every
  // appended event.
  const loadable = useLastLoadable(thread.assistantErrorRecovery$);
  const pendingEventId = useLastResolved(thread.assistantErrorRecoveryEventId$);
  const resetDateFormat = useGet(zonedDateTimeFormat$);
  const numberFormat = useGet(numberFormat$);
  if (
    failureReason === undefined
      ? isBillingRecoveryError(error)
      : failureReason === "insufficient_credits"
  ) {
    return <InsufficientCreditsCard error={error} />;
  }
  const resolved = loadable.state === "hasData" ? loadable.data : null;
  const recovery = resolved?.sourceEventId === eventId ? resolved : null;
  // The classification resolves after the first paint and selects contents,
  // not a component: choosing between two card components here would remove
  // the mounted card and move the transcript by its height.
  const content = recovery
    ? assistantErrorRecoveryContent(recovery, thread, t, {
        date: resetDateFormat,
        number: numberFormat,
      })
    : failureReason === undefined
      ? legacyErrorContent(error, t)
      : {
          ...structuredFailureContent(failureReason, t),
          reserveActions: structuredFailureHasActions(failureReason),
        };
  return (
    <AssistantErrorCard
      {...content}
      wrapDescription={wrapDescription}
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
  holdsStatusRow,
  statusTailEvents,
}: {
  group: ChatEventGroup;
  thread: ChatPanelSignals;
  modelChanges: ReadonlyMap<string, RunModelChange>;
  animateAvatar: boolean;
  stackFirstOnPrevious?: boolean;
  dateDividers: ReadonlyMap<string, ChatDateDivider>;
  runWorkSection?: RunWorkSectionControl;
  holdsStatusRow?: boolean;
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
      runWorkSection={runWorkSection}
      holdsStatusRow={holdsStatusRow}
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

function SelectablePagedGroupRow(props: Parameters<typeof PagedGroupRow>[0]) {
  const phase = useGet(props.thread.sharing.phase$);
  if (phase === "idle") {
    return <PagedGroupRow {...props} />;
  }
  const groups = chatGroupsForSharing(
    props.group,
    props.runWorkSection?.resultCount,
  );
  return groups.map((group, index) => {
    return (
      <SharePickerGroup
        key={group.beginEventId}
        {...props}
        displayGroup={group}
        animateAvatar={props.animateAvatar && index === groups.length - 1}
        phase={phase}
      />
    );
  });
}

function SharePickerGroup({
  group,
  displayGroup,
  thread,
  modelChanges,
  animateAvatar,
  dateDividers,
  runWorkSection,
  phase,
}: Parameters<typeof PagedGroupRow>[0] & {
  displayGroup: ChatEventGroup;
  phase: SharedThreadSelectionPhase;
}) {
  const { t } = useTranslation();
  const selectedEventIds = useGet(thread.sharing.selectedEventIds$);
  const toggle = useSet(thread.sharing.toggle$);
  const { avatarColumn } = useGet(chatReplyLayout$);
  const events = displayGroup.events.flatMap((event) => {
    const shareable = shareableEventFromChatEvent(event);
    return shareable ? [shareable] : [];
  });
  const { leadingDate, contentDates } = shareGroupDates(
    displayGroup,
    dateDividers,
    events.length > 0,
  );
  const content = (
    <PagedGroupRow
      animateAvatar={animateAvatar}
      group={displayGroup}
      thread={thread}
      modelChanges={modelChanges}
      dateDividers={contentDates}
    />
  );
  if (events.length === 0) {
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
    const result = toggle(displayGroup.beginEventId, events);
    if (result === "too-large") {
      toast.error(
        t(($) => {
          return $.chat.sharing.tooLarge;
        }),
      );
    }
  };

  const aliasEventIds =
    group.role === "assistant" &&
    group.beginEventId === displayGroup.beginEventId
      ? [...group.events, ...(runWorkSection?.hiddenEvents ?? [])]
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
        className={cn(
          "group/share-group relative -mx-2 -my-1 grid grid-cols-[1.75rem_minmax(0,1fr)] gap-2 rounded-xl px-2 py-1.5 transition-colors",
          // Keep the checkbox outside the reading column only once the pane
          // has enough gutter for it and, in the avatar layout, the avatar.
          avatarColumn
            ? "@[1060px]:-mr-3 @[1060px]:-ml-[100px] @[1060px]:grid-cols-[2.25rem_minmax(0,1fr)] @[1060px]:gap-2.5 @[1060px]:pr-3"
            : "@[960px]:-mr-3 @[960px]:-ml-[54px] @[960px]:grid-cols-[2.25rem_minmax(0,1fr)] @[960px]:gap-2.5 @[960px]:pr-3",
          // Sharing offers no per-message action, so a user message drops the
          // action row under its bubble. Every group then sits the same 16px
          // from the next, and the tint hugs the bubble.
          group.role === "user" &&
            "[&_[data-chat-user-message-actions]]:hidden",
          // Keep the warm surface tint when adding hover feedback to a selection.
          "data-selected:bg-secondary-hover",
          phase === "selecting" && "cursor-default",
          phase === "selecting" &&
            (hasSelection
              ? "data-selected:hover:bg-state-hover-overlay"
              : "hover:bg-secondary"),
        )}
        onClick={(event) => {
          if (phase === "selecting" && isShareGroupSelectionClick(event)) {
            toggleGroup();
          }
        }}
      >
        <ShareGroupSelectionColumn role={group.role} {...selection} />
        <div
          className={cn("min-w-0", avatarColumn && "transcript-wide:pl-[46px]")}
        >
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

// Preserve each occurrence and the last filename for a repeated ID.
function clipboardAttachmentsFromUserMessage(
  document: UserMessageDocument,
): ChatClipboardAttachment[] {
  const files: ChatClipboardAttachment[] = [];
  const byId = new Map<string, ChatClipboardAttachment>();
  for (const part of userMessageFileParts(document)) {
    const id = part.fileId;
    const prior = byId.get(id);
    if (prior) {
      prior.filename = part.filenameSnapshot;
      prior.contentType = part.contentType;
      files.push(prior);
    } else {
      const file = {
        id,
        url: canonicalUserMessageFileUrl(id),
        filename: part.filenameSnapshot,
        contentType: part.contentType,
        size: 0,
      };
      byId.set(id, file);
      files.push(file);
    }
  }
  return files;
}

function UserMessageAttachments({
  media,
  files,
  voicePlayer,
  hasBody,
}: {
  media: ReactNode[];
  files: ReactNode[];
  voicePlayer: UserMessageRenderDocument["voicePlayer"];
  hasBody: boolean;
}) {
  if (!media.length && !files.length && (!voicePlayer || !hasBody)) {
    return voicePlayer ? <VoiceMessagePlayer player={voicePlayer} /> : null;
  }
  // Keep the gap to the bubble or actions inside the attachment's hover surface.
  return (
    <div
      data-slot="chat-user-message-attachments"
      className="pb-2 flex max-w-[85%] flex-col items-end gap-2 self-end"
    >
      {media.length > 0 && (
        <div
          className="flex flex-wrap items-center justify-end gap-2"
          data-testid="message-media-attachments"
        >
          {media}
        </div>
      )}
      {(files.length > 0 || voicePlayer) && (
        <div
          className="flex flex-wrap items-center justify-end gap-2"
          data-testid="message-file-attachments"
        >
          {files}
          {voicePlayer ? (
            <VoiceMessagePlayer player={voicePlayer} variant="compact" />
          ) : null}
        </div>
      )}
    </div>
  );
}

function RunLogsAction({ runId }: { runId: string }) {
  const { t } = useTranslation();
  const label = t(($) => {
    return $.chat.run.viewLogs;
  });
  return (
    <TooltipHint
      delay={300}
      side="bottom"
      render={
        <a
          href={resolveRunDebugUrl(runId)}
          target="_blank"
          rel="noopener noreferrer"
          aria-label={label}
          className={buttonVariants({
            variant: "quiet",
            size: "icon-xs",
            iconSize: "sm",
          })}
        >
          <ChartLine />
        </a>
      }
    >
      {label}
    </TooltipHint>
  );
}

// The row below a user message is part of that message's frame, not a thing the
// copy button brings with it. It stays even when there is no button to show —
// a message nobody can copy, or a mode that offers no per-message action — so
// the burst spacing that is measured against it does not collapse.
function UserMessageActions({
  showCopy,
  onCopy,
  runId,
}: {
  showCopy: boolean;
  onCopy: () => Promise<boolean>;
  runId: string | null | undefined;
}) {
  const { t } = useTranslation();
  const showRunLogs =
    useLastResolved(featureSwitches$)?.[FeatureSwitchKey.OkouDebug] === true;
  return (
    <div
      data-chat-user-message-actions
      className={CHAT_THREAD_USER_MESSAGE_ACTIONS_CLASS}
    >
      {showRunLogs && runId ? <RunLogsAction runId={runId} /> : null}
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
        <McpMark />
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
        hash: chatRunReferenceHash(part),
      }}
      aria-label={t(
        ($) => {
          return $.chat.thread.openNamedChat;
        },
        { title: part.titleSnapshot },
      )}
      className={`${className} transition-colors hover:bg-state-hover hover:text-foreground`}
    >
      {part.type === "chat_fork" ? (
        <>
          <GitFork size={16} className="shrink-0" />
          <span className="min-w-0 truncate">
            {t(
              ($) => {
                return $.chat.fork.from;
              },
              { title: part.titleSnapshot },
            )}
          </span>
        </>
      ) : (
        <>
          <AvatarFromUrl
            avatarUrl={undefined}
            alt=""
            className="size-4 shrink-0 overflow-hidden rounded-full object-cover object-top"
            size={16}
          />
          <span className="min-w-0 truncate">{part.titleSnapshot}</span>
        </>
      )}
    </Link>
  );
}

// File chips carry their own border, so they need more breathing room from the
// surrounding sentence than a borderless inline mention does.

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

function UserMessageArtifactReference({
  part,
}: {
  part: Extract<UserMessagePart, { type: "artifact" }>;
}) {
  return (
    <span className={STRUCTURED_INLINE_REFERENCE_CONTAINER_CLASS}>
      <span
        data-structured-artifact-reference=""
        className={STRUCTURED_INLINE_REFERENCE_CLASS}
      >
        <Package
          size={13}
          className="shrink-0 text-selected-foreground"
          aria-hidden="true"
        />
        <span className="min-w-0 truncate">{part.titleSnapshot}</span>
      </span>
    </span>
  );
}

function UserMessageFeedbackNote({
  note,
  threadId,
}: {
  threadId: string;
  note: readonly FeedbackNotePart[];
}) {
  const partOccurrences = new Map<string, number>();
  return (
    <div>
      {note.map((part) => {
        const identity = JSON.stringify(part);
        const occurrence = (partOccurrences.get(identity) ?? 0) + 1;
        partOccurrences.set(identity, occurrence);
        const key = `${identity}:${String(occurrence)}`;
        return (
          <UserMessageInlinePart threadId={threadId} key={key} part={part} />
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

function UserMessageMediaQuotes({
  items,
}: {
  readonly items: readonly MediaQuote[];
}) {
  return (
    <div
      data-structured-feedback-media=""
      className="flex flex-wrap gap-1.5 not-italic"
    >
      {items.map((item) => {
        const thumb = mediaQuoteThumbnailUrl(item);
        const Icon = item.kind === "site" ? Globe : Image;
        return (
          <a
            key={item.url}
            href={item.url}
            target="_blank"
            rel="noopener noreferrer"
            className="inline-flex max-w-full items-center gap-2 rounded-lg border border-border-on-fill bg-background/80 px-2 py-1 text-xs font-medium text-foreground no-underline transition-colors hover:bg-background"
          >
            <span className="relative flex size-6 shrink-0 items-center justify-center overflow-hidden rounded bg-muted text-muted-foreground">
              <Icon className="size-3.5" />
              {thumb ? (
                <img
                  src={thumb}
                  alt=""
                  aria-hidden="true"
                  loading="lazy"
                  className="absolute inset-0 h-full w-full object-cover"
                  onError={(event) => {
                    event.currentTarget.hidden = true;
                  }}
                />
              ) : null}
            </span>
            <span className="min-w-0 max-w-[220px] truncate">{item.label}</span>
          </a>
        );
      })}
    </div>
  );
}

function UserMessageFeedbackGroup({
  threadId,
  parts,
  chatRunSourceTitle,
}: {
  threadId: string;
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
        const media = renderPart.suggestionContext
          ? undefined
          : mediaQuotes(renderPart.part);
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
              {renderPart.suggestionContext ? (
                `${renderPart.suggestionContext.titleSnapshot}\n${renderPart.suggestionContext.rationaleSnapshot}`
              ) : media ? (
                <UserMessageMediaQuotes items={media} />
              ) : (
                <QuotedMathText text={renderPart.part.quote} />
              )}
            </blockquote>
            <UserMessageFeedbackNote
              threadId={threadId}
              note={renderPart.part.note}
            />
          </div>
        );
      })}
    </div>
  );
}

type UserMessageContentRenderPart = Exclude<
  UserMessageRenderPart,
  {
    readonly type: "source" | "automation" | "model" | "file";
  }
>;

function UserMessageInlinePart({
  part,
  threadId,
}: {
  part: FeedbackNotePart;
  threadId: string;
}) {
  switch (part.type) {
    case "text": {
      return <PlainTextWithLinks text={part.text} chatThreadChips />;
    }
    case "chat_thread": {
      return (
        <ChatThreadLinkChip
          threadId={part.threadId}
          title={part.titleSnapshot}
        />
      );
    }
    case "artifact": {
      return <UserMessageArtifactReference part={part} />;
    }
    case "local_agent": {
      return <LocalAgentReference part={part} />;
    }
    case "remote_device": {
      return <DeviceReference part={part} threadId={threadId} />;
    }
    case "project": {
      return (
        <ProjectReference
          part={part}
          className={STRUCTURED_INLINE_LINK_REFERENCE_CLASS}
        />
      );
    }
    case "workspace_file": {
      return (
        <span
          className={inlineReferenceVariants({
            className: "font-mono",
          })}
        >
          @{part.path}
        </span>
      );
    }
    case "workspace_skill": {
      return (
        <span
          className={inlineReferenceVariants({
            className: "font-mono text-brand-text",
          })}
        >
          /{part.name}
        </span>
      );
    }
    case "template": {
      return <UserMessageTemplateReference part={part} />;
    }
  }
}

function UserMessageView({
  document,
  threadId,
  bodyParts,
}: {
  threadId: string;
  document: UserMessageRenderDocument;
  bodyParts: readonly UserMessageContentRenderPart[];
}) {
  const partOccurrences = new Map<string, number>();
  const chatRunSourceTitle = document.parts.find((renderPart) => {
    return renderPart.type === "source" && renderPart.kind === "chat";
  })?.part.titleSnapshot;
  const renderedParts: ReactNode[] = [];
  let index = 0;
  while (index < bodyParts.length) {
    const renderPart = bodyParts[index];
    if (!renderPart) {
      break;
    }
    if (renderPart.type === "ai_question_answer") {
      renderedParts.push(
        <dl key={renderPart.elicitationId} className="space-y-3">
          {renderPart.items.map(({ key, question, answers }) => {
            return (
              <div key={key} className="space-y-1">
                <dt className="text-sm text-muted-foreground">{question}</dt>
                <dd className="font-medium">{answers.join("\n")}</dd>
              </div>
            );
          })}
        </dl>,
      );
      index += 1;
      continue;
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
          threadId={threadId}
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
    const key = `${identity}:${String(occurrence)}`;
    renderedParts.push(
      <UserMessageInlinePart
        threadId={threadId}
        key={key}
        part={renderPart.part}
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

function FoldableUserMessage({
  folding,
  eventId,
  children,
}: {
  folding: ChatPanelSignals["userMessageFolding"];
  eventId: string;
  children: ReactNode;
}) {
  const { t } = useTranslation();
  const expanded = useGet(folding.expanded$).has(eventId);
  const toggle = useSet(folding.toggle$);
  const viewSignal = useViewSignal();
  // The last line is reserved for the control only when the text overflows.
  // This container spans the space below the preview, so a short message
  // gives it zero height even as the pane changes width or fonts load.
  return (
    <ChatUserMessageBubble className="overflow-clip px-4 py-3">
      <div className="relative [--preview:6lh] max-md:[--preview:4lh] [@media(max-height:700px)]:[--preview:3lh]">
        <div
          className={
            expanded
              ? undefined
              : "max-h-[calc(var(--preview)+1lh)] overflow-clip"
          }
        >
          {children}
        </div>
        <div
          className={cn(
            "-mx-4",
            expanded
              ? "sticky bottom-0 -mb-3 @container"
              : "absolute inset-x-0 bottom-0 top-(--preview) [container-type:size]",
          )}
        >
          <div
            className={cn(
              "bg-gray-200 px-2 before:pointer-events-none before:absolute before:inset-x-0 before:bottom-full before:bg-linear-to-t before:from-gray-200 before:to-transparent",
              expanded
                ? "relative flex pt-1.5 pb-2.5 before:h-3"
                : "absolute inset-x-0 bottom-0 hidden before:h-6 [@container(height>2px)]:flex",
            )}
          >
            <Button
              type="button"
              variant="quiet"
              size="xs"
              className="relative min-w-0 gap-1 px-2 text-[13px] @max-[10rem]:px-0"
              aria-expanded={expanded}
              onClick={() => {
                detach(toggle(eventId, viewSignal), Reason.DomCallback);
              }}
            >
              <span className="@max-[10rem]:sr-only">
                {t(($) => {
                  return expanded
                    ? $.chat.actions.collapseMessage
                    : $.chat.actions.showFullMessage;
                })}
              </span>
              <ChevronDown
                aria-hidden
                className={expanded ? "rotate-180" : undefined}
              />
            </Button>
          </div>
        </div>
      </div>
    </ChatUserMessageBubble>
  );
}

function UserMessageContent({
  receipt,
  threadId,
  eventId,
  folding,
  onOpenMedia,
  document,
  leading,
}: {
  threadId: string;
  eventId: string;
  folding: ChatPanelSignals["userMessageFolding"];
  onOpenMedia: (
    entry: Extract<UserMessageRenderPart, { type: "file" }>,
    kind: "image" | "video",
    imagePreviewMode?: "sidebar",
  ) => void;
  document: UserMessageRenderDocument;
  receipt?: DeviceApprovalSummary;
  /** Sits directly left of the bubble, for example the pending spinner. */
  leading?: ReactNode;
}) {
  const foldLongMessages =
    useLastResolved(featureSwitches$)?.[
      FeatureSwitchKey.CollapseLongUserMessages
    ] === true;
  if (receipt) {
    return <DeviceApprovalMessage {...receipt} />;
  }
  // The render document already contains a validated file part for every
  // attachment. Partition once, preserving order inside each row.
  const media: ReactNode[] = [];
  const files: ReactNode[] = [];
  const bodyParts: UserMessageContentRenderPart[] = [];
  for (const entry of document.parts) {
    if (entry.type === "file") {
      const { part, signals } = entry;
      const { filenameSnapshot: filename, fileId } = part;
      const image = signals.kind === "image" || isImageFilename(filename);
      if (image || signals.kind === "video") {
        const kind = image ? "image" : "video";
        media.push(
          <MessageMediaPreview
            threadId={threadId}
            key={fileId}
            kind={kind}
            signals={signals}
            filename={filename}
            attachment
            preview={() => {
              onOpenMedia(entry, kind, "sidebar");
            }}
            onPreview={() => {
              onOpenMedia(entry, kind);
            }}
          />,
        );
      } else {
        files.push(
          <FileAttachmentChip
            key={fileId}
            kind={signals.kind}
            threadId={threadId}
            filename={filename}
            url={signals.url}
            contentType={part.contentType}
            preview={signals}
            previewSupported={signals.previewSupported}
            text$={signals.text$}
            shareAvailable={false}
          />,
        );
      }
    } else if (
      entry.type === "inline" ||
      entry.type === "feedback" ||
      entry.type === "ai_question_answer"
    ) {
      bodyParts.push(entry);
    }
  }
  const hasBody =
    bodyParts.length > 0 || document.visualizationPreferences !== undefined;

  const attachments = (
    <UserMessageAttachments
      media={media}
      files={files}
      voicePlayer={document.voicePlayer}
      hasBody={hasBody}
    />
  );
  // Attachment-only messages need the same delivery action as text.
  if (!hasBody) {
    return leading ? (
      <div className="flex w-full items-start justify-end gap-2">
        {leading}
        {attachments}
      </div>
    ) : (
      attachments
    );
  }
  const body = (
    <UserMessageView
      threadId={threadId}
      document={document}
      bodyParts={bodyParts}
    />
  );
  return (
    <>
      {attachments}
      <div className="flex w-full items-start justify-end gap-2">
        {leading}
        {foldLongMessages ? (
          <FoldableUserMessage folding={folding} eventId={eventId}>
            {body}
          </FoldableUserMessage>
        ) : (
          <ChatUserMessageBubble>
            <div className="px-4 py-3">{body}</div>
          </ChatUserMessageBubble>
        )}
      </div>
    </>
  );
}

function UserMessageTextActions({
  text,
  thread,
  runId,
}: {
  text: string | undefined;
  thread: ChatPanelSignals;
  runId: string | null | undefined;
}) {
  const copyEvent = useSet(thread.copyEvent$);
  const viewSignal = useViewSignal();
  const sharingPhase = useGet(thread.sharing.phase$);
  if (sharingPhase !== "idle") {
    return null;
  }

  return (
    <UserMessageActions
      showCopy={Boolean(text)}
      runId={runId}
      onCopy={() => {
        return copyEvent({ text: text ?? "", attachments: [] }, viewSignal);
      }}
    />
  );
}

// These two fixed summaries are emitted by workflow-automation-context.service.
// Only translate them on the automation card. Never rewrite chat text or briefs.
function automationDisplayText(t: TFunction<"common">, text: string | null) {
  switch (text) {
    case "The scheduled run started.":
    case "This workflow started on schedule.": {
      return t(($) => {
        return $.chat.automations.scheduledStart;
      });
    }
    case "A manual run was requested.":
    case "A manual run of this workflow was requested.": {
      return t(($) => {
        return $.chat.automations.manualStart;
      });
    }
    default: {
      return text;
    }
  }
}

function WorkflowUserMessage({
  event,
  thread,
}: {
  event: EnrichedChatEvent & ChatInputEvent;
  thread: ChatPanelSignals;
}) {
  const turnOnRef = useSet(thread.locator.turnOnRef$);
  const switches = useLastResolved(featureSwitches$);
  const { t } = useTranslation();
  const asSkills = useGet(workflowAsSkills$);
  const { avatarColumn } = useGet(chatReplyLayout$);
  const renderPart = userMessageAnnotationRenderPart(
    event.userMessageRenderDocument,
  );
  if (renderPart?.type !== "automation") {
    return null;
  }
  const { part } = renderPart;
  const text = messageDocumentToDisplayText(event.userMessage);
  const workflowBody =
    (asSkills ? automationDisplayText(t, text) : text)?.trim() ||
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
      className="relative group/user-message"
      ref={turnOnRef}
    >
      <ChatConversationLandingHighlight thread={thread} eventId={event.id} />
      <div
        className={
          avatarColumn
            ? CHAT_THREAD_USER_MESSAGE_ROW_CLASS
            : CHAT_THREAD_NAME_LINE_USER_MESSAGE_ROW_CLASS
        }
      >
        {avatarColumn && (
          <div className="hidden transcript-wide:block transcript-wide:w-9 transcript-wide:h-9 transcript-wide:shrink-0" />
        )}
        <div className="flex w-full flex-col items-end">
          <MessageAnnotation renderPart={renderPart} />
          {body}
          {workflowBody ||
          (switches?.[FeatureSwitchKey.OkouDebug] && event.runId) ? (
            <UserMessageTextActions
              text={workflowBody}
              thread={thread}
              runId={event.runId}
            />
          ) : null}
        </div>
      </div>
    </div>
  );
}

// Parts that record how a message ran rather than what it says.
const USER_MESSAGE_RUN_CONTEXT_PARTS: ReadonlySet<string> = new Set([
  "source",
  "automation",
  "model",
  "additional_info",
]);

function inputPromptRunAnchor(inputEvent: ChatInputEvent | undefined) {
  return inputEvent?.eventType === "input.prompt" && inputEvent.runId
    ? `run-${inputEvent.runId}`
    : undefined;
}

function RetryUserMessage({ eventId }: { eventId: string }) {
  const { t } = useTranslation();
  const retry = useSet(retryUserMessage$);
  const rootSignal = useGet(rootSignal$);
  const label = t(($) => {
    return $.chat.messageDocument.retrySend;
  });
  return (
    <button
      type="button"
      aria-label={label}
      className="group/retry -mx-1.5 flex size-6.5 shrink-0 items-center justify-center rounded-full text-destructive hover:bg-muted focus-visible:ring-2 focus-visible:ring-ring"
      onClick={() => {
        detach(retry(eventId, rootSignal), Reason.DomCallback);
      }}
    >
      <AlertCircle
        aria-hidden
        className="size-4 group-hover/retry:hidden group-focus-visible/retry:hidden"
      />
      <RotateCw
        aria-hidden
        className="hidden size-4 group-hover/retry:block group-focus-visible/retry:block"
      />
    </button>
  );
}

// Keep the same first-line slot across sends, failures and confirmations.
function UserMessageDelivery({ eventId }: { eventId: string }) {
  const delivery = useGet(userMessageDelivery$).get(eventId);
  return (
    <div className="flex shrink-0 py-3 text-[0.9375rem] leading-[1.7]">
      <span className="flex h-[1.7em] w-3.5 items-center">
        {delivery === "failed" ? (
          <RetryUserMessage eventId={eventId} />
        ) : delivery === "sending" ? (
          <LazySpinner
            aria-hidden
            size={14}
            data-optimistic-user-message
            className="text-muted-foreground"
          />
        ) : null}
      </span>
    </div>
  );
}

function messagePayload(
  document: NonNullable<EnrichedChatEvent["userMessageRenderDocument"]>,
  receipt?: DeviceApprovalSummary,
): ChatClipboardPayload {
  if (receipt) {
    const { label, duration } = receipt;
    return {
      text: duration ? label + " · " + duration : label,
      attachments: [],
    };
  }
  const [answer] = document.parts;
  if (document.parts.length === 1 && answer?.type === "ai_question_answer") {
    return { text: answerText(answer), attachments: [] };
  }
  const userMessage = document.document;
  return {
    text: messageDocumentToPrompt(userMessage) ?? "",
    attachments: clipboardAttachmentsFromUserMessage(userMessage),
    userMessage,
  };
}

function useUserMessageMenu(
  thread: ChatPanelSignals,
  renderDocument: EnrichedChatEvent["userMessageRenderDocument"],
  receipt?: DeviceApprovalSummary,
) {
  const viewSignal = useViewSignal();
  const paste = useSet(thread.composer.draft.pasteMessage$);
  const copyEvent = useSet(thread.copyEvent$);
  return (click: ReactMouseEvent) => {
    if (
      !renderDocument ||
      !(click.target instanceof Element) ||
      !click.target.closest(
        '[data-slot="chat-user-message"],[data-slot="chat-user-message-attachments"]',
      ) ||
      click.target.closest("a,button,input,textarea,[contenteditable=true]")
    ) {
      return;
    }
    desktopMenu(
      click,
      [
        {
          copyMessage: () => {
            return copyEvent(
              messagePayload(renderDocument, receipt),
              viewSignal,
            );
          },
          reuse: () => {
            const content = composerMessage(
              messagePayload(renderDocument, receipt),
            );
            return paste({ ...content, append: true }, viewSignal);
          },
        },
      ],
      viewSignal,
    );
  };
}

// A server continuation can consist entirely of context for the agent.
function isAgentContextOnly(event: EnrichedChatEvent) {
  const parts = event.userMessageRenderDocument?.document.parts;
  return (
    parts?.length &&
    parts.every((part) => {
      return part.type === "additional_info" || part.type === "model";
    })
  );
}

interface UserMessageProps {
  event: EnrichedChatEvent;
  thread: ChatPanelSignals;
  stackedOnPrevious?: boolean;
}

function PagedUserMessage(props: UserMessageProps) {
  const { event } = props;
  if (!isAgentContextOnly(event)) {
    return <UserMessageRow {...props} />;
  }
  const context = event.userMessageRenderDocument?.document.parts.filter(
    (part) => {
      return part.type === "additional_info";
    },
  );
  if (event.eventType !== "input.prompt" || context?.length !== 1) {
    return null;
  }
  const receipt = readDeviceReceipt(
    context[0]!.text,
    chatEventRenderKey(event),
  );
  return receipt ? <DeviceApprovalRow {...props} result={receipt} /> : null;
}

function DeviceApprovalRow({
  result,
  ...props
}: UserMessageProps & { result: DeviceReceipt }) {
  const receipt = useDeviceApprovalSummary(result);
  return <UserMessageRow {...props} receipt={receipt} />;
}

function canCopyMessage(
  message: UserMessageRenderDocument["document"] | undefined,
  receipt?: DeviceApprovalSummary,
) {
  // Voice and run context produce neither prompt text nor clipboard files.
  return (
    receipt !== undefined ||
    message?.parts.some((part) => {
      return (
        part.type !== "voice" && !USER_MESSAGE_RUN_CONTEXT_PARTS.has(part.type)
      );
    }) === true
  );
}

function UserMessageRow({
  event,
  thread,
  stackedOnPrevious = false,
  receipt,
}: UserMessageProps & { receipt?: DeviceApprovalSummary }) {
  const turnOnRef = useSet(thread.locator.turnOnRef$);
  const inputEvent = asInputChatEvent(event);
  const renderDocument = event.userMessageRenderDocument;
  const viewSignal = useViewSignal();
  const openPreview = useOpenAttachmentPreview();
  const menu = useUserMessageMenu(thread, renderDocument, receipt);
  const copyEvent = useSet(thread.copyEvent$);
  const sharingPhase = useGet(thread.sharing.phase$);
  const { avatarColumn } = useGet(chatReplyLayout$);
  // Under `chatReplyNameLine` a selected group is tinted, so sharing drops the
  // empty copy row together with the pull measured against it.
  const collapseForSharing = !avatarColumn && sharingPhase !== "idle";
  if (isWorkflowUserMessage(event)) {
    return <WorkflowUserMessage event={event} thread={thread} />;
  }

  const message = renderDocument?.document;
  const canCopy = canCopyMessage(message, receipt);
  const nonContentRenderPart = userMessageAnnotationRenderPart(renderDocument);
  const annotationPart =
    nonContentRenderPart?.type === "source" ? nonContentRenderPart : undefined;
  const showCopy = canCopy && sharingPhase === "idle";
  const pulled = stackedOnPrevious && !collapseForSharing;
  return (
    <div
      id={inputPromptRunAnchor(inputEvent)}
      ref={turnOnRef}
      data-role="user"
      onContextMenu={showCopy ? menu : undefined}
      data-chat-scroll-anchor-event-id={event.id}
      data-turn-created-at={event.createdAt}
      data-chat-user-message-stacked={pulled || undefined}
      className={cn(
        "relative group/user-message",
        pulled && CHAT_THREAD_MESSAGE_STACK_PULL_CLASS,
      )}
    >
      <ChatConversationLandingHighlight thread={thread} eventId={event.id} />
      <div
        className={
          avatarColumn
            ? CHAT_THREAD_USER_MESSAGE_ROW_CLASS
            : CHAT_THREAD_NAME_LINE_USER_MESSAGE_ROW_CLASS
        }
      >
        {avatarColumn && (
          <div className="hidden transcript-wide:block transcript-wide:w-9 transcript-wide:h-9 transcript-wide:shrink-0" />
        )}
        <div className="flex flex-col items-end w-full">
          {annotationPart ? (
            <MessageAnnotation renderPart={annotationPart} />
          ) : null}
          {renderDocument ? (
            <>
              <UserMessageContent
                receipt={receipt}
                eventId={event.id}
                folding={thread.userMessageFolding}
                threadId={thread.threadId}
                document={renderDocument}
                onOpenMedia={({ part, signals }, kind, imagePreviewMode) => {
                  const input = {
                    threadId: thread.threadId,
                    filename: part.filenameSnapshot,
                    url: signals.url,
                    contentType: signals.contentType,
                    preview: signals,
                    shareAvailable: false,
                  };
                  openPreview(
                    kind === "image"
                      ? {
                          ...input,
                          kind,
                          sourceEventId: event.id,
                          imagePreviewMode,
                        }
                      : { ...input, kind },
                  );
                }}
                leading={<UserMessageDelivery eventId={event.id} />}
              />
              {/* The row belongs to the bubble, not to the button inside it.
                  Sharing hides the button and a message nobody can copy has
                  none, and in both cases the next message in the burst is
                  still pulled up by the height this row holds. */}
              {collapseForSharing ? null : (
                <UserMessageActions
                  showCopy={showCopy}
                  onCopy={() => {
                    return copyEvent(
                      messagePayload(renderDocument, receipt),
                      viewSignal,
                    );
                  }}
                  runId={
                    sharingPhase === "idle" ? inputEvent?.runId : undefined
                  }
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
  readonly runId: string | undefined;
  readonly expanded: boolean;
  readonly onToggle: () => void;
};

type PagedAssistantGroupProps = {
  readonly animateAvatar: boolean;
  readonly group: ChatEventGroup;
  readonly thread: ChatPanelSignals;
  readonly runWorkSection?: RunWorkSectionControl;
  readonly holdsStatusRow?: boolean;
  readonly statusTailEvents?: readonly EnrichedChatEvent[];
};

function AssistantMessages({
  events,
  thread,
  workHistory = false,
}: {
  readonly events: readonly EnrichedChatEvent[];
  readonly thread: ChatPanelSignals;
  readonly workHistory?: boolean;
}) {
  return events.map((event) => {
    return (
      <PagedAssistantEventItem
        key={event.id}
        event={event}
        thread={thread}
        workHistory={workHistory}
      />
    );
  });
}

type RunWorkSectionProps = {
  readonly group: ChatEventGroup;
  readonly thread: ChatPanelSignals;
  readonly section: RunWorkSectionControl;
  readonly main: readonly EnrichedChatEvent[];
};

function RunWorkSectionActions({
  group,
  thread,
  section,
  main,
}: RunWorkSectionProps) {
  const runUsage = useGet(thread.visibleRunUsageSignals$).find((run) => {
    return run.runId === section.runId;
  });
  const resolved = useLastResolved(
    runUsage?.estimate$ ?? emptyChatRunEstimate$,
  );
  const estimate =
    group.showRunUsage &&
    section.endTime === undefined &&
    resolved?.runId === section.runId
      ? resolved
      : undefined;
  const numberFormat = useGet(numberFormat$);
  return (
    <PagedGroupActions
      group={group}
      content={main
        .map((event) => {
          return event.content;
        })
        .join("\n\n")}
      thread={thread}
      shareEvents={main}
      estimateAction={
        estimate && (
          <RunEstimateChip
            estimate={estimate}
            startTime={section.startTime}
            numberFormat={numberFormat}
          />
        )
      }
      relatedArtifacts={section.remainingArtifactCards}
      embedded
    />
  );
}

function RunWorkSectionContent({
  group,
  thread,
  section,
  main,
}: RunWorkSectionProps) {
  const model = group.runModel;
  const showHistory =
    (section.expanded || section.stepCount === 0) &&
    section.hiddenEvents.length > 0;
  return (
    <>
      <div
        data-chat-run-work-history
        className={CHAT_THREAD_RESPONSE_COMPACT_STACK_CLASS}
      >
        {model !== undefined ? (
          <ModelWorkSectionRow model={model} section={section} />
        ) : (
          <RunWorkSectionRow {...section} />
        )}
        {showHistory ? (
          <div
            data-chat-run-work-history-list
            className={cn(
              "ml-2 w-[calc(100%-0.5rem)] border-l border-border/70 pl-[15px]",
              CHAT_THREAD_RESPONSE_COMPACT_STACK_CLASS,
            )}
          >
            <AssistantMessages
              events={section.hiddenEvents}
              thread={thread}
              workHistory
            />
          </div>
        ) : null}
      </div>
      <div
        key={group.beginEventId}
        data-chat-run-work-main
        className={CHAT_THREAD_RESPONSE_STACK_CLASS}
      >
        <AssistantMessages events={main} thread={thread} />
        {!showHistory && section.remainingActionCards.length > 0 && (
          <MarkdownEventBody
            tree={{ type: "root", children: [...section.remainingActionCards] }}
            mediaPreview
          />
        )}
        <RunWorkSectionActions
          group={group}
          thread={thread}
          section={section}
          main={main}
        />
      </div>
    </>
  );
}

function PagedAssistantGroup(props: PagedAssistantGroupProps) {
  const { group, thread, runWorkSection: section, statusTailEvents } = props;
  // Folding starts a group at every anchor. Its history contains only visible
  // assistant outputs; model switches belong to the input that opened a phase.
  const main = section ? group.events.slice(0, section.resultCount) : undefined;
  // Keep the message elements outside the status subscription. The layout
  // can update its tail without rendering the old Markdown tree again.
  return (
    <AssistantGroupLayout {...props} finalEvent={main?.at(-1)}>
      {section && main ? (
        <RunWorkSectionContent
          group={group}
          thread={thread}
          section={section}
          main={main}
        />
      ) : (
        <AssistantMessages
          events={
            statusTailEvents?.length
              ? group.events.slice(0, -statusTailEvents.length)
              : group.events
          }
          thread={thread}
        />
      )}
    </AssistantGroupLayout>
  );
}

function useReplyMenu() {
  const menuSignal = useViewSignal();
  return (event: ReactMouseEvent) => {
    if (
      !window.okouDesktop?.contextMenu ||
      !(event.target instanceof Element) ||
      !event.target.closest("[data-chat-selection-source]") ||
      event.target.closest(
        "a,button,img,input,textarea,[contenteditable=true],[data-chat-run-work-history-list]",
      )
    ) {
      return;
    }
    // Keep streaming, sharing and permission states in sync with the toolbar.
    const groupElement = event.currentTarget;
    function action(name: string) {
      const button = groupElement.querySelector<HTMLElement>(
        '[data-desktop-action="' + name + '"]:not(:disabled)',
      );
      if (!button) {
        return;
      }
      return () => {
        if (!button.isConnected) {
          return;
        }
        if (name === "exportPDF" && button instanceof HTMLButtonElement) {
          button.dispatchEvent(new ExportMessagePdfClick());
        } else {
          button.click();
        }
      };
    }
    desktopMenu(
      event,
      [
        {
          copyReply: action("copyReply"),
          forkReply: action("forkReply"),
        },
        {
          exportPDF: action("exportPDF"),
          shareReply: action("shareReply"),
        },
      ],
      menuSignal,
    );
  };
}

const REPLY_AVATAR_SIZE_CLASS = "size-7 transcript-wide:size-9";

function ReplyModelAvatar({ model }: { model: string | undefined }) {
  const models = useLastResolved(userModels$);
  return (
    <span
      className={cn(
        REPLY_AVATAR_SIZE_CLASS,
        CHAT_THREAD_RESPONSE_LINE_HEIGHT_CLASS,
        "inline-flex items-center justify-center",
      )}
    >
      <ProviderIcon
        type={userModelIconType(models, model)}
        className="size-[1lh]"
      />
    </span>
  );
}

function AssistantGroupLayout({
  group,
  thread,
  animateAvatar,
  runWorkSection,
  holdsStatusRow,
  statusTailEvents,
  finalEvent,
  children,
}: PagedAssistantGroupProps & {
  finalEvent: EnrichedChatEvent | undefined;
  children: ReactNode;
}) {
  const menu = useReplyMenu();
  const statusRow = useRunStatusRow(holdsStatusRow ? thread : undefined);
  const turnOnRef = useSet(thread.locator.turnOnRef$);
  const { avatarColumn, modelAvatar } = useGet(chatReplyLayout$);
  const first = group.events.find(isRenderableAssistantEvent);
  if (!first && !runWorkSection && statusRow === undefined) {
    return null;
  }
  const groupElementId = `chat-event-group-${group.beginEventId}`;
  const runId = firstRunIdForEvents(group.events);
  const statusTail = group.question ? (
    <ElicitationActionCard signals={group.question} variant="question" />
  ) : statusTailEvents?.length ? (
    <AssistantMessages events={statusTailEvents} thread={thread} />
  ) : statusRow ? (
    <RunStatusRowContent
      thread={thread}
      statusRow={statusRow}
      finalEvent={
        finalEvent ??
        group.events
          .filter((event) => {
            return event.eventType === "output.message";
          })
          .at(-1)
      }
    />
  ) : null;

  return (
    <div
      id={groupElementId}
      onContextMenu={menu}
      ref={turnOnRef}
      data-role="assistant"
      data-chat-run-id={runId}
      data-turn-created-at={group.events[0]?.createdAt}
      className={CHAT_THREAD_ASSISTANT_MESSAGE_GROUP_CLASS}
    >
      <ChatConversationLandingHighlight
        thread={thread}
        eventId={runWorkSection ? group.beginEventId : first?.id}
      />
      <div
        className={
          avatarColumn
            ? CHAT_THREAD_ASSISTANT_MESSAGE_ROW_CLASS
            : CHAT_THREAD_NAME_LINE_ASSISTANT_MESSAGE_ROW_CLASS
        }
      >
        {avatarColumn ? (
          <MyOkouAvatarButton>
            {modelAvatar ? (
              <ReplyModelAvatar model={group.runModel} />
            ) : (
              <OkouMessageAvatar
                size={36}
                animated={animateAvatar}
                className={REPLY_AVATAR_SIZE_CLASS}
              />
            )}
          </MyOkouAvatarButton>
        ) : (
          <AssistantNameLine />
        )}
        <div
          className={cn(
            "relative",
            CHAT_THREAD_RESPONSE_STACK_CLASS,
            avatarColumn && CHAT_THREAD_ASSISTANT_RESPONSE_COLUMN_CLASS,
          )}
        >
          {children}
          {statusTail ? (
            <div
              data-chat-run-status-tail
              className={CHAT_THREAD_RESPONSE_STACK_CLASS}
            >
              {statusTail}
            </div>
          ) : null}
        </div>
      </div>
      {!runWorkSection && !statusTail ? (
        <PagedGroupActions
          group={group}
          content={group.events
            .filter((event) => {
              return isChatEventContentTextType(event.eventType);
            })
            .map((m) => {
              return m.content;
            })
            .filter(Boolean)
            .join("\n\n")}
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

  if (isChatEventContentTextType(event.eventType) && event.content) {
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
          artifactLinkHoverCard
        />
      </ChatAssistantMessageBody>
    );
  }

  return null;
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
  const numberFormat = useGet(numberFormat$);
  const total = numberFormat.format(usage.totalCredits);
  const displayRows = buildCreditUsageDisplayRows(
    usage.breakdown.flatMap((kindBreakdown) => {
      return kindBreakdown.providers.map((providerBreakdown) => {
        return {
          kind: kindBreakdown.kind,
          provider: providerBreakdown.provider,
          ...(providerBreakdown.displayName !== undefined
            ? { displayName: providerBreakdown.displayName }
            : {}),
          credits: Math.max(0, providerBreakdown.credits),
        };
      });
    }),
  );

  return (
    <Popover open={open} onOpenChange={setOpen}>
      <PopoverTrigger
        render={
          <button
            type="button"
            className="relative inline-flex h-7 items-center gap-1 rounded-md px-1.5 text-xs font-medium text-muted-foreground hover:bg-state-hover hover:text-foreground transition-colors duration-150 pointer-coarse:before:absolute pointer-coarse:before:inset-x-0 pointer-coarse:before:-inset-y-2"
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
                  {numberFormat.format(row.credits)}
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
  const viewSignal = useViewSignal();
  const { t } = useTranslation();
  const rootSignal = useGet(rootSignal$);
  const openArtifact = useSet(openMarkdownArtifact$);
  const previewSupported =
    useLastResolved(card.signals.previewSupported$) ??
    card.signals.previewSupported;
  const display = useLastResolved(card.signals.descriptor$) ?? card.signals;
  const download = useAttachmentLink(previewSupported ? null : display);
  const name = relatedArtifactDisplayName(card);
  const host = relatedArtifactHost(card.signals.url);
  const kind = artifactFallbackSubtitle(
    card.signals.kind,
    card.signals.filename,
  );
  const label = previewSupported
    ? t(
        ($) => {
          return $.chat.attachments.previewFile;
        },
        { filename: name },
      )
    : t(
        ($) => {
          return $.artifacts.attachments.download;
        },
        { filename: name },
      );
  const rowClassName =
    "group/artifact h-auto w-full justify-start gap-3 rounded-xl px-3 py-2.5 text-left font-normal";
  const content = (
    <>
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
        className="shrink-0 text-muted-foreground"
      />
    </>
  );
  const previewAction = download ? (
    <DialogClose
      nativeButton={false}
      render={
        <a
          href={download.href}
          target="_blank"
          rel="noopener noreferrer"
          onClick={download.onClick}
          // The close primitive would otherwise announce the link as a button.
          role="link"
          className={cn(buttonVariants({ variant: "quiet" }), rowClassName)}
          aria-label={label}
          data-chat-run-related-artifact-url={card.signals.url}
        />
      }
    >
      {content}
    </DialogClose>
  ) : (
    <DialogClose
      render={
        <Button
          type="button"
          variant="quiet"
          className={rowClassName}
          aria-label={label}
          data-chat-run-related-artifact-url={card.signals.url}
          onClick={() => {
            detach(
              openArtifact(card, rootSignal, viewSignal),
              Reason.DomCallback,
            );
          }}
        />
      }
    >
      {content}
    </DialogClose>
  );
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
  const numberFormat = useGet(numberFormat$);
  if (cards.length === 0) {
    return null;
  }
  const title = t(($) => {
    return $.chat.run.relatedArtifacts;
  });
  const formattedCount = numberFormat.format(cards.length);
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
      <TooltipHint
        delay={300}
        side="bottom"
        render={
          <DialogTrigger
            render={
              <Button
                type="button"
                variant="quiet"
                size="xs"
                iconSize="sm"
                className="gap-1.5 px-2 text-xs tabular-nums"
                aria-label={triggerLabel}
                data-testid="chat-run-related-artifacts-trigger"
              >
                <Package />
                <span>{triggerLabel}</span>
              </Button>
            }
          />
        }
      >
        {title}
      </TooltipHint>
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
  hasContent,
  usageRunId,
  thread,
  estimateAction,
  onCopy,
  onShare,
  onFork,
  shareCopied,
  pdfAction,
  responseFeedback,
  relatedArtifacts,
}: {
  hasContent: boolean;
  usageRunId: string | undefined;
  thread: ChatPanelSignals;
  estimateAction?: ReactNode;
  onCopy: () => Promise<boolean>;
  onShare: ((audience: SharedThreadAudience) => void) | undefined;
  onFork?: () => void;
  shareCopied: boolean;
  pdfAction?: ReactNode;
  responseFeedback?: ReactNode;
  relatedArtifacts?: RunWorkSectionControl["remainingArtifactCards"];
}) {
  const { t } = useTranslation();
  return (
    <div
      className={cn(
        "flex min-w-0 flex-wrap items-center gap-1",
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
              <TooltipHint
                delay={300}
                side="bottom"
                render={
                  <Button
                    ref={ref}
                    type="button"
                    variant="quiet"
                    size="icon-xs"
                    iconSize="sm"
                    onClick={onClick}
                    data-desktop-action="copyReply"
                    aria-label={t(($) => {
                      return $.chat.actions.copyMessage;
                    })}
                  >
                    {copied ? <Check /> : <Copy />}
                  </Button>
                }
              >
                {copied
                  ? t(($) => {
                      return $.chat.actions.copied;
                    })
                  : t(($) => {
                      return $.chat.actions.copyMessage;
                    })}
              </TooltipHint>
            );
          }}
        />
      )}
      {onShare && <MessageShareMenu onShare={onShare} copied={shareCopied} />}
      {onFork && (
        <IconTooltip>
          <Button
            type="button"
            variant="quiet"
            size="icon-xs"
            iconSize="sm"
            aria-label={t(($) => {
              return $.chat.fork.fromHere;
            })}
            onClick={onFork}
            data-desktop-action="forkReply"
          >
            <Split />
          </Button>
        </IconTooltip>
      )}
      {pdfAction}
      {responseFeedback}
      {relatedArtifacts ? (
        <RelatedArtifactsDialog cards={relatedArtifacts} />
      ) : null}
      {estimateAction ??
        (usageRunId && <RunUsageChip runId={usageRunId} thread={thread} />)}
    </div>
  );
}

function PagedGroupActions({
  group,
  content,
  thread,
  shareEvents,
  estimateAction,
  relatedArtifacts,
  embedded = false,
}: {
  group: ChatEventGroup;
  content: string;
  thread: ChatPanelSignals;
  /** The assistant events this action bar shares, with their user prompt. */
  shareEvents: readonly EnrichedChatEvent[];
  estimateAction?: ReactNode;
  relatedArtifacts?: RunWorkSectionControl["remainingArtifactCards"];
  embedded?: boolean;
}) {
  const viewSignal = useViewSignal();
  const copyEvent = useSet(thread.copyEvent$);
  const startForward = useSet(thread.feedback.startForward$);
  const shareMessage = useSet(thread.sharing.shareMessage$);
  const copiedMessageEventId = useGet(thread.sharing.copiedMessageEventId$);
  const sharingPhase = useGet(thread.sharing.phase$);
  const { avatarColumn } = useGet(chatReplyLayout$);
  if (sharingPhase !== "idle") {
    return null;
  }

  const firstRunId = firstRunIdForEvents(group.events);
  const hasContent = content.length > 0;

  const handleCopy = () => {
    return copyEvent({ text: content, attachments: [] }, viewSignal);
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
  // A grouped answer can contain several outputs. Branch after its last one.
  const reply = persistedMessages.at(-1);
  const runId = reply?.runId;
  const handleFork =
    reply && runId
      ? () => {
          detach(
            startForward(
              {
                threadId: thread.threadId,
                runId,
                forkEventId: reply.id,
              },
              viewSignal,
            ),
            Reason.DomCallback,
          );
        }
      : undefined;
  const feedbackRunId = group.responseFeedbackRunId;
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
            shareMessage(shareEventIds, audience, viewSignal),
            Reason.DomCallback,
            "share chat message",
          );
        }
      : undefined;

  const actions = (
    <div className={CHAT_THREAD_ASSISTANT_MESSAGE_ACTIONS_CLASS}>
      <PagedGroupPrimaryActions
        hasContent={hasContent}
        usageRunId={group.showRunUsage ? firstRunId : undefined}
        thread={thread}
        estimateAction={estimateAction}
        onCopy={handleCopy}
        onShare={handleShare}
        onFork={handleFork}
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
        responseFeedback={
          feedbackRunId ? (
            <ChatResponseFeedbackActions
              key={feedbackRunId}
              signals={thread.responseFeedback}
              runId={feedbackRunId}
            />
          ) : undefined
        }
        relatedArtifacts={relatedArtifacts}
      />
    </div>
  );
  if (embedded || !avatarColumn) {
    return actions;
  }
  return (
    <div className={CHAT_THREAD_ASSISTANT_MESSAGE_ACTIONS_ROW_CLASS}>
      <div className="hidden transcript-wide:block" />
      {actions}
    </div>
  );
}
