import { chatActionsContract } from "@okouai/api-contracts/contracts/chat-actions";
import { chatActionsRoutes } from "../chat-actions";
import { createHash, randomUUID } from "node:crypto";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { boolean, object, string, number } from "zod";
import {
  computerUseSessionHostsContract,
  deviceNodeContract,
} from "@okouai/api-contracts/contracts/computer-use";
import { mcpDialerContract } from "@okouai/api-contracts/contracts/mcp-connect";
import {
  REMOTE_SHARE_CAPABILITY,
  remoteDevicesContract,
} from "@okouai/api-contracts/contracts/remote-devices";
import {
  NODE_RESOURCES_CAPABILITY,
  NODE_SCREEN_CAPABILITY,
  NODE_SERVICE_CAPABILITY,
  NODE_TERMINAL_CAPABILITY,
  NODE_TUNNEL_V3_CAPABILITY,
} from "@okouai/api-contracts/contracts/node-tunnel";
import { testContext, accept } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv } from "../../../lib/env";
import { now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { computerUseRoutes } from "../computer-use";
import { nodeTunnelRoutes } from "../node-tunnel";
import { mcpServerRoutes } from "../mcp-server";
import { remoteDevicesRoutes } from "../remote-devices";
import { createBddApi } from "./helpers/api-bdd";
import { serveAblyPresence } from "./helpers/ably-publications";
import { createComputerUseBddApi } from "./helpers/api-bdd-computer-use";
import {
  createConnectorBddApi,
  mockGitHubConnectorOAuth,
  mockSlackConnectorOAuth,
} from "./helpers/api-bdd-connectors";
import { makeIrohTransport, setupOkouRelayEnv } from "./helpers/iroh-host";
import { createChatConnectorAccessApi } from "./helpers/chat-connector-access";
import { createMcpWebApi } from "./helpers/mcp-web-api";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const bdd = createBddApi(context);
const mcp = createMcpWebApi(context);
const scope =
  "user:org:read okou:remote:read okou:remote:connect okou:connector:read okou:connector:request";
const ticket = setupApp({ context, routes: mcpServerRoutes })(
  mcpDialerContract,
);
const devices = setupApp({ context, routes: remoteDevicesRoutes })(
  remoteDevicesContract,
);
const actions = setupApp({ context, routes: chatActionsRoutes })(
  chatActionsContract,
);
const verifier = "a".repeat(64);
const challenge = createHash("sha256").update(verifier).digest("hex");

test("exposes only the matching connect tools and keeps legacy grants isolated", async () => {
  const actor = bdd.user({ orgRole: "org:member" });
  const issue = mcp.authorize(actor);
  const listed = await mcp.rpc(issue({ scope }), "tools/list");
  expect(listed).toMatchObject({
    result: {
      tools: [
        { name: "remote_setup" },
        {
          name: "remote_enroll",
          inputSchema: { properties: { deviceId: { type: "string" } } },
        },
        { name: "remote_list" },
        { name: "remote_request_access" },
        { name: "remote_connect" },
        {
          name: "connector_search",
          inputSchema: {
            properties: {
              query: { type: "string" },
              connectedOnly: { type: "boolean" },
            },
          },
          annotations: {
            readOnlyHint: true,
            destructiveHint: false,
            idempotentHint: true,
            openWorldHint: true,
          },
        },
        {
          name: "connector_request",
          annotations: {
            readOnlyHint: false,
            destructiveHint: true,
            idempotentHint: false,
            openWorldHint: true,
          },
        },
      ],
    },
  });
  const legacy = await mcp.rpc(issue(), "tools/list");
  expect(JSON.stringify(legacy)).not.toContain("remote_enroll");
  expect(JSON.stringify(legacy)).not.toContain("remote_connect");
  expect(JSON.stringify(legacy)).not.toContain("connector_request");
  const token = issue({ scope: "user:org:read okou:remote:read" });
  for (const grant of [
    token,
    issue({ scope: "user:org:read okou:remote:connect" }),
  ]) {
    await expect(
      mcp.rpc(grant, "tools/call", { name: "remote_enroll", arguments: {} }),
    ).resolves.toHaveProperty("error");
  }
  await expect(mcp.call(token, "remote_setup")).resolves.toMatchObject({
    structuredContent: { install: expect.stringContaining("--install-only") },
  });
  await expect(
    mcp.rpc(token, "tools/call", {
      name: "remote_connect",
      arguments: { deviceId: randomUUID(), challenge, service: "control" },
    }),
  ).resolves.toHaveProperty("error");
});

async function enrollNode() {
  const owner = bdd.user();
  if (!owner.orgId) {
    throw new Error("Missing test organization");
  }
  const issue = mcp.authorize(owner);
  const token = issue({ scope });
  const hosts = setupApp({ context, routes: computerUseRoutes })(
    computerUseSessionHostsContract,
  );
  const body = {
    installationId: randomUUID(),
    hostName: "Dev Box",
    appVersion: "1.56.0",
    osVersion: "Linux",
    supportedCapabilities: [
      NODE_TUNNEL_V3_CAPABILITY,
      "node.v3.presence.v1",
      "node.service.v1",
      "node.resources.v1",
    ],
    permissions: { accessibility: false, screenRecording: false },
  };
  server.use(
    http.get(
      `https://api.clerk.com/v1/organizations/${owner.orgId}/memberships`,
      () => {
        return HttpResponse.json({
          data: [{ public_user_data: { user_id: owner.userId } }],
        });
      },
    ),
  );
  await accept(
    hosts.enroll({ headers: { authorization: `Bearer ${token}` }, body }),
    [403],
  );
  const login = issue({
    client_id: "okou_node",
    scope: "user:org:read okou:gateway:host",
  });
  const enrolled = await accept(
    hosts.enroll({ headers: { authorization: `Bearer ${login}` }, body }),
    [200],
  );
  const { hostId: deviceId, hostCredential } = enrolled.body;
  return {
    owner: { ...owner, orgId: owner.orgId },
    token,
    deviceId,
    hostCredential,
    body,
  };
}

test("only the matching account and organization can verify a new host, until revocation", async () => {
  const { owner, deviceId } = await enrollNode();
  for (const actor of [
    bdd.user({ orgId: owner.orgId }),
    bdd.user({ userId: owner.userId }),
  ]) {
    const other = mcp.authorize(actor)({ scope });
    expect(
      (await mcp.call(other, "remote_enroll", { deviceId })).isError,
    ).toBeTruthy();
  }
  const token = mcp.authorize(owner)({ scope });
  createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
  await accept(
    devices.delete({
      headers: { authorization: "Bearer clerk-session" },
      params: { deviceId },
    }),
    [204],
  );
  expect(
    (await mcp.call(token, "remote_enroll", { deviceId })).isError,
  ).toBeTruthy();
});

test("enrollment preserves service approvals and never suggests reinstalling a disconnected host", async () => {
  const { token, deviceId, hostCredential, body } = await enrollNode();
  const nodes = setupApp({ context, routes: nodeTunnelRoutes })(
    deviceNodeContract,
  );
  const verified = await mcp.call(token, "remote_enroll", { deviceId });
  expect(verified.structuredContent).toMatchObject({
    status: "install_required",
    deviceId,
    install: expect.stringContaining(deviceId),
  });
  expect(JSON.stringify(verified)).not.toContain(hostCredential);
  const headers = { authorization: `Bearer ${hostCredential}` };
  const registered = await accept(
    nodes.register({
      headers,
      body: {
        ...body,
        irohTransport: makeIrohTransport(body.installationId).transport,
      },
    }),
    [200],
  );
  serveAblyPresence(context, registered.body.v3Channel, deviceId);
  const online = await mcp.call(token, "remote_enroll", { deviceId });
  expect(online.structuredContent).toMatchObject({
    status: "online",
    deviceId,
  });
  expect(online.structuredContent).not.toHaveProperty("install");
  expect(
    (await mcp.call(token, "remote_list")).structuredContent,
  ).toMatchObject({
    devices: [
      {
        deviceId,
        connections: [{ id: deviceId }],
        control: { action: "ask" },
        network: { action: "ask" },
      },
    ],
  });
  await accept(
    nodes.unregister({
      headers,
      body: {
        hostId: deviceId,
        endpointId: registered.body.endpointId,
      },
    }),
    [200],
  );
  const offline = await mcp.call(token, "remote_enroll", { deviceId });
  expect(offline.structuredContent).toMatchObject({
    status: "offline",
    deviceId,
  });
  expect(offline.structuredContent).not.toHaveProperty("install");
});

test("keeps Clerk identities out of standalone MCP tickets and renewals", async () => {
  setupOkouRelayEnv();
  const { owner, token, deviceId, hostCredential, body } = await enrollNode();
  const nodes = setupApp({ context, routes: nodeTunnelRoutes })(
    deviceNodeContract,
  );
  const { transport } = makeIrohTransport(body.installationId);
  const registered = await accept(
    nodes.register({
      headers: { authorization: `Bearer ${hostCredential}` },
      body: { ...body, irohTransport: transport },
    }),
    [200],
  );
  serveAblyPresence(context, registered.body.v3Channel, deviceId);
  createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
  await accept(
    devices.setServiceAccess({
      headers: { authorization: "Bearer clerk-session" },
      params: { deviceId },
      body: { service: "control", action: "allow", expiresIn: "1h" },
    }),
    [204],
  );
  const result = await mcp.call(token, "remote_connect", {
    deviceId,
    service: "control",
    challenge,
  });
  const { permit, expiresAt } = object({
    permit: string(),
    expiresAt: number(),
  }).parse(result.structuredContent);
  for (const renewEndpoint of [undefined, transport.endpointId]) {
    const grant = await accept(
      ticket.ticket({
        body: {
          permit,
          verifier,
          operation: "exec",
          renewEndpoint,
        },
      }),
      [200],
    );
    const claims: unknown = JSON.parse(
      Buffer.from(
        grant.body.ticket.split(".")[1] ?? "",
        "base64url",
      ).toString(),
    );
    expect(claims).toMatchObject({
      sub: `${deviceId}:${expiresAt}`,
      aud: deviceId,
      operations: ["exec"],
    });
    expect(JSON.stringify(claims)).not.toContain(owner.userId);
    expect(JSON.stringify(claims)).not.toContain(owner.orgId);
  }
});

test("enrollment rejects existing desktop connections and credential input", async () => {
  const owner = bdd.user();
  const { hostId: deviceId } =
    await createComputerUseBddApi(context).startComputerUseHost(owner);
  const token = mcp.authorize(owner)({ scope });
  for (const input of [
    { deviceId },
    { hostCredential: "unexpected" },
    { deviceId: "Dev Box" },
  ]) {
    expect(
      (await mcp.call(token, "remote_enroll", input)).isError,
    ).toBeTruthy();
  }
});

test("checks the actual account and catalog policy before injecting a credential, and never follows a redirect", async () => {
  const actor = bdd.user({ orgRole: "org:member" });
  const connectors = createConnectorBddApi(context);
  mockGitHubConnectorOAuth();
  const started = await connectors.startOauth(actor, "github", "oauth");
  const code = randomUUID();
  const state = new URL(started.authorizationUrl).searchParams.get("state");
  if (!state) {
    throw new Error("Missing OAuth state");
  }
  const connected = await connectors.completeOauthCallbackResult("github", {
    state,
    code,
  });
  expect(connected.body.status).toBe("success");
  const account = await connectors.readDefaultBuiltinAccount(actor, "github");
  const token = mcp.authorize(actor)({ scope });
  const found = await mcp.call(token, "connector_search", { query: "github" });
  expect(found.structuredContent).toMatchObject({
    connectors: expect.arrayContaining([
      expect.objectContaining({
        slug: "github",
        connected: true,
        accounts: [expect.objectContaining({ id: account.id })],
      }),
    ]),
  });
  context.mocks.dns.resolve4.mockResolvedValue(["140.82.113.6"]);
  context.mocks.dns.resolve6.mockResolvedValue([]);
  const calls: string[] = [];
  server.use(
    http.get("https://api.github.com/user", ({ request }) => {
      calls.push(request.headers.get("authorization") ?? "");
      return HttpResponse.json({ login: "example" });
    }),
    http.get("https://api.github.com/notifications", () => {
      return new HttpResponse(null, {
        status: 302,
        headers: { location: "https://api.github.com/user" },
      });
    }),
  );
  const input = {
    connector: "github",
    account: account.id,
    method: "GET",
    url: "/user",
  };
  for (const change of [
    { url: "https://example.test/user" },
    { url: "//example.test/user" },
    { headers: { Authorization: "not-allowed" } },
    { account: randomUUID() },
    { url: "https://api.github.com/../user" },
  ]) {
    expect(
      (await mcp.call(token, "connector_request", { ...input, ...change }))
        .isError,
    ).toBeTruthy();
  }
  expect(calls).toHaveLength(0);
  const response = await mcp.call(token, "connector_request", input);
  expect(response.structuredContent).toStrictEqual({
    status: 200,
    body: { login: "example" },
  });
  expect(calls).toStrictEqual([`Bearer github-access-${code}`]);
  expect(JSON.stringify(response)).not.toContain(code);
  const redirect = await mcp.call(token, "connector_request", {
    ...input,
    url: "/notifications",
  });
  expect(redirect.structuredContent).toMatchObject({ status: 302 });
  expect(calls).toHaveLength(1);
  const unknown = await mcp.call(token, "connector_request", {
    ...input,
    method: "POST",
    url: "/repos/octocat/example/issues",
    body: { title: "Test" },
  });
  expect(unknown.isError).toBeTruthy();
  expect(unknown.structuredContent).not.toHaveProperty("authorizationUrl");
  server.use(
    http.get("https://api.github.com/user", ({ request }) => {
      calls.push("echo");
      return HttpResponse.json({
        received: request.headers.get("authorization"),
      });
    }),
  );
  const reflected = await mcp.call(token, "connector_request", input);
  expect(reflected.isError).toBeTruthy();
  expect(JSON.stringify(reflected)).not.toContain(code);
  await createChatConnectorAccessApi(context).applyPermissions(actor, {
    target: { kind: "builtin", connectorSlug: "github" },
    mode: "patch",
    grants: [{ permission: "user:read", action: "deny" }],
  });
  const blocked = await mcp.call(token, "connector_request", input);
  expect(blocked.isError).toBeTruthy();
  expect(blocked.structuredContent).not.toHaveProperty("authorizationUrl");
  await createChatConnectorAccessApi(context).setPolicy(
    actor,
    {
      connectionId: account.id,
      target: { kind: "builtin", connectorSlug: "github" },
    },
    false,
  );
  const hidden = await mcp.call(token, "connector_search", { query: "github" });
  expect(JSON.stringify(hidden)).not.toContain(account.id);
  const revoked = await mcp.call(token, "connector_request", input);
  expect(revoked.isError).toBeTruthy();
  expect(revoked.structuredContent).not.toHaveProperty("authorizationUrl");
  expect(calls).toHaveLength(2);
});

test("a declined MCP request stays denied even while the device allows asking again", async () => {
  const owner = bdd.user();
  if (!owner.orgId) {
    throw new Error("Missing test organization");
  }
  const { hostId, v3Channel } =
    await createComputerUseBddApi(context).startComputerUseHost(owner);
  serveAblyPresence(context, v3Channel, owner.userId);
  const token = mcp.authorize(owner)({ scope });
  const request = await mcp.call(token, "remote_request_access", {
    deviceId: hostId,
    service: "control",
    reason: "Review test output",
  });
  const { actionId } = object({ actionId: string() }).parse(
    request.structuredContent,
  );
  createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
  const headers = { authorization: "Bearer clerk-session" };
  const review = await accept(
    actions.get({ headers, params: { actionId } }),
    [200],
  );
  expect(review.body.status).toBe("pending");
  await accept(
    actions.decide({
      headers,
      params: { actionId },
      body: { choice: "deny" },
    }),
    [200],
  );
  expect(
    (await mcp.call(token, "remote_list", { actionId })).structuredContent,
  ).toStrictEqual({ actionId, status: "denied" });
  expect(
    (await mcp.call(token, "remote_list")).structuredContent,
  ).toMatchObject({
    devices: [{ deviceId: hostId, control: { action: "ask" } }],
  });
  const other = mcp.authorize(bdd.user({ orgId: owner.orgId }))({ scope });
  expect(
    (await mcp.call(other, "remote_list", { actionId })).isError,
  ).toBeTruthy();
});

test("exchanges a proof-bound permit for agent-only tickets and rejects renewal after revocation", async () => {
  setupOkouRelayEnv();
  const owner = bdd.user({ orgRole: "org:admin" });
  const installationId = randomUUID();
  const identity = makeIrohTransport(installationId);
  const { hostId, v3Channel } = await createComputerUseBddApi(
    context,
  ).startComputerUseHost(owner, {
    installationId,
    hostName: "Test Mac",
    supportedCapabilities: [
      NODE_TUNNEL_V3_CAPABILITY,
      "node.v3.presence.v1",
      "node.service.v1",
      "node.resources.v1",
      "node.terminal.v1",
      "node.agent-pty.v1",
    ],
    irohTransport: identity.transport,
  });
  serveAblyPresence(context, v3Channel, owner.userId);
  if (!owner.orgId) {
    throw new Error("Missing test organization");
  }
  const token = mcp.authorize(owner)({ scope });
  server.use(
    http.get(
      `https://api.clerk.com/v1/organizations/${owner.orgId}/memberships`,
      () => {
        return HttpResponse.json({
          data: [{ public_user_data: { user_id: owner.userId } }],
        });
      },
    ),
  );
  const list = await mcp.call(token, "remote_list");
  expect(list.structuredContent).toMatchObject({
    devices: [{ deviceId: hostId, status: "online" }],
  });
  const input = { deviceId: hostId, service: "control", challenge };
  expect((await mcp.call(token, "remote_connect", input)).isError).toBeTruthy();
  const request = await mcp.call(token, "remote_request_access", {
    deviceId: hostId,
    service: "control",
    reason: "Test a local build",
  });
  const { authorizationUrl, actionId } = object({
    authorizationUrl: string(),
    actionId: string(),
  }).parse(request.structuredContent);
  expect(new URL(authorizationUrl).pathname).toBe("/actions/" + actionId);
  expect(new URL(authorizationUrl).search).toBe("");
  expect(
    (await mcp.call(token, "remote_list", { actionId })).structuredContent,
  ).toStrictEqual({ actionId, status: "pending" });
  const headers = { authorization: "Bearer clerk-session" };
  createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
  await accept(
    actions.decide({
      headers: { authorization: `Bearer ${token}` },
      params: { actionId },
      body: { choice: "approve", duration: "1h" },
    }),
    [401],
  );
  await accept(
    actions.decide({
      headers,
      params: { actionId },
      body: { choice: "approve", duration: "1h" },
    }),
    [200],
  );
  expect(
    (await mcp.call(token, "remote_list", { actionId })).structuredContent,
  ).toStrictEqual({ actionId, status: "approved" });
  const expiry = Math.floor(now() / 1000) + 900;
  const shorter = mcp.authorize(owner)({ scope, exp: expiry });
  const result = await mcp.call(shorter, "remote_connect", input);
  expect(result.structuredContent).toMatchObject({
    deviceId: hostId,
    service: "control",
  });
  expect(result.structuredContent).not.toHaveProperty("ticket");
  const { permit, expiresAt } = object({
    permit: string(),
    expiresAt: number(),
  }).parse(result.structuredContent);
  expect(expiresAt).toBe(expiry);
  const body = { permit, verifier, operation: "exec" as const };
  await accept(
    ticket.ticket({ body: { ...body, verifier: "b".repeat(64) } }),
    [403],
  );
  await accept(ticket.ticket({ body: { ...body, operation: "tcp" } }), [403]);
  const grant = await accept(ticket.ticket({ body }), [200]);
  expect(grant.body.ticketExp).toBeLessThanOrEqual(
    Math.floor(now() / 1000) + 300,
  );
  expect(grant.body.ticketExp).toBeLessThanOrEqual(expiresAt);
  const payload: unknown = JSON.parse(
    Buffer.from(grant.body.ticket.split(".")[1] ?? "", "base64url").toString(
      "utf8",
    ),
  );
  expect(payload).toMatchObject({ operations: ["exec"], aud: hostId });
  expect(payload).not.toHaveProperty("owner");
  expect(payload).not.toHaveProperty("runId");
  await accept(
    ticket.ticket({ body: { ...body, operation: "agent-pty" } }),
    [200],
  );
  const agentRequest = { ...body, operation: "agent-sessions" as const };
  const agent = await accept(ticket.ticket({ body: agentRequest }), [200]);
  const agentPayload: unknown = JSON.parse(
    Buffer.from(agent.body.ticket.split(".")[1] ?? "", "base64url").toString(
      "utf8",
    ),
  );
  expect(agentPayload).toMatchObject({
    operations: ["agent-sessions"],
    aud: hostId,
  });
  expect(agentPayload).not.toHaveProperty("owner");
  const renew = { ...body, renewEndpoint: grant.body.target.endpointId };
  await accept(ticket.ticket({ body: renew }), [200]);
  await accept(
    ticket.ticket({ body: { ...renew, renewEndpoint: "b".repeat(64) } }),
    [403],
  );
  await accept(
    devices.setServiceAccess({
      headers,
      params: { deviceId: hostId },
      body: { service: "control", action: "deny" },
    }),
    [204],
  );
  await accept(ticket.ticket({ body: renew }), [403]);
  await accept(ticket.ticket({ body: agentRequest }), [403]);
  await accept(
    devices.setServiceAccess({
      headers,
      params: { deviceId: hostId },
      body: { service: "control", action: "allow", expiresIn: "1h" },
    }),
    [204],
  );
  await accept(ticket.ticket({ body: renew }), [403]);
  const fresh = await mcp.call(shorter, "remote_connect", input);
  const freshBody = {
    ...body,
    ...object({ permit: string() }).parse(fresh.structuredContent),
  };
  await accept(ticket.ticket({ body: freshBody }), [200]);
});

test("returns a review link for a named ungranted permission and respects a later explicit refusal", async () => {
  const actor = bdd.user();
  const connectors = createConnectorBddApi(context);
  mockSlackConnectorOAuth();
  const started = await connectors.startOauth(actor, "slack", "oauth");
  const state = new URL(started.authorizationUrl).searchParams.get("state");
  if (!state) {
    throw new Error("Missing Slack OAuth state");
  }
  const completed = await connectors.completeOauthCallbackResult("slack", {
    state,
    code: randomUUID(),
  });
  expect(completed.body.status).toBe("success");
  const token = mcp.authorize(actor)({ scope });
  const input = {
    connector: "slack",
    method: "POST",
    url: "/api/chat.postMessage",
    body: { text: "Test" },
  };
  const ask = await mcp.call(token, "connector_request", input);
  expect(ask.isError).toBeTruthy();
  expect(ask.structuredContent).toMatchObject({
    authorizationUrl: expect.any(String),
  });
  const { authorizationUrl } = object({ authorizationUrl: string() }).parse(
    ask.structuredContent,
  );
  const url = new URL(authorizationUrl);
  expect(url.pathname).toMatch(/^\/actions\/[0-9a-f-]+$/);
  expect(url.search).toBe("");
  const params = { actionId: url.pathname.slice("/actions/".length) };
  const headers = { authorization: "Bearer clerk-session" };
  const { clerk } = createRouteMocks(context);
  clerk.session(bdd.user().userId, actor.orgId);
  await accept(actions.get({ headers, params }), [404]);
  clerk.session(actor.userId, actor.orgId);
  const review = await accept(actions.get({ headers, params }), [200]);
  expect(review.body.request).toMatchObject({
    actionType: "connector.permission",
    arguments: {
      items: [{ connectorSlug: "slack", permission: "chat:write" }],
    },
  });
  await createChatConnectorAccessApi(context).applyPermissions(actor, {
    target: { kind: "builtin", connectorSlug: "slack" },
    mode: "patch",
    grants: [{ permission: "chat:write", action: "deny" }],
  });
  const blocked = await mcp.call(token, "connector_request", input);
  expect(blocked.isError).toBeTruthy();
  expect(blocked.structuredContent).not.toHaveProperty("authorizationUrl");
});

test("returns capability-scoped browser deep links from APP_URL in remote_list", async () => {
  const appOrigin = "https://preview.okou.test";
  mockEnv("APP_URL", appOrigin);
  const {
    owner,
    deviceId: sharedId,
    hostCredential,
    body,
  } = await enrollNode();
  const hosts = createComputerUseBddApi(context);

  const desktop = await hosts.startComputerUseHost(owner, {
    hostName: "Full Desktop",
    supportedCapabilities: [
      NODE_TUNNEL_V3_CAPABILITY,
      "node.v3.presence.v1",
      NODE_SERVICE_CAPABILITY,
      NODE_RESOURCES_CAPABILITY,
      NODE_SCREEN_CAPABILITY,
      NODE_TERMINAL_CAPABILITY,
    ],
  });
  const headless = await hosts.startComputerUseHost(owner, {
    hostName: "Headless Linux",
    supportedCapabilities: [
      NODE_TUNNEL_V3_CAPABILITY,
      "node.v3.presence.v1",
      NODE_SERVICE_CAPABILITY,
      NODE_RESOURCES_CAPABILITY,
      NODE_TERMINAL_CAPABILITY,
    ],
  });
  const legacy = await hosts.startComputerUseHost(owner, {
    hostName: "Legacy Host",
    supportedCapabilities: [
      NODE_TUNNEL_V3_CAPABILITY,
      "node.v3.presence.v1",
      NODE_SCREEN_CAPABILITY,
      NODE_TERMINAL_CAPABILITY,
    ],
  });

  const nodes = setupApp({ context, routes: nodeTunnelRoutes })(
    deviceNodeContract,
  );
  const registered = await accept(
    nodes.register({
      headers: { authorization: `Bearer ${hostCredential}` },
      body: {
        ...body,
        hostName: "Shared Workstation",
        supportedCapabilities: [
          NODE_TUNNEL_V3_CAPABILITY,
          "node.v3.presence.v1",
          NODE_SERVICE_CAPABILITY,
          NODE_RESOURCES_CAPABILITY,
          NODE_SCREEN_CAPABILITY,
          NODE_TERMINAL_CAPABILITY,
          REMOTE_SHARE_CAPABILITY,
        ],
        irohTransport: makeIrohTransport(body.installationId).transport,
      },
    }),
    [200],
  );
  serveAblyPresence(context, registered.body.v3Channel, sharedId);

  const ownerToken = mcp.authorize(owner)({
    scope: "user:org:read okou:remote:read",
  });
  const ownerList = await mcp.call(ownerToken, "remote_list");
  const listedDevices = object({
    devices: object({
      deviceId: string(),
      urls: object({
        desktop: string().optional(),
        terminal: string().optional(),
        agentSessions: string().optional(),
      }).optional(),
    }).array(),
  }).parse(ownerList.structuredContent).devices;

  expect(
    listedDevices.find((item) => {
      return item.deviceId === desktop.hostId;
    })?.urls,
  ).toStrictEqual({
    desktop: `${appOrigin}/computers/${desktop.hostId}/desktop`,
    terminal: `${appOrigin}/computers/${desktop.hostId}/terminal`,
    agentSessions: `${appOrigin}/computers/${desktop.hostId}/agent-sessions`,
  });

  expect(
    listedDevices.find((item) => {
      return item.deviceId === headless.hostId;
    })?.urls,
  ).toStrictEqual({
    terminal: `${appOrigin}/computers/${headless.hostId}/terminal`,
    agentSessions: `${appOrigin}/computers/${headless.hostId}/agent-sessions`,
  });

  expect(
    listedDevices.find((item) => {
      return item.deviceId === legacy.hostId;
    }),
  ).not.toHaveProperty("urls");

  const peer = bdd.user({ orgId: owner.orgId, orgRole: "org:member" });
  createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
  await accept(
    devices.setSharing({
      headers: { authorization: "Bearer clerk-session" },
      params: { deviceId: sharedId },
      body: { scope: "organization" },
    }),
    [204],
  );
  context.mocks.clerk.organizations.getOrganizationMembershipList.mockResolvedValue(
    {
      data: [{ publicUserData: { userId: peer.userId } }],
    },
  );
  const peerToken = mcp.authorize(peer)({
    scope: "user:org:read okou:remote:read",
  });
  const peerList = await mcp.call(peerToken, "remote_list");
  expect(peerList.structuredContent).toMatchObject({
    devices: [
      {
        deviceId: sharedId,
        shared: true,
        urls: {
          desktop: `${appOrigin}/computers/${sharedId}/desktop`,
          terminal: `${appOrigin}/computers/${sharedId}/terminal`,
          agentSessions: `${appOrigin}/computers/${sharedId}/agent-sessions`,
        },
      },
    ],
  });
});

test("lists all connected connectors and catalog total when connector_search omits query or sets connectedOnly", async () => {
  const actor = bdd.user({ orgRole: "org:member" });
  const connectors = createConnectorBddApi(context);
  const token = mcp.authorize(actor)({ scope });
  const searchResultSchema = object({
    total: number(),
    connectors: object({
      slug: string(),
      connected: boolean(),
      authorizationUrl: string().optional(),
      accounts: object({ id: string() }).array(),
    }).array(),
  });

  const empty = searchResultSchema.parse(
    (await mcp.call(token, "connector_search")).structuredContent,
  );
  expect(empty.connectors).toStrictEqual([]);
  expect(empty.total).toBeGreaterThan(2);

  const blank = searchResultSchema.parse(
    (await mcp.call(token, "connector_search", { query: "   " }))
      .structuredContent,
  );
  expect(blank).toStrictEqual(empty);

  mockGitHubConnectorOAuth();
  const githubStart = await connectors.startOauth(actor, "github", "oauth");
  const githubState = new URL(githubStart.authorizationUrl).searchParams.get(
    "state",
  );
  if (!githubState) {
    throw new Error("Missing GitHub OAuth state");
  }
  const githubDone = await connectors.completeOauthCallbackResult("github", {
    state: githubState,
    code: randomUUID(),
  });
  expect(githubDone.body.status).toBe("success");
  const githubAccount = await connectors.readDefaultBuiltinAccount(
    actor,
    "github",
  );

  mockSlackConnectorOAuth();
  const slackStart = await connectors.startOauth(actor, "slack", "oauth");
  const slackState = new URL(slackStart.authorizationUrl).searchParams.get(
    "state",
  );
  if (!slackState) {
    throw new Error("Missing Slack OAuth state");
  }
  const slackDone = await connectors.completeOauthCallbackResult("slack", {
    state: slackState,
    code: randomUUID(),
  });
  expect(slackDone.body.status).toBe("success");
  const slackAccount = await connectors.readDefaultBuiltinAccount(
    actor,
    "slack",
  );

  const listed = searchResultSchema.parse(
    (await mcp.call(token, "connector_search")).structuredContent,
  );
  expect(listed.total).toBe(empty.total);
  expect(listed.connectors).toHaveLength(2);
  expect(listed.connectors).toStrictEqual(
    expect.arrayContaining([
      expect.objectContaining({
        slug: "github",
        connected: true,
        accounts: [expect.objectContaining({ id: githubAccount.id })],
      }),
      expect.objectContaining({
        slug: "slack",
        connected: true,
        accounts: [expect.objectContaining({ id: slackAccount.id })],
      }),
    ]),
  );
  for (const item of listed.connectors) {
    expect(item.authorizationUrl).toBeUndefined();
  }

  const explicit = searchResultSchema.parse(
    (await mcp.call(token, "connector_search", { connectedOnly: true }))
      .structuredContent,
  );
  expect(explicit).toStrictEqual(listed);

  const filtered = searchResultSchema.parse(
    (
      await mcp.call(token, "connector_search", {
        query: "git",
        connectedOnly: true,
      })
    ).structuredContent,
  );
  expect(filtered.total).toBe(1);
  expect(
    filtered.connectors.map((item) => {
      return item.slug;
    }),
  ).toStrictEqual(["github"]);

  const limited = searchResultSchema.parse(
    (
      await mcp.call(token, "connector_search", {
        connectedOnly: true,
        limit: 1,
      })
    ).structuredContent,
  );
  expect(limited.connectors).toHaveLength(1);
  expect(limited.total).toBe(empty.total);

  await createChatConnectorAccessApi(context).setPolicy(
    actor,
    {
      connectionId: githubAccount.id,
      target: { kind: "builtin", connectorSlug: "github" },
    },
    false,
  );
  const afterRevoke = searchResultSchema.parse(
    (await mcp.call(token, "connector_search")).structuredContent,
  );
  expect(
    afterRevoke.connectors.map((item) => {
      return item.slug;
    }),
  ).toStrictEqual(["slack"]);
  expect(JSON.stringify(afterRevoke)).not.toContain(githubAccount.id);

  const catalogBrowse = searchResultSchema.parse(
    (
      await mcp.call(token, "connector_search", {
        connectedOnly: false,
        limit: 3,
      })
    ).structuredContent,
  );
  expect(catalogBrowse.connectors).toHaveLength(3);
  expect(catalogBrowse.total).toBeGreaterThan(2);
  for (const item of catalogBrowse.connectors) {
    expect(item.authorizationUrl).toStrictEqual(expect.any(String));
  }
});
