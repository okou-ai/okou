import {
  array,
  literal,
  object,
  record,
  string,
  union,
  type infer as Infer,
} from "zod";
import {
  artifactConnectorFields,
  httpFirewallSchema,
  noFirewallSchema,
  validSkillStorage,
  connectorCatalogArtifactSchema,
  type ConnectorCatalogArtifact,
} from "./artifacts";
import {
  connectorSourceSchema,
  validateConnectorProtocolSemantics,
} from "./source";

import { attempt } from "../safe";
import { automaticMcpRuntimeFirewallAuthKind } from "./mcp-auth";
import { firewallAuthSchema } from "./firewall";
import { deriveConnectorCatalogFirewallPermissions } from "./relationships";
import {
  catalogMcpSchema,
  namedServerSchema,
  mcpEndpointFirewallBase,
} from "./mcp-endpoint";
import {
  productAllowsTool,
  toolNameSchema,
  toolAuthorization,
  toolPresetSchema,
  type ToolPolicy,
} from "./tool-policy";

export const CATALOG_V5 = 5;
export const CATALOG_V5_ACTIVE_KEY = "connectors/v5/active.json";

const toolPermissions = object({
  defaultUnknownPolicy: literal("deny"),
  tools: record(toolNameSchema, toolPresetSchema).refine((tools) => {
    return Object.keys(tools).length > 0;
  }),
}).strict();

const serviceServer = namedServerSchema.extend({
  description: httpFirewallSchema.shape.config.shape.description,
  auth: firewallAuthSchema.refine((auth) => {
    return auth.base === undefined;
  }),
  permissions: literal("service"),
});
const toolServer = namedServerSchema.extend({
  auth: object({
    headers: object({ Authorization: string() }).strict(),
  }).strict(),
  permissions: toolPermissions,
});
const servers = array(union([serviceServer, toolServer])).min(1);
const http = httpFirewallSchema
  .omit({ kind: true, config: true })
  .extend(httpFirewallSchema.shape.config.shape);

// An empty firewall publishes no routes. HTTP defaults apply only to apis.
const firewallSchema = union([
  http.extend({ servers: servers.optional() }),
  object({ servers: servers.optional() }).strict(),
]);

interface Protocol {
  firewall: Infer<typeof firewallSchema>;
  authMethods: Parameters<
    typeof validateConnectorProtocolSemantics
  >[0]["authMethods"];
}

function validProtocol({ firewall, authMethods }: Protocol): boolean {
  const ids = authMethods.map((method) => {
    return method.id;
  });
  if (new Set(ids).size !== ids.length) return false;
  const checked = attempt(() => {
    return validateConnectorProtocolSemantics({
      authMethods,
      hasMcp: firewall.servers !== undefined,
    });
  });
  return !("error" in checked);
}

function bindsAccessToken(
  method: Protocol["authMethods"][number],
  environmentName: string,
) {
  const { grant, access } = method;
  if (
    grant.kind !== "auth-code" ||
    access.kind !== "refresh-token" ||
    !method.client
  ) {
    return false;
  }
  const binding = access.envBindings[environmentName];
  const token = typeof binding === "string" ? binding : binding?.valueRef;
  return (
    token !== undefined &&
    token.startsWith("$secrets.") &&
    token === access.outputs.accessToken &&
    token === grant.outputs?.accessToken &&
    grant.outputs.refreshToken !== undefined &&
    token !== grant.outputs.refreshToken &&
    grant.outputs.refreshToken === access.inputs.refreshToken
  );
}

function httpPresets(firewall: Infer<typeof http>) {
  const allowed =
    firewall.defaultAllowed === null ? null : new Set(firewall.defaultAllowed);
  return deriveConnectorCatalogFirewallPermissions(firewall.apis).map(
    ({ name, description }) => {
      const category = firewall.categories?.byPermission[name];
      const permission: Infer<typeof toolPresetSchema> = {
        defaultPolicy: !allowed || allowed.has(name) ? "allow" : "deny",
        ...(description ? { description } : {}),
        ...(category ? { category } : {}),
      };
      return [name, permission] as const;
    },
  );
}

function validFirewall({ firewall, authMethods }: Protocol): boolean {
  if (!firewall.servers) return true;
  const defaults = new Map("apis" in firewall ? httpPresets(firewall) : []);
  const ids = new Set<string>();
  const endpoints = new Set<string>();
  for (const target of firewall.servers) {
    if (ids.has(target.id) || endpoints.has(target.endpoint)) {
      return false;
    }
    ids.add(target.id);
    endpoints.add(target.endpoint);
    if (target.permissions === "service") continue;
    const auth = toolAuthorization(target.auth.headers.Authorization);
    if (
      !auth ||
      !authMethods.every((method) => {
        return bindsAccessToken(method, auth.environmentName);
      })
    ) {
      return false;
    }
    for (const [name, tool] of Object.entries(target.permissions.tools)) {
      const existing = defaults.get(name);
      if (existing && existing.defaultPolicy !== tool.defaultPolicy)
        return false;
      defaults.set(name, tool);
    }
  }
  return true;
}

export const connectorSourceV5Schema = connectorSourceSchema
  .omit({ mcp: true })
  .extend({ firewall: firewallSchema })
  .refine(validProtocol, "Invalid server or authentication")
  .refine(validFirewall, "Invalid MCP server, credentials or permissions");

export const connectorArtifactV5Schema = artifactConnectorFields
  .omit({ mcp: true })
  .extend({ firewall: firewallSchema })
  .refine(validProtocol, "Invalid server or authentication")
  .refine(validFirewall, "Invalid MCP server, credentials or permissions")
  .refine((entry) => {
    return validSkillStorage(entry.skill);
  }, "Invalid skill storage");

export const catalogV5Schema = object({
  catalogVersion: connectorCatalogArtifactSchema.shape.catalogVersion,
  categoryMetadata: connectorCatalogArtifactSchema.shape.categoryMetadata,
  artifactSchemaVersion: literal(CATALOG_V5),
  connectors: connectorArtifactV5Schema.array().min(1),
})
  .strict()
  .refine((value) => {
    return (
      new Set(
        value.connectors.map((c) => {
          return c.slug;
        }),
      ).size === value.connectors.length
    );
  }, "Duplicate connector slug");

export type CatalogV5Connector = Infer<typeof connectorArtifactV5Schema>;

type PreparedConnector = Omit<CatalogV5Connector, "firewall"> & {
  mcp?: Infer<typeof catalogMcpSchema>;
  firewall:
    | Infer<typeof noFirewallSchema>
    | Infer<typeof httpFirewallSchema>
    | ToolPolicy;
};

function prepareHttp(
  firewall: Infer<typeof http>,
): Infer<typeof httpFirewallSchema> {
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

type Service = Infer<typeof serviceServer>;

function prepareNetwork(firewall: Protocol["firewall"], services: Service[]) {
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

function prepareServices(services: Service[], hasHttp: boolean) {
  if (!services.length) return undefined;
  const oauth = services.filter(({ auth }) => {
    return automaticMcpRuntimeFirewallAuthKind(auth) === "oauth";
  });
  return {
    servers: services.map(({ id, endpoint, transport }) => {
      return { id, endpoint, transport };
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
}: CatalogV5Connector): PreparedConnector {
  const targets = [...(firewall.servers ?? [])].sort((a, b) => {
    return a.id < b.id ? -1 : a.id > b.id ? 1 : 0;
  });
  const services = targets.filter((target): target is Service => {
    return target.permissions === "service";
  });
  const mcp = prepareServices(services, "apis" in firewall);
  const network = prepareNetwork(firewall, services);
  const connector = { ...entry, ...(mcp ? { mcp } : {}) };
  if (targets.length === services.length) {
    return { ...connector, firewall: network ?? { kind: "none" } };
  }
  const policy: ToolPolicy = {
    kind: "mcp",
    servers: {},
    permissions: Object.fromEntries(
      "apis" in firewall ? httpPresets(firewall) : [],
    ),
    ...(network ? { http: network } : {}),
  };
  for (const target of targets) {
    if (target.permissions === "service") continue;
    const { endpoint, transport, id } = target;
    const auth = toolAuthorization(target.auth.headers.Authorization);
    if (!auth) throw new Error("Invalid MCP access-token template");
    policy.servers[id] = { endpoint, transport, auth };
    for (const [name, tool] of Object.entries(target.permissions.tools)) {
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

export function prepareCatalogV5(artifact: Infer<typeof catalogV5Schema>) {
  return { ...artifact, connectors: artifact.connectors.map(prepareConnector) };
}

export type CatalogValidationView =
  ConnectorCatalogArtifact | ReturnType<typeof prepareCatalogV5>;
export type CatalogValidationConnector =
  CatalogValidationView["connectors"][number];
