import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { createHash, randomUUID } from "node:crypto";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { object, string, number } from "zod";
import { mcpDialerContract } from "@okouai/api-contracts/contracts/mcp-connect";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { NODE_TUNNEL_V3_CAPABILITY } from "@okouai/api-contracts/contracts/node-tunnel";
import { testContext, accept } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { now } from "../../../lib/time";
import { server } from "../../../mocks/server";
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
        { name: "remote_list" },
        { name: "remote_request_access" },
        { name: "remote_connect" },
        { name: "connector_search" },
        { name: "connector_request" },
      ],
    },
  });
  const legacy = await mcp.rpc(issue(), "tools/list");
  expect(JSON.stringify(legacy)).not.toContain("remote_connect");
  expect(JSON.stringify(legacy)).not.toContain("connector_request");
  const token = issue({ scope: "user:org:read okou:remote:read" });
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
    devices.accessRequest({ headers, params: { actionId } }),
    [200],
  );
  expect(review.body.status).toBe("pending");
  await accept(
    devices.decideAccess({
      headers,
      params: { actionId },
      body: { action: "deny" },
    }),
    [204],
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
  await updateFeatureSwitchesForUser(
    context,
    { ...owner, orgId: owner.orgId },
    {
      [FeatureSwitchKey.RemoteAgentSessions]: false,
    },
  );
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
  expect(new URL(authorizationUrl).searchParams.get("actionId")).toBe(actionId);
  expect(
    (await mcp.call(token, "remote_list", { actionId })).structuredContent,
  ).toStrictEqual({ actionId, status: "pending" });
  const headers = { authorization: "Bearer clerk-session" };
  createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
  await accept(
    devices.decideAccess({
      headers: { authorization: `Bearer ${token}` },
      params: { actionId },
      body: { action: "approve", expiresIn: "1h" },
    }),
    [401],
  );
  await accept(
    devices.decideAccess({
      headers,
      params: { actionId },
      body: { action: "approve", expiresIn: "1h" },
    }),
    [204],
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
  await accept(
    ticket.ticket({ body: { ...body, operation: "agent-sessions" } }),
    [403],
  );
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
  expect(url.searchParams.get("items")).toBe(
    JSON.stringify([{ connectorSlug: "slack", permission: "chat:write" }]),
  );
  expect(url.searchParams.get("userId")).toBe(actor.userId);
  expect(url.searchParams.get("orgId")).toBe(actor.orgId);
  await createChatConnectorAccessApi(context).applyPermissions(actor, {
    target: { kind: "builtin", connectorSlug: "slack" },
    mode: "patch",
    grants: [{ permission: "chat:write", action: "deny" }],
  });
  const blocked = await mcp.call(token, "connector_request", input);
  expect(blocked.isError).toBeTruthy();
  expect(blocked.structuredContent).not.toHaveProperty("authorizationUrl");
});
