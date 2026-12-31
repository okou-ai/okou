import { userTemplates } from "@okouai/db/schema/user-template";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import type { AgentRunContextSignals } from "./agent-run-context.signals";
import { computed, type Computed } from "ccstate";
import { and, inArray, sql } from "drizzle-orm";
import {
  type LiveGenerationTemplate,
  resolveGenerationTemplatesGuidance,
  usesManagedImageInstructions,
} from "../../lib/generation-template-prompt";
import { db$ } from "../external/db";
import { visibleUserTemplatesWhere } from "./user-template-data.service";
import { projectUserMessage } from "./chat-user-message.service";
import type { PickedThreadInputEvent } from "./thread-run-prompt/types";

// Custom selections carry only an ID. Check visible manifests in one batch
// only when an explicit presentation has not already supplied the guidance.
export function customPresentationFilter(
  templates: readonly LiveGenerationTemplate[],
  auth: { readonly orgId: string; readonly userId: string },
) {
  const ids: string[] = [];
  for (const template of templates) {
    if (template.type === "presentation") {
      return undefined;
    }
    if (template.type === "custom") {
      ids.push(template.selection.userTemplateId);
    }
  }
  if (ids.length === 0) {
    return undefined;
  }
  return and(
    visibleUserTemplatesWhere(auth),
    inArray(userTemplates.id, ids),
    sql`${userTemplates.manifest}->>'kind' = 'presentation'`,
  );
}

export function createRunTemplates(
  auth: { readonly orgId: string; readonly userId: string },
  event$: Computed<Promise<PickedThreadInputEvent | null>>,
  disabledPaidTools$: Computed<Promise<readonly string[]>>,
  featureSwitches$: AgentRunContextSignals["featureSwitches$"],
) {
  return computed(async (get) => {
    const event = await get(event$);
    if (event && !event.userMessage) {
      throw new Error("Queued input event is missing userMessage");
    }
    const templates = event?.userMessage
      ? projectUserMessage(event.userMessage).templates
      : [];
    const includeManagedImageInstructions =
      usesManagedImageInstructions(templates) &&
      !(await get(disabledPaidTools$)).includes("image-generation");
    const filter = customPresentationFilter(templates, auth);
    const guidance = resolveGenerationTemplatesGuidance(templates, {
      includeManagedImageInstructions,
      hasCustomPresentation:
        filter !== undefined &&
        (await get(db$).$count(userTemplates, filter)) > 0,
      workflowAsSkills: isFeatureEnabled(
        FeatureSwitchKey.WorkflowAsSkills,
        await get(featureSwitches$),
      ),
    });
    if (guidance.status === "invalid") {
      return {
        error: { code: "BAD_REQUEST" as const, message: guidance.message },
      };
    }
    return {
      selections: templates,
      systemPromptVariables: {},
      userPromptVariables: { generationTemplatePrompt: guidance.render() },
    };
  });
}
