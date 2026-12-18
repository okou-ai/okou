import {
  isFeatureEnabled,
  type FeatureSwitchContext,
} from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  connectorRuntimeTargetKey,
  type ConnectorRuntimeTarget,
} from "@okouai/api-contracts/contracts/runners";
import { env, optionalEnv } from "../../lib/env";
import { computed, type Computed } from "ccstate";
import type { AuthorizedConnectors } from "./authorized-connectors.service";
import type { NamedSkillBundle, RunPrompt } from "./run-prompt-and-skills";

export function onDemandConnectorSkills(
  context: FeatureSwitchContext,
): boolean {
  // Production promotes the API before the Runner that carries the new CLI.
  return (
    isFeatureEnabled(FeatureSwitchKey.OnDemandConnectorSkills, context) &&
    (env("ENV") !== "production" ||
      optionalEnv("RUNNER_CONNECTOR_SKILL_PULL_READY") === "true")
  );
}

export function connectorSkillSnapshot(
  connectors: AuthorizedConnectors | undefined,
  targets: readonly ConnectorRuntimeTarget[],
) {
  if (!connectors) {
    return {};
  }
  const admitted = new Set(targets.map(connectorRuntimeTargetKey));
  const connectorSkills = connectors.flatMap((connector) => {
    if (
      !connector.skill ||
      !admitted.has(connectorRuntimeTargetKey(connector))
    ) {
      return [];
    }
    return [
      {
        slug: connector.connectorSlug,
        ...(connector.kind === "custom"
          ? { customConnectorId: connector.customConnectorId }
          : {}),
        bundle: connector.skill.contentBundle,
      },
    ];
  });
  return { connectorSkills };
}

function connectorSkills(connectors: AuthorizedConnectors) {
  const customConnectorSkills: NamedSkillBundle[] = [];
  const builtinConnectorSkills: NamedSkillBundle[] = [];
  for (const connector of connectors) {
    if (connector.skill === null) {
      continue;
    }
    const bundle = {
      contentBundle: connector.skill.contentBundle,
      name: connector.skill.skillName,
    };
    if (connector.kind === "custom") {
      customConnectorSkills.push(bundle);
    } else {
      builtinConnectorSkills.push(bundle);
    }
  }
  return { customConnectorSkills, builtinConnectorSkills };
}

export const MCP_INSTRUCTION =
  "# MCP Connectors\nokou mcp --help and okou mcp list --json. Verify connectivity.";

export function createConnectorsContext(
  authorizedConnectors$: Computed<Promise<AuthorizedConnectors>>,
  featureSwitches$: Computed<Promise<FeatureSwitchContext>>,
) {
  return computed(async (get) => {
    const [connectors, features] = await Promise.all([
      get(authorizedConnectors$),
      get(featureSwitches$),
    ]);
    const deferred = onDemandConnectorSkills(features);
    return {
      systemPromptVariables: {
        connectors: connectors.some((connector) => {
          return connector.isMcp;
        })
          ? MCP_INSTRUCTION
          : "",
      },
      userPromptVariables: {},
      ...connectorSkills(deferred ? [] : connectors),
      deferredConnectors: deferred ? connectors : undefined,
    } satisfies RunPrompt &
      ReturnType<typeof connectorSkills> & {
        deferredConnectors: AuthorizedConnectors | undefined;
      };
  });
}
