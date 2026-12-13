import { http, HttpResponse } from "msw";
import { server } from "../../../mocks/server";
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

  it("isolates Sandbox registration from user credentials and Remote Device approval across run and lease lifetimes", async () => {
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
    // A Sandbox publisher can run without Remote Device approval.
    await updateFeatureSwitchesForUser(context, memberIdentity, {
      [FeatureSwitchKey.LiveAgentContext]: true,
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
    const unapprovedDevice = await accept(
      tunnel.createPipe({
        headers: { authorization: `Bearer ${unprivilegedOkouToken}` },
        body: { connectionId: randomUUID() },
      }),
      [403],
    );
    expect(unapprovedDevice.body.error.code).toBe(
      "REMOTE_DEVICE_ACCESS_REQUIRED",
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
    expect(offered.body.grant.hostSig).toMatch(/^[A-Za-z0-9_-]{43}$/);
    expect(offered.body.grant).not.toHaveProperty("clientSig");

    const replacement = {
      nodeId,
      targets,
      previousPipeId: offered.body.grant.pipeId,
    };
    // Even the Run owner cannot take over or stop the publisher with user credentials.
    for (const token of ["clerk-session", cliToken.token]) {
      const headers = { authorization: "Bearer " + token };
      await accept(tunnel.offerSandbox({ headers, body: replacement }), [403]);
      await accept(tunnel.releaseSandbox({ headers, body: { nodeId } }), [403]);
    }
    const rotated = await accept(
      tunnel.offerSandbox({ headers: publisherHeaders, body: replacement }),
      [200],
    );
    expect(rotated.body.grant.pipeId).not.toBe(offered.body.grant.pipeId);
    await accept(
      tunnel.offerSandbox({ headers: publisherHeaders, body: replacement }),
      [409],
    );
    await accept(
      tunnel.releaseSandbox({ headers: publisherHeaders, body: { nodeId } }),
      [200],
    );

    const contextHeaders = { authorization: "Bearer clerk-session" };
    const openContext = (headers = contextHeaders) => {
      return tunnel.openAgentContext({ headers, body: { runId } });
    };
    const contextOffer = await accept(
      tunnel.offerSandbox({
        headers: publisherHeaders,
        body: { nodeId, targets: ["svc:agent:context"] },
      }),
      [200],
    );
    await accept(openContext(publisherHeaders), [403]);
    await accept(
      openContext({ authorization: "Bearer " + cliToken.token }),
      [403],
    );
    await updateFeatureSwitchesForUser(context, memberIdentity, {
      [FeatureSwitchKey.SandboxNode]: true,
      [FeatureSwitchKey.LiveAgentContext]: false,
    });
    await accept(openContext(), [404]);
    await updateFeatureSwitchesForUser(context, memberIdentity, {
      [FeatureSwitchKey.SandboxNode]: true,
      [FeatureSwitchKey.LiveAgentContext]: true,
    });
    const stream = await accept(openContext(), [200]);
    expect(stream.body.authorization.ticketExp).toBeLessThanOrEqual(
      stream.body.grant.exp,
    );
    expect(stream.body.grant.pipeId).toBe(contextOffer.body.grant.pipeId);
    expect(stream.body.authorization.nodeId).toBe(
      `context:${runId}:${nodeId}:${stream.body.grant.pipeId}`,
    );
    expect(stream.body.grant).not.toHaveProperty("hostSig");
    await accept(openContext(), [404]);
    await accept(
      tunnel.releaseSandbox({ headers: publisherHeaders, body: { nodeId } }),
      [200],
    );

    const latest = await accept(
      tunnel.offerSandbox({
        headers: publisherHeaders,
        body: { nodeId: randomUUID(), targets },
      }),
      [200],
    );
    await accept(openContext(), [404]);
    await withMockNowForTest(now() + 61_000, () => {
      return accept(
        tunnel.offerSandbox({
          headers: publisherHeaders,
          body: {
            nodeId: latest.body.nodeId,
            targets,
            previousPipeId: latest.body.grant.pipeId,
          },
        }),
        [409],
      );
    });
    await runs.requestCancelRun(member, unprivilegedLaunch.runId, [200]);
    await webhooks.requestAgentComplete(
      { runId: unprivilegedLaunch.runId, exitCode: 1, error: "Run cancelled" },
      { authorization: `Bearer ${unprivilegedExec.sandboxToken}` },
      [200],
    );
    activeRuns.delete(unprivilegedLaunch.runId);

    // Device access does not grant Sandbox publication rights.
    await updateFeatureSwitchesForUser(context, memberIdentity, {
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
        supportedCapabilities: [
          "node.tunnel.v2",
          "node.delegate.v1",
          "node.resources.v1",
          "node.terminal.v1",
          "node.webrtc.v1",
        ],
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
    for (const token of [
      cliToken.token,
      authorizedToken,
      authorizedExec.sandboxToken,
    ]) {
      const denied = await accept(
        tunnel.openDesktop({
          headers: { authorization: `Bearer ${token}` },
          body: tunnelPipeBody,
        }),
        [403],
      );
      expect(denied.body.error.code).toBe("FORBIDDEN");
    }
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

    await updateFeatureSwitchesForUser(context, memberIdentity, {
      [FeatureSwitchKey.NodeWebRtc]: true,
    });
    const delegated = await withMockNowForTest(grantTimeMs, () => {
      return accept(
        tunnel.delegate({ headers: agentHeaders, body: tunnelTicketBody }),
        [200],
      );
    });
    expect(delegated.body.ticketExp).toBe(cappedTicket.body.ticketExp);
    server.use(
      http.delete("*/v1/pipes/:pipeId", () => {
        return new HttpResponse(null, { status: 204 });
      }),
    );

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
        tunnel.delegate({ headers: agentHeaders, body: tunnelTicketBody }),
        [403],
      ),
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
    await updateFeatureSwitchesForUser(context, memberIdentity, {
      [FeatureSwitchKey.RemoteServicePermissions]: true,
      [FeatureSwitchKey.WebTerminal]: true,
    });
    mocks.clerk.session(memberIdentity.userId, memberIdentity.orgId);
    const request = {
      headers: { authorization: "Bearer clerk-session" },
      params: { deviceId: directDevice.id },
    };
    await accept(
      remoteDevices.setServiceAccess({
        ...request,
        body: { service: "exec", action: "deny" },
      }),
      [204],
    );
    const openTerminal = () => {
      return tunnel.openTerminal({
        headers: agentHeaders,
        body: { connectionId: directHost.hostId },
      });
    };
    await accept(openTerminal(), [403]);
    await accept(
      tunnel.openTerminal({
        headers: request.headers,
        body: { connectionId: directHost.hostId },
      }),
      [200],
    );
    await accept(
      tunnel.createTicket({ headers: agentHeaders, body: tunnelTicketBody }),
      [403],
    );
    await accept(
      tunnel.createTicket({
        headers: agentHeaders,
        body: { connectionId: directHost.hostId, services: ["tcp"] },
      }),
      [200],
    );
    await accept(
      remoteDevices.setServiceAccess({
        ...request,
        body: { service: "exec", action: "allow", expiresIn: "1h" },
      }),
      [204],
    );
    const authorizedTerminal = (await accept(openTerminal(), [200])).body;
    expect(authorizedTerminal.authorization).not.toHaveProperty("threadId");
    const terminalClaims: unknown = JSON.parse(
      Buffer.from(
        authorizedTerminal.authorization.ticket.split(".")[1] ?? "",
        "base64url",
      ).toString(),
    );
    expect(terminalClaims).toMatchObject({
      scope: ["svc:terminal"],
      aud: directHost.hostId,
      access_exp: expect.any(Number),
    });
    expect(terminalClaims).not.toHaveProperty("owner");
    await accept(
      remoteDevices.setServiceAccess({
        ...request,
        body: { service: "forward", action: "ask" },
      }),
      [204],
    );
    await accept(
      tunnel.createTicket({
        headers: agentHeaders,
        body: { connectionId: directHost.hostId, services: ["tcp"] },
      }),
      [403],
    );
    await accept(
      tunnel.createTicket({
        headers: agentHeaders,
        body: { connectionId: directHost.hostId, services: ["svc:exec"] },
      }),
      [200],
    );
    const approval = {
      ...request,
      body: {
        service: "forward",
        action: "approve",
        threadId: authorizedLaunch.threadId,
      },
    } as const;
    await accept(
      remoteDevices.setServiceAccess({
        ...approval,
        body: { ...approval.body, threadId: randomUUID() },
      }),
      [404],
    );
    await accept(remoteDevices.setServiceAccess(approval), [204]);
    await accept(
      tunnel.createTicket({ headers: agentHeaders, body: tunnelTicketBody }),
      [200],
    );
    await accept(
      remoteDevices.setServiceAccess({
        ...request,
        body: { service: "forward", action: "deny" },
      }),
      [204],
    );
    await accept(remoteDevices.setServiceAccess(approval), [404]);
    await accept(
      tunnel.createTicket({ headers: agentHeaders, body: tunnelTicketBody }),
      [403],
    );
    await updateFeatureSwitchesForUser(context, memberIdentity, {
      [FeatureSwitchKey.NodeOwnerAccess]: true,
      [FeatureSwitchKey.RemoteServicePermissions]: true,
      [FeatureSwitchKey.WebTerminal]: true,
    });
    mocks.clerk.session(memberIdentity.userId, memberIdentity.orgId);
    const resources = () => {
      return tunnel.createTicket({
        headers: agentHeaders,
        body: { connectionId: directHost.hostId, services: ["svc:resources"] },
      });
    };
    // An existing file grant does not include machine data.
    await accept(resources(), [403]);
    await accept(
      remoteDevices.setServiceAccess({
        ...request,
        body: { service: "resources", action: "allow", expiresIn: "1h" },
      }),
      [204],
    );
    await accept(resources(), [200]);
    await accept(
      tunnel.createTicket({ headers: agentHeaders, body: tunnelTicketBody }),
      [403],
    );
    await accept(
      remoteDevices.setServiceAccess({
        ...request,
        body: { service: "resources", action: "deny" },
      }),
      [204],
    );
    await accept(resources(), [403]);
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
    await runs.requestCancelRun(member, authorizedLaunch.runId, [200]);
    await webhooks.requestAgentComplete(
      { runId: authorizedLaunch.runId, exitCode: 1, error: "Run cancelled" },
      { authorization: `Bearer ${authorizedExec.sandboxToken}` },
      [200],
    );
    activeRuns.delete(authorizedLaunch.runId);
    await accept(openTerminal(), [403]);
  });
});
