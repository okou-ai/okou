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
} from "@okouai/api-contracts/contracts/workflows";

import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "@okouai/ui";
import { currentLocale, i18n } from "../../i18n/index.ts";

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

export function formatWorkflowIntervalSeconds(seconds: number): string {
  if (seconds % 3600 === 0) {
    const hours = seconds / 3600;
    return i18n.t(
      ($) => {
        return $.workflows.automations.duration.hour;
      },
      { count: hours },
    );
  }
  if (seconds % 60 === 0) {
    const minutes = seconds / 60;
    return i18n.t(
      ($) => {
        return $.workflows.automations.duration.minute;
      },
      { count: minutes },
    );
  }
  return i18n.t(
    ($) => {
      return $.workflows.automations.duration.second;
    },
    { count: seconds },
  );
}

export function automationKindLabel(
  automation: WorkflowAutomationSummary,
): string {
  if (automation.kind === "schedule") {
    return i18n.t(($) => {
      return $.workflows.automations.common.scheduleAutomation;
    });
  }
  return automation.eventType === "webhook-received"
    ? i18n.t(($) => {
        return $.workflows.automations.common.webhookAutomation;
      })
    : i18n.t(($) => {
        return $.workflows.automations.common.eventAutomation;
      });
}

export function githubAutomationFilterValueLabel(
  value:
    | GithubDeploymentState
    | GithubPullRequestReviewState
    | GithubWorkflowRunConclusion,
): string {
  switch (value) {
    case "success": {
      return i18n.t(($) => {
        return $.workflows.automations.github.option.success;
      });
    }
    case "failure": {
      return i18n.t(($) => {
        return $.workflows.automations.github.option.failure;
      });
    }
    case "cancelled": {
      return i18n.t(($) => {
        return $.workflows.automations.github.option.cancelled;
      });
    }
    case "timed_out": {
      return i18n.t(($) => {
        return $.workflows.automations.github.option.timedOut;
      });
    }
    case "action_required": {
      return i18n.t(($) => {
        return $.workflows.automations.github.option.actionRequired;
      });
    }
    case "neutral": {
      return i18n.t(($) => {
        return $.workflows.automations.github.option.neutral;
      });
    }
    case "skipped": {
      return i18n.t(($) => {
        return $.workflows.automations.github.option.skipped;
      });
    }
    case "stale": {
      return i18n.t(($) => {
        return $.workflows.automations.github.option.stale;
      });
    }
    case "startup_failure": {
      return i18n.t(($) => {
        return $.workflows.automations.github.option.startupFailure;
      });
    }
    case "approved": {
      return i18n.t(($) => {
        return $.workflows.automations.github.option.approved;
      });
    }
    case "changes_requested": {
      return i18n.t(($) => {
        return $.workflows.automations.github.option.changesRequested;
      });
    }
    case "commented": {
      return i18n.t(($) => {
        return $.workflows.automations.github.option.commented;
      });
    }
    case "error": {
      return i18n.t(($) => {
        return $.workflows.automations.github.option.error;
      });
    }
    case "pending": {
      return i18n.t(($) => {
        return $.workflows.automations.github.option.pending;
      });
    }
    case "in_progress": {
      return i18n.t(($) => {
        return $.workflows.automations.github.option.inProgress;
      });
    }
    case "queued": {
      return i18n.t(($) => {
        return $.workflows.automations.github.option.queued;
      });
    }
    case "waiting": {
      return i18n.t(($) => {
        return $.workflows.automations.github.option.waiting;
      });
    }
    case "inactive": {
      return i18n.t(($) => {
        return $.workflows.automations.github.option.inactive;
      });
    }
  }
}

type GmailMatchRules = NonNullable<GmailNewMessageEventConfig["match"]>;
type GmailTextMatcher = NonNullable<GmailMatchRules["from"]>;
type GmailTextField = "from" | "subject" | "body" | "to" | "cc";

export const GMAIL_TEXT_FIELDS: readonly {
  readonly field: GmailTextField;
  readonly label: string;
  readonly chatLabel: string;
}[] = [
  {
    field: "from",
    get chatLabel() {
      return i18n.t(($) => {
        return $.chat.automations.gmail.from;
      });
    },
    get label() {
      return i18n.t(($) => {
        return $.workflows.automations.gmail.field.from;
      });
    },
  },
  {
    field: "subject",
    get chatLabel() {
      return i18n.t(($) => {
        return $.chat.automations.gmail.subject;
      });
    },
    get label() {
      return i18n.t(($) => {
        return $.workflows.automations.gmail.field.subject;
      });
    },
  },
  {
    field: "body",
    get chatLabel() {
      return i18n.t(($) => {
        return $.chat.automations.gmail.body;
      });
    },
    get label() {
      return i18n.t(($) => {
        return $.workflows.automations.gmail.field.body;
      });
    },
  },
  {
    field: "to",
    get chatLabel() {
      return i18n.t(($) => {
        return $.chat.automations.gmail.to;
      });
    },
    get label() {
      return i18n.t(($) => {
        return $.workflows.automations.gmail.field.to;
      });
    },
  },
  {
    field: "cc",
    get chatLabel() {
      return i18n.t(($) => {
        return $.chat.automations.gmail.cc;
      });
    },
    get label() {
      return i18n.t(($) => {
        return $.workflows.automations.gmail.field.cc;
      });
    },
  },
];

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
  for (const { field } of GMAIL_TEXT_FIELDS) {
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
  switch (status) {
    case "completed": {
      return i18n.t(($) => {
        return $.workflows.automations.chat.statusCompleted;
      });
    }
    case "failed": {
      return i18n.t(($) => {
        return $.workflows.automations.chat.statusFailed;
      });
    }
    case "cancelled": {
      return i18n.t(($) => {
        return $.workflows.automations.chat.statusCancelled;
      });
    }
  }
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

function quote(value: string): string {
  return `"${value}"`;
}

function quoteList(values: readonly string[]): string {
  return values.map(quote).join(", ");
}

function textMatcherParts(
  field: string,
  matcher: GmailTextMatcher,
  chat: boolean,
) {
  const parts: string[] = [];
  if (matcher.contains) {
    parts.push(
      i18n.t(
        ($) => {
          return chat
            ? $.chat.automations.matchSummary.contains
            : $.workflows.automations.gmail.summary.contains;
        },
        { field, value: quote(matcher.contains) },
      ),
    );
  }
  if (matcher.containsAny) {
    const value = quoteList(matcher.containsAny);
    parts.push(
      i18n.t(
        ($) => {
          return chat
            ? $.chat.automations.matchSummary.containsAny
            : $.workflows.automations.gmail.summary.containsAny;
        },
        chat ? { field, values: value } : { field, value },
      ),
    );
  }
  if (matcher.doesNotContain) {
    parts.push(
      i18n.t(
        ($) => {
          return chat
            ? $.chat.automations.matchSummary.doesNotContain
            : $.workflows.automations.gmail.summary.doesNotContain;
        },
        { field, value: quote(matcher.doesNotContain) },
      ),
    );
  }
  if (matcher.doesNotContainAny) {
    const value = quoteList(matcher.doesNotContainAny);
    parts.push(
      i18n.t(
        ($) => {
          return chat
            ? $.chat.automations.matchSummary.doesNotContainAny
            : $.workflows.automations.gmail.summary.doesNotContainAny;
        },
        chat ? { field, values: value } : { field, value },
      ),
    );
  }
  return parts;
}

function formatGmailMatchSummary(
  config: GmailNewMessageEventConfig,
  chat: boolean,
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
    for (const option of GMAIL_TEXT_FIELDS) {
      const matcher = config.match[option.field];
      if (matcher) {
        const field = chat
          ? option.chatLabel
          : option.label.toLocaleLowerCase(currentLocale());
        parts.push(...textMatcherParts(field, matcher, chat));
      }
    }
  }
  return parts.length > 0
    ? parts.join("; ")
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

export function workflowEventTitle(
  eventType: Extract<WorkflowAutomationSummary, { kind: "event" }>["eventType"],
): string {
  if (eventType === "chat-run-finished") {
    return i18n.t(($) => {
      return $.workflows.automations.chat.runFinishedTitle;
    });
  }
  if (eventType === "gmail-label-applied") {
    return i18n.t(($) => {
      return $.workflows.automations.gmail.labelAppliedTitle;
    });
  }
  if (eventType === "gmail-new-message") {
    return i18n.t(($) => {
      return $.workflows.automations.gmail.newMessageTitle;
    });
  }
  if (eventType === "github-pull-request") {
    return i18n.t(($) => {
      return $.workflows.automations.github.pullRequestTitle;
    });
  }
  if (eventType === "github-workflow-job-completed") {
    return i18n.t(($) => {
      return $.workflows.automations.github.workflowJobTitle;
    });
  }
  if (eventType === "github-pull-request-review-submitted") {
    return i18n.t(($) => {
      return $.workflows.automations.github.reviewTitle;
    });
  }
  if (eventType === "github-deployment-status-created") {
    return i18n.t(($) => {
      return $.workflows.automations.github.deploymentStatusTitle;
    });
  }
  if (eventType === "github-issue-comment-created") {
    return i18n.t(($) => {
      return $.workflows.automations.github.issueCommentTitle;
    });
  }
  if (eventType === "github-workflow-run-completed") {
    return i18n.t(($) => {
      return $.workflows.automations.github.workflowRunTitle;
    });
  }
  if (eventType === "google-calendar-event-created") {
    return i18n.t(($) => {
      return $.workflows.automations.calendar.createdTitle;
    });
  }
  if (eventType === "google-calendar-event-updated") {
    return i18n.t(($) => {
      return $.workflows.automations.calendar.updatedTitle;
    });
  }
  if (eventType === "google-calendar-event-cancelled") {
    return i18n.t(($) => {
      return $.workflows.automations.calendar.cancelledTitle;
    });
  }
  if (eventType === "google-forms-response-submitted") {
    return i18n.t(($) => {
      return $.workflows.automations.forms.responseSubmittedTitle;
    });
  }
  if (eventType === "google-meet-transcript-generated") {
    return i18n.t(($) => {
      return $.workflows.automations.meet.transcriptReadyTitle;
    });
  }
  if (eventType === "notion-child-page-created") {
    return i18n.t(($) => {
      return $.workflows.automations.notion.childPageTitle;
    });
  }
  if (eventType === "notion-database-item-created") {
    return i18n.t(($) => {
      return $.workflows.automations.notion.databaseItemTitle;
    });
  }
  if (eventType === "notion-page-content-updated") {
    return i18n.t(($) => {
      return $.workflows.automations.notion.contentUpdatedTitle;
    });
  }
  return i18n.t(($) => {
    return $.workflows.automations.common.webhookAutomation;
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
  if (automation.eventType === "notion-child-page-created") {
    const title = automation.eventConfig.parentPage.title;
    return title
      ? i18n.t(
          ($) => {
            return chat
              ? $.chat.automations.matchSummary.parentPage
              : $.workflows.automations.notion.parentPageSummary;
          },
          chat ? { value: quote(title) } : { title: quote(title) },
        )
      : i18n.t(($) => {
          return chat
            ? $.chat.automations.matchSummary.configuredParentPage
            : $.workflows.automations.notion.configuredParentPage;
        });
  }
  const scope =
    automation.eventType === "notion-database-item-created"
      ? automation.eventConfig
      : automation.eventType === "notion-page-content-updated"
        ? automation.eventConfig.scope
        : null;
  if (!scope) {
    return null;
  }
  if ("page" in scope) {
    const title = scope.page.title;
    return title
      ? i18n.t(
          ($) => {
            return chat
              ? $.chat.automations.matchSummary.page
              : $.workflows.automations.notion.pageSummary;
          },
          chat ? { value: quote(title) } : { title: quote(title) },
        )
      : i18n.t(($) => {
          return chat
            ? $.chat.automations.matchSummary.configuredPage
            : $.workflows.automations.notion.configuredPage;
        });
  }
  const title = scope.dataSource.title;
  return title
    ? i18n.t(
        ($) => {
          return chat
            ? $.chat.automations.matchSummary.database
            : $.workflows.automations.notion.databaseSummary;
        },
        chat ? { value: quote(title) } : { title: quote(title) },
      )
    : i18n.t(($) => {
        return chat
          ? $.chat.automations.matchSummary.configuredDatabase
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
    <label className="flex flex-col gap-1 text-xs text-muted-foreground">
      {label}
      <Select
        items={intervalItems}
        name="intervalSeconds"
        defaultValue={String(defaultIntervalSeconds)}
        disabled={disabled}
      >
        <SelectTrigger className="h-9 w-full" aria-label={label}>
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
