import { randomUUID } from "node:crypto";
import { expect, test } from "vitest";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { auditEventsContract } from "@okouai/api-contracts/contracts/audit-events";
import { builtinConnectorManualGrantContract } from "@okouai/api-contracts/contracts/connectors";
import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import { runnerSshContract } from "@okouai/api-contracts/contracts/runner-ssh";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { sshConnectionsContract } from "@okouai/api-contracts/contracts/ssh-connections";
import { webhookTelemetryContract } from "@okouai/api-contracts/contracts/webhooks";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { env } from "../../../lib/env";
import { nowDate } from "../../../lib/time";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { auditEventsRoutes } from "../audit-events";
import { builtinConnectorsRoutes } from "../connectors";
import { connectorAccountRoutes } from "../connector-accounts";
import { runnerSshRoutes } from "../runner-ssh";
import { remoteDevicesRoutes } from "../remote-devices";
import { sshConnectionsRoutes } from "../ssh-connections";
import { webhooksAgentHealthUsageTelemetryRoutes } from "../webhooks-agent-health-usage-telemetry";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { okouTokenFromExecution } from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createRouteMocks } from "./helpers/route-test";
import { inlineSshKey } from "./helpers/ssh-credential";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";

const context = testContext();

test("keeps real-run activity in telemetry while auditing account creation and explicit device allowance", async () => {
  const owner = await publicChatActor(context);
  const { actor } = owner;
  if (!actor.orgId) {
    throw new Error("Expected a workspace member");
  }
  await updateFeatureSwitchesForUser(
    context,
    { userId: actor.userId, orgId: actor.orgId },
    { [FeatureSwitchKey.AuditEvents]: true },
  );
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
  const deviceId = randomUUID();
  const devices = setupApp({ context, routes: remoteDevicesRoutes })(
    remoteDevicesContract,
  );
  await accept(
    devices.create({
      headers,
      body: { id: deviceId, displayName: "Research machine" },
    }),
    [201],
  );
  const ssh = (
    await accept(
      setupApp({ context, routes: sshConnectionsRoutes })(
        sshConnectionsContract,
      ).create({
        headers,
        body: {
          id: randomUUID(),
          remoteDeviceId: deviceId,
          displayName: "Research server",
          host: "ssh.example.test",
          credential: inlineSshKey("deploy", "private-audit-test-key"),
        },
      }),
      [201],
    )
  ).body;
  const run = await owner.sendChatRun(actor, {
    prompt: "Research and access the saved server",
  });
  const execution = await owner.executionInput(run.runId);
  const { runnerId, heartbeatGeneration } = createRunsApi(
    context,
  ).dispatchedRun(run.runId);
  const official = {
    authorization: `Bearer vm0_official_${env("OFFICIAL_RUNNER_SECRET")}`,
  };
  await accept(
    devices.setAccess({
      headers,
      params: { deviceId },
      body: { mode: "always" },
    }),
    [200],
  );
  const handoff = await accept(
    setupApp({ context, routes: runnerSshRoutes })(runnerSshContract).resolve({
      headers: official,
      extraHeaders: { "x-okou-remote-device-policy": "1" },
      params: { runId: run.runId },
      body: {
        connectionId: ssh.id,
        runnerIdentity: { runnerId, heartbeatGeneration },
      },
    }),
    [200],
  );
  expect(handoff.body.outcome).toBe("resolved");
  const timestamp = nowDate().toISOString();
  const telemetry = setupApp({
    context,
    routes: webhooksAgentHealthUsageTelemetryRoutes,
  })(webhookTelemetryContract);
  const batch = {
    runId: run.runId,
    networkLogs: [
      {
        timestamp,
        type: "http",
        audit_event_id: randomUUID(),
        firewall_source_id: account.connectionId,
        action: "ALLOW" as const,
        status: 200,
        host: "api.openai.com",
        method: "POST",
        firewall_permission: "responses.write",
        url: "https://api.openai.com/v1/responses?secret=must-not-be-retained",
      },
      {
        timestamp,
        type: "http",
        audit_event_id: randomUUID(),
        firewall_source_id: account.connectionId,
        action: "DENY" as const,
        status: 403,
        host: "api.openai.com",
        method: "POST",
      },
      {
        timestamp,
        type: "http",
        audit_event_id: randomUUID(),
        firewall_source_id: randomUUID(),
        action: "ALLOW" as const,
        status: 200,
      },
      {
        timestamp,
        type: "http",
        firewall_name: "openai",
        action: "ALLOW" as const,
        status: 200,
      },
    ],
  };
  // Network delivery can finish after the account has been disconnected.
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
  for (let delivery = 0; delivery < 2; delivery += 1) {
    await accept(
      telemetry.send({
        headers: { authorization: `Bearer ${execution.sandboxToken}` },
        body: batch,
      }),
      [200],
    );
  }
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
  expect(JSON.stringify(result.body)).not.toContain("must-not-be-retained");
});

test("attributes agent account changes to the run's chat during and after the run", async () => {
  const owner = await publicChatActor(context);
  const { actor } = owner;
  if (!actor.orgId) {
    throw new Error("Expected a workspace member");
  }
  await updateFeatureSwitchesForUser(
    context,
    { userId: actor.userId, orgId: actor.orgId },
    { [FeatureSwitchKey.AuditEvents]: true },
  );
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
      completion: {
        cliAgentType: execution.cliAgentType,
        cliAgentSessionId: execution.piSessionId ?? `audit-${run.runId}`,
        cliAgentSessionHistoryDisposition: "native_only",
      },
    },
    { authorization: `Bearer ${execution.sandboxToken}` },
    [200],
  );
  expect(completed.body).toStrictEqual({ success: true, status: "completed" });
  await flushWaitUntilForTest();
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
