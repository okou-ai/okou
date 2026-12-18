import {
  customConnectorHttpUpdateBodySchema,
  customConnectorMcpUpdateBodySchema,
} from "@okouai/api-contracts/contracts/custom-connectors";
import { union, type infer as zInfer } from "zod";

const customConnectorDefinitionFileSchema = union([
  customConnectorMcpUpdateBodySchema.strict(),
  customConnectorHttpUpdateBodySchema.strict(),
])
  .refine(
    (definition) => {
      return definition.authMode !== undefined;
    },
    { message: "Custom connector authMode is required" },
  )
  .refine(
    (definition) => {
      return (
        definition.authMode !== "manual" || definition.oauthConfig === undefined
      );
    },
    {
      message: "Manual definitions cannot include oauthConfig",
    },
  );

function oauthDefinitionIsValid(
  definition: zInfer<typeof customConnectorDefinitionFileSchema>,
  requireClientSecret: boolean,
): boolean {
  if (definition.authMode !== "oauth") {
    return true;
  }
  const oauthConfig = definition.oauthConfig;
  if (
    definition.fields.length !== 0 ||
    oauthConfig?.providerAdapter !== "standard"
  ) {
    return false;
  }
  if (oauthConfig.tokenEndpointAuthMethod === "none") {
    return (
      oauthConfig.pkceMethod === "S256" &&
      oauthConfig.clientSecret === undefined
    );
  }
  return !requireClientSecret || oauthConfig.clientSecret !== undefined;
}

export const createCustomConnectorDefinitionFileSchema =
  customConnectorDefinitionFileSchema.refine(
    (definition) => {
      return oauthDefinitionIsValid(definition, true);
    },
    {
      message:
        'OAuth definitions require empty fields and standard OAuth app configuration (clientSecret is required for confidential clients; tokenEndpointAuthMethod "none" requires pkceMethod "S256" and no clientSecret)',
    },
  );

export const updateCustomConnectorDefinitionFileSchema =
  customConnectorDefinitionFileSchema.refine(
    (definition) => {
      return oauthDefinitionIsValid(definition, false);
    },
    {
      message:
        'OAuth definitions require empty fields and standard OAuth app configuration (tokenEndpointAuthMethod "none" requires pkceMethod "S256" and no clientSecret)',
    },
  );
