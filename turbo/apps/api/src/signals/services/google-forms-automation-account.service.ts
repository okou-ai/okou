import { googleFormsAutomationCursors } from "@okouai/db/schema/google-forms-event";
import { workflowUserAutomationThreads } from "@okouai/db/schema/workflow";
import { workflowAutomations } from "@okouai/db/runtime/workflow-automation";
import { connectors } from "@okouai/db/runtime/connector";
import { chatThreadConnectorSelections } from "@okouai/db/schema/chat-thread-connector-selection";
import { sql, type SQL } from "drizzle-orm";
import { workflowAutomationConnectorSelectionSql } from "./workflow-automation-account.service";

/**
 * Publish the selected business source and discard an incompatible cursor.
 * No row locks: the desired account is read from the statement snapshot and
 * the conditional UPDATE computes the new config from the current target row,
 * so a concurrent config edit is preserved and a concurrent reprojection
 * leaves nothing to change.
 */
export function googleFormsAccountProjectionStatement(args: {
  readonly orgId: string;
  readonly userId: string;
}) {
  return sql`
    WITH changed AS (${googleFormsAccountProjectionUpdate(args)})
    DELETE FROM ${googleFormsAutomationCursors}
    WHERE ${googleFormsAutomationCursors.automationId} IN (SELECT id FROM changed)
  `;
}

/** A default-changing statement supplies its returned account, not the old snapshot. */
export function googleFormsAccountProjectionUpdate(args: {
  readonly orgId: string;
  readonly userId: string;
  readonly defaultConnectorId?: SQL;
  /** The proposed default is already visible in the statement's connector snapshot. */
  readonly nextDefault?: SQL;
  readonly publicationCondition?: SQL;
}) {
  const defaultConnectorId =
    args.nextDefault ?? args.defaultConnectorId ?? sql`${connectors.id}`;
  const snapshotConnectorId = sql`CASE WHEN ${chatThreadConnectorSelections.connectorSlug} IS NOT NULL
    THEN ${chatThreadConnectorSelections.connectorId}
    ELSE ${defaultConnectorId} END`;
  const reconcile =
    args.nextDefault === undefined &&
    args.defaultConnectorId === undefined &&
    args.publicationCondition === undefined;
  const selection = sql`(${workflowAutomationConnectorSelectionSql({ ...args, workflowId: sql`${workflowAutomations.workflowId}`, connectorSlug: "google-forms" })})`;
  const selectedConnectorId =
    reconcile || args.nextDefault !== undefined
      ? selection
      : snapshotConnectorId;
  const publicationCondition =
    args.publicationCondition === undefined
      ? sql.empty()
      : sql`AND ${args.publicationCondition}`;
  return sql`
      UPDATE ${workflowAutomations}
      SET event_connector_id = desired.connector_id,
        event_config = CASE WHEN desired.connector_id IS NOT NULL
          AND ${workflowAutomations.eventConfig} ->> 'connectorId' IS DISTINCT FROM desired.connector_id::text
          THEN jsonb_set(${workflowAutomations.eventConfig}, '{connectorId}', to_jsonb(desired.connector_id::text))
          ELSE ${workflowAutomations.eventConfig} END
      FROM (
      SELECT ${workflowAutomations.id} AS id,
        ${selectedConnectorId} AS connector_id
      FROM ${workflowAutomations}
      LEFT JOIN ${workflowUserAutomationThreads}
        ON ${workflowUserAutomationThreads.orgId} = ${workflowAutomations.orgId}
        AND ${workflowUserAutomationThreads.userId} = ${workflowAutomations.ownerUserId}
        AND ${workflowUserAutomationThreads.workflowId} = ${workflowAutomations.workflowId}
      LEFT JOIN ${chatThreadConnectorSelections}
        ON ${chatThreadConnectorSelections.chatThreadId} = ${workflowUserAutomationThreads.chatThreadId}
        AND ${chatThreadConnectorSelections.connectorSlug} = 'google-forms'
      LEFT JOIN ${connectors}
        ON ${connectors.orgId} = ${args.orgId}
        AND ${connectors.userId} = ${args.userId}
        AND ${connectors.connectorSlug} = 'google-forms'
        AND ${connectors.isDefault}
      WHERE ${workflowAutomations.orgId} = ${args.orgId}
        AND ${workflowAutomations.ownerUserId} = ${args.userId}
        AND ${workflowAutomations.kind} = 'event'
        AND ${workflowAutomations.eventType} = 'google-forms-response-submitted'
      ) AS desired
      WHERE ${workflowAutomations.id} = desired.id
        ${publicationCondition}
        AND ${workflowAutomations.kind} = 'event'
        AND ${workflowAutomations.eventType} = 'google-forms-response-submitted'
        AND (${workflowAutomations.eventConnectorId} IS DISTINCT FROM desired.connector_id
          OR (desired.connector_id IS NOT NULL
            AND ${workflowAutomations.eventConfig} ->> 'connectorId' IS DISTINCT FROM desired.connector_id::text))
      RETURNING ${workflowAutomations.id}
  `;
}
