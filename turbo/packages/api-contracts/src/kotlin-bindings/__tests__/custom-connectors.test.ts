import {
  customConnectorListResponseSchema,
  customConnectorResponseSchema,
  setCustomConnectorValuesResponseSchema,
  startCustomConnectorOAuth2ResponseSchema,
} from "../../validators/custom-connectors";
import { androidRouteBindings } from "../../runtime-api-schema/android-routes";
import { kotlinTypeBindings } from "../bindings";
import {
  generatedKotlinCommonRelativeDirectory,
  generatedKotlinConnectorsRelativeDirectory,
  generatedKotlinRelativeDirectory,
  renderKotlinProductionFiles,
} from "../generate";

const VALID_ICON_PNG_DATA_URL =
  "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAQAAAAEACAYAAABccqhmAAACYklEQVR42u3UMQEAAAQAQems+geQgwIauOEK/PBR2QP8FCKAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYABgACKAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYABgACKAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYABgAEKAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYABgAIABAAYAGABgAIABAAYAGABgAIABAAYAGABgAIABAAYAGABgAIABAAYAGABgAIABAAYAGABgAIABAAYAGABgAIABAAYAGABgAIABAAYAGABgAGAAgAEABgAYAGAAgAEABgAYAGAAgAEABgAYAGAAgAEABgAYAGAAgAEABgAYAGAAgAEABgAYAGAAgAEABgAYAGAAgAEABgAYAGAAgAEABgAYAGAAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYACAAQAGABgAYADAZQFSnyUYBkQwewAAAABJRU5ErkJggg==";

const BASE_CONNECTOR = {
  id: "10000000-0000-4000-8000-000000000010",
  slug: "_custom-demo",
  displayName: "Custom Demo",
  iconDataUrl: VALID_ICON_PNG_DATA_URL,
  fields: [
    {
      key: "api_key",
      label: "API Key",
      kind: "secret",
      required: true,
      description: "Service key",
    },
    {
      key: "region",
      label: "Region",
      kind: "variable",
      required: false,
    },
  ],
  headerInjections: [
    { name: "Authorization", valueTemplate: "Bearer {{api_key}}" },
  ],
  queryInjections: [],
  permissionBundleRef: null,
  skillMarkdown: null,
  storageVersion: 1,
  createdAt: "2026-12-14T00:00:00.000Z",
  updatedAt: "2026-12-14T00:00:00.000Z",
};

const OAUTH_CONFIG_BASE = {
  clientId: "client-id",
  authorizationUrl: "https://provider.example/oauth/authorize",
  tokenUrl: "https://provider.example/oauth/token",
  tokenEndpointAuthMethod: "client_secret_post",
  pkceMethod: "S256",
  scopes: ["read"],
  authorizationParams: {},
};

const ALL_CANONICAL_CONNECTOR_VARIANTS = [
  {
    ...BASE_CONNECTOR,
    kind: "http",
    prefixTemplates: ["https://api.example.com"],
    headerInjections: [],
    fields: [
      { key: "region", label: "Region", kind: "variable", required: false },
    ],
    authMode: "none",
  },
  {
    ...BASE_CONNECTOR,
    kind: "http",
    prefixTemplates: ["https://api.example.com"],
    access: { mode: "editor", owner: true },
    authMode: "manual",
  },
  {
    ...BASE_CONNECTOR,
    kind: "http",
    prefixTemplates: ["https://api.example.com"],
    authMode: "oauth",
    oauthConfig: { ...OAUTH_CONFIG_BASE, providerAdapter: "standard" },
  },
  {
    ...BASE_CONNECTOR,
    kind: "http",
    prefixTemplates: ["https://open.feishu.cn"],
    authMode: "oauth",
    oauthConfig: { ...OAUTH_CONFIG_BASE, providerAdapter: "feishu" },
    connected: true,
    connectedAccountId: "20000000-0000-4000-8000-000000000010",
    connectedAccountUpdatedAt: "2026-12-14T00:00:00.000Z",
    missingRequiredFields: [],
    configuredFieldKeys: ["api_key"],
  },
  {
    ...BASE_CONNECTOR,
    kind: "mcp",
    endpoint: "https://mcp.example.com/sse",
    transport: "streamable-http",
    prefixTemplates: [],
    headerInjections: [],
    fields: [],
    authMode: "none",
  },
  {
    ...BASE_CONNECTOR,
    kind: "mcp",
    endpoint: "https://mcp.example.com/sse",
    transport: "streamable-http",
    prefixTemplates: [],
    authMode: "manual",
  },
  {
    ...BASE_CONNECTOR,
    kind: "mcp",
    endpoint: "https://mcp.example.com/sse",
    transport: "streamable-http",
    prefixTemplates: [],
    authMode: "oauth",
    oauthConfig: { ...OAUTH_CONFIG_BASE, providerAdapter: "standard" },
  },
  {
    ...BASE_CONNECTOR,
    kind: "mcp",
    endpoint: "https://mcp.example.com/sse",
    transport: "streamable-http",
    prefixTemplates: [],
    authMode: "oauth",
    oauthConfig: { ...OAUTH_CONFIG_BASE, providerAdapter: "feishu" },
    connected: false,
    missingRequiredFields: ["api_key"],
    configuredFieldKeys: [],
  },
  {
    ...BASE_CONNECTOR,
    kind: "mcp",
    endpoint: "https://mcp.example.com/sse",
    transport: "streamable-http",
    prefixTemplates: [],
    access: { mode: "viewer", owner: false },
    headerInjections: [],
    fields: [],
    iconDataUrl: null,
    authMode: "automatic",
  },
  {
    ...BASE_CONNECTOR,
    kind: "http",
    prefixTemplates: ["https://graph.microsoft.com/v1.0/shares/"],
    authMode: "oauth",
    oauthConfig: { ...OAUTH_CONFIG_BASE, providerAdapter: "teams" },
    connected: true,
    connectedAccountId: "20000000-0000-4000-8000-000000000011",
    missingRequiredFields: [],
    configuredFieldKeys: [],
  },
];

function readSchemaFor(name: string) {
  const binding = kotlinTypeBindings.find((entry) => {
    return entry.name === name;
  });
  expect(binding?.readSchema).toBeDefined();
  return binding!.readSchema!;
}

describe("custom connector Kotlin bindings", () => {
  it("parses all canonical HTTP/MCP, authMode, and managed variants through readSchema", () => {
    const payload = { connectors: ALL_CANONICAL_CONNECTOR_VARIANTS };
    const canonical = customConnectorListResponseSchema.parse(payload);
    const projected = readSchemaFor("CustomConnectors").parse(canonical) as {
      connectors: Array<{
        kind: string;
        endpoint?: string;
        prefixTemplates: string[];
        access?: { mode: string; owner: boolean };
        headerInjections: Array<{ name: string; valueTemplate: string }>;
        queryInjections: Array<{ name: string; valueTemplate: string }>;
        authMode: string;
        oauthConfig?: {
          providerAdapter: string;
          clientId: string;
          authorizationUrl: string;
          tokenUrl: string;
          tokenEndpointAuthMethod: string;
          pkceMethod: string;
          scopes: string[];
          authorizationParams: Record<string, string>;
        };
        connected?: boolean;
      }>;
    };
    expect(projected.connectors).toHaveLength(
      ALL_CANONICAL_CONNECTOR_VARIANTS.length,
    );
    expect(
      projected.connectors.filter((c) => {
        return c.oauthConfig?.providerAdapter === "feishu";
      }),
    ).toHaveLength(2);
    expect(projected.connectors).toContainEqual(
      expect.objectContaining({
        connected: true,
        oauthConfig: expect.objectContaining({ providerAdapter: "teams" }),
      }),
    );
    expect(projected.connectors[1]?.kind).toBe("http");
    expect(projected.connectors[1]).toHaveProperty(
      "updatedAt",
      BASE_CONNECTOR.updatedAt,
    );
    expect(projected.connectors[1]?.prefixTemplates).toEqual([
      "https://api.example.com",
    ]);
    expect(projected.connectors[1]?.access).toEqual({
      mode: "editor",
      owner: true,
    });
    expect(projected.connectors[1]?.headerInjections).toEqual([
      { name: "Authorization", valueTemplate: "Bearer {{api_key}}" },
    ]);
    expect(projected.connectors[1]?.queryInjections).toEqual([]);
    expect(projected.connectors[2]?.oauthConfig).toEqual({
      ...OAUTH_CONFIG_BASE,
      providerAdapter: "standard",
    });
    expect(projected.connectors[3]?.connected).toBe(true);
    expect(projected.connectors[7]?.connected).toBe(false);
    expect(projected.connectors[8]?.kind).toBe("mcp");
    expect(projected.connectors[8]?.endpoint).toBe(
      "https://mcp.example.com/sse",
    );
    expect(projected.connectors[8]?.access).toEqual({
      mode: "viewer",
      owner: false,
    });

    const singleCanonical = customConnectorResponseSchema.parse(
      ALL_CANONICAL_CONNECTOR_VARIANTS[1],
    );
    const singleProjected = readSchemaFor("CustomConnector").parse(
      singleCanonical,
    ) as { kind: string; access?: { mode: string; owner: boolean } };
    expect(singleProjected.kind).toBe("http");
    expect(singleProjected).toHaveProperty(
      "updatedAt",
      BASE_CONNECTOR.updatedAt,
    );
    expect(singleProjected.access).toEqual({ mode: "editor", owner: true });
  });

  it("projects both authorization and connected OAuth start variants and values responses", () => {
    const oauthStartRead = readSchemaFor("CustomConnectorOauthStart");
    const authPayload = startCustomConnectorOAuth2ResponseSchema.parse({
      result: "authorization",
      authorizationUrl: "https://provider.example/authorize?state=abc",
      oauthAttemptId: "30000000-0000-4000-8000-000000000001",
      nativeCallbackUrl: "https://app.okou.ai/native/callback",
    });
    expect(oauthStartRead.parse(authPayload)).toEqual({
      result: "authorization",
      authorizationUrl: "https://provider.example/authorize?state=abc",
      oauthAttemptId: "30000000-0000-4000-8000-000000000001",
    });

    const connectedPayload = startCustomConnectorOAuth2ResponseSchema.parse({
      result: "connected",
      connector: ALL_CANONICAL_CONNECTOR_VARIANTS[8],
      connectionId: "40000000-0000-4000-8000-000000000001",
    });
    const projectedConnected = oauthStartRead.parse(connectedPayload) as {
      result: string;
      connectionId: string;
      connector: { authMode: string };
    };
    expect(projectedConnected.result).toBe("connected");
    expect(projectedConnected.connectionId).toBe(
      "40000000-0000-4000-8000-000000000001",
    );
    expect(projectedConnected.connector.authMode).toBe("automatic");

    const valuesPayload = setCustomConnectorValuesResponseSchema.parse({
      ...ALL_CANONICAL_CONNECTOR_VARIANTS[1],
      connectionId: "40000000-0000-4000-8000-000000000002",
    });
    const projectedValues = readSchemaFor("CustomConnectorValues").parse(
      valuesPayload,
    ) as { connectionId: string; authMode: string };
    expect(projectedValues.connectionId).toBe(
      "40000000-0000-4000-8000-000000000002",
    );
    expect(projectedValues.authMode).toBe("manual");
  });

  it("emits the optional native callback header and registers all eight routes in ConnectorsApi and androidRoutes", () => {
    const production = renderKotlinProductionFiles();
    const apiSource = production.get(
      `${generatedKotlinConnectorsRelativeDirectory}/ConnectorsApi.kt`,
    )!;
    const modelsSource = production.get(
      `${generatedKotlinConnectorsRelativeDirectory}/ConnectorsModels.kt`,
    )!;
    const coreApiSource = production.get(
      `${generatedKotlinRelativeDirectory}/CanonicalApi.kt`,
    )!;
    const headersSource = production.get(
      `${generatedKotlinCommonRelativeDirectory}/ApiHeaders.kt`,
    )!;
    expect(apiSource).toContain('@GET("/api/custom-connectors")');
    expect(apiSource).toContain('@POST("/api/custom-connectors")');
    expect(apiSource).toContain('@GET("/api/custom-connectors/{id}")');
    expect(apiSource).toContain('@PUT("/api/custom-connectors/{id}")');
    expect(apiSource).toContain('@PUT("/api/custom-connectors/{id}/access")');
    expect(apiSource).toContain('@DELETE("/api/custom-connectors/{id}")');
    expect(apiSource).toContain(
      '@POST("/api/custom-connectors/{id}/oauth2/start")',
    );
    expect(apiSource).toContain('@PUT("/api/custom-connectors/{id}/values")');
    expect(apiSource).toContain(
      '@Header("x-okou-native-connector-callback") `headerXOkouNativeConnectorCallback`: String? = null',
    );
    expect(modelsSource).toContain("class CustomConnectorShareRequest(");
    expect(modelsSource).toContain(
      "sealed interface CustomConnectorCreateRequest",
    );
    expect(modelsSource).toContain(
      "sealed interface CustomConnectorUpdateRequest",
    );
    expect(modelsSource).toContain(
      "data class CustomConnectorOauthConfigInput(",
    );
    expect(modelsSource).toContain("data class CustomConnectorQueryInjection(");
    expect(headersSource).toContain(
      'const val NATIVE_CONNECTOR_CALLBACK_ANDROID = "android-https"',
    );
    expect(coreApiSource).not.toContain("/api/custom-connectors");

    const routeKeys = new Set(
      androidRouteBindings.map((entry) => {
        return `${entry.route.method} ${entry.route.path}`;
      }),
    );
    expect(routeKeys.has("GET /api/custom-connectors")).toBe(true);
    expect(routeKeys.has("POST /api/custom-connectors")).toBe(true);
    expect(routeKeys.has("GET /api/custom-connectors/:id")).toBe(true);
    expect(routeKeys.has("PUT /api/custom-connectors/:id")).toBe(true);
    expect(routeKeys.has("PUT /api/custom-connectors/:id/access")).toBe(true);
    expect(routeKeys.has("DELETE /api/custom-connectors/:id")).toBe(true);
    expect(routeKeys.has("POST /api/custom-connectors/:id/oauth2/start")).toBe(
      true,
    );
    expect(routeKeys.has("PUT /api/custom-connectors/:id/values")).toBe(true);
  });
});
