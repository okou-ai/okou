import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

import chalk from "chalk";
import { http, HttpResponse } from "msw";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

import { server } from "../../../../mocks/server";
import {
  customConnector,
  customMcpConnector,
} from "../../../__tests__/helpers/custom-connectors";
import {
  decodeIcon,
  iconFixture,
} from "../../../__tests__/helpers/custom-connector-icons";
import { customConnectorIconDataUrlSchema } from "@okouai/api-contracts/validators/custom-connector-icon";
import { createCustomConnectorCommand } from "../create";
import { customConnectorCommand } from "../index";

const CONNECTOR_ID = "33333333-3333-4333-8333-333333333333";
const THREAD_ID = "22222222-2222-4222-8222-222222222222";

function buildOkouToken(capabilities: readonly string[]): string {
  const header = Buffer.from(JSON.stringify({ alg: "HS256" })).toString(
    "base64url",
  );
  const payload = Buffer.from(
    JSON.stringify({
      userId: "user-1",
      runId: "run-1",
      orgId: "org-1",
      scope: "okou",
      capabilities,
      iat: 1,
      exp: 2,
    }),
  ).toString("base64url");
  return `vm0_sandbox_${header}.${payload}.test-signature`;
}

function manualDefinition() {
  return {
    displayName: "Acme API",
    prefixTemplates: ["https://api.acme.example/v1/"],
    fields: [
      {
        key: "secret",
        label: "API Token",
        kind: "secret",
        required: true,
        description: "API credential",
      },
    ],
    headerInjections: [
      {
        name: "Authorization",
        valueTemplate: "Bearer {{secrets.secret}}",
      },
    ],
    queryInjections: [],
    authMode: "manual",
  } as const;
}

function oauthDefinition() {
  return {
    displayName: "Acme OAuth API",
    prefixTemplates: ["https://api.acme.example/v1/"],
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
      clientId: "oauth-client-id",
      clientSecret: "oauth-client-secret",
      authorizationUrl: "https://acme.example/oauth/authorize",
      tokenUrl: "https://acme.example/oauth/token",
      tokenEndpointAuthMethod: "client_secret_post",
      pkceMethod: "S256",
      scopes: ["read", "write"],
      authorizationParams: {},
    },
  } as const;
}

function manualMcpDefinition() {
  return {
    kind: "mcp",
    displayName: "Acme MCP",
    endpoint: "https://mcp.acme.example/server",
    transport: "streamable-http",
    fields: [
      {
        key: "secret",
        label: "API Token",
        kind: "secret",
        required: true,
      },
    ],
    headerInjections: [
      {
        name: "Authorization",
        valueTemplate: "Bearer {{secrets.secret}}",
      },
    ],
    queryInjections: [],
    authMode: "manual",
  } as const;
}

describe("okou connector custom create", () => {
  const mockConsoleLog = vi.spyOn(console, "log").mockImplementation(() => {});
  let tempDir: string;

  beforeEach(() => {
    chalk.level = 0;
    createCustomConnectorCommand.setOptionValue("json", false);
    createCustomConnectorCommand.setOptionValue("icon", undefined);
    createCustomConnectorCommand.setOptionValue("callbackPrompt", undefined);
    tempDir = mkdtempSync(join(tmpdir(), "custom-connector-create-"));
    vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
    vi.stubEnv("OKOU_TOKEN", buildOkouToken(["connector:write"]));
    vi.stubEnv("OKOU_CHAT_THREAD_ID", "");
  });

  afterEach(() => {
    mockConsoleLog.mockClear();
    vi.unstubAllEnvs();
    rmSync(tempDir, { recursive: true, force: true });
  });

  function writeDefinition(value: unknown): string {
    const path = join(tempDir, "connector.json");
    writeFileSync(path, JSON.stringify(value));
    return path;
  }

  it.each(["png", "jpg", "webp"] as const)(
    "uploads a local %s icon, preserving the whole image with transparent padding",
    async (format) => {
      const mcp = format === "webp";
      const definition = mcp ? manualMcpDefinition() : manualDefinition();
      const iconPath = join(tempDir, `logo.${format}`);
      writeFileSync(iconPath, iconFixture({ format }));
      let received: unknown;
      server.use(
        http.post(
          "http://localhost:3000/api/custom-connectors",
          async ({ request }) => {
            received = await request.json();
            return HttpResponse.json(
              mcp ? customMcpConnector() : customConnector(),
              { status: 201 },
            );
          },
        ),
      );
      await customConnectorCommand.parseAsync([
        "node",
        "okou",
        "create",
        "--file",
        writeDefinition(definition),
        "--icon",
        iconPath,
      ]);
      expect(received).toMatchObject(definition);
      const { iconDataUrl } = received as { iconDataUrl: string };
      expect(
        customConnectorIconDataUrlSchema.safeParse(iconDataUrl).success,
      ).toBe(true);
      const decoded = decodeIcon(iconDataUrl);
      expect([decoded.width, decoded.height]).toEqual([256, 256]);
      const pixel = (x: number, y: number) => {
        return Array.from(
          decoded.pixels.subarray((y * 256 + x) * 4, (y * 256 + x) * 4 + 4),
        );
      };
      expect(pixel(128, 0)).toEqual([0, 0, 0, 0]);
      expect(pixel(128, 255)).toEqual([0, 0, 0, 0]);
      expect(pixel(20, 128)[0]).toBeGreaterThan(240);
      expect(pixel(235, 128)[2]).toBeGreaterThan(240);
    },
  );

  it.each([
    [1, 64, 128, "red"],
    [2, 64, 128, "blue"],
    [3, 64, 128, "blue"],
    [4, 64, 128, "red"],
    [5, 128, 64, "red"],
    [6, 128, 64, "red"],
    [7, 128, 64, "blue"],
    [8, 128, 64, "blue"],
  ] as const)(
    "respects JPEG EXIF orientation %i",
    async (orientation, x, y, color) => {
      const iconPath = join(tempDir, "rotated.jpg");
      writeFileSync(iconPath, iconFixture({ format: "jpg", orientation }));
      let iconDataUrl = "";
      server.use(
        http.post(
          "http://localhost:3000/api/custom-connectors",
          async ({ request }) => {
            const body = (await request.json()) as { iconDataUrl: string };
            iconDataUrl = body.iconDataUrl;
            return HttpResponse.json(customConnector(), { status: 201 });
          },
        ),
      );
      await customConnectorCommand.parseAsync([
        "node",
        "okou",
        "create",
        "--file",
        writeDefinition(manualDefinition()),
        "--icon",
        iconPath,
      ]);
      const decoded = decodeIcon(iconDataUrl);
      const pixel = decoded.pixels.subarray(
        (y * 256 + x) * 4,
        (y * 256 + x) * 4 + 4,
      );
      expect(pixel[color === "red" ? 0 : 2]).toBeGreaterThan(240);
      const transparent = orientation >= 5 ? 128 * 256 * 4 : 128 * 4;
      expect(decoded.pixels[transparent + 3]).toBe(0);
    },
  );

  it.each([
    [
      "oversized",
      () => {
        return Buffer.alloc(2 * 1024 * 1024 + 1);
      },
      "2 MiB",
    ],
    [
      "too small",
      () => {
        return iconFixture({ width: 31 });
      },
      "32 and 4096",
    ],
    [
      "too large",
      () => {
        return iconFixture({ width: 4097 });
      },
      "32 and 4096",
    ],
    [
      "SVG",
      () => {
        return Buffer.from(
          '<svg xmlns="http://www.w3.org/2000/svg" width="64" height="64"/>',
        );
      },
      "PNG, JPG or WebP",
    ],
    [
      "corrupt",
      () => {
        return Buffer.from("not an image");
      },
      "could not be read",
    ],
    [
      "too complex",
      () => {
        return iconFixture({ width: 256, height: 256, noise: true });
      },
      "128 KiB",
    ],
  ] as const)(
    "rejects a %s icon before creating a definition",
    async (_name, fixture, message) => {
      const iconPath = join(tempDir, "logo.png");
      writeFileSync(iconPath, fixture());
      let requests = 0;
      server.use(
        http.post("http://localhost:3000/api/custom-connectors", () => {
          requests++;
          return HttpResponse.json(customConnector(), { status: 201 });
        }),
      );
      const errors = vi.spyOn(console, "error").mockImplementation(() => {});
      const exit = vi.spyOn(process, "exit").mockImplementation(() => {
        return undefined as never;
      });
      try {
        await customConnectorCommand.parseAsync([
          "node",
          "okou",
          "create",
          "--file",
          writeDefinition(manualDefinition()),
          "--icon",
          iconPath,
        ]);
        expect(errors.mock.calls.flat().join("\n")).toContain(message);
        expect(exit).toHaveBeenCalledWith(1);
        expect(requests).toBe(0);
      } finally {
        errors.mockRestore();
        exit.mockRestore();
      }
    },
  );

  it("creates only the API connector definition with HTTP and HTTPS prefixes", async () => {
    const definition = {
      ...manualDefinition(),
      prefixTemplates: [
        "http://api.acme.example:8080/v1/",
        "https://api.acme.example/v1/",
      ],
    };
    const definitionPath = writeDefinition(definition);
    let createBody: unknown;
    const created = customConnector({
      id: CONNECTOR_ID,
      displayName: definition.displayName,
      prefixTemplates: definition.prefixTemplates,
      fields: [...definition.fields],
      headerInjections: [...definition.headerInjections],
    });
    server.use(
      http.post(
        "http://localhost:3000/api/custom-connectors",
        async ({ request }) => {
          createBody = await request.json();
          return HttpResponse.json(created, { status: 201 });
        },
      ),
    );

    await customConnectorCommand.parseAsync([
      "node",
      "okou",
      "create",
      "--file",
      definitionPath,
    ]);

    expect(createBody).toStrictEqual(definition);
    expect(createBody).not.toHaveProperty("values");
    const output = mockConsoleLog.mock.calls.flat().join("\n");
    expect(output).toContain('Custom connector "Acme API" created');
    expect(output).toContain("awaiting connection");
    expect(output).toContain(
      `Connect it at: [Connect Acme API](http://localhost:3000/connectors/_acme-search/connect)`,
    );
  });

  it("creates only an OAuth definition and leaves authorization to Connect", async () => {
    const definitionPath = writeDefinition(oauthDefinition());
    let createBody: unknown;
    let oauthStartRequests = 0;
    const created = customConnector({
      id: CONNECTOR_ID,
      displayName: "Acme OAuth API",
      authMode: "oauth",
      prefixTemplates: ["https://api.acme.example/v1/"],
      fields: [],
      headerInjections: [...oauthDefinition().headerInjections],
      oauthConfig: {
        providerAdapter: "standard",
        clientId: "oauth-client-id",
        authorizationUrl: "https://acme.example/oauth/authorize",
        tokenUrl: "https://acme.example/oauth/token",
        tokenEndpointAuthMethod: "client_secret_post",
        pkceMethod: "S256",
        scopes: ["read", "write"],
        authorizationParams: {},
      },
    });
    server.use(
      http.post(
        "http://localhost:3000/api/custom-connectors",
        async ({ request }) => {
          createBody = await request.json();
          return HttpResponse.json(created, { status: 201 });
        },
      ),
      http.post(
        `http://localhost:3000/api/custom-connectors/${CONNECTOR_ID}/oauth2/start`,
        () => {
          oauthStartRequests += 1;
          return HttpResponse.json({
            authorizationUrl: "https://acme.example/oauth/authorize",
          });
        },
      ),
    );

    await customConnectorCommand.parseAsync([
      "node",
      "okou",
      "create",
      "--file",
      definitionPath,
    ]);

    expect(createBody).toStrictEqual(oauthDefinition());
    expect(createBody).not.toHaveProperty("values");
    expect(oauthStartRequests).toBe(0);
    const output = mockConsoleLog.mock.calls.flat().join("\n");
    expect(output).toContain('Custom connector "Acme OAuth API" created');
    expect(output).toContain("Authentication: oauth");
    expect(output).toContain(
      `Connect it at: [Connect Acme OAuth API](http://localhost:3000/connectors/_acme-search/connect)`,
    );
    expect(output).not.toContain("oauth-client-secret");
  });

  it("creates a public PKCE OAuth MCP definition without a client secret", async () => {
    const publicMcpOAuth = {
      kind: "mcp",
      displayName: "Acme Public OAuth MCP",
      endpoint: "https://mcp.acme.example/mcp",
      transport: "streamable-http",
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
        clientId: "public-pkce-client",
        authorizationUrl: "https://acme.example/oauth/authorize",
        tokenUrl: "https://acme.example/oauth/token",
        tokenEndpointAuthMethod: "none",
        pkceMethod: "S256",
        scopes: ["mcp.read"],
        authorizationParams: { resource: "https://mcp.acme.example/mcp" },
      },
    } as const;
    const definitionPath = writeDefinition(publicMcpOAuth);
    let createBody: unknown;
    server.use(
      http.post(
        "http://localhost:3000/api/custom-connectors",
        async ({ request }) => {
          createBody = await request.json();
          return HttpResponse.json(
            customMcpConnector({
              id: CONNECTOR_ID,
              displayName: publicMcpOAuth.displayName,
              endpoint: publicMcpOAuth.endpoint,
              authMode: "oauth",
              fields: [],
              headerInjections: [...publicMcpOAuth.headerInjections],
              oauthConfig: {
                ...publicMcpOAuth.oauthConfig,
                scopes: [...publicMcpOAuth.oauthConfig.scopes],
                authorizationParams: {
                  ...publicMcpOAuth.oauthConfig.authorizationParams,
                },
              },
            }),
            { status: 201 },
          );
        },
      ),
    );

    await customConnectorCommand.parseAsync([
      "node",
      "okou",
      "create",
      "--file",
      definitionPath,
    ]);

    expect(createBody).toStrictEqual(publicMcpOAuth);
    expect(createBody).not.toHaveProperty("oauthConfig.clientSecret");
  });

  it.each([
    [
      "public client without PKCE S256",
      {
        tokenEndpointAuthMethod: "none" as const,
        pkceMethod: "none" as const,
      },
    ],
    [
      "public client with clientSecret",
      {
        tokenEndpointAuthMethod: "none" as const,
        pkceMethod: "S256" as const,
        clientSecret: "unexpected-secret",
      },
    ],
  ])(
    "rejects invalid %s before creating a definition",
    async (_label, oauthOverride) => {
      const { clientSecret: _omitted, ...baseOAuth } =
        oauthDefinition().oauthConfig;
      const definitionPath = writeDefinition({
        ...oauthDefinition(),
        oauthConfig: { ...baseOAuth, ...oauthOverride },
      });
      let requests = 0;
      server.use(
        http.post("http://localhost:3000/api/custom-connectors", () => {
          requests += 1;
          return HttpResponse.json(customConnector(), { status: 201 });
        }),
      );
      const mockConsoleError = vi
        .spyOn(console, "error")
        .mockImplementation(() => {});
      const mockExit = vi.spyOn(process, "exit").mockImplementation(() => {
        return undefined as never;
      });
      try {
        await customConnectorCommand.parseAsync([
          "node",
          "okou",
          "create",
          "--file",
          definitionPath,
        ]);

        expect(requests).toBe(0);
        expect(mockConsoleError.mock.calls.flat().join("\n")).toContain(
          "Invalid configuration input",
        );
        expect(mockExit).toHaveBeenCalledWith(1);
      } finally {
        mockConsoleError.mockRestore();
        mockExit.mockRestore();
      }
    },
  );

  it("requires a next step before creating a connector in Web Chat", async () => {
    vi.stubEnv("OKOU_CHAT_THREAD_ID", THREAD_ID);
    let submitted = false;
    server.use(
      http.post("http://localhost:3000/api/custom-connectors", () => {
        submitted = true;
        return HttpResponse.error();
      }),
    );
    const error = vi.spyOn(console, "error").mockImplementation(() => {});
    const exit = vi.spyOn(process, "exit").mockImplementation(() => {
      throw new Error("process.exit called");
    });
    try {
      await expect(
        customConnectorCommand.parseAsync([
          "node",
          "okou",
          "create",
          "--file",
          writeDefinition(manualMcpDefinition()),
        ]),
      ).rejects.toThrow("process.exit called");
      expect(error.mock.calls.flat().join(" ")).toContain("--callback-prompt");
      expect(submitted).toBe(false);
    } finally {
      error.mockRestore();
      exit.mockRestore();
    }
  });

  it("creates an explicit Streamable HTTP MCP definition with a connection callback", async () => {
    const definitionPath = writeDefinition(manualMcpDefinition());
    let createBody: unknown;
    vi.stubEnv("OKOU_CHAT_THREAD_ID", THREAD_ID);
    server.use(
      http.post(
        "http://localhost:3000/api/custom-connectors",
        async ({ request }) => {
          createBody = await request.json();
          return HttpResponse.json(
            {
              kind: "mcp",
              id: CONNECTOR_ID,
              slug: "_acme-mcp",
              displayName: "Acme MCP",
              endpoint: "https://mcp.acme.example/server",
              transport: "streamable-http",
              prefixTemplates: [],
              fields: [...manualMcpDefinition().fields],
              headerInjections: [...manualMcpDefinition().headerInjections],
              queryInjections: [],
              authMode: "manual",
              permissionBundleRef: null,
              storageVersion: 1,

              createdAt: "2026-01-01T00:00:00.000Z",
              updatedAt: "2026-01-01T00:00:00.000Z",
            },
            { status: 201 },
          );
        },
      ),
    );

    await customConnectorCommand.parseAsync([
      "node",
      "okou",
      "create",
      "--file",
      definitionPath,
      "--json",
      "--callback-prompt",
      "Verify MCP tools",
    ]);

    expect(createBody).toStrictEqual(manualMcpDefinition());
    const output: unknown = JSON.parse(
      mockConsoleLog.mock.calls.flat().join("\n"),
    );
    expect(output).toMatchObject({
      id: CONNECTOR_ID,
      kind: "mcp",
      connectUrl: `http://localhost:3000/connectors/_acme-mcp/connect?callbackPrompt=Verify+MCP+tools&threadId=${THREAD_ID}`,
    });
  });

  it("rejects files containing credential values", async () => {
    const definitionPath = writeDefinition({
      ...manualDefinition(),
      values: [{ key: "secret", kind: "secret", value: "plaintext-secret" }],
    });
    const mockConsoleError = vi
      .spyOn(console, "error")
      .mockImplementation(() => {});
    const mockExit = vi.spyOn(process, "exit").mockImplementation(() => {
      return undefined as never;
    });

    try {
      await customConnectorCommand.parseAsync([
        "node",
        "okou",
        "create",
        "--file",
        definitionPath,
      ]);

      expect(mockConsoleError.mock.calls.flat().join("\n")).toContain(
        "Invalid configuration input",
      );
      expect(mockConsoleError.mock.calls.flat().join("\n")).not.toContain(
        "plaintext-secret",
      );
      expect(mockExit).toHaveBeenCalledWith(1);
      expect(mockConsoleLog).not.toHaveBeenCalled();
    } finally {
      mockConsoleError.mockRestore();
      mockExit.mockRestore();
    }
  });

  it("creates a manual definition with declared secret and variable fields", async () => {
    const definition = {
      ...manualDefinition(),
      fields: [
        {
          ...manualDefinition().fields[0],
          key: "api_token",
        },
        {
          key: "account_id",
          label: "Account ID",
          kind: "variable",
          required: false,
        },
      ],
      headerInjections: [
        {
          name: "Authorization",
          valueTemplate: "Bearer {{secrets.api_token}}",
        },
      ],
      queryInjections: [
        {
          name: "account_id",
          valueTemplate: "{{variables.account_id}}",
        },
      ],
    } as const;
    const definitionPath = writeDefinition(definition);
    let createBody: unknown;
    server.use(
      http.post(
        "http://localhost:3000/api/custom-connectors",
        async ({ request }) => {
          createBody = await request.json();
          return HttpResponse.json(
            customConnector({
              id: CONNECTOR_ID,
              fields: [...definition.fields],
              headerInjections: [...definition.headerInjections],
              queryInjections: [...definition.queryInjections],
            }),
            { status: 201 },
          );
        },
      ),
    );

    await customConnectorCommand.parseAsync([
      "node",
      "okou",
      "create",
      "--file",
      definitionPath,
    ]);

    expect(createBody).toStrictEqual(definition);
  });

  it("rejects a Run without custom connector write access", async () => {
    const definitionPath = writeDefinition(manualDefinition());
    const mockConsoleError = vi
      .spyOn(console, "error")
      .mockImplementation(() => {});
    const mockExit = vi.spyOn(process, "exit").mockImplementation(() => {
      return undefined as never;
    });
    vi.stubEnv("OKOU_TOKEN", buildOkouToken(["connector:read"]));

    try {
      await customConnectorCommand.parseAsync([
        "node",
        "okou",
        "create",
        "--file",
        definitionPath,
      ]);

      expect(mockConsoleError.mock.calls.flat().join("\n")).toContain(
        "Custom connector creation is not enabled for this Run",
      );
      expect(mockExit).toHaveBeenCalledWith(1);
    } finally {
      mockConsoleError.mockRestore();
      mockExit.mockRestore();
    }
  });

  it("documents definition-only creation without requesting credentials", () => {
    let createHelp = "";
    createCustomConnectorCommand.configureOutput({
      writeOut: (value) => {
        createHelp += value;
      },
    });
    createCustomConnectorCommand.outputHelp();

    expect(createHelp).toContain("Never include an API token");
    expect(createHelp).toContain("Do not ask the user");
    expect(createHelp).toContain("for the actual API token");
    expect(createHelp).toContain("Declare every credential input");
    expect(createHelp).toContain("{{variables.account_id}}");
    expect(createHelp).toContain("Bearer {{secrets.secret}}");
    expect(createHelp).toContain('"authMode": "oauth"');
    expect(createHelp).toContain("Bearer {{oauth.access_token}}");
    expect(createHelp).toContain(
      "HTTP API prefixes accept http:// or https://",
    );
    expect(createHelp).toContain("HTTP or HTTPS");
    expect(createHelp).toContain("HTTPS endpoint for MCP");
    expect(createHelp).toContain("Never ask");
    expect(createHelp).toContain("end-user access token or refresh token");
    const guidance = createHelp.replace(/\s+/gu, " ");
    expect(guidance).toContain(
      "Members supply manual credentials or authorize OAuth in the Connect dialog",
    );
    expect(guidance).toContain(
      "okou connector account list <selector> --json to inspect Chat allowance",
    );

    let customHelp = "";
    customConnectorCommand.configureOutput({
      writeOut: (value) => {
        customHelp += value;
      },
    });
    customConnectorCommand.outputHelp();
    expect(customHelp).toContain("okou connector custom create -h");
    expect(
      customConnectorCommand.commands.map((command) => {
        return command.name();
      }),
    ).toStrictEqual([
      "create",
      "update",
      "share",
      "show",
      "delete",
      "list",
      "status",
    ]);
  });
});
