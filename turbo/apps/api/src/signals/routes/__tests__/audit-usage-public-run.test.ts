import { randomUUID } from "node:crypto";
import { expect, test } from "vitest";
import { uuid } from "zod";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { auditEventsContract } from "@okouai/api-contracts/contracts/audit-events";
import { builtinConnectorManualGrantContract } from "@okouai/api-contracts/contracts/connectors";
import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import { runnerRemoteAuditContract } from "@okouai/api-contracts/contracts/runner-remote-audit";
import { runnerSshContract } from "@okouai/api-contracts/contracts/runner-ssh";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { sshConnectionsContract } from "@okouai/api-contracts/contracts/ssh-connections";
import { webhookTelemetryContract } from "@okouai/api-contracts/contracts/webhooks";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { env } from "../../../lib/env";
import { nowDate } from "../../../lib/time";
import { auditEventsRoutes } from "../audit-events";
import { builtinConnectorsRoutes } from "../connectors";
import { connectorAccountRoutes } from "../connector-accounts";
import { runnerRemoteAuditRoutes } from "../runner-remote-audit";
import { runnerSshRoutes } from "../runner-ssh";
import { remoteDevicesRoutes } from "../remote-devices";
import { sshConnectionsRoutes } from "../ssh-connections";
import { webhooksAgentHealthUsageTelemetryRoutes } from "../webhooks-agent-health-usage-telemetry";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createRouteMocks } from "./helpers/route-test";
import { inlineSshKey } from "./helpers/ssh-credential";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";

const context = testContext();

test("attributes real-run network and remote receipts to exact identities and deduplicates delivery", async () => {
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
  const accessEventId = uuid().parse(
    handoff.headers.get("x-okou-access-audit-id"),
  );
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
  const remote = setupApp({ context, routes: runnerRemoteAuditRoutes })(
    runnerRemoteAuditContract,
  );
  const receipt = {
    eventId: randomUUID(),
    accessEventId,
    connectionId: ssh.id,
    connectionKind: "ssh" as const,
    operation: "ssh.exec" as const,
    sessionId: null,
    success: true,
    occurredAt: timestamp,
    runnerIdentity: { runnerId, heartbeatGeneration },
  };
  await accept(
    setupApp({ context, routes: sshConnectionsRoutes })(
      sshConnectionsContract,
    ).delete({
      headers,
      params: { connectionId: ssh.id },
      body: { expectedGeneration: ssh.generation },
    }),
    [204],
  );
  await accept(
    remote.record({
      headers: official,
      params: { runId: run.runId },
      body: receipt,
    }),
    [204],
  );
  await accept(
    remote.record({
      headers: official,
      params: { runId: run.runId },
      body: receipt,
    }),
    [204],
  );
  await accept(
    remote.record({
      headers: official,
      params: { runId: run.runId },
      body: {
        ...receipt,
        eventId: randomUUID(),
        runnerIdentity: { runnerId: randomUUID(), heartbeatGeneration },
      },
    }),
    [404],
  );
  await accept(
    remote.record({
      headers: official,
      params: { runId: run.runId },
      body: { ...receipt, eventId: randomUUID(), accessEventId: randomUUID() },
    }),
    [404],
  );
  const result = await accept(
    setupApp({ context, routes: auditEventsRoutes })(auditEventsContract).list({
      headers,
      query: { runId: run.runId },
    }),
    [200],
  );
  expect(result.body.events).toHaveLength(4);
  expect(result.body.events).toStrictEqual(
    expect.arrayContaining([
      expect.objectContaining({
        type: "connector",
        action: "request.completed",
        accountId: account.connectionId,
        outcome: "success",
        threadId: run.threadId,
      }),
      expect.objectContaining({
        type: "connector",
        action: "request.completed",
        accountId: account.connectionId,
        outcome: "denied",
        threadId: run.threadId,
      }),
      expect.objectContaining({
        type: "remote_device",
        action: "connection.accessed",
        connectionId: ssh.id,
        outcome: "success",
      }),
      expect.objectContaining({
        type: "remote_device",
        action: "operation.completed",
        connectionId: ssh.id,
        connectionKind: "ssh",
        threadId: run.threadId,
        details: expect.objectContaining({ operation: "ssh.exec" }),
      }),
    ]),
  );
  expect(JSON.stringify(result.body)).not.toContain("must-not-be-retained");
});
