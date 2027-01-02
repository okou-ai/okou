import { randomUUID } from "node:crypto";
import { describe, expect, it } from "vitest";
import { computerUseHostChannelName } from "@okouai/api-contracts/contracts/realtime";
import { remoteDeviceSyncContract } from "@okouai/api-contracts/contracts/remote-device-sync";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import {
  accept,
  androidClientCompatibility,
  testContext,
} from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { remoteDevicesRoutes } from "../remote-devices";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createComputerUseBddApi } from "./helpers/api-bdd-computer-use";
import { publishedChannelMessages } from "./helpers/realtime-publications";
import { makeIrohTransport, setupOkouRelayEnv } from "./helpers/iroh-host";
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
async function read(actor: ApiTestUser, since?: number, live?: string) {
  const client = setupApp({ context, routes: remoteDevicesRoutes })(
    remoteDeviceSyncContract,
  );
  const response = await accept(
    client.read({
      headers: headers(actor),
      query: { since, live },
    }),
    [200],
  );
  return response.body;
}

describe("Personal remote device directory", () => {
  it("counts only the current member's registered computers, even offline", async () => {
    setupOkouRelayEnv();
    androidClientCompatibility.minimumSupportedVersion = "0.191.0";
    const bdd = createBddApi(context);
    const owner = bdd.user();
    const api = createComputerUseBddApi(context);
    const devices = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );
    const hasComputer = async (actor: ApiTestUser) => {
      const { body } = await accept(
        devices.hasPersonalComputer({ headers: headers(actor) }),
        [200],
      );
      return body;
    };
    const installationId = randomUUID();
    await api.startComputerUseHost(owner, {
      installationId,
      hostKind: "android",
      appVersion: "0.191.0",
      osVersion: "Android 17",
      permissions: { accessibility: false, screenRecording: false },
      irohTransport: {
        ...makeIrohTransport(installationId).transport,
        directAddrs: [],
      },
    });
    await expect(hasComputer(owner)).resolves.toStrictEqual({
      hasComputer: false,
    });
    const { connection, hostId } = await api.startComputerUseHost(owner);
    await api.stopComputerUseHost(connection);
    await expect(hasComputer(owner)).resolves.toStrictEqual({
      hasComputer: true,
    });
    await expect(
      hasComputer(bdd.user({ orgId: owner.orgId })),
    ).resolves.toStrictEqual({ hasComputer: false });
    await expect(
      hasComputer(bdd.user({ userId: owner.userId })),
    ).resolves.toStrictEqual({ hasComputer: false });
    await accept(
      devices.delete({ headers: headers(owner), params: { deviceId: hostId } }),
      [204],
    );
    await expect(hasComputer(owner)).resolves.toStrictEqual({
      hasComputer: false,
    });
  });

  it("only invalidates Agent discovery for isolated first and last sessions", async () => {
    const owner = createBddApi(context).user();
    const api = createComputerUseBddApi(context);
    const installationId = randomUUID();
    const transport = {
      installationId,
      irohTransport: makeIrohTransport(installationId).transport,
    };
    const { connection } = await api.startComputerUseHost(owner, transport);
    const notices = (topic: string) => {
      return publishedChannelMessages(context.mocks, topic);
    };
    const directory = notices("computerUseHostsChanged");
    const notice = {
      channel: `user-org:${owner.userId}:${owner.orgId}:member`,
      payload: null,
    };
    await api.syncComputerUseHostState(connection, {
      ...transport,
      hasLocalAgentSession: true,
    });
    expect(notices("localAgentHostsChanged")).toStrictEqual([notice]);
    await api.syncComputerUseHostState(connection, {
      ...transport,
      hasLocalAgentSession: true,
    });
    await api.syncComputerUseHostState(connection, {
      ...transport,
      hasLocalAgentSession: false,
    });
    expect(notices("localAgentHostsChanged")).toStrictEqual([notice, notice]);
    expect(notices("computerUseHostsChanged")).toStrictEqual(directory);

    await api.syncComputerUseHostState(connection, {
      ...transport,
      hostName: "Renamed",
      hasLocalAgentSession: true,
    });
    expect(notices("computerUseHostsChanged")).toStrictEqual([
      ...directory,
      notice,
    ]);
    // Pure tunnel route updates (directAddrs / relayUrls) must not wake directory
    // or Agent discovery readers.
    await api.syncComputerUseHostState(connection, {
      ...transport,
      hostName: "Renamed",
      irohTransport: {
        ...transport.irohTransport,
        directAddrs: ["198.51.100.20:41234"],
      },
      hasLocalAgentSession: true,
    });
    expect(notices("computerUseHostsChanged")).toStrictEqual([
      ...directory,
      notice,
    ]);
    expect(notices("localAgentHostsChanged")).toStrictEqual([notice, notice]);
    // A route update paired with a session flip still only wakes Agent discovery.
    await api.syncComputerUseHostState(connection, {
      ...transport,
      hostName: "Renamed",
      irohTransport: { ...transport.irohTransport, directAddrs: [] },
      hasLocalAgentSession: false,
    });
    expect(notices("computerUseHostsChanged")).toStrictEqual([
      ...directory,
      notice,
    ]);
    expect(notices("localAgentHostsChanged")).toStrictEqual([
      notice,
      notice,
      notice,
    ]);
  });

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
      upserts: [
        {
          ...started.upserts[0],
          presence: {
            channelName: `computer-use-host:${owner.userId}:${owner.orgId}:${hostId}:${connection.endpointId}`,
            clientId: owner.userId,
          },
        },
      ],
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

  it("returns a live empty directory for a new member", async () => {
    const owner = createBddApi(context).user();
    await expect(read(owner, undefined, "1")).resolves.toMatchObject({
      reset: true,
      throughSeq: 0,
      live: { owned: [], shared: [] },
    });
  });

  it("preserves the chosen name and cursor across disconnect and re-registration, then removes a deleted device", async () => {
    const owner = createBddApi(context).user();
    const api = createComputerUseBddApi(context);
    const devices = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );
    const installationId = randomUUID();
    const transport = makeIrohTransport(installationId).transport;
    const { hostId, connection } = await api.startComputerUseHost(owner, {
      installationId,
      irohTransport: transport,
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
    // A live read at the same cursor still resolves current connection policy
    // and the owned connection's live Ably Presence target.
    const unchanged = await read(owner, initial.throughSeq, "1");
    expect(owner.orgId).toStrictEqual(expect.any(String));
    const ownerOrgId = owner.orgId ?? "";
    expect(unchanged).toMatchObject({
      upserts: [],
      deletes: [],
      reset: false,
      live: {
        owned: [
          {
            id: hostId,
            connections: [
              {
                id: hostId,
                kind: "desktop",
                presence: {
                  channelName: computerUseHostChannelName(
                    owner.userId,
                    ownerOrgId,
                    hostId,
                    transport.endpointId,
                  ),
                  clientId: owner.userId,
                },
              },
            ],
            accessAllowed: false,
          },
        ],
        shared: [],
      },
    });
    expect(JSON.stringify(unchanged.live)).not.toContain("BDD Desktop");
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
    await expect(read(owner, initial.throughSeq, "1")).resolves.toMatchObject({
      live: {
        owned: [
          {
            id: hostId,
            connections: [{ id: hostId, kind: "desktop", presence: null }],
          },
        ],
      },
    });
    await api.startComputerUseHost(owner, { installationId });
    const delta = await read(owner, initial.throughSeq);
    expect(delta).toMatchObject({
      reset: false,
      throughSeq: initial.throughSeq + 1,
      upserts: [{ id: hostId, displayName: "Work" }],
      deletes: [],
    });
    await accept(devices.delete({ headers: headers(owner), params }), [204]);
    await expect(read(owner, initial.throughSeq, "1")).resolves.toMatchObject({
      live: { owned: [], shared: [] },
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
      await expect(read(other)).resolves.toMatchObject({
        throughSeq: 0,
        upserts: [],
        deletes: [],
      });
    }
  });
});
