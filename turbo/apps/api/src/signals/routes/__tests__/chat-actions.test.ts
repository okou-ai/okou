import { retiredIosApprovalRoutes } from "../retired-ios-approvals";
import {
  createConnectorBddApi,
  mockSlackConnectorOAuth,
} from "./helpers/api-bdd-connectors";
import { createChatConnectorAccessApi } from "./helpers/chat-connector-access";
import { randomUUID } from "node:crypto";
import { expect } from "vitest";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitchesRoutes } from "../feature-switches";
import { chatActionsContract } from "@okouai/api-contracts/contracts/chat-actions";
import { chatConnectorAccessContract } from "@okouai/api-contracts/contracts/chat-connector-access";
import { builtinConnectorManualGrantContract } from "@okouai/api-contracts/contracts/connectors";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp, setupRawAppRequest } from "../../../__tests__/test-helpers";
import { createRouteMocks } from "./helpers/route-test";
import { builtinConnectorsRoutes } from "../connectors";
import { chatConnectorAccessRoutes } from "../chat-connector-access";
import { chatActionsRoutes } from "../chat-actions";
import { createRunExecutionCredentials } from "./helpers/run-execution-credentials";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createBddApi } from "./helpers/api-bdd";

const context = testContext();
const headers = { authorization: "Bearer clerk-session" } as const;
const target = { kind: "builtin", connectorSlug: "openai" } as const;
async function pending() {
  const user = "user_" + randomUUID(),
    org = "org_" + randomUUID();
  const login = (u: string, o: string) => {
    return createRouteMocks(context).clerk.session(u, o, "org:member");
  };
  login(user, org);
  const client = setupApp({ context, routes: chatActionsRoutes })(
    chatActionsContract,
  );
  const policies = setupApp({ context, routes: chatConnectorAccessRoutes })(
    chatConnectorAccessContract,
  );
  const connected = await accept(
    setupApp({ context, routes: builtinConnectorsRoutes })(
      builtinConnectorManualGrantContract,
    ).connect({
      headers,
      params: { connectorSlug: "openai" },
      body: {
        authMethod: "api-token",
        values: { apiKey: "sk-test-" + randomUUID() },
        account: { intent: "add", displayName: "Work" },
      },
    }),
    [200],
  );
  const connectionId = connected.body.connectionId;
  await accept(
    policies.updateAccountPolicy({
      headers,
      params: { connectionId },
      body: { target, policy: "deny" },
    }),
    [200],
  );
  const created = await accept(
    client.create({
      headers,
      body: {
        schemaVersion: 1,
        request: {
          actionType: "connector.account",
          arguments: { target, connectionId },
        },
      },
    }),
    [201],
  );
  const params = { actionId: created.body.actionId };
  const policy = async () => {
    return (
      await accept(policies.accountPolicies({ headers, query: target }), [200])
    ).body[0];
  };
  return {
    client,
    params,
    connectionId,
    user,
    org,
    login,
    policy,
    url: created.body.url,
  };
}
test("binds the URL to the approver and organization and leaves the account disabled on preview", async () => {
  const { client, params, user, org, login, url, policy } = await pending();
  expect(url).toBe("http://localhost:3002/actions/" + params.actionId);
  expect(
    (await accept(client.get({ headers, params }), [200])).body.status,
  ).toBe("pending");
  await accept(
    client.decide({
      headers,
      params,
      body: { choice: "approve", duration: "30d" },
    }),
    [409],
  );
  await expect(policy()).resolves.toMatchObject({ enabled: false });
  for (const [u, o] of [
    ["user_" + randomUUID(), org],
    [user, "org_" + randomUUID()],
  ] as const) {
    login(u, o);
    await accept(client.get({ headers, params }), [404]);
    await accept(
      client.decide({
        headers,
        params,
        body: { choice: "approve", duration: "1h" },
      }),
      [404],
    );
  }
  login(user, org);
  await expect(policy()).resolves.toMatchObject({ enabled: false });
});
test("retired account approval leaves the live Action pending and the grant disabled", async () => {
  const { client, params, connectionId, policy } = await pending();
  const response = await setupRawAppRequest({
    context,
    routes: retiredIosApprovalRoutes,
  })(`/api/connector-account-access/${connectionId}/approve`, {
    method: "POST",
    headers: { ...headers, "content-type": "application/json" },
    body: JSON.stringify({ target, expiresIn: "always" }),
  });
  expect(response.status).toBe(404);
  expect(response.body).toMatchObject({
    error: { code: "NOT_FOUND" },
  });
  await expect(policy()).resolves.toMatchObject({ enabled: false });
  expect(
    (await accept(client.get({ headers, params }), [200])).body.status,
  ).toBe("pending");
  await accept(
    client.decide({
      headers,
      params,
      body: { choice: "approve", duration: "1h" },
    }),
    [200],
  );
  await expect(policy()).resolves.toMatchObject({ enabled: true });
});

test("commits one decision under concurrent submissions and never extends a grant on replay", async () => {
  const { client, params, policy } = await pending();
  const approve = () => {
    return accept(
      client.decide({
        headers,
        params,
        body: { choice: "approve", duration: "1h" },
      }),
      [200],
    );
  };
  const results = await Promise.all(Array.from({ length: 6 }, approve));
  expect(
    results.map((r) => {
      return r.body.status;
    }),
  ).toStrictEqual(
    Array.from({ length: 6 }, () => {
      return "approved";
    }),
  );
  const granted = await policy();
  expect(granted).toMatchObject({
    enabled: true,
    expiresAt: expect.any(String),
  });
  await accept(
    client.decide({
      headers,
      params,
      body: { choice: "approve", duration: "always" },
    }),
    [200],
  );
  await expect(policy()).resolves.toStrictEqual(granted);
});
test("cannot reverse a rejection from another client", async () => {
  const { client, params, policy } = await pending();
  await accept(
    client.decide({ headers, params, body: { choice: "deny" } }),
    [200],
  );
  const result = await accept(
    client.decide({
      headers,
      params,
      body: { choice: "approve", duration: "always" },
    }),
    [200],
  );
  expect(result.body.status).toBe("denied");
  await expect(policy()).resolves.toMatchObject({ enabled: false });
});

const runs = createRunExecutionCredentials(context);
test("a Gmail review keeps the sender visible and lists files without offering a grant", async () => {
  const actor = createBddApi(context).user();
  const run = await runs.forActor(actor);
  const client = setupApp({ context, routes: chatActionsRoutes })(
    chatActionsContract,
  );
  const created = await accept(
    client.create({
      headers: { authorization: "Bearer " + run.token },
      body: {
        schemaVersion: 1,
        presentation: {
          title: "Compare the invoice totals",
          description: "Check the December statement",
          details: ["Compare net and gross amounts"],
          groups: [{ title: "Checks", items: [{ label: "Currency" }] }],
        },
        request: {
          actionType: "gmail.attachment",
          arguments: {
            connectionId: randomUUID(),
            messageId: "abcd",
            sender: "billing@example.com",
            filenames: ["invoice.pdf", "items.csv"],
          },
        },
      },
    }),
    [201],
  );
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    "org:member",
  );
  const params = { actionId: created.body.actionId };
  const review = await accept(
    client.get({ headers, params, query: { details: "grouped" } }),
    [200],
  );
  expect(review.body.dialog).toMatchObject({
    description: "From billing@example.com",
    details: [],
    reviewRequired: true,
    actions: [{ id: "continue" }],
    groups: [
      {
        type: "group",
        icon: "file",
        items: [{ label: "invoice.pdf" }, { label: "items.csv" }],
      },
      {
        title: "Agent · Task context",
        items: [
          { label: "Compare the invoice totals" },
          { label: "Check the December statement" },
          { label: "Compare net and gross amounts" },
        ],
      },
      {
        type: "group",
        title: "Agent · Checks",
        items: [{ label: "Currency" }],
      },
    ],
  });
  const legacy = await accept(client.get({ headers, params }), [200]);
  expect(legacy.body.dialog).toStrictEqual({
    title: "Review Gmail attachments",
    description: "invoice.pdf, items.csv",
    reviewRequired: true,
    details: [],
    actions: [{ id: "continue" }],
  });
});

test("a disabled presentation switch preserves the server dialog for a client that sends copy", async () => {
  const actor = createBddApi(context).user();
  const run = await runs.forActor(actor);
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    "org:member",
  );
  const switches = setupApp({ context, routes: featureSwitchesRoutes })(
    featureSwitchesContract,
  );
  await accept(
    switches.update({
      headers,
      body: { switches: { [FeatureSwitchKey.ApprovalPresentation]: false } },
    }),
    [200],
  );
  const client = setupApp({ context, routes: chatActionsRoutes })(
    chatActionsContract,
  );
  const created = await accept(
    client.create({
      headers: { authorization: "Bearer " + run.token },
      body: {
        schemaVersion: 1,
        request: { actionType: "browser.authorize", arguments: {} },
        presentation: {
          title: "Inspect the order",
          details: ["Review delivery"],
        },
      },
    }),
    [201],
  );
  const review = await accept(
    client.get({
      headers,
      params: { actionId: created.body.actionId },
      query: { details: "grouped" },
    }),
    [200],
  );
  expect(review.body.dialog).toStrictEqual({
    title: "Allow cloud browser access?",
    description: "Use the cloud browser in this chat.",
    details: [],
    actions: [{ id: "approve", durations: [] }, { id: "deny" }],
    reviewRequired: false,
  });
});

test("an agent cannot supply decisions or bypass review through the presentation", async () => {
  const actor = createBddApi(context).user();
  const run = await runs.forActor(actor);
  const client = setupApp({ context, routes: chatActionsRoutes })(
    chatActionsContract,
  );
  const presentation = {
    title: "Check orders",
    reviewRequired: false,
    actions: [{ id: "approve" }],
  };
  const result = await accept(
    client.create({
      headers: { authorization: "Bearer " + run.token },
      body: {
        schemaVersion: 1,
        request: { actionType: "browser.authorize", arguments: {} },
        presentation,
      },
    }),
    [400],
  );
  expect(result.status).toBe(400);
});

test("queues one input from the authenticated run without a client callback", async () => {
  const actor = createBddApi(context).user();
  const run = await runs.forActor(actor);
  const client = setupApp({ context, routes: chatActionsRoutes })(
    chatActionsContract,
  );
  const resumePrompt = "Resume the browser task after approval";
  const created = await accept(
    client.create({
      headers: { authorization: "Bearer " + run.token },
      body: {
        schemaVersion: 1,
        request: { actionType: "browser.authorize", arguments: {} },
        presentation: {
          title: "Inspect the order",
          details: ["Check delivery", "Check taxes"],
        },
        resumePrompt,
      },
    }),
    [201],
  );
  const params = { actionId: created.body.actionId };
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    "org:member",
  );
  const read = await accept(
    client.get({ headers, params, query: { details: "grouped" } }),
    [200],
  );
  expect(read.body.dialog).toMatchObject({
    title: "Allow cloud browser access?",
    groups: [
      {
        title: "Agent · Task context",
        items: [
          { label: "Inspect the order" },
          { label: "Check delivery" },
          { label: "Check taxes" },
        ],
      },
    ],
    reviewRequired: true,
    actions: [{ id: "approve", durations: [] }, { id: "deny" }],
  });
  const decide = () => {
    return accept(
      client.decide({ headers, params, body: { choice: "approve" } }),
      [200],
    );
  };
  const results = await Promise.all([decide(), decide()]);
  for (const result of results) {
    expect(result.body).toMatchObject({
      continued: true,
      threadId: run.threadId,
    });
  }
  const events = await createChatFilesBddApi(context).listThreadEventRows(
    actor,
    run.threadId,
  );
  expect(
    events.filter((e) => {
      return JSON.stringify(e).includes(resumePrompt);
    }),
  ).toHaveLength(1);
});

test("accepts only the authenticated connection matching the requested service", async () => {
  const actor = createBddApi(context).user();
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    "org:member",
  );
  const client = setupApp({ context, routes: chatActionsRoutes })(
    chatActionsContract,
  );
  const create = async (connectorSlug: "openai" | "github") => {
    return (
      await accept(
        client.create({
          headers,
          body: {
            schemaVersion: 1,
            request: {
              actionType: "connector.connect",
              arguments: { connectorSlug },
            },
          },
        }),
        [201],
      )
    ).body.actionId;
  };
  const other = await create("github");
  const id = await create("openai");
  const connect = (actionId: string) => {
    return accept(
      setupApp({ context, routes: builtinConnectorsRoutes })(
        builtinConnectorManualGrantContract,
      ).connect({
        headers,
        extraHeaders: { "X-Okou-Chat-Action": actionId },
        params: { connectorSlug: "openai" },
        body: {
          authMethod: "api-token",
          values: { apiKey: "sk-test-" + randomUUID() },
          account: { intent: "add", displayName: actionId.slice(0, 8) },
        },
      }),
      [200],
    );
  };
  const status = async (actionId: string) => {
    return (await accept(client.get({ headers, params: { actionId } }), [200]))
      .body.status;
  };
  await connect(other);
  await expect(status(other)).resolves.toBe("pending");
  await connect(id);
  await expect(status(id)).resolves.toBe("completed");
});

test("a connector permission batch grants only missing scopes and preserves the earlier expiry on replay", async () => {
  const actor = createBddApi(context).user();
  const connectors = createConnectorBddApi(context);
  mockSlackConnectorOAuth();
  const started = await connectors.startOauth(actor, "slack", "oauth");
  const state = new URL(started.authorizationUrl).searchParams.get("state");
  if (!state) {
    throw new Error("Missing Slack OAuth state");
  }
  const saved = await connectors.completeOauthCallbackResult("slack", {
    state,
    code: randomUUID(),
  });
  expect(saved.body.status).toBe("success");
  const access = createChatConnectorAccessApi(context);
  const account = { kind: "builtin", connectorSlug: "slack" } as const;
  await access.applyPermissions(actor, {
    target: account,
    mode: "patch",
    grants: [{ permission: "chat:write", action: "allow", expiresIn: "24h" }],
  });
  const before = await access.readPermissions(actor, account);
  const client = setupApp({ context, routes: chatActionsRoutes })(
    chatActionsContract,
  );
  const create = (permission: string) => {
    return client.create({
      headers,
      body: {
        schemaVersion: 1,
        request: {
          actionType: "connector.permission",
          arguments: {
            items: [
              { connectorSlug: "slack", permission: "chat:write" },
              { connectorSlug: "slack", permission },
            ],
          },
        },
      },
    });
  };
  await accept(create("slack:not-a-permission"), [409]);
  const created = await accept(create("conversations:read"), [201]);
  const params = { actionId: created.body.actionId };
  const review = await accept(client.get({ headers, params }), [200]);
  expect(review.body.dialog).toMatchObject({
    reviewRequired: true,
    details: [
      "Slack messages can be sent as you.",
      "slack · chat:write",
      "slack · conversations:read",
    ],
  });
  const grouped = await accept(
    client.get({ headers, params, query: { details: "grouped" } }),
    [200],
  );
  expect(grouped.body.dialog).toMatchObject({
    reviewRequired: true,
    details: ["Slack messages can be sent as you."],
    groups: [
      {
        type: "group",
        title: "slack",
        items: [{ label: "chat:write" }, { label: "conversations:read" }],
      },
    ],
  });
  await expect(access.readPermissions(actor, account)).resolves.toStrictEqual(
    before,
  );
  const approve = () => {
    return accept(
      client.decide({
        headers,
        params,
        body: { choice: "approve", duration: "1h" },
      }),
      [200],
    );
  };
  const [decision] = await Promise.all([approve(), approve()]);
  expect(decision.body.dialog.details).toStrictEqual(
    expect.arrayContaining([
      "Previously allowed · Original expiry retained · slack · chat:write",
      expect.stringMatching(/^New grants expire · .* UTC$/u),
    ]),
  );
  const granted = await access.readPermissions(actor, account);
  expect(granted.grants).toHaveLength(2);
  expect(granted.grants).toStrictEqual(
    expect.arrayContaining([
      ...before.grants,
      {
        permission: "conversations:read",
        action: "allow",
        expiresAt: expect.any(String),
      },
    ]),
  );
  await approve();
  await expect(access.readPermissions(actor, account)).resolves.toStrictEqual(
    granted,
  );
});
