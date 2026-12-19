import { listRunMcpConnectors } from "../../lib/api/domains/connectors";
import { findConnectorBySelector } from "../connector/connector-selector";

type RunMcpConnector = Awaited<ReturnType<typeof listRunMcpConnectors>>[number];

export async function resolveRunMcpConnectors(
  connectorSlug: string,
  server?: string,
  signal?: AbortSignal,
): Promise<RunMcpConnector[]> {
  const connectors = await listRunMcpConnectors(signal);
  const routes = selectMcpAccountRoutes(connectors, connectorSlug);
  if (server === undefined) return routes;
  const selected = routes.find((route) => {
    return route.server === server;
  });
  if (!selected) throw new Error("Unknown MCP server for this connector");
  return [selected];
}

export function selectMcpAccountRoutes(
  connectors: readonly RunMcpConnector[],
  connectorSlug: string,
): RunMcpConnector[] {
  // Resolve the account before selecting a transport. A selector may match
  // multiple routes on one account but never two distinct connectors.
  const accounts = new Map<string, RunMcpConnector>();
  for (const item of connectors) {
    accounts.set(
      item.target.kind + "/" + item.connectionId + "/" + item.slug,
      item,
    );
  }
  const connector = findConnectorBySelector(
    [...accounts.values()],
    connectorSlug,
    (candidate) => {
      return candidate.target.kind === "builtin"
        ? {
            kind: "builtin",
            slug: candidate.target.connectorSlug,
            label: candidate.displayName,
          }
        : {
            kind: "custom",
            id: candidate.target.customConnectorId,
            slug: candidate.slug,
            label: candidate.displayName,
          };
    },
  );
  if (!connector) {
    throw new Error(
      `MCP connector "${connectorSlug}" has no available account in this Chat`,
    );
  }
  return connectors.filter((item) => {
    return (
      item.target.kind === connector.target.kind &&
      item.connectionId === connector.connectionId &&
      item.slug === connector.slug
    );
  });
}
