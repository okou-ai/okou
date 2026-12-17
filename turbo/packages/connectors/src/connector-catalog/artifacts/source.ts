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
  url as zUrl,
  type infer as zInfer,
} from "zod";

import { connectorAuthMethodIdSchema } from "../../connector-identity";

import { privateNameSchema } from "./common";
import { ConnectorCatalogRelationshipError } from "./relationship-error";

const publicFieldIdSchema = string().regex(/^[a-z][a-zA-Z0-9]*$/u);
const internalOptionNameSchema = string().regex(/^[a-zA-Z][a-zA-Z0-9_]*$/u);
export const connectorCategoryIdSchema =
  string().regex(/^[a-z0-9][a-z0-9-]*$/u);
const generationTypes = new Set([
  "audio",
  "code",
  "document",
  "image",
  "presentation",
  "text",
  "video",
  "website",
]);
export const connectorGenerationTypeSchema = string().refine((value) => {
  return generationTypes.has(value);
});
const connectorValueRefSchema = string().regex(
  /^\$(?:secrets|vars)\.[A-Z][A-Z0-9_]*$/u,
);
const connectorSecretRefSchema = string().regex(
  /^\$secrets\.[A-Z][A-Z0-9_]*$/u,
);

export const connectorMcpSchema = object({
  transport: literal("streamable-http"),
  endpoint: zUrl().refine((value) => {
    if (!URL.canParse(value)) {
      return false;
    }
    const url = new URL(value);
    return (
      url.protocol === "https:" &&
      url.href === value &&
      !url.username &&
      !url.password &&
      !url.hash &&
      !/[{}#]/u.test(value) &&
      /^[a-z0-9](?:[a-z0-9.-]*[a-z0-9])?\.[a-z][a-z0-9-]*$/u.test(
        url.hostname,
      ) &&
      url.hostname.split(".").every((label) => {
        return /^[a-z0-9](?:[a-z0-9-]*[a-z0-9])?$/u.test(label);
      }) &&
      !/(?:^|\.)(?:localhost|local|internal|invalid)$/u.test(url.hostname)
    );
  }, "MCP endpoint must be a canonical fixed public HTTPS URL"),
}).strict();

const connectorAutomaticTokenBindingsSchema = object({
  accessToken: connectorSecretRefSchema,
  refreshToken: connectorSecretRefSchema.optional(),
}).strict();

const noneGrantSchema = object({ kind: literal("none") }).strict();
const automaticGrantSchema = object({
  kind: literal("automatic"),
  callbackOrigin: literal("api"),
  scopes: array(string()).optional(),
  authorizationPrompt: string().nullable().optional(),
  outputs: connectorAutomaticTokenBindingsSchema,
}).strict();

const categoryGroupSchema = object({
  id: connectorCategoryIdSchema,
  label: string().min(1),
  menuLabel: string().min(1),
}).strict();

const categorySchema = object({
  id: connectorCategoryIdSchema,
  label: string().min(1),
  menuLabel: string().min(1),
  groupId: connectorCategoryIdSchema.nullable(),
}).strict();

export const categoryMetadataSchema = object({
  categories: array(categorySchema).min(1),
  groups: array(categoryGroupSchema),
}).strict();

const staticConfidentialClientSchema = object({
  clientRegistration: literal("static"),
  clientType: literal("confidential"),
  clientIdEnv: privateNameSchema,
  clientSecretEnv: privateNameSchema,
}).strict();

const staticConfidentialLiteralClientSchema = object({
  clientRegistration: literal("static"),
  clientType: literal("confidential"),
  clientId: string().min(1),
  clientSecret: string().min(1),
}).strict();

const staticPublicClientSchema = object({
  clientRegistration: literal("static"),
  clientType: literal("public"),
  clientId: string().min(1),
}).strict();

const dynamicPublicClientSchema = object({
  clientRegistration: literal("dynamic"),
  clientType: literal("public"),
}).strict();

const connectorAuthClientSchema = union([
  staticConfidentialClientSchema,
  staticConfidentialLiteralClientSchema,
  staticPublicClientSchema,
  dynamicPublicClientSchema,
]);

const connectorStorageSchema = object({
  version: number().int().positive(),
  secrets: array(privateNameSchema),
  variables: array(privateNameSchema),
}).strict();

const manualGrantFieldSchema = object({
  privateName: privateNameSchema,
  publicId: publicFieldIdSchema,
  label: string().min(1),
  required: boolean(),
  placeholder: string().min(1).nullable(),
  storage: zEnum(["secret", "variable"]),
  normalize: literal("host").optional(),
}).strict();

const deviceStartOptionChoiceSchema = object({
  value: string().min(1),
  label: string().min(1),
}).strict();

const deviceStartOptionSchema = object({
  privateName: internalOptionNameSchema,
  publicId: publicFieldIdSchema,
  kind: literal("select"),
  label: string().min(1),
  required: boolean(),
  defaultValue: string().min(1).nullable(),
  options: array(deviceStartOptionChoiceSchema).min(1),
}).strict();

const outputBindingsSchema = record(string().min(1), connectorValueRefSchema);

const manualGrantSchema = object({
  kind: literal("manual"),
  fields: array(manualGrantFieldSchema).min(1),
}).strict();

const authCodeGrantSchema = object({
  kind: literal("auth-code"),
  scopes: array(string()),
  callbackOrigin: zEnum(["web", "api"]),
  outputs: outputBindingsSchema,
}).strict();

const openIdGrantSchema = object({
  kind: literal("openid-auth"),
  callbackOrigin: zEnum(["web", "api"]),
  outputs: outputBindingsSchema,
}).strict();

const externalCodeGrantSchema = object({
  kind: literal("external-code"),
  scopes: array(string()),
  outputs: outputBindingsSchema,
}).strict();

const deviceAuthGrantSchema = object({
  kind: literal("device-auth"),
  scopes: array(string()),
  outputs: outputBindingsSchema,
  startOptions: array(deviceStartOptionSchema),
}).strict();

const connectorGrantSchema = discriminatedUnion("kind", [
  noneGrantSchema,
  automaticGrantSchema,
  manualGrantSchema,
  authCodeGrantSchema,
  openIdGrantSchema,
  externalCodeGrantSchema,
  deviceAuthGrantSchema,
]);

const envBindingSchema = union([
  connectorValueRefSchema,
  object({
    valueRef: connectorValueRefSchema,
    optional: literal(true),
  }).strict(),
]);

const staticAccessSchema = object({
  kind: literal("static"),
  envBindings: record(string().min(1), envBindingSchema),
  platformSecrets: array(privateNameSchema).optional(),
}).strict();

const refreshTokenAccessSchema = object({
  kind: literal("refresh-token"),
  envBindings: record(string().min(1), envBindingSchema),
  platformSecrets: array(privateNameSchema).optional(),
  inputs: record(string().min(1), connectorValueRefSchema),
  outputs: record(string().min(1), connectorValueRefSchema),
  refreshableSecrets: array(privateNameSchema),
}).strict();

const connectorAccessSchema = discriminatedUnion("kind", [
  object({ kind: literal("none") }).strict(),
  object({
    kind: literal("automatic"),
    inputs: connectorAutomaticTokenBindingsSchema,
    outputs: connectorAutomaticTokenBindingsSchema,
  }).strict(),
  staticAccessSchema,
  refreshTokenAccessSchema,
]);

const noRevokeSchema = object({ kind: literal("none") }).strict();
const tokenRevokeSchema = object({
  kind: literal("token-revoke"),
  inputs: record(string().min(1), connectorSecretRefSchema),
  revokePreviousOnReplace: boolean().optional(),
}).strict();

const connectorRevokeSchema = discriminatedUnion("kind", [
  noRevokeSchema,
  tokenRevokeSchema,
]);

export const connectorCatalogAuthMethodSchema = object({
  id: connectorAuthMethodIdSchema,
  label: string().min(1),
  description: string().min(1).nullable(),
  visible: boolean(),
  client: connectorAuthClientSchema.optional(),
  storage: connectorStorageSchema,
  grant: connectorGrantSchema,
  access: connectorAccessSchema,
  revoke: connectorRevokeSchema,
}).strict();

export type ConnectorCatalogAuthMethod = zInfer<
  typeof connectorCatalogAuthMethodSchema
>;

function assertUnique(args: {
  readonly values: readonly string[];
  readonly label: string;
}): void {
  const seen = new Set<string>();
  for (const value of args.values) {
    if (seen.has(value)) {
      throw new ConnectorCatalogRelationshipError(
        "duplicate-identifier",
        `Duplicate ${args.label}: ${value}`,
      );
    }
    seen.add(value);
  }
}

function normalizePublicId(value: string): string {
  return value.replace(/[^a-zA-Z0-9]/gu, "").toLowerCase();
}

function valueRefName(valueRef: string): string {
  const separator = valueRef.indexOf(".");
  return valueRef.slice(separator + 1);
}

function authMethodValueRefs(
  authMethod: ConnectorCatalogAuthMethod,
): readonly string[] {
  const refs: string[] = [];
  if ("outputs" in authMethod.grant) {
    refs.push(
      ...Object.values(authMethod.grant.outputs).filter(
        (value): value is string => {
          return value !== undefined;
        },
      ),
    );
  }
  for (const binding of Object.values(
    "envBindings" in authMethod.access ? authMethod.access.envBindings : {},
  )) {
    refs.push(typeof binding === "string" ? binding : binding.valueRef);
  }
  if (
    authMethod.access.kind === "refresh-token" ||
    authMethod.access.kind === "automatic"
  ) {
    refs.push(
      ...Object.values(authMethod.access.inputs).filter(
        (value): value is string => {
          return value !== undefined;
        },
      ),
    );
    refs.push(
      ...Object.values(authMethod.access.outputs).filter(
        (value): value is string => {
          return value !== undefined;
        },
      ),
    );
  }
  if (authMethod.revoke.kind === "token-revoke") {
    refs.push(...Object.values(authMethod.revoke.inputs));
  }
  return refs;
}

interface AuthStorageSets {
  readonly secretNames: ReadonlySet<string>;
  readonly variableNames: ReadonlySet<string>;
  readonly platformSecrets: ReadonlySet<string>;
}

function authStorageSets(
  authMethod: ConnectorCatalogAuthMethod,
): AuthStorageSets {
  return {
    secretNames: new Set(authMethod.storage.secrets),
    variableNames: new Set(authMethod.storage.variables),
    platformSecrets: new Set(
      "platformSecrets" in authMethod.access
        ? (authMethod.access.platformSecrets ?? [])
        : [],
    ),
  };
}

function validateStorageDeclarations(
  methodRef: string,
  authMethod: ConnectorCatalogAuthMethod,
  storage: AuthStorageSets,
): void {
  assertUnique({
    values: authMethod.storage.secrets,
    label: `${methodRef} storage secret`,
  });
  assertUnique({
    values: authMethod.storage.variables,
    label: `${methodRef} storage variable`,
  });
  for (const name of storage.secretNames) {
    if (storage.variableNames.has(name)) {
      throw new ConnectorCatalogRelationshipError(
        "overlapping-storage-classes",
        `${methodRef} declares ${name} in both storage classes`,
      );
    }
  }
  for (const name of storage.platformSecrets) {
    if (storage.secretNames.has(name) || storage.variableNames.has(name)) {
      throw new ConnectorCatalogRelationshipError(
        "platform-secret-storage-overlap",
        `${methodRef} declares platform secret ${name} in connector storage`,
      );
    }
  }
}

function validateManualGrant(
  methodRef: string,
  authMethod: ConnectorCatalogAuthMethod,
  storage: AuthStorageSets,
): void {
  if (authMethod.grant.kind !== "manual") {
    return;
  }
  assertUnique({
    values: authMethod.grant.fields.map((field) => {
      return field.privateName;
    }),
    label: `${methodRef} manual private name`,
  });
  assertUnique({
    values: authMethod.grant.fields.map((field) => {
      return field.publicId;
    }),
    label: `${methodRef} manual public id`,
  });
  for (const field of authMethod.grant.fields) {
    const expectedNames =
      field.storage === "secret" ? storage.secretNames : storage.variableNames;
    if (!expectedNames.has(field.privateName)) {
      throw new ConnectorCatalogRelationshipError(
        "manual-field-storage",
        `${methodRef} manual field ${field.privateName} is missing from ${field.storage} storage`,
      );
    }
    const normalizedPublicId = normalizePublicId(field.publicId);
    const normalizedPrivateName = normalizePublicId(field.privateName);
    if (
      normalizedPublicId === normalizedPrivateName ||
      normalizedPublicId.includes(normalizedPrivateName)
    ) {
      throw new ConnectorCatalogRelationshipError(
        "private-derived-public-id",
        `${methodRef} public field id ${field.publicId} derives from a private name`,
      );
    }
  }
}

function validateDeviceGrant(
  methodRef: string,
  authMethod: ConnectorCatalogAuthMethod,
): void {
  if (authMethod.grant.kind !== "device-auth") {
    return;
  }
  assertUnique({
    values: authMethod.grant.startOptions.map((option) => {
      return option.privateName;
    }),
    label: `${methodRef} start option private name`,
  });
  assertUnique({
    values: authMethod.grant.startOptions.map((option) => {
      return option.publicId;
    }),
    label: `${methodRef} start option public id`,
  });
  for (const option of authMethod.grant.startOptions) {
    assertUnique({
      values: option.options.map((choice) => {
        return choice.value;
      }),
      label: `${methodRef}/${option.publicId} option value`,
    });
    if (
      option.defaultValue !== null &&
      !option.options.some((choice) => {
        return choice.value === option.defaultValue;
      })
    ) {
      throw new ConnectorCatalogRelationshipError(
        "device-option-default",
        `${methodRef}/${option.publicId} defaultValue is not an option`,
      );
    }
  }
}

function validateClientGrantAlignment(
  methodRef: string,
  authMethod: ConnectorCatalogAuthMethod,
): void {
  const grantNeedsClient = [
    "auth-code",
    "external-code",
    "device-auth",
  ].includes(authMethod.grant.kind);
  if (grantNeedsClient !== (authMethod.client !== undefined)) {
    throw new ConnectorCatalogRelationshipError(
      "auth-client-presence",
      `${methodRef} client does not match its grant kind`,
    );
  }
  if (
    authMethod.grant.kind === "auth-code" &&
    authMethod.client?.clientRegistration !== "static"
  ) {
    throw new ConnectorCatalogRelationshipError(
      "auth-code-client-registration",
      `${methodRef} auth-code grant requires a static client`,
    );
  }
  if (
    (authMethod.grant.kind === "external-code" ||
      authMethod.grant.kind === "device-auth") &&
    authMethod.client?.clientType !== "public"
  ) {
    throw new ConnectorCatalogRelationshipError(
      "auth-client-type",
      `${methodRef} grant requires a public client`,
    );
  }
}

function validateValueReferences(
  methodRef: string,
  authMethod: ConnectorCatalogAuthMethod,
  storage: AuthStorageSets,
): void {
  for (const valueRef of authMethodValueRefs(authMethod)) {
    const name = valueRefName(valueRef);
    const known = valueRef.startsWith("$secrets.")
      ? storage.secretNames.has(name) || storage.platformSecrets.has(name)
      : storage.variableNames.has(name);
    if (!known) {
      throw new ConnectorCatalogRelationshipError(
        "undeclared-storage-reference",
        `${methodRef} references undeclared storage ${valueRef}`,
      );
    }
  }
}

function validateRefreshableSecrets(
  methodRef: string,
  authMethod: ConnectorCatalogAuthMethod,
  storage: AuthStorageSets,
): void {
  if (authMethod.access.kind !== "refresh-token") {
    return;
  }
  for (const name of authMethod.access.refreshableSecrets) {
    if (!storage.secretNames.has(name)) {
      throw new ConnectorCatalogRelationshipError(
        "refreshable-secret-storage",
        `${methodRef} refreshable secret ${name} is not stored`,
      );
    }
  }
}

export function validateAuthMethodSemantics(args: {
  readonly connectorSlug: string;
  readonly authMethod: ConnectorCatalogAuthMethod;
}): void {
  const methodRef = `${args.connectorSlug}/${args.authMethod.id}`;
  const storage = authStorageSets(args.authMethod);
  validateStorageDeclarations(methodRef, args.authMethod, storage);
  validateManualGrant(methodRef, args.authMethod, storage);
  validateDeviceGrant(methodRef, args.authMethod);
  validateClientGrantAlignment(methodRef, args.authMethod);
  validateValueReferences(methodRef, args.authMethod, storage);
  validateRefreshableSecrets(methodRef, args.authMethod, storage);
}

function validAuthMethod(
  { access, grant, storage, client, revoke }: ConnectorCatalogAuthMethod,
  hasMcp: boolean,
): boolean {
  if (grant.kind !== "none" && grant.kind !== "automatic") {
    return access.kind !== "none" && access.kind !== "automatic";
  }
  if (
    !hasMcp ||
    client ||
    revoke.kind !== "none" ||
    storage.variables.length !== 0
  ) {
    return false;
  }
  if (grant.kind === "none") {
    return access.kind === "none" && storage.secrets.length === 0;
  }
  if (access.kind !== "automatic") return false;
  for (const key of ["accessToken", "refreshToken"] as const) {
    if (
      grant.outputs[key] !== access.inputs[key] ||
      grant.outputs[key] !== access.outputs[key]
    ) {
      return false;
    }
  }
  const names = Object.values(grant.outputs)
    .filter((value): value is string => {
      return value !== undefined;
    })
    .map(valueRefName);
  return (
    storage.secrets.length === names.length &&
    new Set(names).size === names.length &&
    names.every((name) => {
      return storage.secrets.includes(name);
    })
  );
}

export function validAuthMethods(
  methods: readonly ConnectorCatalogAuthMethod[],
  hasMcp: boolean,
): boolean {
  const ids = new Set<string>();
  for (const method of methods) {
    if (ids.has(method.id) || !validAuthMethod(method, hasMcp)) return false;
    ids.add(method.id);
  }
  return true;
}

export function validateCategoryMetadata(
  metadata: zInfer<typeof categoryMetadataSchema>,
): void {
  const groupIds = metadata.groups.map((group) => {
    return group.id;
  });
  const categoryIds = metadata.categories.map((category) => {
    return category.id;
  });
  assertUnique({ values: groupIds, label: "catalog category group id" });
  assertUnique({ values: categoryIds, label: "catalog category id" });
  const knownGroups = new Set(groupIds);
  for (const category of metadata.categories) {
    if (category.groupId !== null && !knownGroups.has(category.groupId)) {
      throw new ConnectorCatalogRelationshipError(
        "unknown-category-group",
        `Catalog category ${category.id} references unknown group ${category.groupId}`,
      );
    }
  }
}
