import type { UserMessageDocument } from "@okouai/api-contracts/contracts/chat-threads";
import {
  isFeatureEnabled,
  type FeatureSwitchContext,
} from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { isUserPresentationTemplateId } from "@okouai/core/presentation-template-selection";
import { findWorkflowTemplateItem } from "@okouai/core/workflow-template-items";
import { command } from "ccstate";
import { v5 as uuidv5 } from "uuid";

import type { ApiContinuation } from "../../lib/api-continuation";
import { env } from "../../lib/env";
import {
  resolveGenerationTemplatesGuidance,
  type LiveGenerationTemplate,
} from "../../lib/generation-template-prompt";
import { logger } from "../../lib/log";
import { nowDate } from "../../lib/time";
import { requestIO } from "../context/request-io";
import {
  safeSync,
  settleIncludingAbort,
  startUntrackedBestEffortCleanup,
} from "../utils";
import { projectUserMessage } from "./chat-user-message.service";
import { loadUserFeatureSwitchContext$ } from "./feature-switches.service";

const L = logger("template-usage");

type TemplateUsage = {
  readonly userId: string;
  readonly orgId: string;
  readonly threadId: string;
  readonly runId: string;
  readonly sourceEventId: string;
  readonly templates: readonly LiveGenerationTemplate[];
} & (
  | {
      readonly dispatchPath: "queued-claim";
      readonly defer: boolean;
      readonly featureSwitchContext: FeatureSwitchContext;
    }
  | { readonly dispatchPath: "active-input" }
);

// The steer acknowledgement arrives in a separate request from prompt rendering.
// Match its all-or-nothing validation without rendering the templates again.
export function steeredTemplates(message: UserMessageDocument) {
  if (
    !message.parts.some((part) => {
      return part.type === "template" || part.type === "feedback";
    })
  ) {
    return [];
  }
  const result = safeSync(() => {
    const { templates } = projectUserMessage(message);
    return resolveGenerationTemplatesGuidance(templates).status === "resolved"
      ? templates
      : [];
  });
  // The input is already committed. Analytics must not fail its acknowledgement.
  return "ok" in result ? result.ok : [];
}

function builtin(id: string) {
  return {
    template_source: "builtin",
    template_id: id,
    template_slug: id.slice(id.indexOf(":") + 1),
  };
}

// Never send private row IDs, titles, preview URLs or the raw selection.
const IMPORTED_TEMPLATE = Object.freeze({
  template_source: "user-imported",
  template_id: "user-template",
  template_slug: "user-template",
});

function templateProperties(template: LiveGenerationTemplate) {
  switch (template.type) {
    case "custom": {
      return IMPORTED_TEMPLATE;
    }
    case "presentation": {
      const { templateId, colorSystemId, outputFormat } = template.selection;
      return isUserPresentationTemplateId(templateId)
        ? IMPORTED_TEMPLATE
        : {
            ...builtin(templateId),
            color_system_id: colorSystemId,
            output_format: outputFormat,
          };
    }
    case "document": {
      return builtin(template.selection.documentTemplateId);
    }
    case "website": {
      return builtin(template.selection.websiteTemplateId);
    }
    case "illustration": {
      return builtin(template.selection.illustrationStyleId);
    }
    case "workflow": {
      const id = template.selection.workflowTemplateId;
      return {
        ...builtin(id),
        workflow_category: findWorkflowTemplateItem(id)?.category,
      };
    }
  }
}

/** One batch per committed input. Repeated selections have distinct positions. */
export const captureTemplateUsage$ = command(
  async ({ set }, input: TemplateUsage, signal: AbortSignal): Promise<void> => {
    const key = env("POSTHOG_KEY");
    if (env("ENV") !== "production" || !key) {
      return;
    }
    const features =
      input.dispatchPath === "queued-claim"
        ? input.featureSwitchContext
        : await set(
            loadUserFeatureSwitchContext$,
            input.orgId,
            input.userId,
            signal,
          );
    signal.throwIfAborted();
    if (!isFeatureEnabled(FeatureSwitchKey.TemplateUsage, features)) {
      return;
    }
    const usage = {
      kind: "template-usage" as const,
      userId: input.userId,
      orgId: input.orgId,
      chatThreadId: input.threadId,
      runId: input.runId,
      sourceEventId: input.sourceEventId,
      timestamp: nowDate().toISOString(),
      templates: input.templates.map((template) => {
        return {
          template_category: template.type,
          ...templateProperties(template),
        };
      }),
    };
    if (
      input.dispatchPath === "queued-claim" &&
      input.defer &&
      requestIO().wake
    ) {
      requestIO().enqueue(usage);
      return;
    }
    await set(publishTemplateUsage$, usage, input.dispatchPath, signal);
  },
);

export const publishTemplateUsage$ = command(
  async (
    _,
    input: Extract<ApiContinuation, { kind: "template-usage" }>,
    dispatchPath: TemplateUsage["dispatchPath"],
    signal: AbortSignal,
  ): Promise<void> => {
    const key = env("POSTHOG_KEY");
    if (env("ENV") !== "production" || !key) {
      return;
    }
    const result = await settleIncludingAbort(() => {
      const batch = input.templates.map((template, index) => {
        return {
          event: "template_used",
          uuid: uuidv5(
            `template-used:v2:${input.sourceEventId}:${index}`,
            uuidv5.URL,
          ),
          distinct_id: input.userId,
          timestamp: input.timestamp,
          properties: {
            source: "api",
            org_id: input.orgId,
            thread_id: input.chatThreadId,
            run_id: input.runId,
            source_event_id: input.sourceEventId,
            dispatch_path: dispatchPath,
            template_role: index === 0 ? "primary" : "inline",
            template_index: index,
            template_count: input.templates.length,
            ...template,
            $geoip_disable: true,
          },
        };
      });
      return fetch(new URL("/batch/", env("POSTHOG_HOST")), {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ api_key: key, batch }),
        signal: AbortSignal.any([signal, AbortSignal.timeout(5000)]),
      });
    });
    signal.throwIfAborted();
    if (result.ok && result.value.body) {
      startUntrackedBestEffortCleanup(result.value.body.cancel());
    }
    if (!result.ok || !result.value.ok) {
      L.warn("PostHog template capture failed", {
        runId: input.runId,
        ...(result.ok ? { status: result.value.status } : {}),
      });
    }
  },
);
