import { isJSONRPCRequest } from "@modelcontextprotocol/client";
import { connectorPermissionsContract } from "@okouai/api-contracts/contracts/connector-permissions";
import { mcpConnectorsContract } from "@okouai/api-contracts/contracts/mcp-connectors";
import { http, HttpResponse } from "msw";
import { randomUUID } from "node:crypto";
import { expect } from "vitest";

import { accept, type TestContext } from "../../../../__tests__/test-context";
import { setupApp } from "../../../../__tests__/test-helpers";
import { mockEnv, mockOptionalEnv } from "../../../../lib/env";
import { server } from "../../../../mocks/server";
import { connectorPermissionsRoutes } from "../../connector-permissions";
import { mcpConnectorsRoutes } from "../../mcp-connectors";
import { createBddApi } from "./api-bdd";
import { mockGmailConnectorOAuth } from "./api-bdd-connectors";
import {
  createWorkflowsBddApi,
  mockGoogleCalendarConnectorOAuth,
  mockNotionConnectorOAuth,
} from "./api-bdd-workflows";
import {
  createChatEventsFixture,
  executionEnvironment,
  okouTokenFromExecution,
} from "./chat-events-fixture";
import { publicRunOwner } from "./public-run-owner";
import { purchaseUsagePacks } from "./public-usage-pack-checkout";

export function googleProvider({
  listing = true,
  question = "Allow operation?",
  onResume,
}: { listing?: boolean; question?: string; onResume?: () => Response } = {}) {
  const methods: string[] = [];
  const calls: unknown[] = [];
  server.use(
    http.all("https://gmailmcp.googleapis.com/mcp/v1", async ({ request }) => {
      if (request.method !== "POST") {
        return new HttpResponse(null, { status: 204 });
      }
      if (
        request.headers.get("Authorization") !== "Bearer gmail-access-token"
      ) {
        return new HttpResponse(null, { status: 403 });
      }
      const message: unknown = await request.json();
      if (!isJSONRPCRequest(message)) {
        return new HttpResponse(null, { status: 204 });
      }
      methods.push(message.method);
      const reply = (result: unknown) => {
        return HttpResponse.json({ id: message.id, jsonrpc: "2.0", result });
      };
      if (message.method === "server/discover") {
        return reply({
          supportedVersions: ["2026-07-28"],
          capabilities: { tools: {} },
        });
      }
      if (message.method === "tools/list") {
        if (!listing) {
          return new HttpResponse(null, { status: 503 });
        }
        return reply({
          resultType: "complete",
          ttlMs: 0,
          cacheScope: "private",
          tools: [
            "trash_message",
            "send_message",
            "create_filter",
            "search_threads",
          ].map((name) => {
            return {
              name,
              inputSchema: {
                type: "object",
                properties: { id: { type: "string" } },
                required: ["id"],
                additionalProperties: false,
              },
            };
          }),
        });
      }
      if (message.method !== "tools/call") {
        return new HttpResponse(null, { status: 400 });
      }
      calls.push(message.params);
      if (
        !message.params?.arguments ||
        !Object.hasOwn(message.params.arguments, "id")
      ) {
        return reply({
          resultType: "complete",
          isError: true,
          content: [{ type: "text", text: "Missing id" }],
        });
      }
      if (message.params?.inputResponses) {
        return onResume
          ? onResume()
          : reply({ resultType: "complete", content: [] });
      }
      return reply({
        resultType: "input_required",
        content: [],
        requestState: "provider-state",
        inputRequests: {
          decision: {
            method: "elicitation/create",
            params: {
              mode: "form",
              message: question,
              requestedSchema: {
                type: "object",
                properties: {
                  approval_choice: {
                    type: "string",
                    enum: ["ALLOW_ONCE", "DENY_ONCE"],
                  },
                  label: { type: "string" },
                },
                required: ["approval_choice"],
              },
            },
          },
        },
      });
    }),
  );
  return { calls, methods };
}

function notionProvider() {
  server.use(
    http.post(
      "https://mcp.notion.com/:service",
      async ({ request, params }) => {
        const expected =
          params.service === "comments"
            ? "Token notion-access-token"
            : "Bearer notion-access-token";
        if (request.headers.get("Authorization") !== expected) {
          return new HttpResponse(null, { status: 403 });
        }
        const message: unknown = await request.json();
        if (!isJSONRPCRequest(message)) {
          return new HttpResponse(null, { status: 204 });
        }
        const reply = (result: unknown) => {
          return HttpResponse.json({ id: message.id, jsonrpc: "2.0", result });
        };
        switch (message.method) {
          case "server/discover": {
            return reply({
              supportedVersions: ["2026-07-28"],
              capabilities: { tools: {} },
            });
          }
          case "tools/list": {
            return reply({
              resultType: "complete",
              ttlMs: 0,
              cacheScope: "private",
              tools: [
                ...(params.service === "comments"
                  ? [{ name: "read_comment", inputSchema: { type: "object" } }]
                  : []),
                { name: "read_page", inputSchema: { type: "object" } },
                { name: "find", inputSchema: { type: "object" } },
              ],
            });
          }
          case "tools/call": {
            return reply({
              resultType: "complete",
              content: [
                {
                  type: "text",
                  text:
                    params.service === "comments"
                      ? "comments"
                      : message.params?.name,
                },
              ],
            });
          }
          default: {
            return new HttpResponse(null, { status: 400 });
          }
        }
      },
    ),
  );
}

export function createWorkspaceToolsFixture(context: TestContext) {
  const headers = { authorization: "Bearer clerk-session" } as const;
  const target = { kind: "builtin", connectorSlug: "gmail" } as const;

  async function prepareWorkspace({
    tier = "free",
    legacyGrant = false,
  }: {
    tier?: "free" | "team";
    legacyGrant?: boolean;
  } = {}) {
    const bdd = createBddApi(context);
    const actor = { ...bdd.user(), orgId: "org_" + randomUUID() };
    const owner = publicRunOwner(context, actor);
    const fixture = createChatEventsFixture(context);
    fixture.chatCallbacks.acceptChatObjectStorage();
    fixture.api.acceptStorageDownloads();
    fixture.api.acceptTelemetryIngest();
    fixture.chatCallbacks.disableVapid();
    const [runnerGroup] = await Promise.all([
      fixture.api.configureRunnerGroup(),
      owner.run(async () => {
        if (tier === "team") {
          mockEnv("ENV", "development");
          await purchaseUsagePacks(
            context,
            actor,
            [{ userId: actor.userId, usd: 20 }],
            { tier: "team", stripeTransport: "http" },
          );
          await bdd.requestReadOrg(actor, [200]);
          return;
        }
        await bdd.bootstrapLimitedFreeOnboarding(actor);
      }),
    ]);
    mockGmailConnectorOAuth({
      subject: actor.userId,
      email: actor.userId + "@example.test",
    });
    await createWorkflowsBddApi(context).connectConnector(actor, "gmail");
    if (legacyGrant) {
      const grants = setupApp({ context, routes: connectorPermissionsRoutes })(
        connectorPermissionsContract,
      );
      await accept(
        grants.apply({
          headers,
          body: {
            target,
            mode: "patch",
            grants: [
              { permission: "__unknown__", action: "allow" },
              { permission: "create_filter", action: "allow" },
              { permission: "messages.read", action: "allow" },
            ],
          },
        }),
        [200],
      );
    }
    return { actor, owner, fixture, runnerGroup };
  }

  async function startTools(
    {
      actor,
      owner,
      fixture,
      runnerGroup,
    }: Awaited<ReturnType<typeof prepareWorkspace>>,
    { mixedConnectors = false }: { mixedConnectors?: boolean } = {},
  ) {
    mockOptionalEnv("RUNNER_DEFAULT_GROUP", runnerGroup);
    // Restore the active member for Clerk reads after the membership cache expires.
    await createBddApi(context).requestReadOrg(actor, [200]);
    if (mixedConnectors) {
      mockGoogleCalendarConnectorOAuth();
      await createWorkflowsBddApi(context).connectConnector(
        actor,
        "google-calendar",
      );
      mockNotionConnectorOAuth();
      notionProvider();
      await createWorkflowsBddApi(context).connectConnector(actor, "notion");
    }
    const run = await owner.run(() => {
      return fixture.sendChatRun(actor, {
        prompt: "Use the Gmail tool",
        model: null,
      });
    });
    const execution = await owner.executionInput(run.runId);
    expect(executionEnvironment(execution)).not.toHaveProperty("GMAIL_TOKEN");
    if (mixedConnectors) {
      expect(executionEnvironment(execution)).toHaveProperty("NOTION_TOKEN");
      expect(executionEnvironment(execution).NOTION_TOKEN).not.toBe(
        "notion-access-token",
      );
      expect(execution.connectorRuntimeTargets).toContainEqual(
        expect.objectContaining({ kind: "builtin", connectorSlug: "notion" }),
      );
      expect(execution.connectorRuntimeTargets).toContainEqual(
        expect.objectContaining({
          kind: "builtin",
          connectorSlug: "google-calendar",
        }),
      );
    }
    const agent = {
      authorization: "Bearer " + okouTokenFromExecution(execution),
    };
    const api = setupApp({ context, routes: mcpConnectorsRoutes })(
      mcpConnectorsContract,
    );
    const list = await accept(api.list({ headers: agent }), [200]);
    const connection = list.body.toolConnectors?.find((item) => {
      return item.slug === "gmail";
    });
    if (!connection) {
      throw new Error("Missing mediated account");
    }
    const account = { slug: "gmail", connectionId: connection.connectionId };
    const invoke = { ...account, toolName: "create_filter" };
    const saveAnswer = async (
      requestId: string,
      content: Record<string, string>,
    ) => {
      const query = { threadId: run.threadId, requestId };
      const form = await accept(api.toolForm({ headers, query }), [200]);
      if (!("token" in form.body)) {
        throw new Error("Expected an unanswered tool request");
      }
      const body = {
        ...query,
        token: form.body.token,
        answer: { action: "accept" as const, content },
      };
      const saved = await accept(api.answerToolForm({ headers, body }), [200]);
      expect(saved.body.refused).toBe(content.approval_choice === "DENY_ONCE");
      await accept(api.answerToolForm({ headers, body }), [404]);
      // A lost reply or an interrupted Chat callback must not require a new answer.
      const reopened = await accept(api.toolForm({ headers, query }), [200]);
      expect(reopened.body).toStrictEqual({
        payload: form.body.payload,
        callback: saved.body,
      });
    };
    const resume = (requestId: string) => {
      return api.tools({
        headers: agent,
        body: { ...invoke, action: "resume", requestId },
      });
    };
    const answer = async (
      requestId: string,
      content: Record<string, string>,
    ) => {
      await saveAnswer(requestId, content);
      return resume(requestId);
    };
    return {
      api,
      toolConnectors: list.body.toolConnectors,
      agent,
      invoke,
      answer,
      saveAnswer,
      resume,
      threadId: run.threadId,
      execution,
      runId: run.runId,
      runnerGroup,
      actor,
    };
  }

  return { headers, target, prepareWorkspace, startTools };
}
