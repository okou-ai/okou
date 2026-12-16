import {
  array,
  literal,
  object,
  record,
  string,
  union,
  enum as zEnum,
  type infer as Infer,
} from "zod";
import {
  artifactConnectorFields,
  httpFirewallSchema,
  noFirewallSchema,
  validSkillStorage,
  connectorCatalogArtifactSchema,
  type ConnectorCatalogArtifact,
  type ConnectorCatalogArtifactConnector,
} from "./artifacts";
import {
  connectorMcpSchema,
  connectorSourceSchema,
  validateConnectorProtocolSemantics,
} from "./source";

import { attempt } from "../safe";
import { firewallAuthSchema } from "./firewall";
import { deriveConnectorCatalogFirewallPermissions } from "./relationships";
import { mcpEndpointFirewallBase } from "./mcp-endpoint";
import { productAllowsTool } from "./tool-policy";

export const CATALOG_V5 = 5;
export const CATALOG_V5_ACTIVE_KEY = "connectors/v5/active.json";

const serverId = string()
  .regex(/^[a-z][a-z0-9_-]{0,63}$/u)
  .refine((id) => {
    return !Object.hasOwn(Object.prototype, id);
  });
export const toolNameSchema = string()
  .regex(/^[A-Za-z0-9_.-]{1,128}$/u)
  .refine((name) => {
    return (
      name !== "all" &&
      name !== "__unknown__" &&
      !Object.hasOwn(Object.prototype, name)
    );
  });

const preset = object({
  defaultPolicy: zEnum(["allow", "deny"]),
  description: string().min(1).max(2048).optional(),
  category: string().min(1).max(128).optional(),
}).strict();

const toolPermissions = object({
  defaultUnknownPolicy: literal("deny"),
  tools: record(toolNameSchema, preset).refine((tools) => {
    return Object.keys(tools).length > 0;
  }),
}).strict();

// The API may inject only the selected account's access token. Compile the
// declared Authorization scheme and runtime alias without reading any secret.
function toolAuthorization(template: string) {
  const match =
    /^([A-Za-z][A-Za-z0-9._~-]*) \$\{\{ *secrets\.([A-Z][A-Z0-9_]*) *\}\}$/u.exec(
      template,
    );
  const scheme = match?.[1];
  const environmentName = match?.[2];
  return scheme && environmentName ? { scheme, environmentName } : null;
}

const server = connectorMcpSchema.extend({ id: serverId });
const serviceServer = server.extend({
  // The v4 firewall description is optional and may differ from the label.
  description: httpFirewallSchema.shape.config.shape.description,
  auth: firewallAuthSchema.refine((auth) => {
    return auth.base === undefined;
  }),
  permissions: literal("service"),
});
const toolServer = server.extend({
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
      mcp: firewall.servers?.[0],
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
      const permission: Infer<typeof preset> = {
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
  const tools = new Set<string>();
  for (const target of firewall.servers) {
    // A service-level server uses the existing single-resource OAuth transport.
    if (target.permissions === "service") {
      return firewall.servers.length === 1 && !("apis" in firewall);
    }
    if (ids.has(target.id) || endpoints.has(target.endpoint)) {
      return false;
    }
    ids.add(target.id);
    endpoints.add(target.endpoint);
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
      if (
        tools.has(name) ||
        (existing && existing.defaultPolicy !== tool.defaultPolicy)
      )
        return false;
      tools.add(name);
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

// Only prepared entries contain lookup tables. The published catalog has
// exactly one declaration for each server, credential binding and tool.
export interface ToolPolicy {
  kind: "mcp";
  servers: Record<
    string,
    Infer<typeof connectorMcpSchema> & {
      auth: NonNullable<ReturnType<typeof toolAuthorization>>;
    }
  >;
  http?: Infer<typeof httpFirewallSchema>;
  // One preset per permission name. Only MCP tools have a server binding.
  permissions: Record<string, Infer<typeof preset> & { server?: string }>;
}

type PreparedConnector = Omit<CatalogV5Connector, "firewall"> & {
  mcp?: ConnectorCatalogArtifactConnector["mcp"];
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

function prepareConnector({
  firewall,
  ...entry
}: CatalogV5Connector): PreparedConnector {
  const http = "apis" in firewall ? prepareHttp(firewall) : undefined;
  if (!firewall.servers) {
    return { ...entry, firewall: http ?? { kind: "none" } };
  }
  const policy: ToolPolicy = {
    kind: "mcp",
    servers: {},
    permissions: Object.fromEntries(
      "apis" in firewall ? httpPresets(firewall) : [],
    ),
    ...(http ? { http } : {}),
  };
  for (const target of firewall.servers) {
    const { endpoint, transport, id } = target;
    if (target.permissions === "service") {
      // Keep the full OAuth resource, including its query. Only the network
      // matcher uses a query-free base. No tool server gets this projection.
      return {
        ...entry,
        mcp: { endpoint, transport },
        firewall: {
          kind: "http",
          billable: false,
          config: {
            ...(target.description === undefined
              ? {}
              : { description: target.description }),
            apis: [
              {
                base: mcpEndpointFirewallBase(endpoint),
                auth: target.auth,
                permissions: [],
              },
            ],
          },
          categories: null,
          defaultAllowed: null,
          defaultUnknownPolicy: "allow",
        },
      };
    }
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
        server: id,
      };
    }
  }
  return { ...entry, firewall: policy };
}

export function prepareCatalogV5(artifact: Infer<typeof catalogV5Schema>) {
  return { ...artifact, connectors: artifact.connectors.map(prepareConnector) };
}

export type CatalogValidationView =
  ConnectorCatalogArtifact | ReturnType<typeof prepareCatalogV5>;
export type CatalogValidationConnector =
  CatalogValidationView["connectors"][number];
