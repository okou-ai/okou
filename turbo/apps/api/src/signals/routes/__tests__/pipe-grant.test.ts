import { randomUUID } from "node:crypto";
import { describe, expect, it, onTestFinished } from "vitest";
import {
  nodeTunnelContract,
  type NodeTunnelService,
} from "@okouai/api-contracts/contracts/node-tunnel";
import { computerUsePipeWakeEvent } from "@okouai/api-contracts/contracts/realtime";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockOptionalEnv } from "../../../lib/env";
import { now, withMockNowForTest } from "../../../lib/time";
import { settleIncludingAbort } from "../../utils";
import { nodeTunnelRoutes } from "../node-tunnel";
import { remoteDevicesRoutes } from "../remote-devices";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createAuthOrgBddApi } from "./helpers/api-bdd-auth-org";
import { createRunsApi } from "./helpers/api-bdd-runs";
import {
  createWebhookCallbackApi,
  deliverOrganizationCreated,
} from "./helpers/api-bdd-webhooks";
import { createChatEventsFixture } from "./helpers/chat-events-fixture";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { createPublicComputerUseHosts } from "./helpers/public-computer-use-hosts";
import { captureConnectorExternalState } from "./helpers/public-connector-actor";
import { publishedChannelMessages } from "./helpers/realtime-publications";
import { createRouteMocks } from "./helpers/route-test";

const PIPE_GRANT_TTL_SECONDS = 60 * 60;

function orgActor(actor: ApiTestUser) {
  if (!actor.orgId) {
    throw new Error("Expected an organization member");
  }
  return {
    userId: actor.userId,
    orgId: actor.orgId,
    orgRole: actor.orgRole,
  };
}

describe("Node tunnel grants", () => {
  const context = testContext();
  const mocks = createRouteMocks(context);
  const bdd = createBddApi(context);
  const runs = createRunsApi(context);
  const chatFixture = createChatEventsFixture(context);
  const webhooks = createWebhookCallbackApi(context);
  const authOrg = createAuthOrgBddApi(context);
  const hosts = createPublicComputerUseHosts(context);

  it("isolates sandbox publication, owner claims and Remote Device approval across run and lease lifetimes", async () => {
    const member = bdd.user();
    let restoreExternal = captureConnectorExternalState(context);
    let acceptedTime = now();
    const activeRuns = new Map<string, string>();

    onTestFinished(async () => {
      const previous = captureConnectorExternalState(context);
      restoreExternal();
      const errors: unknown[] = [];
      const cleaned = await settleIncludingAbort(() => {
        return withMockNowForTest(acceptedTime, async () => {
          for (const [runId, sandboxToken] of activeRuns) {
            const cancelled = await settleIncludingAbort(async () => {
              const cancelResponse = await runs.requestCancelRun(
                member,
                runId,
                [200, 404],
              );
              if (cancelResponse.status === 200) {
                await webhooks.requestAgentComplete(
                  { runId, exitCode: 1, error: "Run cancelled" },
                  { authorization: `Bearer ${sandboxToken}` },
                  [200],
                );
              }
            });
            if (!cancelled.ok) {
              errors.push(cancelled.error);
            }
          }
          activeRuns.clear();
        });
      });
      previous();
      if (!cleaned.ok) {
        errors.push(cleaned.error);
      }
      if (errors.length === 1) {
        throw errors[0];
      }
      if (errors.length > 1) {
        throw new AggregateError(errors, "Pipe grant test cleanup failed");
      }
    });

    bdd.acceptStorageWrites();
    runs.acceptStorageDownloads();
    runs.acceptTelemetryIngest();
    context.mocks.clerk.users.getOrganizationMembershipList.mockResolvedValue({
      data: member.orgId
        ? [
            {
              role: member.orgRole ?? "org:admin",
              organization: { id: member.orgId },
            },
          ]
        : [],
    });
    chatFixture.chatCallbacks.disableVapid();
    mockOptionalEnv("OPENROUTER_API_KEY", "bdd-pipe-grant-key");

    await Promise.all([
      runs.configureRunnerGroup({ maxConcurrent: 4 }),
      deliverOrganizationCreated(context, member),
    ]);
    restoreExternal = captureConnectorExternalState(context);

    const remoteDevices = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );
    const tunnel = setupApp({ context, routes: nodeTunnelRoutes })(
      nodeTunnelContract,
    );

    // Unauthenticated callers cannot wake nodes.
    await accept(
      tunnel.createPipe({ headers: {}, body: { connectionId: randomUUID() } }),
      [401],
    );

    const memberIdentity = orgActor(member);
    mocks.clerk.session(memberIdentity.userId, memberIdentity.orgId);
    const cliToken = await authOrg.createCliToken(member, (fn) => {
      return fn();
    });
    // A Sandbox publisher can run without Remote Devices access.
    await updateFeatureSwitchesForUser(context, memberIdentity, {
      [FeatureSwitchKey.RemoteDevices]: false,
      [FeatureSwitchKey.SandboxNode]: true,
    });
    const unprivilegedLaunch = await chatFixture.sendChatRun(member, {
      prompt: "No computer selected",
      model: null,
      computerUseHostId: null,
    });
    const unprivilegedExec = await runs.executionInput(
      unprivilegedLaunch.runId,
    );
    activeRuns.set(unprivilegedLaunch.runId, unprivilegedExec.sandboxToken);
    const unprivilegedOkouToken =
      unprivilegedExec.platformEnvironment.OKOU_TOKEN;
    if (!unprivilegedOkouToken) {
      throw new Error("Expected unprivileged execution OKOU_TOKEN");
    }
    const missingCapability = await accept(
      tunnel.createPipe({
        headers: { authorization: `Bearer ${unprivilegedOkouToken}` },
        body: { connectionId: randomUUID() },
      }),
      [403],
    );
    expect(missingCapability.body.error.code).toBe("FORBIDDEN");
    expect(missingCapability.body.error.message).toBe(
      "Missing required capability: computer-use:shell:write",
    );
    // Runner sandbox callback token (not agent OKOU_TOKEN) -> 403
    await accept(
      tunnel.createPipe({
        headers: { authorization: `Bearer ${unprivilegedExec.sandboxToken}` },
        body: { connectionId: randomUUID() },
      }),
      [403],
    );

    const publisherHeaders = {
      authorization: `Bearer ${unprivilegedOkouToken}`,
    };
    // A running Sandbox has its own identity, independent of device approval.
    const runId = unprivilegedLaunch.runId;
    const nodeId = randomUUID();
    const targets = ["svc:agent", "tcp://127.0.0.1:8080"];
    const ownerHeaders = { authorization: `Bearer ${cliToken.token}` };
    const offered = await accept(
      tunnel.offerSandbox({
        headers: publisherHeaders,
        body: { nodeId, targets },
      }),
      [200],
    );
    expect(offered.body.runId).toBe(runId);
    await accept(
      tunnel.offerSandbox({
        headers: publisherHeaders,
        body: { nodeId: randomUUID(), targets },
      }),
      [409],
    );
    await accept(
      tunnel.connectSandbox({
        headers: publisherHeaders,
        body: { runId, target: "svc:agent" },
      }),
      [403],
    );
    mocks.clerk.session(randomUUID(), memberIdentity.orgId);
    await accept(
      tunnel.connectSandbox({
        headers: { authorization: "Bearer clerk-session" },
        body: { runId, target: "svc:agent" },
      }),
      [404],
    );
    mocks.clerk.session(memberIdentity.userId, memberIdentity.orgId);
    await accept(
      tunnel.connectSandbox({
        headers: ownerHeaders,
        body: { runId, target: "tcp://127.0.0.1:8081" },
      }),
      [404],
    );
    const claimed = await accept(
      tunnel.connectSandbox({
        headers: ownerHeaders,
        body: { runId, target: "svc:agent" },
      }),
      [200],
    );
    expect(claimed.body.grant.pipeId).toBe(offered.body.grant.pipeId);
    expect(claimed.body.authorization.nodeId).toBe(
      "sandbox:" + runId + ":" + nodeId,
    );
    await accept(
      tunnel.connectSandbox({
        headers: ownerHeaders,
        body: { runId, target: "svc:agent" },
      }),
      [404],
    );
    await accept(
      tunnel.offerSandbox({
        headers: publisherHeaders,
        body: { nodeId, targets, previousPipeId: offered.body.grant.pipeId },
      }),
      [200],
    );
    await accept(
      tunnel.renewSandbox({
        headers: ownerHeaders,
        body: { runId, nodeId, target: "svc:agent" },
      }),
      [200],
    );
    await accept(
      tunnel.releaseSandbox({ headers: publisherHeaders, body: { nodeId } }),
      [200],
    );
    await accept(
      tunnel.renewSandbox({
        headers: ownerHeaders,
        body: { runId, nodeId, target: "svc:agent" },
      }),
      [404],
    );

    const latest = await accept(
      tunnel.offerSandbox({
        headers: publisherHeaders,
        body: { nodeId: randomUUID(), targets },
      }),
      [200],
    );
    await withMockNowForTest(now() + 61_000, () => {
      return accept(
        tunnel.connectSandbox({
          headers: ownerHeaders,
          body: { runId, target: "svc:agent" },
        }),
        [404],
      );
    });
    await runs.requestCancelRun(member, unprivilegedLaunch.runId, [200]);
    await webhooks.requestAgentComplete(
      { runId: unprivilegedLaunch.runId, exitCode: 1, error: "Run cancelled" },
      { authorization: `Bearer ${unprivilegedExec.sandboxToken}` },
      [200],
    );
    activeRuns.delete(unprivilegedLaunch.runId);
    await accept(
      tunnel.renewSandbox({
        headers: ownerHeaders,
        body: { runId, nodeId: latest.body.nodeId, target: "svc:agent" },
      }),
      [404],
    );

    // Device access does not grant Sandbox publication rights.
    await updateFeatureSwitchesForUser(context, memberIdentity, {
      [FeatureSwitchKey.RemoteDevices]: true,
      [FeatureSwitchKey.SandboxNode]: false,
    });
    const unsupportedHost = await hosts.start(
      member,
      (fn) => {
        return fn();
      },
      {
        hostName: "Unsupported Mac",
        supportedCapabilities: [],
      },
    );
    const directHost = await hosts.start(
      member,
      (fn) => {
        return fn();
      },
      {
        hostName: "Direct Pipe Mac",
        supportedCapabilities: ["node.tunnel.v2"],
      },
    );
    mocks.clerk.session(memberIdentity.userId, memberIdentity.orgId);
    const devicesList = await accept(
      remoteDevices.list({
        headers: { authorization: "Bearer clerk-session" },
      }),
      [200],
    );
    const findDevice = (hostId: string) => {
      const device = devicesList.body.devices.find((candidate) => {
        return candidate.connections.some((channel) => {
          return channel.id === hostId;
        });
      });
      if (!device) {
        throw new Error(`Expected host device ${hostId} in remote devices`);
      }
      return device;
    };
    const unsupportedDevice = findDevice(unsupportedHost.hostId);
    const directDevice = findDevice(directHost.hostId);

    const authorizedLaunch = await chatFixture.sendChatRun(member, {
      prompt: "Forward a Desktop port",
      model: null,
      computerUseHostId: null,
    });
    const authorizedExec = await runs.executionInput(authorizedLaunch.runId);
    activeRuns.set(authorizedLaunch.runId, authorizedExec.sandboxToken);
    // Even on an authorized Run, the Runner sandbox callback token is rejected.
    await accept(
      tunnel.createPipe({
        headers: { authorization: `Bearer ${authorizedExec.sandboxToken}` },
        body: { connectionId: directHost.hostId },
      }),
      [403],
    );
    const authorizedToken = authorizedExec.platformEnvironment.OKOU_TOKEN;
    if (!authorizedToken) {
      throw new Error("Expected authorized execution OKOU_TOKEN");
    }

    // The node tunnel routes follow the same rule: before approval an agent
    // gets neither a ticket nor a relay pipe.
    const agentHeaders = { authorization: `Bearer ${authorizedToken}` };
    await accept(
      tunnel.offerSandbox({
        headers: agentHeaders,
        body: { nodeId: randomUUID(), targets },
      }),
      [403],
    );
    const tunnelTicketBody: {
      readonly connectionId: string;
      readonly services: NodeTunnelService[];
    } = { connectionId: directHost.hostId, services: ["svc:exec", "tcp"] };
    const tunnelPipeBody = { connectionId: directHost.hostId };
    for (const unapproved of await Promise.all([
      accept(
        tunnel.createTicket({
          headers: agentHeaders,
          body: { ...tunnelTicketBody },
        }),
        [403],
      ),
      accept(
        tunnel.createPipe({ headers: agentHeaders, body: tunnelPipeBody }),
        [403],
      ),
    ])) {
      expect(unapproved.body.error.code).toBe("REMOTE_DEVICE_ACCESS_REQUIRED");
    }

    // Grant access to both devices.
    mocks.clerk.session(memberIdentity.userId, memberIdentity.orgId);
    await Promise.all([
      accept(
        remoteDevices.setAccess({
          headers: { authorization: "Bearer clerk-session" },
          params: { deviceId: unsupportedDevice.id },
          body: { mode: "always" },
        }),
        [200],
      ),
      accept(
        remoteDevices.setAccess({
          headers: { authorization: "Bearer clerk-session" },
          params: { deviceId: directDevice.id },
          body: { mode: "always" },
        }),
        [200],
      ),
    ]);

    for (const unsupported of await Promise.all([
      accept(
        tunnel.createTicket({
          headers: agentHeaders,
          body: { ...tunnelTicketBody, connectionId: unsupportedHost.hostId },
        }),
        [409],
      ),
      accept(
        tunnel.createPipe({
          headers: agentHeaders,
          body: { connectionId: unsupportedHost.hostId },
        }),
        [409],
      ),
    ])) {
      expect(unsupported.body.error.code).toBe("HOST_UNSUPPORTED");
    }
    // A connection the user does not have is refused like an unapproved one.
    const unknownConnection = await accept(
      tunnel.createTicket({
        headers: agentHeaders,
        body: { ...tunnelTicketBody, connectionId: randomUUID() },
      }),
      [403],
    );
    expect(unknownConnection.body.error.code).toBe(
      "REMOTE_DEVICE_ACCESS_REQUIRED",
    );
    // The routes take a browser session or an agent token only. On the
    // approved host, with a service a browser may use, a CLI PAT and the
    // Runner sandbox callback token are still refused.
    await Promise.all(
      [cliToken.token, authorizedExec.sandboxToken].flatMap((bearer) => {
        const refused = { authorization: `Bearer ${bearer}` };
        return [
          accept(
            tunnel.createTicket({
              headers: refused,
              body: { connectionId: directHost.hostId, services: ["svc:fs"] },
            }),
            [403],
          ),
          accept(
            tunnel.createPipe({ headers: refused, body: tunnelPipeBody }),
            [403],
          ),
        ];
      }),
    );
    expect(
      publishedChannelMessages(context.mocks, computerUsePipeWakeEvent),
    ).toHaveLength(0);

    const grantTimeMs = now();
    acceptedTime = grantTimeMs;
    // A node tunnel ticket names the same thread, which the CLI passes on so
    // the Desktop activity log links its commands to the chat.
    const tunnelTicket = await accept(
      tunnel.createTicket({
        headers: agentHeaders,
        body: { connectionId: directHost.hostId, services: ["svc:exec"] },
      }),
      [200],
    );
    expect(tunnelTicket.body.threadId).toBe(authorizedLaunch.threadId);
    // An approved agent's relay pipe wakes the node in tunnel mode and keeps
    // the one-hour grant: the 15-minute cap is for browser sessions.
    const tunnelPipe = await withMockNowForTest(grantTimeMs, () => {
      return accept(
        tunnel.createPipe({ headers: agentHeaders, body: tunnelPipeBody }),
        [200],
      );
    });
    expect(tunnelPipe.body).toMatchObject({
      mode: "tunnel",
      sub: `${memberIdentity.orgId}:${memberIdentity.userId}`,
      port: 1,
      exp: Math.floor(grantTimeMs / 1000) + PIPE_GRANT_TTL_SECONDS,
      relayUrl: "wss://pipe.okou.site",
    });
    const tunnelWakes = publishedChannelMessages(
      context.mocks,
      computerUsePipeWakeEvent,
    );
    expect(tunnelWakes).toHaveLength(1);
    expect(tunnelWakes[0]?.payload).toMatchObject({
      pipeId: tunnelPipe.body.pipeId,
      exp: tunnelPipe.body.exp,
      mode: "tunnel",
    });

    // A time-limited approval caps both lifetimes, so neither a ticket nor a
    // relay pipe outlives it.
    mocks.clerk.session(memberIdentity.userId, memberIdentity.orgId);
    await accept(
      remoteDevices.setAccess({
        headers: { authorization: "Bearer clerk-session" },
        params: { deviceId: directDevice.id },
        body: {
          mode: "until",
          expiresAt: new Date(grantTimeMs + 120_000).toISOString(),
        },
      }),
      [200],
    );
    const cappedTicket = await withMockNowForTest(grantTimeMs, () => {
      return accept(
        tunnel.createTicket({
          headers: agentHeaders,
          body: { ...tunnelTicketBody },
        }),
        [200],
      );
    });
    const cappedPipe = await withMockNowForTest(grantTimeMs, () => {
      return accept(
        tunnel.createPipe({ headers: agentHeaders, body: tunnelPipeBody }),
        [200],
      );
    });
    expect(cappedTicket.body.ticketExp).toBe(
      Math.floor(grantTimeMs / 1000) + 120,
    );
    expect(cappedPipe.body.exp).toBe(Math.floor(grantTimeMs / 1000) + 120);

    // Revoking Remote Device access immediately blocks subsequent pipe grants and wakes.
    mocks.clerk.session(memberIdentity.userId, memberIdentity.orgId);
    await accept(
      remoteDevices.setAccess({
        headers: { authorization: "Bearer clerk-session" },
        params: { deviceId: directDevice.id },
        body: { mode: "denied" },
      }),
      [200],
    );
    // The same revocation ends the agent's node tunnel access.
    for (const revoked of await Promise.all([
      accept(
        tunnel.createTicket({
          headers: agentHeaders,
          body: { ...tunnelTicketBody },
        }),
        [403],
      ),
      accept(
        tunnel.createPipe({ headers: agentHeaders, body: tunnelPipeBody }),
        [403],
      ),
    ])) {
      expect(revoked.body.error.code).toBe("REMOTE_DEVICE_ACCESS_REQUIRED");
    }

    // Approved again but stopped, the host is offline for the agent.
    mocks.clerk.session(memberIdentity.userId, memberIdentity.orgId);
    await accept(
      remoteDevices.setAccess({
        headers: { authorization: "Bearer clerk-session" },
        params: { deviceId: directDevice.id },
        body: { mode: "always" },
      }),
      [200],
    );
    await hosts.stop(directHost, (fn) => {
      return fn();
    });
    for (const offline of await Promise.all([
      accept(
        tunnel.createTicket({
          headers: agentHeaders,
          body: { ...tunnelTicketBody },
        }),
        [409],
      ),
      accept(
        tunnel.createPipe({ headers: agentHeaders, body: tunnelPipeBody }),
        [409],
      ),
    ])) {
      expect(offline.body.error.code).toBe("HOST_OFFLINE");
    }
  });
});
