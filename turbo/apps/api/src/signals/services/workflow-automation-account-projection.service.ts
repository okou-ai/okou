import type { ConnectorAccountTarget } from "@okouai/api-contracts/contracts/connector-accounts";
import { workflowAutomations } from "@okouai/db/runtime/workflow-automation";
import { and, eq, inArray, not, sql, type SQL } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { notionWorkflowPendingEvents } from "@okouai/db/schema/notion-event";

import { gmailAutomationProjectionConfig } from "./gmail-automation-account.service";
import { notionAutomationProjectionValues } from "./notion-automation-account.service";
import {
  automationAccountEventTypes,
  WORKFLOW_AUTOMATION_ACCOUNT_CONNECTOR_SLUGS,
  type WorkflowAutomationAccountConnectorSlug,
} from "./workflow-automation-account-classification.service";
import { workflowAutomationConnectorSelectionSql } from "./workflow-automation-account.service";

export type ProjectedAutomation =
  | Pick<
      typeof workflowAutomations.$inferSelect,
      "id" | "workflowId" | "eventConnectorId" | "eventType" | "eventConfig"
    >
  | Pick<
      typeof workflowAutomations.$inferSelect,
      "id" | "workflowId" | "eventConnectorId"
    >;

export interface PreparedDefaultAccountProjection {
  readonly id: string;
  readonly connector_id: string | null;
  readonly replace_config: boolean;
  readonly event_config: typeof workflowAutomations.$inferSelect.eventConfig;
}

type ProjectionSlug = Exclude<
  WorkflowAutomationAccountConnectorSlug,
  "google-forms"
>;
interface ProjectionOwner {
  readonly orgId: string;
  readonly userId: string;
}
export function projectionColumns() {
  return {
    id: workflowAutomations.id,
    workflowId: workflowAutomations.workflowId,
    eventConnectorId: workflowAutomations.eventConnectorId,
  };
}
export function configuredProjectionColumns() {
  return {
    ...projectionColumns(),
    eventType: workflowAutomations.eventType,
    eventConfig: workflowAutomations.eventConfig,
  };
}

export function ownerProjectionCondition(
  owner: ProjectionOwner,
  slug: ProjectionSlug,
) {
  return and(
    eq(workflowAutomations.orgId, owner.orgId),
    eq(workflowAutomations.ownerUserId, owner.userId),
    eq(workflowAutomations.kind, "event"),
    inArray(workflowAutomations.eventType, automationAccountEventTypes(slug)),
  );
}
export function ownerProjectionSelection(
  owner: ProjectionOwner,
  connectorSlug: "notion" | "google-meet",
) {
  const selection = workflowAutomationConnectorSelectionSql({
    orgId: owner.orgId,
    userId: owner.userId,
    workflowId: sql`${workflowAutomations.workflowId}`,
    connectorSlug,
  });
  return sql`(${selection})`;
}
export function workflowAutomationOwnerProjectionReadPlan(
  args: ProjectionOwner & { readonly target: ConnectorAccountTarget },
) {
  const { target } = args;
  if (target.kind !== "builtin") {
    return null;
  }
  const connectorSlug = WORKFLOW_AUTOMATION_ACCOUNT_CONNECTOR_SLUGS.find(
    (slug) => {
      return slug === target.connectorSlug;
    },
  );
  if (!connectorSlug || connectorSlug === "google-forms") {
    return null;
  }
  return {
    connectorSlug,
    columns:
      connectorSlug === "gmail" || connectorSlug === "notion"
        ? configuredProjectionColumns()
        : projectionColumns(),
    where: ownerProjectionCondition(args, connectorSlug),
  };
}

/** Pure write descriptors; the publication owner executes every write together. */
export function preparedDefaultAccountProjectionPlan(
  rows: readonly PreparedDefaultAccountProjection[],
  defaultExists: SQL,
) {
  const source = sql`jsonb_to_recordset(${JSON.stringify(rows)}::jsonb)
    AS default_projection_input(id uuid, connector_id uuid, replace_config boolean, event_config jsonb)`;
  const identity = eq(workflowAutomations.id, sql`default_projection_input.id`);
  return {
    configured: {
      from: source,
      values: {
        eventConnectorId: sql`default_projection_input.connector_id`,
        eventConfig: sql`default_projection_input.event_config`,
      },
      where: and(
        identity,
        sql`default_projection_input.replace_config`,
        defaultExists,
      ),
    },
    selected: {
      from: source,
      values: { eventConnectorId: sql`default_projection_input.connector_id` },
      where: and(
        identity,
        not(sql`default_projection_input.replace_config`),
        defaultExists,
      ),
    },
    pendingEvents: inArray(
      notionWorkflowPendingEvents.automationId,
      new QueryBuilder()
        .select({
          id: sql`default_projection_input.id`.mapWith(workflowAutomations.id),
        })
        .from(source),
    ),
  };
}

export function workflowAutomationProjectionValues(
  automation: ProjectedAutomation,
  eventConnectorId: string | null,
  connectorSlug: string,
) {
  if ("eventType" in automation && connectorSlug === "notion") {
    return notionAutomationProjectionValues(automation, eventConnectorId);
  }
  if (automation.eventConnectorId === eventConnectorId) {
    return null;
  }
  if (connectorSlug === "gmail" && "eventType" in automation) {
    const eventConfig = gmailAutomationProjectionConfig(automation);
    return { eventConnectorId, eventConfig };
  }
  return { eventConnectorId };
}
