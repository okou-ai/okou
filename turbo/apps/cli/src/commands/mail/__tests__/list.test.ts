import { join } from "node:path";
import { stripVTControlCharacters } from "node:util";
import type { ConnectorAccountInspectionResult } from "@okouai/api-contracts/contracts/connector-accounts";
import { beforeEach, expect, it, vi } from "vitest";
import { testContext } from "../../../test/cli-context";
import {
  catalogItem,
  stubConnectorCatalog,
} from "../../__tests__/helpers/connector-catalog";
import {
  runMcpConnector,
  stubCustomConnectors,
  stubRunMcpConnectors,
} from "../../__tests__/helpers/custom-connectors";
import {
  stubRunConnectorAccountInspection,
  stubRunConnectorAccountInventory,
  writeRunConnectorAccountContext,
} from "../../__tests__/helpers/run-connector-accounts";

const cli = testContext();
const thread = crypto.randomUUID();
const slug = "google-gmail-mcp";
const reconnect = {
  connectionStatus: "reconnect-required",
  reconnectReason: "authorization_expired_or_revoked",
} as const;

function mailbox(connectorSlug: string, externalEmail: string) {
  return {
    kind: "available",
    target: { kind: "builtin", connectorSlug },
    connectionId: crypto.randomUUID(),
    authMethod: "oauth",
    displayName: null,
    externalEmail,
    externalUsername: null,
    externalId: null,
    connectionStatus: "connected",
    reconnectReason: null,
    missingRequiredFields: [],
    configuredFieldKeys: [],
  } satisfies ConnectorAccountInspectionResult;
}

const a = mailbox(slug, "a@example.com");
const b = mailbox(slug, "b@example.com");
const oauth = mailbox("gmail", "b@example.com");
const outlook = mailbox("outlook-mail", "work@example.com");

function chatAccount(
  { target, connectionId }: ReturnType<typeof mailbox>,
  isCurrent = true,
) {
  return {
    target,
    connectionId,
    displayName: null,
    enabled: true,
    isCurrent,
    isDefault: false,
  };
}

function route({ target, connectionId }: ReturnType<typeof mailbox>) {
  return runMcpConnector({
    slug: target.connectorSlug,
    target,
    connectionId,
    server: "mail",
  });
}

let contextPath: string;
beforeEach(async () => {
  contextPath = join(await cli.directory(), "accounts.json");
  vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
  vi.stubEnv("OKOU_CHAT_THREAD_ID", thread);
  vi.stubEnv("OKOU_WORKSPACE_MCP_ONLY", "1");
  vi.stubEnv("OKOU_CONNECTOR_ACCOUNT_CONTEXT_FILE", contextPath);
  writeRunConnectorAccountContext(
    contextPath,
    [oauth, a, outlook].map(({ target, connectionId }) => {
      return {
        ...target,
        connectionId,
      };
    }),
  );
  cli.use(
    stubRunConnectorAccountInspection([a, b, oauth, outlook]),
    stubRunConnectorAccountInventory({
      chatThreadId: thread,
      accounts: [
        chatAccount(oauth),
        { ...chatAccount(b, false), isDefault: true },
        chatAccount(a),
      ],
    }),
    stubRunMcpConnectors([route(oauth), route(a)]),
  );
});

async function listText() {
  const result = await cli.runCli(["mail", "list"]);
  expect(result.code, result.stderr).toBe(0);
  return stripVTControlCharacters(result.stdout);
}

async function listJson() {
  const result = await cli.runCli(["mail", "list", "--json"]);
  expect(result.code, result.stderr).toBe(0);
  return JSON.parse(result.stdout).providers;
}

it("shows the current MCP sender in text and JSON and follows a switch with a stale Run file", async () => {
  const text = await listText();
  expect(text).toMatch(/gmail\s+a@example\.com\s+ready/);
  expect(text).toMatch(/outlook\s+work@example\.com\s+ready/);
  expect(text).toContain(a.connectionId);
  expect(text).not.toContain(slug);
  expect(text).not.toContain("b@example.com");
  expect(await listJson()).toMatchObject([
    {
      provider: "gmail",
      connectorSlug: slug,
      connectionId: a.connectionId,
      sender: a.externalEmail,
      status: "ready",
    },
    {
      provider: "outlook",
      connectionId: outlook.connectionId,
      sender: outlook.externalEmail,
      status: "ready",
    },
  ]);

  cli.use(
    stubRunConnectorAccountInventory({
      chatThreadId: thread,
      accounts: [chatAccount(a, false), chatAccount(b)],
    }),
    stubRunMcpConnectors([route(b)]),
  );
  expect((await listJson())[0]).toMatchObject({
    connectionId: b.connectionId,
    sender: b.externalEmail,
    status: "ready",
  });
});

it("lists an MCP-only mailbox without an ordinary Gmail binding", async () => {
  writeRunConnectorAccountContext(contextPath, [
    { ...a.target, connectionId: a.connectionId },
  ]);
  cli.use(
    stubRunConnectorAccountInventory({
      chatThreadId: thread,
      accounts: [chatAccount(a)],
    }),
    stubRunMcpConnectors([route(a)]),
  );
  expect(await listJson()).toMatchObject([
    {
      provider: "gmail",
      connectionId: a.connectionId,
      sender: a.externalEmail,
      status: "ready",
    },
    { provider: "outlook", status: "unavailable" },
  ]);
});

it("preserves the ordinary Gmail binding for mail connect and for listing outside MCP mode", async () => {
  cli.use(
    stubConnectorCatalog([catalogItem(oauth.target)]),
    stubCustomConnectors([]),
  );
  const connected = await cli.runCli(["mail", "connect", "gmail", "--json"]);
  expect(connected.code, connected.stderr).toBe(0);
  expect(JSON.parse(connected.stdout)).toMatchObject({
    action: "ready",
    connectionId: oauth.connectionId,
  });
  vi.stubEnv("OKOU_WORKSPACE_MCP_ONLY", undefined);
  expect((await listJson())[0]).toMatchObject({
    connectorSlug: "gmail",
    sender: oauth.externalEmail,
    connectionId: oauth.connectionId,
    status: "ready",
  });
  expect(await listText()).toMatch(/gmail\s+b@example\.com\s+ready/);
});

it.each([
  {
    name: "missing MCP binding",
    handler: stubRunConnectorAccountInventory({
      chatThreadId: thread,
      accounts: [chatAccount(oauth)],
    }),
    hint: "google-gmail-mcp --add",
  },
  {
    name: "disabled account",
    handler: stubRunConnectorAccountInventory({
      chatThreadId: thread,
      accounts: [{ ...chatAccount(a, false), enabled: false }],
    }),
    hint: "switch-request",
  },
  {
    name: "different Chat",
    handler: stubRunConnectorAccountInventory({
      chatThreadId: crypto.randomUUID(),
      accounts: [chatAccount(a)],
    }),
    hint: "current Chat",
  },
  {
    name: "different MCP mailbox",
    handler: stubRunMcpConnectors([route(b), route(oauth)]),
    hint: "okou mcp list --json",
  },
  {
    name: "disconnected runtime",
    handler: stubRunMcpConnectors([{ ...route(a), runtimeAvailable: false }]),
    hint: "okou mcp list --json",
  },
  {
    name: "missing account metadata",
    handler: stubRunConnectorAccountInspection([b, oauth, outlook]),
    hint: "account list google-gmail-mcp --json",
  },
  {
    name: "missing sender address",
    handler: stubRunConnectorAccountInspection([
      { ...a, externalEmail: null },
      outlook,
    ]),
    hint: "account list google-gmail-mcp --json",
  },
])(
  "reports Gmail unavailable for a $name and preserves Outlook",
  async ({ handler, hint }) => {
    cli.use(handler);
    const text = await listText();
    expect(text).toMatch(/gmail\s+-\s+unavailable/);
    expect(text).toContain(hint);
    expect(await listJson()).toMatchObject([
      {
        provider: "gmail",
        status: "unavailable",
        sender: null,
        connectionId: null,
        guidance: expect.stringContaining(hint),
      },
      { provider: "outlook", status: "ready", sender: outlook.externalEmail },
    ]);
  },
);

it.each([
  {
    source: "runtime",
    handler: stubRunMcpConnectors([
      { ...route(a), runtimeAvailable: false, ...reconnect },
    ]),
  },
  {
    source: "account",
    handler: stubRunConnectorAccountInspection([
      { ...a, ...reconnect },
      outlook,
    ]),
  },
])(
  "directs reconnection to the selected account when required by the $source",
  async ({ handler }) => {
    cli.use(handler);
    const command = `google-gmail-mcp --reconnect ${a.connectionId}`;
    expect((await listJson())[0]).toMatchObject({
      status: "reconnect",
      connectionId: a.connectionId,
      guidance: expect.stringContaining(command),
    });
    expect(await listText()).toContain(command);
  },
);
