import { isBuiltInModelProviderType } from "@okouai/api-contracts/contracts/model-provider-types";
import {
  DISABLED_PAID_TOOLS_ENV_VAR,
  ENABLE_FRAMEWORK_IMAGE_GENERATION_ENV_VAR,
  ENABLE_FRAMEWORK_WEB_SEARCH_ENV_VAR,
} from "@okouai/api-contracts/contracts/paid-tools";
import { expandVariables } from "@okouai/core/variable-expander";
import { compactRecord } from "./connector-runtime-preparation.service";
import { emptyEnvironment, type Environment } from "./run-environment";
import type {
  PermissionManifest,
  ResolvedModelProviderEnvironment,
} from "./agent-run-contracts";

/** The selected model provider's placeholders and firewall. */
export function modelProviderEnvironment(
  modelProvider: ResolvedModelProviderEnvironment,
  vars: Record<string, string> | undefined,
  manifest: PermissionManifest | undefined,
): Environment {
  return {
    ...emptyEnvironment(),
    environment: compactRecord(
      expandVariables(modelProvider.environment, {
        vars,
        secrets: manifest?.environmentSecretPlaceholders,
      }).result,
    ),
    firewalls: manifest?.firewalls ?? [],
    networkPolicies: manifest?.networkPolicies ?? {},
    environmentSecretPlaceholders: manifest?.environmentSecretPlaceholders,
    billableFirewalls: manifest?.billableFirewalls ?? [],
    // A connector must never claim a model firewall alias.
    reservedSecretAliases: Object.keys(
      manifest?.environmentSecretPlaceholders ?? {},
    ),
  };
}

export function paidToolPlatformEnvironment(args: {
  readonly disabledTools: readonly string[];
  readonly framework: string;
  readonly modelProviderType: string;
  readonly piExecution: boolean;
}): Record<string, string> {
  const { disabledTools, framework, modelProviderType, piExecution } = args;
  const allowFrameworkTools =
    !piExecution && !isBuiltInModelProviderType(modelProviderType);
  return {
    [DISABLED_PAID_TOOLS_ENV_VAR]: JSON.stringify(disabledTools),
    ...(allowFrameworkTools &&
    disabledTools.includes("web-search") &&
    (framework === "claude-code" ||
      framework === "codex" ||
      framework === "antigravity" ||
      framework === "grok")
      ? { [ENABLE_FRAMEWORK_WEB_SEARCH_ENV_VAR]: "true" }
      : {}),
    ...(allowFrameworkTools &&
    disabledTools.includes("image-generation") &&
    (framework === "codex" ||
      framework === "antigravity" ||
      framework === "grok")
      ? { [ENABLE_FRAMEWORK_IMAGE_GENERATION_ENV_VAR]: "true" }
      : {}),
  };
}
