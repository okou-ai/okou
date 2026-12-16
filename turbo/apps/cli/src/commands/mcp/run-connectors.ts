import { listRunMcpConnectors as listRunMcpConnectorsApi } from "../../lib/api/domains/connectors";
import { findConnectorBySelector } from "../connector/connector-selector";

type RunMcpConnector = Awaited<
  ReturnType<typeof listRunMcpConnectorsApi>
>[number];

export function listRunMcpConnectors(): Promise<RunMcpConnector[]> {
  return listRunMcpConnectorsApi();
}

export async function resolveRunMcpConnectors(
  connectorSlug: string,
  server?: string,
): Promise<RunMcpConnector[]> {
  const connectors = await listRunMcpConnectors();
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
  const routes = connectors.filter((item) => {
    return (
      item.target.kind === connector.target.kind &&
      item.connectionId === connector.connectionId &&
      item.slug === connector.slug
    );
  });
  if (server === undefined) return routes;
  const direct = routes.find((route) => {
    return route.transport === "streamable-http" && route.server === server;
  });
  if (direct) return [direct];
  const mediated = routes.find((route) => {
    return route.transport === "okou";
  });
  if (mediated) return [mediated];
  throw new Error("Unknown MCP server for this connector");
}

export async function resolveRunMcpConnector(
  connectorSlug: string,
  options: {
    server?: string;
    elicitationId?: string;
    elicitationAction?: string;
  },
): Promise<RunMcpConnector> {
  const routes = await resolveRunMcpConnectors(connectorSlug, options.server);
  // The API restores the server from the encrypted confirmation. A direct
  // continuation instead includes --elicitation-action and the saved endpoint.
  if (options.elicitationId && !options.elicitationAction && !options.server) {
    const mediated = routes.find((route) => {
      return route.transport === "okou";
    });
    if (mediated) return mediated;
  }
  const route = routes[0];
  if (!route || routes.length !== 1) {
    throw new Error(
      "Multiple MCP servers are available. Use --server <id> to select one.",
    );
  }
  return route;
}
