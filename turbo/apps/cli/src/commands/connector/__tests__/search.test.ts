import { capturedRunToken } from "../../../test/fixtures/captured-run-token";
/**
 * Tests for okou connector search command
 *
 * Tests command-level behavior via parseAsync() following CLI testing principles:
 * - Entry point: command.parseAsync()
 * - Mock (external): Web API via MSW
 * - Real (internal): All CLI code, scoring algorithm, formatters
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
import {
  authCodeMethod,
  catalogItem,
  manualAuthMethod,
  stubConnectorCatalog,
} from "../../__tests__/helpers/connector-catalog";
import {
  customConnector,
  customMcpConnector,
  stubCustomConnectors,
} from "../../__tests__/helpers/custom-connectors";
import {
  stubRunConnectorAccountInspection,
  stubRunConnectorAccountInventory,
  writeRunConnectorAccountContext,
} from "../../__tests__/helpers/run-connector-accounts";

const RUN_CONNECTION_ID = "11111111-1111-4111-8111-111111111111";
const THREAD_UUID = "22222222-2222-4222-8222-222222222222";

function stubConnectors(savedSlugs: readonly string[]) {
  server.use(stubConnectedConnectors(savedSlugs));
  return stubConnectorCatalog(
    [...new Set(["github", "mercury", ...savedSlugs])].map((connectorSlug) => {
      return catalogItem({
        connectorSlug,
        authMethods: [authCodeMethod("oauth")],
        tags: connectorSlug === "github" ? ["vcs"] : [],
      });
    }),
  );
}

function stubAvailableConnectors(connectorSlugs: string[]) {
  server.use(stubConnectedConnectors([]));
  return stubConnectorCatalog(
    connectorSlugs.map((connectorSlug) => {
      return catalogItem({
        connectorSlug,
        label: connectorSlug.replaceAll("-", " "),
        authMethods: [authCodeMethod("oauth")],
        tags: connectorSlug === "google-ads" ? ["ads"] : [],
      });
    }),
  );
}

function findDataRows(lines: readonly string[]): string[] {
  const contextIndex = lines.indexOf("Connection context:");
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
    server.use(
      stubCustomConnectors([]),

      stubConnectedConnectors([]),
    );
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
        stubConnectorCatalog([
          catalogItem({ connectorSlug: "acme", label: "Acme Builtin" }),
        ]),
        stubCustomConnectors([custom, mcp]),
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
      server.use(
        stubAvailableConnectors([
          "google-ads",
          "google-calendar",
          "google-docs",
        ]),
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
      expect(json).toMatchObject({
        total: 3,
        query: { limit: 1 },
        connectors: [expect.objectContaining({ slug: expect.any(String) })],
      });
    });

    it("returns a parseable empty result without guidance prose", async () => {
      server.use(stubConnectors([]));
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
      vi.stubEnv("OKOU_TOKEN", capturedRunToken(["connector:read"]));
      writeRunConnectorAccountContext(contextPath, [
        { ...target, connectionId: RUN_CONNECTION_ID },
      ]);
      server.use(
        stubConnectorCatalog([catalogItem({ connectorSlug: "github" })]),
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
      vi.stubEnv("OKOU_TOKEN", capturedRunToken(["connector:read"]));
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
      server.use(
        stubConnectorCatalog([catalogItem({ connectorSlug: "github" })]),

        stubRunConnectorAccountInspection([]),
      );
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
      vi.stubEnv("OKOU_TOKEN", capturedRunToken(["connector:read"]));
      vi.stubEnv("OKOU_CHAT_THREAD_ID", THREAD_UUID);
      writeRunConnectorAccountContext(contextPath, []);
      server.use(
        stubConnectorCatalog([catalogItem({ connectorSlug: "github" })]),
      );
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
      expect(output).not.toContain("No exact match");
      expect(output).toContain("Supported connector matches:");
      expect(output).not.toContain("Showing top");
      expect(output).not.toContain("AUTHORIZED FOR");
      expect(output).not.toContain("LABEL");
      expect(output).toContain("SAVED ACCOUNTS");
      expect(output).toContain("ACCOUNT STATUS");

      const dataRows = findDataRows(lines);
      expect(dataRows[0]).toMatch(/^github\s/);
    });

    it("does not match private environment names (GH_TOKEN)", async () => {
      await searchCommand.parseAsync(["node", "cli", "GH_TOKEN"]);

      const lines = mockConsoleLog.mock.calls.flat() as string[];
      const output = lines.join("\n");
      expect(output).toContain("No matches found.");
      const dataRows = findDataRows(lines);
      expect(dataRows).toHaveLength(0);
    });

    it("does not match private secret names (GH_API_KEY)", async () => {
      await searchCommand.parseAsync(["node", "cli", "GH_API_KEY"]);

      const lines = mockConsoleLog.mock.calls.flat() as string[];
      const output = lines.join("\n");
      expect(output).toContain("No matches found.");
      const dataRows = findDataRows(lines);
      expect(dataRows).toHaveLength(0);
    });

    it("matches multiple connectors by shared tag vcs", async () => {
      await searchCommand.parseAsync(["node", "cli", "vcs"]);

      const lines = mockConsoleLog.mock.calls.flat() as string[];
      const output = lines.join("\n");
      expect(output).toContain("No exact match. Showing closest:");
      const dataRows = findDataRows(lines);
      const slugs = dataRows.map((row) => {
        return row.split(/\s+/)[0];
      });
      expect(slugs).toContain("github");
      expect(slugs).toContain("gitlab");
    });

    it("ranks tag-exact above slug-substring above tag-substring", async () => {
      // Keyword "chat" exercises three scoring tiers against the real catalog
      // and pins the priority ordering contract so future refactors of
      // scoreConnector cannot silently reorder them:
      //   - microsoft-365, slack: tag-exact "chat" => 70, sorted by slug
      //   - chatwoot: slug-substring "chatwoot"    => 50
      //   - openai:   tag-substring "chatgpt"      => 25
      await searchCommand.parseAsync(["node", "cli", "chat", "--limit", "10"]);

      const lines = mockConsoleLog.mock.calls.flat() as string[];
      const dataRows = findDataRows(lines);
      const slugs = dataRows.map((row) => {
        return row.split(/\s+/)[0];
      });
      const microsoft365Idx = slugs.indexOf("microsoft-365");
      const slackIdx = slugs.indexOf("slack");
      const chatwootIdx = slugs.indexOf("chatwoot");
      const openaiIdx = slugs.indexOf("openai");
      expect(microsoft365Idx).toBe(0);
      expect(slackIdx).toBe(1);
      expect(chatwootIdx).toBeGreaterThan(slackIdx);
      expect(openaiIdx).toBeGreaterThan(chatwootIdx);
    });

    it("prints No matches found for an unknown keyword", async () => {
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
        stubCustomConnectors([connector]),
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
      server.use(stubCustomConnectors([connector]));

      await searchCommand.parseAsync(["node", "cli", "custom"]);

      const lines = mockConsoleLog.mock.calls.flat() as string[];
      expect(findDataRows(lines)).toContainEqual(
        expect.stringMatching(new RegExp(`^${connector.slug}\\s`, "u")),
      );
    });

    it("returns every supported match by default", async () => {
      server.use(
        stubAvailableConnectors(["sheet-alpha", "sheet-beta", "sheet-gamma"]),
      );

      await searchCommand.parseAsync(["node", "cli", "sheet"]);

      const lines = mockConsoleLog.mock.calls.flat() as string[];
      const output = lines.join("\n");
      expect(output).toContain("Supported connector matches: 3.");
      expect(output).not.toContain("Showing top");
      expect(findDataRows(lines)).toHaveLength(3);
    });

    it("caps at --limit and reports the supported match count", async () => {
      await searchCommand.parseAsync(["node", "cli", "api", "--limit", "3"]);

      const lines = mockConsoleLog.mock.calls.flat() as string[];
      const output = lines.join("\n");
      expect(output).toMatch(
        /Supported connector matches: \d+\. Showing top 3:/,
      );
      const dataRows = findDataRows(lines);
      expect(dataRows).toHaveLength(3);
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
      server.use(stubConnectors(["github"]));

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
      server.use(stubConnectors([]));

      await searchCommand.parseAsync(["node", "cli", "github"]);

      const output = mockConsoleLog.mock.calls.flat().join("\n");
      expect(output).toContain("(no saved accounts)");
      expect(output).toContain(
        "http://localhost:3000/connectors/github/connect",
      );
    });

    it("does not infer health, defaults, scopes, or authorization from directory membership", async () => {
      server.use(stubConnectors(["github"]));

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
          vi.stubEnv("OKOU_TOKEN", capturedRunToken(["connector:read"]));
          writeRunConnectorAccountContext(contextPath, [
            { ...target, connectionId: RUN_CONNECTION_ID },
          ]);
          server.use(
            stubConnectorCatalog([
              catalogItem({
                connectorSlug: "openai",
                authMethods: [manualAuthMethod()],
              }),
            ]),
            stubCustomConnectors([custom]),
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
      vi.stubEnv("OKOU_TOKEN", capturedRunToken(["connector:read"]));
      writeRunConnectorAccountContext(contextPath, [
        {
          kind: "builtin",
          connectorSlug: "github",
          connectionId: RUN_CONNECTION_ID,
        },
      ]);
      server.use(
        stubConnectorCatalog([
          catalogItem({
            connectorSlug: "github",
            label: "GitHub",
            tags: ["vcs"],
            authMethods: [authCodeMethod("oauth")],
          }),
        ]),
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
      vi.stubEnv("OKOU_TOKEN", capturedRunToken(["connector:read"]));
      writeRunConnectorAccountContext(contextPath, [
        {
          kind: "custom",
          customConnectorId: definition.id,
          connectionId: RUN_CONNECTION_ID,
        },
      ]);
      server.use(
        stubConnectorCatalog([]),
        stubCustomConnectors([definition]),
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

      expect(
        (mockConsoleLog.mock.calls.flat() as string[]).join("\n"),
      ).toContain("Custom run account B");
    });

    it("returns every supported run match and distinguishes availability", async () => {
      vi.stubEnv("OKOU_CONNECTOR_ACCOUNT_CONTEXT_FILE", contextPath);
      vi.stubEnv("OKOU_TOKEN", capturedRunToken(["connector:read"]));
      writeRunConnectorAccountContext(contextPath, [
        {
          kind: "builtin",
          connectorSlug: "google-sheets",
          connectionId: RUN_CONNECTION_ID,
        },
      ]);
      server.use(
        stubConnectorCatalog([
          catalogItem({
            connectorSlug: "google-sheets",
            label: "Google Sheets",
          }),
          catalogItem({ connectorSlug: "sheetdb", label: "SheetDB" }),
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
      expect(output).toContain("Supported connector matches: 2.");
      expect(output).toContain("AVAILABLE THIS RUN");
      expect(findDataRows(lines)).toHaveLength(2);
      expect(output).toMatch(/google-sheets\s+yes\s+Sheets account/u);
      expect(output).toMatch(/sheetdb\s+no \(not admitted\)\s+-/u);
    });

    it("retains a deleted exact ID and fails closed for missing legacy context", async () => {
      vi.stubEnv("OKOU_CONNECTOR_ACCOUNT_CONTEXT_FILE", contextPath);
      vi.stubEnv("OKOU_TOKEN", capturedRunToken(["connector:read"]));
      writeRunConnectorAccountContext(contextPath, [
        {
          kind: "builtin",
          connectorSlug: "github",
          connectionId: RUN_CONNECTION_ID,
        },
      ]);
      server.use(
        stubConnectorCatalog([
          catalogItem({ connectorSlug: "github", label: "GitHub" }),
        ]),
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

  describe("connection guidance", () => {
    beforeEach(() => {
      vi.stubEnv("OKOU_CONNECTOR_ACCOUNT_CONTEXT_FILE", contextPath);
      vi.stubEnv("OKOU_TOKEN", capturedRunToken(["connector:read"]));
      vi.stubEnv("OKOU_CHAT_THREAD_ID", THREAD_UUID);
      writeRunConnectorAccountContext(contextPath, []);
      server.use(
        stubConnectorCatalog([
          catalogItem({
            connectorSlug: "google-sheets",
            label: "Google Sheets",
          }),
          catalogItem({ connectorSlug: "sheetdb", label: "SheetDB" }),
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
        stubCustomConnectors([connector]),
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
      server.use(stubConnectorCatalog([]), stubCustomConnectors([connector]));

      await searchCommand.parseAsync(["node", "cli", connector.slug]);

      const output = mockConsoleLog.mock.calls.flat().join("\n");
      expect(output).toContain(
        `[Review ${connector.displayName} accounts](http://localhost:3000/connectors)`,
      );
      expect(output).not.toContain(`/connectors/${connector.slug}/authorize`);
    });
  });

  describe("auth method feature flag filtering", () => {
    it("uses the server-visible catalog for feature-gated oauth connectors", async () => {
      server.use(stubAvailableConnectors(["google-ads"]));

      await searchCommand.parseAsync(["node", "cli", "google ads"]);

      const lines = mockConsoleLog.mock.calls.flat() as string[];
      const dataRows = findDataRows(lines);
      expect(dataRows[0]).toMatch(/^google-ads\s/);
    });
  });

  describe("error handling", () => {
    it("surfaces auth errors from the public connector catalog", async () => {
      server.use(
        http.get("http://localhost:3000/api/connector-catalog", () => {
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
