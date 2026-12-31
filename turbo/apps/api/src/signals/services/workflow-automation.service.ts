import { workflowEventConnectorAllowedSql } from "./member-connector-account-access";
import { confirmedGmailAccount$ } from "./gmail-trigger-mailbox.service";
import {
  lastScheduleOccurrence,
  loopStartedAt,
} from "./workflow-schedule-occurrence";
import { chatThreadMutation } from "@okouai/db/operations/chat-thread-mutation";
import { isLegacyProactiveWorkflow } from "./proactive-workflow-definitions";
import {
  isScheduleRevocationConflict,
  revokeDeletedWorkflowAutomationInputs$,
  scheduleEditRevocationCtes,
  scheduleEditTarget$,
} from "./workflow-automation-queue-revocation.service";
import { publishChatThreadMessageCreated$ } from "./chat-event-publication.service";
import { db$, writeDb$, type Db } from "../external/db";
import { reconcileAutomationEventWatches$ } from "./automation-event-watch-lifecycle.service";
import {
  hasEnabledGmailConsumer$,
  resolveGmailLabelForUser$,
  ensureGmailWatchForUser$,
} from "./gmail-automation-watch.service";
import {
  prepareGoogleFormsResponseEventConfigForPersist$,
  ensureGoogleFormsWatchForUser$,
  reprojectGoogleFormsAutomationOwnership$,
  hasEnabledGoogleFormsConsumer$,
} from "./google-forms-automation-watch.service";
import { ensureGoogleMeetTranscriptGeneratedSubscriptionForUser$ } from "./google-meet-automation-watch.service";
import {
  prepareNotionEventConfigForPersist$,
  validateNotionEventConfigForConnector$,
} from "./notion-automation-preparation.service";
import { builtInWorkflow, builtinCronBindings } from "./builtin-workflows";
import {
  observedWorkflowAutomationCondition,
  workflowAutomationSnapshot,
  workflowAutomationSnapshotColumns,
} from "./workflow-automation-snapshot";
import { githubInstallations } from "@okouai/db/schema/github-installation";
import type { ZodType } from "zod";
import { randomUUID } from "node:crypto";

import {
  automationEventTypeSchema,
  chatRunFinishedEventConfigSchema,
  githubDeploymentStatusCreatedEventConfigSchema,
  githubIssueCommentCreatedEventConfigSchema,
  githubPullRequestEventConfigSchema,
  githubPullRequestReviewSubmittedEventConfigSchema,
  githubWorkflowJobCompletedEventConfigSchema,
  githubWorkflowRunCompletedEventConfigSchema,
  gmailAutomationEventConfigSchema,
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
  type GmailTriggerQuery,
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
  type WorkflowScheduleOccurrence,
  type WorkflowWebhookSecretResponse,
} from "@okouai/api-contracts/contracts/workflows";
import { parseScheduledAtTime } from "@okouai/core/timezone";
import { chatThreads } from "@okouai/db/runtime/chat-thread";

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
import { publishMemberSignal$ } from "../external/realtime";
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
  reconcileGoogleCalendarWatchState$,
  ensureGoogleCalendarWatchForUser$,
  hasEnabledGoogleCalendarConsumer$,
  stageGoogleCalendarWatchTargetForReconfiguration$,
} from "./google-calendar-automation-watch.service";
import {
  isUserSchedule,
  workflowAutomationToggleCondition,
} from "./workflow-automation-write-condition";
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
  type WebhookAutomationRow,
} from "./workflow-webhook-automation-config.service";

type AutomationRow = typeof workflowAutomations.$inferSelect;
type WorkflowRow = typeof workflows.$inferSelect;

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
  | { readonly kind: "gmail-mailbox-required"; readonly message: string }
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
  const lastRunAt =
    row.scheduleType === "loop" ? row.lastLoopStartedAt : row.lastRunAt;
  return {
    id: row.id,
    ownerUserId: row.ownerUserId,
    enabled: row.enabled,
    chatThreadId,
    nextRunAt: row.nextRunAt ? row.nextRunAt.toISOString() : null,
    lastRunAt: lastRunAt ? lastRunAt.toISOString() : null,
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

interface CalendarWatchWarningRow {
  readonly reason: GoogleCalendarWatchActionRequiredReason | null;
  readonly startedAt: Date | null;
}

interface RowToSummaryOptions {
  readonly lastOccurrence?: WorkflowScheduleOccurrence | null;
  readonly officialDefinitionName?: string | null;
  readonly chatThreadId: string | null;
  readonly webhook?: WebhookAutomationRow | null;
  readonly calendarWatch?: CalendarWatchWarningRow | null;
}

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

function resolveCalendarWatchWarning(
  state: CalendarWatchWarningRow | null | undefined,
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
    return resolveCalendarWatchWarning(state);
  },
);

function calendarWatchJoinCondition() {
  return and(
    eq(googleCalendarWatchStates.orgId, workflowAutomations.orgId),
    eq(googleCalendarWatchStates.userId, workflowAutomations.ownerUserId),
    eq(
      googleCalendarWatchStates.connectorId,
      workflowAutomations.eventConnectorId,
    ),
    sql`${googleCalendarWatchStates.calendarId} = ${workflowAutomations.eventConfig}->>'calendarId'`,
  );
}

function preloadedRowToSummary(
  row: AutomationRow,
  options: RowToSummaryOptions & {
    readonly webhook: WebhookAutomationRow | null;
    readonly calendarWatch: CalendarWatchWarningRow | null;
  },
): WorkflowAutomationSummary {
  const { chatThreadId } = options;
  if (row.kind === "event") {
    if (row.eventType === "webhook-received") {
      if (!options.webhook) {
        throw new Error(
          `Workflow webhook automation config missing: ${row.id}`,
        );
      }
      return {
        ...rowSummaryBase(row, chatThreadId),
        kind: "event",
        eventType: "webhook-received",
        eventConfig: webhookReceivedEventConfigSchema.parse(row.eventConfig),
        schedule: null,
        scheduleSummary: null,
        ...workflowWebhookSummaryFields(options.webhook, {}),
      };
    }
    const summary = eventRowToSummary(row, chatThreadId);
    if (isCalendarSummary(summary)) {
      const warning =
        row.eventConnectorId === null
          ? undefined
          : resolveCalendarWatchWarning(options.calendarWatch);
      return warning === undefined ? summary : { ...summary, warning };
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
    ...(schedule.type === "loop" && row.lastRunId && !row.lastLoopStartedAt
      ? { lastRunTimeUnknown: true }
      : {}),
    ...(schedule.type !== "once" && options.lastOccurrence
      ? { lastOccurrence: options.lastOccurrence }
      : {}),
    kind: "schedule",
    schedule,
    scheduleSummary: summarizeSchedule(schedule),
  };
}

const rowToSummary$ = command(
  async (
    { set },
    row: AutomationRow,
    options: RowToSummaryOptions,
    signal: AbortSignal,
  ): Promise<WorkflowAutomationSummary> => {
    const { chatThreadId } = options;
    if (row.kind === "event") {
      if (row.eventType === "webhook-received") {
        return {
          ...rowSummaryBase(row, chatThreadId),
          kind: "event",
          eventType: "webhook-received",
          eventConfig: webhookReceivedEventConfigSchema.parse(row.eventConfig),
          schedule: null,
          scheduleSummary: null,
          ...(await set(buildWorkflowWebhookSummaryFields$, row.id, signal)),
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
      if (summary) {
        return summary;
      }
    }
    return preloadedRowToSummary(row, {
      ...options,
      webhook: null,
      calendarWatch: null,
    });
  },
);

function rowToPublicSummary(
  row: AutomationRow,
  options: RowToSummaryOptions & {
    readonly webhook: WebhookAutomationRow | null;
    readonly calendarWatch: CalendarWatchWarningRow | null;
  },
): WorkflowAutomationSummary | null {
  if (row.kind === "event" && !supportedAutomationEventType(row.eventType)) {
    return null;
  }
  return preloadedRowToSummary(row, options);
}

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

function automationWithChatThreadColumns(owner: {
  readonly orgId: string;
  readonly userId: string;
  readonly workflowId: string;
}) {
  return {
    ...observedAutomationColumns(),
    chatThreadId: automationChatThreadSubquery(owner),
  };
}

function summaryAutomationColumns() {
  return { ...workflowAutomationColumns(), lastLoopStartedAt: loopStartedAt() };
}

function observedAutomationColumns() {
  const snapshot = workflowAutomationSnapshotColumns();
  return {
    ...summaryAutomationColumns(),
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
    readonly lastOccurrence: WorkflowScheduleOccurrence | null;
    readonly officialDefinitionName: string | null;
    readonly chatThreadId: string | null;
    readonly webhook: WebhookAutomationRow | null;
    readonly calendarWatch: CalendarWatchWarningRow | null;
  } | null> => {
    const [row] = await get(db$)
      .select({
        automation: summaryAutomationColumns(),
        lastOccurrence: lastScheduleOccurrence(args.userId),
        officialDefinitionName: workflows.officialDefinitionName,
        chatThreadId: workflowUserAutomationThreads.chatThreadId,
        webhook: workflowWebhookAutomations,
        calendarWatch: {
          reason: googleCalendarWatchStates.actionRequiredReason,
          startedAt: googleCalendarWatchStates.actionRequiredAt,
        },
      })
      .from(workflowAutomations)
      .innerJoin(workflows, eq(workflows.id, workflowAutomations.workflowId))
      .leftJoin(workflowUserAutomationThreads, automationThreadJoinCondition())
      .leftJoin(
        workflowWebhookAutomations,
        eq(workflowWebhookAutomations.automationId, workflowAutomations.id),
      )
      .leftJoin(googleCalendarWatchStates, calendarWatchJoinCondition())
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
    { get },
    args: {
      readonly orgId: string;
      readonly workflowId: string;
      readonly officialDefinitionName: string | null;
      readonly userId: string;
    },
    signal: AbortSignal,
  ): Promise<readonly WorkflowAutomationSummary[]> => {
    const rows = await get(db$)
      .select({
        automation: summaryAutomationColumns(),
        lastOccurrence: lastScheduleOccurrence(args.userId),
        chatThreadId: workflowUserAutomationThreads.chatThreadId,
        webhook: workflowWebhookAutomations,
        calendarWatch: {
          reason: googleCalendarWatchStates.actionRequiredReason,
          startedAt: googleCalendarWatchStates.actionRequiredAt,
        },
      })
      .from(workflowAutomations)
      .leftJoin(workflowUserAutomationThreads, automationThreadJoinCondition())
      .leftJoin(
        workflowWebhookAutomations,
        eq(workflowWebhookAutomations.automationId, workflowAutomations.id),
      )
      .leftJoin(googleCalendarWatchStates, calendarWatchJoinCondition())
      .where(
        and(
          eq(workflowAutomations.orgId, args.orgId),
          eq(workflowAutomations.workflowId, args.workflowId),
          eq(workflowAutomations.ownerUserId, args.userId),
        ),
      )
      .orderBy(asc(workflowAutomations.createdAt));
    signal.throwIfAborted();
    return rows.flatMap(
      ({
        automation,
        chatThreadId,
        webhook,
        calendarWatch,
        lastOccurrence,
      }) => {
        const summary = rowToPublicSummary(automation, {
          lastOccurrence,
          chatThreadId,
          officialDefinitionName: args.officialDefinitionName,
          webhook,
          calendarWatch,
        });
        return summary ? [summary] : [];
      },
    );
  },
);

/**
 * List the caller's workflow automations across every visible workflow in one
 * lightweight projection. This deliberately avoids workflow detail loading, so
 * it does not read workflow volume files from R2.
 */
export const listWorkspaceWorkflowAutomations$ = command(
  async (
    { get },
    args: {
      readonly orgId: string;
      readonly member: WorkflowMember;
    },
    signal: AbortSignal,
  ): Promise<readonly WorkflowAutomationsListEntry[]> => {
    const rows = await get(db$)
      .select({
        automation: summaryAutomationColumns(),
        lastOccurrence: lastScheduleOccurrence(args.member.userId),
        workflow: workflows,
        chatThreadId: workflowUserAutomationThreads.chatThreadId,
        webhook: workflowWebhookAutomations,
        calendarWatch: {
          reason: googleCalendarWatchStates.actionRequiredReason,
          startedAt: googleCalendarWatchStates.actionRequiredAt,
        },
      })
      .from(workflowAutomations)
      .innerJoin(workflows, eq(workflows.id, workflowAutomations.workflowId))
      .leftJoin(workflowUserAutomationThreads, automationThreadJoinCondition())
      .leftJoin(
        workflowWebhookAutomations,
        eq(workflowWebhookAutomations.automationId, workflowAutomations.id),
      )
      .leftJoin(googleCalendarWatchStates, calendarWatchJoinCondition())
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
    return rows.flatMap((row) => {
      const automation = rowToPublicSummary(row.automation, {
        lastOccurrence: row.lastOccurrence,
        chatThreadId: row.chatThreadId,
        officialDefinitionName: null,
        webhook: row.webhook,
        calendarWatch: row.calendarWatch,
      });
      return automation
        ? [
            {
              workflow: workflowSummary({
                workflow: row.workflow,
                member: args.member,
              }),
              automation,
            },
          ]
        : [];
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
    { get },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly threadId: string;
    },
    signal: AbortSignal,
  ): Promise<readonly ChatThreadWorkflowAutomation[]> => {
    const rows = await get(db$)
      .select({
        automation: summaryAutomationColumns(),
        lastOccurrence: lastScheduleOccurrence(args.userId),
        workflow: workflows,
        chatThreadId: workflowUserAutomationThreads.chatThreadId,
        webhook: workflowWebhookAutomations,
        calendarWatch: {
          reason: googleCalendarWatchStates.actionRequiredReason,
          startedAt: googleCalendarWatchStates.actionRequiredAt,
        },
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
      .leftJoin(
        workflowWebhookAutomations,
        eq(workflowWebhookAutomations.automationId, workflowAutomations.id),
      )
      .leftJoin(googleCalendarWatchStates, calendarWatchJoinCondition())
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
    return rows.flatMap(
      ({
        automation,
        workflow,
        chatThreadId,
        webhook,
        calendarWatch,
        lastOccurrence,
      }) => {
        return chatThreadAutomationFromSummary({
          workflow,
          chatThreadId,
          summary: rowToPublicSummary(automation, {
            lastOccurrence,
            officialDefinitionName: workflow.officialDefinitionName,
            chatThreadId,
            webhook,
            calendarWatch,
          }),
        });
      },
    );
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
    return visible ? rowToPublicSummary(visible.automation, visible) : null;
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
      { automation: visible.automation, webhook: visible.webhook },
      signal,
    );
  },
);

// The route has validated the request and resolved enabled and ownership.
type CreateAutomationInput = WorkflowAutomationCreateRequest & {
  readonly requestedEmail?: string;
  readonly reviewedTriggerId?: string;
  readonly gmailChoice?: GmailTriggerQuery;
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
  values: ReturnType<typeof preparedWorkflowThreadValues>,
) {
  const mutation = chatThreadMutation({
    kind: "insert",
    name: "inserted_thread",
    values,
    eventName: "inserted_thread_event",
    source: sql`FROM accepted_binding WHERE accepted_binding.chat_thread_id = ${values.id}::uuid`,
    events: [{ kind: "created" }],
  });
  return mutation.clauses.map(({ name, statement }) => {
    return db.$with(name, {}).as(statement);
  });
}

type InsertEventAutomationResult =
  | { readonly kind: "already-created" }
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
  const threadWrites = workflowThreadCreationCtes(db, values);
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
      .onConflictDoNothing({ target: workflowAutomations.id })
      .returning({
        ...observedAutomationColumns(),
        chatThreadId: sql`(SELECT chat_thread_id FROM accepted_binding)`
          .mapWith(workflowUserAutomationThreads.chatThreadId)
          .as("bound_chat_thread_id"),
      }),
  );
  const [row] = await db
    .with(binding, ...threadWrites, automation)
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
      readonly confirmedGmailId?: string;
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
                confirmedGmailId: args.confirmedGmailId,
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
        if (!row && args.automationId) {
          return { kind: "already-created" };
        }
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
    const threadWrites = workflowThreadCreationCtes(db, values);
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
        ...threadWrites,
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

type CreatedAutomationWatchPlan =
  | {
      readonly kind: "gmail";
      readonly args: {
        readonly orgId: string;
        readonly userId: string;
        readonly connectorId: string;
        readonly forceRefresh: boolean;
      };
    }
  | {
      readonly kind: "google-calendar";
      readonly args: {
        readonly orgId: string;
        readonly userId: string;
        readonly connectorId: string;
        readonly calendarId: string;
        readonly forceRefresh: boolean;
      };
    }
  | {
      readonly kind: "google-forms";
      readonly args: {
        readonly orgId: string;
        readonly userId: string;
        readonly connectorId: string;
        readonly formId: string;
        readonly seedCursor: string;
      };
      readonly skipReconcileOnFailure: boolean;
    }
  | {
      readonly kind: "google-meet";
      readonly args: {
        readonly orgId: string;
        readonly userId: string;
        readonly connectorId: string;
      };
    };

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
      readonly watchPlan: CreatedAutomationWatchPlan;
    },
    signal: AbortSignal,
  ): Promise<AutomationResult> => {
    const { watchPlan } = args;
    const isGoogleMeet = watchPlan.kind === "google-meet";
    const rollback = async (reconcile: boolean): Promise<void> => {
      await set(writeDb$)
        .delete(workflowAutomations)
        .where(eq(workflowAutomations.id, args.summary.id));
      if (!reconcile) {
        return;
      }
      if (!isGoogleMeet) {
        signal.throwIfAborted();
      }
      await set(
        reconcileAutomationEventWatches$,
        { automations: [args.automation] },
        isGoogleMeet ? new AbortController().signal : signal,
      );
    };
    const watch: Promise<
      | { readonly kind: "ok" }
      | { readonly kind: "superseded"; readonly message: string }
      | {
          readonly kind: "bad_request" | "bad-request";
          readonly message: string;
        }
    > =
      watchPlan.kind === "gmail"
        ? set(ensureGmailWatchForUser$, watchPlan.args, signal)
        : watchPlan.kind === "google-calendar"
          ? set(ensureGoogleCalendarWatchForUser$, watchPlan.args, signal)
          : watchPlan.kind === "google-forms"
            ? set(
                ensureGoogleFormsWatchForUser$,
                { ...watchPlan.args, resetAutomationId: args.summary.id },
                signal,
              )
            : set(
                ensureGoogleMeetTranscriptGeneratedSubscriptionForUser$,
                watchPlan.args,
                signal,
              );
    // eslint-disable-next-line api/signal-check-await -- Observe provider failure and finish the owned rollback before propagating cancellation.
    const watchResult = await onRejection(watch, async () => {
      await rollback(isGoogleMeet);
    });
    if (!isGoogleMeet) {
      signal.throwIfAborted();
    }
    if (watchResult.kind === "ok") {
      signal.throwIfAborted();
      return { kind: "ok", summary: args.summary };
    }
    if (watchResult.kind === "superseded") {
      return { kind: "conflict", message: watchResult.message };
    }
    const skipReconcile =
      watchPlan.kind === "google-forms" && watchPlan.skipReconcileOnFailure;
    await rollback(!skipReconcile);
    signal.throwIfAborted();
    return { kind: "bad-request", message: watchResult.message };
  },
);

type CreateConnectorEventAutomationInput =
  | CreateGmailEventAutomationInput
  | CreateGoogleCalendarEventAutomationInput
  | CreateGoogleFormsEventAutomationInput
  | CreateGoogleMeetEventAutomationInput
  | CreateNotionEventAutomationInput;

const CREATE_UNAVAILABLE_MESSAGES: Readonly<
  Record<WorkflowAutomationAccountConnectorSlug, string>
> = {
  gmail: "Connect Gmail before adding a Gmail event automation",
  "google-calendar":
    "Connect Google Calendar before adding a Google Calendar event automation",
  "google-forms":
    "Connect Google Forms before adding a Google Forms response automation",
  "google-meet":
    "Connect Google Meet before adding a Google Meet event automation",
  notion: "Connect Notion before adding a Notion event automation",
};

const CREATE_ACCOUNT_CHANGED_MESSAGES: Readonly<
  Record<WorkflowAutomationAccountConnectorSlug, string>
> = {
  gmail: "Gmail account selection changed; retry adding the automation",
  "google-calendar":
    "Google Calendar account selection changed; retry adding the automation",
  "google-forms": "Google Forms account selection changed; retry the request",
  "google-meet": "Google Meet account selection changed; retry the request",
  notion: "Notion account selection changed; retry adding the automation",
};

interface PreparedConnectorEventCreation {
  readonly kind: "ok";
  readonly insertInput: InsertEventAutomationArgs["input"];
  readonly expectedEventConnectorId?: string;
  readonly warning?: string;
  readonly watch?: CreatedAutomationWatchPlan;
}

const prepareGoogleConnectorEventCreation$ = command(
  async (
    { set },
    args: {
      readonly input: Exclude<
        CreateConnectorEventAutomationInput,
        | { readonly eventType: "google-meet-transcript-generated" }
        | {
            readonly eventType:
              | "notion-child-page-created"
              | "notion-database-item-created"
              | "notion-page-content-updated";
          }
      >;
      readonly owner: { readonly orgId: string; readonly userId: string };
      readonly connectorId: string;
    },
    signal: AbortSignal,
  ): Promise<PreparedConnectorEventCreation | AutomationActionFailure> => {
    const { input, owner, connectorId } = args;
    if (
      input.eventType === "gmail-new-message" ||
      input.eventType === "gmail-label-applied"
    ) {
      const prepared = await set(
        prepareGmailEventConfigForPersist$,
        {
          ...owner,
          connectorId,
          eventType: input.eventType,
          eventConfig: input.eventConfig,
        },
        signal,
      );
      if (prepared.kind !== "ok") {
        return prepared;
      }
      const hadConsumer = input.enabled
        ? await set(hasEnabledGmailConsumer$, { ...owner, connectorId }, signal)
        : false;
      return {
        kind: "ok",
        insertInput: { ...input, eventConfig: prepared.eventConfig },
        expectedEventConnectorId: connectorId,
        watch: {
          kind: "gmail",
          args: { ...owner, connectorId, forceRefresh: !hadConsumer },
        },
      };
    }
    if (input.eventType === "google-forms-response-submitted") {
      const prepared = await set(
        prepareGoogleFormsResponseEventConfigForPersist$,
        { ...owner, connectorId, eventConfig: input.eventConfig },
        signal,
      );
      if (prepared.kind !== "ok") {
        return prepared;
      }
      const watchTarget = {
        ...owner,
        connectorId: prepared.eventConfig.connectorId,
        formId: prepared.eventConfig.form.id,
      };
      const hadConsumer = input.enabled
        ? await set(hasEnabledGoogleFormsConsumer$, watchTarget, signal)
        : false;
      return {
        kind: "ok",
        insertInput: { ...input, eventConfig: prepared.eventConfig },
        expectedEventConnectorId: prepared.eventConfig.connectorId,
        warning: prepared.warning,
        watch: {
          kind: "google-forms",
          args: { ...watchTarget, seedCursor: prepared.seedCursor },
          skipReconcileOnFailure: hadConsumer,
        },
      };
    }
    const parsed = parseGoogleCalendarEventConfig(
      input.eventType,
      input.eventConfig,
    );
    const calendarId = await set(
      normalizeGoogleCalendarIdForConnector$,
      { ...owner, connectorId, calendarId: parsed.calendarId },
      signal,
    );
    signal.throwIfAborted();
    const hadConsumer = input.enabled
      ? await set(
          hasEnabledGoogleCalendarConsumer$,
          { ...owner, connectorId, calendarId },
          signal,
        )
      : false;
    return {
      kind: "ok",
      insertInput: { ...input, eventConfig: { ...parsed, calendarId } },
      expectedEventConnectorId: connectorId,
      watch: {
        kind: "google-calendar",
        args: { ...owner, connectorId, calendarId, forceRefresh: !hadConsumer },
      },
    };
  },
);

const prepareConnectorEventCreation$ = command(
  async (
    { set },
    args: {
      readonly input: CreateConnectorEventAutomationInput;
      readonly owner: { readonly orgId: string; readonly userId: string };
      readonly connectorId: string | null;
    },
    signal: AbortSignal,
  ): Promise<PreparedConnectorEventCreation | AutomationActionFailure> => {
    const { input, owner, connectorId } = args;
    if (input.eventType === "google-meet-transcript-generated") {
      const eventConfig = googleMeetTranscriptGeneratedEventConfigSchema.parse(
        input.eventConfig,
      );
      return {
        kind: "ok",
        insertInput: { ...input, eventConfig },
        ...(input.enabled && connectorId !== null
          ? { expectedEventConnectorId: connectorId }
          : {}),
        ...(connectorId === null
          ? {}
          : {
              watch: {
                kind: "google-meet",
                args: { ...owner, connectorId },
              },
            }),
      };
    }
    if (connectorId === null) {
      throw new Error(
        `Connector account required for ${input.eventType} automation`,
      );
    }
    if (
      input.eventType === "notion-child-page-created" ||
      input.eventType === "notion-database-item-created" ||
      input.eventType === "notion-page-content-updated"
    ) {
      const prepared = await set(
        prepareNotionEventConfigForPersist$,
        { ...owner, connectorId, eventConfig: input.eventConfig },
        signal,
      );
      if (prepared.kind !== "ok") {
        return prepared;
      }
      return {
        kind: "ok",
        insertInput: { ...input, eventConfig: prepared.eventConfig },
        expectedEventConnectorId: connectorId,
      };
    }
    return await set(
      prepareGoogleConnectorEventCreation$,
      { input, owner, connectorId },
      signal,
    );
  },
);

const gmailSelectionRequired = {
  kind: "gmail-mailbox-required",
  message:
    "Choose and authorize the Gmail mailbox in the workflow before enabling this trigger.",
} as const;

function createdSummaryWithWarning(
  summary: WorkflowAutomationSummary,
  warning: string | undefined,
): WorkflowAutomationSummary {
  return warning !== undefined &&
    summary.kind === "event" &&
    summary.eventType === "google-forms-response-submitted"
    ? { ...summary, warning }
    : summary;
}

const createConnectorEventAutomationForWorkflow$ = command(
  async (
    { set },
    args: {
      readonly context: CreateEventAutomationWorkflowContext;
      readonly input: CreateConnectorEventAutomationInput;
    },
    signal: AbortSignal,
  ): Promise<AutomationResult> => {
    const connectorSlug = workflowAutomationAccountConnectorSlug(
      args.input.eventType,
    );
    if (connectorSlug === null) {
      throw new Error(
        `Missing connector slug for event type ${args.input.eventType}`,
      );
    }
    const owner = {
      orgId: args.input.orgId,
      userId: args.input.member.userId,
    };
    const confirmedGmailId =
      connectorSlug === "gmail"
        ? await set(
            confirmedGmailAccount$,
            {
              ...owner,
              choice: args.input.gmailChoice,
              requestedEmail: args.input.requestedEmail,
            },
            signal,
          )
        : undefined;
    if (confirmedGmailId === null) {
      return gmailSelectionRequired;
    }
    const connectorId =
      confirmedGmailId ??
      (await set(
        readWorkflowAutomationConnectorAccount$,
        { ...owner, workflowId: args.context.workflowId, connectorSlug },
        signal,
      ));
    signal.throwIfAborted();
    if (
      connectorId === null &&
      (connectorSlug !== "google-meet" || args.input.enabled)
    ) {
      return {
        kind: "bad-request",
        message: CREATE_UNAVAILABLE_MESSAGES[connectorSlug],
      };
    }
    const prepared = await set(
      prepareConnectorEventCreation$,
      { input: args.input, owner, connectorId },
      signal,
    );
    signal.throwIfAborted();
    if (prepared.kind !== "ok") {
      return prepared;
    }
    // eslint-disable-next-line api/signal-check-await -- Complete the committed automation handoff and its watch compensation before propagating cancellation.
    const created = await set(insertEventAutomation$, {
      ...args.context,
      input: prepared.insertInput,
      confirmedGmailId,
      currentTime: nowDate(),
      expectedEventConnectorId: prepared.expectedEventConnectorId,
    });
    if (created.kind === "already-created") {
      return {
        kind: "conflict",
        message:
          "This trigger was already submitted. Refresh the chat to check its status.",
      };
    }
    if (created.kind !== "ok") {
      return {
        kind: "bad-request",
        message:
          connectorSlug === "gmail" && created.currentConnectorId === null
            ? CREATE_UNAVAILABLE_MESSAGES.gmail
            : CREATE_ACCOUNT_CHANGED_MESSAGES[connectorSlug],
      };
    }
    const summary = createdSummaryWithWarning(
      created.summary,
      prepared.warning,
    );
    const checkAbortBeforeWatch =
      connectorSlug !== "google-forms" && connectorSlug !== "google-meet";
    if (!args.input.enabled || !prepared.watch) {
      if (checkAbortBeforeWatch) {
        signal.throwIfAborted();
      }
      return { kind: "ok", summary };
    }
    if (connectorId === null) {
      throw new Error(
        `Enabled ${connectorSlug} automation lost account projection`,
      );
    }
    if (checkAbortBeforeWatch) {
      signal.throwIfAborted();
    }
    return await set(
      ensureCreatedAutomationWatch$,
      {
        summary,
        automation: {
          orgId: owner.orgId,
          ownerUserId: owner.userId,
          eventType: prepared.insertInput.eventType,
          eventConfig: prepared.insertInput.eventConfig,
          eventConnectorId: prepared.expectedEventConnectorId ?? connectorId,
        },
        watchPlan: prepared.watch,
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
      .returning(
        automationWithChatThreadColumns({
          orgId: args.input.orgId,
          userId: args.input.member.userId,
          workflowId: args.workflowId,
        }),
      );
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
  "google-calendar-event-created": createConnectorEventAutomationForWorkflow$,
  "google-calendar-event-updated": createConnectorEventAutomationForWorkflow$,
  "google-calendar-event-cancelled": createConnectorEventAutomationForWorkflow$,
  "google-forms-response-submitted": createConnectorEventAutomationForWorkflow$,
  "google-meet-transcript-generated":
    createConnectorEventAutomationForWorkflow$,
  "notion-child-page-created": createConnectorEventAutomationForWorkflow$,
  "notion-database-item-created": createConnectorEventAutomationForWorkflow$,
  "notion-page-content-updated": createConnectorEventAutomationForWorkflow$,
  "gmail-new-message": createConnectorEventAutomationForWorkflow$,
  "gmail-label-applied": createConnectorEventAutomationForWorkflow$,
};

const createEventAutomationForWorkflow$ = command(
  async <T extends WorkflowAutomationEventType>(
    { set }: { readonly set: Setter },
    args: {
      readonly input: EventInputs[T] & { readonly eventType: T };
      readonly workflowId: string;
      readonly workflowTitle: string;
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
    if ("kind" in threadPreparation) {
      return threadPreparation;
    }
    const context = {
      ...workflow,
      threadPreparation,
      automationId: input.reviewedTriggerId,
    };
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
    let result: AutomationResult;
    if (!automationCreateInputIsSchedule(args)) {
      result = await set(
        createEventAutomationForWorkflow$,
        {
          input: args,
          workflowId: workflow.id,
          workflowTitle: workflow.displayName ?? workflow.name,
        },
        signal,
      );
    } else {
      const now = nowDate();
      const scheduleError = validateSchedule(args.schedule, now);
      if (scheduleError) {
        return { kind: "bad-request", message: scheduleError };
      }
      result = {
        kind: "ok",
        summary: await set(
          insertScheduleAutomation$,
          {
            input: args,
            workflowId: workflow.id,
            columns: scheduleToColumns(args.schedule),
            nextRunAt: resolveNextRunAt(args.schedule, args.enabled, now),
            currentTime: now,
          },
          signal,
        ),
      };
    }
    signal.throwIfAborted();
    if (result.kind === "ok") {
      await set(
        publishThreadBoundWorkflowAutomationChanged$,
        { userId: result.summary.ownerUserId, orgId: args.orgId },
        result.summary.chatThreadId,
      );
      signal.throwIfAborted();
    }
    return result;
  },
);

interface OwnedAutomation {
  readonly lastOccurrence: WorkflowScheduleOccurrence | null;
  readonly officialDefinitionName: string | null;
  readonly automation: AutomationRow;
  readonly chatThreadId: string | null;
}

export const publishThreadBoundWorkflowAutomationChanged$ = command(
  async (
    { set },
    owner: { readonly userId: string; readonly orgId: string },
    chatThreadId: string | null,
  ): Promise<void> => {
    if (chatThreadId === null) {
      return;
    }
    await set(
      publishMemberSignal$,
      owner,
      `chatThreadAutomationsChanged:${chatThreadId}`,
    );
  },
);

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

const persistConnectorEventConfigUpdate$ = command(
  async (
    { set },
    args: {
      readonly automation: AutomationRow;
      readonly connectorId: string;
      readonly eventConfig: WorkflowAutomationEventConfig;
      readonly where: ReturnType<typeof and>;
    },
    signal: AbortSignal,
  ): Promise<
    | { readonly kind: "ok"; readonly row: AutomationRowWithThread }
    | { readonly kind: "account-changed" }
    | { readonly kind: "not-updated" }
  > => {
    const settled = await settle(
      set(writeDb$)
        .update(workflowAutomations)
        .set({
          eventConfig: args.eventConfig,
          eventConnectorId: args.connectorId,
          updatedAt: nowDate(),
        })
        .where(args.where)
        .returning(
          automationWithChatThreadColumns({
            orgId: args.automation.orgId,
            userId: args.automation.ownerUserId,
            workflowId: args.automation.workflowId,
          }),
        ),
    );
    signal.throwIfAborted();
    if (!settled.ok) {
      if (isAutomationEventConnectorMissing(settled.error)) {
        return { kind: "account-changed" };
      }
      throw settled.error;
    }
    const [row] = settled.value;
    return row ? { kind: "ok", row } : { kind: "not-updated" };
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
    const pinned = await set(
      confirmedGmailAccount$,
      { ...owner, boundId: args.automation.eventConnectorId, editing: true },
      signal,
    );
    if (pinned === null) {
      return gmailSelectionRequired;
    }
    const eventConnectorId =
      pinned ??
      (await set(
        readWorkflowAutomationConnectorAccount$,
        {
          ...owner,
          workflowId: args.automation.workflowId,
          connectorSlug: "gmail",
        },
        signal,
      ));
    signal.throwIfAborted();
    if (eventConnectorId === null) {
      return {
        kind: "bad-request",
        message: ENABLED_AUTOMATION_UNAVAILABLE_MESSAGES.gmail,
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
    // Preserve the mailbox observed before resolving a label.
    const persisted = await set(
      persistConnectorEventConfigUpdate$,
      {
        automation: args.automation,
        connectorId: eventConnectorId,
        eventConfig: preparedConfig.eventConfig,
        where: and(
          eq(workflowAutomations.id, args.automation.id),
          eq(workflowAutomations.orgId, args.orgId),
          eq(workflowAutomations.ownerUserId, args.member.userId),
          pinned
            ? and(
                observedWorkflowAutomationCondition(args.automation),
                workflowEventConnectorAllowedSql(owner, pinned),
              )
            : gmailSelectedAccountCondition({
                ...owner,
                workflowId: args.automation.workflowId,
                connectorId: eventConnectorId,
              }),
        ),
      },
      signal,
    );
    const summary =
      persisted.kind === "ok"
        ? eventRowToSummary(persisted.row, persisted.row.chatThreadId)
        : null;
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

const reconcileGoogleCalendarTargetBestEffort$ = command(
  async (
    { set },
    target: StagedGoogleCalendarWatchTarget | null,
  ): Promise<void> => {
    if (target === null) {
      return;
    }
    await bestEffort(
      set(
        reconcileGoogleCalendarWatchState$,
        { ...target },
        new AbortController().signal,
      ),
    );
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
        message: ENABLED_AUTOMATION_UNAVAILABLE_MESSAGES["google-calendar"],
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
        await set(reconcileGoogleCalendarTargetBestEffort$, stagedTarget);
        signal.throwIfAborted();
      }
    }
    const persistence = set(
      persistConnectorEventConfigUpdate$,
      {
        automation: args.automation,
        connectorId: eventConnectorId,
        eventConfig,
        where: and(
          eq(workflowAutomations.orgId, args.orgId),
          eq(workflowAutomations.id, args.automation.id),
        ),
      },
      signal,
    );
    const persisted =
      stagedTarget === null
        ? await persistence
        : await onRejection(persistence, () => {
            return set(reconcileGoogleCalendarTargetBestEffort$, stagedTarget);
          });
    if (persisted.kind !== "ok") {
      await set(reconcileGoogleCalendarTargetBestEffort$, stagedTarget);
      signal.throwIfAborted();
      return {
        kind: "bad-request",
        message:
          persisted.kind === "account-changed"
            ? "Google Calendar account selection changed; retry the update"
            : "Google Calendar automation changed; retry the update",
      };
    }
    const summary = await set(
      rowToSummary$,
      persisted.row,
      { chatThreadId: persisted.row.chatThreadId },
      signal,
    );
    if (targetChanged) {
      await set(reconcileGoogleCalendarTargetBestEffort$, previousTarget);
    }
    return { kind: "ok", summary };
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
        .returning(
          automationWithChatThreadColumns({
            orgId: args.automation.orgId,
            userId: args.automation.ownerUserId,
            workflowId: args.automation.workflowId,
          }),
        );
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

function scheduleChanged(): AutomationActionFailure {
  return {
    kind: "conflict",
    message: "The schedule changed. Refresh it and try again.",
  };
}

// An unchanged schedule must retain its queued or running occurrence,
// including ownership of the next time and the failure count.
function sameSchedule(
  row: AutomationRow,
  schedule: WorkflowSchedule,
  now: Date,
): boolean {
  if (row.scheduleType !== schedule.type) {
    return false;
  }
  if (schedule.type === "loop") {
    return row.intervalSeconds === schedule.intervalSeconds;
  }
  if (row.timezone !== schedule.timezone) {
    return false;
  }
  if (schedule.type === "cron") {
    return row.cronExpression === schedule.cronExpression;
  }
  // An expired time still goes through the normal validation error.
  const atTime = parseScheduledAtTime(schedule.atTime, schedule.timezone);
  return (
    atTime.ok &&
    atTime.date > now &&
    row.atTime?.getTime() === atTime.date.getTime()
  );
}

function scheduleHistoryOnEdit(type: WorkflowScheduleType) {
  return {
    lastLoopInputId: null,
    ...(type === "loop" ? {} : { lastLoopStartedAt: null }),
    ...(type === "cron"
      ? {}
      : { lastCronInputId: null, lastCreditSkipAt: null }),
  };
}

type UpdateAutomationResult =
  | AutomationResult
  | { readonly kind: "unchanged"; readonly summary: WorkflowAutomationSummary };

export const updateWorkflowAutomation$ = command(
  async (
    { set },
    args: UpdateAutomationInput,
    signal: AbortSignal,
  ): Promise<UpdateAutomationResult> => {
    const writeDb = set(writeDb$);
    const owned = await set(loadOwnedAutomation$, args, signal);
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
      const { orgId, member, eventConfig } = args;
      return await set(
        updateEventAutomationForWorkflow$,
        { orgId, member, automation, eventConfig },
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
    if (sameSchedule(automation, args.schedule, now)) {
      return {
        kind: "unchanged",
        summary: await set(rowToSummary$, automation, owned, signal),
      };
    }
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
    const pending = await set(scheduleEditTarget$, owned, signal);
    signal.throwIfAborted();
    if (
      pending === "claimed" &&
      (automation.scheduleType === "once" || cols.scheduleType === "once")
    ) {
      return {
        kind: "conflict",
        message:
          "The scheduled run has already started. Retry after it finishes.",
      };
    }
    // A running recurrence can finish. Its callback cannot advance this edit.
    const target = pending === "claimed" ? undefined : pending;
    const edit = writeDb
      .update(workflowAutomations)
      .set({
        ...cols,
        ...scheduleHistoryOnEdit(cols.scheduleType),
        pendingScheduleEventId: null,
        nextRunAt,
        updatedAt: now,
      })
      .where(observedWorkflowAutomationCondition(automation))
      .returning(
        automationWithChatThreadColumns({
          orgId: automation.orgId,
          userId: automation.ownerUserId,
          workflowId: automation.workflowId,
        }),
      );
    const saved = writeDb.$with("edited_schedule").as(edit);
    const result = await settle(
      target
        ? writeDb
            .with(
              saved,
              ...scheduleEditRevocationCtes(writeDb, saved, target, now),
            )
            .select()
            .from(saved)
        : edit,
      signal,
    );
    if (!result.ok) {
      if (target && isScheduleRevocationConflict(result.error)) {
        return scheduleChanged();
      }
      throw result.error;
    }
    const [row] = result.value;
    if (row && target) {
      await set(
        publishChatThreadMessageCreated$,
        {
          orgId: automation.orgId,
          userId: automation.ownerUserId,
          threadId: target.chatThreadId,
        },
        signal,
      );
    }
    signal.throwIfAborted();
    if (!row) {
      return scheduleChanged();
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
  readonly gmailChoice?: GmailTriggerQuery;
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
    await set(
      revokeDeletedWorkflowAutomationInputs$,
      { orgId: args.orgId, automationId: owned.automation.id },
      signal,
    );
    signal.throwIfAborted();
    await set(
      reconcileAutomationEventWatches$,
      { automations: [owned.automation] },
      signal,
    );
    signal.throwIfAborted();
    await set(
      publishThreadBoundWorkflowAutomationChanged$,
      { orgId: args.orgId, userId: args.member.userId },
      owned.chatThreadId,
    );
    signal.throwIfAborted();
    return { kind: "deleted" };
  },
);

const ensureEnabledAutomationWatch$ = command(
  async (
    { set },
    args: {
      readonly previousAutomation: AutomationRow;
      readonly enabledAutomation: AutomationRow;
      readonly hadConsumer: boolean;
      readonly pinnedGmail: boolean;
    },
    signal: AbortSignal,
  ): Promise<AutomationActionFailure | null> => {
    const { enabledAutomation } = args;
    const provider = workflowAutomationAccountConnectorSlug(
      enabledAutomation.eventType,
    );
    if (
      provider !== "gmail" &&
      provider !== "google-meet" &&
      provider !== "google-calendar"
    ) {
      return null;
    }
    const rollback = async (): Promise<void> => {
      await set(writeDb$)
        .update(workflowAutomations)
        .set({
          ...(args.pinnedGmail
            ? {
                eventConfig: args.previousAutomation.eventConfig,
                eventConnectorId: args.previousAutomation.eventConnectorId,
              }
            : {}),
          enabled: args.previousAutomation.enabled,
          nextRunAt: args.previousAutomation.nextRunAt,
          updatedAt: nowDate(),
        })
        .where(
          args.pinnedGmail
            ? observedWorkflowAutomationCondition(enabledAutomation)
            : eq(workflowAutomations.id, args.previousAutomation.id),
        );
      await set(
        reconcileAutomationEventWatches$,
        { automations: [enabledAutomation] },
        new AbortController().signal,
      );
    };
    if (enabledAutomation.eventConnectorId === null) {
      await rollback();
      signal.throwIfAborted();
      return {
        kind: "bad-request",
        message: ENABLED_AUTOMATION_UNAVAILABLE_MESSAGES[provider],
      };
    }
    const target = {
      orgId: enabledAutomation.orgId,
      userId: enabledAutomation.ownerUserId,
      connectorId: enabledAutomation.eventConnectorId,
    };
    let watch: Promise<
      | { readonly kind: "ok" }
      | {
          readonly kind: "bad_request" | "bad-request";
          readonly message: string;
        }
    >;
    if (provider === "gmail") {
      watch = set(
        ensureGmailWatchForUser$,
        { ...target, forceRefresh: !args.hadConsumer },
        signal,
      );
    } else if (provider === "google-meet") {
      watch = set(
        ensureGoogleMeetTranscriptGeneratedSubscriptionForUser$,
        target,
        signal,
      );
    } else {
      if (!supportedGoogleCalendarEventType(enabledAutomation.eventType)) {
        throw new Error("Expected a Google Calendar event automation");
      }
      watch = set(
        ensureGoogleCalendarWatchForUser$,
        {
          ...target,
          calendarId: parseGoogleCalendarEventConfig(
            enabledAutomation.eventType,
            enabledAutomation.eventConfig,
          ).calendarId,
          forceRefresh: !args.hadConsumer,
        },
        signal,
      );
    }
    // Finish compensating an interrupted subscription with the cleanup signal.
    const result = await onRejection(watch, rollback);
    if (signal.aborted) {
      await rollback();
      signal.throwIfAborted();
    }
    if (result.kind !== "ok") {
      await rollback();
      signal.throwIfAborted();
      return { kind: "bad-request", message: result.message };
    }
    signal.throwIfAborted();
    return null;
  },
);

type PreparedEnabledAccount =
  | { readonly kind: "ok"; readonly required: false }
  | {
      readonly kind: "ok";
      readonly required: true;
      readonly pinnedGmail?: boolean;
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

const prepareConfirmedGmailEnable$ = command(
  async (
    { set },
    automation: AutomationRow,
    choice: GmailTriggerQuery | undefined,
    signal: AbortSignal,
  ): Promise<PreparedEnabledAccount | AutomationActionFailure | undefined> => {
    const owner = { orgId: automation.orgId, userId: automation.ownerUserId };
    const pinned = await set(
      confirmedGmailAccount$,
      { ...owner, choice, boundId: automation.eventConnectorId },
      signal,
    );
    signal.throwIfAborted();
    if (pinned === undefined) {
      return undefined;
    }
    if (!pinned || !supportedGmailEventType(automation.eventType)) {
      return gmailSelectionRequired;
    }
    if (automation.enabled && automation.eventConnectorId !== pinned) {
      return {
        kind: "conflict",
        message: "Disable this trigger before changing the Gmail mailbox.",
      };
    }
    const prepared = await set(
      prepareGmailEventConfigForPersist$,
      {
        ...owner,
        connectorId: pinned,
        eventType: automation.eventType,
        eventConfig: gmailAutomationEventConfigSchema.parse(
          automation.eventConfig,
        ),
      },
      signal,
    );
    if (prepared.kind !== "ok") {
      return prepared;
    }
    return {
      kind: "ok",
      required: true,
      pinnedGmail: true,
      eventConnectorId: pinned,
      eventConfig: prepared.eventConfig,
    };
  },
);

const prepareEnabledAutomationAccount$ = command(
  async (
    { set },
    automation: AutomationRow,
    choice: GmailTriggerQuery | undefined,
    signal: AbortSignal,
  ): Promise<PreparedEnabledAccount | AutomationActionFailure> => {
    const provider = workflowAutomationAccountConnectorSlug(
      automation.eventType,
    );
    if (provider === null) {
      return { kind: "ok", required: false };
    }
    const accountScope = {
      orgId: automation.orgId,
      userId: automation.ownerUserId,
      workflowId: automation.workflowId,
      connectorSlug: provider,
    };
    if (provider === "gmail") {
      const gmail = await set(
        prepareConfirmedGmailEnable$,
        automation,
        choice,
        signal,
      );
      signal.throwIfAborted();
      if (gmail) {
        return gmail;
      }
    }
    const eventConnectorId = await set(
      readWorkflowAutomationConnectorAccount$,
      accountScope,
      signal,
    );
    signal.throwIfAborted();
    if (eventConnectorId === null) {
      return {
        kind: "bad-request",
        message: ENABLED_AUTOMATION_UNAVAILABLE_MESSAGES[provider],
      };
    }
    if (provider === "notion") {
      if (!supportedNotionEventType(automation.eventType)) {
        throw new Error("Notion automation account projection is incomplete");
      }
      const eventConfig = notionConfigWithConnectorId(
        automation.eventType,
        automation.eventConfig,
        eventConnectorId,
      );
      const validation = await set(
        validateNotionEventConfigForConnector$,
        {
          orgId: automation.orgId,
          userId: automation.ownerUserId,
          connectorId: eventConnectorId,
          eventType: automation.eventType,
          eventConfig,
        },
        signal,
      );
      signal.throwIfAborted();
      if (validation.kind !== "ok") {
        return { kind: "bad-request", message: validation.message };
      }
      const currentConnectorId = await set(
        readWorkflowAutomationConnectorAccount$,
        accountScope,
        signal,
      );
      signal.throwIfAborted();
      if (currentConnectorId === null) {
        return {
          kind: "bad-request",
          message: ENABLED_AUTOMATION_UNAVAILABLE_MESSAGES.notion,
        };
      }
      if (currentConnectorId !== eventConnectorId) {
        return {
          kind: "bad-request",
          message:
            "Notion account selection changed; retry enabling the automation",
        };
      }
      if (eventConfig === null) {
        throw new Error("Enabled connector automation config is incomplete");
      }
      return { kind: "ok", required: true, eventConnectorId, eventConfig };
    }
    if (provider === "google-calendar") {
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
      return {
        kind: "ok",
        required: true,
        eventConnectorId,
        eventConfig: { ...parsedConfig, calendarId },
      };
    }
    if (automation.eventConfig === null) {
      throw new Error("Enabled connector automation config is incomplete");
    }
    return {
      kind: "ok",
      required: true,
      eventConnectorId,
      eventConfig: automation.eventConfig,
    };
  },
);

type AutomationRowWithThread = AutomationRow & {
  readonly chatThreadId: string | null;
};

type PersistEnabledResult =
  | AutomationActionFailure
  | { readonly kind: "schedule-changed" }
  | { readonly kind: "ok"; readonly row: AutomationRowWithThread };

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

function changedEnableTarget(
  automation: AutomationRow,
  account: PreparedEnabledAccount,
): PersistEnabledResult {
  if (isUserSchedule(automation)) {
    return { kind: "schedule-changed" };
  }
  if (automation.officialBlueprintKey !== null) {
    return { kind: "conflict", message: OFFICIAL_AUTOMATION_CHANGED_MESSAGE };
  }
  if (account.required && account.pinnedGmail) {
    return {
      kind: "conflict",
      message: "The Gmail trigger changed. Review it before enabling it again.",
    };
  }
  throw new Error("Failed to enable workflow automation");
}

const persistEnabledWorkflowAutomation$ = command(
  async (
    { set },
    args: {
      readonly automation: AutomationRow;
      readonly orgId: string;
      readonly nextRunAt: Date | null;
      readonly now: Date;
      readonly inheritedAutonomyBudget?: number;
      readonly account: PreparedEnabledAccount;
    },
    signal: AbortSignal,
  ): Promise<PersistEnabledResult> => {
    const db = set(writeDb$);
    const values = {
      enabled: true,
      ...(args.account.required
        ? {
            eventConnectorId: args.account.eventConnectorId,
            eventConfig: args.account.eventConfig,
          }
        : {}),
      nextRunAt: args.nextRunAt,
      pendingScheduleEventId: null,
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
    const owner = {
      orgId: args.automation.orgId,
      userId: args.automation.ownerUserId,
      workflowId: args.automation.workflowId,
    };
    let row: AutomationRowWithThread | undefined;
    if (
      args.automation.kind === "event" &&
      args.automation.eventType === "webhook-received"
    ) {
      const { entitlement, missingEntitlementOrg, eligible, outcome } =
        enabledWebhookEntitlementPlan(args.orgId);
      const enabled = db.$with("enabled_automation").as(
        db
          .update(workflowAutomations)
          .set(values)
          .where(
            and(
              workflowAutomationToggleCondition(args.automation, true),
              eligible,
            ),
          )
          .returning({
            ...observedAutomationColumns(),
            chatThreadId: automationChatThreadSubquery(owner),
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
      if (
        !checkWebhookEntitlementOutcome(
          args.orgId,
          result?.enable_outcome,
          "Missing automation enable result",
        )
      ) {
        return workflowWebhookTeamRequiredResult();
      }
      row = result?.enabled_automation ?? undefined;
    } else {
      const settled = await settle(
        db
          .update(workflowAutomations)
          .set(values)
          .where(
            args.account.required && args.account.pinnedGmail
              ? and(
                  observedWorkflowAutomationCondition(args.automation),
                  workflowEventConnectorAllowedSql(
                    owner,
                    args.account.eventConnectorId,
                  ),
                )
              : workflowAutomationToggleCondition(args.automation, true),
          )
          .returning(automationWithChatThreadColumns(owner)),
      );
      signal.throwIfAborted();
      if (!settled.ok) {
        if (isAutomationEventConnectorMissing(settled.error)) {
          return {
            kind: "bad-request",
            message:
              "Connector account selection changed; retry enabling the automation",
          };
        }
        throw settled.error;
      }
      [row] = settled.value;
    }
    if (!row) {
      return changedEnableTarget(args.automation, args.account);
    }
    return { kind: "ok", row };
  },
);

const publishAutomationToggle$ = command(
  async (
    { set },
    args: {
      readonly row: AutomationRow;
      readonly lastOccurrence?: WorkflowScheduleOccurrence | null;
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
    await set(
      publishThreadBoundWorkflowAutomationChanged$,
      { orgId: row.orgId, userId: memberUserId },
      resolvedChatThreadId,
    );
    signal.throwIfAborted();
    return {
      kind: "ok",
      summary: await set(
        rowToSummary$,
        row,
        {
          chatThreadId: resolvedChatThreadId,
          officialDefinitionName,
          lastOccurrence:
            row.scheduleType === "loop" ? args.lastOccurrence : null,
        },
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
      readWorkflowAutomationConnectorAccount$,
      {
        ...owner,
        workflowId: target.workflowId,
        connectorSlug: "google-forms",
      },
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

function nextRunAtForToggle(row: AutomationRow, enabled: boolean, now: Date) {
  return row.kind === "schedule"
    ? resolveNextRunAt(rowToSchedule(row), enabled, now, row.lastRunAt)
    : row.nextRunAt;
}

const prepareAutomationToggle$ = command(
  async (
    { set },
    args: AutomationActionInput,
    enabled: boolean,
    signal: AbortSignal,
  ): Promise<OwnedAutomation | AutomationResult> => {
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
    if (!isUserSchedule(automation)) {
      return owned;
    }
    if (automation.enabled === enabled) {
      return {
        kind: "ok",
        summary: await set(rowToSummary$, automation, owned, signal),
      };
    }
    if (
      enabled &&
      automation.scheduleType === "once" &&
      automation.atTime !== null &&
      automation.atTime <= nowDate()
    ) {
      return {
        kind: "conflict",
        message:
          "This one-time schedule has passed. Set a future time before enabling it.",
      };
    }
    return owned;
  },
);

// A concurrent toggle may have fulfilled this request. Never apply a time
// computed from an earlier revision to a schedule that has since been edited.
const resolveChangedScheduleToggle$ = command(
  async (
    { set },
    args: AutomationActionInput,
    enabled: boolean,
    signal: AbortSignal,
  ): Promise<AutomationResult> => {
    const current = await set(prepareAutomationToggle$, args, enabled, signal);
    if ("kind" in current) {
      return current;
    }
    return scheduleChanged();
  },
);

export const enableWorkflowAutomation$ = command(
  async (
    { set },
    args: AutomationActionInput,
    signal: AbortSignal,
  ): Promise<AutomationResult> => {
    const owned = await set(prepareAutomationToggle$, args, true, signal);
    if ("kind" in owned) {
      return owned;
    }
    const { automation } = owned;
    const now = nowDate();
    const nextRunAt = nextRunAtForToggle(automation, true, now);
    // Forms publishes its watch and cursor with activation. It must not
    // pass through the generic enable-then-reconcile path.
    if (automation.eventType === "google-forms-response-submitted") {
      return await set(
        enableGoogleFormsAutomation$,
        {
          automation,
          memberUserId: args.member.userId,
          nextRunAt,
          inheritedAutonomyBudget: args.inheritedAutonomyBudget,
        },
        signal,
      );
    }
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
    const account = await set(
      prepareEnabledAutomationAccount$,
      automation,
      args.gmailChoice,
      signal,
    );
    if (account.kind !== "ok") {
      return account;
    }
    const watchHadConsumer =
      account.required && supportedGmailEventType(automation.eventType)
        ? await set(
            hasEnabledGmailConsumer$,
            {
              orgId: automation.orgId,
              userId: automation.ownerUserId,
              connectorId: account.eventConnectorId,
            },
            signal,
          )
        : account.required &&
            supportedGoogleCalendarEventType(automation.eventType)
          ? await set(
              hasEnabledGoogleCalendarConsumer$,
              {
                orgId: automation.orgId,
                userId: automation.ownerUserId,
                connectorId: account.eventConnectorId,
                calendarId: parseGoogleCalendarEventConfig(
                  automation.eventType,
                  account.eventConfig,
                ).calendarId,
              },
              signal,
            )
          : false;
    signal.throwIfAborted();
    const enabled = await set(
      persistEnabledWorkflowAutomation$,
      {
        automation,
        orgId: args.orgId,
        nextRunAt,
        now,
        inheritedAutonomyBudget: args.inheritedAutonomyBudget,
        account,
      },
      signal,
    );
    if (enabled.kind === "schedule-changed") {
      return await set(resolveChangedScheduleToggle$, args, true, signal);
    }
    if (enabled.kind !== "ok") {
      return enabled;
    }
    if (enabled.row.kind === "event") {
      const watchFailure = await set(
        ensureEnabledAutomationWatch$,
        {
          previousAutomation: automation,
          enabledAutomation: enabled.row,
          hadConsumer: watchHadConsumer,
          pinnedGmail: account.required && !!account.pinnedGmail,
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
        memberUserId: args.member.userId,
        officialDefinitionName: owned.officialDefinitionName,
        chatThreadId: enabled.row.chatThreadId,
        lastOccurrence: owned.lastOccurrence,
      },
      signal,
    );
    signal.throwIfAborted();
    return result;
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
          pendingScheduleEventId: null,
          nextRunAt: args.nextRunAt,
          updatedAt: args.now,
          ...(args.automation.officialBlueprintKey === null
            ? {}
            : { officialIntendedEnabled: false }),
        })
        .where(workflowAutomationToggleCondition(args.automation, false))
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
    const owned = await set(prepareAutomationToggle$, args, false, signal);
    if ("kind" in owned) {
      return owned;
    }
    const now = nowDate();
    const nextRunAt = nextRunAtForToggle(owned.automation, false, now);
    const row = await set(
      persistDisabledWorkflowAutomation$,
      { automation: owned.automation, nextRunAt, now },
      signal,
    );
    signal.throwIfAborted();
    if (!row) {
      if (isUserSchedule(owned.automation)) {
        return await set(resolveChangedScheduleToggle$, args, false, signal);
      }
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
      await set(writeDb$)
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
        lastOccurrence: owned.lastOccurrence,
      },
      signal,
    );
  },
);
