import {
  array,
  boolean,
  discriminatedUnion,
  literal,
  number,
  object,
  record,
  string,
  union,
  enum as zEnum,
  type infer as zInfer,
} from "zod";

import {
  connectorCatalogVersionSchema,
  connectorSlugSchema,
  privateNameSchema,
} from "./common";
import {
  firewallAuthSchema,
  firewallCategoriesSchema,
  firewallConfigSchema,
  firewallPolicyValueSchema,
} from "./firewall";
import {
  catalogSourceSchema,
  connectorAccessSourceSchema,
  connectorAuthClientSourceSchema,
  connectorAuthMethodIdSchema,
  connectorRevokeSourceSchema,
  connectorStorageSourceSchema,
  connectorValueRefSchema,
  internalOptionNameSchema,
  publicFieldIdSchema,
  noneGrantSourceSchema,
  automaticGrantSourceSchema,
  connectorSourceFields,
  validateConnectorProtocolSemantics,
} from "./source";
import { attempt } from "../safe";
import { deriveConnectorCatalogFirewallPermissions } from "./relationships";
import { namedServerSchema } from "./mcp-endpoint";
import {
  toolNameSchema,
  toolAccessTokenName,
  toolPresetSchema,
} from "./tool-policy";
import { isConnectorCatalogIconKey } from "./icon";

export const SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION = 5;
export const CONNECTOR_CATALOG_ACTIVE_KEY = `connectors/v${SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION}/active.json`;

const CONNECTOR_SKILL_MAX_FILES = 64;
const CONNECTOR_SKILL_MAX_TOTAL_BYTES = 1024 * 1024;
const CONNECTOR_SKILL_MAX_ARCHIVE_BYTES = CONNECTOR_SKILL_MAX_TOTAL_BYTES * 2;

const connectorCatalogIconSchema = object({
  key: string().refine(
    isConnectorCatalogIconKey,
    "Connector icon key must be a safe supported static asset path",
  ),
  invertInDarkMode: boolean(),
  scale: number().min(1).max(3).optional(),
}).strict();

const outputBindingsSchema = record(string().min(1), connectorValueRefSchema);

const connectorCatalogManualGrantFieldSchema = object({
  privateName: privateNameSchema,
  publicId: publicFieldIdSchema,
  label: string().min(1),
  required: boolean(),
  placeholder: string().min(1).nullable(),
  storage: zEnum(["secret", "variable"]),
  normalize: literal("host").optional(),
}).strict();

const connectorCatalogDeviceStartOptionSchema = object({
  privateName: internalOptionNameSchema,
  publicId: publicFieldIdSchema,
  kind: literal("select"),
  label: string().min(1),
  required: boolean(),
  defaultValue: string().min(1).nullable(),
  options: array(
    object({
      value: string().min(1),
      label: string().min(1),
    }).strict(),
  ).min(1),
}).strict();

const connectorCatalogGrantSchema = discriminatedUnion("kind", [
  noneGrantSourceSchema,
  automaticGrantSourceSchema,
  object({
    kind: literal("manual"),
    fields: array(connectorCatalogManualGrantFieldSchema).min(1),
  }).strict(),
  object({
    kind: literal("auth-code"),
    scopes: array(string()),
    callbackOrigin: zEnum(["web", "api"]),
    outputs: outputBindingsSchema,
  }).strict(),
  object({
    kind: literal("openid-auth"),
    callbackOrigin: zEnum(["web", "api"]),
    outputs: outputBindingsSchema,
  }).strict(),
  object({
    kind: literal("external-code"),
    scopes: array(string()),
    outputs: outputBindingsSchema,
  }).strict(),
  object({
    kind: literal("device-auth"),
    scopes: array(string()),
    outputs: outputBindingsSchema,
    startOptions: array(connectorCatalogDeviceStartOptionSchema),
  }).strict(),
]);

export const connectorCatalogAuthMethodSchema = object({
  id: connectorAuthMethodIdSchema,
  label: string().min(1),
  description: string().min(1).nullable(),
  visible: boolean(),
  client: connectorAuthClientSourceSchema.optional(),
  storage: connectorStorageSourceSchema,
  grant: connectorCatalogGrantSchema,
  access: connectorAccessSourceSchema,
  revoke: connectorRevokeSourceSchema,
}).strict();

const connectorSkillVersionIdSchema = string().regex(/^[a-f0-9]{64}$/u);

const bundledConnectorCatalogSkillSchema = object({
  kind: literal("bundled"),
  versionId: connectorSkillVersionIdSchema,
  size: number().int().nonnegative().max(CONNECTOR_SKILL_MAX_TOTAL_BYTES),
  archiveSize: number().int().positive().max(CONNECTOR_SKILL_MAX_ARCHIVE_BYTES),
  fileCount: number().int().positive().max(CONNECTOR_SKILL_MAX_FILES),
}).strict();

export const connectorCatalogSkillSchema = union([
  object({ kind: literal("none") }).strict(),
  bundledConnectorCatalogSkillSchema,
]);

const connectorCatalogFirewallConfigSchema = firewallConfigSchema
  .omit({ name: true })
  .strict();

const httpPolicyFields = {
  billable: boolean(),
  categories: firewallCategoriesSchema.nullable(),
  defaultAllowed: array(string().min(1)).nullable(),
  defaultUnknownPolicy: firewallPolicyValueSchema,
};

export const httpFirewallSchema = object({
  kind: literal("http"),
  config: connectorCatalogFirewallConfigSchema,
  ...httpPolicyFields,
}).strict();

export const networkFirewallSchema = discriminatedUnion("kind", [
  object({ kind: literal("none") }).strict(),
  httpFirewallSchema,
]);
export type HttpFirewall = zInfer<typeof httpFirewallSchema>;

const serverSchema = namedServerSchema.extend({
  description: connectorCatalogFirewallConfigSchema.shape.description,
  auth: firewallAuthSchema.refine((auth) => {
    return auth.base === undefined;
  }),
  permissions: array(
    toolPresetSchema.extend({ name: toolNameSchema }),
  ).optional(),
});
const servers = array(serverSchema).min(1);
const http = connectorCatalogFirewallConfigSchema.extend(httpPolicyFields);

// An empty firewall publishes no routes. HTTP defaults apply only to apis.
const firewallSchema = union([
  http.extend({ servers: servers.optional() }),
  object({ servers: servers.optional() }).strict(),
]);

interface Protocol {
  firewall: zInfer<typeof firewallSchema>;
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

export function httpPresets(firewall: zInfer<typeof http>) {
  const allowed =
    firewall.defaultAllowed === null ? null : new Set(firewall.defaultAllowed);
  return deriveConnectorCatalogFirewallPermissions(firewall.apis).map(
    ({ name, description }) => {
      const category = firewall.categories?.byPermission[name];
      const permission: zInfer<typeof toolPresetSchema> = {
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
    if (!target.permissions?.length) continue;
    const environmentName = toolAccessTokenName(target.auth);
    if (
      !environmentName ||
      !authMethods.every((method) => {
        return bindsAccessToken(method, environmentName);
      })
    ) {
      return false;
    }
    const names = new Set<string>();
    for (const tool of target.permissions) {
      const { name } = tool;
      if (names.has(name)) return false;
      names.add(name);
      const existing = defaults.get(name);
      if (existing && existing.defaultPolicy !== tool.defaultPolicy)
        return false;
      defaults.set(name, tool);
    }
  }
  return true;
}

export const connectorSourceSchema = connectorSourceFields
  .extend({ firewall: firewallSchema })
  .refine(validProtocol, "Invalid server or authentication")
  .refine(validFirewall, "Invalid MCP server, credentials or permissions");

export const connectorCatalogArtifactConnectorSchema = object({
  slug: connectorSlugSchema,
  label: string().min(1),
  description: string().min(1),
  category: string().min(1),
  generation: array(string().min(1)),
  tags: array(string().min(1)),
  authMethods: array(connectorCatalogAuthMethodSchema).min(1),
  icon: connectorCatalogIconSchema,
  skill: connectorCatalogSkillSchema,
  firewall: firewallSchema,
})
  .strict()
  .refine(validProtocol, "Invalid server or authentication")
  .refine(validFirewall, "Invalid MCP server, credentials or permissions");

export const connectorCatalogArtifactSchema = object({
  artifactSchemaVersion: literal(SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION),
  catalogVersion: connectorCatalogVersionSchema,
  categoryMetadata: catalogSourceSchema.shape.categoryMetadata,
  connectors: array(connectorCatalogArtifactConnectorSchema).min(1),
})
  .strict()
  .superRefine((artifact, context) => {
    const slugs = new Set(
      artifact.connectors.map((connector) => {
        return connector.slug;
      }),
    );
    if (slugs.size !== artifact.connectors.length) {
      context.addIssue({
        code: "custom",
        message: "Connector catalog slugs must be unique",
        path: ["connectors"],
      });
    }
  });

export type ConnectorCatalogArtifact = zInfer<
  typeof connectorCatalogArtifactSchema
>;
export type ConnectorCatalogArtifactConnector = zInfer<
  typeof connectorCatalogArtifactConnectorSchema
>;
export type ConnectorCatalogAuthMethod = zInfer<
  typeof connectorCatalogAuthMethodSchema
>;
export type ConnectorCatalogSkill = zInfer<typeof connectorCatalogSkillSchema>;
