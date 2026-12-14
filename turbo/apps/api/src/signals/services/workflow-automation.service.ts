import { isLegacyProactiveWorkflow } from "./proactive-workflow-definitions";
import { projectCommittedChatThreadSearch$ } from "./chat-event-publication.service";
import { revokeDeletedWorkflowAutomationInputs$ } from "./workflow-automation-queue-revocation.service";
import { db$, writeDb$, type Db } from "../external/db";
import { reconcileAutomationEventWatches$ } from "./automation-event-watch-lifecycle.service";
import {
  hasEnabledGmailConsumer$,
  resolveGmailLabelForUser$,
  ensureGmailWatchForUser$,
} from "./gmail-automation-watch.service";
import {
  readGoogleFormsActivationAccount$,
  prepareGoogleFormsResponseEventConfigForPersist$,
  ensureGoogleFormsWatchForUser$,
  reprojectGoogleFormsAutomationOwnership$,
  hasEnabledGoogleFormsConsumer$,
} from "./google-forms-automation-watch.service";
import { ensureGoogleMeetTranscriptGeneratedSubscriptionForUser$ } from "./google-meet-automation-watch.service";
import {
  prepareNotionChildPageEventConfigForPersist$,
  prepareNotionDatabaseItemEventConfigForPersist$,
  prepareNotionPageContentUpdatedEventConfigForPersist$,
  validateNotionEventConfigForConnector$,
} from "./notion-automation-preparation.service";
import { builtInWorkflow, builtinCronBindings } from "./builtin-workflows";
import { waitUntil } from "../context/wait-until";
import {
  workflowAutomationSnapshot,
  workflowAutomationSnapshotColumns,
} from "./workflow-automation-snapshot";
import { githubInstallations } from "@okouai/db/schema/github-installation";
import type { ZodType } from "zod";
import { randomUUID } from "node:crypto";
import {
  chatThreadEventInsertPlan,
  chatThreadServiceTierFromCodex,
} from "./chat-thread-event.service";

import {
  automationEventTypeSchema,
  chatRunFinishedEventConfigSchema,
  githubDeploymentStatusCreatedEventConfigSchema,
  githubIssueCommentCreatedEventConfigSchema,
  githubPullRequestEventConfigSchema,
  githubPullRequestReviewSubmittedEventConfigSchema,
  githubWorkflowJobCompletedEventConfigSchema,
  githubWorkflowRunCompletedEventConfigSchema,
  gmailLabelAppliedEventConfigSchema,
  gmailNewMessageEventConfigSchema,
  googleCalendarEventCancelledEventConfigSchema,
  googleCalendarEventCreatedEventConfigSchema,
  googleCalendarEventUpdatedEventConfigSchema,
  googleFormsResponseSubmittedEventConfigSchema,
  googleMeetTranscriptGeneratedEventConfigSchema,
  notionChildPageCreatedEventConfigSchema,
  notionDatabaseItemCreatedEventConfigSchema,
  notionPageContentUpdatedEventConfigSchema,
  webhookReceivedEventConfigSchema,
  type ChatThreadWorkflowAutomation,
  type GithubAutomationEventConfig,
  type GmailAutomationEventConfig,
  type GoogleCalendarAutomationEventConfig,
  type GoogleCalendarWatchActionRequiredReason,
  type GoogleFormsResponseSubmittedEventConfig,
  type NotionAutomationEventConfig,
  type WorkflowAutomationCreateRequest,
  type WorkflowAutomationEventType,
  type WorkflowAutomationsListEntry,
  type WorkflowAutomationSummary,
  type WorkflowSchedule,
  type WorkflowWebhookSecretResponse,
} from "@okouai/api-contracts/contracts/workflows";
import { parseScheduledAtTime } from "@okouai/core/timezone";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import {
  chatThreadEvents,
  chatThreadEventSequences,
} from "@okouai/db/schema/chat-thread-event";
import { googleCalendarWatchStates } from "@okouai/db/schema/google-calendar-event";
import { googleFormsAutomationCursors } from "@okouai/db/schema/google-forms-event";
import { orgMembersMetadata } from "@okouai/db/runtime/org-members-metadata";
import { notionWorkflowPendingEvents } from "@okouai/db/schema/notion-event";
import {
  workflows,
  workflowUserAutomationThreads,
  workflowWebhookAutomations,
  type WorkflowAutomationEventConfig,
  type WorkflowScheduleType,
} from "@okouai/db/schema/workflow";
import { workflowAutomations } from "@okouai/db/runtime/workflow-automation";
import { command, type Command, type Setter } from "ccstate";
import {
  and,
  asc,
  count,
  eq,
  gte,
  exists,
  notExists,
  getTableColumns,
  inArray,
  isNotNull,
  isNull,
  or,
  sql,
} from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import {
  pgBooleanDecoder,
  pgNullDecoder,
} from "../../lib/db-structured-result";
import { isForeignKeyViolation } from "../../lib/pg-errors";
import { nowDate } from "../../lib/time";
import { publishChatThreadAutomationsChangedSafely } from "../external/realtime";
import {
  bestEffort,
  isValidTimeZone,
  onRejection,
  safeSync,
  settle,
} from "../utils";
import { workflowAutomationColumns } from "./autonomy-budget-schema.service";
import {
  parseGithubWebhookAutomationConfig,
  type GithubAutomationEventType,
} from "./github-webhook-automation-config";
import { gmailSelectedAccountCondition } from "./gmail-automation-account.service";
import {
  type StagedGoogleCalendarWatchTarget,
  normalizeGoogleCalendarIdForConnector$,
  reconcileGoogleCalendarWatchTarget$,
  releaseStagedGoogleCalendarWatchTarget$,
  ensureGoogleCalendarWatchForUser$,
  hasEnabledGoogleCalendarConsumer$,
  stageGoogleCalendarWatchTargetForReconfiguration$,
} from "./google-calendar-automation-watch.service";
import { workflowAutomationToggleCondition } from "./workflow-automation-write-condition";
import { notionConfigWithConnectorId } from "./notion-automation-account.service";
import { readWorkflowAutomationConnectorAccount$ } from "./workflow-automation-account.service";
import {
  OFFICIAL_WORKFLOW_AUTOMATION_READ_ONLY_MESSAGE,
  OFFICIAL_AUTOMATION_CHANGED_MESSAGE,
} from "./official-workflow-constants";
import { loadOrgPlanCapabilities$ } from "./org-plan-entitlement-read.service";
import { orgPlanEntitlements } from "@okouai/db/runtime/org-plan-entitlement";
import { orgMetadata } from "@okouai/db/schema/org-metadata";
import {
  prepareChatThreadInsert,
  createdChatThreadFromRow,
} from "./chat-thread-create.service";
import { calculateNextRun } from "./time-automation";
import {
  workflowAutomationAccountConnectorSlug,
  type WorkflowAutomationAccountConnectorSlug,
} from "./workflow-automation-account-classification.service";
import {
  loadVisibleWorkflowById$,
  workflowSummary,
  type WorkflowMember,
} from "./workflow-data.service";
import {
  userWorkflowCondition,
  visibleWorkflowCondition,
} from "./workflow-visibility";
import {
  type WorkflowThreadPreparation,
  loadWorkflowUserAutomationThreadId$,
  workflowUserAutomationThreadOwnerCondition,
  preparedWorkflowThreadValues,
  workflowThreadInsertFromBindingSql,
  prepareWorkflowUserAutomationThread$,
} from "./workflow-user-automation-thread.service";
import {
  workflowWebhookSummaryFields,
  defaultWebhookReceivedEventConfig,
  encryptWorkflowWebhookSecret,
  encryptWorkflowWebhookToken,
  hashWorkflowWebhookToken,
  mintWorkflowWebhookSecret,
  mintWorkflowWebhookToken,
  buildWorkflowWebhookSummaryFields$,
  revealWorkflowWebhookSecretFields$,
} from "./workflow-webhook-automation-config.service";

type AutomationRow = typeof workflowAutomations.$inferSelect;
type WorkflowRow = typeof workflows.$inferSelect;

class GoogleFormsAccountSelectionChangedError extends Error {
  constructor() {
    super("Google Forms account selection changed during persistence");
    this.name = "GoogleFormsAccountSelectionChangedError";
  }
}

type GmailAutomationEventType = Extract<
  WorkflowAutomationEventType,
  "gmail-new-message" | "gmail-label-applied"
>;
type GoogleCalendarAutomationEventType = Extract<
  WorkflowAutomationEventType,
  | "google-calendar-event-created"
  | "google-calendar-event-updated"
  | "google-calendar-event-cancelled"
>;
type GoogleMeetAutomationEventType = Extract<
  WorkflowAutomationEventType,
  "google-meet-transcript-generated"
>;
type GoogleFormsAutomationEventType = Extract<
  WorkflowAutomationEventType,
  "google-forms-response-submitted"
>;
type NotionAutomationEventType = Extract<
  WorkflowAutomationEventType,
  | "notion-child-page-created"
  | "notion-database-item-created"
  | "notion-page-content-updated"
>;
/**
 * Outcome of an automation mutation, mapped to an HTTP response by the route layer.
 */
export type AutomationResult =
  | {
      readonly kind: "ok";
      readonly summary: WorkflowAutomationSummary;
    }
  | {
      readonly kind: "deleted";
    }
  | {
      readonly kind: "not-found";
    }
  | {
      readonly kind: "forbidden";
      readonly message: string;
    }
  | {
      readonly kind: "conflict";
      readonly message: string;
    }
  | {
      readonly kind: "team-required";
      readonly message: string;
    }
  | {
      readonly kind: "bad-request";
      readonly message: string;
    }
  | {
      readonly kind: "gmail-label-not-found";
    };

function workflowWebhookTeamRequiredResult(): {
  readonly kind: "team-required";
  readonly message: string;
} {
  return {
    kind: "team-required",
    message: "Webhook automations require a Team workspace",
  };
}
type AutomationActionFailure = Exclude<
  AutomationResult,
  | {
      readonly kind: "ok";
    }
  | {
      readonly kind: "deleted";
    }
>;
export type WorkflowAutomationRunNowResult =
  | {
      readonly kind: "enqueued";
      readonly chatThreadId: string;
    }
  | AutomationActionFailure;

interface CreateEventAutomationWorkflowContext {
  readonly threadPreparation: WorkflowThreadPreparation;
  readonly workflowId: string;
  readonly workflowTitle: string;
  readonly automationId?: string;
}

interface ScheduleColumns {
  readonly scheduleType: WorkflowScheduleType;
  readonly cronExpression: string | null;
  readonly intervalSeconds: number | null;
  readonly atTime: Date | null;
  readonly timezone: string;
}
function parseOnceAtTime(
  schedule: Extract<
    WorkflowSchedule,
    {
      type: "once";
    }
  >,
): Date {
  const result = parseScheduledAtTime(schedule.atTime, schedule.timezone);
  if (!result.ok) {
    throw new Error(result.message);
  }
  return result.date;
}

function scheduleToColumns(schedule: WorkflowSchedule): ScheduleColumns {
  if (schedule.type === "cron") {
    return {
      scheduleType: "cron",
      cronExpression: schedule.cronExpression,
      intervalSeconds: null,
      atTime: null,
      timezone: schedule.timezone,
    };
  }
  if (schedule.type === "once") {
    return {
      scheduleType: "once",
      cronExpression: null,
      intervalSeconds: null,
      atTime: parseOnceAtTime(schedule),
      timezone: schedule.timezone,
    };
  }
  return {
    scheduleType: "loop",
    cronExpression: null,
    intervalSeconds: schedule.intervalSeconds,
    atTime: null,
    timezone: "UTC",
  };
}

/**
 * Validate the schedule against the current time. Returns an error message, or
 * null when the schedule is valid. `intervalSeconds` is already constrained to
 * a positive integer by the contract.
 */
function validateSchedule(
  schedule: WorkflowSchedule,
  now: Date,
): string | null {
  if (schedule.type === "loop") {
    return null;
  }
  if (!isValidTimeZone(schedule.timezone)) {
    return `Invalid timezone: ${schedule.timezone}`;
  }
  if (schedule.type === "once") {
    const atTime = parseScheduledAtTime(schedule.atTime, schedule.timezone);
    if (!atTime.ok) {
      return atTime.message;
    }
    if (atTime.date.getTime() <= now.getTime()) {
      return "Schedule atTime must be in the future";
    }
    return null;
  }
  const next = safeSync(() => {
    return calculateNextRun(schedule.cronExpression, schedule.timezone, now);
  });
  if ("error" in next) {
    return `Invalid cron expression: ${schedule.cronExpression}`;
  }
  if (next.ok === null) {
    return `Cron expression has no future occurrences: ${schedule.cronExpression}`;
  }
  return null;
}

/**
 * First/next fire time for a newly created or (re-)enabled automation. A disabled
 * automation is not scheduled. The poller advances cron/loop recurrence after each
 * run; this only seeds the first run.
 */
function resolveNextRunAt(
  schedule: WorkflowSchedule,
  enabled: boolean,
  now: Date,
  lastRunAt: Date | null = null,
): Date | null {
  if (!enabled) {
    return null;
  }
  if (schedule.type === "cron") {
    return calculateNextRun(schedule.cronExpression, schedule.timezone, now);
  }
  if (schedule.type === "once") {
    return parseOnceAtTime(schedule);
  }
  return resolveLoopNextRunAt(schedule.intervalSeconds, now, lastRunAt);
}

function resolveLoopNextRunAt(
  intervalSeconds: number,
  now: Date,
  lastRunAt: Date | null,
): Date {
  if (!lastRunAt) {
    return now;
  }
  const nextFromLastRun = new Date(
    lastRunAt.getTime() + intervalSeconds * 1000,
  );
  return nextFromLastRun.getTime() > now.getTime() ? nextFromLastRun : now;
}

function summarizeSchedule(schedule: WorkflowSchedule): string {
  if (schedule.type === "cron") {
    return `${schedule.cronExpression} (${schedule.timezone})`;
  }
  if (schedule.type === "loop") {
    return `Every ${schedule.intervalSeconds}s`;
  }
  return `Once at ${schedule.atTime}`;
}

function requiredScheduleColumn<T>(
  row: AutomationRow,
  field: "cronExpression" | "intervalSeconds" | "atTime",
  value: T | null,
): T {
  if (value === null) {
    throw new Error(
      `Workflow automation ${row.id} has a ${row.scheduleType} schedule without ${field}`,
    );
  }
  return value;
}

function rowToSchedule(row: AutomationRow): WorkflowSchedule {
  if (row.kind !== "schedule" || row.scheduleType === null) {
    throw new Error(
      `Workflow automation is not a schedule automation: ${row.id}`,
    );
  }
  if (row.scheduleType === "cron") {
    return {
      type: "cron",
      cronExpression: requiredScheduleColumn(
        row,
        "cronExpression",
        row.cronExpression,
      ),
      timezone: row.timezone,
    };
  }
  if (row.scheduleType === "loop") {
    return {
      type: "loop",
      intervalSeconds: requiredScheduleColumn(
        row,
        "intervalSeconds",
        row.intervalSeconds,
      ),
    };
  }
  return {
    type: "once",
    atTime: requiredScheduleColumn(row, "atTime", row.atTime).toISOString(),
    timezone: row.timezone,
  };
}

const GITHUB_AUTOMATION_EVENT_TYPES = {
  "github-deployment-status-created": true,
  "github-issue-comment-created": true,
  "github-pull-request": true,
  "github-pull-request-review-submitted": true,
  "github-workflow-job-completed": true,
  "github-workflow-run-completed": true,
} as const;

const GOOGLE_CALENDAR_EVENT_CONFIG_SCHEMAS = {
  "google-calendar-event-created": googleCalendarEventCreatedEventConfigSchema,
  "google-calendar-event-updated": googleCalendarEventUpdatedEventConfigSchema,
  "google-calendar-event-cancelled":
    googleCalendarEventCancelledEventConfigSchema,
} as const;

const NOTION_AUTOMATION_EVENT_TYPES = {
  "notion-child-page-created": true,
  "notion-database-item-created": true,
  "notion-page-content-updated": true,
} as const;

function supportedAutomationEventType(
  eventType: string | null,
): eventType is WorkflowAutomationEventType {
  return (
    eventType !== null &&
    Object.hasOwn(automationEventTypeSchema.enum, eventType)
  );
}

function supportedGmailEventType(
  eventType: string | null,
): eventType is GmailAutomationEventType {
  return (
    eventType === "gmail-new-message" || eventType === "gmail-label-applied"
  );
}

function supportedGithubEventType(
  eventType: string | null,
): eventType is GithubAutomationEventType {
  return (
    eventType !== null &&
    Object.hasOwn(GITHUB_AUTOMATION_EVENT_TYPES, eventType)
  );
}

function supportedGoogleCalendarEventType(
  eventType: string | null,
): eventType is GoogleCalendarAutomationEventType {
  return (
    eventType !== null &&
    Object.hasOwn(GOOGLE_CALENDAR_EVENT_CONFIG_SCHEMAS, eventType)
  );
}

function supportedNotionEventType(
  eventType: string | null,
): eventType is NotionAutomationEventType {
  return (
    eventType !== null &&
    Object.hasOwn(NOTION_AUTOMATION_EVENT_TYPES, eventType)
  );
}

function rowSummaryBase(
  row: AutomationRow,
  chatThreadId: string | null,
  parameterBindings = row.officialParameterBindings,
) {
  return {
    id: row.id,
    ownerUserId: row.ownerUserId,
    enabled: row.enabled,
    chatThreadId,
    nextRunAt: row.nextRunAt ? row.nextRunAt.toISOString() : null,
    lastRunAt: row.lastRunAt ? row.lastRunAt.toISOString() : null,
    official:
      row.officialBlueprintKey === null ||
      row.officialAppliedFingerprint === null ||
      row.officialReconciliationStatus === null ||
      parameterBindings === null ||
      row.officialIntendedEnabled === null
        ? null
        : {
            blueprintKey: row.officialBlueprintKey,
            appliedFingerprint: row.officialAppliedFingerprint,
            reconciliationStatus: row.officialReconciliationStatus,
            intendedEnabled: row.officialIntendedEnabled,
            parameterBindings,
          },
  };
}

type RowToSummaryOptions = {
  readonly officialDefinitionName?: string | null;
  readonly chatThreadId?: string | null;
  readonly warning?: string;
} & (
  | {
      readonly webhookToken: string;
      readonly webhookSecret: string;
    }
  | {
      readonly webhookToken?: undefined;
      readonly webhookSecret?: undefined;
    }
);

const resolveAutomationChatThreadId$ = command(
  async (
    { set },
    row: AutomationRow,
    options: RowToSummaryOptions,
    signal: AbortSignal,
  ): Promise<string | null> => {
    if ("chatThreadId" in options) {
      return options.chatThreadId ?? null;
    }
    return await set(
      loadWorkflowUserAutomationThreadId$,
      {
        orgId: row.orgId,
        userId: row.ownerUserId,
        workflowId: row.workflowId,
      },
      signal,
    );
  },
);

type EventSummary = Extract<WorkflowAutomationSummary, { kind: "event" }>;

function isCalendarSummary(
  summary: EventSummary | null,
): summary is Extract<
  EventSummary,
  { eventType: GoogleCalendarAutomationEventType }
> {
  return summary?.eventConfig.provider === "google-calendar";
}

function eventRowToSummary(
  row: AutomationRow,
  chatThreadId: string | null,
): EventSummary | null {
  const { eventType } = row;

  function summarize<T extends WorkflowAutomationEventType, C>(
    type: T,
    schema: ZodType<C>,
  ) {
    return {
      ...rowSummaryBase(row, chatThreadId),
      kind: "event" as const,
      eventType: type,
      eventConfig: schema.parse(row.eventConfig),
      schedule: null,
      scheduleSummary: null,
    };
  }

  switch (eventType) {
    case "chat-run-finished": {
      return summarize(eventType, chatRunFinishedEventConfigSchema);
    }
    case "github-deployment-status-created": {
      return summarize(
        eventType,
        githubDeploymentStatusCreatedEventConfigSchema,
      );
    }
    case "github-issue-comment-created": {
      return summarize(eventType, githubIssueCommentCreatedEventConfigSchema);
    }
    case "github-pull-request": {
      return summarize(eventType, githubPullRequestEventConfigSchema);
    }
    case "github-pull-request-review-submitted": {
      return summarize(
        eventType,
        githubPullRequestReviewSubmittedEventConfigSchema,
      );
    }
    case "github-workflow-job-completed": {
      return summarize(eventType, githubWorkflowJobCompletedEventConfigSchema);
    }
    case "github-workflow-run-completed": {
      return summarize(eventType, githubWorkflowRunCompletedEventConfigSchema);
    }
    case "gmail-label-applied": {
      return summarize(eventType, gmailLabelAppliedEventConfigSchema);
    }
    case "gmail-new-message": {
      return summarize(eventType, gmailNewMessageEventConfigSchema);
    }
    case "google-calendar-event-cancelled": {
      return summarize(
        eventType,
        googleCalendarEventCancelledEventConfigSchema,
      );
    }
    case "google-calendar-event-created": {
      return summarize(eventType, googleCalendarEventCreatedEventConfigSchema);
    }
    case "google-calendar-event-updated": {
      return summarize(eventType, googleCalendarEventUpdatedEventConfigSchema);
    }
    case "google-forms-response-submitted": {
      return summarize(
        eventType,
        googleFormsResponseSubmittedEventConfigSchema,
      );
    }
    case "google-meet-transcript-generated": {
      return summarize(
        eventType,
        googleMeetTranscriptGeneratedEventConfigSchema,
      );
    }
    case "notion-child-page-created": {
      return summarize(eventType, notionChildPageCreatedEventConfigSchema);
    }
    case "notion-database-item-created": {
      return summarize(eventType, notionDatabaseItemCreatedEventConfigSchema);
    }
    case "notion-page-content-updated": {
      return summarize(eventType, notionPageContentUpdatedEventConfigSchema);
    }
    default: {
      return null;
    }
  }
}

function googleCalendarWarningFromState(
  state:
    | {
        readonly reason: GoogleCalendarWatchActionRequiredReason | null;
        readonly startedAt: Date | null;
      }
    | undefined,
): GoogleCalendarWatchActionRequiredReason | undefined {
  if (state && (state.reason === null) !== (state.startedAt === null)) {
    throw new Error("Incomplete Google Calendar action-required episode");
  }
  return state?.reason ?? undefined;
}

const loadGoogleCalendarAutomationWarning$ = command(
  async (
    { get },
    row: Pick<AutomationRow, "orgId" | "ownerUserId" | "eventConnectorId">,
    calendarId: string,
    signal?: AbortSignal,
  ): Promise<GoogleCalendarWatchActionRequiredReason | undefined> => {
    const db = get(db$);
    if (row.eventConnectorId === null) {
      return undefined;
    }
    const [state] = await db
      .select({
        reason: googleCalendarWatchStates.actionRequiredReason,
        startedAt: googleCalendarWatchStates.actionRequiredAt,
      })
      .from(googleCalendarWatchStates)
      .where(
        and(
          eq(googleCalendarWatchStates.orgId, row.orgId),
          eq(googleCalendarWatchStates.userId, row.ownerUserId),
          eq(googleCalendarWatchStates.connectorId, row.eventConnectorId),
          eq(googleCalendarWatchStates.calendarId, calendarId),
        ),
      )
      .limit(1);
    signal?.throwIfAborted();
    return googleCalendarWarningFromState(state);
  },
);

const rowToSummary$ = command(
  async (
    { set },
    row: AutomationRow,
    options: RowToSummaryOptions,
    signal: AbortSignal,
  ): Promise<WorkflowAutomationSummary> => {
    const chatThreadId = await set(
      resolveAutomationChatThreadId$,
      row,
      options,
      signal,
    );
    signal.throwIfAborted();
    if (row.kind === "event") {
      if (row.eventType === "webhook-received") {
        return {
          ...rowSummaryBase(row, chatThreadId),
          kind: "event",
          eventType: "webhook-received",
          eventConfig: webhookReceivedEventConfigSchema.parse(row.eventConfig),
          schedule: null,
          scheduleSummary: null,
          ...(await set(
            buildWorkflowWebhookSummaryFields$,
            {
              automation: row,
              ...options,
            },
            signal,
          )),
        };
      }
      const summary = eventRowToSummary(row, chatThreadId);
      if (isCalendarSummary(summary)) {
        const warning = await set(
          loadGoogleCalendarAutomationWarning$,
          row,
          summary.eventConfig.calendarId,
          signal,
        );
        signal.throwIfAborted();
        return warning === undefined ? summary : { ...summary, warning };
      }
      if (
        summary?.eventType === "google-forms-response-submitted" &&
        options.warning !== undefined
      ) {
        return { ...summary, warning: options.warning };
      }
      if (summary) {
        return summary;
      }
    }
    const schedule = rowToSchedule(row);
    const builtin = builtInWorkflow(options.officialDefinitionName ?? null);
    const bindings =
      schedule.type === "cron" &&
      builtin &&
      builtin.blueprintKey === row.officialBlueprintKey
        ? builtinCronBindings(schedule.cronExpression)
        : row.officialParameterBindings;
    return {
      ...rowSummaryBase(row, chatThreadId, bindings),
      kind: "schedule",
      schedule,
      scheduleSummary: summarizeSchedule(schedule),
    };
  },
);
const rowToPublicSummary$ = command(
  async (
    { set },
    row: AutomationRow,
    options: {
      readonly chatThreadId?: string | null;
      readonly officialDefinitionName: string | null;
    },
    signal: AbortSignal,
  ): Promise<WorkflowAutomationSummary | null> => {
    if (row.kind === "event" && !supportedAutomationEventType(row.eventType)) {
      return null;
    }
    return await set(rowToSummary$, row, options, signal);
  },
);

export const loadAutomationWorkflowRunTarget$ = command(
  async (
    { get },
    args: {
      readonly orgId: string;
      readonly workflowId: string;
      readonly member: WorkflowMember;
    },
    signal: AbortSignal,
  ): Promise<{
    readonly workflowName: string;
    readonly workflowTitle: string;
  } | null> => {
    const db = get(db$);

    const [workflow] = await db
      .select({
        workflowName: workflows.name,
        workflowDisplayName: workflows.displayName,
      })
      .from(workflows)
      .where(
        and(
          eq(workflows.orgId, args.orgId),
          eq(workflows.id, args.workflowId),
          visibleWorkflowCondition(args.member.userId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!workflow) {
      return null;
    }
    return {
      workflowName: workflow.workflowName,
      workflowTitle: workflow.workflowDisplayName ?? workflow.workflowName,
    };
  },
);
function automationThreadJoinCondition() {
  return and(
    eq(workflowUserAutomationThreads.orgId, workflowAutomations.orgId),
    eq(workflowUserAutomationThreads.userId, workflowAutomations.ownerUserId),
    eq(
      workflowUserAutomationThreads.workflowId,
      workflowAutomations.workflowId,
    ),
  );
}

function automationChatThreadSubquery(owner: {
  readonly orgId: string;
  readonly userId: string;
  readonly workflowId: string;
}) {
  const query = new QueryBuilder()
    .select({ chatThreadId: workflowUserAutomationThreads.chatThreadId })
    .from(workflowUserAutomationThreads)
    .where(workflowUserAutomationThreadOwnerCondition(owner))
    .limit(1);
  return sql`(${query})`
    .mapWith(workflowUserAutomationThreads.chatThreadId)
    .as("bound_chat_thread_id");
}

function observedAutomationColumns() {
  const snapshot = workflowAutomationSnapshotColumns();
  return {
    ...workflowAutomationColumns(),
    observedUpdatedAt: snapshot.observedUpdatedAt.as("observed_updated_at"),
    observedXmin: snapshot.observedXmin.as("observed_xmin"),
  };
}

const loadVisibleAutomation$ = command(
  async (
    { get },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly automationId: string;
    },
    signal: AbortSignal,
  ): Promise<{
    readonly automation: AutomationRow;
    readonly officialDefinitionName: string | null;
    readonly chatThreadId: string | null;
  } | null> => {
    const [row] = await get(db$)
      .select({
        automation: workflowAutomationColumns(),
        officialDefinitionName: workflows.officialDefinitionName,
        chatThreadId: workflowUserAutomationThreads.chatThreadId,
      })
      .from(workflowAutomations)
      .innerJoin(workflows, eq(workflows.id, workflowAutomations.workflowId))
      .leftJoin(workflowUserAutomationThreads, automationThreadJoinCondition())
      .where(
        and(
          eq(workflowAutomations.id, args.automationId),
          eq(workflowAutomations.orgId, args.orgId),
          eq(workflows.orgId, args.orgId),
          visibleWorkflowCondition(args.userId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return row ?? null;
  },
);

export const loadAutomationOwnerTimezone$ = command(
  async (
    { get },
    automation: AutomationRow,
    signal: AbortSignal,
  ): Promise<string | null> => {
    const db = get(db$);

    const [row] = await db
      .select({ timezone: orgMembersMetadata.timezone })
      .from(orgMembersMetadata)
      .where(
        and(
          eq(orgMembersMetadata.orgId, automation.orgId),
          eq(orgMembersMetadata.userId, automation.ownerUserId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return row?.timezone ?? null;
  },
);

/**
 * List the caller's own workflow automations under a workflow. Detail pages show
 * only the automations the caller owns, so this filters by `ownerUserId`.
 * Visibility of the workflow itself is the caller's responsibility (the workflow
 * must already be resolved as visible).
 */
export const loadWorkflowAutomations$ = command(
  async (
    { get, set },
    args: {
      readonly orgId: string;
      readonly workflowId: string;
      readonly officialDefinitionName: string | null;
      readonly userId: string;
    },
    signal: AbortSignal,
  ): Promise<readonly WorkflowAutomationSummary[]> => {
    const db = get(db$);

    const rows = await db
      .select({
        automation: workflowAutomationColumns(),
        chatThreadId: workflowUserAutomationThreads.chatThreadId,
      })
      .from(workflowAutomations)
      .leftJoin(workflowUserAutomationThreads, automationThreadJoinCondition())
      .where(
        and(
          eq(workflowAutomations.orgId, args.orgId),
          eq(workflowAutomations.workflowId, args.workflowId),
          eq(workflowAutomations.ownerUserId, args.userId),
        ),
      )
      .orderBy(asc(workflowAutomations.createdAt));
    signal.throwIfAborted();
    if (rows.length === 0) {
      return [];
    }
    const summaries = await Promise.all(
      rows.map(({ automation, chatThreadId }) => {
        return set(
          rowToPublicSummary$,
          automation,
          { chatThreadId, officialDefinitionName: args.officialDefinitionName },
          signal,
        );
      }),
    );
    signal.throwIfAborted();
    return summaries.flatMap((summary) => {
      return summary ? [summary] : [];
    });
  },
);

/**
 * List the caller's workflow automations across every visible workflow in one
 * lightweight projection. This deliberately avoids workflow detail loading, so
 * it does not read workflow volume files from R2.
 */
export const listWorkspaceWorkflowAutomations$ = command(
  async (
    { get, set },
    args: {
      readonly orgId: string;
      readonly member: WorkflowMember;
    },
    signal: AbortSignal,
  ): Promise<readonly WorkflowAutomationsListEntry[]> => {
    const db = get(db$);

    const rows = await db
      .select({
        automation: workflowAutomationColumns(),
        workflow: workflows,
        chatThreadId: workflowUserAutomationThreads.chatThreadId,
      })
      .from(workflowAutomations)
      .innerJoin(workflows, eq(workflows.id, workflowAutomations.workflowId))
      .leftJoin(workflowUserAutomationThreads, automationThreadJoinCondition())
      .where(
        and(
          eq(workflowAutomations.orgId, args.orgId),
          eq(workflowAutomations.ownerUserId, args.member.userId),
          eq(workflows.orgId, args.orgId),
          userWorkflowCondition(args.member.userId),
        ),
      )
      .orderBy(asc(workflowAutomations.createdAt), asc(workflowAutomations.id));
    signal.throwIfAborted();

    const entries = await Promise.all(
      rows.map(async (row): Promise<WorkflowAutomationsListEntry | null> => {
        const automation = await set(
          rowToPublicSummary$,
          row.automation,
          {
            chatThreadId: row.chatThreadId,
            officialDefinitionName: null,
          },
          signal,
        );
        signal.throwIfAborted();
        if (!automation) {
          return null;
        }
        return {
          workflow: workflowSummary({
            workflow: row.workflow,
            member: args.member,
          }),
          automation,
        };
      }),
    );
    signal.throwIfAborted();
    return entries.flatMap((entry) => {
      return entry ? [entry] : [];
    });
  },
);

function chatThreadAutomationFromSummary(args: {
  readonly workflow: WorkflowRow;
  readonly summary: WorkflowAutomationSummary | null;
  readonly chatThreadId: string | null;
}): readonly ChatThreadWorkflowAutomation[] {
  const { workflow, summary, chatThreadId } = args;
  if (!summary || chatThreadId === null) {
    return [];
  }
  return [
    {
      ...summary,
      chatThreadId,
      workflow: {
        id: workflow.id,
        name: workflow.name,
        displayName: workflow.displayName,
        description: workflow.description,
      },
    },
  ];
}

/**
 * List workflow automations the caller owns that are bound to a chat thread,
 * joined with the workflow identity needed by the chat sidebar.
 */
export const listThreadBoundWorkflowAutomations$ = command(
  async (
    { get, set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly threadId: string;
    },
    signal: AbortSignal,
  ): Promise<readonly ChatThreadWorkflowAutomation[]> => {
    const db = get(db$);

    const rows = await db
      .select({
        automation: workflowAutomationColumns(),
        workflow: workflows,
        chatThreadId: workflowUserAutomationThreads.chatThreadId,
      })
      .from(workflowAutomations)
      .innerJoin(workflowUserAutomationThreads, automationThreadJoinCondition())
      .innerJoin(
        workflows,
        and(
          eq(workflowAutomations.workflowId, workflows.id),
          eq(workflows.orgId, workflowAutomations.orgId),
        ),
      )
      .where(
        and(
          eq(workflowAutomations.orgId, args.orgId),
          eq(workflows.orgId, args.orgId),
          visibleWorkflowCondition(args.userId),
          eq(workflowAutomations.ownerUserId, args.userId),
          eq(workflowUserAutomationThreads.chatThreadId, args.threadId),
        ),
      )
      .orderBy(asc(workflowAutomations.createdAt));
    signal.throwIfAborted();

    const summaries = await Promise.all(
      rows.map(async ({ automation, workflow, chatThreadId }) => {
        const summary = await set(
          rowToPublicSummary$,
          automation,
          {
            officialDefinitionName: workflow.officialDefinitionName,
            chatThreadId,
          },
          signal,
        );
        signal.throwIfAborted();
        return { workflow, summary, chatThreadId };
      }),
    );
    signal.throwIfAborted();

    return summaries.flatMap((summary) => {
      return chatThreadAutomationFromSummary(summary);
    });
  },
);

/**
 * Load a single automation if its workflow is visible to the caller. Read-only;
 * does not require ownership.
 */
export const getWorkflowAutomation$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly member: WorkflowMember;
      readonly automationId: string;
    },
    signal: AbortSignal,
  ): Promise<WorkflowAutomationSummary | null> => {
    const visible = await set(
      loadVisibleAutomation$,
      {
        orgId: args.orgId,
        userId: args.member.userId,
        automationId: args.automationId,
      },
      signal,
    );
    if (!visible) {
      return null;
    }
    return await set(
      rowToPublicSummary$,
      visible.automation,
      {
        chatThreadId: visible.chatThreadId,
        officialDefinitionName: visible.officialDefinitionName,
      },
      signal,
    );
  },
);

export const revealWorkflowWebhookSecret$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly member: WorkflowMember;
      readonly automationId: string;
    },
    signal: AbortSignal,
  ): Promise<WorkflowWebhookSecretResponse | null> => {
    const visible = await set(
      loadVisibleAutomation$,
      {
        orgId: args.orgId,
        userId: args.member.userId,
        automationId: args.automationId,
      },
      signal,
    );
    if (
      !visible ||
      visible.automation.kind !== "event" ||
      visible.automation.eventType !== "webhook-received" ||
      visible.automation.ownerUserId !== args.member.userId
    ) {
      return null;
    }
    return await set(
      revealWorkflowWebhookSecretFields$,
      { automation: visible.automation },
      signal,
    );
  },
);

// The route has validated the request and resolved enabled and ownership.
type CreateAutomationInput = WorkflowAutomationCreateRequest & {
  readonly orgId: string;
  readonly member: WorkflowMember;
  readonly workflowId: string;
  readonly enabled: boolean;
  readonly autonomyBudget?: number;
};
type CreateScheduleAutomationInput = Extract<
  CreateAutomationInput,
  { schedule: WorkflowSchedule }
>;
type CreateEventAutomationInput = Extract<
  CreateAutomationInput,
  { kind: "event" }
>;
type EventInputs = {
  [Input in CreateEventAutomationInput as Input["eventType"]]: Input;
};

type CreateChatRunFinishedEventAutomationInput =
  EventInputs["chat-run-finished"];
type CreateGmailEventAutomationInput = EventInputs[GmailAutomationEventType];
type CreateGithubEventAutomationInput = EventInputs[GithubAutomationEventType];
type CreateGoogleCalendarEventAutomationInput =
  EventInputs[GoogleCalendarAutomationEventType];
type CreateGoogleFormsEventAutomationInput =
  EventInputs[GoogleFormsAutomationEventType];
type CreateGoogleMeetEventAutomationInput =
  EventInputs[GoogleMeetAutomationEventType];
type CreateNotionEventAutomationInput = EventInputs[NotionAutomationEventType];
type CreateWebhookEventAutomationInput = EventInputs["webhook-received"];

function automationCreateInputIsSchedule(
  args: CreateAutomationInput,
): args is CreateScheduleAutomationInput {
  return "schedule" in args;
}

// Preparation can replace the request config with a resolved account or resource.
type PreparedEvent<Input extends CreateEventAutomationInput, Config> = Omit<
  Input,
  "eventConfig"
> & {
  readonly eventConfig: Config;
};

type InsertEventAutomationArgs = CreateEventAutomationWorkflowContext & {
  readonly input:
    | CreateChatRunFinishedEventAutomationInput
    | CreateGithubEventAutomationInput
    | CreateGoogleMeetEventAutomationInput
    | PreparedEvent<CreateGmailEventAutomationInput, GmailAutomationEventConfig>
    | PreparedEvent<
        CreateGoogleCalendarEventAutomationInput,
        GoogleCalendarAutomationEventConfig
      >
    | PreparedEvent<
        CreateGoogleFormsEventAutomationInput,
        GoogleFormsResponseSubmittedEventConfig
      >
    | PreparedEvent<
        CreateNotionEventAutomationInput,
        NotionAutomationEventConfig
      >;
  readonly currentTime: Date;
};

function eventAutomationRowValues(args: {
  readonly automationId?: string;
  readonly orgId: string;
  readonly workflowId: string;
  readonly ownerUserId: string;
  readonly eventType: WorkflowAutomationEventType;
  readonly eventConfig: WorkflowAutomationEventConfig;
  readonly eventConnectorId?: string | null;
  readonly enabled: boolean;
  readonly autonomyBudget?: number;
  readonly currentTime: Date;
}) {
  return {
    id: args.automationId,
    orgId: args.orgId,
    workflowId: args.workflowId,
    ownerUserId: args.ownerUserId,
    kind: "event" as const,
    eventType: args.eventType,
    eventConfig: args.eventConfig,
    ...(args.eventConnectorId === undefined
      ? {}
      : { eventConnectorId: args.eventConnectorId }),
    scheduleType: null,
    cronExpression: null,
    intervalSeconds: null,
    atTime: null,
    timezone: "UTC",
    enabled: args.enabled,
    nextRunAt: null,
    ...(args.autonomyBudget === undefined
      ? {}
      : { autonomyBudget: args.autonomyBudget }),
    createdAt: args.currentTime,
    updatedAt: args.currentTime,
  };
}

function workflowThreadCreationCtes(
  db: Db,
  owner: {
    readonly orgId: string;
    readonly userId: string;
  },
  values: ReturnType<typeof preparedWorkflowThreadValues>,
) {
  const thread = db
    .$with("inserted_thread", { id: chatThreads.id })
    .as(workflowThreadInsertFromBindingSql(values, values.id));
  const event = chatThreadEventInsertPlan(
    {
      ...owner,
      kind: "created" as const,
      chatThreadId: values.id,
      title: values.title,
      selectedModel: values.selectedModel,
      hidden: values.hidden,
      modelSettings: values.modelSettings,
      serviceTier: chatThreadServiceTierFromCodex(values.codexServiceTier),
      createdAt: values.createdAt,
    },
    { gate: sql`EXISTS (SELECT 1 FROM inserted_thread)` },
  );
  const reserved = db
    .$with("reserved", { lastSeqId: chatThreadEventSequences.lastSeqId })
    .as(event.reservation);
  const createdEvent = db
    .$with("inserted_thread_event", { id: chatThreadEvents.id })
    .as(event.insertion);
  return { thread, reserved, createdEvent };
}

type InsertEventAutomationResult =
  | {
      readonly kind: "ok";
      readonly summary: WorkflowAutomationSummary;
    }
  | {
      readonly kind: "account-changed";
      readonly currentConnectorId: string | null;
    };

function requireCreatedEventAutomation(
  result: InsertEventAutomationResult,
): WorkflowAutomationSummary {
  if (result.kind !== "ok") {
    throw new Error(
      "Workflow automation account changed without an expected account guard",
    );
  }
  return result.summary;
}

/** An account write lost the race with deletion of the referenced account. */
function isAutomationEventConnectorMissing(error: unknown): boolean {
  return (
    isForeignKeyViolation(error) &&
    error instanceof Error &&
    typeof error.cause === "object" &&
    error.cause !== null &&
    "constraint" in error.cause &&
    error.cause.constraint ===
      "workflow_automations_event_connector_id_connectors_id_fk"
  );
}

async function insertEventAutomationRowWithThread(
  db: Db,
  args: InsertEventAutomationArgs,
  owner: {
    readonly orgId: string;
    readonly userId: string;
    readonly workflowId: string;
    readonly workflowTitle: string;
    readonly currentTime: Date;
  },
  eventConnectorId: string | null,
) {
  const values = preparedWorkflowThreadValues(
    owner,
    args.threadPreparation,
    randomUUID(),
  );
  const binding = db.$with("accepted_binding").as(
    db
      .insert(workflowUserAutomationThreads)
      .values({
        orgId: owner.orgId,
        userId: owner.userId,
        workflowId: owner.workflowId,
        chatThreadId: values.id,
        createdAt: args.currentTime,
        updatedAt: args.currentTime,
      })
      .onConflictDoUpdate({
        target: [
          workflowUserAutomationThreads.orgId,
          workflowUserAutomationThreads.userId,
          workflowUserAutomationThreads.workflowId,
        ],
        set: {
          chatThreadId: sql`coalesce(${workflowUserAutomationThreads.chatThreadId}, ${sql.param(values.id, workflowUserAutomationThreads.chatThreadId)})`,
          updatedAt: args.currentTime,
        },
      })
      .returning({
        chatThreadId: workflowUserAutomationThreads.chatThreadId,
      }),
  );
  const { thread, reserved, createdEvent } = workflowThreadCreationCtes(
    db,
    owner,
    values,
  );
  const automation = db.$with("inserted_event_automation").as(
    db
      .insert(workflowAutomations)
      .values({
        ...eventAutomationRowValues({
          automationId: args.automationId,
          orgId: args.input.orgId,
          workflowId: args.workflowId,
          ownerUserId: args.input.member.userId,
          eventType: args.input.eventType,
          eventConfig: args.input.eventConfig,
          eventConnectorId,
          enabled: args.input.enabled,
          autonomyBudget: args.input.autonomyBudget,
          currentTime: args.currentTime,
        }),
        workflowId: sql`(SELECT ${sql.param(args.workflowId, workflowAutomations.workflowId)}::uuid
          FROM accepted_binding
          CROSS JOIN (SELECT count(*) FROM inserted_thread_event) AS event_completion)`,
      })
      .returning({
        ...observedAutomationColumns(),
        chatThreadId: sql`(SELECT chat_thread_id FROM accepted_binding)`
          .mapWith(workflowUserAutomationThreads.chatThreadId)
          .as("bound_chat_thread_id"),
      }),
  );
  const [row] = await db
    .with(binding, thread, reserved, createdEvent, automation)
    .select()
    .from(automation);
  return row;
}

// Return the committed receipt before propagating cancellation: watch owners
// must observe that receipt to finish their existing compensation handoff.
const insertEventAutomation$ = command(
  async (
    { set },
    args: InsertEventAutomationArgs & {
      readonly expectedEventConnectorId?: string;
    },
  ): Promise<InsertEventAutomationResult> => {
    const db = set(writeDb$);
    const owner = {
      orgId: args.input.orgId,
      userId: args.input.member.userId,
      workflowId: args.workflowId,
      workflowTitle: args.workflowTitle,
      currentTime: args.currentTime,
    };
    const connectorSlug = workflowAutomationAccountConnectorSlug(
      args.input.eventType,
    );
    const inserted = await settle<InsertEventAutomationResult>(
      (async () => {
        const eventConnectorId =
          connectorSlug === null
            ? null
            : await set(readWorkflowAutomationConnectorAccount$, {
                ...owner,
                connectorSlug,
              });
        if (
          args.expectedEventConnectorId !== undefined &&
          eventConnectorId !== args.expectedEventConnectorId
        ) {
          return {
            kind: "account-changed",
            currentConnectorId: eventConnectorId,
          };
        }
        if (
          args.input.eventType === "google-forms-response-submitted" &&
          eventConnectorId !== args.input.eventConfig.connectorId
        ) {
          throw new GoogleFormsAccountSelectionChangedError();
        }
        const warning =
          supportedGoogleCalendarEventType(args.input.eventType) &&
          eventConnectorId !== null
            ? await set(
                loadGoogleCalendarAutomationWarning$,
                {
                  orgId: owner.orgId,
                  ownerUserId: owner.userId,
                  eventConnectorId,
                },
                parseGoogleCalendarEventConfig(
                  args.input.eventType,
                  args.input.eventConfig,
                ).calendarId,
              )
            : undefined;
        const row = await insertEventAutomationRowWithThread(
          db,
          args,
          owner,
          eventConnectorId,
        );
        if (!row || !row.chatThreadId) {
          throw new Error("Failed to create workflow automation");
        }
        const summary = eventRowToSummary(row, row.chatThreadId);
        if (!summary) {
          throw new Error("Unsupported created workflow automation event");
        }
        return {
          kind: "ok",
          summary:
            isCalendarSummary(summary) && warning !== undefined
              ? { ...summary, warning }
              : summary,
        };
      })(),
    );
    if (inserted.ok) {
      return inserted.value;
    }
    // The whole publication statement has rolled back. The account was deleted
    // after it was read: report the changed account like an expectation miss.
    if (!isAutomationEventConnectorMissing(inserted.error)) {
      throw inserted.error;
    }
    if (args.input.eventType === "google-forms-response-submitted") {
      throw new GoogleFormsAccountSelectionChangedError();
    }
    return { kind: "account-changed", currentConnectorId: null };
  },
);

type PreparedWebhookCredentials = Pick<
  typeof workflowWebhookAutomations.$inferInsert,
  "tokenHash" | "encryptedToken" | "encryptedSecret" | "secretLastFour"
>;
async function prepareWebhookCredentials(
  args: {
    readonly orgId: string;
    readonly userId: string;
  },
  signal: AbortSignal,
): Promise<{
  readonly token: string;
  readonly secret: string;
  readonly row: PreparedWebhookCredentials;
}> {
  const token = mintWorkflowWebhookToken();
  const secret = mintWorkflowWebhookSecret();
  const encryptedToken = await encryptWorkflowWebhookToken(token, args);
  signal.throwIfAborted();
  const encryptedSecret = await encryptWorkflowWebhookSecret(secret, args);
  signal.throwIfAborted();
  return {
    token,
    secret,
    row: {
      tokenHash: hashWorkflowWebhookToken(token),
      encryptedToken,
      encryptedSecret,
      secretLastFour: secret.slice(-4),
    },
  };
}

interface WebhookAutomationCreateArgs {
  readonly threadPreparation: WorkflowThreadPreparation;
  readonly input: CreateWebhookEventAutomationInput;
  readonly workflowId: string;
  readonly automationId?: string;
  readonly currentTime: Date;
}

interface WebhookEntitlementOutcome {
  readonly eligible: boolean;
  readonly missingEntitlement: boolean;
  readonly invalidRestriction: boolean;
}

function checkWebhookEntitlementOutcome(
  orgId: string,
  outcome: WebhookEntitlementOutcome | undefined,
  missingMessage: string,
): boolean {
  if (!outcome) {
    throw new Error(missingMessage);
  }
  // These invariant outcomes gate every mutation in the statement.
  if (outcome.missingEntitlement) {
    throw new Error(`Missing org plan entitlement for ${orgId}`);
  }
  if (outcome.invalidRestriction) {
    throw new Error(
      `Unexpected NULL restricted_built_in_models for org plan entitlement ${orgId}`,
    );
  }
  return outcome.eligible;
}

function webhookCreationAccessFailure(
  args: WebhookAutomationCreateArgs,
  workflow: WorkflowRow | undefined,
): AutomationActionFailure | null {
  const visible =
    workflow !== undefined &&
    (workflow.ownerUserId === args.input.member.userId ||
      workflow.visibility === "public");
  if (!visible) {
    return { kind: "not-found" };
  }
  if (workflow.officialDefinitionName !== null) {
    return {
      kind: "conflict",
      message: OFFICIAL_WORKFLOW_AUTOMATION_READ_ONLY_MESSAGE,
    };
  }
  return null;
}

/** Retain the original entitlement -> Workflow protection order. */
function webhookCreationAdmissionPlan(args: WebhookAutomationCreateArgs) {
  const query = new QueryBuilder();
  const entitlement = enabledWebhookEntitlementPlan(args.input.orgId);
  const workflow = query.$with("webhook_creation_workflow").as(
    query
      .select(getTableColumns(workflows))
      .from(workflows)
      .where(
        and(
          eq(workflows.id, args.workflowId),
          eq(workflows.orgId, args.input.orgId),
          entitlement.eligible,
        ),
      )
      .for("share")
      .limit(1),
  );
  return { ...entitlement, workflow };
}

function webhookThreadPublicationValues(args: WebhookAutomationCreateArgs) {
  const values = preparedWorkflowThreadValues(
    {
      orgId: args.input.orgId,
      userId: args.input.member.userId,
      workflowId: args.workflowId,
      workflowTitle: args.threadPreparation.title,
      currentTime: args.currentTime,
    },
    args.threadPreparation,
    randomUUID(),
  );
  const thread = {
    ...values,
    selectedModel: prepareChatThreadInsert({
      orgId: values.orgId,
      userId: values.userId,
      title: values.title,
      hidden: values.hidden,
      modelSettings: args.threadPreparation.modelSettings,
      selectedModel: values.selectedModel,
      codexServiceTier: values.codexServiceTier,
      lastMessageAt: values.lastMessageAt,
      createdAt: values.createdAt,
      updatedAt: values.updatedAt,
    }).values.selectedModel,
  };
  // The prepared preferences are ordinary inputs. Validate before any write.
  createdChatThreadFromRow(thread);
  return thread;
}

function webhookBindingSource(
  args: WebhookAutomationCreateArgs,
  threadId: string,
  source: ReturnType<typeof webhookCreationAdmissionPlan>["workflow"],
) {
  const binding = workflowUserAutomationThreads;
  return new QueryBuilder()
    .select({
      id: sql`gen_random_uuid()`.mapWith(binding.id).as("id"),
      orgId: sql`${sql.param(args.input.orgId, binding.orgId)}`
        .mapWith(binding.orgId)
        .as("org_id"),
      userId: sql`${sql.param(args.input.member.userId, binding.userId)}`
        .mapWith(binding.userId)
        .as("user_id"),
      workflowId: source.id,
      chatThreadId: sql`${sql.param(threadId, binding.chatThreadId)}`
        .mapWith(binding.chatThreadId)
        .as("chat_thread_id"),
      createdAt: sql`${sql.param(args.currentTime, binding.createdAt)}`
        .mapWith(binding.createdAt)
        .as("created_at"),
      updatedAt: sql`${sql.param(args.currentTime, binding.updatedAt)}`
        .mapWith(binding.updatedAt)
        .as("updated_at"),
    })
    .from(source)
    .where(
      and(
        isNull(source.officialDefinitionName),
        or(
          eq(source.ownerUserId, args.input.member.userId),
          eq(source.visibility, "public"),
        ),
      ),
    );
}

/** INSERT SELECT with omitted schema defaults is not supported by the builder. */
function webhookAutomationPublicationSql(args: WebhookAutomationCreateArgs) {
  const values = eventAutomationRowValues({
    automationId: args.automationId ?? randomUUID(),
    orgId: args.input.orgId,
    workflowId: args.workflowId,
    ownerUserId: args.input.member.userId,
    eventType: args.input.eventType,
    eventConfig: webhookReceivedEventConfigSchema.parse(
      args.input.eventConfig ?? defaultWebhookReceivedEventConfig(),
    ),
    enabled: args.input.enabled,
    autonomyBudget: args.input.autonomyBudget,
    currentTime: args.currentTime,
  });
  const columns = getTableColumns(workflowAutomations);
  const entries = (Object.keys(values) as (keyof typeof values)[]).map(
    (key) => {
      const value = values[key];
      if (value === undefined) {
        throw new Error(
          "Webhook automation publication contains an undefined value",
        );
      }
      return { column: columns[key], value };
    },
  );
  const names = entries.map(({ column }) => {
    return sql.identifier(column.name);
  });
  const parameters = entries.map(({ column, value }) => {
    return sql.param(value, column);
  });
  return sql`INSERT INTO ${workflowAutomations} (${sql.join(names, sql`, `)})
    SELECT ${sql.join(parameters, sql`, `)} FROM accepted_binding
    CROSS JOIN (SELECT count(*) FROM inserted_thread_event) AS event_completion
    RETURNING *, ${workflowAutomations.updatedAt}::text AS observed_updated_at,
      ${workflowAutomations}.xmin::text AS observed_xmin`;
}

function webhookCreatedSummaryResult(
  row: AutomationRow,
  threadId: string,
  webhook: typeof workflowWebhookAutomations.$inferSelect | null,
  credentials: Awaited<ReturnType<typeof prepareWebhookCredentials>>,
): AutomationResult {
  if (!webhook) {
    throw new Error(`Workflow webhook automation config missing: ${row.id}`);
  }
  return {
    kind: "ok",
    summary: {
      ...rowSummaryBase(row, threadId),
      kind: "event",
      eventType: "webhook-received",
      eventConfig: webhookReceivedEventConfigSchema.parse(row.eventConfig),
      schedule: null,
      scheduleSummary: null,
      ...workflowWebhookSummaryFields(webhook, {
        webhookToken: credentials.token,
        webhookSecret: credentials.secret,
      }),
    },
  };
}

/** Publish the binding, optional thread/event, automation and signed configuration together. */
const commitWebhookEventAutomation$ = command(
  async (
    { set },
    args: WebhookAutomationCreateArgs,
    credentials: Awaited<ReturnType<typeof prepareWebhookCredentials>>,
    signal: AbortSignal,
  ): Promise<AutomationResult> => {
    const db = set(writeDb$);
    const plan = webhookCreationAdmissionPlan(args);
    const values = webhookThreadPublicationValues(args);
    const bindingTable = workflowUserAutomationThreads;
    const binding = db.$with("accepted_binding").as(
      db
        .insert(bindingTable)
        .select(webhookBindingSource(args, values.id, plan.workflow))
        .onConflictDoUpdate({
          target: [
            bindingTable.orgId,
            bindingTable.userId,
            bindingTable.workflowId,
          ],
          set: {
            chatThreadId: sql`coalesce(${bindingTable.chatThreadId}, ${sql.param(values.id, bindingTable.chatThreadId)})`,
            updatedAt: sql`CASE WHEN ${isNull(bindingTable.chatThreadId)}
              THEN ${sql.param(args.currentTime, bindingTable.updatedAt)} ELSE ${bindingTable.updatedAt} END`,
          },
        })
        .returning({ chatThreadId: bindingTable.chatThreadId }),
    );
    const { thread, reserved, createdEvent } = workflowThreadCreationCtes(
      db,
      { orgId: args.input.orgId, userId: args.input.member.userId },
      values,
    );
    const automation = db
      .$with("inserted_webhook_automation", observedAutomationColumns())
      .as(webhookAutomationPublicationSql(args));
    const config = workflowWebhookAutomations;
    const signed = db.$with("inserted_webhook_config").as(
      db
        .insert(config)
        .select(
          db
            .select({
              automationId: automation.id,
              tokenHash:
                sql`${sql.param(credentials.row.tokenHash, config.tokenHash)}`
                  .mapWith(config.tokenHash)
                  .as("token_hash"),
              encryptedToken:
                sql`${sql.param(credentials.row.encryptedToken, config.encryptedToken)}`
                  .mapWith(config.encryptedToken)
                  .as("encrypted_token"),
              encryptedSecret:
                sql`${sql.param(credentials.row.encryptedSecret, config.encryptedSecret)}`
                  .mapWith(config.encryptedSecret)
                  .as("encrypted_secret"),
              secretLastFour:
                sql`${sql.param(credentials.row.secretLastFour, config.secretLastFour)}`
                  .mapWith(config.secretLastFour)
                  .as("secret_last_four"),
              disabledReason: sql`NULL`
                .mapWith(pgNullDecoder)
                .as("disabled_reason"),
              lastReceivedAt: sql`NULL`
                .mapWith(pgNullDecoder)
                .as("last_received_at"),
              createdAt: sql`${sql.param(args.currentTime, config.createdAt)}`
                .mapWith(config.createdAt)
                .as("created_at"),
              updatedAt: sql`${sql.param(args.currentTime, config.updatedAt)}`
                .mapWith(config.updatedAt)
                .as("updated_at"),
            })
            .from(automation),
        )
        .returning(),
    );
    signal.throwIfAborted();
    const [result] = await db
      .with(
        plan.entitlement,
        plan.missingEntitlementOrg,
        plan.workflow,
        binding,
        thread,
        reserved,
        createdEvent,
        automation,
        signed,
      )
      .select()
      .from(plan.outcome)
      .leftJoin(plan.workflow, sql`true`)
      .leftJoin(binding, sql`true`)
      .leftJoin(automation, sql`true`)
      .leftJoin(signed, sql`true`);
    signal.throwIfAborted();
    if (
      !checkWebhookEntitlementOutcome(
        args.input.orgId,
        result?.enable_outcome,
        "Webhook automation publication returned no result",
      )
    ) {
      return workflowWebhookTeamRequiredResult();
    }
    const failure = webhookCreationAccessFailure(
      args,
      result?.webhook_creation_workflow ?? undefined,
    );
    if (failure) {
      return failure;
    }
    const row = result?.inserted_webhook_automation;
    const threadId = result?.accepted_binding?.chatThreadId;
    if (!row || !threadId) {
      throw new Error("Failed to create workflow automation");
    }
    return webhookCreatedSummaryResult(
      row,
      threadId,
      result.inserted_webhook_config,
      credentials,
    );
  },
);
const createWebhookEventAutomationForWorkflow$ = command(
  async (
    { set },
    args: {
      readonly context: CreateEventAutomationWorkflowContext;
      readonly input: CreateWebhookEventAutomationInput;
    },
    signal: AbortSignal,
  ): Promise<AutomationResult> => {
    const capabilities = await set(
      loadOrgPlanCapabilities$,
      args.input.orgId,
      signal,
    );
    signal.throwIfAborted();
    if (!capabilities?.workflowWebhookAutomationAllowed) {
      return workflowWebhookTeamRequiredResult();
    }
    // KMS can stall independently of PostgreSQL; prepare before taking any locks.
    const credentials = await prepareWebhookCredentials(
      { orgId: args.input.orgId, userId: args.input.member.userId },
      signal,
    );
    return await set(
      commitWebhookEventAutomation$,
      {
        input: args.input,
        threadPreparation: args.context.threadPreparation,
        workflowId: args.context.workflowId,
        automationId: args.context.automationId,
        currentTime: nowDate(),
      },
      credentials,
      signal,
    );
  },
);

const prepareGmailEventConfigForPersist$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly connectorId: string;
      readonly eventType: WorkflowAutomationEventType;
      readonly eventConfig: GmailAutomationEventConfig;
    },
    signal: AbortSignal,
  ): Promise<
    | {
        readonly kind: "ok";
        readonly eventConfig: GmailAutomationEventConfig;
      }
    | {
        readonly kind: "bad-request";
        readonly message: string;
      }
    | {
        readonly kind: "gmail-label-not-found";
      }
  > => {
    if (args.eventType === "gmail-new-message") {
      if (args.eventConfig.event !== "new_message") {
        return {
          kind: "bad-request",
          message: "eventConfig must be a Gmail new message config",
        };
      }
      return { kind: "ok", eventConfig: args.eventConfig };
    }
    if (args.eventConfig.event !== "label_applied") {
      return {
        kind: "bad-request",
        message: "eventConfig must be a Gmail label applied config",
      };
    }
    const label = await set(
      resolveGmailLabelForUser$,
      {
        orgId: args.orgId,
        userId: args.userId,
        connectorId: args.connectorId,
        labelName: args.eventConfig.labelName,
      },
      signal,
    );
    signal.throwIfAborted();
    if (label.kind === "not_found") {
      return { kind: "gmail-label-not-found" };
    }
    if (label.kind !== "ok") {
      return { kind: "bad-request", message: label.message };
    }
    return {
      kind: "ok",
      eventConfig: {
        ...args.eventConfig,
        labelName: label.labelName,
        resolvedLabelId: label.labelId,
      },
    };
  },
);
const deleteFailedEventAutomation$ = command(
  async ({ set }, automationId: string): Promise<void> => {
    await set(writeDb$)
      .delete(workflowAutomations)
      .where(eq(workflowAutomations.id, automationId));
  },
);

const ensureCreatedAutomationWatch$ = command(
  async (
    { set },
    args: {
      readonly summary: WorkflowAutomationSummary;
      readonly automation: {
        readonly orgId: string;
        readonly ownerUserId: string;
        readonly eventType: WorkflowAutomationEventType;
        readonly eventConfig: WorkflowAutomationEventConfig;
        readonly eventConnectorId: string;
      };
      readonly watch: Promise<
        | { readonly kind: "ok" }
        | { readonly kind: "superseded"; readonly message: string }
        | {
            readonly kind: "bad_request" | "bad-request";
            readonly message: string;
          }
      >;
      readonly reconcileOnReject?: boolean;
      readonly skipReconcileOnFailure?: boolean;
      readonly freshCleanupAbort?: boolean;
    },
    signal: AbortSignal,
  ): Promise<AutomationResult> => {
    const rollback = async (reconcile: boolean): Promise<void> => {
      await set(deleteFailedEventAutomation$, args.summary.id);
      if (!reconcile) {
        return;
      }
      if (!args.freshCleanupAbort) {
        signal.throwIfAborted();
      }
      await set(
        reconcileAutomationEventWatches$,
        { automations: [args.automation] },
        args.freshCleanupAbort ? new AbortController().signal : signal,
      );
    };
    // eslint-disable-next-line api/signal-check-await -- Observe provider failure and finish the owned rollback before propagating cancellation.
    const watchResult = await onRejection(args.watch, async () => {
      await rollback(args.reconcileOnReject ?? false);
    });
    if (!args.freshCleanupAbort) {
      signal.throwIfAborted();
    }
    if (watchResult.kind === "ok") {
      signal.throwIfAborted();
      return { kind: "ok", summary: args.summary };
    }
    if (watchResult.kind === "superseded") {
      return { kind: "conflict", message: watchResult.message };
    }
    await rollback(!(args.skipReconcileOnFailure ?? false));
    signal.throwIfAborted();
    return { kind: "bad-request", message: watchResult.message };
  },
);

const createGmailEventAutomationForWorkflow$ = command(
  async (
    { set },
    args: {
      readonly context: CreateEventAutomationWorkflowContext;
      readonly input: CreateGmailEventAutomationInput;
    },
    signal: AbortSignal,
  ): Promise<AutomationResult> => {
    const owner = {
      orgId: args.input.orgId,
      userId: args.input.member.userId,
    };
    const eventConnectorId = await set(
      readWorkflowAutomationConnectorAccount$,
      { ...owner, workflowId: args.context.workflowId, connectorSlug: "gmail" },
      signal,
    );
    signal.throwIfAborted();
    if (eventConnectorId === null) {
      return {
        kind: "bad-request",
        message: "Connect Gmail before adding a Gmail event automation",
      };
    }
    const preparedConfig = await set(
      prepareGmailEventConfigForPersist$,
      {
        ...owner,
        connectorId: eventConnectorId,
        eventType: args.input.eventType,
        eventConfig: args.input.eventConfig,
      },
      signal,
    );
    signal.throwIfAborted();
    if (preparedConfig.kind !== "ok") {
      return preparedConfig;
    }
    const hadConsumer = args.input.enabled
      ? await set(
          hasEnabledGmailConsumer$,
          { ...owner, connectorId: eventConnectorId },
          signal,
        )
      : false;
    // eslint-disable-next-line api/signal-check-await -- Complete the committed automation handoff and its watch compensation before propagating cancellation.
    const created = await set(insertEventAutomation$, {
      ...args.context,
      input: { ...args.input, eventConfig: preparedConfig.eventConfig },
      currentTime: nowDate(),
      expectedEventConnectorId: eventConnectorId,
    });
    if (created.kind !== "ok") {
      return created.currentConnectorId === null
        ? {
            kind: "bad-request",
            message: "Connect Gmail before adding a Gmail event automation",
          }
        : {
            kind: "bad-request",
            message:
              "Gmail account selection changed; retry adding the automation",
          };
    }
    if (!args.input.enabled) {
      signal.throwIfAborted();
      return { kind: "ok", summary: created.summary };
    }
    signal.throwIfAborted();
    return await set(
      ensureCreatedAutomationWatch$,
      {
        summary: created.summary,
        automation: {
          orgId: owner.orgId,
          ownerUserId: owner.userId,
          eventType: args.input.eventType,
          eventConfig: preparedConfig.eventConfig,
          eventConnectorId,
        },
        watch: set(
          ensureGmailWatchForUser$,
          {
            ...owner,
            connectorId: eventConnectorId,
            forceRefresh: !hadConsumer,
          },
          signal,
        ),
      },
      signal,
    );
  },
);

const insertScheduleAutomation$ = command(
  async (
    { set },
    args: {
      readonly input: CreateScheduleAutomationInput;
      readonly workflowId: string;
      readonly columns: ScheduleColumns;
      readonly nextRunAt: Date | null;
      readonly currentTime: Date;
    },
    signal: AbortSignal,
  ): Promise<WorkflowAutomationSummary> => {
    const db = set(writeDb$);
    // The INSERT snapshot also reads an existing destination. No empty thread
    // is materialized; the first run still creates one when absent.
    const [row] = await db
      .insert(workflowAutomations)
      .values({
        orgId: args.input.orgId,
        workflowId: args.workflowId,
        ownerUserId: args.input.member.userId,
        kind: "schedule",
        eventType: null,
        eventConfig: null,
        scheduleType: args.columns.scheduleType,
        cronExpression: args.columns.cronExpression,
        intervalSeconds: args.columns.intervalSeconds,
        atTime: args.columns.atTime,
        timezone: args.columns.timezone,
        enabled: args.input.enabled,
        nextRunAt: args.nextRunAt,
        ...(args.input.autonomyBudget === undefined
          ? {}
          : { autonomyBudget: args.input.autonomyBudget }),
        createdAt: args.currentTime,
        updatedAt: args.currentTime,
      })
      .returning({
        ...workflowAutomationColumns(),
        chatThreadId: automationChatThreadSubquery({
          orgId: args.input.orgId,
          userId: args.input.member.userId,
          workflowId: args.workflowId,
        }),
      });
    signal.throwIfAborted();
    if (!row) {
      throw new Error("Failed to create workflow automation");
    }
    const schedule = rowToSchedule(row);
    return {
      ...rowSummaryBase(row, row.chatThreadId),
      kind: "schedule" as const,
      schedule,
      scheduleSummary: summarizeSchedule(schedule),
    };
  },
);

const requireActiveGithubInstallation$ = command(
  async (
    { get },
    args: {
      readonly orgId: string;
      readonly eventType: GithubAutomationEventType;
    },
    signal: AbortSignal,
  ): Promise<AutomationActionFailure | null> => {
    const [installation] = await get(db$)
      .select({ id: githubInstallations.id })
      .from(githubInstallations)
      .where(
        and(
          eq(githubInstallations.orgId, args.orgId),
          eq(githubInstallations.status, "active"),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (installation) {
      return null;
    }
    return {
      kind: "bad-request",
      message:
        args.eventType === "github-workflow-run-completed"
          ? "Install GitHub before creating GitHub workflow run automations"
          : "Install GitHub before creating GitHub webhook automations",
    };
  },
);

const createGithubWebhookEventAutomationForWorkflow$ = command(
  async (
    { set },
    args: {
      readonly context: CreateEventAutomationWorkflowContext;
      readonly input: CreateGithubEventAutomationInput;
    },
    signal: AbortSignal,
  ): Promise<AutomationResult> => {
    const missing = await set(
      requireActiveGithubInstallation$,
      { orgId: args.input.orgId, eventType: args.input.eventType },
      signal,
    );
    if (missing) {
      return missing;
    }
    // The create contract has already validated the config for this event type.
    const created = await set(insertEventAutomation$, {
      ...args.context,
      input: args.input,
      currentTime: nowDate(),
    });
    signal.throwIfAborted();
    return { kind: "ok", summary: requireCreatedEventAutomation(created) };
  },
);

function parseGoogleCalendarEventConfig(
  eventType: GoogleCalendarAutomationEventType,
  eventConfig: unknown,
): GoogleCalendarAutomationEventConfig {
  return GOOGLE_CALENDAR_EVENT_CONFIG_SCHEMAS[eventType].parse(eventConfig);
}

function safeParseGoogleCalendarEventConfig(
  eventType: GoogleCalendarAutomationEventType,
  eventConfig: unknown,
): GoogleCalendarAutomationEventConfig | null {
  const result =
    GOOGLE_CALENDAR_EVENT_CONFIG_SCHEMAS[eventType].safeParse(eventConfig);
  return result.success ? result.data : null;
}

const createGoogleCalendarEventAutomationForWorkflow$ = command(
  async (
    { set },
    args: {
      readonly context: CreateEventAutomationWorkflowContext;
      readonly input: CreateGoogleCalendarEventAutomationInput;
    },
    signal: AbortSignal,
  ): Promise<AutomationResult> => {
    const owner = {
      orgId: args.input.orgId,
      userId: args.input.member.userId,
    };
    const eventConnectorId = await set(
      readWorkflowAutomationConnectorAccount$,
      {
        ...owner,
        workflowId: args.context.workflowId,
        connectorSlug: "google-calendar",
      },
      signal,
    );
    signal.throwIfAborted();
    if (eventConnectorId === null) {
      return {
        kind: "bad-request",
        message:
          "Connect Google Calendar before adding a Google Calendar event automation",
      };
    }
    const parsedConfig = parseGoogleCalendarEventConfig(
      args.input.eventType,
      args.input.eventConfig,
    );
    const calendarId = await set(
      normalizeGoogleCalendarIdForConnector$,
      {
        ...owner,
        connectorId: eventConnectorId,
        calendarId: parsedConfig.calendarId,
      },
      signal,
    );
    signal.throwIfAborted();
    const preparedConfig = { ...parsedConfig, calendarId };
    const hadConsumer = args.input.enabled
      ? await set(
          hasEnabledGoogleCalendarConsumer$,
          { ...owner, connectorId: eventConnectorId, calendarId },
          signal,
        )
      : false;
    // eslint-disable-next-line api/signal-check-await -- Complete the committed automation handoff and its watch compensation before propagating cancellation.
    const created = await set(insertEventAutomation$, {
      ...args.context,
      input: { ...args.input, eventConfig: preparedConfig },
      currentTime: nowDate(),
      expectedEventConnectorId: eventConnectorId,
    });
    if (created.kind !== "ok") {
      return {
        kind: "bad-request",
        message:
          "Google Calendar account selection changed; retry adding the automation",
      };
    }
    if (!args.input.enabled) {
      signal.throwIfAborted();
      return { kind: "ok", summary: created.summary };
    }
    signal.throwIfAborted();
    return await set(
      ensureCreatedAutomationWatch$,
      {
        summary: created.summary,
        automation: {
          orgId: owner.orgId,
          ownerUserId: owner.userId,
          eventType: args.input.eventType,
          eventConfig: preparedConfig,
          eventConnectorId,
        },
        watch: set(
          ensureGoogleCalendarWatchForUser$,
          {
            ...owner,
            connectorId: eventConnectorId,
            calendarId,
            forceRefresh: !hadConsumer,
          },
          signal,
        ),
      },
      signal,
    );
  },
);

const createGoogleFormsEventAutomationForWorkflow$ = command(
  async (
    { set },
    args: {
      readonly context: CreateEventAutomationWorkflowContext;
      readonly input: CreateGoogleFormsEventAutomationInput;
    },
    signal: AbortSignal,
  ): Promise<AutomationResult> => {
    const { input, context } = args;
    const owner = { orgId: input.orgId, userId: input.member.userId };
    const connectorId = await set(
      readGoogleFormsActivationAccount$,
      { ...owner, workflowId: context.workflowId },
      signal,
    );
    signal.throwIfAborted();
    if (connectorId === null) {
      return {
        kind: "bad-request",
        message:
          "Connect Google Forms before adding a Google Forms response automation",
      };
    }
    const prepared = await set(
      prepareGoogleFormsResponseEventConfigForPersist$,
      { ...owner, connectorId, eventConfig: input.eventConfig },
      signal,
    );
    signal.throwIfAborted();
    if (prepared.kind !== "ok") {
      return prepared;
    }
    const watch = {
      ...owner,
      connectorId: prepared.eventConfig.connectorId,
      formId: prepared.eventConfig.form.id,
    };
    const hadConsumer = input.enabled
      ? await set(hasEnabledGoogleFormsConsumer$, watch, signal)
      : false;
    const inserted = await settle(
      set(insertEventAutomation$, {
        ...context,
        input: { ...input, eventConfig: prepared.eventConfig },
        currentTime: nowDate(),
      }),
      signal,
    );
    if (!inserted.ok) {
      if (inserted.error instanceof GoogleFormsAccountSelectionChangedError) {
        return {
          kind: "bad-request",
          message: "Google Forms account selection changed; retry the request",
        };
      }
      throw inserted.error;
    }
    const summary = requireCreatedEventAutomation(inserted.value);
    if (
      summary.kind !== "event" ||
      summary.eventType !== "google-forms-response-submitted"
    ) {
      throw new Error("Expected Google Forms workflow automation summary");
    }
    const resultSummary =
      prepared.warning === undefined
        ? summary
        : { ...summary, warning: prepared.warning };
    if (!input.enabled) {
      return { kind: "ok", summary: resultSummary };
    }
    return await set(
      ensureCreatedAutomationWatch$,
      {
        summary: resultSummary,
        automation: {
          orgId: owner.orgId,
          ownerUserId: owner.userId,
          eventType: "google-forms-response-submitted",
          eventConfig: prepared.eventConfig,
          eventConnectorId: prepared.eventConfig.connectorId,
        },
        watch: set(
          ensureGoogleFormsWatchForUser$,
          {
            ...watch,
            resetAutomationId: summary.id,
            seedCursor: prepared.seedCursor,
          },
          signal,
        ),
        skipReconcileOnFailure: hadConsumer,
      },
      signal,
    );
  },
);

const createGoogleMeetEventAutomationForWorkflow$ = command(
  async (
    { set },
    args: {
      readonly context: CreateEventAutomationWorkflowContext;
      readonly input: CreateGoogleMeetEventAutomationInput;
    },
    signal: AbortSignal,
  ): Promise<AutomationResult> => {
    const owner = {
      orgId: args.input.orgId,
      userId: args.input.member.userId,
    };
    const preparedConfig = googleMeetTranscriptGeneratedEventConfigSchema.parse(
      args.input.eventConfig,
    );
    const connectorId = await set(
      readWorkflowAutomationConnectorAccount$,
      {
        ...owner,
        workflowId: args.context.workflowId,
        connectorSlug: "google-meet",
      },
      signal,
    );
    signal.throwIfAborted();
    if (args.input.enabled && connectorId === null) {
      return {
        kind: "bad-request",
        message:
          "Connect Google Meet before adding a Google Meet event automation",
      };
    }
    // eslint-disable-next-line api/signal-check-await -- Complete the committed automation handoff and its watch compensation before propagating cancellation.
    const created = await set(insertEventAutomation$, {
      ...args.context,
      input: { ...args.input, eventConfig: preparedConfig },
      currentTime: nowDate(),
      ...(args.input.enabled && connectorId !== null
        ? { expectedEventConnectorId: connectorId }
        : {}),
    });
    if (created.kind !== "ok") {
      return {
        kind: "bad-request",
        message: "Google Meet account selection changed; retry the request",
      };
    }
    if (!args.input.enabled) {
      return { kind: "ok", summary: created.summary };
    }
    if (connectorId === null) {
      throw new Error("Enabled Google Meet automation lost account projection");
    }
    return await set(
      ensureCreatedAutomationWatch$,
      {
        summary: created.summary,
        automation: {
          orgId: owner.orgId,
          ownerUserId: owner.userId,
          eventType: args.input.eventType,
          eventConfig: preparedConfig,
          eventConnectorId: connectorId,
        },
        watch: set(
          ensureGoogleMeetTranscriptGeneratedSubscriptionForUser$,
          { ...owner, connectorId },
          signal,
        ),
        reconcileOnReject: true,
        freshCleanupAbort: true,
      },
      signal,
    );
  },
);

const createNotionEventAutomationForWorkflow$ = command(
  async (
    { set },
    args: {
      readonly context: CreateEventAutomationWorkflowContext;
      readonly input: CreateNotionEventAutomationInput;
    },
    signal: AbortSignal,
  ): Promise<AutomationResult> => {
    const eventConnectorId = await set(
      readWorkflowAutomationConnectorAccount$,
      {
        orgId: args.input.orgId,
        userId: args.input.member.userId,
        workflowId: args.context.workflowId,
        connectorSlug: "notion",
      },
      signal,
    );
    signal.throwIfAborted();
    if (eventConnectorId === null) {
      return {
        kind: "bad-request",
        message: "Connect Notion before adding a Notion event automation",
      };
    }
    const owner = {
      orgId: args.input.orgId,
      userId: args.input.member.userId,
      connectorId: eventConnectorId,
    };
    const { eventConfig } = args.input;
    const preparedConfig =
      eventConfig.event === "child_page_created"
        ? await set(
            prepareNotionChildPageEventConfigForPersist$,
            { ...owner, eventConfig },
            signal,
          )
        : eventConfig.event === "database_item_created"
          ? await set(
              prepareNotionDatabaseItemEventConfigForPersist$,
              { ...owner, eventConfig },
              signal,
            )
          : await set(
              prepareNotionPageContentUpdatedEventConfigForPersist$,
              { ...owner, eventConfig },
              signal,
            );
    signal.throwIfAborted();
    if (preparedConfig.kind !== "ok") {
      return preparedConfig;
    }
    const created = await set(insertEventAutomation$, {
      ...args.context,
      input: { ...args.input, eventConfig: preparedConfig.eventConfig },
      currentTime: nowDate(),
      expectedEventConnectorId: eventConnectorId,
    });
    signal.throwIfAborted();
    return created.kind === "ok"
      ? { kind: "ok", summary: created.summary }
      : {
          kind: "bad-request",
          message:
            "Notion account selection changed; retry adding the automation",
        };
  },
);

const createChatRunFinishedEventAutomationForWorkflow$ = command(
  async (
    { get, set },
    args: {
      readonly context: CreateEventAutomationWorkflowContext;
      readonly input: CreateChatRunFinishedEventAutomationInput;
    },
    signal: AbortSignal,
  ): Promise<AutomationResult> => {
    // The watched thread must belong to the automation owner: the run's final
    // output is surfaced to the workflow run, so cross-user watching would leak
    // another user's conversation.
    const [thread] = await get(db$)
      .select({
        userId: chatThreads.userId,
        automationThreadId: workflowUserAutomationThreads.chatThreadId,
      })
      .from(chatThreads)
      .leftJoin(
        workflowUserAutomationThreads,
        workflowUserAutomationThreadOwnerCondition({
          orgId: args.input.orgId,
          userId: args.input.member.userId,
          workflowId: args.context.workflowId,
        }),
      )
      .where(eq(chatThreads.id, args.input.eventConfig.chatThreadId))
      .limit(1);
    signal.throwIfAborted();
    if (!thread || thread.userId !== args.input.member.userId) {
      return {
        kind: "bad-request",
        message: `Chat thread not found: ${args.input.eventConfig.chatThreadId}`,
      };
    }
    if (thread.automationThreadId === args.input.eventConfig.chatThreadId) {
      return {
        kind: "bad-request",
        message:
          "A workflow cannot watch run-finished events from its own chat thread",
      };
    }
    const created = await set(insertEventAutomation$, {
      ...args.context,
      input: args.input,
      currentTime: nowDate(),
    });
    signal.throwIfAborted();
    return { kind: "ok", summary: requireCreatedEventAutomation(created) };
  },
);

// The event key selects both the validated input and the command that accepts it.
const createByEventType: Readonly<{
  [T in WorkflowAutomationEventType]: Command<
    Promise<AutomationResult>,
    [
      {
        readonly context: CreateEventAutomationWorkflowContext;
        readonly input: EventInputs[T];
      },
      AbortSignal,
    ]
  >;
}> = {
  "chat-run-finished": createChatRunFinishedEventAutomationForWorkflow$,
  "webhook-received": createWebhookEventAutomationForWorkflow$,
  "github-workflow-run-completed":
    createGithubWebhookEventAutomationForWorkflow$,
  "github-deployment-status-created":
    createGithubWebhookEventAutomationForWorkflow$,
  "github-issue-comment-created":
    createGithubWebhookEventAutomationForWorkflow$,
  "github-pull-request": createGithubWebhookEventAutomationForWorkflow$,
  "github-pull-request-review-submitted":
    createGithubWebhookEventAutomationForWorkflow$,
  "github-workflow-job-completed":
    createGithubWebhookEventAutomationForWorkflow$,
  "google-calendar-event-created":
    createGoogleCalendarEventAutomationForWorkflow$,
  "google-calendar-event-updated":
    createGoogleCalendarEventAutomationForWorkflow$,
  "google-calendar-event-cancelled":
    createGoogleCalendarEventAutomationForWorkflow$,
  "google-forms-response-submitted":
    createGoogleFormsEventAutomationForWorkflow$,
  "google-meet-transcript-generated":
    createGoogleMeetEventAutomationForWorkflow$,
  "notion-child-page-created": createNotionEventAutomationForWorkflow$,
  "notion-database-item-created": createNotionEventAutomationForWorkflow$,
  "notion-page-content-updated": createNotionEventAutomationForWorkflow$,
  "gmail-new-message": createGmailEventAutomationForWorkflow$,
  "gmail-label-applied": createGmailEventAutomationForWorkflow$,
};

const createEventAutomationForWorkflow$ = command(
  async <T extends WorkflowAutomationEventType>(
    { set }: { readonly set: Setter },
    args: {
      readonly input: EventInputs[T] & { readonly eventType: T };
      readonly workflowId: string;
      readonly workflowTitle: string;
      readonly automationId?: string;
    },
    signal: AbortSignal,
  ): Promise<AutomationResult> => {
    const { input, ...workflow } = args;
    const threadPreparation = await set(
      prepareWorkflowUserAutomationThread$,
      {
        orgId: input.orgId,
        userId: input.member.userId,
        workflowId: workflow.workflowId,
        workflowTitle: workflow.workflowTitle,
      },
      signal,
    );
    const context = { ...workflow, threadPreparation };
    const create$ = createByEventType[input.eventType];
    return await set(create$, { context, input }, signal);
  },
);

export const createWorkflowAutomation$ = command(
  async (
    { set },
    args: CreateAutomationInput,
    signal: AbortSignal,
  ): Promise<AutomationResult> => {
    const visible = await set(
      loadVisibleWorkflowById$,
      {
        orgId: args.orgId,
        member: args.member,
        workflowId: args.workflowId,
      },
      signal,
    );
    signal.throwIfAborted();
    if (!visible) {
      return { kind: "not-found" };
    }
    const { workflow } = visible;
    if (workflow.officialDefinitionName !== null) {
      return {
        kind: "conflict",
        message: OFFICIAL_WORKFLOW_AUTOMATION_READ_ONLY_MESSAGE,
      };
    }
    if (!automationCreateInputIsSchedule(args)) {
      const result = await set(
        createEventAutomationForWorkflow$,
        {
          input: args,
          workflowId: workflow.id,
          workflowTitle: workflow.displayName ?? workflow.name,
        },
        signal,
      );
      signal.throwIfAborted();
      if (result.kind === "ok") {
        await publishThreadBoundWorkflowAutomationChanged(
          result.summary.ownerUserId,
          result.summary.chatThreadId,
        );
        signal.throwIfAborted();
      }
      return result;
    }
    const now = nowDate();
    const scheduleError = validateSchedule(args.schedule, now);
    if (scheduleError) {
      return { kind: "bad-request", message: scheduleError };
    }
    const cols = scheduleToColumns(args.schedule);
    const nextRunAt = resolveNextRunAt(args.schedule, args.enabled, now);
    const summary = await set(
      insertScheduleAutomation$,
      {
        input: args,
        workflowId: workflow.id,
        columns: cols,
        nextRunAt,
        currentTime: now,
      },
      signal,
    );
    signal.throwIfAborted();
    await publishThreadBoundWorkflowAutomationChanged(
      summary.ownerUserId,
      summary.chatThreadId,
    );
    signal.throwIfAborted();
    return { kind: "ok", summary };
  },
);

interface OwnedAutomation {
  readonly officialDefinitionName: string | null;
  readonly automation: AutomationRow;
  readonly chatThreadId: string | null;
}

async function publishThreadBoundWorkflowAutomationChanged(
  userId: string,
  chatThreadId: string | null,
): Promise<void> {
  if (chatThreadId === null) {
    return;
  }
  await publishChatThreadAutomationsChangedSafely(userId, chatThreadId);
}

export const loadOwnedAutomation$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly member: WorkflowMember;
      readonly automationId: string;
    },
    signal: AbortSignal,
  ): Promise<OwnedAutomation | AutomationActionFailure> => {
    const visible = await set(
      loadVisibleAutomation$,
      {
        orgId: args.orgId,
        userId: args.member.userId,
        automationId: args.automationId,
      },
      signal,
    );
    if (
      !visible ||
      (visible.automation.kind === "event" &&
        !supportedAutomationEventType(visible.automation.eventType))
    ) {
      return { kind: "not-found" };
    }
    if (visible.automation.ownerUserId !== args.member.userId) {
      return {
        kind: "forbidden",
        message: "Only the automation owner can manage this automation",
      };
    }
    return visible;
  },
);

type UpdatableAutomationEventConfig =
  | GmailAutomationEventConfig
  | GithubAutomationEventConfig
  | GoogleCalendarAutomationEventConfig;

interface UpdateAutomationInput {
  readonly orgId: string;
  readonly member: WorkflowMember;
  readonly automationId: string;
  readonly schedule?: WorkflowSchedule;
  readonly eventConfig?: UpdatableAutomationEventConfig;
}

const prepareGithubAutomationEventConfig$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly eventType: GithubAutomationEventType;
      readonly eventConfig: unknown;
    },
    signal: AbortSignal,
  ) => {
    const eventConfig = parseGithubWebhookAutomationConfig(
      args.eventType,
      args.eventConfig,
    );
    if (!eventConfig) {
      return {
        kind: "bad-request" as const,
        message: "eventConfig must match the GitHub automation type",
      };
    }
    const missing = await set(
      requireActiveGithubInstallation$,
      { orgId: args.orgId, eventType: args.eventType },
      signal,
    );
    return missing ?? { kind: "ok" as const, eventConfig };
  },
);

const persistGmailEventConfiguration$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly workflowId: string;
      readonly automationId: string;
      readonly connectorId: string;
      readonly eventConfig: GmailAutomationEventConfig;
    },
    signal: AbortSignal,
  ): Promise<WorkflowAutomationSummary | null> => {
    const settled = await settle(
      // Publish the account only while it is still the workflow's
      // selection/default; zero rows means it changed.
      set(writeDb$)
        .update(workflowAutomations)
        .set({
          eventConfig: args.eventConfig,
          eventConnectorId: args.connectorId,
          updatedAt: nowDate(),
        })
        .where(
          and(
            eq(workflowAutomations.id, args.automationId),
            eq(workflowAutomations.orgId, args.orgId),
            eq(workflowAutomations.ownerUserId, args.userId),
            gmailSelectedAccountCondition(args),
          ),
        )
        .returning({
          ...workflowAutomationColumns(),
          chatThreadId: automationChatThreadSubquery(args),
        }),
    );
    signal.throwIfAborted();
    if (!settled.ok && !isAutomationEventConnectorMissing(settled.error)) {
      throw settled.error;
    }
    const row = settled.ok ? settled.value[0] : null;
    return row ? eventRowToSummary(row, row.chatThreadId) : null;
  },
);

const updateGmailEventAutomationForWorkflow$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly member: WorkflowMember;
      readonly automation: AutomationRow & {
        readonly eventType: GmailAutomationEventType;
      };
      readonly eventConfig: UpdatableAutomationEventConfig;
    },
    signal: AbortSignal,
  ): Promise<AutomationResult> => {
    const parsedConfig =
      args.automation.eventType === "gmail-label-applied"
        ? gmailLabelAppliedEventConfigSchema.safeParse(args.eventConfig)
        : gmailNewMessageEventConfigSchema.safeParse(args.eventConfig);
    if (!parsedConfig.success) {
      return {
        kind: "bad-request",
        message: "eventConfig must be a Gmail event config",
      };
    }
    const owner = { orgId: args.orgId, userId: args.member.userId };
    const eventConnectorId = await set(
      readWorkflowAutomationConnectorAccount$,
      {
        ...owner,
        workflowId: args.automation.workflowId,
        connectorSlug: "gmail",
      },
      signal,
    );
    signal.throwIfAborted();
    if (eventConnectorId === null) {
      return {
        kind: "bad-request",
        message: "Connect Gmail before using Gmail event automations",
      };
    }
    const preparedConfig = await set(
      prepareGmailEventConfigForPersist$,
      {
        ...owner,
        connectorId: eventConnectorId,
        eventType: args.automation.eventType,
        eventConfig: parsedConfig.data,
      },
      signal,
    );
    signal.throwIfAborted();
    if (preparedConfig.kind !== "ok") {
      return preparedConfig;
    }
    const summary = await set(
      persistGmailEventConfiguration$,
      {
        ...owner,
        workflowId: args.automation.workflowId,
        automationId: args.automation.id,
        connectorId: eventConnectorId,
        eventConfig: preparedConfig.eventConfig,
      },
      signal,
    );
    if (summary === null) {
      return {
        kind: "bad-request",
        message: "Gmail account selection changed; retry the update",
      };
    }
    if (args.automation.enabled) {
      await bestEffort(
        set(
          reconcileAutomationEventWatches$,
          {
            automations: [
              {
                orgId: args.orgId,
                ownerUserId: args.member.userId,
                eventType: args.automation.eventType,
                eventConfig: preparedConfig.eventConfig,
                eventConnectorId,
              },
            ],
          },
          signal,
        ),
        signal,
      );
    }
    return { kind: "ok", summary };
  },
);

interface GoogleCalendarAutomationUpdateArgs {
  readonly orgId: string;
  readonly member: WorkflowMember;
  readonly automation: AutomationRow & {
    readonly eventType: GoogleCalendarAutomationEventType;
  };
  readonly eventConfig: UpdatableAutomationEventConfig;
}

const persistGoogleCalendarAutomationReconfiguration$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly source: AutomationRow;
      readonly eventConnectorId: string;
      readonly eventConfig: GoogleCalendarAutomationEventConfig;
    },
    signal: AbortSignal,
  ): Promise<
    | {
        readonly kind: "ok";
        readonly summary: WorkflowAutomationSummary;
      }
    | { readonly kind: "account-changed" }
    | { readonly kind: "automation-changed" }
  > => {
    const settled = await settle(
      set(writeDb$)
        .update(workflowAutomations)
        .set({
          eventConfig: args.eventConfig,
          eventConnectorId: args.eventConnectorId,
          updatedAt: nowDate(),
        })
        .where(
          and(
            eq(workflowAutomations.orgId, args.orgId),
            eq(workflowAutomations.id, args.source.id),
          ),
        )
        .returning({
          ...workflowAutomationColumns(),
          chatThreadId: automationChatThreadSubquery({
            orgId: args.source.orgId,
            userId: args.source.ownerUserId,
            workflowId: args.source.workflowId,
          }),
        }),
    );
    signal.throwIfAborted();
    if (!settled.ok) {
      if (isAutomationEventConnectorMissing(settled.error)) {
        return { kind: "account-changed" };
      }
      throw settled.error;
    }
    const [row] = settled.value;
    if (!row) {
      return { kind: "automation-changed" };
    }
    return {
      kind: "ok",
      summary: await set(
        rowToSummary$,
        row,
        { chatThreadId: row.chatThreadId },
        signal,
      ),
    };
  },
);

const updateGoogleCalendarEventAutomationForWorkflow$ = command(
  async (
    { set },
    args: GoogleCalendarAutomationUpdateArgs,
    signal: AbortSignal,
  ): Promise<AutomationResult> => {
    const parsedConfig = safeParseGoogleCalendarEventConfig(
      args.automation.eventType,
      args.eventConfig,
    );
    if (parsedConfig === null) {
      return {
        kind: "bad-request",
        message: "eventConfig must match the Google Calendar automation type",
      };
    }
    const owner = { orgId: args.orgId, userId: args.member.userId };
    const eventConnectorId = await set(
      readWorkflowAutomationConnectorAccount$,
      {
        ...owner,
        workflowId: args.automation.workflowId,
        connectorSlug: "google-calendar",
      },
      signal,
    );
    signal.throwIfAborted();
    if (eventConnectorId === null) {
      return {
        kind: "bad-request",
        message:
          "Connect Google Calendar before using Google Calendar event automations",
      };
    }
    const calendarId = await set(
      normalizeGoogleCalendarIdForConnector$,
      {
        ...owner,
        connectorId: eventConnectorId,
        calendarId: parsedConfig.calendarId,
      },
      signal,
    );
    signal.throwIfAborted();
    const eventConfig = { ...parsedConfig, calendarId };
    const previousConfig = parseGoogleCalendarEventConfig(
      args.automation.eventType,
      args.automation.eventConfig,
    );
    const previousTarget =
      args.automation.eventConnectorId === null
        ? null
        : {
            connectorId: args.automation.eventConnectorId,
            calendarId: previousConfig.calendarId,
          };
    const targetChanged =
      previousTarget === null ||
      previousTarget.connectorId !== eventConnectorId ||
      previousTarget.calendarId !== eventConfig.calendarId;
    const releaseStagedTarget = async (
      target: StagedGoogleCalendarWatchTarget | null,
    ): Promise<void> => {
      if (target === null) {
        return;
      }
      await bestEffort(
        set(
          releaseStagedGoogleCalendarWatchTarget$,
          { stagedTarget: target },
          new AbortController().signal,
        ),
      );
    };
    let stagedTarget: StagedGoogleCalendarWatchTarget | null = null;
    if (args.automation.enabled && targetChanged) {
      const staged = await set(
        stageGoogleCalendarWatchTargetForReconfiguration$,
        { ...owner, connectorId: eventConnectorId, calendarId },
        signal,
      );
      if (staged.kind !== "ok") {
        signal.throwIfAborted();
        return { kind: "bad-request", message: staged.message };
      }
      stagedTarget = staged.stagedTarget;
      if (signal.aborted) {
        await releaseStagedTarget(stagedTarget);
        signal.throwIfAborted();
      }
    }
    const persistence = set(
      persistGoogleCalendarAutomationReconfiguration$,
      {
        orgId: args.orgId,
        source: args.automation,
        eventConnectorId,
        eventConfig,
      },
      signal,
    );
    const persisted =
      stagedTarget === null
        ? await persistence
        : await onRejection(persistence, () => {
            return releaseStagedTarget(stagedTarget);
          });
    if (persisted.kind !== "ok") {
      await releaseStagedTarget(stagedTarget);
      signal.throwIfAborted();
      return {
        kind: "bad-request",
        message:
          persisted.kind === "account-changed"
            ? "Google Calendar account selection changed; retry the update"
            : "Google Calendar automation changed; retry the update",
      };
    }
    if (targetChanged && previousTarget !== null) {
      await bestEffort(
        set(
          reconcileGoogleCalendarWatchTarget$,
          { ...previousTarget },
          new AbortController().signal,
        ),
      );
    }
    return { kind: "ok", summary: persisted.summary };
  },
);

const NON_UPDATABLE_EVENT_MESSAGES: Readonly<Record<string, string>> = {
  "webhook-received": "Webhook event automations cannot be updated",
  "google-forms-response-submitted":
    "this trigger has no updatable fields; delete it and create a new one",
  "google-meet-transcript-generated":
    "Google Meet event automations cannot be updated",
};

const updateEventAutomationForWorkflow$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly member: WorkflowMember;
      readonly automation: AutomationRow;
      readonly eventConfig?: UpdatableAutomationEventConfig;
    },
    signal: AbortSignal,
  ): Promise<AutomationResult> => {
    const nonUpdatableMessage =
      args.automation.eventType !== null
        ? NON_UPDATABLE_EVENT_MESSAGES[args.automation.eventType]
        : undefined;
    if (nonUpdatableMessage !== undefined) {
      return { kind: "bad-request", message: nonUpdatableMessage };
    }
    if (args.eventConfig === undefined) {
      return {
        kind: "bad-request",
        message: "eventConfig is required for event automations",
      };
    }
    if (supportedGoogleCalendarEventType(args.automation.eventType)) {
      return await set(
        updateGoogleCalendarEventAutomationForWorkflow$,
        {
          ...args,
          automation: {
            ...args.automation,
            eventType: args.automation.eventType,
          },
          eventConfig: args.eventConfig,
        },
        signal,
      );
    }
    if (supportedGithubEventType(args.automation.eventType)) {
      const prepared = await set(
        prepareGithubAutomationEventConfig$,
        {
          orgId: args.orgId,
          eventType: args.automation.eventType,
          eventConfig: args.eventConfig,
        },
        signal,
      );
      signal.throwIfAborted();
      if (prepared.kind !== "ok") {
        return prepared;
      }
      const [row] = await set(writeDb$)
        .update(workflowAutomations)
        .set({ eventConfig: prepared.eventConfig, updatedAt: nowDate() })
        .where(eq(workflowAutomations.id, args.automation.id))
        .returning({
          ...workflowAutomationColumns(),
          chatThreadId: automationChatThreadSubquery({
            orgId: args.automation.orgId,
            userId: args.automation.ownerUserId,
            workflowId: args.automation.workflowId,
          }),
        });
      signal.throwIfAborted();
      if (!row) {
        throw new Error("Failed to update workflow automation");
      }
      const summary = eventRowToSummary(row, row.chatThreadId);
      if (!summary) {
        throw new Error("Unsupported GitHub workflow automation event");
      }
      return { kind: "ok", summary };
    }
    if (!supportedGmailEventType(args.automation.eventType)) {
      return { kind: "not-found" };
    }
    return await set(
      updateGmailEventAutomationForWorkflow$,
      {
        ...args,
        automation: {
          ...args.automation,
          eventType: args.automation.eventType,
        },
        eventConfig: args.eventConfig,
      },
      signal,
    );
  },
);

export const updateWorkflowAutomation$ = command(
  async (
    { set },
    args: UpdateAutomationInput,
    signal: AbortSignal,
  ): Promise<AutomationResult> => {
    const writeDb = set(writeDb$);
    const owned = await set(
      loadOwnedAutomation$,
      {
        orgId: args.orgId,
        member: args.member,
        automationId: args.automationId,
      },
      signal,
    );
    signal.throwIfAborted();
    if ("kind" in owned) {
      return owned;
    }
    const { automation } = owned;
    if (automation.officialBlueprintKey !== null) {
      return {
        kind: "conflict",
        message: OFFICIAL_WORKFLOW_AUTOMATION_READ_ONLY_MESSAGE,
      };
    }

    if (automation.kind === "event") {
      return await set(
        updateEventAutomationForWorkflow$,
        {
          orgId: args.orgId,
          member: args.member,
          automation,
          eventConfig: args.eventConfig,
        },
        signal,
      );
    }

    if (args.schedule === undefined) {
      return {
        kind: "bad-request",
        message: "schedule is required for schedule automations",
      };
    }
    const now = nowDate();
    const scheduleError = validateSchedule(args.schedule, now);
    if (scheduleError) {
      return { kind: "bad-request", message: scheduleError };
    }
    const cols = scheduleToColumns(args.schedule);
    const nextRunAt = resolveNextRunAt(
      args.schedule,
      automation.enabled,
      now,
      automation.lastRunAt,
    );

    const [row] = await writeDb
      .update(workflowAutomations)
      .set({
        scheduleType: cols.scheduleType,
        cronExpression: cols.cronExpression,
        intervalSeconds: cols.intervalSeconds,
        atTime: cols.atTime,
        timezone: cols.timezone,
        nextRunAt,
        updatedAt: now,
      })
      .where(eq(workflowAutomations.id, automation.id))
      .returning({
        ...workflowAutomationColumns(),
        chatThreadId: automationChatThreadSubquery({
          orgId: automation.orgId,
          userId: automation.ownerUserId,
          workflowId: automation.workflowId,
        }),
      });
    signal.throwIfAborted();
    if (!row) {
      throw new Error("Failed to update workflow automation");
    }
    return {
      kind: "ok",
      summary: await set(
        rowToSummary$,
        row,
        { chatThreadId: row.chatThreadId },
        signal,
      ),
    };
  },
);

export interface AutomationActionInput {
  readonly orgId: string;
  readonly member: WorkflowMember;
  readonly automationId: string;
  readonly sourceRunId?: string;
  readonly inheritedAutonomyBudget?: number;
}
export const deleteWorkflowAutomation$ = command(
  async (
    { set },
    args: AutomationActionInput,
    signal: AbortSignal,
  ): Promise<AutomationResult> => {
    const writeDb = set(writeDb$);
    const owned = await set(loadOwnedAutomation$, args, signal);
    signal.throwIfAborted();
    if ("kind" in owned) {
      return owned;
    }
    if (owned.automation.officialBlueprintKey !== null) {
      return {
        kind: "conflict",
        message: OFFICIAL_WORKFLOW_AUTOMATION_READ_ONLY_MESSAGE,
      };
    }
    // Keep the bound thread and claimed turns; retire only pending inputs.
    await writeDb
      .delete(workflowAutomations)
      .where(eq(workflowAutomations.id, owned.automation.id));
    signal.throwIfAborted();
    const revokedPublications = await set(
      revokeDeletedWorkflowAutomationInputs$,
      { orgId: args.orgId, automationId: owned.automation.id },
      signal,
    );
    for (const publication of revokedPublications) {
      waitUntil(set(projectCommittedChatThreadSearch$, publication, signal));
    }
    signal.throwIfAborted();
    await set(
      reconcileAutomationEventWatches$,
      { automations: [owned.automation] },
      signal,
    );
    signal.throwIfAborted();
    await publishThreadBoundWorkflowAutomationChanged(
      args.member.userId,
      owned.chatThreadId,
    );
    signal.throwIfAborted();
    return { kind: "deleted" };
  },
);

const enabledWatchHadConsumer$ = command(
  async (
    { set },
    args: { readonly automation: AutomationRow },
    signal: AbortSignal,
  ): Promise<boolean> => {
    const { automation } = args;
    if (automation.eventConnectorId === null) {
      return false;
    }
    const target = {
      orgId: automation.orgId,
      userId: automation.ownerUserId,
      connectorId: automation.eventConnectorId,
    };
    if (supportedGmailEventType(automation.eventType)) {
      return await set(hasEnabledGmailConsumer$, target, signal);
    }
    if (!supportedGoogleCalendarEventType(automation.eventType)) {
      return false;
    }
    const config = parseGoogleCalendarEventConfig(
      automation.eventType,
      automation.eventConfig,
    );
    return await set(
      hasEnabledGoogleCalendarConsumer$,
      { ...target, calendarId: config.calendarId },
      signal,
    );
  },
);

const ensureEnabledAutomationEventWatch$ = command(
  async (
    { set },
    args: {
      readonly automation: AutomationRow;
      readonly hadConsumer: boolean;
    },
    signal: AbortSignal,
  ): Promise<AutomationActionFailure | null> => {
    const { automation } = args;
    const provider = workflowAutomationAccountConnectorSlug(
      automation.eventType,
    );
    if (
      provider !== "gmail" &&
      provider !== "google-meet" &&
      provider !== "google-calendar"
    ) {
      return null;
    }
    if (automation.eventConnectorId === null) {
      return {
        kind: "bad-request",
        message: ENABLED_AUTOMATION_UNAVAILABLE_MESSAGES[provider],
      };
    }
    const target = {
      orgId: automation.orgId,
      userId: automation.ownerUserId,
      connectorId: automation.eventConnectorId,
    };
    const result =
      provider === "gmail"
        ? await set(
            ensureGmailWatchForUser$,
            { ...target, forceRefresh: !args.hadConsumer },
            signal,
          )
        : provider === "google-meet"
          ? await set(
              ensureGoogleMeetTranscriptGeneratedSubscriptionForUser$,
              target,
              signal,
            )
          : await set(
              ensureGoogleCalendarWatchForUser$,
              {
                ...target,
                calendarId: parseGoogleCalendarEventConfig(
                  automation.eventType as GoogleCalendarAutomationEventType,
                  automation.eventConfig,
                ).calendarId,
                forceRefresh: !args.hadConsumer,
              },
              signal,
            );
    return result.kind === "ok"
      ? null
      : { kind: "bad-request", message: result.message };
  },
);

const ensureEnabledAutomationEventWatchWithRollback$ = command(
  async (
    { set },
    args: {
      readonly previousAutomation: AutomationRow;
      readonly enabledAutomation: AutomationRow;
      readonly hadConsumer: boolean;
    },
    signal: AbortSignal,
  ): Promise<AutomationActionFailure | null> => {
    const rollback = async (): Promise<void> => {
      await set(writeDb$)
        .update(workflowAutomations)
        .set({
          enabled: args.previousAutomation.enabled,
          nextRunAt: args.previousAutomation.nextRunAt,
          updatedAt: nowDate(),
        })
        .where(eq(workflowAutomations.id, args.previousAutomation.id));
      await set(
        reconcileAutomationEventWatches$,
        { automations: [args.enabledAutomation] },
        new AbortController().signal,
      );
    };
    // Finish compensating an interrupted subscription with the cleanup signal.
    const failure = await onRejection(
      set(
        ensureEnabledAutomationEventWatch$,
        {
          automation: args.enabledAutomation,
          hadConsumer: args.hadConsumer,
        },
        signal,
      ),
      rollback,
    );
    if (signal.aborted) {
      await rollback();
      signal.throwIfAborted();
    }
    if (failure && failure.kind !== "conflict") {
      await rollback();
    }
    signal.throwIfAborted();
    return failure;
  },
);
type AccountFailure =
  | {
      readonly status: "unavailable";
      readonly provider: WorkflowAutomationAccountConnectorSlug;
    }
  | { readonly status: "notion-account-changed" };

type EnabledAutomationAccountProjection =
  | AccountFailure
  | { readonly status: "ok"; readonly required: false }
  | {
      readonly status: "ok";
      readonly required: true;
      readonly eventConnectorId: string;
      readonly eventConfig: WorkflowAutomationEventConfig;
    };

const ENABLED_AUTOMATION_UNAVAILABLE_MESSAGES: Readonly<
  Record<WorkflowAutomationAccountConnectorSlug, string>
> = {
  gmail: "Connect Gmail before using Gmail event automations",
  "google-calendar":
    "Connect Google Calendar before using Google Calendar event automations",
  "google-forms":
    "Connect Google Forms before using Google Forms response automations",
  "google-meet":
    "Connect Google Meet before using Google Meet event automations",
  notion: "Connect Notion before using Notion event automations",
};

/** Read the selected account immediately before the local enable commit. */
const readEnabledAutomationAccountProjection$ = command(
  async (
    { set },
    automation: AutomationRow,
    signal: AbortSignal,
  ): Promise<EnabledAutomationAccountProjection> => {
    const provider = workflowAutomationAccountConnectorSlug(
      automation.eventType,
    );
    if (provider === null) {
      return { status: "ok", required: false };
    }
    const eventConnectorId = await set(
      readWorkflowAutomationConnectorAccount$,
      {
        orgId: automation.orgId,
        userId: automation.ownerUserId,
        workflowId: automation.workflowId,
        connectorSlug: provider,
      },
      signal,
    );
    signal.throwIfAborted();
    if (eventConnectorId === null) {
      return { status: "unavailable", provider };
    }
    if (
      provider === "notion" &&
      automation.eventConnectorId !== eventConnectorId
    ) {
      return { status: "notion-account-changed" };
    }
    let eventConfig: WorkflowAutomationEventConfig | null =
      automation.eventConfig;
    if (provider === "notion") {
      eventConfig = notionConfigWithConnectorId(
        automation.eventType,
        automation.eventConfig,
        eventConnectorId,
      );
    } else if (provider === "google-calendar") {
      if (!supportedGoogleCalendarEventType(automation.eventType)) {
        throw new Error("Expected a Google Calendar event automation");
      }
      const parsedConfig = parseGoogleCalendarEventConfig(
        automation.eventType,
        automation.eventConfig,
      );
      const calendarId = await set(
        normalizeGoogleCalendarIdForConnector$,
        {
          orgId: automation.orgId,
          userId: automation.ownerUserId,
          connectorId: eventConnectorId,
          calendarId: parsedConfig.calendarId,
        },
        signal,
      );
      signal.throwIfAborted();
      eventConfig = { ...parsedConfig, calendarId };
    }
    if (eventConfig === null) {
      throw new Error("Enabled connector automation config is incomplete");
    }
    return { status: "ok", required: true, eventConnectorId, eventConfig };
  },
);

type AutomationRowWithThread = AutomationRow & {
  readonly chatThreadId: string | null;
};

type PersistEnabledWorkflowAutomationResult =
  | { readonly status: "team-required" }
  | { readonly status: "conflict" }
  | AccountFailure
  | { readonly status: "account-changed" }
  | {
      readonly status: "ok";
      readonly row: AutomationRowWithThread | undefined;
    };

function enabledWorkflowAutomationValues(
  args: {
    readonly automation: AutomationRow;
    readonly nextRunAt: Date | null;
    readonly now: Date;
    readonly inheritedAutonomyBudget?: number;
  },
  accountProjection: Extract<
    EnabledAutomationAccountProjection,
    { readonly status: "ok" }
  >,
) {
  return {
    enabled: true,
    ...(accountProjection.required
      ? {
          eventConnectorId: accountProjection.eventConnectorId,
          eventConfig: accountProjection.eventConfig,
        }
      : {}),
    nextRunAt: args.nextRunAt,
    ...(args.automation.officialBlueprintKey === null
      ? { consecutiveFailures: 0 }
      : {}),
    updatedAt: args.now,
    ...(args.automation.officialBlueprintKey !== null
      ? { officialIntendedEnabled: true }
      : args.inheritedAutonomyBudget === undefined
        ? {}
        : { autonomyBudget: args.inheritedAutonomyBudget }),
  };
}
function enabledAutomationCommitResult(
  automation: AutomationRow,
  row: AutomationRowWithThread | undefined,
): PersistEnabledWorkflowAutomationResult {
  return !row && automation.officialBlueprintKey !== null
    ? { status: "conflict" }
    : { status: "ok", row };
}

function enabledWebhookEntitlementPlan(orgId: string) {
  const query = new QueryBuilder();
  const entitlement = query.$with("enable_entitlement").as(
    query
      .select({
        allowed: orgPlanEntitlements.workflowWebhookTriggerAllowed,
        restricted: orgPlanEntitlements.restrictedBuiltInModels,
      })
      .from(orgPlanEntitlements)
      .where(eq(orgPlanEntitlements.orgId, orgId))
      .limit(1)
      .for("update"),
  );
  const entitlementRows = query.select().from(entitlement);
  const missingEntitlementOrg = query
    .$with("enable_missing_entitlement_org")
    .as(
      query
        .select({ orgId: orgMetadata.orgId })
        .from(orgMetadata)
        .where(and(eq(orgMetadata.orgId, orgId), notExists(entitlementRows)))
        .limit(1)
        .for("update"),
    );
  const eligible = exists(
    query
      .select()
      .from(entitlement)
      .where(
        and(eq(entitlement.allowed, true), isNotNull(entitlement.restricted)),
      ),
  );
  const outcome = query
    .select({
      eligible: sql`${eligible}`.mapWith(pgBooleanDecoder).as("eligible"),
      missingEntitlement:
        sql`${exists(query.select().from(missingEntitlementOrg))}`
          .mapWith(pgBooleanDecoder)
          .as("missing_entitlement"),
      invalidRestriction:
        sql`${exists(query.select().from(entitlement).where(isNull(entitlement.restricted)))}`
          .mapWith(pgBooleanDecoder)
          .as("invalid_restriction"),
    })
    .from(sql`(SELECT 1) AS enable_result_seed`)
    .as("enable_outcome");
  return { entitlement, missingEntitlementOrg, eligible, outcome };
}

const commitEnabledWebhookAutomation$ = command(
  async (
    { set },
    args: {
      readonly automation: AutomationRow;
      readonly orgId: string;
      readonly now: Date;
    },
    values: ReturnType<typeof enabledWorkflowAutomationValues>,
    signal: AbortSignal,
  ): Promise<PersistEnabledWorkflowAutomationResult> => {
    const db = set(writeDb$);
    const { entitlement, missingEntitlementOrg, eligible, outcome } =
      enabledWebhookEntitlementPlan(args.orgId);
    const enabled = db.$with("enabled_automation").as(
      db
        .update(workflowAutomations)
        .set(values)
        .where(
          and(workflowAutomationToggleCondition(args.automation), eligible),
        )
        .returning({
          ...observedAutomationColumns(),
          chatThreadId: automationChatThreadSubquery({
            orgId: args.automation.orgId,
            userId: args.automation.ownerUserId,
            workflowId: args.automation.workflowId,
          }),
        }),
    );
    const clearedWebhook = db.$with("enable_cleared_webhook").as(
      db
        .update(workflowWebhookAutomations)
        .set({ disabledReason: null, updatedAt: args.now })
        .where(
          inArray(
            workflowWebhookAutomations.automationId,
            db.select({ id: enabled.id }).from(enabled),
          ),
        )
        .returning({
          automationId: workflowWebhookAutomations.automationId,
        }),
    );
    const [result] = await db
      .with(entitlement, missingEntitlementOrg, enabled, clearedWebhook)
      .select()
      .from(outcome)
      .leftJoin(enabled, sql`true`)
      .where(gte(db.select({ count: count() }).from(clearedWebhook), 0));
    signal.throwIfAborted();
    return checkWebhookEntitlementOutcome(
      args.orgId,
      result?.enable_outcome,
      "Missing automation enable result",
    )
      ? enabledAutomationCommitResult(
          args.automation,
          result?.enabled_automation ?? undefined,
        )
      : { status: "team-required" };
  },
);

const persistEnabledWorkflowAutomation$ = command(
  async (
    { set },
    args: {
      readonly automation: AutomationRow;
      readonly orgId: string;
      readonly nextRunAt: Date | null;
      readonly now: Date;
      readonly inheritedAutonomyBudget?: number;
    },
    signal: AbortSignal,
  ): Promise<PersistEnabledWorkflowAutomationResult> => {
    const accountProjection = await set(
      readEnabledAutomationAccountProjection$,
      args.automation,
      signal,
    );
    signal.throwIfAborted();
    if (accountProjection.status !== "ok") {
      return accountProjection;
    }
    const values = enabledWorkflowAutomationValues(args, accountProjection);
    const isWebhook =
      args.automation.kind === "event" &&
      args.automation.eventType === "webhook-received";
    const settled = await settle<
      PersistEnabledWorkflowAutomationResult | AutomationRowWithThread[]
    >(
      isWebhook
        ? set(commitEnabledWebhookAutomation$, args, values, signal)
        : set(writeDb$)
            .update(workflowAutomations)
            .set(values)
            .where(workflowAutomationToggleCondition(args.automation))
            .returning({
              ...workflowAutomationColumns(),
              chatThreadId: automationChatThreadSubquery({
                orgId: args.automation.orgId,
                userId: args.automation.ownerUserId,
                workflowId: args.automation.workflowId,
              }),
            }),
    );
    signal.throwIfAborted();
    if (settled.ok) {
      return "status" in settled.value
        ? settled.value
        : enabledAutomationCommitResult(args.automation, settled.value[0]);
    }
    if (isAutomationEventConnectorMissing(settled.error)) {
      return { status: "account-changed" };
    }
    throw settled.error;
  },
);

const prepareEnabledAutomationAccountProjection$ = command(
  async (
    { set },
    automation: AutomationRow,
    signal: AbortSignal,
  ): Promise<
    | {
        readonly kind: "ok";
        readonly eventConnectorId: string | null;
      }
    | AutomationActionFailure
  > => {
    const provider = workflowAutomationAccountConnectorSlug(
      automation.eventType,
    );
    if (provider === null) {
      return { kind: "ok", eventConnectorId: automation.eventConnectorId };
    }
    const eventConnectorId = await set(
      readWorkflowAutomationConnectorAccount$,
      {
        orgId: automation.orgId,
        userId: automation.ownerUserId,
        workflowId: automation.workflowId,
        connectorSlug: provider,
      },
      signal,
    );
    signal.throwIfAborted();
    if (eventConnectorId === null) {
      return {
        kind: "bad-request",
        message: ENABLED_AUTOMATION_UNAVAILABLE_MESSAGES[provider],
      };
    }
    if (provider !== "notion") {
      return { kind: "ok", eventConnectorId };
    }
    if (!supportedNotionEventType(automation.eventType)) {
      throw new Error("Notion automation account projection is incomplete");
    }
    const eventType = automation.eventType;
    const validation = await set(
      validateNotionEventConfigForConnector$,
      {
        orgId: automation.orgId,
        userId: automation.ownerUserId,
        connectorId: eventConnectorId,
        eventType,
        eventConfig: notionConfigWithConnectorId(
          eventType,
          automation.eventConfig,
          eventConnectorId,
        ),
      },
      signal,
    );
    signal.throwIfAborted();
    return validation.kind === "ok"
      ? { kind: "ok", eventConnectorId }
      : { kind: "bad-request", message: validation.message };
  },
);

const publishAutomationToggle$ = command(
  async (
    { set },
    args: {
      readonly row: AutomationRow;
      readonly memberUserId: string;
      readonly officialDefinitionName: string | null;
      readonly chatThreadId?: string | null;
    },
    signal: AbortSignal,
  ): Promise<AutomationResult> => {
    const { row, memberUserId, officialDefinitionName, chatThreadId } = args;
    const resolvedChatThreadId =
      chatThreadId !== undefined
        ? chatThreadId
        : await set(
            loadWorkflowUserAutomationThreadId$,
            {
              orgId: row.orgId,
              userId: row.ownerUserId,
              workflowId: row.workflowId,
            },
            signal,
          );
    signal.throwIfAborted();
    await publishThreadBoundWorkflowAutomationChanged(
      memberUserId,
      resolvedChatThreadId,
    );
    signal.throwIfAborted();
    return {
      kind: "ok",
      summary: await set(
        rowToSummary$,
        row,
        { chatThreadId: resolvedChatThreadId, officialDefinitionName },
        signal,
      ),
    };
  },
);

const enableGoogleFormsAutomation$ = command(
  async (
    { get, set },
    args: {
      readonly automation: AutomationRow;
      readonly memberUserId: string;
      readonly nextRunAt: Date | null;
      readonly inheritedAutonomyBudget?: number;
    },
    signal: AbortSignal,
  ): Promise<AutomationResult> => {
    const owner = {
      orgId: args.automation.orgId,
      userId: args.automation.ownerUserId,
    };
    let target = args.automation;
    if (args.automation.enabled) {
      await set(reprojectGoogleFormsAutomationOwnership$, owner, signal);
      const [current] = await get(db$)
        .select(workflowAutomationColumns())
        .from(workflowAutomations)
        .where(
          and(
            eq(workflowAutomations.id, args.automation.id),
            eq(workflowAutomations.orgId, owner.orgId),
            eq(workflowAutomations.ownerUserId, owner.userId),
            eq(workflowAutomations.enabled, true),
            eq(
              workflowAutomations.eventType,
              "google-forms-response-submitted",
            ),
            isNull(workflowAutomations.officialBlueprintKey),
          ),
        )
        .limit(1);
      signal.throwIfAborted();
      if (!current) {
        return {
          kind: "conflict",
          message: "Google Forms automation changed; retry the request",
        };
      }
      target = current;
    }
    const automationSnapshot = args.automation.enabled
      ? undefined
      : workflowAutomationSnapshot(target);
    if (!args.automation.enabled && automationSnapshot === undefined) {
      throw new Error(
        "Google Forms activation requires its observed automation",
      );
    }
    const connectorId = await set(
      readGoogleFormsActivationAccount$,
      { ...owner, workflowId: target.workflowId },
      signal,
    );
    if (connectorId === null) {
      return {
        kind: "bad-request",
        message: ENABLED_AUTOMATION_UNAVAILABLE_MESSAGES["google-forms"],
      };
    }
    const eventConfig = {
      ...googleFormsResponseSubmittedEventConfigSchema.parse(
        target.eventConfig,
      ),
      connectorId,
    };
    const prepared = await set(
      ensureGoogleFormsWatchForUser$,
      {
        ...owner,
        connectorId,
        formId: eventConfig.form.id,
        resetAutomationId: target.id,
        ...(automationSnapshot === undefined
          ? {}
          : {
              activation: {
                automationSnapshot,
                automationId: target.id,
                workflowId: target.workflowId,
                eventConfig,
                nextRunAt: args.nextRunAt,
                inheritedAutonomyBudget: args.inheritedAutonomyBudget,
              },
            }),
      },
      signal,
    );
    if (prepared.kind !== "ok") {
      return {
        kind: prepared.kind === "superseded" ? "conflict" : "bad-request",
        message: prepared.message,
      };
    }
    const committedRow = args.automation.enabled
      ? (prepared.enabledAutomation ?? target)
      : prepared.enabledAutomation;
    if (!committedRow) {
      throw new Error(
        "Google Forms activation did not commit an enabled automation",
      );
    }
    return await set(
      publishAutomationToggle$,
      {
        row: committedRow,
        memberUserId: args.memberUserId,
        officialDefinitionName: null,
      },
      signal,
    );
  },
);

function enabledWorkflowAutomationFailure(
  enabled: PersistEnabledWorkflowAutomationResult,
): AutomationActionFailure | null {
  switch (enabled.status) {
    case "team-required": {
      return workflowWebhookTeamRequiredResult();
    }
    case "conflict": {
      return { kind: "conflict", message: OFFICIAL_AUTOMATION_CHANGED_MESSAGE };
    }
    case "unavailable": {
      return {
        kind: "bad-request",
        message: ENABLED_AUTOMATION_UNAVAILABLE_MESSAGES[enabled.provider],
      };
    }
    case "notion-account-changed": {
      return {
        kind: "bad-request",
        message:
          "Notion account selection changed; retry enabling the automation",
      };
    }
    case "account-changed": {
      return {
        kind: "bad-request",
        message:
          "Connector account selection changed; retry enabling the automation",
      };
    }
    case "ok": {
      return null;
    }
  }
}

const persistAndReconcileEnabledWorkflowAutomation$ = command(
  async (
    { set },
    args: {
      readonly automation: AutomationRow;
      readonly orgId: string;
      readonly memberUserId: string;
      readonly officialDefinitionName: string | null;
      readonly nextRunAt: Date | null;
      readonly now: Date;
      readonly inheritedAutonomyBudget?: number;
    },
    signal: AbortSignal,
  ): Promise<AutomationResult> => {
    // Forms publishes its watch and cursor with activation. It must not
    // pass through the generic enable-then-reconcile path.
    if (args.automation.eventType === "google-forms-response-submitted") {
      return await set(enableGoogleFormsAutomation$, args, signal);
    }
    const accountProjection = await set(
      prepareEnabledAutomationAccountProjection$,
      args.automation,
      signal,
    );
    if (accountProjection.kind !== "ok") {
      return accountProjection;
    }
    const automation = {
      ...args.automation,
      eventConnectorId: accountProjection.eventConnectorId,
    };
    const watchHadConsumer = await set(
      enabledWatchHadConsumer$,
      { automation },
      signal,
    );
    signal.throwIfAborted();
    const enabled = await set(
      persistEnabledWorkflowAutomation$,
      {
        automation,
        orgId: args.orgId,
        nextRunAt: args.nextRunAt,
        now: args.now,
        inheritedAutonomyBudget: args.inheritedAutonomyBudget,
      },
      signal,
    );
    signal.throwIfAborted();
    const failure = enabledWorkflowAutomationFailure(enabled);
    if (failure) {
      return failure;
    }
    if (enabled.status !== "ok") {
      throw new Error("Unclassified automation enable result");
    }
    if (!enabled.row) {
      throw new Error("Failed to enable workflow automation");
    }
    if (enabled.row.kind === "event") {
      const watchFailure = await set(
        ensureEnabledAutomationEventWatchWithRollback$,
        {
          previousAutomation: args.automation,
          enabledAutomation: enabled.row,
          hadConsumer: watchHadConsumer,
        },
        signal,
      );
      if (watchFailure) {
        return watchFailure;
      }
    }
    const result = await set(
      publishAutomationToggle$,
      {
        row: enabled.row,
        memberUserId: args.memberUserId,
        officialDefinitionName: args.officialDefinitionName,
        chatThreadId: enabled.row.chatThreadId,
      },
      signal,
    );
    signal.throwIfAborted();
    return result;
  },
);

export const enableWorkflowAutomation$ = command(
  async (
    { set },
    args: AutomationActionInput,
    signal: AbortSignal,
  ): Promise<AutomationResult> => {
    const owned = await set(loadOwnedAutomation$, args, signal);
    signal.throwIfAborted();
    if ("kind" in owned) {
      return owned;
    }
    if (isLegacyProactiveWorkflow(owned.officialDefinitionName)) {
      return {
        kind: "conflict",
        message: "Manage this built-in task in the Proactive settings.",
      };
    }
    const { automation } = owned;
    const now = nowDate();
    const nextRunAt =
      automation.kind === "schedule"
        ? resolveNextRunAt(
            rowToSchedule(automation),
            true,
            now,
            automation.lastRunAt,
          )
        : automation.nextRunAt;
    if (supportedGithubEventType(automation.eventType)) {
      const prepared = await set(
        prepareGithubAutomationEventConfig$,
        {
          orgId: args.orgId,
          eventType: automation.eventType,
          eventConfig: automation.eventConfig,
        },
        signal,
      );
      signal.throwIfAborted();
      if (prepared.kind !== "ok") {
        return prepared;
      }
    }
    return await set(
      persistAndReconcileEnabledWorkflowAutomation$,
      {
        automation,
        orgId: args.orgId,
        memberUserId: args.member.userId,
        officialDefinitionName: owned.officialDefinitionName,
        nextRunAt,
        now,
        inheritedAutonomyBudget: args.inheritedAutonomyBudget,
      },
      signal,
    );
  },
);
const persistDisabledWorkflowAutomation$ = command(
  async (
    { set },
    args: {
      readonly automation: AutomationRow;
      readonly nextRunAt: Date | null;
      readonly now: Date;
    },
    signal: AbortSignal,
  ): Promise<AutomationRowWithThread | undefined> => {
    const db = set(writeDb$);
    const disabled = db.$with("disabled_workflow_automation").as(
      db
        .update(workflowAutomations)
        .set({
          enabled: false,
          nextRunAt: args.nextRunAt,
          updatedAt: args.now,
          ...(args.automation.officialBlueprintKey === null
            ? {}
            : { officialIntendedEnabled: false }),
        })
        .where(workflowAutomationToggleCondition(args.automation))
        .returning({
          ...observedAutomationColumns(),
          chatThreadId: automationChatThreadSubquery({
            orgId: args.automation.orgId,
            userId: args.automation.ownerUserId,
            workflowId: args.automation.workflowId,
          }),
        }),
    );
    // A user stop ends this delivery interval. Only its actual Forms row
    // clears the cursor; a reconciliation pause never calls this command.
    const cleared = db
      .$with("cleared_disabled_forms_cursor")
      .as(
        db
          .delete(googleFormsAutomationCursors)
          .where(
            inArray(
              googleFormsAutomationCursors.automationId,
              db
                .select({ id: disabled.id })
                .from(disabled)
                .where(
                  eq(disabled.eventType, "google-forms-response-submitted"),
                ),
            ),
          ),
      );
    const [row] = await db.with(disabled, cleared).select().from(disabled);
    signal.throwIfAborted();
    return row;
  },
);

export const disableWorkflowAutomation$ = command(
  async (
    { set },
    args: AutomationActionInput,
    signal: AbortSignal,
  ): Promise<AutomationResult> => {
    const writeDb = set(writeDb$);
    const owned = await set(loadOwnedAutomation$, args, signal);
    signal.throwIfAborted();
    if ("kind" in owned) {
      return owned;
    }
    if (isLegacyProactiveWorkflow(owned.officialDefinitionName)) {
      return {
        kind: "conflict",
        message: "Manage this built-in task in the Proactive settings.",
      };
    }
    const now = nowDate();
    const nextRunAt =
      owned.automation.kind === "schedule" ? null : owned.automation.nextRunAt;
    const row = await set(
      persistDisabledWorkflowAutomation$,
      { automation: owned.automation, nextRunAt, now },
      signal,
    );
    signal.throwIfAborted();
    if (!row) {
      if (owned.automation.officialBlueprintKey !== null) {
        return {
          kind: "conflict",
          message: OFFICIAL_AUTOMATION_CHANGED_MESSAGE,
        };
      }
      throw new Error("Failed to disable workflow automation");
    }
    if (supportedNotionEventType(row.eventType)) {
      const currentTime = nowDate();
      await writeDb
        .update(notionWorkflowPendingEvents)
        .set({
          status: "skipped",
          skipReason:
            "Notion automation was disabled before the event was processed",
          processedAt: currentTime,
          updatedAt: currentTime,
        })
        .where(
          and(
            eq(notionWorkflowPendingEvents.automationId, row.id),
            inArray(notionWorkflowPendingEvents.status, ["pending", "running"]),
          ),
        );
      signal.throwIfAborted();
    }
    await set(
      reconcileAutomationEventWatches$,
      { automations: [owned.automation] },
      signal,
    );
    signal.throwIfAborted();
    return await set(
      publishAutomationToggle$,
      {
        row,
        memberUserId: args.member.userId,
        officialDefinitionName: owned.officialDefinitionName,
        chatThreadId: row.chatThreadId,
      },
      signal,
    );
  },
);
