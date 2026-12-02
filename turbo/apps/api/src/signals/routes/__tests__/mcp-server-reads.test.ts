import { presentationPreferenceContextPart } from "@okouai/api-contracts/contracts/presentation-preference-context";
import { directUploadResponseSchema } from "@okouai/api-contracts/contracts/uploads";
import { transcribeContract } from "@okouai/api-contracts/contracts/transcribe";
import { ablyTokenRequestSchema } from "@okouai/api-contracts/contracts/realtime";
import { installSharedThreadStorage } from "./helpers/shared-thread-storage";
import { projectsContract } from "@okouai/api-contracts/contracts/projects";
import { createProjectOperationId } from "@okouai/core/project-operation-id";
import { projectRoutes } from "../projects";
import { setupApp } from "../../../__tests__/test-helpers";
import { randomUUID } from "node:crypto";
import {
  Client,
  StreamableHTTPClientTransport,
} from "@modelcontextprotocol/client";
import { AjvJsonSchemaValidator } from "@modelcontextprotocol/server/validators/ajv";
import type { JsonSchemaType } from "@modelcontextprotocol/server";
import { apiErrorSchema } from "@okouai/api-contracts/contracts/errors";
import { activitySummaryResponseSchema } from "@okouai/api-contracts/contracts/chat-thread-activity-summary";
import {
  chatEventsContract,
  chatThreadEventsContract,
  chatThreadsContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import {
  mcpGetChatMessagesOutputSchema,
  mcpGetChatThreadOutputSchema,
} from "@okouai/api-contracts/contracts/mcp-chat-snapshots";
import {
  mcpCancelRunOutputSchema,
  mcpSendChatMessageOutputSchema,
} from "@okouai/api-contracts/contracts/mcp-chat-tools";
import { describe, expect, it, onTestFinished } from "vitest";
import { array, number, object, string } from "zod";
import { accept, testContext } from "../../../__tests__/test-context";
import { createAppWithRoutes } from "../../../app-factory-core";
import { now, withMockNowForTest } from "../../../lib/time";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { mcpServerRoutes } from "../mcp-server";
import { mcpProjectChatSearchContract } from "@okouai/api-contracts/contracts/mcp-chat-search";
import { thirdPartySubscriptionsMainContract } from "@okouai/api-contracts/contracts/third-party-subscriptions";
import { createBddApi } from "./helpers/api-bdd";
import {
  createAuthDeviceApiActions,
  mockCodexDeviceAuthProvider,
} from "./helpers/api-bdd-auth-device";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createMcpWebApi } from "./helpers/mcp-web-api";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";
import { http, HttpResponse } from "msw";
import { server } from "../../../mocks/server";

const context = testContext();
const bdd = createBddApi(context);
const chat = createChatFilesBddApi(context);
const mcp = createMcpWebApi(context);

async function fixture() {
  const actor = bdd.user({ orgId: `org_${randomUUID()}` });
  bdd.acceptStorageWrites();
  await createRunsApi(context).configureRunnerGroup({ registerRunner: false });
  await bdd.bootstrapLimitedFreeOnboarding(actor);
  const token = mcp.authorize(actor);
  return { actor, token };
}
function body(result: Awaited<ReturnType<typeof mcp.call>>): unknown {
  return (
    result.structuredContent ?? JSON.parse(result.content[0]?.text ?? "null")
  );
}
function error(result: Awaited<ReturnType<typeof mcp.call>>) {
  expect(result.isError).toBeTruthy();
  return apiErrorSchema.parse(body(result)).error;
}
async function send(
  f: Awaited<ReturnType<typeof fixture>>,
  prompt: string,
  threadId?: string,
) {
  const result = await mcp.call(
    f.token({ scope: "okou:chat:send user:org:read" }),
    "send_chat_message",
    {
      prompt,
      ...(threadId ? { threadId } : {}),
    },
  );
  expect(result.isError, JSON.stringify(result.content)).not.toBeTruthy();
  return mcpSendChatMessageOutputSchema.parse(body(result));
}

describe("thin MCP Web adapters", () => {
  it.each([true, false])(
    "discovers and calls the same tools through the SDK (modern=%s)",
    async (modern) => {
      const f = await fixture();
      const app = createAppWithRoutes({
        routes: mcpServerRoutes,
        signal: context.signal,
      });
      const sdk = new Client(
        { name: "web-parity", version: "1" },
        {
          versionNegotiation: {
            mode: modern ? { pin: "2026-07-28" } : "legacy",
          },
        },
      );
      onTestFinished(() => {
        return sdk.close();
      });
      await sdk.connect(
        new StreamableHTTPClientTransport(
          new URL("https://api.mcp.example.test/mcp"),
          {
            authProvider: {
              token: () => {
                return Promise.resolve(f.token());
              },
            },
            fetch: async (input, init) => {
              return await app.request(new Request(input, init));
            },
          },
        ),
      );
      const { tools } = await sdk.listTools();
      expect(
        tools
          .map((tool) => {
            return tool.name;
          })
          .sort(),
      ).toStrictEqual(
        [
          "cancel_run",
          "create_chat_thread",
          "get_chat_realtime_token",
          "prepare_voice_upload",
          "complete_voice_upload",
          "get_voice_playback_url",
          "get_chat_activity_summary",
          "get_chat_indicators",
          "get_chat_input_status",
          "get_chat_messages",
          "get_chat_thread_list",
          "list_project_threads",
          "list_projects",
          "list_subscriptions",
          "list_models",
          "rename_chat_thread",
          "revoke_queued_message",
          "search_chat_messages",
          "send_chat_message",
          "update_chat_thread_model",
        ].sort(),
      );
      const validator = new AjvJsonSchemaValidator();
      for (const tool of tools) {
        expect(() => {
          return validator.getValidator(tool.inputSchema as JsonSchemaType);
        }).not.toThrow();
        if (tool.outputSchema) {
          expect(() => {
            return validator.getValidator(tool.outputSchema as JsonSchemaType);
          }).not.toThrow();
        }
      }
      const search = tools.find((tool) => {
        return tool.name === "search_chat_messages";
      });
      if (!search?.outputSchema) {
        throw new Error("Missing MCP search response schema");
      }
      expect(search.inputSchema.properties?.keyword).toMatchObject({
        description: expect.stringMatching(
          /CJK.*single-character CJK.*whole-word.*AND.*no indexable tokens.*No Unicode normalization/s,
        ),
      });
      expect(search.outputSchema).toMatchObject({
        properties: {
          results: {
            items: {
              properties: {
                matchedRanges: {
                  description: expect.stringMatching(
                    /\[start,end\).*matchedMessage\.content.*UTF-16.*code points.*UTF-8.*content\.slice.*ACK-QA-A1-🧪-中文.*\[13,15\)/s,
                  ),
                  items: {
                    properties: {
                      start: {
                        description: expect.stringMatching(/Inclusive.*UTF-16/),
                      },
                      end: {
                        description: expect.stringMatching(/Exclusive.*UTF-16/),
                      },
                    },
                  },
                },
              },
            },
          },
        },
      });
      expect(search.description).toContain("index updates asynchronously");
      const searched = await sdk.callTool({
        name: "search_chat_messages",
        arguments: { keyword: `sdk-search-${randomUUID()}` },
      });
      expect(searched.isError).not.toBeTruthy();
      expect(
        mcpProjectChatSearchContract.search.responses[200].parse(
          searched.structuredContent,
        ),
      ).toStrictEqual({ results: [] });
      const searchThreadId = randomUUID();
      const searchHit = {
        threadId: searchThreadId,
        projectId: null,
        projectName: null,
        matchedMessage: {
          threadId: searchThreadId,
          role: "user",
          content: "indexed message",
          createdAt: "2026-10-12T08:00:00.000Z",
          seqId: 1,
          runId: null,
        },
        matchedRanges: [],
      };
      const validateSearch = validator.getValidator(
        search.outputSchema as JsonSchemaType,
      );
      expect(validateSearch({ results: [searchHit] }).valid).toBeTruthy();
      const sendTool = tools.find((tool) => {
        return tool.name === "send_chat_message";
      });
      if (!sendTool?.outputSchema) {
        throw new Error("Missing MCP send response schema");
      }
      expect(
        Object.keys(sendTool.inputSchema.properties ?? {}).sort(),
      ).toStrictEqual([
        "clientEventId",
        "model",
        "projectId",
        "prompt",
        "threadId",
        "userMessage",
      ]);
      const validateSend = validator.getValidator(
        sendTool.inputSchema as JsonSchemaType,
      );
      const userMessage = {
        version: 1,
        parts: [
          {
            type: "file",
            fileId: randomUUID(),
            filenameSnapshot: "meeting.txt",
            contentType: "text/plain",
          },
          {
            type: "feedback",
            quote: "earlier note",
            note: [{ type: "text", text: "Check this" }],
          },
          {
            type: "voice",
            clips: [{ fileId: randomUUID() }, { fileId: randomUUID() }],
          },
        ],
      };
      expect(validateSend({ userMessage }).valid).toBeTruthy();
      expect(
        validateSend({ userMessage, prompt: "ambiguous input" }).valid,
      ).toBeFalsy();
      expect(validateSend({}).valid).toBeFalsy();
      expect(sendTool.outputSchema).toMatchObject({
        properties: { eventId: { type: "string", format: "uuid" } },
      });
      for (const [name, args] of [
        ["send_chat_message", { prompt: "reference" }],
        ["revoke_queued_message", { eventId: randomUUID() }],
        ["get_chat_messages", {}],
        ["rename_chat_thread", { title: "reference" }],
        ["update_chat_thread_model", { model: null }],
        ["get_chat_activity_summary", { runId: randomUUID() }],
      ] as const) {
        const tool = tools.find((item) => {
          return item.name === name;
        });
        if (!tool) {
          throw new Error(`Missing tool ${name}`);
        }
        const validateInput = validator.getValidator(
          tool.inputSchema as JsonSchemaType,
        );
        expect(
          validateInput({ ...args, threadId: searchThreadId }).valid,
        ).toBeTruthy();
      }
      for (const name of ["cancel_run", "get_chat_activity_summary"]) {
        const tool = tools.find((item) => {
          return item.name === name;
        });
        if (!tool) {
          throw new Error(`Missing tool ${name}`);
        }
        expect(tool.inputSchema.properties?.runId).toMatchObject({
          type: "string",
          format: "uuid",
        });
      }
      const messages = tools.find((tool) => {
        return tool.name === "get_chat_messages";
      });
      expect(messages).toBeDefined();
      if (!messages) {
        throw new Error("Missing message snapshot tool");
      }
      const validate = validator.getValidator(
        messages.inputSchema as JsonSchemaType,
      );
      expect(validate({ threadId: randomUUID() }).valid).toBeTruthy();
      expect(
        validate({
          threadId: randomUUID(),
          sinceSeqId: 3,
          sinceEventId: randomUUID(),
        }).valid,
      ).toBeTruthy();
      expect(
        validate({ threadId: randomUUID(), sinceSeqId: 3 }).valid,
      ).toBeFalsy();
      const contentParts = [
        { type: "text", text: "SDK canonical reference" },
        {
          type: "feedback",
          quote: "earlier note",
          note: [{ type: "text", text: "Check this" }],
        },
      ];
      const sent = await sdk.callTool({
        name: "send_chat_message",
        arguments: {
          userMessage: {
            version: 1,
            parts: [...contentParts, { type: "source", kind: "slack" }],
          },
        },
      });
      expect(sent.isError, JSON.stringify(sent.content)).not.toBeTruthy();
      const reference = mcpSendChatMessageOutputSchema.parse(
        sent.structuredContent,
      );
      expect(sent.structuredContent).toStrictEqual(reference);
      expect(sent.content).toContainEqual({
        type: "text",
        text: JSON.stringify(reference),
      });
      await flushWaitUntilForTest();
      const history = await sdk.callTool({
        name: "get_chat_messages",
        arguments: { threadId: reference.threadId },
      });
      expect(history.isError).not.toBeTruthy();
      const page = mcpGetChatMessagesOutputSchema.parse(
        history.structuredContent,
      );
      expect(page.rows).toContainEqual(
        expect.objectContaining({
          eventId: reference.eventId,
          threadId: reference.threadId,
          eventType: "input.prompt",
          runId: null,
          payload: expect.objectContaining({
            userMessage: {
              version: 1,
              parts: [
                ...contentParts,
                presentationPreferenceContextPart({ format: null }),
                { type: "source", kind: "mcp", clientId: "mcp_test_client" },
              ],
            },
          }),
        }),
      );
      const lifecycle = await sdk.callTool({
        name: "get_chat_thread_list",
        arguments: {},
      });
      expect(lifecycle.isError).not.toBeTruthy();
      expect(
        mcpGetChatThreadOutputSchema.parse(lifecycle.structuredContent).events,
      ).toContainEqual(
        expect.objectContaining({
          threadId: reference.threadId,
          kind: "created",
        }),
      );
    },
  );

  it("does not fall back from expired OAuth to a browser identity or enable unscoped Web routes", async () => {
    const f = await fixture();
    createRouteMocks(context).clerk.session(
      f.actor.userId,
      f.actor.orgId,
      f.actor.orgRole,
    );
    const expired = await mcp.web(f.token({ exp: 1 }), "/api/run-models");
    expect(expired.status).toBe(401);
    const unsupported = await mcp.web(f.token(), "/api/billing/status");
    expect(unsupported.status).toBe(401);
  });

  it("keeps OAuth signing-key outages distinct from invalid credentials on the Web entry", async () => {
    const f = await fixture();
    // Keep all real Clerk retries; make only their external SDK jitter deterministic.
    onTestFinished(context.mocks.clerkRetryJitter(0));
    server.use(
      http.get("https://api.clerk.com/v1/jwks", () => {
        return HttpResponse.json(
          { error: "provider unavailable" },
          { status: 503 },
        );
      }),
    );
    const unavailable = await mcp.web(f.token(), "/api/run-models");
    expect(unavailable.status).toBe(503);
    expect(unavailable.body).toMatchObject({
      error: { code: "PROVIDER_UNAVAILABLE" },
    });
  });

  it("preserves send/manage/cancel grants and checks each Web event operation's scope", async () => {
    const f = await fixture();
    for (const [scope, present, absent] of [
      ["okou:subscription:read", "list_subscriptions", "send_chat_message"],
      [
        "okou:chat:send user:org:read",
        "send_chat_message",
        "revoke_queued_message",
      ],
      ["okou:chat:send", "create_chat_thread", "send_chat_message"],
      ["okou:run:cancel", "revoke_queued_message", "send_chat_message"],
      ["okou:chat:manage", "rename_chat_thread", "cancel_run"],
    ]) {
      const token = f.token({ scope });
      const listed = object({
        result: object({ tools: array(object({ name: string() })) }),
      }).parse(await mcp.rpc(token, "tools/list"));
      const names = listed.result.tools.map((tool) => {
        return tool.name;
      });
      expect(names).toContain(present);
      if (scope === "okou:subscription:read") {
        expect(names).toStrictEqual(["list_subscriptions"]);
      }
      expect(names).not.toContain(absent);
      expect(
        object({ error: object({ code: number() }) }).safeParse(
          await mcp.rpc(token, "tools/call", { name: absent, arguments: {} }),
        ).success,
      ).toBeTruthy();
    }
    const sent = await send(f, "operation-scoped Web events");
    await flushWaitUntilForTest();
    const deniedRecall = await mcp.web(
      f.token({ scope: "user:org:read okou:chat:send" }),
      "/api/chat/events",
      "POST",
      {
        threadId: sent.threadId,
        revokesEventId: randomUUID(),
      },
    );
    expect(deniedRecall.status).toBe(403);
    for (const scope of ["okou:chat:send", "user:org:read okou:run:cancel"]) {
      const deniedSend = await mcp.web(
        f.token({ scope }),
        "/api/chat/events",
        "POST",
        {
          threadId: sent.threadId,
          prompt: "not authorized to send",
          userMessage: {
            version: 1,
            parts: [{ type: "text", text: "not authorized to send" }],
          },
          hasTextContent: true,
        },
      );
      expect(deniedSend.status).toBe(403);
    }
  });

  it("returns unmodified Web project, subscription, and model lists", async () => {
    const f = await fixture();
    for (const [name, path] of [
      ["list_projects", "/api/projects"],
      ["list_subscriptions", "/api/me/3rd-party-subscriptions"],
      ["list_models", "/api/run-models"],
    ]) {
      if (!name || !path) {
        throw new Error("Invalid route case");
      }
      const web = await mcp.web(f.token(), path);
      expect(web.status).toBe(200);
      const result = await mcp.call(f.token(), name);
      expect(result.isError).not.toBeTruthy();
      expect(body(result)).toStrictEqual(web.body);
    }
  });

  it("lists connected personal subscriptions with live quota details and owner isolation", async () => {
    const f = await fixture();
    const accountId = `mcp-sub-${randomUUID()}`;
    server.use(
      http.get("https://chatgpt.com/backend-api/wham/usage", ({ request }) => {
        if (request.headers.get("chatgpt-account-id") !== accountId) {
          return new HttpResponse(null, { status: 401 });
        }
        return HttpResponse.json({
          plan_type: "pro",
          credits: {
            has_credits: true,
            unlimited: false,
            balance: "1250.5000",
          },
          rate_limit: {
            primary_window: {
              limit_window_seconds: 18_000,
              reset_at: 1_893_441_600,
              used_percent: 25,
            },
            secondary_window: {
              limit_window_seconds: 604_800,
              reset_at: 1_893_456_000,
              used_percent: 40,
            },
          },
          rate_limit_reset_credits: { available_count: 3 },
        });
      }),
    );
    mockCodexDeviceAuthProvider({
      accountId,
      workspaceName: "MCP Codex Workspace",
    });
    const device = createAuthDeviceApiActions(context);
    const started = await device.requestCodexStart(f.actor, "personal", [200], {
      mode: "add",
    });
    if (started.status !== 200) {
      throw new Error("Expected device authentication to start");
    }
    const completed = await device.requestCodexComplete(
      f.actor,
      started.body.sessionToken,
      [200],
    );
    if (!("status" in completed.body) || completed.body.status !== "complete") {
      throw new Error("Expected a connected subscription");
    }
    const subscriptionId = completed.body.provider.id;

    const web = await mcp.web(f.token(), "/api/me/3rd-party-subscriptions");
    expect(web.status).toBe(200);
    const result = await mcp.call(
      f.token({ scope: "okou:subscription:read" }),
      "list_subscriptions",
    );
    expect(result.isError).not.toBeTruthy();
    const parsed =
      thirdPartySubscriptionsMainContract.list.responses[200].parse(
        body(result),
      );
    expect(parsed).toStrictEqual(web.body);
    expect(parsed.subscriptions).toStrictEqual([
      expect.objectContaining({
        id: subscriptionId,
        type: "codex-oauth-token",
        isActive: true,
        subscriptionCredits: { balance: 1250.5, unlimited: false },
        subscriptionResetSupported: true,
        subscriptionResetCredits: 3,
        subscriptionUsage: {
          fiveHour: {
            usedPercent: 25,
            remainingPercent: 75,
            resetAt: "2029-12-31T20:00:00.000Z",
            windowSeconds: 18_000,
          },
          weekly: {
            usedPercent: 40,
            remainingPercent: 60,
            resetAt: "2030-01-01T00:00:00.000Z",
            windowSeconds: 604_800,
          },
        },
      }),
    ]);
    for (const account of parsed.subscriptions) {
      expect(account).not.toHaveProperty("secrets");
      expect(account).not.toHaveProperty("externalAccountId");
      expect(account).not.toHaveProperty("orgId");
      expect(account).not.toHaveProperty("userId");
    }

    const deniedWeb = await mcp.web(
      f.token({ scope: "user:org:read okou:chat:read" }),
      "/api/me/3rd-party-subscriptions",
    );
    expect(deniedWeb.status).toBe(403);

    const peer = f.token({ sub: `user_${randomUUID()}` });
    expect(body(await mcp.call(peer, "list_subscriptions"))).toStrictEqual({
      subscriptions: [],
    });

    const otherOrgActor = bdd.user({
      userId: f.actor.userId,
      orgId: `org_${randomUUID()}`,
    });
    const otherOrgToken = mcp.authorize(otherOrgActor);
    expect(
      body(await mcp.call(otherOrgToken(), "list_subscriptions")),
    ).toStrictEqual({
      subscriptions: [],
    });
  });

  it("starts a Chat in an owned Project and continues a retained Agent Chat by thread ID", async () => {
    const f = await fixture();
    const id = createProjectOperationId(now(), randomUUID());
    const projects = setupApp({ context, routes: projectRoutes })(
      projectsContract,
    );
    createRouteMocks(context).clerk.session(
      f.actor.userId,
      f.actor.orgId,
      f.actor.orgRole,
    );
    await accept(
      projects.create({
        headers: { authorization: "Bearer clerk-session" },
        body: { id, eventId: id, name: "Research" },
      }),
      [201],
    );

    expect(body(await mcp.call(f.token(), "list_projects"))).toMatchObject({
      projects: [{ id, name: "Research" }],
    });
    const peer = f.token({ sub: `user_${randomUUID()}` });
    expect(body(await mcp.call(peer, "list_projects"))).toStrictEqual({
      projects: [],
    });
    expect(
      error(await mcp.call(peer, "list_project_threads", { projectId: id }))
        .code,
    ).toBe("NOT_FOUND");
    expect(
      error(
        await mcp.call(peer, "send_chat_message", {
          projectId: id,
          prompt: "private project",
        }),
      ).code,
    ).toBe("NOT_FOUND");

    const sent = mcpSendChatMessageOutputSchema.parse(
      body(
        await mcp.call(f.token(), "send_chat_message", {
          projectId: id,
          prompt: "start the Project Chat",
        }),
      ),
    );
    const lifecycle = mcpGetChatThreadOutputSchema.parse(
      body(await mcp.call(f.token(), "get_chat_thread_list")),
    );
    expect(lifecycle.events).toContainEqual(
      expect.objectContaining({
        kind: "created",
        threadId: sent.threadId,
        projectId: id,
      }),
    );
    const listed = await mcp.call(f.token(), "list_project_threads", {
      projectId: id,
      limit: 1,
    });
    expect(listed.isError).not.toBeTruthy();
    expect(body(listed)).toMatchObject({
      threads: [{ threadId: sent.threadId, projectId: id }],
      nextAfter: null,
    });
    expect(
      error(
        await mcp.call(f.token(), "send_chat_message", {
          threadId: sent.threadId,
          projectId: id,
          prompt: "invalid continuation",
        }),
      ).code,
    ).toBe("BAD_REQUEST");

    const thread = await chat.createThread(f.actor, {
      title: "Retained Chat",
    });
    const continued = await send(f, "continue the retained Chat", thread.id);
    expect(continued.threadId).toBe(thread.id);
    expect(
      (await chat.listThreadEventRows(f.actor, thread.id)).map(({ id }) => {
        return id;
      }),
    ).toContain(continued.eventId);
    await flushWaitUntilForTest();
  });

  it("reflects committed Run transitions without marking indicator or history reads as read", async () => {
    const f = await publicChatActor(context, {
      stripeTransport: "http",
    });
    const token = mcp.authorize(f.actor);
    const runs = createRunsApi(context);
    await f.run(async () => {
      const run = await runs.createThreadRun(f.actor, {
        prompt: "observe indicator transitions",
      });
      expect(run.status).toBe("running");
      const before = await chat.readThread(f.actor, run.threadId);
      expect(before.lastReadAt).toBeNull();

      const initial = await mcp.call(token(), "get_chat_indicators");
      expect(initial.isError).not.toBeTruthy();
      expect(body(initial)).toStrictEqual({
        threads: { [run.threadId]: "active" },
        unreadAt: {},
      });

      await runs.heartbeatRunner(f.runnerGroup);
      await f.executionInput(run.runId);
      expect((await runs.readRun(f.actor, run.runId)).status).toBe("running");
      const running = await mcp.call(token(), "get_chat_indicators");
      expect(running.isError).not.toBeTruthy();
      expect(body(running)).toStrictEqual(body(initial));

      const cancelled = await mcp.call(token(), "cancel_run", {
        runId: run.runId,
      });
      expect(cancelled.isError).not.toBeTruthy();
      expect(body(cancelled)).toMatchObject({
        runId: run.runId,
        status: "cancelled",
      });
      await flushWaitUntilForTest();

      const history = await mcp.call(token(), "get_chat_messages", {
        threadId: run.threadId,
      });
      expect(history.isError).not.toBeTruthy();
      const page = mcpGetChatMessagesOutputSchema.parse(body(history));
      expect(page.snapshot).toBeNull();
      expect(page.hasMore).toBeFalsy();
      const terminal = page.rows.find((row) => {
        return row.runId === run.runId && row.eventType === "run.cancelled";
      });
      expect(terminal).toMatchObject({
        runId: run.runId,
        eventType: "run.cancelled",
      });

      const unread = await mcp.call(token(), "get_chat_indicators");
      expect(unread.isError).not.toBeTruthy();
      expect(body(unread)).toStrictEqual({
        threads: { [run.threadId]: "unread" },
        unreadAt: { [run.threadId]: terminal?.createdAt },
      });
      expect((await chat.readThread(f.actor, run.threadId)).lastReadAt).toBe(
        before.lastReadAt,
      );
    });
  });

  it("authorizes a device to subscribe to its own workspace through Ably", async () => {
    const f = await fixture();
    context.mocks.ably.createTokenRequest.mockImplementation((params) => {
      const request = object({
        capability: object({}).catchall(array(string())),
        clientId: string(),
        ttl: number(),
        timestamp: number(),
      }).parse(params);
      return Promise.resolve({
        ...request,
        capability: JSON.stringify(request.capability),
        keyName: "test.key",
        nonce: "nonce",
        mac: "signature",
      });
    });
    const signed = ablyTokenRequestSchema.parse(
      body(await mcp.call(f.token(), "get_chat_realtime_token")),
    );
    expect(signed.clientId).toBe(f.actor.userId);
    const channel = `user-org:${f.actor.userId}:${f.actor.orgId}`;
    expect(JSON.parse(signed.capability)).toHaveProperty(
      [channel],
      ["subscribe"],
    );
    expect(signed.ttl).toBeGreaterThan(0);
  });

  it("sends ordered WAV and FLAC clips through MCP and plays both from private storage", async () => {
    const f = await fixture();
    await createRunsApi(context).grantProEntitlement(f.actor);
    installSharedThreadStorage(context);
    const token = f.token();
    const clips: { fileId: string }[] = [];
    // The same four stereo PCM frames encoded in each supported lossless format.
    for (const [filename, contentType, fixtureBase64] of [
      [
        "clip.wav",
        "audio/wav",
        "UklGRjQAAABXQVZFZm10IBAAAAABAAIAgLsAAADuAgAEABAAZGF0YRAAAAAAAAEAewC//hgAm/8AAAAA",
      ],
      [
        "clip.flac",
        "audio/flac",
        "ZkxhQ4AAACIEAAQAAAAAAAAAC7gC8AAAAAQAAAAAAAAAAAAAAAAAAAAA//hwGAAAA3QSAAAB3sxa8SAAECDBtxygMEw=",
      ],
    ] as const) {
      const audio = Uint8Array.from(Buffer.from(fixtureBase64, "base64"));
      const prepared = body(
        await mcp.call(token, "prepare_voice_upload", {
          filename,
          size: audio.length,
          ...(contentType === "audio/flac" ? { contentType } : {}),
        }),
      );
      expect(prepared).toMatchObject({
        contentType,
        supportedContentTypes: ["audio/wav", "audio/flac"],
      });
      const upload = directUploadResponseSchema.parse(prepared);
      const put = await fetch(upload.uploadUrl, {
        method: "PUT",
        headers: upload.uploadHeaders,
        body: audio,
      });
      expect(put.status).toBe(200);
      expect(
        body(await mcp.call(token, "complete_voice_upload", { id: upload.id })),
      ).toMatchObject({ id: upload.id, contentType });
      const clip = { fileId: upload.id };
      const playback = transcribeContract.playback.responses[200].parse(
        body(await mcp.call(token, "get_voice_playback_url", clip)),
      );
      const played = await (await fetch(playback.url)).arrayBuffer();
      expect(new Uint8Array(played)).toStrictEqual(audio);
      clips.push(clip);
    }
    const sent = await mcp.call(token, "send_chat_message", {
      userMessage: { version: 1, parts: [{ type: "voice", clips }] },
    });
    const receipt = mcpSendChatMessageOutputSchema.parse(body(sent));
    const rows = await chat.listThreadEventRows(f.actor, receipt.threadId);
    expect(
      rows.filter((row) => {
        return row.id === receipt.eventId;
      }),
    ).toMatchObject([
      {
        eventType: "input.prompt",
        payload: {
          userMessage: {
            parts: expect.arrayContaining([{ type: "voice", clips }]),
          },
        },
      },
    ]);
  });

  it("recovers an empty device thread and keyed sends after losing the acknowledgement", async () => {
    const f = await fixture();
    const token = f.token();
    const threadId = randomUUID();
    for (let attempt = 0; attempt < 2; attempt++) {
      expect(
        body(
          await mcp.call(token, "create_chat_thread", {
            clientThreadId: threadId,
          }),
        ),
      ).toStrictEqual({ threadId });
    }
    for (const target of [{ threadId }, {}]) {
      const input = {
        ...target,
        prompt: "Device input",
        clientEventId: randomUUID(),
      };
      const first = mcpSendChatMessageOutputSchema.parse(
        body(await mcp.call(token, "send_chat_message", input)),
      );
      const retry = body(await mcp.call(token, "send_chat_message", input));
      expect(retry).toStrictEqual(first);
      if (first.threadId !== threadId) {
        expect(
          error(
            await mcp.call(token, "send_chat_message", { ...input, threadId }),
          ).code,
        ).toBe("CONFLICT");
      }
      expect(first.eventId).toBe(input.clientEventId);
      const history = mcpGetChatMessagesOutputSchema.parse(
        body(
          await mcp.call(token, "get_chat_messages", {
            threadId: first.threadId,
          }),
        ),
      );
      expect(
        history.rows.filter((row) => {
          return row.eventId === input.clientEventId;
        }),
      ).toHaveLength(1);
    }
  });

  it("returns the generated input identity and persists plain text through the ordinary event stream", async () => {
    await withMockNowForTest(now(), async () => {
      const f = await fixture();
      const clientId = "https://client.example.test/oauth/metadata";
      const sending = {
        ...f,
        token: () => {
          return f.token({ client_id: clientId });
        },
      };
      const input = {
        prompt: "Figma logo\n请展示最终方案",
      };
      const result = await send(sending, input.prompt);
      const second = await send(sending, input.prompt, result.threadId);
      expect(second.threadId).toBe(result.threadId);
      expect(second.eventId).not.toBe(result.eventId);
      await flushWaitUntilForTest();
      const rows = await chat.listThreadEventRows(f.actor, result.threadId);
      expect(
        rows.filter((row) => {
          return row.id === result.eventId;
        }),
      ).toHaveLength(1);
      expect(
        rows.find((row) => {
          return row.id === result.eventId;
        }),
      ).toMatchObject({
        eventType: "input.prompt",
        payload: {
          userMessage: {
            version: 1,
            parts: [
              { type: "text", text: input.prompt },
              presentationPreferenceContextPart({ format: null }),
              { type: "source", kind: "mcp", clientId },
            ],
          },
        },
      });
      const web = await mcp.web(sending.token(), "/api/chat/events", "POST", {
        ...input,
        threadId: result.threadId,
        clientEventId: result.eventId,
        userMessage: {
          version: 1,
          parts: [{ type: "text", text: input.prompt }],
        },
        hasTextContent: true,
      });
      expect(web.status).toBe(201);
      expect(web.body).toStrictEqual({
        threadId: result.threadId,
        createdAt: result.createdAt,
      });
      expect(
        (await chat.listThreadEventRows(f.actor, result.threadId)).filter(
          (row) => {
            return row.id === result.eventId;
          },
        ),
      ).toHaveLength(1);
    });
  });

  it("uses ordinary Web send semantics for independent requests", async () => {
    const f = await fixture();
    const first = await send(f, "same ordinary message");
    const second = await send(f, "same ordinary message");
    expect(first.threadId).not.toBe(second.threadId);
    expect(first.eventId).not.toBe(second.eventId);
  });

  it("projects raw-row entity references and preserves payloads, event identities and paired cursors", async () => {
    const f = await fixture();
    const sent = await send(f, "bounded raw history");
    await flushWaitUntilForTest();
    const args = { threadId: sent.threadId, limit: 1 };
    const first = mcpGetChatMessagesOutputSchema.parse(
      body(await mcp.call(f.token(), "get_chat_messages", args)),
    );
    const web = await mcp.web(
      f.token(),
      `/api/chat-threads/${sent.threadId}/event-rows?sinceSeqId=0&limit=1`,
    );
    const nativePage = chatThreadEventsContract.rows.responses[200].parse(
      web.body,
    );
    expect(first).toStrictEqual({
      snapshot: null,
      ...nativePage,
      rows: nativePage.rows.map(({ id, chatThreadId, ...row }) => {
        return { ...row, eventId: id, threadId: chatThreadId };
      }),
    });
    expect(first.rows).toHaveLength(1);
    expect(first.hasMore).toBeTruthy();
    const next = mcpGetChatMessagesOutputSchema.parse(
      body(
        await mcp.call(f.token(), "get_chat_messages", {
          ...args,
          sinceSeqId: first.cursor.lastSeqId,
          sinceEventId: first.cursor.lastEventId,
        }),
      ),
    );
    expect(next.rows[0]?.seqId).toBeGreaterThan(first.rows[0]?.seqId ?? 0);
    expect(
      error(
        await mcp.call(f.token(), "get_chat_messages", {
          ...args,
          sinceSeqId: first.cursor.lastSeqId,
          sinceEventId: randomUUID(),
        }),
      ).code,
    ).toBe("CHAT_EVENTS_EXPIRED");
    expect(
      error(
        await mcp.call(f.token(), "get_chat_messages", {
          ...args,
          sinceSeqId: 1,
        }),
      ).code,
    ).toBe("BAD_REQUEST");
  });

  it("projects lifecycle events without exposing execution identities", async () => {
    const f = await fixture();
    const sent = await send(f, "lifecycle aggregate");
    await flushWaitUntilForTest();
    const page = mcpGetChatThreadOutputSchema.parse(
      body(await mcp.call(f.token(), "get_chat_thread_list")),
    );
    const events = await mcp.web(f.token(), "/api/chat-threads/events");
    const nativeEvents = chatThreadsContract.events.responses[200].parse(
      events.body,
    );
    expect(page).toStrictEqual({
      snapshot: { chatThreads: [], latestEventId: null, latestSeqId: null },
      ...nativeEvents,
      events: nativeEvents.events.map(({ id, chatThreadId, ...event }) => {
        return { ...event, eventId: id, threadId: chatThreadId };
      }),
    });
    expect(
      page.events.some((event) => {
        return event.threadId === sent.threadId;
      }),
    ).toBeTruthy();
    const last = page.events.at(-1);
    if (!last) {
      throw new Error("Expected lifecycle events");
    }
    const next = mcpGetChatThreadOutputSchema.parse(
      body(
        await mcp.call(f.token(), "get_chat_thread_list", {
          sinceSeqId: last.seqId,
        }),
      ),
    );
    expect(next.snapshot).toBeNull();
    expect(next.events).toStrictEqual([]);
    expect(next.hasMore).toBeFalsy();
  });

  it("shares rename and model-selection responses and emits the same Web model/tier events", async () => {
    const f = await fixture();
    const sent = await send(f, "rename and model parity");
    await flushWaitUntilForTest();
    const renamed = await mcp.call(f.token(), "rename_chat_thread", {
      threadId: sent.threadId,
      title: "Renamed with Web",
      eventId: randomUUID(),
    });
    expect(renamed).toStrictEqual({ content: [] });
    await expect(
      chat.readThreadMetadata(f.actor, sent.threadId),
    ).resolves.toMatchObject({ title: "Renamed with Web" });
    const eventId = randomUUID();
    const serviceTierEventId = randomUUID();
    await expect(
      mcp.call(f.token(), "update_chat_thread_model", {
        threadId: sent.threadId,
        model: null,
        eventId,
        serviceTierEventId,
      }),
    ).resolves.toStrictEqual({ content: [] });
    const events = await chat.requestThreadEvents(f.actor, {}, [200]);
    expect(events.body).toMatchObject({
      events: expect.arrayContaining([
        expect.objectContaining({
          id: eventId,
          kind: "model_selection_updated",
          selectedModel: "auto",
        }),
        expect.objectContaining({
          id: serviceTierEventId,
          kind: "service_tier_updated",
          serviceTier: null,
        }),
      ]),
    });
    const lifecycle = mcpGetChatThreadOutputSchema.parse(
      body(await mcp.call(f.token(), "get_chat_thread_list")),
    );
    expect(lifecycle.events).toContainEqual(
      expect.objectContaining({ eventId, kind: "model_selection_updated" }),
    );
    expect(lifecycle.events).toContainEqual(
      expect.objectContaining({
        eventId: serviceTierEventId,
        kind: "service_tier_updated",
      }),
    );
  });

  it("recalls the supplied event directly and returns the native Web response", async () => {
    const f = await fixture();
    const runs = createRunsApi(context);
    await runs.configureRunnerGroup();
    runs.acceptStorageDownloads();
    runs.acceptTelemetryIngest();
    await runs.grantProEntitlement(f.actor);
    await runs.ensurePersonalSubscriptionModel(f.actor);
    const active = await runs.createThreadRun(f.actor, {
      prompt: "hold the queue",
    });
    const sent = await send(f, "recall me", active.threadId);
    await flushWaitUntilForTest();
    const args = {
      threadId: sent.threadId,
      eventId: sent.eventId,
    };
    const recalled = await mcp.call(
      f.token({ scope: "user:org:read okou:chat:read okou:run:cancel" }),
      "revoke_queued_message",
      args,
    );
    expect(recalled.isError).not.toBeTruthy();
    const web = await mcp.web(f.token(), "/api/chat/events", "POST", {
      threadId: args.threadId,
      revokesEventId: args.eventId,
    });
    // The published MCP output keeps its always-null runId; the Web send
    // response no longer carries one.
    const accepted = chatEventsContract.send.responses[201].parse(web.body);
    expect(body(recalled)).toStrictEqual({ ...accepted, runId: null });
    const history = mcpGetChatMessagesOutputSchema.parse(
      body(
        await mcp.call(f.token(), "get_chat_messages", {
          threadId: sent.threadId,
        }),
      ),
    );
    expect(history.rows).toContainEqual(
      expect.objectContaining({
        eventType: "control.revoke",
        revokesEventId: sent.eventId,
      }),
    );
  });

  it("preserves Web search filters and empty results", async () => {
    const f = await fixture();
    const query = { keyword: "plain keyword" };
    const web = await mcp.web(
      f.token(),
      "/api/chat/search?keyword=plain%20keyword",
    );
    const search = await mcp.call(f.token(), "search_chat_messages", query);
    expect(search.isError).not.toBeTruthy();
    expect(
      mcpProjectChatSearchContract.search.responses[200].parse(body(search)),
    ).toStrictEqual({ results: [] });
    expect(body(search)).toStrictEqual(web.body);
  });

  it("keeps ownership and organization checks in the Web routes", async () => {
    const f = await fixture();
    const sent = await send(f, "owner-only history");
    await flushWaitUntilForTest();
    const peer = f.token({ sub: `user_${randomUUID()}` });
    expect(
      error(
        await mcp.call(peer, "get_chat_messages", { threadId: sent.threadId }),
      ).code,
    ).toBe("NOT_FOUND");
    expect(
      error(
        await mcp.call(peer, "rename_chat_thread", {
          threadId: sent.threadId,
          title: "forged",
        }),
      ).code,
    ).toBe("NOT_FOUND");
    expect(
      error(
        await mcp.call(peer, "revoke_queued_message", {
          threadId: sent.threadId,
          eventId: randomUUID(),
        }),
      ).code,
    ).toBe("NOT_FOUND");
    expect(
      error(
        await mcp.call(peer, "send_chat_message", {
          threadId: sent.threadId,
          prompt: "forged",
        }),
      ).code,
    ).toBe("NOT_FOUND");
    const unrelated = bdd.user({ orgId: `org_${randomUUID()}` });
    const thread = await chat.createThread(unrelated, {
      title: "Other organization",
    });
    expect(
      error(
        await mcp.call(f.token(), "send_chat_message", {
          threadId: thread.id,
          prompt: "wrong organization",
        }),
      ).code,
    ).toBe("NOT_FOUND");
  });

  it("binds OAuth snapshots and raw rows to the grant organization even for the same user", async () => {
    const f = await fixture();
    await send(f, "establish the first organization");
    await flushWaitUntilForTest();
    const other = bdd.user({
      userId: f.actor.userId,
      orgId: `org_${randomUUID()}`,
    });
    const thread = await chat.createThread(other, {
      title: "Other organization thread",
    });
    for (const endpoint of ["event-snapshot", "event-rows?sinceSeqId=0"]) {
      const result = await mcp.web(
        f.token(),
        `/api/chat-threads/${thread.id}/${endpoint}`,
      );
      expect(result.status).toBe(404);
      expect(result.body).toMatchObject({ error: { code: "NOT_FOUND" } });
    }
    expect(
      error(
        await mcp.call(f.token(), "get_chat_messages", { threadId: thread.id }),
      ).code,
    ).toBe("NOT_FOUND");
    const list = mcpGetChatThreadOutputSchema.parse(
      body(await mcp.call(f.token(), "get_chat_thread_list")),
    );
    expect(
      list.events.some((event) => {
        return event.threadId === thread.id;
      }),
    ).toBeFalsy();
  });

  it("preserves Web validation errors rather than inventing MCP error codes", async () => {
    const f = await fixture();
    const args = { prompt: "" };
    const result = await mcp.call(f.token(), "send_chat_message", {
      prompt: args.prompt,
    });
    const web = await mcp.web(f.token(), "/api/chat/events", "POST", {
      ...args,
      userMessage: { version: 1, parts: [{ type: "text", text: "" }] },
      hasTextContent: true,
    });
    expect(error(result).code).toBe("BAD_REQUEST");
    expect(body(result)).toStrictEqual(web.body);
  });

  it("authorizes OAuth cancellation through the same Web entry, preserving peer denial and cancellation side effects", async () => {
    const f = await fixture();
    const runs = createRunsApi(context);
    await runs.configureRunnerGroup();
    runs.acceptStorageDownloads();
    runs.acceptTelemetryIngest();
    await runs.grantProEntitlement(f.actor);
    await runs.ensurePersonalSubscriptionModel(f.actor);
    const run = await runs.createThreadRun(f.actor, {
      prompt: "native cancellation",
    });
    const history = mcpGetChatMessagesOutputSchema.parse(
      body(
        await mcp.call(f.token(), "get_chat_messages", {
          threadId: run.threadId,
        }),
      ),
    );
    const assigned = history.rows.find((row) => {
      return row.runId === run.runId;
    });
    if (!assigned?.runId) {
      throw new Error(
        "Expected a public event carrying the assigned Run reference",
      );
    }
    const activity = await mcp.call(f.token(), "get_chat_activity_summary", {
      threadId: assigned.threadId,
      runId: assigned.runId,
    });
    const webActivity = await mcp.web(
      f.token(),
      `/api/chat-threads/${run.threadId}/activity-summary`,
      "POST",
      { runId: run.runId },
    );
    expect(webActivity.status).toBe(200);
    expect(activity.isError).not.toBeTruthy();
    // On-demand requests may observe different summary/cooldown states;
    // neither transport promises to stabilize that ordinary Web behavior.
    expect(activitySummaryResponseSchema.parse(body(activity))).toMatchObject({
      runId: run.runId,
    });
    expect(activitySummaryResponseSchema.parse(webActivity.body)).toMatchObject(
      { runId: run.runId },
    );
    const path = `/api/runs/${run.runId}/cancel`;
    const insufficient = await mcp.web(
      f.token({ scope: "user:org:read okou:chat:read" }),
      path,
      "POST",
    );
    expect(insufficient.status).toBe(403);
    expect(insufficient.body).toMatchObject({ error: { code: "FORBIDDEN" } });
    const peer = f.token({ sub: `user_${randomUUID()}` });
    const denied = await mcp.web(peer, path, "POST");
    expect(
      body(await mcp.call(peer, "cancel_run", { runId: assigned.runId })),
    ).toStrictEqual(denied.body);
    const cancelled = await mcp.call(f.token(), "cancel_run", {
      runId: assigned.runId.toUpperCase(),
    });
    expect(cancelled.isError).not.toBeTruthy();
    expect(body(cancelled)).toStrictEqual({
      runId: run.runId,
      status: "cancelled",
      message: "Run cancelled successfully",
    });
    await flushWaitUntilForTest();
    expect((await runs.readRun(f.actor, run.runId)).status).toBe("cancelled");
    const again = await mcp.web(f.token(), path, "POST");
    expect(again.status).toBe(200);
    const canonical = mcpCancelRunOutputSchema.parse(body(cancelled));
    expect(again.body).toStrictEqual({
      id: canonical.runId,
      status: canonical.status,
      message: canonical.message,
    });
  });
});
