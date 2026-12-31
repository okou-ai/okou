import { chatConnectorAccessContract } from "@okouai/api-contracts/contracts/chat-connector-access";
import { randomUUID } from "node:crypto";
import {
  connectorSyncContract,
  type ConnectorSyncPage,
} from "@okouai/api-contracts/contracts/connector-sync";
import { test, expect } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { connectedConnectorsRoutes } from "../connected-connectors";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import {
  createConnectorBddApi,
  manualHttpCustomConnectorCreateBody,
} from "./helpers/api-bdd-connectors";
import { createChatConnectorAccessApi } from "./helpers/chat-connector-access";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const bdd = createBddApi(context);
const connectors = createConnectorBddApi(context);
const access = createChatConnectorAccessApi(context);
const target = { kind: "builtin", connectorSlug: "gitlab" } as const;
function request(actor: ApiTestUser, previous?: ConnectorSyncPage) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  const client = setupApp({ context, routes: connectedConnectorsRoutes })(
    connectorSyncContract,
  );
  return client.read({
    headers: { authorization: "Bearer clerk-session" },
    query: previous
      ? {
          accountsSince: previous.accounts.throughSeq,
          permissionsSince: previous.permissions.throughSeq,
        }
      : {},
  });
}

async function read(actor: ApiTestUser, previous?: ConnectorSyncPage) {
  return (await accept(request(actor, previous), [200])).body;
}

test("a signed-in member cannot read the directory while sync is off", async () => {
  const owner = bdd.user();
  await connectors.updateFeatureSwitches(owner, { connectorLocalSync: false });
  const response = await accept(request(owner), [404]);
  expect(response.status).toBe(404);
});

test("replays default promotion and permission reset independently without sending credentials", async () => {
  const owner = bdd.user();
  await connectors.updateFeatureSwitches(owner, { connectorLocalSync: true });
  const empty = await read(owner);
  const accessToken = randomUUID();
  const first = await connectors.connectManualGrant(
    owner,
    "gitlab",
    "api-token",
    { accessToken },
  );
  const second = await connectors.connectManualGrant(
    owner,
    "gitlab",
    "api-token",
    { accessToken: randomUUID() },
    { intent: "add", displayName: "Work" },
  );
  const added = await read(owner, empty);
  expect(
    added.accounts.upserts
      .map((row) => {
        return row.id;
      })
      .sort(),
  ).toStrictEqual([first.id, second.id].sort());
  expect(added.accounts.reset).toBeFalsy();
  expect(JSON.stringify(added)).not.toContain(accessToken);
  await connectors.setDefaultBuiltinConnectorAccount(
    owner,
    "gitlab",
    second.id,
  );
  await access.setPolicy(owner, { target, connectionId: first.id }, false);
  const changed = await read(owner, added);
  expect(changed.accounts.upserts).toStrictEqual(
    expect.arrayContaining([
      expect.objectContaining({
        id: first.id,
        isDefault: false,
        chatAccessAllowed: false,
      }),
      expect.objectContaining({ id: second.id, isDefault: true }),
    ]),
  );
  await access.applyPermissions(owner, {
    target,
    mode: "patch",
    grants: [{ permission: "__unknown__", action: "allow", expiresIn: "1h" }],
  });
  const granted = await read(owner, changed);
  expect(granted.accounts.upserts).toStrictEqual([]);
  expect(granted.permissions.upserts).toMatchObject([
    {
      connectorSlug: "gitlab",
      permission: "__unknown__",
      action: "allow",
      expiresAt: expect.any(String),
    },
  ]);
  await connectors.deleteBuiltinConnectorAccount(owner, "gitlab", second.id);
  const removed = await read(owner, granted);
  expect(removed.accounts.deletes).toStrictEqual([second.id]);
  expect(removed.accounts.upserts).toMatchObject([
    { id: first.id, isDefault: true },
  ]);
  expect(removed.permissions.throughSeq).toBe(granted.permissions.throughSeq);
  await access.applyPermissions(owner, { target, mode: "replace", grants: [] });
  const cleared = await read(owner, removed);
  expect(cleared.permissions.deletes).toStrictEqual(
    granted.permissions.upserts.map((row) => {
      return row.id;
    }),
  );
  const reset = await read(owner);
  expect(reset.accounts.upserts).toStrictEqual(removed.accounts.upserts);
  expect(reset.permissions.upserts).toStrictEqual([]);
});

test("isolates the member's built-in streams from custom grants, colleagues and other workspaces", async () => {
  const owner = bdd.user();
  await connectors.updateFeatureSwitches(owner, { connectorLocalSync: true });
  const initial = await read(owner);
  const definition = await connectors.createCustomConnector(
    owner,
    manualHttpCustomConnectorCreateBody({
      displayName: "Slack relay",
      prefixTemplates: ["https://relay.example.test/"],
      permissionBundleRef: "builtin:slack@1",
    }),
  );
  await connectors.setCustomConnectorValues(owner, definition.id, [
    { key: "secret", kind: "secret", value: randomUUID() },
  ]);
  await access.applyPermissions(owner, {
    target: { kind: "custom", customConnectorId: definition.id },
    mode: "patch",
    grants: [{ permission: "chat:write", action: "deny" }],
  });
  for (const other of [
    bdd.user({ orgId: owner.orgId }),
    bdd.user({ userId: owner.userId }),
  ]) {
    await connectors.connectManualGrant(other, "gitlab", "api-token", {
      accessToken: randomUUID(),
    });
    await access.applyPermissions(other, {
      target,
      mode: "patch",
      grants: [{ permission: "__unknown__", action: "deny" }],
    });
  }
  await expect(read(owner)).resolves.toStrictEqual(initial);
});

test("a local directory gets catalog labels and only live custom identities, including with no saved slugs", async () => {
  const owner = bdd.user();
  const account = await connectors.connectManualGrant(
    owner,
    "gitlab",
    "api-token",
    {
      accessToken: randomUUID(),
    },
  );
  const definition = await connectors.createCustomConnector(
    owner,
    manualHttpCustomConnectorCreateBody({
      displayName: "Team relay",
      prefixTemplates: ["https://relay.example.test/"],
    }),
  );
  await connectors.setCustomConnectorValues(owner, definition.id, [
    { key: "secret", kind: "secret", value: randomUUID() },
  ]);
  createRouteMocks(context).clerk.session(
    owner.userId,
    owner.orgId,
    owner.orgRole,
  );
  const client = setupApp({ context, routes: connectedConnectorsRoutes })(
    chatConnectorAccessContract,
  );
  async function overview(directorySlugs?: string) {
    const response = await accept(
      client.memberOverview({
        headers: { authorization: "Bearer clerk-session" },
        query: { directorySlugs },
      }),
      [200],
    );
    return response.body;
  }
  const custom = await overview("");
  expect(custom).toMatchObject([
    {
      target: { kind: "custom", customConnectorId: definition.id },
      integrationManaged: false,
      accounts: [expect.objectContaining({ connectionId: expect.any(String) })],
    },
  ]);
  await expect(overview("gitlab,gitlab")).resolves.toMatchObject([
    { target, label: "GitLab", accounts: [] },
    ...custom,
  ]);
  const installed = await overview();
  expect(installed).toMatchObject([
    { target, accounts: [{ connectionId: account.id }] },
    { target: custom[0]?.target, accounts: custom[0]?.accounts },
  ]);
  expect(installed[1]).not.toHaveProperty("integrationManaged");
});
