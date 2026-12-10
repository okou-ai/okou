import { mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

import type { ConnectorAccountConnection } from "@okouai/api-contracts/contracts/connector-accounts";
import {
  CONNECTOR_CHECK_AWS_CONTEXT_HEADER,
  CONNECTOR_CHECK_AWS_CONTEXT_INSUFFICIENT,
  connectorCheckRequestBodySchema,
  type ConnectorCheckDiagnosticResult,
  type ConnectorCheckPolicy,
  type ConnectorCheckRequestBody,
} from "@okouai/api-contracts/contracts/connector-check";
import chalk from "chalk";
import { HttpResponse, http } from "msw";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

import {
  stubRunConnectorAccountInspection,
  stubRunConnectorAccountInventory,
  writeRunConnectorAccountContext,
} from "../../__tests__/helpers/run-connector-accounts";
import { server } from "../../../mocks/server";
import {
  connectorAccount,
  stubConnectorAccounts,
} from "../../__tests__/helpers/connector-accounts";
import {
  catalogItem,
  stubConnectorCatalog,
} from "../../__tests__/helpers/connector-catalog";
import { checkConnectorCommand } from "../check";

const API_BASE_URL = "https://app.okou.ai";
const SELECTED_CONNECTION_ID = "00000000-0000-4000-8000-000000000099";

type ResolvedDiagnostic = Extract<
  ConnectorCheckDiagnosticResult,
  { readonly outcome: "resolved" }
>;
type ResolvedUrlDiagnostic = Extract<
  ResolvedDiagnostic,
  { readonly mode: "url" }
>;
type ResolvedEnvironmentDiagnostic = Extract<
  ResolvedDiagnostic,
  { readonly mode: "environment" }
>;
type ConnectorIdentity = ResolvedDiagnostic["connector"];
type ConnectorRun = ResolvedDiagnostic["run"];

function buildOkouToken(
  overrides: Partial<{
    readonly userId: string;
    readonly runId: string;
    readonly orgId: string;
    readonly scope: string;
    readonly capabilities: string[];
  }> = {},
): string {
  const payload = {
    userId: "user-1",
    runId: "run-abc-123",
    orgId: "org-1",
    scope: "okou",
    capabilities: ["connector:read", "agent-run:read"],
    iat: Math.floor(Date.now() / 1000),
    exp: Math.floor(Date.now() / 1000) + 3600,
    ...overrides,
  };
  const header = Buffer.from(JSON.stringify({ alg: "HS256" })).toString(
    "base64url",
  );
  const body = Buffer.from(JSON.stringify(payload)).toString("base64url");
  return `vm0_sandbox_${header}.${body}.test-signature`;
}

function connectorIdentity(
  overrides: Partial<ConnectorIdentity> = {},
): ConnectorIdentity {
  return {
    target: { kind: "builtin", connectorSlug: "github" },
    label: "GitHub",
    visibility: "available",
    credentialResolution: "network-boundary",
    ...overrides,
  };
}

function resolvedEnvironment(
  options: {
    readonly connector?: ConnectorIdentity;
    readonly environmentName?: string;
    readonly run?: ConnectorRun;
    readonly permission?: ConnectorCheckPolicy | null;
  } = {},
): ResolvedEnvironmentDiagnostic {
  return {
    outcome: "resolved",
    mode: "environment",
    connector: options.connector ?? connectorIdentity(),
    environmentName: options.environmentName ?? "GH_TOKEN",
    run: options.run ?? {
      status: "configured",
      bases: ["https://api.github.com", "https://uploads.github.com"],
    },
    permission: options.permission ?? null,
  };
}

function resolvedUrl(
  options: {
    readonly connector?: ConnectorIdentity;
    readonly environmentNames?: string[] | null;
    readonly run?: ConnectorRun;
    readonly method?: string;
    readonly base?: string;
    readonly relativePath?: string;
    readonly permission?: ResolvedUrlDiagnostic["permission"];
  } = {},
): ResolvedUrlDiagnostic {
  return {
    outcome: "resolved",
    mode: "url",
    connector: options.connector ?? connectorIdentity(),
    environmentNames:
      options.environmentNames === undefined
        ? ["GITHUB_TOKEN"]
        : options.environmentNames,
    run: options.run ?? {
      status: "configured",
      bases: ["https://api.github.com", "https://uploads.github.com"],
    },
    method: options.method ?? "GET",
    base: options.base ?? "https://api.github.com",
    relativePath: options.relativePath ?? "/repos/okou-ai/okou",
    permission: options.permission ?? {
      kind: "matched",
      permissions: [
        {
          name: "contents:read",
          policy: { outcome: "allow", basis: "allow-list" },
        },
      ],
    },
  };
}

function builtinAccount(
  connectorSlug: string,
  connectionStatus: ConnectorAccountConnection["connectionStatus"] = "connected",
): ConnectorAccountConnection {
  return connectorAccount(
    { kind: "builtin", connectorSlug },
    {
      id: "00000000-0000-4000-8000-000000000002",
      authMethod: "oauth",
      externalId: "external-1",
      externalUsername: "user",
      externalEmail: "user@example.com",
      oauthScopes: ["repo"],
      connectionStatus,
      reconnectReason:
        connectionStatus === "reconnect-required"
          ? "authorization_expired_or_revoked"
          : null,
      tokenExpiresAt: null,
      createdAt: "2026-01-01T00:00:00Z",
      updatedAt: "2026-01-01T00:00:00Z",
    },
  );
}

function diagnosticEndpoint(baseUrl = API_BASE_URL): string {
  return `${baseUrl}/api/connectors/diagnostics/check`;
}

function stubDiagnostic(
  result: ConnectorCheckDiagnosticResult,
  onRequest?: (body: unknown) => void,
  baseUrl = API_BASE_URL,
  awsContextHeader?: string,
): void {
  if (result.outcome === "unknown-connector") {
    server.use(
      stubConnectorCatalog(
        [catalogItem({ connectorSlug: "missing-connector" })],
        baseUrl,
      ),
    );
  }
  if ("connector" in result && result.connector.target.kind === "builtin") {
    server.use(
      stubConnectorCatalog(
        [
          catalogItem({
            connectorSlug: result.connector.target.connectorSlug,
            label: result.connector.label,
          }),
          ...(result.connector.target.connectorSlug === "slack"
            ? []
            : [catalogItem({ connectorSlug: "slack", label: "Slack" })]),
        ],
        baseUrl,
      ),
    );
  }
  server.use(
    http.post(diagnosticEndpoint(baseUrl), async ({ request }) => {
      const responseInit =
        awsContextHeader === undefined
          ? undefined
          : {
              headers: {
                [CONNECTOR_CHECK_AWS_CONTEXT_HEADER]: awsContextHeader,
              },
            };
      const body: unknown = await request.json();
      onRequest?.(body);
      connectorCheckRequestBodySchema.parse(body);
      return HttpResponse.json(result, responseInit);
    }),
  );
}

function stubDefaultBuiltinAccount(
  connectorSlug: string,
  response: ConnectorAccountConnection | null = builtinAccount(connectorSlug),
  onRequest?: () => void,
  baseUrl = API_BASE_URL,
): void {
  server.use(
    stubConnectorAccounts(
      response === null ? [] : [response],
      baseUrl,
      onRequest,
    ),
  );
}

function stubAllowedChatConnectors(
  allowedConnectorSlugs: string[],
  onRequest?: () => void,
  baseUrl = API_BASE_URL,
): void {
  server.use(
    stubRunConnectorAccountInventory(
      {
        accounts: allowedConnectorSlugs.map((connectorSlug, index) => {
          return {
            target: { kind: "builtin", connectorSlug },
            connectionId: `00000000-0000-4000-8000-${(index + 1).toString().padStart(12, "0")}`,
            displayName: "Chat current account",
            enabled: true,
            isCurrent: true,
            isDefault: true,
          };
        }),
      },
      baseUrl,
      onRequest,
    ),
  );
}

function stubResolvedDependencies(
  connectorSlug = "github",
  options: {
    readonly connector?: ConnectorAccountConnection | null;
    readonly allowedConnectorSlugs?: string[];
    readonly baseUrl?: string;
  } = {},
): void {
  const baseUrl = options.baseUrl ?? API_BASE_URL;
  stubDefaultBuiltinAccount(
    connectorSlug,
    options.connector === undefined
      ? builtinAccount(connectorSlug)
      : options.connector,
    undefined,
    baseUrl,
  );
  stubAllowedChatConnectors(
    options.allowedConnectorSlugs ?? [connectorSlug],
    undefined,
    baseUrl,
  );
}

describe("okou connector check command", () => {
  const mockExit = vi.spyOn(process, "exit").mockImplementation((() => {
    throw new Error("process.exit called");
  }) as never);
  const mockConsoleLog = vi.spyOn(console, "log").mockImplementation(() => {});
  const mockConsoleError = vi
    .spyOn(console, "error")
    .mockImplementation(() => {});
  let directory = "";
  let contextPath = "";

  function setRunAccount(
    connectorSlug: string,
    connectionStatus: ConnectorAccountConnection["connectionStatus"] | null,
    options: {
      readonly connectionId?: string;
      readonly label?: string;
      readonly origin?: string;
      readonly configurationReason?: ConnectorAccountConnection["reconnectReason"];
      readonly missingRequiredFields?: string[];
      readonly authMethod?: string;
    } = {},
  ): void {
    const connectionId = options.connectionId ?? SELECTED_CONNECTION_ID;
    const target = { kind: "builtin" as const, connectorSlug };
    writeRunConnectorAccountContext(contextPath, [
      {
        ...target,
        connectionId: connectionStatus === null ? null : connectionId,
      },
    ]);
    server.use(
      stubRunConnectorAccountInspection(
        connectionStatus === null
          ? []
          : [
              {
                missingRequiredFields: options.missingRequiredFields ?? [],
                configuredFieldKeys: [],
                kind: "available",
                target,
                connectionId,
                authMethod: options.authMethod ?? "oauth",
                displayName: options.label ?? "Run-selected account",
                externalId: "run-external-id",
                externalUsername: "run-user",
                externalEmail: "run@example.com",
                connectionStatus,
                reconnectReason:
                  options.configurationReason ??
                  (connectionStatus === "reconnect-required"
                    ? "authorization_expired_or_revoked"
                    : null),
              },
            ],
        options.origin ?? API_BASE_URL,
      ),
    );
  }

  beforeEach(() => {
    directory = mkdtempSync(join(tmpdir(), "okou-check-run-account-"));
    contextPath = join(directory, "context.json");
    vi.unstubAllEnvs();
    vi.clearAllMocks();
    chalk.level = 0;
    vi.stubEnv("OKOU_API_BACKEND_URL", API_BASE_URL);
    vi.stubEnv("OKOU_TOKEN", buildOkouToken());
    vi.stubEnv("OKOU_CONNECTOR_ACCOUNT_CONTEXT_FILE", contextPath);
    vi.stubEnv("OKOU_CHAT_THREAD_ID", "");
    vi.stubEnv("GH_TOKEN", "");
    vi.stubEnv("GITHUB_TOKEN", "");
    checkConnectorCommand.setOptionValue("json", false);
    setRunAccount("github", "connected");
    stubAllowedChatConnectors(["github"]);
  });

  afterEach(() => {
    rmSync(directory, { recursive: true, force: true });
    process.exitCode = undefined;
  });

  function getOutput(): string {
    return mockConsoleLog.mock.calls.flat().join("\n");
  }

  function getErrorOutput(): string {
    return mockConsoleError.mock.calls.flat().join("\n");
  }

  async function expectCommandFailure(args: string[]): Promise<void> {
    await expect(
      checkConnectorCommand.parseAsync(["node", "cli", ...args]),
    ).rejects.toThrow("process.exit called");
    expect(mockExit).toHaveBeenCalledWith(1);
  }

  it.each([false, true])(
    "shows Chat allowance separately from the exact Run account (JSON: %s)",
    async (json) => {
      vi.stubEnv(
        "OKOU_TOKEN",
        buildOkouToken({
          capabilities: [
            "connector:read",
            "agent-run:read",
            "connector-account:switch",
          ],
        }),
      );
      stubDiagnostic(resolvedEnvironment());
      stubAllowedChatConnectors(["github"]);
      await checkConnectorCommand.parseAsync([
        "node",
        "cli",
        "--env-name",
        "GH_TOKEN",
        ...(json ? ["--json"] : []),
      ]);
      expect(getOutput()).toContain(
        json ? '"allowedInChat": true' : "has an allowed account in this Chat",
      );
      expect(getOutput()).toContain(SELECTED_CONNECTION_ID);
      expect(getOutput()).not.toContain("Chat current account");
    },
  );

  describe("current-member account diagnostics", () => {
    const target = { kind: "builtin", connectorSlug: "github" } as const;
    const account = connectorAccount(target, {
      id: "00000000-0000-4000-8000-000000000003",
    });

    beforeEach(() => {
      vi.stubEnv("OKOU_TOKEN", "test-session-token");
      vi.stubEnv("OKOU_CONNECTOR_ACCOUNT_CONTEXT_FILE", "");
      stubDiagnostic(resolvedEnvironment({ run: { status: "not-scoped" } }));
    });

    it.each([
      {
        name: "empty inventory",
        accounts: [],
        message: "Current account status: not connected.",
        action: "/connectors/github/connect",
      },
      {
        name: "saved accounts without a default",
        accounts: [{ ...account, isDefault: false }],
        message: "Current account status: default account required.",
        action: "[Manage GitHub accounts]",
      },
      {
        name: "incomplete setup",
        accounts: [
          {
            ...account,
            connectionStatus: "reconnect-required" as const,
            reconnectReason: "configuration_incomplete" as const,
            missingRequiredFields: ["apiKey"],
          },
        ],
        message: "Current account status: missing apiKey.",
        action: "[Reconnect GitHub]",
      },
      {
        name: "invalid setup",
        accounts: [
          {
            ...account,
            connectionStatus: "reconnect-required" as const,
            reconnectReason: "configuration_invalid" as const,
          },
        ],
        message: "Current account status: configuration invalid.",
        action: "[Reconnect GitHub]",
      },
      {
        name: "unavailable scope review",
        accounts: [{ ...account, scopeMismatch: undefined }],
        message: "Current account status: account review required.",
        action: "[Manage GitHub accounts]",
      },
    ])("reports $name without claiming an active account", async (scenario) => {
      server.use(stubConnectorAccounts(scenario.accounts, API_BASE_URL));

      await checkConnectorCommand.parseAsync([
        "node",
        "cli",
        "--env-name",
        "GH_TOKEN",
      ]);

      expect(getOutput()).toContain(scenario.message);
      expect(getOutput()).toContain(scenario.action);
      expect(getOutput()).not.toContain("connected and active");
      if (scenario.accounts.length > 0) {
        expect(getOutput()).not.toContain("/connectors/github/connect");
      }
    });

    it("keeps an unavailable current inventory distinct from an empty one", async () => {
      server.use(
        http.get(`${API_BASE_URL}/api/connector-accounts/connections`, () => {
          return HttpResponse.json(
            { error: { message: "Connector not found", code: "NOT_FOUND" } },
            { status: 404 },
          );
        }),
      );

      await checkConnectorCommand.parseAsync([
        "node",
        "cli",
        "--env-name",
        "GH_TOKEN",
      ]);

      expect(getOutput()).toContain(
        "Current account status: account status unavailable.",
      );
      expect(getOutput()).toContain("[Manage GitHub accounts]");
      expect(getOutput()).not.toContain("/connectors/github/connect");
      expect(getOutput()).not.toContain("connected and active");
    });

    it("reports a healthy canonical default as active", async () => {
      server.use(stubConnectorAccounts([account], API_BASE_URL));

      await checkConnectorCommand.parseAsync([
        "node",
        "cli",
        "--env-name",
        "GH_TOKEN",
      ]);

      expect(getOutput()).toContain(`Default connection ID: ${account.id}`);
      expect(getOutput()).toContain("connected and active");
    });

    it("surfaces a current inventory dependency failure", async () => {
      server.use(
        http.get(`${API_BASE_URL}/api/connector-accounts/connections`, () => {
          return HttpResponse.json(
            {
              error: {
                message: "Inventory unavailable",
                code: "INTERNAL_SERVER_ERROR",
              },
            },
            { status: 500 },
          );
        }),
      );

      await expectCommandFailure(["--env-name", "GH_TOKEN"]);

      expect(getErrorOutput()).toContain("500: Inventory unavailable");
      expect(getOutput()).not.toContain("/connectors/github/connect");
      expect(getOutput()).not.toContain("connected and active");
    });

    it("rejects current JSON account metadata for a different target", async () => {
      const otherAccount = connectorAccount({
        kind: "custom",
        customConnectorId: "00000000-0000-4000-8000-000000000004",
      });
      server.use(
        http.get(`${API_BASE_URL}/api/connector-accounts/connections`, () => {
          return HttpResponse.json({
            connections: [otherAccount],
            defaultConnection: otherAccount,
            nextCursor: null,
          });
        }),
      );

      await expectCommandFailure(["--env-name", "GH_TOKEN", "--json"]);

      expect(getErrorOutput()).toContain("target identity mismatch");
      expect(getOutput()).not.toContain(otherAccount.id);
    });
  });

  describe("JSON output", () => {
    it("preserves AWS selectors in the diagnostic request and retry command", async () => {
      const awsIdentity = connectorIdentity({
        target: { kind: "builtin", connectorSlug: "aws" },
        label: "AWS",
      });
      let diagnosticRequest: unknown;
      stubDiagnostic(
        resolvedUrl({
          connector: awsIdentity,
          method: "POST",
          base: "https://sts.us-west-2.amazonaws.com",
          relativePath: "/",
          environmentNames: ["AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY"],
          run: {
            status: "configured",
            bases: ["https://sts.us-west-2.amazonaws.com"],
          },
          permission: {
            kind: "unknown-endpoint",
            policy: { outcome: "ask", basis: "unknown-policy" },
          },
        }),
        (body) => {
          diagnosticRequest = body;
        },
      );
      stubResolvedDependencies("aws", { allowedConnectorSlugs: [] });
      setRunAccount("aws", "connected");

      await checkConnectorCommand.parseAsync([
        "node",
        "cli",
        "--url",
        "https://sts.us-west-2.amazonaws.com/?token=private",
        "--method",
        "POST",
        "--connector",
        "aws",
        "--aws-service",
        "sts",
        "--aws-action",
        "GetCallerIdentity",
        "--json",
      ]);

      const json: unknown = JSON.parse(getOutput());
      expect(diagnosticRequest).toMatchObject({
        mode: "url",
        method: "POST",
        url: "https://sts.us-west-2.amazonaws.com/",
        target: { kind: "builtin", connectorSlug: "aws" },
        aws: { sigv4Service: "sts", action: "GetCallerIdentity" },
      });
      expect(json).toMatchObject({
        request: {
          aws: { sigv4Service: "sts", action: "GetCallerIdentity" },
        },
        actions: expect.arrayContaining([
          expect.objectContaining({
            command: expect.stringContaining(
              "okou connector permission-request 'aws' --permission '__unknown__' --url 'https://sts.us-west-2.amazonaws.com/' --method 'POST' --aws-service 'sts' --aws-action 'GetCallerIdentity'",
            ),
          }),
          expect.objectContaining({
            command: expect.stringContaining(
              "--aws-service 'sts' --aws-action 'GetCallerIdentity' --json",
            ),
          }),
        ]),
      });
      expect(getOutput()).toContain(
        "no SigV4 signature was validated and no AWS request was sent",
      );
      expect(getOutput()).not.toContain("private");
    });

    it("keeps an incomplete AWS diagnostic but omits the broad unknown grant action", async () => {
      stubDiagnostic(
        resolvedUrl({
          connector: connectorIdentity({
            target: { kind: "builtin", connectorSlug: "aws" },
            label: "AWS",
          }),
          method: "POST",
          base: "https://sts.us-west-2.amazonaws.com",
          relativePath: "/",
          permission: {
            kind: "unknown-endpoint",
            policy: { outcome: "ask", basis: "unknown-policy" },
          },
        }),
        undefined,
        API_BASE_URL,
        CONNECTOR_CHECK_AWS_CONTEXT_INSUFFICIENT,
      );
      stubResolvedDependencies("aws", { allowedConnectorSlugs: [] });
      setRunAccount("aws", "connected");

      await checkConnectorCommand.parseAsync([
        "node",
        "cli",
        "--url",
        "https://sts.us-west-2.amazonaws.com/",
        "--method",
        "POST",
        "--connector",
        "aws",
        "--aws-service",
        "sts",
        "--aws-action",
        "GetFederationToken",
        "--json",
      ]);

      const json: unknown = JSON.parse(getOutput());
      expect(json).toMatchObject({
        diagnostic: {
          permission: {
            kind: "unknown-endpoint",
            policy: { outcome: "ask", basis: "unknown-policy" },
          },
        },
        guidance: expect.arrayContaining([
          expect.stringContaining("AWS operation context is insufficient"),
        ]),
        actions: expect.arrayContaining([
          expect.objectContaining({
            command: expect.stringContaining(
              "--aws-service 'sts' --aws-action 'GetFederationToken'",
            ),
          }),
        ]),
      });
      expect(getOutput()).not.toContain("--permission '__unknown__'");
    });

    it("preserves sanitized diagnostics, exact accounts, separate grants, and permission actions", async () => {
      stubDiagnostic(
        resolvedUrl({
          permission: {
            kind: "matched",
            permissions: [
              {
                name: "contents:read",
                policy: { outcome: "deny", basis: "deny-list" },
              },
            ],
          },
        }),
      );
      stubResolvedDependencies("github", { allowedConnectorSlugs: [] });
      setRunAccount("github", "reconnect-required");
      vi.stubEnv("GITHUB_TOKEN", "environment-value-must-not-be-printed");
      chalk.level = 3;
      await checkConnectorCommand.parseAsync([
        "node",
        "cli",
        "--url",
        "https://api.github.com/repos/okou-ai/okou?token=private-query#private-fragment",
        "--json",
      ]);
      const json: unknown = JSON.parse(getOutput());
      expect(json).toMatchObject({
        context: "run",
        request: {
          mode: "url",
          method: "GET",
          url: "https://api.github.com/repos/okou-ai/okou",
        },
        diagnostic: {
          outcome: "resolved",
          permission: {
            kind: "matched",
            permissions: [
              { name: "contents:read", policy: { outcome: "deny" } },
            ],
          },
        },
        connector: {
          connectorType: "builtin",
          target: { kind: "builtin", connectorSlug: "github" },
        },
        account: {
          state: "available",
          connectionId: SELECTED_CONNECTION_ID,
          metadata: { connectionStatus: "reconnect-required" },
        },
        accountSummary: null,
        memberStatus: null,
        managedStatus: null,
        allowedInChat: false,
        environment: [{ name: "GITHUB_TOKEN", present: true }],
        actions: expect.arrayContaining([
          expect.objectContaining({
            kind: "command",
            command:
              "okou connector permission-request 'github' --permission 'contents:read' --url 'https://api.github.com/repos/okou-ai/okou' --method 'GET'",
          }),
          expect.objectContaining({
            kind: "link",
            url: expect.stringContaining(
              `/reconnect/${SELECTED_CONNECTION_ID}`,
            ),
          }),
        ]),
      });
      expect(mockConsoleLog).toHaveBeenCalledTimes(1);
      expect(getOutput()).not.toMatch(
        /private-query|private-fragment|environment-value-must-not-be-printed/,
      );
      expect(getOutput()).not.toContain("\u001b[");
    });

    it("keeps current JSON identity and status with canonical environment identity", async () => {
      vi.stubEnv("OKOU_CONNECTOR_ACCOUNT_CONTEXT_FILE", undefined);
      const target = { kind: "builtin", connectorSlug: "github" } as const;
      const account = connectorAccount(target, {
        id: "00000000-0000-4000-8000-000000000003",
        connectionStatus: "reconnect-required",
        reconnectReason: "configuration_invalid",
      });
      const sibling = connectorAccount(target, { isDefault: false });
      server.use(
        http.get(
          `${API_BASE_URL}/api/connector-accounts/connections`,
          ({ request }) => {
            const cursor = new URL(request.url).searchParams.get("cursor");
            return HttpResponse.json({
              connections: cursor ? [account] : [sibling],
              defaultConnection: account,
              nextCursor: cursor ? null : "next-account-page",
            });
          },
        ),
      );
      vi.stubEnv("OKOU_TOKEN", "test-session-token");
      stubDiagnostic(
        resolvedEnvironment({
          run: { status: "not-scoped" },
          permission: { outcome: "unavailable", basis: "not-run-scoped" },
        }),
      );
      await checkConnectorCommand.parseAsync([
        "node",
        "cli",
        "--env-name",
        "GH_TOKEN",
        "--check-permission",
        "contents:read",
        "--json",
      ]);
      const json: unknown = JSON.parse(getOutput());
      expect(json).toMatchObject({
        context: "current",
        account: null,
        allowedInChat: null,
        managedStatus: null,
        accountSummary: {
          accountCount: 2,
          attentionCount: 1,
          defaultConnection: {
            id: account.id,
            connectionStatus: "reconnect-required",
            reconnectReason: "configuration_invalid",
          },
        },
        memberStatus: "reconnect-required",
        diagnostic: {
          connector: {
            target,
          },
          run: { status: "not-scoped" },
          permission: { outcome: "unavailable", basis: "not-run-scoped" },
        },
      });
      expect(json).toHaveProperty("accountSummary.defaultConnection", account);
    });

    it.each([
      { outcome: "run-context-unavailable" },
      { outcome: "no-match", scope: "run" },
      { outcome: "unresolved-dynamic-base", connector: connectorIdentity() },
    ] satisfies ConnectorCheckDiagnosticResult[])(
      "retains $outcome as JSON with a failing exit status",
      async (diagnostic) => {
        stubDiagnostic(diagnostic);
        await checkConnectorCommand.parseAsync([
          "node",
          "cli",
          "--url",
          "https://api.github.com/repos/okou-ai/okou",
          "--json",
        ]);
        const json: unknown = JSON.parse(getOutput());
        expect(json).toMatchObject({
          context: "run",
          diagnostic: { outcome: diagnostic.outcome },
          message: expect.any(String),
          actions: [
            expect.objectContaining({
              kind: "command",
              command: expect.stringContaining("--json"),
            }),
          ],
        });
        expect(process.exitCode).toBe(1);
        expect(getErrorOutput()).toBe("");
        expect(mockConsoleLog).toHaveBeenCalledTimes(1);
      },
    );

    it("preserves unavailable environment and unknown-endpoint policy information", async () => {
      stubDiagnostic(
        resolvedUrl({
          environmentNames: null,
          permission: {
            kind: "unknown-endpoint",
            policy: { outcome: "unavailable", basis: "policies-unavailable" },
          },
        }),
      );
      stubResolvedDependencies();
      await checkConnectorCommand.parseAsync([
        "node",
        "cli",
        "--url",
        "https://api.github.com/unknown",
        "--json",
      ]);
      const json: unknown = JSON.parse(getOutput());
      expect(json).toMatchObject({
        environment: null,
        diagnostic: {
          permission: {
            kind: "unknown-endpoint",
            policy: { outcome: "unavailable", basis: "policies-unavailable" },
          },
        },
      });
      expect(getOutput()).not.toContain("permission-request");
    });

    it("keeps Computer Use guidance machine-readable", async () => {
      await checkConnectorCommand.parseAsync([
        "node",
        "cli",
        "--url",
        "https://app.okou.ai/computer-use/hosts",
        "--json",
      ]);
      const json: unknown = JSON.parse(getOutput());
      expect(json).toMatchObject({
        diagnostic: {
          outcome: "not-a-connector",
          capability: "computer-use:write",
        },
        guidance: expect.arrayContaining([
          expect.stringContaining("Existing run tokens cannot be upgraded"),
        ]),
        actions: [{ command: "okou whoami" }],
      });
      expect(mockConsoleLog).toHaveBeenCalledTimes(1);
    });

    it("preserves API failures on stderr without fabricating a JSON diagnosis", async () => {
      server.use(
        http.post(diagnosticEndpoint(), () => {
          return HttpResponse.json(
            { error: { code: "INTERNAL", message: "Diagnostic failed" } },
            { status: 500 },
          );
        }),
      );
      await expectCommandFailure(["--env-name", "GH_TOKEN", "--json"]);
      expect(getOutput()).toBe("");
      expect(getErrorOutput()).toContain("Diagnostic failed");
    });
  });

  describe("request construction and local validation", () => {
    it("sends a sanitized URL request and preserves every selector in the re-diagnosis hint", async () => {
      let capturedBody: unknown;
      setRunAccount("server-only", "connected");
      stubDiagnostic(
        resolvedUrl({
          connector: connectorIdentity({
            target: { kind: "builtin", connectorSlug: "server-only" },
            label: "Server Only",
          }),
          environmentNames: ["SERVER_ONLY_TOKEN"],
          method: "POST",
          base: "https://service.example.com/api",
          relativePath: "/items",
        }),
        (body) => {
          capturedBody = body;
        },
      );
      stubResolvedDependencies("server-only");

      await checkConnectorCommand.parseAsync([
        "node",
        "cli",
        "--url",
        "https://service.example.com/api/items?access_token=secret#private",
        "--connector",
        "server-only",
        "--env-name",
        "SERVER_ONLY_TOKEN",
        "--method",
        "post",
      ]);

      expect(capturedBody).toStrictEqual({
        mode: "url",
        method: "POST",
        url: "https://service.example.com/api/items",
        target: { kind: "builtin", connectorSlug: "server-only" },
        environmentName: "SERVER_ONLY_TOKEN",
      } satisfies ConnectorCheckRequestBody);
      expect(getOutput()).toContain(
        "URL https://service.example.com/api/items matches the Server Only connector",
      );
      expect(getOutput()).toContain(
        "okou connector check --url 'https://service.example.com/api/items' --connector 'server-only' --env-name 'SERVER_ONLY_TOKEN' --method 'POST'",
      );
      expect(getOutput()).not.toContain("access_token=secret");
      expect(getOutput()).not.toContain("#private");
      expect(getErrorOutput()).not.toContain("access_token=secret");
    });

    it("rejects URL userinfo before transport or output", async () => {
      let diagnosticRequested = false;
      server.use(
        http.post(diagnosticEndpoint(), () => {
          diagnosticRequested = true;
          return HttpResponse.json(resolvedUrl());
        }),
      );

      await expectCommandFailure([
        "--url",
        "https://sensitive-user:sensitive-password@api.github.com/repos/okou-ai/okou",
      ]);

      expect(diagnosticRequested).toBe(false);
      expect(getErrorOutput()).toContain(
        "requires --url to be a valid absolute http or https URL",
      );
      expect(getOutput()).not.toContain("sensitive-user");
      expect(getOutput()).not.toContain("sensitive-password");
      expect(getErrorOutput()).not.toContain("sensitive-user");
      expect(getErrorOutput()).not.toContain("sensitive-password");
    });

    it("keeps explicit environment permission checks with canonical identity", async () => {
      let capturedBody: unknown;
      stubDiagnostic(
        resolvedEnvironment({
          permission: { outcome: "deny", basis: "deny-list" },
        }),
        (body) => {
          capturedBody = body;
        },
      );
      stubResolvedDependencies();

      await checkConnectorCommand.parseAsync([
        "node",
        "cli",
        "--env-name",
        "GH_TOKEN",
        "--check-permission",
        "contents:write",
      ]);

      expect(capturedBody).toStrictEqual({
        mode: "environment",
        environmentName: "GH_TOKEN",
        permission: "contents:write",
      } satisfies ConnectorCheckRequestBody);
      expect(getOutput()).toContain(
        'Checking permission: "contents:write" for the GitHub connector.',
      );
      expect(getOutput()).toContain(
        'Result: "contents:write" is in the deny list — denied.',
      );
      expect(getOutput()).toContain(
        "Diagnose the failed request with okou connector check --url <FAILED_URL> --method <METHOD>",
      );
      expect(getOutput()).not.toContain("--callback-prompt");
    });

    it("requires a URL diagnostic before printing a callback permission command", async () => {
      vi.stubEnv("OKOU_CHAT_THREAD_ID", "thread-abc-123");
      stubDiagnostic(
        resolvedEnvironment({
          permission: { outcome: "ask", basis: "ask-list" },
        }),
      );
      stubResolvedDependencies();

      await checkConnectorCommand.parseAsync([
        "node",
        "cli",
        "--env-name",
        "GH_TOKEN",
        "--check-permission",
        "contents:write",
      ]);

      expect(getOutput()).toContain(
        "Diagnose the failed request with okou connector check --url <FAILED_URL> --method <METHOD>",
      );
      expect(getOutput()).not.toContain("--callback-prompt");
      expect(getOutput()).not.toContain("automatically start the next round");
    });

    it.each([
      {
        name: "Computer Use URL",
        args: ["--url", "https://api.okou.ai/computer-use/commands"],
      },
      {
        name: "Computer Use permission",
        args: [
          "--env-name",
          "COMPUTER_USE_HOST",
          "--check-permission",
          "computer-use:write",
        ],
      },
    ])("handles a $name locally", async ({ args }) => {
      await checkConnectorCommand.parseAsync(["node", "cli", ...args]);

      expect(getOutput()).toContain(
        "Computer Use access is not managed as a connector permission.",
      );
      expect(getOutput()).toContain("okou remote list --json");
      expect(getOutput()).toContain("okou remote request-access");
      expect(getOutput()).toContain("okou remote commands");
      expect(getOutput()).not.toContain("Step 1");
    });

    it.each([
      {
        name: "requires one input mode",
        args: [],
        expected: "Either --env-name or --url is required",
      },
      {
        name: "rejects connector without URL",
        args: ["--env-name", "GH_TOKEN", "--connector", "github"],
        expected: "--connector can only be used with --url",
      },
      {
        name: "rejects permission with URL",
        args: [
          "--url",
          "https://api.github.com/repos/okou-ai/okou",
          "--check-permission",
          "contents:read",
        ],
        expected: "--check-permission cannot be used with --url",
      },
      {
        name: "rejects an empty permission",
        args: ["--env-name", "GH_TOKEN", "--check-permission", ""],
        expected: "--check-permission requires a non-empty permission name",
      },
      {
        name: "rejects method without URL",
        args: ["--env-name", "GH_TOKEN", "--method", "POST"],
        expected: "--method can only be used with --url",
      },
      {
        name: "requires a service when AWS selectors are used",
        args: [
          "--url",
          "https://sts.us-west-2.amazonaws.com/",
          "--aws-action",
          "GetCallerIdentity",
        ],
        expected: "--aws-service is required",
      },
      {
        name: "rejects conflicting AWS action and target selectors",
        args: [
          "--url",
          "https://sts.us-west-2.amazonaws.com/",
          "--aws-service",
          "sts",
          "--aws-action",
          "GetCallerIdentity",
          "--aws-target",
          "Example.Target",
        ],
        expected: "--aws-action and --aws-target cannot be combined",
      },
      {
        name: "rejects repeated AWS signing services",
        args: [
          "--url",
          "https://sts.us-west-2.amazonaws.com/",
          "--aws-service",
          "sts",
          "--aws-service",
          "ec2",
        ],
        expected: "--aws-service cannot be repeated",
      },
      {
        name: "rejects repeated AWS actions",
        args: [
          "--url",
          "https://sts.us-west-2.amazonaws.com/",
          "--aws-service",
          "sts",
          "--aws-action",
          "GetCallerIdentity",
          "--aws-action",
          "GetSessionToken",
        ],
        expected: "--aws-action cannot be repeated",
      },
      {
        name: "rejects repeated AWS targets",
        args: [
          "--url",
          "https://dynamodb.us-west-2.amazonaws.com/",
          "--aws-service",
          "dynamodb",
          "--aws-target",
          "DynamoDB_20120810.GetItem",
          "--aws-target",
          "DynamoDB_20120810.PutItem",
        ],
        expected: "--aws-target cannot be repeated",
      },
      {
        name: "rejects empty AWS query selector values",
        args: [
          "--url",
          "https://sts.us-west-2.amazonaws.com/",
          "--aws-service",
          "sts",
          "--aws-query-param",
          "Action=",
        ],
        expected: "Invalid --aws-query-param value",
      },
      {
        name: "rejects an AWS target combined with a Query Action",
        args: [
          "--url",
          "https://dynamodb.us-west-2.amazonaws.com/",
          "--aws-service",
          "dynamodb",
          "--aws-target",
          "DynamoDB_20120810.GetItem",
          "--aws-query-param",
          "Action=OtherOperation",
        ],
        expected: "--aws-query-param Action conflicts with --aws-target",
      },
      {
        name: "rejects AWS signature query selectors without printing their values",
        args: [
          "--url",
          "https://s3.us-west-2.amazonaws.com/",
          "--aws-service",
          "s3",
          "--aws-query-param",
          "X-Amz-Signature=private-signature",
        ],
        expected:
          "AWS authentication query parameters cannot be diagnostic selectors",
      },
      {
        name: "rejects more than 32 AWS query selectors",
        args: [
          "--url",
          "https://s3.us-west-2.amazonaws.com/",
          "--aws-service",
          "s3",
          ...Array.from({ length: 33 }, (_, index) => {
            return ["--aws-query-param", `key${index}`];
          }).flat(),
        ],
        expected: "--aws-query-param can be supplied at most 32 times",
      },
      {
        name: "rejects AWS selectors without URL mode",
        args: ["--aws-service", "sts"],
        expected: "AWS diagnostic selectors can only be used with --url",
      },
    ])("$name", async ({ args, expected }) => {
      const stderr = vi
        .spyOn(process.stderr, "write")
        .mockImplementation(() => {
          return true;
        });
      try {
        await expectCommandFailure(args);
        expect(
          [getErrorOutput(), stderr.mock.calls.flat().join("\n")].join("\n"),
        ).toContain(expected);
        expect(stderr.mock.calls.flat().join("\n")).not.toContain(
          "private-signature",
        );
        expect(getOutput()).not.toContain("Step 1");
      } finally {
        stderr.mockRestore();
      }
    });
  });

  describe("resolved identities and local responsibilities", () => {
    it("uses a server-only connector slug for routing, account and allowance checks", async () => {
      const serverOnlyIdentity = connectorIdentity({
        target: { kind: "builtin", connectorSlug: "server-only" },
        label: "Server Only Connector",
      });
      let connectorCalls = 0;
      let chatInventoryReads = 0;
      setRunAccount("server-only", "connected");
      vi.stubEnv("SERVER_ONLY_TOKEN", "placeholder-not-a-secret");
      stubDiagnostic(
        resolvedEnvironment({
          connector: serverOnlyIdentity,
          environmentName: "SERVER_ONLY_TOKEN",
          run: {
            status: "configured",
            bases: [
              "https://one.server-only.example.com",
              "https://two.server-only.example.com",
            ],
          },
        }),
      );
      stubDefaultBuiltinAccount(
        "server-only",
        builtinAccount("server-only"),
        () => {
          connectorCalls += 1;
        },
      );
      stubAllowedChatConnectors(["server-only"], () => {
        chatInventoryReads += 1;
      });

      await checkConnectorCommand.parseAsync([
        "node",
        "cli",
        "--env-name",
        "SERVER_ONLY_TOKEN",
      ]);

      const output = getOutput();
      expect(output).toContain(
        "SERVER_ONLY_TOKEN is managed by the Server Only Connector connector (slug: server-only).",
      );
      expect(output).toContain(
        "Checking process.env.SERVER_ONLY_TOKEN: present",
      );
      expect(output).toContain(
        "The Server Only Connector connector is connected and active.",
      );
      expect(output).toContain(
        "The Server Only Connector connector has an allowed account in this Chat.",
      );
      expect(output).toContain("  - https://one.server-only.example.com");
      expect(output).toContain("  - https://two.server-only.example.com");
      expect(output).toContain(
        "Credentials are resolved at the network boundary for requests matching these registered base URLs.",
      );
      expect(output).not.toContain("Credentials resolved from:");
      expect(connectorCalls).toBe(0);
      expect(chatInventoryReads).toBe(1);
    });

    it("reports a missing local environment value without reading a bundled binding", async () => {
      stubDiagnostic(resolvedEnvironment());
      stubResolvedDependencies();

      await checkConnectorCommand.parseAsync([
        "node",
        "cli",
        "--env-name",
        "GH_TOKEN",
      ]);

      expect(getOutput()).toContain(
        "Checking process.env.GH_TOKEN: not present",
      );
      expect(getOutput()).toContain(
        "No value found for these environment names",
      );
    });

    it.each([
      {
        name: "unavailable",
        identity: connectorIdentity({ visibility: "unavailable" }),
        connector: null,
        allowedConnectorSlugs: [] as string[],
        expected: "not available for this account",
      },
      {
        name: "allowed but not admitted",
        identity: connectorIdentity(),
        connector: null,
        allowedConnectorSlugs: ["github"],
        expected: "No GitHub account was admitted for this run",
      },
      {
        name: "expired",
        identity: connectorIdentity(),
        connector: builtinAccount("github", "reconnect-required"),
        allowedConnectorSlugs: ["github"],
        expected: "needs to be reconnected",
      },
      {
        name: "admitted but Chat allowance is off",
        identity: connectorIdentity(),
        connector: builtinAccount("github"),
        allowedConnectorSlugs: [] as string[],
        expected: "has no allowed account in this Chat",
      },
    ])(
      "renders $name connector state",
      async ({ identity, connector, allowedConnectorSlugs, expected }) => {
        setRunAccount("github", connector?.connectionStatus ?? null);
        stubDiagnostic(resolvedEnvironment({ connector: identity }));
        stubResolvedDependencies("github", {
          connector,
          allowedConnectorSlugs,
        });

        await checkConnectorCommand.parseAsync([
          "node",
          "cli",
          "--env-name",
          "GH_TOKEN",
        ]);

        expect(getOutput()).toContain(expected);
      },
    );

    it("diagnoses the reconnect-required account selected by the run instead of a healthy default sibling", async () => {
      let defaultAccountRequests = 0;
      setRunAccount("github", "reconnect-required", {
        connectionId: SELECTED_CONNECTION_ID,
        label: "Run account B",
        configurationReason: "configuration_invalid",
      });
      stubDiagnostic(resolvedEnvironment());
      stubDefaultBuiltinAccount("github", builtinAccount("github"), () => {
        defaultAccountRequests += 1;
      });
      stubAllowedChatConnectors(["github"]);

      await checkConnectorCommand.parseAsync([
        "node",
        "cli",
        "--env-name",
        "GH_TOKEN",
      ]);

      const text = getOutput();
      expect(text).toContain("Account used by this run: Run account B");
      expect(text).toContain(`Connection ID: ${SELECTED_CONNECTION_ID}`);
      expect(text).toContain(
        `/connectors/github/reconnect/${SELECTED_CONNECTION_ID}`,
      );
      expect(text).toContain("After reconnecting, start a new run.");
      expect(text).toContain("Reconnect reason: configuration_invalid");
      expect(text).toContain("The GitHub connector needs to be reconnected.");
      expect(defaultAccountRequests).toBe(0);
    });

    it.each(["configuration_incomplete", "configuration_invalid"] as const)(
      "diagnoses %s on the exact run account despite a healthy default",
      async (reconnectReason) => {
        setRunAccount("openai", "reconnect-required", {
          label: "Run account B",
          authMethod: "api-token",
          configurationReason: reconnectReason,
          missingRequiredFields: ["apiKey"],
        });
        stubDiagnostic(
          resolvedEnvironment({
            connector: connectorIdentity({
              target: { kind: "builtin", connectorSlug: "openai" },
              label: "OpenAI",
            }),
            environmentName: "OPENAI_API_KEY",
            run: { status: "configured", bases: ["https://api.openai.com"] },
          }),
        );
        server.use(
          stubConnectorAccounts(
            [
              connectorAccount(
                { kind: "builtin", connectorSlug: "openai" },
                {
                  id: "00000000-0000-4000-8000-000000000003",
                  authMethod: "api-token",
                  displayName: "Healthy default",
                  configuredFieldKeys: ["apiKey"],
                },
              ),
            ],
            API_BASE_URL,
          ),
        );
        stubAllowedChatConnectors(["openai"]);

        await checkConnectorCommand.parseAsync([
          "node",
          "cli",
          "--env-name",
          "OPENAI_API_KEY",
        ]);
        const text = getOutput();
        expect(text).toContain(`Connection ID: ${SELECTED_CONNECTION_ID}`);
        expect(text).toContain("Account used by this run: Run account B");
        expect(text).toContain(`Reconnect reason: ${reconnectReason}`);
        expect(text).toContain("Missing required configuration: apiKey");
        const actionPath = `/connectors/openai/reconnect/${SELECTED_CONNECTION_ID}`;
        expect(text).toContain(actionPath);
        expect(text).toContain("has an allowed account in this Chat");
        expect(text).not.toMatch(
          /connected and active|connected, active, and authorized/,
        );

        mockConsoleLog.mockClear();
        await checkConnectorCommand.parseAsync([
          "node",
          "cli",
          "--env-name",
          "OPENAI_API_KEY",
          "--json",
        ]);
        const json: unknown = JSON.parse(getOutput());
        expect(json).toMatchObject({
          context: "run",
          account: {
            connectionId: SELECTED_CONNECTION_ID,
            metadata: {
              connectionStatus: "reconnect-required",
              reconnectReason,
            },
          },
          allowedInChat: true,
          actions: expect.arrayContaining([
            expect.objectContaining({
              kind: "link",
              url: expect.stringContaining(actionPath),
              supportsCallback: true,
            }),
          ]),
        });
      },
    );

    it("reports the healthy run account without reading a reconnect-required default sibling", async () => {
      let defaultAccountRequests = 0;
      setRunAccount("github", "connected", {
        connectionId: SELECTED_CONNECTION_ID,
        label: "Run account B",
      });
      stubDiagnostic(resolvedEnvironment());
      stubDefaultBuiltinAccount(
        "github",
        builtinAccount("github", "reconnect-required"),
        () => {
          defaultAccountRequests += 1;
        },
      );
      stubAllowedChatConnectors(["github"]);

      await checkConnectorCommand.parseAsync([
        "node",
        "cli",
        "--env-name",
        "GH_TOKEN",
      ]);

      const text = getOutput();
      expect(text).toContain("Account used by this run: Run account B");
      expect(text).toContain("connected and active");
      expect(text).not.toContain("needs to be reconnected");
      expect(defaultAccountRequests).toBe(0);
    });

    it("does not substitute a current default when no account was admitted", async () => {
      const target = { kind: "builtin" as const, connectorSlug: "github" };
      writeRunConnectorAccountContext(contextPath, [
        { ...target, connectionId: null },
      ]);
      server.use(
        stubConnectorAccounts([connectorAccount(target)], API_BASE_URL),
      );
      stubDiagnostic(resolvedEnvironment());
      stubResolvedDependencies();

      await checkConnectorCommand.parseAsync([
        "node",
        "cli",
        "--env-name",
        "GH_TOKEN",
      ]);

      const text = getOutput();
      expect(text).toContain("No GitHub account was admitted for this run.");
      expect(text).toContain(
        "Connect or change the thread selection, then start a new run.",
      );
      expect(text).not.toContain("connected and active");
      expect(text).not.toContain("/connectors/github/connect");
      expect(text).not.toContain("/connectors/github/reconnect");
    });

    it("retains a deleted run account ID without offering sibling recovery", async () => {
      const target = { kind: "builtin" as const, connectorSlug: "github" };
      writeRunConnectorAccountContext(contextPath, [
        { ...target, connectionId: SELECTED_CONNECTION_ID },
      ]);
      server.use(stubRunConnectorAccountInspection([], API_BASE_URL));
      stubDiagnostic(resolvedEnvironment());
      stubResolvedDependencies();

      await checkConnectorCommand.parseAsync([
        "node",
        "cli",
        "--env-name",
        "GH_TOKEN",
      ]);

      const text = getOutput();
      expect(text).toContain(
        `Account used by this run: ${SELECTED_CONNECTION_ID}`,
      );
      expect(text).toContain("metadata is unavailable or deleted");
      expect(text).not.toContain("/connectors/github/connect");
      expect(text).not.toContain("/connectors/github/reconnect");
    });

    it("fails closed when a legacy run has no account projection", async () => {
      vi.stubEnv("OKOU_CONNECTOR_ACCOUNT_CONTEXT_FILE", "");
      stubDiagnostic(resolvedEnvironment());
      stubResolvedDependencies();

      await checkConnectorCommand.parseAsync([
        "node",
        "cli",
        "--env-name",
        "GH_TOKEN",
      ]);

      const text = getOutput();
      expect(text).toContain("started without connector account context");
      expect(text).not.toContain("/connectors/github/connect");
      expect(text).not.toContain("/connectors/github/reconnect");
    });

    it("preserves the exact reconnect-required current default beside a healthy sibling", async () => {
      vi.stubEnv("OKOU_TOKEN", "test-session-token");
      vi.stubEnv("OKOU_CONNECTOR_ACCOUNT_CONTEXT_FILE", "");
      stubDiagnostic(resolvedEnvironment({ run: { status: "not-scoped" } }));
      const account = connectorAccount(
        { kind: "builtin", connectorSlug: "github" },
        {
          id: "00000000-0000-4000-8000-000000000003",
          connectionStatus: "reconnect-required",
          reconnectReason: "configuration_invalid",
        },
      );
      server.use(
        stubConnectorAccounts(
          [account, connectorAccount(account.target, { isDefault: false })],
          API_BASE_URL,
        ),
      );

      await checkConnectorCommand.parseAsync([
        "node",
        "cli",
        "--env-name",
        "GH_TOKEN",
      ]);

      expect(getOutput()).toContain("needs to be reconnected");
      expect(getOutput()).toContain(`Default connection ID: ${account.id}`);
      expect(getOutput()).toContain(
        `/connectors/github/reconnect/${account.id}`,
      );
      expect(getOutput()).not.toContain("connected and active");
    });

    it.each([
      {
        name: "production API",
        baseUrl: "https://api.okou.ai",
        platformOrigin: "https://app.okou.ai",
      },
      {
        name: "legacy production web",
        baseUrl: "https://www.okou.ai",
        platformOrigin: "https://app.okou.ai",
      },
      {
        name: "canonical production app",
        baseUrl: "https://app.okou.ai",
        platformOrigin: "https://app.okou.ai",
      },
      {
        name: "staging API",
        baseUrl: "https://staging-api.vm6.ai",
        platformOrigin: "https://staging-app.omby.ai",
      },
      {
        name: "staging web",
        baseUrl: "https://staging-www.omby.ai",
        platformOrigin: "https://staging-app.omby.ai",
      },
      {
        name: "Cloudflare staging app",
        baseUrl: "https://staging-app.omby.ai",
        platformOrigin: "https://staging-app.omby.ai",
      },
      {
        name: "preview API",
        baseUrl: "https://pr-123-api.vm6.ai",
        platformOrigin: "https://pr-123-app.omby.ai",
      },
      {
        name: "preview web",
        baseUrl: "https://pr-123-www.omby.ai",
        platformOrigin: "https://pr-123-app.omby.ai",
      },
      {
        name: "Cloudflare preview app",
        baseUrl: "https://pr-123-app.omby.ai",
        platformOrigin: "https://pr-123-app.omby.ai",
      },
      {
        name: "tunnel API",
        baseUrl: "https://tunnel-user-host-api.vm7.ai",
        platformOrigin: "https://tunnel-user-host-app.vm7.ai",
      },
      {
        name: "localhost with a port",
        baseUrl: "http://localhost:4310",
        platformOrigin: "http://localhost:4310",
      },
      {
        name: "custom host",
        baseUrl: "https://custom.example.com",
        platformOrigin: "https://app.custom.example.com",
      },
    ])(
      "maps $name links to the platform origin",
      async ({ baseUrl, platformOrigin }) => {
        vi.stubEnv("OKOU_API_BACKEND_URL", baseUrl);
        setRunAccount("github", "reconnect-required", { origin: baseUrl });
        stubDiagnostic(resolvedEnvironment(), undefined, baseUrl);
        stubResolvedDependencies("github", {
          connector: null,
          allowedConnectorSlugs: [],
          baseUrl,
        });

        await checkConnectorCommand.parseAsync([
          "node",
          "cli",
          "--env-name",
          "GH_TOKEN",
        ]);

        expect(getOutput()).toContain(
          `[Reconnect GitHub](${platformOrigin}/connectors/github/reconnect/${SELECTED_CONNECTION_ID})`,
        );
      },
    );

    it("prints a finalized callback action URL for the current web chat", async () => {
      vi.stubEnv("OKOU_CHAT_THREAD_ID", "thread-abc-123");
      setRunAccount("github", "reconnect-required");
      stubDiagnostic(resolvedEnvironment());
      stubResolvedDependencies("github", {
        connector: null,
        allowedConnectorSlugs: [],
      });

      await checkConnectorCommand.parseAsync([
        "node",
        "cli",
        "--env-name",
        "GH_TOKEN",
      ]);

      const callbackUrlText = getOutput()
        .split("\n")
        .find((line) => {
          return line.includes("callbackPrompt=");
        });
      if (!callbackUrlText) {
        throw new Error("Expected callback action URL");
      }
      const callbackUrl = new URL(callbackUrlText);
      expect(callbackUrl.pathname).toBe(
        `/connectors/github/reconnect/${SELECTED_CONNECTION_ID}`,
      );
      expect(Array.from(callbackUrl.searchParams.entries())).toStrictEqual([
        ["callbackPrompt", "SOMETHING_AGENT_WANT_TO_BE_CALLBACK"],
        ["threadId", "thread-abc-123"],
      ]);
    });

    it.each([
      {
        name: "unavailable environment metadata",
        environmentNames: null,
        expected: "Environment metadata is unavailable",
      },
      {
        name: "a route without environment names",
        environmentNames: [] as string[],
        expected: "does not use a sandbox environment name",
      },
    ])("renders $name", async ({ environmentNames, expected }) => {
      stubDiagnostic(resolvedUrl({ environmentNames }));
      stubResolvedDependencies();

      await checkConnectorCommand.parseAsync([
        "node",
        "cli",
        "--url",
        "https://api.github.com/repos/okou-ai/okou",
      ]);

      expect(getOutput()).toContain(expected);
      expect(getOutput()).not.toContain("Checking process.env.GITHUB_TOKEN");
    });
  });

  describe("run and credential behavior", () => {
    it.each([
      {
        name: "not configured",
        run: { status: "not-configured" as const },
        expected: "No configuration found for the GitHub connector in this run",
      },
      {
        name: "not scoped",
        run: { status: "not-scoped" as const },
        expected: "This diagnostic is not scoped to a run",
      },
    ])("renders a $name run", async ({ run, expected }) => {
      stubDiagnostic(resolvedEnvironment({ run }));
      stubResolvedDependencies();

      await checkConnectorCommand.parseAsync([
        "node",
        "cli",
        "--env-name",
        "GH_TOKEN",
      ]);

      expect(getOutput()).toContain(expected);
    });

    it("does not claim credential resolution when the server returns none", async () => {
      stubDiagnostic(
        resolvedEnvironment({
          connector: connectorIdentity({ credentialResolution: "none" }),
        }),
      );
      stubResolvedDependencies();

      await checkConnectorCommand.parseAsync([
        "node",
        "cli",
        "--env-name",
        "GH_TOKEN",
      ]);

      expect(getOutput()).not.toContain(
        "Credentials are resolved at the network boundary for requests matching these registered base URLs.",
      );
    });

    it("does not use a local dynamic-base value when the server reports it unresolved", async () => {
      vi.stubEnv("REAP_API_BASE_URL", "https://local-only.example.com/v1");
      stubDiagnostic({
        outcome: "unresolved-dynamic-base",
        connector: connectorIdentity({
          target: { kind: "builtin", connectorSlug: "reap" },
          label: "Reap",
        }),
      });

      await expectCommandFailure([
        "--url",
        "https://local-only.example.com/v1/users",
        "--connector",
        "reap",
      ]);

      expect(getErrorOutput()).toContain(
        "No authoritative Reap base URL is available",
      );
      expect(getOutput()).not.toContain("Step 1");
      expect(getOutput()).not.toContain("configured for this run");
    });
  });

  describe("final policy rendering", () => {
    interface NamedPolicyCase {
      readonly name: string;
      readonly policy: ConnectorCheckPolicy;
      readonly expected: string;
    }

    const namedPolicyCases = [
      {
        name: "allow list",
        policy: { outcome: "allow", basis: "allow-list" },
        expected: '"contents:read" is in the allow list — allowed',
      },
      {
        name: "not blocked",
        policy: { outcome: "allow", basis: "not-blocked" },
        expected: '"contents:read" is not blocked by the deny or ask list',
      },
      {
        name: "no policy",
        policy: { outcome: "allow", basis: "no-policy" },
        expected: "No policy entry exists for this connector",
      },
      {
        name: "unknown policy allow",
        policy: { outcome: "allow", basis: "unknown-policy" },
        expected: "server policy allows",
      },
      {
        name: "deny list",
        policy: { outcome: "deny", basis: "deny-list" },
        expected: '"contents:read" is in the deny list — denied',
      },
      {
        name: "unknown policy deny",
        policy: { outcome: "deny", basis: "unknown-policy" },
        expected: "unknown-endpoint policy denies",
      },
      {
        name: "ask list",
        policy: { outcome: "ask", basis: "ask-list" },
        expected: '"contents:read" is in the ask list — blocked until approval',
      },
      {
        name: "unknown policy ask",
        policy: { outcome: "ask", basis: "unknown-policy" },
        expected: "unknown-endpoint policy blocks",
      },
      {
        name: "not run scoped",
        policy: { outcome: "unavailable", basis: "not-run-scoped" },
        expected: "not scoped to a run",
      },
      {
        name: "policies unavailable",
        policy: { outcome: "unavailable", basis: "policies-unavailable" },
        expected: "Network policies are unavailable",
      },
      {
        name: "connector not configured",
        policy: {
          outcome: "unavailable",
          basis: "connector-not-configured",
        },
        expected: "connector is not configured for this run",
      },
    ] satisfies readonly NamedPolicyCase[];

    it.each(namedPolicyCases)(
      "renders the $name named-permission result without full policy lists",
      async ({ policy, expected }) => {
        stubDiagnostic(
          resolvedEnvironment({
            permission: policy,
          }),
        );
        stubResolvedDependencies();

        await checkConnectorCommand.parseAsync([
          "node",
          "cli",
          "--env-name",
          "GH_TOKEN",
          "--check-permission",
          "contents:read",
        ]);

        expect(getOutput()).toContain(expected);
        expect(getOutput()).not.toContain("allow list: [");
        expect(getOutput()).not.toContain("deny list:  [");
        expect(getOutput()).not.toContain("ask list:   [");
        const requestCommand = "okou connector permission-request";
        if (policy.outcome === "deny" || policy.outcome === "ask") {
          expect(getOutput()).toContain(
            "Diagnose the failed request with okou connector check --url <FAILED_URL> --method <METHOD>",
          );
          expect(getOutput()).not.toContain(requestCommand);
        } else {
          expect(getOutput()).not.toContain(requestCommand);
        }
      },
    );

    it("renders multiple matched URL permissions from final server outcomes", async () => {
      vi.stubEnv("OKOU_CHAT_THREAD_ID", "20000000-0000-4000-8000-000000000001");
      stubDiagnostic(
        resolvedUrl({
          permission: {
            kind: "matched",
            permissions: [
              {
                name: "contents:read",
                policy: { outcome: "allow", basis: "allow-list" },
              },
              {
                name: "metadata:read",
                policy: { outcome: "ask", basis: "ask-list" },
              },
            ],
          },
        }),
      );
      stubResolvedDependencies();

      await checkConnectorCommand.parseAsync([
        "node",
        "cli",
        "--url",
        "https://api.github.com/repos/okou-ai/okou",
      ]);

      expect(getOutput()).toContain(
        "Matched permissions: [contents:read, metadata:read]",
      );
      expect(getOutput()).toContain('"contents:read" is in the allow list');
      expect(getOutput()).toContain('"metadata:read" is in the ask list');
      expect(getOutput()).not.toContain("--permission contents:read");
      expect(getOutput()).toContain(
        "okou connector permission-request 'github' --permission 'metadata:read' --url 'https://api.github.com/repos/okou-ai/okou' --method 'GET'",
      );
      expect(getOutput()).toContain(
        '--callback-prompt "SOMETHING_AGENT_WANT_TO_BE_CALLBACK"',
      );
      mockConsoleLog.mockClear();
      await checkConnectorCommand.parseAsync([
        "node",
        "cli",
        "--url",
        "https://api.github.com/repos/okou-ai/okou",
        "--json",
      ]);
      expect(getOutput()).toContain('"callbackCommand"');

      vi.stubEnv("OKOU_CHAT_THREAD_ID", "invalid-chat");
      for (const flags of [[], ["--json"]]) {
        mockConsoleLog.mockClear();
        await checkConnectorCommand.parseAsync([
          "node",
          "cli",
          "--url",
          "https://api.github.com/repos/okou-ai/okou",
          ...flags,
        ]);
        expect(getOutput()).toContain("okou connector permission-request");
        expect(getOutput()).not.toContain("--callback-prompt");
      }
    });

    interface UnknownPolicyCase {
      readonly name: string;
      readonly policy: ConnectorCheckPolicy;
      readonly expected: string;
      readonly expectsGuidance: boolean;
    }

    const unknownPolicyCases = [
      {
        name: "allow",
        policy: { outcome: "allow", basis: "unknown-policy" },
        expected: "unknown endpoint policy allows this request",
        expectsGuidance: false,
      },
      {
        name: "no policy",
        policy: { outcome: "allow", basis: "no-policy" },
        expected: "No policy entry exists for this connector",
        expectsGuidance: false,
      },
      {
        name: "deny",
        policy: { outcome: "deny", basis: "unknown-policy" },
        expected: "unknown endpoint policy denies this request",
        expectsGuidance: true,
      },
      {
        name: "ask",
        policy: { outcome: "ask", basis: "unknown-policy" },
        expected: "unknown endpoint policy requires approval",
        expectsGuidance: true,
      },
      {
        name: "unavailable",
        policy: { outcome: "unavailable", basis: "policies-unavailable" },
        expected: "Network policies are unavailable",
        expectsGuidance: false,
      },
    ] satisfies readonly UnknownPolicyCase[];

    it.each(unknownPolicyCases)(
      "renders the $name unknown-endpoint result",
      async ({ policy, expected, expectsGuidance }) => {
        stubDiagnostic(
          resolvedUrl({
            permission: { kind: "unknown-endpoint", policy },
          }),
        );
        stubResolvedDependencies();

        await checkConnectorCommand.parseAsync([
          "node",
          "cli",
          "--url",
          "https://api.github.com/not-a-known-endpoint",
        ]);

        expect(getOutput()).toContain("No named permission matches");
        expect(getOutput()).toContain(expected);
        if (expectsGuidance) {
          expect(getOutput()).toContain(
            "okou connector permission-request 'github' --permission '__unknown__' --url 'https://api.github.com/not-a-known-endpoint' --method 'GET'",
          );
        } else {
          expect(getOutput()).not.toContain("--permission __unknown__");
        }
      },
    );

    it("handles an incomplete AWS check without changing policy", async () => {
      stubDiagnostic(
        resolvedUrl({
          connector: connectorIdentity({
            target: { kind: "builtin", connectorSlug: "aws" },
            label: "AWS",
          }),
          method: "POST",
          base: "https://sts.us-west-2.amazonaws.com",
          relativePath: "/",
          permission: {
            kind: "unknown-endpoint",
            policy: { outcome: "deny", basis: "unknown-policy" },
          },
        }),
        undefined,
        API_BASE_URL,
        CONNECTOR_CHECK_AWS_CONTEXT_INSUFFICIENT,
      );
      stubResolvedDependencies("aws", { allowedConnectorSlugs: [] });
      setRunAccount("aws", "connected");

      await checkConnectorCommand.parseAsync([
        "node",
        "cli",
        "--url",
        "https://sts.us-west-2.amazonaws.com/",
        "--method",
        "POST",
        "--connector",
        "aws",
      ]);

      expect(getOutput()).toContain(
        "unknown endpoint policy denies this request",
      );
      expect(getOutput()).toContain("okou connector check");
      expect(getOutput()).toContain("AWS operation context is insufficient");
      expect(getOutput()).toContain("--aws-service");
      expect(getOutput()).not.toContain("--permission '__unknown__'");
    });
  });

  describe("explicit diagnostic outcomes", () => {
    interface OutcomeCase {
      readonly name: string;
      readonly args: string[];
      readonly result: ConnectorCheckDiagnosticResult;
      readonly expected: string;
    }

    const outcomeCases = [
      {
        name: "invalid method",
        args: [
          "--url",
          "https://api.github.com/repos/okou-ai/okou",
          "--method",
          "TRACE",
        ],
        result: { outcome: "unsafe-input", reason: "invalid-method" },
        expected: "requires --method to be a supported HTTP method",
      },
      {
        name: "invalid URL",
        args: ["--url", "not-a-url"],
        result: { outcome: "unsafe-input", reason: "invalid-url" },
        expected: "requires --url to be a valid absolute http or https URL",
      },
      {
        name: "unsafe path",
        args: ["--url", "https://api.github.com/%2e%2e/private"],
        result: { outcome: "unsafe-input", reason: "unsafe-path" },
        expected: "cannot diagnose unsafe URL paths",
      },
      {
        name: "unknown connector",
        args: [
          "--url",
          "https://service.example.com/path",
          "--connector",
          "builtin:missing-connector",
        ],
        result: { outcome: "unknown-connector" },
        expected: "Unknown connector slug: missing-connector",
      },
      {
        name: "unknown environment",
        args: ["--env-name", "UNKNOWN_CONNECTOR_VALUE"],
        result: { outcome: "unknown-environment" },
        expected: "Unknown environment name: UNKNOWN_CONNECTOR_VALUE",
      },
      {
        name: "catalog no match",
        args: ["--url", "https://unknown.example.com/path"],
        result: { outcome: "no-match", scope: "catalog" },
        expected: "no registered connector base URL matches this URL",
      },
      {
        name: "run no match",
        args: ["--url", "https://unknown.example.com/path"],
        result: { outcome: "no-match", scope: "run" },
        expected:
          "no connector configured for the current run matches this URL",
      },
      {
        name: "connector mismatch",
        args: [
          "--url",
          "https://api.github.com/repos/okou-ai/okou",
          "--connector",
          "slack",
        ],
        result: {
          outcome: "connector-mismatch",
          connector: connectorIdentity(),
        },
        expected: "the matching connector is github",
      },
      {
        name: "environment not owned",
        args: [
          "--url",
          "https://api.github.com/repos/okou-ai/okou",
          "--env-name",
          "SLACK_TOKEN",
        ],
        result: {
          outcome: "environment-not-owned",
          connector: connectorIdentity(),
        },
        expected:
          "SLACK_TOKEN is not an environment name for the GitHub connector",
      },
      {
        name: "environment not used",
        args: [
          "--url",
          "https://api.github.com/repos/okou-ai/okou",
          "--env-name",
          "GH_TOKEN",
        ],
        result: {
          outcome: "environment-not-used",
          connector: connectorIdentity(),
          environmentNames: ["GITHUB_TOKEN"],
        },
        expected: "Expected one of: GITHUB_TOKEN",
      },
      {
        name: "unresolved dynamic base",
        args: [
          "--url",
          "https://tenant.example.com/path",
          "--connector",
          "reap",
        ],
        result: {
          outcome: "unresolved-dynamic-base",
          connector: connectorIdentity({
            target: { kind: "builtin", connectorSlug: "reap" },
            label: "Reap",
          }),
        },
        expected: "No authoritative Reap base URL is available",
      },
      {
        name: "run context unavailable",
        args: ["--env-name", "GH_TOKEN"],
        result: { outcome: "run-context-unavailable" },
        expected: "current run context is unavailable",
      },
    ] satisfies readonly OutcomeCase[];

    it.each(outcomeCases)(
      "renders the $name outcome without starting resolved checks",
      async ({ args, result, expected }) => {
        stubDiagnostic(result);

        await expectCommandFailure(args);

        expect(getErrorOutput()).toContain(expected);
        expect(getOutput()).not.toContain("Step 1");
        expect(getOutput()).not.toContain("Step 2");
      },
    );

    it("sorts ambiguous candidates and prints sanitized selection commands", async () => {
      stubDiagnostic({
        outcome: "ambiguous",
        candidates: [
          { target: { kind: "builtin", connectorSlug: "zeta" }, label: "Zeta" },
          {
            target: { kind: "builtin", connectorSlug: "alpha" },
            label: "Alpha",
          },
        ],
      });

      await expectCommandFailure([
        "--url",
        "https://shared.example.com/path?secret=value#private",
        "--method",
        "post",
      ]);

      const error = getErrorOutput();
      expect(error).toContain("alpha, zeta");
      expect(error).toContain(
        "--url 'https://shared.example.com/path' --connector 'alpha' --method 'POST'",
      );
      expect(error).toContain(
        "--url 'https://shared.example.com/path' --connector 'zeta' --method 'POST'",
      );
      expect(error).not.toContain("secret=value");
      expect(error).not.toContain("#private");
    });
  });

  describe("endpoint and contract failures", () => {
    it.each([
      {
        name: "missing endpoint",
        status: 404,
        body: { error: { message: "Route not found", code: "NOT_FOUND" } },
        expected: "Route not found",
      },
      {
        name: "authentication failure",
        status: 401,
        body: { error: { message: "Unauthorized", code: "UNAUTHORIZED" } },
        expected: "Authentication failed",
      },
      {
        name: "authorization failure",
        status: 403,
        body: { error: { message: "Forbidden", code: "FORBIDDEN" } },
        expected: "403: Forbidden",
      },
      {
        name: "server failure",
        status: 500,
        body: { error: { message: "Server failed", code: "INTERNAL" } },
        expected: "500: Server failed",
      },
    ])(
      "surfaces $name with no fallback",
      async ({ status, body, expected }) => {
        let secondaryCalls = 0;
        server.use(
          http.post(diagnosticEndpoint(), () => {
            return HttpResponse.json(body, { status });
          }),
        );
        stubDefaultBuiltinAccount("github", builtinAccount("github"), () => {
          secondaryCalls += 1;
        });
        stubAllowedChatConnectors(["github"], () => {
          secondaryCalls += 1;
        });

        await expectCommandFailure(["--env-name", "GH_TOKEN"]);

        expect(getErrorOutput()).toContain(expected);
        expect(getOutput()).not.toContain("Step 1");
        expect(secondaryCalls).toBe(0);
      },
    );

    it("surfaces a network failure with no fallback", async () => {
      server.use(
        http.post(diagnosticEndpoint(), () => {
          return HttpResponse.error();
        }),
      );

      await expectCommandFailure(["--env-name", "GH_TOKEN"]);

      expect(getErrorOutput()).not.toBe("");
      expect(getOutput()).not.toContain("Step 1");
    });

    it("rejects a malformed successful response at runtime", async () => {
      server.use(
        http.post(diagnosticEndpoint(), () => {
          return HttpResponse.json({ outcome: "future-unsupported-outcome" });
        }),
      );

      await expectCommandFailure(["--env-name", "GH_TOKEN"]);

      expect(getErrorOutput()).not.toBe("");
      expect(getOutput()).not.toContain("Step 1");
      expect(getOutput()).not.toContain("configured for this run");
    });
  });
});
