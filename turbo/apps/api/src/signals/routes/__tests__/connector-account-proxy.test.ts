import { randomUUID } from "node:crypto";
import {
  connectorAccountsContract,
  type ConnectorAccountProxyBody,
} from "@okouai/api-contracts/contracts/connector-accounts";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp, setupRawAppRequest } from "../../../__tests__/test-helpers";
import { mockNow } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { connectorAccountRoutes } from "../connector-accounts";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createAuthDeviceApiActions } from "./helpers/api-bdd-auth-device";
import {
  createConnectorBddApi,
  mockGitHubConnectorOAuth,
  mockSlackConnectorOAuth,
} from "./helpers/api-bdd-connectors";
import { createChatConnectorAccessApi } from "./helpers/chat-connector-access";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { createRunExecutionCredentials } from "./helpers/run-execution-credentials";

const context = testContext();
const bdd = createBddApi(context);
const connectors = createConnectorBddApi(context);
const access = createChatConnectorAccessApi(context);
const credentials = createRunExecutionCredentials(context, {
  preferences: false,
});
const accounts = setupApp({ context, routes: connectorAccountRoutes })(
  connectorAccountsContract,
);
const raw = setupRawAppRequest({ context, routes: connectorAccountRoutes });

const pulls = {
  connectorSlug: "github",
  method: "GET",
  path: "/repos/owner/repo/pulls?state=open&labels=a%2Bb",
} as const;
const write = {
  connectorSlug: "slack",
  method: "POST",
  path: "/chat.postMessage",
  body: { channel: "C1", text: "Hello" },
} as const;
const slack = { kind: "builtin", connectorSlug: "slack" } as const;
const github = { kind: "builtin", connectorSlug: "github" } as const;

function actor() {
  return { ...bdd.user(), orgId: `org_${randomUUID()}` };
}

async function enable(owner: ReturnType<typeof actor>, enabled = true) {
  await updateFeatureSwitchesForUser(context, owner, {
    [FeatureSwitchKey.ConnectorApiProxy]: enabled,
  });
}

async function connect(
  owner: ApiTestUser,
  slug: ConnectorAccountProxyBody["connectorSlug"],
  userId = 42,
) {
  if (slug === "github") {
    mockGitHubConnectorOAuth({ userId, login: "user-" + userId });
  } else {
    mockSlackConnectorOAuth();
  }
  const started = await connectors.startOauth(owner, slug, "oauth", {
    intent: "add",
  });
  const state = new URL(started.authorizationUrl).searchParams.get("state");
  if (!state) {
    throw new Error("Missing OAuth state");
  }
  const completed = await connectors.completeOauthCallbackResult(slug, {
    state,
    code: "code-" + userId,
  });
  expect(completed.body.status).toBe("success");
  return await connectors.readDefaultBuiltinAccount(owner, slug);
}

async function cliHeaders(owner: ApiTestUser) {
  const device = createAuthDeviceApiActions(context);
  const started = await device.startCliDevice();
  await device.requestCliApproval(
    owner,
    { device_code: started.device_code },
    [200],
  );
  const issued = await device.requestCliToken(started.device_code, [200]);
  if (!("access_token" in issued.body)) {
    throw new Error("Missing CLI token");
  }
  return { authorization: `Bearer ${issued.body.access_token}` };
}

test("connector-account-proxy-001 checks the switch on every session and CLI request and uses the exact GitHub account", async () => {
  const owner = actor();
  await connect(owner, "github");
  await connect(owner, "github", 43);
  const session = bdd.authenticate(owner);
  const listed = await accept(
    accounts.connections({ headers: session, query: github }),
    [200],
  );
  const selected = listed.body.connections.find((account) => {
    return !account.isDefault;
  });
  if (!selected) {
    throw new Error("Expected a second account");
  }
  const params = { connectionId: selected.id };
  const cli = await cliHeaders(owner);
  const calls: string[] = [];
  server.use(
    http.get("https://api.github.com/repos/owner/repo/pulls", ({ request }) => {
      calls.push(request.url);
      expect(request.headers.get("authorization")).toBe(
        "Bearer github-access-code-" + selected.externalId,
      );
      expect(request.headers.get("user-agent")).toBe("Okou");
      expect(request.headers.has("cookie")).toBeFalsy();
      return HttpResponse.json([{ number: 12 }]);
    }),
  );
  function list(headers: { authorization?: string }) {
    return accounts.proxy({
      headers,
      params,
      body: pulls,
      extraHeaders: { cookie: "session=local" },
    });
  }
  await accept(list(session), [404]);
  await accept(list(cli), [404]);
  await enable(owner);
  await accept(
    accounts.proxy({
      headers: session,
      params: { connectionId: randomUUID() },
      body: pulls,
    }),
    [404],
  );
  expect((await accept(list(cli), [200])).body).toStrictEqual([{ number: 12 }]);
  await accept(list(session), [200]);
  await access.applyPermissions(owner, {
    target: github,
    mode: "replace",
    grants: [{ permission: "__unknown__", action: "deny" }],
  });
  await accept(list(cli), [403]);
  await access.applyPermissions(owner, {
    target: github,
    mode: "replace",
    grants: [],
  });
  await enable(owner, false);
  await accept(list(cli), [404]);
  await accept(list(session), [404]);
  const url = "https://api.github.com" + pulls.path;
  expect(calls).toStrictEqual([url, url]);
});

test("connector-account-proxy-002 enforces Slack writes up to the exact expiry and observes revocation with the same CLI token", async () => {
  const start = Date.parse("2026-06-01T08:00:00Z");
  mockNow(start);
  const owner = actor();
  const { id } = await connect(owner, "slack");
  await enable(owner);
  const headers = await cliHeaders(owner);
  const send = () => {
    return accounts.proxy({
      headers,
      params: { connectionId: id },
      body: write,
    });
  };
  const messages: unknown[] = [];
  server.use(
    http.post("https://slack.com/api/chat.postMessage", async ({ request }) => {
      expect(request.headers.get("authorization")).toBe(
        "Bearer xoxp-bdd-user-token",
      );
      expect(request.headers.get("content-type")).toBe("application/json");
      messages.push(await request.json());
      return HttpResponse.json({ ok: true });
    }),
  );
  function allow(expiresIn: "always" | "1h") {
    return access.applyPermissions(owner, {
      target: slack,
      mode: "replace",
      grants: [{ permission: "chat:write", action: "allow", expiresIn }],
    });
  }
  await accept(send(), [403]);
  await allow("always");
  await accept(send(), [200]);
  await allow("1h");
  mockNow(start + 3_599_999);
  await accept(send(), [200]);
  mockNow(start + 3_600_000);
  await accept(send(), [403]);
  mockNow(start + 3_600_001);
  await accept(send(), [403]);
  await allow("1h");
  await accept(send(), [200]);
  await access.applyPermissions(owner, {
    target: slack,
    mode: "replace",
    grants: [],
  });
  await accept(send(), [403]);
  expect(messages).toStrictEqual([write.body, write.body, write.body]);
});

test("connector-account-proxy-003 rejects mismatched identity, workspace, connector and Runner credentials", async () => {
  const owner = actor();
  const { id } = await connect(owner, "github");
  const params = { connectionId: id };
  await enable(owner);
  for (const other of [
    { ...actor(), orgId: owner.orgId },
    { ...owner, orgId: actor().orgId },
  ]) {
    await enable(other);
    const otherAccount = await accept(
      accounts.proxy({ params, headers: bdd.authenticate(other), body: pulls }),
      [404],
    );
    expect(otherAccount.body.error.message).toBe("Connector account not found");
  }
  await accept(
    accounts.proxy({ params, headers: bdd.authenticate(owner), body: write }),
    [404],
  );
  const { token, sandboxToken } = await credentials.forActor(owner);
  for (const value of [token, sandboxToken]) {
    await accept(
      accounts.proxy({
        params,
        body: pulls,
        headers: { authorization: `Bearer ${value}` },
      }),
      [403],
    );
  }
});

test("connector-account-proxy-004 rejects destination, credential and decision overrides before dispatch", async () => {
  const owner = actor();
  const { id } = await connect(owner, "github");
  await enable(owner);
  const path = "/api/connector-accounts/" + id + "/proxy";
  const headers = bdd.authenticate(owner);
  for (const override of [
    { path: "https://other.example.test/" },
    { path: "//other.example.test" },
    { path: "/a/%2e%2e/user" },
    { path: "/user#fragment" },
    { path: "/user?access_token=override" },
    { method: "POST", body: { token: "override" } },
    { headers: { Authorization: "override" } },
    { userId: owner.userId },
    { permission: "allow" },
  ]) {
    await accept(
      raw(path, {
        method: "POST",
        headers: { ...headers, "content-type": "application/json" },
        body: JSON.stringify({ ...pulls, ...override }),
      }),
      [400],
    );
  }
  const text = await raw(path, {
    method: "POST",
    headers: { ...headers },
    body: JSON.stringify(pulls),
  });
  expect(text.status).toBe(400);
});

test("connector-account-proxy-005 respects named Slack rules and preserves the API prefix", async () => {
  const owner = actor();
  const { id } = await connect(owner, "slack");
  await enable(owner);
  const headers = bdd.authenticate(owner);
  const calls: string[] = [];
  server.use(
    http.get("https://slack.com/api/:name", ({ request }) => {
      calls.push(request.url);
      return HttpResponse.json({ ok: true });
    }),
  );
  function read(path: string) {
    return accounts.proxy({
      headers,
      params: { connectionId: id },
      body: { connectorSlug: "slack", method: "GET", path },
    });
  }
  await accept(read("/team.info"), [200]);
  // The shared test catalog names conversations.list, but not team.info.
  await accept(read("/conversations.list"), [200]);
  await access.applyPermissions(owner, {
    target: slack,
    mode: "replace",
    grants: [{ permission: "conversations:read", action: "deny" }],
  });
  await accept(read("/conversations.list"), [403]);
  expect(calls).toStrictEqual([
    "https://slack.com/api/team.info",
    "https://slack.com/api/conversations.list",
  ]);
});

test("connector-account-proxy-006 falls back to the GitHub catalog permission when a temporary allow ends", async () => {
  const start = Date.parse("2026-06-01T08:00:00Z");
  mockNow(start);
  const owner = actor();
  const { id } = await connect(owner, "github");
  await enable(owner);
  await access.applyPermissions(owner, {
    target: github,
    mode: "replace",
    grants: [{ permission: "__unknown__", action: "allow", expiresIn: "1h" }],
  });
  mockNow(start + 3_600_000);
  server.use(
    http.get("https://api.github.com/repos/owner/repo/pulls", () => {
      return HttpResponse.json(
        { message: "Rate limited" },
        {
          status: 429,
          headers: { "Retry-After": "12", "Set-Cookie": "session=upstream" },
        },
      );
    }),
  );
  const response = await raw("/api/connector-accounts/" + id + "/proxy", {
    method: "POST",
    headers: { ...bdd.authenticate(owner), "content-type": "application/json" },
    body: JSON.stringify(pulls),
  });
  expect(response.status).toBe(429);
  expect(response.body).toStrictEqual({ message: "Rate limited" });
  expect(response.headers.get("retry-after")).toBe("12");
  expect(response.headers.get("cache-control")).toBe("no-store");
  expect(response.headers.has("set-cookie")).toBeFalsy();
});

test("connector-account-proxy-007 never follows redirects or retries a failed write", async () => {
  const owner = actor();
  const { id } = await connect(owner, "github");
  await enable(owner);
  const headers = bdd.authenticate(owner);
  const body = {
    connectorSlug: "github",
    method: "POST",
    path: "/repos/owner/repo/issues",
    body: { title: "Report" },
  } as const;
  let attempts = 0;
  server.use(
    http.post("https://api.github.com/repos/owner/repo/issues", () => {
      attempts++;
      return attempts === 1
        ? new HttpResponse("<html>Redirect</html>", {
            status: 307,
            headers: {
              Location: "https://other.example.test",
              "Content-Type": "text/html",
            },
          })
        : HttpResponse.error();
    }),
  );
  const redirect = await raw("/api/connector-accounts/" + id + "/proxy", {
    method: "POST",
    headers: { ...headers, "content-type": "application/json" },
    body: JSON.stringify(body),
  });
  expect(redirect.status).toBe(307);
  expect(redirect.headers.has("location")).toBeFalsy();
  expect(redirect.headers.get("content-type")).toBe("application/octet-stream");
  expect(redirect.headers.get("x-content-type-options")).toBe("nosniff");
  const failed = await accept(
    accounts.proxy({ params: { connectionId: id }, headers, body }),
    [502],
  );
  expect(failed.body.error.message).toBe("Connector API request failed");
  expect(attempts).toBe(2);
});

test("connector-account-proxy-008 stops a credential echoed across response chunks", async () => {
  const owner = actor();
  const { id } = await connect(owner, "github");
  await enable(owner);
  server.use(
    http.get("https://api.github.com/repos/owner/repo/pulls", () => {
      return new HttpResponse(
        new ReadableStream({
          start(controller) {
            const encoder = new TextEncoder();
            controller.enqueue(
              encoder.encode('{"reflected":"Bearer github-access-'),
            );
            controller.enqueue(encoder.encode('code-42"}'));
            controller.close();
          },
        }),
        { headers: { "Content-Type": "application/json" } },
      );
    }),
  );
  await expect(
    accounts.proxy({
      params: { connectionId: id },
      headers: bdd.authenticate(owner),
      body: pulls,
    }),
  ).rejects.toThrow("Provider echoed protected credentials");
});
