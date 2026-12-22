import { HttpResponse } from "msw";
import { randomUUID } from "node:crypto";
import { describe, expect, it, onTestFinished } from "vitest";
import { threadNodeContract } from "@okouai/api-contracts/contracts/node-tunnel";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockOptionalEnv } from "../../../lib/env";
import { now } from "../../../lib/time";
import { nodeTunnelRoutes } from "../node-tunnel";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { createChatEventsFixture } from "./helpers/chat-events-fixture";
import { makeIrohTransport, setupOkouRelayEnv } from "./helpers/iroh-host";
import { createRouteMocks } from "./helpers/route-test";

const currentHost = Object.freeze({
  tcpScope: true,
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
      endpointId,
      finish,
      register(irohTransport = transport) {
        return api.register({ headers, body: { irohTransport } });
      },
      state(irohTransport = transport) {
        return api.state({ headers, body: { irohTransport } });
      },
      withdraw() {
        return api.unregister({ headers, body: { endpointId } });
      },
      presence() {
        return api.realtimeToken({ headers, body: { endpointId } });
      },
      dial(credentials = session, target = "svc:agent:context") {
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
    await accept(node.dial(session, "tcp://127.0.0.1:3000"), [404]);
    await accept(node.dial(node.headers), [404]);
    const grant = await accept(node.dial(), [200]);
    expect(grant.body.target).toMatchObject({
      nodeId: node.threadId,
      runId: node.runId,
      endpointId: node.endpointId,
    });
    const claims: unknown = JSON.parse(
      Buffer.from(grant.body.ticket.split(".")[1] ?? "", "base64url").toString(
        "utf8",
      ),
    );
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

  it("isolates two endpoints and successive Runs on one Thread", async () => {
    const actor = await workspace();
    const first = await start(actor);
    context.mocks.ably.presenceGet.mockResolvedValue({
      items: [{ clientId: actor.userId, data: currentHost }],
    });
    await accept(first.state(), [404]);
    await accept(first.register(), [200]);
    const refreshed = await accept(first.state(), [200]);
    expect(refreshed.body.irohRelayToken).toBeTruthy();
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

  it("keeps exact grants on both host versions and issues network grants only to compatible hosts", async () => {
    const actor = await workspace();
    const node = await start(actor);
    const peer = await start(actor);
    await accept(node.register(), [200]);
    const target = "tcp://127.0.0.1:3000";
    for (const data of [
      { epoch: randomUUID().replaceAll("-", "") },
      currentHost,
    ]) {
      context.mocks.ably.presenceGet.mockResolvedValue({
        items: [{ clientId: actor.userId, data }],
      });
      const exact = await accept(node.dial(peer.headers, target), [200]);
      expect(
        JSON.parse(
          Buffer.from(
            exact.body.ticket.split(".")[1] ?? "",
            "base64url",
          ).toString("utf8"),
        ),
      ).toMatchObject({
        scope: [target],
        epoch: data.epoch,
        runId: node.runId,
      });
      const network = node.dial(peer.headers, "svc:network");
      if (!("tcpScope" in data)) {
        await accept(network, [404]);
        continue;
      }
      const grant = await accept(network, [200]);
      const claims: unknown = JSON.parse(
        Buffer.from(
          grant.body.ticket.split(".")[1] ?? "",
          "base64url",
        ).toString("utf8"),
      );
      expect(claims).toMatchObject({
        scope: ["svc:network"],
        operations: ["tcp"],
        runId: node.runId,
        eid: node.endpointId,
        aud: node.threadId,
        sub: `${actor.orgId}:${actor.userId}`,
      });
      expect(claims).not.toHaveProperty("epoch");
      expect(grant.body.ticketExp).toBeLessThanOrEqual(
        Math.floor(now() / 1000) + 60,
      );
    }
  });

  it("issues a peer service grant and rechecks the caller after presence I/O", async () => {
    const actor = await workspace();
    const node = await start(actor);
    const peer = await start(actor);
    await accept(node.register(), [200]);
    context.mocks.ably.presenceGet.mockResolvedValue({
      items: [{ clientId: actor.userId, data: currentHost }],
    });
    for (const target of ["svc:agent", "svc:network"]) {
      const grant = await accept(node.dial(peer.headers, target), [200]);
      const claims: unknown = JSON.parse(
        Buffer.from(
          grant.body.ticket.split(".")[1] ?? "",
          "base64url",
        ).toString("utf8"),
      );
      expect(claims).toMatchObject({
        scope: [target],
        runId: node.runId,
        eid: node.endpointId,
      });
    }
    context.mocks.ably.presenceGet.mockImplementationOnce(async () => {
      await peer.finish();
      return { items: [{ clientId: actor.userId, data: currentHost }] };
    });
    await accept(node.dial(peer.headers, "svc:agent"), [404]);
    await accept(node.dial(), [200]);
  });
});
