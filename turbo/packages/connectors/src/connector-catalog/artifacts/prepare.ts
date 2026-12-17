import type {
  ConnectorCatalogArtifact,
  ConnectorCatalogArtifactConnector,
  HttpFirewall,
} from "./artifacts";
import { httpPresets } from "./artifacts";
import type { CatalogEntry } from "../entry-columns";
import { automaticMcpRuntimeFirewallAuthKind } from "./mcp-auth";
import { mcpEndpointFirewallBase } from "./mcp-endpoint";
import { productAllowsTool, type ToolPolicy } from "./tool-policy";

type Firewall = ConnectorCatalogArtifactConnector["firewall"];
type Server = NonNullable<Firewall["servers"]>[number];

function prepareHttp(
  firewall: Extract<Firewall, { apis: unknown }>,
): HttpFirewall {
  const {
    billable,
    categories,
    defaultAllowed,
    defaultUnknownPolicy,
    apis,
    description,
    placeholders,
  } = firewall;
  return {
    kind: "http",
    billable,
    categories,
    defaultAllowed,
    defaultUnknownPolicy,
    config: {
      apis,
      ...(description === undefined ? {} : { description }),
      ...(placeholders === undefined ? {} : { placeholders }),
    },
  };
}

function prepareNetwork(firewall: Firewall, services: Server[]) {
  // Only the network matcher strips queries from the service URLs.
  const routes = services.map(({ endpoint, auth }) => {
    return { base: mcpEndpointFirewallBase(endpoint), auth, permissions: [] };
  });
  if ("apis" in firewall) {
    return prepareHttp({ ...firewall, apis: [...firewall.apis, ...routes] });
  }
  if (!services.length) return undefined;
  const description =
    services.length === 1 ? services[0]?.description : undefined;
  return {
    kind: "http" as const,
    billable: false,
    config: { ...(description ? { description } : {}), apis: routes },
    categories: null,
    defaultAllowed: null,
    defaultUnknownPolicy: "allow" as const,
  };
}

function prepareServices(services: Server[], hasHttp: boolean) {
  if (!services.length) return null;
  const oauth = services.filter(({ auth }) => {
    return automaticMcpRuntimeFirewallAuthKind(auth) === "oauth";
  });
  return {
    servers: services.map(({ id, endpoint, transport, permissions }) => {
      return {
        id,
        endpoint,
        transport,
        ...(permissions?.length
          ? {
              toolPermissions: Object.fromEntries(
                permissions.map(({ name, defaultPolicy }) => {
                  return [name, defaultPolicy];
                }),
              ),
            }
          : {}),
      };
    }),
    hasHttp,
    ...(services.length > 1 && oauth.length === 1 && oauth[0]
      ? { oauthServer: oauth[0].id }
      : {}),
  };
}

function prepareConnector({
  firewall,
  ...entry
}: ConnectorCatalogArtifactConnector): CatalogEntry {
  const targets = [...(firewall.servers ?? [])].sort((a, b) => {
    return a.id < b.id ? -1 : a.id > b.id ? 1 : 0;
  });
  // As with HTTP APIs, omitted and empty permission lists allow the whole server.
  const restricted = targets.filter((target) => {
    return target.permissions?.length;
  });
  const mcp = prepareServices(targets, "apis" in firewall);
  const network = prepareNetwork(firewall, targets);
  const connector = { ...entry, mcp };
  if (!network) return { ...connector, firewall: { kind: "none" } };
  if (!restricted.length) return { ...connector, firewall: network };
  const policy: ToolPolicy = {
    kind: "mcp",
    servers: {},
    permissions: Object.fromEntries(
      "apis" in firewall ? httpPresets(firewall) : [],
    ),
    http: network,
  };
  for (const target of restricted) {
    const { endpoint, transport, id } = target;
    policy.servers[id] = { endpoint, transport };
    for (const { name, ...tool } of target.permissions ?? []) {
      // A blocked tool cannot replace the editable HTTP rule with that name.
      if (policy.permissions[name] && !productAllowsTool(entry.slug, name)) {
        continue;
      }
      policy.permissions[name] = {
        ...policy.permissions[name],
        ...tool,
        servers: [...(policy.permissions[name]?.servers ?? []), id],
      };
    }
  }
  return { ...connector, firewall: policy };
}

export interface PreparedConnectorCatalog {
  readonly artifact: ConnectorCatalogArtifact;
  readonly entries: CatalogEntry[];
}

export function prepareConnectorCatalog(
  artifact: ConnectorCatalogArtifact,
): PreparedConnectorCatalog {
  return { artifact, entries: artifact.connectors.map(prepareConnector) };
}
