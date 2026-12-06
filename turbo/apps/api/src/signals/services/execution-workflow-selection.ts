import {
  CANONICAL_ANTIGRAVITY_MEMORY_MOUNT_PATH,
  CANONICAL_CLAUDE_MEMORY_MOUNT_PATH,
  CANONICAL_CODEX_MEMORY_MOUNT_PATH,
  CANONICAL_PI_MEMORY_MOUNT_PATH,
} from "@okouai/api-contracts/contracts/runners";
import {
  contentBundleSchema,
  type ContentBundle,
} from "@okouai/api-contracts/contracts/content-bundle";
import type { StoredTemplateGuidanceBundle } from "@okouai/api-contracts/contracts/template-guidance-bundle";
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
  readonly seedSkillBundles: readonly NamedSkillBundle[];
  readonly templateGuidanceBundles: readonly StoredTemplateGuidanceBundle[];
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

// Transitional API-side memory mountPath persisted on agent_runs.storage_mounts
// until #54573 retires API-side mountPath persistence after the completion reader
// rolls out. Runner owns actual guest mount placement.
const frameworkMemoryMountPaths = {
  "claude-code": CANONICAL_CLAUDE_MEMORY_MOUNT_PATH,
  codex: CANONICAL_CODEX_MEMORY_MOUNT_PATH,
  pi: CANONICAL_PI_MEMORY_MOUNT_PATH,
  antigravity: CANONICAL_ANTIGRAVITY_MEMORY_MOUNT_PATH,
} as const;

export function prepareRunPackageMounts(args: {
  readonly framework: keyof typeof frameworkMemoryMountPaths;
  readonly sources: {
    readonly customConnectorSkills: readonly NamedSkillBundle[];
    readonly systemSkills: readonly NamedSkillBundle[];
    readonly builtinConnectorSkills: readonly NamedSkillBundle[];
    readonly templateGuidanceBundles: ExecutionPackageMounts["templateGuidanceBundles"];
  };
}) {
  const memoryMountPath = frameworkMemoryMountPaths[args.framework];
  const { sources } = args;
  const seedSkills = new Map<string, NamedSkillBundle>();
  // Built-in connector Skills win over system Skills, then custom connector
  // Skills. Reinsert a winner to keep its position in the source order.
  for (const group of [
    sources.customConnectorSkills,
    sources.systemSkills,
    sources.builtinConnectorSkills,
  ]) {
    for (const bundle of group) {
      seedSkills.delete(bundle.name);
      seedSkills.set(bundle.name, bundle);
    }
  }
  return {
    memoryMountPath,
    mounts: {
      seedSkillBundles: [...seedSkills.values()],
      templateGuidanceBundles: sources.templateGuidanceBundles,
    } satisfies ExecutionPackageMounts,
  };
}
