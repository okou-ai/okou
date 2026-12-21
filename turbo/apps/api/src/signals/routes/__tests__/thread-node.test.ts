import { randomUUID } from "node:crypto";
import { describe, expect, it, onTestFinished } from "vitest";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import {
  threadNodeContract,
  nodeTunnelContract,
} from "@okouai/api-contracts/contracts/node-tunnel";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockOptionalEnv } from "../../../lib/env";
import { now } from "../../../lib/time";
import { featureSwitchesRoutes } from "../feature-switches";
import { nodeTunnelRoutes } from "../node-tunnel";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { createChatEventsFixture } from "./helpers/chat-events-fixture";
import { makeIrohTransport, setupOkouRelayEnv } from "./helpers/iroh-host";
import { createRouteMocks } from "./helpers/route-test";

const epoch = randomUUID().replaceAll("-", "");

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
  const flags = setupApp({ context, routes: featureSwitchesRoutes })(
    featureSwitchesContract,
  );
  const session = { authorization: "Bearer clerk-session" };

  function setThreadNodes(actor: ApiTestUser, enabled: boolean) {
    mocks.clerk.session(actor.userId, actor.orgId);
    return accept(
      flags.update({
        headers: session,
        body: { switches: { [FeatureSwitchKey.ThreadNodes]: enabled } },
      }),
      [200],
    );
  }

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
      mode: executionContext.platformEnvironment.OKOU_THREAD_NODE,
      headers,
      binding,
      endpointId,
      finish,
      register(irohTransport = transport) {
        return api.register({ headers, body: { irohTransport } });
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

  it("identifies an outgoing Context publisher to the browser during activation", async () => {
    const actor = await workspace();
    await setThreadNodes(actor, false);
    const node = await start(actor);
    expect(node.mode).toBeUndefined();
    await accept(node.register(), [404]);
    const legacy = setupApp({ context, routes: nodeTunnelRoutes })(
      nodeTunnelContract,
    );
    const nodeId = randomUUID();
    const irohTransport = makeIrohTransport(
      `sandbox:${node.runId}:${nodeId}`,
    ).transport;
    await accept(
      legacy.offerSandbox({
        headers: node.headers,
        body: { nodeId, irohTransport, targets: ["svc:agent:context"] },
      }),
      [200],
    );
    await setThreadNodes(actor, true);
    const response = await accept(node.dial(), [409]);
    expect(response.body.error.code).toBe("LEGACY_CONTEXT");
    await accept(
      legacy.openAgentContext({
        headers: session,
        body: { runId: node.runId },
      }),
      [200],
    );
    await accept(node.dial(), [404]);
  });

  it("refreshes a stale browser only for its own enabled Thread publication", async () => {
    const actor = await workspace();
    const node = await start(actor);
    const legacy = setupApp({ context, routes: nodeTunnelRoutes })(
      nodeTunnelContract,
    );
    function claim() {
      return legacy.openAgentContext({
        headers: session,
        body: { runId: node.runId },
      });
    }
    await accept(claim(), [404]);
    await accept(node.register(), [200]);
    const upgrade = await accept(claim(), [426]);
    expect(upgrade.body.error.code).toBe("CLIENT_UPGRADE_REQUIRED");
    const other = bdd.user({ orgId: actor.orgId });
    mocks.clerk.session(other.userId, other.orgId);
    await accept(claim(), [404]);
    await setThreadNodes(actor, false);
    await accept(claim(), [404]);
  });

  it("matches proof, presence, browser rights and assignment before issuing a ticket", async () => {
    const actor = await workspace();
    const node = await start(actor);
    expect(node.mode).toBe("1");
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
            ? [{ clientId: actor.userId, data: { epoch } }]
            : [],
      });
    });
    await accept(node.dial(session, "svc:agent"), [404]);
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
    expect(claims).toMatchObject({
      aud: node.threadId,
      epoch,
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
    await setThreadNodes(bdd.user({ orgId: actor.orgId }), true);
    await accept(node.dial(), [404]);
    await setThreadNodes(bdd.user({ userId: actor.userId }), true);
    await accept(node.dial(), [404]);
  });

  it("isolates two endpoints and successive Runs on one Thread", async () => {
    const actor = await workspace();
    const first = await start(actor);
    context.mocks.ably.presenceGet.mockResolvedValue({
      items: [{ clientId: actor.userId, data: { epoch } }],
    });
    await accept(first.register(), [200]);
    const replacement = makeIrohTransport(first.binding);
    await accept(first.register(replacement.transport), [404]);
    await accept(first.withdraw(), [200]);
    await accept(first.dial(), [404]);
    await accept(first.register(replacement.transport), [200]);
    await accept(first.withdraw(), [200]);
    await accept(first.presence(), [404]);
    const renewed = await accept(first.dial(), [200]);
    expect(renewed.body.target.endpointId).toBe(replacement.endpointId);
    await first.finish();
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

  it("issues one exact peer target and rechecks the caller after presence I/O", async () => {
    const actor = await workspace();
    const node = await start(actor);
    expect(node.mode).toBe("1");
    const peer = await start(actor);
    await accept(node.register(), [200]);
    context.mocks.ably.presenceGet.mockResolvedValue({
      items: [{ clientId: actor.userId, data: { epoch } }],
    });
    for (const target of ["svc:agent", "tcp://127.0.0.1:3000"]) {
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
      return { items: [{ clientId: actor.userId, data: { epoch } }] };
    });
    await accept(node.dial(peer.headers, "svc:agent"), [404]);
    await accept(node.dial(), [200]);
  });
});
