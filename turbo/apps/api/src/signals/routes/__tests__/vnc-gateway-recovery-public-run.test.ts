import { randomUUID } from "node:crypto";
import { cloudflareAccessContract } from "@okouai/api-contracts/contracts/cloudflare-access";
import { sshConnectionsContract } from "@okouai/api-contracts/contracts/ssh-connections";
import { vncHostsContract } from "@okouai/api-contracts/contracts/vnc-access";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { cloudflareAccessRoutes } from "../cloudflare-access";
import { sshConnectionsRoutes } from "../ssh-connections";
import { vncAccessRoutes } from "../vnc-access";
import { createBddApi } from "./helpers/api-bdd";
import {
  okouTokenFromExecution,
  requireOrgId,
} from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";
import { useSecretKmsProbe } from "./helpers/secret-kms-probe";
import { inlineSshKey } from "./helpers/ssh-credential";
import {
  createVncRuntimeApi,
  initializeVncRuntimeTest,
  vncConnectionBody,
  vncRunnerHeaders,
  vncSessionHeaders,
} from "./helpers/vnc-runtime";

const context = testContext();
const vnc = createVncRuntimeApi(context);
const access = setupApp({ context, routes: cloudflareAccessRoutes })(
  cloudflareAccessContract,
);
const ssh = setupApp({ context, routes: sshConnectionsRoutes })(
  sshConnectionsContract,
);
const agentInventory = setupApp({ context, routes: vncAccessRoutes })(
  vncHostsContract,
);

async function recoverDesktop(operation: "convert" | "delete") {
  initializeVncRuntimeTest();
  const encryption = useSecretKmsProbe();
  const runnerIdentity = {
    runnerId: randomUUID(),
    heartbeatGeneration: 5_000_000_000,
  };
  const owner = await publicChatActor(context, {
    stripeTransport: "http",
    runner: {
      runnerIdentity,
      heartbeatAuthorization: vncRunnerHeaders.authorization,
    },
  });
  const scope = { ...owner.actor, orgId: requireOrgId(owner.actor) };
  const admin = createBddApi(context).user({
    orgId: scope.orgId,
    orgRole: "org:admin",
  });
  vnc.authenticate({ userId: admin.userId, orgId: scope.orgId });
  const configId = randomUUID();
  await accept(
    access.create({
      headers: vncSessionHeaders,
      query: { view: "scoped" },
      body: {
        id: configId,
        name: "Shared office gateway",
        scope: "organization",
        credentials: {
          clientId: "synthetic-gateway-id",
          clientSecret: "synthetic-gateway-secret",
        },
      },
    }),
    [201],
  );
  vnc.authenticate(scope);
  const original = (
    await accept(
      ssh.create({
        headers: vncSessionHeaders,
        body: {
          id: randomUUID(),
          displayName: "Office SSH",
          host: "ssh.example.test",
          port: 443,
          credential: inlineSshKey("member", "synthetic gateway key"),
          transport: { type: "cloudflare_access", configId },
        },
      }),
      [201],
    )
  ).body;
  await vnc.enableDefault(scope, "ssh", original.id);
  const direct = (
    await accept(
      vnc
        .connections()
        .create({ headers: vncSessionHeaders, body: vncConnectionBody() }),
      [201],
    )
  ).body;
  const tunnel = (
    await accept(
      vnc.connections().create({
        headers: vncSessionHeaders,
        body: {
          ...vncConnectionBody(),
          displayName: "Tunneled desktop",
          host: "127.0.0.1",
          transport: { type: "ssh", connectionId: original.id },
        },
      }),
      [201],
    )
  ).body;
  await vnc.enableDefault(scope, "vnc", direct.id);
  await vnc.enableDefault(scope, "vnc", tunnel.id);
  const run = await owner.sendChatRun(scope, {
    prompt: "List my two configured desktops",
  });
  const execution = await owner.executionInput(run.runId);
  const token = okouTokenFromExecution(execution);

  async function inventory(
    status: { status: "ready" } | { status: "blocked"; reason: "needs_rebind" },
  ) {
    context.mocks.clerk.authenticateRequest.mockResolvedValue({
      isAuthenticated: false,
    });
    const listed = await accept(
      agentInventory.list({ headers: { authorization: `Bearer ${token}` } }),
      [200],
    );
    expect(listed.body.hosts).toHaveLength(2);
    expect(listed.body.hosts).toStrictEqual(
      expect.arrayContaining([
        expect.objectContaining({
          id: direct.id,
          availability: { status: "ready" },
        }),
        expect.objectContaining({ id: tunnel.id, availability: status }),
      ]),
    );
  }
  const request = { runId: run.runId, runnerIdentity, connectionId: tunnel.id };
  async function check(generation: number) {
    return (
      await accept(
        vnc.runner().check({
          headers: vncRunnerHeaders,
          params: { runId: run.runId },
          body: {
            runnerIdentity,
            connectionId: tunnel.id,
            expectedGeneration: tunnel.generation,
            expectedTransport: {
              type: "ssh",
              connectionId: original.id,
              generation,
            },
          },
        }),
        [200],
      )
    ).body;
  }

  await inventory({ status: "ready" });
  await expect(vnc.resolve(request)).resolves.toMatchObject({
    outcome: "resolved_transport",
    transport: { type: "ssh", generation: original.generation },
  });
  await expect(check(original.generation)).resolves.toStrictEqual({
    outcome: "valid",
  });

  vnc.authenticate({ userId: admin.userId, orgId: scope.orgId });
  const params = { configId };
  const preview = await accept(
    access.impactPreview({
      headers: vncSessionHeaders,
      params,
      query: { operation },
    }),
    [200],
  );
  const body = {
    expectedRevision: preview.body.expectedRevision,
    impactSnapshot: preview.body.impactSnapshot,
  };
  if (operation === "convert") {
    await accept(
      access.convertToPersonal({ headers: vncSessionHeaders, params, body }),
      [200],
    );
  } else {
    await accept(
      access.delete({
        headers: vncSessionHeaders,
        params,
        body,
        query: { view: "scoped" },
      }),
      [204],
    );
  }

  vnc.authenticate(scope);
  const connections = await accept(
    ssh.list({ headers: vncSessionHeaders }),
    [200],
  );
  expect(connections.body.connections).toContainEqual(
    expect.objectContaining({
      id: original.id,
      generation: original.generation + 1,
      transport: { type: "cloudflare_access", needsRebind: true },
    }),
  );
  const desktops = await accept(
    vnc.connections().list({ headers: vncSessionHeaders }),
    [200],
  );
  expect(desktops.body.connections).toContainEqual(
    expect.objectContaining({ id: tunnel.id }),
  );
  await inventory({ status: "blocked", reason: "needs_rebind" });
  const attempted = encryption.decryptCalls;
  await expect(vnc.resolve(request)).resolves.toStrictEqual({
    outcome: "unavailable",
  });
  await expect(check(original.generation + 1)).resolves.toStrictEqual({
    outcome: "unavailable",
  });
  expect(encryption.decryptCalls).toBe(attempted);
  await expect(
    vnc.resolve({ ...request, connectionId: direct.id }),
  ).resolves.toMatchObject({ outcome: "resolved_transport" });

  vnc.authenticate(scope);
  const restored = await accept(
    ssh.update({
      headers: vncSessionHeaders,
      params: { connectionId: original.id },
      body: {
        expectedGeneration: original.generation + 1,
        port: 22,
        transport: { type: "direct" },
      },
    }),
    [200],
  );
  expect(restored.body.generation).toBe(original.generation + 2);
  await inventory({ status: "ready" });
  await expect(vnc.resolve(request)).resolves.toMatchObject({
    outcome: "resolved_transport",
    transport: { type: "ssh", generation: restored.body.generation },
  });
  return await check(restored.body.generation);
}

test(
  "vnc-needs-rebind-002 blocks a tunneled desktop after Access conversion and restores it after SSH rebind",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(recoverDesktop("convert")).resolves.toStrictEqual({
      outcome: "valid",
    });
  },
);

test(
  "vnc-needs-rebind-003 blocks a tunneled desktop after Access deletion and restores it after SSH rebind",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(recoverDesktop("delete")).resolves.toStrictEqual({
      outcome: "valid",
    });
  },
);
