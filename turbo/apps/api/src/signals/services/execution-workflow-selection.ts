import {
  contentBundleSchema,
  type ContentBundle,
} from "@okouai/api-contracts/contracts/content-bundle";
import { logger } from "../../lib/log";
import type {
  ExecutionPackageScope,
  ExecutionPackageSources,
} from "./execution-package-sources";
import type { NamedSkillBundle } from "./run-prompt-and-skills";
import type { ThreadAutomationTarget } from "./thread-automation-context.service";

const log = logger("api:execution-workflows");

export interface CapturedExecutionPackages {
  readonly workflows: readonly NamedSkillBundle[];
  readonly instructionsBundle: ContentBundle;
}

export interface ExecutionPackageMounts {
  readonly connectorSkillBundles: readonly NamedSkillBundle[];
}

export function resolveOrdinaryAutomationWorkflowName(
  target: Pick<ThreadAutomationTarget, "automation" | "workflow">,
  scope: ExecutionPackageScope,
  sources: ExecutionPackageSources,
): string | null {
  const { automation, workflow } = target;
  if (
    automation.orgId !== scope.orgId ||
    automation.ownerUserId !== scope.userId ||
    workflow.orgId !== scope.orgId ||
    workflow.officialDefinitionName !== null
  ) {
    return null;
  }
  const selected = sources.workflows.find(({ id }) => {
    return id === workflow.id;
  });
  return selected?.name ?? null;
}

/** Choose and decode the packages for the Run from its first source observation. */
export function selectExecutionPackages(
  sources: ExecutionPackageSources | null,
  ordinaryAutomation: Pick<
    ThreadAutomationTarget,
    "ordinaryWorkflowName"
  > | null,
): CapturedExecutionPackages | { readonly error: string } {
  if (!sources) {
    return { error: "Run package source authorization is unavailable" };
  }
  const requiredWorkflow = ordinaryAutomation?.ordinaryWorkflowName;
  const instructionsBundle = contentBundleSchema.safeParse(
    sources.memberInstructions,
  );
  if (!instructionsBundle.success) {
    return { error: "Run Instructions package is unavailable" };
  }
  const selectedWorkflows: CapturedExecutionPackages["workflows"][number][] =
    [];
  for (const workflow of sources.workflows) {
    const contentBundle = contentBundleSchema.safeParse(workflow.contentBundle);
    if (!contentBundle.success) {
      log.warn("Workflow Skill bundle is unavailable", {
        workflowId: workflow.id,
      });
      continue;
    }
    selectedWorkflows.push({
      name: workflow.name,
      contentBundle: contentBundle.data,
    });
  }
  if (
    ordinaryAutomation &&
    !selectedWorkflows.some(({ name }) => {
      return name === requiredWorkflow;
    })
  ) {
    return { error: "The Automation's Workflow package is unavailable" };
  }
  return {
    instructionsBundle: instructionsBundle.data,
    workflows: selectedWorkflows,
  };
}

export function prepareRunPackageMounts(sources: {
  readonly customConnectorSkills: readonly NamedSkillBundle[];
  readonly builtinConnectorSkills: readonly NamedSkillBundle[];
}): ExecutionPackageMounts {
  const connectorSkills = new Map<string, NamedSkillBundle>();
  // Built-in connectors win over custom connectors. Reinsert the winner
  // to keep its position in the source order.
  for (const group of [
    sources.customConnectorSkills,
    sources.builtinConnectorSkills,
  ]) {
    for (const bundle of group) {
      connectorSkills.delete(bundle.name);
      connectorSkills.set(bundle.name, bundle);
    }
  }
  return {
    connectorSkillBundles: [...connectorSkills.values()],
  };
}
