import type { ContentBundle } from "@okouai/api-contracts/contracts/content-bundle";
import {
  workflows,
  workflowWebhookAutomations,
  workflowUserAutomationThreads,
} from "@okouai/db/schema/workflow";
import { workflowAutomations } from "@okouai/db/runtime/workflow-automation";
import { and, eq, isNull, sql } from "drizzle-orm";

import { connectors } from "@okouai/db/runtime/connector";
import { chatThreadConnectorSelections } from "@okouai/db/schema/chat-thread-connector-selection";
import {
  pgTextDecoder,
  nullableDriverValueDecoder,
} from "../../lib/db-structured-result";
import { QueryBuilder, alias } from "drizzle-orm/pg-core";
import {
  configuredProjectionColumns,
  ownerProjectionCondition,
} from "../services/workflow-automation-account-projection.service";
import {
  workflowAutomationAccountConnectorSlug,
  type WorkflowAutomationAccountConnectorSlug,
} from "../services/workflow-automation-account-classification.service";
import { prepareChatThreadInsert } from "../services/chat-thread-create.service";
import type { WorkflowThreadPreparation } from "../services/workflow-user-automation-thread.service";
import type { WorkflowAttachments } from "@okouai/db/jsonb-contracts/workflow";
import type { WorkflowCopySource } from "./workflow-copy-source";

export type PreparedCopiedWebhook = Pick<
  typeof workflowWebhookAutomations.$inferInsert,
  "tokenHash" | "encryptedToken" | "encryptedSecret" | "secretLastFour"
>;
export type CopyWorkflowDatabaseResult =
  | {
      readonly kind: "conflict";
      readonly message: string;
    }
  | {
      readonly kind: "ok";
      readonly inserted: {
        readonly id: string;
      };
      readonly accountConnectorSlugs: readonly WorkflowAutomationAccountConnectorSlug[];
    };

export interface WorkflowCopyPublicationArgs {
  readonly orgId: string;
  readonly userId: string;
  readonly attachments: WorkflowAttachments;
  readonly contentBundle: ContentBundle;
  readonly targetWorkflowId: string;
  readonly threadPreparation: WorkflowThreadPreparation | null;
  readonly currentTime: Date;
  readonly inheritedAutonomyBudget: number | undefined;
  readonly source: WorkflowCopySource;
  readonly cleanupJobId: string | null;
  readonly preparedWebhooks: ReadonlyMap<string, PreparedCopiedWebhook>;
}

export function copyConnectorSlugs(
  rows: readonly (typeof workflowAutomations.$inferSelect)[],
) {
  return [
    ...new Set(
      rows
        .map((row) => {
          return workflowAutomationAccountConnectorSlug(row.eventType);
        })
        .filter((slug): slug is WorkflowAutomationAccountConnectorSlug => {
          return slug !== null;
        }),
    ),
  ].sort();
}

export function workflowCopyRowValues(
  args: WorkflowCopyPublicationArgs,
): typeof workflows.$inferInsert {
  const { sourceWorkflow } = args.source;
  return {
    id: args.targetWorkflowId,
    orgId: args.orgId,
    name: sourceWorkflow.name,
    visibility: "private",
    instruction: sourceWorkflow.instruction,
    recap: sourceWorkflow.recap,
    attachments: args.attachments,
    contentBundle: args.contentBundle,
    ownerUserId: args.userId,
    displayName: sourceWorkflow.displayName,
    description: sourceWorkflow.description,
    createdBy: args.userId,
    updatedBy: args.userId,
    createdAt: args.currentTime,
    updatedAt: args.currentTime,
  };
}

export function workflowCopyAutomationValues(
  args: WorkflowCopyPublicationArgs,
  automation: typeof workflowAutomations.$inferSelect,
) {
  return {
    orgId: args.orgId,
    workflowId: args.targetWorkflowId,
    ownerUserId: args.userId,
    kind: automation.kind,
    eventType: automation.eventType,
    eventConfig: automation.eventConfig,
    scheduleType: automation.scheduleType,
    cronExpression: automation.cronExpression,
    intervalSeconds: automation.intervalSeconds,
    atTime: automation.atTime,
    timezone: automation.timezone,
    enabled: automation.enabled,
    nextRunAt: automation.nextRunAt,
    lastRunAt: null,
    lastRunId: null,
    consecutiveFailures: 0,
    autonomyBudget: args.inheritedAutonomyBudget ?? automation.autonomyBudget,
    createdAt: args.currentTime,
    updatedAt: args.currentTime,
  };
}

export function workflowCopySlugQuery(args: {
  readonly orgId: string;
  readonly userId: string;
  readonly name: string;
}) {
  return new QueryBuilder()
    .select({ id: workflows.id })
    .from(workflows)
    .where(
      and(
        eq(workflows.orgId, args.orgId),
        eq(workflows.ownerUserId, args.userId),
        eq(workflows.name, args.name),
        eq(workflows.visibility, "private"),
        isNull(workflows.officialDefinitionName),
      ),
    )
    .limit(1)
    .as("copy_slug");
}
export function copySlugConflict(name: string) {
  return `You already have a private workflow named "/${name}". Rename the existing workflow or choose a different name.`;
}
export function workflowCopyThreadPlan(
  args: WorkflowCopyPublicationArgs,
  preparation: WorkflowThreadPreparation,
) {
  const pin = preparation.initialModel;
  return prepareChatThreadInsert({
    orgId: args.orgId,
    userId: args.userId,
    title: preparation.title,
    modelSettings: preparation.modelSettings,
    selectedModel: pin.selectedModel,
    codexServiceTier: pin.serviceTier === "priority" ? "fast" : null,
    lastMessageAt: args.currentTime,
    createdAt: args.currentTime,
    updatedAt: args.currentTime,
  });
}
export function workflowCopyThreadBindingValues(
  args: WorkflowCopyPublicationArgs,
) {
  return {
    orgId: args.orgId,
    userId: args.userId,
    workflowId: args.targetWorkflowId,
    createdAt: args.currentTime,
    updatedAt: args.currentTime,
  };
}
export function copyAutomationPlan(
  args: WorkflowCopyPublicationArgs,
  automation: typeof workflowAutomations.$inferSelect,
) {
  const webhook =
    automation.kind === "event" && automation.eventType === "webhook-received"
      ? args.preparedWebhooks.get(automation.id)
      : null;
  if (webhook === undefined) {
    throw new Error("Missing prepared webhook credentials");
  }
  return {
    values: workflowCopyAutomationValues(args, automation),
    webhook: webhook
      ? { ...webhook, createdAt: args.currentTime, updatedAt: args.currentTime }
      : null,
  };
}
/** One statement captures each provider's owner-wide selected accounts. */
export function copyAccountReadPlan(
  args: WorkflowCopyPublicationArgs,
  slug: Exclude<WorkflowAutomationAccountConnectorSlug, "google-forms">,
) {
  const defaults = alias(connectors, "copy_default_account");
  const selectedId = sql`CASE WHEN ${chatThreadConnectorSelections.connectorSlug} IS NOT NULL
    THEN ${chatThreadConnectorSelections.connectorId} ELSE ${defaults.id} END`;
  const source = new QueryBuilder()
    .select({
      ...configuredProjectionColumns(),
      observedXmin: sql`${workflowAutomations}.xmin::text`
        .mapWith(pgTextDecoder)
        .as("observed_xmin"),
      connectorId: selectedId
        .mapWith(nullableDriverValueDecoder(connectors.id))
        .as("connectorId"),
    })
    .from(workflowAutomations)
    .leftJoin(
      workflowUserAutomationThreads,
      and(
        eq(workflowUserAutomationThreads.orgId, workflowAutomations.orgId),
        eq(
          workflowUserAutomationThreads.userId,
          workflowAutomations.ownerUserId,
        ),
        eq(
          workflowUserAutomationThreads.workflowId,
          workflowAutomations.workflowId,
        ),
      ),
    )
    .leftJoin(
      chatThreadConnectorSelections,
      and(
        eq(
          chatThreadConnectorSelections.chatThreadId,
          workflowUserAutomationThreads.chatThreadId,
        ),
        eq(chatThreadConnectorSelections.connectorSlug, slug),
      ),
    )
    .leftJoin(
      defaults,
      and(
        eq(defaults.orgId, args.orgId),
        eq(defaults.userId, args.userId),
        eq(defaults.connectorSlug, slug),
        eq(defaults.isDefault, true),
      ),
    )
    .where(ownerProjectionCondition(args, slug))
    .as("projection_selection");
  return {
    source,
    columns: {
      connectorId: source.connectorId,
      observedXmin: source.observedXmin,
      automation: {
        id: source.id,
        workflowId: source.workflowId,
        eventType: source.eventType,
        eventConfig: source.eventConfig,
        eventConnectorId: source.eventConnectorId,
      },
    },
  };
}
