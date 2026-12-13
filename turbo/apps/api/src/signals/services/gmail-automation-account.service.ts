import { gmailLabelAppliedEventConfigSchema } from "@okouai/api-contracts/contracts/workflows";
import { workflowAutomations } from "@okouai/db/runtime/workflow-automation";
import { and, eq, sql } from "drizzle-orm";

import { command } from "ccstate";
import {
  readWorkflowAutomationConnectorAccount$,
  workflowAutomationConnectorSelectionSql,
} from "./workflow-automation-account.service";

export function gmailAutomationResolvedLabelInvalidationWrite(
  connectorId: string,
) {
  return {
    table: workflowAutomations,
    values: {
      eventConfig: sql`${workflowAutomations.eventConfig} - 'resolvedLabelId'`,
    },
    where: and(
      eq(workflowAutomations.eventConnectorId, connectorId),
      eq(workflowAutomations.eventType, "gmail-label-applied"),
    ),
  };
}

export function gmailLabelWithoutResolution(
  config: ReturnType<typeof gmailLabelAppliedEventConfigSchema.parse>,
) {
  return {
    provider: config.provider,
    event: config.event,
    labelName: config.labelName,
  };
}

export function gmailAutomationProjectionConfig(
  automation: Pick<
    typeof workflowAutomations.$inferSelect,
    "eventType" | "eventConfig"
  >,
) {
  return automation.eventType === "gmail-label-applied"
    ? gmailLabelWithoutResolution(
        gmailLabelAppliedEventConfigSchema.parse(automation.eventConfig),
      )
    : automation.eventConfig;
}

export const readGmailAutomationConnectorId$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly workflowId: string;
    },
    signal: AbortSignal,
  ): Promise<string | null> => {
    return await set(
      readWorkflowAutomationConnectorAccount$,
      { ...args, connectorSlug: "gmail" },
      signal,
    );
  },
);

/** SQL only; the caller executes this with its own local write. */
export function gmailSelectedAccountCondition(args: {
  readonly orgId: string;
  readonly userId: string;
  readonly workflowId: string;
  readonly connectorId: string;
}) {
  return sql`${args.connectorId}::uuid = (
    ${workflowAutomationConnectorSelectionSql({ ...args, workflowId: sql`${args.workflowId}`, connectorSlug: "gmail" })}
  )`;
}
