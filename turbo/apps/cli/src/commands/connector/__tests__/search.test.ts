import { capturedRunToken } from "../../../test/fixtures/captured-run-token";
/**
 * Tests for okou connector search command
 *
 * Tests command-level behavior via parseAsync() following CLI testing principles:
 * - Entry point: command.parseAsync()
 * - Mock (external): Web API via MSW
 * - Real (internal): All CLI code and formatters
 */

import { mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

import { describe, it, expect, vi, beforeEach, afterEach } from "vitest";
import { http, HttpResponse } from "msw";
import { server } from "../../../mocks/server";
import { searchCommand } from "../search";
import chalk from "chalk";
import { stubConnectedConnectors } from "../../__tests__/helpers/connector-accounts";
import type { BuiltinConnectorSearchItem } from "@okouai/api-contracts/contracts/connectors";
import type { CustomConnectorResponse } from "@okouai/api-contracts/contracts/custom-connectors";
import {
  customConnector,
  customMcpConnector,
  runMcpConnector,
  stubRunMcpConnectors,
} from "../../__tests__/helpers/custom-connectors";
import {
  stubRunConnectorAccountInspection,
  stubRunConnectorAccountInventory,
  writeRunConnectorAccountContext,
} from "../../__tests__/helpers/run-connector-accounts";

const RUN_CONNECTION_ID = "11111111-1111-4111-8111-111111111111";
const THREAD_UUID = "22222222-2222-4222-8222-222222222222";

function builtin(
  slug: string,
  label = slug,
  score = 100,
): BuiltinConnectorSearchItem {
  return {
    slug,
    label,
    score,
    description: "",
    authMethods: ["oauth"],
    skillAvailable: false,
  };
}

function customResult(
  connector: CustomConnectorResponse,
  integrationManaged = false,
): BuiltinConnectorSearchItem {
  return {
    ...builtin(connector.slug, connector.displayName),
    authMethods: [],
    custom: {
      id: connector.id,
      kind: connector.kind,
      integrationManaged,
    },
  };
}

const searchUrl = "http://localhost:3000/api/connectors/search";
function stubSearch(
  connectors: BuiltinConnectorSearchItem[],
  total = connectors.length,
) {
  return http.get(searchUrl, () => {
    return HttpResponse.json({ connectors, total });
  });
}

function findDataRows(lines: readonly string[]): string[] {
  const contextIndex = lines.findIndex((line) => {
    return (
      line === "Connection context:" ||
      line.startsWith("Before using a connector")
    );
  });
  const tableLines = contextIndex === -1 ? lines : lines.slice(0, contextIndex);
  return tableLines.filter((line) => {
    const trimmed = line.trim();
    if (!trimmed) return false;
    if (trimmed.startsWith("SLUG")) return false;
    if (trimmed.startsWith("No exact match")) return false;
    if (trimmed.startsWith("Supported connector matches")) return false;
    if (trimmed.startsWith("No matches found")) return false;
    return true;
  });
}

describe("okou connector search command", () => {
  const mockExit = vi.spyOn(process, "exit").mockImplementation((() => {
    throw new Error("process.exit called");
  }) as never);
  const mockConsoleLog = vi.spyOn(console, "log").mockImplementation(() => {});
  const mockConsoleError = vi
    .spyOn(console, "error")
    .mockImplementation(() => {});
  let directory = "";
  let contextPath = "";

  beforeEach(() => {
    directory = mkdtempSync(join(tmpdir(), "okou-search-run-account-"));
    contextPath = join(directory, "context.json");
    chalk.level = 0;
    vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
    vi.stubEnv("OKOU_TOKEN", "test-token");
    vi.stubEnv("OKOU_CONNECTOR_ACCOUNT_CONTEXT_FILE", undefined);
    searchCommand.setOptionValue("limit", undefined);
    searchCommand.setOptionValue("callbackPrompt", undefined);
    searchCommand.setOptionValue("json", false);
    server.use(stubSearch([builtin("github")]), stubConnectedConnectors([]));
  });

  afterEach(() => {
    mockExit.mockClear();
    mockConsoleLog.mockClear();
    mockConsoleError.mockClear();
    vi.unstubAllEnvs();
    rmSync(directory, { recursive: true, force: true });
  });

  describe("JSON output", () => {
    it("identifies all three connector types and saved-account membership", async () => {
      const custom = customConnector();
      const mcp = customMcpConnector();
      server.use(
        stubConnectedConnectors([], [custom]),
        stubSearch([
          builtin("acme", "Acme Builtin"),
          customResult(custom),
          customResult(mcp),
        ]),
      );
      chalk.level = 3;
      await searchCommand.parseAsync(["node", "cli", " Acme ", "--json"]);
      const output = mockConsoleLog.mock.calls.flat().join("\n");
      const json: unknown = JSON.parse(output);
      expect(json).toMatchObject({
        context: "current",
        query: { keyword: "Acme", limit: null },

        total: 3,
        exactMatch: true,
        connectors: expect.arrayContaining([
          expect.objectContaining({
            connectorType: "builtin",
            kind: "builtin",
            target: { kind: "builtin", connectorSlug: "acme" },
            hasSavedAccounts: false,
          }),
          expect.objectContaining({
            connectorType: "custom-http",
            kind: "custom",
            id: custom.id,
            hasSavedAccounts: true,
          }),
          expect.objectContaining({
            connectorType: "custom-mcp",
            target: { kind: "custom", customConnectorId: mcp.id },
            hasSavedAccounts: false,
          }),
        ]),
      });
      expect(mockConsoleLog).toHaveBeenCalledTimes(1);
      expect(output).not.toContain("\u001b[");
    });

    it("retains the total match count when results are limited", async () => {
      const queries: unknown[] = [];
      server.use(
        http.get(searchUrl, ({ request }) => {
          queries.push(Object.fromEntries(new URL(request.url).searchParams));
          return HttpResponse.json({
            connectors: [builtin("google-ads", "Ads", 50)],
            total: 3,
          });
        }),
      );
      await searchCommand.parseAsync([
        "node",
        "cli",
        "google",
        "--limit",
        "1",
        "--json",
      ]);
      const json: unknown = JSON.parse(
        mockConsoleLog.mock.calls.flat().join("\n"),
      );
      expect(queries).toEqual([
        { keyword: "google", limit: "1", includeCustom: "true" },
      ]);
      expect(json).toMatchObject({
        total: 3,
        query: { limit: 1 },
        connectors: [expect.objectContaining({ slug: expect.any(String) })],
      });
    });

    it("returns a parseable empty result without guidance prose", async () => {
      server.use(stubSearch([]));
      await searchCommand.parseAsync([
        "node",
        "cli",
        "not-a-real-service-xyz",
        "--json",
      ]);
      const json: unknown = JSON.parse(
        mockConsoleLog.mock.calls.flat().join("\n"),
      );
      expect(json).toMatchObject({
        context: "current",
        total: 0,
        exactMatch: false,
        connectors: [],
        actions: [],
      });
    });

    it("reports the exact reconnect-required Run account", async () => {
      const target = { kind: "builtin", connectorSlug: "github" } as const;
      vi.stubEnv("OKOU_CONNECTOR_ACCOUNT_CONTEXT_FILE", contextPath);
      vi.stubEnv("OKOU_TOKEN", capturedRunToken());
      writeRunConnectorAccountContext(contextPath, [
        { ...target, connectionId: RUN_CONNECTION_ID },
      ]);
      server.use(
        stubConnectedConnectors(["github"]),

        stubRunConnectorAccountInspection([
          {
            missingRequiredFields: [],
            configuredFieldKeys: [],
            kind: "available",
            target,
            connectionId: RUN_CONNECTION_ID,
            authMethod: "oauth",
            displayName: "Selected account",
            externalId: "selected",
            externalUsername: null,
            externalEmail: null,
            connectionStatus: "reconnect-required",
            reconnectReason: "configuration_invalid",
          },
        ]),
      );
      await searchCommand.parseAsync(["node", "cli", "github", "--json"]);
      const output = mockConsoleLog.mock.calls.flat().join("\n");
      const json: unknown = JSON.parse(output);
      expect(json).toMatchObject({
        context: "run",
        connectors: [
          {
            connectorType: "builtin",
            target,
            account: {
              state: "available",
              connectionId: RUN_CONNECTION_ID,
              metadata: {
                connectionStatus: "reconnect-required",
                reconnectReason: "configuration_invalid",
              },
            },
            availableForRun: false,
          },
        ],
        actions: [
          {
            url: expect.stringContaining(
              `/connectors/github/reconnect/${RUN_CONNECTION_ID}`,
            ),
          },
        ],
      });
    });

    it.each([
      "not-admitted",
      "context-unavailable",
      "metadata-unavailable",
    ] as const)("preserves the %s run state in JSON", async (state) => {
      vi.stubEnv("OKOU_CONNECTOR_ACCOUNT_CONTEXT_FILE", contextPath);
      vi.stubEnv("OKOU_TOKEN", capturedRunToken());
      if (state === "not-admitted") {
        writeRunConnectorAccountContext(contextPath, []);
      } else if (state === "context-unavailable") {
        vi.stubEnv("OKOU_CONNECTOR_ACCOUNT_CONTEXT_FILE", "");
      } else {
        writeRunConnectorAccountContext(contextPath, [
          {
            kind: "builtin",
            connectorSlug: "github",
            connectionId: RUN_CONNECTION_ID,
          },
        ]);
      }
      server.use(stubRunConnectorAccountInspection([]));
      await searchCommand.parseAsync(["node", "cli", "github", "--json"]);
      const json: unknown = JSON.parse(
        mockConsoleLog.mock.calls.flat().join("\n"),
      );
      expect(json).toMatchObject({
        context: "run",
        connectors: [
          {
            account: { state },
            availableForRun: state === "context-unavailable" ? null : false,
          },
        ],
      });
      if (state === "metadata-unavailable") {
        expect(json).toMatchObject({
          connectors: [{ account: { connectionId: RUN_CONNECTION_ID } }],
        });
      }
    });

    it("preserves the callback URL and task inside the JSON action", async () => {
      vi.stubEnv("OKOU_CONNECTOR_ACCOUNT_CONTEXT_FILE", contextPath);
      vi.stubEnv("OKOU_TOKEN", capturedRunToken());
      vi.stubEnv("OKOU_CHAT_THREAD_ID", THREAD_UUID);
      writeRunConnectorAccountContext(contextPath, []);

      await searchCommand.parseAsync([
        "node",
        "cli",
        "github",
        "--limit",
        "1",
        "--callback-prompt",
        "Continue issue review",
        "--json",
      ]);
      const json: unknown = JSON.parse(
        mockConsoleLog.mock.calls.flat().join("\n"),
      );
      expect(json).toMatchObject({
        actions: [
          { supportsCallback: true, url: expect.stringContaining(THREAD_UUID) },
        ],
      });
      expect(json).toMatchObject({
        actions: [{ url: expect.stringContaining("Continue") }],
      });
      expect(mockConsoleLog).toHaveBeenCalledTimes(1);
    });
  });

  describe("keyword validation", () => {
    it("rejects whitespace-only keyword", async () => {
      await expect(async () => {
        await searchCommand.parseAsync(["node", "cli", "   "]);
      }).rejects.toThrow("process.exit called");

      expect(mockConsoleError).toHaveBeenCalledWith(
        expect.stringContaining("Keyword cannot be empty"),
      );
    });
  });

  describe("without Run context", () => {
    it("returns github first for an exact slug match", async () => {
      await searchCommand.parseAsync(["node", "cli", "github"]);

      const lines = mockConsoleLog.mock.calls.flat() as string[];
      const output = lines.join("\n");
      expect(output).toContain("Supported connector matches:");
      expect(output).toContain("SAVED ACCOUNTS");
      expect(output).toContain("ACCOUNT STATUS");

      const dataRows = findDataRows(lines);
      expect(dataRows[0]).toMatch(/^github\s/);
    });

    it("preserves server relevance even for matches outside the returned name", async () => {
      server.use(
        stubSearch([
          builtin("slack", "Slack", 70),
          builtin("chatwoot", "Chatwoot", 50),
        ]),
      );
      await searchCommand.parseAsync(["node", "cli", "chat"]);
      const lines = mockConsoleLog.mock.calls.flat() as string[];
      expect(lines).toContain("No exact match. Showing closest:");
      expect(
        findDataRows(lines).map((line) => {
          return line.split(/\s+/u)[0];
        }),
      ).toEqual(["slack", "chatwoot"]);
    });

    it("prints No matches found for an unknown keyword", async () => {
      server.use(stubSearch([]));
      await searchCommand.parseAsync(["node", "cli", "xyz123abc"]);

      const lines = mockConsoleLog.mock.calls.flat() as string[];
      const output = lines.join("\n");
      expect(output).toContain("No matches found.");
      const dataRows = findDataRows(lines);
      expect(dataRows).toHaveLength(0);
    });

    it("finds a custom connector by display name", async () => {
      const connector = customConnector();
      server.use(
        stubSearch([customResult(connector)]),
        stubConnectedConnectors([], [connector]),
      );

      await searchCommand.parseAsync(["node", "cli", "Acme Search"]);

      const lines = mockConsoleLog.mock.calls.flat() as string[];
      const customRow = findDataRows(lines).find((line) => {
        return line.startsWith(connector.slug);
      });
      expect(customRow).toContain("saved accounts (inspect status)");
    });

    it("finds org connectors with the custom keyword", async () => {
      const connector = customConnector();
      server.use(stubSearch([customResult(connector)]));

      await searchCommand.parseAsync(["node", "cli", "custom"]);

      const lines = mockConsoleLog.mock.calls.flat() as string[];
      expect(findDataRows(lines)).toContainEqual(
        expect.stringMatching(new RegExp(`^${connector.slug}\\s`, "u")),
      );
    });

    it("shows all rows returned by the search API", async () => {
      server.use(
        stubSearch([
          builtin("sheet-alpha"),
          builtin("sheet-beta"),
          builtin("sheet-gamma"),
        ]),
      );

      await searchCommand.parseAsync(["node", "cli", "sheet"]);

      const lines = mockConsoleLog.mock.calls.flat() as string[];
      const output = lines.join("\n");
      expect(output).toContain("Supported connector matches: 3.");
      expect(findDataRows(lines)).toHaveLength(3);
    });

    it("caps at --limit and reports the supported match count", async () => {
      server.use(stubSearch([builtin("a"), builtin("b"), builtin("c")], 134));
      await searchCommand.parseAsync(["node", "cli", "api", "--limit", "3"]);

      const lines = mockConsoleLog.mock.calls.flat() as string[];
      const output = lines.join("\n");
      expect(output).toMatch(
        /Supported connector matches: \d+\. Showing top 3:/,
      );
      const dataRows = findDataRows(lines);
      expect(dataRows).toHaveLength(3);
    });

    it("rejects a limit above the API cap", async () => {
      await expect(
        searchCommand.parseAsync(["node", "cli", "github", "--limit", "101"]),
      ).rejects.toThrow("process.exit called");
      expect(mockConsoleError.mock.calls.flat().join("\n")).toContain(
        "--limit cannot exceed 100",
      );
    });

    it("rejects a non-positive --limit", async () => {
      await expect(async () => {
        await searchCommand.parseAsync([
          "node",
          "cli",
          "github",
          "--limit",
          "0",
        ]);
      }).rejects.toThrow();
    });

    it.each(["1abc", "1.5"])(
      "rejects malformed --limit value %s",
      async (limit) => {
        await expect(async () => {
          await searchCommand.parseAsync([
            "node",
            "cli",
            "github",
            "--limit",
            limit,
          ]);
        }).rejects.toThrow(
          `--limit must be a positive integer, got "${limit}"`,
        );
      },
    );
  });

  describe("saved-account directory", () => {
    it("shows saved accounts with review guidance instead of assuming a usable default", async () => {
      server.use(stubConnectedConnectors(["github"]));

      await searchCommand.parseAsync(["node", "cli", "github"]);

      const output = mockConsoleLog.mock.calls.flat().join("\n");
      expect(output).toContain("SAVED ACCOUNTS");
      expect(output).toMatch(
        /github\s+yes\s+saved accounts \(inspect status\)/u,
      );
      expect(output).toContain(
        "[Review github accounts](http://localhost:3000/connectors)",
      );
    });

    it("offers a connection for catalog entries with no saved accounts", async () => {
      server.use(stubConnectedConnectors([]));

      await searchCommand.parseAsync(["node", "cli", "github"]);

      const output = mockConsoleLog.mock.calls.flat().join("\n");
      expect(output).toContain("(no saved accounts)");
      expect(output).toContain(
        "http://localhost:3000/connectors/github/connect",
      );
    });

    it("does not infer health, defaults, scopes, or authorization from directory membership", async () => {
      server.use(stubConnectedConnectors(["github"]));

      await searchCommand.parseAsync(["node", "cli", "github", "--json"]);

      const json: unknown = JSON.parse(
        mockConsoleLog.mock.calls.flat().join("\n"),
      );
      expect(json).toMatchObject({
        context: "current",
        connectors: [{ hasSavedAccounts: true }],
        actions: [
          { supportsCallback: false, url: "http://localhost:3000/connectors" },
        ],
      });
      expect(json).toHaveProperty("connectors", [
        {
          target: { kind: "builtin", connectorSlug: "github" },
          connectorType: "builtin",
          slug: "github",
          label: "github",
          kind: "builtin",
          hasSavedAccounts: true,

          integrationManaged: false,
          score: 100,
        },
      ]);
    });
  });

  describe.each(["builtin", "custom"] as const)(
    "%s run account setup",
    (kind) => {
      it.each(["configuration_incomplete", "configuration_invalid"] as const)(
        "reports %s consistently in JSON and text",
        async (reconnectReason) => {
          const custom = customConnector();
          const target =
            kind === "builtin"
              ? ({ kind, connectorSlug: "openai" } as const)
              : ({ kind, customConnectorId: custom.id } as const);
          const slug = kind === "builtin" ? "openai" : custom.slug;
          const customCard =
            kind === "custom" && reconnectReason === "configuration_invalid";
          const supportsCallback = kind === "builtin" || customCard;
          const actionPath = supportsCallback
            ? `/connectors/${kind === "builtin" ? "openai" : `custom:${custom.id}`}/reconnect/${RUN_CONNECTION_ID}`
            : "/connectors";
          vi.stubEnv("OKOU_CHAT_THREAD_ID", THREAD_UUID);
          vi.stubEnv("OKOU_CONNECTOR_ACCOUNT_CONTEXT_FILE", contextPath);
          vi.stubEnv("OKOU_TOKEN", capturedRunToken());
          writeRunConnectorAccountContext(contextPath, [
            { ...target, connectionId: RUN_CONNECTION_ID },
          ]);
          server.use(
            stubSearch([
              kind === "builtin" ? builtin("openai") : customResult(custom),
            ]),
            stubConnectedConnectors(["openai"], [custom]),

            stubRunConnectorAccountInspection([
              {
                kind: "available",
                target,
                connectionId: RUN_CONNECTION_ID,
                authMethod: kind === "builtin" ? "api-token" : "manual",
                displayName: "Run-selected account",
                externalId: null,
                externalUsername: null,
                externalEmail: null,
                connectionStatus: "reconnect-required",
                reconnectReason,
                ...(customCard ? { supportsReconnectCard: true as const } : {}),
                missingRequiredFields: ["apiKey"],
                configuredFieldKeys: [],
              },
            ]),
          );

          const callback = supportsCallback
            ? ["--limit", "1", "--callback-prompt", "Resume the task"]
            : [];
          await searchCommand.parseAsync([
            "node",
            "cli",
            customCard ? `custom:${custom.id}` : slug,
            "--json",
            ...callback,
          ]);
          const json: unknown = JSON.parse(
            mockConsoleLog.mock.calls.flat().join("\n"),
          );
          expect(json).toMatchObject({
            context: "run",
            connectors: [
              {
                target,
                account: {
                  connectionId: RUN_CONNECTION_ID,
                  metadata: {
                    connectionStatus: "reconnect-required",
                    reconnectReason,
                  },
                },
                availableForRun: false,
              },
            ],
            actions: [
              {
                url: `http://localhost:3000${actionPath}${supportsCallback ? `?callbackPrompt=Resume+the+task&threadId=${THREAD_UUID}` : ""}`,
                supportsCallback,
              },
            ],
          });

          mockConsoleLog.mockClear();
          searchCommand.setOptionValue("json", false);
          await searchCommand.parseAsync(["node", "cli", slug]);
          const text = mockConsoleLog.mock.calls.flat().join("\n");
          expect(text).toContain("no (reconnect needed)");
          expect(text).toContain("Run-selected account");
          if (supportsCallback) {
            const selector = kind === "builtin" ? slug : `custom:${custom.id}`;
            expect(text).toContain(
              `okou connector search ${selector} --limit 1 --callback-prompt`,
            );
            expect(text).not.toContain("/reconnect/");
          } else {
            expect(text).toContain("http://localhost:3000/connectors");
          }
        },
      );
    },
  );

  describe("run account column", () => {
    it("renders the exact reconnect-required run account independently of saved-account directory membership", async () => {
      vi.stubEnv("OKOU_CONNECTOR_ACCOUNT_CONTEXT_FILE", contextPath);
      vi.stubEnv("OKOU_TOKEN", capturedRunToken());
      writeRunConnectorAccountContext(contextPath, [
        {
          kind: "builtin",
          connectorSlug: "github",
          connectionId: RUN_CONNECTION_ID,
        },
      ]);
      server.use(
        stubSearch([builtin("github", "GitHub")]),
        stubRunConnectorAccountInspection([
          {
            missingRequiredFields: [],
            configuredFieldKeys: [],
            kind: "available",
            connectionId: RUN_CONNECTION_ID,
            target: { kind: "builtin", connectorSlug: "github" },
            authMethod: "oauth",
            displayName: "Run account B",
            externalId: "run-b",
            externalUsername: "run-b",
            externalEmail: "run-b@example.com",
            connectionStatus: "reconnect-required",
            reconnectReason: "authorization_expired_or_revoked",
          },
        ]),

        stubConnectedConnectors(["github"]),
      );

      await searchCommand.parseAsync(["node", "cli", "github"]);

      const text = (mockConsoleLog.mock.calls.flat() as string[]).join("\n");
      expect(text).toContain("AVAILABLE THIS RUN");
      expect(text).toContain("ACCOUNT USED BY THIS RUN");
      expect(text).toContain("Run account B");
      expect(text).toContain("no (reconnect needed)");
      expect(text).toContain(
        `http://localhost:3000/connectors/github/reconnect/${RUN_CONNECTION_ID}`,
      );
    });

    it("matches a custom run account by custom connector ID", async () => {
      const definition = customConnector({});
      vi.stubEnv("OKOU_CONNECTOR_ACCOUNT_CONTEXT_FILE", contextPath);
      vi.stubEnv("OKOU_TOKEN", capturedRunToken());
      writeRunConnectorAccountContext(contextPath, [
        {
          kind: "custom",
          customConnectorId: definition.id,
          connectionId: RUN_CONNECTION_ID,
        },
      ]);
      server.use(
        stubSearch([{ ...customResult(definition), skillAvailable: true }]),
        stubRunConnectorAccountInspection([
          {
            missingRequiredFields: [],
            configuredFieldKeys: [],
            kind: "available",
            connectionId: RUN_CONNECTION_ID,
            target: { kind: "custom", customConnectorId: definition.id },
            authMethod: "api-token",
            displayName: "Custom run account B",
            externalId: null,
            externalUsername: null,
            externalEmail: null,
            connectionStatus: "connected",
            reconnectReason: null,
          },
        ]),
      );

      await searchCommand.parseAsync(["node", "cli", definition.slug]);
      expect(mockConsoleLog.mock.calls.flat().join("\n")).toContain(
        `okou connector skill ${definition.slug}`,
      );

      expect(
        (mockConsoleLog.mock.calls.flat() as string[]).join("\n"),
      ).toContain("Custom run account B");
    });

    it("reports Run availability separately from skill downloads", async () => {
      vi.stubEnv("OKOU_CONNECTOR_ACCOUNT_CONTEXT_FILE", contextPath);
      vi.stubEnv("OKOU_TOKEN", capturedRunToken());
      writeRunConnectorAccountContext(contextPath, [
        {
          kind: "builtin",
          connectorSlug: "google-sheets",
          connectionId: RUN_CONNECTION_ID,
        },
      ]);
      server.use(
        stubSearch([
          {
            ...builtin("google-sheets", "Google Sheets"),
            skillAvailable: true,
          },
          { ...builtin("sheetdb", "SheetDB"), skillAvailable: true },
          builtin("sheet-only", "Sheet Only"),
        ]),
        stubRunConnectorAccountInspection([
          {
            missingRequiredFields: [],
            configuredFieldKeys: [],
            kind: "available",
            connectionId: RUN_CONNECTION_ID,
            target: { kind: "builtin", connectorSlug: "google-sheets" },
            authMethod: "oauth",
            displayName: "Sheets account",
            externalId: "sheets-account",
            externalUsername: null,
            externalEmail: "sheets@example.com",
            connectionStatus: "connected",
            reconnectReason: null,
          },
        ]),
      );

      await searchCommand.parseAsync(["node", "cli", "sheet"]);

      const lines = mockConsoleLog.mock.calls.flat() as string[];
      const output = lines.join("\n");
      expect(output).toContain("Supported connector matches: 3.");
      expect(output).toContain("okou connector skill google-sheets");
      expect(output).toContain("read the returned SKILL.md");
      expect(output).toContain("okou connector skill sheetdb");
      expect(output).not.toContain("okou connector skill sheet-only");
      expect(output).toContain("AVAILABLE THIS RUN");
      expect(findDataRows(lines)).toHaveLength(3);
      expect(output).toMatch(/google-sheets\s+yes\s+Sheets account/u);
      expect(output).toMatch(/sheetdb\s+no \(not admitted\)\s+-/u);

      mockConsoleLog.mockClear();
      await searchCommand.parseAsync(["node", "cli", "sheet", "--json"]);
      const json: unknown = JSON.parse(
        mockConsoleLog.mock.calls.flat().join("\n"),
      );
      expect(json).toMatchObject({
        connectors: [
          {
            slug: "google-sheets",
            skillCommand: "okou connector skill google-sheets",
          },
          {
            slug: "sheetdb",
            skillCommand: "okou connector skill sheetdb",
            availableForRun: false,
          },
          { slug: "sheet-only" },
        ],
      });
    });

    it("retains a deleted exact ID and fails closed for missing legacy context", async () => {
      vi.stubEnv("OKOU_CONNECTOR_ACCOUNT_CONTEXT_FILE", contextPath);
      vi.stubEnv("OKOU_TOKEN", capturedRunToken());
      writeRunConnectorAccountContext(contextPath, [
        {
          kind: "builtin",
          connectorSlug: "github",
          connectionId: RUN_CONNECTION_ID,
        },
      ]);
      server.use(
        stubSearch([builtin("github", "GitHub")]),
        stubRunConnectorAccountInspection([]),
      );

      await searchCommand.parseAsync(["node", "cli", "github"]);
      const metadataUnavailableOutput = (
        mockConsoleLog.mock.calls.flat() as string[]
      ).join("\n");
      expect(metadataUnavailableOutput).toContain(RUN_CONNECTION_ID);
      expect(metadataUnavailableOutput).toContain(
        "no (metadata unavailable or deleted)",
      );
      expect(metadataUnavailableOutput).toContain(
        `[Review GitHub accounts](http://localhost:3000/connectors)`,
      );
      expect(metadataUnavailableOutput).not.toContain(
        "/connectors/github/connect",
      );

      mockConsoleLog.mockClear();
      vi.stubEnv("OKOU_CONNECTOR_ACCOUNT_CONTEXT_FILE", "");
      await searchCommand.parseAsync(["node", "cli", "github"]);
      expect(
        (mockConsoleLog.mock.calls.flat() as string[]).join("\n"),
      ).toContain("unknown (run context unavailable)");
    });
  });

  it.each([
    ["drive", "google-workspace-drive-mcp", "Google Drive"],
    ["slides", "google-workspace-slides-mcp", "Google Slides"],
    ["docs", "google-workspace-docs-mcp", "Google Docs"],
    ["sheets", "google-workspace-sheets-mcp", "Google Sheets"],
  ])(
    "directs an opted-in member to the %s account without suggesting a legacy skill",
    async (keyword, slug, label) => {
      vi.stubEnv("OKOU_WORKSPACE_MCP_ONLY", "");
      vi.stubEnv("OKOU_CONNECTOR_ACCOUNT_CONTEXT_FILE", "");
      vi.stubEnv("OKOU_TOKEN", "member");
      vi.stubEnv("OKOU_CHAT_THREAD_ID", "");
      const legacy =
        keyword === "slides" ? "google-drive" : "google-" + keyword;
      const sharedDrive = legacy === "google-drive";
      server.use(
        stubConnectedConnectors([legacy]),
        http.get(searchUrl, () => {
          return HttpResponse.json({
            connectors: [
              builtin(slug, label),
              {
                ...builtin(legacy, sharedDrive ? "Google Drive" : label),
                skillAvailable: true,
              },
            ],
            total: 2,
            ...(sharedDrive
              ? { driveMcpOnly: true, slidesMcpOnly: true }
              : { [keyword + "McpOnly"]: true }),
          });
        }),
      );
      await searchCommand.parseAsync(["node", "okou", keyword, "--json"]);
      const result: unknown = JSON.parse(
        mockConsoleLog.mock.calls.flat().join("\n"),
      );
      expect(result).toMatchObject({
        context: "current",
        connectors: [
          { slug, guidance: expect.stringContaining("account list " + slug) },
          {
            slug: legacy,
            guidance: expect.stringContaining(
              sharedDrive ? "workflow triggers" : slug,
            ),
          },
        ],
        actions: [
          {
            url: `http://localhost:3000/connectors/${slug}/connect`,
          },
        ],
      });
      expect(result).not.toHaveProperty("connectors.1.skillCommand");
    },
  );

  it.each([
    ["gmailMcpOnly", undefined],
    ["driveMcpOnly", "google-workspace-drive-mcp"],
    ["slidesMcpOnly", "google-workspace-slides-mcp"],
  ] as const)(
    "keeps legacy discovery with only %s enabled",
    async (key, target) => {
      vi.stubEnv("OKOU_CONNECTOR_ACCOUNT_CONTEXT_FILE", "");
      vi.stubEnv("OKOU_TOKEN", "member");
      vi.stubEnv("OKOU_CHAT_THREAD_ID", "");
      server.use(
        stubConnectedConnectors([]),
        http.get(searchUrl, () => {
          return HttpResponse.json({
            connectors: [
              {
                ...builtin("google-drive", "Google Drive"),
                skillAvailable: true,
              },
            ],
            total: 1,
            [key]: true,
          });
        }),
      );
      await searchCommand.parseAsync([
        "node",
        "okou",
        "google-drive",
        "--json",
      ]);
      const result: unknown = JSON.parse(
        mockConsoleLog.mock.calls.flat().join("\n"),
      );
      expect(result).toMatchObject({
        connectors: [
          {
            slug: "google-drive",
            skillCommand: "okou connector skill google-drive",
          },
        ],
        actions: [
          { url: "http://localhost:3000/connectors/google-drive/connect" },
        ],
      });
      if (target) {
        expect(result).toHaveProperty(
          "connectors.0.guidance",
          expect.stringContaining(target),
        );
      } else {
        expect(result).not.toHaveProperty("connectors.0.guidance");
      }
    },
  );

  describe("Gmail agent guidance", () => {
    const gmail = { ...builtin("gmail", "Gmail"), skillAvailable: true };
    const mcp = builtin("google-gmail-mcp", "Gmail");
    const target = { kind: "builtin", connectorSlug: mcp.slug } as const;
    const route = runMcpConnector({
      target,
      slug: mcp.slug,
      server: "primary",
      connectionId: RUN_CONNECTION_ID,
      endpoint: "https://gmailmcp.googleapis.com/mcp/v1",
    });

    function selectAccount(reconnect = false) {
      writeRunConnectorAccountContext(contextPath, [
        { ...target, connectionId: RUN_CONNECTION_ID },
      ]);
      server.use(
        stubRunConnectorAccountInspection([
          {
            kind: "available",
            target,
            connectionId: RUN_CONNECTION_ID,
            authMethod: "oauth",
            displayName: "Work",
            externalId: null,
            externalEmail: "work@example.test",
            externalUsername: null,
            connectionStatus: reconnect ? "reconnect-required" : "connected",
            reconnectReason: reconnect
              ? "authorization_expired_or_revoked"
              : null,
            missingRequiredFields: [],
            configuredFieldKeys: [],
          },
        ]),
      );
    }

    async function output(...args: string[]) {
      mockConsoleLog.mockClear();
      await searchCommand.parseAsync(["node", "okou", "gmail", ...args]);
      return mockConsoleLog.mock.calls.flat().join("\n");
    }

    beforeEach(() => {
      vi.stubEnv("OKOU_WORKSPACE_MCP_ONLY", "1");
      vi.stubEnv("OKOU_CONNECTOR_ACCOUNT_CONTEXT_FILE", contextPath);
      vi.stubEnv("OKOU_TOKEN", capturedRunToken());
      vi.stubEnv("OKOU_CHAT_THREAD_ID", THREAD_UUID);
      writeRunConnectorAccountContext(contextPath, []);
      server.use(stubSearch([mcp, gmail]));
    });

    it("offers only the matching Run skill and explains MCP approval in both formats", async () => {
      selectAccount();
      server.use(stubRunMcpConnectors([route]));
      const text = await output();
      expect(text).toContain("okou connector skill google-gmail-mcp");
      expect(text).toContain("okou mcp list-tools google-gmail-mcp --json");
      expect(text).toContain("approval link");
      expect(text).toContain("workflow triggers");
      expect(text).not.toContain("user-approved attachment access");
      expect(text).not.toContain("okou connector skill gmail");
      const result: unknown = JSON.parse(await output("--json"));
      expect(result).toMatchObject({
        connectors: [
          {
            slug: mcp.slug,
            availableForRun: true,
            skillCommand: "okou connector skill google-gmail-mcp",
            guidance: expect.stringContaining("approval link"),
          },
          {
            slug: "gmail",
            guidance: expect.stringContaining("workflow triggers"),
          },
        ],
        actions: [],
      });
      expect(result).not.toHaveProperty("connectors.1.skillCommand");
    });

    it("offers MCP setup before any skill and preserves the exact reconnect callback", async () => {
      const text = await output();
      expect(text).toContain(
        "okou connector search google-gmail-mcp --limit 1 --callback-prompt",
      );
      expect(text).toContain("switch-request google-gmail-mcp --connection-id");
      expect(text).not.toContain("okou connector skill");
      const setup: unknown = JSON.parse(await output("--json"));
      expect(setup).toMatchObject({
        actions: [
          {
            command: expect.stringContaining(
              "search google-gmail-mcp --limit 1",
            ),
          },
        ],
      });
      selectAccount(true);
      server.use(stubSearch([mcp], 2));
      const reconnect: unknown = JSON.parse(
        await output(
          "--json",
          "--limit",
          "1",
          "--callback-prompt",
          "Resume search",
        ),
      );
      expect(reconnect).toMatchObject({
        connectors: [
          {
            slug: mcp.slug,
            availableForRun: false,
            guidance: expect.stringContaining("Reconnect"),
          },
        ],
        actions: [
          {
            url: `http://localhost:3000/connectors/google-gmail-mcp/reconnect/${RUN_CONNECTION_ID}?callbackPrompt=Resume+search&threadId=${THREAD_UUID}`,
          },
        ],
      });
      expect(reconnect).not.toHaveProperty("connectors.0.skillCommand");
    });

    it.each([
      {
        reason: "disconnected",
        routes: [{ ...route, runtimeAvailable: false }],
      },
      {
        reason: "different account",
        routes: [{ ...route, connectionId: THREAD_UUID }],
      },
      {
        reason: "ambiguous account",
        routes: [route, { ...route, connectionId: THREAD_UUID }],
      },
      {
        reason: "different Google service",
        routes: [
          { ...route, endpoint: "https://slidesmcp.googleapis.com/mcp/v1" },
        ],
      },
      { reason: "missing", routes: [] },
    ])(
      "does not offer a generated skill for a $reason MCP route",
      async ({ routes }) => {
        selectAccount();
        server.use(stubRunMcpConnectors(routes));
        const result: unknown = JSON.parse(await output("--json"));
        expect(result).toMatchObject({
          connectors: [
            {
              slug: mcp.slug,
              availableForRun: false,
              guidance: expect.stringContaining("unavailable"),
            },
            { slug: "gmail" },
          ],
        });
        expect(result).not.toHaveProperty("connectors.0.skillCommand");
        expect(result).not.toHaveProperty("connectors.1.skillCommand");
      },
    );

    it("preserves unknown Run availability and unrelated connector skills", async () => {
      vi.stubEnv("OKOU_CONNECTOR_ACCOUNT_CONTEXT_FILE", "");
      server.use(
        stubSearch([
          mcp,
          gmail,
          { ...builtin("github"), skillAvailable: true },
        ]),
      );
      const result: unknown = JSON.parse(await output("--json"));
      expect(result).toMatchObject({
        connectors: [
          {
            slug: mcp.slug,
            availableForRun: null,
            account: { state: "context-unavailable" },
          },
          { slug: "gmail" },
          { slug: "github", skillCommand: "okou connector skill github" },
        ],
      });
      expect(result).not.toHaveProperty("connectors.0.skillCommand");
      expect(result).not.toHaveProperty("connectors.2.guidance");
    });

    it("keeps ordinary Gmail visible without offering it as an agent connection when MCP is hidden", async () => {
      server.use(stubSearch([gmail]));
      const result: unknown = JSON.parse(await output("--json"));
      expect(result).toMatchObject({
        connectors: [
          { slug: "gmail", guidance: expect.stringContaining("unavailable") },
        ],
        actions: [],
      });
      expect(result).not.toHaveProperty("connectors.0.skillCommand");
    });

    it("honors member-side MCP guidance outside a Run without promising a generated skill", async () => {
      vi.stubEnv("OKOU_WORKSPACE_MCP_ONLY", "");
      vi.stubEnv("OKOU_CONNECTOR_ACCOUNT_CONTEXT_FILE", "");
      vi.stubEnv("OKOU_TOKEN", "member");
      vi.stubEnv("OKOU_CHAT_THREAD_ID", "");
      server.use(
        stubConnectedConnectors(["gmail"]),
        http.get(searchUrl, () => {
          return HttpResponse.json({
            connectors: [mcp, { ...gmail, skillAvailable: false }],
            total: 2,
            gmailMcpOnly: true,
          });
        }),
      );
      const result: unknown = JSON.parse(await output("--json"));
      expect(result).toMatchObject({
        context: "current",
        connectors: [
          {
            slug: mcp.slug,
            guidance: expect.not.stringContaining("switch-request"),
          },
          { slug: "gmail", hasSavedAccounts: true },
        ],
        actions: [
          { url: "http://localhost:3000/connectors/google-gmail-mcp/connect" },
        ],
      });
      expect(result).not.toHaveProperty("connectors.0.skillCommand");
    });

    it("retains ordinary Gmail discovery and published skills with remediation off", async () => {
      vi.stubEnv("OKOU_WORKSPACE_MCP_ONLY", "");
      server.use(stubSearch([gmail, mcp]));
      const result: unknown = JSON.parse(await output("--json"));
      expect(result).toMatchObject({
        connectors: [
          { slug: "gmail", skillCommand: "okou connector skill gmail" },
          { slug: mcp.slug },
        ],
        actions: [
          { command: expect.stringContaining("search gmail --limit 1") },
          {
            command: expect.stringContaining(
              "search google-gmail-mcp --limit 1",
            ),
          },
        ],
      });
    });
  });

  describe("connection guidance", () => {
    beforeEach(() => {
      vi.stubEnv("OKOU_CONNECTOR_ACCOUNT_CONTEXT_FILE", contextPath);
      vi.stubEnv("OKOU_TOKEN", capturedRunToken());
      vi.stubEnv("OKOU_CHAT_THREAD_ID", THREAD_UUID);
      writeRunConnectorAccountContext(contextPath, []);
      server.use(
        stubSearch([
          builtin("google-sheets", "Google Sheets"),
          builtin("sheetdb", "SheetDB"),
        ]),
      );
    });

    it("offers command templates for services that are not admitted to the run", async () => {
      await searchCommand.parseAsync(["node", "cli", "sheet"]);

      const output = mockConsoleLog.mock.calls.flat().join("\n");
      expect(output).toContain(
        "okou connector search google-sheets --limit 1 --callback-prompt",
      );
      expect(output).toContain(
        "okou connector search sheetdb --limit 1 --callback-prompt",
      );
      expect(output).toContain("--callback-prompt");
      expect(output).not.toContain("/connectors/");
    });

    it("returns a command instead of a bare Chat link when a single match lacks a next step", async () => {
      server.use(stubSearch([builtin("sheetdb", "SheetDB")]));
      await searchCommand.parseAsync([
        "node",
        "cli",
        "sheetdb",
        "--limit",
        "1",
        "--json",
      ]);
      const result: unknown = JSON.parse(
        mockConsoleLog.mock.calls.flat().join("\n"),
      );
      expect(result).toMatchObject({
        actions: [
          {
            command: expect.stringContaining(
              "okou connector search sheetdb --limit 1 --callback-prompt",
            ),
          },
        ],
      });
      expect(result).not.toHaveProperty("actions.0.url");
    });

    it("preserves the task in a callback link scoped to the current chat and configured app origin", async () => {
      server.use(stubSearch([builtin("google-sheets", "Google Sheets")]));
      vi.stubEnv("OKOU_APP_URL", "https://app.example.com");
      const callbackPrompt =
        "Check Google Sheets access, then review the user's Q3 budget & summarize it.";

      await searchCommand.parseAsync([
        "node",
        "cli",
        "google-sheets",
        "--limit",
        "1",
        "--callback-prompt",
        callbackPrompt,
      ]);

      const output = mockConsoleLog.mock.calls.flat().join("\n");
      const link = output.match(/\[Connect Google Sheets\]\(([^)]+)\)/u);
      expect(link).not.toBeNull();
      const url = new URL(link![1]!);
      expect(url.origin).toBe("https://app.example.com");
      expect(url.pathname).toBe("/connectors/google-sheets/connect");
      expect(Object.fromEntries(url.searchParams)).toEqual({
        threadId: THREAD_UUID,
        callbackPrompt,
      });
      expect(output).not.toContain("/connectors/sheetdb/");
    });

    it("rejects a callback when the search matches multiple connectors", async () => {
      await expect(
        searchCommand.parseAsync([
          "node",
          "cli",
          "sheet",
          "--callback-prompt",
          "Continue reviewing the spreadsheet",
        ]),
      ).rejects.toThrow("process.exit called");

      expect(mockConsoleError.mock.calls.flat().join("\n")).toContain(
        "--callback-prompt requires a single connector match",
      );
      expect(mockConsoleLog.mock.calls.flat().join("\n")).not.toContain(
        "callbackPrompt=",
      );
    });

    it("offers the selected Chat account's callback when a scope update kept it out of the Run", async () => {
      const connector = customConnector();
      const target = {
        kind: "custom",
        customConnectorId: connector.id,
      } as const;
      server.use(
        stubSearch([customResult(connector)]),
        stubRunConnectorAccountInventory({
          accounts: [
            {
              target,
              connectionId: RUN_CONNECTION_ID,
              displayName: "Work",
              enabled: true,
              isCurrent: true,
              isDefault: false,
            },
          ],
        }),
        stubRunConnectorAccountInspection([
          {
            kind: "available",
            target,
            connectionId: RUN_CONNECTION_ID,
            authMethod: "oauth",
            connectionStatus: "reconnect-required",
            reconnectReason: null,
            supportsReconnectCard: true,
            displayName: "Work",
            externalId: null,
            externalUsername: null,
            externalEmail: null,
            configuredFieldKeys: [],
            missingRequiredFields: [],
          },
        ]),
      );
      await searchCommand.parseAsync([
        "node",
        "cli",
        `custom:${connector.id}`,
        "--limit",
        "1",
        "--callback-prompt",
        "Resume export",
        "--json",
      ]);
      expect(
        JSON.parse(mockConsoleLog.mock.calls.flat().join("\n")),
      ).toMatchObject({
        connectors: [
          {
            availableForRun: false,
            account: { state: "not-admitted", connectionId: null },
          },
        ],
        actions: [
          {
            url: `http://localhost:3000/connectors/custom:${connector.id}/reconnect/${RUN_CONNECTION_ID}?callbackPrompt=Resume+export&threadId=${THREAD_UUID}`,
            supportsCallback: true,
          },
        ],
      });
    });

    it("uses connector settings for custom connector setup", async () => {
      server.use(stubRunConnectorAccountInventory({ accounts: [] }));
      const connector = customConnector();
      server.use(stubSearch([customResult(connector)]));

      await searchCommand.parseAsync(["node", "cli", connector.slug]);

      const output = mockConsoleLog.mock.calls.flat().join("\n");
      expect(output).toContain(
        `[Review ${connector.displayName} accounts](http://localhost:3000/connectors)`,
      );
      expect(output).not.toContain(`/connectors/${connector.slug}/authorize`);
    });

    it("directs an unadmitted managed feishu connector to its custom connect landing page with callback support", async () => {
      server.use(stubRunConnectorAccountInventory({ accounts: [] }));
      const connector = customConnector({
        slug: "_feishu-11111111-1111-4111-8111-111111111111",
        displayName: "Feishu-Okou",
      });
      server.use(stubSearch([customResult(connector, true)]));

      vi.stubEnv("OKOU_CHAT_THREAD_ID", "");
      await searchCommand.parseAsync(["node", "cli", "feishu"]);
      const text = mockConsoleLog.mock.calls.flat().join("\n");
      expect(text).toContain(
        `[Connect Feishu-Okou](http://localhost:3000/connectors/${connector.slug}/connect)`,
      );

      mockConsoleLog.mockClear();
      vi.stubEnv("OKOU_CHAT_THREAD_ID", THREAD_UUID);
      await searchCommand.parseAsync(["node", "cli", "feishu"]);
      const webChatText = mockConsoleLog.mock.calls.flat().join("\n");
      expect(webChatText).toContain(
        `Connect Feishu-Okou: okou connector search ${connector.slug} --limit 1 --callback-prompt "SOMETHING_AGENT_WANT_TO_BE_CALLBACK"`,
      );

      mockConsoleLog.mockClear();
      await searchCommand.parseAsync([
        "node",
        "cli",
        connector.slug,
        "--limit",
        "1",
        "--callback-prompt",
        "Continue Feishu lookup",
        "--json",
      ]);
      expect(
        JSON.parse(mockConsoleLog.mock.calls.flat().join("\n")),
      ).toMatchObject({
        actions: [
          {
            url: `http://localhost:3000/connectors/${connector.slug}/connect?callbackPrompt=Continue+Feishu+lookup&threadId=${THREAD_UUID}`,
            supportsCallback: true,
          },
        ],
      });
    });

    it("directs a reconnect-required managed feishu connector to its exact custom reconnect landing page", async () => {
      const connector = customConnector({
        slug: "_feishu-11111111-1111-4111-8111-111111111111",
        displayName: "Feishu-Okou",
      });
      const target = {
        kind: "custom" as const,
        customConnectorId: connector.id,
      };
      vi.stubEnv("OKOU_CHAT_THREAD_ID", THREAD_UUID);
      server.use(
        stubSearch([customResult(connector, true)]),
        stubRunConnectorAccountInventory({
          chatThreadId: THREAD_UUID,
          accounts: [
            {
              target,
              connectionId: RUN_CONNECTION_ID,
              displayName: null,
              enabled: true,
              isCurrent: true,
              isDefault: true,
            },
          ],
        }),
        stubRunConnectorAccountInspection([
          {
            kind: "available",
            connectionId: RUN_CONNECTION_ID,
            target,
            authMethod: "oauth",
            connectionStatus: "reconnect-required",
            reconnectReason: "authorization_expired_or_revoked",
            supportsReconnectCard: true,
            displayName: null,
            externalId: "ou_ethan",
            externalUsername: "Ethan",
            externalEmail: null,
            configuredFieldKeys: [],
            missingRequiredFields: [],
          },
        ]),
      );

      await searchCommand.parseAsync([
        "node",
        "cli",
        `custom:${connector.id}`,
        "--limit",
        "1",
        "--callback-prompt",
        "Resume Feishu task",
        "--json",
      ]);
      expect(
        JSON.parse(mockConsoleLog.mock.calls.flat().join("\n")),
      ).toMatchObject({
        actions: [
          {
            url: `http://localhost:3000/connectors/custom:${connector.id}/reconnect/${RUN_CONNECTION_ID}?callbackPrompt=Resume+Feishu+task&threadId=${THREAD_UUID}`,
            supportsCallback: true,
          },
        ],
      });
    });

    it("keeps non-managed connectors with a _feishu- prefix on standard Connectors settings", async () => {
      server.use(stubRunConnectorAccountInventory({ accounts: [] }));
      const connector = customConnector({
        slug: "_feishu-custom-user-api",
        displayName: "Custom Feishu Proxy",
      });
      server.use(stubSearch([customResult(connector, false)]));

      await searchCommand.parseAsync(["node", "cli", connector.slug]);
      const output = mockConsoleLog.mock.calls.flat().join("\n");
      expect(output).toContain(
        `[Review Custom Feishu Proxy accounts](http://localhost:3000/connectors)`,
      );
    });
  });

  describe("auth method feature flag filtering", () => {
    it("uses the server-visible catalog for feature-gated oauth connectors", async () => {
      server.use(stubSearch([builtin("google-ads")]));

      await searchCommand.parseAsync(["node", "cli", "google ads"]);

      const lines = mockConsoleLog.mock.calls.flat() as string[];
      const dataRows = findDataRows(lines);
      expect(dataRows[0]).toMatch(/^google-ads\s/);
    });
  });

  describe("error handling", () => {
    it("surfaces auth errors from connector search", async () => {
      server.use(
        http.get(searchUrl, () => {
          return HttpResponse.json(
            {
              error: { message: "Not authenticated", code: "UNAUTHORIZED" },
            },
            { status: 401 },
          );
        }),
      );

      await expect(async () => {
        await searchCommand.parseAsync(["node", "cli", "github"]);
      }).rejects.toThrow("process.exit called");

      expect(mockConsoleError).toHaveBeenCalledWith(
        expect.stringContaining("Authentication failed"),
      );
    });

    it("fails visibly when the saved-account directory is unavailable", async () => {
      server.use(
        http.get("http://localhost:3000/api/connectors/connected", () => {
          return HttpResponse.json(
            {
              error: {
                message: "Saved-account directory unavailable",
                code: "UNAVAILABLE",
              },
            },
            { status: 503 },
          );
        }),
      );

      await expect(
        searchCommand.parseAsync(["node", "cli", "github", "--json"]),
      ).rejects.toThrow("process.exit called");

      expect(mockConsoleError.mock.calls.flat().join("\n")).toContain(
        "Saved-account directory unavailable",
      );
      expect(mockConsoleLog).not.toHaveBeenCalled();
      expect(mockExit).toHaveBeenCalledWith(1);
    });
  });
});
