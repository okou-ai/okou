import { capturedRunToken } from "../../../../test/fixtures/captured-run-token";
import chalk from "chalk";
import { http, HttpResponse } from "msw";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import type { CustomConnectorMcpResponse } from "@okouai/api-contracts/contracts/custom-connectors";

import { server } from "../../../../mocks/server";
import {
  customConnector,
  customMcpConnector,
  managedCustomConnector,
  stubCustomConnectors,
} from "../../../__tests__/helpers/custom-connectors";
import { customConnectorCommand } from "../index";
import { stubRunConnectorAccountInventory } from "../../../__tests__/helpers/run-connector-accounts";
import {
  connectorAccount,
  stubConnectorAccounts,
  stubConnectedConnectors,
} from "../../../__tests__/helpers/connector-accounts";

const CONNECTOR_ID = "33333333-3333-4333-8333-333333333333";
const OTHER_CONNECTOR_ID = "44444444-4444-4444-8444-444444444444";

describe("okou connector custom readers", () => {
  const consoleLog = vi.spyOn(console, "log").mockImplementation(() => {});

  beforeEach(() => {
    chalk.level = 0;
    vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
    vi.stubEnv("OKOU_TOKEN", "test-token");
    server.use(stubConnectorAccounts([]), stubConnectedConnectors());
    for (const command of customConnectorCommand.commands) {
      command.setOptionValue("json", false);
    }
  });

  afterEach(() => {
    consoleLog.mockClear();
    vi.unstubAllEnvs();
    process.exitCode = undefined;
  });

  it("saves workspace edit access without sending the definition", async () => {
    const connector = {
      ...customConnector({}),
      access: { owner: true, mode: "private" },
    };
    const path = "http://localhost:3000/api/custom-connectors/" + connector.id;
    const writes: unknown[] = [];
    server.use(
      http.get(path, () => {
        return HttpResponse.json(connector);
      }),
      http.put(path + "/access", async ({ request }) => {
        writes.push(await request.json());
        return new HttpResponse(null, { status: 204 });
      }),
    );
    await customConnectorCommand.parseAsync([
      "node",
      "okou",
      "share",
      connector.id,
      "--access",
      "editor",
      "--json",
    ]);
    expect(writes).toEqual([{ mode: "editor" }]);
    expect(consoleLog).toHaveBeenCalledWith(
      JSON.stringify({
        id: connector.id,
        access: { mode: "editor", owner: true },
      }),
    );
  });

  it("reports saved-account membership and Chat allowance inside a Run", async () => {
    const connector = customConnector({});
    const mcp = customMcpConnector();
    const managed = managedCustomConnector("teams");
    vi.stubEnv("OKOU_TOKEN", capturedRunToken());
    server.use(
      stubConnectedConnectors([], [connector, managed, mcp]),
      stubCustomConnectors([connector, managed, mcp]),
      stubRunConnectorAccountInventory({
        accounts: [
          {
            target: { kind: "custom", customConnectorId: connector.id },
            connectionId: "55555555-5555-4555-8555-555555555555",
            displayName: "Allowed custom account",
            enabled: true,
            isCurrent: true,
            isDefault: true,
          },
          {
            target: { kind: "custom", customConnectorId: mcp.id },
            connectionId: "66666666-6666-4666-8666-666666666666",
            displayName: "Saved MCP account",
            enabled: false,
            isCurrent: false,
            isDefault: true,
          },
        ],
      }),
    );
    chalk.level = 3;
    await customConnectorCommand.parseAsync(["node", "okou", "list", "--json"]);
    const output = consoleLog.mock.calls.flat().join("\n");
    const json: unknown = JSON.parse(output);
    expect(json).toMatchObject({
      context: "current",
      connectors: [
        {
          kind: "http",
          connectorType: "custom-http",
          target: { kind: "custom", customConnectorId: connector.id },
          hasSavedAccounts: true,
          allowedInChat: true,
        },
        {
          slug: managed.slug,
          target: { kind: "custom", customConnectorId: managed.id },
          integrationManaged: true,
          hasSavedAccounts: true,
          allowedInChat: false,
        },
        {
          kind: "mcp",
          connectorType: "custom-mcp",
          target: { kind: "custom", customConnectorId: mcp.id },
          hasSavedAccounts: true,
          allowedInChat: false,
        },
      ],
    });
    expect(consoleLog).toHaveBeenCalledTimes(1);
    expect(output).not.toContain("\u001b[");
  });

  it("returns an empty org inventory as JSON", async () => {
    server.use(stubCustomConnectors([]));
    await customConnectorCommand.parseAsync(["node", "okou", "list", "--json"]);
    const json: unknown = JSON.parse(consoleLog.mock.calls.flat().join("\n"));
    expect(json).toMatchObject({
      context: "current",
      connectors: [],
    });
  });

  it.each([customConnector(), customMcpConnector()])(
    "uses canonical member accounts when the $kind definition omits old projections",
    async (definition) => {
      const accountId = "55555555-5555-4555-8555-555555555555";
      const target = {
        kind: "custom" as const,
        customConnectorId: definition.id,
      };
      server.use(
        stubConnectorAccounts([connectorAccount(target, { id: accountId })]),
        stubCustomConnectors([definition]),
        http.get(
          `http://localhost:3000/api/custom-connectors/${definition.id}`,
          () => {
            return HttpResponse.json(definition);
          },
        ),
      );

      await customConnectorCommand.parseAsync([
        "node",
        "okou",
        "status",
        definition.id,
        "--json",
      ]);

      const json: unknown = JSON.parse(consoleLog.mock.calls.flat().join("\n"));
      expect(json).toMatchObject({
        context: "current",
        connector: {
          id: definition.id,
          kind: definition.kind,
          target: { kind: "custom", customConnectorId: definition.id },
          integrationManaged: false,
          connectionId: accountId,
          memberStatus: "connected",
          accountSummary: {
            accountCount: 1,
            defaultConnection: { id: accountId },
          },
        },
      });
    },
  );

  it.each(
    [customConnector(), customMcpConnector()].flatMap((connector) => {
      return [
        connector.id,
        connector.slug,
        `custom:${connector.id}`,
        connector.displayName,
      ].map((selector) => {
        return { connector, selector };
      });
    }),
  )(
    "exposes $connector.kind definition details selected by $selector through JSON",
    async ({ connector, selector }) => {
      server.use(
        stubCustomConnectors([connector]),
        http.get(
          `http://localhost:3000/api/custom-connectors/${connector.id}`,
          () => {
            return HttpResponse.json(connector);
          },
        ),
      );
      await customConnectorCommand.parseAsync([
        "node",
        "okou",
        "status",
        selector,
        "--json",
      ]);
      const json: unknown = JSON.parse(consoleLog.mock.calls.flat().join("\n"));
      expect(json).toMatchObject({
        context: "current",
        state: "available",
        target: { kind: "custom", customConnectorId: connector.id },
        connector: {
          id: connector.id,
          slug: connector.slug,
          kind: connector.kind,
          displayName: connector.displayName,
          authMode: connector.authMode,
          connectorType: `custom-${connector.kind}`,
          allowedInChat: null,
        },
      });
    },
  );

  it("preserves an unavailable definition's target and nonzero exit in JSON", async () => {
    server.use(
      http.get(
        `http://localhost:3000/api/custom-connectors/${CONNECTOR_ID}`,
        () => {
          return HttpResponse.json(
            { error: { code: "NOT_FOUND", message: "Not found" } },
            { status: 404 },
          );
        },
      ),
    );
    await customConnectorCommand.parseAsync([
      "node",
      "okou",
      "status",
      CONNECTOR_ID,
      "--json",
    ]);
    const json: unknown = JSON.parse(consoleLog.mock.calls.flat().join("\n"));
    expect(json).toMatchObject({
      context: "current",
      target: { kind: "custom", customConnectorId: CONNECTOR_ID },
      state: "unavailable",
      connector: null,
    });
    expect(process.exitCode).toBe(1);
  });

  it("lists managed and user-defined HTTP connectors", async () => {
    const connector = customConnector();
    const managed = managedCustomConnector("feishu");
    server.use(stubCustomConnectors([managed, connector]));

    await customConnectorCommand.parseAsync(["node", "okou", "list"]);

    const output = consoleLog.mock.calls.flat().join("\n");
    expect(output).toContain(managed.slug);
    expect(output).toContain(managed.id);
    expect(output).toContain("KIND");
    expect(output).toContain("SLUG");
    expect(output).toContain(connector.id);
    expect(output).toContain(connector.slug);
    expect(output).toContain("Acme Search");
    expect(output).toContain("http");
  });

  it.each([
    CONNECTOR_ID,
    `custom:${CONNECTOR_ID}`,
    "_acme-search",
    "_ACME-SEARCH",
    "custom:_acme-search",
    "Acme Search",
  ])("shows HTTP status selected by %s", async (selector) => {
    const connector = customConnector();
    if (selector !== CONNECTOR_ID) {
      server.use(
        stubCustomConnectors([
          customConnector({
            id: OTHER_CONNECTOR_ID,
            slug: "_acme-search-extra",
            displayName: "Another connector",
          }),
          connector,
        ]),
      );
    }
    server.use(
      http.get(
        `http://localhost:3000/api/custom-connectors/${CONNECTOR_ID}`,
        () => {
          return HttpResponse.json(connector);
        },
      ),
    );

    await customConnectorCommand.parseAsync([
      "node",
      "okou",
      "status",
      selector,
    ]);

    const output = consoleLog.mock.calls.flat().join("\n");
    expect(output).toContain(`ID:               ${CONNECTOR_ID}`);
    expect(output).toContain("Slug:             _acme-search");
    expect(output).toContain("Kind:             http");
    expect(output).toContain("Prefixes:         https://api.acme.test/v1/");
  });

  it.each([
    CONNECTOR_ID,
    `custom:${CONNECTOR_ID}`,
    "_acme-mcp",
    "custom:_acme-mcp",
    "Acme MCP",
  ])("shows MCP status selected by %s", async (selector) => {
    const connector = {
      kind: "mcp",
      id: CONNECTOR_ID,
      slug: "_acme-mcp",
      displayName: "Acme MCP",
      endpoint: "https://mcp.acme.test/server",
      transport: "streamable-http",
      prefixTemplates: [],
      fields: [
        {
          key: "secret",
          label: "Secret",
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
      permissionBundleRef: null,
      storageVersion: 1,

      createdAt: "2026-08-10T00:00:00.000Z",
      updatedAt: "2026-08-10T00:00:00.000Z",
    } satisfies CustomConnectorMcpResponse;
    if (selector !== CONNECTOR_ID) {
      server.use(stubCustomConnectors([connector]));
    }
    server.use(
      http.get(
        `http://localhost:3000/api/custom-connectors/${CONNECTOR_ID}`,
        () => {
          return HttpResponse.json(connector);
        },
      ),
    );

    await customConnectorCommand.parseAsync([
      "node",
      "okou",
      "status",
      selector,
    ]);

    const output = consoleLog.mock.calls.flat().join("\n");
    expect(output).toContain(`ID:               ${CONNECTOR_ID}`);
    expect(output).toContain("Slug:             _acme-mcp");
    expect(output).toContain("Kind:             mcp");
    expect(output).toContain("Transport:        streamable-http");
    expect(output).toContain("Endpoint:         https://mcp.acme.test/server");
    expect(output).not.toContain("Prefixes:");
  });

  it.each([CONNECTOR_ID, "_acme-search"])(
    "reports recovery guidance when status target %s is no longer available",
    async (selector) => {
      server.use(
        stubCustomConnectors([customConnector()]),
        http.get(
          `http://localhost:3000/api/custom-connectors/${CONNECTOR_ID}`,
          () => {
            return HttpResponse.json(
              { error: { code: "NOT_FOUND", message: "Connector not found" } },
              { status: 404 },
            );
          },
        ),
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
            "status",
            selector,
          ]),
        ).rejects.toThrow("process.exit called");

        const output = error.mock.calls.flat().join("\n");
        expect(output).toContain(`Custom connector not found: ${CONNECTOR_ID}`);
        expect(output).toContain("okou connector custom list");
        expect(consoleLog).not.toHaveBeenCalled();
      } finally {
        error.mockRestore();
        exit.mockRestore();
      }
    },
  );

  it.each([
    ["_removed-slug", "Unknown or unavailable custom connector selector"],
    ["Acme", "Unknown or unavailable custom connector selector"],
    ["acme search", "Unknown or unavailable custom connector selector"],
    ["github", "Unknown or unavailable custom connector selector"],
    ["builtin:github", "Expected a custom connector"],
  ])("rejects unresolved status selector %s", async (selector, message) => {
    server.use(stubCustomConnectors([customConnector()]));
    const error = vi.spyOn(console, "error").mockImplementation(() => {});
    const exit = vi.spyOn(process, "exit").mockImplementation(() => {
      throw new Error("process.exit called");
    });
    try {
      await expect(
        customConnectorCommand.parseAsync(["node", "okou", "status", selector]),
      ).rejects.toThrow("process.exit called");
      expect(error.mock.calls.flat().join("\n")).toContain(message);
      expect(error.mock.calls.flat().join("\n")).toContain(
        "okou connector custom list",
      );
      expect(consoleLog).not.toHaveBeenCalled();
    } finally {
      error.mockRestore();
      exit.mockRestore();
    }
  });
});
