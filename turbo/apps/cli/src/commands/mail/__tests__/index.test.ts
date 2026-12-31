import { actionPath } from "../../../test/fixtures/chat-actions";
import { commandHelp } from "../../__tests__/helpers/command-help";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import chalk from "chalk";
import { HttpResponse, http } from "msw";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

import { server } from "../../../mocks/server";
import {
  catalogItem,
  stubConnectorCatalog,
} from "../../__tests__/helpers/connector-catalog";
import { stubCustomConnectors } from "../../__tests__/helpers/custom-connectors";
import { mailCommand } from "../index";
import { linkCommand } from "../link";

const THREAD_ID = "550e8400-e29b-41d4-a716-446655440001";
const MAIL_DRAFT_ID = "550e8400-e29b-41d4-a716-446655440002";
const REVIEW_URL = `https://app.okou.ai${actionPath}`;
const RUN_GMAIL_CONNECTION_ID = "550e8400-e29b-41d4-a716-446655440003";

describe("okou mail", () => {
  const mockConsoleLog = vi.spyOn(console, "log").mockImplementation(() => {});
  const error = vi.spyOn(console, "error").mockImplementation(() => {});
  const exit = vi.spyOn(process, "exit").mockImplementation(() => {
    throw new Error("command exited");
  });
  let directory = "";
  let contextPath = "";

  function writeRunContext(): void {
    writeFileSync(
      contextPath,
      JSON.stringify({
        schemaVersion: 1,
        targets: [
          {
            kind: "builtin",
            connectorSlug: "gmail",
            connectionId: RUN_GMAIL_CONNECTION_ID,
          },
          {
            kind: "builtin",
            connectorSlug: "outlook-mail",
            connectionId: null,
          },
        ],
      }),
      "utf8",
    );
  }

  beforeEach(() => {
    directory = mkdtempSync(join(tmpdir(), "okou-mail-account-"));
    contextPath = join(directory, "context.json");
    writeRunContext();
    chalk.level = 0;
    vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
    vi.stubEnv("OKOU_TOKEN", "test-token");
    vi.stubEnv("OKOU_APP_URL", "https://app.okou.ai");
    vi.stubEnv("OKOU_CHAT_THREAD_ID", THREAD_ID);
    vi.stubEnv("OKOU_WORKSPACE_MCP_ONLY", undefined);
    vi.stubEnv("OKOU_CONNECTOR_ACCOUNT_CONTEXT_FILE", contextPath);
  });

  afterEach(() => {
    linkCommand.setOptionValue("connectionId", undefined);
    mockConsoleLog.mockClear();
    error.mockClear();
    exit.mockClear();
    vi.unstubAllEnvs();
    rmSync(directory, { recursive: true, force: true });
  });

  it.each([["list"], ["connect", "gmail"]])(
    "requires Run context: %s",
    async (...args) => {
      vi.stubEnv("OKOU_TOKEN", "");
      vi.stubEnv("OKOU_CONNECTOR_ACCOUNT_CONTEXT_FILE", "");
      await expect(
        mailCommand.parseAsync(["node", "okou", ...args]),
      ).rejects.toThrow("command exited");
      expect(error.mock.calls.flat().join("\n")).toContain(
        "The current Run execution context is unavailable",
      );
      expect(error.mock.calls.flat().join("\n")).toContain(
        "Run this command from an active Okou Run",
      );
      expect(mockConsoleLog).not.toHaveBeenCalled();
    },
  );

  it("uses MCP draft guidance for an enabled run", () => {
    vi.stubEnv("OKOU_WORKSPACE_MCP_ONLY", "1");
    const help = commandHelp(mailCommand);
    expect(help).toContain("official MCP forward");
    expect(help).toContain("new messages and replies stay draft-only");
    expect(help).toContain("okou mcp list --json for Gmail");
    expect(help).toContain(
      "okou mail link <draft-id> --connection-id <connectionId>",
    );
    expect(help).toMatch(/^\s+batch-send\b/mu);
    expect(help).toContain("okou mail batch-send --help");
    const link = commandHelp(mailCommand, "link");
    expect(link).toContain("--connection-id");
    expect(link).toContain("create_draft");
    expect(link).not.toContain("update_draft");
    expect(link).toContain("edit the same draft in Gmail");
    expect(link).not.toContain("GMAIL_TOKEN");
    expect(link).not.toContain("sendAs");
    expect(link).toContain('IdType="ImmutableId"');
    expect(link).toContain("okou mail batch-send --help");
  });

  it.each(["0", "1"])(
    "guides each review to the command's own URL (MCP only: %s)",
    (mode) => {
      vi.stubEnv("OKOU_WORKSPACE_MCP_ONLY", mode);
      const help = commandHelp(mailCommand);
      expect(help).toContain("For each review");
      const link = commandHelp(mailCommand, "link");
      expect(link).toContain("same draft ID in the original chat");
      const batch = commandHelp(mailCommand, "batch-send");
      expect(batch).toContain("okou mail batch-send with all draft IDs");
      for (const text of [help, link, batch]) {
        expect(text).toContain(
          "the exact /actions/ URL printed by the command on its own line",
        );
      }
    },
  );

  it("routes web mail through review and provider verification", () => {
    vi.stubEnv("OKOU_WORKSPACE_MCP_ONLY", "");
    const help = commandHelp(mailCommand);
    expect(help).toContain("Check okou mail list if unclear");
    expect(help).toContain("Web email is draft-only");
    expect(help).toContain("okou mail link --help");
    expect(help).toMatch(/^\s+batch-send\b/mu);
    expect(help).toContain("okou mail batch-send --help");
    const link = commandHelp(mailCommand, "link");
    expect(link).toContain("users/me/settings/sendAs");
    expect(link).toContain("the SENT label on the message");
    expect(link).toContain('IdType="ImmutableId"');
    expect(link).toContain("isDraft=false and sentDateTime");
    expect(link).toContain("okou mail batch-send --help");
  });

  it("lists the exact mail account used by the run and keeps unadmitted mail unavailable", async () => {
    server.use(
      stubConnectorCatalog([
        catalogItem({ connectorSlug: "gmail", label: "Gmail" }),
        catalogItem({
          connectorSlug: "outlook-mail",
          label: "Outlook Mail",
        }),
      ]),
      stubCustomConnectors([]),
      http.post(
        "http://localhost:3000/api/connector-accounts/inspect",
        async ({ request }) => {
          const body = connectorAccountsContract.inspect.body.parse(
            await request.json(),
          );
          return HttpResponse.json({
            results: body.selections.map((selection) => {
              return {
                missingRequiredFields: [],
                configuredFieldKeys: [],
                kind: "available" as const,
                ...selection,
                authMethod: "oauth" as const,
                displayName: "Selected Gmail",
                externalId: "selected-gmail-account",
                externalUsername: null,
                externalEmail: "selected@example.com",
                connectionStatus: "connected" as const,
                reconnectReason: null,
              };
            }),
          });
        },
      ),
    );

    await mailCommand.parseAsync(["node", "cli", "list"]);

    const listOutput = mockConsoleLog.mock.calls.flat().join("\n");
    expect(listOutput).toContain("gmail");
    expect(listOutput).toContain("selected@example.com");
    expect(listOutput).not.toContain("sender@example.com");
    expect(listOutput).toContain("ready");
    expect(listOutput).toContain("outlook");
    expect(listOutput).toContain("unavailable");

    mockConsoleLog.mockClear();
    await mailCommand.parseAsync(["node", "cli", "connect", "gmail", "--json"]);

    expect(JSON.parse(String(mockConsoleLog.mock.calls[0]?.[0]))).toStrictEqual(
      {
        provider: "gmail",
        action: "ready",
        url: null,
        context: "run",
        connectionId: RUN_GMAIL_CONNECTION_ID,
      },
    );

    mockConsoleLog.mockClear();
    await mailCommand.parseAsync([
      "node",
      "cli",
      "connect",
      "outlook",
      "--json",
    ]);

    expect(JSON.parse(String(mockConsoleLog.mock.calls[0]?.[0]))).toStrictEqual(
      {
        provider: "outlook",
        action: "unavailable",
        url: null,
        context: "run",
        connectionId: null,
      },
    );
  });

  it("returns an exact reconnect link for the Gmail account used by the run", async () => {
    server.use(
      stubConnectorCatalog([
        catalogItem({ connectorSlug: "gmail", label: "Gmail" }),
        catalogItem({
          connectorSlug: "outlook-mail",
          label: "Outlook Mail",
        }),
      ]),
      stubCustomConnectors([]),
      http.post(
        "http://localhost:3000/api/connector-accounts/inspect",
        async ({ request }) => {
          const body = connectorAccountsContract.inspect.body.parse(
            await request.json(),
          );
          return HttpResponse.json({
            results: body.selections.map((selection) => {
              return {
                missingRequiredFields: [],
                configuredFieldKeys: [],
                kind: "available" as const,
                ...selection,
                authMethod: "oauth" as const,
                displayName: "Selected Gmail",
                externalId: "selected-gmail-account",
                externalUsername: null,
                externalEmail: "selected@example.com",
                connectionStatus: "reconnect-required" as const,
                reconnectReason: "authorization_expired_or_revoked" as const,
              };
            }),
          });
        },
      ),
    );

    await mailCommand.parseAsync(["node", "cli", "connect", "gmail", "--json"]);

    expect(JSON.parse(String(mockConsoleLog.mock.calls[0]?.[0]))).toStrictEqual(
      {
        provider: "gmail",
        action: "reconnect",
        url: null,
        command: expect.stringContaining(
          "okou connector search gmail --limit 1 --callback-prompt",
        ),
        context: "run",
        connectionId: RUN_GMAIL_CONNECTION_ID,
      },
    );
  });

  it("does not show a sibling sender when run account metadata is unavailable", async () => {
    server.use(
      stubConnectorCatalog([
        catalogItem({ connectorSlug: "gmail", label: "Gmail" }),
        catalogItem({
          connectorSlug: "outlook-mail",
          label: "Outlook Mail",
        }),
      ]),
      stubCustomConnectors([]),
      http.post(
        "http://localhost:3000/api/connector-accounts/inspect",
        async ({ request }) => {
          const body = connectorAccountsContract.inspect.body.parse(
            await request.json(),
          );
          return HttpResponse.json({
            results: body.selections.map((selection) => {
              return { kind: "unavailable" as const, ...selection };
            }),
          });
        },
      ),
    );

    await mailCommand.parseAsync(["node", "cli", "list"]);

    const output = mockConsoleLog.mock.calls.flat().join("\n");
    expect(output).toContain("gmail");
    expect(output).toContain("unavailable");
    expect(output).not.toContain("sender@example.com");
    expect(output).not.toContain("ready");

    mockConsoleLog.mockClear();
    await mailCommand.parseAsync(["node", "cli", "connect", "gmail", "--json"]);
    expect(JSON.parse(String(mockConsoleLog.mock.calls[0]?.[0]))).toStrictEqual(
      {
        provider: "gmail",
        action: "unavailable",
        url: null,
        context: "run",
        connectionId: RUN_GMAIL_CONNECTION_ID,
      },
    );
  });

  it("links an existing Gmail draft and shows a standalone review URL example", async () => {
    server.use(
      http.post(
        "http://localhost:3000/api/mail/drafts/link",
        async ({ request }) => {
          expect(request.headers.get("authorization")).toBe(
            "Bearer test-token",
          );
          expect(await request.json()).toStrictEqual({
            threadId: THREAD_ID,
            gmailDraftId: "r-test-draft",
          });
          return HttpResponse.json(
            {
              mailDraftId: MAIL_DRAFT_ID,
              mailDraftUrl: REVIEW_URL,
            },
            { status: 200 },
          );
        },
      ),
    );

    await mailCommand.parseAsync(["node", "cli", "link", "r-test-draft"]);

    const output = mockConsoleLog.mock.calls.flat().join("\n");
    expect(output).toContain(
      `Example reply:\n\nYour email draft is ready to review and send.\n\n${REVIEW_URL}`,
    );
    expect(output).toContain(
      "without rewriting, shortening, reconstructing, or omitting any query parameters",
    );
    expect(output).toContain("Then end the current turn.");
  });

  it("binds a Gmail draft to the specified MCP connection and prints the returned review link", async () => {
    server.use(
      http.post(
        "http://localhost:3000/api/mail/drafts/link",
        async ({ request }) => {
          expect(await request.json()).toEqual({
            threadId: THREAD_ID,
            provider: "gmail",
            draftId: "r-created",
            connectionId: RUN_GMAIL_CONNECTION_ID,
          });
          return HttpResponse.json({
            mailDraftId: MAIL_DRAFT_ID,
            mailDraftUrl: REVIEW_URL,
          });
        },
      ),
    );
    await mailCommand.parseAsync([
      "node",
      "cli",
      "link",
      "r-created",
      "--connection-id",
      RUN_GMAIL_CONNECTION_ID,
    ]);
    expect(mockConsoleLog).toHaveBeenCalledWith(
      expect.stringContaining(REVIEW_URL),
    );
  });

  it("links an Outlook message with its provider and keeps the exact review URL", async () => {
    server.use(
      http.post(
        "http://localhost:3000/api/mail/drafts/link",
        async ({ request }) => {
          expect(await request.json()).toStrictEqual({
            threadId: THREAD_ID,
            provider: "outlook",
            outlookMessageId: "immutable-message-id",
          });
          return HttpResponse.json({
            mailDraftId: MAIL_DRAFT_ID,
            mailDraftUrl: REVIEW_URL,
          });
        },
      ),
    );
    await mailCommand.parseAsync([
      "node",
      "cli",
      "link",
      "immutable-message-id",
      "--provider",
      "outlook",
    ]);
    expect(mockConsoleLog).toHaveBeenCalledWith(
      expect.stringContaining(REVIEW_URL),
    );
  });

  it("submits the callback separately from the single-draft URL", async () => {
    server.use(
      http.post(
        "http://localhost:3000/api/mail/drafts/link",
        async ({ request }) => {
          expect(await request.json()).toMatchObject({
            resumePrompt: "Confirm the email was sent",
          });
          return HttpResponse.json(
            {
              mailDraftId: MAIL_DRAFT_ID,
              mailDraftUrl: REVIEW_URL,
            },
            { status: 200 },
          );
        },
      ),
    );

    await mailCommand.parseAsync([
      "node",
      "cli",
      "link",
      "r-test-draft",
      "--callback-prompt",
      "Confirm the email was sent",
    ]);

    const output = mockConsoleLog.mock.calls.flat().join("\n");
    const reviewUrl = new URL(output.match(/^https:\/\/\S+$/m)?.[0] ?? "");
    expect(reviewUrl.pathname + reviewUrl.search).toBe(actionPath);
    expect(output).toContain("end the current turn");
    expect(output).toContain("exact callback URL above verbatim");
    expect(output).toContain("omitting any query parameters");
  });
});
