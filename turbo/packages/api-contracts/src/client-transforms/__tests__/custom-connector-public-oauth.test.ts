import { fileURLToPath } from "node:url";
import { beforeAll, describe, expect, it } from "vitest";
import { fromJSONSchema, type core } from "zod";

import type { CustomConnectorResponse } from "../../contracts/custom-connectors";
import {
  readRuntimeApiSchemaDocument,
  type RuntimeApiSchemaDocument,
} from "../../runtime-api-schema/schema";
import {
  customConnectorGetPublicOAuthIosTransforms,
  customConnectorListPublicOAuthIosTransforms,
  customConnectorOAuthStartPublicOAuthIosTransforms,
  customConnectorValuesSetPublicOAuthIosTransforms,
} from "../custom-connector-public-oauth";
import { iosResponseTransforms } from "../ios";
import { selectClientResponseTransforms } from "../select";
import type { ClientResponseTransform } from "../types";

const connectorId = "11111111-1111-4111-8111-111111111111";
const connectionId = "22222222-2222-4222-8222-222222222222";
const attemptId = "33333333-3333-4333-8333-333333333333";

const publicOAuthMcpConnector = {
  id: connectorId,
  slug: "_public-pkce-mcp",
  displayName: "Public PKCE MCP",
  kind: "mcp",
  endpoint: "https://mcp.example.com/server",
  transport: "streamable-http",
  prefixTemplates: [],
  fields: [],
  headerInjections: [
    {
      name: "Authorization",
      valueTemplate: "Bearer {{oauth.access_token}}",
    },
  ],
  queryInjections: [],
  authMode: "oauth",
  oauthConfig: {
    providerAdapter: "standard",
    clientId: "public-mcp-client",
    authorizationUrl: "https://auth.example.com/authorize",
    tokenUrl: "https://auth.example.com/token",
    tokenEndpointAuthMethod: "none",
    pkceMethod: "S256",
    scopes: ["mcp.read"],
    authorizationParams: { resource: "https://mcp.example.com/server" },
  },
  storageVersion: 1,
  createdAt: "2026-12-18T00:00:00.000Z",
  updatedAt: "2026-12-18T00:00:00.000Z",
} satisfies CustomConnectorResponse;

const compatiblePublicOAuthMcpConnector = {
  ...publicOAuthMcpConnector,
  oauthConfig: {
    ...publicOAuthMcpConnector.oauthConfig,
    tokenEndpointAuthMethod: "client_secret_post",
  },
} satisfies CustomConnectorResponse;

const confidentialOAuthHttpConnector = {
  id: "44444444-4444-4444-8444-444444444444",
  slug: "_confidential-http",
  displayName: "Confidential HTTP",
  kind: "http",
  prefixTemplates: ["https://api.example.com/v1/"],
  fields: [],
  headerInjections: [
    {
      name: "Authorization",
      valueTemplate: "Bearer {{oauth.access_token}}",
    },
  ],
  queryInjections: [],
  authMode: "oauth",
  oauthConfig: {
    providerAdapter: "standard",
    clientId: "confidential-client",
    authorizationUrl: "https://auth.example.com/authorize",
    tokenUrl: "https://auth.example.com/token",
    tokenEndpointAuthMethod: "client_secret_basic",
    pkceMethod: "none",
    scopes: ["read"],
    authorizationParams: {},
  },
  storageVersion: 1,
  createdAt: "2026-12-18T00:00:00.000Z",
  updatedAt: "2026-12-18T00:00:00.000Z",
} satisfies CustomConnectorResponse;

let production: RuntimeApiSchemaDocument;

beforeAll(async () => {
  production = await readRuntimeApiSchemaDocument(
    fileURLToPath(
      new URL(
        "./fixtures/custom-connector-public-oauth-production.json.gz",
        import.meta.url,
      ),
    ),
  );
});

function previousResponseSchema(transform: ClientResponseTransform) {
  const response = production.routes.find((route) => {
    return (
      route.owner === transform.client &&
      route.method === transform.method &&
      route.path === transform.path
    );
  })?.responses[String(transform.status)];
  if (response?.kind !== "json-schema") {
    throw new Error(
      `Missing production ${transform.client} schema for ${transform.method} ${transform.path}`,
    );
  }
  return fromJSONSchema(response.schema as core.JSONSchema.JSONSchema);
}

const routeCases = [
  {
    name: "list custom connectors",
    transforms: customConnectorListPublicOAuthIosTransforms,
    current: {
      connectors: [publicOAuthMcpConnector, confidentialOAuthHttpConnector],
    },
    expected: {
      connectors: [
        compatiblePublicOAuthMcpConnector,
        confidentialOAuthHttpConnector,
      ],
    },
  },
  {
    name: "get custom connector",
    transforms: customConnectorGetPublicOAuthIosTransforms,
    current: publicOAuthMcpConnector,
    expected: compatiblePublicOAuthMcpConnector,
  },
  {
    name: "start custom connector oauth2 connected response",
    transforms: customConnectorOAuthStartPublicOAuthIosTransforms,
    current: {
      result: "connected" as const,
      connector: publicOAuthMcpConnector,
      connectionId,
    },
    expected: {
      result: "connected" as const,
      connector: compatiblePublicOAuthMcpConnector,
      connectionId,
    },
  },
  {
    name: "set custom connector values response",
    transforms: customConnectorValuesSetPublicOAuthIosTransforms,
    current: {
      ...publicOAuthMcpConnector,
      connectionId,
    },
    expected: {
      ...compatiblePublicOAuthMcpConnector,
      connectionId,
    },
  },
] as const;

describe("custom connector public OAuth compatibility for iOS", () => {
  it.each(routeCases)(
    "transforms $name to satisfy the production iOS schema without mutating input",
    ({ transforms, current, expected }) => {
      const original = structuredClone(current);
      const transform = transforms[0];
      if (!transform) {
        throw new Error("Expected iOS compatibility transform");
      }
      const selected = selectClientResponseTransforms({
        transforms: iosResponseTransforms,
        client: "iOS",
        version: "0.73.0",
        method: transform.method,
        path: transform.path,
        status: transform.status,
      });
      expect(selected).toStrictEqual(transforms);

      const previousSchema = previousResponseSchema(transform);
      expect(previousSchema.safeParse(current).success).toBe(false);

      const transformed = selected.reduce<unknown>((body, entry) => {
        return entry.transform(body);
      }, current);
      expect(previousSchema.parse(transformed)).toStrictEqual(expected);
      expect(current).toStrictEqual(original);
    },
  );

  it("leaves authorization redirect start responses and confidential connectors unchanged", () => {
    const startTransform = customConnectorOAuthStartPublicOAuthIosTransforms[0];
    const getTransform = customConnectorGetPublicOAuthIosTransforms[0];
    if (!startTransform || !getTransform) {
      throw new Error("Expected iOS compatibility transforms");
    }

    const authorizationBody = {
      result: "authorization" as const,
      authorizationUrl: "https://auth.example.com/authorize?state=abc",
      oauthAttemptId: attemptId,
    };
    expect(
      previousResponseSchema(startTransform).parse(
        startTransform.transform(authorizationBody),
      ),
    ).toStrictEqual(authorizationBody);

    expect(
      previousResponseSchema(getTransform).parse(
        getTransform.transform(confidentialOAuthHttpConnector),
      ),
    ).toStrictEqual(confidentialOAuthHttpConnector);
  });
});
