import { requireOrgId } from "./helpers/chat-events-fixture";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { randomUUID } from "node:crypto";
import { describe, expect, it } from "vitest";
import { remoteDeviceSyncContract } from "@okouai/api-contracts/contracts/remote-device-sync";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { remoteDevicesRoutes } from "../remote-devices";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createComputerUseBddApi } from "./helpers/api-bdd-computer-use";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();

function headers(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}
async function read(actor: ApiTestUser, since?: number) {
  const client = setupApp({ context, routes: remoteDevicesRoutes })(
    remoteDeviceSyncContract,
  );
  const response = await accept(
    client.read({
      headers: headers(actor),
      query: since === undefined ? {} : { since },
    }),
    [200],
  );
  return response.body;
}

describe("Personal remote device directory", () => {
  it("discovers only personal computers with live sessions and replays the first and last transitions", async () => {
    const bdd = createBddApi(context);
    const owner = bdd.user();
    const api = createComputerUseBddApi(context);
    const devices = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );
    const hosts = async (actor: ApiTestUser, since?: number) => {
      return (
        await accept(
          devices.agentHosts({ headers: headers(actor), query: { since } }),
          [200],
        )
      ).body;
    };
    const software = {
      supportedCapabilities: [
        "node.tunnel.v3",
        "node.service.v1",
        "node.v3.presence.v1",
        "node.terminal.v1",
        "node.agent.v1",
        "node.agent.catalog.v1",
      ],
    };
    const { connection, hostId } = await api.startComputerUseHost(
      owner,
      software,
    );
    await api.startComputerUseHost(owner, software);
    const initial = await hosts(owner);
    expect(initial.upserts).toStrictEqual([]);
    const active = { ...software, hasLocalAgentSession: true };
    await api.syncComputerUseHostState(connection, active);
    const started = await hosts(owner, initial.throughSeq);
    expect(started).toMatchObject({
      reset: false,
      deletes: [],
      throughSeq: initial.throughSeq + 1,
    });
    expect(started.upserts).toStrictEqual([
      { id: hostId, displayName: "BDD Desktop" },
    ]);
    await expect(hosts(owner)).resolves.toMatchObject({
      reset: true,
      upserts: started.upserts,
    });
    await expect(hosts(owner, started.throughSeq + 1)).resolves.toMatchObject({
      reset: true,
      upserts: started.upserts,
    });
    await expect(
      hosts(bdd.user({ orgId: owner.orgId })),
    ).resolves.toMatchObject({ upserts: [] });
    await expect(
      hosts(bdd.user({ userId: owner.userId })),
    ).resolves.toMatchObject({ upserts: [] });
    await updateFeatureSwitchesForUser(
      context,
      { ...owner, orgId: requireOrgId(owner) },
      { remoteDeviceLocalSync: true },
    );
    const projection = await read(owner, initial.throughSeq);
    expect(projection.upserts).toMatchObject([
      {
        hasLocalAgentSession: true,
        supportedCapabilities: [
          "node.service.v1",
          "node.terminal.v1",
          "node.tunnel.v3",
          "node.v3.presence.v1",
        ],
      },
    ]);
    await api.syncComputerUseHostState(connection, active);
    await expect(hosts(owner, started.throughSeq)).resolves.toMatchObject({
      throughSeq: started.throughSeq,
      upserts: [],
      deletes: [],
    });
    await api.syncComputerUseHostState(connection, {
      ...software,
      hasLocalAgentSession: false,
    });
    await expect(hosts(owner, started.throughSeq)).resolves.toMatchObject({
      reset: false,
      upserts: [],
      deletes: [hostId],
    });
    await expect(hosts(owner)).resolves.toMatchObject({ upserts: [] });
    await api.syncComputerUseHostState(connection, active);
    const current = await hosts(owner);
    await accept(
      devices.delete({ headers: headers(owner), params: { deviceId: hostId } }),
      [204],
    );
    await expect(hosts(owner, current.throughSeq)).resolves.toMatchObject({
      upserts: [],
      deletes: [hostId],
    });
  });

  it("preserves the chosen name and cursor across disconnect and re-registration, then removes a deleted device", async () => {
    const owner = createBddApi(context).user();
    const sync = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDeviceSyncContract,
    );
    await accept(sync.read({ headers: headers(owner), query: {} }), [404]);
    await updateFeatureSwitchesForUser(
      context,
      { ...owner, orgId: requireOrgId(owner) },
      {
        remoteDeviceLocalSync: true,
      },
    );
    const api = createComputerUseBddApi(context);
    const devices = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );
    const installationId = randomUUID();
    const { hostId, connection } = await api.startComputerUseHost(owner, {
      installationId,
    });
    const initial = await read(owner);
    expect(initial.upserts).toStrictEqual([
      {
        id: hostId,
        hostKind: "desktop",
        displayName: "BDD Desktop",
        appVersion: "1.9.1",
        osVersion: "macOS 15",
        supportedCapabilities: [
          "node.service.v1",
          "node.tunnel.v3",
          "node.v3.presence.v1",
        ],
      },
    ]);
    const params = { deviceId: hostId };
    await accept(
      devices.rename({
        headers: headers(owner),
        params,
        body: { displayName: "Work" },
      }),
      [200],
    );
    await api.stopComputerUseHost(connection);
    await api.startComputerUseHost(owner, { installationId });
    const delta = await read(owner, initial.throughSeq);
    expect(delta).toMatchObject({
      reset: false,
      throughSeq: initial.throughSeq + 1,
      upserts: [{ id: hostId, displayName: "Work" }],
      deletes: [],
    });
    await accept(devices.delete({ headers: headers(owner), params }), [204]);
    await expect(read(owner, initial.throughSeq)).resolves.toMatchObject({
      reset: false,
      upserts: [],
      deletes: [hostId],
    });
    await expect(read(owner)).resolves.toMatchObject({
      reset: true,
      upserts: [],
    });
  });
  it("isolates membership and returns the same directory on a cursor reset as after device software changes", async () => {
    const bdd = createBddApi(context);
    const owner = bdd.user();
    await updateFeatureSwitchesForUser(
      context,
      { ...owner, orgId: requireOrgId(owner) },
      {
        remoteDeviceLocalSync: true,
      },
    );
    const api = createComputerUseBddApi(context);
    const { connection, hostId } = await api.startComputerUseHost(owner);
    const initial = await read(owner);
    await api.syncComputerUseHostState(connection, { appVersion: "2.0.1" });
    const changes = await read(owner, initial.throughSeq);
    expect(changes.upserts).toMatchObject([
      { id: hostId, appVersion: "2.0.1" },
    ]);
    await expect(read(owner, changes.throughSeq + 1)).resolves.toStrictEqual({
      ...changes,
      reset: true,
    });
    for (const other of [
      bdd.user({ orgId: owner.orgId }),
      bdd.user({ userId: owner.userId }),
    ]) {
      await updateFeatureSwitchesForUser(
        context,
        { ...other, orgId: requireOrgId(other) },
        {
          remoteDeviceLocalSync: true,
        },
      );
      await expect(read(other)).resolves.toMatchObject({
        throughSeq: 0,
        upserts: [],
        deletes: [],
      });
    }
  });
});
