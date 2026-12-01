import { chatConnectorAccessContract } from "@okouai/api-contracts/contracts/chat-connector-access";
import { connectorCatalogContract } from "@okouai/api-contracts/contracts/connector-catalog";
import { connectorCheckContract } from "@okouai/api-contracts/contracts/connector-check";
import { connectorPermissionsContract } from "@okouai/api-contracts/contracts/connector-permissions";
import { builtinConnectorsSearchContract } from "@okouai/api-contracts/contracts/connectors";
import { UNKNOWN_PERMISSION_GRANT } from "@okouai/connectors/firewall-types";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { chatConnectorAccessRoutes } from "../chat-connector-access";
import { connectorCatalogRoutes } from "../connector-catalog";
import { connectorCheckRoutes } from "../connector-check";
import { connectorPermissionsRoutes } from "../connector-permissions";
import { builtinConnectorsRoutes } from "../connectors";
import type { ApiTestUser } from "./helpers/api-bdd";
import {
  createConnectorBddApi,
  manualHttpCustomConnectorCreateBody,
} from "./helpers/api-bdd-connectors";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { okouTokenFromExecution } from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const connectors = createConnectorBddApi(context);
const callbacks = createWebhookCallbackApi(context);
const openai = Object.freeze({
  kind: "builtin",
  connectorSlug: "openai",
} as const);

function session(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

async function start(
  options: { connected?: boolean; disabled?: boolean } = {},
) {
  const owner = await publicChatActor(context, { stripeTransport: "http" });
  const actor = owner.actor;
  const account = options.connected
    ? await connectors.connectManualGrant(actor, "openai", "api-token", {
        apiKey: "test-connector-owner-key",
      })
    : undefined;
  const access = setupApp({ context, routes: chatConnectorAccessRoutes })(
    chatConnectorAccessContract,
  );
  if (options.disabled && account) {
    const disabled = await accept(
      access.updateAccountDefault({
        headers: session(actor),
        params: { connectionId: account.id },
        body: { target: openai, enabled: false },
      }),
      [200],
    );
    expect(disabled.body).toMatchObject({ defaultEnabled: false });
  }
  const run = await owner.sendChatRun(actor, {
    prompt: "Check the available tools",
  });
  const execution = await owner.executionInput(run.runId);
  return {
    actor,
    run,
    account,
    access,
    execution,
    headers: { authorization: `Bearer ${okouTokenFromExecution(execution)}` },
  };
}

type Scene = Awaited<ReturnType<typeof start>>;

async function finish(scene: Scene) {
  const receipt = await callbacks.requestAgentComplete(
    {
      runId: scene.run.runId,
      exitCode: 0,
      completion: {
        cliAgentType: "claude-code",
        cliAgentSessionId: `connector-read-${scene.run.runId}`,
        cliAgentSessionHistoryDisposition: "native_only",
      },
    },
    { authorization: `Bearer ${scene.execution.sandboxToken}` },
    [200],
  );
  expect(receipt.body).toMatchObject({ status: "completed" });
  await flushWaitUntilForTest();
}

test(
  "connectors-search-012 searches the connector directory using an execution-issued token",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await start();
    const result = await accept(
      setupApp({ context, routes: builtinConnectorsRoutes })(
        builtinConnectorsSearchContract,
      ).search({
        headers: scene.headers,
        query: {},
      }),
      [200],
    );
    expect(result.body.connectors.length).toBeGreaterThan(0);
    await finish(scene);
  },
);

test(
  "connector-catalog-009 reads the public connector catalog using an execution-issued token",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await start();
    const result = await accept(
      setupApp({ context, routes: connectorCatalogRoutes })(
        connectorCatalogContract,
      ).list({
        headers: scene.headers,
      }),
      [200],
    );
    expect(result.body.connectors.length).toBeGreaterThan(0);
    await finish(scene);
  },
);

test(
  "connector-permissions-005 reserves shared account permissions for the signed-in owner",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await start({ connected: true });
    const permissions = setupApp({
      context,
      routes: connectorPermissionsRoutes,
    })(connectorPermissionsContract);
    const permission = UNKNOWN_PERMISSION_GRANT;
    const denied = await accept(
      permissions.apply({
        headers: scene.headers,
        body: {
          target: openai,
          mode: "patch",
          grants: [{ permission, action: "allow" }],
        },
      }),
      [403],
    );
    expect(denied.body.error.code).toBe("FORBIDDEN");
    const current = await accept(
      permissions.get({
        headers: session(scene.actor),
        query: openai,
      }),
      [200],
    );
    expect(current.body.grants).toStrictEqual([]);
    const saved = await accept(
      permissions.apply({
        headers: session(scene.actor),
        body: {
          target: openai,
          mode: "patch",
          grants: [{ permission, action: "deny" }],
        },
      }),
      [200],
    );
    expect(saved.body.grants).toStrictEqual([
      { permission, action: "deny", expiresAt: null },
    ]);
    await finish(scene);
  },
);

test(
  "chat-connector-access-006 denies a Run token the ability to enable its disabled Chat account",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await start({ connected: true, disabled: true });
    if (!scene.account) {
      throw new Error("Expected the newly connected account");
    }
    const denied = await accept(
      scene.access.setThreadOverride({
        headers: scene.headers,
        params: {
          threadId: scene.run.threadId,
          connectionId: scene.account.id,
        },
        body: { target: openai, enabled: true },
      }),
      [403],
    );
    expect(denied.body.error.code).toBe("FORBIDDEN");
    const current = await accept(
      scene.access.getThread({
        headers: session(scene.actor),
        params: { threadId: scene.run.threadId },
        query: openai,
      }),
      [200],
    );
    expect(current.body).toMatchObject({
      available: false,
      currentConnectionId: null,
      accounts: [
        expect.objectContaining({
          connectionId: scene.account.id,
          defaultEnabled: false,
          enabled: false,
          overrideEnabled: null,
        }),
      ],
    });
    await finish(scene);
  },
);

test(
  "connector-check-024 reports a custom connector created after the Run as unavailable",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await start();
    const url = "https://release-reader.example.test/api/";
    const connector = await connectors.createCustomConnector(
      scene.actor,
      manualHttpCustomConnectorCreateBody({
        displayName: "Release reader",
        prefixTemplates: [url],
      }),
    );
    const target = { kind: "custom", customConnectorId: connector.id } as const;
    const result = await accept(
      setupApp({ context, routes: connectorCheckRoutes })(
        connectorCheckContract,
      ).check({
        headers: scene.headers,
        body: { mode: "url", method: "GET", url: `${url}releases`, target },
      }),
      [200],
    );
    expect(result.body).toMatchObject({
      outcome: "target-unavailable",
      target,
      reason: "not-admitted",
    });
    await finish(scene);
  },
);
