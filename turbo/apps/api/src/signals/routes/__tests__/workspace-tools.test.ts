import { randomUUID } from "node:crypto";
import { http, HttpResponse } from "msw";
import { isJSONRPCRequest } from "@modelcontextprotocol/client";
import { runnersConnectorRuntimeSyncContract } from "@okouai/api-contracts/contracts/runners";
import { runnersRoutes } from "../runners";
import { env, mockEnv } from "../../../lib/env";
import { orgContract } from "@okouai/api-contracts/contracts/org-routes";
import { orgReadRoutes } from "../org-read";
import { purchaseUsagePacks } from "./helpers/public-usage-pack-checkout";
import { createFirewallApi, secretTemplate } from "./helpers/api-bdd-firewall";
import { MCP_ELICITATION_MAX_INVOCATION_BYTES } from "@okouai/api-contracts/contracts/mcp-elicitation-schemas";
import { MCP_ELICITATION_MAX_MESSAGE_LENGTH } from "@okouai/api-contracts/validators/mcp-elicitation";
import { mcpConnectorsContract } from "@okouai/api-contracts/contracts/mcp-connectors";
import { runConnectorAccountsContract } from "@okouai/api-contracts/contracts/run-connector-accounts";
import { runConnectorAccountRoutes } from "../run-connector-accounts";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { server } from "../../../mocks/server";
import { mcpConnectorsRoutes } from "../mcp-connectors";
import {
  createChatEventsFixture,
  executionEnvironment,
  okouTokenFromExecution,
} from "./helpers/chat-events-fixture";
import { mockNow, now } from "../../../lib/time";
import { publicRunOwner } from "./helpers/public-run-owner";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { describe, it, expect } from "vitest";
import { connectorPermissionsContract } from "@okouai/api-contracts/contracts/connector-permissions";
import { connectorCatalogContract } from "@okouai/api-contracts/contracts/connector-catalog";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { connectorCatalogRoutes } from "../connector-catalog";
import { connectorPermissionsRoutes } from "../connector-permissions";
import { createBddApi } from "./helpers/api-bdd";
import { mockGmailConnectorOAuth } from "./helpers/api-bdd-connectors";
import { createWorkflowsBddApi } from "./helpers/api-bdd-workflows";
import { createRouteMocks } from "./helpers/route-test";
import { workspaceCatalog } from "./helpers/workspace-catalog";

const context = testContext();
const headers = { authorization: "Bearer clerk-session" } as const;
const target = { kind: "builtin", connectorSlug: "gmail" } as const;

describe("Workspace catalog rollout", () => {
  it("retains HTTP until activation, fences stale settings and never rolls a tool grant back to HTTP", async () => {
    const grants = (
      await setupApp({
        context,
        routes: connectorPermissionsRoutes,
        isolatePg: true,
      })
    )(connectorPermissionsContract);
    const actor = {
      ...createBddApi(context).user(),
      orgId: "org_" + randomUUID(),
    };
    mockGmailConnectorOAuth();
    await createWorkflowsBddApi(context).connectConnector(actor, "gmail");
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      actor.orgRole,
    );
    const second = { ...createBddApi(context).user(), orgId: actor.orgId };
    mockGmailConnectorOAuth({ subject: "other", email: "other@example.test" });
    await createWorkflowsBddApi(context).connectConnector(second, "gmail");
    const sessions = createRouteMocks(context).clerk;
    sessions.session(actor.userId, actor.orgId, actor.orgRole);
    const setup = workspaceCatalog(context);
    const catalog = setupApp({ context, routes: connectorCatalogRoutes })(
      connectorCatalogContract,
    );
    const read = async () => {
      return (await accept(grants.get({ headers, query: target }), [200])).body;
    };
    const before = await setup.group(actor);
    expect((await setup.sync()).body).toMatchObject({ outcome: "accepted" });
    setup.stagedBytes(true);
    await accept(setup.transition("stage"), [409]);
    expect((await read()).toolRevision).toBeUndefined();
    setup.stagedBytes(false);
    await accept(setup.transition("stage"), [200]);
    expect((await read()).toolRevision).toBeUndefined();
    await accept(setup.transition("promote"), [200]);
    expect((await read()).toolRevision).toBeUndefined();
    await accept(setup.transition("rollback"), [200]);
    await accept(setup.transition("promote"), [200]);
    await accept(
      setup.transition("activate", { ...before, binding: "0".repeat(64) }),
      [409],
    );
    await accept(setup.transition("activate", before), [200]);
    await expect(setup.group(actor)).resolves.toStrictEqual(before);
    sessions.session(second.userId, second.orgId, second.orgRole);
    expect((await read()).toolRevision).toBeUndefined();
    sessions.session(actor.userId, actor.orgId, actor.orgRole);
    const detail = await accept(
      catalog.permissions({ headers, params: { connectorSlug: "gmail" } }),
      [200],
    );
    const status = await accept(
      catalog.get({ headers, params: { connectorSlug: "gmail" } }),
      [200],
    );
    expect(status.body.connector.permissionSummary.permissionCount).toBe(2);
    expect(detail.body.permissions.categories).toStrictEqual({
      categories: { search_threads: "Mail", trash_message: "Other" },
      displayOrder: ["Mail", "Other"],
    });
    const { toolRevision } = await read();
    expect(toolRevision).toBeTruthy();
    expect(detail.body.permissions.toolRevision).toStrictEqual(toolRevision);
    expect(
      detail.body.permissions.permissions
        .map((p) => {
          return p.name;
        })
        .sort(),
    ).toStrictEqual(["search_threads", "trash_message"]);
    const change = {
      target,
      toolRevision,
      mode: "patch" as const,
      grants: [
        {
          permission: "trash_message",
          action: "allow" as const,
          expiresIn: "1h" as const,
        },
      ],
    };
    await accept(
      grants.apply({
        headers,
        body: {
          ...change,
          grants: [{ permission: "not_discovered", action: "allow" }],
        },
      }),
      [400],
    );
    const saved = await accept(grants.apply({ headers, body: change }), [200]);
    expect(saved.body.grants).toMatchObject([
      { permission: "trash_message", action: "allow" },
    ]);
    await accept(grants.apply({ headers, body: change }), [400]);
    await accept(
      grants.apply({ headers, body: { target, mode: "replace", grants: [] } }),
      [400],
    );
    await accept(
      setup.transition("activate", await setup.group(second)),
      [200],
    );
    sessions.session(second.userId, second.orgId, second.orgRole);
    expect((await read()).grants).toStrictEqual([]);
    sessions.session(actor.userId, actor.orgId, actor.orgRole);
    await accept(setup.transition("pause"), [200]);
    await accept(setup.transition("rollback"), [409]);
    await accept(setup.transition("resume"), [200]);
    expect((await read()).grants).toStrictEqual(saved.body.grants);
  });
});

function googleProvider(
  idSchema: { type: string; maxLength?: number } = { type: "string" },
  question = "Allow operation?",
  onResume?: () => Response,
) {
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
                properties: { id: idSchema },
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
                },
                required: ["approval_choice"],
              },
            },
          },
        },
      });
    }),
  );
  return calls;
}

async function startTools({
  tier = "free",
  legacyGrant = false,
}: { tier?: "free" | "team"; legacyGrant?: boolean } = {}) {
  const bdd = createBddApi(context);
  const actor = { ...bdd.user(), orgId: "org_" + randomUUID() };
  const owner = publicRunOwner(context, actor);
  const fixture = createChatEventsFixture(context);
  fixture.chatCallbacks.acceptChatObjectStorage();
  fixture.api.acceptStorageDownloads();
  fixture.api.acceptTelemetryIngest();
  fixture.chatCallbacks.disableVapid();
  await Promise.all([
    fixture.api.configureRunnerGroup(),
    owner.run(async () => {
      if (tier === "team") {
        mockEnv("ENV", "development");
        await purchaseUsagePacks(
          context,
          actor,
          [{ userId: actor.userId, usd: 20 }],
          { tier: "team" },
        );
        await bdd.requestReadOrg(actor, [200]);
        return;
      }
      await bdd.bootstrapLimitedFreeOnboarding(actor);
    }),
  ]);
  mockGmailConnectorOAuth();
  await createWorkflowsBddApi(context).connectConnector(actor, "gmail");
  await updateFeatureSwitchesForUser(context, actor, {
    [FeatureSwitchKey.McpFormElicitation]: true,
  });
  const setup = workspaceCatalog(context);
  expect((await setup.sync()).body.outcome).toBe("accepted");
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
          grants: [{ permission: "__unknown__", action: "allow" }],
        },
      }),
      [200],
    );
  }
  await accept(setup.transition("stage"), [200]);
  await accept(setup.transition("promote"), [200]);
  await accept(setup.transition("activate", await setup.group(actor)), [200]);
  const run = await owner.run(() => {
    return fixture.sendChatRun(actor, {
      prompt: "Use the Gmail tool",
      model: null,
    });
  });
  const execution = await owner.executionInput(run.runId);
  expect(executionEnvironment(execution)).not.toHaveProperty("GMAIL_TOKEN");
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
  const answer = async (requestId: string, content: Record<string, string>) => {
    await saveAnswer(requestId, content);
    return resume(requestId);
  };
  return {
    api,
    agent,
    account,
    invoke,
    answer,
    saveAnswer,
    resume,
    threadId: run.threadId,
    execution,
    runId: run.runId,
    setup,
    actor,
  };
}

test("rejects an invocation too large to retain before sending the allowed call", async () => {
  await setupApp({ context, routes: mcpConnectorsRoutes, isolatePg: true });
  const calls = googleProvider();
  const { api, agent, invoke } = await startTools();
  const body = {
    ...invoke,
    action: "call" as const,
    toolName: "search_threads",
    arguments: { id: "x".repeat(MCP_ELICITATION_MAX_INVOCATION_BYTES - 512) },
  };
  expect(Buffer.byteLength(JSON.stringify(body))).toBeLessThan(
    MCP_ELICITATION_MAX_INVOCATION_BYTES,
  );
  await accept(api.tools({ headers: agent, body }), [400]);
  expect(calls).toHaveLength(0);
  const budget = MCP_ELICITATION_MAX_INVOCATION_BYTES / 2;
  const id = "x".repeat(budget - Buffer.byteLength(JSON.stringify({ id: "" })));
  const atLimit = await accept(
    api.tools({
      headers: agent,
      body: { ...body, arguments: { id } },
    }),
    [200],
  );
  expect(atLimit.body.kind).toBe("approval");
  expect(calls).toHaveLength(1);
});

test("keeps a full length Google question separate from the account and tool label", async () => {
  await setupApp({ context, routes: mcpConnectorsRoutes, isolatePg: true });
  const question = "x".repeat(MCP_ELICITATION_MAX_MESSAGE_LENGTH);
  googleProvider({ type: "string" }, question);
  const { api, agent, invoke, threadId } = await startTools();
  const { body } = await accept(
    api.tools({
      headers: agent,
      body: {
        ...invoke,
        action: "call",
        toolName: "search_threads",
        arguments: { id: "small" },
      },
    }),
    [200],
  );
  if (body.kind !== "approval") {
    throw new Error("Expected Google confirmation");
  }
  const form = await accept(
    api.toolForm({ headers, query: { threadId, requestId: body.requestId } }),
    [200],
  );
  expect(form.body.payload).toMatchObject({
    message: question,
    toolContext: expect.stringContaining("gmail · search_threads · "),
  });
});

test("consumes each member and Google approval once, including concurrent callbacks", async () => {
  const grants = (
    await setupApp({
      context,
      routes: connectorPermissionsRoutes,
      isolatePg: true,
    })
  )(connectorPermissionsContract);
  const calls = googleProvider();
  const { api, agent, invoke, answer, saveAnswer, resume, threadId } =
    await startTools();
  const call = {
    ...invoke,
    action: "call" as const,
    arguments: { id: "original" },
  };
  await accept(
    api.tools({ headers: agent, body: { ...call, toolName: "send_message" } }),
    [404],
  );
  await accept(
    api.tools({ headers: agent, body: { ...call, arguments: {} } }),
    [400],
  );
  const local = await accept(api.tools({ headers: agent, body: call }), [200]);
  expect(calls).toHaveLength(0);
  expect(local.body).toMatchObject({ kind: "approval", source: "okou" });
  if (local.body.kind !== "approval") {
    throw new Error("Expected member authorization");
  }
  const query = { threadId, requestId: local.body.requestId };
  await accept(api.toolForm({ headers: agent, query }), [403]);
  await accept(
    api.toolForm({ headers, query: { ...query, threadId: randomUUID() } }),
    [404],
  );
  await accept(
    api.tools({
      headers: agent,
      body: { ...invoke, action: "resume", requestId: query.requestId },
    }),
    [409],
  );
  expect(calls).toHaveLength(0);
  const provider = await accept(
    answer(local.body.requestId, { duration: "1h" }),
    [200],
  );
  expect(provider.body).toMatchObject({ kind: "approval", source: "provider" });
  await accept(api.toolForm({ headers, query }), [404]);
  await accept(resume(local.body.requestId), [409]);
  if (provider.body.kind !== "approval") {
    throw new Error("Expected Google confirmation");
  }
  expect(
    (
      await accept(
        answer(provider.body.requestId, { approval_choice: "DENY_ONCE" }),
        [200],
      )
    ).body.kind,
  ).toBe("refused");
  expect(calls).toHaveLength(1);
  await accept(resume(provider.body.requestId), [409]);
  const next = await accept(api.tools({ headers: agent, body: call }), [200]);
  if (next.body.kind !== "approval" || next.body.source !== "provider") {
    throw new Error("Expected Google confirmation");
  }
  const { requestId } = next.body;
  await saveAnswer(requestId, { approval_choice: "ALLOW_ONCE" });
  await accept(
    api.tools({
      headers: agent,
      body: {
        ...invoke,
        toolName: "search_threads",
        action: "resume",
        requestId,
      },
    }),
    [409],
  );
  const results = await Promise.all([resume(requestId), resume(requestId)]);
  expect(results).toContainEqual(
    expect.objectContaining({
      status: 200,
      body: { kind: "completed", result: expect.anything() },
    }),
  );
  expect(results).toContainEqual(expect.objectContaining({ status: 409 }));
  await accept(
    api.toolForm({ headers, query: { threadId, requestId } }),
    [404],
  );
  expect(calls).toHaveLength(3);
  expect(calls[2]).toMatchObject({
    arguments: call.arguments,
    requestState: "provider-state",
  });
  const { body } = await accept(grants.get({ headers, query: target }), [200]);
  expect(body.grants).toMatchObject([
    { permission: "create_filter", action: "allow" },
  ]);
  const saved = await accept(
    grants.apply({
      headers,
      body: {
        target,
        mode: "replace",
        toolRevision: body.toolRevision,
        grants: [],
      },
    }),
    [200],
  );
  const denied = [
    { permission: "create_filter", action: "deny", expiresAt: null },
  ];
  expect(saved.body.grants).toStrictEqual(denied);
  const grantedAgain = await accept(
    grants.apply({
      headers,
      body: {
        target,
        mode: "patch",
        toolRevision: saved.body.toolRevision,
        grants: [
          { permission: "create_filter", action: "allow", expiresIn: "7d" },
        ],
      },
    }),
    [200],
  );
  const deadline = grantedAgain.body.grants[0]?.expiresAt;
  if (!deadline) {
    throw new Error("Expected a grant deadline");
  }
  mockNow(Date.parse(deadline) - 1);
  expect(
    (await accept(grants.get({ headers, query: target }), [200])).body.grants,
  ).toStrictEqual(grantedAgain.body.grants);
  mockNow(Date.parse(deadline));
  expect(
    (await accept(grants.get({ headers, query: target }), [200])).body.grants,
  ).toStrictEqual(denied);
});

test("does not repeat an approved write after Google loses the response", async () => {
  await setupApp({ context, routes: mcpConnectorsRoutes, isolatePg: true });
  const calls = googleProvider(undefined, undefined, () => {
    return HttpResponse.error();
  });
  const { api, agent, invoke, answer, resume } = await startTools();
  const local = await accept(
    api.tools({
      headers: agent,
      body: { ...invoke, action: "call", arguments: { id: "lost" } },
    }),
    [200],
  );
  if (local.body.kind !== "approval") {
    throw new Error("Expected member approval");
  }
  const provider = await accept(
    answer(local.body.requestId, { duration: "1h" }),
    [200],
  );
  if (
    provider.body.kind !== "approval" ||
    provider.body.source !== "provider"
  ) {
    throw new Error("Expected Google approval");
  }
  const lost = await accept(
    answer(provider.body.requestId, { approval_choice: "ALLOW_ONCE" }),
    [503],
  );
  expect(lost.body.error.message).toContain("outcome unknown");
  await accept(resume(provider.body.requestId), [409]);
  expect(calls).toHaveLength(2);
});

test("renews an existing credential, rejects a stale grant callback and disables dispatch while paused", async () => {
  const grants = (
    await setupApp({
      context,
      routes: connectorPermissionsRoutes,
      isolatePg: true,
    })
  )(connectorPermissionsContract);
  const calls = googleProvider();
  const { api, agent, invoke, answer, setup, actor, execution, runId } =
    await startTools();
  expect(execution.connectorRuntimeTargets).not.toContainEqual(
    expect.objectContaining(target),
  );
  expect(execution.networkPolicies?.gmail).toBeUndefined();
  const sync = setupApp({ context, routes: runnersRoutes })(
    runnersConnectorRuntimeSyncContract,
  );
  const stale = await accept(
    sync.sync({
      headers: {
        authorization: "Bearer vm0_official_" + env("OFFICIAL_RUNNER_SECRET"),
      },
      params: { runId },
      body: { targets: [{ ...target, sourceId: invoke.connectionId }] },
    }),
    [200],
  );
  expect(stale.body.results).toMatchObject([{ target, state: "absent" }]);
  await createFirewallApi(context).requestFirewallAuth(
    { authorization: "Bearer " + execution.firewallToken },
    {
      authHeaders: { Authorization: "Bearer " + secretTemplate("GMAIL_TOKEN") },
      secretConnectorMap: { GMAIL_TOKEN: "gmail" },
      secretConnectorMetadataMap: {
        GMAIL_TOKEN: { sourceType: "connector", sourceId: invoke.connectionId },
      },
    },
    [424],
  );
  const group = await setup.group(actor);
  const refreshes: string[] = [];
  server.use(
    http.post("https://oauth2.googleapis.com/token", async ({ request }) => {
      const fields = new URLSearchParams(await request.text());
      refreshes.push(fields.get("refresh_token") ?? "");
      return HttpResponse.json({
        access_token: "gmail-access-token",
        token_type: "Bearer",
        scope: "https://www.googleapis.com/auth/gmail.modify",
        expires_in: 3600,
      });
    }),
  );
  mockNow(now() + 3_580_000);
  const call = {
    ...invoke,
    action: "call" as const,
    arguments: { id: "original" },
  };
  const local = await accept(api.tools({ headers: agent, body: call }), [200]);
  if (local.body.kind !== "approval") {
    throw new Error("Expected local approval");
  }
  expect(refreshes).toStrictEqual(["gmail-refresh-token"]);
  await expect(setup.group(actor)).resolves.toStrictEqual(group);
  const initial = await accept(grants.get({ headers, query: target }), [200]);
  await accept(
    grants.apply({
      headers,
      body: {
        target,
        mode: "replace",
        toolRevision: initial.body.toolRevision,
        grants: [],
      },
    }),
    [200],
  );
  await accept(answer(local.body.requestId, { duration: "always" }), [409]);
  expect(
    (await accept(grants.get({ headers, query: target }), [200])).body.grants,
  ).toStrictEqual([]);
  await accept(setup.transition("pause"), [200]);
  await accept(api.tools({ headers: agent, body: call }), [404]);
  expect(
    (await accept(api.list({ headers: agent }), [200])).body.toolConnectors ??
      [],
  ).toStrictEqual([]);
  expect(calls).toHaveLength(0);
});

test("requires the organization's recent verification before accepting an Okou grant, while decline stays available", async () => {
  const api = (
    await setupApp({ context, routes: mcpConnectorsRoutes, isolatePg: true })
  )(mcpConnectorsContract);
  const calls = googleProvider();
  const { actor, threadId, invoke, agent } = await startTools({ tier: "team" });
  const result = await accept(
    api.tools({
      headers: agent,
      body: {
        ...invoke,
        action: "call",
        arguments: { id: "review" },
      },
    }),
    [200],
  );
  if (result.body.kind !== "approval") {
    throw new Error("Expected a permission request");
  }
  const query = { threadId, requestId: result.body.requestId };
  const form = await accept(api.toolForm({ headers, query }), [200]);
  if (!("token" in form.body)) {
    throw new Error("Expected an unanswered tool request");
  }
  expect(form.body.source).toBe("okou");
  const org = setupApp({ context, routes: orgReadRoutes })(orgContract);
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    "org:admin",
  );
  await accept(
    org.setReverification({ headers, body: { enabled: true } }),
    [200],
  );
  const body = { ...query, token: form.body.token };
  const blocked = await accept(
    api.answerToolForm({
      headers,
      body: {
        ...body,
        answer: { action: "accept", content: { duration: "always" } },
      },
    }),
    [403],
  );
  expect(blocked.body.error.code).toBe("REVERIFICATION_REQUIRED");
  const declined = await accept(
    api.answerToolForm({
      headers,
      body: { ...body, answer: { action: "decline" } },
    }),
    [200],
  );
  expect(declined.body.refused).toBeTruthy();
  await accept(api.toolForm({ headers: agent, query }), [403]);
  const reopened = await accept(api.toolForm({ headers, query }), [200]);
  expect(reopened.body).toStrictEqual({
    payload: form.body.payload,
    callback: declined.body,
  });
  const resumed = await accept(
    api.tools({
      headers: agent,
      body: { ...invoke, action: "resume", requestId: query.requestId },
    }),
    [200],
  );
  expect(resumed.body.kind).toBe("refused");
  expect(calls).toStrictEqual([]);
});

test("keeps a new tool private to its member and blocks a pending Google confirmation after accounts change", async () => {
  const grants = (
    await setupApp({
      context,
      routes: connectorPermissionsRoutes,
      isolatePg: true,
    })
  )(connectorPermissionsContract);
  const calls = googleProvider();
  const { actor, api, agent, invoke, answer, setup, threadId } =
    await startTools({ legacyGrant: true });
  const call = {
    ...invoke,
    action: "call" as const,
    arguments: { id: "member" },
  };
  const local = await accept(api.tools({ headers: agent, body: call }), [200]);
  if (local.body.kind !== "approval" || local.body.source !== "okou") {
    throw new Error("Expected a member approval");
  }
  const at = now();
  mockNow(at);
  const provider = await accept(
    answer(local.body.requestId, { duration: "24h" }),
    [200],
  );
  if (
    provider.body.kind !== "approval" ||
    provider.body.source !== "provider"
  ) {
    throw new Error("Expected a Google confirmation");
  }
  const permissions = setupApp({ context, routes: connectorCatalogRoutes })(
    connectorCatalogContract,
  );
  const detail = async () => {
    const response = await accept(
      permissions.permissions({ headers, params: { connectorSlug: "gmail" } }),
      [200],
    );
    return response.body.permissions;
  };
  const inventory = setupApp({ context, routes: runConnectorAccountRoutes })(
    runConnectorAccountsContract,
  );
  const readRules = async () => {
    const response = await accept(
      inventory.list({ headers: agent, query: {} }),
      [200],
    );
    return response.body.permissionGrants;
  };
  const saved = await accept(grants.get({ headers, query: target }), [200]);
  expect(saved.body.grants).toStrictEqual([
    {
      permission: invoke.toolName,
      action: "allow",
      expiresAt: new Date(at + 86_400_000).toISOString(),
    },
  ]);
  await expect(readRules()).resolves.toStrictEqual([
    {
      target,
      permission: invoke.toolName,
      action: "allow",
      expiresAt: new Date(at + 86_400_000).toISOString(),
    },
  ]);
  const personal = await detail();
  expect(personal.permissions).toContainEqual(
    expect.objectContaining({ name: invoke.toolName }),
  );
  expect(personal.categories?.categories[invoke.toolName]).toBe("Other");
  const second = { ...createBddApi(context).user(), orgId: actor.orgId };
  const workflows = createWorkflowsBddApi(context);
  mockGmailConnectorOAuth({
    subject: "another-member",
    email: "other@example.test",
  });
  await workflows.connectConnector(second, "gmail");
  await updateFeatureSwitchesForUser(context, second, {
    [FeatureSwitchKey.McpFormElicitation]: true,
  });
  await accept(setup.transition("activate", await setup.group(second)), [200]);
  const sessions = createRouteMocks(context).clerk;
  sessions.session(second.userId, second.orgId, second.orgRole);
  const other = await detail();
  expect(other.permissions).not.toContainEqual(
    expect.objectContaining({ name: invoke.toolName }),
  );
  expect(other.categories?.categories).not.toHaveProperty(invoke.toolName);
  await accept(
    api.toolForm({
      headers,
      query: { threadId, requestId: provider.body.requestId },
    }),
    [404],
  );
  sessions.session(actor.userId, actor.orgId, actor.orgRole);
  const original = await setup.group(actor);
  mockGmailConnectorOAuth({
    subject: "additional",
    email: "additional@example.test",
  });
  await workflows.connectConnector(actor, "gmail");
  await expect(setup.group(actor)).resolves.not.toStrictEqual(original);
  await expect(readRules()).resolves.toStrictEqual([]);
  sessions.session(actor.userId, actor.orgId, actor.orgRole);
  await accept(
    answer(provider.body.requestId, { approval_choice: "ALLOW_ONCE" }),
    [404],
  );
  expect(calls).toHaveLength(1);
});

test("accepts reordered schema fields and rejects a changed schema on provider resume", async () => {
  const api = (
    await setupApp({ context, routes: mcpConnectorsRoutes, isolatePg: true })
  )(mcpConnectorsContract);
  const first = googleProvider({ type: "string", maxLength: 128 });
  const { agent, invoke, answer } = await startTools();
  const local = await accept(
    api.tools({
      headers: agent,
      body: {
        ...invoke,
        action: "call",
        arguments: { id: "stable" },
      },
    }),
    [200],
  );
  if (local.body.kind !== "approval" || local.body.source !== "okou") {
    throw new Error("Expected a member approval");
  }
  expect(first).toHaveLength(0);
  const reordered = googleProvider({ maxLength: 128, type: "string" });
  const provider = await accept(
    answer(local.body.requestId, { duration: "always" }),
    [200],
  );
  if (
    provider.body.kind !== "approval" ||
    provider.body.source !== "provider"
  ) {
    throw new Error("Expected a Google confirmation");
  }
  expect(reordered).toHaveLength(1);
  // The original value still satisfies this schema, but the approved definition changed.
  const changed = googleProvider({ maxLength: 256, type: "string" });
  await accept(
    answer(provider.body.requestId, { approval_choice: "ALLOW_ONCE" }),
    [409],
  );
  expect(changed).toHaveLength(0);
});
