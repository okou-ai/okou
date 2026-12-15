import {
  useWorkflowAccessDescription,
  useWorkflowCanEdit,
  WorkflowSharingControl,
} from "./workflow-sharing-control.tsx";
import { LoadingSkeleton } from "../components/loading-skeleton.tsx";
// Workflow detail hosts the instruction editor, supplementary file manager
// (SKILL.md is never shown), automations, visibility controls, metadata
// editing, slash use, copy, and delete.
import type { FormEvent, ReactNode } from "react";
import { Field } from "@base-ui/react/field";
import { useGet, useLastResolved, useLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { GMAIL_LABEL_NOT_FOUND_ERROR_CODE } from "@okouai/api-contracts/validators/workflows";
import type {
  ChatRunFinishedEventConfig,
  ChatRunFinishedRunStatus,
  GmailNewMessageEventConfig,
  WorkflowAutomationUpdateRequest,
  GithubDeploymentState,
  GithubDeploymentStatusCreatedEventConfig,
  GithubIssueCommentCreatedEventConfig,
  GithubIssueCommentSubjectFilter,
  GithubPullRequestAction,
  GithubPullRequestEventConfig,
  GithubPullRequestReviewState,
  GithubPullRequestReviewSubmittedEventConfig,
  GithubWorkflowJobCompletedEventConfig,
  GithubWorkflowRunCompletedEventConfig,
  GithubWorkflowRunConclusion,
  NotionPageContentUpdatedEventCreateConfig,
  WorkflowFileEntry,
  WorkflowFileMetadata,
  WorkflowDetailResponse,
  WorkflowSchedule,
  WorkflowScheduleType,
  WorkflowAutomationSummary,
} from "@okouai/api-contracts/contracts/workflows";
import {
  AlertTriangle,
  CalendarClock,
  ChevronDown,
  Clock,
  Copy,
  DatabasePlus,
  FilePen,
  FilePlus,
  FileText,
  History,
  Info,
  LayoutPanelTop,
  Link as LinkIcon,
  Loader2,
  Mail,
  MessageCircle,
  Play,
  Plus,
  Pencil,
  Repeat,
  Route,
  Trash,
  Upload,
  EllipsisVertical,
  Eye,
  Video,
  X,
  type LucideIcon,
} from "lucide-react";
import {
  surfaceVariants,
  Button,
  Checkbox,
  cn,
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
  DialogTrigger,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuRadioGroup,
  DropdownMenuRadioItem,
  DropdownMenuRadioItemIndicator,
  DropdownMenuTrigger,
  Input,
  Tabs,
  TabsList,
  TabsTrigger,
  Textarea,
  Toggle,
  ToggleGroup,
  Tooltip,
  TooltipContent,
  TooltipProvider,
  TooltipTrigger,
  BrandGithub,
  BrandNotion,
  buttonVariants,
} from "@okouai/ui";
import { useTranslation } from "react-i18next";

import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";
import {
  WorkflowRecapFlow,
  WorkflowRecapIcon,
} from "../components/workflow-recap-card.tsx";
import { currentLocale, i18n } from "../../i18n/index.ts";
import { ApiError } from "../../lib/api-error.ts";
import { user$ } from "../../signals/auth.ts";
import { brandName$ } from "../../signals/branding.ts";
import {
  automationFormDraft$,
  makePrivateWorkflowCopy$,
  allVisibleWorkflows$,
  createWorkflowAutomation$,
  createWorkflowWebhookAutomation$,
  createdWorkflowWebhookAutomation$,
  currentWorkflowId$,
  deleteWorkflowAutomation$,
  editingWorkflowAutomation$,
  isGoogleCalendarWorkflowAutomation,
  patchAutomationFormDraft$,
  patchWorkflowMetadataForm$,
  openWorkflowChat$,
  reloadWorkflows$,
  revealWebhookSecretAutomationId$,
  revealWorkflowWebhookSecret$,
  resetWorkflowMetadataForm$,
  selectedWorkflowFilePath$,
  setCreatedWorkflowWebhookAutomation$,
  setEditingWorkflowAutomation$,
  setRevealWebhookSecretAutomationId$,
  setSelectedWorkflowFilePath$,
  setWorkflowActionDialog$,
  setWorkflowDetailActiveTab$,
  setWorkflowFileDraft$,
  discardWorkflowFileDraft$,
  setWorkflowFileInput$,
  showWorkflowFilePicker$,
  setWorkflowAutomationCreateDialog$,
  scrollTargetedWorkflowAutomationIntoViewRef$,
  saveWorkflowAutomation$,
  updateWorkflow$,
  workflowActionDialog$,
  setWorkflowAutomationPickerCategory$,
  setWorkflowAutomationPickerOpen$,
  setWorkflowWebhookUpgradeDialogOpen$,
  workflowWebhookUpgradeDialogSource$,
  workflowDetailActiveTab$,
  workflowAutomationCreateDialog$,
  workflowAutomationPickerCategory$,
  workflowAutomationPickerOpen$,
  workflowFileDraft$,
  workflowFileEditorRevision$,
  workflowRecapStepsExpanded$,
  setWorkflowRecapStepsExpanded$,
  currentWorkflowDetail$,
  type WorkflowCronFields,
  type WorkflowCronFrequency,
  type WorkflowDetailTab,
  WORKFLOW_CREATION_FORMS,
  type WorkflowAutomationCreateDialog,
  type WorkflowAutomationFormDraft,
  type WorkflowAutomationFormRequest,
  type NotionPageContentUpdatedScopeMode,
  type GmailMatchField,
  type GmailMatchCondition,
  type GmailMatchOperator,
  type GmailTextOperator,
  type GoogleCalendarWorkflowAutomationSummary,
  workflowMetadataPatch$,
  targetedWorkflowAutomationId$,
} from "../../signals/workflows-page/workflows-signals.ts";
import {
  deleteWorkflowAndReturnToList$,
  deleteWorkflowFile$,
  runWorkflowAutomationAndOpenThread$,
  saveWorkflowFileDraft$,
  uploadWorkflowFiles$,
} from "../../signals/workflows-page/workflow-detail-actions.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { ROUTES } from "../../signals/route-paths.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { writeToClipboard } from "../../signals/okou-page/clipboard.ts";
import { orgPlanCapabilities$ } from "../../signals/okou-page/org-plan-capabilities.ts";
import {
  githubIntegrationData$,
  type GithubIntegrationData,
} from "../../signals/okou-page/github.ts";
import {
  displayMediumDateFormat$,
  displayMediumDateTimeFormat$,
  displayTimeZone$,
  utcTimeFormat$,
  utcWeekdayShortFormat$,
} from "../../signals/locale-formatters.ts";
import { Link } from "../router/link.tsx";
import {
  DetailPageBreadcrumbBar,
  DetailPageHeader,
  DetailPageMain,
  DetailPageShell,
} from "../components/detail-page-layout.tsx";
import { TiptapInstructionsEditor } from "../okou-page/tiptap-instructions-editor.tsx";
import { UnsavedBar } from "../okou-page/unsaved-bar.tsx";
import { InlineSettingsRow } from "../okou-page/components/inline-settings-row.tsx";
import { toast } from "@okouai/ui/components/ui/sonner";
import {
  AUTOMATION_TIMEZONE,
  buildGmailLabelAppliedEventConfig,
  buildGmailNewMessageEventConfig,
  buildUtcCronExpressionFromFields,
  chatRunFinishedStatusLabel,
  formatWorkflowCronScheduleLabel,
  formTextValue,
  GMAIL_TEXT_FIELD_NAMES,
  gmailTextFieldLabel,
  parseWorkflowCronFields,
  workflowAutomationMatchSummary,
  workflowEventTitle,
  WorkflowSelect,
  isGithubWorkflowAutomation,
  githubAutomationFilterValueLabel,
  WorkflowIntervalField,
  localDateTimeInputValue,
  readIntervalSchedule,
  readOnceSchedule,
  type GithubWorkflowAutomationSummary,
  isMarkdownPath,
  automationKindLabel,
  workflowTitle,
} from "./workflow-shared.tsx";
import { WorkflowTooltip } from "./workflow-list-shared.tsx";
import {
  AutomationListIcon,
  WorkflowAutomationEnabledSwitch,
  humanReadableAutomationRuleLabel,
  type ScheduleLabelFormat,
} from "../okou-page/workflow-automations-page.tsx";
import { emptyAutomationsImg } from "../okou-page/platform-assets.ts";
import {
  automationEventTarget$,
  revealAutomationEventLoadingRef$,
  switchAutomationEventWorkspace$,
  workflowAutomationEventAccess$,
} from "../../signals/workflows-page/workflow-automation-event.ts";
import { WorkflowWebhookUpgradeDialog } from "./workflow-webhook-upgrade-dialog.tsx";
import {
  GoogleCalendarRecoveryDialogs,
  GoogleCalendarReconnectAction,
} from "./google-calendar-recovery.tsx";

const AUTOMATION_FIELD_CLASS = "h-8 px-2 text-xs";
const WORKFLOW_EDIT_TEXTAREA_CLASS = "min-h-24 resize-y";

function WorkflowDialogFooter({
  busy,
  disabled = busy,
  icon = null,
  size = 14,
  spinnerClassName,
  label,
  cancelLabel,
  variant,
  onCancel,
  onConfirm,
}: {
  readonly busy: boolean;
  readonly disabled?: boolean;
  readonly icon?: ReactNode;
  readonly size?: 13 | 14;
  readonly spinnerClassName?: string;
  readonly label: ReactNode;
  readonly cancelLabel?: string;
  readonly variant?: "destructive";
  readonly onCancel: () => void;
  readonly onConfirm?: () => void;
}) {
  return (
    <DialogFooter>
      <Button
        type="button"
        variant="outline"
        disabled={busy}
        onClick={onCancel}
      >
        {cancelLabel ??
          i18n.t(($) => {
            return $.workflows.automations.common.cancel;
          })}
      </Button>
      <Button
        type={onConfirm ? "button" : "submit"}
        variant={variant}
        disabled={disabled}
        onClick={onConfirm}
      >
        {busy ? (
          <Loader2
            size={size}
            className={cn("animate-spin", spinnerClassName)}
          />
        ) : (
          icon
        )}
        {label}
      </Button>
    </DialogFooter>
  );
}

function workflowMetadataCopy() {
  return {
    aria: i18n.t(($) => {
      return $.workflows.detail.metadata.aria;
    }),
    description: i18n.t(($) => {
      return $.workflows.detail.metadata.description;
    }),
    descriptionHelp: i18n.t(($) => {
      return $.workflows.detail.metadata.descriptionHelp;
    }),
    name: i18n.t(($) => {
      return $.workflows.detail.metadata.name;
    }),
    nameHelp: i18n.t(($) => {
      return $.workflows.detail.metadata.nameHelp;
    }),
    namePlaceholder: i18n.t(($) => {
      return $.workflows.detail.metadata.namePlaceholder;
    }),
    saved: i18n.t(($) => {
      return $.workflows.detail.metadata.saved;
    }),
    slug: i18n.t(($) => {
      return $.workflows.detail.metadata.slug;
    }),
    slugTitle: i18n.t(($) => {
      return $.workflows.detail.metadata.slugTitle;
    }),
  };
}

function workflowWebhookCopy() {
  return {
    cancel: i18n.t(($) => {
      return $.workflows.automations.common.cancel;
    }),
    copy: i18n.t(($) => {
      return $.workflows.automations.webhook.copy;
    }),
    done: i18n.t(($) => {
      return $.workflows.automations.common.done;
    }),
    reveal: i18n.t(($) => {
      return $.workflows.automations.webhook.reveal;
    }),
    secret: i18n.t(($) => {
      return $.workflows.automations.webhook.secret;
    }),
    signedCurl: i18n.t(($) => {
      return $.workflows.automations.webhook.signedCurl;
    }),
    url: i18n.t(($) => {
      return $.workflows.automations.webhook.url;
    }),
  };
}

/** Visualization links resolve to another tab, so it is never rendered. */
type WorkflowDetailVisibleTab = Exclude<WorkflowDetailTab, "visualization">;

type GmailWorkflowAutomationSummary = Extract<
  WorkflowAutomationSummary,
  {
    readonly kind: "event";
    readonly eventType: "gmail-new-message" | "gmail-label-applied";
  }
>;

type WebhookWorkflowAutomationSummary = Extract<
  WorkflowAutomationSummary,
  { readonly kind: "event"; readonly eventType: "webhook-received" }
>;

const GMAIL_MATCH_FIELD_NAMES: readonly GmailMatchField[] = [
  "threadId",
  ...GMAIL_TEXT_FIELD_NAMES,
];

function gmailMatchFieldLabel(field: GmailMatchField): string {
  return field === "threadId"
    ? i18n.t(($) => {
        return $.workflows.automations.gmail.field.threadId;
      })
    : gmailTextFieldLabel(field);
}

const GMAIL_OPERATOR_SUFFIXES: Readonly<Record<GmailMatchOperator, string>> = {
  is: "",
  contains: "Contains",
  containsAny: "ContainsAny",
  doesNotContain: "DoesNotContain",
};

const GMAIL_TEXT_OPERATOR_NAMES: readonly GmailTextOperator[] = [
  "contains",
  "containsAny",
  "doesNotContain",
];

function gmailMatchOperatorLabel(operator: GmailMatchOperator): string {
  return i18n.t(($) => {
    return operator === "is"
      ? $.workflows.automations.gmail.operator.is
      : operator === "contains"
        ? $.workflows.automations.gmail.operator.contains
        : operator === "containsAny"
          ? $.workflows.automations.gmail.operator.containsAny
          : $.workflows.automations.gmail.operator.doesNotContain;
  });
}

const GITHUB_SUBJECT_FILTERS: readonly GithubIssueCommentSubjectFilter[] = [
  "both",
  "issues",
  "pull_requests",
];

function githubSubjectLabel(value: GithubIssueCommentSubjectFilter): string {
  return i18n.t(($) => {
    return value === "both"
      ? $.workflows.automations.github.issuesAndPullRequests
      : value === "issues"
        ? $.workflows.automations.github.issuesOnly
        : $.workflows.automations.github.pullRequestsOnly;
  });
}

const GITHUB_PULL_REQUEST_ACTIONS: readonly GithubPullRequestAction[] = [
  "opened",
  "reopened",
  "closed",
  "ready_for_review",
  "converted_to_draft",
  "synchronize",
  "enqueued",
  "dequeued",
  "labeled",
  "unlabeled",
];

function githubPullRequestActionLabel(action: GithubPullRequestAction): string {
  return i18n.t(($) => {
    return action === "opened"
      ? $.workflows.automations.github.pullRequestActionOpened
      : action === "reopened"
        ? $.workflows.automations.github.pullRequestActionReopened
        : action === "closed"
          ? $.workflows.automations.github.pullRequestActionClosed
          : action === "ready_for_review"
            ? $.workflows.automations.github.pullRequestActionReadyForReview
            : action === "converted_to_draft"
              ? $.workflows.automations.github.pullRequestActionConvertedToDraft
              : action === "synchronize"
                ? $.workflows.automations.github.pullRequestActionSynchronize
                : action === "enqueued"
                  ? $.workflows.automations.github.pullRequestActionEnqueued
                  : action === "dequeued"
                    ? $.workflows.automations.github.pullRequestActionDequeued
                    : action === "labeled"
                      ? $.workflows.automations.github.pullRequestActionLabeled
                      : $.workflows.automations.github
                          .pullRequestActionUnlabeled;
  });
}

const GITHUB_WORKFLOW_RUN_CONCLUSION_OPTIONS: readonly GithubWorkflowRunConclusion[] =
  [
    "success",
    "failure",
    "cancelled",
    "timed_out",
    "action_required",
    "neutral",
    "skipped",
    "stale",
    "startup_failure",
  ];

const GITHUB_REVIEW_STATE_OPTIONS: readonly GithubPullRequestReviewState[] = [
  "approved",
  "changes_requested",
  "commented",
];

const GITHUB_DEPLOYMENT_STATE_OPTIONS: readonly GithubDeploymentState[] = [
  "success",
  "failure",
  "error",
  "pending",
  "in_progress",
  "queued",
  "waiting",
  "inactive",
];

const WORKFLOW_CRON_FREQUENCIES: readonly WorkflowCronFrequency[] = [
  "every_day",
  "every_weekday",
  "every_week",
  "every_month",
  "custom",
];

function workflowCronFrequencyLabel(frequency: WorkflowCronFrequency): string {
  return i18n.t(($) => {
    return frequency === "every_day"
      ? $.workflows.automations.schedule.everyDay
      : frequency === "every_weekday"
        ? $.workflows.automations.schedule.everyWeekday
        : frequency === "every_week"
          ? $.workflows.automations.schedule.everyWeek
          : frequency === "every_month"
            ? $.workflows.automations.schedule.everyMonth
            : $.workflows.automations.schedule.customCron;
  });
}

const WORKFLOW_CRON_HOUR_OPTIONS: readonly number[] = Array.from(
  { length: 24 },
  (_, index) => {
    return index;
  },
);

const WORKFLOW_CRON_MINUTE_OPTIONS: readonly number[] = Array.from(
  { length: 12 },
  (_, index) => {
    return index * 5;
  },
);

function workflowDayOfWeekOptions(
  weekdayFormat: Intl.DateTimeFormat,
): readonly (readonly [string, string])[] {
  return ["1", "2", "3", "4", "5", "6", "0"].map((value) => {
    return [
      value,
      weekdayFormat.format(new Date(Date.UTC(2024, 0, 7 + Number(value)))),
    ] as const;
  });
}

function isGmailWorkflowAutomation(
  automation: WorkflowAutomationSummary,
): automation is GmailWorkflowAutomationSummary {
  return (
    automation.kind === "event" &&
    (automation.eventType === "gmail-new-message" ||
      automation.eventType === "gmail-label-applied")
  );
}

function isWebhookWorkflowAutomation(
  automation: WorkflowAutomationSummary,
): automation is WebhookWorkflowAutomationSummary {
  return (
    automation.kind === "event" && automation.eventType === "webhook-received"
  );
}

function copyText(value: string): void {
  detach(writeToClipboard(value), Reason.DomCallback);
}

export function WorkflowAutomationEventPage() {
  const { t } = useTranslation();
  const access = useLoadable(workflowAutomationEventAccess$);
  const target = useGet(automationEventTarget$);
  const revealLoading = useSet(revealAutomationEventLoadingRef$);
  const retry = useSet(reloadWorkflows$);
  const signal = useGet(pageSignal$);
  const [switching, switchWorkspace] = useLoadableSet(
    switchAutomationEventWorkspace$,
  );
  if (
    !target ||
    (access.state === "hasData" && access.data.status === "ready")
  ) {
    // Ordinary tabs clear the query in place. Keep their mounted page and focus;
    // normal workflow API authorization still owns access without that query.
    return <WorkflowDetailPage />;
  }
  if (access.state === "loading") {
    return (
      <DetailPageShell>
        <main className="flex min-h-0 flex-1 p-6">
          <div
            hidden
            ref={revealLoading}
            className="mx-auto w-full max-w-[900px]"
          >
            <LoadingSkeleton
              className="w-full max-w-[900px]"
              label={t(($) => {
                return $.feedEvents.automationDisabled.loadingAutomation;
              })}
            />
          </div>
        </main>
      </DetailPageShell>
    );
  }
  return (
    <DetailPageShell>
      <DetailPageHeader>
        <h1 className="text-lg font-semibold tracking-tight sm:text-xl">
          {t(($) => {
            return $.feedEvents.automationDisabled.viewAutomation;
          })}
        </h1>
      </DetailPageHeader>
      <DetailPageMain>
        <div className="mx-auto flex max-w-[900px] flex-col items-start gap-4 text-sm">
          {access.state === "hasError" ? (
            <>
              <p role="status" className="text-muted-foreground">
                {t(($) => {
                  return $.feedEvents.automationDisabled.loadFailed;
                })}
              </p>
              <Button variant="outline" onClick={retry}>
                {t(($) => {
                  return $.feedEvents.retry;
                })}
              </Button>
            </>
          ) : access.data.status === "switchWorkspace" ? (
            <>
              <p className="text-muted-foreground">
                {t(
                  ($) => {
                    return $.feedEvents.automationDisabled.otherWorkspace;
                  },
                  {
                    workspace:
                      access.data.workspaceName.trim() ||
                      t(($) => {
                        return $.feedEvents.automationDisabled
                          .workspaceFallback;
                      }),
                  },
                )}
              </p>
              <Button
                variant="neutral"
                pending={switching.state === "loading"}
                onClick={() => {
                  detach(switchWorkspace(signal), Reason.DomCallback);
                }}
              >
                {t(($) => {
                  return $.feedEvents.automationDisabled.switchWorkspace;
                })}
              </Button>
              {switching.state === "hasError" && (
                <p role="status" className="text-destructive">
                  {t(($) => {
                    return $.feedEvents.automationDisabled.switchFailed;
                  })}
                </p>
              )}
            </>
          ) : (
            <p role="status" className="text-muted-foreground">
              {t(($) => {
                return $.feedEvents.automationDisabled.unavailable;
              })}
            </p>
          )}
          <Link
            pathname={ROUTES.workflows}
            className={buttonVariants({ variant: "quiet", size: "sm" })}
          >
            {t(($) => {
              return $.feedEvents.automationDisabled.backToWorkflows;
            })}
          </Link>
        </div>
      </DetailPageMain>
    </DetailPageShell>
  );
}

export function WorkflowDetailPage() {
  const { t } = useTranslation();
  const brandName = useGet(brandName$);
  const workflowId = useGet(currentWorkflowId$);

  if (!workflowId) {
    return null;
  }

  return (
    <>
      <title>{`${t(($) => {
        return $.workflows.common.workflow;
      })} | ${brandName}`}</title>
      <GoogleCalendarRecoveryDialogs />
      <WorkflowDetailContent />
    </>
  );
}

function WorkflowDetailContent() {
  useTranslation();
  const detail$ = currentWorkflowDetail$;
  const detailLoadable = useLoadable(detail$);
  const lastResolvedDetail = useLastResolved(detail$);
  const detail =
    detailLoadable.state === "hasData"
      ? detailLoadable.data
      : (lastResolvedDetail ?? null);
  const requestedTab = useGet(workflowDetailActiveTab$);
  const overviewLayout =
    useLastResolved(featureSwitches$)?.[FeatureSwitchKey.WorkflowRecap] ===
    true;
  // The overview now carries the recap flow, so old visualization links land
  // there; without the switch they keep opening the instructions.
  const activeTab: WorkflowDetailVisibleTab =
    requestedTab === "visualization"
      ? overviewLayout
        ? "automations"
        : "instructions"
      : requestedTab;
  const setActiveTab = useSet(setWorkflowDetailActiveTab$);

  if (!detail && detailLoadable.state !== "hasData") {
    return <DetailSkeleton />;
  }

  const archived = detail?.official?.definitionLifecycle === "retired";
  return (
    <DetailPageShell>
      <WorkflowBreadcrumb detail={detail} />
      {detail?.official ? (
        <DetailPageHeader>
          <h1 className="text-lg font-semibold tracking-tight sm:text-xl">
            {workflowTitle(detail)}
          </h1>
          {(!archived || detail.description) && (
            <p className="mt-2 text-sm text-muted-foreground">
              {archived
                ? detail.description
                : i18n.t(($) => {
                    return $.feedEvents.automationDisabled.systemManaged;
                  })}
            </p>
          )}
        </DetailPageHeader>
      ) : (
        <DetailHeader
          detail={detail}
          activeTab={activeTab}
          onTabChange={setActiveTab}
          overviewLayout={overviewLayout}
        />
      )}
      <DetailPageMain>
        {detail ? (
          archived ? (
            <WorkflowInstructionsTab detail={detail} />
          ) : detail.official ? (
            <AutomationsSection detail={detail} readOnly />
          ) : (
            <WorkflowTabContent
              activeTab={activeTab}
              detail={detail}
              overviewLayout={overviewLayout}
            />
          )
        ) : (
          <p className="text-sm text-muted-foreground">
            {i18n.t(($) => {
              return $.workflows.detail.notFound;
            })}
          </p>
        )}
      </DetailPageMain>
    </DetailPageShell>
  );
}

function WorkflowBreadcrumb({
  detail,
}: {
  readonly detail: WorkflowDetailResponse | null;
}) {
  if (!detail) {
    return (
      <DetailPageBreadcrumbBar>
        <div className="h-7 w-56 rounded-md bg-muted/50" aria-hidden="true" />
      </DetailPageBreadcrumbBar>
    );
  }

  return (
    <DetailPageBreadcrumbBar>
      <Link
        pathname={ROUTES.workflows}
        className="inline-flex min-w-0 items-center gap-1 rounded-md px-1.5 py-0.5 text-inherit no-underline transition-colors hover:bg-state-hover hover:text-foreground"
      >
        <Route size={14} className="shrink-0" />
        <span className="truncate">
          {i18n.t(($) => {
            return $.workflows.common.workflows;
          })}
        </span>
      </Link>
      <span className="select-none text-muted-foreground/40">/</span>
      <span className="min-w-0 truncate rounded-md px-1.5 py-0.5 font-medium text-foreground">
        {workflowTitle(detail)}
      </span>
    </DetailPageBreadcrumbBar>
  );
}

function WorkflowHeaderIcon({
  automation,
}: {
  readonly automation: WorkflowAutomationSummary | undefined;
}) {
  if (automation) {
    return <AutomationListIcon automation={automation} size="md" />;
  }
  return (
    <span className="flex h-14 w-14 shrink-0 items-center justify-center rounded-2xl bg-gray-100 text-muted-foreground sm:h-16 sm:w-16">
      <Route size={28} />
    </span>
  );
}

function DetailHeader({
  detail,
  activeTab,
  onTabChange,
  overviewLayout,
}: {
  readonly detail: WorkflowDetailResponse | null;
  readonly activeTab: WorkflowDetailVisibleTab;
  readonly onTabChange: (tab: WorkflowDetailTab) => void;
  readonly overviewLayout: boolean;
}) {
  return (
    <DetailPageHeader>
      {detail ? (
        <>
          <div className="flex items-center justify-between gap-3">
            <div className="flex min-w-0 items-center gap-3">
              {overviewLayout && detail.recap ? (
                <WorkflowRecapIcon
                  icon={detail.recap.icon}
                  size={28}
                  className="h-14 w-14 rounded-2xl sm:h-16 sm:w-16"
                />
              ) : (
                <WorkflowHeaderIcon automation={detail.automations[0]} />
              )}
              <div className="flex min-w-0 flex-col justify-center">
                <WorkflowTooltip workflow={detail}>
                  <h1
                    tabIndex={0}
                    className="w-fit max-w-full cursor-help truncate text-lg font-semibold tracking-tight text-foreground underline decoration-foreground/40 decoration-dotted decoration-[1px] underline-offset-2 sm:text-xl"
                  >
                    {workflowTitle(detail)}
                  </h1>
                </WorkflowTooltip>
                <p className="mt-1.5 max-w-full truncate text-sm text-muted-foreground">
                  /{detail.name}
                </p>
              </div>
            </div>
            <WorkflowChatButton detail={detail} />
          </div>
          <div className="@container mt-4 flex flex-wrap items-center gap-2 sm:mt-6">
            <WorkflowTabNav
              activeTab={activeTab}
              onTabChange={onTabChange}
              overviewLayout={overviewLayout}
            />
            {activeTab === "automations" && !overviewLayout ? (
              <AutomationCreateAction />
            ) : null}
            {activeTab === "instructions" ? (
              <WorkflowFilePicker detail={detail} />
            ) : null}
          </div>
        </>
      ) : (
        <div className="animate-pulse space-y-3">
          <div className="h-5 w-48 rounded bg-muted" />
          <div className="h-4 w-72 rounded bg-muted" />
          <div className="mt-4 h-9 w-80 rounded bg-muted" />
        </div>
      )}
    </DetailPageHeader>
  );
}

function WorkflowTabNav({
  activeTab,
  onTabChange,
  overviewLayout,
}: {
  readonly activeTab: WorkflowDetailVisibleTab;
  readonly onTabChange: (tab: WorkflowDetailTab) => void;
  readonly overviewLayout: boolean;
}) {
  const tabItems: {
    value: WorkflowDetailVisibleTab;
    label: string;
    icon: LucideIcon;
  }[] = [
    overviewLayout
      ? {
          value: "automations",
          icon: LayoutPanelTop,
          label: i18n.t(($) => {
            return $.workflows.detail.overview.tab;
          }),
        }
      : {
          value: "automations",
          icon: Clock,
          label: i18n.t(($) => {
            return $.workflows.list.automations;
          }),
        },
    {
      value: "instructions",
      icon: FileText,
      label: i18n.t(($) => {
        return $.workflows.common.instructions;
      }),
    },
    {
      value: "info",
      icon: Info,
      label: i18n.t(($) => {
        return $.workflows.common.settings;
      }),
    },
  ];
  return (
    <Tabs
      value={activeTab}
      onValueChange={(tab) => {
        onTabChange(tab as WorkflowDetailTab);
      }}
      className="min-w-0 flex-1 @[544px]:flex-auto"
    >
      <div className="@[544px]:hidden">
        <WorkflowSelect
          items={tabItems}
          value={activeTab}
          ariaLabel={i18n.t(($) => {
            return $.workflows.detail.sectionNavigation;
          })}
          onValueChange={(tab) => {
            if (tab !== activeTab) {
              onTabChange(tab);
            }
          }}
        />
      </div>
      <TabsList className="hidden max-w-full @[544px]:inline-flex">
        {tabItems.map(({ value, label, icon: Icon }) => {
          return (
            <TabsTrigger
              key={value}
              value={value}
              className="min-w-0 shrink @max-[600px]:gap-1 @max-[600px]:px-1.5"
            >
              <Icon size={14} />
              <span className="truncate">{label}</span>
            </TabsTrigger>
          );
        })}
      </TabsList>
    </Tabs>
  );
}

function AutomationCreateAction() {
  const setCreateDialog = useSet(setWorkflowAutomationCreateDialog$);
  const setWebhookUpgradeDialogOpen = useSet(
    setWorkflowWebhookUpgradeDialogOpen$,
  );
  const capabilities = useLastResolved(orgPlanCapabilities$);
  const webhookTierEligible =
    capabilities?.workflowWebhookAutomationAllowed ?? true;

  return (
    <AutomationCreateMenu
      onSelect={(kind) => {
        if (kind === "webhook" && !webhookTierEligible) {
          setWebhookUpgradeDialogOpen(true);
          return;
        }
        setCreateDialog(kind);
      }}
      webhookTierEligible={webhookTierEligible}
    />
  );
}

function WorkflowChatButton({
  detail,
}: {
  readonly detail: WorkflowDetailResponse;
}) {
  const pageSignal = useGet(pageSignal$);
  const [openLoadable, openWorkflowChat] = useLoadableSet(openWorkflowChat$);
  const opening = openLoadable.state === "loading";

  const chatLabel = i18n.t(
    ($) => {
      return $.workflows.detail.refineWith;
    },
    { assistantName: "Okou" },
  );

  return (
    <Button
      variant="neutral"
      size="sm"
      type="button"
      aria-label={chatLabel}
      className="max-w-[220px] shrink-0 gap-1.5"
      disabled={opening}
      onClick={() => {
        detach(
          openWorkflowChat(detail.id, pageSignal),
          Reason.DomCallback,
          "open workflow chat",
        );
      }}
    >
      {opening ? (
        <Loader2 size={14} className="shrink-0 animate-spin" />
      ) : (
        <MessageCircle size={14} className="shrink-0" />
      )}
      <span className="truncate">{chatLabel}</span>
    </Button>
  );
}

function WorkflowTabContent({
  activeTab,
  detail,
  overviewLayout,
}: {
  readonly activeTab: WorkflowDetailVisibleTab;
  readonly detail: WorkflowDetailResponse;
  readonly overviewLayout: boolean;
}) {
  const content = (() => {
    switch (activeTab) {
      case "automations": {
        return overviewLayout ? (
          <WorkflowOverviewTab detail={detail} />
        ) : (
          <AutomationsSection detail={detail} />
        );
      }
      case "instructions": {
        return <WorkflowInstructionsTab detail={detail} />;
      }
      case "info": {
        return <WorkflowInfoTab detail={detail} merged={overviewLayout} />;
      }
    }
  })();

  return (
    <>
      <ShadowWarning detail={detail} />
      {content}
    </>
  );
}

function WorkflowOverviewTab({
  detail,
}: {
  readonly detail: WorkflowDetailResponse;
}) {
  const stepsExpanded = useGet(workflowRecapStepsExpanded$);
  const setStepsExpanded = useSet(setWorkflowRecapStepsExpanded$);
  return (
    <div className="mx-auto flex max-w-[900px] flex-col gap-6">
      <section
        aria-labelledby="workflow-overview-triggers"
        className="flex flex-col gap-3"
      >
        <div className="flex min-h-9 items-center justify-between gap-3">
          <h2
            id="workflow-overview-triggers"
            className="text-sm font-semibold text-foreground"
          >
            {i18n.t(($) => {
              return $.workflows.detail.overview.triggers;
            })}
          </h2>
          <AutomationCreateAction />
        </div>
        <AutomationsSection detail={detail} compactEmpty />
      </section>
      {detail.recap ? (
        <section
          aria-labelledby="workflow-overview-flow"
          className="flex flex-col gap-3"
        >
          <h2
            id="workflow-overview-flow"
            className="text-sm font-semibold text-foreground"
          >
            {i18n.t(($) => {
              return $.workflows.detail.overview.flow;
            })}
          </h2>
          <WorkflowRecapFlow
            recap={detail.recap}
            expanded={stepsExpanded}
            onExpandedChange={setStepsExpanded}
          />
        </section>
      ) : null}
    </div>
  );
}

function WorkflowCopyRow() {
  const setActionDialog = useSet(setWorkflowActionDialog$);
  return (
    <InlineSettingsRow
      label={i18n.t(($) => {
        return $.workflows.workspace.makePrivateCopy;
      })}
      description={i18n.t(($) => {
        return $.workflows.workspace.copyDescription;
      })}
      alignControls="center"
    >
      <Button
        type="button"
        variant="neutral"
        size="sm"
        className="h-9 gap-2 rounded-lg"
        onClick={() => {
          setActionDialog("copy");
        }}
      >
        <Copy size={14} />
        {i18n.t(($) => {
          return $.workflows.workspace.makePrivateCopy;
        })}
      </Button>
    </InlineSettingsRow>
  );
}

function WorkflowDeleteButton() {
  const setActionDialog = useSet(setWorkflowActionDialog$);
  return (
    <Button
      type="button"
      variant="outline"
      size="sm"
      className="h-9 gap-2 rounded-lg border-destructive/40 px-4 text-destructive hover:bg-destructive/10 hover:text-destructive"
      onClick={() => {
        setActionDialog("delete");
      }}
    >
      <Trash size={14} />
      {i18n.t(($) => {
        return $.workflows.common.deleteWorkflow;
      })}
    </Button>
  );
}

function WorkflowActionDialogs({
  detail,
}: {
  readonly detail: WorkflowDetailResponse;
}) {
  const actionDialog = useGet(workflowActionDialog$);
  const setActionDialog = useSet(setWorkflowActionDialog$);
  return (
    <>
      <WorkflowCopyDialog
        detail={detail}
        open={actionDialog === "copy"}
        onOpenChange={(open) => {
          setActionDialog(open ? "copy" : null);
        }}
      />
      <WorkflowDeleteDialog
        detail={detail}
        open={actionDialog === "delete"}
        onOpenChange={(open) => {
          setActionDialog(open ? "delete" : null);
        }}
      />
    </>
  );
}

function WorkflowInfoTab({
  detail,
  merged,
}: {
  readonly detail: WorkflowDetailResponse;
  readonly merged: boolean;
}) {
  if (merged) {
    return (
      <div className="mx-auto flex max-w-[900px] flex-col gap-4">
        <div
          className={surfaceVariants({
            className: "overflow-hidden p-4 sm:p-5",
          })}
        >
          <WorkflowMetadataForm detail={detail} embedded />
          <WorkflowAccessSetting detail={detail} />
          <WorkflowCopyRow />
          {detail.canManage ? (
            <InlineSettingsRow
              label={i18n.t(($) => {
                return $.workflows.detail.delete.dangerTitle;
              })}
              description={i18n.t(($) => {
                return $.workflows.detail.delete.dangerDescription;
              })}
              alignControls="center"
            >
              <WorkflowDeleteButton />
            </InlineSettingsRow>
          ) : null}
        </div>
        <WorkflowActionDialogs detail={detail} />
      </div>
    );
  }

  return (
    <div className="mx-auto flex max-w-[900px] flex-col gap-4">
      <WorkflowMetadataForm detail={detail} />
      <div className={surfaceVariants({ className: "overflow-hidden" })}>
        <div className="p-4 sm:p-5">
          <WorkflowAccessSetting detail={detail} />
          <WorkflowCopyRow />
        </div>
      </div>
      {detail.canManage ? (
        <div className={surfaceVariants({ className: "overflow-hidden" })}>
          <div className="p-4 sm:p-5">
            <div className="flex flex-col gap-3 sm:flex-row sm:items-center sm:justify-between sm:gap-6">
              <div className="min-w-0 sm:max-w-[46%]">
                <h3 className="text-sm font-medium text-foreground">
                  {i18n.t(($) => {
                    return $.workflows.detail.delete.dangerTitle;
                  })}
                </h3>
                <p className="mt-1 text-xs leading-snug text-muted-foreground">
                  {i18n.t(($) => {
                    return $.workflows.detail.delete.dangerDescription;
                  })}
                </p>
              </div>
              <div className="flex w-full shrink-0 justify-end sm:w-auto">
                <WorkflowDeleteButton />
              </div>
            </div>
          </div>
        </div>
      ) : null}
      <WorkflowActionDialogs detail={detail} />
    </div>
  );
}

interface WorkflowMetadataValues {
  readonly displayName: string;
  readonly name: string;
  readonly description: string;
}

function workflowMetadataDefaults(
  detail: WorkflowDetailResponse,
): WorkflowMetadataValues {
  return {
    displayName: detail.displayName ?? "",
    name: detail.name,
    description: detail.description ?? "",
  };
}

function isValidWorkflowSlug(value: string): boolean {
  return /^[a-z0-9][a-z0-9-]*[a-z0-9]$/.test(value);
}

function WorkflowMetadataFields({
  detail,
  disabled,
  onPatch,
  values,
}: {
  readonly detail: WorkflowDetailResponse;
  readonly disabled: boolean;
  readonly onPatch: (patch: Partial<WorkflowMetadataValues>) => void;
  readonly values: WorkflowMetadataValues;
}) {
  const copy = workflowMetadataCopy();
  const slugCommand = `/${values.name.trim() || "slug"}`;

  return (
    <>
      <InlineSettingsRow
        label={copy.name}
        description={copy.nameHelp}
        wideControls
      >
        <Input
          id="workflow-edit-display-name"
          name="displayName"
          aria-label={copy.name}
          value={values.displayName}
          onChange={(event) => {
            onPatch({ displayName: event.currentTarget.value });
          }}
          disabled={disabled}
          placeholder={copy.namePlaceholder}
          maxLength={256}
          className="h-9 w-full"
        />
      </InlineSettingsRow>
      <InlineSettingsRow
        label={copy.slug}
        description={
          detail.shadowedBy
            ? i18n.t(
                ($) => {
                  return $.workflows.workspace.overrideHelp;
                },
                { name: detail.name },
              )
            : `${i18n.t(
                ($) => {
                  return $.workflows.detail.metadata.slugHelp;
                },
                { command: slugCommand },
              )} ${copy.slugTitle}`
        }
        wideControls
      >
        <Input
          id="workflow-edit-slug"
          name="name"
          aria-label={copy.slug}
          value={values.name}
          onChange={(event) => {
            onPatch({ name: event.currentTarget.value });
          }}
          disabled={disabled}
          placeholder={i18n.t(($) => {
            return $.workflows.detail.metadata.slugPlaceholder;
          })}
          maxLength={64}
          required
          minLength={2}
          pattern="[a-z0-9][a-z0-9-]*[a-z0-9]"
          aria-description={copy.slugTitle}
          autoCapitalize="none"
          autoComplete="off"
          spellCheck={false}
          className="h-9 w-full"
        />
      </InlineSettingsRow>
      <InlineSettingsRow
        label={copy.description}
        description={i18n.t(($) => {
          return $.workflows.workspace.descriptionHelp;
        })}
        wideControls
      >
        <Textarea
          id="workflow-edit-description"
          name="description"
          aria-label={copy.description}
          value={values.description}
          onChange={(event) => {
            onPatch({ description: event.currentTarget.value });
          }}
          disabled={disabled}
          rows={3}
          maxLength={1024}
          className={WORKFLOW_EDIT_TEXTAREA_CLASS}
        />
      </InlineSettingsRow>
    </>
  );
}

function WorkflowMetadataForm({
  detail,
  embedded = false,
}: {
  readonly detail: WorkflowDetailResponse;
  /** Render the fields as rows of an enclosing settings card. */
  readonly embedded?: boolean;
}) {
  const copy = workflowMetadataCopy();
  const pageSignal = useGet(pageSignal$);
  const patch = useGet(workflowMetadataPatch$);
  const patchForm = useSet(patchWorkflowMetadataForm$);
  const resetForm = useSet(resetWorkflowMetadataForm$);
  const [saveLoadable, updateWorkflow] = useLoadableSet(updateWorkflow$);
  const saving = saveLoadable.state === "loading";
  const canEdit = useWorkflowCanEdit(detail);
  const disabled = !canEdit || saving;
  const defaults = workflowMetadataDefaults(detail);
  const values =
    canEdit && patch?.workflowId === detail.id
      ? { ...defaults, ...patch }
      : defaults;
  const dirty =
    values.displayName !== defaults.displayName ||
    values.name !== defaults.name ||
    values.description !== defaults.description;
  const patchValues = (patch: Partial<WorkflowMetadataValues>) => {
    if (!canEdit || saving) {
      return;
    }
    patchForm({ workflowId: detail.id, patch });
  };
  const save = () => {
    if (!canEdit) {
      return;
    }
    const nextDisplayName = values.displayName.trim();
    const nextName = values.name.trim();
    const nextDescription = values.description.trim();
    if (!isValidWorkflowSlug(nextName)) {
      return;
    }
    detach(
      (async () => {
        await updateWorkflow(
          {
            workflowId: detail.id,
            body: {
              name: nextName,
              displayName: nextDisplayName || null,
              description: nextDescription || null,
            },
          },
          pageSignal,
        );
        toast.success(copy.saved);
      })(),
      Reason.DomCallback,
    );
  };

  return (
    <>
      <form
        aria-label={copy.aria}
        className={
          embedded
            ? "border-b border-border/50"
            : surfaceVariants({ className: "overflow-hidden p-4 sm:p-5" })
        }
        onSubmit={(event: FormEvent<HTMLFormElement>) => {
          event.preventDefault();
          if (!event.currentTarget.checkValidity()) {
            return;
          }
          save();
        }}
      >
        <WorkflowMetadataFields
          detail={detail}
          disabled={disabled}
          onPatch={patchValues}
          values={values}
        />
      </form>
      {canEdit && dirty ? (
        <UnsavedBar onDiscard={resetForm} onSave={save} saving={saving} />
      ) : null}
    </>
  );
}

function WorkflowInstructionsTab({
  detail,
}: {
  readonly detail: WorkflowDetailResponse;
}) {
  return (
    <div className="mx-auto flex max-w-[900px] flex-col gap-3">
      <div
        className={surfaceVariants({ className: "overflow-hidden px-5 pb-5" })}
      >
        <WorkflowFilePreview detail={detail} />
      </div>
    </div>
  );
}

function ShadowWarning({
  detail,
}: {
  readonly detail: WorkflowDetailResponse;
}) {
  if (!detail.shadowedBy) {
    return null;
  }

  return (
    <div className="mb-4 flex flex-wrap items-center gap-2 rounded-md border border-amber-500/30 bg-amber-500/10 px-3 py-2 text-sm text-amber-800 dark:text-amber-200">
      <AlertTriangle size={16} className="shrink-0" />
      <span>
        {i18n.t(
          ($) => {
            return $.workflows.workspace.overrideHelp;
          },
          { name: detail.name },
        )}
      </span>
      <Link
        pathname={ROUTES.workflowDetailInstructions}
        options={{ pathParams: { workflowId: detail.shadowedBy.id } }}
        className="font-medium underline hover:text-foreground"
      >
        {i18n.t(($) => {
          return $.workflows.workspace.openPrivateCopy;
        })}
      </Link>
    </div>
  );
}

function WorkflowAccessSetting({
  detail,
}: {
  readonly detail: WorkflowDetailResponse;
}) {
  const accessDescription = useWorkflowAccessDescription(detail);
  return (
    <InlineSettingsRow
      label={i18n.t(($) => {
        return $.workflows.detail.access.label;
      })}
      description={accessDescription}
      alignControls="center"
    >
      <WorkflowSharingControl detail={detail} />
    </InlineSettingsRow>
  );
}

function WorkflowDeleteDialog({
  detail,
  open,
  onOpenChange,
}: {
  readonly detail: WorkflowDetailResponse;
  readonly open: boolean;
  readonly onOpenChange: (open: boolean) => void;
}) {
  const pageSignal = useGet(pageSignal$);
  const [deleteLoadable, deleteWorkflowAndReturnToList] = useLoadableSet(
    deleteWorkflowAndReturnToList$,
  );
  const deleting = deleteLoadable.state === "loading";

  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent>
        <DialogHeader>
          <DialogTitle>
            {i18n.t(($) => {
              return $.workflows.detail.delete.title;
            })}
          </DialogTitle>
          <DialogDescription>
            {i18n.t(($) => {
              return $.workflows.detail.delete.description;
            })}
          </DialogDescription>
        </DialogHeader>
        <div className="rounded-md border border-destructive/30 bg-destructive/10 px-3 py-2 text-sm text-destructive">
          {i18n.t(
            ($) => {
              return $.workflows.detail.delete.confirm;
            },
            { title: workflowTitle(detail) },
          )}
        </div>
        <WorkflowDialogFooter
          busy={deleting}
          variant="destructive"
          cancelLabel={i18n.t(($) => {
            return $.workflows.common.cancel;
          })}
          label={i18n.t(($) => {
            return $.workflows.common.delete;
          })}
          onCancel={() => {
            onOpenChange(false);
          }}
          onConfirm={() => {
            detach(
              deleteWorkflowAndReturnToList(detail.id, pageSignal),
              Reason.DomCallback,
            );
          }}
        />
      </DialogContent>
    </Dialog>
  );
}

function WorkflowFilePicker({
  detail,
}: {
  readonly detail: WorkflowDetailResponse;
}) {
  const selectedFilePath = useGet(selectedWorkflowFilePath$);
  const setSelectedFilePath = useSet(setSelectedWorkflowFilePath$);
  const setFileInput = useSet(setWorkflowFileInput$);
  const showFilePicker = useSet(showWorkflowFilePicker$);
  const files: readonly WorkflowFileMetadata[] = detail.files ?? [];
  const fileContents: readonly WorkflowFileEntry[] = detail.fileContents ?? [];
  const pageSignal = useGet(pageSignal$);
  const [uploadLoadable, uploadWorkflowFiles] =
    useLoadableSet(uploadWorkflowFiles$);
  const [deleteLoadable, deleteWorkflowFile] =
    useLoadableSet(deleteWorkflowFile$);
  const saving =
    uploadLoadable.state === "loading" || deleteLoadable.state === "loading";
  const canManageFiles = useWorkflowCanEdit(detail);
  const selectedLabel =
    selectedFilePath ??
    i18n.t(($) => {
      return $.workflows.detail.files.instructions;
    });
  const uploadFiles = (selected: FileList) => {
    detach(
      uploadWorkflowFiles(
        { workflowId: detail.id, fileContents, files: Array.from(selected) },
        pageSignal,
      ),
      Reason.DomCallback,
    );
  };
  const deleteSelectedFile = () => {
    if (!selectedFilePath) {
      return;
    }
    detach(
      deleteWorkflowFile(
        { workflowId: detail.id, fileContents, filePath: selectedFilePath },
        pageSignal,
      ),
      Reason.DomCallback,
    );
  };

  return (
    <DropdownMenu>
      {canManageFiles ? (
        <input
          ref={setFileInput}
          aria-label={i18n.t(($) => {
            return $.workflows.detail.files.uploadAria;
          })}
          type="file"
          multiple
          disabled={saving}
          hidden
          onChange={(event) => {
            const selected = event.currentTarget.files;
            if (!selected || selected.length === 0) {
              return;
            }
            uploadFiles(selected);
            event.currentTarget.value = "";
          }}
        />
      ) : null}
      <DropdownMenuTrigger
        render={
          <button
            type="button"
            aria-label={i18n.t(($) => {
              return $.workflows.detail.files.aria;
            })}
            className="inline-flex max-w-full min-w-0 items-center gap-1 rounded-sm px-0.5 py-0.5 text-sm font-medium text-foreground transition-colors hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
          />
        }
      >
        <span className="min-w-0 truncate">{selectedLabel}</span>
        <ChevronDown size={14} className="shrink-0" />
      </DropdownMenuTrigger>
      <DropdownMenuContent align="end" className="w-80">
        <WorkflowFileNavigationItems
          files={files}
          selectedFilePath={selectedFilePath}
          onSelectFile={setSelectedFilePath}
        />
        {canManageFiles ? (
          <WorkflowFileManagementItems
            saving={saving}
            selectedFilePath={selectedFilePath}
            onUpload={showFilePicker}
            onDeleteSelectedFile={deleteSelectedFile}
          />
        ) : null}
      </DropdownMenuContent>
    </DropdownMenu>
  );
}

function WorkflowFileNavigationItems({
  files,
  selectedFilePath,
  onSelectFile,
}: {
  readonly files: readonly WorkflowFileMetadata[];
  readonly selectedFilePath: string | null;
  readonly onSelectFile: (filePath: string | null) => void;
}) {
  return (
    <DropdownMenuRadioGroup
      value={selectedFilePath}
      onValueChange={onSelectFile}
    >
      <DropdownMenuRadioItem value={null} closeOnClick>
        {i18n.t(($) => {
          return $.workflows.detail.files.instructions;
        })}
        <DropdownMenuRadioItemIndicator />
      </DropdownMenuRadioItem>
      {files.map((file) => {
        return (
          <DropdownMenuRadioItem key={file.path} value={file.path} closeOnClick>
            <span className="min-w-0 truncate">{file.path}</span>
            <span className="ml-auto shrink-0 text-xs text-muted-foreground">
              {i18n.t(
                ($) => {
                  return $.workflows.detail.files.sizeBytes;
                },
                { size: file.size },
              )}
            </span>
            <DropdownMenuRadioItemIndicator className="ml-0" />
          </DropdownMenuRadioItem>
        );
      })}
    </DropdownMenuRadioGroup>
  );
}

function WorkflowFileManagementItems({
  saving,
  selectedFilePath,
  onUpload,
  onDeleteSelectedFile,
}: {
  readonly saving: boolean;
  readonly selectedFilePath: string | null;
  readonly onUpload: () => void;
  readonly onDeleteSelectedFile: () => void;
}) {
  return (
    <>
      <div className="my-1 h-px bg-divider/60" />
      <DropdownMenuItem disabled={saving} onClick={onUpload}>
        {saving ? (
          <Loader2 size={15} className="animate-spin" />
        ) : (
          <Upload size={15} />
        )}
        <span>
          {i18n.t(($) => {
            return $.workflows.detail.files.upload;
          })}
        </span>
      </DropdownMenuItem>
      {selectedFilePath ? (
        <DropdownMenuItem
          aria-label={i18n.t(
            ($) => {
              return $.workflows.detail.files.deleteAria;
            },
            { path: selectedFilePath },
          )}
          disabled={saving}
          className="text-destructive"
          onClick={onDeleteSelectedFile}
        >
          <Trash size={15} />
          <span>
            {i18n.t(($) => {
              return $.workflows.detail.files.deleteSelected;
            })}
          </span>
        </DropdownMenuItem>
      ) : null}
    </>
  );
}

function WorkflowFilePreview({
  detail,
}: {
  readonly detail: WorkflowDetailResponse;
}) {
  const selectedFilePath = useGet(selectedWorkflowFilePath$);
  const fileContents: readonly WorkflowFileEntry[] = detail.fileContents ?? [];
  const selectedFile = selectedFilePath
    ? (fileContents.find((file) => {
        return file.path === selectedFilePath;
      }) ?? null)
    : null;
  const sourceContent = selectedFilePath
    ? (selectedFile?.content ?? "")
    : (detail.instruction ?? "");

  if (selectedFilePath && !selectedFile) {
    return (
      <div className="flex min-h-[360px] items-center justify-center text-sm text-muted-foreground">
        {i18n.t(($) => {
          return $.workflows.detail.files.noContent;
        })}
      </div>
    );
  }

  return (
    <WorkflowSelectedFileEditor
      detail={detail}
      fileContents={fileContents}
      selectedFilePath={selectedFilePath}
      sourceContent={sourceContent}
    />
  );
}

function WorkflowSelectedFileEditor({
  detail,
  fileContents,
  selectedFilePath,
  sourceContent,
}: {
  readonly detail: WorkflowDetailResponse;
  readonly fileContents: readonly WorkflowFileEntry[];
  readonly selectedFilePath: string | null;
  readonly sourceContent: string;
}) {
  const draftState = useGet(workflowFileDraft$);
  const editorRevision = useGet(workflowFileEditorRevision$);
  const setDraftState = useSet(setWorkflowFileDraft$);
  const discardDraft = useSet(discardWorkflowFileDraft$);
  const pageSignal = useGet(pageSignal$);
  const [saveLoadable, saveWorkflowFileDraft] = useLoadableSet(
    saveWorkflowFileDraft$,
  );
  const saving = saveLoadable.state === "loading";
  const canEdit = useWorkflowCanEdit(detail);
  const draftMatches =
    draftState?.workflowId === detail.id &&
    draftState.filePath === selectedFilePath &&
    draftState.sourceContent === sourceContent;
  const draft = canEdit && draftMatches ? draftState.content : null;
  const content = draft ?? sourceContent;
  const dirty = draft !== null && draft !== sourceContent;
  const markdown =
    selectedFilePath === null || isMarkdownPath(selectedFilePath);
  const setDraft = (nextContent: string) => {
    if (!canEdit || saving) {
      return;
    }
    setDraftState({
      workflowId: detail.id,
      filePath: selectedFilePath,
      sourceContent,
      content: nextContent,
    });
  };

  const saveDraft = () => {
    if (!canEdit || draft === null) {
      return;
    }
    detach(
      saveWorkflowFileDraft(
        {
          workflowId: detail.id,
          fileContents,
          filePath: selectedFilePath,
          content: draft,
        },
        pageSignal,
      ),
      Reason.DomCallback,
    );
  };

  return (
    <div className="flex flex-1 flex-col">
      {markdown ? (
        <TiptapInstructionsEditor
          key={`${detail.id}:${selectedFilePath ?? "instructions"}:${sourceContent}:${editorRevision}:${canEdit}`}
          initialContent={content}
          onChange={setDraft}
          disabled={!canEdit || saving}
          footerHint={null}
          surface="canvas"
          ariaLabel={i18n.t(($) => {
            return selectedFilePath
              ? $.workflows.detail.files.fileContent
              : $.workflows.detail.files.instruction;
          })}
          placeholder={i18n.t(($) => {
            return selectedFilePath
              ? $.workflows.detail.files.filePlaceholder
              : $.workflows.detail.files.instructionPlaceholder;
          })}
        />
      ) : (
        <textarea
          aria-label={i18n.t(($) => {
            return $.workflows.detail.files.fileContent;
          })}
          value={content}
          disabled={!canEdit || saving}
          spellCheck={false}
          className="min-h-[calc(100vh-10rem)] w-full resize-none bg-transparent px-0 py-3 font-mono text-sm leading-6 text-foreground outline-none placeholder:text-muted-foreground disabled:opacity-60"
          onChange={(event) => {
            setDraft(event.currentTarget.value);
          }}
        />
      )}
      {canEdit && dirty ? (
        <UnsavedBar
          saving={saving}
          onDiscard={discardDraft}
          onSave={saveDraft}
        />
      ) : null}
    </div>
  );
}

function timezoneDisplayName(timezone: string): string {
  return timezone.replace(/_/g, " ");
}

function getWorkflowMinuteOptions(currentMinute: number): readonly number[] {
  if (WORKFLOW_CRON_MINUTE_OPTIONS.includes(currentMinute)) {
    return WORKFLOW_CRON_MINUTE_OPTIONS;
  }
  return [...WORKFLOW_CRON_MINUTE_OPTIONS, currentMinute].sort((a, b) => {
    return a - b;
  });
}

function workflowScheduleTitle(
  automation: WorkflowAutomationSummary,
  format: ScheduleLabelFormat,
): string {
  if (automation.kind !== "schedule") {
    if (
      automation.eventType === "google-forms-response-submitted" ||
      automation.eventType === "webhook-received"
    ) {
      return i18n.t(($) => {
        return $.workflows.automations.webhook.createTitle;
      });
    }
    return workflowEventTitle(automation.eventType);
  }
  if (automation.schedule.type !== "cron") {
    return humanReadableAutomationRuleLabel(automation, format);
  }
  return formatWorkflowCronScheduleLabel(
    automation.schedule,
    format,
    AUTOMATION_TIMEZONE,
  );
}

function buildAutomationSchedule(
  type: WorkflowScheduleType,
  form: FormData,
  cronFields: WorkflowCronFields,
  displayTimezone: string,
): WorkflowSchedule | null {
  if (type === "cron") {
    const cronExpression = buildUtcCronExpressionFromFields(
      cronFields,
      displayTimezone,
    );
    return cronExpression
      ? { type: "cron", cronExpression, timezone: AUTOMATION_TIMEZONE }
      : null;
  }
  return type === "loop"
    ? readIntervalSchedule(form)
    : readOnceSchedule(form, AUTOMATION_TIMEZONE);
}

function gmailMatchConditions(
  config?: GmailNewMessageEventConfig,
): GmailMatchCondition[] {
  const conditions: GmailMatchCondition[] = [];
  for (const field of GMAIL_TEXT_FIELD_NAMES) {
    for (const operator of GMAIL_TEXT_OPERATOR_NAMES) {
      const value = config?.match?.[field]?.[operator];
      if (typeof value === "string" && value.length > 0) {
        conditions.push({ field, operator, value });
      } else if (Array.isArray(value) && value.length > 0) {
        conditions.push({ field, operator, value: value.join(", ") });
      }
    }
  }
  if (config?.threadId) {
    conditions.push({
      field: "threadId",
      operator: "is",
      value: config.threadId,
    });
  }
  return conditions.length > 0
    ? conditions
    : [{ field: "from", operator: "contains", value: "" }];
}

function nextGmailMatchCondition(
  conditions: readonly GmailMatchCondition[],
): GmailMatchCondition | null {
  for (const operator of GMAIL_TEXT_OPERATOR_NAMES) {
    for (const field of GMAIL_TEXT_FIELD_NAMES) {
      const used = conditions.some((condition) => {
        return condition.field === field && condition.operator === operator;
      });
      if (!used) {
        return { field, operator, value: "" };
      }
    }
  }
  const threadIdUsed = conditions.some((condition) => {
    return condition.field === "threadId";
  });
  if (!threadIdUsed) {
    return { field: "threadId", operator: "is", value: "" };
  }
  return null;
}

function gmailMatchOperatorsForField(
  field: GmailMatchField,
): readonly GmailMatchOperator[] {
  return field === "threadId" ? ["is"] : GMAIL_TEXT_OPERATOR_NAMES;
}

function gmailMatchOperatorForField(
  field: GmailMatchField,
  operator: GmailMatchOperator,
): GmailMatchOperator {
  if (field === "threadId") {
    return "is";
  }
  return operator === "is" ? "contains" : operator;
}

type GoogleCalendarAutomationEventType =
  | "google-calendar-event-created"
  | "google-calendar-event-updated"
  | "google-calendar-event-cancelled";

function buildGoogleCalendarAutomation(
  eventType: GoogleCalendarAutomationEventType,
  form: FormData,
): Extract<
  WorkflowAutomationFormRequest,
  { eventType: GoogleCalendarAutomationEventType }
> {
  const provider = "google-calendar";
  const calendarId = formTextValue(form, "calendarId") ?? "primary";
  return eventType === "google-calendar-event-created"
    ? {
        kind: "event",
        eventType,
        eventConfig: { provider, event: "event_created", calendarId },
      }
    : eventType === "google-calendar-event-updated"
      ? {
          kind: "event",
          eventType,
          eventConfig: { provider, event: "event_updated", calendarId },
        }
      : {
          kind: "event",
          eventType,
          eventConfig: { provider, event: "event_cancelled", calendarId },
        };
}

function githubSubjectFilterValue(
  value: FormDataEntryValue | null,
  fallback: GithubIssueCommentSubjectFilter,
): GithubIssueCommentSubjectFilter {
  return (
    GITHUB_SUBJECT_FILTERS.find((candidate) => {
      return candidate === value;
    }) ?? fallback
  );
}

function githubPullRequestActionValue(
  value: FormDataEntryValue | null,
  fallback: GithubPullRequestAction,
): GithubPullRequestAction {
  return (
    GITHUB_PULL_REQUEST_ACTIONS.find((candidate) => {
      return candidate === value;
    }) ?? fallback
  );
}

function githubWorkflowRunFilterValues(
  form: FormData,
  name: string,
): string[] | undefined {
  const value = formTextValue(form, name);
  if (!value) {
    return undefined;
  }
  const values = Array.from(
    new Set(
      value
        .split(/[,\n]/u)
        .map((part) => {
          return part.trim();
        })
        .filter(Boolean),
    ),
  );
  return values.length > 0 ? values : undefined;
}

function readTriStateBoolean(
  value: FormDataEntryValue | null,
): boolean | undefined {
  return value === "true" ? true : value === "false" ? false : undefined;
}

function checkedGithubValues<T extends string>(
  form: FormData,
  name: string,
  options: readonly T[],
): T[] | undefined {
  const values = form.getAll(name).filter((value): value is T => {
    return (
      typeof value === "string" &&
      options.some((option) => {
        return option === value;
      })
    );
  });
  return values.length > 0 ? values : undefined;
}

function buildGithubWorkflowAutomation(
  eventType: "github-workflow-run-completed" | "github-workflow-job-completed",
  form: FormData,
): Extract<
  WorkflowAutomationFormRequest,
  {
    eventType:
      "github-workflow-run-completed" | "github-workflow-job-completed";
  }
> {
  const list = (name: string) => {
    return githubWorkflowRunFilterValues(form, name);
  };
  const shared = {
    repositories: list("repositories"),
    workflows: list("workflows"),
    conclusions: checkedGithubValues(
      form,
      "conclusions",
      GITHUB_WORKFLOW_RUN_CONCLUSION_OPTIONS,
    ),
    branches: list("branches"),
  };
  return eventType === "github-workflow-run-completed"
    ? {
        kind: "event",
        eventType,
        eventConfig: {
          provider: "github",
          event: "workflow_run_completed",
          filters: {
            ...shared,
            events: list("events"),
            actors: list("actors"),
          },
        },
      }
    : {
        kind: "event",
        eventType,
        eventConfig: {
          provider: "github",
          event: "workflow_job_completed",
          filters: {
            ...shared,
            jobs: list("jobs"),
            runnerLabels: list("runnerLabels"),
            runnerGroups: list("runnerGroups"),
          },
        },
      };
}

function buildGithubAutomation(
  eventType: GithubWorkflowAutomationSummary["eventType"],
  form: FormData,
): Extract<
  WorkflowAutomationFormRequest,
  { eventType: GithubWorkflowAutomationSummary["eventType"] }
> {
  if (
    eventType === "github-workflow-run-completed" ||
    eventType === "github-workflow-job-completed"
  ) {
    return buildGithubWorkflowAutomation(eventType, form);
  }
  const list = (name: string) => {
    return githubWorkflowRunFilterValues(form, name);
  };
  const repositories = list("repositories");
  if (eventType === "github-pull-request") {
    const action = githubPullRequestActionValue(form.get("action"), "closed");
    const merged =
      action === "closed" ? readTriStateBoolean(form.get("merged")) : undefined;
    return {
      kind: "event",
      eventType,
      eventConfig: {
        provider: "github",
        event: "pull_request",
        repository: formTextValue(form, "repository") ?? "",
        action,
        ...(merged === undefined ? {} : { merged }),
        filters: {
          baseBranches: list("baseBranches"),
          authors: list("authors"),
          pullRequestNumbers: list("pullRequestNumbers"),
          labels: list("labels"),
        },
      },
    };
  }
  if (eventType === "github-pull-request-review-submitted") {
    return {
      kind: "event",
      eventType,
      eventConfig: {
        provider: "github",
        event: "pull_request_review_submitted",
        filters: {
          repositories,
          reviewStates: checkedGithubValues(
            form,
            "reviewStates",
            GITHUB_REVIEW_STATE_OPTIONS,
          ),
          baseBranches: list("baseBranches"),
          headBranches: list("headBranches"),
          trustedAuthors: list("trustedAuthors"),
        },
      },
    };
  }
  if (eventType === "github-deployment-status-created") {
    return {
      kind: "event",
      eventType,
      eventConfig: {
        provider: "github",
        event: "deployment_status_created",
        filters: {
          repositories,
          environments: list("environments"),
          states: checkedGithubValues(
            form,
            "deploymentStates",
            GITHUB_DEPLOYMENT_STATE_OPTIONS,
          ),
          refs: list("refs"),
          productionEnvironment: readTriStateBoolean(
            form.get("productionEnvironment"),
          ),
          creators: list("creators"),
          apps: list("apps"),
        },
      },
    };
  }
  return {
    kind: "event",
    eventType,
    eventConfig: {
      provider: "github",
      event: "issue_comment_created",
      filters: {
        repositories,
        subject: githubSubjectFilterValue(form.get("subject"), "both"),
        trustedAuthors: list("trustedAuthors"),
        commentPrefixes: list("commentPrefixes"),
      },
    },
  };
}

type GithubSummaryKind =
  | "repositories"
  | "workflows"
  | "conclusions"
  | "jobs"
  | "environments"
  | "deploymentStates"
  | "authors";

function githubTaggedSummary(
  kind: GithubSummaryKind,
  values: readonly string[] | undefined,
): string {
  if (values) {
    const joined = values.join(", ");
    return i18n.t(
      ($) => {
        return kind === "repositories"
          ? $.workflows.automations.github.repositoriesSummary
          : kind === "workflows"
            ? $.workflows.automations.github.workflowsSummary
            : kind === "conclusions"
              ? $.workflows.automations.github.conclusionsSummary
              : kind === "jobs"
                ? $.workflows.automations.github.jobsSummary
                : kind === "environments"
                  ? $.workflows.automations.github.environmentsSummary
                  : kind === "deploymentStates"
                    ? $.workflows.automations.github.deploymentStatesSummary
                    : $.workflows.automations.github.authorsSummary;
      },
      { values: joined },
    );
  }
  return i18n.t(($) => {
    return kind === "repositories"
      ? $.workflows.automations.github.anyRepository
      : kind === "workflows"
        ? $.workflows.automations.github.anyWorkflow
        : kind === "conclusions"
          ? $.workflows.automations.github.anyConclusion
          : kind === "jobs"
            ? $.workflows.automations.github.anyJob
            : kind === "environments"
              ? $.workflows.automations.github.anyEnvironment
              : kind === "deploymentStates"
                ? $.workflows.automations.github.anyDeploymentState
                : $.workflows.automations.github.anyAuthor;
  });
}

function githubPullRequestSummary(
  config: GithubPullRequestEventConfig,
): string {
  return [
    config.repository,
    githubPullRequestActionLabel(config.action),
    ...(config.merged === undefined
      ? []
      : [
          i18n.t(($) => {
            return config.merged
              ? $.workflows.automations.github.pullRequestMergedOnly
              : $.workflows.automations.github
                  .pullRequestClosedWithoutMergeOnly;
          }),
        ]),
  ].join(" · ");
}

function githubWorkflowAutomationSummary(
  automation: Extract<WorkflowAutomationSummary, { readonly kind: "event" }>,
): string | null {
  if (automation.eventType === "github-pull-request") {
    return githubPullRequestSummary(automation.eventConfig);
  }
  if (automation.eventType === "github-workflow-run-completed") {
    const { repositories, workflows, conclusions } =
      automation.eventConfig.filters;
    return [
      githubTaggedSummary("repositories", repositories),
      githubTaggedSummary("workflows", workflows),
      githubTaggedSummary(
        "conclusions",
        conclusions?.map(githubAutomationFilterValueLabel),
      ),
    ].join(" · ");
  }
  if (!isGithubWorkflowAutomation(automation)) {
    return null;
  }
  const repoSegment =
    automation.eventConfig.filters.repositories?.join(", ") ??
    i18n.t(($) => {
      return $.workflows.automations.github.anyRepository;
    });
  if (automation.eventType === "github-workflow-job-completed") {
    const { jobs, conclusions } = automation.eventConfig.filters;
    return [
      repoSegment,
      githubTaggedSummary("jobs", jobs),
      conclusions?.map(githubAutomationFilterValueLabel).join(", ") ??
        i18n.t(($) => {
          return $.workflows.automations.github.anyConclusion;
        }),
    ].join(" · ");
  }
  if (automation.eventType === "github-pull-request-review-submitted") {
    const { reviewStates, trustedAuthors } = automation.eventConfig.filters;
    return [
      repoSegment,
      reviewStates?.map(githubAutomationFilterValueLabel).join(", ") ??
        i18n.t(($) => {
          return $.workflows.automations.github.anyReviewState;
        }),
      githubTaggedSummary("authors", trustedAuthors),
    ].join(" · ");
  }
  if (automation.eventType === "github-deployment-status-created") {
    const { environments, states } = automation.eventConfig.filters;
    return [
      repoSegment,
      githubTaggedSummary("environments", environments),
      githubTaggedSummary(
        "deploymentStates",
        states?.map(githubAutomationFilterValueLabel),
      ),
    ].join(" · ");
  }
  const { subject, trustedAuthors } = automation.eventConfig.filters;
  return [
    repoSegment,
    githubSubjectLabel(subject ?? "both"),
    githubTaggedSummary("authors", trustedAuthors),
  ].join(" · ");
}

function workflowAutomationSummary(
  automation: WorkflowAutomationSummary,
): string | null {
  if (
    automation.kind !== "event" ||
    automation.eventType === "google-forms-response-submitted"
  ) {
    return null;
  }
  return (
    githubWorkflowAutomationSummary(automation) ??
    workflowAutomationMatchSummary(automation, "workflow")
  );
}

type AutomationCreateDialogKind = NonNullable<WorkflowAutomationCreateDialog>;
type AutomationCategoryKey =
  | "schedule"
  | "email"
  | "calendar"
  | "forms"
  | "notion"
  | "github"
  | "integrations";

type AutomationCreateOption = {
  readonly description: string;
  readonly icon?: typeof Clock;
  readonly badge?: string;
} & (
  | {
      readonly kind: "webhook" | "interval" | "scheduled" | "once";
      readonly title: string;
    }
  | {
      readonly kind: Exclude<
        AutomationCreateDialogKind,
        "webhook" | "interval" | "scheduled" | "once"
      >;
    }
);

type AutomationCreateCategory = {
  readonly key: AutomationCategoryKey;
  readonly label: string;
  readonly icon: typeof Clock;
  readonly chip: string;
};

// Each category owns a single hue that colours only the card icon chip on the
// right; the category rail stays neutral and mirrors the app sidebar.
function automationCreateCategories(): readonly AutomationCreateCategory[] {
  return [
    {
      key: "schedule",
      label: i18n.t(($) => {
        return $.workflows.automations.picker.schedule;
      }),
      icon: Clock,
      chip: "bg-blue-500/10 text-blue-600 dark:text-blue-400",
    },
    {
      key: "email",
      label: i18n.t(($) => {
        return $.workflows.automations.picker.email;
      }),
      icon: Mail,
      chip: "bg-violet-500/10 text-violet-600 dark:text-violet-400",
    },
    {
      key: "calendar",
      label: i18n.t(($) => {
        return $.workflows.automations.picker.calendar;
      }),
      icon: CalendarClock,
      chip: "bg-emerald-500/10 text-emerald-600 dark:text-emerald-400",
    },
    {
      key: "forms",
      label: i18n.t(($) => {
        return $.workflows.automations.picker.forms;
      }),
      icon: FileText,
      chip: "bg-purple-500/10 text-purple-600 dark:text-purple-400",
    },
    {
      key: "notion",
      label: i18n.t(($) => {
        return $.workflows.automations.picker.notion;
      }),
      icon: BrandNotion,
      chip: "bg-gray-500/10 text-gray-700 dark:text-gray-300",
    },
    {
      key: "github",
      label: i18n.t(($) => {
        return $.workflows.automations.picker.github;
      }),
      icon: BrandGithub,
      chip: "bg-slate-500/10 text-slate-700 dark:text-slate-300",
    },
    {
      key: "integrations",
      label: i18n.t(($) => {
        return $.workflows.automations.picker.integrations;
      }),
      icon: LinkIcon,
      chip: "bg-amber-500/10 text-amber-600 dark:text-amber-500",
    },
  ];
}

function githubCategoryOptions(): readonly AutomationCreateOption[] {
  return [
    {
      kind: "github-workflow-run-completed",
      description: i18n.t(($) => {
        return $.workflows.automations.github.workflowRunDescription;
      }),
    },
    {
      kind: "github-pull-request",
      description: i18n.t(($) => {
        return $.workflows.automations.github.pullRequestDescription;
      }),
    },
    {
      kind: "github-workflow-job-completed",
      description: i18n.t(($) => {
        return $.workflows.automations.github.workflowJobDescription;
      }),
    },
    {
      kind: "github-pull-request-review-submitted",
      description: i18n.t(($) => {
        return $.workflows.automations.github.reviewDescription;
      }),
    },
    {
      kind: "github-deployment-status-created",
      description: i18n.t(($) => {
        return $.workflows.automations.github.deploymentStatusDescription;
      }),
    },
    {
      kind: "github-issue-comment-created",
      description: i18n.t(($) => {
        return $.workflows.automations.github.issueCommentDescription;
      }),
    },
  ];
}

function scheduleCategoryOptions(): readonly AutomationCreateOption[] {
  return [
    {
      kind: "interval",
      title: i18n.t(($) => {
        return $.workflows.automations.schedule.frequencyIntervalTitle;
      }),
      description: i18n.t(($) => {
        return $.workflows.automations.schedule.frequencyIntervalDescription;
      }),
      icon: Repeat,
    },
    {
      kind: "scheduled",
      title: i18n.t(($) => {
        return $.workflows.automations.schedule.frequencyScheduleTitle;
      }),
      description: i18n.t(($) => {
        return $.workflows.automations.schedule.frequencyScheduleDescription;
      }),
    },
    {
      kind: "once",
      title: i18n.t(($) => {
        return $.workflows.automations.schedule.frequencyOnceTitle;
      }),
      description: i18n.t(($) => {
        return $.workflows.automations.schedule.frequencyOnceDescription;
      }),
    },
  ];
}

function automationCategoryOptions(
  key: AutomationCategoryKey,
  webhookTierEligible: boolean,
): readonly AutomationCreateOption[] {
  if (key === "github") {
    return githubCategoryOptions();
  }
  if (key === "schedule") {
    return scheduleCategoryOptions();
  }
  if (key === "email") {
    return [
      {
        kind: "gmail-new-message",
        description: i18n.t(($) => {
          return $.workflows.automations.gmail.newMessageDescription;
        }),
      },
      {
        kind: "gmail-label-applied",
        description: i18n.t(($) => {
          return $.workflows.automations.gmail.addLabelDescription;
        }),
      },
    ];
  }
  if (key === "calendar") {
    return [
      {
        kind: "google-calendar-event-created",
        description: i18n.t(($) => {
          return $.workflows.automations.calendar.createdDescription;
        }),
      },
      {
        kind: "google-calendar-event-updated",
        description: i18n.t(($) => {
          return $.workflows.automations.calendar.updatedDescription;
        }),
      },
      {
        kind: "google-calendar-event-cancelled",
        description: i18n.t(($) => {
          return $.workflows.automations.calendar.cancelledDescription;
        }),
      },
      {
        kind: "google-meet-transcript-generated",
        description: i18n.t(($) => {
          return $.workflows.automations.meet.transcriptReadyDescription;
        }),
        icon: Video,
      },
    ];
  }
  if (key === "forms") {
    return [
      {
        kind: "google-forms-response-submitted",
        description: i18n.t(($) => {
          return $.workflows.automations.forms.responseSubmittedDescription;
        }),
      },
    ];
  }
  if (key === "notion") {
    return [
      {
        kind: "notion-child-page-created",
        description: i18n.t(($) => {
          return $.workflows.automations.notion.childPageDescription;
        }),
        icon: FilePlus,
      },
      {
        kind: "notion-database-item-created",
        description: i18n.t(($) => {
          return $.workflows.automations.notion.databaseItemDescription;
        }),
        icon: DatabasePlus,
      },
      {
        kind: "notion-page-content-updated",
        description: i18n.t(($) => {
          return $.workflows.automations.notion.contentUpdatedDescription;
        }),
        icon: FilePen,
      },
    ];
  }
  return [
    {
      kind: "chat-run-finished",
      description: i18n.t(($) => {
        return $.workflows.automations.chat.runFinishedDescription;
      }),
      icon: MessageCircle,
    },
    {
      kind: "webhook",
      title: i18n.t(($) => {
        return $.workflows.automations.webhook.createTitle;
      }),
      description: i18n.t(($) => {
        return $.workflows.automations.webhook.createDescription;
      }),
      ...(webhookTierEligible
        ? {}
        : {
            badge: i18n.t(($) => {
              return $.workflows.automations.webhook.paidBadge;
            }),
          }),
    },
  ];
}

function AutomationCreateCategoryButton({
  category,
  active,
  onSelect,
}: {
  readonly category: AutomationCreateCategory;
  readonly active: boolean;
  readonly onSelect: () => void;
}) {
  const Icon = category.icon;
  // Mirror the app sidebar nav row: neutral gray active state, plain icon,
  // h-8 rounded-lg row — no category colour on the rail.
  return (
    <button
      type="button"
      onClick={onSelect}
      aria-current={active ? "page" : undefined}
      className={cn(
        "flex h-8 w-full shrink-0 items-center gap-2 rounded-lg px-2 text-left text-sm leading-5 transition-colors duration-200",
        active
          ? "bg-state-selected font-medium text-foreground"
          : "text-sidebar-foreground hover:bg-state-hover",
      )}
    >
      <Icon size={16} className="shrink-0" />
      <span className="truncate">{category.label}</span>
    </button>
  );
}

function AutomationCreateOptionCard({
  option,
  defaultIcon,
  accentChip,
  onSelect,
}: {
  readonly option: AutomationCreateOption;
  readonly defaultIcon: typeof Clock;
  readonly accentChip: string;
  readonly onSelect: () => void;
}) {
  const Icon = option.icon ?? defaultIcon;
  return (
    <button
      type="button"
      onClick={onSelect}
      className="flex min-h-[8rem] flex-col items-start gap-3.5 rounded-2xl border border-[hsl(var(--gray-400))] bg-card p-5 text-left transition-colors hover:border-[hsl(var(--gray-500))] hover:bg-card-hover"
    >
      <span
        className={cn(
          "flex size-11 items-center justify-center rounded-xl",
          accentChip,
        )}
      >
        <Icon size={20} />
      </span>
      <span className="flex min-w-0 flex-col gap-1">
        <span className="text-sm font-semibold">
          {"title" in option ? option.title : workflowEventTitle(option.kind)}
        </span>
        {option.badge ? (
          <span className="mt-0.5 w-fit rounded-full bg-amber-100 px-2 py-0.5 text-[11px] font-medium text-amber-800">
            {option.badge}
          </span>
        ) : null}
        <span className="text-xs text-muted-foreground">
          {option.description}
        </span>
      </span>
    </button>
  );
}

function AutomationCreateMenu({
  onSelect,
  webhookTierEligible,
}: {
  readonly onSelect: (kind: AutomationCreateDialogKind) => void;
  readonly webhookTierEligible: boolean;
}) {
  const open = useGet(workflowAutomationPickerOpen$);
  const setOpen = useSet(setWorkflowAutomationPickerOpen$);
  return (
    <Dialog open={open} onOpenChange={setOpen}>
      <DialogTrigger
        render={
          <Button
            type="button"
            variant="neutral"
            className="shrink-0 gap-1.5 px-3 hover:bg-control-surface active:bg-control-surface [&_svg]:size-3.5"
          >
            <Plus size={14} />
            <span>
              {i18n.t(($) => {
                return $.workflows.automations.common.addAutomation;
              })}
            </span>
          </Button>
        }
      />
      <DialogContent smMaxWidth={880}>
        <DialogHeader>
          <DialogTitle>
            {i18n.t(($) => {
              return $.workflows.automations.common.addAutomation;
            })}
          </DialogTitle>
          <DialogDescription>
            {i18n.t(($) => {
              return $.workflows.automations.common.chooseAutomation;
            })}
          </DialogDescription>
        </DialogHeader>
        <AutomationPickerOptions
          webhookTierEligible={webhookTierEligible}
          onSelect={(kind) => {
            onSelect(kind);
            setOpen(false);
          }}
        />
      </DialogContent>
    </Dialog>
  );
}

function AutomationPickerOptions({
  onSelect,
  webhookTierEligible,
}: {
  readonly onSelect: (kind: AutomationCreateDialogKind) => void;
  readonly webhookTierEligible: boolean;
}) {
  const activeKey = useGet(workflowAutomationPickerCategory$);
  const setActiveKey = useSet(setWorkflowAutomationPickerCategory$);
  const categories = automationCreateCategories();
  const activeCategory =
    categories.find((category) => {
      return category.key === activeKey;
    }) ?? categories[0];

  return (
    <div className="flex flex-col gap-5 sm:min-h-[20rem] sm:flex-row sm:gap-7">
      <nav className="-ml-2 flex gap-1 overflow-x-auto pb-1 sm:w-44 sm:shrink-0 sm:flex-col sm:gap-1 sm:overflow-visible sm:border-r sm:border-border/60 sm:pb-0 sm:pr-4">
        {categories.map((category) => {
          return (
            <AutomationCreateCategoryButton
              key={category.key}
              category={category}
              active={category.key === activeCategory?.key}
              onSelect={() => {
                setActiveKey(category.key);
              }}
            />
          );
        })}
      </nav>
      <div className="grid min-w-0 flex-1 auto-rows-min grid-cols-1 content-start gap-4 sm:grid-cols-2">
        {activeCategory
          ? automationCategoryOptions(
              activeCategory.key,
              webhookTierEligible,
            ).map((option) => {
              return (
                <AutomationCreateOptionCard
                  key={option.kind}
                  option={option}
                  defaultIcon={activeCategory.icon}
                  accentChip={activeCategory.chip}
                  onSelect={() => {
                    onSelect(option.kind);
                  }}
                />
              );
            })
          : null}
      </div>
    </div>
  );
}

function useCreateAutomation(workflowId: string) {
  const pageSignal = useGet(pageSignal$);
  const [loadable, create] = useLoadableSet(createWorkflowAutomation$);
  return {
    creating: loadable.state === "loading",
    error: loadable.state === "hasError" ? loadable.error : undefined,
    submit(body: WorkflowAutomationFormRequest) {
      detach(create(workflowId, body, pageSignal), Reason.DomCallback);
    },
  };
}

function useUpdateAutomation(automationId: string) {
  const pageSignal = useGet(pageSignal$);
  const [loadable, save] = useLoadableSet(saveWorkflowAutomation$);
  const failed = loadable.state === "hasError";
  return {
    saving: loadable.state === "loading",
    failed,
    error: failed ? loadable.error : undefined,
    submit(body: WorkflowAutomationUpdateRequest) {
      detach(save({ automationId, ...body }, pageSignal), Reason.DomCallback);
    },
  };
}

interface CreationProps {
  readonly create: ReturnType<typeof useCreateAutomation>;
  readonly onCancel: () => void;
}

function AutomationDialogForm({
  title,
  description,
  aria,
  action,
  busy,
  disabled,
  icon,
  size,
  scroll,
  spinnerClassName,
  onCancel,
  onSubmit,
  children,
}: {
  readonly title: string;
  readonly description?: string;
  readonly aria: string;
  readonly action: ReactNode;
  readonly busy: boolean;
  readonly disabled?: boolean;
  readonly icon?: ReactNode;
  readonly size?: 13 | 14;
  readonly scroll?: boolean;
  readonly spinnerClassName?: string;
  readonly onCancel: () => void;
  readonly onSubmit: (form: HTMLFormElement) => void;
  readonly children: ReactNode;
}) {
  return (
    <>
      <DialogHeader>
        <DialogTitle>{title}</DialogTitle>
        <DialogDescription>
          {description ??
            i18n.t(($) => {
              return $.workflows.automations.common.updateDescription;
            })}
        </DialogDescription>
      </DialogHeader>
      <form
        aria-label={aria}
        className={
          scroll
            ? "flex max-h-[75vh] flex-col gap-4 overflow-y-auto pr-1"
            : "flex flex-col gap-4"
        }
        onSubmit={(event) => {
          event.preventDefault();
          onSubmit(event.currentTarget);
        }}
      >
        {children}
        <WorkflowDialogFooter
          busy={busy}
          disabled={busy || disabled}
          size={size}
          icon={icon}
          spinnerClassName={spinnerClassName}
          label={action}
          onCancel={onCancel}
        />
      </form>
    </>
  );
}

function CreateAutomationForm({
  create,
  read,
  ...props
}: CreationProps & {
  readonly title: string;
  readonly description: string;
  readonly aria: string;
  readonly action: string;
  readonly icon?: ReactNode;
  readonly disabled?: boolean;
  readonly read: (
    form: HTMLFormElement,
  ) => WorkflowAutomationFormRequest | null;
  readonly children: ReactNode;
  readonly spinnerClassName?: string;
}) {
  return (
    <AutomationDialogForm
      {...props}
      busy={create.creating}
      onSubmit={(form) => {
        const body = read(form);
        if (body) {
          create.submit(body);
        }
      }}
    />
  );
}

const CHAT_RUN_FINISHED_STATUSES: readonly ChatRunFinishedRunStatus[] = [
  "completed",
  "failed",
  "cancelled",
];

function ChatRunFinishedAutomationFields({
  creating,
}: {
  readonly creating: boolean;
}) {
  return (
    <>
      <label className="flex flex-col gap-1 text-xs text-muted-foreground">
        {i18n.t(($) => {
          return $.workflows.automations.chat.threadIdLabel;
        })}
        <Input
          name="chatThreadId"
          required
          disabled={creating}
          placeholder="00000000-0000-0000-0000-000000000000"
        />
      </label>
      <p className="text-xs text-muted-foreground">
        {i18n.t(($) => {
          return $.workflows.automations.chat.threadIdHint;
        })}
      </p>
      <fieldset className="flex flex-col gap-2">
        <legend className="text-xs text-muted-foreground">
          {i18n.t(($) => {
            return $.workflows.automations.chat.statusesLabel;
          })}
        </legend>
        <div className="flex flex-wrap gap-4">
          {CHAT_RUN_FINISHED_STATUSES.map((status) => {
            return (
              <label key={status} className="flex items-center gap-2">
                <Checkbox name={`status-${status}`} defaultChecked />
                <span className="text-sm text-foreground">
                  {chatRunFinishedStatusLabel(status)}
                </span>
              </label>
            );
          })}
        </div>
      </fieldset>
      <label className="flex flex-col gap-1 text-xs text-muted-foreground">
        {i18n.t(($) => {
          return $.workflows.automations.chat.patternLabel;
        })}
        <Input
          name="outputPattern"
          disabled={creating}
          placeholder={i18n.t(($) => {
            return $.workflows.automations.chat.patternPlaceholder;
          })}
        />
      </label>
      <p className="text-xs text-muted-foreground">
        {i18n.t(($) => {
          return $.workflows.automations.chat.patternHint;
        })}
      </p>
      <div className="rounded-md border border-border/60 bg-muted/30 px-3 py-2 text-xs text-muted-foreground">
        {i18n.t(($) => {
          return $.workflows.automations.chat.statusesHint;
        })}
      </div>
    </>
  );
}

function buildChatRunFinishedEventConfig(
  form: FormData,
): ChatRunFinishedEventConfig | null {
  const chatThreadId = String(form.get("chatThreadId") ?? "").trim();
  if (!chatThreadId) {
    return null;
  }
  const statuses = CHAT_RUN_FINISHED_STATUSES.filter((status) => {
    return form.get(`status-${status}`) === "on";
  });
  if (statuses.length === 0) {
    return null;
  }
  const outputPattern = String(form.get("outputPattern") ?? "").trim();
  return {
    provider: "chat",
    event: "run_finished",
    chatThreadId,
    ...(statuses.length === CHAT_RUN_FINISHED_STATUSES.length
      ? {}
      : { runStatuses: [...statuses] }),
    ...(outputPattern ? { outputPattern } : {}),
  };
}

function AutomationsSection({
  detail,
  readOnly = false,
  compactEmpty = false,
}: {
  readonly detail: WorkflowDetailResponse;
  readonly readOnly?: boolean;
  /** Keep the empty state short when the flow follows it on the overview. */
  readonly compactEmpty?: boolean;
}) {
  const userLoadable = useLoadable(user$);
  const currentUserId =
    userLoadable.state === "hasData" ? (userLoadable.data?.id ?? "") : "";
  const automations = detail.automations;

  return (
    <section className="mx-auto flex w-full max-w-[900px] flex-col gap-3">
      <div className="flex flex-col gap-2">
        {automations.length > 0 ? (
          <div className={surfaceVariants({ className: "overflow-visible" })}>
            {automations.map((automation, index) => {
              return (
                <AutomationRow
                  key={automation.id}
                  automation={automation}
                  canOperate={
                    !readOnly && automation.ownerUserId === currentUserId
                  }
                  showDivider={index < automations.length - 1}
                />
              );
            })}
          </div>
        ) : (
          <div
            className={surfaceVariants({
              className: cn(
                "flex flex-col items-center justify-center px-6 text-center",
                compactEmpty ? "py-8" : "min-h-[20rem]",
              ),
            })}
          >
            <img
              src={emptyAutomationsImg}
              alt={i18n.t(($) => {
                return $.workflows.automations.common.noAutomations;
              })}
              className="h-24 w-36 object-contain"
            />
            <p className="mt-3 text-sm font-medium text-foreground">
              {i18n.t(($) => {
                return $.workflows.automations.common.noAutomations;
              })}
            </p>
            <p className="mt-1 text-sm text-muted-foreground">
              {i18n.t(($) => {
                return $.workflows.automations.common.noAutomationsDescription;
              })}
            </p>
          </div>
        )}
      </div>
      {!readOnly && <WorkflowAutomationCreateDialogs workflowId={detail.id} />}
    </section>
  );
}

function WorkflowAutomationCreateDialogs({
  workflowId,
}: {
  readonly workflowId: string;
}) {
  const createDialog = useGet(workflowAutomationCreateDialog$);
  const setCreateDialog = useSet(setWorkflowAutomationCreateDialog$);
  const timezone = useLastResolved(displayTimeZone$);
  const github = useGithubInstallation();
  const dialogProps = (kind: AutomationCreateDialogKind) => {
    return {
      workflowId,
      open: createDialog === kind,
      onOpenChange: (open: boolean) => {
        setCreateDialog(open ? kind : null);
      },
    };
  };
  return (
    <>
      {WORKFLOW_CREATION_FORMS.map((kind) => {
        return (
          <CreateAutomationDialog
            key={kind}
            kind={kind}
            {...dialogProps(kind)}
            timezone={timezone}
            github={github}
          />
        );
      })}
      <CreateWebhookAutomationDialog {...dialogProps("webhook")} />
      <WorkflowWebhookUpgradeDialog />
    </>
  );
}

function useGithubInstallation() {
  const github = useLoadable(githubIntegrationData$);
  return {
    data: github.state === "hasData" ? github.data : null,
    failed: github.state === "hasError",
    ready: github.state === "hasData",
  };
}

interface CreationSource {
  readonly kind: (typeof WORKFLOW_CREATION_FORMS)[number];
  readonly github: ReturnType<typeof useGithubInstallation>;
}

function CreateAutomationDialog({
  workflowId,
  open,
  onOpenChange,
  timezone,
  ...source
}: CreationSource & {
  readonly timezone: string | undefined;
  readonly workflowId: string;
  readonly open: boolean;
  readonly onOpenChange: (open: boolean) => void;
}) {
  // The request outlives the portal. Closing one form must not transfer
  // pending state to another, or forget it if the same form reopens.
  const create = useCreateAutomation(workflowId);
  const displayTimezone =
    source.kind === "scheduled" || source.kind === "once"
      ? timezone
      : AUTOMATION_TIMEZONE;
  if (displayTimezone === undefined) {
    return null;
  }
  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent
        maxWidth={source.kind === "gmail-new-message" ? "2xl" : "lg"}
        contentClassName={
          source.kind.startsWith("github-") ? "overflow-y-auto" : undefined
        }
      >
        <AutomationCreationContent
          {...source}
          timezone={displayTimezone}
          create={create}
          onCancel={() => {
            onOpenChange(false);
          }}
        />
      </DialogContent>
    </Dialog>
  );
}

function notionPageContentUpdatedEventConfigFromForm(
  form: FormData,
  scope: NotionPageContentUpdatedScopeMode,
): NotionPageContentUpdatedEventCreateConfig | null {
  const pageUrl = formTextValue(form, "pageUrl");
  const databaseUrl = formTextValue(form, "databaseUrl");
  if (scope === "page") {
    return pageUrl
      ? {
          provider: "notion",
          event: "page_content_updated",
          pageUrl,
        }
      : null;
  }
  return databaseUrl
    ? {
        provider: "notion",
        event: "page_content_updated",
        databaseUrl,
      }
    : null;
}

function NotionPageContentUpdatedScopeFields({
  scope,
  creating,
  setScope,
}: {
  readonly scope: NotionPageContentUpdatedScopeMode;
  readonly creating: boolean;
  readonly setScope: (scope: NotionPageContentUpdatedScopeMode) => void;
}) {
  const scopeItems: {
    value: NotionPageContentUpdatedScopeMode;
    label: string;
  }[] = [
    {
      value: "page",
      label: i18n.t(($) => {
        return $.workflows.automations.notion.page;
      }),
    },
    {
      value: "database",
      label: i18n.t(($) => {
        return $.workflows.automations.notion.database;
      }),
    },
  ];
  const scopeLabel = i18n.t(($) => {
    return $.workflows.automations.notion.scope;
  });
  const isPage = scope === "page";
  return (
    <>
      <WorkflowSelect
        items={scopeItems}
        label={scopeLabel}
        value={scope}
        disabled={creating}
        onValueChange={setScope}
      />
      <AutomationSourceField
        key={scope}
        required
        name={isPage ? "pageUrl" : "databaseUrl"}
        label={i18n.t(($) => {
          return isPage
            ? $.workflows.automations.notion.pageUrl
            : $.workflows.automations.notion.databaseUrl;
        })}
        placeholder={i18n.t(($) => {
          return isPage
            ? $.workflows.automations.notion.pageUrlPlaceholder
            : $.workflows.automations.notion.databaseUrlPlaceholder;
        })}
        disabled={creating}
      />
    </>
  );
}

function AutomationCreationContent({
  kind,
  timezone,
  github,
  ...props
}: CreationProps & CreationSource & { readonly timezone: string }) {
  const { creating } = props.create;
  if (kind === "google-meet-transcript-generated") {
    return (
      <CreateAutomationForm
        {...props}
        title={i18n.t(($) => {
          return $.workflows.automations.meet.addTitle;
        })}
        description={i18n.t(($) => {
          return $.workflows.automations.meet.addDescription;
        })}
        aria={i18n.t(($) => {
          return $.workflows.automations.meet.addAria;
        })}
        action={i18n.t(($) => {
          return $.workflows.automations.meet.addAction;
        })}
        icon={<Video size={14} />}
        read={() => {
          return {
            kind: "event",
            eventType: kind,
            eventConfig: {
              provider: "google-meet",
              event: "transcript_generated",
              scope: { type: "organizer_user" },
            },
          };
        }}
      >
        <div className="rounded-md border border-border/60 bg-muted/30 px-3 py-2 text-xs text-muted-foreground">
          {i18n.t(($) => {
            return $.workflows.automations.meet.transcriptHint;
          })}
        </div>
      </CreateAutomationForm>
    );
  }
  if (kind === "chat-run-finished") {
    return (
      <CreateAutomationForm
        {...props}
        title={i18n.t(($) => {
          return $.workflows.automations.chat.addTitle;
        })}
        description={i18n.t(($) => {
          return $.workflows.automations.chat.addDescription;
        })}
        aria={i18n.t(($) => {
          return $.workflows.automations.chat.addAria;
        })}
        action={i18n.t(($) => {
          return $.workflows.automations.chat.addAction;
        })}
        spinnerClassName="mr-1.5"
        read={(element) => {
          const eventConfig = buildChatRunFinishedEventConfig(
            new FormData(element),
          );
          return eventConfig
            ? { kind: "event", eventType: kind, eventConfig }
            : null;
        }}
      >
        <ChatRunFinishedAutomationFields creating={creating} />
      </CreateAutomationForm>
    );
  }
  if (kind === "notion-page-content-updated") {
    return <CreateNotionContentForm {...props} />;
  }
  if (kind === "gmail-new-message") {
    return <GmailMessageAutomationForm {...props} />;
  }
  if (kind === "gmail-label-applied") {
    return <GmailLabelAutomationForm {...props} />;
  }
  if (kind === "once" || kind === "scheduled" || kind === "interval") {
    return (
      <ScheduleAutomationForm
        {...props}
        kind={kind}
        displayTimezone={timezone}
      />
    );
  }
  if (
    kind === "google-calendar-event-created" ||
    kind === "google-calendar-event-updated" ||
    kind === "google-calendar-event-cancelled"
  ) {
    return <GoogleCalendarAutomationForm {...props} eventType={kind} />;
  }
  if (
    kind === "google-forms-response-submitted" ||
    kind === "notion-child-page-created" ||
    kind === "notion-database-item-created"
  ) {
    return <CreateSourceForm {...props} kind={kind} />;
  }
  return <GithubAutomationForm {...props} eventType={kind} github={github} />;
}

function AutomationSourceField({
  name,
  label,
  placeholder,
  disabled,
  defaultValue,
  required,
}: {
  readonly required?: boolean;
  readonly name: string;
  readonly label: string;
  readonly placeholder: string;
  readonly disabled: boolean;
  readonly defaultValue?: string;
}) {
  return (
    <label className="flex flex-col gap-1 text-xs text-muted-foreground">
      {label}
      <Input
        name={name}
        aria-label={label}
        disabled={disabled}
        defaultValue={defaultValue}
        required={required}
        placeholder={placeholder}
      />
    </label>
  );
}

type UrlSourceKind =
  | "google-forms-response-submitted"
  | "notion-child-page-created"
  | "notion-database-item-created";

function CreateSourceForm({
  kind,
  ...props
}: CreationProps & { readonly kind: UrlSourceKind }) {
  const fields = sourceUrlField(kind);
  return (
    <CreateAutomationForm
      {...props}
      {...fields.copy}
      icon={fields.icon}
      read={(form) => {
        const value = formTextValue(new FormData(form), fields.fieldName);
        return value ? fields.build(value) : null;
      }}
    >
      <AutomationSourceField
        required
        name={fields.fieldName}
        label={fields.label}
        placeholder={fields.placeholder}
        disabled={props.create.creating}
      />
    </CreateAutomationForm>
  );
}

function sourceUrlField(kind: UrlSourceKind) {
  switch (kind) {
    case "google-forms-response-submitted": {
      return {
        fieldName: "formUrl",
        build: (value: string): WorkflowAutomationFormRequest => {
          return {
            kind: "event",
            eventType: kind,
            eventConfig: {
              provider: "google-forms",
              event: "response_submitted",
              formUrl: value,
            },
          };
        },
        label: i18n.t(($) => {
          return $.workflows.automations.forms.formUrl;
        }),
        placeholder: i18n.t(($) => {
          return $.workflows.automations.forms.formUrlPlaceholder;
        }),
        icon: <FileText size={14} />,
        copy: {
          title: i18n.t(($) => {
            return $.workflows.automations.forms.addTitle;
          }),
          description: i18n.t(($) => {
            return $.workflows.automations.forms.addDescription;
          }),
          aria: i18n.t(($) => {
            return $.workflows.automations.forms.addAria;
          }),
          action: i18n.t(($) => {
            return $.workflows.automations.forms.addAction;
          }),
        },
      };
    }
    case "notion-database-item-created": {
      return {
        fieldName: "databaseUrl",
        build: (value: string): WorkflowAutomationFormRequest => {
          return {
            kind: "event",
            eventType: kind,
            eventConfig: {
              provider: "notion",
              event: "database_item_created",
              databaseUrl: value,
            },
          };
        },
        label: i18n.t(($) => {
          return $.workflows.automations.notion.databaseUrl;
        }),
        placeholder: i18n.t(($) => {
          return $.workflows.automations.notion.databaseUrlPlaceholder;
        }),
        icon: <BrandNotion size={14} />,
        copy: {
          title: i18n.t(($) => {
            return $.workflows.automations.notion.addAction;
          }),
          description: i18n.t(($) => {
            return $.workflows.automations.notion.databaseItemDialogDescription;
          }),
          aria: i18n.t(($) => {
            return $.workflows.automations.notion.databaseItemAddAria;
          }),
          action: i18n.t(($) => {
            return $.workflows.automations.notion.addAction;
          }),
        },
      };
    }
    case "notion-child-page-created": {
      return {
        fieldName: "parentPageUrl",
        build: (value: string): WorkflowAutomationFormRequest => {
          return {
            kind: "event",
            eventType: kind,
            eventConfig: {
              provider: "notion",
              event: "child_page_created",
              parentPageUrl: value,
            },
          };
        },
        label: i18n.t(($) => {
          return $.workflows.automations.notion.parentPageUrl;
        }),
        placeholder: i18n.t(($) => {
          return $.workflows.automations.notion.pageUrlPlaceholder;
        }),
        icon: <BrandNotion size={14} />,
        copy: {
          title: i18n.t(($) => {
            return $.workflows.automations.notion.addAction;
          }),
          description: i18n.t(($) => {
            return $.workflows.automations.notion.childPageDialogDescription;
          }),
          aria: i18n.t(($) => {
            return $.workflows.automations.notion.childPageAddAria;
          }),
          action: i18n.t(($) => {
            return $.workflows.automations.notion.addAction;
          }),
        },
      };
    }
  }
}

function CreateNotionContentForm(props: CreationProps) {
  const scope = useGet(automationFormDraft$).notionPageContentUpdatedScope;
  const patchDraft = useSet(patchAutomationFormDraft$);
  return (
    <CreateAutomationForm
      {...props}
      title={i18n.t(($) => {
        return $.workflows.automations.notion.addAction;
      })}
      description={i18n.t(($) => {
        return $.workflows.automations.notion.contentUpdatedDialogDescription;
      })}
      aria={i18n.t(($) => {
        return $.workflows.automations.notion.contentUpdatedAddAria;
      })}
      action={i18n.t(($) => {
        return $.workflows.automations.notion.addAction;
      })}
      icon={<BrandNotion size={14} />}
      read={(element) => {
        const form = new FormData(element);
        const eventConfig = notionPageContentUpdatedEventConfigFromForm(
          form,
          scope,
        );
        return eventConfig
          ? {
              kind: "event",
              eventType: "notion-page-content-updated",
              eventConfig,
            }
          : null;
      }}
    >
      <NotionPageContentUpdatedScopeFields
        scope={scope}
        setScope={(notionPageContentUpdatedScope) => {
          patchDraft({ notionPageContentUpdatedScope });
        }}
        creating={props.create.creating}
      />
    </CreateAutomationForm>
  );
}

function ScheduleAutomationForm(
  props: (
    | (CreationProps & { readonly kind: "interval" | "once" | "scheduled" })
    | {
        readonly automation: Extract<
          WorkflowAutomationSummary,
          { kind: "schedule" }
        >;
        readonly onCancel: () => void;
      }
  ) & { readonly displayTimezone: string },
) {
  const cronFields = useGet(automationFormDraft$).scheduleCronFields;
  const patchDraft = useSet(patchAutomationFormDraft$);
  const editing = "automation" in props;
  const update = useUpdateAutomation(editing ? props.automation.id : "");
  const scheduleType: WorkflowScheduleType = editing
    ? props.automation.schedule.type
    : props.kind === "interval"
      ? "loop"
      : props.kind === "scheduled"
        ? "cron"
        : "once";
  const copy = editing
    ? {
        title: i18n.t(($) => {
          return $.workflows.automations.schedule.editSchedule;
        }),
        aria: i18n.t(($) => {
          return $.workflows.automations.schedule.updateScheduleAria;
        }),
        action: (
          <span>
            {i18n.t(($) => {
              return $.workflows.automations.schedule.saveSchedule;
            })}
          </span>
        ),
        icon: <Clock size={13} />,
        size: 13 as const,
      }
    : scheduleCreationCopy(props.kind);
  const busy = editing ? update.saving : props.create.creating;
  return (
    <AutomationDialogForm
      {...copy}
      busy={busy}
      onCancel={props.onCancel}
      onSubmit={(element) => {
        const schedule = buildAutomationSchedule(
          scheduleType,
          new FormData(element),
          cronFields,
          props.displayTimezone,
        );
        if (!schedule) {
          return;
        }
        if (editing) {
          update.submit({ schedule });
        } else {
          props.create.submit({ schedule });
        }
      }}
    >
      <ScheduleAutomationFields
        scheduleType={scheduleType}
        cronFields={cronFields}
        setCronFields={(scheduleCronFields) => {
          patchDraft({ scheduleCronFields });
        }}
        displayTimezone={props.displayTimezone}
        defaultIntervalSeconds={
          editing && props.automation.schedule.type === "loop"
            ? props.automation.schedule.intervalSeconds
            : undefined
        }
        defaultAtTime={
          editing && props.automation.schedule.type === "once"
            ? localDateTimeInputValue(props.automation.schedule.atTime)
            : undefined
        }
        disabled={busy}
      />
    </AutomationDialogForm>
  );
}

function scheduleCreationCopy(kind: "interval" | "once" | "scheduled") {
  return {
    title: i18n.t(($) => {
      return kind === "interval"
        ? $.workflows.automations.schedule.addIntervalTitle
        : kind === "scheduled"
          ? $.workflows.automations.schedule.addScheduleTitle
          : $.workflows.automations.schedule.addOnceTitle;
    }),
    aria: i18n.t(($) => {
      return kind === "interval"
        ? $.workflows.automations.schedule.addIntervalAria
        : kind === "scheduled"
          ? $.workflows.automations.schedule.addScheduleAria
          : $.workflows.automations.schedule.addOnceAria;
    }),
    action: i18n.t(($) => {
      return kind === "interval"
        ? $.workflows.automations.schedule.addIntervalAction
        : kind === "scheduled"
          ? $.workflows.automations.schedule.addScheduleAction
          : $.workflows.automations.schedule.addOnceAction;
    }),
    description: i18n.t(($) => {
      return kind === "interval"
        ? $.workflows.automations.schedule.addIntervalDescription
        : kind === "scheduled"
          ? $.workflows.automations.schedule.addScheduleDescription
          : $.workflows.automations.schedule.addOnceDescription;
    }),
  };
}

function ScheduleAutomationFields({
  scheduleType,
  cronFields,
  setCronFields,
  displayTimezone,
  disabled,
  defaultIntervalSeconds,
  defaultAtTime,
}: {
  readonly scheduleType: WorkflowScheduleType;
  readonly cronFields: WorkflowCronFields;
  readonly setCronFields: (fields: WorkflowCronFields) => void;
  readonly displayTimezone: string;
  readonly disabled: boolean;
  readonly defaultIntervalSeconds?: number;
  readonly defaultAtTime?: string;
}) {
  if (scheduleType === "loop") {
    return (
      <WorkflowIntervalField
        label={i18n.t(($) => {
          return $.workflows.automations.schedule.every;
        })}
        disabled={disabled}
        defaultIntervalSeconds={defaultIntervalSeconds}
      />
    );
  }

  if (scheduleType === "once") {
    return (
      <label className="flex flex-col gap-1 text-xs text-muted-foreground">
        {i18n.t(($) => {
          return $.workflows.automations.schedule.runAt;
        })}
        <Input
          name="atTime"
          aria-label={i18n.t(($) => {
            return $.workflows.automations.schedule.runAt;
          })}
          type="datetime-local"
          defaultValue={defaultAtTime}
          disabled={disabled}
        />
        <span className="text-xs text-muted-foreground">
          {i18n.t(
            ($) => {
              return $.workflows.automations.schedule.displaysIn;
            },
            { timezone: timezoneDisplayName(displayTimezone) },
          )}
        </span>
      </label>
    );
  }

  return (
    <WorkflowCronFieldsForm
      fields={cronFields}
      onChange={setCronFields}
      displayTimezone={displayTimezone}
      disabled={disabled}
    />
  );
}

const WORKFLOW_DAY_OF_MONTH_ITEMS = Array.from({ length: 31 }, (_, index) => {
  const day = String(index + 1);
  return { value: day, label: day };
});

function WorkflowCronFieldsForm({
  fields,
  onChange,
  displayTimezone,
  disabled,
}: {
  readonly fields: WorkflowCronFields;
  readonly onChange: (fields: WorkflowCronFields) => void;
  readonly displayTimezone: string;
  readonly disabled: boolean;
}) {
  const updateFields = (patch: Partial<WorkflowCronFields>) => {
    onChange({ ...fields, ...patch });
  };
  const cronLabel = i18n.t(($) => {
    return $.workflows.automations.schedule.cronExpression;
  });
  return (
    <div className="flex flex-col gap-3">
      <WorkflowSelect
        label={i18n.t(($) => {
          return $.workflows.automations.schedule.repeats;
        })}
        items={WORKFLOW_CRON_FREQUENCIES.map((value) => {
          return { value, label: workflowCronFrequencyLabel(value) };
        })}
        value={fields.frequency}
        disabled={disabled}
        onValueChange={(frequency) => {
          updateFields({ frequency });
        }}
      />

      {fields.frequency === "custom" ? (
        <label className="flex flex-col gap-1 text-xs text-muted-foreground">
          {cronLabel}
          <Input
            aria-label={cronLabel}
            value={fields.customCronExpression}
            disabled={disabled}
            placeholder="0 9 * * *"
            onChange={(event) => {
              updateFields({
                customCronExpression: event.currentTarget.value,
              });
            }}
          />
        </label>
      ) : (
        <>
          {fields.frequency === "every_week" ? (
            <WorkflowDayOfWeekPicker
              dayOfWeek={fields.dayOfWeek}
              disabled={disabled}
              onChange={(dayOfWeek) => {
                updateFields({ dayOfWeek });
              }}
            />
          ) : null}

          {fields.frequency === "every_month" ? (
            <WorkflowSelect
              label={i18n.t(($) => {
                return $.workflows.automations.schedule.dayOfMonth;
              })}
              items={WORKFLOW_DAY_OF_MONTH_ITEMS}
              value={fields.dayOfMonth}
              disabled={disabled}
              onValueChange={(dayOfMonth) => {
                updateFields({ dayOfMonth });
              }}
            />
          ) : null}

          <WorkflowCronTimeField
            hour={fields.hour}
            minute={fields.minute}
            displayTimezone={displayTimezone}
            disabled={disabled}
            onHourChange={(hour) => {
              updateFields({ hour });
            }}
            onMinuteChange={(minute) => {
              updateFields({ minute });
            }}
          />
        </>
      )}
    </div>
  );
}

function WorkflowCronTimeField({
  hour,
  minute,
  displayTimezone,
  disabled,
  onHourChange,
  onMinuteChange,
}: {
  readonly hour: number;
  readonly minute: number;
  readonly displayTimezone: string;
  readonly disabled: boolean;
  readonly onHourChange: (hour: number) => void;
  readonly onMinuteChange: (minute: number) => void;
}) {
  const toItems = (options: readonly number[]) => {
    return options.map((option) => {
      return {
        value: String(option),
        label: String(option).padStart(2, "0"),
      };
    });
  };
  return (
    <div className="flex flex-col gap-1">
      <span className="text-xs text-muted-foreground">
        {i18n.t(
          ($) => {
            return $.workflows.automations.schedule.time;
          },
          { timezone: timezoneDisplayName(displayTimezone) },
        )}
      </span>
      <div className="flex items-center gap-2">
        <WorkflowSelect
          items={toItems(WORKFLOW_CRON_HOUR_OPTIONS)}
          value={String(hour)}
          disabled={disabled}
          triggerClassName="h-9 w-20"
          ariaLabel={i18n.t(($) => {
            return $.workflows.automations.schedule.hour;
          })}
          onValueChange={(nextValue) => {
            onHourChange(Number(nextValue));
          }}
        />
        <span className="text-muted-foreground">:</span>
        <WorkflowSelect
          items={toItems(getWorkflowMinuteOptions(minute))}
          value={String(minute)}
          disabled={disabled}
          triggerClassName="h-9 w-20"
          ariaLabel={i18n.t(($) => {
            return $.workflows.automations.schedule.minute;
          })}
          onValueChange={(nextValue) => {
            onMinuteChange(Number(nextValue));
          }}
        />
      </div>
    </div>
  );
}

function WorkflowDayOfWeekPicker({
  dayOfWeek,
  disabled,
  onChange,
}: {
  readonly dayOfWeek: string;
  readonly disabled: boolean;
  readonly onChange: (dayOfWeek: string) => void;
}) {
  const weekdayFormat = useGet(utcWeekdayShortFormat$);
  return (
    <div className="flex flex-col gap-1">
      <span className="text-xs text-muted-foreground">
        {i18n.t(($) => {
          return $.workflows.automations.schedule.dayOfWeek;
        })}
      </span>
      <ToggleGroup
        multiple
        value={dayOfWeek.split(",").filter(Boolean)}
        disabled={disabled}
        aria-label={i18n.t(($) => {
          return $.workflows.automations.schedule.dayOfWeek;
        })}
        className="flex flex-wrap gap-1"
        onValueChange={(days) => {
          if (days.length > 0) {
            onChange(days.join(","));
          }
        }}
      >
        {workflowDayOfWeekOptions(weekdayFormat).map(([value, label]) => {
          return (
            <Toggle
              key={value}
              value={value}
              type="button"
              size="sm"
              variant="primary"
              className="min-w-10 px-2 text-xs disabled:opacity-60"
            >
              {label}
            </Toggle>
          );
        })}
      </ToggleGroup>
    </div>
  );
}

function updateGmailMatchCondition(
  conditions: readonly GmailMatchCondition[],
  index: number,
  update: Partial<GmailMatchCondition>,
): readonly GmailMatchCondition[] {
  return conditions.map((condition, conditionIndex) => {
    return conditionIndex === index ? { ...condition, ...update } : condition;
  });
}

function gmailMatchConditionUsed(
  conditions: readonly GmailMatchCondition[],
  index: number,
  field: GmailMatchField,
  operator: GmailMatchOperator,
): boolean {
  return conditions.some((condition, conditionIndex) => {
    return (
      conditionIndex !== index &&
      condition.field === field &&
      condition.operator === operator
    );
  });
}

function gmailMatchConditionCopy(index: number) {
  const number = index + 1;
  return {
    fieldAria: i18n.t(
      ($) => {
        return $.workflows.automations.gmail.conditionField;
      },
      { number },
    ),
    operatorAria: i18n.t(
      ($) => {
        return $.workflows.automations.gmail.conditionOperator;
      },
      { number },
    ),
    placeholder: i18n.t(($) => {
      return $.workflows.automations.gmail.enterValue;
    }),
    removeAria: i18n.t(
      ($) => {
        return $.workflows.automations.gmail.removeCondition;
      },
      { number },
    ),
  };
}

function removeGmailMatchCondition(
  conditions: readonly GmailMatchCondition[],
  index: number,
): readonly GmailMatchCondition[] {
  return conditions.filter((_, conditionIndex) => {
    return conditionIndex !== index;
  });
}

function gmailMatchConditionSelectItems(
  condition: GmailMatchCondition,
  conditions: readonly GmailMatchCondition[],
  index: number,
) {
  const fieldItems = GMAIL_MATCH_FIELD_NAMES.map((field) => {
    const operator = gmailMatchOperatorForField(field, condition.operator);
    return {
      value: field,
      label: gmailMatchFieldLabel(field),
      disabled: gmailMatchConditionUsed(conditions, index, field, operator),
    };
  });
  const operatorItems = gmailMatchOperatorsForField(condition.field).map(
    (operator) => {
      return {
        value: operator,
        label: gmailMatchOperatorLabel(operator),
        disabled: gmailMatchConditionUsed(
          conditions,
          index,
          condition.field,
          operator,
        ),
      };
    },
  );
  return { fieldItems, operatorItems };
}

function GmailMatchConditionRow({
  condition,
  conditions,
  index,
  disabled,
  onChange,
}: {
  readonly condition: GmailMatchCondition;
  readonly conditions: readonly GmailMatchCondition[];
  readonly index: number;
  readonly disabled: boolean;
  readonly onChange: (conditions: readonly GmailMatchCondition[]) => void;
}) {
  const fieldLabel = gmailMatchFieldLabel(condition.field);
  const { fieldItems, operatorItems } = gmailMatchConditionSelectItems(
    condition,
    conditions,
    index,
  );
  const operatorLabel = gmailMatchOperatorLabel(condition.operator);
  const copy = gmailMatchConditionCopy(index);
  const valueAriaLabel = `${fieldLabel} ${operatorLabel.toLocaleLowerCase(
    currentLocale(),
  )}`;
  const updateCondition = (update: Partial<GmailMatchCondition>) => {
    onChange(updateGmailMatchCondition(conditions, index, update));
  };

  return (
    <div className="group grid grid-cols-[minmax(0,1fr)_minmax(0,1.5fr)_2.25rem] items-center gap-2 sm:grid-cols-[minmax(0,0.85fr)_minmax(0,1.35fr)_minmax(0,2fr)_2.25rem]">
      <WorkflowSelect
        items={fieldItems}
        value={condition.field}
        disabled={disabled}
        triggerClassName={undefined}
        ariaLabel={copy.fieldAria}
        onValueChange={(field) => {
          updateCondition({
            field,
            operator: gmailMatchOperatorForField(field, condition.operator),
          });
        }}
      />
      <WorkflowSelect
        items={operatorItems}
        value={condition.operator}
        disabled={disabled}
        triggerClassName={undefined}
        ariaLabel={copy.operatorAria}
        onValueChange={(operator) => {
          updateCondition({ operator });
        }}
      />
      <Input
        name={`${condition.field}${GMAIL_OPERATOR_SUFFIXES[condition.operator]}`}
        aria-label={valueAriaLabel}
        value={condition.value}
        disabled={disabled}
        placeholder={copy.placeholder}
        className="col-span-2 row-start-2 sm:col-auto sm:row-auto"
        onChange={(event) => {
          updateCondition({ value: event.currentTarget.value });
        }}
      />
      <Button
        showTooltip
        type="button"
        variant="ghost"
        size="icon"
        aria-label={copy.removeAria}
        disabled={disabled || conditions.length === 1}
        className="col-start-3 row-start-1 h-9 w-9 shrink-0 text-muted-foreground hover:bg-state-hover hover:text-foreground sm:col-auto sm:row-auto [@media(hover:hover)]:opacity-0 [@media(hover:hover)]:group-hover:opacity-100 [@media(hover:hover)]:focus-visible:opacity-100"
        onClick={() => {
          onChange(removeGmailMatchCondition(conditions, index));
        }}
      >
        <X size={16} />
      </Button>
    </div>
  );
}

function GmailMatchConditionsEditor({
  conditions,
  disabled,
  onChange,
}: {
  readonly conditions: readonly GmailMatchCondition[];
  readonly disabled: boolean;
  readonly onChange: (conditions: readonly GmailMatchCondition[]) => void;
}) {
  const nextCondition = nextGmailMatchCondition(conditions);
  return (
    <div className="flex flex-col gap-2">
      {conditions.map((condition, index) => {
        return (
          <GmailMatchConditionRow
            key={`${condition.field}-${condition.operator}`}
            condition={condition}
            conditions={conditions}
            index={index}
            disabled={disabled}
            onChange={onChange}
          />
        );
      })}
      <Button
        type="button"
        variant="ghost"
        size="sm"
        disabled={disabled || !nextCondition}
        className="-ml-2 w-fit px-2 font-normal"
        onClick={() => {
          if (nextCondition) {
            onChange([...conditions, nextCondition]);
          }
        }}
      >
        <Plus size={14} />
        {i18n.t(($) => {
          return $.workflows.automations.gmail.addCondition;
        })}
      </Button>
    </div>
  );
}

function GmailMessageAutomationForm(
  props:
    | CreationProps
    | {
        readonly automation: Extract<
          WorkflowAutomationSummary,
          { eventType: "gmail-new-message" }
        >;
        readonly onCancel: () => void;
      },
) {
  const conditions = useGet(automationFormDraft$).gmailMatchConditions;
  const patchDraft = useSet(patchAutomationFormDraft$);
  const editing = "automation" in props;
  const update = useUpdateAutomation(editing ? props.automation.id : "");
  const busy = editing ? update.saving : props.create.creating;
  return (
    <AutomationDialogForm
      title={i18n.t(($) => {
        return editing
          ? $.workflows.automations.gmail.editMatch
          : $.workflows.automations.gmail.addMessageTitle;
      })}
      description={
        editing
          ? undefined
          : i18n.t(($) => {
              return $.workflows.automations.gmail.addMessageDescription;
            })
      }
      aria={i18n.t(($) => {
        return editing
          ? $.workflows.automations.gmail.updateMessageAria
          : $.workflows.automations.gmail.addMessageAria;
      })}
      action={
        editing ? (
          <span>
            {i18n.t(($) => {
              return $.workflows.automations.gmail.saveMatch;
            })}
          </span>
        ) : (
          i18n.t(($) => {
            return $.workflows.automations.gmail.addMessageAction;
          })
        )
      }
      icon={editing ? <Mail size={13} /> : undefined}
      size={editing ? 13 : undefined}
      busy={busy}
      onCancel={props.onCancel}
      onSubmit={(element) => {
        const eventConfig = buildGmailNewMessageEventConfig(
          new FormData(element),
          editing ? props.automation.eventConfig : undefined,
        );
        if (editing) {
          update.submit({ eventConfig });
        } else {
          props.create.submit({
            kind: "event",
            eventType: "gmail-new-message",
            eventConfig,
          });
        }
      }}
    >
      <GmailMatchConditionsEditor
        conditions={conditions}
        disabled={busy}
        onChange={(gmailMatchConditions) => {
          patchDraft({ gmailMatchConditions });
        }}
      />
    </AutomationDialogForm>
  );
}

function GmailLabelAutomationForm(
  props:
    | CreationProps
    | {
        readonly automation: Extract<
          WorkflowAutomationSummary,
          { eventType: "gmail-label-applied" }
        >;
        readonly onCancel: () => void;
      },
) {
  const editing = "automation" in props;
  const update = useUpdateAutomation(editing ? props.automation.id : "");
  const busy = editing ? update.saving : props.create.creating;
  return (
    <AutomationDialogForm
      title={i18n.t(($) => {
        return editing
          ? $.workflows.automations.gmail.editLabel
          : $.workflows.automations.gmail.addLabelTitle;
      })}
      description={
        editing
          ? undefined
          : i18n.t(($) => {
              return $.workflows.automations.gmail.addLabelDescription;
            })
      }
      aria={i18n.t(($) => {
        return editing
          ? $.workflows.automations.gmail.updateLabelAria
          : $.workflows.automations.gmail.addLabelAria;
      })}
      action={
        editing ? (
          <span>
            {i18n.t(($) => {
              return $.workflows.automations.gmail.saveLabel;
            })}
          </span>
        ) : (
          i18n.t(($) => {
            return $.workflows.automations.gmail.addLabelAction;
          })
        )
      }
      icon={editing ? <Mail size={13} /> : undefined}
      size={editing ? 13 : undefined}
      busy={busy}
      onCancel={props.onCancel}
      onSubmit={(element) => {
        const eventConfig = buildGmailLabelAppliedEventConfig(
          new FormData(element),
        );
        if (!eventConfig) {
          return;
        }
        if (editing) {
          update.submit({ eventConfig });
        } else {
          props.create.submit({
            kind: "event",
            eventType: "gmail-label-applied",
            eventConfig,
          });
        }
      }}
    >
      <GmailLabelNameField
        error={editing ? update.error : props.create.error}
        defaultValue={
          editing ? props.automation.eventConfig.labelName : undefined
        }
        disabled={busy}
        className={editing ? AUTOMATION_FIELD_CLASS : undefined}
      />
    </AutomationDialogForm>
  );
}

function signedWebhookCurlExample(
  automation: Pick<
    WebhookWorkflowAutomationSummary,
    "webhookSecret" | "webhookUrl"
  >,
): string {
  const secret = automation.webhookSecret ?? "<signing-secret>";
  const webhookUrl = automation.webhookUrl ?? "<webhook-url>";
  return [
    `BODY='{"hello":"world"}'`,
    "TIMESTAMP=$(date +%s)",
    `SIGNATURE=$(printf "%s.%s" "$TIMESTAMP" "$BODY" | openssl dgst -sha256 -hmac "${secret}" -hex | awk '{print $2}')`,
    `curl -X POST "${webhookUrl}" \\`,
    '  -H "Content-Type: application/json" \\',
    '  -H "X-Okou-Timestamp: $TIMESTAMP" \\',
    '  -H "X-Okou-Signature: $SIGNATURE" \\',
    '  --data "$BODY"',
  ].join("\n");
}

function GmailLabelNameField({
  error,
  disabled,
  defaultValue,
  className,
}: {
  readonly error: unknown;
  readonly disabled: boolean;
  readonly defaultValue?: string;
  readonly className?: string;
}) {
  const labelNotFound =
    error instanceof ApiError &&
    error.status === 400 &&
    error.code === GMAIL_LABEL_NOT_FOUND_ERROR_CODE &&
    error.expected;

  return (
    <Field.Root
      invalid={labelNotFound}
      className="flex flex-col gap-1 text-xs text-muted-foreground"
    >
      <Field.Label>
        {i18n.t(($) => {
          return $.workflows.automations.gmail.labelName;
        })}
      </Field.Label>
      <Input
        name="labelName"
        required
        disabled={disabled}
        defaultValue={defaultValue}
        placeholder={i18n.t(($) => {
          return $.workflows.automations.gmail.labelPlaceholder;
        })}
        className={className}
      />
      <Field.Error
        match={labelNotFound}
        role="alert"
        className="text-xs text-destructive"
      >
        {i18n.t(($) => {
          return $.workflows.automations.gmail.labelNotFound;
        })}
      </Field.Error>
    </Field.Root>
  );
}

interface GithubFilterFieldSpec {
  readonly inputName: string;
  readonly label: string;
  readonly placeholder: string;
  readonly defaultValues?: readonly string[];
}

function GithubFilterFields({
  fields,
  disabled,
}: {
  readonly fields: readonly GithubFilterFieldSpec[];
  readonly disabled: boolean;
}) {
  return (
    <>
      {fields.map((field) => {
        return (
          <label
            key={field.inputName}
            className="flex flex-col gap-1 text-xs text-muted-foreground"
          >
            {field.label}
            <Input
              name={field.inputName}
              aria-label={field.label}
              disabled={disabled}
              defaultValue={field.defaultValues?.join(", ") ?? ""}
              placeholder={field.placeholder}
            />
          </label>
        );
      })}
    </>
  );
}

function GithubTriStateSelect({
  name,
  label,
  trueLabel,
  falseLabel,
  defaultValue,
  disabled,
}: {
  readonly name: string;
  readonly label: string;
  readonly trueLabel: string;
  readonly falseLabel: string;
  readonly defaultValue: boolean | undefined;
  readonly disabled: boolean;
}) {
  const items = [
    {
      value: "any",
      label: i18n.t(($) => {
        return $.workflows.automations.github.any;
      }),
    },
    { value: "true", label: trueLabel },
    { value: "false", label: falseLabel },
  ];
  return (
    <WorkflowSelect
      items={items}
      label={label}
      name={name}
      defaultValue={defaultValue === undefined ? "any" : String(defaultValue)}
      disabled={disabled}
    />
  );
}

function GithubCheckboxFilters<
  T extends
    | GithubWorkflowRunConclusion
    | GithubDeploymentState
    | GithubPullRequestReviewState,
>({
  name,
  label,
  options,
  hint,
  selected,
  disabled,
}: {
  readonly name: string;
  readonly label: string;
  readonly options: readonly T[];
  readonly hint?: string;
  readonly selected?: readonly T[];
  readonly disabled: boolean;
}) {
  return (
    <fieldset className="flex flex-col gap-2">
      <legend className="text-xs text-muted-foreground">{label}</legend>
      <div className="grid grid-cols-2 gap-2">
        {options.map((option) => {
          return (
            <label
              key={option}
              className="flex items-center gap-2 text-xs text-foreground"
            >
              {/* Use native inputs so FormData.getAll(name) carries each value. */}
              <input
                type="checkbox"
                name={name}
                value={option}
                disabled={disabled}
                defaultChecked={selected?.includes(option)}
                className="size-4 accent-primary"
              />
              {githubAutomationFilterValueLabel(option)}
            </label>
          );
        })}
      </div>
      <p className="text-xs text-muted-foreground">
        {hint ??
          i18n.t(($) => {
            return $.workflows.automations.github.selectNoneAny;
          })}
      </p>
    </fieldset>
  );
}

function GithubWorkflowFields({
  disabled,
  job,
  filters,
}: {
  readonly disabled: boolean;
} & (
  | {
      readonly job: true;
      readonly filters?: GithubWorkflowJobCompletedEventConfig["filters"];
    }
  | {
      readonly job: false;
      readonly filters?: GithubWorkflowRunCompletedEventConfig["filters"];
    }
)) {
  const fields: GithubFilterFieldSpec[] = [
    {
      inputName: "workflows",
      label: i18n.t(($) => {
        return $.workflows.automations.github.workflows;
      }),
      placeholder: i18n.t(($) => {
        return job
          ? $.workflows.automations.github.workflowsShortPlaceholder
          : $.workflows.automations.github.workflowsPlaceholder;
      }),
      defaultValues: filters?.workflows,
    },
    ...(job
      ? [
          {
            inputName: "jobs",
            label: i18n.t(($) => {
              return $.workflows.automations.github.jobs;
            }),
            placeholder: i18n.t(($) => {
              return $.workflows.automations.github.jobsPlaceholder;
            }),
            defaultValues: filters?.jobs,
          },
        ]
      : []),
    {
      inputName: "branches",
      label: i18n.t(($) => {
        return $.workflows.automations.github.branches;
      }),
      placeholder: i18n.t(($) => {
        return $.workflows.automations.github.branchesPlaceholder;
      }),
      defaultValues: filters?.branches,
    },
    ...(job
      ? [
          {
            inputName: "runnerLabels",
            label: i18n.t(($) => {
              return $.workflows.automations.github.runnerLabels;
            }),
            placeholder: i18n.t(($) => {
              return $.workflows.automations.github.runnerLabelsPlaceholder;
            }),
            defaultValues: filters?.runnerLabels,
          },
          {
            inputName: "runnerGroups",
            label: i18n.t(($) => {
              return $.workflows.automations.github.runnerGroups;
            }),
            placeholder: i18n.t(($) => {
              return $.workflows.automations.github.runnerGroupsPlaceholder;
            }),
            defaultValues: filters?.runnerGroups,
          },
        ]
      : [
          {
            inputName: "events",
            label: i18n.t(($) => {
              return $.workflows.automations.github.events;
            }),
            placeholder: i18n.t(($) => {
              return $.workflows.automations.github.eventsPlaceholder;
            }),
            defaultValues: filters?.events,
          },
          {
            inputName: "actors",
            label: i18n.t(($) => {
              return $.workflows.automations.github.actors;
            }),
            placeholder: i18n.t(($) => {
              return $.workflows.automations.github.actorsPlaceholder;
            }),
            defaultValues: filters?.actors,
          },
        ]),
  ];
  return (
    <>
      <GithubFilterFields fields={fields} disabled={disabled} />
      <GithubCheckboxFilters
        name="conclusions"
        label={i18n.t(($) => {
          return $.workflows.automations.github.conclusions;
        })}
        options={GITHUB_WORKFLOW_RUN_CONCLUSION_OPTIONS}
        selected={filters?.conclusions}
        disabled={disabled}
        hint={
          job
            ? undefined
            : i18n.t(($) => {
                return $.workflows.automations.github.selectNoneConclusion;
              })
        }
      />
    </>
  );
}

function GithubReviewAutomationFields({
  disabled,
  config,
}: {
  readonly disabled: boolean;
  readonly config?: GithubPullRequestReviewSubmittedEventConfig;
}) {
  return (
    <>
      <GithubFilterFields
        disabled={disabled}
        fields={[
          {
            inputName: "baseBranches",
            label: i18n.t(($) => {
              return $.workflows.automations.github.baseBranches;
            }),
            placeholder: i18n.t(($) => {
              return $.workflows.automations.github.branchesPlaceholder;
            }),
            defaultValues: config?.filters.baseBranches,
          },
          {
            inputName: "headBranches",
            label: i18n.t(($) => {
              return $.workflows.automations.github.headBranches;
            }),
            placeholder: i18n.t(($) => {
              return $.workflows.automations.github.headBranchesPlaceholder;
            }),
            defaultValues: config?.filters.headBranches,
          },
          {
            inputName: "trustedAuthors",
            label: i18n.t(($) => {
              return $.workflows.automations.github.trustedAuthors;
            }),
            placeholder: i18n.t(($) => {
              return $.workflows.automations.github.authorsPlaceholder;
            }),
            defaultValues: config?.filters.trustedAuthors,
          },
        ]}
      />
      <GithubCheckboxFilters
        name="reviewStates"
        label={i18n.t(($) => {
          return $.workflows.automations.github.reviewStates;
        })}
        options={GITHUB_REVIEW_STATE_OPTIONS}
        selected={config?.filters.reviewStates}
        disabled={disabled}
      />
    </>
  );
}

function GithubDeploymentAutomationFields({
  disabled,
  config,
}: {
  readonly disabled: boolean;
  readonly config?: GithubDeploymentStatusCreatedEventConfig;
}) {
  return (
    <>
      <GithubFilterFields
        disabled={disabled}
        fields={[
          {
            inputName: "environments",
            label: i18n.t(($) => {
              return $.workflows.automations.github.environments;
            }),
            placeholder: i18n.t(($) => {
              return $.workflows.automations.github.environmentsPlaceholder;
            }),
            defaultValues: config?.filters.environments,
          },
          {
            inputName: "refs",
            label: i18n.t(($) => {
              return $.workflows.automations.github.refs;
            }),
            placeholder: i18n.t(($) => {
              return $.workflows.automations.github.refsPlaceholder;
            }),
            defaultValues: config?.filters.refs,
          },
        ]}
      />
      <GithubTriStateSelect
        name="productionEnvironment"
        label={i18n.t(($) => {
          return $.workflows.automations.github.productionEnvironment;
        })}
        trueLabel={i18n.t(($) => {
          return $.workflows.automations.github.productionOnly;
        })}
        falseLabel={i18n.t(($) => {
          return $.workflows.automations.github.nonProductionOnly;
        })}
        defaultValue={config?.filters.productionEnvironment}
        disabled={disabled}
      />
      <GithubFilterFields
        disabled={disabled}
        fields={[
          {
            inputName: "creators",
            label: i18n.t(($) => {
              return $.workflows.automations.github.creators;
            }),
            placeholder: i18n.t(($) => {
              return $.workflows.automations.github.creatorsPlaceholder;
            }),
            defaultValues: config?.filters.creators,
          },
          {
            inputName: "apps",
            label: i18n.t(($) => {
              return $.workflows.automations.github.apps;
            }),
            placeholder: i18n.t(($) => {
              return $.workflows.automations.github.appsPlaceholder;
            }),
            defaultValues: config?.filters.apps,
          },
        ]}
      />
      <GithubCheckboxFilters
        name="deploymentStates"
        label={i18n.t(($) => {
          return $.workflows.automations.github.deploymentStates;
        })}
        options={GITHUB_DEPLOYMENT_STATE_OPTIONS}
        selected={config?.filters.states}
        disabled={disabled}
      />
    </>
  );
}

function GithubCommentAutomationFields({
  disabled,
  config,
}: {
  readonly disabled: boolean;
  readonly config?: GithubIssueCommentCreatedEventConfig;
}) {
  return (
    <>
      <WorkflowSelect
        items={GITHUB_SUBJECT_FILTERS.map((value) => {
          return { value, label: githubSubjectLabel(value) };
        })}
        label={i18n.t(($) => {
          return $.workflows.automations.github.subject;
        })}
        name="subject"
        defaultValue={config?.filters.subject ?? "both"}
        disabled={disabled}
      />
      <GithubFilterFields
        disabled={disabled}
        fields={[
          {
            inputName: "trustedAuthors",
            label: i18n.t(($) => {
              return $.workflows.automations.github.trustedAuthors;
            }),
            placeholder: i18n.t(($) => {
              return $.workflows.automations.github.authorsPlaceholder;
            }),
            defaultValues: config?.filters.trustedAuthors,
          },
          {
            inputName: "commentPrefixes",
            label: i18n.t(($) => {
              return $.workflows.automations.github.commentPrefixes;
            }),
            placeholder: i18n.t(($) => {
              return $.workflows.automations.github.commentPrefixesPlaceholder;
            }),
            defaultValues: config?.filters.commentPrefixes,
          },
        ]}
      />
    </>
  );
}

function GithubPullRequestAutomationFields({
  disabled,
  config,
}: {
  readonly disabled: boolean;
  readonly config?: GithubPullRequestEventConfig;
}) {
  const action = useGet(automationFormDraft$).githubPullRequestAction;
  const patchDraft = useSet(patchAutomationFormDraft$);
  return (
    <>
      <AutomationSourceField
        required
        name="repository"
        label={i18n.t(($) => {
          return $.workflows.automations.github.repository;
        })}
        defaultValue={config?.repository ?? ""}
        placeholder={i18n.t(($) => {
          return $.workflows.automations.github.repositoryPlaceholder;
        })}
        disabled={disabled}
      />
      <WorkflowSelect
        items={GITHUB_PULL_REQUEST_ACTIONS.map((value) => {
          return { value, label: githubPullRequestActionLabel(value) };
        })}
        label={i18n.t(($) => {
          return $.workflows.automations.github.pullRequestAction;
        })}
        name="action"
        value={action}
        disabled={disabled}
        onValueChange={(githubPullRequestAction) => {
          patchDraft({ githubPullRequestAction });
        }}
      />
      {action === "closed" ? (
        <GithubTriStateSelect
          name="merged"
          label={i18n.t(($) => {
            return $.workflows.automations.github.pullRequestMerged;
          })}
          trueLabel={i18n.t(($) => {
            return $.workflows.automations.github.pullRequestMergedOnly;
          })}
          falseLabel={i18n.t(($) => {
            return $.workflows.automations.github
              .pullRequestClosedWithoutMergeOnly;
          })}
          defaultValue={config?.merged}
          disabled={disabled}
        />
      ) : null}
      <GithubFilterFields
        disabled={disabled}
        fields={[
          {
            inputName: "baseBranches",
            label: i18n.t(($) => {
              return $.workflows.automations.github.baseBranches;
            }),
            placeholder: i18n.t(($) => {
              return $.workflows.automations.github.branchesPlaceholder;
            }),
            defaultValues: config?.filters.baseBranches,
          },
          {
            inputName: "authors",
            label: i18n.t(($) => {
              return $.workflows.automations.github.pullRequestAuthors;
            }),
            placeholder: i18n.t(($) => {
              return $.workflows.automations.github.authorsPlaceholder;
            }),
            defaultValues: config?.filters.authors,
          },
          {
            inputName: "pullRequestNumbers",
            label: i18n.t(($) => {
              return $.workflows.automations.github.pullRequestNumbers;
            }),
            placeholder: i18n.t(($) => {
              return $.workflows.automations.github
                .pullRequestNumbersPlaceholder;
            }),
            defaultValues: config?.filters.pullRequestNumbers,
          },
          {
            inputName: "labels",
            label: i18n.t(($) => {
              return $.workflows.automations.github.pullRequestLabels;
            }),
            placeholder: i18n.t(($) => {
              return $.workflows.automations.github
                .pullRequestLabelsPlaceholder;
            }),
            defaultValues: config?.filters.labels,
          },
        ]}
      />
    </>
  );
}

function GithubAutomationFields({
  source,
  disabled,
}: {
  readonly source:
    | GithubWorkflowAutomationSummary
    | {
        readonly eventType: GithubWorkflowAutomationSummary["eventType"];
        readonly eventConfig?: undefined;
      };
  readonly disabled: boolean;
}) {
  const { eventType, eventConfig } = source;
  let fields: ReactNode;
  switch (eventType) {
    case "github-pull-request": {
      fields = (
        <GithubPullRequestAutomationFields
          disabled={disabled}
          config={eventConfig}
        />
      );
      break;
    }
    case "github-workflow-job-completed": {
      fields = (
        <GithubWorkflowFields
          disabled={disabled}
          job
          filters={eventConfig?.filters}
        />
      );
      break;
    }
    case "github-workflow-run-completed": {
      fields = (
        <GithubWorkflowFields
          disabled={disabled}
          job={false}
          filters={eventConfig?.filters}
        />
      );
      break;
    }
    case "github-pull-request-review-submitted": {
      fields = (
        <GithubReviewAutomationFields
          disabled={disabled}
          config={eventConfig}
        />
      );
      break;
    }
    case "github-deployment-status-created": {
      fields = (
        <GithubDeploymentAutomationFields
          disabled={disabled}
          config={eventConfig}
        />
      );
      break;
    }
    case "github-issue-comment-created": {
      fields = (
        <GithubCommentAutomationFields
          disabled={disabled}
          config={eventConfig}
        />
      );
      break;
    }
  }
  return (
    <div className="flex flex-col gap-3">
      <p className="text-xs text-muted-foreground">
        {i18n.t(($) => {
          return $.workflows.automations.github.filterHelp;
        })}
      </p>
      {eventType !== "github-pull-request" ? (
        <GithubFilterFields
          disabled={disabled}
          fields={[
            {
              inputName: "repositories",
              label: i18n.t(($) => {
                return $.workflows.automations.github.repositories;
              }),
              placeholder: i18n.t(($) => {
                return $.workflows.automations.github.repositoriesPlaceholder;
              }),
              defaultValues: eventConfig?.filters.repositories,
            },
          ]}
        />
      ) : null}
      {fields}
    </div>
  );
}

function GithubNotInstalledNotice({
  githubData,
}: {
  readonly githubData: GithubIntegrationData | null;
}) {
  const installUrl =
    githubData && !githubData.isInstalled
      ? (githubData.installUrl ?? null)
      : null;

  return (
    <div className="rounded-lg border border-border/60 bg-muted/30 px-3 py-2 text-xs text-muted-foreground">
      {i18n.t(($) => {
        return $.workflows.automations.github.installedRequired;
      })}{" "}
      {installUrl ? (
        <a
          href={installUrl}
          target="_blank"
          rel="noreferrer"
          className={cn(
            buttonVariants({ variant: "link" }),
            "h-auto p-0 text-xs",
          )}
        >
          {i18n.t(($) => {
            return $.workflows.automations.github.installApp;
          })}
        </a>
      ) : (
        <span>
          {i18n.t(($) => {
            return $.workflows.automations.github.installAdminRequired;
          })}
        </span>
      )}
    </div>
  );
}

function GithubLoadErrorNotice() {
  return (
    <div className="rounded-lg border border-border/60 bg-muted/30 px-3 py-2 text-xs text-muted-foreground">
      {i18n.t(($) => {
        return $.workflows.automations.github.loadError;
      })}
    </div>
  );
}

function githubAutomationFormCopy(
  editing: boolean,
  eventType: GithubWorkflowAutomationSummary["eventType"],
) {
  const workflow = eventType === "github-workflow-run-completed";
  const eventTitle = workflow ? undefined : workflowEventTitle(eventType);
  return {
    title: i18n.t(
      ($) => {
        return editing
          ? workflow
            ? $.workflows.automations.github.editWorkflowFilters
            : $.workflows.automations.github.editWebhookFilters
          : workflow
            ? $.workflows.automations.github.addWorkflowTitle
            : $.workflows.automations.github.addWebhookAria;
      },
      { title: eventTitle },
    ),
    description: editing
      ? undefined
      : i18n.t(($) => {
          return workflow
            ? $.workflows.automations.github.addWorkflowDescription
            : $.workflows.automations.github.addWebhookDescription;
        }),
    aria: i18n.t(
      ($) => {
        return editing
          ? workflow
            ? $.workflows.automations.github.updateWorkflowAria
            : $.workflows.automations.github.updateWebhookAria
          : workflow
            ? $.workflows.automations.github.addWorkflowAria
            : $.workflows.automations.github.addWebhookAria;
      },
      { title: eventTitle },
    ),
    action: editing ? (
      <span>
        {i18n.t(($) => {
          return $.workflows.automations.github.saveFilters;
        })}
      </span>
    ) : (
      i18n.t(($) => {
        return workflow
          ? $.workflows.automations.github.addWorkflowAction
          : $.workflows.automations.github.addWebhookAction;
      })
    ),
    icon: editing ? (
      <BrandGithub size={13} />
    ) : workflow ? null : (
      <BrandGithub size={14} />
    ),
  };
}

function GithubAutomationForm(
  props:
    | (CreationProps & {
        readonly eventType: GithubWorkflowAutomationSummary["eventType"];
        readonly github: CreationSource["github"];
      })
    | {
        readonly automation: GithubWorkflowAutomationSummary;
        readonly onCancel: () => void;
      },
) {
  const editing = "automation" in props;
  const update = useUpdateAutomation(editing ? props.automation.id : "");
  const eventType = editing ? props.automation.eventType : props.eventType;
  const busy = editing ? update.saving : props.create.creating;
  const fieldsDisabled = editing ? busy : busy || !props.github.ready;
  return (
    <AutomationDialogForm
      {...githubAutomationFormCopy(editing, eventType)}
      busy={busy}
      disabled={editing ? false : !props.github.data?.isInstalled}
      size={editing ? 13 : undefined}
      scroll={editing}
      onCancel={props.onCancel}
      onSubmit={(element) => {
        const body = buildGithubAutomation(eventType, new FormData(element));
        if (editing) {
          update.submit({ eventConfig: body.eventConfig });
        } else {
          props.create.submit(body);
        }
      }}
    >
      <GithubAutomationFields
        source={editing ? props.automation : { eventType }}
        disabled={fieldsDisabled}
      />
      {!editing && props.github.ready && !props.github.data?.isInstalled ? (
        <GithubNotInstalledNotice githubData={props.github.data} />
      ) : null}
      {!editing && props.github.failed ? <GithubLoadErrorNotice /> : null}
    </AutomationDialogForm>
  );
}

function GoogleCalendarAutomationForm(
  props:
    | (CreationProps & {
        readonly eventType: GoogleCalendarAutomationEventType;
      })
    | {
        readonly automation: GoogleCalendarWorkflowAutomationSummary;
        readonly onCancel: () => void;
      },
) {
  const editing = "automation" in props;
  const update = useUpdateAutomation(editing ? props.automation.id : "");
  const busy = editing ? update.saving : props.create.creating;
  return (
    <AutomationDialogForm
      title={i18n.t(($) => {
        return editing
          ? $.workflows.automations.calendar.changeCalendar
          : $.workflows.automations.calendar.addTitle;
      })}
      description={
        editing
          ? undefined
          : i18n.t(($) => {
              return props.eventType === "google-calendar-event-cancelled"
                ? $.workflows.automations.calendar.addDescriptionCancelled
                : props.eventType === "google-calendar-event-updated"
                  ? $.workflows.automations.calendar.addDescriptionUpdated
                  : $.workflows.automations.calendar.addDescriptionCreated;
            })
      }
      aria={i18n.t(($) => {
        return editing
          ? $.workflows.automations.calendar.changeAria
          : $.workflows.automations.calendar.addAria;
      })}
      action={
        editing ? (
          <span>
            {i18n.t(($) => {
              return $.workflows.automations.calendar.saveCalendar;
            })}
          </span>
        ) : (
          i18n.t(($) => {
            return $.workflows.automations.calendar.addAction;
          })
        )
      }
      icon={editing ? <CalendarClock size={13} /> : undefined}
      size={editing ? 13 : undefined}
      busy={busy}
      onCancel={props.onCancel}
      onSubmit={(element) => {
        const form = new FormData(element);
        if (editing) {
          const calendarId = formTextValue(form, "calendarId");
          if (calendarId) {
            update.submit({
              eventConfig: { ...props.automation.eventConfig, calendarId },
            });
          }
          return;
        }
        const body = buildGoogleCalendarAutomation(props.eventType, form);
        if (body) {
          props.create.submit(body);
        }
      }}
    >
      <AutomationSourceField
        name="calendarId"
        label={i18n.t(($) => {
          return $.workflows.automations.calendar.calendarId;
        })}
        placeholder={i18n.t(($) => {
          return $.workflows.automations.calendar.calendarIdPlaceholder;
        })}
        defaultValue={
          editing ? props.automation.eventConfig.calendarId : "primary"
        }
        required={editing}
        disabled={busy}
      />
      {editing && update.failed ? (
        <div
          role="alert"
          className="flex items-start gap-2 rounded-lg border border-destructive/30 bg-destructive/5 px-3 py-2.5 text-sm text-destructive"
        >
          <AlertTriangle size={16} className="mt-0.5 shrink-0" />
          <p>
            {i18n.t(($) => {
              return $.workflows.automations.calendar.updateError;
            })}
          </p>
        </div>
      ) : null}
    </AutomationDialogForm>
  );
}

function CreateWebhookAutomationDialog({
  workflowId,
  open,
  onOpenChange,
}: {
  readonly workflowId: string;
  readonly open: boolean;
  readonly onOpenChange: (open: boolean) => void;
}) {
  const pageSignal = useGet(pageSignal$);
  const createdAutomation = useGet(createdWorkflowWebhookAutomation$);
  const setCreatedAutomation = useSet(setCreatedWorkflowWebhookAutomation$);
  const reloadWorkflows = useSet(reloadWorkflows$);
  const [createLoadable, createWebhookAutomation] = useLoadableSet(
    createWorkflowWebhookAutomation$,
  );
  const upgradeDialogSource = useGet(workflowWebhookUpgradeDialogSource$);
  const creating =
    createLoadable.state === "loading" ||
    (upgradeDialogSource?.action === "create" &&
      upgradeDialogSource.workflowId === workflowId);

  return (
    <Dialog
      open={open}
      onOpenChange={(nextOpen) => {
        if (!nextOpen) {
          if (createdAutomation) {
            reloadWorkflows();
          }
          setCreatedAutomation(null);
        }
        onOpenChange(nextOpen);
      }}
    >
      <DialogContent maxWidth="2xl">
        <DialogHeader>
          <DialogTitle>
            {i18n.t(($) => {
              return $.workflows.automations.webhook.addTitle;
            })}
          </DialogTitle>
          <DialogDescription>
            {i18n.t(($) => {
              return $.workflows.automations.webhook.addDescription;
            })}
          </DialogDescription>
        </DialogHeader>
        {createdAutomation ? (
          <div className="flex min-w-0 flex-col gap-3">
            <WebhookCredentialsBody credentials={createdAutomation} />
            <DialogFooter>
              <Button
                type="button"
                onClick={() => {
                  reloadWorkflows();
                  setCreatedAutomation(null);
                  onOpenChange(false);
                }}
              >
                {i18n.t(($) => {
                  return $.workflows.automations.common.done;
                })}
              </Button>
            </DialogFooter>
          </div>
        ) : (
          <div className="flex flex-col gap-4">
            <div className="rounded-md border border-border/60 bg-muted/30 px-3 py-2 text-sm text-muted-foreground">
              {i18n.t(($) => {
                return $.workflows.automations.webhook.secretOneTimeHint;
              })}
            </div>
            <WorkflowDialogFooter
              busy={creating}
              label={i18n.t(($) => {
                return $.workflows.automations.webhook.create;
              })}
              onCancel={() => {
                onOpenChange(false);
              }}
              onConfirm={() => {
                detach(
                  createWebhookAutomation({ workflowId }, pageSignal),
                  Reason.DomCallback,
                );
              }}
            />
          </div>
        )}
      </DialogContent>
    </Dialog>
  );
}

function WebhookCredentialsBody({
  credentials,
}: {
  readonly credentials: Pick<
    WebhookWorkflowAutomationSummary,
    "webhookSecret" | "webhookUrl"
  >;
}) {
  const copy = workflowWebhookCopy();
  const curlExample = signedWebhookCurlExample(credentials);
  return (
    <>
      {credentials.webhookUrl ? (
        <WebhookReadonlyField
          label={copy.url}
          value={credentials.webhookUrl}
          onCopy={() => {
            copyText(credentials.webhookUrl ?? "");
          }}
        />
      ) : (
        <div className="flex min-w-0 flex-col gap-1 text-xs text-muted-foreground">
          {copy.url}
        </div>
      )}
      {credentials.webhookSecret ? (
        <WebhookReadonlyField
          label={copy.secret}
          value={credentials.webhookSecret}
          onCopy={() => {
            copyText(credentials.webhookSecret ?? "");
          }}
        />
      ) : null}
      <div className="flex min-w-0 flex-col gap-1 text-xs text-muted-foreground">
        {copy.signedCurl}
        <div className="relative min-w-0">
          <pre className="max-h-56 overflow-y-auto whitespace-pre-wrap break-all rounded-md border border-border/60 bg-muted/40 p-3 pr-20 font-mono text-xs leading-5 text-foreground">
            {curlExample}
          </pre>
          <Button
            type="button"
            variant="outline"
            className="absolute right-2 top-2 h-7 px-2 text-xs"
            onClick={() => {
              copyText(curlExample);
            }}
          >
            <Copy size={13} />
            {copy.copy}
          </Button>
        </div>
      </div>
    </>
  );
}

function WebhookReadonlyField({
  label,
  value,
  onCopy,
}: {
  readonly label: string;
  readonly value: string;
  readonly onCopy: () => void;
}) {
  return (
    <Field.Root className="flex min-w-0 flex-col gap-1 text-xs text-muted-foreground">
      <Field.Label>{label}</Field.Label>
      <div className="flex min-w-0 gap-2">
        <Input readOnly value={value} className="min-w-0" />
        <Button type="button" variant="outline" onClick={onCopy}>
          <Copy size={14} />
          {i18n.t(($) => {
            return $.workflows.automations.webhook.copy;
          })}
        </Button>
      </div>
    </Field.Root>
  );
}

function RevealWebhookSecretDialog({
  automation,
  onOpenChange,
}: {
  readonly automation: WebhookWorkflowAutomationSummary;
  readonly onOpenChange: (open: boolean) => void;
}) {
  const copy = workflowWebhookCopy();
  const pageSignal = useGet(pageSignal$);
  const [revealLoadable, revealSecret] = useLoadableSet(
    revealWorkflowWebhookSecret$,
  );
  const secret =
    revealLoadable.state === "hasData" ? revealLoadable.data : null;
  const revealing = revealLoadable.state === "loading";

  return (
    <Dialog open onOpenChange={onOpenChange}>
      <DialogContent maxWidth="2xl">
        <DialogHeader>
          <DialogTitle>
            {i18n.t(($) => {
              return $.workflows.automations.webhook.revealTitle;
            })}
          </DialogTitle>
          <DialogDescription>
            {i18n.t(
              ($) => {
                return $.workflows.automations.webhook.revealDescription;
              },
              { suffix: automation.secretLastFour },
            )}
          </DialogDescription>
        </DialogHeader>
        {secret ? (
          <div className="flex min-w-0 flex-col gap-3">
            <WebhookCredentialsBody credentials={secret} />
          </div>
        ) : (
          <div className="rounded-md border border-border/60 bg-muted/30 px-3 py-2 text-sm text-muted-foreground">
            {i18n.t(($) => {
              return $.workflows.automations.webhook.secretHiddenHint;
            })}
          </div>
        )}
        <DialogFooter>
          <Button
            type="button"
            variant="outline"
            onClick={() => {
              onOpenChange(false);
            }}
          >
            {secret ? copy.done : copy.cancel}
          </Button>
          {!secret ? (
            <Button
              type="button"
              disabled={revealing}
              onClick={() => {
                detach(
                  (async () => {
                    await revealSecret(
                      { automationId: automation.id },
                      pageSignal,
                    );
                  })(),
                  Reason.DomCallback,
                  "reveal workflow webhook secret",
                );
              }}
            >
              {revealing ? (
                <Loader2 size={14} className="animate-spin" />
              ) : (
                <Eye size={14} />
              )}
              {copy.reveal}
            </Button>
          ) : null}
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

function AutomationRunStat({
  icon,
  label,
  timestamp,
  format,
  next = false,
}: {
  readonly icon: ReactNode;
  readonly label: string;
  readonly timestamp: string | null;
  readonly format: Intl.DateTimeFormat;
  readonly next?: boolean;
}) {
  const date = timestamp ? new Date(timestamp) : null;
  const emphasized = date !== null && !Number.isNaN(date.getTime());
  const value = emphasized
    ? format.format(date)
    : next && !timestamp
      ? i18n.t(($) => {
          return $.workflows.automations.schedule.noUpcomingRun;
        })
      : i18n.t(($) => {
          return $.workflows.automations.schedule.noRunsYet;
        });
  return (
    <div
      className="flex min-w-0 items-center gap-1.5"
      aria-label={`${label}: ${value}`}
    >
      <span className="shrink-0 text-muted-foreground">{icon}</span>
      <span className="shrink-0 text-sm text-muted-foreground">{label}</span>
      <span
        className={cn(
          "min-w-0 truncate text-sm",
          emphasized ? "font-medium text-foreground" : "text-muted-foreground",
        )}
      >
        {value}
      </span>
    </div>
  );
}

function AutomationRowStats({
  automation,
}: {
  readonly automation: WorkflowAutomationSummary;
}) {
  const runFormat = useLastResolved(displayMediumDateTimeFormat$);
  if (!runFormat) {
    // Run times render in the display zone once it resolves.
    return (
      <>
        <div aria-hidden="true" />
        <div aria-hidden="true" />
      </>
    );
  }
  return (
    <>
      <AutomationRunStat
        icon={<History size={14} />}
        label={i18n.t(($) => {
          return $.workflows.automations.schedule.last;
        })}
        timestamp={automation.lastRunAt}
        format={runFormat}
      />
      {automation.kind === "schedule" ? (
        <AutomationRunStat
          icon={<Clock size={14} />}
          label={i18n.t(($) => {
            return $.workflows.automations.schedule.next;
          })}
          timestamp={automation.nextRunAt}
          format={runFormat}
          next
        />
      ) : (
        <div aria-hidden="true" />
      )}
    </>
  );
}

function GoogleCalendarAutomationWarning({
  automation,
  canOperate,
  onChangeCalendar,
}: {
  readonly automation: GoogleCalendarWorkflowAutomationSummary;
  readonly canOperate: boolean;
  readonly onChangeCalendar: () => void;
}) {
  if (!automation.warning) {
    return null;
  }
  const description = i18n.t(($) => {
    return automation.warning === "calendar_not_found"
      ? $.workflows.automations.calendar.calendarNotFoundDescription
      : $.workflows.automations.calendar.reconnectDescription;
  });

  return (
    <div
      role="alert"
      className="flex min-w-0 items-start gap-1.5 text-xs text-amber-700 dark:text-amber-400 sm:col-span-5"
    >
      <AlertTriangle size={14} className="mt-0.5 shrink-0" />
      <div className="flex min-w-0 flex-1 flex-col gap-1">
        <p className="font-medium">
          {automation.enabled ? (
            <>
              {i18n.t(($) => {
                return $.workflows.automations.calendar.enabledIntent;
              })}
              <span aria-hidden="true"> · </span>
            </>
          ) : null}
          {i18n.t(($) => {
            return $.workflows.automations.calendar.actionRequiredPaused;
          })}
        </p>
        <p>{description}</p>
        {automation.warning === "calendar_not_found" && canOperate ? (
          <Button
            type="button"
            variant="link"
            className="h-auto w-fit p-0 text-xs text-amber-700 dark:text-amber-400"
            onClick={onChangeCalendar}
          >
            {i18n.t(($) => {
              return $.workflows.automations.calendar.changeCalendar;
            })}
          </Button>
        ) : null}
        {automation.warning === "reconnect_required" && canOperate ? (
          <GoogleCalendarReconnectAction automation={automation} />
        ) : null}
      </div>
    </div>
  );
}

interface AutomationRowProps {
  readonly automation: WorkflowAutomationSummary;
  readonly canOperate: boolean;
  readonly showDivider: boolean;
}

function initialAutomationEditDraft(
  automation: WorkflowAutomationSummary,
  displayTimezone: string,
): Partial<WorkflowAutomationFormDraft> | undefined {
  if (automation.kind === "schedule" && automation.schedule.type === "cron") {
    return {
      scheduleCronFields: parseWorkflowCronFields(
        automation.schedule,
        displayTimezone,
      ),
    };
  }
  if (automation.kind === "event") {
    if (automation.eventType === "gmail-new-message") {
      return {
        gmailMatchConditions: gmailMatchConditions(automation.eventConfig),
      };
    }
    if (automation.eventType === "github-pull-request") {
      return { githubPullRequestAction: automation.eventConfig.action };
    }
  }
  return undefined;
}

function AutomationRow({
  automation,
  canOperate,
  showDivider,
}: AutomationRowProps) {
  const targetedAutomationId = useGet(targetedWorkflowAutomationId$);
  const scrollRef = useSet(scrollTargetedWorkflowAutomationIntoViewRef$);
  const editingAutomation = useGet(editingWorkflowAutomation$);
  const setEditingAutomation = useSet(setEditingWorkflowAutomation$);
  const displayTimezone = useLastResolved(displayTimeZone$);
  const dateFormat = useLastResolved(displayMediumDateFormat$);
  const timeFormat = useGet(utcTimeFormat$);
  const weekdayFormat = useGet(utcWeekdayShortFormat$);
  if (displayTimezone === undefined || dateFormat === undefined) {
    // Titles and schedule editing follow the display zone once it resolves.
    return null;
  }
  const editing = editingAutomation?.id === automation.id;
  const targeted = targetedAutomationId === automation.id;
  const title = workflowScheduleTitle(automation, {
    displayTimezone,
    date: dateFormat,
    time: timeFormat,
    weekday: weekdayFormat,
  });
  const subtitle = workflowAutomationSubtitle(automation);
  const calendarAutomation = isGoogleCalendarWorkflowAutomation(automation)
    ? automation
    : null;

  return (
    <>
      <div
        ref={targeted ? scrollRef : undefined}
        data-automation-id={automation.id}
        role="group"
        aria-label={title}
        tabIndex={targeted ? -1 : undefined}
        aria-current={targeted ? "true" : undefined}
        className={cn(
          "group grid min-w-0 grid-cols-1 gap-3 px-5 py-4 transition-colors first:rounded-t-2xl last:rounded-b-2xl hover:bg-state-hover sm:grid-cols-[minmax(0,1.2fr)_minmax(9rem,0.9fr)_minmax(13.5rem,1.1fr)_auto_7.75rem] sm:items-center sm:gap-4",
          targeted && "bg-state-selected ring-2 ring-inset ring-ring",
          !automation.enabled && "opacity-75",
        )}
      >
        <div className="flex min-w-0 items-center gap-3">
          <AutomationListIcon automation={automation} size="sm" />
          <div className="min-w-0">
            <div className="truncate text-sm font-medium text-foreground">
              {title}
            </div>
            {subtitle ? (
              <div className="mt-0.5 truncate text-xs text-muted-foreground">
                {subtitle}
              </div>
            ) : null}
          </div>
        </div>
        <AutomationRowStats automation={automation} />
        <div className="flex items-center justify-start sm:justify-center">
          <WorkflowAutomationEnabledSwitch
            automation={automation}
            title={title}
            canManage={canOperate}
          />
        </div>
        {canOperate ? (
          <AutomationControls
            automation={automation}
            displayTimezone={displayTimezone}
          />
        ) : (
          <div aria-hidden="true" />
        )}
        {calendarAutomation ? (
          <GoogleCalendarAutomationWarning
            automation={calendarAutomation}
            canOperate={canOperate}
            onChangeCalendar={() => {
              setEditingAutomation(calendarAutomation);
            }}
          />
        ) : null}
      </div>
      {showDivider ? (
        <div className="mx-5 h-px bg-divider/50" aria-hidden="true" />
      ) : null}
      {canOperate ? (
        <EditWorkflowAutomationDialog
          automation={
            editingAutomation?.id === automation.id
              ? editingAutomation
              : automation
          }
          displayTimezone={displayTimezone}
          open={editing}
          onOpenChange={(open) => {
            if (!open) {
              setEditingAutomation(null);
            }
          }}
        />
      ) : null}
    </>
  );
}

function workflowAutomationSubtitle(
  automation: WorkflowAutomationSummary,
): string | null {
  if (
    isWebhookWorkflowAutomation(automation) &&
    automation.disabledReason === "paid_plan_required"
  ) {
    return i18n.t(($) => {
      return $.workflows.automations.common.disabledPaidPlan;
    });
  }
  const matchSummary = workflowAutomationSummary(automation);
  if (matchSummary) {
    return matchSummary;
  }
  if (isWebhookWorkflowAutomation(automation)) {
    return i18n.t(($) => {
      return $.workflows.automations.webhook.hidden;
    });
  }
  return automationKindLabel(automation);
}

function AutomationIconButton({
  label,
  disabled,
  icon,
  onClick,
}: {
  readonly label: string;
  readonly disabled: boolean;
  readonly icon: ReactNode;
  readonly onClick: () => void;
}) {
  return (
    <Tooltip>
      <TooltipTrigger
        render={
          <Button
            type="button"
            variant="ghost"
            size="icon"
            disabled={disabled}
            aria-label={label}
            className="h-8 w-8 shrink-0 rounded-lg text-muted-foreground hover:bg-state-selected-hover hover:text-foreground"
            onClick={onClick}
          >
            {icon}
          </Button>
        }
      />
      <TooltipContent>
        <p className="text-xs">{label}</p>
      </TooltipContent>
    </Tooltip>
  );
}

function AutomationControls({
  automation,
  displayTimezone,
}: {
  readonly automation: WorkflowAutomationSummary;
  readonly displayTimezone: string;
}) {
  const pageSignal = useGet(pageSignal$);
  const setEditingAutomation = useSet(setEditingWorkflowAutomation$);
  const revealWebhookSecretAutomationId = useGet(
    revealWebhookSecretAutomationId$,
  );
  const setRevealWebhookSecretAutomationId = useSet(
    setRevealWebhookSecretAutomationId$,
  );
  const [runNowLoadable, runNow] = useLoadableSet(
    runWorkflowAutomationAndOpenThread$,
  );
  const busy = runNowLoadable.state === "loading";
  const canEdit = canEditWorkflowAutomation(automation);
  const webhook = isWebhookWorkflowAutomation(automation) ? automation : null;

  return (
    <div className="flex min-w-0 items-center justify-end pr-1.5">
      <TooltipProvider delay={200}>
        <div className="flex items-center justify-end gap-1 opacity-100 pointer-events-auto [@media(hover:hover)]:pointer-events-none [@media(hover:hover)]:opacity-0 [@media(hover:hover)]:group-hover:pointer-events-auto [@media(hover:hover)]:group-hover:opacity-100 [@media(hover:hover)]:group-focus-within:pointer-events-auto [@media(hover:hover)]:group-focus-within:opacity-100">
          <AutomationIconButton
            label={i18n.t(($) => {
              return $.workflows.automations.common.runNow;
            })}
            disabled={busy}
            icon={
              busy ? (
                <Loader2 size={14} className="animate-spin" />
              ) : (
                <Play size={14} />
              )
            }
            onClick={() => {
              detach(
                runNow(automation.id, pageSignal),
                Reason.DomCallback,
                "run workflow automation now",
              );
            }}
          />
          {canEdit ? (
            <AutomationIconButton
              label={i18n.t(($) => {
                return $.workflows.automations.common.editAutomation;
              })}
              disabled={busy}
              icon={<Pencil size={14} />}
              onClick={() => {
                setEditingAutomation(
                  automation,
                  initialAutomationEditDraft(automation, displayTimezone),
                );
              }}
            />
          ) : null}
          <AutomationMoreActionsMenu
            automation={automation}
            disabled={busy}
            onRevealWebhookSecret={
              webhook
                ? () => {
                    setRevealWebhookSecretAutomationId(automation.id);
                  }
                : undefined
            }
          />
        </div>
      </TooltipProvider>
      {webhook && revealWebhookSecretAutomationId === webhook.id ? (
        <RevealWebhookSecretDialog
          automation={webhook}
          onOpenChange={(open) => {
            if (!open) {
              setRevealWebhookSecretAutomationId(null);
            }
          }}
        />
      ) : null}
    </div>
  );
}

function AutomationMoreActionsMenu({
  automation,
  disabled,
  onRevealWebhookSecret,
}: {
  readonly automation: WorkflowAutomationSummary;
  readonly disabled: boolean;
  readonly onRevealWebhookSecret?: () => void;
}) {
  const pageSignal = useGet(pageSignal$);
  const [deleteLoadable, deleteAutomation] = useLoadableSet(
    deleteWorkflowAutomation$,
  );
  const deleting = deleteLoadable.state === "loading";

  return (
    <DropdownMenu>
      <Tooltip>
        <TooltipTrigger
          render={
            <DropdownMenuTrigger
              render={
                <Button
                  type="button"
                  variant="ghost"
                  size="icon"
                  disabled={disabled || deleting}
                  aria-label={i18n.t(($) => {
                    return $.workflows.automations.common.moreActions;
                  })}
                  className="h-8 w-8 shrink-0 rounded-lg text-muted-foreground hover:bg-state-selected-hover hover:text-foreground data-popup-open:bg-state-selected-hover data-popup-open:text-foreground"
                />
              }
            >
              <EllipsisVertical size={14} />
            </DropdownMenuTrigger>
          }
        />
        <TooltipContent>
          <p className="text-xs">
            {i18n.t(($) => {
              return $.workflows.automations.common.moreActions;
            })}
          </p>
        </TooltipContent>
      </Tooltip>
      <DropdownMenuContent align="end" className="w-44">
        {onRevealWebhookSecret ? (
          <DropdownMenuItem
            disabled={deleting}
            className="gap-2"
            onClick={onRevealWebhookSecret}
          >
            <Eye size={14} />
            {i18n.t(($) => {
              return $.workflows.automations.webhook.revealTitle;
            })}
          </DropdownMenuItem>
        ) : null}
        <DropdownMenuItem
          disabled={deleting}
          className="gap-2 text-destructive focus:text-destructive"
          onClick={() => {
            detach(
              deleteAutomation(automation.id, pageSignal),
              Reason.DomCallback,
            );
          }}
        >
          {deleting ? (
            <Loader2 size={14} className="animate-spin" />
          ) : (
            <Trash size={14} />
          )}
          {i18n.t(($) => {
            return $.workflows.automations.common.deleteAutomation;
          })}
        </DropdownMenuItem>
      </DropdownMenuContent>
    </DropdownMenu>
  );
}

function canEditWorkflowAutomation(
  automation: WorkflowAutomationSummary,
): boolean {
  return (
    automation.kind === "schedule" ||
    isGmailWorkflowAutomation(automation) ||
    isGithubWorkflowAutomation(automation) ||
    isGoogleCalendarWorkflowAutomation(automation) ||
    (automation.kind === "event" &&
      automation.eventType === "chat-run-finished")
  );
}

function EditWorkflowAutomationDialog({
  automation,
  displayTimezone,
  open,
  onOpenChange,
}: {
  readonly automation: WorkflowAutomationSummary;
  readonly displayTimezone: string;
  readonly open: boolean;
  readonly onOpenChange: (open: boolean) => void;
}) {
  const wide =
    automation.kind === "event" &&
    (automation.eventType === "gmail-new-message" ||
      isGithubWorkflowAutomation(automation));
  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent maxWidth={wide ? "2xl" : "lg"}>
        {open ? (
          <AutomationEditor
            automation={automation}
            displayTimezone={displayTimezone}
            onCancel={() => {
              onOpenChange(false);
            }}
          />
        ) : null}
      </DialogContent>
    </Dialog>
  );
}

interface EditorProps {
  readonly automation: WorkflowAutomationSummary;
  readonly displayTimezone: string;
  readonly onCancel: () => void;
}

function AutomationEditor({
  automation,
  displayTimezone,
  onCancel,
}: EditorProps) {
  if (automation.kind === "schedule") {
    return (
      <ScheduleAutomationForm
        automation={automation}
        displayTimezone={displayTimezone}
        onCancel={onCancel}
      />
    );
  }
  if (automation.eventType === "chat-run-finished") {
    return (
      <>
        <DialogHeader>
          <DialogTitle>
            {i18n.t(($) => {
              return $.workflows.automations.chat.viewTitle;
            })}
          </DialogTitle>
          <DialogDescription>
            {i18n.t(($) => {
              return $.workflows.automations.chat.viewDescription;
            })}
          </DialogDescription>
        </DialogHeader>
        <ChatRunFinishedAutomationDetails
          automation={automation}
          onClose={onCancel}
        />
      </>
    );
  }
  if (isGoogleCalendarWorkflowAutomation(automation)) {
    return (
      <GoogleCalendarAutomationForm
        automation={automation}
        onCancel={onCancel}
      />
    );
  }
  if (automation.eventType === "gmail-new-message") {
    return (
      <GmailMessageAutomationForm automation={automation} onCancel={onCancel} />
    );
  }
  if (automation.eventType === "gmail-label-applied") {
    return (
      <GmailLabelAutomationForm automation={automation} onCancel={onCancel} />
    );
  }
  return isGithubWorkflowAutomation(automation) ? (
    <GithubAutomationForm automation={automation} onCancel={onCancel} />
  ) : null;
}

function ChatRunFinishedAutomationDetails({
  automation,
  onClose,
}: {
  readonly automation: Extract<
    WorkflowAutomationSummary,
    { readonly kind: "event"; readonly eventType: "chat-run-finished" }
  >;
  readonly onClose: () => void;
}) {
  const config = automation.eventConfig;
  const statuses = config.runStatuses ?? CHAT_RUN_FINISHED_STATUSES;

  return (
    <div className="flex flex-col gap-4">
      <div className="flex flex-col gap-1 text-xs text-muted-foreground">
        {i18n.t(($) => {
          return $.workflows.automations.chat.watchedThreadLabel;
        })}
        <Link
          pathname={ROUTES.chat}
          options={{ pathParams: { threadId: config.chatThreadId } }}
          className="w-fit rounded bg-muted/50 px-2 py-1 font-mono text-xs text-foreground underline-offset-2 hover:underline"
        >
          {config.chatThreadId}
        </Link>
      </div>
      <div className="flex flex-col gap-1 text-xs text-muted-foreground">
        {i18n.t(($) => {
          return $.workflows.automations.chat.statusesLabel;
        })}
        <span className="text-sm text-foreground">
          {statuses.map(chatRunFinishedStatusLabel).join(", ")}
        </span>
      </div>
      <div className="flex flex-col gap-1 text-xs text-muted-foreground">
        {i18n.t(($) => {
          return $.workflows.automations.chat.patternLabel;
        })}
        {config.outputPattern ? (
          <span className="w-fit rounded bg-muted/50 px-2 py-1 font-mono text-xs text-foreground">
            {config.outputPattern}
          </span>
        ) : (
          <span className="text-sm text-foreground">
            {i18n.t(($) => {
              return $.workflows.automations.chat.anyOutput;
            })}
          </span>
        )}
      </div>
      <DialogFooter>
        <Button type="button" variant="outline" onClick={onClose}>
          {i18n.t(($) => {
            return $.workflows.automations.common.done;
          })}
        </Button>
      </DialogFooter>
    </div>
  );
}

function DetailSkeleton() {
  return (
    <DetailPageShell scroll={false}>
      <WorkflowBreadcrumb detail={null} />
      <DetailPageHeader className="pb-3">
        <div className="animate-pulse space-y-3">
          <div className="h-5 w-48 rounded bg-muted" />
          <div className="h-4 w-72 rounded bg-muted" />
          <div className="mt-4 h-9 w-80 rounded bg-muted" />
        </div>
      </DetailPageHeader>
    </DetailPageShell>
  );
}

function WorkflowCopyDialog({
  detail,
  open,
  onOpenChange,
}: {
  readonly detail: WorkflowDetailResponse;
  readonly open: boolean;
  readonly onOpenChange: (open: boolean) => void;
}) {
  const signal = useGet(pageSignal$);
  const workflows = useLastResolved(allVisibleWorkflows$);
  const existing = workflows?.find((workflow) => {
    return workflow.name === detail.name && workflow.visibility === "private";
  });
  const [operation, copy] = useLoadableSet(makePrivateWorkflowCopy$);
  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent>
        <DialogHeader>
          <DialogTitle>
            {i18n.t(($) => {
              return $.workflows.workspace.makePrivateCopy;
            })}
          </DialogTitle>
          <DialogDescription>
            {i18n.t(($) => {
              return existing
                ? $.workflows.workspace.copyExists
                : $.workflows.workspace.copyDescription;
            })}
          </DialogDescription>
        </DialogHeader>
        <DialogFooter>
          {existing ? (
            <Link
              pathname={ROUTES.workflowDetailInstructions}
              options={{ pathParams: { workflowId: existing.id } }}
              className="text-sm underline hover:text-muted-foreground"
            >
              {i18n.t(($) => {
                return $.workflows.workspace.openPrivateCopy;
              })}
            </Link>
          ) : (
            <Button
              disabled={operation.state === "loading"}
              onClick={() => {
                return detach(copy(detail, signal), Reason.DomCallback);
              }}
            >
              {i18n.t(($) => {
                return $.workflows.workspace.makePrivateCopy;
              })}
            </Button>
          )}
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
