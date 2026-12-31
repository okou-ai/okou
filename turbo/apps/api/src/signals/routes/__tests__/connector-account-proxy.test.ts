import { Buffer } from "node:buffer";
import { randomUUID } from "node:crypto";
import {
  connectorAccountsContract,
  type ConnectorAccountMutationIntent,
} from "@okouai/api-contracts/contracts/connector-accounts";
import type { CustomConnectorHeaderInjection } from "@okouai/api-contracts/contracts/custom-connectors";
import {
  FeatureSwitchKey,
  googleRemediationSwitch,
} from "@okouai/core/feature-switch-key";
import { createStore } from "ccstate";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp, setupRawAppRequest } from "../../../__tests__/test-helpers";
import { mockOptionalEnv } from "../../../lib/env";
import { mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { createDeferredPromise } from "../../utils";
import { connectorAccountRoutes } from "../connector-accounts";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createAuthDeviceApiActions } from "./helpers/api-bdd-auth-device";
import {
  awsStsCallerIdentityXml,
  awsVerificationCode,
  createConnectorBddApi,
  manualHttpCustomConnectorCreateBody,
  mockAwsExternalCodeProvider,
  mockCustomConnectorOAuth2Provider,
  mockOAuthProviderDns,
  mockGoogleDriveConnectorOAuth,
  mockGitHubConnectorOAuth,
  mockSlackConnectorOAuth,
} from "./helpers/api-bdd-connectors";
import { mockNotionConnectorOAuth } from "./helpers/api-bdd-workflows";
import { createChatConnectorAccessApi } from "./helpers/chat-connector-access";
import { okouTokenFromExecution } from "./helpers/chat-events-fixture";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { seedOrgMembership$ } from "./helpers/org-membership";
import { publicChatActor } from "./helpers/public-chat-actor";
import { mockSecretKmsHttp } from "./helpers/secret-kms-http";

const context = testContext();
const bdd = createBddApi(context);
const connectors = createConnectorBddApi(context);
const access = createChatConnectorAccessApi(context);
const accounts = setupApp({ context, routes: connectorAccountRoutes })(
  connectorAccountsContract,
);
const raw = setupRawAppRequest({ context, routes: connectorAccountRoutes });

const pullsUrl =
  "https://api.github.com/repos/owner/repo/pulls?state=open&labels=a%2Bb";
const messageUrl = "https://slack.com/api/chat.postMessage";
const message = { channel: "C1", text: "Hello" } as const;
const slack = { kind: "builtin", connectorSlug: "slack" } as const;
const github = { kind: "builtin", connectorSlug: "github" } as const;

function actor() {
  return { ...bdd.user(), orgId: `org_${randomUUID()}` };
}

async function workspaceOwner() {
  const owner = actor();
  context.mocks.clerk.directoryHttp.mockReturnValue(true);
  await createStore().set(
    seedOrgMembership$,
    { ...owner, role: "admin" },
    context.signal,
  );
  const emailId = `idn_${owner.userId}`;
  server.use(
    http.get(`https://api.clerk.com/v1/users/${owner.userId}`, () => {
      return HttpResponse.json({
        object: "user",
        id: owner.userId,
        created_at: Date.parse("2026-01-01T00:00:00Z"),
        primary_email_address_id: emailId,
        email_addresses: [
          {
            object: "email_address",
            id: emailId,
            email_address: owner.email,
            linked_to: [],
          },
        ],
      });
    }),
  );
  return owner;
}

async function enable(owner: ReturnType<typeof actor>, enabled = true) {
  await updateFeatureSwitchesForUser(context, owner, {
    [FeatureSwitchKey.ConnectorApiProxy]: enabled,
  });
}

async function connect(
  owner: ApiTestUser,
  slug:
    | "github"
    | "slack"
    | "notion"
    | "google-drive"
    | "google-calendar"
    | "google-contacts",
  userId = 42,
) {
  if (slug === "github") {
    mockGitHubConnectorOAuth({ userId, login: "user-" + userId });
  } else if (slug === "slack") {
    mockSlackConnectorOAuth();
  } else if (slug === "notion") {
    mockNotionConnectorOAuth({ botId: randomUUID() });
  } else {
    const scope = slug.slice("google-".length);
    mockGoogleDriveConnectorOAuth({
      grantedScope: `https://www.googleapis.com/auth/${scope} https://www.googleapis.com/auth/userinfo.email`,
    });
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
  const owner = await workspaceOwner();
  await connect(owner, "github");
  await connect(owner, "github", 43);
  const session = bdd.authenticate(owner);
  const listed = await accept(
    accounts.connections({ headers: session, query: github }),
    [200],
  );
  expect(listed.headers.has("x-okou-response-source")).toBeFalsy();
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
      expect(request.headers.has("x-client-trace")).toBeFalsy();
      return HttpResponse.json([{ number: 12 }]);
    }),
  );
  function list(headers: { authorization?: string }) {
    return accounts.proxyGet({
      params,
      query: github,
      headers: { ...headers, "x-okou-target-url": pullsUrl },
      extraHeaders: { cookie: "session=local", "X-Client-Trace": "okou-only" },
    });
  }
  const disabled = await accept(list(session), [404]);
  expect(disabled.headers.get("x-okou-response-source")).toBe("okou");
  await accept(list(cli), [404]);
  await enable(owner);
  await accept(
    accounts.proxyGet({
      params: { connectionId: randomUUID() },
      query: github,
      headers: { ...session, "x-okou-target-url": pullsUrl },
    }),
    [404],
  );
  const response = await accept(list(cli), [200]);
  await expect(response.json()).resolves.toStrictEqual([{ number: 12 }]);
  await accept(list(session), [200]);
  await access.applyPermissions(owner, {
    target: github,
    mode: "replace",
    grants: [{ permission: "__unknown__", action: "deny" }],
  });
  const denied = await accept(list(cli), [403]);
  expect(denied.headers.get("x-okou-response-source")).toBe("okou");
  await access.applyPermissions(owner, {
    target: github,
    mode: "replace",
    grants: [],
  });
  await enable(owner, false);
  await accept(list(cli), [404]);
  await accept(list(session), [404]);
  expect(calls).toStrictEqual([pullsUrl, pullsUrl]);
});

test("connector-account-proxy-002 enforces Slack writes up to the exact expiry and observes revocation with the same CLI token", async () => {
  const start = Date.parse("2026-06-01T08:00:00Z");
  mockNow(start);
  const owner = await workspaceOwner();
  const { id } = await connect(owner, "slack");
  await enable(owner);
  const headers = await cliHeaders(owner);
  const send = () => {
    return accounts.proxyPost({
      params: { connectionId: id },
      query: slack,
      headers: { ...headers, "x-okou-target-url": messageUrl },
      body: message,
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
  expect(messages).toStrictEqual([message, message, message]);
});

test("connector-account-proxy-003 rejects mismatched identity, workspace, connector and Runner credentials", async () => {
  const owner = await workspaceOwner();
  const { id } = await connect(owner, "github");
  const params = { connectionId: id };
  await enable(owner);
  for (const other of [
    { ...actor(), orgId: owner.orgId },
    { ...owner, orgId: actor().orgId },
  ]) {
    await enable(other);
    const otherAccount = await accept(
      accounts.proxyGet({
        params,
        query: github,
        headers: { ...bdd.authenticate(other), "x-okou-target-url": pullsUrl },
      }),
      [404],
    );
    await expect(otherAccount.json()).resolves.toMatchObject({
      error: { message: "Connector account not found" },
    });
  }
  await accept(
    accounts.proxyPost({
      params,
      query: slack,
      headers: { ...bdd.authenticate(owner), "x-okou-target-url": messageUrl },
      body: message,
    }),
    [404],
  );
  const chat = await publicChatActor(context, {
    actor: owner,
    stripeTransport: "http",
  });
  const run = await chat.sendChatRun(owner, { prompt: "List pull requests" });
  const execution = await chat.executionInput(run.runId);
  for (const value of [
    okouTokenFromExecution(execution),
    execution.sandboxToken,
  ]) {
    await accept(
      accounts.proxyGet({
        params,
        query: github,
        headers: {
          authorization: `Bearer ${value}`,
          "x-okou-target-url": pullsUrl,
        },
      }),
      [403],
    );
  }
});

test("connector-account-proxy-004 rejects destination, credential and decision overrides before dispatch", async () => {
  const owner = actor();
  const { id } = await connect(owner, "github");
  await enable(owner);
  const path = `/api/connector-accounts/${id}/proxy?kind=builtin&connectorSlug=github`;
  const headers = bdd.authenticate(owner);
  const target = { ...headers, "x-okou-target-url": pullsUrl };
  for (const url of [
    "https://other.example.test/",
    "//other.example.test",
    "http://api.github.com/user",
    "https://slack.com/api/team.info",
    "https://other.example.test@api.github.com/user",
    "https://api.github.com/a/%2e%2e/user",
    "https://api.github.com/user#fragment",
    "https://api.github.com/user?access_token=override",
  ]) {
    await accept(
      accounts.proxyGet({
        headers: { ...headers, "x-okou-target-url": url },
        query: github,
        params: { connectionId: id },
      }),
      [400],
    );
  }
  for (const name of [
    "aUtHoRiZaTiOn",
    "Cookie",
    "X-API-Key",
    "Host",
    "X-Forwarded-Host",
    "X-HTTP-Method-Override",
    "Transfer-Encoding",
    "Content-Length",
    "X-Amz-Security-Token",
    "Content-Type",
    "X-Okou-Target-URL",
    "Invalid_Name",
  ]) {
    await accept(
      accounts.proxyGet({
        headers: target,
        query: github,
        params: { connectionId: id },
        extraHeaders: { ["X-Okou-Forward-" + name]: "override" },
      }),
      [400],
    );
  }
  const reserved = await accept(
    accounts.proxyPost({
      headers: target,
      query: github,
      params: { connectionId: id },
      body: { token: "override" },
    }),
    [400],
  );
  await expect(reserved.json()).resolves.toMatchObject({
    error: { code: "BAD_REQUEST" },
  });
  for (const extra of [
    "customConnectorId=" + randomUUID(),
    "userId=" + owner.userId,
    "permission=allow",
  ]) {
    await accept(
      raw(path + "&" + extra, { method: "GET", headers: target }),
      [400],
    );
  }
  await accept(raw(path, { method: "POST", headers: { ...headers } }), [400]);
});

test("connector-account-proxy-005 matches Slack permissions only within the registered URL prefix", async () => {
  const owner = actor();
  const { id } = await connect(owner, "slack");
  await enable(owner);
  const calls: string[] = [];
  server.use(
    http.get("https://slack.com/api/:name", ({ request }) => {
      calls.push(request.url);
      return HttpResponse.json({ ok: true });
    }),
  );
  function read(url: string) {
    return accounts.proxyGet({
      params: { connectionId: id },
      query: slack,
      headers: { ...bdd.authenticate(owner), "x-okou-target-url": url },
    });
  }
  await accept(read("https://slack.com/team.info"), [400]);
  await accept(read("https://slack.com/api-extra/team.info"), [400]);
  await accept(read("https://slack.com/api/team.info"), [200]);
  // The shared test catalog names conversations.list, but not team.info.
  await accept(read("https://slack.com/api/conversations.list"), [200]);
  await access.applyPermissions(owner, {
    target: slack,
    mode: "replace",
    grants: [{ permission: "conversations:read", action: "deny" }],
  });
  await accept(read("https://slack.com/api/conversations.list"), [403]);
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
          headers: {
            "Retry-After": "Wed, 21 Oct 2026 07:28:00 GMT",
            "X-RateLimit-Remaining": "0",
            "RateLimit-Reset": "12",
            "Set-Cookie": "session=upstream",
          },
        },
      );
    }),
  );
  const response = await accept(
    accounts.proxyGet({
      params: { connectionId: id },
      query: github,
      headers: { ...bdd.authenticate(owner), "x-okou-target-url": pullsUrl },
    }),
    [429],
  );
  expect(response.headers.get("x-okou-response-source")).toBe("upstream");
  await expect(response.json()).resolves.toStrictEqual({
    message: "Rate limited",
  });
  expect(response.headers.get("retry-after")).toBe(
    "Wed, 21 Oct 2026 07:28:00 GMT",
  );
  expect(response.headers.get("x-ratelimit-remaining")).toBe("0");
  expect(response.headers.get("ratelimit-reset")).toBe("12");
  expect(response.headers.get("cache-control")).toBe("no-store");
  expect(response.headers.has("set-cookie")).toBeFalsy();
});

test("connector-account-proxy-007 never follows redirects or retries a failed write", async () => {
  const owner = actor();
  const { id } = await connect(owner, "github");
  await enable(owner);
  const headers = bdd.authenticate(owner);
  const request = {
    params: { connectionId: id },
    query: github,
    headers: {
      ...headers,
      "x-okou-target-url": "https://api.github.com/repos/owner/repo/issues",
    },
    body: { title: "Report" },
  };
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
  const redirect = await accept(accounts.proxyPost(request), [307]);
  expect(redirect.headers.has("location")).toBeFalsy();
  expect(redirect.headers.get("content-type")).toBe("text/html");
  expect(redirect.headers.get("x-content-type-options")).toBe("nosniff");
  expect(redirect.headers.get("content-security-policy")).toContain("sandbox");
  expect(redirect.headers.get("x-okou-response-source")).toBe("upstream");
  await expect(redirect.text()).resolves.toBe("<html>Redirect</html>");
  const failed = await accept(accounts.proxyPost(request), [502]);
  expect(failed.headers.get("x-okou-response-source")).toBe("okou");
  await expect(failed.json()).resolves.toMatchObject({
    error: { message: "Connector API request failed" },
  });
  expect(attempts).toBe(2);
});

// A provider may send some safe bytes before the stream fails. Keep every
// byte the caller saw so each case can rule out even a partial credential.
async function readUntilInterruption(response: Promise<Response>) {
  const { body: stream } = await accept(response, [200]);
  if (!stream) {
    throw new Error("Expected a provider response stream");
  }
  const chunks: Uint8Array[] = [];
  const reading = stream.pipeTo(
    new WritableStream({
      write(chunk) {
        chunks.push(chunk);
      },
    }),
  );
  await expect(reading).rejects.toBeInstanceOf(Error);
  return Buffer.concat(chunks).toString();
}

function chunkedJson(...parts: string[]) {
  return new HttpResponse(
    new ReadableStream({
      start(controller) {
        const encoder = new TextEncoder();
        for (const part of parts) {
          controller.enqueue(encoder.encode(part));
        }
        controller.close();
      },
    }),
    { headers: { "Content-Type": "application/json" } },
  );
}

test("connector-account-proxy-008 stops a credential echoed across response chunks", async () => {
  const owner = actor();
  const { id } = await connect(owner, "github");
  await enable(owner);
  server.use(
    http.get("https://api.github.com/repos/owner/repo/pulls", () => {
      return chunkedJson('{"reflected":"Bearer github-access-', 'code-42"}');
    }),
  );
  const received = await readUntilInterruption(
    accounts.proxyGet({
      params: { connectionId: id },
      query: github,
      headers: { ...bdd.authenticate(owner), "x-okou-target-url": pullsUrl },
    }),
  );
  expect('{"reflected":"Bearer '.startsWith(received)).toBeTruthy();
});

const gitlabUserUrl = "https://gitlab.com/api/v4/user";

async function connectGitlab(key: string) {
  const owner = actor();
  const target = { kind: "builtin", connectorSlug: "gitlab" } as const;
  function save(accessToken: string, account?: ConnectorAccountMutationIntent) {
    return connectors.connectManualGrant(
      owner,
      target.connectorSlug,
      "api-token",
      { accessToken },
      account,
    );
  }
  const { id } = await save(key);
  await enable(owner);
  function reconnect(value: string) {
    return save(value, { intent: "reconnect", connectionId: id });
  }
  function read() {
    return accounts.proxyGet({
      params: { connectionId: id },
      query: target,
      headers: {
        ...bdd.authenticate(owner),
        "x-okou-target-url": gitlabUserUrl,
      },
    });
  }
  return { owner, target, read, reconnect };
}

test("connector-account-proxy-009 applies the registered private header and API prefix for a manual account", async () => {
  const { read } = await connectGitlab("selected-gitlab-token");
  server.use(
    http.get(gitlabUserUrl, ({ request }) => {
      expect(request.headers.get("private-token")).toBe(
        "selected-gitlab-token",
      );
      expect(request.headers.has("authorization")).toBeFalsy();
      return HttpResponse.json({ username: "gitlab-user" });
    }),
  );
  const result = await accept(read(), [200]);
  await expect(result.json()).resolves.toStrictEqual({
    username: "gitlab-user",
  });
});

test("connector-account-proxy-010 binds a Basic template to the selected account's configured host and variables", async () => {
  const owner = actor();
  const { id } = await connectors.connectManualGrant(
    owner,
    "jira",
    "api-token",
    {
      email: "owner@example.test",
      apiToken: "selected-jira-token",
      domain: "acme.atlassian.net",
    },
  );
  await enable(owner);
  server.use(
    http.get("https://acme.atlassian.net/rest/api/3/myself", ({ request }) => {
      expect(request.headers.get("authorization")).toBe(
        "Basic " +
          Buffer.from("owner@example.test:selected-jira-token").toString(
            "base64",
          ),
      );
      return HttpResponse.json({ active: true });
    }),
  );
  function read(url: string) {
    return accounts.proxyGet({
      params: { connectionId: id },
      query: { kind: "builtin", connectorSlug: "jira" },
      headers: { ...bdd.authenticate(owner), "x-okou-target-url": url },
    });
  }
  await accept(read("https://other.atlassian.net/rest/api/3/myself"), [400]);
  const result = await accept(
    read("https://acme.atlassian.net/rest/api/3/myself"),
    [200],
  );
  await expect(result.json()).resolves.toStrictEqual({ active: true });
});

test("connector-account-proxy-011 checks the exact registered API and permission for multi-base accounts", async () => {
  const owner = actor();
  const { id } = await connect(owner, "notion");
  await enable(owner);
  const calls: [string, string | null][] = [];
  server.use(
    http.get("https://api.notion.com/v1/blocks/:id", ({ request }) => {
      expect(request.headers.get("authorization")).toBe(
        "Bearer notion-access-token",
      );
      calls.push([request.url, request.headers.get("Notion-Version")]);
      return HttpResponse.json({ id: "block" });
    }),
    http.get("https://files.notion.com/files/:id", ({ request }) => {
      calls.push([request.url, request.headers.get("Notion-Version")]);
      return HttpResponse.json({ id: "file" });
    }),
  );
  function read(url: string, headers?: Record<string, string>) {
    return accounts.proxyGet({
      params: { connectionId: id },
      query: { kind: "builtin", connectorSlug: "notion" },
      headers: { ...bdd.authenticate(owner), "x-okou-target-url": url },
      extraHeaders: headers,
    });
  }
  await accept(
    read("https://api.notion.com/v1/blocks/1", {
      "X-Okou-Forward-Notion-Version": "2022-06-28",
    }),
    [200],
  );
  await accept(read("https://api.notion.com/v1/blocks/1"), [200]);
  await accept(read("https://files.notion.com/files/1"), [200]);
  await accept(read("https://api.notion.com/v1/pages/1"), [403]);
  await accept(read("https://api.notion.com/files/1"), [403]);
  expect(calls).toStrictEqual([
    ["https://api.notion.com/v1/blocks/1", "2022-06-28"],
    ["https://api.notion.com/v1/blocks/1", null],
    ["https://files.notion.com/files/1", null],
  ]);
});

test("connector-account-proxy-012 denies before refresh and uses the refreshed token for one authorized request", async () => {
  const owner = actor();
  const start = now();
  mockNow(start);
  mockOptionalEnv("GOOGLE_OAUTH_CLIENT_ID", "proxy-drive-client");
  mockOptionalEnv("GOOGLE_OAUTH_CLIENT_SECRET", "test-confidential-secret");
  const { id } = await connect(owner, "google-drive");
  await enable(owner);
  const target = { kind: "builtin", connectorSlug: "google-drive" } as const;
  const provider = mockGoogleDriveConnectorOAuth({
    refreshOutcome: { type: "ok", accessToken: "refreshed-provider-token" },
  });
  const calls: string[] = [];
  server.use(
    http.get("https://www.googleapis.com/drive/v3/files", ({ request }) => {
      calls.push(request.headers.get("authorization") ?? "");
      return HttpResponse.json({ files: [] });
    }),
  );
  function read() {
    return accounts.proxyGet({
      params: { connectionId: id },
      query: target,
      headers: {
        ...bdd.authenticate(owner),
        "x-okou-target-url": "https://www.googleapis.com/drive/v3/files",
      },
    });
  }
  mockNow(start + 3550 * 1000);
  await access.applyPermissions(owner, {
    target,
    mode: "replace",
    grants: [{ permission: "__unknown__", action: "deny" }],
  });
  await accept(read(), [403]);
  expect(provider.refreshBodies).toHaveLength(0);
  await access.applyPermissions(owner, { target, mode: "replace", grants: [] });
  const driveSwitch = googleRemediationSwitch("google-drive");
  await updateFeatureSwitchesForUser(context, owner, { [driveSwitch]: true });
  await accept(read(), [403]);
  expect(provider.refreshBodies).toHaveLength(0);
  expect(calls).toStrictEqual([]);
  await updateFeatureSwitchesForUser(context, owner, { [driveSwitch]: false });
  await accept(read(), [200]);
  expect(provider.refreshBodies).toHaveLength(1);
  expect(calls).toStrictEqual(["Bearer refreshed-provider-token"]);
});

test.each([
  [
    "google-calendar",
    "https://www.googleapis.com/calendar/v3/users/me/calendarList",
    FeatureSwitchKey.GoogleCalendarOAuthRemediation,
  ],
  [
    "google-contacts",
    "https://people.googleapis.com/v1/people:searchContacts",
    FeatureSwitchKey.GoogleContactsOAuthRemediation,
  ],
] as const)(
  "connector-account-proxy-041 applies the independent MCP switch for %s",
  async (connectorSlug, url, rollout) => {
    const owner = actor();
    const { id } = await connect(owner, connectorSlug);
    await enable(owner);
    let calls = 0;
    server.use(
      http.get(url, () => {
        calls++;
        return HttpResponse.json({});
      }),
    );
    function read() {
      return accounts.proxyGet({
        params: { connectionId: id },
        query: { kind: "builtin", connectorSlug },
        headers: { ...bdd.authenticate(owner), "x-okou-target-url": url },
      });
    }
    await updateFeatureSwitchesForUser(context, owner, {
      [FeatureSwitchKey.GoogleOAuthRemediation]: false,
      [rollout]: true,
    });
    await accept(read(), [403]);
    expect(calls).toBe(0);
    await updateFeatureSwitchesForUser(context, owner, {
      [FeatureSwitchKey.GoogleOAuthRemediation]: true,
      [rollout]: false,
    });
    await accept(read(), [200]);
    expect(calls).toBe(1);
  },
);

const searchBase = "https://search.example.test/search";
const searchUrl = searchBase + "/find";

async function connectSearch(
  key: string,
  prefix = searchBase + "/",
  headerInjections: CustomConnectorHeaderInjection[] = [],
) {
  const owner = actor();
  context.mocks.dns.resolve4.mockResolvedValue(["93.184.216.34"]);
  context.mocks.dns.resolve6.mockResolvedValue([]);
  const custom = await connectors.createCustomConnector(owner, {
    kind: "http",
    slug: "_proxy-" + randomUUID(),
    displayName: "Search",
    authMode: "manual",
    fields: [
      { key: "secret", label: "Provider key", kind: "secret", required: true },
    ],
    headerInjections,
    queryInjections: [{ name: "api_key", valueTemplate: "{{secrets.secret}}" }],
    prefixTemplates: [prefix],
  });
  const target = { kind: "custom", customConnectorId: custom.id } as const;
  function save(value: string, account?: ConnectorAccountMutationIntent) {
    return connectors.setCustomConnectorValues(
      owner,
      custom.id,
      [{ key: "secret", kind: "secret", value }],
      account,
    );
  }
  const { connectionId } = await save(key);
  await enable(owner);
  function reconnect(value: string) {
    return save(value, { intent: "reconnect", connectionId });
  }
  function read(url = searchUrl, id = connectionId) {
    return accounts.proxyGet({
      params: { connectionId: id },
      query: target,
      headers: { ...bdd.authenticate(owner), "x-okou-target-url": url },
    });
  }
  return { owner, connectionId, target, read, reconnect };
}

test("connector-account-proxy-013 restricts custom query injection to the owning account and declared prefix", async () => {
  const { read, owner, target } = await connectSearch("custom-provider-key");
  const calls: string[] = [];
  server.use(
    http.get(searchUrl, ({ request }) => {
      const params = new URL(request.url).searchParams;
      expect(params.getAll("api_key")).toStrictEqual(["custom-provider-key"]);
      calls.push(params.get("q") ?? "");
      return HttpResponse.json({ matches: [] });
    }),
  );
  const url = searchUrl + "?q=test";
  await accept(read(url, randomUUID()), [404]);
  await accept(read("https://search.example.test/find?q=test"), [400]);
  await accept(read(searchBase + "/find?api_key=override"), [400]);
  context.mocks.dns.resolve4.mockResolvedValueOnce(["127.0.0.1"]);
  await accept(read(url), [403]);
  await accept(read(url), [200]);
  await access.applyPermissions(owner, {
    target,
    mode: "replace",
    grants: [{ permission: "__unknown__", action: "deny" }],
  });
  await accept(read(url), [403]);
  expect(calls).toStrictEqual(["test"]);
});

test("connector-account-proxy-014 signs the allowed AWS operation and rejects a subsequent permission change", async () => {
  const owner = actor();
  mockAwsExternalCodeProvider();
  const session = await connectors.startExternalCode(owner, "aws", "cli");
  await connectors.requestExternalCodeComplete(
    owner,
    "aws",
    {
      sessionId: session.sessionId,
      sessionToken: session.sessionToken,
      code: awsVerificationCode(session.authorizationUrl),
    },
    [200],
  );
  const { id } = await connectors.readDefaultBuiltinAccount(owner, "aws");
  await enable(owner);
  const base = "https://sts.us-east-1.amazonaws.com";
  const dynamo = "https://dynamodb.us-east-1.amazonaws.com";
  const identity = awsStsCallerIdentityXml();
  const sessionXml = [
    '<GetSessionTokenResponse xmlns="https://sts.amazonaws.com/doc/2011-06-15/">',
    "<GetSessionTokenResult><Credentials>",
    "<AccessKeyId>example-access-key</AccessKeyId>",
    "<SecretAccessKey>example-secret-key</SecretAccessKey>",
    "<SessionToken>example-session</SessionToken>",
    "<Expiration>2030-01-01T00:00:00Z</Expiration>",
    "</Credentials></GetSessionTokenResult>",
    "</GetSessionTokenResponse>",
  ].join("");
  let calls = 0;
  server.use(
    http.post(base + "/", async ({ request }) => {
      expect(request.headers.get("authorization")).toContain(
        "/us-east-1/sts/aws4_request",
      );
      // The two STS rules have the same base and different signing templates.
      const action =
        new URL(request.url).searchParams.get("Action") ??
        (await request.formData()).get("Action");
      calls++;
      if (action === "GetSessionToken") {
        expect(request.headers.has("x-amz-security-token")).toBeFalsy();
        return HttpResponse.xml(sessionXml);
      }
      expect(action).toBe("GetCallerIdentity");
      expect(request.headers.has("x-amz-security-token")).toBeTruthy();
      return HttpResponse.xml(identity);
    }),
    http.post(dynamo + "/", ({ request }) => {
      expect(request.headers.get("x-amz-target")).toBe(
        "DynamoDB_20120810.GetItem",
      );
      expect(request.headers.get("content-type")).toBe(
        "application/x-amz-json-1.0",
      );
      expect(request.headers.get("authorization")).toContain("x-amz-target");
      calls++;
      return HttpResponse.json({ Item: {} });
    }),
  );
  function send(
    headers?: Record<string, string>,
    action = "GetCallerIdentity",
  ) {
    return accounts.proxyPost({
      params: { connectionId: id },
      query: { kind: "builtin", connectorSlug: "aws" },
      headers: {
        ...bdd.authenticate(owner),
        "x-okou-target-url":
          base + "/?Action=" + action + "&Version=2011-06-15",
      },
      extraHeaders: headers,
    });
  }
  const target = { "X-Okou-Forward-X-Amz-Target": "DynamoDB_20120810.GetItem" };
  function getItem() {
    return accounts.proxyPost({
      params: { connectionId: id },
      query: { kind: "builtin", connectorSlug: "aws" },
      headers: { ...bdd.authenticate(owner), "x-okou-target-url": dynamo },
      extraHeaders: { ...target, "Content-Type": "application/x-amz-json-1.0" },
      body: { TableName: "example" },
    });
  }
  for (const [action, xml] of [
    ["GetCallerIdentity", identity],
    ["GetSessionToken", sessionXml],
  ] as const) {
    const sts = await accept(send(undefined, action), [200]);
    expect(sts.headers.get("content-type")).toContain("xml");
    expect(Buffer.from(await sts.arrayBuffer())).toStrictEqual(
      Buffer.from(xml),
    );
  }
  function signedForm(url: string) {
    return accounts.proxyPost({
      params: { connectionId: id },
      query: { kind: "builtin", connectorSlug: "aws" },
      headers: { ...bdd.authenticate(owner), "x-okou-target-url": url },
      body: new URLSearchParams({
        Action: "GetCallerIdentity",
        Version: "2011-06-15",
      }),
    });
  }
  const form = await accept(signedForm(base), [200]);
  await expect(form.text()).resolves.toBe(identity);
  await accept(signedForm(base + "/?Action=GetSessionToken"), [400]);
  await accept(send(target), [403]);
  await accept(send({ "X-Okou-Forward-x-amz-acl": "private" }), [403]);
  await accept(getItem(), [200]);
  await access.applyPermissions(owner, {
    target: { kind: "builtin", connectorSlug: "aws" },
    mode: "replace",
    grants: [
      "sts:get-caller-identity",
      "sts:get-caller-identity-alias",
      "dynamodb:get-item",
    ].map((permission) => {
      return { permission, action: "deny" as const };
    }),
  });
  await accept(send(), [403]);
  await accept(getItem(), [403]);
  await accept(signedForm(base), [403]);
  expect(calls).toBe(4);
});

test("connector-account-proxy-015 applies the selected API's path authentication and preserves repeated query keys", async () => {
  const owner = actor();
  const { id } = await connectors.connectManualGrant(
    owner,
    "test-subdomain",
    "api-token",
    { apiToken: "catalog-token", email: "bot@example.test", subdomain: "bot" },
  );
  await enable(owner);
  const base = "https://bots.example.test";
  const paths: string[] = [];
  server.use(
    http.get(base + "/*", ({ request }) => {
      paths.push(new URL(request.url).pathname);
      expect(request.headers.has("authorization")).toBeFalsy();
      expect(request.headers.has("x-client-trace")).toBeFalsy();
      expect(request.headers.get("content-type")).toBe("application/json");
      expect(new URL(request.url).searchParams.getAll("tag")).toStrictEqual([
        "one",
        "two",
      ]);
      return HttpResponse.json({ items: ["first"] });
    }),
  );
  function read(url: string, headers?: Record<string, string>) {
    return accounts.proxyGet({
      params: { connectionId: id },
      query: { kind: "builtin", connectorSlug: "test-subdomain" },
      headers: { ...bdd.authenticate(owner), "x-okou-target-url": url },
      extraHeaders: {
        "X-Okou-Forward-X-Client-Trace": "public-only",
        "Content-Type": "application/json",
        ...headers,
      },
    });
  }
  const url = base + "/items?tag=one&tag=two";
  await accept(read(url, { "X-Okou-Forward-Host": "not-allowed" }), [400]);
  const result = await accept(read(url), [200]);
  await expect(result.json()).resolves.toStrictEqual({ items: ["first"] });
  await accept(read(base + "?tag=one&tag=two"), [200]);
  expect(paths).toStrictEqual(["/botcatalog-token/items", "/botcatalog-token"]);
});

test("connector-account-proxy-016 refuses an MCP-only account with no HTTP permission", async () => {
  const owner = actor();
  const { id } = await connectors.connectManualGrant(
    owner,
    "manual-mcp",
    "api-token",
    { apiKey: "manual-mcp-secret" },
  );
  await enable(owner);
  let called = false;
  server.use(
    http.post("https://manual-mcp.example.test/*", () => {
      called = true;
      return HttpResponse.json({});
    }),
  );
  await accept(
    accounts.proxyPost({
      params: { connectionId: id },
      query: { kind: "builtin", connectorSlug: "manual-mcp" },
      headers: {
        ...bdd.authenticate(owner),
        "x-okou-target-url": "https://manual-mcp.example.test/",
      },
    }),
    [403],
  );
  expect(called).toBeFalsy();
});

async function connectOAuthRelay(
  refreshResponse: (attempt: number) => Response | Promise<Response>,
) {
  const owner = actor();
  const base = "https://relay.example.test/api";
  mockOAuthProviderDns(context, [base]);
  const provider = mockCustomConnectorOAuth2Provider(context, {
    initialExpiresIn: 3600,
    refreshResponse,
  });
  const custom = await connectors.createCustomConnector(owner, {
    displayName: "OAuth relay",
    prefixTemplates: [base + "/"],
    fields: [],
    headerInjections: [
      {
        name: "Authorization",
        valueTemplate: "Bearer {{oauth.access_token}}",
      },
    ],
    queryInjections: [],
    permissionBundleRef: "builtin:slack@1",
    authMode: "oauth",
    oauthConfig: {
      providerAdapter: "standard",
      clientId: "relay-client",
      authorizationUrl: provider.authorizationUrl,
      tokenUrl: provider.tokenUrl,
      tokenEndpointAuthMethod: "none",
      pkceMethod: "S256",
      scopes: ["chat.write"],
      authorizationParams: {},
    },
  });
  const url = await connectors.startCustomConnectorOAuth2(owner, custom.id);
  const state = new URL(url).searchParams.get("state");
  if (!state) {
    throw new Error("Missing OAuth state");
  }
  const completed =
    await connectors.completeCustomConnectorOAuth2CallbackResult({
      code: "relay-code",
      state,
    });
  expect(completed.body.status).toBe("success");
  const [account] = await connectors.listCustomConnectorAccounts(
    owner,
    custom.id,
  );
  if (!account) {
    throw new Error("Expected a custom OAuth connection");
  }
  await enable(owner);
  const calls: string[] = [];
  server.use(
    http.post(base + "/chat.postMessage", ({ request }) => {
      calls.push(request.headers.get("authorization") ?? "");
      return HttpResponse.json({ ok: true });
    }),
  );
  const connectionId = account.id;
  function send() {
    return accounts.proxyPost({
      params: { connectionId },
      query: { kind: "custom", customConnectorId: custom.id },
      headers: {
        ...bdd.authenticate(owner),
        "x-okou-target-url": base + "/chat.postMessage",
      },
      body: message,
    });
  }
  function setWriteAllowed(allowed: boolean) {
    return access.applyPermissions(owner, {
      target: { kind: "custom", customConnectorId: custom.id },
      mode: "replace",
      grants: allowed
        ? [{ permission: "chat:write", action: "allow", expiresIn: "1h" }]
        : [],
    });
  }
  return { provider, calls, send, setWriteAllowed };
}

test.each(["OAuth refresh", "DNS resolution"] as const)(
  "connector-account-proxy-017 rechecks a custom grant that expires during %s",
  async (phase) => {
    const start = now();
    mockNow(start);
    const { provider, calls, send, setWriteAllowed } = await connectOAuthRelay(
      () => {
        mockNow(start + 3_600_000);
        return HttpResponse.json({
          access_token: "rotated-token",
          token_type: "Bearer",
          expires_in: 3600,
        });
      },
    );
    await setWriteAllowed(true);
    mockNow(start + 3_599_999);
    if (phase === "DNS resolution") {
      context.mocks.dns.resolve4.mockImplementationOnce(() => {
        mockNow(start + 3_600_000);
        return Promise.resolve(["8.8.8.8"]);
      });
    }
    await accept(send(), [403]);
    expect(provider.tokenBodies).toHaveLength(
      phase === "DNS resolution" ? 1 : 2,
    );
    expect(calls).toStrictEqual([]);
    await setWriteAllowed(true);
    await accept(send(), [200]);
    expect(calls).toStrictEqual(["Bearer rotated-token"]);
  },
);

test("connector-account-proxy-018 stops a provider response containing a query credential in a link or JSON field", async () => {
  const { read } = await connectSearch('search~"credential');
  server.use(
    http.get(searchBase + "/page", ({ request }) => {
      return HttpResponse.json({ next: request.url });
    }),
    http.get(searchBase + "/details", ({ request }) => {
      return HttpResponse.json({
        key: new URL(request.url).searchParams.get("api_key"),
      });
    }),
  );
  const page = await readUntilInterruption(read(searchBase + "/page"));
  expect(`{"next":"${searchBase}/page?api_key=`.startsWith(page)).toBeTruthy();
  const details = await readUntilInterruption(read(searchBase + "/details"));
  expect('{"key":"'.startsWith(details)).toBeTruthy();
});

test.each(["slack", "github"] as const)(
  "connector-account-proxy-019 uses the remaining %s policy if a grant expires during credential decryption",
  async (slug) => {
    mockSecretKmsHttp();
    const start = now();
    mockNow(start);
    const owner = actor();
    const { id } = await connect(owner, slug);
    await enable(owner);
    const isWrite = slug === "slack";
    await access.applyPermissions(owner, {
      target: isWrite ? slack : github,
      mode: "replace",
      grants: [
        {
          permission: isWrite ? "chat:write" : "__unknown__",
          action: "allow",
          expiresIn: "1h",
        },
      ],
    });
    mockNow(start + 3_599_999);
    let calls = 0;
    function provider() {
      calls++;
      return HttpResponse.json({ ok: true });
    }
    server.use(
      http.post("https://kms.us-west-2.amazonaws.com/", ({ request }) => {
        if (request.headers.get("x-amz-target") === "TrentService.Decrypt") {
          mockNow(start + 3_600_000);
        }
        // Continue to the test KMS handler.
        return undefined;
      }),
      http.post("https://slack.com/api/chat.postMessage", provider),
      http.get("https://api.github.com/repos/owner/repo/pulls", provider),
    );
    const result = await (isWrite
      ? accounts.proxyPost({
          params: { connectionId: id },
          query: slack,
          headers: {
            ...bdd.authenticate(owner),
            "x-okou-target-url": messageUrl,
          },
          body: message,
        })
      : accounts.proxyGet({
          params: { connectionId: id },
          query: github,
          headers: {
            ...bdd.authenticate(owner),
            "x-okou-target-url": pullsUrl,
          },
        }));
    expect(now()).toBe(start + 3_600_000);
    expect(result.status).toBe(isWrite ? 403 : 200);
    expect(calls).toBe(isWrite ? 0 : 1);
  },
);

test.each([searchBase, searchBase + "/"])(
  "connector-account-proxy-020 preserves %s when calling the registered endpoint itself",
  async (prefix) => {
    const { read } = await connectSearch("custom-provider-key", prefix);
    const urls: string[] = [];
    server.use(
      http.get("https://search.example.test/*", ({ request }) => {
        urls.push(request.url);
        return HttpResponse.json({ matches: [] });
      }),
    );
    await accept(read(prefix + "?q=test"), [200]);
    expect(urls).toStrictEqual([
      prefix + "?q=test&api_key=custom-provider-key",
    ]);
  },
);

test("connector-account-proxy-021 preserves provider write statuses, empty bodies and errors through the contract client", async () => {
  const owner = actor();
  const { id } = await connect(owner, "github");
  await enable(owner);
  const headers = bdd.authenticate(owner);
  const params = { connectionId: id };
  const url = "https://api.github.com/repos/owner/repo/labels";
  server.use(
    http.post(url, () => {
      return HttpResponse.json(
        { id: 7 },
        { status: 201, headers: { Location: url + "/bug" } },
      );
    }),
    http.patch(url + "/bug", () => {
      return new HttpResponse(null, {
        status: 202,
        headers: { "Content-Type": "application/json" },
      });
    }),
    http.delete(url + "/bug", () => {
      return new HttpResponse(null, { status: 204 });
    }),
    http.get(url + "/bug", () => {
      return HttpResponse.json({ message: "Not Found" }, { status: 404 });
    }),
  );
  const created = await accept(
    accounts.proxyPost({
      params,
      query: github,
      headers: { ...headers, "x-okou-target-url": url },
      body: { name: "bug" },
    }),
    [201],
  );
  await expect(created.json()).resolves.toStrictEqual({ id: 7 });
  expect(created.headers.get("location")).toBe(url + "/bug");
  const label = {
    params,
    query: github,
    headers: { ...headers, "x-okou-target-url": url + "/bug" },
  };
  const accepted = await accept(
    accounts.proxyPatch({ ...label, body: { color: "ff0000" } }),
    [202],
  );
  expect(accepted.headers.get("content-type")).toBe("application/json");
  await expect(accepted.text()).resolves.toBe("");
  const deleted = await accept(accounts.proxyDelete(label), [204]);
  expect(deleted.body).toBeNull();
  expect(deleted.headers.get("x-okou-response-source")).toBe("upstream");
  const missing = await accept(accounts.proxyGet(label), [404]);
  await expect(missing.json()).resolves.toStrictEqual({ message: "Not Found" });
});

async function connectVersionedApi(
  base: string,
  headerInjections: CustomConnectorHeaderInjection[],
) {
  const owner = actor();
  mockOAuthProviderDns(context, [base]);
  const custom = await connectors.createCustomConnector(owner, {
    ...manualHttpCustomConnectorCreateBody({
      slug: "_proxy-" + randomUUID(),
      displayName: "Versioned API",
      prefixTemplates: [base],
    }),
    headerInjections,
  });
  const { connectionId } = await connectors.setCustomConnectorValues(
    owner,
    custom.id,
    [{ key: "secret", kind: "secret", value: "versioned-api-test-key" }],
  );
  await enable(owner);
  return (
    method: "GET" | "DELETE",
    url: string,
    headers?: Record<string, string>,
  ) => {
    return (method === "GET" ? accounts.proxyGet : accounts.proxyDelete)({
      params: { connectionId },
      query: { kind: "custom", customConnectorId: custom.id },
      headers: { ...bdd.authenticate(owner), "x-okou-target-url": url },
      extraHeaders: headers,
    });
  };
}

test("connector-account-proxy-022 forwards the caller's version and beta without inferring them from the operation", async () => {
  const base = "https://api.anthropic.com";
  const send = await connectVersionedApi(base, [
    { name: "x-api-key", valueTemplate: "{{secrets.secret}}" },
  ]);
  const calls: [string, string | null, string | null][] = [];
  server.use(
    http.all(base + "/v1/*", ({ request }) => {
      expect(request.headers.get("x-api-key")).toBe("versioned-api-test-key");
      calls.push([
        request.method,
        request.headers.get("anthropic-version"),
        request.headers.get("anthropic-beta"),
      ]);
      return HttpResponse.json({ ok: true });
    }),
  );
  const url = base + "/v1/agents/agent_1";
  await accept(
    send("GET", url, {
      "X-Okou-Forward-anthropic-version": "2023-06-01",
      "X-Okou-Forward-anthropic-beta": "managed-agents-2026-04-01",
    }),
    [200],
  );
  await accept(
    send("DELETE", url, {
      "X-Okou-Forward-anthropic-beta": "agent-api-2026-03-01",
    }),
    [200],
  );
  await accept(send("GET", url), [200]);
  expect(calls).toStrictEqual([
    ["GET", "2023-06-01", "managed-agents-2026-04-01"],
    ["DELETE", null, "agent-api-2026-03-01"],
    ["GET", null, null],
  ]);
});

test("connector-account-proxy-023 keeps business headers and gives configured headers case-insensitive precedence", async () => {
  const base = "https://provider.example.test";
  const send = await connectVersionedApi(base, [
    { name: "X-Account", valueTemplate: "{{secrets.secret}}" },
    { name: "x-api-version", valueTemplate: "v2" },
  ]);
  server.use(
    http.get(base + "/v1/users/me", ({ request }) => {
      expect(request.headers.get("x-account")).toBe("versioned-api-test-key");
      expect(request.headers.get("X-Api-Version")).toBe("v2");
      expect(request.headers.get("X-Client-Trace")).toBe("trace-123");
      expect(request.headers.get("If-Match")).toBe('"revision-1"');
      return HttpResponse.json({ object: "user" });
    }),
  );
  await accept(
    send("GET", base + "/v1/users/me", {
      "X-Okou-Forward-x-account": "override",
      "X-Okou-Forward-X-API-Version": "v1",
      "X-Okou-Forward-X-Client-Trace": "trace-123",
      "X-Okou-Forward-If-Match": '"revision-1"',
    }),
    [200],
  );
});

test.each([
  ["HoSt", "provider.example.test"],
  ["X-Forwarded-Host", "provider.example.test"],
  ["Content-Length", "0"],
  ["X-Http-Method-Override", "GET"],
])(
  "connector-account-proxy-024 rejects a connector template that sets %s before dispatch",
  async (name, valueTemplate) => {
    const base = "https://provider.example.test";
    const send = await connectVersionedApi(base, [
      { name: "Authorization", valueTemplate: "Bearer {{secrets.secret}}" },
      { name, valueTemplate },
    ]);
    let calls = 0;
    server.use(
      http.get(base + "/v1/items", () => {
        calls++;
        return HttpResponse.json({ items: [] });
      }),
    );
    await accept(send("GET", base + "/v1/items"), [400]);
    expect(calls).toBe(0);
  },
);

test.each([
  { type: "text/event-stream", chunk: 'data: {"state":"ready"}\n\n' },
  { type: "application/json", chunk: '{"id":9007199254740993}' },
])(
  "connector-account-proxy-025 delivers $type bytes before the provider closes the stream",
  async ({ type, chunk }) => {
    const { read } = await connectSearch("search-stream-key");
    const provider = new TransformStream<Uint8Array, Uint8Array>();
    server.use(
      http.get(searchBase + "/events", () => {
        return new HttpResponse(provider.readable, {
          headers: { "Content-Type": type },
        });
      }),
    );

    const response = await accept(read(searchBase + "/events"), [200]);
    expect(response.headers.get("content-type")).toBe(type);
    if (!response.body) {
      throw new Error("Expected an open provider stream");
    }
    const reader = response.body.getReader();
    const writer = provider.writable.getWriter();
    await writer.write(new TextEncoder().encode(chunk));
    const first = await reader.read();
    await writer.close();
    expect(new TextDecoder().decode(first.value)).toBe(chunk);
    expect((await reader.read()).done).toBeTruthy();
  },
);

test("connector-account-proxy-026 stops a credential starting inside an earlier partial match", async () => {
  const { read } = await connectSearch("key-key-value");
  server.use(
    http.get(searchBase + "/details", () => {
      // The second "key-" begins the credential. The first is a field prefix.
      return chunkedJson('{"label":"key-key-', 'key-value"}');
    }),
  );
  const received = await readUntilInterruption(read(searchBase + "/details"));
  expect('{"label":"key-'.startsWith(received)).toBeTruthy();
});

test("connector-account-proxy-027 completes OAuth refresh when the requesting client disconnects", async () => {
  const owner = actor();
  const start = now();
  mockNow(start);
  const { id } = await connect(owner, "google-drive");
  await enable(owner);
  mockNow(start + 3_550_000);
  const client = new AbortController();
  let refreshes = 0;
  const calls: string[] = [];
  server.use(
    http.post("https://oauth2.googleapis.com/token", () => {
      refreshes++;
      // The provider has rotated the token before the API can save it.
      client.abort();
      return HttpResponse.json({
        access_token: "rotated-drive-access",
        refresh_token: "rotated-drive-refresh",
        expires_in: 3600,
        token_type: "Bearer",
      });
    }),
    http.get("https://www.googleapis.com/drive/v3/files", ({ request }) => {
      calls.push(request.headers.get("authorization") ?? "");
      return HttpResponse.json({ files: [] });
    }),
  );

  function read(signal?: AbortSignal) {
    return accounts.proxyGet({
      params: { connectionId: id },
      query: { kind: "builtin", connectorSlug: "google-drive" },
      headers: {
        ...bdd.authenticate(owner),
        "x-okou-target-url": "https://www.googleapis.com/drive/v3/files",
      },
      fetchOptions: { signal },
    });
  }
  await accept(read(client.signal), [200]);
  await accept(read(), [200]);
  expect(refreshes).toBe(1);
  expect(calls).toStrictEqual([
    "Bearer rotated-drive-access",
    "Bearer rotated-drive-access",
  ]);
});

test.each([
  { lateRefresh: "invalid_grant", revoked: true },
  { lateRefresh: "invalid_grant", revoked: false },
  { lateRefresh: "success", revoked: true },
  { lateRefresh: "success", revoked: false },
])(
  "connector-account-proxy-028 checks the grant after another request rotates the token (late=$lateRefresh, revoked=$revoked)",
  async ({ lateRefresh, revoked }) => {
    const start = now();
    mockNow(start);
    const refreshing = createDeferredPromise<void>(context.signal);
    const resume = createDeferredPromise<void>(context.signal);
    const { calls, send, setWriteAllowed } = await connectOAuthRelay(
      async (attempt) => {
        if (attempt === 1) {
          refreshing.resolve();
          await resume.promise;
          if (lateRefresh === "invalid_grant") {
            return HttpResponse.json(
              { error: "invalid_grant" },
              { status: 400 },
            );
          }
        }
        return HttpResponse.json({
          access_token: attempt === 1 ? "late-token" : "rotated-token",
          refresh_token: attempt === 1 ? "late-refresh" : "rotated-refresh",
          token_type: "Bearer",
          expires_in: 3600,
        });
      },
    );
    await setWriteAllowed(true);
    mockNow(start + 3_550_000);
    const pending = send();
    await refreshing.promise;
    await accept(send(), [200]);
    if (revoked) {
      await setWriteAllowed(false);
    }
    resume.resolve();
    const result = await pending;
    expect(result.status).toBe(revoked ? 403 : 200);
    expect(calls).toStrictEqual(
      revoked
        ? ["Bearer rotated-token"]
        : ["Bearer rotated-token", "Bearer rotated-token"],
    );
  },
);

test("connector-account-proxy-029 preserves quoted Drive queries on equivalent HTTPS origins", async () => {
  const owner = actor();
  const { id } = await connect(owner, "google-drive");
  await enable(owner);
  const query = "name='Quarterly'";
  const calls: (string | null)[] = [];
  server.use(
    http.get("https://www.googleapis.com/drive/v3/files", ({ request }) => {
      calls.push(new URL(request.url).searchParams.get("q"));
      return HttpResponse.json({ files: [] });
    }),
  );
  for (const origin of [
    "https://www.googleapis.com",
    "https://WWW.googleapis.com:443",
  ]) {
    await accept(
      accounts.proxyGet({
        params: { connectionId: id },
        query: { kind: "builtin", connectorSlug: "google-drive" },
        headers: {
          ...bdd.authenticate(owner),
          "x-okou-target-url":
            origin + "/drive/v3/files?q=" + encodeURIComponent(query),
        },
      }),
      [200],
    );
  }
  expect(calls).toStrictEqual([query, query]);
});

test("connector-account-proxy-030 exposes provider pagination without handing the provider control of the Okou origin", async () => {
  const owner = actor();
  const { id } = await connect(owner, "github");
  await enable(owner);
  const next =
    '<https://api.github.com/repos/owner/repo/pulls?page=2>; rel="next"';
  server.use(
    http.get("https://api.github.com/repos/owner/repo/pulls", ({ request }) => {
      if (request.headers.get("if-none-match") === '"page-one"') {
        return new HttpResponse(null, { status: 304 });
      }
      return HttpResponse.json([{ number: 23 }], {
        headers: {
          Link: next,
          ETag: '"page-one"',
          "X-Next-Cursor": "cursor-two",
          "X-Next-Page-Token": "page-two",
          "X-Auth-Token": "provider-only",
          "X-RateLimit-Remaining": "54",
          "Access-Control-Allow-Origin": "*",
          "Access-Control-Expose-Headers": "*",
          "X-Okou-Session-Token-Expired": "1",
          "X-Okou-Response-Source": "okou",
          "Clear-Site-Data": '"cookies"',
          "Cache-Control": "public, max-age=120",
          "WWW-Authenticate": "Basic",
          Connection: "keep-alive, X-Internal",
          "X-Internal": "connection-only",
        },
      });
    }),
  );
  function list(extraHeaders: Record<string, string>) {
    return accounts.proxyGet({
      params: { connectionId: id },
      query: github,
      headers: { ...bdd.authenticate(owner), "x-okou-target-url": pullsUrl },
      extraHeaders: { origin, ...extraHeaders },
    });
  }
  const origin = "https://app.okou.ai";
  const response = await accept(list({}), [200]);
  await expect(response.json()).resolves.toStrictEqual([{ number: 23 }]);
  const { headers } = response;
  expect(headers.get("x-okou-response-source")).toBe("upstream");
  expect(headers.get("link")).toBe(next);
  expect(headers.get("etag")).toBe('"page-one"');
  expect(headers.get("x-next-cursor")).toBe("cursor-two");
  expect(headers.get("x-next-page-token")).toBe("page-two");
  expect(headers.has("x-auth-token")).toBeFalsy();
  expect(headers.get("access-control-allow-origin")).toBe(origin);
  const exposed = headers
    .get("access-control-expose-headers")
    ?.toLowerCase()
    .split(/,\s*/u);
  expect(exposed).toStrictEqual(
    expect.arrayContaining([
      "etag",
      "link",
      "x-next-cursor",
      "x-ratelimit-remaining",
      "x-okou-session-token-expired",
      "x-okou-response-source",
    ]),
  );
  expect(exposed).not.toContain("*");
  expect(headers.get("cache-control")).toBe("no-store, no-transform");
  expect(headers.has("x-okou-session-token-expired")).toBeFalsy();
  expect(headers.has("clear-site-data")).toBeFalsy();
  expect(headers.has("www-authenticate")).toBeFalsy();
  expect(headers.has("x-internal")).toBeFalsy();

  await accept(
    list({ "X-Okou-Forward-If-None-Match": headers.get("etag")! }),
    [304],
  );
});

test.each([
  { etag: 'W/"weak"', encoding: null },
  { etag: '"one", "two"', encoding: null },
  { etag: '"encoded"', encoding: "gzip" },
  { etag: '"private-key"', encoding: null },
])(
  "connector-account-proxy-042 keeps the default cache policy for $etag with encoding $encoding",
  async ({ etag, encoding }) => {
    const { read } = await connectSearch("private-key");
    server.use(
      http.get(searchUrl, () => {
        const headers = new Headers({ ETag: etag });
        if (encoding) {
          headers.set("Content-Encoding", encoding);
        }
        return HttpResponse.json({ ok: true }, { headers });
      }),
    );
    const response = await accept(read(), [200]);
    expect(response.headers.get("cache-control")).toBe("no-store");
    expect(response.headers.get("etag")).toBe(
      etag === '"private-key"' ? null : etag,
    );
  },
);

test("connector-account-proxy-031 drops credential echoes in headers while keeping safe metadata and the response body", async () => {
  const key = 'search~"credential';
  const { read } = await connectSearch(key);
  server.use(
    http.get(searchBase + "/items", ({ request }) => {
      return HttpResponse.json(
        { ok: true },
        {
          headers: {
            Link: `<${request.url}&page=2>; rel="next"`,
            "Content-Disposition":
              "attachment; filename*=UTF-8''" + encodeURIComponent(key),
            "X-Trace": key,
            ETag: '"safe"',
            "Content-Encoding": "identity",
          },
        },
      );
    }),
  );
  const response = await accept(read(searchBase + "/items"), [200]);
  const { headers } = response;
  expect(headers.has("link")).toBeFalsy();
  expect(headers.has("content-disposition")).toBeFalsy();
  expect(headers.has("x-trace")).toBeFalsy();
  expect(headers.get("etag")).toBe('"safe"');
  expect(headers.get("cache-control")).toBe("no-store, no-transform");
  await expect(response.json()).resolves.toStrictEqual({ ok: true });
});

test.each([
  {
    status: 200,
    type: "application/pdf",
    bytes: [37, 80, 68, 70, 255],
    filename: "doc.pdf",
  },
  {
    status: 200,
    type: "application/json; charset=utf-8",
    bytes: [123, 125],
    filename: "doc.json",
  },
  { status: 206, type: "application/json", bytes: [123, 34], filename: null },
])(
  "connector-account-proxy-032 streams $status $type downloads with their original metadata",
  async ({ status, type, bytes, filename }) => {
    const { read } = await connectSearch("file-api-key");
    const metadata = filename
      ? { "Content-Disposition": `attachment; filename="${filename}"` }
      : { "Content-Range": "bytes 0-1/128" };
    server.use(
      http.get(searchBase + "/export", () => {
        return new HttpResponse(new Uint8Array(bytes), {
          status,
          headers: { "Content-Type": type, ...metadata },
        });
      }),
    );
    const response = await accept(read(searchBase + "/export"), [status]);
    expect(response.headers.get("content-type")).toBe(type);
    for (const [name, value] of Object.entries(metadata)) {
      expect(response.headers.get(name)).toBe(value);
      expect(
        response.headers.get("access-control-expose-headers")?.toLowerCase(),
      ).toContain(name.toLowerCase());
    }
    expect(new Uint8Array(await response.arrayBuffer())).toStrictEqual(
      new Uint8Array(bytes),
    );
  },
);

test.each(["builtin", "custom"] as const)(
  "connector-account-proxy-033 stops a prepared %s request if the account key changed at grant expiry",
  async (kind) => {
    mockSecretKmsHttp();
    const start = now();
    mockNow(start);
    const { owner, target, read, reconnect } =
      kind === "custom"
        ? await connectSearch("old-key")
        : await connectGitlab("old-key");
    await access.applyPermissions(owner, {
      target,
      mode: "replace",
      grants: [{ permission: "__unknown__", action: "allow", expiresIn: "1h" }],
    });
    const decrypting = createDeferredPromise<void>(context.signal);
    const resume = createDeferredPromise<void>(context.signal);
    const calls: (string | null)[] = [];
    server.use(
      http.post(
        "https://kms.us-west-2.amazonaws.com/",
        async ({ request }) => {
          if (request.headers.get("x-amz-target") === "TrentService.Decrypt") {
            decrypting.resolve();
            await resume.promise;
          }
          return undefined;
        },
        { once: true },
      ),
      http.get(searchUrl, ({ request }) => {
        calls.push(new URL(request.url).searchParams.get("api_key"));
        return HttpResponse.json({ matches: [] });
      }),
      http.get(gitlabUserUrl, ({ request }) => {
        calls.push(request.headers.get("private-token"));
        return HttpResponse.json({ username: "gitlab-user" });
      }),
    );
    mockNow(start + 3_599_999);
    const pending = read();
    await decrypting.promise;
    mockNow(start + 3_600_000);
    await reconnect("new-key");
    resume.resolve();
    const result = await pending;
    expect({ status: result.status, calls }).toStrictEqual({
      status: 404,
      calls: [],
    });
    await accept(read(), [200]);
    expect(calls).toStrictEqual(["new-key"]);
  },
);

test("connector-account-proxy-034 forwards native form and JSON bytes and checks credential fields before dispatch", async () => {
  const { owner, connectionId, target } =
    await connectSearch("search-form-key");
  const received: { type: string | null; body: string }[] = [];
  server.use(
    http.post(searchUrl, async ({ request }) => {
      expect(new URL(request.url).searchParams.getAll("api_key")).toStrictEqual(
        ["search-form-key"],
      );
      received.push({
        type: request.headers.get("content-type"),
        body: await request.text(),
      });
      return HttpResponse.json({ ok: true });
    }),
  );
  function post(
    body: string | URLSearchParams | FormData,
    contentType?: string,
  ) {
    return accounts.proxyPost({
      params: { connectionId },
      query: target,
      headers: {
        ...bdd.authenticate(owner),
        "x-okou-target-url": searchUrl,
        "content-type": contentType,
      },
      body,
    });
  }
  const form = new URLSearchParams([
    ["tag", "first"],
    ["tag", "second"],
    ["q", "你好 +&"],
  ]);
  await accept(post(form), [200]);
  const encoded = "q=hello%20world&flag=&tag=a&tag=b";
  await accept(post(encoded, "application/x-www-form-urlencoded"), [200]);
  const json = ' { "quantity" : 1.00, "name": "example" }\n';
  await accept(post(json, "application/vendor+json"), [200]);
  await accept(post("not JSON", "application/json"), [400]);
  await accept(post('{"API_KEY":"caller"}', "application/vendor+json"), [400]);
  await accept(
    post("q=ok&%61ccess_token=caller", "application/x-www-form-urlencoded"),
    [400],
  );
  await accept(
    post("tag=1&Api_Key=caller", "application/x-www-form-urlencoded"),
    [400],
  );
  const invalid = new FormData();
  invalid.append("q", "test");
  invalid.append("api_key", "caller");
  await accept(post(invalid), [400]);
  await accept(post("not a form", "multipart/form-data"), [400]);
  expect(received).toStrictEqual([
    {
      type: "application/x-www-form-urlencoded;charset=UTF-8",
      body: form.toString(),
    },
    { type: "application/x-www-form-urlencoded", body: encoded },
    { type: "application/vendor+json", body: json },
  ]);
});

test("connector-account-proxy-035 preserves multipart fields, file bytes and caller boundaries", async () => {
  const { owner, connectionId, target } = await connectSearch("file-form-key");
  const params = { connectionId };
  const headers = {
    ...bdd.authenticate(owner),
    "x-okou-target-url": searchUrl,
  };
  const bytes = new Uint8Array([0, 127, 128, 255]);
  const file = new Blob([bytes], { type: "application/octet-stream" });
  const form = new FormData();
  form.append("tag", "first");
  form.append("file", file, "payload.bin");
  form.append("tag", "second");
  const type = "multipart/form-data; boundary=caller-boundary";
  const wire =
    '--caller-boundary\r\nContent-Disposition: form-data; name="q"\r\n\r\nsearch\r\n--caller-boundary--\r\n';
  server.use(
    http.post(searchUrl, async ({ request }) => {
      const data = await request.formData();
      const upload = data.get("file");
      if (!(upload instanceof File)) {
        throw new Error("Expected a file part");
      }
      return HttpResponse.json({
        name: upload.name,
        type: upload.type,
        tags: data.getAll("tag"),
        bytes: Array.from(new Uint8Array(await upload.arrayBuffer())),
      });
    }),
    http.patch(searchUrl, async ({ request }) => {
      return HttpResponse.json({
        type: request.headers.get("content-type"),
        body: await request.text(),
      });
    }),
  );
  const uploaded = await accept(
    accounts.proxyPost({ params, headers, query: target, body: form }),
    [200],
  );
  await expect(uploaded.json()).resolves.toStrictEqual({
    name: "payload.bin",
    type: file.type,
    tags: ["first", "second"],
    bytes: Array.from(bytes),
  });
  const exact = await accept(
    accounts.proxyPatch({
      params,
      query: target,
      headers: { ...headers, "content-type": type },
      body: wire,
    }),
    [200],
  );
  await expect(exact.json()).resolves.toStrictEqual({ type, body: wire });
});

test("connector-account-proxy-036 streams binary request bytes before the caller finishes uploading", async () => {
  const owner = actor();
  const { id } = await connect(owner, "github");
  await enable(owner);
  const url = "https://api.github.com/upload";
  const first = createDeferredPromise<void>(context.signal);
  server.use(
    http.put(url, async ({ request }) => {
      expect(request.headers.get("content-type")).toBe(
        "application/octet-stream",
      );
      expect(request.headers.get("authorization")).toBe(
        "Bearer github-access-code-42",
      );
      const bytes: number[] = [];
      for await (const part of request.body!) {
        if (bytes.length === 0) {
          first.resolve();
        }
        bytes.push(...part);
      }
      return HttpResponse.json(bytes);
    }),
  );
  const stream = new TransformStream<Uint8Array, Uint8Array>();
  const writer = stream.writable.getWriter();
  const response = accounts.proxyPut({
    params: { connectionId: id },
    query: github,
    headers: {
      ...bdd.authenticate(owner),
      "x-okou-target-url": url,
      "content-type": "application/octet-stream",
    },
    body: stream.readable,
  });
  const chunk = new Uint8Array([0, 1, 128, 255]);
  await writer.write(chunk);
  await first.promise;
  await writer.write(new Uint8Array([32, 0, 200]));
  await writer.close();
  const uploaded = await accept(response, [200]);
  await expect(uploaded.json()).resolves.toStrictEqual([...chunk, 32, 0, 200]);
});

test("connector-account-proxy-037 permits proxy preflight headers only on this path for trusted origins", async () => {
  const path = "/api/connector-accounts/" + randomUUID() + "/proxy";
  const origin = "https://app.okou.ai";
  function preflight(url: string, source: string) {
    return raw(url, {
      method: "OPTIONS",
      headers: {
        origin: source,
        "access-control-request-method": "PUT",
        "access-control-request-headers":
          "content-type, X-Okou-Target-URL, X-Okou-Forward-Notion-Version, x-unrelated",
      },
    });
  }
  const { headers } = await accept(preflight(path, origin), [204]);
  expect(headers.get("access-control-allow-origin")).toBe(origin);
  const allowed = headers
    .get("access-control-allow-headers")
    ?.toLowerCase()
    .split(/,\s*/u);
  expect(allowed).toStrictEqual(
    expect.arrayContaining([
      "content-type",
      "x-okou-target-url",
      "x-okou-forward-notion-version",
    ]),
  );
  expect(allowed).not.toContain("x-unrelated");
  const outside = await accept(
    preflight(path, "https://app.example.test"),
    [204],
  );
  expect(outside.headers.has("access-control-allow-origin")).toBeFalsy();
  const unrelated = await accept(
    preflight("/api/connector-accounts/connections", origin),
    [204],
  );
  const other = unrelated.headers
    .get("access-control-allow-headers")
    ?.toLowerCase();
  expect(other).not.toContain("x-okou-forward-");
  expect(other).not.toContain("x-okou-target-url");
});

test("connector-account-proxy-038 checks the actual byte count of streamed forms before sending", async () => {
  const owner = actor();
  const { id } = await connect(owner, "slack");
  await enable(owner);
  const chunk = new Uint8Array(1024 * 1024);
  let sent = 0;
  const stream = new ReadableStream<Uint8Array>({
    pull(controller) {
      controller.enqueue(chunk);
      if (++sent === 17) {
        controller.close();
      }
    },
  });
  const result = await accept(
    accounts.proxyPost({
      params: { connectionId: id },
      query: slack,
      headers: {
        ...bdd.authenticate(owner),
        "x-okou-target-url": messageUrl,
        "content-type": "application/x-www-form-urlencoded",
      },
      body: stream,
    }),
    [413],
  );
  await expect(result.json()).resolves.toMatchObject({
    error: { code: "PAYLOAD_TOO_LARGE" },
  });
});

test("connector-account-proxy-039 requires a fixed content type to match the inspected body", async () => {
  const { owner, connectionId, target } = await connectSearch(
    "fixed-type-key",
    searchBase + "/",
    [{ name: "Content-Type", valueTemplate: "application/json" }],
  );
  const calls: string[] = [];
  server.use(
    http.post(searchUrl, async ({ request }) => {
      calls.push(await request.text());
      return HttpResponse.json({ ok: true });
    }),
  );
  function post(type: string) {
    return accounts.proxyPost({
      params: { connectionId },
      query: target,
      headers: {
        ...bdd.authenticate(owner),
        "x-okou-target-url": searchUrl,
        "content-type": type,
      },
      body: '{"q":"example"}',
    });
  }
  await accept(post("text/plain"), [400]);
  await accept(post("application/json; charset=utf-8"), [200]);
  expect(calls).toStrictEqual(['{"q":"example"}']);
});

test("connector-account-proxy-040 distinguishes a provider 426 from an Okou version rejection before dispatch", async () => {
  const owner = actor();
  const { id } = await connect(owner, "github");
  await enable(owner);
  const origin = "https://app.okou.ai";
  let calls = 0;
  server.use(
    http.get("https://api.github.com/repos/owner/repo/pulls", () => {
      calls++;
      return HttpResponse.json(
        { error: "Client update required" },
        { status: 426, headers: { "X-Okou-Response-Source": "okou" } },
      );
    }),
  );
  function request(extraHeaders: Record<string, string>) {
    return accounts.proxyGet({
      params: { connectionId: id },
      query: github,
      headers: { ...bdd.authenticate(owner), "x-okou-target-url": pullsUrl },
      extraHeaders: { origin, ...extraHeaders },
    });
  }
  const local = await accept(
    request({ "X-Client-Type": "App", "X-Client-Version": "0.0.1" }),
    [426],
  );
  expect(calls).toBe(0);
  expect(local.headers.get("x-okou-response-source")).toBe("okou");
  const upstream = await accept(request({}), [426]);
  expect(calls).toBe(1);
  expect(upstream.headers.get("x-okou-response-source")).toBe("upstream");
  for (const response of [local, upstream]) {
    expect(response.headers.get("access-control-allow-origin")).toBe(origin);
    expect(
      response.headers.get("access-control-expose-headers")?.toLowerCase(),
    ).toContain("x-okou-response-source");
  }
});
