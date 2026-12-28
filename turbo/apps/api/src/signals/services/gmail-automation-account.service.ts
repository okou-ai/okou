import { connectors } from "@okouai/db/runtime/connector";
import { command } from "ccstate";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { loadUserFeatureSwitchContext$ } from "./feature-switches.service";
import { gmailLabelAppliedEventConfigSchema } from "@okouai/api-contracts/contracts/workflows";
import { workflowAutomations } from "@okouai/db/runtime/workflow-automation";
import { and, eq, sql } from "drizzle-orm";

import { workflowAutomationConnectorSelectionSql } from "./workflow-automation-account.service";

export const pinGmailAutomations$ = command(
  async (
    { set },
    owner: { readonly orgId: string; readonly userId: string },
    signal?: AbortSignal,
  ) => {
    const features = await set(
      loadUserFeatureSwitchContext$,
      owner.orgId,
      owner.userId,
      signal,
    );
    signal?.throwIfAborted();
    return isFeatureEnabled(FeatureSwitchKey.GoogleOAuthRemediation, features);
  },
);

// Legacy Gmail default-account projections must not move a previously
// confirmed MCP watch, including during a rollout reversal.
export function boundGmailMcpAccountSql() {
  return sql`EXISTS (SELECT 1 FROM ${connectors}
    WHERE ${connectors.id} = ${workflowAutomations.eventConnectorId}
      AND ${connectors.connectorSlug} = 'google-gmail-mcp')`;
}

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
