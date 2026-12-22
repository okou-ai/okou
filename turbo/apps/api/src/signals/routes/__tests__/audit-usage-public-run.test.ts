import { createComputerUseBddApi } from "./helpers/api-bdd-computer-use";
import { expect, test } from "vitest";
import { auditEventsContract } from "@okouai/api-contracts/contracts/audit-events";
import { builtinConnectorManualGrantContract } from "@okouai/api-contracts/contracts/connectors";
import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { flushApiTasksForTest } from "../../../__tests__/api-task-host";
import { auditEventsRoutes } from "../audit-events";
import { builtinConnectorsRoutes } from "../connectors";
import { connectorAccountRoutes } from "../connector-accounts";
import { remoteDevicesRoutes } from "../remote-devices";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { okouTokenFromExecution } from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();

test("audits account creation, disconnection and explicit device allowance", async () => {
  const owner = await publicChatActor(context);
  const { actor } = owner;
  if (!actor.orgId) {
    throw new Error("Expected a workspace member");
  }
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  const headers = { authorization: "Bearer clerk-session" };
  const account = (
    await accept(
      setupApp({ context, routes: builtinConnectorsRoutes })(
        builtinConnectorManualGrantContract,
      ).connect({
        headers,
        params: { connectorSlug: "openai" },
        body: {
          authMethod: "api-token",
          values: { apiKey: "private-audit-test-token" },
          account: { intent: "add", displayName: "Research account" },
        },
      }),
      [200],
    )
  ).body;

  const devices = setupApp({ context, routes: remoteDevicesRoutes })(
    remoteDevicesContract,
  );
  const { hostId: deviceId } = await createComputerUseBddApi(
    context,
  ).startComputerUseHost(actor, { hostName: "Research machine" });
  await accept(
    devices.setServiceAccess({
      headers,
      params: { deviceId },
      body: { service: "mac", action: "allow", expiresIn: "always" },
    }),
    [204],
  );
  await accept(
    setupApp({ context, routes: connectorAccountRoutes })(
      connectorAccountsContract,
    ).delete({
      headers,
      params: { connectionId: account.connectionId },
      body: { target: { kind: "builtin", connectorSlug: "openai" } },
    }),
    [200],
  );
  const result = await accept(
    setupApp({ context, routes: auditEventsRoutes })(auditEventsContract).list({
      headers,
      query: {},
    }),
    [200],
  );
  expect(result.body.events).toStrictEqual([
    expect.objectContaining({
      type: "connector",
      action: "account.disconnected",
      accountId: account.connectionId,
      actorType: "user",
    }),
    expect.objectContaining({
      type: "remote_device",
      action: "device.access_changed",
      deviceId,
      actorType: "user",
      details: expect.objectContaining({ allowed: true }),
    }),
    expect.objectContaining({
      type: "connector",
      action: "account.connected",
      accountId: account.connectionId,
      actorType: "user",
    }),
  ]);
});

test("attributes agent account changes to the run's chat during and after the run", async () => {
  const owner = await publicChatActor(context);
  const { actor } = owner;
  if (!actor.orgId) {
    throw new Error("Expected a workspace member");
  }
  const run = await owner.sendChatRun(actor, {
    prompt: "Connect the research account",
  });
  const execution = await owner.executionInput(run.runId);
  const agent = {
    authorization: `Bearer ${okouTokenFromExecution(execution)}`,
  };
  const account = (
    await accept(
      setupApp({ context, routes: builtinConnectorsRoutes })(
        builtinConnectorManualGrantContract,
      ).connect({
        headers: agent,
        params: { connectorSlug: "openai" },
        body: {
          authMethod: "api-token",
          values: { apiKey: "private-agent-audit-token" },
          account: { intent: "add", displayName: "Agent research account" },
        },
      }),
      [200],
    )
  ).body;
  const completed = await createWebhookCallbackApi(
    context,
  ).requestAgentComplete(
    {
      runId: run.runId,
      exitCode: 0,
      completion: {},
    },
    { authorization: `Bearer ${execution.sandboxToken}` },
    [200],
  );
  expect(completed.body).toStrictEqual({ success: true, status: "completed" });
  await flushApiTasksForTest();
  // The agent's credential outlives the run; its late change keeps the chat.
  await accept(
    setupApp({ context, routes: connectorAccountRoutes })(
      connectorAccountsContract,
    ).delete({
      headers: agent,
      params: { connectionId: account.connectionId },
      body: { target: { kind: "builtin", connectorSlug: "openai" } },
    }),
    [200],
  );
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  const history = await accept(
    setupApp({ context, routes: auditEventsRoutes })(auditEventsContract).list({
      headers: { authorization: "Bearer clerk-session" },
      query: { runId: run.runId },
    }),
    [200],
  );
  expect(history.body.events).toStrictEqual([
    expect.objectContaining({
      action: "account.disconnected",
      accountId: account.connectionId,
      actorType: "agent",
      runId: run.runId,
      threadId: run.threadId,
    }),
    expect.objectContaining({
      action: "account.connected",
      accountId: account.connectionId,
      actorType: "agent",
      runId: run.runId,
      threadId: run.threadId,
    }),
  ]);
});
