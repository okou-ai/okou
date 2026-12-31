import {
  apiErrorSchema,
  type ApiErrorResponse,
} from "@okouai/api-contracts/contracts/errors";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { command, computed } from "ccstate";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import type { SignalRouteHandler } from "../route-entry";
import { createUserFeatureSwitchContext } from "../services/feature-switches.service";

const features$ = createUserFeatureSwitchContext(organizationAuthContext$);
export const workflowAsSkills$ = computed(async (get) => {
  return isFeatureEnabled(
    FeatureSwitchKey.WorkflowAsSkills,
    await get(features$),
  );
});

// Restrict changes to Okou-authored messages, never provider errors or
// quoted names. The response code and all structured details stay intact.
const productErrorPrefixes = [
  "Workflow ",
  "A workflow ",
  "A public workflow ",
  "You already have a private workflow ",
  "Only the workflow owner ",
  "Archived workflow ",
  "This archived workflow ",
  "The archived workflow ",
  "Choose and authorize the Gmail mailbox in the workflow ",
  "Unsafe Workflow attachment ",
  "Reserved Workflow attachment ",
  "Invalid Workflow attachment ",
] as const;

function isProductError(body: unknown): body is ApiErrorResponse {
  const parsed = apiErrorSchema.safeParse(body);
  return (
    parsed.success &&
    productErrorPrefixes.some((prefix) => {
      return parsed.data.error.message.startsWith(prefix);
    })
  );
}

function skillErrorMessage(message: string) {
  const terms: Readonly<Record<string, string>> = {
    "Workflow webhook automation": "Webhook automation",
    "Workflow automation": "Automation",
    "workflow automation": "automation",
    "workflow automations": "automations",
    Workflow: "Skill",
    workflows: "skills",
    workflow: "skill",
  };
  return message.replaceAll(
    /"[^"]*"|\b[Ww]orkflow(?: (?:webhook )?automations?|s)?\b/gu,
    (part) => {
      return terms[part] ?? part;
    },
  );
}

interface WorkflowResult {
  readonly status: number;
  readonly body?: unknown;
}

export function workflowRoute(
  handler$: SignalRouteHandler<WorkflowResult | Promise<WorkflowResult>>,
) {
  return authRoute(
    {
      requireOrganization: true,
      missingOrganizationStatus: 401,
      agentAccess: true,
    },
    command(async ({ get, set }, signal: AbortSignal) => {
      const response =
        "write" in handler$ ? await set(handler$, signal) : await get(handler$);
      const { body } = response;
      if (
        response.status < 400 ||
        !isProductError(body) ||
        !(await get(workflowAsSkills$))
      ) {
        return response;
      }
      signal.throwIfAborted();
      const message = skillErrorMessage(body.error.message);
      return {
        ...response,
        body: { ...body, error: { ...body.error, message } },
      };
    }),
  );
}
