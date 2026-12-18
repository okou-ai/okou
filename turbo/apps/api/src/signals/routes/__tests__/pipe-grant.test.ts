import { http, HttpResponse } from "msw";
import { server } from "../../../mocks/server";
import { generateKeyPairSync, randomUUID, sign } from "node:crypto";
import { describe, expect, it, onTestFinished } from "vitest";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import {
  nodeTunnelContract,
  type IrohSandboxTransport,
  type NodeTunnelService,
} from "@okouai/api-contracts/contracts/node-tunnel";
import { computerUsePipeWakeEvent } from "@okouai/api-contracts/contracts/realtime";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv, mockOptionalEnv } from "../../../lib/env";
import { now, withMockNowForTest } from "../../../lib/time";
import { settleIncludingAbort } from "../../utils";
import { featureSwitchesRoutes } from "../feature-switches";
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
import { createPublicComputerUseHosts } from "./helpers/public-computer-use-hosts";
import { captureConnectorExternalState } from "./helpers/public-connector-actor";
import { publishedChannelMessages } from "./helpers/realtime-publications";
import { createRouteMocks } from "./helpers/route-test";

const PIPE_GRANT_TTL_SECONDS = 60 * 60;

function pipeGrant<T>(grant: T | undefined): T {
  if (!grant) {
    throw new Error("Expected a V2 Pipe grant");
  }
  return grant;
}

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

  it("pairs two live Runs in both directions while keeping publications independent", async () => {
    const member = bdd.user();
    const identity = orgActor(member);
    bdd.acceptStorageWrites();
    runs.acceptStorageDownloads();
    runs.acceptTelemetryIngest();
    chatFixture.chatCallbacks.disableVapid();
    mockOptionalEnv("OPENROUTER_API_KEY", "bdd-pipe-grant-key");
    const group = await runs.configureRunnerGroup({ maxConcurrent: 4 });
    await runs.grantProEntitlement(member);
    mocks.clerk.session(identity.userId, identity.orgId);
    const tunnel = setupApp({ context, routes: nodeTunnelRoutes })(
      nodeTunnelContract,
    );
    const launch = async (actor = member, sourceToken?: string) => {
      if (sourceToken) {
        await chatFixture.requestSendEventWithBearer(
          sourceToken,
          { clientEventId: randomUUID(), prompt: "Delegate peer pipe" },
          [201],
        );
      } else {
        await chatFixture.sendChatRun(actor, {
          prompt: "Peer pipe",
          model: null,
          computerUseHostId: null,
        });
      }
      const execution = await runs.nextReceivedExecution(group);
      const { runId } = execution;
      const token = execution.platformEnvironment.OKOU_TOKEN;
      if (!token) {
        throw new Error("Expected an Okou Run token");
      }
      const headers = {
        authorization: `Bearer ${token}`,
      };
      return {
        runId,
        token,
        headers,
        finish: async () => {
          await runs.requestCancelRun(actor, runId, [200]);
          await webhooks.requestAgentComplete(
            { runId, exitCode: 1, error: "Run cancelled" },
            { authorization: `Bearer ${execution.sandboxToken}` },
            [200],
          );
        },
      };
    };
    const a = await launch();
    const port = 38_657;
    const publish = (
      peer: typeof a,
      target: string,
      nodeId: string = randomUUID(),
      previousPipeId?: string,
    ) => {
      return tunnel.offerSandbox({
        headers: peer.headers,
        body: {
          nodeId,
          targets: [target],
          ...(previousPipeId ? { previousPipeId } : {}),
        },
      });
    };
    const claim = (peer: typeof a, host: typeof a, destination = port) => {
      return tunnel.openSandboxPort({
        headers: peer.headers,
        body: { runId: host.runId, port: destination },
      });
    };
    const agent = (peer: typeof a, host: typeof a) => {
      return tunnel.openAgentContext({
        headers: peer.headers,
        body: { runId: host.runId },
      });
    };
    const target = `tcp://127.0.0.1:${port}`;
    const contextOffer = await accept(publish(a, "svc:agent:context"), [200]);
    const first = await accept(publish(a, target), [200]);
    await accept(publish(a, target), [409]);
    for (const other of [
      bdd.user({ orgId: identity.orgId, orgRole: "org:member" }),
      bdd.user({ userId: identity.userId }),
    ]) {
      const otherIdentity = orgActor(other);
      if (otherIdentity.orgId !== identity.orgId) {
        await runs.grantProEntitlement(other);
      } else {
        await bdd.completeOnboarding(other);
      }
      mocks.clerk.session(otherIdentity.userId, otherIdentity.orgId);
      const outsider = await launch(other);
      await accept(publish(outsider, target), [200]);
      await accept(agent(outsider, a), [404]);
      await accept(claim(outsider, a), [404]);
      await accept(claim(a, outsider), [404]);
      await outsider.finish();
    }
    mocks.clerk.session(identity.userId, identity.orgId);
    const b = await launch(member, a.token);
    await accept(publish(b, target), [200]);
    await accept(claim(a, a), [404]);
    const uppercaseA = { ...a, runId: a.runId.toUpperCase() };
    await accept(claim(a, uppercaseA), [404]);
    await accept(agent(a, uppercaseA), [404]);
    await accept(claim(b, a, port + 1), [404]);
    await accept(
      tunnel.openSandboxPort({
        headers: { authorization: "Bearer clerk-session" },
        body: { runId: a.runId, port },
      }),
      [403],
    );
    await accept(claim(a, b), [200]);
    const opened = await accept(claim(b, uppercaseA), [200]);
    expect(opened.body.authorization.nodeId).toBe(
      `sandbox:${a.runId}:${first.body.nodeId}`,
    );
    const claims: unknown = JSON.parse(
      Buffer.from(
        opened.body.authorization.ticket.split(".")[1] ?? "",
        "base64url",
      ).toString(),
    );
    expect(claims).toMatchObject({
      scope: [target],
      aud: opened.body.authorization.nodeId,
    });
    expect(pipeGrant(opened.body.grant).pipeId).toBe(
      pipeGrant(first.body.grant).pipeId,
    );
    expect(opened.body.grant).not.toHaveProperty("hostSig");
    await accept(claim(b, a), [404]);
    await accept(
      publish(a, target, first.body.nodeId, pipeGrant(first.body.grant).pipeId),
      [200],
    );
    const second = await accept(publish(a, "tcp://127.0.0.1:8080"), [200]);
    await accept(
      tunnel.releaseSandbox({
        headers: a.headers,
        body: { nodeId: second.body.nodeId },
      }),
      [200],
    );
    await accept(claim(b, a, 8080), [404]);
    await accept(claim(b, a), [200]);
    const ctx = await accept(
      tunnel.openAgentContext({
        headers: { authorization: "Bearer clerk-session" },
        body: { runId: a.runId },
      }),
      [200],
    );
    expect(pipeGrant(ctx.body.grant).pipeId).toBe(
      pipeGrant(contextOffer.body.grant).pipeId,
    );
    const next = await accept(
      publish(
        a,
        "svc:agent:context",
        contextOffer.body.nodeId,
        pipeGrant(contextOffer.body.grant).pipeId,
      ),
      [200],
    );
    const peerContext = await accept(agent(b, uppercaseA), [200]);
    expect(peerContext.body.authorization.nodeId).toBe(
      `context:${a.runId}:${next.body.nodeId}:${pipeGrant(next.body.grant).pipeId}`,
    );
    expect(pipeGrant(peerContext.body.grant).pipeId).toBe(
      pipeGrant(next.body.grant).pipeId,
    );
    await accept(agent(b, a), [404]);
    const manual = await accept(publish(b, "svc:agent"), [200]);
    await accept(
      tunnel.openAgentContext({
        headers: { authorization: "Bearer clerk-session" },
        body: { runId: b.runId },
      }),
      [404],
    );
    const service = await accept(agent(a, b), [200]);
    expect(pipeGrant(service.body.grant).pipeId).toBe(
      pipeGrant(manual.body.grant).pipeId,
    );
    expect(service.body.authorization.nodeId).toBe(
      `sandbox:${b.runId}:${manual.body.nodeId}`,
    );
    const agentClaims: unknown = JSON.parse(
      Buffer.from(
        service.body.authorization.ticket.split(".")[1] ?? "",
        "base64url",
      ).toString(),
    );
    expect(agentClaims).toMatchObject({
      scope: ["svc:agent"],
      aud: service.body.authorization.nodeId,
    });
    expect(service.body.authorization.ticketExp).toBeLessThanOrEqual(
      pipeGrant(service.body.grant).exp,
    );
    await accept(agent(a, b), [404]);
    await accept(
      publish(
        b,
        "svc:agent",
        manual.body.nodeId,
        pipeGrant(manual.body.grant).pipeId,
      ),
      [200],
    );
    await accept(publish(a, "tcp://127.0.0.1:8080"), [200]);
    await a.finish();
    await accept(agent(a, b), [404]);
    await accept(claim(b, a, 8080), [404]);
    await b.finish();
  });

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
    expect(pipeGrant(offered.body.grant).hostSig).toMatch(
      /^[A-Za-z0-9_-]{43}$/,
    );
    expect(offered.body.grant).not.toHaveProperty("clientSig");

    const replacement = {
      nodeId,
      targets,
      previousPipeId: pipeGrant(offered.body.grant).pipeId,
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
    expect(pipeGrant(rotated.body.grant).pipeId).not.toBe(
      pipeGrant(offered.body.grant).pipeId,
    );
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
    await accept(openContext(publisherHeaders), [404]);
    await accept(
      openContext({ authorization: "Bearer " + cliToken.token }),
      [403],
    );
    const stream = await accept(openContext(), [200]);
    expect(stream.body.authorization.ticketExp).toBeLessThanOrEqual(
      pipeGrant(stream.body.grant).exp,
    );
    expect(pipeGrant(stream.body.grant).pipeId).toBe(
      pipeGrant(contextOffer.body.grant).pipeId,
    );
    expect(stream.body.authorization.nodeId).toBe(
      `context:${runId}:${nodeId}:${pipeGrant(stream.body.grant).pipeId}`,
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
            previousPipeId: pipeGrant(latest.body.grant).pipeId,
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
          query: { screen: "native" },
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

    const grant = async (expiresIn: "always" | "1h" | null) => {
      await accept(
        remoteDevices.setServiceAccess({
          headers: { authorization: "Bearer clerk-session" },
          params: { deviceId: directDevice.id },
          body: expiresIn
            ? { service: "mac", action: "allow", expiresIn }
            : { service: "mac", action: "deny" },
        }),
        [204],
      );
    };
    await grant("always");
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
    await withMockNowForTest(grantTimeMs - 3_480_000, () => {
      return grant("1h");
    });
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
    await grant(null);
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

    const request = {
      headers: { authorization: "Bearer clerk-session" },
      params: { deviceId: directDevice.id },
    };
    // Reset the denied Mac to ask before approving it from the chat.
    await accept(
      remoteDevices.setServiceAccess({
        ...request,
        body: { service: "mac", action: "ask" },
      }),
      [204],
    );
    const directory = await accept(
      remoteDevices.list({ headers: request.headers }),
      [200],
    );
    expect(
      directory.body.devices.find((device) => {
        return device.id === directDevice.id;
      }),
    ).toMatchObject({ batchAccess: true, accessAllowed: false });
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
    const approval = {
      ...request,
      body: {
        service: "mac",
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
        body: { service: "mac", action: "deny" },
      }),
      [204],
    );
    await accept(remoteDevices.setServiceAccess(approval), [404]);
    await accept(openTerminal(), [403]);
    await accept(
      tunnel.createTicket({ headers: agentHeaders, body: tunnelTicketBody }),
      [403],
    );
    mocks.clerk.session(memberIdentity.userId, memberIdentity.orgId);
    const resources = () => {
      return tunnel.createTicket({
        headers: agentHeaders,
        body: { connectionId: directHost.hostId, services: ["svc:resources"] },
      });
    };
    // Resource access follows the same Mac permission.
    await accept(resources(), [403]);
    await accept(
      remoteDevices.setServiceAccess({
        ...request,
        body: { service: "mac", action: "allow", expiresIn: "1h" },
      }),
      [204],
    );
    await accept(resources(), [200]);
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
      tunnel.createTicket({ headers: agentHeaders, body: tunnelTicketBody }),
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
    await runs.requestCancelRun(member, authorizedLaunch.runId, [200]);
    await webhooks.requestAgentComplete(
      { runId: authorizedLaunch.runId, exitCode: 1, error: "Run cancelled" },
      { authorization: `Bearer ${authorizedExec.sandboxToken}` },
      [200],
    );
    activeRuns.delete(authorizedLaunch.runId);
    await accept(openTerminal(), [403]);
  });

  it("verifies Sandbox irohTransport proofs and gates v3 metadata behind FeatureSwitchKey.NodeTunnelV3", async () => {
    const member = bdd.user();
    const identity = orgActor(member);
    bdd.acceptStorageWrites();
    runs.acceptStorageDownloads();
    runs.acceptTelemetryIngest();
    chatFixture.chatCallbacks.disableVapid();
    mockOptionalEnv("OPENROUTER_API_KEY", "bdd-sandbox-v3-key");
    const group = await runs.configureRunnerGroup({ maxConcurrent: 2 });
    await runs.grantProEntitlement(member);
    mocks.clerk.session(identity.userId, identity.orgId);

    const tunnel = setupApp({ context, routes: nodeTunnelRoutes })(
      nodeTunnelContract,
    );
    const switches = setupApp({ context, routes: featureSwitchesRoutes })(
      featureSwitchesContract,
    );

    await chatFixture.sendChatRun(member, {
      prompt: "Sandbox V3 offer",
      model: null,
      computerUseHostId: null,
    });
    const execution = await runs.nextReceivedExecution(group);
    const { runId } = execution;
    const runToken = execution.platformEnvironment.OKOU_TOKEN;
    if (!runToken) {
      throw new Error("Expected OKOU_TOKEN");
    }
    const runHeaders = { authorization: `Bearer ${runToken}` };
    const sessionHeaders = { authorization: "Bearer clerk-session" };
    onTestFinished(async () => {
      await runs.requestCancelRun(member, runId, [200]);
      await webhooks.requestAgentComplete(
        { runId, exitCode: 1, error: "Run cancelled" },
        { authorization: `Bearer ${execution.sandboxToken}` },
        [200],
      );
    });

    const { privateKey: relaySigningPrivateKey } =
      generateKeyPairSync("ed25519");
    const relaySigningSeed = relaySigningPrivateKey
      .export({ format: "der", type: "pkcs8" })
      .subarray(-32)
      .toString("base64url");
    mockEnv("OKOU_RELAY_ENV", "preview");
    mockEnv("OKOU_RELAY_TOKEN_PRIVATE_KEY", relaySigningSeed);
    server.use(
      http.get("https://relay.okou.site/v1/relays", () => {
        return HttpResponse.json({
          relays: [
            "https://wnam.relay.okou.site/",
            "https://apac.relay.okou.site/",
          ],
        });
      }),
    );

    const nodeId = randomUUID();
    const { publicKey, privateKey } = generateKeyPairSync("ed25519");
    const rawPub = publicKey
      .export({ type: "spki", format: "der" })
      .subarray(-32);
    const endpointId = rawPub.toString("hex");
    const proofTimestamp = Math.floor(now() / 1000);
    const signSandboxTransport = (
      subject: string,
      relayUrls: string[] = ["https://wnam.relay.okou.site"],
    ): IrohSandboxTransport => {
      const endpointProof = sign(
        null,
        Buffer.from(
          `okou-iroh-endpoint-proof-v3\n${subject}\n${endpointId}\n${proofTimestamp}`,
          "utf8",
        ),
        privateKey,
      ).toString("base64url");
      return {
        endpointId,
        endpointProof,
        proofTimestamp,
        relayUrls,
        directAddrs: ["127.0.0.1:41234"],
      };
    };

    // Tampered proof is rejected with 400 INVALID_IROH_TRANSPORT.
    const badProof = await accept(
      tunnel.offerSandbox({
        headers: runHeaders,
        body: {
          nodeId,
          targets: ["svc:agent"],
          irohTransport: signSandboxTransport(`sandbox:${runId}:wrong-node`),
        },
      }),
      [400],
    );
    expect(badProof.body.error.code).toBe("INVALID_IROH_TRANSPORT");

    // Untrusted relay is rejected with 400.
    await accept(
      tunnel.offerSandbox({
        headers: runHeaders,
        body: {
          nodeId,
          targets: ["svc:agent"],
          irohTransport: signSandboxTransport(`sandbox:${runId}:${nodeId}`, [
            "https://evil.example.com",
          ]),
        },
      }),
      [400],
    );

    // Valid sandbox irohTransport registers cleanly.
    const validTransport = signSandboxTransport(`sandbox:${runId}:${nodeId}`);
    const contextOffer = await accept(
      tunnel.offerSandbox({
        headers: runHeaders,
        body: {
          nodeId,
          targets: ["svc:agent:context"],
          irohTransport: validTransport,
        },
      }),
      [200],
    );

    expect(contextOffer.body.leaseId).toBeDefined();
    await accept(
      tunnel.openAgentContext({ headers: sessionHeaders, body: { runId } }),
      [404],
    );

    // Opt in via FeatureSwitchKey.NodeTunnelV3: returns `v3` + `eid`-bound ticket.
    await accept(
      switches.update({
        headers: sessionHeaders,
        body: { switches: { [FeatureSwitchKey.NodeTunnelV3]: true } },
      }),
      [200],
    );

    const onContextOffer = await accept(
      tunnel.offerSandbox({
        headers: runHeaders,
        body: {
          nodeId,
          targets: ["svc:agent:context"],
          previousLeaseId: contextOffer.body.leaseId,
          irohTransport: validTransport,
        },
      }),
      [200],
    );

    if (!("irohRelays" in onContextOffer.body)) {
      throw new Error("Expected a V3 lease");
    }
    expect(onContextOffer.body.irohRelays).toStrictEqual([
      "https://wnam.relay.okou.site",
      "https://apac.relay.okou.site",
    ]);
    expect(onContextOffer.body.irohRelayToken).toMatch(/^okr1\./u);

    const onContext = await accept(
      tunnel.openAgentContext({ headers: sessionHeaders, body: { runId } }),
      [200],
    );
    expect(onContext.body.v3?.target).toMatchObject({
      nodeId: `context:${runId}:${nodeId}:${onContextOffer.body.leaseId}`,
      endpointId,
      relayUrls: [
        "https://wnam.relay.okou.site",
        "https://apac.relay.okou.site",
      ],
      directAddrs: ["127.0.0.1:41234"],
    });
    expect(onContext.body.v3?.target.relayToken).toMatch(/^okr1\./u);
    const onClaims: unknown = JSON.parse(
      Buffer.from(
        onContext.body.authorization.ticket.split(".")[1] ?? "",
        "base64url",
      ).toString("utf8"),
    );
    expect(onClaims).toMatchObject({ eid: endpointId, scope: ["svc:agent"] });

    // Also publish a sandbox TCP port and claim it from a peer run over V3.
    const portNodeId = randomUUID();
    await accept(
      tunnel.offerSandbox({
        headers: runHeaders,
        body: {
          nodeId: portNodeId,
          targets: ["tcp://127.0.0.1:8080"],
          irohTransport: signSandboxTransport(`sandbox:${runId}:${portNodeId}`),
        },
      }),
      [200],
    );
    await chatFixture.requestSendEventWithBearer(
      runToken,
      { clientEventId: randomUUID(), prompt: "Peer sandbox V3 caller" },
      [201],
    );
    const peerExec = await runs.nextReceivedExecution(group);
    expect(peerExec.platformEnvironment.OKOU_TUNNEL_V3).toBe("1");
    const peerToken = peerExec.platformEnvironment.OKOU_TOKEN;
    if (!peerToken) {
      throw new Error("Expected peer OKOU_TOKEN");
    }
    onTestFinished(async () => {
      await runs.requestCancelRun(member, peerExec.runId, [200]);
      await webhooks.requestAgentComplete(
        { runId: peerExec.runId, exitCode: 1, error: "Run cancelled" },
        { authorization: `Bearer ${peerExec.sandboxToken}` },
        [200],
      );
    });

    const onPort = await accept(
      tunnel.openSandboxPort({
        headers: { authorization: `Bearer ${peerToken}` },
        body: { runId, port: 8080 },
      }),
      [200],
    );
    expect(onPort.body.v3?.target).toMatchObject({
      nodeId: `sandbox:${runId}:${portNodeId}`,
      endpointId,
      relayUrls: [
        "https://wnam.relay.okou.site",
        "https://apac.relay.okou.site",
      ],
      directAddrs: ["127.0.0.1:41234"],
    });
    expect(onPort.body.v3?.target.relayToken).toMatch(/^okr1\./u);
    const portClaims: unknown = JSON.parse(
      Buffer.from(
        onPort.body.authorization.ticket.split(".")[1] ?? "",
        "base64url",
      ).toString("utf8"),
    );
    expect(portClaims).toMatchObject({
      eid: endpointId,
      scope: ["tcp://127.0.0.1:8080"],
    });
  });
});
