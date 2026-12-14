import {
  notionChildPageCreatedEventConfigSchema,
  notionDatabaseItemCreatedEventConfigSchema,
  notionPageContentUpdatedEventConfigSchema,
} from "@okouai/api-contracts/contracts/workflows";
import { notionWorkflowPendingEvents } from "@okouai/db/schema/notion-event";
import type { WorkflowAutomationEventConfig } from "@okouai/db/schema/workflow";
import { workflowAutomations } from "@okouai/db/runtime/workflow-automation";
import { and, eq, inArray } from "drizzle-orm";

import { nowDate } from "../../lib/time";

export const NOTION_ACCOUNT_CHANGED_SKIP_REASON =
  "Notion account selection changed before the event was processed";
const NOTION_ACCOUNT_RECONNECTED_SKIP_REASON =
  "Notion account identity changed before the event was processed";
export function parsedNotionConfig(
  eventType: string | null,
  eventConfig: unknown,
) {
  switch (eventType) {
    case "notion-child-page-created": {
      return notionChildPageCreatedEventConfigSchema.safeParse(eventConfig)
        .data;
    }
    case "notion-database-item-created": {
      return notionDatabaseItemCreatedEventConfigSchema.safeParse(eventConfig)
        .data;
    }
    case "notion-page-content-updated": {
      return notionPageContentUpdatedEventConfigSchema.safeParse(eventConfig)
        .data;
    }
    default: {
      return undefined;
    }
  }
}
export function notionConfigWithConnectorId(
  eventType: string | null,
  eventConfig: unknown,
  connectorId: string,
): WorkflowAutomationEventConfig | null {
  const config = parsedNotionConfig(eventType, eventConfig);
  return config ? { ...config, connectorId } : null;
}
export function notionConfigConnectorId(
  eventType: string | null,
  eventConfig: unknown,
) {
  return parsedNotionConfig(eventType, eventConfig)?.connectorId ?? null;
}

export function notionPendingEventsSkipWrite(
  condition: ReturnType<typeof eq>,
  reason: string,
) {
  const currentTime = nowDate();
  return {
    table: notionWorkflowPendingEvents,
    values: {
      status: "skipped" as const,
      skipReason: reason,
      processedAt: currentTime,
      updatedAt: currentTime,
    },
    where: and(
      condition,
      inArray(notionWorkflowPendingEvents.status, ["pending", "running"]),
    ),
  };
}

export function notionPendingEventsReconnectScope(connectorId: string) {
  return {
    condition: eq(notionWorkflowPendingEvents.connectorId, connectorId),
    reason: NOTION_ACCOUNT_RECONNECTED_SKIP_REASON,
  };
}

export function notionAutomationProjectionValues(
  automation: Pick<
    typeof workflowAutomations.$inferSelect,
    "eventType" | "eventConfig" | "eventConnectorId"
  >,
  eventConnectorId: string | null,
) {
  const config =
    eventConnectorId === null
      ? undefined
      : parsedNotionConfig(automation.eventType, automation.eventConfig);
  if (
    automation.eventConnectorId === eventConnectorId &&
    (eventConnectorId === null || config?.connectorId === eventConnectorId)
  ) {
    return null;
  }
  const eventConfig =
    eventConnectorId === null
      ? automation.eventConfig
      : config
        ? { ...config, connectorId: eventConnectorId }
        : null;
  return { eventConnectorId, ...(eventConfig === null ? {} : { eventConfig }) };
}
