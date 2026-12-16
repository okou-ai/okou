import {
  discriminatedUnion,
  literal,
  object,
  record,
  string,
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
const servers = record(serverId, connectorMcpSchema).refine((map) => {
  return Object.keys(map).length > 0;
});
const mcp = object({ servers }).strict();
const preset = object({
  server: serverId.optional(),
  defaultPolicy: zEnum(["allow", "deny"]),
  description: string().min(1).max(2048).optional(),
  category: string().min(1).max(128).optional(),
}).strict();
const mcpFirewallSchema = object({
  kind: literal("mcp"),
  defaultUnknownPolicy: literal("deny"),
  tools: record(toolNameSchema, preset).refine((tools) => {
    return Object.keys(tools).length > 0;
  }),
}).strict();
const firewallSchema = discriminatedUnion("kind", [
  noFirewallSchema,
  httpFirewallSchema,
  mcpFirewallSchema,
]);

export type McpFirewall = Infer<typeof mcpFirewallSchema>;
export type ToolPolicy = McpFirewall & Infer<typeof mcp>;

interface Protocol {
  mcp?: Infer<typeof mcp>;
  authMethods: Parameters<
    typeof validateConnectorProtocolSemantics
  >[0]["authMethods"];
}

// Token refresh resolves a runtime environment name. Check the same mapping
// during publication so an account cannot be switched to an unusable policy.
export function toolAccessEnvironmentName(access: {
  readonly envBindings: Readonly<
    Record<string, string | { readonly valueRef: string }>
  >;
  readonly outputs: Readonly<Record<string, string>>;
}) {
  const binding = Object.entries(access.envBindings).find(([, value]) => {
    return (
      (typeof value === "string" ? value : value.valueRef) ===
      access.outputs.accessToken
    );
  });
  return binding?.[0];
}

function validProtocol({ mcp: protocol, authMethods }: Protocol): boolean {
  const targets = Object.values(protocol?.servers ?? {});
  if (
    new Set(
      authMethods.map((a) => {
        return a.id;
      }),
    ).size !== authMethods.length
  )
    return false;
  if (
    new Set(
      targets.map((t) => {
        return t.endpoint;
      }),
    ).size !== targets.length
  )
    return false;
  const checked = attempt(() => {
    return validateConnectorProtocolSemantics({ authMethods, mcp: targets[0] });
  });
  return !("error" in checked);
}

function validFirewall({
  mcp: protocol,
  firewall,
  authMethods,
}: Protocol & { firewall: Infer<typeof firewallSchema> }): boolean {
  if (!protocol) return firewall.kind !== "mcp";
  const ids = Object.keys(protocol.servers);
  // Direct MCP uses a single HTTP endpoint. Only the API can route by tool.
  if (firewall.kind !== "mcp")
    return firewall.kind === "http" && ids.length === 1;
  // Tool transport is resolved on the API with the existing refreshable account.
  // An Automatic grant is bound to one resource and cannot be shared here.
  if (
    !authMethods.every((method) => {
      return (
        method.grant.kind === "auth-code" &&
        method.access.kind === "refresh-token" &&
        method.client !== undefined &&
        method.grant.outputs?.accessToken ===
          method.access.outputs.accessToken &&
        method.grant.outputs?.refreshToken ===
          method.access.inputs.refreshToken &&
        method.grant.outputs?.accessToken !== undefined &&
        method.grant.outputs.refreshToken !== undefined &&
        toolAccessEnvironmentName(method.access) !== undefined
      );
    })
  )
    return false;
  const used = new Set<string>();
  for (const tool of Object.values(firewall.tools)) {
    const id = tool.server ?? (ids.length === 1 ? ids[0] : undefined);
    if (!id || !Object.hasOwn(protocol.servers, id)) return false;
    used.add(id);
  }
  return used.size === ids.length;
}

// connector.yaml declares transport. Firewall rules are validated at assembly.
export const connectorSourceV5Schema = connectorSourceSchema
  .extend({ mcp: mcp.optional() })
  .refine(validProtocol, "Invalid server or authentication");

export const connectorArtifactV5Schema = artifactConnectorFields
  .extend({
    mcp: mcp.optional(),
    firewall: firewallSchema,
  })
  .refine(validProtocol, "Invalid server or authentication")
  .refine(validFirewall, "Invalid firewall or MCP server mapping")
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

/** Only service-level MCP has a direct endpoint. Tool servers stay on the API. */
export function serviceMcp(
  entry: CatalogV5Connector,
): ConnectorCatalogArtifactConnector["mcp"] {
  if (entry.firewall.kind !== "http" || !entry.mcp) return undefined;
  return Object.values(entry.mcp.servers)[0];
}

/** Validate the actual release version with only its service endpoints visible. */
export function serviceCatalog(artifact: Infer<typeof catalogV5Schema>) {
  return {
    ...artifact,
    connectors: artifact.connectors.map((entry) => {
      return { ...entry, mcp: serviceMcp(entry) };
    }),
  };
}

export type CatalogValidationView =
  ConnectorCatalogArtifact | ReturnType<typeof serviceCatalog>;
export type CatalogValidationConnector =
  CatalogValidationView["connectors"][number];
