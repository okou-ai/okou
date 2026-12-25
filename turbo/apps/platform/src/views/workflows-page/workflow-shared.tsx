// Shared presentational helpers for the workflow list, index, and detail views.
import type {
  ChatRunFinishedEventConfig,
  ChatThreadWorkflowAutomation,
  ChatRunFinishedRunStatus,
  GmailLabelAppliedEventConfig,
  GmailNewMessageEventConfig,
  GithubDeploymentState,
  GithubPullRequestReviewState,
  GithubWorkflowRunConclusion,
  WorkflowAutomationSummary,
  WorkflowSchedule,
  WorkflowScheduleOccurrence,
} from "@okouai/api-contracts/contracts/workflows";

import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "@okouai/ui";
import { currentLocale, i18n } from "../../i18n/index.ts";
import { cronWallTimeInTimezone } from "../../signals/okou-page/cron.ts";
import {
  defaultWorkflowCronFields,
  type WorkflowCronFields,
} from "../../signals/workflows-page/workflows-signals.ts";

export const AUTOMATION_TIMEZONE = "UTC";

export function workflowOccurrenceLabel(
  occurrence: WorkflowScheduleOccurrence,
): string {
  switch (occurrence.status) {
    case "cancelled": {
      if (occurrence.started === false) {
        return i18n.t(($) => {
          return $.workflows.automations.schedule.outcome.withdrawn;
        });
      }
      if (occurrence.started) {
        return i18n.t(($) => {
          return $.workflows.automations.schedule.outcome.cancelledAfterStart;
        });
      }
      return i18n.t(($) => {
        return $.workflows.automations.schedule.outcome.cancelled;
      });
    }
    case "completed": {
      return i18n.t(($) => {
        return $.workflows.automations.schedule.outcome.completed;
      });
    }
    case "failed": {
      return i18n.t(($) => {
        return $.workflows.automations.schedule.outcome.failed;
      });
    }
    case "insufficient_credits": {
      return i18n.t(($) => {
        return $.workflows.automations.schedule.outcome.insufficientCredits;
      });
    }
    case "queued": {
      return i18n.t(($) => {
        return $.workflows.automations.schedule.outcome.queued;
      });
    }
    case "rejected": {
      return i18n.t(($) => {
        return $.workflows.automations.schedule.outcome.rejected;
      });
    }
    case "running": {
      return i18n.t(($) => {
        return $.workflows.automations.schedule.outcome.running;
      });
    }
  }
}

/** The user's display zone and the formatters schedule labels render with. */
export interface ScheduleLabelFormat {
  readonly displayTimezone: string;
  /** Medium date in the display zone. */
  readonly date: Intl.DateTimeFormat;
  /** Clock time of a wall time expressed in UTC. */
  readonly time: Intl.DateTimeFormat;
  /** Weekday name of a UTC date. */
  readonly weekday: Intl.DateTimeFormat;
}

export interface WorkflowSelectItem<T extends string = string> {
  readonly value: T;
  readonly label: string;
  readonly description?: string;
  readonly disabled?: boolean;
}

export function WorkflowSelect<T extends string>({
  items,
  label,
  value,
  defaultValue,
  name,
  disabled,
  onValueChange,
  triggerClassName = "h-9 w-full",
  ariaLabel,
  wrapLabels = false,
}: {
  readonly items: readonly WorkflowSelectItem<T>[];
  readonly label?: string;
  readonly value?: T;
  readonly defaultValue?: T;
  readonly name?: string;
  readonly disabled?: boolean;
  readonly onValueChange?: (value: T) => void;
  readonly triggerClassName?: string;
  readonly ariaLabel?: string;
  readonly wrapLabels?: boolean;
}) {
  const select = (
    <Select
      items={items}
      name={name}
      value={value}
      defaultValue={defaultValue}
      disabled={disabled}
      onValueChange={
        onValueChange
          ? (nextValue, details) => {
              if (nextValue === null) {
                details.cancel();
                return;
              }
              onValueChange(nextValue);
            }
          : undefined
      }
    >
      <SelectTrigger
        className={triggerClassName}
        aria-label={ariaLabel ?? label}
      >
        <SelectValue
          className={
            wrapLabels
              ? "max-h-10 overflow-auto line-clamp-none wrap-anywhere"
              : undefined
          }
        />
      </SelectTrigger>
      <SelectContent
        className={
          wrapLabels ? "max-w-(--available-width) wrap-anywhere" : undefined
        }
      >
        {items.map((item) => {
          return (
            <SelectItem
              key={item.value}
              value={item.value}
              disabled={item.disabled}
            >
              {item.description ? (
                <div className="flex flex-col gap-0.5 py-0.5">
                  <span className="text-sm font-medium">{item.label}</span>
                  <span className="text-xs text-muted-foreground">
                    {item.description}
                  </span>
                </div>
              ) : (
                item.label
              )}
            </SelectItem>
          );
        })}
      </SelectContent>
    </Select>
  );
  return label ? (
    <label className="flex flex-col gap-1 text-xs text-muted-foreground">
      {label}
      {select}
    </label>
  ) : (
    select
  );
}

export function workflowTitle(workflow: {
  readonly name: string;
  readonly displayName: string | null;
}): string {
  return workflow.displayName ?? workflow.name;
}

export function labelInitials(label: string): string {
  const words = label.trim().split(/\s+/).filter(Boolean);
  if (words.length >= 2) {
    return words
      .slice(0, 2)
      .map((word) => {
        return word.charAt(0);
      })
      .join("")
      .toUpperCase();
  }
  return (words[0]?.slice(0, 2) || "??").toUpperCase();
}

export function isMarkdownPath(path: string): boolean {
  return /\.(md|markdown|mdx)$/i.test(path);
}

const WORKFLOW_INTERVAL_SECONDS_OPTIONS = [5, 15, 30, 60].map((minutes) => {
  return minutes * 60;
});

function getWorkflowIntervalSecondOptions(
  currentSeconds: number,
): readonly number[] {
  if (WORKFLOW_INTERVAL_SECONDS_OPTIONS.includes(currentSeconds)) {
    return WORKFLOW_INTERVAL_SECONDS_OPTIONS;
  }
  return [...WORKFLOW_INTERVAL_SECONDS_OPTIONS, currentSeconds].sort((a, b) => {
    return a - b;
  });
}

export function decomposeIntervalSeconds(seconds: number): {
  readonly unit: "hour" | "minute" | "second";
  readonly count: number;
} {
  if (seconds % 3600 === 0) {
    return { unit: "hour", count: seconds / 3600 };
  }
  if (seconds % 60 === 0) {
    return { unit: "minute", count: seconds / 60 };
  }
  return { unit: "second", count: seconds };
}

export function formatWorkflowIntervalSeconds(seconds: number): string {
  const { unit, count } = decomposeIntervalSeconds(seconds);
  return i18n.t(
    ($) => {
      return unit === "hour"
        ? $.workflows.automations.duration.hour
        : unit === "minute"
          ? $.workflows.automations.duration.minute
          : $.workflows.automations.duration.second;
    },
    { count },
  );
}

export function formatUtcClockTime(
  timeFormat: Intl.DateTimeFormat,
  hour: number,
  minute: number,
): string {
  return timeFormat.format(new Date(Date.UTC(2024, 0, 1, hour, minute)));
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

export function parseCronDayOfWeekList(
  value: string,
): readonly number[] | null {
  const days: number[] = [];
  for (const part of value.split(",")) {
    const [startRaw, endRaw] = part.split("-");
    const start = parseCronNumber(startRaw, 0, 7);
    const end = parseCronNumber(endRaw ?? startRaw, 0, 7);
    if (start === null || end === null) {
      return null;
    }
    const normalizedStart = start === 7 ? 0 : start;
    const normalizedEnd = end === 7 ? 0 : end;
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

export function formatCronDayOfWeekList(days: readonly number[]): string {
  const sorted = [...new Set(days)].sort((a, b) => {
    return a - b;
  });
  return sorted.length === 5 &&
    sorted.every((day, index) => {
      return day === index + 1;
    })
    ? "1-5"
    : sorted.join(",");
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

export function parseWorkflowCronFields(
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
    if (formatCronDayOfWeekList(displayDays) === "1-5") {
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

export function buildUtcCronExpressionFromFields(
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

export function formatWorkflowCronScheduleLabel(
  schedule: Extract<WorkflowSchedule, { type: "cron" }>,
  format: ScheduleLabelFormat,
  customTimezone = schedule.timezone,
): string {
  const fields = parseWorkflowCronFields(schedule, format.displayTimezone);
  if (fields.frequency === "custom") {
    return `${schedule.cronExpression} (${customTimezone})`;
  }
  const time = formatUtcClockTime(format.time, fields.hour, fields.minute);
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
  const days = (parseCronDayOfWeekList(fields.dayOfWeek) ?? [])
    .map((day) => {
      return format.weekday.format(new Date(Date.UTC(2024, 0, 7 + day)));
    })
    .join(", ");
  return days
    ? i18n.t(
        ($) => {
          return $.workflows.automations.schedule.everyWeekOn;
        },
        { days, time },
      )
    : i18n.t(
        ($) => {
          return $.workflows.automations.schedule.everyWeekAt;
        },
        { time },
      );
}

export function automationKindLabel(
  automation: WorkflowAutomationSummary,
): string {
  return i18n.t(($) => {
    return automation.kind === "schedule"
      ? $.workflows.automations.common.scheduleAutomation
      : automation.eventType === "webhook-received"
        ? $.workflows.automations.common.webhookAutomation
        : $.workflows.automations.common.eventAutomation;
  });
}

type GithubFilterOptionValue =
  | GithubDeploymentState
  | GithubPullRequestReviewState
  | GithubWorkflowRunConclusion;

export function githubAutomationFilterValueLabel(
  value: GithubFilterOptionValue,
): string {
  return i18n.t(($) => {
    return value === "success"
      ? $.workflows.automations.github.option.success
      : value === "failure"
        ? $.workflows.automations.github.option.failure
        : value === "cancelled"
          ? $.workflows.automations.github.option.cancelled
          : value === "timed_out"
            ? $.workflows.automations.github.option.timedOut
            : value === "action_required"
              ? $.workflows.automations.github.option.actionRequired
              : value === "neutral"
                ? $.workflows.automations.github.option.neutral
                : value === "skipped"
                  ? $.workflows.automations.github.option.skipped
                  : value === "stale"
                    ? $.workflows.automations.github.option.stale
                    : value === "startup_failure"
                      ? $.workflows.automations.github.option.startupFailure
                      : value === "approved"
                        ? $.workflows.automations.github.option.approved
                        : value === "changes_requested"
                          ? $.workflows.automations.github.option
                              .changesRequested
                          : value === "commented"
                            ? $.workflows.automations.github.option.commented
                            : value === "error"
                              ? $.workflows.automations.github.option.error
                              : value === "pending"
                                ? $.workflows.automations.github.option.pending
                                : value === "in_progress"
                                  ? $.workflows.automations.github.option
                                      .inProgress
                                  : value === "queued"
                                    ? $.workflows.automations.github.option
                                        .queued
                                    : value === "waiting"
                                      ? $.workflows.automations.github.option
                                          .waiting
                                      : $.workflows.automations.github.option
                                          .inactive;
  });
}

type GmailMatchRules = NonNullable<GmailNewMessageEventConfig["match"]>;
type GmailTextMatcher = NonNullable<GmailMatchRules["from"]>;
export type GmailTextField = "from" | "subject" | "body" | "to" | "cc";

export const GMAIL_TEXT_FIELD_NAMES: readonly GmailTextField[] = [
  "from",
  "subject",
  "body",
  "to",
  "cc",
];

export function gmailTextFieldLabel(
  field: GmailTextField,
  chat = false,
): string {
  return i18n.t(($) => {
    return chat
      ? field === "from"
        ? $.chat.automations.gmail.from
        : field === "subject"
          ? $.chat.automations.gmail.subject
          : field === "body"
            ? $.chat.automations.gmail.body
            : field === "to"
              ? $.chat.automations.gmail.to
              : $.chat.automations.gmail.cc
      : field === "from"
        ? $.workflows.automations.gmail.field.from
        : field === "subject"
          ? $.workflows.automations.gmail.field.subject
          : field === "body"
            ? $.workflows.automations.gmail.field.body
            : field === "to"
              ? $.workflows.automations.gmail.field.to
              : $.workflows.automations.gmail.field.cc;
  });
}

export function formTextValue(
  form: FormData,
  name: string,
): string | undefined {
  const value = form.get(name);
  if (typeof value !== "string") {
    return undefined;
  }
  const trimmed = value.trim();
  return trimmed.length > 0 ? trimmed : undefined;
}

function formTextValues(
  form: FormData,
  name: string,
): readonly string[] | undefined {
  const value = formTextValue(form, name);
  if (!value) {
    return undefined;
  }
  const values = value
    .split(",")
    .map((entry) => {
      return entry.trim();
    })
    .filter((entry) => {
      return entry.length > 0;
    });
  return values.length > 0 ? values : undefined;
}

export function buildGmailNewMessageEventConfig(
  form: FormData,
  baseConfig?: GmailNewMessageEventConfig,
): GmailNewMessageEventConfig {
  const baseMatch = baseConfig?.match;
  const threadId = formTextValue(form, "threadId");
  const match: GmailMatchRules = {};
  for (const field of GMAIL_TEXT_FIELD_NAMES) {
    const existing = baseMatch?.[field];
    const contains = formTextValue(form, `${field}Contains`);
    const containsAny = formTextValues(form, `${field}ContainsAny`);
    const doesNotContain = formTextValue(form, `${field}DoesNotContain`);
    const matcher: GmailTextMatcher = {};
    if (existing?.doesNotContainAny) {
      matcher.doesNotContainAny = existing.doesNotContainAny;
    }
    if (contains) {
      matcher.contains = contains;
    }
    if (containsAny) {
      matcher.containsAny = [...containsAny];
    }
    if (doesNotContain) {
      matcher.doesNotContain = doesNotContain;
    }
    if (Object.keys(matcher).length > 0) {
      match[field] = matcher;
    }
  }
  return {
    provider: "gmail",
    event: "new_message",
    ...(threadId ? { threadId } : {}),
    ...(Object.keys(match).length > 0 ? { match } : {}),
  };
}

export function buildGmailLabelAppliedEventConfig(
  form: FormData,
): GmailLabelAppliedEventConfig | null {
  const labelName = formTextValue(form, "labelName");
  if (!labelName) {
    return null;
  }
  return {
    provider: "gmail",
    event: "label_applied",
    labelName,
  };
}

export function chatRunFinishedStatusLabel(
  status: ChatRunFinishedRunStatus,
): string {
  return i18n.t(($) => {
    return status === "completed"
      ? $.workflows.automations.chat.statusCompleted
      : status === "failed"
        ? $.workflows.automations.chat.statusFailed
        : $.workflows.automations.chat.statusCancelled;
  });
}

function chatRunFinishedAutomationSummary(
  config: ChatRunFinishedEventConfig,
): string {
  const statusText = config.runStatuses
    ? config.runStatuses.map(chatRunFinishedStatusLabel).join(", ")
    : i18n.t(($) => {
        return $.workflows.automations.chat.anyStatus;
      });
  return config.outputPattern
    ? `${statusText} · ${quote(config.outputPattern)}`
    : statusText;
}

export function quote(value: string): string {
  return `"${value}"`;
}

function textMatcherParts(
  field: string,
  matcher: GmailTextMatcher,
  chat: boolean,
  inbox?: string,
): readonly string[] {
  // Matching is case-insensitive. Keep the operator visible even when the
  // condition uses the exact address already shown by the inbox control.
  const display = (value: string) => {
    return inbox && value.toLowerCase() === inbox.toLowerCase()
      ? i18n.t(($) => {
          return $.chat.gmailTrigger.inboxAddress;
        })
      : quote(value);
  };
  const specs: readonly (readonly [
    "contains" | "containsAny" | "doesNotContain" | "doesNotContainAny",
    string | undefined,
    boolean,
  ])[] = [
    [
      "contains",
      matcher.contains ? display(matcher.contains) : undefined,
      false,
    ],
    [
      "containsAny",
      matcher.containsAny
        ? matcher.containsAny.map(display).join(", ")
        : undefined,
      true,
    ],
    [
      "doesNotContain",
      matcher.doesNotContain ? display(matcher.doesNotContain) : undefined,
      false,
    ],
    [
      "doesNotContainAny",
      matcher.doesNotContainAny
        ? matcher.doesNotContainAny.map(display).join(", ")
        : undefined,
      true,
    ],
  ];
  return specs.flatMap(([op, value, multi]) => {
    if (!value) {
      return [];
    }
    return [
      i18n.t(
        ($) => {
          return chat
            ? op === "contains"
              ? $.chat.automations.matchSummary.contains
              : op === "containsAny"
                ? $.chat.automations.matchSummary.containsAny
                : op === "doesNotContain"
                  ? $.chat.automations.matchSummary.doesNotContain
                  : $.chat.automations.matchSummary.doesNotContainAny
            : op === "contains"
              ? $.workflows.automations.gmail.summary.contains
              : op === "containsAny"
                ? $.workflows.automations.gmail.summary.containsAny
                : op === "doesNotContain"
                  ? $.workflows.automations.gmail.summary.doesNotContain
                  : $.workflows.automations.gmail.summary.doesNotContainAny;
        },
        chat && multi ? { field, values: value } : { field, value },
      ),
    ];
  });
}

export function formatGmailMatchSummary(
  config: GmailNewMessageEventConfig,
  chat: boolean,
  review?: { readonly inbox?: string },
): string {
  const parts: string[] = [];
  if (config.threadId) {
    parts.push(
      i18n.t(
        ($) => {
          return chat
            ? $.chat.automations.matchSummary.threadIdIs
            : $.workflows.automations.gmail.summary.threadId;
        },
        { value: quote(config.threadId) },
      ),
    );
  }
  if (config.match) {
    for (const fieldName of GMAIL_TEXT_FIELD_NAMES) {
      const matcher = config.match[fieldName];
      if (matcher) {
        const label = gmailTextFieldLabel(fieldName, chat);
        const field = chat ? label : label.toLocaleLowerCase(currentLocale());
        const inbox =
          fieldName === "to" || fieldName === "cc" ? review?.inbox : undefined;
        parts.push(...textMatcherParts(field, matcher, chat, inbox));
      }
    }
  }
  return parts.length > 0
    ? parts.join(review ? "\n" : "; ")
    : i18n.t(($) => {
        return chat
          ? $.chat.automations.matchSummary.allInboundMessages
          : $.workflows.automations.gmail.allInboundMessages;
      });
}

export type GithubWorkflowAutomationSummary = Extract<
  WorkflowAutomationSummary,
  {
    readonly kind: "event";
    readonly eventType:
      | "github-deployment-status-created"
      | "github-issue-comment-created"
      | "github-pull-request"
      | "github-pull-request-review-submitted"
      | "github-workflow-job-completed"
      | "github-workflow-run-completed";
  }
>;

export function isGithubWorkflowAutomation(
  automation: WorkflowAutomationSummary,
): automation is GithubWorkflowAutomationSummary {
  return (
    automation.kind === "event" &&
    (automation.eventType === "github-deployment-status-created" ||
      automation.eventType === "github-issue-comment-created" ||
      automation.eventType === "github-pull-request" ||
      automation.eventType === "github-pull-request-review-submitted" ||
      automation.eventType === "github-workflow-job-completed" ||
      automation.eventType === "github-workflow-run-completed")
  );
}

type WorkflowEventType = Extract<
  WorkflowAutomationSummary,
  { kind: "event" }
>["eventType"];

export function workflowEventTitle(eventType: WorkflowEventType): string {
  return i18n.t(($) => {
    return eventType === "chat-run-finished"
      ? $.workflows.automations.chat.runFinishedTitle
      : eventType === "gmail-label-applied"
        ? $.workflows.automations.gmail.labelAppliedTitle
        : eventType === "gmail-new-message"
          ? $.workflows.automations.gmail.newMessageTitle
          : eventType === "github-pull-request"
            ? $.workflows.automations.github.pullRequestTitle
            : eventType === "github-workflow-job-completed"
              ? $.workflows.automations.github.workflowJobTitle
              : eventType === "github-pull-request-review-submitted"
                ? $.workflows.automations.github.reviewTitle
                : eventType === "github-deployment-status-created"
                  ? $.workflows.automations.github.deploymentStatusTitle
                  : eventType === "github-issue-comment-created"
                    ? $.workflows.automations.github.issueCommentTitle
                    : eventType === "github-workflow-run-completed"
                      ? $.workflows.automations.github.workflowRunTitle
                      : eventType === "google-calendar-event-created"
                        ? $.workflows.automations.calendar.createdTitle
                        : eventType === "google-calendar-event-updated"
                          ? $.workflows.automations.calendar.updatedTitle
                          : eventType === "google-calendar-event-cancelled"
                            ? $.workflows.automations.calendar.cancelledTitle
                            : eventType === "google-forms-response-submitted"
                              ? $.workflows.automations.forms
                                  .responseSubmittedTitle
                              : eventType === "google-meet-transcript-generated"
                                ? $.workflows.automations.meet
                                    .transcriptReadyTitle
                                : eventType === "notion-child-page-created"
                                  ? $.workflows.automations.notion
                                      .childPageTitle
                                  : eventType === "notion-database-item-created"
                                    ? $.workflows.automations.notion
                                        .databaseItemTitle
                                    : eventType ===
                                        "notion-page-content-updated"
                                      ? $.workflows.automations.notion
                                          .contentUpdatedTitle
                                      : $.workflows.automations.common
                                          .webhookAutomation;
  });
}

export function workflowAutomationMatchSummary(
  automation: WorkflowAutomationSummary | ChatThreadWorkflowAutomation,
  surface: "chat" | "workflow",
): string | null {
  if (automation.kind !== "event") {
    return null;
  }
  const chat = surface === "chat";
  if (automation.eventType === "chat-run-finished") {
    return chat
      ? null
      : chatRunFinishedAutomationSummary(automation.eventConfig);
  }
  if (automation.eventType === "gmail-label-applied") {
    const label = quote(automation.eventConfig.labelName);
    return i18n.t(
      ($) => {
        return chat
          ? $.chat.automations.matchSummary.label
          : $.workflows.automations.gmail.labelSummary;
      },
      chat ? { value: label } : { label },
    );
  }
  if (automation.eventType === "gmail-new-message") {
    return formatGmailMatchSummary(automation.eventConfig, chat);
  }
  if (
    automation.eventType === "google-calendar-event-created" ||
    automation.eventType === "google-calendar-event-updated" ||
    automation.eventType === "google-calendar-event-cancelled"
  ) {
    const calendar = quote(automation.eventConfig.calendarId);
    return i18n.t(
      ($) => {
        return chat
          ? $.chat.automations.matchSummary.calendar
          : $.workflows.automations.calendar.summary;
      },
      chat ? { value: calendar } : { calendar },
    );
  }
  if (automation.eventType === "google-meet-transcript-generated") {
    return i18n.t(($) => {
      return chat
        ? $.chat.automations.matchSummary.meetingsYouOrganize
        : $.workflows.automations.meet.summary;
    });
  }
  return notionMatchSummary(automation, chat);
}

function notionMatchSummary(
  automation: Extract<
    WorkflowAutomationSummary | ChatThreadWorkflowAutomation,
    { kind: "event" }
  >,
  chat: boolean,
): string | null {
  const target: {
    readonly kind: "parentPage" | "page" | "database";
    readonly title: string | null | undefined;
  } | null =
    automation.eventType === "notion-child-page-created"
      ? { kind: "parentPage", title: automation.eventConfig.parentPage.title }
      : automation.eventType === "notion-database-item-created"
        ? { kind: "database", title: automation.eventConfig.dataSource.title }
        : automation.eventType === "notion-page-content-updated"
          ? automation.eventConfig.scope.type === "page"
            ? { kind: "page", title: automation.eventConfig.scope.page.title }
            : {
                kind: "database",
                title: automation.eventConfig.scope.dataSource.title,
              }
          : null;
  if (!target) {
    return null;
  }
  if (target.title) {
    const quoted = quote(target.title);
    return i18n.t(
      ($) => {
        return chat
          ? target.kind === "parentPage"
            ? $.chat.automations.matchSummary.parentPage
            : target.kind === "page"
              ? $.chat.automations.matchSummary.page
              : $.chat.automations.matchSummary.database
          : target.kind === "parentPage"
            ? $.workflows.automations.notion.parentPageSummary
            : target.kind === "page"
              ? $.workflows.automations.notion.pageSummary
              : $.workflows.automations.notion.databaseSummary;
      },
      chat ? { value: quoted } : { title: quoted },
    );
  }
  return i18n.t(($) => {
    return chat
      ? target.kind === "parentPage"
        ? $.chat.automations.matchSummary.configuredParentPage
        : target.kind === "page"
          ? $.chat.automations.matchSummary.configuredPage
          : $.chat.automations.matchSummary.configuredDatabase
      : target.kind === "parentPage"
        ? $.workflows.automations.notion.configuredParentPage
        : target.kind === "page"
          ? $.workflows.automations.notion.configuredPage
          : $.workflows.automations.notion.configuredDatabase;
  });
}

export function gmailMatcherDefaultValue(
  config: GmailNewMessageEventConfig,
  field: GmailTextField,
  key: "contains" | "containsAny" | "doesNotContain",
): string {
  const value = config.match?.[field]?.[key];
  return Array.isArray(value) ? value.join(", ") : (value ?? "");
}

export function WorkflowIntervalField({
  label,
  disabled,
  defaultIntervalSeconds = 15 * 60,
}: {
  readonly label: string;
  readonly disabled: boolean;
  readonly defaultIntervalSeconds?: number;
}) {
  const intervalItems = getWorkflowIntervalSecondOptions(
    defaultIntervalSeconds,
  ).map((seconds) => {
    return {
      value: String(seconds),
      label: formatWorkflowIntervalSeconds(seconds),
    };
  });
  return (
    <WorkflowSelect
      items={intervalItems}
      label={label}
      name="intervalSeconds"
      defaultValue={String(defaultIntervalSeconds)}
      disabled={disabled}
    />
  );
}

export function readIntervalSchedule(form: FormData): WorkflowSchedule | null {
  const intervalSeconds = Number(form.get("intervalSeconds"));
  return Number.isInteger(intervalSeconds) && intervalSeconds > 0
    ? { type: "loop", intervalSeconds }
    : null;
}

export function readOnceSchedule(
  form: FormData,
  timezone: string,
): WorkflowSchedule | null {
  const rawTime = String(form.get("atTime") ?? "");
  if (!rawTime) {
    return null;
  }
  const atTime = new Date(rawTime);
  return Number.isNaN(atTime.getTime())
    ? null
    : {
        type: "once",
        atTime: atTime.toISOString(),
        timezone,
      };
}

export function localDateTimeInputValue(value: string): string {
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
