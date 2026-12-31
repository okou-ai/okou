import {
  actionPath,
  issuedActions,
  stubChatActions,
} from "../../../test/fixtures/chat-actions";
import { createHash } from "node:crypto";
import { writeFileSync } from "node:fs";
import { mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { join } from "node:path";

import {
  isJSONRPCNotification,
  isJSONRPCRequest,
  type CallToolResult,
  type RequestId,
  type RequestParams,
  type Tool,
} from "@modelcontextprotocol/client";
import chalk from "chalk";
import { Command } from "commander";
import { http, HttpResponse } from "msw";
import {
  afterAll,
  afterEach,
  beforeAll,
  beforeEach,
  describe,
  expect,
  it,
  vi,
} from "vitest";

import { server } from "../../../mocks/server";
import { controlledDeadline } from "../../../test-fixtures/deadline";
import { registerRequestedCommand } from "../../../okou";
import {
  customConnector,
  runMcpConnector,
  stubCustomConnectors,
  stubRunMcpConnectors,
} from "../../__tests__/helpers/custom-connectors";
import { createMcpCallCommand, mcpCommand } from "../index";

const CONNECTOR_ID = "44444444-4444-4444-8444-444444444444";
const MCP_ENDPOINT = "https://mcp.example.test/server";
const SESSION_ID = "mcp-session-test";

type ProtocolEra = "modern" | "legacy";

interface SeenMcpRequest {
  readonly url: string;
  readonly httpMethod: string;
  readonly method?: string;
  readonly params?: RequestParams;
  readonly intent: string | null;
}

interface McpServerOptions {
  readonly era: ProtocolEra;
  readonly endpoint?: string;
  readonly pages?: readonly (readonly Tool[])[];
  readonly callResult?: CallToolResult;
  readonly observe?: (request: Request, method: string) => void;
  readonly callResponse?: (requestId: RequestId) => Response;
  readonly listResponse?: (requestId: RequestId) => Response;
  readonly deleteResponse?: (request: Request) => Response | Promise<Response>;
}

/** Keep a provider response pending until the command cancels that request. */
async function waitForRequestAbort(request: Request): Promise<void> {
  if (request.signal.aborted) {
    return;
  }
  await new Promise<void>((resolve) => {
    request.signal.addEventListener(
      "abort",
      () => {
        resolve();
      },
      { once: true },
    );
  });
}

// Expire the command's single budget only once the target request is in flight.
function controlledCall() {
  const deadline = controlledDeadline(1000);
  const command = new Command("mcp").addCommand(
    createMcpCallCommand(deadline.start),
  );
  return {
    command,
    async expire(request: Request) {
      const aborted = waitForRequestAbort(request);
      deadline.expire(request);
      await aborted;
    },
    expectCancelled: deadline.expectCancelled,
  };
}

function processExit(): never {
  throw new Error("process.exit called");
}

function pageCursor(params: RequestParams | undefined): string | undefined {
  if (params === undefined || !("cursor" in params)) {
    return undefined;
  }
  const cursor: unknown = params.cursor;
  return typeof cursor === "string" ? cursor : undefined;
}

function stubMcpServer(options: McpServerOptions): SeenMcpRequest[] {
  const seen: SeenMcpRequest[] = [];
  const pages = options.pages ?? [[]];
  const callResult = options.callResult ?? {
    content: [{ type: "text", text: "tool completed" }],
  };

  server.use(
    http.all(options.endpoint ?? MCP_ENDPOINT, async ({ request }) => {
      const intent = request.headers.get("x-okou-connector-intent");
      if (request.method === "DELETE") {
        seen.push({ url: request.url, httpMethod: request.method, intent });
        if (options.deleteResponse) {
          return options.deleteResponse(request);
        }
        return new HttpResponse(null, { status: 204 });
      }

      const message: unknown = await request.json();
      if (isJSONRPCNotification(message)) {
        seen.push({
          url: request.url,
          httpMethod: request.method,
          method: message.method,
          params: message.params,
          intent,
        });
        return new HttpResponse(null, { status: 204 });
      }
      if (!isJSONRPCRequest(message)) {
        return HttpResponse.json(
          {
            jsonrpc: "2.0",
            id: null,
            error: { code: -32600, message: "Invalid request" },
          },
          { status: 400 },
        );
      }

      seen.push({
        url: request.url,
        httpMethod: request.method,
        method: message.method,
        params: message.params,
        intent,
      });

      options.observe?.(request, message.method);
      if (message.method === "server/discover") {
        if (options.era === "legacy") {
          return HttpResponse.json({
            jsonrpc: "2.0",
            id: message.id,
            error: { code: -32601, message: "Method not found" },
          });
        }
        return HttpResponse.json(
          {
            jsonrpc: "2.0",
            id: message.id,
            result: {
              supportedVersions: ["2026-07-28"],
              capabilities: { tools: {} },
            },
          },
          { headers: { "mcp-session-id": SESSION_ID } },
        );
      }

      if (message.method === "initialize") {
        return HttpResponse.json(
          {
            jsonrpc: "2.0",
            id: message.id,
            result: {
              protocolVersion: "2025-06-18",
              capabilities: { tools: {} },
              serverInfo: { name: "test-mcp", version: "1.0.0" },
            },
          },
          { headers: { "mcp-session-id": SESSION_ID } },
        );
      }

      if (message.method === "tools/list") {
        if (options.listResponse) {
          return options.listResponse(message.id);
        }
        const cursor = pageCursor(message.params);
        const pageIndex = cursor === undefined ? 0 : Number(cursor);
        const tools = pages[pageIndex];
        if (tools === undefined) {
          return HttpResponse.json({
            jsonrpc: "2.0",
            id: message.id,
            error: { code: -32602, message: "Unknown cursor" },
          });
        }
        return HttpResponse.json({
          jsonrpc: "2.0",
          id: message.id,
          result: {
            ...(options.era === "modern" ? { resultType: "complete" } : {}),
            ttlMs: 0,
            cacheScope: "private",
            tools,
            ...(pageIndex + 1 < pages.length
              ? { nextCursor: String(pageIndex + 1) }
              : {}),
          },
        });
      }

      if (message.method === "tools/call") {
        if (options.callResponse) {
          return options.callResponse(message.id);
        }
        return HttpResponse.json({
          jsonrpc: "2.0",
          id: message.id,
          result: {
            ...(options.era === "modern" ? { resultType: "complete" } : {}),
            ...callResult,
          },
        });
      }

      return HttpResponse.json({
        jsonrpc: "2.0",
        id: message.id,
        error: { code: -32601, message: "Method not found" },
      });
    }),
  );
  return seen;
}

function stubConnectorList(
  overrides: Parameters<typeof runMcpConnector>[0] = {},
): void {
  server.use(stubRunMcpConnectors([runMcpConnector(overrides)]));
}

function outputText(spy: ReturnType<typeof vi.spyOn>): string {
  return spy.mock.calls.flat().join("\n");
}

function insufficientScopeResponse(scope: string): Response {
  return new HttpResponse(null, {
    status: 403,
    headers: {
      "www-authenticate": `Bearer error="insufficient_scope", scope="${scope}", resource_metadata="https://untrusted.example.test/oauth-resource", error_description="upstream-secret-description"`,
    },
  });
}

describe("okou mcp command", () => {
  const exit = vi.spyOn(process, "exit").mockImplementation(processExit);
  const consoleLog = vi.spyOn(console, "log").mockImplementation(() => {});
  const consoleError = vi.spyOn(console, "error").mockImplementation(() => {});
  let inputDirectory: string;

  beforeAll(async () => {
    inputDirectory = await mkdtemp(join(process.cwd(), ".mcp-test-"));
  });

  beforeEach(() => {
    process.exitCode = undefined;
    chalk.level = 0;
    vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
    vi.stubEnv("OKOU_TOKEN", "test-token");
  });

  afterEach(() => {
    process.exitCode = undefined;
    exit.mockClear();
    consoleLog.mockClear();
    consoleError.mockClear();
    vi.unstubAllEnvs();
  });

  afterAll(async () => {
    await rm(inputDirectory, { recursive: true, force: true });
  });

  describe("request-drive-upload", () => {
    stubChatActions();
    it("issues one review URL with the selected account and exact target, without sending file contents", async () => {
      const fileIds = [crypto.randomUUID(), crypto.randomUUID()];
      await mcpCommand.parseAsync([
        "node",
        "okou",
        "request-drive-upload",
        "--connection-id",
        CONNECTOR_ID,
        "--folder-id",
        "team-folder",
        "--file-id",
        ...fileIds,
      ]);
      expect(issuedActions).toStrictEqual([
        {
          schemaVersion: 1,
          request: {
            actionType: "drive.upload",
            arguments: {
              connectionId: CONNECTOR_ID,
              folderId: "team-folder",
              fileIds,
            },
          },
        },
      ]);
      expect(outputText(consoleLog)).toContain(
        "http://localhost:3000" + actionPath,
      );
    });
    it("includes a continuation only when there is follow-up work in this chat", async () => {
      vi.stubEnv("OKOU_CHAT_THREAD_ID", crypto.randomUUID());
      const resumePrompt = "Summarize the completed delivery.";
      await mcpCommand.parseAsync([
        "node",
        "okou",
        "request-drive-upload",
        "--connection-id",
        CONNECTOR_ID,
        "--folder-id",
        "team-folder",
        "--file-id",
        crypto.randomUUID(),
        "--callback-prompt",
        resumePrompt,
      ]);
      expect(issuedActions).toMatchObject([
        { resumePrompt, request: { actionType: "drive.upload" } },
      ]);
    });
  });

  function stubAccountTool(
    response: (request: Request) => Response | Promise<Response>,
    allowed: string[] = [],
    slug = "gmail",
    endpoint = MCP_ENDPOINT,
    serverId = "mail",
  ) {
    const account = { slug, connectionId: CONNECTOR_ID };
    const bodies: unknown[] = [];
    server.use(
      stubRunMcpConnectors([
        runMcpConnector({
          ...account,
          endpoint,
          server: serverId,
          toolPermissions: { allowed, presets: [] },
          target: { kind: "builtin", connectorSlug: account.slug },
        }),
      ]),
      http.post(
        "http://localhost:3000/api/mcp-connectors/tools",
        async ({ request }) => {
          bodies.push(await request.json());
          return response(request);
        },
      ),
    );
    return { account, bodies };
  }

  it.each(["disconnect", "deadline", "gateway timeout"])(
    "stops before calling the provider when the permission check fails with a %s",
    async (reason) => {
      const call = controlledCall();
      const { account, bodies } = stubAccountTool(async (request) => {
        if (reason === "gateway timeout")
          return new HttpResponse(null, { status: 504 });
        if (reason === "deadline") await call.expire(request);
        return HttpResponse.error();
      });
      await call.command.parseAsync([
        "node",
        "okou",
        "call",
        "gmail",
        "trash_message",
        "--input",
        '{"id":"123"}',
        "--timeout",
        "1s",
        "--json",
      ]);
      expect(process.exitCode).toBe(1);
      expect(JSON.parse(outputText(consoleLog))).toMatchObject({
        status: "error",
        error: {
          kind: "transport",
          code: "permission_check_failed",
          retryable: false,
          message: expect.stringContaining("No tool was called"),
        },
      });
      expect(bodies).toStrictEqual([
        {
          ...account,
          action: "call",
          server: "mail",
          toolName: "trash_message",
          arguments: { id: "123" },
        },
      ]);
      if (reason === "deadline") call.expectCancelled();
    },
  );

  it("scopes server IDs to the selected connector when tool names overlap", async () => {
    const { account, bodies } = stubAccountTool(() => {
      return HttpResponse.json({
        kind: "ready",
        server: "mail",
        arguments: {},
      });
    });
    const target = { kind: "builtin" as const, connectorSlug: account.slug };
    const documents = "https://mcp.example.test/documents";
    const mail = "https://mcp.example.test/mail";
    const direct = runMcpConnector({
      ...account,
      target,
      server: "documents",
      endpoint: documents,
    });
    server.use(
      stubRunMcpConnectors([
        runMcpConnector({
          slug: "google-drive",
          target: { kind: "builtin", connectorSlug: "google-drive" },
          server: "documents",
          endpoint: "https://mcp.example.test/drive",
        }),
        direct,
        {
          ...direct,
          server: "notes",
          endpoint: "https://mcp.example.test/notes",
        },
        {
          ...direct,
          server: "mail",
          endpoint: mail,
          toolPermissions: {
            allowed: ["search_threads"],
            presets: ["search_threads"],
          },
        },
      ]),
    );
    const pages = [
      [{ name: "search_threads", inputSchema: { type: "object" as const } }],
    ];
    const documentRequests = stubMcpServer({
      era: "modern",
      endpoint: documents,
      pages,
    });
    const mailRequests = stubMcpServer({
      era: "modern",
      endpoint: mail,
      pages,
    });
    const call = [
      "node",
      "okou",
      "call",
      "gmail",
      "search_threads",
      "--input",
      "{}",
      "--json",
    ];
    await mcpCommand.parseAsync(call);
    expect(outputText(consoleLog)).toContain("--server");
    expect(documentRequests).toHaveLength(0);
    expect(mailRequests).toHaveLength(0);
    expect(bodies).toHaveLength(0);
    await mcpCommand.parseAsync([...call, "--server", "documents"]);
    const isCall = ({ method }: SeenMcpRequest) => {
      return method === "tools/call";
    };
    expect(documentRequests.filter(isCall)).toMatchObject([
      { url: documents, intent: "gmail" },
    ]);
    expect(mailRequests).toHaveLength(0);
    expect(bodies).toHaveLength(0);
    await mcpCommand.parseAsync([...call, "--server", "mail"]);
    expect(documentRequests.filter(isCall)).toHaveLength(1);
    expect(mailRequests.filter(isCall)).toMatchObject([
      { url: mail, intent: "gmail" },
    ]);
    expect(bodies).toHaveLength(0);
  });

  it("uses server-specific hints to list tools and select a unique preset without sending input to the API", async () => {
    const { account, bodies } = stubAccountTool(() => {
      return HttpResponse.error();
    });
    const ids = ["messages", "drafts"];
    server.use(
      stubRunMcpConnectors(
        ids.map((id) => {
          return runMcpConnector({
            ...account,
            server: id,
            toolPermissions: {
              allowed: ["search_threads", "create_filter"],
              presets:
                id === "messages"
                  ? ["search_threads", "create_filter"]
                  : ["search_threads"],
            },
            target: { kind: "builtin", connectorSlug: "gmail" },
          });
        }),
      ),
    );
    const inputSchema = { type: "object" as const };
    const seen = stubMcpServer({
      era: "modern",
      pages: [
        [
          "search_threads",
          "create_filter",
          "trash_message",
          "send_message",
        ].map((name) => {
          return { name, inputSchema };
        }),
      ],
    });
    const list = ["node", "okou", "list-tools", "gmail", "--json"];
    const tools = ids.flatMap((server) => {
      return [
        { name: "search_threads", server, permission: "allowed", inputSchema },
        { name: "create_filter", server, permission: "allowed", inputSchema },
        {
          name: "trash_message",
          server,
          permission: "requestable",
          inputSchema,
        },
      ];
    });
    await mcpCommand.parseAsync(list);
    expect(JSON.parse(outputText(consoleLog))).toStrictEqual({
      connectorSlug: "gmail",
      tools,
    });
    consoleLog.mockClear();
    await mcpCommand.parseAsync([...list, "--server", "drafts"]);
    expect(JSON.parse(outputText(consoleLog))).toStrictEqual({
      connectorSlug: "gmail",
      tools: tools.filter((tool) => {
        return tool.server === "drafts";
      }),
    });
    const call = ["node", "okou", "call", "gmail"];
    await mcpCommand.parseAsync([...call, "search_threads", "--json"]);
    expect(outputText(consoleLog)).toContain("--server");
    await mcpCommand.parseAsync([
      ...call,
      "create_filter",
      "--input",
      '{"id":"local"}',
      "--json",
    ]);
    expect(
      seen.filter(({ method }) => {
        return method === "tools/call";
      }),
    ).toMatchObject([
      { params: { name: "create_filter", arguments: { id: "local" } } },
    ]);
    expect(bodies).toHaveLength(0);
  });

  it.each(["gmail", "google-gmail-mcp"])(
    "lists and runs only the trusted %s forward with a saved Google approval",
    async (slug) => {
      const endpoint = "https://gmailmcp.googleapis.com/mcp/v1";
      const requestId = "88888888-8888-4888-8888-888888888888";
      const input = {
        messageId: "source",
        to: ["person@example.com"],
        forwardText: "For review",
      };
      const message = {
        id: "sent",
        threadId: "thread",
        originalMessageId: input.messageId,
      };
      const prompt = {
        kind: "approval",
        source: "provider",
        actionUrl: "http://localhost:3000" + actionPath,
        requestId,
      };
      const replies = [prompt, { kind: "forwarded", message }];
      const { account, bodies } = stubAccountTool(
        () => {
          return HttpResponse.json(replies.shift());
        },
        ["forward"],
        slug,
        endpoint,
      );
      const inputSchema = { type: "object" as const };
      const seen = stubMcpServer({
        era: "modern",
        endpoint,
        pages: [
          ["forward", "reply", "send_message", "forward_message"].map(
            (name) => {
              return { name, inputSchema };
            },
          ),
        ],
      });
      await mcpCommand.parseAsync([
        "node",
        "okou",
        "list-tools",
        slug,
        "--json",
      ]);
      expect(JSON.parse(outputText(consoleLog)).tools).toStrictEqual([
        { name: "forward", server: "mail", permission: "allowed", inputSchema },
      ]);
      consoleLog.mockClear();
      const call = ["node", "okou", "call", slug, "forward", "--json"];
      await mcpCommand.parseAsync([...call, "--input", JSON.stringify(input)]);
      expect(JSON.parse(outputText(consoleLog))).toMatchObject({
        ...prompt,
        status: "elicitation_required",
      });
      consoleLog.mockClear();
      await mcpCommand.parseAsync([...call, "--elicitation-id", requestId]);
      expect(JSON.parse(outputText(consoleLog))).toMatchObject({
        structuredContent: message,
      });
      expect(bodies).toEqual([
        {
          ...account,
          action: "forward",
          toolName: "forward",
          server: "mail",
          arguments: input,
        },
        { ...account, action: "resume", toolName: "forward", requestId },
      ]);
      expect(
        seen.filter(({ method }) => {
          return method === "tools/call";
        }),
      ).toHaveLength(0);
    },
  );

  it("does not offer a tool grant when Gmail forward is absent from the allowed tools", async () => {
    const endpoint = "https://gmailmcp.googleapis.com/mcp/v1";
    const { bodies } = stubAccountTool(
      () => {
        return HttpResponse.error();
      },
      [],
      "gmail",
      endpoint,
    );
    stubMcpServer({
      era: "modern",
      endpoint,
      pages: [[{ name: "forward", inputSchema: { type: "object" } }]],
    });
    await mcpCommand.parseAsync([
      "node",
      "okou",
      "list-tools",
      "gmail",
      "--json",
    ]);
    expect(JSON.parse(outputText(consoleLog)).tools).toEqual([]);
    consoleLog.mockClear();
    await mcpCommand.parseAsync([
      "node",
      "okou",
      "call",
      "gmail",
      "forward",
      "--json",
      "--input",
      "{}",
    ]);
    expect(JSON.parse(outputText(consoleLog))).toMatchObject({
      error: { code: "tool_not_found", retryable: false },
    });
    expect(bodies).toHaveLength(0);
  });

  it("does not ask the member to grant an unknown tool missing from the server", async () => {
    const actionUrl = "http://localhost:3000" + actionPath;
    stubAccountTool(() => {
      return HttpResponse.json({
        kind: "approval",
        verifyToolOn: "mail",
        source: "okou",
        actionUrl,
        requestId: "88888888-8888-4888-8888-888888888888",
      });
    });
    const seen = stubMcpServer({ era: "modern", pages: [[]] });
    await mcpCommand.parseAsync([
      "node",
      "okou",
      "call",
      "gmail",
      "create_missing",
      "--input",
      "{}",
      "--json",
    ]);
    expect(outputText(consoleLog)).not.toContain(actionUrl);
    expect(JSON.parse(outputText(consoleLog))).toMatchObject({
      error: { code: "tool_not_found" },
    });
    expect(
      seen.some(({ method }) => {
        return method === "tools/call";
      }),
    ).toBe(false);
  });

  it("preserves a provider tool error after approval in the standard JSON error envelope", async () => {
    const result: CallToolResult = {
      content: [{ type: "text", text: "Rejected" }],
      isError: true,
    };
    const { bodies } = stubAccountTool(() => {
      return HttpResponse.json({
        kind: "ready",
        server: "mail",
        arguments: {},
      });
    });
    stubMcpServer({
      era: "modern",
      pages: [[{ name: "trash_message", inputSchema: { type: "object" } }]],
      callResult: result,
    });
    await mcpCommand.parseAsync([
      "node",
      "okou",
      "call",
      "gmail",
      "trash_message",
      "--input",
      "{}",
      "--json",
    ]);
    expect(process.exitCode).toBe(1);
    expect(JSON.parse(outputText(consoleLog))).toMatchObject({
      status: "error",
      error: { kind: "tool", code: "tool_error" },
      result,
    });
    expect(bodies).toHaveLength(1);
  });

  const drive = "google-workspace-drive-mcp";
  const driveUrl = "https://drivemcp.googleapis.com/mcp/v1";

  it("binds Drive upload approval to a file, keeping bytes out of both confirmations", async () => {
    const tool = "create_file";
    const requestId = "88888888-8888-4888-8888-888888888888";
    const file = join(inputDirectory, "input.bin");
    const data = Buffer.alloc(300_001, 120);
    await writeFile(file, data);
    const reference = {
      byteLength: data.length,
      sha256: createHash("sha256").update(data).digest("hex"),
    };
    const input = {
      title: "report.bin",
      contentMimeType: "application/octet-stream",
    };
    const args = {
      ...input,
      disableConversionToGoogleType: true,
      base64Content: reference,
    };
    const requestedSchema = {
      type: "object",
      required: ["approval_choice"],
      properties: {
        approval_choice: { type: "string", enum: ["ALLOW_ONCE", "DENY_ONCE"] },
      },
    };
    const payload = {
      v: 1,
      source: drive,
      message: "Approve?",
      requestedSchema,
    };
    const replay = {
      key: "decision",
      state: "drive-state",
      payload,
      answer: { action: "accept", content: { approval_choice: "ALLOW_ONCE" } },
    };
    const ready = { kind: "ready", server: "drive", arguments: args };
    const replies = [
      ready,
      {
        kind: "approval",
        source: "provider",
        requestId,
        actionUrl: "http://localhost:3000" + actionPath,
      },
      { ...ready, replay },
      { ...ready, replay },
    ];
    const { bodies } = stubAccountTool(
      () => {
        return HttpResponse.json(replies.shift());
      },
      [],
      drive,
      driveUrl,
      "drive",
    );
    let calls = 0;
    const fileHeaders: string[] = [];
    const seen = stubMcpServer({
      endpoint: driveUrl,
      era: "modern",
      pages: [[{ name: tool, inputSchema: { type: "object" } }]],
      observe: (req, method) => {
        const header = req.headers.get("X-Okou-Mcp-File");
        if (header) fileHeaders.push(method + " " + header);
      },
      callResponse: (id) => {
        calls++;
        return HttpResponse.json({
          jsonrpc: "2.0",
          id,
          result:
            calls === 1
              ? {
                  resultType: "input_required",
                  content: [],
                  requestState: replay.state,
                  inputRequests: {
                    decision: {
                      method: "elicitation/create",
                      params: {
                        mode: "form",
                        message: payload.message,
                        requestedSchema,
                      },
                    },
                  },
                }
              : {
                  resultType: "complete",
                  content: [{ type: "text", text: "done" }],
                },
        });
      },
    });
    const command = [
      "node",
      "okou",
      "call",
      drive,
      tool,
      "--upload-file",
      file,
      "--json",
    ];
    server.use(
      http.get("*/api/feature-switches/enabled", () => {
        return HttpResponse.json({ enabled: ["approvalPresentation"] });
      }),
    );
    const presentation = { title: "Upload the weekly report" };
    await mcpCommand.parseAsync([
      ...command,
      "--input",
      JSON.stringify(input),
      "--approval",
      JSON.stringify(presentation),
    ]);
    expect(bodies[0]).toMatchObject({
      action: "call",
      arguments: args,
      presentation,
    });
    expect(bodies[1]).toMatchObject({
      action: "confirm",
      arguments: args,
      presentation,
    });
    expect(JSON.stringify(args)).not.toContain(presentation.title);
    expect(JSON.stringify(bodies)).not.toContain(file);
    expect(JSON.stringify(bodies).length).toBeLessThan(2000);
    expect(outputText(consoleLog)).toContain(
      "http://localhost:3000" + actionPath,
    );
    const resume = [...command, "--elicitation-id", requestId];
    await writeFile(file, Buffer.alloc(data.length, 4));
    await mcpCommand.parseAsync(resume);
    expect(calls).toBe(1);
    expect(outputText(consoleLog)).toContain("unchanged");
    await writeFile(file, data);
    process.exitCode = undefined;
    await mcpCommand.parseAsync(resume);
    expect(bodies[3]).toMatchObject({
      action: "resume",
      upload: reference,
      requestId,
    });
    expect(fileHeaders).toStrictEqual([
      "tools/call create_file",
      "tools/call create_file",
    ]);
    const sent = seen.filter(({ method }) => {
      return method === "tools/call";
    });
    expect(sent).toHaveLength(2);
    for (const request of sent) {
      expect(request.params).toMatchObject({
        name: tool,
        arguments: { ...args, base64Content: data.toString("base64") },
      });
    }
  });

  it("sends a sized Drive revision with multibyte metadata exactly once on 401", async () => {
    const file = join(inputDirectory, "revision.bin");
    const data = Buffer.alloc(8 * 1024 * 1024, "0123456789abcdef");
    await writeFile(file, data);
    const tool = "upload_file_revision";
    const input = {
      fileId: "doc",
      contentMimeType: "application/octet-stream",
      etag: '版本"🎞',
    };
    stubAccountTool(HttpResponse.error, [tool], drive, driveUrl, "drive");
    stubMcpServer({
      endpoint: driveUrl,
      era: "modern",
      pages: [[{ name: tool, inputSchema: { type: "object" } }]],
    });
    const calls: { length: string | null; body: string }[] = [];
    server.use(
      http.post(driveUrl, async ({ request }) => {
        if (request.headers.get("Mcp-Method") !== "tools/call") return;
        calls.push({
          length: request.headers.get("content-length"),
          body: await request.text(),
        });
        return new HttpResponse(null, { status: 401 });
      }),
    );
    await mcpCommand.parseAsync([
      "node",
      "okou",
      "call",
      drive,
      tool,
      "--upload-file",
      file,
      "--input",
      JSON.stringify(input),
      "--json",
    ]);
    expect(calls).toHaveLength(1);
    const [call] = calls;
    if (!call) throw new Error("Missing Drive upload");
    expect(call.length).toBe(String(Buffer.byteLength(call.body)));
    expect(JSON.parse(call.body)).toMatchObject({
      params: {
        name: tool,
        arguments: { ...input, base64Content: data.toString("base64") },
      },
    });
    expect(process.exitCode).toBe(1);
  });

  it("never completes a Drive upload if the source changes during discovery", async () => {
    const file = join(inputDirectory, "changed.bin");
    await writeFile(file, "original");
    const tool = "create_file";
    stubAccountTool(HttpResponse.error, [tool], drive, driveUrl, "drive");
    const seen = stubMcpServer({
      endpoint: driveUrl,
      era: "modern",
      pages: [[{ name: tool, inputSchema: { type: "object" } }]],
      observe: (_request, method) => {
        if (method === "tools/list") writeFileSync(file, "modified");
      },
    });
    await mcpCommand.parseAsync([
      "node",
      "okou",
      "call",
      drive,
      tool,
      "--upload-file",
      file,
      "--input",
      '{"contentMimeType":"application/octet-stream"}',
      "--json",
    ]);
    expect(process.exitCode).toBe(1);
    expect(seen).toContainEqual(
      expect.objectContaining({ method: "tools/list" }),
    );
    expect(seen).not.toContainEqual(
      expect.objectContaining({ method: "tools/call" }),
    );
  });

  it.each(["structured", "text"])(
    "saves a %s Drive response to an exclusive output file",
    async (kind) => {
      const tool = "download_file_content";
      const data = Buffer.alloc(150_000, 42);
      const payload = {
        id: "file",
        title: "provider-name",
        mimeType: "image/png",
        content: data.toString("base64"),
      };
      const file = join(inputDirectory, kind + ".png");
      stubAccountTool(
        () => {
          return HttpResponse.error();
        },
        [tool],
        drive,
        driveUrl,
        "drive",
      );
      stubMcpServer({
        endpoint: driveUrl,
        era: "modern",
        pages: [[{ name: tool, inputSchema: { type: "object" } }]],
        callResult:
          kind === "structured"
            ? { content: [], structuredContent: payload }
            : { content: [{ type: "text", text: JSON.stringify(payload) }] },
      });
      const command = [
        "node",
        "okou",
        "call",
        drive,
        tool,
        "--input",
        '{"fileId":"file"}',
        "--output-file",
        file,
        "--json",
      ];
      await mcpCommand.parseAsync(command);
      expect(outputText(consoleLog)).toContain('"byteLength":150000');
      expect(outputText(consoleLog)).not.toContain(payload.content);
      expect((await readFile(file)).equals(data)).toBe(true);
      await writeFile(file, "local");
      await mcpCommand.parseAsync(command);
      expect(process.exitCode).toBe(1);
      expect(await readFile(file, "utf8")).toBe("local");
    },
  );

  it.each([
    [8 * 1024 * 1024 + 1, {}, "8 MiB"],
    [12, { textContent: "included" }, "inline file content"],
    [0, {}, "non-empty"],
  ] as const)(
    "rejects invalid Drive uploads before requesting any grant (%i bytes)",
    async (size, extra, message) => {
      const file = join(inputDirectory, "invalid.bin");
      await writeFile(file, Buffer.alloc(size));
      const { bodies } = stubAccountTool(
        () => {
          return HttpResponse.error();
        },
        [],
        drive,
        driveUrl,
        "drive",
      );
      await mcpCommand.parseAsync([
        "node",
        "okou",
        "call",
        drive,
        "upload_file_revision",
        "--input",
        JSON.stringify({
          fileId: "doc",
          contentMimeType: "text/plain",
          ...extra,
        }),
        "--upload-file",
        file,
        "--json",
      ]);
      expect(outputText(consoleLog)).toContain(message);
      expect(bodies).toHaveLength(0);
    },
  );
  it("does not attach local files to a similarly named connector", async () => {
    const { bodies } = stubAccountTool(
      () => {
        return HttpResponse.error();
      },
      [],
      "google-drive",
      driveUrl,
      "drive",
    );
    await mcpCommand.parseAsync([
      "node",
      "okou",
      "call",
      "google-drive",
      "create_file",
      "--input",
      "{}",
      "--upload-file",
      "missing.bin",
      "--json",
    ]);
    expect(bodies).toHaveLength(0);
    expect(outputText(consoleLog)).toContain("official Drive");
  });

  it("forwards the saved member answer only with the confirmed provider call", async () => {
    const requestId = "88888888-8888-4888-8888-888888888888";
    const input = { id: "original" };
    const payload = {
      v: 1,
      source: "gmail",
      message: "Approve?",
      requestedSchema: {
        type: "object",
        properties: {
          approval_choice: {
            type: "string",
            enum: ["ALLOW_ONCE", "DENY_ONCE"],
          },
        },
        required: ["approval_choice"],
      },
    };
    const answer = {
      action: "accept",
      content: { approval_choice: "ALLOW_ONCE" },
    };
    const prompt = { key: "decision", state: "provider-state", payload };
    const approval = {
      kind: "approval",
      source: "provider",
      requestId,
      actionUrl: "http://localhost:3000" + actionPath,
    };
    const ready = { kind: "ready", server: "mail", arguments: input };
    const replies = [approval, { ...ready, replay: { ...prompt, answer } }];
    const { bodies } = stubAccountTool(() => {
      return HttpResponse.json(replies.shift());
    }, ["trash_message"]);
    const confirmations: string[] = [];
    let calls = 0;
    const seen = stubMcpServer({
      era: "modern",
      pages: [[{ name: "trash_message", inputSchema: { type: "object" } }]],
      observe: (req, method) => {
        expect(req.headers.has("Authorization")).toBe(false);
        const id = req.headers.get("X-Okou-Mcp-Confirmation");
        if (id) confirmations.push(method + " " + id);
      },
      callResponse: (id) => {
        calls++;
        const { message, requestedSchema } = payload;
        return HttpResponse.json({
          id,
          jsonrpc: "2.0",
          result:
            calls === 1
              ? {
                  resultType: "input_required",
                  content: [],
                  requestState: prompt.state,
                  inputRequests: {
                    decision: {
                      method: "elicitation/create",
                      params: { mode: "form", message, requestedSchema },
                    },
                  },
                }
              : {
                  resultType: "complete",
                  content: [{ type: "text", text: "done" }],
                },
        });
      },
    });
    const args = ["node", "okou", "call", "gmail", "trash_message", "--json"];
    await mcpCommand.parseAsync([...args, "--input", JSON.stringify(input)]);
    expect(bodies).toHaveLength(1);
    expect(bodies[0]).toMatchObject({
      action: "confirm",
      arguments: input,
      server: "mail",
      prompt,
    });
    expect(outputText(consoleLog)).toContain(approval.actionUrl);
    await mcpCommand.parseAsync([...args, "--elicitation-id", requestId]);
    expect(bodies).toHaveLength(2);
    expect(bodies[1]).toMatchObject({ action: "resume", requestId });
    expect(confirmations).toStrictEqual(["tools/call " + requestId]);
    expect(
      seen
        .filter(({ method }) => {
          return method === "tools/call";
        })
        .map(({ params }) => {
          return params;
        }),
    ).toMatchObject([
      { name: "trash_message", arguments: input },
      {
        name: "trash_message",
        arguments: input,
        inputResponses: { decision: answer },
        requestState: prompt.state,
      },
    ]);
    expect(outputText(consoleLog)).toContain("done");
  });

  it("resumes an approved tool whose name looks like a CLI option", async () => {
    const { account, bodies } = stubAccountTool(
      () => {
        return HttpResponse.json({
          kind: "ready",
          server: "mail",
          arguments: {},
        });
      },
      ["-lookup"],
      "notion",
    );
    const seen = stubMcpServer({
      era: "modern",
      pages: [[{ name: "-lookup", inputSchema: { type: "object" } }]],
    });
    const requestId = "88888888-8888-4888-8888-888888888888";
    const command = `okou mcp call --elicitation-id ${requestId} -- builtin:notion -lookup`;
    const argv = ["node", ...command.split(" ")];
    const program = new Command("okou");
    await registerRequestedCommand(program, argv);
    await program.parseAsync(argv);
    expect(bodies).toStrictEqual([
      { ...account, action: "resume", toolName: "-lookup", requestId },
    ]);
    expect(seen).toContainEqual(
      expect.objectContaining({
        method: "tools/call",
        params: expect.objectContaining({ name: "-lookup" }),
      }),
    );
  });

  it("resumes a protected tool on the saved server without accepting an agent answer", async () => {
    const { account, bodies } = stubAccountTool(() => {
      return HttpResponse.json({
        kind: "ready",
        server: "mail",
        arguments: {},
      });
    });
    await mcpCommand.parseAsync(["node", "okou", "list", "--json"]);
    expect(outputText(consoleLog)).toContain(MCP_ENDPOINT);
    const seen = stubMcpServer({
      era: "modern",
      pages: [[{ name: "trash_message", inputSchema: { type: "object" } }]],
    });
    const requestId = "88888888-8888-4888-8888-888888888888";
    const args = [
      "node",
      "okou",
      "call",
      "gmail",
      "trash_message",
      "--elicitation-id",
      requestId,
      "--json",
    ];
    await mcpCommand.parseAsync(args);
    expect(
      seen.some(({ method }) => {
        return method === "tools/call";
      }),
    ).toBe(true);
    expect(bodies).toStrictEqual([
      { ...account, action: "resume", toolName: "trash_message", requestId },
    ]);
    await expect(
      mcpCommand.parseAsync([
        "node",
        "okou",
        "call",
        "gmail",
        "trash_message",
        "--input",
        JSON.stringify({ id: "private-value" + "字".repeat(44 * 1024) }),
      ]),
    ).rejects.toThrow("process.exit called");
    expect(outputText(consoleError)).toContain("128 KiB");
    expect(outputText(consoleError)).not.toContain("private-value");
    expect(bodies).toHaveLength(1);
    await mcpCommand.parseAsync([...args, "--elicitation-action", "accept"]);
    expect(process.exitCode).toBe(1);
    expect(bodies).toHaveLength(1);
  });

  it("preserves admitted account facts when runtime availability differs from management state", async () => {
    const setup = {
      reconnectReason: "configuration_invalid" as const,
      missingRequiredFields: [],
      configuredFieldKeys: ["token"],
      connectionStatus: "reconnect-required" as const,
    };
    server.use(stubRunMcpConnectors([runMcpConnector(setup)]));
    await mcpCommand.parseAsync(["node", "okou", "list", "--json"]);
    expect(JSON.parse(outputText(consoleLog))).toEqual({
      connectors: [
        expect.objectContaining({
          ...setup,
          runtimeAvailable: true,
          connectionId: "77777777-7777-4777-8777-777777777777",
          target: { kind: "custom", customConnectorId: CONNECTOR_ID },
        }),
      ],
    });
  });

  it("lists server-authorized MCP definitions with safe JSON fields", async () => {
    const secondId = "55555555-5555-4555-8555-555555555555";
    server.use(
      stubRunMcpConnectors([
        runMcpConnector({
          target: { kind: "custom", customConnectorId: secondId },
          slug: "_alpha",
          displayName: "Alpha MCP",
          endpoint: "https://alpha-mcp.example.test/server",
          runtimeAvailable: false,
        }),
        runMcpConnector({ slug: "_zulu" }),
      ]),
    );

    await mcpCommand.parseAsync(["node", "okou", "list", "--json"]);

    expect(consoleLog).toHaveBeenCalledWith(
      JSON.stringify({
        connectors: [
          {
            slug: "_alpha",
            target: { kind: "custom", customConnectorId: secondId },
            connectionId: "77777777-7777-4777-8777-777777777777",
            displayName: "Alpha MCP",
            transport: "streamable-http",
            endpoint: "https://alpha-mcp.example.test/server",
            runtimeAvailable: false,
            connectionStatus: "connected",
            reconnectReason: null,
            missingRequiredFields: [],
            configuredFieldKeys: [],
          },
          {
            slug: "_zulu",
            target: { kind: "custom", customConnectorId: CONNECTOR_ID },
            connectionId: "77777777-7777-4777-8777-777777777777",
            displayName: "Acme MCP",
            transport: "streamable-http",
            endpoint: MCP_ENDPOINT,
            runtimeAvailable: true,
            connectionStatus: "connected",
            reconnectReason: null,
            missingRequiredFields: [],
            configuredFieldKeys: [],
          },
        ],
      }),
    );
    const output = outputText(consoleLog);
    expect(output).not.toContain("Authorization");
    expect(output).not.toContain("secrets.secret");
  });

  it.each([
    { runtimeAvailable: undefined },
    { runtimeAvailable: "private-invalid-value" },
    { runtimeAvailable: null },
  ])("rejects missing or malformed runtime facts: %j", async (facts) => {
    server.use(
      http.get("http://localhost:3000/api/mcp-connectors", () => {
        return HttpResponse.json({
          connectors: [{ ...runMcpConnector(), ...facts }],
        });
      }),
    );
    await expect(
      mcpCommand.parseAsync(["node", "okou", "list", "--json"]),
    ).rejects.toThrow("process.exit called");
    expect(consoleLog).not.toHaveBeenCalled();
    expect(outputText(consoleError)).not.toContain("private-invalid-value");
  });

  it("rejects a shared admitted MCP name before opening either server", async () => {
    const otherId = "55555555-5555-4555-8555-555555555555";
    server.use(
      stubRunMcpConnectors([
        runMcpConnector(),
        runMcpConnector({
          target: { kind: "custom", customConnectorId: otherId },
          slug: "_other",
        }),
      ]),
    );
    const seen = stubMcpServer({ era: "modern" });
    await expect(
      mcpCommand.parseAsync(["node", "okou", "list-tools", "Acme MCP"]),
    ).rejects.toThrow("process.exit called");
    expect(seen).toStrictEqual([]);
    const output = outputText(consoleError);
    expect(output).toContain(`custom:${CONNECTOR_ID}`);
    expect(output).toContain(`custom:${otherId}`);
  });

  it.each([
    "_acme-mcp",
    CONNECTOR_ID,
    `custom:${CONNECTOR_ID}`,
    "custom:_acme-mcp",
    "Acme MCP",
  ])(
    "discovers tools selected by %s with exact intent and cleanup",
    async (selector) => {
      const searchTool = {
        name: "search",
        description: "Search documents",
        inputSchema: {
          type: "object",
          properties: { query: { type: "string" } },
        },
      } satisfies Tool;
      const fetchTool = {
        name: "fetch",
        inputSchema: {
          type: "object",
          properties: { id: { type: "string" } },
        },
      } satisfies Tool;
      const tools = [searchTool, fetchTool];
      stubConnectorList();
      const seen = stubMcpServer({
        era: "modern",
        pages: [[searchTool], [fetchTool]],
      });

      await mcpCommand.parseAsync([
        "node",
        "okou",
        "list-tools",
        selector,
        "--json",
      ]);

      expect(consoleLog).toHaveBeenCalledWith(
        JSON.stringify({ connectorSlug: "_acme-mcp", tools }),
      );
      expect(
        seen.map((request) => {
          return request.method ?? request.httpMethod;
        }),
      ).toEqual(["server/discover", "tools/list", "tools/list"]);
      expect(seen[2]?.params).toMatchObject({ cursor: "1" });
      expect(
        seen.every((request) => {
          return request.intent === CONNECTOR_ID;
        }),
      ).toBe(true);
    },
  );

  it.each(
    (["modern", "legacy"] as const).flatMap((era) => {
      return (["builtin", "custom"] as const).map((kind) => {
        return { era, kind };
      });
    }),
  )(
    "preserves the selected $kind connector's endpoint query and intent with $era MCP",
    async ({ era, kind }) => {
      const otherId = "55555555-5555-4555-8555-555555555555";
      const siblingSlug = kind === "builtin" ? "query-a" : "_query-a";
      const slug = kind === "builtin" ? "query-b" : "_query-b";
      const endpoint = `${MCP_ENDPOINT}?hl=en&tag=one&tag=two&empty=&encoded=a%20b&literal=a+b&slash=%2f`;
      server.use(
        stubRunMcpConnectors([
          runMcpConnector({
            endpoint: `${MCP_ENDPOINT}?hl=de`,
            slug: siblingSlug,
            ...(kind === "builtin" ? { server: "primary" } : {}),
            target:
              kind === "builtin"
                ? { kind: "builtin", connectorSlug: siblingSlug }
                : { kind: "custom", customConnectorId: CONNECTOR_ID },
          }),
          runMcpConnector({
            endpoint,
            slug,
            ...(kind === "builtin" ? { server: "primary" } : {}),
            target:
              kind === "builtin"
                ? { kind: "builtin", connectorSlug: slug }
                : { kind: "custom", customConnectorId: otherId },
          }),
        ]),
      );
      const seen = stubMcpServer({ era });

      await mcpCommand.parseAsync([
        "node",
        "okou",
        "list-tools",
        slug,
        "--json",
      ]);

      expect(consoleLog).toHaveBeenCalledWith(
        JSON.stringify({ connectorSlug: slug, tools: [] }),
      );
      expect(seen.length).toBeGreaterThan(0);
      expect(
        new Set(
          seen.map((request) => {
            return request.url;
          }),
        ),
      ).toStrictEqual(new Set([endpoint]));
      expect(
        new Set(
          seen.map((request) => {
            return request.intent;
          }),
        ),
      ).toStrictEqual(new Set([kind === "builtin" ? slug : otherId]));
    },
  );

  it.each(["_acme-mcp", CONNECTOR_ID, "Acme MCP"])(
    "calls the exact tool selected by %s once after the 2025 handshake",
    async (selector) => {
      const tool = {
        name: "search",
        description: "Search documents",
        inputSchema: {
          type: "object",
          properties: { query: { type: "string" } },
          required: ["query"],
        },
      } satisfies Tool;
      const callResult = {
        content: [{ type: "text", text: "one result" }],
      } satisfies CallToolResult;
      stubConnectorList();
      const seen = stubMcpServer({
        era: "legacy",
        pages: [[tool]],
        callResult,
      });

      await mcpCommand.parseAsync([
        "node",
        "okou",
        "call",
        selector,
        "search",
        "--input",
        '{"query":"okou"}',
        "--json",
      ]);

      expect(consoleLog).toHaveBeenCalledWith(JSON.stringify(callResult));
      expect(process.exitCode).toBeUndefined();
      expect(
        seen.map((request) => {
          return request.method ?? request.httpMethod;
        }),
      ).toEqual([
        "server/discover",
        "initialize",
        "notifications/initialized",
        "tools/list",
        "tools/call",
        "DELETE",
      ]);
      const calls = seen.filter((request) => {
        return request.method === "tools/call";
      });
      expect(calls).toHaveLength(1);
      expect(calls[0]?.params).toMatchObject({
        name: "search",
        arguments: { query: "okou" },
      });
      expect(
        seen.every((request) => {
          return request.intent === CONNECTOR_ID;
        }),
      ).toBe(true);
    },
  );

  it("reads call input from a file without exposing its contents", async () => {
    const inputPath = join(inputDirectory, "input.json");
    await writeFile(inputPath, '{"query":"from-file"}', "utf8");
    stubConnectorList();
    const seen = stubMcpServer({
      era: "modern",
      pages: [
        [
          {
            name: "search",
            inputSchema: { type: "object" },
          },
        ],
      ],
    });

    await mcpCommand.parseAsync([
      "node",
      "okou",
      "call",
      "_acme-mcp",
      "search",
      "--input-file",
      inputPath,
      "--json",
    ]);

    const call = seen.find((request) => {
      return request.method === "tools/call";
    });
    expect(call?.params).toMatchObject({
      arguments: { query: "from-file" },
    });
  });

  it("reads call input from piped stdin", async () => {
    const stdinIterator = vi
      .spyOn(process.stdin, Symbol.asyncIterator)
      .mockImplementation(async function* (): AsyncGenerator<
        Buffer,
        undefined,
        unknown
      > {
        yield Buffer.from('{"query":"from-stdin"}');
        return undefined;
      });
    stubConnectorList();
    const seen = stubMcpServer({
      era: "modern",
      pages: [
        [
          {
            name: "search",
            inputSchema: { type: "object" },
          },
        ],
      ],
    });

    try {
      await mcpCommand.parseAsync([
        "node",
        "okou",
        "call",
        "_acme-mcp",
        "search",
        "--json",
      ]);
    } finally {
      stdinIterator.mockRestore();
    }

    const call = seen.find((request) => {
      return request.method === "tools/call";
    });
    expect(call?.params).toMatchObject({
      arguments: { query: "from-stdin" },
    });
  });

  it("rejects conflicting input sources before resolving the connector", async () => {
    const inputPath = join(inputDirectory, "conflicting-input.json");
    await writeFile(inputPath, "{}", "utf8");
    let apiCalls = 0;
    server.use(
      http.get("http://localhost:3000/api/custom-connectors", () => {
        apiCalls++;
        return HttpResponse.json({ connectors: [] });
      }),
    );

    await expect(
      mcpCommand.parseAsync([
        "node",
        "okou",
        "call",
        "_acme-mcp",
        "search",
        "--input",
        "{}",
        "--input-file",
        inputPath,
      ]),
    ).rejects.toThrow("process.exit called");

    expect(apiCalls).toBe(0);
  });

  it("rejects invalid JSON before opening an MCP connection", async () => {
    stubConnectorList();
    const seen = stubMcpServer({ era: "modern" });

    await expect(
      mcpCommand.parseAsync([
        "node",
        "okou",
        "call",
        "_acme-mcp",
        "search",
        "--input",
        "{",
      ]),
    ).rejects.toThrow("process.exit called");

    expect(seen).toHaveLength(0);
    expect(outputText(consoleError)).toContain(
      "MCP tool input must be valid JSON",
    );
  });

  it("returns action-level input failures as client JSON errors", async () => {
    stubConnectorList();
    const seen = stubMcpServer({ era: "modern" });

    await mcpCommand.parseAsync([
      "node",
      "okou",
      "call",
      "_acme-mcp",
      "search",
      "--input",
      "{",
      "--json",
    ]);

    expect(seen).toHaveLength(0);
    expect(consoleLog).toHaveBeenCalledWith(
      JSON.stringify({
        status: "error",
        error: {
          kind: "client",
          code: "invalid_input",
          message: "MCP tool input must be valid JSON",
          retryable: false,
        },
      }),
    );
    expect(process.exitCode).toBe(1);
  });

  it("rejects non-object JSON before opening an MCP connection", async () => {
    stubConnectorList();
    const seen = stubMcpServer({ era: "modern" });

    await expect(
      mcpCommand.parseAsync([
        "node",
        "okou",
        "call",
        "_acme-mcp",
        "search",
        "--input",
        "[]",
      ]),
    ).rejects.toThrow("process.exit called");

    expect(seen).toHaveLength(0);
    expect(outputText(consoleError)).toContain(
      "MCP tool input must be a JSON object",
    );
  });

  it("does not retry a failed tool call or expose its upstream body", async () => {
    const upstreamSecret = "upstream-secret-value";
    stubConnectorList();
    const seen = stubMcpServer({
      era: "modern",
      pages: [
        [
          {
            name: "side-effect",
            inputSchema: { type: "object" },
          },
        ],
      ],
      callResponse: () => {
        return HttpResponse.text(upstreamSecret, { status: 500 });
      },
    });

    await expect(
      mcpCommand.parseAsync([
        "node",
        "okou",
        "call",
        "_acme-mcp",
        "side-effect",
        "--input",
        "{}",
      ]),
    ).rejects.toThrow("process.exit called");

    expect(
      seen.filter((request) => {
        return request.method === "tools/call";
      }),
    ).toHaveLength(1);
    const errors = outputText(consoleError);
    expect(errors).toContain(
      "MCP server request failed (HTTP 500, tools/call)",
    );
    expect(errors).not.toContain(upstreamSecret);
    expect(errors).not.toContain("Error POSTing");
  });

  it("reports only safe labels from the final Gmail HTTP failure after a retry", async () => {
    stubAccountTool(
      () => {
        return HttpResponse.error();
      },
      ["list_labels"],
      "google-gmail-mcp",
    );
    let attempts = 0;
    const seen = stubMcpServer({
      era: "modern",
      pages: [[{ name: "list_labels", inputSchema: { type: "object" } }]],
      callResponse: () => {
        if (++attempts === 1) {
          return new HttpResponse("private-initial-failure", { status: 401 });
        }
        return HttpResponse.json(
          {
            error: {
              status: "UNAUTHENTICATED",
              message: "private-message",
              details: [
                {
                  reason: "ACCESS_TOKEN_EXPIRED",
                  metadata: { account: "private-account" },
                },
              ],
            },
          },
          {
            status: 401,
            statusText: "private-status",
            headers: {
              "www-authenticate":
                'Bearer error="invalid_token", error_description="private-description", realm="private-realm"',
            },
          },
        );
      },
    });
    await mcpCommand.parseAsync([
      "node",
      "okou",
      "call",
      "google-gmail-mcp",
      "list_labels",
      "--input",
      "{}",
      "--json",
    ]);
    expect(process.exitCode).toBe(1);
    expect(JSON.parse(outputText(consoleLog))).toEqual({
      status: "error",
      error: {
        kind: "transport",
        code: "unauthorized",
        httpStatus: 401,
        message:
          "MCP server rejected authentication (HTTP 401, tools/call, Bearer invalid_token, UNAUTHENTICATED, ACCESS_TOKEN_EXPIRED). Reconnect the connector account and try again.",
        retryable: false,
      },
    });
    expect(outputText(consoleError)).not.toContain("private-");
    expect(
      seen.filter((request) => {
        return request.method === "tools/call";
      }),
    ).toHaveLength(2);
  });

  it("redacts unknown authentication details when discovery fails before a tool call", async () => {
    stubConnectorList();
    const seen = stubMcpServer({
      era: "modern",
      listResponse: () => {
        return HttpResponse.json(
          {
            error: {
              status: "private-status",
              details: [{ reason: "private-reason" }],
            },
          },
          {
            status: 403,
            headers: { "www-authenticate": 'Bearer error="private-challenge"' },
          },
        );
      },
    });
    await mcpCommand.parseAsync([
      "node",
      "okou",
      "call",
      "_acme-mcp",
      "search",
      "--input",
      "{}",
      "--json",
    ]);
    expect(process.exitCode).toBe(1);
    expect(JSON.parse(outputText(consoleLog))).toEqual({
      status: "error",
      error: {
        kind: "transport",
        code: "http_403",
        httpStatus: 403,
        message: "MCP server request failed (HTTP 403, tools/list, Bearer)",
        retryable: false,
      },
    });
    expect(
      seen.some((request) => {
        return request.method === "tools/call";
      }),
    ).toBe(false);
  });

  it.each([
    [undefined, ""],
    ["private-reason", ""],
    ["endpoint_mismatch", ", endpoint_mismatch"],
    ["policy_missing", ", policy_missing"],
    ["tool_not_allowed", ", tool_not_allowed"],
    ["arguments_denied", ", arguments_denied"],
    ["invalid_request", ", invalid_request"],
    ["invalid_confirmation", ", invalid_confirmation"],
    ["firewall_binding_missing", ", firewall_binding_missing"],
  ])(
    "reports only known firewall reasons for server/discover (%s)",
    async (failureReason, suffix) => {
      stubConnectorList();
      server.use(
        http.post(MCP_ENDPOINT, () => {
          return HttpResponse.json(
            {
              error: "mcp_request_denied",
              failureReason,
              message: "private-message",
              base: "private-base",
            },
            { status: 403 },
          );
        }),
      );
      await mcpCommand.parseAsync([
        "node",
        "okou",
        "call",
        "_acme-mcp",
        "search",
        "--input",
        "{}",
        "--json",
      ]);
      expect(process.exitCode).toBe(1);
      expect(JSON.parse(outputText(consoleLog))).toEqual({
        status: "error",
        error: {
          kind: "transport",
          code: "client_http_forbidden",
          httpStatus: 403,
          message: `MCP server request failed (HTTP 403, server/discover, mcp_request_denied${suffix})`,
          retryable: false,
        },
      });
    },
  );

  it("requests exact-run reauthorization for a valid insufficient-scope challenge without retrying", async () => {
    stubConnectorList();
    const seen = stubMcpServer({
      era: "modern",
      listResponse: () => {
        return insufficientScopeResponse("read write read");
      },
    });
    let requestedScopes: unknown;
    server.use(
      http.post(
        "http://localhost:3000/api/mcp-connectors/oauth2/reauthorize",
        async ({ request }) => {
          requestedScopes = await request.json();
          return HttpResponse.json({
            kind: "oauth",
            authorizationUrl: "http://localhost:3000" + actionPath,
            expiresAt: "2026-09-03T12:15:00.000Z",
          });
        },
      ),
    );

    await expect(
      mcpCommand.parseAsync(["node", "okou", "list-tools", "_acme-mcp"]),
    ).rejects.toThrow("process.exit called");

    expect(requestedScopes).toStrictEqual({
      target: { kind: "custom", customConnectorId: CONNECTOR_ID },
      scopes: ["read", "write"],
    });
    expect(
      seen.filter((request) => {
        return request.method === "tools/list";
      }),
    ).toHaveLength(1);
    const errors = outputText(consoleError);
    expect(errors).toContain(
      "[Authorize MCP connector](http://localhost:3000" + actionPath + ")",
    );
    expect(errors).toContain("The failed MCP request was not retried");
    expect(errors).toContain("Start a new run after authorization");
    expect(errors).not.toContain("upstream-secret-description");
    expect(errors).not.toContain("untrusted.example.test");
  });

  it("rejects a built-in endpoint without a server ID before opening a connection", async () => {
    stubConnectorList({
      target: { kind: "builtin", connectorSlug: "catalog-service" },
      slug: "catalog-service",
    });
    const seen = stubMcpServer({ era: "modern" });
    await expect(
      mcpCommand.parseAsync(["node", "okou", "list-tools", "catalog-service"]),
    ).rejects.toThrow("process.exit called");
    expect(seen).toHaveLength(0);
    expect(outputText(consoleError)).toContain("server ID");
  });

  it.each(["catalog-service", "builtin:catalog-service", "Catalog Service"])(
    "calls a builtin MCP tool selected by %s with the builtin owner intent",
    async (selector) => {
      stubConnectorList({
        target: { kind: "builtin", connectorSlug: "catalog-service" },
        server: "primary",
        slug: "catalog-service",
        displayName: "Catalog Service",
      });
      const seen = stubMcpServer({
        era: "modern",
        pages: [[{ name: "search", inputSchema: { type: "object" } }]],
      });

      await mcpCommand.parseAsync([
        "node",
        "okou",
        "call",
        selector,
        "search",
        "--input",
        "{}",
        "--json",
      ]);

      expect(
        seen.every((request) => {
          return request.intent === "catalog-service";
        }),
      ).toBe(true);
      expect(
        seen.filter((request) => {
          return request.method === "tools/call";
        }),
      ).toHaveLength(1);
      expect(outputText(consoleLog)).toContain("tool completed");
    },
  );

  it("requires an explicit owner for a builtin/custom shared display name", async () => {
    server.use(
      stubRunMcpConnectors([
        runMcpConnector(),
        runMcpConnector({
          target: { kind: "builtin", connectorSlug: "acme-mcp" },
          server: "primary",
          slug: "acme-mcp",
        }),
      ]),
    );
    const seen = stubMcpServer({ era: "modern" });

    await expect(
      mcpCommand.parseAsync(["node", "okou", "list-tools", "Acme MCP"]),
    ).rejects.toThrow("process.exit called");

    expect(seen).toHaveLength(0);
    expect(outputText(consoleError)).toContain("builtin:acme-mcp");
    expect(outputText(consoleError)).toContain(`custom:${CONNECTOR_ID}`);
  });

  it("returns the exact builtin account reconnect link without replaying a failed tool", async () => {
    const target = {
      kind: "builtin" as const,
      connectorSlug: "catalog-service",
    };
    const connectionId = "88888888-8888-4888-8888-888888888888";
    stubConnectorList({
      target,
      connectionId,
      slug: "catalog-service",
      server: "primary",
    });
    const seen = stubMcpServer({
      era: "modern",
      pages: [[{ name: "write", inputSchema: { type: "object" } }]],
      callResponse: () => {
        return insufficientScopeResponse("write");
      },
    });
    const authorizationUrl = "http://localhost:3000" + actionPath;
    let requestedBody: unknown;
    server.use(
      http.post(
        "http://localhost:3000/api/mcp-connectors/oauth2/reauthorize",
        async ({ request }) => {
          requestedBody = await request.json();
          return HttpResponse.json({
            kind: "reconnect",
            connectionId,
            authorizationUrl,
          });
        },
      ),
    );

    await expect(
      mcpCommand.parseAsync([
        "node",
        "okou",
        "call",
        "catalog-service",
        "write",
        "--input",
        "{}",
      ]),
    ).rejects.toThrow("process.exit called");

    expect(requestedBody).toStrictEqual({ target, scopes: ["write"] });
    expect(
      seen.filter((request) => {
        return request.method === "tools/call";
      }),
    ).toHaveLength(1);
    expect(outputText(consoleError)).toContain(authorizationUrl);
    expect(outputText(consoleError)).toContain(
      "Start a new run after authorization",
    );
    expect(outputText(consoleError)).not.toContain("expires at");
  });

  it("reports unavailable reauthorization without retrying the insufficient-scope request", async () => {
    stubConnectorList();
    const seen = stubMcpServer({
      era: "modern",
      listResponse: () => {
        return insufficientScopeResponse("admin");
      },
    });
    server.use(
      http.post(
        "http://localhost:3000/api/mcp-connectors/oauth2/reauthorize",
        () => {
          return HttpResponse.json(
            {
              error: {
                message: "MCP account is unavailable",
                code: "NOT_FOUND",
              },
            },
            { status: 404 },
          );
        },
      ),
    );

    await expect(
      mcpCommand.parseAsync(["node", "okou", "list-tools", "_acme-mcp"]),
    ).rejects.toThrow("process.exit called");

    expect(outputText(consoleError)).toContain(
      "MCP scope reauthorization failed: MCP account is unavailable",
    );
    expect(
      seen.filter((request) => {
        return request.method === "tools/list";
      }),
    ).toHaveLength(1);
  });

  it("keeps scope reauthorization inside the command deadline", async () => {
    const call = controlledCall();
    stubConnectorList();
    const seen = stubMcpServer({
      era: "modern",
      listResponse: () => {
        return insufficientScopeResponse("admin");
      },
    });
    server.use(
      http.post(
        "http://localhost:3000/api/mcp-connectors/oauth2/reauthorize",
        async ({ request }) => {
          await call.expire(request);
          return HttpResponse.json({
            kind: "oauth",
            authorizationUrl: "http://localhost:3000" + actionPath,
            expiresAt: "2026-09-03T12:15:00.000Z",
          });
        },
      ),
    );

    await expect(
      call.command.parseAsync([
        "node",
        "okou",
        "call",
        "_acme-mcp",
        "search",
        "--input",
        "{}",
        "--timeout",
        "1s",
      ]),
    ).rejects.toThrow("process.exit called");

    call.expectCancelled();

    expect(outputText(consoleError)).toContain("timed out after 1s");
    expect(
      seen.filter((request) => {
        return request.method === "tools/list";
      }),
    ).toHaveLength(1);
  });

  it("keeps an oversized insufficient-scope challenge generic", async () => {
    stubConnectorList();
    stubMcpServer({
      era: "modern",
      listResponse: () => {
        return insufficientScopeResponse("x".repeat(257));
      },
    });
    let apiCalls = 0;
    server.use(
      http.post(
        "http://localhost:3000/api/mcp-connectors/oauth2/reauthorize",
        () => {
          apiCalls += 1;
          return HttpResponse.json({
            kind: "oauth",
            authorizationUrl: "http://localhost:3000" + actionPath,
            expiresAt: "2026-09-03T12:15:00.000Z",
          });
        },
      ),
    );

    await expect(
      mcpCommand.parseAsync(["node", "okou", "list-tools", "_acme-mcp"]),
    ).rejects.toThrow("process.exit called");

    expect(apiCalls).toBe(0);
    expect(outputText(consoleError)).toContain("MCP server request failed");
  });

  it("rejects an unknown tool without sending tools/call", async () => {
    stubConnectorList();
    const seen = stubMcpServer({
      era: "modern",
      pages: [
        [
          {
            name: "search",
            inputSchema: { type: "object" },
          },
        ],
      ],
    });

    await expect(
      mcpCommand.parseAsync([
        "node",
        "okou",
        "call",
        "_acme-mcp",
        "missing",
        "--input",
        "{}",
      ]),
    ).rejects.toThrow("process.exit called");

    expect(
      seen.filter((request) => {
        return request.method === "tools/call";
      }),
    ).toHaveLength(0);
    expect(outputText(consoleError)).toContain(
      'MCP tool "missing" was not found',
    );
  });

  it("returns a missing discovered tool as a client JSON error", async () => {
    stubConnectorList();
    const seen = stubMcpServer({
      era: "modern",
      pages: [[{ name: "search", inputSchema: { type: "object" } }]],
    });

    await mcpCommand.parseAsync([
      "node",
      "okou",
      "call",
      "_acme-mcp",
      "missing",
      "--input",
      "{}",
      "--json",
    ]);

    expect(consoleLog).toHaveBeenCalledWith(
      JSON.stringify({
        status: "error",
        error: {
          kind: "client",
          code: "tool_not_found",
          message: 'MCP tool "missing" was not found',
          retryable: false,
        },
      }),
    );
    expect(process.exitCode).toBe(1);
    expect(
      seen.filter((request) => {
        return request.method === "tools/call";
      }),
    ).toHaveLength(0);
  });

  it("lists tools through a same-origin 307 from the MCP server", async () => {
    stubConnectorList();
    const endpoint = `${MCP_ENDPOINT}/v2`;
    stubMcpServer({ era: "modern", endpoint });
    server.use(
      http.post(MCP_ENDPOINT, () => {
        return HttpResponse.redirect(endpoint, 307);
      }),
    );

    await mcpCommand.parseAsync([
      "node",
      "okou",
      "list-tools",
      "_acme-mcp",
      "--json",
    ]);

    expect(consoleLog).toHaveBeenCalledWith(
      JSON.stringify({ connectorSlug: "_acme-mcp", tools: [] }),
    );
  });

  it("reports a cross-origin redirect rejected by the MCP transport", async () => {
    stubConnectorList();
    server.use(
      http.post(MCP_ENDPOINT, () => {
        return HttpResponse.redirect(
          "https://redirected.example.test/server",
          307,
        );
      }),
    );

    await expect(
      mcpCommand.parseAsync(["node", "okou", "list-tools", "_acme-mcp"]),
    ).rejects.toThrow("process.exit called");

    expect(outputText(consoleError)).toContain("MCP server request failed");
  });

  it("treats an empty discovery response as an ordinary empty result", async () => {
    server.use(stubRunMcpConnectors([]));

    await mcpCommand.parseAsync(["node", "okou", "list", "--json"]);

    expect(consoleLog).toHaveBeenCalledWith('{"connectors":[]}');
  });

  it("reports a discovery server error", async () => {
    server.use(
      http.get("http://localhost:3000/api/mcp-connectors", () => {
        return HttpResponse.json(
          {
            error: {
              code: "INTERNAL_SERVER_ERROR",
              message: "Discovery failed",
            },
          },
          { status: 500 },
        );
      }),
    );

    await expect(
      mcpCommand.parseAsync(["node", "okou", "list"]),
    ).rejects.toThrow("process.exit called");

    expect(outputText(consoleError)).toContain("Discovery failed");
  });

  it("rejects malformed discovery responses", async () => {
    server.use(
      http.get("http://localhost:3000/api/mcp-connectors", () => {
        return HttpResponse.json({ connectors: [{ id: CONNECTOR_ID }] });
      }),
    );

    await expect(
      mcpCommand.parseAsync(["node", "okou", "list"]),
    ).rejects.toThrow("process.exit called");
  });

  it("rejects an unknown slug before opening an MCP connection", async () => {
    stubConnectorList();
    const seen = stubMcpServer({ era: "modern" });

    await expect(
      mcpCommand.parseAsync(["node", "okou", "list-tools", "_not-admitted"]),
    ).rejects.toThrow("process.exit called");

    expect(seen).toHaveLength(0);
    expect(outputText(consoleError)).toContain(
      'MCP connector "_not-admitted" has no available account in this Chat',
    );
  });

  it.each([
    "_acme-search",
    "33333333-3333-4333-8333-333333333333",
    "custom:33333333-3333-4333-8333-333333333333",
    "Acme Search",
  ])("rejects HTTP custom selector %s from MCP commands", async (selector) => {
    const connector = customConnector();
    stubConnectorList();
    server.use(stubCustomConnectors([connector]));
    const seen = stubMcpServer({ era: "modern" });

    await expect(
      mcpCommand.parseAsync(["node", "okou", "list-tools", selector]),
    ).rejects.toThrow("process.exit called");

    expect(seen).toHaveLength(0);
    expect(outputText(consoleError)).toContain(
      `MCP connector "${selector}" has no available account in this Chat`,
    );
  });

  it("rejects tool input above 1 MiB before opening an MCP connection", async () => {
    stubConnectorList();
    const seen = stubMcpServer({ era: "modern" });
    const oversizedInput = JSON.stringify({
      value: "x".repeat(1024 * 1024),
    });

    await expect(
      mcpCommand.parseAsync([
        "node",
        "okou",
        "call",
        "_acme-mcp",
        "search",
        "--input",
        oversizedInput,
      ]),
    ).rejects.toThrow("process.exit called");

    expect(seen).toHaveLength(0);
    expect(outputText(consoleError)).toContain("exceeds the 1 MiB limit");
    expect(outputText(consoleError)).not.toContain("xxxx");
  });

  it("handles MCP-standard unstructured tool errors without inferring from text", async () => {
    const toolError = {
      content: [{ type: "text", text: "invalid query" }],
      isError: true,
    } satisfies CallToolResult;
    stubConnectorList();
    const seen = stubMcpServer({
      era: "modern",
      pages: [
        [
          {
            name: "search",
            inputSchema: { type: "object" },
          },
        ],
      ],
      callResult: toolError,
    });

    await mcpCommand.parseAsync([
      "node",
      "okou",
      "call",
      "_acme-mcp",
      "search",
      "--input",
      "{}",
      "--json",
    ]);

    expect(consoleLog).toHaveBeenCalledWith(
      JSON.stringify({
        status: "error",
        error: {
          kind: "tool",
          code: "tool_error",
          message: "MCP tool returned an error",
          retryable: false,
        },
        result: toolError,
      }),
    );
    expect(process.exitCode).toBe(1);
    expect(exit).not.toHaveBeenCalled();
    expect(
      seen.filter((request) => {
        return request.method === "tools/call";
      }),
    ).toHaveLength(1);
  });

  it("projects structured tool error fields into JSON without losing the result", async () => {
    const toolError = {
      content: [{ type: "text", text: "limit is too large" }],
      structuredContent: {
        error: {
          code: "invalid_arguments",
          message: "limit is too large",
          retryable: false,
          issues: [
            {
              path: ["limit"],
              code: "too_big",
              message: "Expected a value no greater than 50",
            },
          ],
        },
      },
      isError: true,
    } satisfies CallToolResult;
    stubConnectorList();
    const seen = stubMcpServer({
      era: "modern",
      pages: [[{ name: "search", inputSchema: { type: "object" } }]],
      callResult: toolError,
    });

    await mcpCommand.parseAsync([
      "node",
      "okou",
      "call",
      "_acme-mcp",
      "search",
      "--input",
      "{}",
      "--json",
    ]);

    expect(consoleLog).toHaveBeenCalledWith(
      JSON.stringify({
        status: "error",
        error: { kind: "tool", ...toolError.structuredContent.error },
        result: toolError,
      }),
    );
    expect(process.exitCode).toBe(1);
    expect(
      seen.filter((request) => {
        return request.method === "tools/call";
      }),
    ).toHaveLength(1);
  });

  it("preserves Web API tool errors without lowercasing their codes", async () => {
    const toolError = {
      content: [
        {
          type: "text",
          text: '{"error":{"code":"NOT_FOUND","message":"Chat thread not found"}}',
        },
      ],
      structuredContent: {
        error: { code: "NOT_FOUND", message: "Chat thread not found" },
      },
      isError: true,
    } satisfies CallToolResult;
    stubConnectorList();
    stubMcpServer({
      era: "modern",
      pages: [[{ name: "get_chat_messages", inputSchema: { type: "object" } }]],
      callResult: toolError,
    });
    await mcpCommand.parseAsync([
      "node",
      "okou",
      "call",
      "_acme-mcp",
      "get_chat_messages",
      "--input",
      "{}",
      "--json",
    ]);
    expect(consoleLog).toHaveBeenCalledWith(
      JSON.stringify({
        status: "error",
        error: {
          kind: "tool",
          message: toolError.structuredContent.error.message,
          code: toolError.structuredContent.error.code,
          retryable: false,
        },
        result: toolError,
      }),
    );
    expect(process.exitCode).toBe(1);
  });

  it("distinguishes protocol errors in JSON", async () => {
    stubConnectorList();
    const seen = stubMcpServer({
      era: "modern",
      pages: [[{ name: "search", inputSchema: { type: "object" } }]],
      callResponse: (requestId) => {
        return HttpResponse.json({
          jsonrpc: "2.0",
          id: requestId,
          error: { code: -32602, message: "Rejected parameters" },
        });
      },
    });

    await mcpCommand.parseAsync([
      "node",
      "okou",
      "call",
      "_acme-mcp",
      "search",
      "--input",
      "{}",
      "--json",
    ]);

    expect(consoleLog).toHaveBeenCalledWith(
      JSON.stringify({
        status: "error",
        error: {
          kind: "protocol",
          code: "invalid_params",
          message: "MCP server returned a protocol error",
          retryable: false,
        },
      }),
    );
    expect(process.exitCode).toBe(1);
    expect(
      seen.filter((request) => {
        return request.method === "tools/call";
      }),
    ).toHaveLength(1);
  });

  it("distinguishes malformed tool results in JSON", async () => {
    stubConnectorList();
    stubMcpServer({
      era: "modern",
      pages: [[{ name: "search", inputSchema: { type: "object" } }]],
      callResponse: (requestId) => {
        return HttpResponse.json({
          jsonrpc: "2.0",
          id: requestId,
          result: { content: "not-an-array" },
        });
      },
    });

    await mcpCommand.parseAsync([
      "node",
      "okou",
      "call",
      "_acme-mcp",
      "search",
      "--input",
      "{}",
      "--json",
    ]);

    expect(consoleLog).toHaveBeenCalledWith(
      JSON.stringify({
        status: "error",
        error: {
          kind: "protocol",
          code: "invalid_result",
          message: "MCP server returned an invalid response",
          retryable: false,
        },
      }),
    );
    expect(process.exitCode).toBe(1);
  });

  it("distinguishes transport failures in JSON without retrying", async () => {
    stubConnectorList();
    const seen = stubMcpServer({
      era: "modern",
      pages: [[{ name: "search", inputSchema: { type: "object" } }]],
      callResponse: () => {
        return HttpResponse.error();
      },
    });

    await mcpCommand.parseAsync([
      "node",
      "okou",
      "call",
      "_acme-mcp",
      "search",
      "--input",
      "{}",
      "--json",
    ]);

    expect(consoleLog).toHaveBeenCalledWith(
      JSON.stringify({
        status: "error",
        error: {
          kind: "transport",
          code: "request_failed",
          message: "MCP server request failed",
          retryable: false,
        },
      }),
    );
    expect(process.exitCode).toBe(1);
    expect(
      seen.filter((request) => {
        return request.method === "tools/call";
      }),
    ).toHaveLength(1);
  });

  it("retries once on HTTP 401 and succeeds after proxy token refresh", async () => {
    stubConnectorList();
    let callAttempts = 0;
    const seen = stubMcpServer({
      era: "modern",
      pages: [[{ name: "search", inputSchema: { type: "object" } }]],
      callResponse: (requestId) => {
        callAttempts += 1;
        if (callAttempts === 1) {
          return new HttpResponse("expired-upstream-token", { status: 401 });
        }
        return HttpResponse.json({
          jsonrpc: "2.0",
          id: requestId,
          result: {
            resultType: "complete",
            content: [{ type: "text", text: "recovered after refresh" }],
          },
        });
      },
    });

    await mcpCommand.parseAsync([
      "node",
      "okou",
      "call",
      "_acme-mcp",
      "search",
      "--input",
      "{}",
      "--json",
    ]);

    expect(process.exitCode).toBeUndefined();
    expect(
      seen.filter((request) => {
        return request.method === "tools/call";
      }),
    ).toHaveLength(2);
    expect(outputText(consoleLog)).toContain("recovered after refresh");
  });

  it("stops after one HTTP 401 retry and reports a safe authentication error without leaking upstream body", async () => {
    stubConnectorList();
    const seen = stubMcpServer({
      era: "modern",
      pages: [[{ name: "search", inputSchema: { type: "object" } }]],
      callResponse: () => {
        return new HttpResponse("secret-upstream-auth-detail", { status: 401 });
      },
    });

    await mcpCommand.parseAsync([
      "node",
      "okou",
      "call",
      "_acme-mcp",
      "search",
      "--input",
      "{}",
      "--json",
    ]);

    expect(process.exitCode).toBe(1);
    expect(
      seen.filter((request) => {
        return request.method === "tools/call";
      }),
    ).toHaveLength(2);
    expect(consoleLog).toHaveBeenCalledWith(
      JSON.stringify({
        status: "error",
        error: {
          kind: "transport",
          code: "unauthorized",
          message:
            "MCP server rejected authentication (HTTP 401, tools/call). Reconnect the connector account and try again.",
          retryable: false,
          httpStatus: 401,
        },
      }),
    );
    expect(outputText(consoleLog)).not.toContain("secret-upstream-auth-detail");
  });

  it("does not replay a one-time confirmed tools/call after HTTP 401", async () => {
    const requestId = "33333333-3333-4333-8333-333333333334";
    const input = { id: "msg-401" };
    const prompt = {
      key: "decision",
      state: "provider-state",
      payload: {
        v: 1,
        source: "gmail",
        message: "Allow trash?",
        requestedSchema: {
          type: "object",
          properties: {
            approval_choice: { type: "string", enum: ["ALLOW_ONCE"] },
          },
          required: ["approval_choice"],
        },
      },
    };
    const answer = {
      action: "accept",
      content: { approval_choice: "ALLOW_ONCE" },
    };
    stubAccountTool(() => {
      return HttpResponse.json({
        kind: "ready",
        server: "mail",
        arguments: input,
        replay: { ...prompt, answer },
      });
    }, ["trash_message"]);
    let confirmedAttempts = 0;
    const seen = stubMcpServer({
      era: "modern",
      pages: [[{ name: "trash_message", inputSchema: { type: "object" } }]],
      callResponse: () => {
        confirmedAttempts += 1;
        return new HttpResponse("expired-before-confirmed-call", {
          status: 401,
        });
      },
    });

    await mcpCommand.parseAsync([
      "node",
      "okou",
      "call",
      "gmail",
      "trash_message",
      "--elicitation-id",
      requestId,
      "--json",
    ]);

    expect(process.exitCode).toBe(1);
    expect(confirmedAttempts).toBe(1);
    expect(
      seen.filter((request) => {
        return request.method === "tools/call";
      }),
    ).toHaveLength(1);
    expect(consoleLog).toHaveBeenCalledWith(
      JSON.stringify({
        status: "error",
        error: {
          kind: "transport",
          code: "unauthorized",
          message:
            "MCP server rejected authentication (HTTP 401, tools/call). Reconnect the connector account and try again.",
          retryable: false,
          httpStatus: 401,
        },
      }),
    );
  });

  it("preserves structured tool errors and the raw human payload", async () => {
    const toolError = {
      content: [{ type: "text", text: "limit is too large" }],
      structuredContent: {
        error: {
          code: "invalid_arguments",
          message: "limit is too large",
          retryable: false,
          issues: [
            {
              path: ["limit"],
              code: "too_big",
              message: "Expected a value no greater than 50",
            },
          ],
        },
      },
      isError: true,
    } satisfies CallToolResult;
    stubConnectorList();
    const seen = stubMcpServer({
      era: "modern",
      pages: [[{ name: "search", inputSchema: { type: "object" } }]],
      callResult: toolError,
    });

    await mcpCommand.parseAsync([
      "node",
      "okou",
      "call",
      "_acme-mcp",
      "search",
      "--input",
      "{}",
    ]);

    expect(consoleLog).toHaveBeenCalledWith(JSON.stringify(toolError, null, 2));
    expect(process.exitCode).toBe(1);
    expect(exit).not.toHaveBeenCalled();
    expect(
      seen.filter((request) => {
        return request.method === "tools/call";
      }),
    ).toHaveLength(1);
  });

  it("warns instead of failing after a successful call whose legacy cleanup fails", async () => {
    stubConnectorList();
    stubMcpServer({
      era: "legacy",
      pages: [
        [
          {
            name: "side-effect",
            inputSchema: { type: "object" },
          },
        ],
      ],
      deleteResponse: () => {
        return HttpResponse.text("cleanup failed", { status: 500 });
      },
    });

    await mcpCommand.parseAsync([
      "node",
      "okou",
      "call",
      "_acme-mcp",
      "side-effect",
      "--input",
      "{}",
      "--json",
    ]);

    expect(exit).not.toHaveBeenCalled();
    expect(outputText(consoleLog)).toContain("tool completed");
    const errors = outputText(consoleError);
    expect(errors).toContain("MCP session cleanup did not complete");
    expect(errors).not.toContain("cleanup failed");
  });

  it("preserves the primary failure when cleanup reaches the deadline", async () => {
    const call = controlledCall();
    stubConnectorList();
    stubMcpServer({
      era: "legacy",
      pages: [
        [
          {
            name: "search",
            inputSchema: { type: "object" },
          },
        ],
      ],
      deleteResponse: async (request) => {
        await call.expire(request);
        return new HttpResponse(null, { status: 204 });
      },
    });

    await expect(
      call.command.parseAsync([
        "node",
        "okou",
        "call",
        "_acme-mcp",
        "missing",
        "--input",
        "{}",
        "--timeout",
        "1s",
      ]),
    ).rejects.toThrow("process.exit called");

    const errors = outputText(consoleError);
    call.expectCancelled();
    expect(errors).toContain('MCP tool "missing" was not found');
    expect(errors).not.toContain("timed out");
  });

  it("rejects repeated pagination cursors", async () => {
    let listRequests = 0;
    stubConnectorList();
    stubMcpServer({
      era: "modern",
      listResponse: (requestId) => {
        listRequests++;
        return HttpResponse.json({
          jsonrpc: "2.0",
          id: requestId,
          result: {
            resultType: "complete",
            ttlMs: 0,
            cacheScope: "private",
            tools: [],
            nextCursor: "same-cursor",
          },
        });
      },
    });

    await expect(
      mcpCommand.parseAsync(["node", "okou", "list-tools", "_acme-mcp"]),
    ).rejects.toThrow("process.exit called");

    expect(listRequests).toBe(2);
    expect(outputText(consoleError)).toContain("repeated a tool page cursor");
  });

  it("rejects discovery above 2,000 tools", async () => {
    const tools = Array.from({ length: 2_001 }, (_, index): Tool => {
      return {
        name: `tool-${index}`,
        inputSchema: { type: "object" },
      };
    });
    stubConnectorList();
    stubMcpServer({ era: "modern", pages: [tools] });

    await expect(
      mcpCommand.parseAsync(["node", "okou", "list-tools", "_acme-mcp"]),
    ).rejects.toThrow("process.exit called");

    expect(outputText(consoleError)).toContain("2,000 tool limit");
  });

  it("rejects discovery above 100 pages", async () => {
    let listRequests = 0;
    stubConnectorList();
    stubMcpServer({
      era: "modern",
      listResponse: (requestId) => {
        listRequests++;
        return HttpResponse.json({
          jsonrpc: "2.0",
          id: requestId,
          result: {
            resultType: "complete",
            ttlMs: 0,
            cacheScope: "private",
            tools: [],
            nextCursor: `cursor-${listRequests}`,
          },
        });
      },
    });

    await expect(
      mcpCommand.parseAsync(["node", "okou", "list-tools", "_acme-mcp"]),
    ).rejects.toThrow("process.exit called");

    expect(listRequests).toBe(100);
    expect(outputText(consoleError)).toContain("100 page limit");
  });

  it("rejects aggregate discovery above 16 MiB", async () => {
    const largeDescription = "d".repeat(8 * 1024 * 1024);
    stubConnectorList();
    stubMcpServer({
      era: "modern",
      pages: [
        [
          {
            name: "first",
            description: largeDescription,
            inputSchema: { type: "object" },
          },
        ],
        [
          {
            name: "second",
            description: largeDescription,
            inputSchema: { type: "object" },
          },
        ],
      ],
    });

    await expect(
      mcpCommand.parseAsync(["node", "okou", "list-tools", "_acme-mcp"]),
    ).rejects.toThrow("process.exit called");

    expect(outputText(consoleError)).toContain("16 MiB aggregate limit");
    expect(outputText(consoleError)).not.toContain("dddd");
  });

  it("rejects an oversized streamed response without buffering it", async () => {
    stubConnectorList();
    stubMcpServer({
      era: "modern",
      listResponse: () => {
        const body = new ReadableStream<Uint8Array>({
          start(controller) {
            controller.enqueue(new Uint8Array(16 * 1024 * 1024 + 1));
            controller.close();
          },
        });
        return new HttpResponse(body, {
          headers: { "content-type": "application/json" },
        });
      },
    });

    await expect(
      mcpCommand.parseAsync(["node", "okou", "list-tools", "_acme-mcp"]),
    ).rejects.toThrow("process.exit called");

    expect(outputText(consoleError)).toContain(
      "MCP response exceeds the 16 MiB limit",
    );
  });

  it("cancels a stalled account lookup before any tool can run", async () => {
    const call = controlledCall();
    const { bodies } = stubAccountTool(() => {
      return HttpResponse.json({
        kind: "ready",
        server: "mail",
        arguments: {},
      });
    });
    server.use(
      http.get(
        "http://localhost:3000/api/mcp-connectors",
        async ({ request }) => {
          await call.expire(request);
          return HttpResponse.json({ connectors: [] });
        },
      ),
    );
    await call.command.parseAsync([
      "node",
      "okou",
      "call",
      "builtin:gmail",
      "trash_message",
      "--input",
      "{}",
      "--timeout",
      "1s",
      "--json",
    ]);
    call.expectCancelled();
    expect(process.exitCode).toBe(1);
    expect(JSON.parse(outputText(consoleLog))).toMatchObject({
      status: "error",
      error: { kind: "transport", code: "timeout", retryable: false },
    });
    expect(bodies).toStrictEqual([]);
  });

  it("uses one overall deadline", async () => {
    const call = controlledCall();
    stubConnectorList();
    server.use(
      http.post(MCP_ENDPOINT, async ({ request }) => {
        await call.expire(request);
        return HttpResponse.json({});
      }),
    );

    await expect(
      call.command.parseAsync([
        "node",
        "okou",
        "call",
        "_acme-mcp",
        "search",
        "--input",
        "{}",
        "--timeout",
        "1s",
      ]),
    ).rejects.toThrow("process.exit called");

    call.expectCancelled();

    expect(outputText(consoleError)).toContain("timed out after 1s");
  });

  it("reports command timeout when the SDK request timer fires just before Date.now reaches the deadline", async () => {
    const base = 1_700_000_000_000;
    let phase: "deadline" | "connect" | "catch" = "deadline";
    using _clock = vi.spyOn(Date, "now").mockImplementation(() => {
      if (phase === "deadline") {
        return base;
      }
      if (phase === "connect") {
        phase = "catch";
        return base + 990;
      }
      return base + 999;
    });
    server.use(
      http.get("http://localhost:3000/api/mcp-connectors", () => {
        phase = "connect";
        return HttpResponse.json({
          connectors: [runMcpConnector()],
        });
      }),
      http.post(MCP_ENDPOINT, async ({ request }) => {
        await waitForRequestAbort(request);
        return HttpResponse.json({});
      }),
    );

    await expect(
      mcpCommand.parseAsync([
        "node",
        "okou",
        "call",
        "_acme-mcp",
        "search",
        "--input",
        "{}",
        "--timeout",
        "1s",
      ]),
    ).rejects.toThrow("process.exit called");

    expect(outputText(consoleError)).toContain("timed out after 1s");
  });
});
