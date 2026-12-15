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
  validSkillStorage,
  connectorCatalogArtifactSchema,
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
const permissionSchema = discriminatedUnion("kind", [
  object({ kind: literal("none") }).strict(),
  object({ kind: literal("http") }).strict(),
  object({
    kind: literal("mcp-tools"),
    defaultUnknownPolicy: literal("deny"),
    tools: record(toolNameSchema, preset).refine((tools) => {
      return Object.keys(tools).length > 0;
    }),
  }).strict(),
]);

export type ToolPolicy = Extract<
  Infer<typeof permissionSchema>,
  { kind: "mcp-tools" }
> &
  Infer<typeof mcp>;
export type CatalogPermissionDefinition =
  ToolPolicy | { kind: "none" } | { kind: "http" };

interface Protocol {
  mcp?: Infer<typeof mcp>;
  permissions: Infer<typeof permissionSchema>;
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

function validProtocol({
  mcp: protocol,
  permissions,
  authMethods,
}: Protocol): boolean {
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
  if ("error" in checked) return false;
  if (permissions.kind === "http") return protocol === undefined;
  if (!protocol) return false;
  if (permissions.kind === "none") return targets.length === 1;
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
  for (const tool of Object.values(permissions.tools)) {
    const id =
      tool.server ??
      (targets.length === 1 ? Object.keys(protocol.servers)[0] : undefined);
    if (!id || !Object.hasOwn(protocol.servers, id)) return false;
    used.add(id);
  }
  return used.size === targets.length;
}

export const connectorSourceV5Schema = connectorSourceSchema
  .extend({
    mcp: mcp.optional(),
    permissions: permissionSchema,
  })
  .refine(
    validProtocol,
    "Invalid server, authentication or permission mapping",
  );

export const connectorArtifactV5Schema = artifactConnectorFields
  .extend({
    mcp: mcp.optional(),
    permissions: permissionSchema,
  })
  .refine(validProtocol, "Invalid server, authentication or permission mapping")
  .refine((entry) => {
    if (!validSkillStorage(entry.skill)) return false;
    switch (entry.permissions.kind) {
      case "mcp-tools":
        return entry.firewall.kind === "none";
      case "none":
        return entry.firewall.kind === "generated";
      case "http":
        return true;
    }
  }, "MCP transport and firewall disagree");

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

/** Preserve the exact Automatic resource. Private servers never enter a public endpoint DTO. */
export function normalizeCatalogV5Connector(entry: CatalogV5Connector): {
  connector: ConnectorCatalogArtifactConnector;
  definition: CatalogPermissionDefinition;
} {
  const { mcp: protocol, permissions, ...fields } = entry;
  if (permissions.kind === "http")
    return { connector: fields, definition: permissions };
  if (!protocol) throw new Error("Missing MCP servers");
  if (permissions.kind === "mcp-tools") {
    return {
      connector: fields,
      definition: { ...permissions, servers: protocol.servers },
    };
  }
  const [server] = Object.values(protocol.servers);
  if (!server || Object.keys(protocol.servers).length !== 1)
    throw new Error("Ambiguous service endpoint");
  return { connector: { ...fields, mcp: server }, definition: permissions };
}
