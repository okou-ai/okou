import { createHmac, hkdfSync, randomUUID } from "node:crypto";
import { describe, expect, it, onTestFinished } from "vitest";
import { desktopShellContract } from "@okouai/api-contracts/contracts/desktop-shell";
import { desktopShellAuthorizationContract } from "@okouai/api-contracts/contracts/desktop-shell-authorization";
import {
  nodeTunnelContract,
  type NodeTunnelService,
} from "@okouai/api-contracts/contracts/node-tunnel";
import { computerUsePipeWakeEvent } from "@okouai/api-contracts/contracts/realtime";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { env, mockOptionalEnv } from "../../../lib/env";
import { now, withMockNowForTest } from "../../../lib/time";
import { settleIncludingAbort } from "../../utils";
import { computerUseRoutes } from "../computer-use";
import { desktopShellAuthorizationRoutes } from "../desktop-shell-authorization";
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
const TEST_PORT = 3000;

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

describe("Desktop Shell pipe relay grant route", () => {
  const context = testContext();
  const mocks = createRouteMocks(context);
  const bdd = createBddApi(context);
  const runs = createRunsApi(context);
  const chatFixture = createChatEventsFixture(context);
  const webhooks = createWebhookCallbackApi(context);
  const authOrg = createAuthOrgBddApi(context);
  const hosts = createPublicComputerUseHosts(context);

  it("mints role- and port-bound HKDF-signed 1-hour pipe grants only for authorized hosts and rejects unauthorized callers", async () => {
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

    const client = setupApp({ context, routes: computerUseRoutes })(
      desktopShellContract,
    );
    const remoteDevices = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );
    const tunnel = setupApp({ context, routes: nodeTunnelRoutes })(
      nodeTunnelContract,
    );
    const shellAuthorizations = setupApp({
      context,
      routes: desktopShellAuthorizationRoutes,
    })(desktopShellAuthorizationContract);

    // 1. Unauthenticated caller -> 401
    await accept(
      client.createPipe({ headers: {}, body: { port: TEST_PORT } }),
      [401],
    );

    // 2. Human Clerk session -> 403 (accept: ["agent"])
    const memberIdentity = orgActor(member);
    mocks.clerk.session(memberIdentity.userId, memberIdentity.orgId);
    await accept(
      client.createPipe({
        headers: { authorization: "Bearer clerk-session" },
        body: { port: TEST_PORT },
      }),
      [403],
    );

    // 3. CLI PAT token -> 403 (accept: ["agent"])
    const cliToken = await authOrg.createCliToken(member, (fn) => {
      return fn();
    });
    await accept(
      client.createPipe({
        headers: { authorization: `Bearer ${cliToken.token}` },
        body: { port: TEST_PORT },
      }),
      [403],
    );

    // 4. Agent Run without computer-use:shell:write capability -> 403
    await updateFeatureSwitchesForUser(context, memberIdentity, {
      [FeatureSwitchKey.RemoteDevices]: false,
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
      client.createPipe({
        headers: { authorization: `Bearer ${unprivilegedOkouToken}` },
        body: { port: TEST_PORT },
      }),
      [403],
    );
    expect(missingCapability.body.error.code).toBe("FORBIDDEN");
    expect(missingCapability.body.error.message).toBe(
      "Missing required capability: computer-use:shell:write",
    );
    // Runner sandbox callback token (not agent OKOU_TOKEN) -> 403
    await accept(
      client.createPipe({
        headers: { authorization: `Bearer ${unprivilegedExec.sandboxToken}` },
        body: { port: TEST_PORT },
      }),
      [403],
    );

    await runs.requestCancelRun(member, unprivilegedLaunch.runId, [200]);
    await webhooks.requestAgentComplete(
      { runId: unprivilegedLaunch.runId, exitCode: 1, error: "Run cancelled" },
      { authorization: `Bearer ${unprivilegedExec.sandboxToken}` },
      [200],
    );
    activeRuns.delete(unprivilegedLaunch.runId);

    // 5. Authorized agent Run with RemoteDevices (grants computer-use:shell:write)
    await updateFeatureSwitchesForUser(context, memberIdentity, {
      [FeatureSwitchKey.RemoteDevices]: true,
      [FeatureSwitchKey.NodeTunnel]: true,
    });
    const unsupportedHost = await hosts.start(
      member,
      (fn) => {
        return fn();
      },
      {
        hostName: "No Direct Pipe Mac",
        supportedCapabilities: ["directories.pipe"],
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
          "pipe.direct",
          "directories.pipe",
          "node.tunnel.v1",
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
      client.createPipe({
        headers: { authorization: `Bearer ${authorizedExec.sandboxToken}` },
        body: { hostId: directHost.hostId, port: TEST_PORT },
      }),
      [403],
    );
    const authorizedToken = authorizedExec.platformEnvironment.OKOU_TOKEN;
    if (!authorizedToken) {
      throw new Error("Expected authorized execution OKOU_TOKEN");
    }

    // Without active Remote Device authorization, pipe grant creation is rejected with 403.
    await accept(
      client.createPipe({
        headers: { authorization: `Bearer ${authorizedToken}` },
        body: { hostId: directHost.hostId, port: TEST_PORT },
      }),
      [403],
    );

    // The node tunnel routes follow the same rule: before approval an agent
    // gets neither a ticket nor a relay pipe.
    const agentHeaders = { authorization: `Bearer ${authorizedToken}` };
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

    // N2: remove with the routes. Clients that still ask for a Shell approval
    // are pointed at Remote Device access, and old Shell cards find nothing.
    const shellRequest = await accept(
      shellAuthorizations.create({
        headers: agentHeaders,
        body: { reason: "Run a command", hostId: directHost.hostId },
      }),
      [409],
    );
    expect(shellRequest.body.error.code).toBe("REMOTE_DEVICE_ACCESS_REQUIRED");
    mocks.clerk.session(memberIdentity.userId, memberIdentity.orgId);
    const shellCard = await accept(
      shellAuthorizations.get({
        headers: { authorization: "Bearer clerk-session" },
        params: { id: randomUUID() },
      }),
      [404],
    );
    expect(shellCard.body.error.code).toBe("NOT_FOUND");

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

    // A host without pipe.direct is rejected with 409 and receives no pipeWake.
    await accept(
      client.createPipe({
        headers: { authorization: `Bearer ${authorizedToken}` },
        body: { hostId: unsupportedHost.hostId, port: TEST_PORT },
      }),
      [409],
    );
    // A host from before the node tunnel answers the code the CLI falls back
    // on, for tickets and for relay pipes.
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
      expect(unsupported.body.error.code).toBe("NODE_TUNNEL_UNSUPPORTED");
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

    // A host advertising pipe.direct receives role- and port-bound HKDF-signed
    // 1-hour grants and a stateless Ably pipeWake.
    const grantTimeMs = now();
    acceptedTime = grantTimeMs;
    const portRequest = {
      headers: { authorization: `Bearer ${authorizedToken}` },
      body: { hostId: directHost.hostId, port: TEST_PORT },
    };
    const first = await withMockNowForTest(grantTimeMs, () => {
      return accept(client.createPipe(portRequest), [200]);
    });
    const second = await accept(client.createPipe(portRequest), [200]);

    expect(first.headers.get("cache-control")).toBe("private, no-store");
    expect(first.body.pipeId).toMatch(/^[A-Za-z0-9_-]{43}$/u);
    expect(second.body.pipeId).not.toBe(first.body.pipeId);
    expect(first.body.sub).toBe(
      `${memberIdentity.orgId}:${memberIdentity.userId}`,
    );
    expect(first.body.port).toBe(TEST_PORT);
    expect(first.body.threadId).toBe(authorizedLaunch.threadId);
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
    expect(first.body.exp).toBe(
      Math.floor(grantTimeMs / 1000) + PIPE_GRANT_TTL_SECONDS,
    );

    const expectedKey = Buffer.from(
      hkdfSync(
        "sha256",
        Buffer.from(env("SECRETS_ENCRYPTION_KEY"), "hex"),
        "",
        "okou-pipe-signing-v1",
        32,
      ),
    );
    const expectedClientSig = createHmac("sha256", expectedKey)
      .update(
        `v3:${first.body.pipeId}:${first.body.sub}:client:${TEST_PORT}:${first.body.exp}`,
      )
      .digest("base64url");
    const expectedHostSig = createHmac("sha256", expectedKey)
      .update(
        `v3:${first.body.pipeId}:${first.body.sub}:host:${TEST_PORT}:${first.body.exp}`,
      )
      .digest("base64url");
    expect(first.body.clientSig).toBe(expectedClientSig);
    expect(first.body.hostSig).toBe(expectedHostSig);
    expect(first.body.clientSig).not.toBe(first.body.hostSig);
    expect(first.body.wakeMode).toBe("direct");
    expect(first.body.relayUrl).toBe("wss://pipe.okou.site");

    const directGrant = await withMockNowForTest(grantTimeMs, () => {
      return accept(
        client.createPipe({
          headers: { authorization: `Bearer ${authorizedToken}` },
          body: { hostId: directHost.hostId, port: 1, mode: "remote" },
        }),
        [200],
      );
    });
    expect(directGrant.body.wakeMode).toBe("direct");
    expect(directGrant.body.relayUrl).toBe("wss://pipe.okou.site");

    const initialWakes = publishedChannelMessages(
      context.mocks,
      computerUsePipeWakeEvent,
    );
    expect(initialWakes).toHaveLength(1);
    expect(initialWakes[0]?.payload).toStrictEqual({
      pipeId: directGrant.body.pipeId,
      sub: directGrant.body.sub,
      port: 1,
      exp: directGrant.body.exp,
      hostSig: directGrant.body.hostSig,
      mode: "remote",
      relayUrl: "wss://pipe.okou.site",
    });

    // Idempotent wake retry re-publishes Ably pipeWake after verifying clientSig.
    await withMockNowForTest(grantTimeMs, () => {
      return accept(
        client.wakePipe({
          headers: { authorization: `Bearer ${authorizedToken}` },
          body: {
            hostId: directHost.hostId,
            pipeId: directGrant.body.pipeId,
            port: 1,
            exp: directGrant.body.exp,
            clientSig: directGrant.body.clientSig,
            mode: "remote",
          },
        }),
        [200],
      );
    });
    expect(
      publishedChannelMessages(context.mocks, computerUsePipeWakeEvent),
    ).toHaveLength(2);

    // Tampered clientSig is rejected without publishing another wake.
    await withMockNowForTest(grantTimeMs, () => {
      return accept(
        client.wakePipe({
          headers: { authorization: `Bearer ${authorizedToken}` },
          body: {
            hostId: directHost.hostId,
            pipeId: directGrant.body.pipeId,
            port: 1,
            exp: directGrant.body.exp,
            clientSig: "A".repeat(43),
            mode: "remote",
          },
        }),
        [403],
      );
    });
    expect(
      publishedChannelMessages(context.mocks, computerUsePipeWakeEvent),
    ).toHaveLength(2);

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
    expect(tunnelWakes).toHaveLength(3);
    expect(tunnelWakes[2]?.payload).toMatchObject({
      pipeId: tunnelPipe.body.pipeId,
      exp: tunnelPipe.body.exp,
      mode: "tunnel",
    });
    // It reaches the same host as the direct pipe wakes above.
    expect(tunnelWakes[2]?.channel).toBe(tunnelWakes[0]?.channel);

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

    // With the `nodeTunnel` switch off, the agent is told to keep the legacy
    // pipe modes, like the browser.
    await updateFeatureSwitchesForUser(context, memberIdentity, {
      [FeatureSwitchKey.RemoteDevices]: true,
      [FeatureSwitchKey.NodeTunnel]: false,
    });
    for (const disabled of await Promise.all([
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
      expect(disabled.body.error.code).toBe("NODE_TUNNEL_UNSUPPORTED");
    }
    await updateFeatureSwitchesForUser(context, memberIdentity, {
      [FeatureSwitchKey.RemoteDevices]: true,
      [FeatureSwitchKey.NodeTunnel]: true,
    });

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
    await accept(client.createPipe(portRequest), [403]);
    await withMockNowForTest(grantTimeMs, () => {
      return accept(
        client.wakePipe({
          headers: { authorization: `Bearer ${authorizedToken}` },
          body: {
            hostId: directHost.hostId,
            pipeId: directGrant.body.pipeId,
            port: 1,
            exp: directGrant.body.exp,
            clientSig: directGrant.body.clientSig,
            mode: "remote",
          },
        }),
        [403],
      );
    });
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
