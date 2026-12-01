import { randomUUID } from "node:crypto";
import { connectedConnectorsContract } from "@okouai/api-contracts/contracts/connected-connectors";
import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import { connectorCheckContract } from "@okouai/api-contracts/contracts/connector-check";
import type { ConnectorRuntimeTarget } from "@okouai/api-contracts/contracts/runners";
import { expect, test } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { connectedConnectorsRoutes } from "../connected-connectors";
import { connectorAccountRoutes } from "../connector-accounts";
import { connectorCheckRoutes } from "../connector-check";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createConnectorBddApi } from "./helpers/api-bdd-connectors";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { okouTokenFromExecution } from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const api = createBddApi(context);
const connectors = createConnectorBddApi(context);
const runs = createRunsApi(context);
const directory = setupApp({ context, routes: connectedConnectorsRoutes })(
  connectedConnectorsContract,
);
const diagnostics = setupApp({ context, routes: connectorCheckRoutes })(
  connectorCheckContract,
);
const accounts = setupApp({ context, routes: connectorAccountRoutes })(
  connectorAccountsContract,
);
const gitlab = { kind: "builtin", connectorSlug: "gitlab" } as const;
const empty = Object.freeze({ builtinConnectors: [], customConnectors: [] });
const lookupBase = "https://docs-fixture.example.com/v1";
const lookupUrl = `${lookupBase}/release-notes`;
const secretField = Object.freeze({
  key: "token",
  label: "Service token",
  kind: "secret" as const,
  required: true,
});

function bearer(token: string) {
  return { authorization: `Bearer ${token}` };
}

function session(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return bearer("clerk-session");
}

function customTarget(customConnectorId: string): ConnectorRuntimeTarget {
  return { kind: "custom", customConnectorId };
}

function createLookup(
  actor: ApiTestUser,
  displayName: string,
  secret?: string,
) {
  return connectors.createCustomConnector(actor, {
    kind: "http",
    slug: `_release-docs-${randomUUID()}`,
    displayName,
    authMode: secret ? "manual" : "none",
    fields: secret ? [secretField] : [],
    headerInjections: secret
      ? [{ name: "Authorization", valueTemplate: "Bearer {{secrets.token}}" }]
      : [],
    queryInjections: [],
    prefixTemplates: [`${lookupBase}/`],
  });
}

async function saveLookup(actor: ApiTestUser, name: string, secret?: string) {
  const definition = await createLookup(actor, name, secret);
  await connectors.setCustomConnectorValues(
    actor,
    definition.id,
    secret
      ? [{ key: secretField.key, kind: secretField.kind, value: secret }]
      : [],
  );
  return definition;
}

function addGitlab(actor: ApiTestUser) {
  return connectors.connectManualGrant(actor, "gitlab", "api-token", {
    accessToken: `test-access-${randomUUID()}`,
  });
}

function brief(definition: { id: string; slug: string; displayName: string }) {
  return {
    id: definition.id,
    slug: definition.slug,
    displayName: definition.displayName,
    permissionBundleRef: null,
    integrationManaged: false,
  };
}

async function saved(headers: ReturnType<typeof bearer>) {
  const response = await accept(directory.list({ headers }), [200]);
  expect(response.headers.get("cache-control")).toBe("no-store");
  return response.body;
}

function expectDirectory(
  body: Awaited<ReturnType<typeof saved>>,
  definition: Parameters<typeof brief>[0],
) {
  expect(body.builtinConnectors).toStrictEqual([
    {
      slug: "gitlab",
      label: "GitLab",
      icon: expect.any(Object),
      hasPermissions: expect.any(Boolean),
    },
  ]);
  expect(body.customConnectors).toStrictEqual([brief(definition)]);
}

async function launch(owner: Awaited<ReturnType<typeof publicChatActor>>) {
  const sent = await owner.sendChatRun(owner.actor, {
    prompt: "Find the public release notes",
  });
  return await owner.executionInput(sent.runId);
}

async function diagnose(
  token: string,
  url: string,
  target: ConnectorRuntimeTarget,
) {
  const response = await accept(
    diagnostics.check({
      headers: bearer(token),
      body: { mode: "url", method: "GET", url, target },
    }),
    [200],
  );
  return response.body;
}

test(
  "connector-accounts-005 accepts a dispatched Run credential for account inspection",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context);
    const execution = await launch(owner);
    const result = await accept(
      accounts.inspect({
        headers: bearer(okouTokenFromExecution(execution)),
        body: { selections: [] },
      }),
      [200],
    );
    expect(result.body).toStrictEqual({ results: [] });
  },
);

test("connected-connectors-003 serves only the CLI token holder's saved directory", async () => {
  const owner = api.user();
  const foreign = api.user({ orgId: owner.orgId });
  await api.provisionWorkspace(owner);
  const { token } = await runs.createCliToken(owner);
  session(foreign);
  await expect(saved(bearer(token))).resolves.toStrictEqual(empty);
  await addGitlab(owner);
  const definition = await saveLookup(owner, "Release document lookup");
  session(foreign);
  expectDirectory(await saved(bearer(token)), definition);
});

test(
  "connected-connectors-004 keeps the current saved directory distinct from the active Run's admitted accounts",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context);
    const execution = await launch(owner);
    const token = okouTokenFromExecution(execution);
    await expect(saved(bearer(token))).resolves.toStrictEqual(empty);
    await addGitlab(owner.actor);
    const definition = await saveLookup(owner.actor, "Release document lookup");
    expectDirectory(await saved(bearer(token)), definition);
    const custom = customTarget(definition.id);
    await expect(
      diagnose(token, "https://gitlab.com/api/v4/user", gitlab),
    ).resolves.toStrictEqual({
      outcome: "target-unavailable",
      target: gitlab,
      reason: "not-admitted",
    });
    await expect(diagnose(token, lookupUrl, custom)).resolves.toStrictEqual({
      outcome: "target-unavailable",
      target: custom,
      reason: "not-admitted",
    });
    const rejected = await accept(
      directory.list({
        headers: bearer(execution.sandboxToken),
      }),
      [403],
    );
    expect(rejected.body).toMatchObject({ error: { code: "FORBIDDEN" } });
  },
);

test(
  "connector-check-020 resolves explicit connectors with a shared prefix and isolates deletion",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context);
    const firstSecret = `first-${randomUUID()}`;
    const secondSecret = `second-${randomUUID()}`;
    const first = await saveLookup(
      owner.actor,
      "First release index",
      firstSecret,
    );
    const second = await saveLookup(
      owner.actor,
      "Second release index",
      secondSecret,
    );
    const firstTarget = customTarget(first.id);
    const secondTarget = customTarget(second.id);
    const execution = await launch(owner);
    const token = okouTokenFromExecution(execution);
    const untargeted = await accept(
      diagnostics.check({
        headers: bearer(token),
        body: {
          mode: "url",
          method: "GET",
          url: lookupUrl,
          includeCustomConnectors: true,
        },
      }),
      [200],
    );
    expect(untargeted.body).toMatchObject({ outcome: "ambiguous" });
    for (const [target, secret] of [
      [firstTarget, firstSecret],
      [secondTarget, secondSecret],
    ] as const) {
      const result = await diagnose(token, lookupUrl, target);
      expect(result).toMatchObject({
        outcome: "resolved",
        connector: { target },
        base: lookupBase,
      });
      expect(JSON.stringify(result)).not.toContain(secret);
    }
    await connectors.deleteCustomConnector(owner.actor, first.id);
    await expect(
      diagnose(token, lookupUrl, firstTarget),
    ).resolves.toMatchObject({
      outcome: "target-unavailable",
      target: firstTarget,
    });
    await expect(
      diagnose(token, lookupUrl, secondTarget),
    ).resolves.toMatchObject({
      outcome: "resolved",
      connector: { target: secondTarget },
    });
  },
);
