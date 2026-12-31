import { createHmac, randomBytes, randomUUID } from "node:crypto";
import { jwtVerify } from "jose";
import { http, HttpResponse, passthrough } from "msw";
import { channel } from "node:diagnostics_channel";
import { expect, onTestFinished, test } from "vitest";

import { env, mockEnv } from "../lib/env";
import { now } from "../lib/time";
import { server } from "../mocks/server";
import { captureAblyPublications } from "../signals/routes/__tests__/helpers/ably-publications";
import { createBddApi } from "../signals/routes/__tests__/helpers/api-bdd";
import { createWebPushProvider } from "../signals/routes/__tests__/helpers/web-push";
import { createWebhookCallbackApi } from "../signals/routes/__tests__/helpers/api-bdd-webhooks";
import { createChatFilesBddApi } from "../signals/routes/__tests__/helpers/api-bdd-chat-files";
import { createChatEventsFixture } from "../signals/routes/__tests__/helpers/chat-events-fixture";
import {
  createApnsProvider,
  reconcileIosNotifications,
  registerIosPush,
} from "../signals/routes/__tests__/helpers/ios-push";
import { createRouteMocks } from "../signals/routes/__tests__/helpers/route-test";
import { createRunEstimatesFixture } from "../signals/routes/__tests__/helpers/run-estimates-fixture";
import {
  captureNotificationSummaries,
  OPENROUTER_URL,
  openRouterTextRequest,
  openRouterTextResponse,
} from "../signals/routes/__tests__/helpers/openrouter";
import { createRunCompletionFixture } from "../signals/routes/__tests__/helpers/run-completion-fixture";
import { createDeferredPromise } from "../signals/utils";
import worker from "../worker";
import {
  captureCompletionPushes,
  localHyperdrive,
  workerHost,
} from "./worker-host";
import { testContext } from "./test-context";
import { compileTestWorker } from "../../scripts/worker-test-runtime.mjs";
import { apiTestEnvironment } from "./test-environment";
import type { StorageBindings } from "../lib/request-runtime";
import { createComputerUseBddApi } from "../signals/routes/__tests__/helpers/api-bdd-computer-use";
import { publicPlanLifecycle } from "../signals/routes/__tests__/helpers/public-plan-lifecycle";
import { makeIrohTransport } from "../signals/routes/__tests__/helpers/iroh-host";
import { updateFeatureSwitchesForUser } from "../signals/routes/__tests__/helpers/feature-switches";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { NODE_TUNNEL_V3_CAPABILITY } from "@okouai/api-contracts/contracts/node-tunnel";
import { computerUseSessionHostsContract } from "@okouai/api-contracts/contracts/computer-use";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";

const context = testContext();

test("unprotected approval routes stay absent from the Worker router", async () => {
  const id = randomUUID();
  const host = workerHost();
  for (const [method, path] of [
    ["POST", "/api/browser/authorization-requests"],
    ["GET", `/api/remote-devices/approval-requests/${id}`],
    ["POST", `/api/remote-devices/approval-requests/${id}`],
    ["POST", "/api/run/remote-devices/approval-requests"],
  ] as const) {
    const response = await host.request(path, { method });
    expect(response.status, path).toBe(404);
    await expect(response.json()).resolves.toStrictEqual({
      error: "Not found",
    });
  }
});

const submittedIosHeaders = {
  "content-type": "application/json",
  "x-client-type": "iOS",
  "x-client-version": "0.105.0",
  "x-client-distribution": "app-store",
  authorization: "Bearer clerk-session",
} as const;

test("retired iOS approvals fail without a business database or realtime publication", async () => {
  const missing = new URL(localHyperdrive().connectionString);
  missing.pathname = `/missing_${randomUUID()}`;
  mockEnv("DATABASE_URL", missing.toString());
  const publications = captureAblyPublications(context);
  createRouteMocks(context).clerk.session(
    `user_${randomUUID()}`,
    `org_${randomUUID()}`,
  );
  const host = workerHost();
  const id = randomUUID();
  const target = { kind: "builtin", connectorSlug: "openai" };
  const account = { target, connectionId: id };
  const routes = [
    ["GET", `/api/browser/authorization-requests/${id}`],
    ["POST", `/api/browser/authorization-requests/${id}/apply`, {}],
    ["POST", `/api/connector-account-access/${id}/approve`, { target }],
    ["GET", `/api/computer-use/authorization-requests/${id}`],
    [
      "POST",
      `/api/computer-use/authorization-requests/${id}/apply`,
      { computerUseHostId: id },
    ],
    ["GET", `/api/computer-use/shell/authorizations/${id}`],
    ["POST", `/api/computer-use/shell/authorizations/${id}/approve`, {}],
    ["POST", `/api/computer-use/shell/authorizations/${id}/deny`, {}],
    ["POST", `/api/computer-use/shell/authorizations/${id}/revoke`, {}],
    ["GET", `/api/mcp-connectors/tools/form?requestId=${id}&threadId=${id}`],
    [
      "POST",
      "/api/mcp-connectors/tools/answer",
      {
        requestId: id,
        threadId: id,
        token: id,
        answer: { action: "accept", content: {} },
      },
    ],
    [
      "POST",
      "/api/remote-devices/batch-approval",
      {
        actionId: id,
        threadId: id,
        items: "device",
        callbackPrompt: "Continue",
        expiresIn: "1h",
      },
    ],
    [
      "POST",
      `/api/chat-threads/${id}/remote-connection-approval`,
      { deviceId: id },
    ],
    ["POST", `/api/chat-threads/${id}/connector-account-approval`, account],
    [
      "POST",
      `/api/chat-threads/${id}/member-connector-account-approval`,
      account,
    ],
    ["GET", `/api/ssh/authorizations/${id}`],
    ["POST", `/api/ssh/authorizations/${id}/approve`, {}],
    ["POST", `/api/ssh/authorizations/${id}/revoke`, {}],
    ["GET", `/api/vnc/authorizations/${id}`],
    ["POST", `/api/vnc/authorizations/${id}/approve`, {}],
    ["POST", `/api/vnc/authorizations/${id}/revoke`, {}],
    [
      "POST",
      "/api/wallet/spend/status",
      { threadId: id, approvalUrl: "https://example.invalid/approval" },
    ],
    ["POST", "/api/wallet/connect/status", { state: "a".repeat(43) }],
  ] as const;
  for (const [method, path, body] of routes) {
    const response = await host.request(path, {
      method,
      headers: submittedIosHeaders,
      body: JSON.stringify(body),
    });
    const wallet = path.startsWith("/api/wallet/");
    expect(response.status, path).toBe(wallet ? 403 : 404);
    expect(response.headers.get("cache-control")).toContain("no-store");
    await expect(response.json()).resolves.toStrictEqual({
      error: wallet
        ? { code: "FORBIDDEN", message: "Wallet approval unavailable" }
        : { code: "NOT_FOUND", message: "Approval not found" },
    });
  }
  expect(publications).toStrictEqual([]);
});

test("retired iOS routes still require an organization session and valid inputs", async () => {
  const host = workerHost();
  const path = "/api/wallet/connect/status";
  const request = {
    method: "POST",
    headers: submittedIosHeaders,
    body: JSON.stringify({ state: "a".repeat(43) }),
  };
  const anonymous = await host.request(path, {
    method: "POST",
    body: request.body,
  });
  expect(anonymous.status).toBe(401);
  await anonymous.arrayBuffer();
  const { clerk } = createRouteMocks(context);
  clerk.session(`user_${randomUUID()}`, null);
  const noOrg = await host.request(path, request);
  expect(noOrg.status).toBe(401);
  await noOrg.arrayBuffer();
  clerk.session(`user_${randomUUID()}`, `org_${randomUUID()}`);
  const invalid = await host.request(path, { ...request, body: "{}" });
  expect(invalid.status).toBe(400);
  await invalid.arrayBuffer();
  const form = await host.request("/api/mcp-connectors/tools/form", {
    headers: submittedIosHeaders,
  });
  expect(form.status).toBe(400);
  await form.arrayBuffer();
});

test("worker-lifecycle-001 serves DB-backed foreground writes through response EOF and a subsequent Worker request", async () => {
  const member = {
    userId: `user_${randomUUID()}`,
    orgId: `org_${randomUUID()}`,
  };
  createRouteMocks(context).clerk.session(member.userId, member.orgId);
  const headers = {
    authorization: "Bearer clerk-session",
    "content-type": "application/json",
  };
  const host = workerHost();

  const created = await host.request("/api/chat-threads", {
    method: "POST",
    headers,
    body: JSON.stringify({ title: "Worker foreground", model: null }),
  });
  const createdBody: unknown = await created.json();
  if (
    typeof createdBody !== "object" ||
    createdBody === null ||
    !("id" in createdBody) ||
    typeof createdBody.id !== "string"
  ) {
    throw new Error("Expected the created thread");
  }
  const path = `/api/chat-threads/${createdBody.id}/metadata`;
  const anonymous = workerHost();
  const [metadata, denied] = await Promise.all([
    host.request(path, { headers }),
    anonymous.request(path, {}),
  ]);
  const metadataBody: unknown = await metadata.json();
  await denied.arrayBuffer();
  expect(created.status).toBe(201);
  expect(createdBody).toMatchObject({ title: "Worker foreground" });
  expect(denied.status).toBe(401);
  expect(metadata.status).toBe(200);
  expect(metadataBody).toMatchObject({
    id: createdBody.id,
    title: "Worker foreground",
  });
});

test("worker-lifecycle-011 keeps database checkout failures private on reads and receiver bootstrap", async () => {
  createRouteMocks(context).clerk.session(
    `user_${randomUUID()}`,
    `org_${randomUUID()}`,
  );
  const secret = randomBytes(32).toString("hex");
  mockEnv("WECHAT_GATEWAY_SECRET", secret);
  // Use the local PostgreSQL server with a missing database. The Worker still
  // runs the real pg pool and HTTP handler with an untraced local binding.
  const missing = new URL(localHyperdrive().connectionString);
  missing.pathname = `/missing_${randomUUID()}`;
  mockEnv("DATABASE_URL", missing.toString());
  const host = workerHost();
  const headers = {
    authorization: "Bearer clerk-session",
    "content-type": "application/json",
  };
  const body = JSON.stringify({ connectionId: randomUUID() });
  const timestamp = String(Math.floor(now() / 1000));
  const signature = createHmac("sha256", secret)
    .update(`${timestamp}.${body}`)
    .digest("hex");
  const responses = await Promise.all([
    host.request("/api/auth/me", { headers }),
    host.request(`/api/chat-threads/${randomUUID()}/activity-summary`, {
      method: "POST",
      headers,
      body: JSON.stringify({ runId: randomUUID() }),
    }),
    host.request("/api/internal/wechat/receiver", {
      method: "POST",
      headers: {
        "content-type": "application/json",
        "x-wechat-timestamp": timestamp,
        "x-wechat-signature": signature,
      },
      body,
    }),
  ]);

  for (const response of responses) {
    expect(response.status).toBe(500);
    await expect(response.json()).resolves.toStrictEqual({
      error: "Internal server error",
    });
  }
});

test("admits only the owner's computers with live sessions to the Agent directory with the home list off", async () => {
  const { user: member } = createBddApi(context);
  const owner = { ...member(), orgId: `org_${randomUUID()}` };
  const headers = { authorization: "Bearer clerk-session" };
  const hosts = createComputerUseBddApi(context);
  const register = async (
    user: ReturnType<typeof member>,
    hasLocalAgentSession: boolean,
    installationId = randomUUID(),
  ) => {
    const { connection } = await hosts.startComputerUseHost(user, {
      installationId,
      hasLocalAgentSession,
      supportedCapabilities: [
        NODE_TUNNEL_V3_CAPABILITY,
        "node.v3.presence.v1",
        "node.service.v1",
        "node.resources.v1",
        "node.terminal.v1",
        // Legacy hints must not grant admission to an idle computer.
        ...(hasLocalAgentSession
          ? []
          : ["node.agent.v1", "node.agent.catalog.v1"]),
      ],
      irohTransport: makeIrohTransport(installationId).transport,
    });
    return connection;
  };
  await publicPlanLifecycle(context, owner).update("active");
  const installation = randomUUID();
  const { hostId: active } = await register(owner, true, installation);
  const { hostId: idle } = await register(owner, false);
  const { hostId: other } = await register(member(), true);
  await updateFeatureSwitchesForUser(context, owner, {
    [FeatureSwitchKey.LocalCodingAgents]: false,
  });
  createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
  const build = await compileTestWorker(
    'export { AgentCatalogRelay } from "./src/lib/agent-catalog-relay"; export default {};',
  );
  const database = new URL(env("DATABASE_URL"));
  database.password ||= "postgres";
  const worker = build({
    name: "agent-catalog",
    hyperdrives: { HYPERDRIVE: database.href },
    bindings: {
      ...apiTestEnvironment,
      DATABASE_URL: "postgres://localhost/vm0_test",
    },
    durableObjects: {
      AGENT_CATALOG: { className: "AgentCatalogRelay", useSQLite: true },
    },
  });
  onTestFinished(() => {
    return worker.dispose();
  });
  const agentCatalog = await worker.getDurableObjectNamespace("AGENT_CATALOG");
  const host = workerHost({
    agentCatalog: agentCatalog as unknown as StorageBindings["AGENT_CATALOG"],
  });
  const route = remoteDevicesContract.agentCatalog;
  const subscribe = (connections: string[], server = host) => {
    return server.request(route.path, {
      method: route.method,
      headers: { ...headers, "content-type": "application/json" },
      body: JSON.stringify({ connections }),
    });
  };
  const unavailable = await subscribe([active], workerHost());
  expect(unavailable.status).toBe(503);
  const result = await subscribe([idle, active, other]);
  expect(result.status).toBe(200);
  const body = route.responses[200].parse(await result.json());
  expect(body.connections).toStrictEqual([active]);
  // Miniflare upgrades sockets through its local platform proxy.
  server.use(
    http.get(
      /^http:\/\/127\.0\.0\.1:\d+\/cdn-cgi\/local\/platform-proxy$/u,
      () => {
        return passthrough();
      },
    ),
  );
  const id = agentCatalog.idFromString(
    body.url.slice(body.url.lastIndexOf("/") + 1),
  );
  async function connect(key: string) {
    const response = await agentCatalog
      .get(id)
      .fetch("https://catalog.internal/live", {
        headers: { Upgrade: "websocket", "Sec-WebSocket-Protocol": key },
      });
    const socket = response.webSocket;
    if (!socket) {
      throw new Error("Expected a directory subscription");
    }
    const messages = new ReadableStream<unknown>({
      start(controller) {
        socket.addEventListener("message", ({ data }) => {
          controller.enqueue(JSON.parse(String(data)));
        });
      },
    }).getReader();
    socket.accept();
    return { socket, messages };
  }
  const { socket, messages } = await connect(body.key);
  const offline = { from: active, online: false };
  expect((await messages.read()).value).toMatchObject(offline);
  // A manual retry must settle even when there is no host to reply.
  socket.send(JSON.stringify({ to: active, box: "subscription" }));
  expect((await messages.read()).value).toMatchObject(offline);
  const rejected = await subscribe([idle, other]);
  expect(rejected.status).toBe(400);

  // The already-open Home page must receive the new registration without
  // requesting another viewer ticket or refreshing the device list.
  const access = computerUseSessionHostsContract.v3Access;
  const requestCatalog = (endpointId: string) => {
    return host.request(access.path.replace(":hostId", active), {
      method: access.method,
      headers: { ...headers, "content-type": "application/json" },
      body: JSON.stringify({ endpointId, catalog: true }),
    });
  };
  const { endpointId: originalEndpoint } = await register(
    owner,
    true,
    installation,
  );
  const original = await requestCatalog(originalEndpoint);
  expect(original.status).toBe(200);
  const oldLease = access.responses[200].parse(await original.json()).catalog;
  if (!oldLease) {
    throw new Error("Expected a host ticket before restart");
  }
  const restarted = await register(owner, true, installation);
  expect((await requestCatalog(originalEndpoint)).status).toBe(409);
  const grant = await requestCatalog(restarted.endpointId);
  expect(grant.status).toBe(200);
  const { catalog } = access.responses[200].parse(await grant.json());
  if (!catalog) {
    throw new Error("Expected a host ticket");
  }
  const computer = await connect(catalog.key);
  const late = await agentCatalog
    .get(id)
    .fetch("https://catalog.internal/live", {
      headers: { Upgrade: "websocket", "Sec-WebSocket-Protocol": oldLease.key },
    });
  expect(late.status).toBe(409);
  expect((await messages.read()).value).toMatchObject({
    from: active,
    online: true,
  });
  socket.send(JSON.stringify({ to: active, box: "subscribe" }));
  const request = (await computer.messages.read()).value;
  if (!request || typeof request !== "object" || !("from" in request)) {
    throw new Error("Expected a viewer subscription");
  }
  computer.socket.send(
    JSON.stringify({ to: request.from, box: "new snapshot" }),
  );
  expect((await messages.read()).value).toMatchObject({
    from: active,
    box: "new snapshot",
  });
  computer.socket.close(1000);
  socket.close(1000);
});

test("the API Worker signs badge pushes through its private APNs binding and retains the device after unverified failures", async () => {
  const apns = createApnsProvider(context);
  const directRequests: string[] = [];
  server.use(
    http.all("https://api.push.apple.com/*", ({ request }) => {
      directRequests.push(request.method);
      return HttpResponse.error();
    }),
  );
  captureAblyPublications(context);
  const orgId = `org_${randomUUID()}`;
  const actor = createBddApi(context).user({ orgId });
  const thread = await createChatFilesBddApi(context).createThread(actor, {
    title: "Worker badge delivery",
    model: null,
  });
  const deviceToken = randomBytes(32).toString("hex");
  await registerIosPush(
    context,
    { userId: actor.userId, orgId },
    { deviceToken },
  );

  const bound = workerHost({ apnsProvider: apns.handler });
  async function changeArchive(action: "archive" | "unarchive", host = bound) {
    const response = await host.request(
      `/api/chat-threads/${thread.id}/${action}`,
      {
        method: "POST",
        headers: { authorization: "Bearer clerk-session" },
      },
    );
    expect(response.status).toBe(204);
    // The badge attempt is observable at response time, before any host drain.
  }

  // A missing binding must never fall back to a device URL in the API Worker.
  await changeArchive("archive", workerHost());
  expect(directRequests).toStrictEqual([]);
  expect(apns.requests).toHaveLength(0);

  // The same rejection is authoritative only inside Apple's response budget.
  apns.responses.push(
    {
      status: 410,
      body: JSON.stringify({ reason: "Unregistered" }).padEnd(4097),
    },
    {
      status: 307,
      location: `https://api.push.apple.com/3/device/${"00".repeat(32)}`,
    },
    { status: 200 },
    { status: 410, reason: "Unregistered" },
  );
  await changeArchive("unarchive");
  expect(apns.requests).toHaveLength(1);
  await changeArchive("archive");
  expect(apns.requests).toHaveLength(2);
  await changeArchive("unarchive");
  expect(apns.requests).toHaveLength(3);
  await changeArchive("archive");
  expect(apns.requests).toHaveLength(4);
  for (const { path, headers, payload } of apns.requests) {
    expect(path).toBe(`/3/device/${deviceToken}`);
    expect(JSON.stringify(headers)).not.toContain(deviceToken);
    expect(headers["apns-topic"]).toBe("ai.okou.ios");
    expect(payload).toStrictEqual({ aps: { badge: 0 } });
    expect(headers.authorization).toMatch(/^bearer /u);
    const token = headers.authorization?.replace(/^bearer /u, "") ?? "";
    const { protectedHeader } = await jwtVerify(token, apns.publicKey, {
      algorithms: ["ES256"],
      issuer: "TESTTEAM01",
    });
    expect(protectedHeader.kid).toBe(apns.keyId);
  }
  await changeArchive("unarchive");
  expect(apns.requests).toHaveLength(4);
  expect(directRequests).toStrictEqual([]);
});

// Chat delivery invalidates indicators.
function captureTerminalSignals(onDelivery?: () => Promise<void>) {
  const signals: string[] = [];
  captureAblyPublications(context, {
    onPublish({ name }) {
      if (name === "chatIndicatorsChanged") {
        signals.push(name);
        return onDelivery?.();
      }
    },
  });
  return signals;
}

test("a Web send reaches the Runner before responding and a retry cannot launch it twice", async () => {
  const fixture = createChatEventsFixture(context);
  const { actor } = await fixture.entitledNativeChatActor();
  const thread = await fixture.chat.createThread(actor, {
    title: "Direct Web launch",
    model: "claude-fable-5-1",
  });
  const clientEventId = randomUUID();
  const prompt = "Launch from the HTTP request";
  const body = JSON.stringify({
    threadId: thread.id,
    clientEventId,
    prompt,
    hasTextContent: true,
    userMessage: { version: 1, parts: [{ type: "text", text: prompt }] },
  });
  async function send() {
    const host = workerHost();
    const response = await host.request("/api/chat/events", {
      method: "POST",
      headers: {
        authorization: "Bearer clerk-session",
        "content-type": "application/json",
      },
      body,
    });
    expect(response.status).toBe(201);
    await expect(response.json()).resolves.toMatchObject({
      threadId: thread.id,
    });
  }

  await send();
  const { events } = await fixture.chat.listThreadEvents(actor, thread.id);
  const claimed = events.filter((event) => {
    return (
      event.eventType === "input.prompt" &&
      event.revokesEventId === clientEventId
    );
  });
  expect(claimed).toHaveLength(1);
  const runId = claimed[0]?.runId;
  if (!runId) {
    throw new Error("Expected the committed Web input to launch");
  }
  const { execution, sandboxHeaders } = await fixture.runExecution(runId);
  expect(execution.prompt).toContain(prompt);
  await send();
  const repeated = await fixture.chat.listThreadEvents(actor, thread.id);
  expect(
    repeated.events.filter((event) => {
      return event.revokesEventId === clientEventId;
    }),
  ).toStrictEqual(claimed);
  await fixture.completeChatRunOk(runId, sandboxHeaders);
});

async function sendForChatTail(prompt: string) {
  const { fixture, autoActor, enableEstimates, readEstimates } =
    createRunEstimatesFixture(context);
  const actor = await autoActor();
  await enableEstimates(actor);
  const thread = await fixture.chat.createThread(actor, { model: null });
  const messages: unknown[] = [];
  const launches = channel("okou.chat.launch.v1");
  const capture = (message: unknown) => {
    messages.push(message);
  };
  launches.subscribe(capture);
  onTestFinished(() => {
    launches.unsubscribe(capture);
  });
  const calls: string[] = [];
  server.use(
    http.post(OPENROUTER_URL, async ({ request }) => {
      const parsed = openRouterTextRequest(await request.json());
      if (parsed.response_format) {
        calls.push("estimate");
        return openRouterTextResponse(JSON.stringify({ kind: "report" }));
      }
      if (parsed.messages[0]?.content.includes("short notification sentence")) {
        calls.push("notification");
        return openRouterTextResponse("Report ready");
      }
      calls.push("title");
      return openRouterTextResponse("Quarterly review");
    }),
  );
  const host = workerHost();
  const clientEventId = randomUUID();
  const response = await host.request("/api/chat/events", {
    method: "POST",
    headers: {
      ...fixture.sessionHeaders(actor),
      "content-type": "application/json",
    },
    body: JSON.stringify({
      threadId: thread.id,
      clientEventId,
      prompt,
      hasTextContent: true,
      userMessage: { version: 1, parts: [{ type: "text", text: prompt }] },
    }),
  });
  expect(response.status).toBe(201);
  await expect(response.json()).resolves.toMatchObject({ threadId: thread.id });
  const { events } = await fixture.chat.listThreadEvents(actor, thread.id);
  const runId = events.find((event) => {
    return (
      event.eventType === "input.prompt" &&
      event.revokesEventId === clientEventId
    );
  })?.runId;
  if (!runId) {
    throw new Error("Expected a launched prompt");
  }
  expect(messages).toStrictEqual([runId]);
  expect(calls).toStrictEqual([]);
  const event = {
    timestamp: now(),
    channel: "okou.chat.launch.v1",
    message: runId,
  };
  const trace = {
    scriptName: "api-test",
    diagnosticsChannelEvents: [event, event],
  };
  return {
    calls,
    runId,
    async unrelated() {
      await host.tail([
        { ...trace, scriptName: "other" },
        {
          ...trace,
          diagnosticsChannelEvents: [
            { ...event, channel: "other" },
            { ...event, message: "invalid" },
          ],
        },
      ]);
    },
    deliver() {
      return host.tail([trace]);
    },
    async complete() {
      const { sandboxHeaders } = await fixture.runExecution(runId);
      fixture.chatCallbacks.mockChatOutputEvents([
        {
          type: "assistant",
          sequenceNumber: 0,
          message: {
            content: [{ type: "text", text: "Quarterly report attached" }],
          },
        },
      ]);
      await fixture.completeChatRunOk(runId, sandboxHeaders);
    },
    rename() {
      return fixture.chat.renameThread(actor, thread.id, "My title");
    },
    readThread() {
      return fixture.readThreadProjection(actor, thread.id);
    },
    readEstimates() {
      return readEstimates(actor, thread.id, [runId]);
    },
  };
}

test("chat tail generates the title and Auto estimate only after the Web response, once across deliveries", async () => {
  const run = await sendForChatTail("Write a quarterly sales report");
  await run.unrelated();
  expect(run.calls).toStrictEqual([]);
  await Promise.all([run.deliver(), run.deliver()]);
  await run.deliver();
  expect(run.calls.toSorted()).toStrictEqual(["estimate", "title"]);
  await expect(run.readThread()).resolves.toMatchObject({
    title: "Quarterly review",
  });
  await expect(run.readEstimates()).resolves.toMatchObject({
    status: 200,
    body: { runs: [{ runId: run.runId, kind: "report" }] },
  });
});

test("chat tail respects a manual rename before delivery and a Unicode estimate boundary", async () => {
  const run = await sendForChatTail("a".repeat(3999) + "🌟");
  await run.rename();
  await run.deliver();
  expect(run.calls).toStrictEqual(["estimate"]);
  await expect(run.readThread()).resolves.toMatchObject({ title: "My title" });
});

test("the Auto estimate tail leaves a short prompt's title for completion", async () => {
  const run = await sendForChatTail("Write a report");
  await run.deliver();
  await expect(run.readThread()).resolves.toMatchObject({
    title: "Write a report",
  });
  expect(run.calls).toStrictEqual(["estimate"]);
  await run.complete();
  await run.deliver();
  await expect(run.readThread()).resolves.toMatchObject({
    title: "Quarterly review",
  });
  expect(run.calls.toSorted()).toStrictEqual(["estimate", "title"]);
});

test("a rejected Runner cancellation fails the request without rolling back the cancellation", async () => {
  const { setupNativeRunMember } = createRunCompletionFixture(context);
  const member = await setupNativeRunMember();
  const run = await member.launchChatRun({ prompt: "Cancel this run" });
  context.mocks.runnerControl.mockClear();
  context.mocks.runnerControl.mockReturnValueOnce(
    new HttpResponse(null, { status: 409 }),
  );
  const response = await workerHost().request(`/api/runs/${run.runId}/cancel`, {
    method: "POST",
    headers: { authorization: "Bearer clerk-session" },
  });
  expect(response.status).toBe(500);
  await expect(response.json()).resolves.toStrictEqual({
    error: "Internal server error",
  });
  expect(context.mocks.runnerControl.mock.calls).toStrictEqual([
    ["cancel", { runIds: [run.runId], mode: "cooperative" }],
  ]);
  await expect(
    member.readRunOutcome(run.threadId, run.runId),
  ).resolves.toMatchObject({ status: "cancelled" });
});

test("worker-lifecycle-009 holds the completion response until delivery and settlement finish", async () => {
  const { setupNativeRunMember } = createRunCompletionFixture(context);
  const member = await setupNativeRunMember();
  const run = await member.launchChatRun({ prompt: "Finish this turn" });
  const started = createDeferredPromise<void>(context.signal);
  const release = createDeferredPromise<void>(context.signal);
  const signals = captureTerminalSignals(() => {
    started.resolve();
    return release.promise;
  });
  const host = workerHost();
  const response = host.request("/api/webhooks/run/complete", {
    method: "POST",
    headers: {
      authorization: `Bearer ${run.execution.sandboxToken}`,
      "content-type": "application/json",
    },
    body: JSON.stringify({ runId: run.runId, exitCode: 0, completion: {} }),
  });

  const first = await Promise.race([
    started.promise.then(() => {
      return "delivery";
    }),
    response.then(() => {
      return "response";
    }),
  ]);
  release.resolve();
  const receipt = await response;
  run.trackedEntry.done = true;
  expect(first).toBe("delivery");
  expect(receipt.status).toBe(200);
  expect(signals).toStrictEqual(["chatIndicatorsChanged"]);
  const rows = await createChatFilesBddApi(context).listThreadEventRows(
    member.actor,
    run.threadId,
  );
  expect(
    rows.filter((row) => {
      return row.runId === run.runId && row.eventType === "run.completed";
    }),
  ).toHaveLength(1);
});

test("worker-lifecycle-010 concurrent completion retries return the same committed terminal event", async () => {
  const { setupNativeRunMember } = createRunCompletionFixture(context);
  const member = await setupNativeRunMember();
  const run = await member.launchChatRun({ prompt: "Finish exactly once" });
  const signals = captureTerminalSignals();
  const trace = captureCompletionPushes();
  const hosts = [workerHost(), workerHost()];
  const responses = await Promise.all(
    hosts.map(async (host) => {
      const response = await host.request("/api/webhooks/run/complete", {
        method: "POST",
        headers: {
          authorization: `Bearer ${run.execution.sandboxToken}`,
          "content-type": "application/json",
        },
        body: JSON.stringify({ runId: run.runId, exitCode: 0, completion: {} }),
      });
      expect(response.status).toBe(200);
      return await response.json();
    }),
  );
  run.trackedEntry.done = true;
  expect(signals).toStrictEqual(["chatIndicatorsChanged"]);
  const rows = await createChatFilesBddApi(context).listThreadEventRows(
    member.actor,
    run.threadId,
  );
  expect(responses).toStrictEqual([
    { success: true, status: "completed" },
    { success: true, status: "completed" },
  ]);
  const markers = rows.filter((row) => {
    return row.runId === run.runId && row.eventType === "run.completed";
  });
  expect(markers).toHaveLength(1);
  expect(
    trace.diagnosticsChannelEvents.map((event) => {
      return event.message;
    }),
  ).toStrictEqual([markers[0]?.id]);
});

async function completeReportForPush(onSummary?: () => Promise<void>) {
  const { setupNativeRunMember } = createRunCompletionFixture(context);
  const member = await setupNativeRunMember();
  const { userId, orgId } = member.actor;
  if (!orgId) {
    throw new Error("Expected a workspace member");
  }
  const apns = createApnsProvider(context);
  const host = workerHost({ apnsProvider: apns.handler });
  const trace = captureCompletionPushes();
  const summaries = captureNotificationSummaries(onSummary);
  const prompt = "Prepare the quarterly report for the board";
  const run = await member.launchChatRun({ prompt });
  const headers = { authorization: `Bearer ${run.execution.sandboxToken}` };
  await createWebhookCallbackApi(context).requestAgentEvents(
    {
      runId: run.runId,
      events: ["Original report", "Beyond the watermark"].map(
        (text, sequenceNumber) => {
          return {
            type: "assistant",
            sequenceNumber,
            message: { content: [{ type: "text", text }] },
          };
        },
      ),
    },
    headers,
    [200],
  );
  const receipt = await host.request("/api/webhooks/run/complete", {
    method: "POST",
    headers: { ...headers, "content-type": "application/json" },
    body: JSON.stringify({
      runId: run.runId,
      exitCode: 0,
      completion: {},
      lastEventSequence: 0,
    }),
  });
  expect(receipt.status).toBe(200);
  run.trackedEntry.done = true;
  expect(summaries).toStrictEqual([]);
  expect(apns.requests).toHaveLength(0);
  expect(trace.diagnosticsChannelEvents).toHaveLength(1);
  return {
    member,
    actor: { userId, orgId },
    run,
    prompt,
    host,
    trace,
    summaries,
    apns,
  };
}

test("completion skips the notification summary when there are no push subscriptions", async () => {
  const { actor, host, trace, summaries, apns } = await completeReportForPush();
  await host.tail([trace]);
  await registerIosPush(context, actor);
  await host.tail([trace]);
  expect(summaries).toStrictEqual([]);
  expect(apns.requests).toHaveLength(0);
});

test("completion skips the summary when only an unconfigured APNs environment has a registration", async () => {
  const { actor, host, trace, summaries, apns } = await completeReportForPush();
  await registerIosPush(context, actor, { environment: "sandbox" });
  await host.tail([trace]);
  expect(summaries).toStrictEqual([]);
  expect(apns.requests).toHaveLength(0);
});

async function markReply(
  host: ReturnType<typeof workerHost>,
  threadId: string,
  action: "mark-read" | "mark-unread",
) {
  const response = await host.request(
    `/api/chat-threads/${threadId}/${action}`,
    {
      method: "POST",
      headers: { authorization: "Bearer clerk-session" },
    },
  );
  await response.arrayBuffer();
  expect(response.status).toBe(200);
}

test("an iOS device without a notification state handshake receives only the alert", async () => {
  const { actor, host, trace, apns, run } = await completeReportForPush();
  await registerIosPush(context, actor, { supportsNotificationState: false });
  await host.tail([trace]);
  await markReply(host, run.threadId, "mark-read");
  expect(apns.requests).toHaveLength(1);
  expect(apns.requests[0]?.payload).toHaveProperty("aps.alert");
  expect(apns.requests[0]?.payload).not.toHaveProperty("aps.badge");
});

test("a delayed completion does not restore an iOS badge after the reply is read", async () => {
  const { actor, host, trace, apns, run } = await completeReportForPush();
  await registerIosPush(context, actor);
  const checking = createDeferredPromise<void>(context.signal);
  const resume = createDeferredPromise<void>(context.signal);
  context.mocks.clerk.organizations.getOrganizationMembershipList.mockImplementationOnce(
    async () => {
      checking.resolve();
      await resume.promise;
      return { data: [{ publicUserData: { userId: actor.userId } }] };
    },
  );

  const delivery = host.tail([trace]);
  await checking.promise;
  await markReply(host, run.threadId, "mark-read");
  resume.resolve();
  await delivery;
  expect(apns.requests).toMatchObject([
    { payload: { aps: { badge: 0 } } },
    { payload: { aps: { alert: expect.any(Object), badge: 0 } } },
  ]);
});

test("a delayed badge-only update respects a later read without sending an alert", async () => {
  const { actor, host, trace, apns, run } = await completeReportForPush();
  await host.tail([trace]);
  await markReply(host, run.threadId, "mark-read");
  await registerIosPush(context, actor);
  const checking = createDeferredPromise<void>(context.signal);
  const resume = createDeferredPromise<void>(context.signal);
  context.mocks.clerk.sessions.getSession.mockImplementationOnce(
    async (id: unknown) => {
      checking.resolve();
      await resume.promise;
      return {
        id,
        userId: actor.userId,
        status: "active",
        expireAt: now() + 86_400_000,
      };
    },
  );

  const earlier = markReply(host, run.threadId, "mark-unread");
  await checking.promise;
  await markReply(host, run.threadId, "mark-read");
  resume.resolve();
  await earlier;
  expect(
    apns.requests.map(({ payload }) => {
      return payload;
    }),
  ).toStrictEqual([{ aps: { badge: 0 } }, { aps: { badge: 0 } }]);
});

async function prepareIosPushWithDelayedSummary() {
  const started = createDeferredPromise<void>(context.signal);
  const resume = createDeferredPromise<void>(context.signal);
  const report = await completeReportForPush(() => {
    started.resolve();
    return resume.promise;
  });
  const device = await registerIosPush(context, report.actor);
  return { ...report, device, started, resume };
}

test("completion includes the first Web subscription added during the summary", async () => {
  const { member, host, trace, summaries, apns, run, started, resume } =
    await prepareIosPushWithDelayedSummary();
  const web = await createWebPushProvider(context);
  const browser = await web.subscribe(createBddApi(context).user());
  const delivery = host.tail([trace]);
  await started.promise;
  await browser.register(member.actor);
  resume.resolve();
  await delivery;
  expect(summaries).toHaveLength(1);
  expect(browser.readPushUrls()).toStrictEqual([
    `${env("APP_URL")}/chats/${run.threadId}`,
  ]);
  expect(apns.requests).toHaveLength(1);
});

test("clearing the iOS badge during the summary preserves the alert with a zero badge", async () => {
  const { actor, host, trace, apns, device, started, resume } =
    await prepareIosPushWithDelayedSummary();
  const delivery = host.tail([trace]);
  await started.promise;
  const cleared = await reconcileIosNotifications(context, actor, device, {
    badgeClearSequence: 1,
  });
  resume.resolve();
  await delivery;
  expect(cleared.body).toMatchObject({ unreadCount: 1, badgeCount: 0 });
  expect(apns.requests).toMatchObject([
    { payload: { aps: { alert: expect.any(Object), badge: 0 } } },
  ]);
});

test("completion follows a same-account iOS registration refresh but skips a transferred device during the summary", async () => {
  const {
    actor,
    host,
    trace,
    summaries,
    apns,
    run,
    device: phone,
    started,
    resume,
  } = await prepareIosPushWithDelayedSummary();
  const tablet = await registerIosPush(context, actor, {
    deviceToken: "cd".repeat(32),
  });
  const delivery = host.tail([trace]);
  await started.promise;
  await registerIosPush(
    context,
    { ...actor, userId: `user_${randomUUID()}` },
    { ...tablet, revision: tablet.revision + 1 },
  );
  // Switching workspaces refreshes the binding even with the same APNs token.
  await registerIosPush(
    context,
    { ...actor, orgId: `org_${randomUUID()}` },
    { ...phone, revision: phone.revision + 1 },
  );
  resume.resolve();
  await delivery;
  expect(summaries).toHaveLength(1);
  expect(apns.requests).toMatchObject([
    {
      path: `/3/device/${phone.deviceToken}`,
      payload: {
        aps: { alert: { body: "Original report ready" } },
        okou: { workspaceId: actor.orgId, runId: run.runId },
      },
    },
  ]);
});

test("completion skips a device unregistered during notification summary generation", async () => {
  const { host, trace, summaries, apns, device, started, resume } =
    await prepareIosPushWithDelayedSummary();
  const delivery = host.tail([trace]);
  await started.promise;
  const response = await host.request("/api/ios-push-registrations", {
    method: "DELETE",
    headers: {
      authorization: "Bearer clerk-session",
      "content-type": "application/json",
    },
    body: JSON.stringify({
      installationId: device.installationId,
      revision: device.revision + 1,
    }),
  });
  resume.resolve();
  await delivery;
  expect(response.status).toBe(200);
  expect(summaries).toHaveLength(1);
  expect(apns.requests).toHaveLength(0);
});

test("completion returns before summary generation and delivers the original reply once through the private APNs binding", async () => {
  const { member, actor, run, prompt, host, trace, summaries, apns } =
    await completeReportForPush();

  await member.launchChatRun({
    threadId: run.threadId,
    prompt: "Now prepare next quarter",
  });
  await registerIosPush(context, actor);
  await host.tail([{ ...trace, scriptName: "other" }]);
  expect(summaries).toStrictEqual([]);
  await host.tail([trace, trace]);
  await host.tail([trace]);
  expect(summaries).toStrictEqual([
    `User request:\n${prompt}\n\nAssistant reply:\nOriginal report`,
  ]);
  expect(
    apns.requests.map((req) => {
      return req.payload;
    }),
  ).toMatchObject([
    {
      aps: { alert: { title: prompt, body: "Original report ready" } },
      okou: { runId: run.runId, notificationId: `${run.runId}:completed` },
    },
  ]);
});

async function setupWebPushBrowsers() {
  const { setupNativeRunMember } = createRunCompletionFixture(context);
  const member = await setupNativeRunMember();
  const web = await createWebPushProvider(context);
  const first = await web.subscribe(member.actor);
  const second = await web.subscribe(member.actor);
  const host = workerHost();
  const trace = captureCompletionPushes();
  async function complete(prompt: string, sender = member) {
    const run = await sender.launchChatRun({ prompt });
    const response = await host.request("/api/webhooks/run/complete", {
      method: "POST",
      headers: {
        authorization: `Bearer ${run.execution.sandboxToken}`,
        "content-type": "application/json",
      },
      body: JSON.stringify({ runId: run.runId, exitCode: 0, completion: {} }),
    });
    expect(response.status).toBe(200);
    run.trackedEntry.done = true;
    return `${env("APP_URL")}/chats/${run.threadId}`;
  }

  return {
    userId: member.actor.userId,
    first,
    second,
    complete,
    deliver() {
      return host.tail([trace]);
    },
  };
}

test("completion checks current Web membership and browser ownership after an account switch", async () => {
  const {
    userId,
    first: retained,
    second: transferred,
    complete,
    deliver,
  } = await setupWebPushBrowsers();
  const url = await complete("First request");
  expect(retained.readPushUrls()).toStrictEqual([]);
  expect(transferred.readPushUrls()).toStrictEqual([]);
  const checking = createDeferredPromise<void>(context.signal);
  const resume = createDeferredPromise<void>(context.signal);
  context.mocks.clerk.organizations.getOrganizationMembershipList.mockImplementationOnce(
    async () => {
      checking.resolve();
      await resume.promise;
      return { data: [{ publicUserData: { userId } }] };
    },
  );
  const delivery = deliver();
  await checking.promise;
  await transferred.register(createBddApi(context).user());
  resume.resolve();
  await delivery;
  expect(retained.readPushUrls()).toStrictEqual([url]);
  expect(transferred.readPushUrls()).toStrictEqual([]);

  await complete("Completion after removal");
  context.mocks.clerk.organizations.getOrganizationMembershipList.mockResolvedValue(
    { data: [] },
  );
  await deliver();
  expect(retained.readPushUrls()).toStrictEqual([url]);
  expect(transferred.readPushUrls()).toStrictEqual([]);
});

test("a late Web Push 410 preserves a browser that switched accounts during delivery", async () => {
  const { first, second, complete, deliver } = await setupWebPushBrowsers();
  const original = await complete("Notify both browsers");
  const gone = first.pauseNextResponse(410);
  const delivery = deliver();
  await gone.received;
  const next = await createRunCompletionFixture(context).setupNativeRunMember();
  await first.register(next.actor);
  gone.reply();
  await delivery;

  const current = await complete("Notify the new account", next);
  await deliver();
  expect(first.readPushUrls()).toStrictEqual([original, current]);
  expect(second.readPushUrls()).toStrictEqual([original]);
});

test("a Web Push 404 retires only the missing browser for later completions", async () => {
  const { first, second, complete, deliver } = await setupWebPushBrowsers();
  const original = await complete("Notify both browsers");
  const missing = first.pauseNextResponse(404);
  const delivery = deliver();
  await missing.received;
  missing.reply();
  await delivery;

  const current = await complete("Notify the remaining browser");
  await deliver();
  expect(first.readPushUrls()).toStrictEqual([original]);
  expect(second.readPushUrls()).toStrictEqual([original, current]);
});

test("the tail waits for the other browser when one Web push is aborted", async () => {
  const { first, second, complete, deliver } = await setupWebPushBrowsers();
  const url = await complete("Notify both browsers");
  const aborted = new DOMException("Web push aborted", "AbortError");
  const accepted = first.abortReceipt(aborted);
  const paused = second.pauseNextResponse();
  let finished = false;
  async function firstDelivery() {
    await expect(deliver()).rejects.toBe(aborted);
    finished = true;
  }
  const delivery = firstDelivery();
  await Promise.all([accepted, paused.received]);
  // A replay cannot take over a send that is already in flight.
  await deliver();
  expect(finished).toBeFalsy();
  paused.reply();
  await delivery;
  await deliver();
  expect(first.readPushUrls()).toStrictEqual([url]);
  expect(second.readPushUrls()).toStrictEqual([url]);
});

test("worker-lifecycle-008 dispatches only due jobs and reports a failure without retrying its sibling", async () => {
  const host = workerHost();
  const paths: string[] = [];
  const successes: string[] = [];
  let retry = true;
  const tick = worker.scheduled(
    {
      cron: "*/5 * * * *",
      scheduledTime: now(),
      noRetry() {
        retry = false;
      },
    },
    { HYPERDRIVE: localHyperdrive() },
    {
      exports: {
        default: {
          async fetch(input, init) {
            const request = new Request(input, init);
            const path = new URL(request.url).pathname;
            paths.push(path);
            if (path === "/api/cron/process-get-started-tasks") {
              return new Response(null, { status: 503 });
            }
            const response = await host.request(path, {
              method: request.method,
              headers: request.headers,
            });
            if (response.ok) {
              successes.push(path);
            }
            return response;
          },
        },
      },
    },
  );
  await expect(tick).rejects.toMatchObject({
    errors: [
      new Error("Cron /api/cron/process-get-started-tasks returned HTTP 503"),
    ],
  });
  expect(paths.sort()).toStrictEqual([
    "/api/cron/process-get-started-tasks",
    "/api/cron/prune-memory-versions",
  ]);
  expect(successes).toStrictEqual(["/api/cron/prune-memory-versions"]);
  expect(retry).toBeFalsy();
});

test("the minute Cron runs the chat queue monitor once and awaits its HTTP result", async () => {
  const calls: string[] = [];
  const monitor = "/api/cron/monitor-chat-event-queue";
  const tick = worker.scheduled(
    { cron: "* * * * *", scheduledTime: now(), noRetry() {} },
    { HYPERDRIVE: localHyperdrive() },
    {
      exports: {
        default: {
          fetch(input, init) {
            const path = new URL(new Request(input, init).url).pathname;
            calls.push(path);
            return Promise.resolve(
              new Response(null, { status: path === monitor ? 503 : 200 }),
            );
          },
        },
      },
    },
  );
  await expect(tick).rejects.toMatchObject({
    errors: [new Error(`Cron ${monitor} returned HTTP 503`)],
  });
  expect(
    calls.filter((path) => {
      return path === monitor;
    }),
  ).toStrictEqual([monitor]);
});
