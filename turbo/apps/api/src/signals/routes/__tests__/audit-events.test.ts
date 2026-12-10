import { randomUUID } from "node:crypto";
import { describe, expect, it } from "vitest";
import { auditEventsContract } from "@okouai/api-contracts/contracts/audit-events";
import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import { builtinConnectorManualGrantContract } from "@okouai/api-contracts/contracts/connectors";
import { connectorPermissionsContract } from "@okouai/api-contracts/contracts/connector-permissions";
import { UNKNOWN_PERMISSION_GRANT } from "@okouai/connectors/firewall-types";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { sshConnectionsContract } from "@okouai/api-contracts/contracts/ssh-connections";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { accept, testContext } from "../../../__tests__/test-context";
import { now } from "../../../lib/time";
import { setupApp } from "../../../__tests__/test-helpers";
import { auditEventsRoutes } from "../audit-events";
import { builtinConnectorsRoutes } from "../connectors";
import { connectorAccountRoutes } from "../connector-accounts";
import { connectorPermissionsRoutes } from "../connector-permissions";
import { remoteDevicesRoutes } from "../remote-devices";
import { sshConnectionsRoutes } from "../ssh-connections";
import { createRouteMocks } from "./helpers/route-test";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { inlineSshKey } from "./helpers/ssh-credential";

const context = testContext();
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const history = () => {
  return setupApp({ context, routes: auditEventsRoutes })(auditEventsContract);
};
const accounts = () => {
  return setupApp({ context, routes: connectorAccountRoutes })(
    connectorAccountsContract,
  );
};
function actor(orgId = `org_${randomUUID()}`, userId = `user_${randomUUID()}`) {
  return { orgId, userId };
}
async function signIn(owner: ReturnType<typeof actor>) {
  await updateFeatureSwitchesForUser(context, owner, {
    [FeatureSwitchKey.AuditEvents]: true,
  });
}

describe("member audit history", () => {
  it("gates history reads while continuing to collect committed activity", async () => {
    const owner = actor();
    createRouteMocks(context).clerk.session(owner.userId, owner.orgId);
    const connected = await accept(
      setupApp({ context, routes: builtinConnectorsRoutes })(
        builtinConnectorManualGrantContract,
      ).connect({
        headers,
        params: { connectorSlug: "openai" },
        body: {
          authMethod: "api-token",
          values: { apiKey: "audit-rollout-test-key" },
          account: { intent: "add", displayName: "Rollout account" },
        },
      }),
      [200],
    );
    const hidden = await accept(history().list({ headers, query: {} }), [403]);
    expect(hidden.headers.get("cache-control")).toBe("no-store");
    await signIn(owner);
    const visible = await accept(history().list({ headers, query: {} }), [200]);
    expect(visible.body.events).toStrictEqual([
      expect.objectContaining({
        action: "account.connected",
        accountId: connected.body.connectionId,
      }),
    ]);
    await updateFeatureSwitchesForUser(context, owner, {
      [FeatureSwitchKey.AuditEvents]: false,
    });
    await accept(history().list({ headers, query: {} }), [403]);
  });

  it("retains account lifecycle and permission facts after disconnect without exposing credentials", async () => {
    const owner = actor();
    await signIn(owner);
    const secret = `private-api-key-${randomUUID()}`;
    const connected = await accept(
      setupApp({ context, routes: builtinConnectorsRoutes })(
        builtinConnectorManualGrantContract,
      ).connect({
        headers,
        params: { connectorSlug: "openai" },
        body: {
          authMethod: "api-token",
          values: { apiKey: secret },
          account: { intent: "add", displayName: "Work account" },
        },
      }),
      [200],
    );
    const connectionId = connected.body.connectionId;
    const target = {
      kind: "builtin" as const,
      connectorSlug: "openai" as const,
    };
    await accept(
      accounts().rename({
        headers,
        params: { connectionId },
        body: { target, displayName: "Renamed account" },
      }),
      [200],
    );
    await accept(
      setupApp({ context, routes: connectorPermissionsRoutes })(
        connectorPermissionsContract,
      ).apply({
        headers,
        body: {
          target,
          mode: "patch",
          grants: [
            {
              permission: UNKNOWN_PERMISSION_GRANT,
              action: "allow",
              expiresIn: "1h",
            },
          ],
        },
      }),
      [200],
    );
    await accept(
      accounts().delete({
        headers,
        params: { connectionId },
        body: { target },
      }),
      [200],
    );
    const result = await accept(
      history().list({ headers, query: { type: "connector", limit: 100 } }),
      [200],
    );
    expect(result.body.events).toStrictEqual(
      expect.arrayContaining([
        expect.objectContaining({
          action: "account.connected",
          accountId: connectionId,
          actorType: "user",
          actorUserId: owner.userId,
          details: expect.objectContaining({ displayName: "Work account" }),
        }),
        expect.objectContaining({
          action: "account.renamed",
          accountId: connectionId,
          details: expect.objectContaining({ displayName: "Renamed account" }),
        }),
        expect.objectContaining({
          action: "permission.changed",
          accountId: null,
          connectorSlug: "openai",
          details: {
            permissions: [
              expect.objectContaining({
                permission: UNKNOWN_PERMISSION_GRANT,
                action: "allow",
              }),
            ],
          },
        }),
        expect.objectContaining({
          action: "account.disconnected",
          accountId: connectionId,
        }),
      ]),
    );
    expect(JSON.stringify(result.body)).not.toContain(secret);
    const first = await accept(
      history().list({ headers, query: { accountId: connectionId, limit: 1 } }),
      [200],
    );
    expect(first.body.events[0]?.action).toBe("account.disconnected");
    const second = await accept(
      history().list({
        headers,
        query: {
          accountId: connectionId,
          before: first.body.nextCursor ?? undefined,
          limit: 1,
        },
      }),
      [200],
    );
    expect(second.body.events[0]?.action).toBe("account.renamed");
    await signIn(actor(owner.orgId));
    expect(
      (await accept(history().list({ headers, query: {} }), [200])).body.events,
    ).toStrictEqual([]);
    await signIn(actor(undefined, owner.userId));
    expect(
      (await accept(history().list({ headers, query: {} }), [200])).body.events,
    ).toStrictEqual([]);
  });

  it("keeps device and exact connection history when the device is renamed, revoked and deleted", async () => {
    const owner = actor();
    await updateFeatureSwitchesForUser(context, owner, {
      [FeatureSwitchKey.RemoteDevices]: true,
    });
    await signIn(owner);
    const deviceId = randomUUID();
    const devices = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );
    await accept(
      devices.create({
        headers,
        body: { id: deviceId, displayName: "Build server" },
      }),
      [201],
    );
    const connectionId = randomUUID();
    await accept(
      setupApp({ context, routes: sshConnectionsRoutes })(
        sshConnectionsContract,
      ).create({
        headers,
        body: {
          id: connectionId,
          remoteDeviceId: deviceId,
          displayName: "Build SSH",
          host: "build.example.test",
          credential: inlineSshKey("deploy", `key-${randomUUID()}`),
        },
      }),
      [201],
    );
    await accept(
      devices.rename({
        headers,
        params: { deviceId },
        body: { displayName: "Production server" },
      }),
      [200],
    );
    await accept(
      devices.setAccess({
        headers,
        params: { deviceId },
        body: { mode: "for", hours: 1 },
      }),
      [200],
    );
    await accept(
      devices.setAccess({
        headers,
        params: { deviceId },
        body: { mode: "denied" },
      }),
      [200],
    );
    await accept(devices.delete({ headers, params: { deviceId } }), [204]);
    const result = await accept(
      history().list({ headers, query: { type: "remote_device", deviceId } }),
      [200],
    );
    expect(result.body.events).toStrictEqual(
      expect.arrayContaining([
        expect.objectContaining({ action: "device.created", deviceId }),
        expect.objectContaining({
          action: "connection.created",
          deviceId,
          connectionId,
          connectionKind: "ssh",
        }),
        expect.objectContaining({
          action: "device.renamed",
          details: expect.objectContaining({
            displayName: "Production server",
          }),
        }),
        expect.objectContaining({
          action: "device.access_changed",
          details: expect.objectContaining({ allowed: true }),
        }),
        expect.objectContaining({
          action: "device.access_changed",
          details: expect.objectContaining({ allowed: false }),
        }),
        expect.objectContaining({ action: "connection.deleted", connectionId }),
        expect.objectContaining({
          action: "device.deleted",
          deviceId,
          deviceName: null,
        }),
      ]),
    );
  });

  it("filters by actorType, time bounds, and escaped search terms while resolving live device names", async () => {
    const owner = actor();
    await updateFeatureSwitchesForUser(context, owner, {
      [FeatureSwitchKey.RemoteDevices]: true,
    });
    await signIn(owner);
    const devices = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );
    const deviceId = randomUUID();
    await accept(
      devices.create({
        headers,
        body: { id: deviceId, displayName: "Initial Mac" },
      }),
      [201],
    );
    await accept(
      devices.rename({
        headers,
        params: { deviceId },
        body: { displayName: "Live Studio Mac" },
      }),
      [200],
    );
    const manual = setupApp({ context, routes: builtinConnectorsRoutes })(
      builtinConnectorManualGrantContract,
    );
    await accept(
      manual.connect({
        headers,
        params: { connectorSlug: "openai" },
        body: {
          authMethod: "api-token",
          values: { apiKey: "audit-search-key-1" },
          account: { intent: "add", displayName: "Billing 100%_Key" },
        },
      }),
      [200],
    );
    await accept(
      manual.connect({
        headers,
        params: { connectorSlug: "openai" },
        body: {
          authMethod: "api-token",
          values: { apiKey: "audit-search-key-2" },
          account: { intent: "add", displayName: "Billing 1000XKey" },
        },
      }),
      [200],
    );

    const byWildcardLiteral = await accept(
      history().list({ headers, query: { q: "100%_key" } }),
      [200],
    );
    expect(byWildcardLiteral.body.events).toHaveLength(1);
    expect(byWildcardLiteral.body.events[0]?.details.displayName).toBe(
      "Billing 100%_Key",
    );

    const byLiveDeviceName = await accept(
      history().list({ headers, query: { q: "studio mac" } }),
      [200],
    );
    expect(byLiveDeviceName.body.events).toHaveLength(2);
    for (const event of byLiveDeviceName.body.events) {
      expect(event.deviceName).toBe("Live Studio Mac");
    }

    const byPartialId = await accept(
      history().list({ headers, query: { q: deviceId.slice(0, 8) } }),
      [200],
    );
    expect(byPartialId.body.events).toHaveLength(2);

    const asAgent = await accept(
      history().list({ headers, query: { actorType: "agent" } }),
      [200],
    );
    expect(asAgent.body.events).toStrictEqual([]);

    const futureCutoff = new Date(now() + 60_000).toISOString();
    const afterFuture = await accept(
      history().list({ headers, query: { since: futureCutoff } }),
      [200],
    );
    expect(afterFuture.body.events).toStrictEqual([]);

    const beforeFuture = await accept(
      history().list({ headers, query: { until: futureCutoff } }),
      [200],
    );
    expect(beforeFuture.body.events).toHaveLength(4);

    // Peer member in the same workspace cannot search or see the owner's rows.
    const peer = actor(owner.orgId);
    await signIn(peer);
    const peerSearch = await accept(
      history().list({ headers, query: { q: "studio mac" } }),
      [200],
    );
    expect(peerSearch.body.events).toStrictEqual([]);
  });
});
