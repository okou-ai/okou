import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { http, HttpResponse } from "msw";
import { server } from "../../../mocks/server";
import { generateKeyPairSync, randomUUID, sign } from "node:crypto";
import { describe, expect, it, onTestFinished } from "vitest";

import {
  nodeTunnelContract,
  type IrohSandboxTransport,
} from "@okouai/api-contracts/contracts/node-tunnel";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv, mockOptionalEnv } from "../../../lib/env";
import { now } from "../../../lib/time";

import { nodeTunnelRoutes } from "../node-tunnel";

import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";

import { createRunsApi } from "./helpers/api-bdd-runs";

import { createChatEventsFixture } from "./helpers/chat-events-fixture";

import { createRouteMocks } from "./helpers/route-test";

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

describe("Sandbox tunnel grants", () => {
  const context = testContext();
  const mocks = createRouteMocks(context);
  const bdd = createBddApi(context);
  const runs = createRunsApi(context);
  const chatFixture = createChatEventsFixture(context);
  const webhooks = createWebhookCallbackApi(context);
  it("binds single-use context and bidirectional port claims to the signed Sandbox publication", async () => {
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

    // Rotation invalidates the old lease, even for the same signed endpoint.
    await accept(
      tunnel.offerSandbox({
        headers: runHeaders,
        body: {
          nodeId,
          targets: ["svc:agent:context"],
          previousLeaseId: contextOffer.body.leaseId,
          irohTransport: validTransport,
        },
      }),
      [409],
    );
    expect(onContextOffer.body.irohRelays).toStrictEqual([
      "https://wnam.relay.okou.site",
      "https://apac.relay.okou.site",
    ]);
    expect(onContextOffer.body.irohRelayToken).toMatch(/^okr1\./u);

    const onContext = await accept(
      tunnel.openAgentContext({ headers: sessionHeaders, body: { runId } }),
      [200],
    );
    expect(onContext.body.v3.target).toMatchObject({
      nodeId: `context:${runId}:${nodeId}:${onContextOffer.body.leaseId}`,
      endpointId,
      relayUrls: [
        "https://wnam.relay.okou.site",
        "https://apac.relay.okou.site",
      ],
      directAddrs: ["127.0.0.1:41234"],
    });
    expect(onContext.body.v3.target.relayToken).toMatch(/^okr1\./u);
    const onClaims: unknown = JSON.parse(
      Buffer.from(
        onContext.body.authorization.ticket.split(".")[1] ?? "",
        "base64url",
      ).toString("utf8"),
    );
    expect(onClaims).toMatchObject({ eid: endpointId, scope: ["svc:agent"] });

    await accept(
      tunnel.openAgentContext({ headers: sessionHeaders, body: { runId } }),
      [404],
    );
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

    // Releasing an independently owned slot must leave the TCP publication live.
    await accept(
      tunnel.releaseSandbox({ headers: runHeaders, body: { nodeId } }),
      [200],
    );
    const onPort = await accept(
      tunnel.openSandboxPort({
        headers: { authorization: `Bearer ${peerToken}` },
        body: { runId, port: 8080 },
      }),
      [200],
    );
    expect(onPort.body.v3.target).toMatchObject({
      nodeId: `sandbox:${runId}:${portNodeId}`,
      endpointId,
      relayUrls: [
        "https://wnam.relay.okou.site",
        "https://apac.relay.okou.site",
      ],
      directAddrs: ["127.0.0.1:41234"],
    });
    expect(onPort.body.v3.target.relayToken).toMatch(/^okr1\./u);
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

    const peerHeaders = { authorization: `Bearer ${peerToken}` };
    await accept(
      tunnel.openSandboxPort({
        headers: peerHeaders,
        body: { runId, port: 8080 },
      }),
      [404],
    );
    const peerNodeId = randomUUID();
    const publish = () => {
      return tunnel.offerSandbox({
        headers: peerHeaders,
        body: {
          nodeId: peerNodeId,
          targets: ["tcp://127.0.0.1:9090"],
          irohTransport: signSandboxTransport(
            `sandbox:${peerExec.runId}:${peerNodeId}`,
          ),
        },
      });
    };
    const claim = () => {
      return tunnel.openSandboxPort({
        headers: runHeaders,
        body: { runId: peerExec.runId, port: 9090 },
      });
    };
    await accept(publish(), [200]);
    await accept(
      tunnel.releaseSandbox({
        headers: peerHeaders,
        body: { nodeId: peerNodeId },
      }),
      [200],
    );
    await accept(claim(), [404]);
    await accept(publish(), [200]);
    const reverse = await accept(claim(), [200]);
    expect(reverse.body.v3.target).toMatchObject({
      nodeId: `sandbox:${peerExec.runId}:${peerNodeId}`,
      endpointId,
    });
  });
});
