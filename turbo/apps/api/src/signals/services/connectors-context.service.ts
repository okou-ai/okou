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

export function createConnectorsContext(
  authorizedConnectors$: Computed<Promise<AuthorizedConnectors>>,
) {
  return computed(async (get) => {
    const connectors = await get(authorizedConnectors$);
    return {
      systemPromptVariables: {
        connectors: connectors.some((connector) => {
          return connector.isMcp;
        })
          ? "# MCP Connectors\nDiscover current availability with `okou mcp list --json`. Read `okou mcp --help` before choosing tools. Authorization alone does not establish connectivity."
          : "",
      },
      userPromptVariables: {},
      ...connectorSkills(connectors),
    } satisfies RunPrompt & ReturnType<typeof connectorSkills>;
  });
}
