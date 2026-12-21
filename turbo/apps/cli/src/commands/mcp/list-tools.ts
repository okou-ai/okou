import chalk from "chalk";
import type { McpConnector } from "@okouai/api-contracts/contracts/mcp-connectors";
import {
  toolNameSchema,
  productAllowsTool,
} from "@okouai/connectors/connector-catalog/artifacts/tool-policy";
import { createMcpDeadline, listMcpTools } from "./client";
import { DEFAULT_TIMEOUT_SECONDS } from "./input";

export function printCleanupWarning(cleanupWarning: boolean): void {
  if (cleanupWarning) {
    console.error(
      chalk.yellow("Warning: MCP session cleanup did not complete"),
    );
  }
}

export async function listConnectorTools(routes: readonly McpConnector[]) {
  const tools = [];
  for (const route of routes) {
    const { deadline, signal } = createMcpDeadline(DEFAULT_TIMEOUT_SECONDS);
    const result = await listMcpTools(route, deadline, signal);
    printCleanupWarning(result.cleanupWarning);
    if (route.toolPermissions && route.server) {
      const allowed = new Set(route.toolPermissions.allowed);
      for (const tool of result.value) {
        if (
          !toolNameSchema.safeParse(tool.name).success ||
          !productAllowsTool(route.slug, tool.name, {
            enabled: allowed.has("forward"),
            endpoint: route.endpoint,
          })
        )
          continue;
        tools.push({
          ...tool,
          server: route.server,
          permission: allowed.has(tool.name) ? "allowed" : "requestable",
        });
      }
    } else {
      for (const tool of result.value)
        tools.push({ ...tool, server: route.server });
    }
  }
  return tools;
}
