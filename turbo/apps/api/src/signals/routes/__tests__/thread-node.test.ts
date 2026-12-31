import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { HttpResponse } from "msw";
import { randomUUID } from "node:crypto";
import { describe, expect, it, onTestFinished } from "vitest";
import {
  threadNodeContract,
  type ThreadNodeConnectRequest,
  type ThreadNodeTransport,
} from "@okouai/api-contracts/contracts/node-tunnel";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockOptionalEnv } from "../../../lib/env";
import { now } from "../../../lib/time";
import { nodeTunnelRoutes } from "../node-tunnel";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import {
  createChatEventsFixture,
  requireOrgId,
} from "./helpers/chat-events-fixture";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { makeIrohTransport, setupOkouRelayEnv } from "./helpers/iroh-host";
import { createRouteMocks } from "./helpers/route-test";

function ticketClaims(ticket: string): unknown {
  return JSON.parse(
    Buffer.from(ticket.split(".")[1] ?? "", "base64url").toString("utf8"),
  );
}

const currentHost = Object.freeze({
  epoch: randomUUID().replaceAll("-", ""),
});

describe("Thread node admission", () => {
  const context = testContext();
  const mocks = createRouteMocks(context);
  const bdd = createBddApi(context);
  const runs = createRunsApi(context);
  const chat = createChatEventsFixture(context);
  const webhooks = createWebhookCallbackApi(context);
  const api = setupApp({ context, routes: nodeTunnelRoutes })(
    threadNodeContract,
  );
  const session = { authorization: "Bearer clerk-session" };

  async function workspace() {
    const actor = bdd.user();
    bdd.acceptStorageWrites();
    runs.acceptStorageDownloads();
    runs.acceptTelemetryIngest();
    chat.chatCallbacks.disableVapid();
    mockOptionalEnv("OPENROUTER_API_KEY", "bdd-thread-node-key");
    setupOkouRelayEnv();
    await runs.configureRunnerGroup({ maxConcurrent: 2 });
    await runs.grantProEntitlement(actor);
    mocks.clerk.session(actor.userId, actor.orgId);
    return actor;
  }

  async function start(actor: ApiTestUser, existing?: string) {
    const { runId, threadId } = await chat.sendChatRun(actor, {
      prompt: "Start a temporary node",
      model: null,
      ...(existing ? { threadId: existing } : {}),
    });
    const { runnerId, heartbeatGeneration, executionContext } =
      runs.dispatchedRun(runId);
    const headers = {
      authorization: `Bearer ${executionContext.platformEnvironment.OKOU_TOKEN}`,
    };
    const binding = `thread:${threadId}:${runId}:${runnerId}:${heartbeatGeneration}`;
    const { transport, endpointId } = makeIrohTransport(binding);
    let done = false;
    async function finish() {
      await webhooks.requestAgentComplete(
        { runId, exitCode: 0, completion: {} },
        { authorization: `Bearer ${executionContext.sandboxToken}` },
        [200],
      );
      done = true;
    }
    onTestFinished(async () => {
      if (!done) {
        await finish();
      }
    });
    return {
      runId,
      threadId,
      headers,
      binding,
      transport,
      endpointId,
      finish,
      register(irohTransport = transport) {
        return api.register({ headers, body: { irohTransport } });
      },
      state(irohTransport: ThreadNodeTransport = transport) {
        return api.state({ headers, body: { irohTransport } });
      },
      withdraw() {
        return api.unregister({ headers, body: { endpointId } });
      },
      presence() {
        return api.realtimeToken({ headers, body: { endpointId } });
      },
      dial(
        credentials = session,
        target: ThreadNodeConnectRequest["target"] = "svc:agent:context",
      ) {
        return api.connectV3({
          headers: credentials,
          query: { service: "sandbox" },
          body: { threadId, target },
        });
      },
    };
  }

  it("rejects a displaced Runner's registration and withdrawal for the same Run", async () => {
    const member = bdd.user();
    bdd.acceptStorageWrites();
    runs.acceptStorageDownloads();
    runs.acceptTelemetryIngest();
    chat.chatCallbacks.disableVapid();
    mockOptionalEnv("OPENROUTER_API_KEY", "bdd-sandbox-v3-key");
    setupOkouRelayEnv();
    const group = await runs.configureRunnerGroup({ registerRunner: false });
    const tokens: string[] = [];
    const assignments: string[] = [];
    for (const heartbeatGeneration of [2, 3]) {
      await runs.registerDirectRunner(group, {
        runnerIdentity: { runnerId: randomUUID(), heartbeatGeneration },
        reply: ({ runnerId, executionContext }) => {
          const token = executionContext.platformEnvironment.OKOU_TOKEN;
          if (!token) {
            throw new Error("Expected OKOU_TOKEN");
          }
          tokens.push(token);
          assignments.push(`${runnerId}:${heartbeatGeneration}`);
          return HttpResponse.json({
            runnerId,
            heartbeatGeneration,
            runId: executionContext.runId,
            disposition: tokens.length === 1 ? "rejected" : "accepted",
          });
        },
      });
    }
    await runs.grantProEntitlement(member);
    mocks.clerk.session(member.userId, member.orgId);
    const { threadId } = await chat.sendChatRun(member, {
      prompt: "Assign another Runner",
      model: null,
      computerUseHostId: null,
    });
    const execution = await runs.nextReceivedExecution(group);
    const { runId } = execution;
    onTestFinished(async () => {
      await runs.requestCancelRun(member, runId, [200]);
      await webhooks.requestAgentComplete(
        { runId, exitCode: 1, error: "Run cancelled" },
        { authorization: `Bearer ${execution.sandboxToken}` },
        [200],
      );
    });
    expect(tokens).toHaveLength(2);
    const stale = { authorization: `Bearer ${tokens[0]}` };
    const current = { authorization: `Bearer ${tokens[1]}` };
    const { runnerId, heartbeatGeneration } = runs.dispatchedRun(runId);
    const { transport: irohTransport, endpointId } = makeIrohTransport(
      `thread:${threadId}:${runId}:${runnerId}:${heartbeatGeneration}`,
    );
    const body = { irohTransport };
    const staleProof = makeIrohTransport(
      `thread:${threadId}:${runId}:${assignments[0]}`,
    );
    await accept(
      api.register({
        headers: stale,
        body: { irohTransport: staleProof.transport },
      }),
      [404],
    );
    await accept(api.register({ headers: current, body }), [200]);
    await accept(
      api.unregister({ headers: stale, body: { endpointId } }),
      [200],
    );
    context.mocks.ably.presenceGet.mockResolvedValue({
      items: [{ clientId: member.userId, data: currentHost }],
    });
    const dial = await accept(
      api.connectV3({
        headers: session,
        query: { service: "sandbox" },
        body: { threadId, target: "svc:agent:context" },
      }),
      [200],
    );
    expect(dial.body.target.endpointId).toBe(endpointId);
  });

  it("matches proof, presence, browser rights and assignment before issuing a ticket", async () => {
    const actor = await workspace();
    const node = await start(actor);
    await accept(
      node.register(makeIrohTransport(node.binding + ":wrong").transport),
      [400],
    );
    const registered = await accept(node.register(), [200]);
    const { v3Channel } = registered.body;
    expect(registered.body).toMatchObject({
      nodeId: node.threadId,
      runId: node.runId,
    });
    context.mocks.ably.createTokenRequest.mockResolvedValue({
      keyName: "app.key",
      timestamp: now(),
      capability: "{}",
      clientId: actor.userId,
      nonce: randomUUID(),
      mac: randomUUID(),
    });
    await accept(node.presence(), [200]);
    expect(context.mocks.ably.createTokenRequest).toHaveBeenCalledWith(
      expect.objectContaining({
        capability: { [v3Channel]: ["subscribe", "presence"] },
        clientId: actor.userId,
      }),
    );
    context.mocks.ably.presenceGet.mockResolvedValue({ items: [] });
    await accept(node.dial(), [404]);
    context.mocks.ably.presenceGet.mockResolvedValue({
      items: [{ clientId: actor.userId }],
    });
    await accept(node.dial(), [404]);
    context.mocks.ably.presenceGet.mockImplementation((name: unknown) => {
      return Promise.resolve({
        items:
          name === v3Channel
            ? [{ clientId: actor.userId, data: currentHost }]
            : [],
      });
    });
    await accept(node.dial(session, "svc:agent"), [404]);
    await accept(node.dial(session, "svc:network"), [404]);
    await accept(node.dial(node.headers), [404]);
    const grant = await accept(node.dial(), [200]);
    expect(grant.body.target).toMatchObject({
      nodeId: node.threadId,
      runId: node.runId,
      endpointId: node.endpointId,
      publicationEpoch: currentHost.epoch,
    });
    const claims = ticketClaims(grant.body.ticket);
    expect(claims).toMatchObject({ epoch: currentHost.epoch });
    expect(claims).toMatchObject({
      aud: node.threadId,
      runId: node.runId,
      eid: node.endpointId,
      scope: ["svc:agent:context"],
      sub: `${actor.orgId}:${actor.userId}`,
    });
    expect(grant.body.ticketExp).toBeLessThanOrEqual(
      Math.floor(now() / 1000) + 60,
    );
    const again = await accept(node.dial(), [200]);
    expect(again.body.ticket).not.toBe(grant.body.ticket);
    mocks.clerk.session(bdd.user().userId, actor.orgId);
    await accept(node.dial(), [404]);
    mocks.clerk.session(actor.userId, bdd.user().orgId);
    await accept(node.dial(), [404]);
  });

  it("wakes an identity-only Run on an authorized dial and uses its published routes thereafter", async () => {
    const actor = await workspace();
    const node = await start(actor);
    const registered = await accept(
      node.register({ ...node.transport, relayUrls: [], directAddrs: [] }),
      [200],
    );
    expect(registered.body.relayOnDemand).toBeTruthy();
    context.mocks.ably.presenceGet.mockResolvedValue({
      items: [{ clientId: actor.userId, data: currentHost }],
    });
    const publish = context.mocks.ably.publish;
    await accept(node.dial(session, "svc:network"), [404]);
    await accept(node.dial(node.headers), [404]);
    expect(publish).not.toHaveBeenCalledWith("relayRequested", null);

    publish.mockRejectedValueOnce(new Error("Wake unavailable"));
    await accept(node.dial(), [503]);
    publish.mockClear();
    const first = await accept(node.dial(), [200]);
    expect(publish).toHaveBeenCalledWith("relayRequested", null);
    expect(context.mocks.ably.channelGet).toHaveBeenLastCalledWith(
      registered.body.v3Channel,
    );
    expect(first.body.target).toMatchObject({
      endpointId: node.endpointId,
      relayWakeRequested: true,
      directAddrs: [],
    });
    expect(first.body.target.relayUrls.length).toBeGreaterThan(1);

    await accept(
      node.state({
        ...node.transport,
        relayUrls: first.body.target.relayUrls,
        relayStatus: { connectedIndex: null },
      }),
      [200],
    );
    publish.mockClear();
    const active = await accept(node.dial(), [200]);
    expect(active.body.target).toMatchObject({
      relayWakeRequested: false,
      directAddrs: node.transport.directAddrs,
    });
    expect(publish).not.toHaveBeenCalledWith("relayRequested", null);

    // A connected relay observation cannot promote a different route.
    await accept(
      node.state({
        ...node.transport,
        relayUrls: first.body.target.relayUrls,
        relayStatus: { connectedIndex: 1 },
      }),
      [200],
    );
    const next = await accept(node.dial(), [200]);
    expect(next.body.target.relayUrls).toStrictEqual(
      first.body.target.relayUrls,
    );
  });

  it("isolates two endpoints and successive Runs on one Thread", async () => {
    const actor = await workspace();
    const first = await start(actor);
    context.mocks.ably.presenceGet.mockResolvedValue({
      items: [{ clientId: actor.userId, data: currentHost }],
    });
    await accept(first.state(), [404]);
    await accept(first.register(), [200]);
    const directAddrs = ["192.168.1.50:52001"];
    const refreshed = await accept(
      first.state({ ...first.transport, directAddrs }),
      [200],
    );
    expect(refreshed.body.irohRelayToken).toBeTruthy();
    // A delayed registration cannot overwrite a newer address update.
    await accept(first.register(), [404]);
    const updated = await accept(first.dial(), [200]);
    expect(updated.body.target.directAddrs).toStrictEqual(directAddrs);
    const replacement = makeIrohTransport(first.binding);
    await accept(first.state(replacement.transport), [404]);
    await accept(first.register(replacement.transport), [404]);
    await accept(first.withdraw(), [200]);
    await accept(first.state(), [404]);
    await accept(first.dial(), [404]);
    await accept(first.register(replacement.transport), [200]);
    await accept(first.withdraw(), [200]);
    await accept(first.presence(), [404]);
    const renewed = await accept(first.dial(), [200]);
    expect(renewed.body.target.endpointId).toBe(replacement.endpointId);
    await first.finish();
    await accept(first.state(), [404]);
    await accept(first.dial(), [404]);
    const next = await start(actor, first.threadId);
    await accept(next.register(replacement.transport), [400]);
    await accept(next.register(), [200]);
    await accept(first.register(), [404]);
    await accept(first.withdraw(), [200]);
    const current = await accept(first.dial(), [200]);
    expect(current.body.target).toMatchObject({
      nodeId: first.threadId,
      runId: next.runId,
      endpointId: next.endpointId,
    });
  });

  function setPeerServices(actor: ApiTestUser, enabled: boolean) {
    return updateFeatureSwitchesForUser(
      context,
      { ...actor, orgId: requireOrgId(actor) },
      { [FeatureSwitchKey.SandboxPeerServices]: enabled },
    );
  }

  it.each(["owner", "organization"])(
    "denies direct access across the %s boundary",
    async (boundary) => {
      const actor = await workspace();
      const node = await start(actor);
      await accept(node.register(), [200]);
      const caller = bdd.user(
        boundary === "owner"
          ? { orgId: actor.orgId }
          : { userId: actor.userId },
      );
      await runs.grantProEntitlement(caller);
      await setPeerServices(caller, true);
      const peer = await start(caller);
      context.mocks.ably.presenceGet.mockResolvedValue({
        items: [{ clientId: caller.userId, data: currentHost }],
      });
      for (const target of ["svc:fs", "svc:exec", "svc:network"] as const) {
        const denied = await accept(node.dial(peer.headers, target), [404]);
        expect(denied.body).toMatchObject({
          error: { message: "No matching Thread node" },
        });
      }
    },
  );

  it("issues individual file, command and loopback grants only to another eligible Run", async () => {
    const actor = await workspace();
    const node = await start(actor);
    const peer = await start(actor);
    await accept(node.register(), [200]);
    context.mocks.ably.presenceGet.mockResolvedValue({
      items: [{ clientId: actor.userId, data: currentHost }],
    });
    await setPeerServices(actor, true);
    for (const target of ["svc:fs", "svc:exec", "svc:network"] as const) {
      await accept(node.dial(session, target), [404]);
      await accept(node.dial(node.headers, target), [404]);
      const grant = await accept(node.dial(peer.headers, target), [200]);
      const claims = ticketClaims(grant.body.ticket);
      expect(claims).toMatchObject({
        aud: node.threadId,
        runId: node.runId,
        eid: node.endpointId,
        sub: `${actor.orgId}:${actor.userId}`,
        ...(target === "svc:network"
          ? {
              scope: ["svc:network"],
              operations: ["tcp"],
              directLoopback: true,
            }
          : { scope: ["svc:control"], operations: [target.slice(4)] }),
      });
      expect(claims).not.toHaveProperty("epoch");
      expect(grant.body.ticketExp).toBeLessThanOrEqual(
        Math.floor(now() / 1000) + 60,
      );
    }
    await setPeerServices(actor, false);
    await accept(node.dial(peer.headers, "svc:fs"), [404]);
    await accept(node.dial(peer.headers, "svc:exec"), [404]);
    const limited = await accept(node.dial(peer.headers, "svc:network"), [200]);
    expect(ticketClaims(limited.body.ticket)).not.toHaveProperty(
      "directLoopback",
    );
  });

  it("issues a peer service grant and rechecks the caller after presence I/O", async () => {
    const actor = await workspace();
    const node = await start(actor);
    const peer = await start(actor);
    await accept(node.register(), [200]);
    context.mocks.ably.presenceGet.mockResolvedValue({
      items: [{ clientId: actor.userId, data: currentHost }],
    });
    for (const target of ["svc:agent", "svc:network"] as const) {
      const grant = await accept(node.dial(peer.headers, target), [200]);
      expect(grant.body.target.relayWakeRequested).toBeUndefined();
      const claims = ticketClaims(grant.body.ticket);
      expect(claims).toMatchObject({
        scope: [target],
        runId: node.runId,
        eid: node.endpointId,
        aud: node.threadId,
        sub: `${actor.orgId}:${actor.userId}`,
      });
      if (target === "svc:network") {
        expect(claims).toMatchObject({ operations: ["tcp"] });
        expect(claims).not.toHaveProperty("epoch");
      } else {
        expect(claims).toMatchObject({ epoch: currentHost.epoch });
      }
      expect(grant.body.ticketExp).toBeLessThanOrEqual(
        Math.floor(now() / 1000) + 60,
      );
    }
    context.mocks.ably.presenceGet.mockImplementationOnce(async () => {
      await peer.finish();
      return { items: [{ clientId: actor.userId, data: currentHost }] };
    });
    await accept(node.dial(peer.headers, "svc:agent"), [404]);
    await accept(node.dial(), [200]);
  });
});
