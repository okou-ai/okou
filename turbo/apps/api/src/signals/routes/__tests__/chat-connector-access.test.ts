import { chatThreadConnectorSelectionContract } from "@okouai/api-contracts/contracts/chat-threads";
import { chatThreadConnectorSelectionRoutes } from "../chat-threads-connector-selections";
import { randomUUID } from "node:crypto";
import { describe, expect, it } from "vitest";
import { chatConnectorAccessContract } from "@okouai/api-contracts/contracts/chat-connector-access";
import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { chatConnectorAccessRoutes } from "../chat-connector-access";
import { connectedConnectorsRoutes } from "../connected-connectors";
import { connectorAccountRoutes } from "../connector-accounts";
import { createBddApi } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createConnectorBddApi } from "./helpers/api-bdd-connectors";
import { createRunExecutionCredentials } from "./helpers/run-execution-credentials";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const bdd = createBddApi(context);
const chat = createChatFilesBddApi(context);
const connectors = createConnectorBddApi(context);
const tokenFor = createRunExecutionCredentials(context).okouToken;
const mocks = createRouteMocks(context);
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const target = { kind: "builtin", connectorSlug: "openai" } as const;

function client() {
  return setupApp({
    context,
    routes: [...chatConnectorAccessRoutes, ...connectedConnectorsRoutes],
  })(chatConnectorAccessContract);
}
function accounts() {
  return setupApp({ context, routes: connectorAccountRoutes })(
    connectorAccountsContract,
  );
}
async function ownerWithThread({ actor = bdd.user() } = {}) {
  bdd.acceptStorageWrites();

  const thread = await chat.createThread(actor, {});
  mocks.clerk.session(actor.userId, actor.orgId, actor.orgRole);
  return { actor, threadId: thread.id };
}
async function addAccount(actor: ReturnType<typeof bdd.user>, name: string) {
  return await connectors.connectManualGrant(
    actor,
    "openai",
    "api-token",
    { apiKey: `key-${name}` },
    { intent: "add", displayName: name },
  );
}
async function setPolicy(connectionId: string, enabled: boolean) {
  return await accept(
    client().updateAccountPolicy({
      headers,
      params: { connectionId },
      body: { target, policy: enabled ? "allow-always" : "deny" },
    }),
    [200],
  );
}
async function threadAccess(threadId: string) {
  return (
    await accept(
      client().getThread({ headers, params: { threadId }, query: target }),
      [200],
    )
  ).body;
}

describe("Chat connector account configuration", () => {
  it("aggregates owned identities and Chat preferences, and refreshes an exact target", async () => {
    const owner = await ownerWithThread();
    const a = await addAccount(owner.actor, "Work");
    const b = await addAccount(owner.actor, "Personal");
    const custom = await connectors.createCustomConnector(owner.actor, {
      kind: "http",
      displayName: "Private service",
      prefixTemplates: ["https://private.example.test/"],
      authMode: "none",
      fields: [],
      headerInjections: [],
      queryInjections: [],
    });
    await connectors.setCustomConnectorValues(owner.actor, custom.id, []);
    const params = { threadId: owner.threadId };
    await accept(
      setupApp({ context, routes: chatThreadConnectorSelectionRoutes })(
        chatThreadConnectorSelectionContract,
      ).update({
        headers,
        params: { id: owner.threadId },
        body: { target, connectionId: b.id },
      }),
      [200],
    );
    await accept(
      client().updateAccountPolicy({
        headers,
        params: { connectionId: a.id },
        body: { target, policy: "deny" },
      }),
      [200],
    );
    const member = await accept(
      client().memberOverview({ headers, query: {} }),
      [200],
    );
    expect(member.body).toHaveLength(2);
    const memberBuiltin = await accept(
      client().memberOverviewTarget({
        headers,
        query: target,
      }),
      [200],
    );
    expect(memberBuiltin.body).toStrictEqual([
      {
        target,
        label: "OpenAI",
        icon: expect.any(Object),
        hasPermissions: expect.any(Boolean),
        accounts: [
          {
            connectionId: a.id,
            displayName: "Work",
            authMethod: "api-token",
            externalId: null,
            externalUsername: null,
            externalEmail: null,
            enabled: false,
          },
          {
            connectionId: b.id,
            displayName: "Personal",
            authMethod: "api-token",
            externalId: null,
            externalUsername: null,
            externalEmail: null,
            enabled: true,
          },
        ],
      },
    ]);
    expect(member.body).toContainEqual(memberBuiltin.body[0]);
    const existing = await accept(
      client().overview({ headers, query: params }),
      [200],
    );
    expect(existing.body).toHaveLength(2);
    const builtin = existing.body.find((entry) => {
      return entry.target.kind === "builtin";
    });
    expect(builtin).toMatchObject({
      target,
      label: "OpenAI",
      currentConnectionId: b.id,
    });
    expect(builtin?.accounts).toStrictEqual([
      {
        connectionId: a.id,
        displayName: "Work",
        authMethod: "api-token",
        externalId: null,
        externalUsername: null,
        externalEmail: null,
        isDefault: true,
        defaultEnabled: false,
        overrideEnabled: null,
        enabled: false,
      },
      {
        connectionId: b.id,
        displayName: "Personal",
        authMethod: "api-token",
        externalId: null,
        externalUsername: null,
        externalEmail: null,
        isDefault: false,
        defaultEnabled: true,
        overrideEnabled: null,
        enabled: true,
      },
    ]);
    expect(
      existing.body.find((entry) => {
        return entry.target.kind === "custom";
      }),
    ).toMatchObject({
      target: { kind: "custom", customConnectorId: custom.id },
      label: "Private service",
      icon: null,
      hasPermissions: false,
    });
    const singleCustom = await accept(
      client().overviewTarget({
        headers,
        query: { ...params, kind: "custom", customConnectorId: custom.id },
      }),
      [200],
    );
    expect(singleCustom.body.connector).toStrictEqual(
      existing.body.find((entry) => {
        return entry.target.kind === "custom";
      }),
    );
    const single = await accept(
      client().overviewTarget({ headers, query: { ...target, ...params } }),
      [200],
    );
    expect(single.body.connector).toStrictEqual(builtin);
    const access = await threadAccess(owner.threadId);
    expect(single.body.connector?.currentConnectionId).toBe(
      access.currentConnectionId,
    );
    expect(
      single.body.connector?.accounts.map(
        ({
          authMethod: _method,
          externalId: _id,
          externalUsername: _username,
          externalEmail: _email,
          ...preference
        }) => {
          return preference;
        },
      ),
    ).toStrictEqual(access.accounts);
    const draft = await accept(
      client().overview({ headers, query: {} }),
      [200],
    );
    expect(
      draft.body.find((entry) => {
        return entry.target.kind === "builtin";
      }),
    ).toMatchObject({
      currentConnectionId: b.id,
      accounts: [
        expect.objectContaining({ enabled: false, overrideEnabled: null }),
        expect.objectContaining({ enabled: true, overrideEnabled: null }),
      ],
    });
    const extra = await connectors.createCustomConnector(owner.actor, {
      kind: "http",
      displayName: "Another service",
      prefixTemplates: ["https://another.example.test/"],
      authMode: "none",
      fields: [],
      headerInjections: [],
      queryInjections: [],
    });
    await connectors.setCustomConnectorValues(owner.actor, extra.id, []);
    const grown = await accept(
      client().overview({ headers, query: params }),
      [200],
    );
    expect(grown.body).toHaveLength(3);
    await accept(
      client().updateAccountPolicy({
        headers,
        params: { connectionId: b.id },
        body: { target, policy: "deny" },
      }),
      [200],
    );
    expect(
      (
        await accept(
          client().overviewTarget({ headers, query: { ...target, ...params } }),
          [200],
        )
      ).body.connector?.currentConnectionId,
    ).toBeNull();
    await accept(
      accounts().delete({
        headers,
        params: { connectionId: a.id },
        body: { target },
      }),
      [200],
    );
    await accept(
      accounts().delete({
        headers,
        params: { connectionId: b.id },
        body: { target },
      }),
      [200],
    );
    expect(
      (
        await accept(
          client().overviewTarget({ headers, query: { ...target, ...params } }),
          [200],
        )
      ).body.connector,
    ).toBeNull();
  });

  it("guides a stale client to refresh while preserving the saved member policy", async () => {
    const { actor, threadId } = await ownerWithThread();
    const account = await addAccount(actor, "Work");
    await setPolicy(account.id, false);

    const api = client();
    const inventory = await accept(
      api.accountDefaults({ headers, query: target }),
      [200],
    );
    expect(inventory.body).toStrictEqual([]);
    const override = await accept(
      api.setThreadOverride({
        headers,
        params: { threadId, connectionId: account.id },
        body: { target, enabled: true },
      }),
      [404],
    );
    const defaults = await accept(
      api.updateAccountDefault({
        headers,
        params: { connectionId: account.id },
        body: { target, enabled: false },
      }),
      [404],
    );

    expect(override.body.error.message).toContain("Refresh Okou");
    expect(defaults.body.error.message).toContain("Refresh Okou");
    await expect(threadAccess(threadId)).resolves.toMatchObject({
      available: false,
      accounts: [
        {
          connectionId: account.id,
          defaultEnabled: false,
          overrideEnabled: null,
          enabled: false,
        },
      ],
    });
  });

  it("isolates overview reads by member, organization and Chat ownership", async () => {
    const owner = await ownerWithThread();
    await addAccount(owner.actor, "Owner");

    const other = await ownerWithThread({
      actor: bdd.user({ orgId: owner.actor.orgId }),
    });
    await addAccount(other.actor, "Other member");
    await addAccount(
      bdd.user({ userId: owner.actor.userId }),
      "Other organization",
    );
    mocks.clerk.session(
      owner.actor.userId,
      owner.actor.orgId,
      owner.actor.orgRole,
    );
    const overview = await accept(
      client().overview({ headers, query: { threadId: owner.threadId } }),
      [200],
    );
    expect(
      overview.body.flatMap((entry) => {
        return entry.accounts.map((account) => {
          return account.displayName;
        });
      }),
    ).toStrictEqual(["Owner"]);
    await accept(
      client().overview({ headers, query: { threadId: other.threadId } }),
      [404],
    );
    await accept(
      client().overviewTarget({
        headers,
        query: { ...target, threadId: other.threadId },
      }),
      [404],
    );
    expect(
      (
        await accept(
          client().overviewTarget({
            headers,
            query: { kind: "custom", customConnectorId: randomUUID() },
          }),
          [200],
        )
      ).body.connector,
    ).toBeNull();
  });

  it("rejects foreign accounts, Chats and mismatched targets", async () => {
    const owner = await ownerWithThread();
    const a = await addAccount(owner.actor, "Owner");
    expect(
      (
        await accept(
          accounts().connection({
            headers,
            params: { connectionId: a.id },
            query: target,
          }),
          [200],
        )
      ).body.id,
    ).toBe(a.id);

    const other = await ownerWithThread({
      actor: bdd.user({ orgId: owner.actor.orgId }),
    });
    const foreign = await addAccount(other.actor, "Foreign");
    const otherOrg = await addAccount(
      bdd.user({ userId: owner.actor.userId }),
      "Other organization",
    );
    mocks.clerk.session(
      owner.actor.userId,
      owner.actor.orgId,
      owner.actor.orgRole,
    );
    for (const connectionId of [foreign.id, otherOrg.id, randomUUID()]) {
      await accept(
        client().updateAccountPolicy({
          headers,
          params: { connectionId },
          body: { target, policy: "deny" },
        }),
        [404],
      );
    }
    await accept(
      client().updateAccountPolicy({
        headers,
        params: { connectionId: a.id },
        body: {
          target: { kind: "builtin", connectorSlug: "slack" },
          policy: "deny",
        },
      }),
      [404],
    );
    await accept(
      client().getThread({
        headers,
        params: { threadId: other.threadId },
        query: target,
      }),
      [404],
    );
    expect((await threadAccess(owner.threadId)).currentConnectionId).toBe(a.id);
  });

  it("does not let an agent with a real Run credential self-enable an account", async () => {
    const owner = await ownerWithThread();
    const a = await addAccount(owner.actor, "Denied");
    await setPolicy(a.id, false);
    const token = await tokenFor(owner.actor);
    const rejected = await accept(
      client().updateAccountPolicy({
        headers: { authorization: `Bearer ${token}` },
        params: { connectionId: a.id },
        body: { target, policy: "allow-always" },
      }),
      [403],
    );
    expect(rejected.body.error.code).toBe("FORBIDDEN");
    mocks.clerk.session(
      owner.actor.userId,
      owner.actor.orgId,
      owner.actor.orgRole,
    );
    await expect(threadAccess(owner.threadId)).resolves.toMatchObject({
      available: false,
      currentConnectionId: null,
    });
  });
});
