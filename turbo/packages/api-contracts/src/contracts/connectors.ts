import { connectorOAuthBindingRequestSchema } from "./connector-oauth-completion";
import { contentBundleDownloadSchema } from "./content-bundle";
import { customConnectorSlugSchema } from "../validators/custom-connectors";
import {
  array,
  boolean,
  coerce,
  number,
  enum as zEnum,
  literal,
  object,
  record,
  string,
  uuid,
  type infer as zInfer,
} from "zod";

import {
  builtinConnectorAutomaticResponseSchema,
  connectorNativeCallbackSchema,
  connectorNativePlatformSchema,
} from "../validators/connectors";
import { authHeadersSchema, initContract } from "./base";
import {
  connectorAuthMethodIdSchema,
  connectorSlugSchema,
} from "./connector-identity";
import { apiErrorSchema } from "./errors";
import { connectorAccountMutationIntentSchema } from "./connector-accounts";
import { connectorOauthCallbackResultSchema } from "./connectors-slug-callback";
import {
  builtinConnectorOauthDeviceAuthSessionPollRequestSchema,
  builtinConnectorOauthDeviceAuthSessionPollResponseSchema,
  builtinConnectorOauthDeviceAuthSessionStartResponseSchema,
  builtinConnectorExternalCodeSessionCompleteRequestSchema,
  builtinConnectorExternalCodeSessionCompleteResponseSchema,
  builtinConnectorExternalCodeSessionStartResponseSchema,
  builtinConnectorOauthStartResponseSchema,
  connectorCompletedOperationResponseSchema,
  builtinConnectorListResponseSchema,
} from "./connector-schemas";

export { builtinConnectorAutomaticResponseSchema } from "../validators/connectors";

const c = initContract();

/**
 * Contract for GET /api/connectors
 */
export const builtinConnectorsMainContract = c.router({
  list: {
    method: "GET",
    path: "/api/connectors",
    headers: authHeadersSchema,
    responses: {
      200: builtinConnectorListResponseSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "List the current user's connector connections",
  },
});

export const builtinConnectorOauthStartContract = c.router({
  start: {
    method: "POST",
    path: "/api/connectors/:connectorSlug/oauth/start",
    headers: authHeadersSchema,
    pathParams: object({ connectorSlug: connectorSlugSchema }),
    body: object({
      authMethod: connectorAuthMethodIdSchema,
      callbackTarget: literal("app").optional(),
      nativeCallback: connectorNativeCallbackSchema.optional(),
      nativeAppAuthorization: connectorNativePlatformSchema.optional(),
      nativeAppClientId: string().optional(),
      account: connectorAccountMutationIntentSchema,
      completion: connectorOAuthBindingRequestSchema.optional(),
    }),
    responses: {
      200: builtinConnectorOauthStartResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      409: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Create connector OAuth authorization URL",
  },
});

export const builtinConnectorAutomaticContract = c.router({
  start: {
    method: "POST",
    path: "/api/connectors/:connectorSlug/automatic/start",
    headers: authHeadersSchema,
    pathParams: object({ connectorSlug: connectorSlugSchema }),
    body: object({
      authMethod: connectorAuthMethodIdSchema,
      account: connectorAccountMutationIntentSchema,
      nativeCallback: connectorNativeCallbackSchema.optional(),
      completion: connectorOAuthBindingRequestSchema.optional(),
    }),
    responses: {
      200: builtinConnectorAutomaticResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      409: apiErrorSchema,
      500: apiErrorSchema,
      503: apiErrorSchema,
    },
    summary: "Discover and connect builtin MCP authentication",
  },
  callback: {
    method: "GET",
    path: "/api/connectors/automatic/callback",
    query: object({
      state: string().optional(),
      code: string().optional(),
      error: string().optional(),
      error_description: string().optional(),
      iss: string().optional(),
      responseMode: literal("json").optional(),
    }),
    responses: {
      200: connectorOauthCallbackResultSchema,
      307: c.noBody(),
    },
    summary: "Complete builtin MCP automatic authorization",
  },
});

export const builtinConnectorOpenIdStartContract = c.router({
  start: {
    method: "POST",
    path: "/api/connectors/:connectorSlug/openid/start",
    headers: authHeadersSchema,
    pathParams: object({ connectorSlug: connectorSlugSchema }),
    body: object({
      authMethod: connectorAuthMethodIdSchema,
      account: connectorAccountMutationIntentSchema,
      nativeCallback: connectorNativeCallbackSchema.optional(),
      completion: connectorOAuthBindingRequestSchema.optional(),
    }),
    responses: {
      200: builtinConnectorOauthStartResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      409: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Create connector OpenID handoff and authorization URL",
  },
});

export const builtinConnectorManualGrantContract = c.router({
  connect: {
    method: "POST",
    path: "/api/connectors/:connectorSlug/manual-grant",
    headers: authHeadersSchema,
    pathParams: object({ connectorSlug: connectorSlugSchema }),
    body: object({
      authMethod: connectorAuthMethodIdSchema,
      account: connectorAccountMutationIntentSchema,
      values: record(string(), string()),
    }),
    responses: {
      200: connectorCompletedOperationResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      409: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Connect a connector with a manual grant",
  },
});

export const builtinConnectorNoAuthGrantContract = c.router({
  connect: {
    method: "POST",
    path: "/api/connectors/:connectorSlug/no-auth",
    headers: authHeadersSchema,
    pathParams: object({ connectorSlug: connectorSlugSchema }),
    body: object({
      authMethod: connectorAuthMethodIdSchema,
      account: connectorAccountMutationIntentSchema,
    }),
    responses: {
      200: connectorCompletedOperationResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      409: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Enable a connector with a no-auth grant",
  },
});

export const builtinConnectorOauthDeviceAuthSessionContract = c.router({
  create: {
    method: "POST",
    path: "/api/connectors/:connectorSlug/oauth/device/sessions",
    headers: authHeadersSchema,
    pathParams: object({ connectorSlug: connectorSlugSchema }),
    body: object({
      authMethod: connectorAuthMethodIdSchema,
      account: connectorAccountMutationIntentSchema,
      options: record(string(), string()).optional(),
    }),
    responses: {
      200: builtinConnectorOauthDeviceAuthSessionStartResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      409: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Create connector OAuth device authorization session",
  },
  poll: {
    method: "POST",
    path: "/api/connectors/:connectorSlug/oauth/device/sessions/:sessionId/poll",
    headers: authHeadersSchema,
    pathParams: object({
      connectorSlug: connectorSlugSchema,
      sessionId: uuid(),
    }),
    body: builtinConnectorOauthDeviceAuthSessionPollRequestSchema,
    responses: {
      200: builtinConnectorOauthDeviceAuthSessionPollResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Poll connector OAuth device authorization session",
  },
});

export const builtinConnectorExternalCodeSessionContract = c.router({
  create: {
    method: "POST",
    path: "/api/connectors/:connectorSlug/external-code/sessions",
    headers: authHeadersSchema,
    pathParams: object({ connectorSlug: connectorSlugSchema }),
    body: object({
      authMethod: connectorAuthMethodIdSchema,
      account: connectorAccountMutationIntentSchema,
    }),
    responses: {
      200: builtinConnectorExternalCodeSessionStartResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      409: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Create connector external-code authorization session",
  },
  complete: {
    method: "POST",
    path: "/api/connectors/:connectorSlug/external-code/sessions/:sessionId/complete",
    headers: authHeadersSchema,
    pathParams: object({
      connectorSlug: connectorSlugSchema,
      sessionId: uuid(),
    }),
    body: builtinConnectorExternalCodeSessionCompleteRequestSchema,
    responses: {
      200: builtinConnectorExternalCodeSessionCompleteResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      409: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Complete connector external-code authorization session",
  },
});

export const connectorSkillSlugSchema = connectorSlugSchema.or(
  customConnectorSlugSchema,
);

export const connectorSkillContract = c.router({
  download: {
    method: "GET",
    path: "/api/connectors/skill",
    headers: authHeadersSchema,
    query: object({ slug: connectorSkillSlugSchema }).strict(),
    responses: {
      200: contentBundleDownloadSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary:
      "Download the current skill for a connected account in this workspace",
  },
});

export const CONNECTOR_SEARCH_LIMIT = 100;
const builtinConnectorSearchItemSchema = object({
  slug: connectorSkillSlugSchema,
  score: number().int().nonnegative(),
  skillAvailable: boolean(),
  custom: object({
    id: uuid(),
    kind: zEnum(["http", "mcp"]),
    integrationManaged: boolean(),
  }).optional(),
  label: string(),
  description: string(),
  authMethods: array(connectorAuthMethodIdSchema),
});

const builtinConnectorSearchResponseSchema = object({
  connectors: array(builtinConnectorSearchItemSchema),
  total: number().int().nonnegative(),
  // Retain the Gmail hint for older clients during the Workspace rollout.
  gmailMcpOnly: literal(true).optional(),
  driveMcpOnly: literal(true).optional(),
  slidesMcpOnly: literal(true).optional(),
  docsMcpOnly: literal(true).optional(),
  sheetsMcpOnly: literal(true).optional(),
  calendarMcpOnly: literal(true).optional(),
  contactsMcpOnly: literal(true).optional(),
});

export type BuiltinConnectorSearchItem = zInfer<
  typeof builtinConnectorSearchItemSchema
>;
export type BuiltinConnectorSearchResponse = zInfer<
  typeof builtinConnectorSearchResponseSchema
>;

/**
 * Contract for GET /api/connectors/search
 * Returns featured connectors or ranked matches. Workspace definitions are opt-in.
 */
export const builtinConnectorsSearchContract = c.router({
  search: {
    method: "GET",
    path: "/api/connectors/search",
    headers: authHeadersSchema,
    query: object({
      keyword: string().optional(),
      limit: coerce
        .number()
        .int()
        .positive()
        .max(CONNECTOR_SEARCH_LIMIT)
        .optional(),
      includeCustom: literal("true").optional(),
    }),
    responses: {
      200: builtinConnectorSearchResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      503: apiErrorSchema,
    },
    summary:
      "Search visible connectors by name, description, category, or tags",
  },
});

export type BuiltinConnectorsMainContract =
  typeof builtinConnectorsMainContract;
export type BuiltinConnectorManualGrantContract =
  typeof builtinConnectorManualGrantContract;
export type BuiltinConnectorNoAuthGrantContract =
  typeof builtinConnectorNoAuthGrantContract;
export type BuiltinConnectorOauthDeviceAuthSessionContract =
  typeof builtinConnectorOauthDeviceAuthSessionContract;
export type BuiltinConnectorExternalCodeSessionContract =
  typeof builtinConnectorExternalCodeSessionContract;
export type BuiltinConnectorsSearchContract =
  typeof builtinConnectorsSearchContract;
