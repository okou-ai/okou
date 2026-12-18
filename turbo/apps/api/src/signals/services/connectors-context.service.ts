import { computed, type Computed } from "ccstate";
import type { AuthorizedConnectors } from "./authorized-connectors.service";
import type { NamedSkillBundle, RunPrompt } from "./run-prompt-and-skills";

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
  onDemandConnectorSkills$: Computed<Promise<boolean>>,
) {
  return computed(async (get) => {
    const [connectors, onDemand] = await Promise.all([
      get(authorizedConnectors$),
      get(onDemandConnectorSkills$),
    ]);
    return {
      systemPromptVariables: {
        connectors: connectors.some((connector) => {
          return connector.isMcp;
        })
          ? MCP_INSTRUCTION
          : "",
      },
      userPromptVariables: {},
      ...connectorSkills(onDemand ? [] : connectors),
    } satisfies RunPrompt & ReturnType<typeof connectorSkills>;
  });
}
