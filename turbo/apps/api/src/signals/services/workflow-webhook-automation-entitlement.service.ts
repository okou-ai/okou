import { workflowWebhookAutomations } from "@okouai/db/schema/workflow";
import { workflowAutomations } from "@okouai/db/runtime/workflow-automation";
import { command } from "ccstate";
import { and, eq, inArray } from "drizzle-orm";
import { nowDate } from "../../lib/time";
import { writeDb$ } from "../external/db";
import { loadOrgPlanCapabilities$ } from "./org-plan-entitlement-read.service";

export const disableIneligibleWorkflowWebhookAutomationsForOrg$ = command(
  async (
    { set },
    args: { readonly orgId: string },
    signal: AbortSignal,
  ): Promise<void> => {
    // Keep complete entitlement validation ahead of the original Abort checkpoint.
    const capabilities = await set(loadOrgPlanCapabilities$, args.orgId);
    signal.throwIfAborted();
    if (capabilities?.workflowWebhookAutomationAllowed === true) {
      return;
    }

    const db = set(writeDb$);
    const webhookAutomationIds = db
      .select({ automationId: workflowWebhookAutomations.automationId })
      .from(workflowWebhookAutomations);
    const currentTime = nowDate();
    const disabled = db.$with("disabled_workflow_webhooks").as(
      db
        .update(workflowAutomations)
        .set({ enabled: false, updatedAt: currentTime })
        .where(
          and(
            eq(workflowAutomations.orgId, args.orgId),
            eq(workflowAutomations.enabled, true),
            inArray(workflowAutomations.id, webhookAutomationIds),
          ),
        )
        .returning({ id: workflowAutomations.id }),
    );
    await db
      .with(disabled)
      .update(workflowWebhookAutomations)
      .set({ disabledReason: "paid_plan_required", updatedAt: currentTime })
      .where(
        inArray(
          workflowWebhookAutomations.automationId,
          db.select({ id: disabled.id }).from(disabled),
        ),
      );
    // Cancellation propagates after the coherent pair has committed.
    signal.throwIfAborted();
  },
);
