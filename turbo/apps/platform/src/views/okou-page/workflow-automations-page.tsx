import { detachedNavigateTo$ } from "../../signals/route.ts";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import type { WorkflowAutomationSummary } from "@okouai/api-contracts/contracts/workflows";
import {
  CalendarClock,
  Clock,
  DatabasePlus,
  FilePen,
  FilePlus,
  Link,
  Mail,
  MessageCircle,
  Repeat,
  Tag,
  Video,
} from "lucide-react";
import { Button, Switch, cn, BrandGithub } from "@okouai/ui";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "@okouai/ui/components/ui/dialog";
import { useTranslation } from "react-i18next";
import { LoadingSwitch } from "../components/loading-switch.tsx";
import { i18n } from "../../i18n/index.ts";
import {
  setCreateWorkflowDialogOpen$,
  createWorkflowDialogOpen$,
} from "../../signals/automation-page/workflow-automation-dialog.ts";
import {
  displayMediumDateFormat$,
  displayTimeZone$,
  utcTimeFormat$,
  utcWeekdayLongFormat$,
} from "../../signals/locale-formatters.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { ROUTES } from "../../signals/route-paths.ts";
import {
  setWorkflowAutomationEnabled$,
  workflowWebhookUpgradeDialogSource$,
} from "../../signals/workflows-page/workflows-signals.ts";
import { atTimeInTimezone } from "../../signals/okou-page/cron.ts";
import { detach, Reason } from "../../signals/utils.ts";
import {
  formatUtcClockTime,
  formatWorkflowCronScheduleLabel,
  formatWorkflowIntervalSeconds,
  githubAutomationFilterValueLabel,
  isGithubWorkflowAutomation,
  quote,
  workflowAutomationMatchSummary,
  workflowEventTitle,
  type ScheduleLabelFormat,
} from "../workflows-page/workflow-shared.tsx";
import { CREATE_WORKFLOW_WITH_CHAT_PROMPT } from "../../signals/chat-page/workflow-prompt-action";

export type { ScheduleLabelFormat };

/** Undefined until the user's display zone resolves. */
export function useAutomationRuleLabelFormat():
  ScheduleLabelFormat | undefined {
  const displayTimezone = useLastResolved(displayTimeZone$);
  const date = useLastResolved(displayMediumDateFormat$);
  const time = useGet(utcTimeFormat$);
  const weekday = useGet(utcWeekdayLongFormat$);
  return displayTimezone !== undefined && date !== undefined
    ? { displayTimezone, date, time, weekday }
    : undefined;
}

function notionReadableAutomationRuleLabel(
  automation: WorkflowAutomationSummary,
): string | null {
  if (automation.kind !== "event") {
    return null;
  }
  const target: {
    readonly kind:
      "childPage" | "databaseItem" | "pageUpdated" | "databaseUpdated";
    readonly title: string | null | undefined;
  } | null =
    automation.eventType === "notion-child-page-created"
      ? { kind: "childPage", title: automation.eventConfig.parentPage.title }
      : automation.eventType === "notion-database-item-created"
        ? {
            kind: "databaseItem",
            title: automation.eventConfig.dataSource.title,
          }
        : automation.eventType === "notion-page-content-updated"
          ? automation.eventConfig.scope.type === "page"
            ? {
                kind: "pageUpdated",
                title: automation.eventConfig.scope.page.title,
              }
            : {
                kind: "databaseUpdated",
                title: automation.eventConfig.scope.dataSource.title,
              }
          : null;
  if (!target) {
    return null;
  }
  return target.title
    ? i18n.t(
        ($) => {
          return target.kind === "childPage"
            ? $.workflows.automations.notion.childPageRule
            : target.kind === "databaseItem"
              ? $.workflows.automations.notion.databaseItemRule
              : target.kind === "pageUpdated"
                ? $.workflows.automations.notion.pageUpdatedRule
                : $.workflows.automations.notion.databaseUpdatedRule;
        },
        { title: quote(target.title) },
      )
    : i18n.t(($) => {
        return target.kind === "childPage"
          ? $.workflows.automations.notion.childPageRuleGeneric
          : target.kind === "databaseItem"
            ? $.workflows.automations.notion.databaseItemRuleGeneric
            : target.kind === "pageUpdated"
              ? $.workflows.automations.notion.pageUpdatedRuleGeneric
              : $.workflows.automations.notion.databaseUpdatedRuleGeneric;
      });
}

function githubAutomationRuleLabel(
  automation: Extract<WorkflowAutomationSummary, { readonly kind: "event" }>,
): string | null {
  if (automation.eventType === "github-pull-request") {
    return i18n.t(
      ($) => {
        return $.workflows.automations.github.pullRequestRule;
      },
      {
        action: automation.eventConfig.action,
        repository: automation.eventConfig.repository,
      },
    );
  }
  if (automation.eventType === "github-workflow-run-completed") {
    const { workflows, conclusions } = automation.eventConfig.filters;
    return i18n.t(
      ($) => {
        return $.workflows.automations.github.workflowRunRule;
      },
      {
        workflows:
          workflows?.join(", ") ??
          i18n.t(($) => {
            return $.workflows.automations.github.aWorkflow;
          }),
        conclusions: conclusions
          ? i18n.t(
              ($) => {
                return $.workflows.automations.github.withConclusions;
              },
              {
                values: conclusions
                  .map(githubAutomationFilterValueLabel)
                  .join(", "),
              },
            )
          : "",
      },
    );
  }
  if (automation.eventType === "github-workflow-job-completed") {
    return i18n.t(
      ($) => {
        return $.workflows.automations.github.workflowJobRule;
      },
      {
        jobs:
          automation.eventConfig.filters.jobs?.join(", ") ??
          i18n.t(($) => {
            return $.workflows.automations.github.aJob;
          }),
      },
    );
  }
  if (
    automation.eventType === "github-pull-request-review-submitted" ||
    automation.eventType === "github-deployment-status-created" ||
    automation.eventType === "github-issue-comment-created"
  ) {
    const eventType = automation.eventType;
    return i18n.t(($) => {
      return eventType === "github-pull-request-review-submitted"
        ? $.workflows.automations.github.reviewRule
        : eventType === "github-deployment-status-created"
          ? $.workflows.automations.github.deploymentStatusRule
          : $.workflows.automations.github.issueCommentRule;
    });
  }
  return null;
}

function googleAutomationRuleLabel(
  automation: WorkflowAutomationSummary,
): string | null {
  if (automation.kind !== "event") {
    return null;
  }
  if (
    automation.eventType === "google-calendar-event-created" ||
    automation.eventType === "google-calendar-event-updated" ||
    automation.eventType === "google-calendar-event-cancelled"
  ) {
    const eventType = automation.eventType;
    return i18n.t(
      ($) => {
        return eventType === "google-calendar-event-created"
          ? $.workflows.automations.calendar.createdRule
          : eventType === "google-calendar-event-updated"
            ? $.workflows.automations.calendar.updatedRule
            : $.workflows.automations.calendar.cancelledRule;
      },
      { calendar: quote(automation.eventConfig.calendarId) },
    );
  }
  if (automation.eventType === "google-forms-response-submitted") {
    return i18n.t(
      ($) => {
        return $.workflows.automations.forms.rule;
      },
      { form: quote(automation.eventConfig.form.title) },
    );
  }
  if (automation.eventType === "google-meet-transcript-generated") {
    return i18n.t(($) => {
      return $.workflows.automations.meet.rule;
    });
  }
  return null;
}

export function humanReadableAutomationRuleLabel(
  automation: WorkflowAutomationSummary,
  format: ScheduleLabelFormat,
): string {
  if (
    automation.kind === "event" &&
    automation.eventType === "webhook-received" &&
    automation.disabledReason === "paid_plan_required"
  ) {
    return i18n.t(($) => {
      return $.workflows.automations.common.disabledPaidPlan;
    });
  }
  if (automation.kind === "schedule") {
    const schedule = automation.schedule;
    if (schedule.type === "loop") {
      return i18n.t(
        ($) => {
          return $.workflows.automations.schedule.repeatEvery;
        },
        {
          interval: formatWorkflowIntervalSeconds(schedule.intervalSeconds),
        },
      );
    }
    if (schedule.type === "once") {
      const { hour, minute } = atTimeInTimezone(
        schedule.atTime,
        format.displayTimezone,
      );
      return i18n.t(
        ($) => {
          return $.workflows.automations.schedule.onceOn;
        },
        {
          date: format.date.format(new Date(schedule.atTime)),
          time: formatUtcClockTime(format.time, hour, minute),
        },
      );
    }
    return formatWorkflowCronScheduleLabel(schedule, format);
  }

  if (automation.eventType === "gmail-new-message") {
    const summary = workflowAutomationMatchSummary(automation, "workflow");
    const allInboundMessages = i18n.t(($) => {
      return $.workflows.automations.gmail.allInboundMessages;
    });
    return summary && summary !== allInboundMessages
      ? i18n.t(
          ($) => {
            return $.workflows.automations.gmail.messageMatchesRule;
          },
          { summary },
        )
      : i18n.t(($) => {
          return $.workflows.automations.gmail.anyMessageRule;
        });
  }
  if (automation.eventType === "gmail-label-applied") {
    return i18n.t(
      ($) => {
        return $.workflows.automations.gmail.labelAppliedRule;
      },
      { label: quote(automation.eventConfig.labelName) },
    );
  }
  const githubLabel = githubAutomationRuleLabel(automation);
  if (githubLabel) {
    return githubLabel;
  }
  const googleLabel = googleAutomationRuleLabel(automation);
  if (googleLabel !== null) {
    return googleLabel;
  }
  if (automation.eventType === "chat-run-finished") {
    return i18n.t(($) => {
      return $.workflows.automations.chat.runFinishedTitle;
    });
  }
  const notionLabel = notionReadableAutomationRuleLabel(automation);
  if (notionLabel) {
    return notionLabel;
  }
  if (automation.eventType === "webhook-received") {
    return i18n.t(($) => {
      return $.workflows.automations.rules.inboundWebhook;
    });
  }
  return workflowEventTitle(automation.eventType);
}

export function automationTypeLabel(
  automation: WorkflowAutomationSummary,
): string {
  if (automation.kind === "schedule") {
    return i18n.t(($) => {
      return $.workflows.automations.common.schedule;
    });
  }
  const provider = automation.eventConfig.provider;
  return i18n.t(($) => {
    return provider === "gmail"
      ? $.workflows.automations.types.gmail
      : provider === "github"
        ? $.workflows.automations.types.github
        : provider === "google-calendar"
          ? $.workflows.automations.types.googleCalendar
          : provider === "google-forms"
            ? $.workflows.automations.types.googleForms
            : provider === "google-meet"
              ? $.workflows.automations.types.googleMeet
              : provider === "notion"
                ? $.workflows.automations.types.notion
                : provider === "webhook"
                  ? $.workflows.automations.types.webhook
                  : provider === "chat"
                    ? $.workflows.automations.types.chat
                    : $.workflows.automations.common.automation;
  });
}

type EventAutomationType = Extract<
  WorkflowAutomationSummary,
  { readonly kind: "event" }
>["eventType"];

const EVENT_TYPE_ICONS: Readonly<
  Partial<Record<EventAutomationType, typeof Mail>>
> = {
  "webhook-received": Link,
  "google-meet-transcript-generated": Video,
  "notion-child-page-created": FilePlus,
  "notion-database-item-created": DatabasePlus,
  "notion-page-content-updated": FilePen,
  "gmail-label-applied": Tag,
  "chat-run-finished": MessageCircle,
};

export function AutomationListIcon({
  automation,
  size = "md",
}: {
  readonly automation: WorkflowAutomationSummary;
  readonly size?: "sm" | "md";
}) {
  const Icon =
    automation.kind === "schedule"
      ? automation.schedule.type === "loop"
        ? Repeat
        : automation.schedule.type === "once"
          ? Clock
          : CalendarClock
      : isGithubWorkflowAutomation(automation)
        ? BrandGithub
        : (EVENT_TYPE_ICONS[automation.eventType] ?? Mail);
  const tone =
    automation.kind === "schedule"
      ? "bg-blue-50 text-blue-600"
      : automation.eventType === "webhook-received"
        ? "bg-amber-50 text-amber-700"
        : "bg-emerald-50 text-emerald-700";

  const compact = size === "sm";
  return (
    <span
      className={cn(
        "flex shrink-0 items-center justify-center",
        compact
          ? "h-8 w-8 rounded-lg"
          : "h-14 w-14 rounded-2xl sm:h-16 sm:w-16",
        tone,
      )}
      aria-hidden="true"
    >
      <Icon size={compact ? 16 : 28} />
    </span>
  );
}

export function WorkflowAutomationEnabledSwitch({
  automation,
  title,
  canManage,
  compact = false,
}: {
  readonly automation: WorkflowAutomationSummary;
  readonly title: string;
  readonly canManage: boolean;
  readonly compact?: boolean;
}) {
  const pageSignal = useGet(pageSignal$);
  const [enabledLoadable, setEnabled] = useLoadableSet(
    setWorkflowAutomationEnabled$,
  );
  const upgradeDialogSource = useGet(workflowWebhookUpgradeDialogSource$);
  const { t } = useTranslation();
  const busy =
    enabledLoadable.state === "loading" ||
    (upgradeDialogSource?.action === "enable" &&
      upgradeDialogSource.automationId === automation.id);
  const label = t(
    ($) => {
      return automation.enabled
        ? $.workflows.automations.common.disable
        : $.workflows.automations.common.enable;
    },
    { title },
  );
  const onCheckedChange = (enabled: boolean) => {
    detach(
      setEnabled({ automationId: automation.id, enabled }, pageSignal),
      Reason.DomCallback,
    );
  };

  return compact ? (
    <Switch
      checked={automation.enabled}
      disabled={busy || !canManage}
      size="sm"
      aria-label={label}
      className="data-checked:bg-primary data-unchecked:bg-muted"
      onCheckedChange={onCheckedChange}
    />
  ) : (
    <LoadingSwitch
      checked={automation.enabled}
      loading={busy}
      disabled={!canManage}
      ariaLabel={label}
      onCheckedChange={onCheckedChange}
    />
  );
}

export function CreateWorkflowDialog() {
  const { t } = useTranslation();
  const open = useGet(createWorkflowDialogOpen$);
  const setOpen = useSet(setCreateWorkflowDialogOpen$);
  const navigateHome = useSet(detachedNavigateTo$);
  const title = t(($) => {
    return $.workflows.createDialog.createWorkflow;
  });

  return (
    <Dialog open={open} onOpenChange={setOpen}>
      <DialogContent
        smMaxWidth="xl"
        contentClassName="flex flex-col overflow-hidden gap-0 p-0"
      >
        <DialogHeader className="shrink-0 px-5 pb-3 pt-5">
          <DialogTitle className="text-base font-semibold">{title}</DialogTitle>
          <DialogDescription className="mt-1 text-sm text-muted-foreground">
            {t(($) => {
              return $.workflows.workspace.createDescription;
            })}
          </DialogDescription>
        </DialogHeader>
        <div className="px-5 pb-4">
          <Button
            variant="neutral"
            onClick={() => {
              const searchParams = new URLSearchParams({
                prompt: CREATE_WORKFLOW_WITH_CHAT_PROMPT,
              });
              setOpen(false);
              // eslint-disable-next-line ccstate/no-multi-command-in-handler -- Legacy 20261218: existing multi-command handler; consolidate into a single semantic command and do not add new usages.
              navigateHome(ROUTES.home, { searchParams });
            }}
          >
            {title}
          </Button>
        </div>
        <DialogFooter className="shrink-0 border-t border-border/60 bg-card px-5 py-4">
          <Button
            type="button"
            variant="outline"
            onClick={() => {
              setOpen(false);
            }}
          >
            {t(($) => {
              return $.workflows.common.cancel;
            })}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
