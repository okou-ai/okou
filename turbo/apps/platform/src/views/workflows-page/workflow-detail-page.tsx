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
  Workflow,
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
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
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
import { WorkflowRecapView } from "../components/workflow-recap-card.tsx";
import { currentLocale, i18n } from "../../i18n/index.ts";
import { ApiError } from "../../lib/api-error.ts";
import { user$ } from "../../signals/auth.ts";
import { brandName$ } from "../../signals/branding.ts";
import {
  createNotionPageContentUpdatedScope$,
  makePrivateWorkflowCopy$,
  allVisibleWorkflows$,
  createWorkflowAutomation$,
  createGmailMatchConditions$,
  createWorkflowWebhookAutomation$,
  createGithubPullRequestAction$,
  createScheduleCronFields$,
  createdWorkflowWebhookAutomation$,
  currentWorkflowId$,
  defaultWorkflowCronFields,
  deleteWorkflowAutomation$,
  editingScheduleCronFields$,
  editingGithubPullRequestAction$,
  editingGmailMatchConditions$,
  editingGoogleCalendarId$,
  editingWorkflowAutomation$,
  isGoogleCalendarWorkflowAutomation,
  patchWorkflowMetadataForm$,
  openWorkflowChat$,
  reloadWorkflows$,
  revealWebhookSecretAutomationId$,
  revealWorkflowWebhookSecret$,
  resetWorkflowMetadataForm$,
  selectedWorkflowFilePath$,
  setCreateGithubPullRequestAction$,
  setCreateGmailMatchConditions$,
  setCreateNotionPageContentUpdatedScope$,
  setCreateScheduleCronFields$,
  setCreatedWorkflowWebhookAutomation$,
  setEditingGithubPullRequestAction$,
  setEditingGmailMatchConditions$,
  setEditingGoogleCalendarId$,
  setEditingScheduleCronFields$,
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
  regenerateWorkflowRecap$,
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
  currentWorkflowDetail$,
  type WorkflowCronFields,
  type WorkflowCronFrequency,
  type WorkflowDetailTab,
  WORKFLOW_CREATION_FORMS,
  type WorkflowAutomationCreateDialog,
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
import { cronWallTimeInTimezone } from "../../signals/okou-page/cron.ts";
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
  buildGmailLabelAppliedEventConfig,
  buildGmailNewMessageEventConfig,
  chatRunFinishedStatusLabel,
  formTextValue,
  GMAIL_TEXT_FIELDS,
  workflowAutomationMatchSummary,
  workflowEventTitle,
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
const AUTOMATION_TIMEZONE = "UTC";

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

const GMAIL_MATCH_FIELDS: readonly {
  readonly field: GmailMatchField;
  readonly label: string;
}[] = [
  {
    field: "threadId",
    get label() {
      return i18n.t(($) => {
        return $.workflows.automations.gmail.field.threadId;
      });
    },
  },
  ...GMAIL_TEXT_FIELDS,
];

interface GmailMatchOperatorOption {
  readonly operator: GmailMatchOperator;
  readonly label: string;
  readonly formSuffix: string;
}

const GMAIL_TEXT_OPERATORS: readonly (GmailMatchOperatorOption & {
  readonly operator: GmailTextOperator;
})[] = [
  {
    operator: "contains",
    get label() {
      return i18n.t(($) => {
        return $.workflows.automations.gmail.operator.contains;
      });
    },
    formSuffix: "Contains",
  },
  {
    operator: "containsAny",
    get label() {
      return i18n.t(($) => {
        return $.workflows.automations.gmail.operator.containsAny;
      });
    },
    formSuffix: "ContainsAny",
  },
  {
    operator: "doesNotContain",
    get label() {
      return i18n.t(($) => {
        return $.workflows.automations.gmail.operator.doesNotContain;
      });
    },
    formSuffix: "DoesNotContain",
  },
];
const GITHUB_SUBJECT_OPTIONS: readonly {
  readonly value: GithubIssueCommentSubjectFilter;
  readonly label: string;
}[] = [
  {
    value: "both",
    get label() {
      return i18n.t(($) => {
        return $.workflows.automations.github.issuesAndPullRequests;
      });
    },
  },
  {
    value: "issues",
    get label() {
      return i18n.t(($) => {
        return $.workflows.automations.github.issuesOnly;
      });
    },
  },
  {
    value: "pull_requests",
    get label() {
      return i18n.t(($) => {
        return $.workflows.automations.github.pullRequestsOnly;
      });
    },
  },
];

const GITHUB_PULL_REQUEST_ACTION_OPTIONS: readonly {
  readonly value: GithubPullRequestAction;
  readonly label: string;
}[] = [
  {
    value: "opened",
    get label() {
      return i18n.t(($) => {
        return $.workflows.automations.github.pullRequestActionOpened;
      });
    },
  },
  {
    value: "reopened",
    get label() {
      return i18n.t(($) => {
        return $.workflows.automations.github.pullRequestActionReopened;
      });
    },
  },
  {
    value: "closed",
    get label() {
      return i18n.t(($) => {
        return $.workflows.automations.github.pullRequestActionClosed;
      });
    },
  },
  {
    value: "ready_for_review",
    get label() {
      return i18n.t(($) => {
        return $.workflows.automations.github.pullRequestActionReadyForReview;
      });
    },
  },
  {
    value: "converted_to_draft",
    get label() {
      return i18n.t(($) => {
        return $.workflows.automations.github.pullRequestActionConvertedToDraft;
      });
    },
  },
  {
    value: "synchronize",
    get label() {
      return i18n.t(($) => {
        return $.workflows.automations.github.pullRequestActionSynchronize;
      });
    },
  },
  {
    value: "enqueued",
    get label() {
      return i18n.t(($) => {
        return $.workflows.automations.github.pullRequestActionEnqueued;
      });
    },
  },
  {
    value: "dequeued",
    get label() {
      return i18n.t(($) => {
        return $.workflows.automations.github.pullRequestActionDequeued;
      });
    },
  },
  {
    value: "labeled",
    get label() {
      return i18n.t(($) => {
        return $.workflows.automations.github.pullRequestActionLabeled;
      });
    },
  },
  {
    value: "unlabeled",
    get label() {
      return i18n.t(($) => {
        return $.workflows.automations.github.pullRequestActionUnlabeled;
      });
    },
  },
];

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

const WORKFLOW_CRON_FREQUENCY_OPTIONS: readonly {
  readonly value: WorkflowCronFrequency;
  readonly label: string;
}[] = [
  {
    value: "every_day",
    get label() {
      return i18n.t(($) => {
        return $.workflows.automations.schedule.everyDay;
      });
    },
  },
  {
    value: "every_weekday",
    get label() {
      return i18n.t(($) => {
        return $.workflows.automations.schedule.everyWeekday;
      });
    },
  },
  {
    value: "every_week",
    get label() {
      return i18n.t(($) => {
        return $.workflows.automations.schedule.everyWeek;
      });
    },
  },
  {
    value: "every_month",
    get label() {
      return i18n.t(($) => {
        return $.workflows.automations.schedule.everyMonth;
      });
    },
  },
  {
    value: "custom",
    get label() {
      return i18n.t(($) => {
        return $.workflows.automations.schedule.customCron;
      });
    },
  },
];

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
  const showVisualization =
    useLastResolved(featureSwitches$)?.[FeatureSwitchKey.WorkflowRecap] ===
    true;
  const activeTab =
    requestedTab === "visualization" && !showVisualization
      ? "instructions"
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
          showVisualization={showVisualization}
        />
      )}
      <DetailPageMain>
        {detail ? (
          archived ? (
            <WorkflowInstructionsTab detail={detail} />
          ) : detail.official ? (
            <AutomationsSection detail={detail} readOnly />
          ) : (
            <WorkflowTabContent activeTab={activeTab} detail={detail} />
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
      <BreadcrumbLink
        pathname={ROUTES.workflows}
        icon={<Route size={14} className="shrink-0" />}
      >
        {i18n.t(($) => {
          return $.workflows.common.workflows;
        })}
      </BreadcrumbLink>
      <span className="select-none text-muted-foreground/40">/</span>
      <span className="min-w-0 truncate rounded-md px-1.5 py-0.5 font-medium text-foreground">
        {workflowTitle(detail)}
      </span>
    </DetailPageBreadcrumbBar>
  );
}

function BreadcrumbLink({
  pathname,
  options,
  icon,
  children,
}: {
  readonly pathname: (typeof ROUTES)[keyof typeof ROUTES];
  readonly options?: Parameters<typeof Link>[0]["options"];
  readonly icon?: ReactNode;
  readonly children: ReactNode;
}) {
  return (
    <Link
      pathname={pathname}
      options={options}
      className="inline-flex min-w-0 items-center gap-1 rounded-md px-1.5 py-0.5 text-inherit no-underline transition-colors hover:bg-state-hover hover:text-foreground"
    >
      {icon}
      <span className="truncate">{children}</span>
    </Link>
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
  showVisualization,
}: {
  readonly detail: WorkflowDetailResponse | null;
  readonly activeTab: WorkflowDetailTab;
  readonly onTabChange: (tab: WorkflowDetailTab) => void;
  readonly showVisualization: boolean;
}) {
  return (
    <DetailPageHeader>
      {detail ? (
        <>
          <div className="flex items-center justify-between gap-3">
            <div className="flex min-w-0 items-center gap-3">
              <WorkflowHeaderIcon automation={detail.automations[0]} />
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
              showVisualization={showVisualization}
            />
            {activeTab === "automations" ? <AutomationCreateAction /> : null}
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
  showVisualization,
}: {
  readonly activeTab: WorkflowDetailTab;
  readonly onTabChange: (tab: WorkflowDetailTab) => void;
  readonly showVisualization: boolean;
}) {
  const sections: {
    value: WorkflowDetailTab;
    label: string;
    icon: LucideIcon;
  }[] = [
    {
      value: "automations",
      icon: Clock,
      label: i18n.t(($) => {
        return $.workflows.list.automations;
      }),
    },
    {
      value: "visualization",
      icon: Workflow,
      label: i18n.t(($) => {
        return $.workflows.workspace.recapVisualization;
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
  const tabItems = sections.filter((section) => {
    return showVisualization || section.value !== "visualization";
  });
  return (
    <Tabs
      value={activeTab}
      onValueChange={(tab) => {
        onTabChange(tab as WorkflowDetailTab);
      }}
      className="min-w-0 flex-1 @[544px]:flex-auto"
    >
      <div className="@[544px]:hidden">
        <Select
          items={tabItems}
          value={activeTab}
          onValueChange={(tab, details) => {
            if (tab === null) {
              details.cancel();
              return;
            }
            if (tab !== activeTab) {
              onTabChange(tab);
            }
          }}
        >
          <SelectTrigger
            className="h-9 w-full"
            aria-label={i18n.t(($) => {
              return $.workflows.detail.sectionNavigation;
            })}
          >
            <SelectValue />
          </SelectTrigger>
          <SelectContent>
            {tabItems.map((item) => {
              return (
                <SelectItem key={item.value} value={item.value}>
                  {item.label}
                </SelectItem>
              );
            })}
          </SelectContent>
        </Select>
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
}: {
  readonly activeTab: WorkflowDetailTab;
  readonly detail: WorkflowDetailResponse;
}) {
  const content = (() => {
    switch (activeTab) {
      case "automations": {
        return <AutomationsSection detail={detail} />;
      }
      case "visualization": {
        return <WorkflowVisualizationTab key={detail.id} detail={detail} />;
      }
      case "instructions": {
        return <WorkflowInstructionsTab detail={detail} />;
      }
      case "info": {
        return <WorkflowInfoTab detail={detail} />;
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

function WorkflowInfoTab({
  detail,
}: {
  readonly detail: WorkflowDetailResponse;
}) {
  const actionDialog = useGet(workflowActionDialog$);
  const setActionDialog = useSet(setWorkflowActionDialog$);
  return (
    <div className="mx-auto flex max-w-[900px] flex-col gap-4">
      <WorkflowMetadataForm detail={detail} />
      <div className={surfaceVariants({ className: "overflow-hidden" })}>
        <div className="p-4 sm:p-5">
          <WorkflowAccessSetting detail={detail} />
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
              </div>
            </div>
          </div>
        </div>
      ) : null}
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
    <div className="p-4 sm:p-5">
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
    </div>
  );
}

function WorkflowMetadataForm({
  detail,
}: {
  readonly detail: WorkflowDetailResponse;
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
        className={surfaceVariants({ className: "overflow-hidden" })}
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

function WorkflowVisualizationTab({
  detail,
}: {
  readonly detail: WorkflowDetailResponse;
}) {
  const canEdit = useWorkflowCanEdit(detail);
  const draft = useGet(workflowFileDraft$);
  const pageSignal = useGet(pageSignal$);
  const [status, generate] = useLoadableSet(regenerateWorkflowRecap$);
  const dirty =
    draft?.workflowId === detail.id && draft.content !== draft.sourceContent;
  const loading = status.state === "loading";
  return (
    <div className="mx-auto flex max-w-[900px] flex-col gap-3">
      {detail.recap ? (
        <WorkflowRecapView
          card={{
            version: 1,
            name: detail.name,
            displayName: detail.displayName,
            recap: detail.recap,
          }}
          source="detail"
        />
      ) : (
        <p className="text-sm text-muted-foreground">
          {i18n.t(($) => {
            return $.workflows.workspace.recapEmpty;
          })}
        </p>
      )}
      {canEdit && (
        <div className="flex flex-wrap items-center justify-end gap-2">
          {dirty ? (
            <span className="text-sm text-muted-foreground">
              {i18n.t(($) => {
                return $.workflows.workspace.recapUnsaved;
              })}
            </span>
          ) : status.state === "hasError" ? (
            <span role="alert" className="text-sm text-destructive">
              {i18n.t(($) => {
                return $.workflows.workspace.recapFailed;
              })}
            </span>
          ) : (
            status.state === "hasData" &&
            status.data === 409 && (
              <span role="status" className="text-sm text-muted-foreground">
                {i18n.t(($) => {
                  return $.workflows.workspace.recapChanged;
                })}
              </span>
            )
          )}
          <Button
            variant="neutral"
            size="sm"
            type="button"
            disabled={dirty || loading}
            onClick={() => {
              detach(
                generate(
                  { id: detail.id, updatedAt: detail.updatedAt },
                  pageSignal,
                ),
                Reason.DomCallback,
                "generate workflow recap",
              );
            }}
          >
            {loading && <Loader2 size={14} className="animate-spin" />}
            {loading
              ? i18n.t(($) => {
                  return $.workflows.workspace.recapGenerating;
                })
              : detail.recap
                ? i18n.t(($) => {
                    return $.workflows.workspace.recapRegenerate;
                  })
                : i18n.t(($) => {
                    return $.workflows.workspace.recapGenerate;
                  })}
          </Button>
        </div>
      )}
    </div>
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

function selectedWorkflowFile(
  fileContents: readonly WorkflowFileEntry[],
  selectedFilePath: string | null,
): WorkflowFileEntry | null {
  if (!selectedFilePath) {
    return null;
  }

  return (
    fileContents.find((file) => {
      return file.path === selectedFilePath;
    }) ?? null
  );
}

function workflowSelectedSourceContent(
  detail: WorkflowDetailResponse,
  selectedFilePath: string | null,
  selectedFile: WorkflowFileEntry | null,
): string {
  if (!selectedFilePath) {
    return detail.instruction ?? "";
  }

  return selectedFile?.content ?? "";
}

function WorkflowFilePreview({
  detail,
}: {
  readonly detail: WorkflowDetailResponse;
}) {
  const selectedFilePath = useGet(selectedWorkflowFilePath$);
  const fileContents: readonly WorkflowFileEntry[] = detail.fileContents ?? [];
  const selectedFile = selectedWorkflowFile(fileContents, selectedFilePath);
  const sourceContent = workflowSelectedSourceContent(
    detail,
    selectedFilePath,
    selectedFile,
  );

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
          ariaLabel={
            selectedFilePath
              ? i18n.t(($) => {
                  return $.workflows.detail.files.fileContent;
                })
              : i18n.t(($) => {
                  return $.workflows.detail.files.instruction;
                })
          }
          placeholder={
            selectedFilePath
              ? i18n.t(($) => {
                  return $.workflows.detail.files.filePlaceholder;
                })
              : i18n.t(($) => {
                  return $.workflows.detail.files.instructionPlaceholder;
                })
          }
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

function formatClockTime(
  timeFormat: Intl.DateTimeFormat,
  hour: number,
  minute: number,
): string {
  return timeFormat.format(new Date(Date.UTC(2024, 0, 1, hour, minute)));
}

function getWorkflowMinuteOptions(currentMinute: number): readonly number[] {
  if (WORKFLOW_CRON_MINUTE_OPTIONS.includes(currentMinute)) {
    return WORKFLOW_CRON_MINUTE_OPTIONS;
  }
  return [...WORKFLOW_CRON_MINUTE_OPTIONS, currentMinute].sort((a, b) => {
    return a - b;
  });
}

function parseCronNumber(
  value: string | undefined,
  min: number,
  max: number,
): number | null {
  if (!value || !/^\d+$/u.test(value)) {
    return null;
  }
  const parsed = Number(value);
  return Number.isInteger(parsed) && parsed >= min && parsed <= max
    ? parsed
    : null;
}

function normalizeCronDayOfWeek(day: number): number {
  return day === 7 ? 0 : day;
}

function parseCronDayOfWeekList(value: string): readonly number[] | null {
  const days: number[] = [];
  for (const part of value.split(",")) {
    const [startRaw, endRaw] = part.split("-");
    const start = parseCronNumber(startRaw, 0, 7);
    const end = parseCronNumber(endRaw ?? startRaw, 0, 7);
    if (start === null || end === null) {
      return null;
    }
    const normalizedStart = normalizeCronDayOfWeek(start);
    const normalizedEnd = normalizeCronDayOfWeek(end);
    if (normalizedStart <= normalizedEnd) {
      for (let day = normalizedStart; day <= normalizedEnd; day += 1) {
        days.push(day);
      }
    } else {
      for (let day = normalizedStart; day <= 6; day += 1) {
        days.push(day);
      }
      for (let day = 0; day <= normalizedEnd; day += 1) {
        days.push(day);
      }
    }
  }
  const unique = [...new Set(days)];
  return unique.length > 0
    ? unique.sort((a, b) => {
        return a - b;
      })
    : null;
}

function shiftCronDays(
  days: readonly number[],
  dayOffset: number,
): readonly number[] {
  return [
    ...new Set(
      days.map((day) => {
        return (day + dayOffset + 7) % 7;
      }),
    ),
  ].sort((a, b) => {
    return a - b;
  });
}

function formatCronDayOfWeekList(days: readonly number[]): string {
  const sorted = [...new Set(days)].sort((a, b) => {
    return a - b;
  });
  const weekdays = [1, 2, 3, 4, 5];
  if (
    sorted.length === weekdays.length &&
    sorted.every((day, index) => {
      return day === weekdays[index];
    })
  ) {
    return "1-5";
  }
  return sorted.join(",");
}

function sameNumberList(a: readonly number[], b: readonly number[]): boolean {
  return (
    a.length === b.length &&
    a.every((value, index) => {
      return value === b[index];
    })
  );
}

function shiftedDayOfMonth(
  dayOfMonth: string,
  dayOffset: number,
): string | null {
  const day = parseCronNumber(dayOfMonth, 1, 31);
  if (day === null) {
    return null;
  }
  const shifted = day + dayOffset;
  return shifted >= 1 && shifted <= 31 ? String(shifted) : String(day);
}

function parseWorkflowCronFields(
  schedule: Extract<WorkflowSchedule, { type: "cron" }>,
  displayTimezone: string,
): WorkflowCronFields {
  const parts = schedule.cronExpression.trim().split(/\s+/u);
  const minute = parseCronNumber(parts[0], 0, 59);
  const hour = parseCronNumber(parts[1], 0, 23);
  const dayOfMonth = parts[2] ?? "*";
  const dayOfWeek = parts[4] ?? "*";
  if (parts.length !== 5 || minute === null || hour === null) {
    return {
      ...defaultWorkflowCronFields(),
      frequency: "custom",
      customCronExpression: schedule.cronExpression,
    };
  }

  const converted = cronWallTimeInTimezone(
    hour,
    minute,
    schedule.timezone || AUTOMATION_TIMEZONE,
    displayTimezone,
  );
  const base = {
    ...defaultWorkflowCronFields(),
    hour: converted.hour,
    minute: converted.minute,
    customCronExpression: schedule.cronExpression,
  };

  if (dayOfMonth === "*" && dayOfWeek === "*") {
    return { ...base, frequency: "every_day" };
  }

  if (dayOfMonth !== "*" && dayOfWeek === "*") {
    const displayDayOfMonth = shiftedDayOfMonth(
      dayOfMonth,
      converted.dayOffset,
    );
    return displayDayOfMonth
      ? { ...base, frequency: "every_month", dayOfMonth: displayDayOfMonth }
      : { ...base, frequency: "custom" };
  }

  if (dayOfMonth === "*" && dayOfWeek !== "*") {
    const utcDays = parseCronDayOfWeekList(dayOfWeek);
    if (!utcDays) {
      return { ...base, frequency: "custom" };
    }
    const displayDays = shiftCronDays(utcDays, converted.dayOffset);
    if (sameNumberList(displayDays, [1, 2, 3, 4, 5])) {
      return {
        ...base,
        frequency: "every_weekday",
        dayOfWeek: "1,2,3,4,5",
      };
    }
    return {
      ...base,
      frequency: "every_week",
      dayOfWeek: formatCronDayOfWeekList(displayDays),
    };
  }

  return { ...base, frequency: "custom" };
}

function buildUtcCronExpressionFromFields(
  fields: WorkflowCronFields,
  displayTimezone: string,
): string | null {
  if (fields.frequency === "custom") {
    const cronExpression = fields.customCronExpression.trim();
    return cronExpression.length > 0 ? cronExpression : null;
  }

  const converted = cronWallTimeInTimezone(
    fields.hour,
    fields.minute,
    displayTimezone,
    AUTOMATION_TIMEZONE,
  );
  const minute = String(converted.minute);
  const hour = String(converted.hour);

  if (fields.frequency === "every_weekday") {
    const days = shiftCronDays([1, 2, 3, 4, 5], converted.dayOffset);
    return `${minute} ${hour} * * ${formatCronDayOfWeekList(days)}`;
  }
  if (fields.frequency === "every_week") {
    const displayDays = parseCronDayOfWeekList(fields.dayOfWeek);
    if (!displayDays) {
      return null;
    }
    const days = shiftCronDays(displayDays, converted.dayOffset);
    return `${minute} ${hour} * * ${formatCronDayOfWeekList(days)}`;
  }
  if (fields.frequency === "every_month") {
    const dayOfMonth = shiftedDayOfMonth(
      fields.dayOfMonth,
      converted.dayOffset,
    );
    return dayOfMonth ? `${minute} ${hour} ${dayOfMonth} * *` : null;
  }

  return `${minute} ${hour} * * *`;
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
  const schedule = automation.schedule;
  if (schedule.type !== "cron") {
    return humanReadableAutomationRuleLabel(automation, format);
  }
  const fields = parseWorkflowCronFields(schedule, format.displayTimezone);
  if (fields.frequency === "custom") {
    return `${schedule.cronExpression} (${AUTOMATION_TIMEZONE})`;
  }
  const time = formatClockTime(format.time, fields.hour, fields.minute);
  if (fields.frequency === "every_day") {
    return i18n.t(
      ($) => {
        return $.workflows.automations.schedule.everyDayAt;
      },
      { time },
    );
  }
  if (fields.frequency === "every_weekday") {
    return i18n.t(
      ($) => {
        return $.workflows.automations.schedule.everyWeekdayAt;
      },
      { time },
    );
  }
  if (fields.frequency === "every_month") {
    return i18n.t(
      ($) => {
        return $.workflows.automations.schedule.everyMonthAt;
      },
      { day: fields.dayOfMonth, time },
    );
  }
  const dayOptions = workflowDayOfWeekOptions(format.weekday);
  const dayLabels = fields.dayOfWeek
    .split(",")
    .map((day) => {
      return dayOptions.find(([value]) => {
        return value === day;
      })?.[1];
    })
    .filter(Boolean)
    .join(", ");
  return dayLabels
    ? i18n.t(
        ($) => {
          return $.workflows.automations.schedule.everyWeekOn;
        },
        { days: dayLabels, time },
      )
    : i18n.t(
        ($) => {
          return $.workflows.automations.schedule.everyWeekAt;
        },
        { time },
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
  for (const { field } of GMAIL_TEXT_FIELDS) {
    for (const { operator } of GMAIL_TEXT_OPERATORS) {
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
  for (const { operator } of GMAIL_TEXT_OPERATORS) {
    for (const { field } of GMAIL_TEXT_FIELDS) {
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

function gmailMatchFieldOption(
  value: string,
): (typeof GMAIL_MATCH_FIELDS)[number] {
  const option = GMAIL_MATCH_FIELDS.find((candidate) => {
    return candidate.field === value;
  });
  if (!option) {
    throw new Error(`Unknown Gmail match field: ${value}`);
  }
  return option;
}

function gmailMatchOperatorOptions(
  field: GmailMatchField,
): readonly GmailMatchOperatorOption[] {
  return field === "threadId"
    ? [
        {
          operator: "is",
          label: i18n.t(($) => {
            return $.workflows.automations.gmail.operator.is;
          }),
          formSuffix: "",
        },
      ]
    : GMAIL_TEXT_OPERATORS;
}

function gmailMatchOperatorOption(
  field: GmailMatchField,
  value: string,
): GmailMatchOperatorOption {
  const option = gmailMatchOperatorOptions(field).find((candidate) => {
    return candidate.operator === value;
  });
  if (!option) {
    throw new Error(`Unknown Gmail match operator: ${value}`);
  }
  return option;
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
  switch (eventType) {
    case "google-calendar-event-created": {
      return {
        kind: "event",
        eventType,
        eventConfig: { provider, event: "event_created", calendarId },
      };
    }
    case "google-calendar-event-updated": {
      return {
        kind: "event",
        eventType,
        eventConfig: { provider, event: "event_updated", calendarId },
      };
    }
    case "google-calendar-event-cancelled": {
      return {
        kind: "event",
        eventType,
        eventConfig: { provider, event: "event_cancelled", calendarId },
      };
    }
  }
}

function githubSubjectFilterValue(
  value: FormDataEntryValue | null,
  fallback: GithubIssueCommentSubjectFilter,
): GithubIssueCommentSubjectFilter {
  if (value === "both" || value === "issues" || value === "pull_requests") {
    return value;
  }
  return fallback;
}

function githubPullRequestActionValue(
  value: FormDataEntryValue | null,
  fallback: GithubPullRequestAction,
): GithubPullRequestAction {
  const option = GITHUB_PULL_REQUEST_ACTION_OPTIONS.find((candidate) => {
    return candidate.value === value;
  });
  return option?.value ?? fallback;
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

function buildGithubWorkflowRunCompletedEventConfig(
  form: FormData,
): GithubWorkflowRunCompletedEventConfig {
  return {
    provider: "github",
    event: "workflow_run_completed",
    filters: {
      repositories: githubWorkflowRunFilterValues(form, "repositories"),
      workflows: githubWorkflowRunFilterValues(form, "workflows"),
      conclusions: checkedGithubValues(
        form,
        "conclusions",
        GITHUB_WORKFLOW_RUN_CONCLUSION_OPTIONS,
      ),
      branches: githubWorkflowRunFilterValues(form, "branches"),
      events: githubWorkflowRunFilterValues(form, "events"),
      actors: githubWorkflowRunFilterValues(form, "actors"),
    },
  };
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

function buildGithubAutomation(
  eventType: GithubWorkflowAutomationSummary["eventType"],
  form: FormData,
): Extract<
  WorkflowAutomationFormRequest,
  { eventType: GithubWorkflowAutomationSummary["eventType"] }
> {
  if (eventType === "github-workflow-run-completed") {
    return {
      kind: "event",
      eventType,
      eventConfig: buildGithubWorkflowRunCompletedEventConfig(form),
    };
  }
  if (eventType === "github-pull-request") {
    const action = githubPullRequestActionValue(form.get("action"), "closed");
    const merged = form.get("merged");
    const eventConfig: GithubPullRequestEventConfig = {
      provider: "github",
      event: "pull_request",
      repository: formTextValue(form, "repository") ?? "",
      action,
      ...(action === "closed" && (merged === "true" || merged === "false")
        ? { merged: merged === "true" }
        : {}),
      filters: {
        baseBranches: githubWorkflowRunFilterValues(form, "baseBranches"),
        authors: githubWorkflowRunFilterValues(form, "authors"),
        pullRequestNumbers: githubWorkflowRunFilterValues(
          form,
          "pullRequestNumbers",
        ),
        labels: githubWorkflowRunFilterValues(form, "labels"),
      },
    };
    return { kind: "event", eventType, eventConfig };
  }
  if (eventType === "github-workflow-job-completed") {
    const eventConfig: GithubWorkflowJobCompletedEventConfig = {
      provider: "github",
      event: "workflow_job_completed",
      filters: {
        repositories: githubWorkflowRunFilterValues(form, "repositories"),
        workflows: githubWorkflowRunFilterValues(form, "workflows"),
        jobs: githubWorkflowRunFilterValues(form, "jobs"),
        conclusions: checkedGithubValues(
          form,
          "conclusions",
          GITHUB_WORKFLOW_RUN_CONCLUSION_OPTIONS,
        ),
        branches: githubWorkflowRunFilterValues(form, "branches"),
        runnerLabels: githubWorkflowRunFilterValues(form, "runnerLabels"),
        runnerGroups: githubWorkflowRunFilterValues(form, "runnerGroups"),
      },
    };
    return { kind: "event", eventType, eventConfig };
  }
  if (eventType === "github-pull-request-review-submitted") {
    const eventConfig: GithubPullRequestReviewSubmittedEventConfig = {
      provider: "github",
      event: "pull_request_review_submitted",
      filters: {
        repositories: githubWorkflowRunFilterValues(form, "repositories"),
        reviewStates: checkedGithubValues(
          form,
          "reviewStates",
          GITHUB_REVIEW_STATE_OPTIONS,
        ),
        baseBranches: githubWorkflowRunFilterValues(form, "baseBranches"),
        headBranches: githubWorkflowRunFilterValues(form, "headBranches"),
        trustedAuthors: githubWorkflowRunFilterValues(form, "trustedAuthors"),
      },
    };
    return { kind: "event", eventType, eventConfig };
  }
  if (eventType === "github-deployment-status-created") {
    const productionEnvironment = form.get("productionEnvironment");
    const eventConfig: GithubDeploymentStatusCreatedEventConfig = {
      provider: "github",
      event: "deployment_status_created",
      filters: {
        repositories: githubWorkflowRunFilterValues(form, "repositories"),
        environments: githubWorkflowRunFilterValues(form, "environments"),
        states: checkedGithubValues(
          form,
          "deploymentStates",
          GITHUB_DEPLOYMENT_STATE_OPTIONS,
        ),
        refs: githubWorkflowRunFilterValues(form, "refs"),
        productionEnvironment:
          productionEnvironment === "true"
            ? true
            : productionEnvironment === "false"
              ? false
              : undefined,
        creators: githubWorkflowRunFilterValues(form, "creators"),
        apps: githubWorkflowRunFilterValues(form, "apps"),
      },
    };
    return { kind: "event", eventType, eventConfig };
  }
  const eventConfig: GithubIssueCommentCreatedEventConfig = {
    provider: "github",
    event: "issue_comment_created",
    filters: {
      repositories: githubWorkflowRunFilterValues(form, "repositories"),
      subject: githubSubjectFilterValue(form.get("subject"), "both"),
      trustedAuthors: githubWorkflowRunFilterValues(form, "trustedAuthors"),
      commentPrefixes: githubWorkflowRunFilterValues(form, "commentPrefixes"),
    },
  };
  return { kind: "event", eventType, eventConfig };
}

function githubWorkflowRunAutomationSummary(
  config: GithubWorkflowRunCompletedEventConfig,
): string {
  const filters = config.filters;
  return [
    filters.repositories
      ? i18n.t(
          ($) => {
            return $.workflows.automations.github.repositoriesSummary;
          },
          { values: filters.repositories.join(", ") },
        )
      : i18n.t(($) => {
          return $.workflows.automations.github.anyRepository;
        }),
    filters.workflows
      ? i18n.t(
          ($) => {
            return $.workflows.automations.github.workflowsSummary;
          },
          { values: filters.workflows.join(", ") },
        )
      : i18n.t(($) => {
          return $.workflows.automations.github.anyWorkflow;
        }),
    filters.conclusions
      ? i18n.t(
          ($) => {
            return $.workflows.automations.github.conclusionsSummary;
          },
          {
            values: filters.conclusions
              .map(githubAutomationFilterValueLabel)
              .join(", "),
          },
        )
      : i18n.t(($) => {
          return $.workflows.automations.github.anyConclusion;
        }),
  ].join(" · ");
}

function githubWorkflowJobAutomationSummary(
  config: GithubWorkflowJobCompletedEventConfig,
): string {
  const filters = config.filters;
  return [
    filters.repositories?.join(", ") ??
      i18n.t(($) => {
        return $.workflows.automations.github.anyRepository;
      }),
    filters.jobs
      ? i18n.t(
          ($) => {
            return $.workflows.automations.github.jobsSummary;
          },
          { values: filters.jobs.join(", ") },
        )
      : i18n.t(($) => {
          return $.workflows.automations.github.anyJob;
        }),
    filters.conclusions?.map(githubAutomationFilterValueLabel).join(", ") ??
      i18n.t(($) => {
        return $.workflows.automations.github.anyConclusion;
      }),
  ].join(" · ");
}

function githubReviewAutomationSummary(
  config: GithubPullRequestReviewSubmittedEventConfig,
): string {
  const filters = config.filters;
  return [
    filters.repositories?.join(", ") ??
      i18n.t(($) => {
        return $.workflows.automations.github.anyRepository;
      }),
    filters.reviewStates?.map(githubAutomationFilterValueLabel).join(", ") ??
      i18n.t(($) => {
        return $.workflows.automations.github.anyReviewState;
      }),
    filters.trustedAuthors
      ? i18n.t(
          ($) => {
            return $.workflows.automations.github.authorsSummary;
          },
          { values: filters.trustedAuthors.join(", ") },
        )
      : i18n.t(($) => {
          return $.workflows.automations.github.anyAuthor;
        }),
  ].join(" · ");
}

function githubDeploymentAutomationSummary(
  config: GithubDeploymentStatusCreatedEventConfig,
): string {
  const filters = config.filters;
  return [
    filters.repositories?.join(", ") ??
      i18n.t(($) => {
        return $.workflows.automations.github.anyRepository;
      }),
    filters.environments
      ? i18n.t(
          ($) => {
            return $.workflows.automations.github.environmentsSummary;
          },
          { values: filters.environments.join(", ") },
        )
      : i18n.t(($) => {
          return $.workflows.automations.github.anyEnvironment;
        }),
    filters.states
      ? i18n.t(
          ($) => {
            return $.workflows.automations.github.deploymentStatesSummary;
          },
          {
            values: filters.states
              .map(githubAutomationFilterValueLabel)
              .join(", "),
          },
        )
      : i18n.t(($) => {
          return $.workflows.automations.github.anyDeploymentState;
        }),
  ].join(" · ");
}

function githubCommentAutomationSummary(
  config: GithubIssueCommentCreatedEventConfig,
): string {
  const filters = config.filters;
  const subject =
    GITHUB_SUBJECT_OPTIONS.find((option) => {
      return option.value === filters.subject;
    })?.label ??
    i18n.t(($) => {
      return $.workflows.automations.github.issuesAndPullRequests;
    });
  return [
    filters.repositories?.join(", ") ??
      i18n.t(($) => {
        return $.workflows.automations.github.anyRepository;
      }),
    subject,
    filters.trustedAuthors
      ? i18n.t(
          ($) => {
            return $.workflows.automations.github.authorsSummary;
          },
          { values: filters.trustedAuthors.join(", ") },
        )
      : i18n.t(($) => {
          return $.workflows.automations.github.anyAuthor;
        }),
  ].join(" · ");
}

function githubWorkflowAutomationSummary(
  automation: Extract<WorkflowAutomationSummary, { readonly kind: "event" }>,
): string | null {
  switch (automation.eventType) {
    case "github-pull-request": {
      const config = automation.eventConfig;
      const action =
        GITHUB_PULL_REQUEST_ACTION_OPTIONS.find((option) => {
          return option.value === config.action;
        })?.label ?? config.action;
      return [
        config.repository,
        action,
        ...(config.merged === undefined
          ? []
          : [
              config.merged
                ? i18n.t(($) => {
                    return $.workflows.automations.github.pullRequestMergedOnly;
                  })
                : i18n.t(($) => {
                    return $.workflows.automations.github
                      .pullRequestClosedWithoutMergeOnly;
                  }),
            ]),
      ].join(" · ");
    }
    case "github-workflow-run-completed": {
      return githubWorkflowRunAutomationSummary(automation.eventConfig);
    }
    case "github-workflow-job-completed": {
      return githubWorkflowJobAutomationSummary(automation.eventConfig);
    }
    case "github-pull-request-review-submitted": {
      return githubReviewAutomationSummary(automation.eventConfig);
    }
    case "github-deployment-status-created": {
      return githubDeploymentAutomationSummary(automation.eventConfig);
    }
    case "github-issue-comment-created": {
      return githubCommentAutomationSummary(automation.eventConfig);
    }
    default: {
      return null;
    }
  }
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
  readonly icon: typeof Clock;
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
  readonly options: () => readonly AutomationCreateOption[];
};

function buildIntegrationAutomationOptions({
  webhookTierEligible,
}: {
  readonly webhookTierEligible: boolean;
}): AutomationCreateOption[] {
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
      icon: LinkIcon,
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

function buildGithubAutomationOptions(): AutomationCreateOption[] {
  return [
    {
      kind: "github-workflow-run-completed",
      description: i18n.t(($) => {
        return $.workflows.automations.github.workflowRunDescription;
      }),
      icon: BrandGithub,
    },
    {
      kind: "github-pull-request",
      description: i18n.t(($) => {
        return $.workflows.automations.github.pullRequestDescription;
      }),
      icon: BrandGithub,
    },
    {
      kind: "github-workflow-job-completed",
      description: i18n.t(($) => {
        return $.workflows.automations.github.workflowJobDescription;
      }),
      icon: BrandGithub,
    },
    {
      kind: "github-pull-request-review-submitted",
      description: i18n.t(($) => {
        return $.workflows.automations.github.reviewDescription;
      }),
      icon: BrandGithub,
    },
    {
      kind: "github-deployment-status-created",
      description: i18n.t(($) => {
        return $.workflows.automations.github.deploymentStatusDescription;
      }),
      icon: BrandGithub,
    },
    {
      kind: "github-issue-comment-created",
      description: i18n.t(($) => {
        return $.workflows.automations.github.issueCommentDescription;
      }),
      icon: BrandGithub,
    },
  ];
}

function buildNotionAutomationOptions(): AutomationCreateOption[] {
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

function buildGoogleFormsAutomationOptions(): AutomationCreateOption[] {
  return [
    {
      kind: "google-forms-response-submitted",
      description: i18n.t(($) => {
        return $.workflows.automations.forms.responseSubmittedDescription;
      }),
      icon: FileText,
    },
  ];
}

// Each category owns a single hue that colours only the card icon chip on the
// right; the category rail stays neutral and mirrors the app sidebar.
const AUTOMATION_CATEGORY_CHIP: Readonly<
  Record<AutomationCategoryKey, string>
> = Object.freeze({
  schedule: "bg-blue-500/10 text-blue-600 dark:text-blue-400",
  email: "bg-violet-500/10 text-violet-600 dark:text-violet-400",
  calendar: "bg-emerald-500/10 text-emerald-600 dark:text-emerald-400",
  forms: "bg-purple-500/10 text-purple-600 dark:text-purple-400",
  notion: "bg-gray-500/10 text-gray-700 dark:text-gray-300",
  github: "bg-slate-500/10 text-slate-700 dark:text-slate-300",
  integrations: "bg-amber-500/10 text-amber-600 dark:text-amber-500",
});

function buildCalendarAutomationOptions(): AutomationCreateOption[] {
  return [
    {
      kind: "google-calendar-event-created",
      description: i18n.t(($) => {
        return $.workflows.automations.calendar.createdDescription;
      }),
      icon: CalendarClock,
    },
    {
      kind: "google-calendar-event-updated",
      description: i18n.t(($) => {
        return $.workflows.automations.calendar.updatedDescription;
      }),
      icon: CalendarClock,
    },
    {
      kind: "google-calendar-event-cancelled",
      description: i18n.t(($) => {
        return $.workflows.automations.calendar.cancelledDescription;
      }),
      icon: CalendarClock,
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

function buildScheduleAutomationOptions(): AutomationCreateOption[] {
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
      icon: Clock,
    },
    {
      kind: "once",
      title: i18n.t(($) => {
        return $.workflows.automations.schedule.frequencyOnceTitle;
      }),
      description: i18n.t(($) => {
        return $.workflows.automations.schedule.frequencyOnceDescription;
      }),
      icon: Clock,
    },
  ];
}

function buildEmailAutomationOptions(): AutomationCreateOption[] {
  return [
    {
      kind: "gmail-new-message",
      description: i18n.t(($) => {
        return $.workflows.automations.gmail.newMessageDescription;
      }),
      icon: Mail,
    },
    {
      kind: "gmail-label-applied",
      description: i18n.t(($) => {
        return $.workflows.automations.gmail.addLabelDescription;
      }),
      icon: Mail,
    },
  ];
}

function buildAutomationCreateCategories({
  webhookTierEligible,
}: {
  readonly webhookTierEligible: boolean;
}): readonly AutomationCreateCategory[] {
  return [
    {
      key: "schedule",
      label: i18n.t(($) => {
        return $.workflows.automations.picker.schedule;
      }),
      icon: Clock,
      options: buildScheduleAutomationOptions,
    },
    {
      key: "email",
      label: i18n.t(($) => {
        return $.workflows.automations.picker.email;
      }),
      icon: Mail,
      options: buildEmailAutomationOptions,
    },
    {
      key: "calendar",
      label: i18n.t(($) => {
        return $.workflows.automations.picker.calendar;
      }),
      icon: CalendarClock,
      options: buildCalendarAutomationOptions,
    },
    {
      key: "forms",
      label: i18n.t(($) => {
        return $.workflows.automations.picker.forms;
      }),
      icon: FileText,
      options: buildGoogleFormsAutomationOptions,
    },
    {
      key: "notion",
      label: i18n.t(($) => {
        return $.workflows.automations.picker.notion;
      }),
      icon: BrandNotion,
      options: buildNotionAutomationOptions,
    },
    {
      key: "github",
      label: i18n.t(($) => {
        return $.workflows.automations.picker.github;
      }),
      icon: BrandGithub,
      options: buildGithubAutomationOptions,
    },
    {
      key: "integrations",
      label: i18n.t(($) => {
        return $.workflows.automations.picker.integrations;
      }),
      icon: LinkIcon,
      options: () => {
        return buildIntegrationAutomationOptions({ webhookTierEligible });
      },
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
  accentChip,
  onSelect,
}: {
  readonly option: AutomationCreateOption;
  readonly accentChip: string;
  readonly onSelect: () => void;
}) {
  const Icon = option.icon;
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
  const categories = buildAutomationCreateCategories({
    webhookTierEligible,
  });
  const activeCategory =
    categories.find((category) => {
      return category.key === activeKey;
    }) ?? categories[0];
  const activeChip = activeCategory
    ? AUTOMATION_CATEGORY_CHIP[activeCategory.key]
    : "";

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
        {activeCategory?.options().map((option) => {
          return (
            <AutomationCreateOptionCard
              key={option.kind}
              option={option}
              accentChip={activeChip}
              onSelect={() => {
                onSelect(option.kind);
              }}
            />
          );
        })}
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

interface CreationProps {
  readonly create: ReturnType<typeof useCreateAutomation>;
  readonly onCancel: () => void;
}

function CreateAutomationForm({
  create,
  onCancel,
  title,
  description,
  aria,
  action,
  icon,
  disabled,
  read,
  children,
  spinnerClassName,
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
    <>
      <DialogHeader>
        <DialogTitle>{title}</DialogTitle>
        <DialogDescription>{description}</DialogDescription>
      </DialogHeader>
      <form
        aria-label={aria}
        className="flex flex-col gap-4"
        onSubmit={(event) => {
          event.preventDefault();
          const body = read(event.currentTarget);
          if (body) {
            create.submit(body);
          }
        }}
      >
        {children}
        <WorkflowDialogFooter
          busy={create.creating}
          disabled={create.creating || disabled}
          icon={icon}
          spinnerClassName={spinnerClassName}
          label={action}
          onCancel={onCancel}
        />
      </form>
    </>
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
}: {
  readonly detail: WorkflowDetailResponse;
  readonly readOnly?: boolean;
}) {
  const userLoadable = useLoadable(user$);
  const currentUserId =
    userLoadable.state === "hasData" ? (userLoadable.data?.id ?? "") : "";
  const automations = detail.automations;

  return (
    <section className="mx-auto flex max-w-[900px] flex-col gap-3">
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
              className:
                "flex min-h-[20rem] flex-col items-center justify-center px-6 text-center",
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
      <CreateGmailLabelAppliedAutomationDialog
        {...dialogProps("gmail-label-applied")}
      />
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
  return (
    <>
      <label className="flex flex-col gap-1 text-xs text-muted-foreground">
        {i18n.t(($) => {
          return $.workflows.automations.notion.scope;
        })}
        <Select
          items={scopeItems}
          value={scope}
          disabled={creating}
          onValueChange={(value, details) => {
            if (value === null) {
              details.cancel();
              return;
            }
            setScope(value);
          }}
        >
          <SelectTrigger
            aria-label={i18n.t(($) => {
              return $.workflows.automations.notion.scope;
            })}
          >
            <SelectValue />
          </SelectTrigger>
          <SelectContent>
            {scopeItems.map((item) => {
              return (
                <SelectItem key={item.value} value={item.value}>
                  {item.label}
                </SelectItem>
              );
            })}
          </SelectContent>
        </Select>
      </label>
      {scope === "page" ? (
        <label className="flex flex-col gap-1 text-xs text-muted-foreground">
          {i18n.t(($) => {
            return $.workflows.automations.notion.pageUrl;
          })}
          <Input
            name="pageUrl"
            aria-label={i18n.t(($) => {
              return $.workflows.automations.notion.pageUrl;
            })}
            required
            disabled={creating}
            placeholder={i18n.t(($) => {
              return $.workflows.automations.notion.pageUrlPlaceholder;
            })}
          />
        </label>
      ) : (
        <label className="flex flex-col gap-1 text-xs text-muted-foreground">
          {i18n.t(($) => {
            return $.workflows.automations.notion.databaseUrl;
          })}
          <Input
            name="databaseUrl"
            aria-label={i18n.t(($) => {
              return $.workflows.automations.notion.databaseUrl;
            })}
            required
            disabled={creating}
            placeholder={i18n.t(($) => {
              return $.workflows.automations.notion.databaseUrlPlaceholder;
            })}
          />
        </label>
      )}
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
  switch (kind) {
    case "google-meet-transcript-generated": {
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
    case "chat-run-finished": {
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
            const form = new FormData(element);
            const eventConfig = buildChatRunFinishedEventConfig(form);
            return eventConfig
              ? { kind: "event", eventType: kind, eventConfig }
              : null;
          }}
        >
          <ChatRunFinishedAutomationFields creating={creating} />
        </CreateAutomationForm>
      );
    }
    case "notion-page-content-updated": {
      return <CreateNotionContentForm {...props} />;
    }
    case "gmail-new-message": {
      return <CreateGmailMessageForm {...props} />;
    }
    case "once":
    case "scheduled":
    case "interval": {
      return <CreateScheduleForm {...props} kind={kind} timezone={timezone} />;
    }
    case "google-calendar-event-created":
    case "google-calendar-event-updated":
    case "google-calendar-event-cancelled": {
      const copy = googleCalendarDialogCopy(kind);
      return (
        <CreateAutomationForm
          {...props}
          title={copy.title}
          description={copy.description}
          aria={copy.aria}
          action={copy.action}
          read={(element) => {
            const form = new FormData(element);
            return buildGoogleCalendarAutomation(kind, form);
          }}
        >
          <AutomationSourceField
            name="calendarId"
            label={copy.calendarId}
            placeholder={i18n.t(($) => {
              return $.workflows.automations.calendar.calendarIdPlaceholder;
            })}
            disabled={creating}
            defaultValue="primary"
          />
        </CreateAutomationForm>
      );
    }
    case "google-forms-response-submitted":
    case "notion-child-page-created":
    case "notion-database-item-created": {
      return <CreateSourceForm {...props} kind={kind} />;
    }
    default: {
      return <CreateGithubForm {...props} eventType={kind} github={github} />;
    }
  }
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
  const scope = useGet(createNotionPageContentUpdatedScope$);
  const setScope = useSet(setCreateNotionPageContentUpdatedScope$);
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
        setScope={setScope}
        creating={props.create.creating}
      />
    </CreateAutomationForm>
  );
}

function CreateScheduleForm({
  kind,
  timezone: displayTimezone,
  ...props
}: CreationProps & {
  readonly kind: "interval" | "once" | "scheduled";
  readonly timezone: string;
}) {
  const cronFields = useGet(createScheduleCronFields$);
  const setCronFields = useSet(setCreateScheduleCronFields$);
  const { scheduleType, ...copy } = scheduleCreationOptions(kind);
  return (
    <CreateAutomationForm
      {...props}
      {...copy}
      read={(element) => {
        const form = new FormData(element);
        const schedule = buildAutomationSchedule(
          scheduleType,
          form,
          cronFields,
          displayTimezone,
        );
        return schedule ? { schedule } : null;
      }}
    >
      <ScheduleAutomationFields
        scheduleType={scheduleType}
        cronFields={cronFields}
        setCronFields={setCronFields}
        displayTimezone={displayTimezone}
        disabled={props.create.creating}
      />
    </CreateAutomationForm>
  );
}

function scheduleCreationOptions(kind: "interval" | "once" | "scheduled") {
  switch (kind) {
    case "interval": {
      return {
        scheduleType: "loop" as const,
        title: i18n.t(($) => {
          return $.workflows.automations.schedule.addIntervalTitle;
        }),
        aria: i18n.t(($) => {
          return $.workflows.automations.schedule.addIntervalAria;
        }),
        action: i18n.t(($) => {
          return $.workflows.automations.schedule.addIntervalAction;
        }),
        description: i18n.t(($) => {
          return $.workflows.automations.schedule.addIntervalDescription;
        }),
      };
    }
    case "scheduled": {
      return {
        scheduleType: "cron" as const,
        title: i18n.t(($) => {
          return $.workflows.automations.schedule.addScheduleTitle;
        }),
        aria: i18n.t(($) => {
          return $.workflows.automations.schedule.addScheduleAria;
        }),
        action: i18n.t(($) => {
          return $.workflows.automations.schedule.addScheduleAction;
        }),
        description: i18n.t(($) => {
          return $.workflows.automations.schedule.addScheduleDescription;
        }),
      };
    }
    case "once": {
      return {
        scheduleType: "once" as const,
        title: i18n.t(($) => {
          return $.workflows.automations.schedule.addOnceTitle;
        }),
        aria: i18n.t(($) => {
          return $.workflows.automations.schedule.addOnceAria;
        }),
        action: i18n.t(($) => {
          return $.workflows.automations.schedule.addOnceAction;
        }),
        description: i18n.t(($) => {
          return $.workflows.automations.schedule.addOnceDescription;
        }),
      };
    }
  }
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
  return (
    <div className="flex flex-col gap-3">
      <WorkflowCronFrequencyField
        frequency={fields.frequency}
        disabled={disabled}
        onChange={(frequency) => {
          updateFields({ frequency });
        }}
      />

      {fields.frequency === "custom" ? (
        <WorkflowCustomCronField
          value={fields.customCronExpression}
          disabled={disabled}
          onChange={(customCronExpression) => {
            updateFields({ customCronExpression });
          }}
        />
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
            <WorkflowDayOfMonthField
              dayOfMonth={fields.dayOfMonth}
              disabled={disabled}
              onChange={(dayOfMonth) => {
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

function WorkflowCronFrequencyField({
  frequency,
  disabled,
  onChange,
}: {
  readonly frequency: WorkflowCronFrequency;
  readonly disabled: boolean;
  readonly onChange: (frequency: WorkflowCronFrequency) => void;
}) {
  return (
    <label className="flex flex-col gap-1 text-xs text-muted-foreground">
      {i18n.t(($) => {
        return $.workflows.automations.schedule.repeats;
      })}
      <Select
        items={WORKFLOW_CRON_FREQUENCY_OPTIONS}
        value={frequency}
        disabled={disabled}
        onValueChange={(value, details) => {
          if (value === null) {
            details.cancel();
            return;
          }
          onChange(value);
        }}
      >
        <SelectTrigger className="h-9 w-full">
          <SelectValue />
        </SelectTrigger>
        <SelectContent>
          {WORKFLOW_CRON_FREQUENCY_OPTIONS.map((option) => {
            return (
              <SelectItem key={option.value} value={option.value}>
                {option.label}
              </SelectItem>
            );
          })}
        </SelectContent>
      </Select>
    </label>
  );
}

function WorkflowCustomCronField({
  value,
  disabled,
  onChange,
}: {
  readonly value: string;
  readonly disabled: boolean;
  readonly onChange: (value: string) => void;
}) {
  return (
    <label className="flex flex-col gap-1 text-xs text-muted-foreground">
      {i18n.t(($) => {
        return $.workflows.automations.schedule.cronExpression;
      })}
      <Input
        aria-label={i18n.t(($) => {
          return $.workflows.automations.schedule.cronExpression;
        })}
        value={value}
        disabled={disabled}
        placeholder="0 9 * * *"
        onChange={(event) => {
          onChange(event.currentTarget.value);
        }}
      />
    </label>
  );
}

function WorkflowDayOfMonthField({
  dayOfMonth,
  disabled,
  onChange,
}: {
  readonly dayOfMonth: string;
  readonly disabled: boolean;
  readonly onChange: (dayOfMonth: string) => void;
}) {
  const dayItems = Array.from({ length: 31 }, (_, index) => {
    const day = String(index + 1);
    return { value: day, label: day };
  });
  return (
    <label className="flex flex-col gap-1 text-xs text-muted-foreground">
      {i18n.t(($) => {
        return $.workflows.automations.schedule.dayOfMonth;
      })}
      <Select
        items={dayItems}
        value={dayOfMonth}
        disabled={disabled}
        onValueChange={(value, details) => {
          if (value === null) {
            details.cancel();
            return;
          }
          onChange(value);
        }}
      >
        <SelectTrigger
          className="h-9 w-full"
          aria-label={i18n.t(($) => {
            return $.workflows.automations.schedule.dayOfMonth;
          })}
        >
          <SelectValue />
        </SelectTrigger>
        <SelectContent>
          {dayItems.map((item) => {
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
        <WorkflowNumberSelect
          value={hour}
          options={WORKFLOW_CRON_HOUR_OPTIONS}
          disabled={disabled}
          ariaLabel={i18n.t(($) => {
            return $.workflows.automations.schedule.hour;
          })}
          onChange={onHourChange}
        />
        <span className="text-muted-foreground">:</span>
        <WorkflowNumberSelect
          value={minute}
          options={getWorkflowMinuteOptions(minute)}
          disabled={disabled}
          ariaLabel={i18n.t(($) => {
            return $.workflows.automations.schedule.minute;
          })}
          onChange={onMinuteChange}
        />
      </div>
    </div>
  );
}

function WorkflowNumberSelect({
  value,
  options,
  disabled,
  ariaLabel,
  onChange,
}: {
  readonly value: number;
  readonly options: readonly number[];
  readonly disabled: boolean;
  readonly ariaLabel: string;
  readonly onChange: (value: number) => void;
}) {
  const numberItems = options.map((option) => {
    return {
      value: String(option),
      label: String(option).padStart(2, "0"),
    };
  });
  return (
    <Select
      items={numberItems}
      value={String(value)}
      disabled={disabled}
      onValueChange={(nextValue, details) => {
        if (nextValue === null) {
          details.cancel();
          return;
        }
        onChange(Number(nextValue));
      }}
    >
      <SelectTrigger className="h-9 w-20" aria-label={ariaLabel}>
        <SelectValue />
      </SelectTrigger>
      <SelectContent>
        {numberItems.map((item) => {
          return (
            <SelectItem key={item.value} value={item.value}>
              {item.label}
            </SelectItem>
          );
        })}
      </SelectContent>
    </Select>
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
  const fieldItems = GMAIL_MATCH_FIELDS.map((option) => {
    const operator = gmailMatchOperatorForField(
      option.field,
      condition.operator,
    );
    return {
      value: option.field,
      label: option.label,
      disabled: gmailMatchConditionUsed(
        conditions,
        index,
        option.field,
        operator,
      ),
    };
  });
  const operatorItems = gmailMatchOperatorOptions(condition.field).map(
    (option) => {
      return {
        value: option.operator,
        label: option.label,
        disabled: gmailMatchConditionUsed(
          conditions,
          index,
          condition.field,
          option.operator,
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
  const fieldLabel = gmailMatchFieldOption(condition.field).label;
  const { fieldItems, operatorItems } = gmailMatchConditionSelectItems(
    condition,
    conditions,
    index,
  );
  const operatorOption = gmailMatchOperatorOption(
    condition.field,
    condition.operator,
  );
  const operatorLabel = operatorOption.label;
  const copy = gmailMatchConditionCopy(index);
  const valueAriaLabel = `${fieldLabel} ${operatorLabel.toLocaleLowerCase(
    currentLocale(),
  )}`;
  const updateCondition = (update: Partial<GmailMatchCondition>) => {
    onChange(updateGmailMatchCondition(conditions, index, update));
  };

  return (
    <div className="group grid grid-cols-[minmax(0,1fr)_minmax(0,1.5fr)_2.25rem] items-center gap-2 sm:grid-cols-[minmax(0,0.85fr)_minmax(0,1.35fr)_minmax(0,2fr)_2.25rem]">
      <Select
        items={fieldItems}
        value={condition.field}
        disabled={disabled}
        onValueChange={(value, details) => {
          if (value === null) {
            details.cancel();
            return;
          }
          const field = gmailMatchFieldOption(value).field;
          updateCondition({
            field,
            operator: gmailMatchOperatorForField(field, condition.operator),
          });
        }}
      >
        <SelectTrigger aria-label={copy.fieldAria}>
          <SelectValue />
        </SelectTrigger>
        <SelectContent>
          {fieldItems.map((option) => {
            return (
              <SelectItem
                key={option.value}
                value={option.value}
                disabled={option.disabled}
              >
                {option.label}
              </SelectItem>
            );
          })}
        </SelectContent>
      </Select>
      <Select
        items={operatorItems}
        value={condition.operator}
        disabled={disabled}
        onValueChange={(value, details) => {
          if (value === null) {
            details.cancel();
            return;
          }
          updateCondition({
            operator: gmailMatchOperatorOption(condition.field, value).operator,
          });
        }}
      >
        <SelectTrigger aria-label={copy.operatorAria}>
          <SelectValue />
        </SelectTrigger>
        <SelectContent>
          {operatorItems.map((option) => {
            return (
              <SelectItem
                key={option.value}
                value={option.value}
                disabled={option.disabled}
              >
                {option.label}
              </SelectItem>
            );
          })}
        </SelectContent>
      </Select>
      <Input
        name={`${condition.field}${operatorOption.formSuffix}`}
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

function CreateGmailMessageForm(props: CreationProps) {
  const conditions = useGet(createGmailMatchConditions$);
  const onChange = useSet(setCreateGmailMatchConditions$);
  return (
    <CreateAutomationForm
      {...props}
      title={i18n.t(($) => {
        return $.workflows.automations.gmail.addMessageTitle;
      })}
      description={i18n.t(($) => {
        return $.workflows.automations.gmail.addMessageDescription;
      })}
      aria={i18n.t(($) => {
        return $.workflows.automations.gmail.addMessageAria;
      })}
      action={i18n.t(($) => {
        return $.workflows.automations.gmail.addMessageAction;
      })}
      read={(element) => {
        const form = new FormData(element);
        return {
          kind: "event",
          eventType: "gmail-new-message",
          eventConfig: buildGmailNewMessageEventConfig(form),
        };
      }}
    >
      <GmailMatchConditionsEditor
        conditions={conditions}
        disabled={props.create.creating}
        onChange={onChange}
      />
    </CreateAutomationForm>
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

function CreateGmailLabelAppliedAutomationDialog({
  workflowId,
  open,
  onOpenChange,
}: {
  readonly workflowId: string;
  readonly open: boolean;
  readonly onOpenChange: (open: boolean) => void;
}) {
  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent>
        <CreateGmailLabelAppliedAutomationForm
          workflowId={workflowId}
          onCancel={() => {
            onOpenChange(false);
          }}
        />
      </DialogContent>
    </Dialog>
  );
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

function CreateGmailLabelAppliedAutomationForm({
  workflowId,
  onCancel,
}: {
  readonly workflowId: string;
  readonly onCancel: () => void;
}) {
  const create = useCreateAutomation(workflowId);
  return (
    <CreateAutomationForm
      create={create}
      onCancel={onCancel}
      title={i18n.t(($) => {
        return $.workflows.automations.gmail.addLabelTitle;
      })}
      description={i18n.t(($) => {
        return $.workflows.automations.gmail.addLabelDescription;
      })}
      aria={i18n.t(($) => {
        return $.workflows.automations.gmail.addLabelAria;
      })}
      action={i18n.t(($) => {
        return $.workflows.automations.gmail.addLabelAction;
      })}
      read={(element) => {
        const form = new FormData(element);
        const eventConfig = buildGmailLabelAppliedEventConfig(form);
        return eventConfig
          ? { kind: "event", eventType: "gmail-label-applied", eventConfig }
          : null;
      }}
    >
      <GmailLabelNameField error={create.error} disabled={create.creating} />
    </CreateAutomationForm>
  );
}

function GithubFilterInput({
  name,
  label,
  placeholder,
  defaultValues,
  disabled,
}: {
  readonly name: string;
  readonly label: string;
  readonly placeholder: string;
  readonly defaultValues?: readonly string[];
  readonly disabled: boolean;
}) {
  return (
    <label className="flex flex-col gap-1 text-xs text-muted-foreground">
      {label}
      <Input
        name={name}
        aria-label={label}
        disabled={disabled}
        defaultValue={defaultValues?.join(", ") ?? ""}
        placeholder={placeholder}
      />
    </label>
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
  return (
    <>
      <GithubFilterInput
        name="workflows"
        label={i18n.t(($) => {
          return $.workflows.automations.github.workflows;
        })}
        placeholder={i18n.t(($) => {
          return job
            ? $.workflows.automations.github.workflowsShortPlaceholder
            : $.workflows.automations.github.workflowsPlaceholder;
        })}
        defaultValues={filters?.workflows}
        disabled={disabled}
      />
      {job ? (
        <GithubFilterInput
          name="jobs"
          label={i18n.t(($) => {
            return $.workflows.automations.github.jobs;
          })}
          placeholder={i18n.t(($) => {
            return $.workflows.automations.github.jobsPlaceholder;
          })}
          defaultValues={filters?.jobs}
          disabled={disabled}
        />
      ) : null}
      <GithubFilterInput
        name="branches"
        label={i18n.t(($) => {
          return $.workflows.automations.github.branches;
        })}
        placeholder={i18n.t(($) => {
          return $.workflows.automations.github.branchesPlaceholder;
        })}
        defaultValues={filters?.branches}
        disabled={disabled}
      />
      {job ? (
        <>
          <GithubFilterInput
            name="runnerLabels"
            label={i18n.t(($) => {
              return $.workflows.automations.github.runnerLabels;
            })}
            placeholder={i18n.t(($) => {
              return $.workflows.automations.github.runnerLabelsPlaceholder;
            })}
            defaultValues={filters?.runnerLabels}
            disabled={disabled}
          />
          <GithubFilterInput
            name="runnerGroups"
            label={i18n.t(($) => {
              return $.workflows.automations.github.runnerGroups;
            })}
            placeholder={i18n.t(($) => {
              return $.workflows.automations.github.runnerGroupsPlaceholder;
            })}
            defaultValues={filters?.runnerGroups}
            disabled={disabled}
          />
        </>
      ) : (
        <>
          <GithubFilterInput
            name="events"
            label={i18n.t(($) => {
              return $.workflows.automations.github.events;
            })}
            placeholder={i18n.t(($) => {
              return $.workflows.automations.github.eventsPlaceholder;
            })}
            defaultValues={filters?.events}
            disabled={disabled}
          />
          <GithubFilterInput
            name="actors"
            label={i18n.t(($) => {
              return $.workflows.automations.github.actors;
            })}
            placeholder={i18n.t(($) => {
              return $.workflows.automations.github.actorsPlaceholder;
            })}
            defaultValues={filters?.actors}
            disabled={disabled}
          />
        </>
      )}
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
      <GithubFilterInput
        name="baseBranches"
        label={i18n.t(($) => {
          return $.workflows.automations.github.baseBranches;
        })}
        placeholder={i18n.t(($) => {
          return $.workflows.automations.github.branchesPlaceholder;
        })}
        defaultValues={config?.filters.baseBranches}
        disabled={disabled}
      />
      <GithubFilterInput
        name="headBranches"
        label={i18n.t(($) => {
          return $.workflows.automations.github.headBranches;
        })}
        placeholder={i18n.t(($) => {
          return $.workflows.automations.github.headBranchesPlaceholder;
        })}
        defaultValues={config?.filters.headBranches}
        disabled={disabled}
      />
      <GithubFilterInput
        name="trustedAuthors"
        label={i18n.t(($) => {
          return $.workflows.automations.github.trustedAuthors;
        })}
        placeholder={i18n.t(($) => {
          return $.workflows.automations.github.authorsPlaceholder;
        })}
        defaultValues={config?.filters.trustedAuthors}
        disabled={disabled}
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
  const productionEnvironment = config?.filters.productionEnvironment;
  const productionItems = [
    {
      value: "any",
      label: i18n.t(($) => {
        return $.workflows.automations.github.any;
      }),
    },
    {
      value: "true",
      label: i18n.t(($) => {
        return $.workflows.automations.github.productionOnly;
      }),
    },
    {
      value: "false",
      label: i18n.t(($) => {
        return $.workflows.automations.github.nonProductionOnly;
      }),
    },
  ];
  return (
    <>
      <GithubFilterInput
        name="environments"
        label={i18n.t(($) => {
          return $.workflows.automations.github.environments;
        })}
        placeholder={i18n.t(($) => {
          return $.workflows.automations.github.environmentsPlaceholder;
        })}
        defaultValues={config?.filters.environments}
        disabled={disabled}
      />
      <GithubFilterInput
        name="refs"
        label={i18n.t(($) => {
          return $.workflows.automations.github.refs;
        })}
        placeholder={i18n.t(($) => {
          return $.workflows.automations.github.refsPlaceholder;
        })}
        defaultValues={config?.filters.refs}
        disabled={disabled}
      />
      <label className="flex flex-col gap-1 text-xs text-muted-foreground">
        {i18n.t(($) => {
          return $.workflows.automations.github.productionEnvironment;
        })}
        <Select
          items={productionItems}
          name="productionEnvironment"
          defaultValue={
            productionEnvironment === undefined
              ? "any"
              : String(productionEnvironment)
          }
          disabled={disabled}
        >
          <SelectTrigger
            className="h-9 w-full"
            aria-label={i18n.t(($) => {
              return $.workflows.automations.github.productionEnvironment;
            })}
          >
            <SelectValue />
          </SelectTrigger>
          <SelectContent>
            {productionItems.map((item) => {
              return (
                <SelectItem key={item.value} value={item.value}>
                  {item.label}
                </SelectItem>
              );
            })}
          </SelectContent>
        </Select>
      </label>
      <GithubFilterInput
        name="creators"
        label={i18n.t(($) => {
          return $.workflows.automations.github.creators;
        })}
        placeholder={i18n.t(($) => {
          return $.workflows.automations.github.creatorsPlaceholder;
        })}
        defaultValues={config?.filters.creators}
        disabled={disabled}
      />
      <GithubFilterInput
        name="apps"
        label={i18n.t(($) => {
          return $.workflows.automations.github.apps;
        })}
        placeholder={i18n.t(($) => {
          return $.workflows.automations.github.appsPlaceholder;
        })}
        defaultValues={config?.filters.apps}
        disabled={disabled}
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
      <label className="flex flex-col gap-1 text-xs text-muted-foreground">
        {i18n.t(($) => {
          return $.workflows.automations.github.subject;
        })}
        <Select
          items={GITHUB_SUBJECT_OPTIONS}
          name="subject"
          defaultValue={config?.filters.subject ?? "both"}
          disabled={disabled}
        >
          <SelectTrigger
            className="h-9 w-full"
            aria-label={i18n.t(($) => {
              return $.workflows.automations.github.subject;
            })}
          >
            <SelectValue />
          </SelectTrigger>
          <SelectContent>
            {GITHUB_SUBJECT_OPTIONS.map((option) => {
              return (
                <SelectItem key={option.value} value={option.value}>
                  {option.label}
                </SelectItem>
              );
            })}
          </SelectContent>
        </Select>
      </label>
      <GithubFilterInput
        name="trustedAuthors"
        label={i18n.t(($) => {
          return $.workflows.automations.github.trustedAuthors;
        })}
        placeholder={i18n.t(($) => {
          return $.workflows.automations.github.authorsPlaceholder;
        })}
        defaultValues={config?.filters.trustedAuthors}
        disabled={disabled}
      />
      <GithubFilterInput
        name="commentPrefixes"
        label={i18n.t(($) => {
          return $.workflows.automations.github.commentPrefixes;
        })}
        placeholder={i18n.t(($) => {
          return $.workflows.automations.github.commentPrefixesPlaceholder;
        })}
        defaultValues={config?.filters.commentPrefixes}
        disabled={disabled}
      />
    </>
  );
}

function GithubPullRequestMergedSelect({
  disabled,
  config,
}: {
  readonly disabled: boolean;
  readonly config?: GithubPullRequestEventConfig;
}) {
  const mergedItems = [
    {
      value: "any",
      label: i18n.t(($) => {
        return $.workflows.automations.github.any;
      }),
    },
    {
      value: "true",
      label: i18n.t(($) => {
        return $.workflows.automations.github.pullRequestMergedOnly;
      }),
    },
    {
      value: "false",
      label: i18n.t(($) => {
        return $.workflows.automations.github.pullRequestClosedWithoutMergeOnly;
      }),
    },
  ];
  return (
    <label className="flex flex-col gap-1 text-xs text-muted-foreground">
      {i18n.t(($) => {
        return $.workflows.automations.github.pullRequestMerged;
      })}
      <Select
        items={mergedItems}
        name="merged"
        defaultValue={
          config?.merged === undefined ? "any" : String(config.merged)
        }
        disabled={disabled}
      >
        <SelectTrigger
          className="h-9 w-full"
          aria-label={i18n.t(($) => {
            return $.workflows.automations.github.pullRequestMerged;
          })}
        >
          <SelectValue />
        </SelectTrigger>
        <SelectContent>
          {mergedItems.map((item) => {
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

function GithubPullRequestFilterFields({
  disabled,
  config,
}: {
  readonly disabled: boolean;
  readonly config?: GithubPullRequestEventConfig;
}) {
  return (
    <>
      <GithubFilterInput
        name="baseBranches"
        label={i18n.t(($) => {
          return $.workflows.automations.github.baseBranches;
        })}
        placeholder={i18n.t(($) => {
          return $.workflows.automations.github.branchesPlaceholder;
        })}
        defaultValues={config?.filters.baseBranches}
        disabled={disabled}
      />
      <GithubFilterInput
        name="authors"
        label={i18n.t(($) => {
          return $.workflows.automations.github.pullRequestAuthors;
        })}
        placeholder={i18n.t(($) => {
          return $.workflows.automations.github.authorsPlaceholder;
        })}
        defaultValues={config?.filters.authors}
        disabled={disabled}
      />
      <GithubFilterInput
        name="pullRequestNumbers"
        label={i18n.t(($) => {
          return $.workflows.automations.github.pullRequestNumbers;
        })}
        placeholder={i18n.t(($) => {
          return $.workflows.automations.github.pullRequestNumbersPlaceholder;
        })}
        defaultValues={config?.filters.pullRequestNumbers}
        disabled={disabled}
      />
      <GithubFilterInput
        name="labels"
        label={i18n.t(($) => {
          return $.workflows.automations.github.pullRequestLabels;
        })}
        placeholder={i18n.t(($) => {
          return $.workflows.automations.github.pullRequestLabelsPlaceholder;
        })}
        defaultValues={config?.filters.labels}
        disabled={disabled}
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
  const createAction = useGet(createGithubPullRequestAction$);
  const editingAction = useGet(editingGithubPullRequestAction$);
  const setCreateAction = useSet(setCreateGithubPullRequestAction$);
  const setEditingAction = useSet(setEditingGithubPullRequestAction$);
  const action = config ? (editingAction ?? config.action) : createAction;
  const setAction = config ? setEditingAction : setCreateAction;
  return (
    <>
      <label className="flex flex-col gap-1 text-xs text-muted-foreground">
        {i18n.t(($) => {
          return $.workflows.automations.github.repository;
        })}
        <Input
          name="repository"
          aria-label={i18n.t(($) => {
            return $.workflows.automations.github.repository;
          })}
          required
          disabled={disabled}
          defaultValue={config?.repository ?? ""}
          placeholder={i18n.t(($) => {
            return $.workflows.automations.github.repositoryPlaceholder;
          })}
        />
      </label>
      <label className="flex flex-col gap-1 text-xs text-muted-foreground">
        {i18n.t(($) => {
          return $.workflows.automations.github.pullRequestAction;
        })}
        <Select
          items={GITHUB_PULL_REQUEST_ACTION_OPTIONS}
          name="action"
          value={action}
          disabled={disabled}
          onValueChange={(value, details) => {
            if (value === null) {
              details.cancel();
              return;
            }
            setAction(value);
          }}
        >
          <SelectTrigger
            className="h-9 w-full"
            aria-label={i18n.t(($) => {
              return $.workflows.automations.github.pullRequestAction;
            })}
          >
            <SelectValue />
          </SelectTrigger>
          <SelectContent>
            {GITHUB_PULL_REQUEST_ACTION_OPTIONS.map((option) => {
              return (
                <SelectItem key={option.value} value={option.value}>
                  {option.label}
                </SelectItem>
              );
            })}
          </SelectContent>
        </Select>
      </label>
      {action === "closed" ? (
        <GithubPullRequestMergedSelect disabled={disabled} config={config} />
      ) : null}
      <GithubPullRequestFilterFields disabled={disabled} config={config} />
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
        <GithubFilterInput
          name="repositories"
          label={i18n.t(($) => {
            return $.workflows.automations.github.repositories;
          })}
          placeholder={i18n.t(($) => {
            return $.workflows.automations.github.repositoriesPlaceholder;
          })}
          defaultValues={eventConfig?.filters.repositories}
          disabled={disabled}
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

function CreateGithubForm({
  eventType,
  github,
  ...props
}: CreationProps & {
  readonly eventType: GithubWorkflowAutomationSummary["eventType"];
  readonly github: CreationSource["github"];
}) {
  const workflow = eventType === "github-workflow-run-completed";
  const copy = workflow
    ? {
        title: i18n.t(($) => {
          return $.workflows.automations.github.addWorkflowTitle;
        }),
        description: i18n.t(($) => {
          return $.workflows.automations.github.addWorkflowDescription;
        }),
        aria: i18n.t(($) => {
          return $.workflows.automations.github.addWorkflowAria;
        }),
        action: i18n.t(($) => {
          return $.workflows.automations.github.addWorkflowAction;
        }),
      }
    : githubWebhookDialogCopy(workflowEventTitle(eventType));
  const disabled = props.create.creating || !github.ready;
  return (
    <CreateAutomationForm
      {...props}
      {...copy}
      disabled={!github.data?.isInstalled}
      icon={workflow ? null : <BrandGithub size={14} />}
      read={(element) => {
        return buildGithubAutomation(eventType, new FormData(element));
      }}
    >
      <GithubAutomationFields source={{ eventType }} disabled={disabled} />
      {github.ready && !github.data?.isInstalled ? (
        <GithubNotInstalledNotice githubData={github.data} />
      ) : null}
      {github.failed ? <GithubLoadErrorNotice /> : null}
    </CreateAutomationForm>
  );
}

function githubWebhookDialogCopy(title: string) {
  const aria = i18n.t(
    ($) => {
      return $.workflows.automations.github.addWebhookAria;
    },
    { title },
  );
  return {
    action: i18n.t(($) => {
      return $.workflows.automations.github.addWebhookAction;
    }),
    aria,
    description: i18n.t(($) => {
      return $.workflows.automations.github.addWebhookDescription;
    }),
    title: aria,
  };
}

function googleCalendarDialogCopy(
  eventType: GoogleCalendarAutomationEventType,
) {
  const description =
    eventType === "google-calendar-event-cancelled"
      ? i18n.t(($) => {
          return $.workflows.automations.calendar.addDescriptionCancelled;
        })
      : eventType === "google-calendar-event-updated"
        ? i18n.t(($) => {
            return $.workflows.automations.calendar.addDescriptionUpdated;
          })
        : i18n.t(($) => {
            return $.workflows.automations.calendar.addDescriptionCreated;
          });
  return {
    action: i18n.t(($) => {
      return $.workflows.automations.calendar.addAction;
    }),
    aria: i18n.t(($) => {
      return $.workflows.automations.calendar.addAria;
    }),
    calendarId: i18n.t(($) => {
      return $.workflows.automations.calendar.calendarId;
    }),
    description,
    title: i18n.t(($) => {
      return $.workflows.automations.calendar.addTitle;
    }),
  };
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
          <CreatedWebhookAutomationView
            automation={createdAutomation}
            onDone={() => {
              reloadWorkflows();
              setCreatedAutomation(null);
              onOpenChange(false);
            }}
          />
        ) : (
          <CreateWebhookAutomationView
            creating={creating}
            onCancel={() => {
              onOpenChange(false);
            }}
            onCreate={() => {
              detach(
                createWebhookAutomation({ workflowId }, pageSignal),
                Reason.DomCallback,
              );
            }}
          />
        )}
      </DialogContent>
    </Dialog>
  );
}

function CreatedWebhookAutomationView({
  automation,
  onDone,
}: {
  readonly automation: WebhookWorkflowAutomationSummary;
  readonly onDone: () => void;
}) {
  const copy = workflowWebhookCopy();
  const curlExample = signedWebhookCurlExample(automation);
  return (
    <div className="flex min-w-0 flex-col gap-3">
      {automation.webhookUrl ? (
        <WebhookReadonlyField
          label={copy.url}
          value={automation.webhookUrl}
          onCopy={() => {
            copyText(automation.webhookUrl ?? "");
          }}
        />
      ) : (
        <div className="flex min-w-0 flex-col gap-1 text-xs text-muted-foreground">
          {copy.url}
        </div>
      )}
      {automation.webhookSecret ? (
        <WebhookReadonlyField
          label={copy.secret}
          value={automation.webhookSecret}
          onCopy={() => {
            copyText(automation.webhookSecret ?? "");
          }}
        />
      ) : null}
      <div className="flex min-w-0 flex-col gap-1 text-xs text-muted-foreground">
        {i18n.t(($) => {
          return $.workflows.automations.webhook.signedCurl;
        })}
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
            {i18n.t(($) => {
              return $.workflows.automations.webhook.copy;
            })}
          </Button>
        </div>
      </div>
      <DialogFooter>
        <Button type="button" onClick={onDone}>
          {i18n.t(($) => {
            return $.workflows.automations.common.done;
          })}
        </Button>
      </DialogFooter>
    </div>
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
  const curlExample = secret ? signedWebhookCurlExample(secret) : null;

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
            <WebhookReadonlyField
              label={copy.url}
              value={secret.webhookUrl}
              onCopy={() => {
                copyText(secret.webhookUrl);
              }}
            />
            <WebhookReadonlyField
              label={copy.secret}
              value={secret.webhookSecret}
              onCopy={() => {
                copyText(secret.webhookSecret);
              }}
            />
            {curlExample ? (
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
            ) : null}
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

function CreateWebhookAutomationView({
  creating,
  onCancel,
  onCreate,
}: {
  readonly creating: boolean;
  readonly onCancel: () => void;
  readonly onCreate: () => void;
}) {
  return (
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
        onCancel={onCancel}
        onConfirm={onCreate}
      />
    </div>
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
  const description =
    automation.warning === "calendar_not_found"
      ? i18n.t(($) => {
          return $.workflows.automations.calendar.calendarNotFoundDescription;
        })
      : i18n.t(($) => {
          return $.workflows.automations.calendar.reconnectDescription;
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

function AutomationRowHeading({
  automation,
  title,
  subtitle,
}: {
  readonly automation: WorkflowAutomationSummary;
  readonly title: string;
  readonly subtitle: string | null;
}) {
  return (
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
  );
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
  const setEditingGoogleCalendarId = useSet(setEditingGoogleCalendarId$);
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
        <AutomationRowHeading
          automation={automation}
          title={title}
          subtitle={subtitle}
        />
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
              setEditingGoogleCalendarId(
                calendarAutomation.eventConfig.calendarId,
              );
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

function AutomationEditButton({
  automation,
  displayTimezone,
  busy,
}: {
  readonly automation: WorkflowAutomationSummary;
  readonly displayTimezone: string;
  readonly busy: boolean;
}) {
  const editLabel = i18n.t(($) => {
    return $.workflows.automations.common.editAutomation;
  });
  const setEditingAutomation = useSet(setEditingWorkflowAutomation$);
  const setEditingGoogleCalendarId = useSet(setEditingGoogleCalendarId$);
  const setEditingScheduleCronFields = useSet(setEditingScheduleCronFields$);

  return (
    <Tooltip>
      <TooltipTrigger
        render={
          <Button
            type="button"
            variant="ghost"
            size="icon"
            disabled={busy}
            aria-label={editLabel}
            className="h-8 w-8 shrink-0 rounded-lg text-muted-foreground hover:bg-state-selected-hover hover:text-foreground"
            onClick={() => {
              if (
                automation.kind === "schedule" &&
                automation.schedule.type === "cron"
              ) {
                setEditingScheduleCronFields(
                  parseWorkflowCronFields(automation.schedule, displayTimezone),
                );
              }
              if (isGoogleCalendarWorkflowAutomation(automation)) {
                setEditingGoogleCalendarId(automation.eventConfig.calendarId);
              }
              setEditingAutomation(automation);
            }}
          >
            <Pencil size={14} />
          </Button>
        }
      />
      <TooltipContent>
        <p className="text-xs">{editLabel}</p>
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
  const revealWebhookSecretAutomationId = useGet(
    revealWebhookSecretAutomationId$,
  );
  const setRevealWebhookSecretAutomationId = useSet(
    setRevealWebhookSecretAutomationId$,
  );
  const [runNowLoadable, runNow] = useLoadableSet(
    runWorkflowAutomationAndOpenThread$,
  );
  const runLabel = i18n.t(($) => {
    return $.workflows.automations.common.runNow;
  });
  const busy = runNowLoadable.state === "loading";
  const canEdit = canEditWorkflowAutomation(automation);
  const webhook = isWebhookWorkflowAutomation(automation) ? automation : null;

  return (
    <div className="flex min-w-0 items-center justify-end pr-1.5">
      <TooltipProvider delay={200}>
        <div className="flex items-center justify-end gap-1 opacity-100 pointer-events-auto [@media(hover:hover)]:pointer-events-none [@media(hover:hover)]:opacity-0 [@media(hover:hover)]:group-hover:pointer-events-auto [@media(hover:hover)]:group-hover:opacity-100 [@media(hover:hover)]:group-focus-within:pointer-events-auto [@media(hover:hover)]:group-focus-within:opacity-100">
          <Tooltip>
            <TooltipTrigger
              render={
                <Button
                  type="button"
                  variant="ghost"
                  size="icon"
                  disabled={busy}
                  aria-label={runLabel}
                  className="h-8 w-8 shrink-0 rounded-lg text-muted-foreground hover:bg-state-selected-hover hover:text-foreground"
                  onClick={() => {
                    detach(
                      runNow(automation.id, pageSignal),
                      Reason.DomCallback,
                      "run workflow automation now",
                    );
                  }}
                >
                  {busy ? (
                    <Loader2 size={14} className="animate-spin" />
                  ) : (
                    <Play size={14} />
                  )}
                </Button>
              }
            />
            <TooltipContent>
              <p className="text-xs">{runLabel}</p>
            </TooltipContent>
          </Tooltip>
          {canEdit ? (
            <AutomationEditButton
              automation={automation}
              displayTimezone={displayTimezone}
              busy={busy}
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
        <AutomationEditor
          automation={automation}
          displayTimezone={displayTimezone}
          onCancel={() => {
            onOpenChange(false);
          }}
        />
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
      <UpdateScheduleAutomationForm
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
      <UpdateGoogleCalendarAutomationForm
        automation={automation}
        onCancel={onCancel}
      />
    );
  }
  if (automation.eventType === "gmail-new-message") {
    return (
      <UpdateGmailNewMessageAutomationForm
        automation={automation}
        onCancel={onCancel}
      />
    );
  }
  if (automation.eventType === "gmail-label-applied") {
    return (
      <UpdateAutomationForm
        automationId={automation.id}
        onCancel={onCancel}
        title={i18n.t(($) => {
          return $.workflows.automations.gmail.editLabel;
        })}
        aria={i18n.t(($) => {
          return $.workflows.automations.gmail.updateLabelAria;
        })}
        label={i18n.t(($) => {
          return $.workflows.automations.gmail.saveLabel;
        })}
        icon={<Mail size={13} />}
        read={(element) => {
          const form = new FormData(element);
          const eventConfig = buildGmailLabelAppliedEventConfig(form);
          return eventConfig ? { eventConfig } : null;
        }}
      >
        {({ saving, error }) => {
          return (
            <GmailLabelNameField
              error={error}
              defaultValue={automation.eventConfig.labelName}
              disabled={saving}
              className={AUTOMATION_FIELD_CLASS}
            />
          );
        }}
      </UpdateAutomationForm>
    );
  }
  return isGithubWorkflowAutomation(automation) ? (
    <UpdateGithubForm automation={automation} onCancel={onCancel} />
  ) : null;
}

function UpdateGithubForm({
  automation,
  onCancel,
}: {
  readonly automation: GithubWorkflowAutomationSummary;
  readonly onCancel: () => void;
}) {
  const workflow = automation.eventType === "github-workflow-run-completed";
  const title = workflow ? undefined : workflowEventTitle(automation.eventType);
  return (
    <UpdateAutomationForm
      automationId={automation.id}
      onCancel={onCancel}
      title={
        workflow
          ? i18n.t(($) => {
              return $.workflows.automations.github.editWorkflowFilters;
            })
          : i18n.t(
              ($) => {
                return $.workflows.automations.github.editWebhookFilters;
              },
              { title },
            )
      }
      aria={
        workflow
          ? i18n.t(($) => {
              return $.workflows.automations.github.updateWorkflowAria;
            })
          : i18n.t(
              ($) => {
                return $.workflows.automations.github.updateWebhookAria;
              },
              { title },
            )
      }
      label={i18n.t(($) => {
        return $.workflows.automations.github.saveFilters;
      })}
      icon={<BrandGithub size={13} />}
      scroll
      read={(element) => {
        const { eventConfig } = buildGithubAutomation(
          automation.eventType,
          new FormData(element),
        );
        return { eventConfig };
      }}
    >
      {({ saving }) => {
        return <GithubAutomationFields disabled={saving} source={automation} />;
      }}
    </UpdateAutomationForm>
  );
}

function UpdateAutomationForm({
  automationId,
  onCancel,
  title,
  aria,
  label,
  icon,
  scroll,
  read,
  children,
}: {
  readonly automationId: string;
  readonly onCancel: () => void;
  readonly title: string;
  readonly aria: string;
  readonly label: string;
  readonly icon: ReactNode;
  readonly scroll?: boolean;
  readonly read: (
    form: HTMLFormElement,
  ) => WorkflowAutomationUpdateRequest | null;
  readonly children: (state: {
    readonly saving: boolean;
    readonly error: unknown;
    readonly failed: boolean;
  }) => ReactNode;
}) {
  const pageSignal = useGet(pageSignal$);
  const [update, save] = useLoadableSet(saveWorkflowAutomation$);
  const saving = update.state === "loading";
  const failed = update.state === "hasError";
  return (
    <>
      <DialogHeader>
        <DialogTitle>{title}</DialogTitle>
        <DialogDescription>
          {i18n.t(($) => {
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
          const body = read(event.currentTarget);
          if (body) {
            detach(
              save({ automationId, ...body }, pageSignal),
              Reason.DomCallback,
            );
          }
        }}
      >
        {children({ saving, failed, error: failed ? update.error : undefined })}
        <WorkflowDialogFooter
          busy={saving}
          size={13}
          icon={icon}
          label={<span>{label}</span>}
          onCancel={onCancel}
        />
      </form>
    </>
  );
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

function UpdateScheduleAutomationForm({
  automation,
  displayTimezone,
  onCancel,
}: {
  readonly automation: Extract<WorkflowAutomationSummary, { kind: "schedule" }>;
  readonly displayTimezone: string;
  readonly onCancel: () => void;
}) {
  const cronFields = useGet(editingScheduleCronFields$);
  const setCronFields = useSet(setEditingScheduleCronFields$);
  const schedule = automation.schedule;
  return (
    <UpdateAutomationForm
      automationId={automation.id}
      onCancel={onCancel}
      title={i18n.t(($) => {
        return $.workflows.automations.schedule.editSchedule;
      })}
      aria={i18n.t(($) => {
        return $.workflows.automations.schedule.updateScheduleAria;
      })}
      label={i18n.t(($) => {
        return $.workflows.automations.schedule.saveSchedule;
      })}
      icon={<Clock size={13} />}
      read={(element) => {
        const form = new FormData(element);
        const value = buildAutomationSchedule(
          schedule.type,
          form,
          cronFields,
          displayTimezone,
        );
        return value ? { schedule: value } : null;
      }}
    >
      {({ saving }) => {
        return (
          <ScheduleAutomationFields
            scheduleType={schedule.type}
            cronFields={cronFields}
            setCronFields={setCronFields}
            displayTimezone={displayTimezone}
            defaultIntervalSeconds={
              schedule.type === "loop" ? schedule.intervalSeconds : undefined
            }
            defaultAtTime={
              schedule.type === "once"
                ? localDateTimeInputValue(schedule.atTime)
                : undefined
            }
            disabled={saving}
          />
        );
      }}
    </UpdateAutomationForm>
  );
}

function UpdateGoogleCalendarAutomationForm({
  automation,
  onCancel,
}: {
  readonly automation: GoogleCalendarWorkflowAutomationSummary;
  readonly onCancel: () => void;
}) {
  const calendarId = useGet(editingGoogleCalendarId$);
  const setCalendarId = useSet(setEditingGoogleCalendarId$);
  return (
    <UpdateAutomationForm
      automationId={automation.id}
      onCancel={onCancel}
      title={i18n.t(($) => {
        return $.workflows.automations.calendar.changeCalendar;
      })}
      aria={i18n.t(($) => {
        return $.workflows.automations.calendar.changeAria;
      })}
      label={i18n.t(($) => {
        return $.workflows.automations.calendar.saveCalendar;
      })}
      icon={<CalendarClock size={13} />}
      read={() => {
        const value = calendarId.trim();
        return value
          ? { eventConfig: { ...automation.eventConfig, calendarId: value } }
          : null;
      }}
    >
      {({ saving, failed }) => {
        return (
          <>
            <label className="flex flex-col gap-1 text-xs text-muted-foreground">
              {i18n.t(($) => {
                return $.workflows.automations.calendar.calendarId;
              })}
              <Input
                name="calendarId"
                aria-label={i18n.t(($) => {
                  return $.workflows.automations.calendar.calendarId;
                })}
                className={AUTOMATION_FIELD_CLASS}
                disabled={saving}
                maxLength={1024}
                placeholder={i18n.t(($) => {
                  return $.workflows.automations.calendar.calendarIdPlaceholder;
                })}
                required
                value={calendarId}
                onChange={(event) => {
                  setCalendarId(event.target.value);
                }}
              />
            </label>
            {failed ? (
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
          </>
        );
      }}
    </UpdateAutomationForm>
  );
}

function UpdateGmailNewMessageAutomationForm({
  automation,
  onCancel,
}: {
  readonly automation: Extract<
    WorkflowAutomationSummary,
    { eventType: "gmail-new-message" }
  >;
  readonly onCancel: () => void;
}) {
  const matchConditionsByAutomationId = useGet(editingGmailMatchConditions$);
  const setMatchConditions = useSet(setEditingGmailMatchConditions$);
  const matchConditions =
    matchConditionsByAutomationId[automation.id] ??
    gmailMatchConditions(automation.eventConfig);

  return (
    <UpdateAutomationForm
      automationId={automation.id}
      onCancel={onCancel}
      title={i18n.t(($) => {
        return $.workflows.automations.gmail.editMatch;
      })}
      aria={i18n.t(($) => {
        return $.workflows.automations.gmail.updateMessageAria;
      })}
      label={i18n.t(($) => {
        return $.workflows.automations.gmail.saveMatch;
      })}
      icon={<Mail size={13} />}
      read={(element) => {
        const form = new FormData(element);
        return {
          eventConfig: buildGmailNewMessageEventConfig(
            form,
            automation.eventConfig,
          ),
        };
      }}
    >
      {({ saving }) => {
        return (
          <GmailMatchConditionsEditor
            conditions={matchConditions}
            disabled={saving}
            onChange={(conditions) => {
              setMatchConditions({ automationId: automation.id, conditions });
            }}
          />
        );
      }}
    </UpdateAutomationForm>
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

function WorkflowCopyDialog(props: {
  readonly detail: WorkflowDetailResponse;
  readonly open: boolean;
  readonly onOpenChange: (open: boolean) => void;
}) {
  return <PrivateWorkflowCopyDialog {...props} />;
}

function PrivateWorkflowCopyDialog({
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
            {existing
              ? i18n.t(($) => {
                  return $.workflows.workspace.copyExists;
                })
              : i18n.t(($) => {
                  return $.workflows.workspace.copyDescription;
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
