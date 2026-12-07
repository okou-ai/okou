import { mkdtemp, rm, stat, writeFile } from "node:fs/promises";
import { join } from "node:path";

import {
  isJSONRPCNotification,
  isJSONRPCRequest,
  isJSONRPCResultResponse,
  type RequestParams,
  type Tool,
} from "@modelcontextprotocol/client";
import { parseElicitationActionUrlParts } from "@okouai/api-contracts/validators/mcp-elicitation";
import chalk from "chalk";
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
import {
  runMcpConnector,
  stubRunMcpConnectors,
} from "../../__tests__/helpers/custom-connectors";
import { mcpCommand } from "../index";

const MCP_ENDPOINT = "https://mcp.example.test/server";
const SESSION_ID = "mcp-elicit-session";
const THREAD_ID = "75000000-0000-4000-8000-000000000099";

function processExit(): never {
  throw new Error("process.exit called");
}

function outputText(spy: ReturnType<typeof vi.spyOn>): string {
  return spy.mock.calls.flat().join("\n");
}

describe("okou mcp form elicitation", () => {
  const exit = vi.spyOn(process, "exit").mockImplementation(processExit);
  const consoleLog = vi.spyOn(console, "log").mockImplementation(() => {});
  const consoleError = vi.spyOn(console, "error").mockImplementation(() => {});
  let tempDir: string;

  beforeAll(async () => {
    tempDir = await mkdtemp(join(process.cwd(), ".mcp-elicit-test-"));
  });

  beforeEach(() => {
    process.exitCode = undefined;
    chalk.level = 0;
    vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
    vi.stubEnv("OKOU_APP_URL", "https://app.okou.ai");
    vi.stubEnv("OKOU_TOKEN", "test-token");
    vi.stubEnv("OKOU_CHAT_THREAD_ID", THREAD_ID);
    vi.stubEnv("XDG_CACHE_HOME", tempDir);
  });

  afterEach(() => {
    process.exitCode = undefined;
    exit.mockClear();
    consoleLog.mockClear();
    consoleError.mockClear();
    vi.unstubAllEnvs();
  });

  afterAll(async () => {
    await rm(tempDir, { recursive: true, force: true });
  });

  it("handles modern 2026-07-28 input_required with outputSchema and replays requestState + inputResponses", async () => {
    const tools: Tool[] = [
      {
        name: "search_threads",
        inputSchema: {
          type: "object",
          properties: {
            query: {
              type: "string",
              ...({ "x-mcp-header": "Query" } as Record<string, unknown>),
            },
          },
        },
        outputSchema: {
          type: "object",
          properties: {
            threads: { type: "array", items: { type: "string" } },
          },
          required: ["threads"],
        },
      },
    ];
    const requestState = JSON.stringify({
      elicitationId: "elicitations/google-test-id",
      requestBinding: "opaque-binding-token",
    });
    const seenToolCallParams: RequestParams[] = [];
    const seenMcpParamQueryHeaders: Array<string | null> = [];
    let returnInvalidStructuredContent = false;

    server.use(
      stubRunMcpConnectors([
        runMcpConnector({
          slug: "gmail",
          displayName: "Gmail",
          endpoint: MCP_ENDPOINT,
        }),
      ]),
      http.all(MCP_ENDPOINT, async ({ request }) => {
        if (request.method === "DELETE") {
          return new HttpResponse(null, { status: 204 });
        }
        const message: unknown = await request.json();
        if (isJSONRPCNotification(message)) {
          return new HttpResponse(null, { status: 204 });
        }
        if (!isJSONRPCRequest(message)) {
          return new HttpResponse(null, { status: 400 });
        }

        if (message.method === "server/discover") {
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
        if (message.method === "tools/list") {
          return HttpResponse.json({
            jsonrpc: "2.0",
            id: message.id,
            result: {
              resultType: "complete",
              ttlMs: 0,
              cacheScope: "private",
              tools,
            },
          });
        }
        if (message.method === "tools/call") {
          const params = message.params ?? {};
          seenToolCallParams.push(params);
          seenMcpParamQueryHeaders.push(request.headers.get("mcp-param-query"));
          if ("inputResponses" in params) {
            return HttpResponse.json({
              jsonrpc: "2.0",
              id: message.id,
              result: {
                resultType: "complete",
                content: [{ type: "text", text: "5 threads found" }],
                structuredContent: returnInvalidStructuredContent
                  ? { threads: "not-an-array" }
                  : { threads: ["t1", "t2"] },
              },
            });
          }
          return HttpResponse.json({
            jsonrpc: "2.0",
            id: message.id,
            result: {
              resultType: "input_required",
              _meta: { title: "Use this data?", isConfirmation: true },
              content: [],
              requestState,
              inputRequests: {
                approval_choice: {
                  method: "elicitation/create",
                  params: {
                    mode: "form",
                    message:
                      'Allow reading 4 external items: "你好" and 3 more?',
                    requestedSchema: {
                      type: "object",
                      properties: {
                        approval_choice: {
                          type: "string",
                          title: "Allow okou-cli to use search_threads?",
                          enum: [
                            "ALLOW_ONCE",
                            "ALLOW_TOOL_ALWAYS",
                            "DENY_ONCE",
                          ],
                          enumNames: [
                            "Allow once",
                            "Always allow this tool",
                            "Don't allow",
                          ],
                        },
                      },
                      required: ["approval_choice"],
                    },
                  },
                },
              },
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

    // Turn 1: capture input_required and emit elicitation URL
    await mcpCommand.parseAsync(
      [
        "call",
        "gmail",
        "search_threads",
        "--input",
        '{"query":"你好"}',
        "--json",
      ],
      { from: "user" },
    );

    expect(process.exitCode).toBeUndefined();
    const firstOutput = JSON.parse(outputText(consoleLog)) as {
      status: string;
      elicitationId: string;
      actionUrl: string;
      source: string;
      title?: string;
      resumeCommand: string;
      nextStep: string;
    };
    expect(firstOutput.status).toBe("elicitation_required");
    expect(firstOutput.source).toBe("Gmail");
    expect(firstOutput.title).toBe("Use this data?");
    expect(firstOutput.resumeCommand).toContain(
      `okou mcp call gmail search_threads --elicitation-id ${firstOutput.elicitationId}`,
    );
    expect(firstOutput.nextStep).toContain("actionUrl");

    const parsedUrl = parseElicitationActionUrlParts(
      new URL(firstOutput.actionUrl),
      firstOutput.actionUrl,
    );
    expect(parsedUrl).not.toBeNull();
    expect(parsedUrl?.requestId).toBe(firstOutput.elicitationId);
    expect(parsedUrl?.threadId).toBe(THREAD_ID);
    expect(parsedUrl?.payload.title).toBe("Use this data?");

    // Stored state directory and file should persist under XDG_CACHE_HOME with owner-only permissions
    const stateDir = join(tempDir, "okou", "mcp-elicitations");
    const dirStats = await stat(stateDir);
    expect(dirStats.mode & 0o777).toBe(0o700);
    const stateFile = join(stateDir, `${firstOutput.elicitationId}.json`);
    const fileStats = await stat(stateFile);
    expect(fileStats.mode & 0o777).toBe(0o600);

    // Turn 2: replay using saved arguments, requestState, and user choice
    consoleLog.mockClear();
    await mcpCommand.parseAsync(
      [
        "call",
        "gmail",
        "search_threads",
        "--elicitation-id",
        firstOutput.elicitationId,
        "--elicitation-action",
        "accept",
        "--elicitation-content",
        '{"approval_choice":"ALLOW_ONCE"}',
        "--json",
      ],
      { from: "user" },
    );

    expect(process.exitCode).toBeUndefined();
    expect(JSON.parse(outputText(consoleLog))).toMatchObject({
      content: [{ type: "text", text: "5 threads found" }],
      structuredContent: { threads: ["t1", "t2"] },
    });
    expect(seenToolCallParams).toHaveLength(2);
    expect(seenMcpParamQueryHeaders).toEqual([
      "=?base64?5L2g5aW9?=",
      "=?base64?5L2g5aW9?=",
    ]);
    expect(seenToolCallParams[1]).toMatchObject({
      name: "search_threads",
      arguments: { query: "你好" },
      requestState,
      inputResponses: {
        approval_choice: {
          action: "accept",
          content: { approval_choice: "ALLOW_ONCE" },
        },
      },
    });
    await expect(stat(stateFile)).rejects.toThrow();

    // Verify completed modern tool calls still enforce outputSchema validation
    consoleLog.mockClear();
    await mcpCommand.parseAsync(
      [
        "call",
        "gmail",
        "search_threads",
        "--input",
        '{"query":"你好"}',
        "--json",
      ],
      { from: "user" },
    );
    const secondPrompt = JSON.parse(outputText(consoleLog)) as {
      elicitationId: string;
    };
    consoleLog.mockClear();
    returnInvalidStructuredContent = true;
    await mcpCommand.parseAsync(
      [
        "call",
        "gmail",
        "search_threads",
        "--elicitation-id",
        secondPrompt.elicitationId,
        "--elicitation-action",
        "accept",
        "--elicitation-content",
        '{"approval_choice":"ALLOW_ONCE"}',
        "--json",
      ],
      { from: "user" },
    );
    expect(process.exitCode).toBe(1);
    expect(JSON.parse(outputText(consoleLog))).toMatchObject({
      status: "error",
      error: { kind: "protocol" },
    });
  });

  it("handles legacy 2025-11-25 SSE elicitation/create capture and replay", async () => {
    const tools: Tool[] = [
      {
        name: "create_issue",
        inputSchema: {
          type: "object",
          properties: { title: { type: "string" } },
        },
      },
    ];
    let pendingCallResolver:
      | ((response: {
          action: string;
          content?: Record<string, unknown>;
        }) => void)
      | null = null;
    let currentPromptMessage = "Confirm assignee handle";
    let reverseSchemaKeys = false;
    const seenElicitResponses: unknown[] = [];

    server.use(
      stubRunMcpConnectors([
        runMcpConnector({
          slug: "acme-mcp",
          displayName: "Acme MCP",
          endpoint: MCP_ENDPOINT,
        }),
      ]),
      http.all(MCP_ENDPOINT, async ({ request }) => {
        if (request.method === "DELETE") {
          return new HttpResponse(null, { status: 204 });
        }
        const message: unknown = await request.json();
        if (isJSONRPCNotification(message)) {
          return new HttpResponse(null, { status: 204 });
        }
        if (isJSONRPCResultResponse(message)) {
          seenElicitResponses.push(message.result);
          pendingCallResolver?.(
            message.result as {
              action: string;
              content?: Record<string, unknown>;
            },
          );
          pendingCallResolver = null;
          return new HttpResponse(null, { status: 202 });
        }
        if (!isJSONRPCRequest(message)) {
          return new HttpResponse(null, { status: 400 });
        }

        if (message.method === "server/discover") {
          return HttpResponse.json({
            jsonrpc: "2.0",
            id: message.id,
            error: { code: -32601, message: "Method not found" },
          });
        }
        if (message.method === "initialize") {
          return HttpResponse.json(
            {
              jsonrpc: "2.0",
              id: message.id,
              result: {
                protocolVersion: "2025-11-25",
                capabilities: { tools: {} },
                serverInfo: { name: "legacy-mcp", version: "1.0.0" },
              },
            },
            { headers: { "mcp-session-id": SESSION_ID } },
          );
        }
        if (message.method === "tools/list") {
          return HttpResponse.json({
            jsonrpc: "2.0",
            id: message.id,
            result: { tools },
          });
        }
        if (message.method === "tools/call") {
          const encoder = new TextEncoder();
          const stream = new ReadableStream<Uint8Array>({
            start(controller) {
              const elicitRequest = {
                jsonrpc: "2.0",
                id: 99,
                method: "elicitation/create",
                params: {
                  mode: "form",
                  message: currentPromptMessage,
                  requestedSchema: reverseSchemaKeys
                    ? {
                        required: ["notify", "handle"],
                        properties: {
                          notify: { default: false, type: "boolean" },
                          handle: { minLength: 2, type: "string" },
                        },
                        type: "object",
                        additionalProperties: false,
                        title: "Assign issue",
                      }
                    : {
                        title: "Assign issue",
                        additionalProperties: false,
                        type: "object",
                        properties: {
                          handle: { type: "string", minLength: 2 },
                          notify: { type: "boolean", default: false },
                        },
                        required: ["handle", "notify"],
                      },
                },
              };
              controller.enqueue(
                encoder.encode(
                  `event: message\ndata: ${JSON.stringify(elicitRequest)}\n\n`,
                ),
              );
              pendingCallResolver = (elicitResult) => {
                const finalResponse = {
                  jsonrpc: "2.0",
                  id: message.id,
                  result:
                    elicitResult.action === "accept"
                      ? {
                          content: [
                            {
                              type: "text",
                              text: `Assigned to ${String(elicitResult.content?.handle ?? "")}`,
                            },
                          ],
                        }
                      : {
                          isError: true,
                          content: [{ type: "text", text: "Cancelled" }],
                        },
                };
                controller.enqueue(
                  encoder.encode(
                    `event: message\ndata: ${JSON.stringify(finalResponse)}\n\n`,
                  ),
                );
                controller.close();
              };
            },
          });
          return new HttpResponse(stream, {
            status: 200,
            headers: {
              "content-type": "text/event-stream",
              "mcp-session-id": SESSION_ID,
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

    await mcpCommand.parseAsync(
      [
        "call",
        "acme-mcp",
        "create_issue",
        "--input",
        '{"title":"Test"}',
        "--json",
      ],
      { from: "user" },
    );

    const first = JSON.parse(outputText(consoleLog)) as {
      status: string;
      elicitationId: string;
      actionUrl: string;
      title?: string;
    };
    expect(first.status).toBe("elicitation_required");
    expect(first.title).toBe("Assign issue");
    expect(seenElicitResponses).toEqual([{ action: "cancel" }]);

    // If the legacy server prompt drifts before replay, do not auto-approve the changed prompt.
    currentPromptMessage = "Confirm assignee handle for 50 issues";
    consoleLog.mockClear();
    await mcpCommand.parseAsync(
      [
        "call",
        "acme-mcp",
        "create_issue",
        "--elicitation-id",
        first.elicitationId,
        "--elicitation-action",
        "accept",
        "--elicitation-content",
        '{"handle":"octocat","notify":true}',
        "--json",
      ],
      { from: "user" },
    );
    const drifted = JSON.parse(outputText(consoleLog)) as {
      status: string;
      elicitationId: string;
      message: string;
    };
    expect(drifted.status).toBe("elicitation_required");
    expect(drifted.message).toBe("Confirm assignee handle for 50 issues");
    expect(seenElicitResponses).toEqual([
      { action: "cancel" },
      { action: "cancel" },
    ]);

    // Key-order differences alone (e.g. randomized HashMap serialization) must still match on replay.
    reverseSchemaKeys = true;
    consoleLog.mockClear();
    await mcpCommand.parseAsync(
      [
        "call",
        "acme-mcp",
        "create_issue",
        "--elicitation-id",
        drifted.elicitationId,
        "--elicitation-action",
        "accept",
        "--elicitation-content",
        '{"handle":"octocat","notify":true}',
        "--json",
      ],
      { from: "user" },
    );

    expect(process.exitCode).toBeUndefined();
    expect(JSON.parse(outputText(consoleLog))).toEqual({
      content: [{ type: "text", text: "Assigned to octocat" }],
    });
    expect(seenElicitResponses).toEqual([
      { action: "cancel" },
      { action: "cancel" },
      { action: "accept", content: { handle: "octocat", notify: true } },
    ]);
  });

  it("rejects mismatched tool replay and invalid elicitation content locally", async () => {
    const tools: Tool[] = [
      { name: "search_threads", inputSchema: { type: "object" } },
      { name: "other_tool", inputSchema: { type: "object" } },
    ];
    let callCount = 0;

    server.use(
      stubRunMcpConnectors([
        runMcpConnector({
          slug: "gmail",
          displayName: "Gmail",
          endpoint: MCP_ENDPOINT,
        }),
      ]),
      http.all(MCP_ENDPOINT, async ({ request }) => {
        if (request.method === "DELETE") {
          return new HttpResponse(null, { status: 204 });
        }
        const message: unknown = await request.json();
        if (isJSONRPCNotification(message)) {
          return new HttpResponse(null, { status: 204 });
        }
        if (!isJSONRPCRequest(message)) {
          return new HttpResponse(null, { status: 400 });
        }
        if (message.method === "server/discover") {
          return HttpResponse.json({
            jsonrpc: "2.0",
            id: message.id,
            result: {
              supportedVersions: ["2026-07-28"],
              capabilities: { tools: {} },
            },
          });
        }
        if (message.method === "tools/list") {
          return HttpResponse.json({
            jsonrpc: "2.0",
            id: message.id,
            result: {
              resultType: "complete",
              ttlMs: 0,
              cacheScope: "private",
              tools,
            },
          });
        }
        if (message.method === "tools/call") {
          callCount += 1;
          return HttpResponse.json({
            jsonrpc: "2.0",
            id: message.id,
            result: {
              resultType: "input_required",
              content: [],
              inputRequests: {
                approval_choice: {
                  method: "elicitation/create",
                  params: {
                    mode: "form",
                    message: "Allow?",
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
                  },
                },
              },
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

    await mcpCommand.parseAsync(
      ["call", "gmail", "search_threads", "--input", "{}", "--json"],
      { from: "user" },
    );
    const { elicitationId } = JSON.parse(outputText(consoleLog)) as {
      elicitationId: string;
    };
    expect(callCount).toBe(1);

    // Wrong tool name must fail without calling MCP server
    consoleLog.mockClear();
    await mcpCommand.parseAsync(
      [
        "call",
        "gmail",
        "other_tool",
        "--elicitation-id",
        elicitationId,
        "--elicitation-action",
        "accept",
        "--elicitation-content",
        '{"approval_choice":"ALLOW_ONCE"}',
        "--json",
      ],
      { from: "user" },
    );
    expect(process.exitCode).toBe(1);
    expect(callCount).toBe(1);

    // Invalid enum value must fail without calling MCP server
    process.exitCode = undefined;
    consoleLog.mockClear();
    await mcpCommand.parseAsync(
      [
        "call",
        "gmail",
        "search_threads",
        "--elicitation-id",
        elicitationId,
        "--elicitation-action",
        "accept",
        "--elicitation-content",
        '{"approval_choice":"INVALID"}',
        "--json",
      ],
      { from: "user" },
    );
    expect(process.exitCode).toBe(1);
    expect(callCount).toBe(1);
  });

  it("rejects oversized requestState on Turn 1 before emitting an un-resumable URL", async () => {
    server.use(
      stubRunMcpConnectors([
        runMcpConnector({
          slug: "gmail",
          displayName: "Gmail",
          endpoint: MCP_ENDPOINT,
        }),
      ]),
      http.all(MCP_ENDPOINT, async ({ request }) => {
        if (request.method === "DELETE") {
          return new HttpResponse(null, { status: 204 });
        }
        const message: unknown = await request.json();
        if (isJSONRPCNotification(message)) {
          return new HttpResponse(null, { status: 204 });
        }
        if (!isJSONRPCRequest(message)) {
          return new HttpResponse(null, { status: 400 });
        }
        if (message.method === "server/discover") {
          return HttpResponse.json({
            jsonrpc: "2.0",
            id: message.id,
            result: {
              supportedVersions: ["2026-07-28"],
              capabilities: { tools: {} },
            },
          });
        }
        if (message.method === "tools/list") {
          return HttpResponse.json({
            jsonrpc: "2.0",
            id: message.id,
            result: {
              resultType: "complete",
              ttlMs: 0,
              cacheScope: "private",
              tools: [
                { name: "search_threads", inputSchema: { type: "object" } },
              ],
            },
          });
        }
        if (message.method === "tools/call") {
          return HttpResponse.json({
            jsonrpc: "2.0",
            id: message.id,
            result: {
              resultType: "input_required",
              content: [],
              requestState: "x".repeat(65 * 1024),
              inputRequests: {
                approval_choice: {
                  method: "elicitation/create",
                  params: {
                    mode: "form",
                    message: "Allow?",
                    requestedSchema: {
                      type: "object",
                      properties: {},
                    },
                  },
                },
              },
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

    await mcpCommand.parseAsync(
      ["call", "gmail", "search_threads", "--input", "{}", "--json"],
      { from: "user" },
    );
    expect(process.exitCode).toBe(1);
    expect(JSON.parse(outputText(consoleLog))).toMatchObject({
      status: "error",
      error: { kind: "protocol", code: "invalid_elicitation" },
    });
  });

  it("generates validated elicitation URLs via okou mcp elicitation-url for external CLIs", async () => {
    const schemaPath = join(tempDir, "schema.json");
    await writeFile(
      schemaPath,
      JSON.stringify({
        type: "object",
        properties: {
          approval_choice: {
            type: "string",
            enum: ["ALLOW_ONCE", "DENY_ONCE"],
            enumNames: ["Allow once", "Don't allow"],
          },
        },
        required: ["approval_choice"],
      }),
      "utf8",
    );

    await mcpCommand.parseAsync(
      [
        "elicitation-url",
        "--source",
        "gwscli",
        "--title",
        "Gmail approval",
        "--message",
        "Allow reading 4 external threads?",
        "--schema-file",
        schemaPath,
        "--json",
      ],
      { from: "user" },
    );

    expect(process.exitCode).toBeUndefined();
    const out = JSON.parse(outputText(consoleLog)) as {
      status: string;
      elicitationId: string;
      actionUrl: string;
      nextStep: string;
    };
    expect(out.status).toBe("ok");
    expect(out.nextStep).toContain("actionUrl");
    const parsed = parseElicitationActionUrlParts(
      new URL(out.actionUrl),
      out.actionUrl,
    );
    expect(parsed?.requestId).toBe(out.elicitationId);
    expect(parsed?.threadId).toBe(THREAD_ID);
    expect(parsed?.payload.source).toBe("gwscli");
    expect(parsed?.payload.title).toBe("Gmail approval");
  });
});
