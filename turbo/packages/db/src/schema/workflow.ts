import type { ContentBundle } from "../jsonb-contracts/content-bundle";
import {
  pgTable,
  uuid,
  timestamp,
  text,
  varchar,
  integer,
  uniqueIndex,
  index,
  check,
  jsonb,
} from "drizzle-orm/pg-core";
import { sql } from "drizzle-orm";
import { chatThreads } from "./chat-thread";
import { connectors } from "./connector";
import { workflowAutomationColumns } from "../columns/workflow-automation";
import type {
  WorkflowRecap,
  WorkflowAttachments,
  OfficialWorkflowArchivedSnapshot,
} from "../jsonb-contracts/workflow";
export type { WorkflowAutomationEventConfig } from "@okouai/db/jsonb-contracts/workflow";

/**
 * Workflow visibility.
 *
 * Public workflows are visible within the org. Private workflows are visible
 * only to their owner.
 */
export type WorkflowVisibility = "public" | "private";
export type WorkflowOrganizationRole = "viewer" | "editor";
/** The local tool a skill-imported workflow came from. */
export type WorkflowImportSource = "claudeCode" | "codex";
export type OfficialWorkflowReconciliationStatus =
  "current" | "needs_reconfiguration" | "failed";

function workflowRecordColumns() {
  return {
    id: uuid("id").defaultRandom().primaryKey(),
    orgId: text("org_id").notNull(),
    name: varchar("name", { length: 64 }).notNull(),
    visibility: varchar("visibility", { length: 16 })
      .$type<WorkflowVisibility>()
      .notNull()
      .default("private"),
    organizationRole: varchar("organization_role", { length: 8 })
      .$type<WorkflowOrganizationRole>()
      .notNull()
      .default("viewer"),
    // Publication builds SKILL.md from the name, description and instruction.
    instruction: text("instruction"),
    recap: jsonb("recap").$type<WorkflowRecap>(),
    // An empty attachment set has an explicit descriptor distinct from SQL NULL.
    attachments: jsonb("attachments").$type<WorkflowAttachments>(),
    // Published SKILL.md and attachments delivered together for execution.
    contentBundle: jsonb("content_bundle").$type<ContentBundle>(),
    ownerUserId: text("owner_user_id").notNull(),
    displayName: varchar("display_name", { length: 256 }),
    description: text("description"),
    archivedOfficialSnapshot: jsonb(
      "archived_official_snapshot",
    ).$type<OfficialWorkflowArchivedSnapshot>(),
    officialDefinitionName: varchar("official_definition_name", { length: 64 }),
    // Set once by the skill import when it creates the workflow; null for a
    // workflow made in Okou or imported by a session that named no tool.
    importSource: varchar("import_source", {
      length: 32,
    }).$type<WorkflowImportSource>(),
    // Attribution is written with the workflow, never inferred from its date.
    importSessionId: uuid("import_session_id"),
    createdBy: text("created_by").notNull(),
    updatedBy: text("updated_by").notNull(),
    createdAt: timestamp("created_at").defaultNow().notNull(),
    updatedAt: timestamp("updated_at").defaultNow().notNull(),
  };
}

/** Org-scoped Workflow definitions and their published content references. */
export const workflows = pgTable(
  "workflows",
  workflowRecordColumns(),
  (table) => {
    return {
      importSessionIdx: index("idx_workflows_import_session").on(
        table.importSessionId,
      ),
      // Public names are shared across the workspace; private names belong to members.
      publicOrgNameIdx: uniqueIndex("idx_workflows_public_org_name_unique")
        .on(table.orgId, table.name)
        .where(sql`visibility = 'public'`),
      // Ordinary names and Official definitions have independent identities.
      ordinaryPrivateOwnerNameIdx: uniqueIndex(
        "idx_workflows_ordinary_private_owner_name_unique",
      )
        .on(table.orgId, table.ownerUserId, table.name)
        .where(
          sql`visibility = 'private' AND official_definition_name IS NULL`,
        ),
      officialOwnerDefinitionIdx: uniqueIndex(
        "idx_workflows_official_owner_definition_unique",
      )
        .on(table.orgId, table.ownerUserId, table.officialDefinitionName)
        .where(sql`official_definition_name IS NOT NULL`),
      // A draining or rolled-back API can still install the retired definition.
      // Keep one owner identity across both names during the #41334 cutover.
      morningBriefOwnerIdx: uniqueIndex(
        "idx_workflows_morning_brief_owner_unique",
      )
        .on(table.orgId, table.ownerUserId)
        .where(
          sql`official_definition_name IN ('morning-brief', 'internal-test-morning-brief')`,
        ),
      orgIdx: index("idx_workflows_org").on(table.orgId),
      ownerIdx: index("idx_workflows_org_owner").on(
        table.orgId,
        table.ownerUserId,
      ),
      organizationRoleCheck: check(
        "workflows_organization_role_check",
        sql`${table.organizationRole} IN ('viewer', 'editor')`,
      ),
      officialInstallationCheck: check(
        "workflows_official_installation_check",
        sql`${table.officialDefinitionName} IS NULL OR (
          ${table.officialDefinitionName} = ${table.name}
          AND ${table.visibility} = 'private'
          AND ${table.instruction} IS NULL
          AND ${table.displayName} IS NULL
          AND ${table.description} IS NULL
        )`,
      ),
    };
  },
);

/** Historical system installations, addressable by their original ID and owner. */
export const archivedProactiveWorkflows = pgTable(
  "archived_proactive_workflows",
  {
    ...workflowRecordColumns(),
    chatThreadId: uuid("chat_thread_id").references(
      () => {
        return chatThreads.id;
      },
      {
        onDelete: "set null",
      },
    ),
  },
  (table) => {
    return [
      index("idx_archived_proactive_workflow_thread").on(table.chatThreadId),
      index("idx_archived_proactive_workflow_owner").on(
        table.orgId,
        table.ownerUserId,
      ),
      check(
        "chk_archived_proactive_workflow_private",
        sql`${table.visibility} = 'private' AND ${table.officialDefinitionName} IS NOT NULL`,
      ),
    ];
  },
);

/**
 * Shared automation chat thread for one workflow execution owner.
 *
 * Automation-fired runs use the automation owner's identity. Keep the linked
 * chat thread at the workflow-user level so every automation owned by the same
 * user for a workflow writes to one conversation.
 */
export const workflowUserAutomationThreads = pgTable(
  "workflow_user_automation_threads",
  {
    id: uuid("id").defaultRandom().primaryKey(),
    orgId: text("org_id").notNull(),
    userId: text("user_id").notNull(),
    workflowId: uuid("workflow_id")
      .notNull()
      .references(
        () => {
          return workflows.id;
        },
        { onDelete: "cascade" },
      ),
    chatThreadId: uuid("chat_thread_id").references(
      () => {
        return chatThreads.id;
      },
      { onDelete: "set null" },
    ),
    createdAt: timestamp("created_at").defaultNow().notNull(),
    updatedAt: timestamp("updated_at").defaultNow().notNull(),
  },
  (table) => {
    return [
      uniqueIndex("idx_workflow_user_automation_threads_unique").on(
        table.orgId,
        table.userId,
        table.workflowId,
      ),
      index("idx_workflow_user_automation_threads_chat_thread").on(
        table.chatThreadId,
      ),
      index("idx_workflow_user_automation_threads_workflow_user").on(
        table.workflowId,
        table.userId,
      ),
    ];
  },
);

/**
 * Schedule sub-type for a workflow automation.
 *
 * - `cron`: recurring at wall-clock times defined by a cron expression.
 * - `loop`: re-scheduled `interval_seconds` after each completion (no overlap).
 * - `once`: fires once at `at_time`, then auto-disables.
 *
 * Uses the same schedule semantics as the retired automation trigger rows.
 */
export type WorkflowScheduleType = "cron" | "loop" | "once";
export type WorkflowAutomationKind = "schedule" | "event";
export type WorkflowAutomationEventType =
  | "chat-run-finished"
  | "gmail-new-message"
  | "gmail-label-applied"
  | "github-deployment-status-created"
  | "github-issue-comment-created"
  | "github-pull-request"
  | "github-pull-request-review-submitted"
  | "github-workflow-job-completed"
  | "github-workflow-run-completed"
  | "google-calendar-event-created"
  | "google-calendar-event-updated"
  | "google-calendar-event-cancelled"
  | "google-forms-response-submitted"
  | "google-meet-transcript-generated"
  | "notion-child-page-created"
  | "notion-database-item-created"
  | "notion-page-content-updated"
  | "webhook-received";

export type WorkflowWebhookDisabledReason = "paid_plan_required";

/**
 * Workflow automations.
 *
 * An automation answers "when" a workflow runs; the workflow's SKILL.md is the
 * "what". Automation chat is shared at the workflow-user level by
 * `workflow_user_automation_threads`.
 *
 * Schedule automations are polled by `next_run_at`. Event automations keep
 * `next_run_at = NULL` and fire from their event-specific junction.
 */
export const workflowAutomations = pgTable(
  "workflow_automations",
  {
    ...workflowAutomationColumns(
      () => {
        return workflows.id;
      },
      () => {
        return connectors.id;
      },
    ),
  },
  (table) => {
    return [
      index("idx_workflow_automations_workflow").on(table.workflowId),
      index("idx_workflow_automations_org").on(table.orgId),
      index("idx_workflow_automations_event_connector").on(
        table.eventConnectorId,
      ),
      // Partial index for the time poller: enabled automations with a due run.
      index("idx_workflow_automations_next_run")
        .on(table.nextRunAt)
        .where(sql`enabled = true`),
      // Partial index for event-triggered automations: enabled event rows by org and event type.
      index("idx_workflow_automations_org_event_enabled")
        .on(table.orgId, table.eventType, table.createdAt)
        .where(sql`${table.enabled} = true AND ${table.kind} = 'event'`),
      check(
        "workflow_automations_deferral_pair_check",
        sql`(
          ${table.deferredAnchorAt} IS NULL
          AND ${table.deferredUntil} IS NULL
          AND ${table.deferredReason} IS NULL
        ) OR (
          ${table.deferredAnchorAt} IS NOT NULL
          AND ${table.deferredUntil} IS NOT NULL
          AND ${table.deferredReason} IS NOT NULL
        )`,
      ),
      // Each automation kind carries exactly its own config.
      check(
        "workflow_automations_schedule_config_check",
        sql`(
            kind = 'schedule'
            AND event_type IS NULL
            AND event_config IS NULL
            AND (
              (schedule_type = 'cron' AND cron_expression IS NOT NULL AND interval_seconds IS NULL AND at_time IS NULL)
              OR (schedule_type = 'loop' AND interval_seconds IS NOT NULL AND cron_expression IS NULL AND at_time IS NULL)
              OR (schedule_type = 'once' AND at_time IS NOT NULL AND cron_expression IS NULL AND interval_seconds IS NULL)
            )
          )
          OR (
            kind = 'event'
            AND event_type IN ('chat-run-finished', 'gmail-new-message', 'gmail-label-applied', 'github-deployment-status-created', 'github-issue-comment-created', 'github-pull-request', 'github-pull-request-review-submitted', 'github-workflow-job-completed', 'github-workflow-run-completed', 'google-calendar-event-created', 'google-calendar-event-updated', 'google-calendar-event-cancelled', 'google-forms-response-submitted', 'google-meet-transcript-generated', 'notion-child-page-created', 'notion-database-item-created', 'notion-page-content-updated', 'webhook-received')
            AND event_config IS NOT NULL
            AND schedule_type IS NULL
            AND cron_expression IS NULL
            AND interval_seconds IS NULL
            AND at_time IS NULL
          )`,
      ),
      check(
        "workflow_automations_autonomy_budget_check",
        sql`${table.autonomyBudget} BETWEEN 0 AND 128`,
      ),
      uniqueIndex("idx_workflow_automations_official_blueprint_unique")
        .on(table.workflowId, table.officialBlueprintKey)
        .where(sql`${table.officialBlueprintKey} IS NOT NULL`),
      check(
        "workflow_automations_official_binding_check",
        sql`(
          ${table.officialBlueprintKey} IS NULL
          AND ${table.officialAppliedFingerprint} IS NULL
          AND ${table.officialReconciliationStatus} IS NULL
          AND ${table.officialParameterBindings} IS NULL
          AND ${table.officialIntendedEnabled} IS NULL
        ) OR (
          ${table.officialBlueprintKey} IS NOT NULL
          AND ${table.officialAppliedFingerprint} ~ '^[0-9a-f]{64}$'
          AND ${table.kind} = 'schedule'
          AND ${table.officialReconciliationStatus} IN ('current', 'needs_reconfiguration', 'failed')
          AND jsonb_typeof(${table.officialParameterBindings}) = 'array'
          AND ${table.officialIntendedEnabled} IS NOT NULL
        )`,
      ),
    ];
  },
);

export const workflowWebhookAutomations = pgTable(
  "workflow_webhook_automations",
  {
    automationId: uuid("automation_id")
      .primaryKey()
      .references(
        () => {
          return workflowAutomations.id;
        },
        { onDelete: "cascade" },
      ),
    tokenHash: text("token_hash").notNull(),
    encryptedToken: text("encrypted_token").notNull(),
    encryptedSecret: text("encrypted_secret").notNull(),
    secretLastFour: varchar("secret_last_four", { length: 4 }).notNull(),
    disabledReason: varchar("disabled_reason", {
      length: 64,
    }).$type<WorkflowWebhookDisabledReason>(),
    lastReceivedAt: timestamp("last_received_at"),
    createdAt: timestamp("created_at").defaultNow().notNull(),
    updatedAt: timestamp("updated_at").defaultNow().notNull(),
  },
  (table) => {
    return [
      uniqueIndex("idx_workflow_webhook_automations_token_hash").on(
        table.tokenHash,
      ),
    ];
  },
);

export const workflowWebhookDeliveries = pgTable(
  "workflow_webhook_deliveries",
  {
    id: uuid("id").defaultRandom().primaryKey(),
    automationId: uuid("automation_id")
      .notNull()
      .references(
        () => {
          return workflowAutomations.id;
        },
        { onDelete: "cascade" },
      ),
    deliveryKey: text("delivery_key").notNull(),
    bodySha256: text("body_sha256").notNull(),
    status: varchar("status", { length: 32 }).notNull(),
    runId: uuid("run_id"),
    errorMessage: text("error_message"),
    receivedAt: timestamp("received_at").defaultNow().notNull(),
    createdAt: timestamp("created_at").defaultNow().notNull(),
  },
  (table) => {
    return [
      uniqueIndex("idx_workflow_webhook_deliveries_automation_key").on(
        table.automationId,
        table.deliveryKey,
      ),
      index("idx_workflow_webhook_deliveries_automation_received").on(
        table.automationId,
        table.receivedAt,
      ),
    ];
  },
);

export const workflowGithubProcessedEvents = pgTable(
  "workflow_github_processed_events",
  {
    id: uuid("id").defaultRandom().primaryKey(),
    automationId: uuid("automation_id")
      .notNull()
      .references(
        () => {
          return workflowAutomations.id;
        },
        { onDelete: "cascade" },
      ),
    githubDeliveryId: varchar("github_delivery_id", { length: 255 }).notNull(),
    repo: varchar("repo", { length: 255 }).notNull(),
    subjectType: varchar("subject_type", { length: 32 }),
    subjectNumber: integer("subject_number"),
    action: varchar("action", { length: 64 }).notNull(),
    labelNameNormalized: varchar("label_name_normalized", {
      length: 255,
    }),
    createdAt: timestamp("created_at").defaultNow().notNull(),
  },
  (table) => {
    return [
      uniqueIndex("idx_workflow_github_processed_automation_delivery").on(
        table.automationId,
        table.githubDeliveryId,
      ),
      index("idx_workflow_github_processed_subject").on(
        table.repo,
        table.subjectType,
        table.subjectNumber,
      ),
    ];
  },
);
