import { connectedConnectorsRoutes } from "../connected-connectors";
import { connectedConnectorsContract } from "@okouai/api-contracts/contracts/connected-connectors";
import { randomUUID } from "node:crypto";
import {
  customConnectorByIdContract,
  customConnectorsContract,
  customConnectorValuesContract,
} from "@okouai/api-contracts/contracts/custom-connectors";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { expect, test } from "vitest";
import { setupApp } from "../../../__tests__/test-helpers";
import { accept, testContext } from "../../../__tests__/test-context";
import { customConnectorsRoutes } from "../custom-connectors";
import { featureSwitchesRoutes } from "../feature-switches";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const app = setupApp({
  context,
  routes: [
    ...connectedConnectorsRoutes,
    ...customConnectorsRoutes,
    ...featureSwitchesRoutes,
  ],
});
const byId = app(customConnectorByIdContract);
const collection = app(customConnectorsContract);

function sessions() {
  const orgId = "org_" + randomUUID();
  const owner = "user_" + randomUUID();
  const member = "user_" + randomUUID();
  const admin = "user_" + randomUUID();
  function as(user: string) {
    createRouteMocks(context).clerk.session(
      user,
      orgId,
      user === admin ? "org:admin" : "org:member",
    );
    return { authorization: "Bearer clerk-session" };
  }
  async function enable(value: boolean) {
    await accept(
      app(featureSwitchesContract).update({
        headers: as(admin),
        body: {
          switches: { [FeatureSwitchKey.CustomConnectorSharing]: value },
        },
      }),
      [200],
    );
  }
  return { as, owner, member, admin, enable };
}

test("members share a private connector without granting management rights, including to admins", async () => {
  const { as, owner, member, admin, enable } = sessions();
  const body = {
    displayName: "Example",
    prefixTemplates: ["https://api.example.test/"],
    authMode: "manual" as const,
    fields: [
      { key: "token", kind: "secret" as const, label: "Token", required: true },
    ],
    headerInjections: [
      { name: "Authorization", valueTemplate: "Bearer {{secrets.token}}" },
    ],
    queryInjections: [],
  };
  await accept(collection.create({ headers: as(owner), body }), [403]);
  await enable(true);
  const created = await accept(
    collection.create({ headers: as(owner), body }),
    [201],
  );
  expect(created.body.access).toStrictEqual({ mode: "private", owner: true });
  const params = { id: created.body.id };
  async function share(mode: "viewer" | "editor" | "private") {
    await accept(
      byId.share({ params, headers: as(owner), body: { mode } }),
      [204],
    );
  }
  await accept(byId.get({ params, headers: as(admin) }), [404]);
  expect(
    (await accept(collection.list({ headers: as(member) }), [200])).body
      .connectors,
  ).toStrictEqual([]);
  await share("viewer");
  expect(
    (await accept(byId.get({ params, headers: as(member) }), [200])).body
      .access,
  ).toStrictEqual({ mode: "viewer", owner: false });
  await accept(byId.update({ params, headers: as(member), body }), [403]);
  const connected = async () => {
    return (
      await accept(
        app(connectedConnectorsContract).list({ headers: as(member) }),
        [200],
      )
    ).body.customConnectors;
  };
  await accept(
    app(customConnectorValuesContract).set({
      params,
      headers: as(member),
      body: {
        values: [{ key: "token", kind: "secret", value: "example" }],
        account: { intent: "add" },
      },
    }),
    [200],
  );
  await expect(connected()).resolves.toMatchObject([{ id: params.id }]);
  await share("editor");
  const renamed = await accept(
    byId.update({
      params,
      headers: as(member),
      body: { ...body, displayName: "Edited" },
    }),
    [200],
  );
  expect(renamed.body.storageVersion).toBe(created.body.storageVersion);
  const redirected = {
    ...body,
    prefixTemplates: ["https://other.example.test/"],
  };
  await accept(
    byId.update({
      params,
      headers: as(member),
      body: { ...redirected, storageVersion: created.body.storageVersion },
    }),
    [400],
  );
  const updated = await accept(
    byId.update({
      params,
      headers: as(member),
      body: redirected,
    }),
    [200],
  );
  expect(updated.body.storageVersion).toBe(created.body.storageVersion + 1);
  for (const actor of [member, admin]) {
    await accept(
      byId.share({ params, headers: as(actor), body: { mode: "private" } }),
      [403],
    );
    await accept(byId.delete({ params, headers: as(actor) }), [403]);
  }
  await share("private");
  await expect(connected()).resolves.toStrictEqual([]);
  await accept(byId.get({ params, headers: as(member) }), [404]);
  await accept(
    app(customConnectorValuesContract).set({
      params,
      headers: as(member),
      body: {
        values: [{ key: "token", kind: "secret", value: "value" }],
        account: { intent: "add" },
      },
    }),
    [404],
  );
  await enable(false);
  expect(
    (await accept(byId.get({ headers: as(owner), params }), [200])).body
      .definitionReadOnly,
  ).toBeTruthy();
  await accept(byId.get({ params, headers: as(admin) }), [404]);
  await accept(byId.delete({ params, headers: as(admin) }), [403]);
  await accept(
    byId.share({ params, headers: as(owner), body: { mode: "editor" } }),
    [404],
  );
  await enable(true);
  await accept(byId.delete({ params, headers: as(owner) }), [204]);
});

test("a shared OAuth editor must supply a new client secret when changing providers", async () => {
  const { as, owner, member, enable } = sessions();
  await enable(true);
  const config = {
    providerAdapter: "standard" as const,
    clientId: "shared-client",
    authorizationUrl: "https://identity.example.test/oauth/authorize",
    tokenUrl: "https://identity.example.test/oauth/token",
    tokenEndpointAuthMethod: "client_secret_post" as const,
    pkceMethod: "S256" as const,
    scopes: ["read"],
    authorizationParams: {},
  };
  const body = {
    displayName: "Shared OAuth",
    prefixTemplates: ["https://shared.example.test/"],
    fields: [],
    headerInjections: [
      { name: "Authorization", valueTemplate: "Bearer {{oauth.access_token}}" },
    ],
    queryInjections: [],
    authMode: "oauth" as const,
    oauthConfig: config,
  };
  const created = await accept(
    collection.create({
      headers: as(owner),
      body: { ...body, oauthConfig: { ...config, clientSecret: randomUUID() } },
    }),
    [201],
  );
  const params = { id: created.body.id };
  await accept(
    byId.share({ params, headers: as(owner), body: { mode: "editor" } }),
    [204],
  );
  const oauthConfig = {
    ...config,
    tokenUrl: "https://other.example.test/token",
  };
  await accept(
    byId.update({
      params,
      headers: as(member),
      body: { ...body, oauthConfig },
    }),
    [400],
  );
  const updated = await accept(
    byId.update({
      params,
      headers: as(member),
      body: {
        ...body,
        oauthConfig: { ...oauthConfig, clientSecret: randomUUID() },
      },
    }),
    [200],
  );
  expect(updated.body.storageVersion).toBe(created.body.storageVersion + 1);
});
