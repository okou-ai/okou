import { randomUUID } from "node:crypto";
import { describe, expect, it } from "vitest";
import { auditEventsContract } from "@okouai/api-contracts/contracts/audit-events";
import { chatConnectorAccessContract } from "@okouai/api-contracts/contracts/chat-connector-access";
import { chatConnectorAccessRoutes } from "../chat-connector-access";
import { chatThreadsContract } from "@okouai/api-contracts/contracts/chat-threads";
import { chatThreadCreateRoutes } from "../chat-threads-create";
import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import { builtinConnectorManualGrantContract } from "@okouai/api-contracts/contracts/connectors";
import {
  customConnectorsContract,
  customConnectorValuesContract,
} from "@okouai/api-contracts/contracts/custom-connectors";
import { customConnectorsRoutes } from "../custom-connectors";
import { customConnectorsValuesSetRoutes } from "../custom-connectors-values-set";
import { connectorPermissionsContract } from "@okouai/api-contracts/contracts/connector-permissions";
import { UNKNOWN_PERMISSION_GRANT } from "@okouai/connectors/firewall-types";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { sshConnectionsContract } from "@okouai/api-contracts/contracts/ssh-connections";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { accept, testContext } from "../../../__tests__/test-context";
import { mockNow, now } from "../../../lib/time";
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
  it("gates history reads while continuing to collect newly added accounts", async () => {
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

  it("retains new accounts and changed allow grants after disconnect without exposing credentials", async () => {
    const owner = actor();
    await signIn(owner);
    mockNow(new Date("2026-12-10T08:00:00.000Z"));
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
      setupApp({ context, routes: builtinConnectorsRoutes })(
        builtinConnectorManualGrantContract,
      ).connect({
        headers,
        params: { connectorSlug: "openai" },
        body: {
          authMethod: "api-token",
          values: { apiKey: secret },
          account: { intent: "reconnect", connectionId },
        },
      }),
      [200],
    );
    await accept(
      accounts().rename({
        headers,
        params: { connectionId },
        body: { target, displayName: "Renamed account" },
      }),
      [200],
    );
    for (const action of ["allow", "allow", "deny"] as const) {
      await accept(
        setupApp({ context, routes: connectorPermissionsRoutes })(
          connectorPermissionsContract,
        ).apply({
          headers,
          body: {
            target,
            mode: "patch",
            grants: [
              action === "allow"
                ? {
                    permission: UNKNOWN_PERMISSION_GRANT,
                    action,
                    expiresIn: "1h",
                  }
                : { permission: UNKNOWN_PERMISSION_GRANT, action },
            ],
          },
        }),
        [200],
      );
    }
    await accept(
      accounts().delete({
        headers,
        params: { connectionId },
        body: { target },
      }),
      [200],
    );
    await accept(
      accounts().delete({
        headers,
        params: { connectionId },
        body: { target },
      }),
      [404],
    );
    const result = await accept(
      history().list({ headers, query: { type: "connector", limit: 100 } }),
      [200],
    );
    expect(result.body.events).toHaveLength(3);
    expect(result.body.events).toStrictEqual(
      expect.arrayContaining([
        expect.objectContaining({
          action: "account.disconnected",
          accountId: connectionId,
          actorType: "user",
          actorUserId: owner.userId,
          details: { displayName: "Renamed account" },
        }),
        expect.objectContaining({
          action: "account.connected",
          accountId: connectionId,
          actorType: "user",
          actorUserId: owner.userId,
          details: expect.objectContaining({ displayName: "Work account" }),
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
      ]),
    );
    expect(JSON.stringify(result.body)).not.toContain(secret);
    const grants = await accept(
      history().list({
        headers,
        query: {
          action: "permission.changed",
          q: UNKNOWN_PERMISSION_GRANT,
          limit: 1,
        },
      }),
      [200],
    );
    expect(grants.body.events).toStrictEqual([
      expect.objectContaining({
        action: "permission.changed",
        connectorSlug: "openai",
        details: {
          permissions: [
            {
              permission: UNKNOWN_PERMISSION_GRANT,
              action: "allow",
              expiresAt: "2026-12-10T09:00:00.000Z",
            },
          ],
        },
      }),
    ]);
    expect(grants.body.nextCursor).toBeNull();

    const first = await accept(
      history().list({ headers, query: { connectorSlug: "openai", limit: 1 } }),
      [200],
    );
    expect(first.body.events[0]?.action).toBe("account.disconnected");
    const second = await accept(
      history().list({
        headers,
        query: {
          connectorSlug: "openai",
          before: first.body.nextCursor ?? undefined,
          limit: 1,
        },
      }),
      [200],
    );
    expect(second.body.events[0]?.action).toBe("permission.changed");
    await signIn(actor(owner.orgId));
    expect(
      (await accept(history().list({ headers, query: {} }), [200])).body.events,
    ).toStrictEqual([]);
    await signIn(actor(undefined, owner.userId));
    expect(
      (await accept(history().list({ headers, query: {} }), [200])).body.events,
    ).toStrictEqual([]);
  });

  it("records changed device allowances and retains them after device deletion", async () => {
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
    const expiresAt = new Date(now() + 3_600_000).toISOString();
    for (let attempt = 0; attempt < 2; attempt += 1) {
      await accept(
        devices.setAccess({
          headers,
          params: { deviceId },
          body: { mode: "until", expiresAt },
        }),
        [200],
      );
    }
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
    expect(result.body.events).toStrictEqual([
      expect.objectContaining({
        action: "device.access_changed",
        deviceId,
        deviceName: null,
        actorType: "user",
        actorUserId: owner.userId,
        details: {
          displayName: "Production server",
          allowed: true,
          expiresAt,
        },
      }),
    ]);
  });

  it("audits quick device approvals only when they grant or extend access", async () => {
    const owner = actor();
    await updateFeatureSwitchesForUser(context, owner, {
      [FeatureSwitchKey.RemoteDevices]: true,
    });
    await signIn(owner);
    mockNow(new Date("2026-12-10T08:00:00.000Z"));
    const thread = await accept(
      setupApp({ context, routes: chatThreadCreateRoutes })(
        chatThreadsContract,
      ).create({ headers, body: { model: null } }),
      [201],
    );
    const deviceId = randomUUID();
    const devices = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );
    await accept(
      devices.create({
        headers,
        body: { id: deviceId, displayName: "Approval device" },
      }),
      [201],
    );
    const approve = async () => {
      return (
        await accept(
          devices.approve({
            headers,
            params: { threadId: thread.body.id },
            body: { deviceId },
          }),
          [200],
        )
      ).body;
    };
    for (let attempt = 0; attempt < 2; attempt += 1) {
      await expect(approve()).resolves.toMatchObject({
        accessAllowed: true,
        accessExpiresAt: "2026-12-10T09:00:00.000Z",
      });
    }
    mockNow(new Date("2026-12-10T08:30:00.000Z"));
    await expect(approve()).resolves.toMatchObject({
      accessAllowed: true,
      accessExpiresAt: "2026-12-10T09:30:00.000Z",
    });
    await accept(
      devices.setAccess({
        headers,
        params: { deviceId },
        body: { mode: "until", expiresAt: "2026-12-10T10:00:00.000Z" },
      }),
      [200],
    );
    await expect(approve()).resolves.toMatchObject({
      accessAllowed: true,
      accessExpiresAt: "2026-12-10T10:00:00.000Z",
    });
    await accept(
      devices.setAccess({
        headers,
        params: { deviceId },
        body: { mode: "always" },
      }),
      [200],
    );
    await expect(approve()).resolves.toMatchObject({
      accessAllowed: true,
      accessExpiresAt: null,
    });
    await accept(
      devices.approve({
        headers,
        params: { threadId: randomUUID() },
        body: { deviceId },
      }),
      [404],
    );
    const result = await accept(
      history().list({ headers, query: { deviceId } }),
      [200],
    );
    expect(
      result.body.events.map((event) => {
        return {
          action: event.action,
          allowed: event.details.allowed,
          expiresAt: event.details.expiresAt,
          threadId: event.threadId,
        };
      }),
    ).toStrictEqual([
      {
        action: "device.access_changed",
        allowed: true,
        expiresAt: undefined,
        threadId: null,
      },
      {
        action: "device.access_changed",
        allowed: true,
        expiresAt: "2026-12-10T10:00:00.000Z",
        threadId: null,
      },
      {
        action: "device.access_changed",
        allowed: true,
        expiresAt: "2026-12-10T09:30:00.000Z",
        threadId: thread.body.id,
      },
      {
        action: "device.access_changed",
        allowed: true,
        expiresAt: "2026-12-10T09:00:00.000Z",
        threadId: thread.body.id,
      },
    ]);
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
    for (const body of [
      { mode: "for", hours: 1 },
      { mode: "always" },
    ] as const) {
      await accept(
        devices.setAccess({ headers, params: { deviceId }, body }),
        [200],
      );
    }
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
  it("records account allow transitions and expiry changes once while preserving approval responses", async () => {
    const owner = actor();
    await signIn(owner);
    mockNow(new Date("2026-12-10T08:00:00.000Z"));
    const target = { kind: "builtin", connectorSlug: "openai" } as const;
    const connected = await accept(
      setupApp({ context, routes: builtinConnectorsRoutes })(
        builtinConnectorManualGrantContract,
      ).connect({
        headers,
        params: { connectorSlug: "openai" },
        body: {
          authMethod: "api-token",
          values: { apiKey: "account-allow-audit-key" },
          account: { intent: "add", displayName: "Allow account" },
        },
      }),
      [200],
    );
    const connectionId = connected.body.connectionId;
    const access = setupApp({ context, routes: chatConnectorAccessRoutes })(
      chatConnectorAccessContract,
    );
    await accept(
      access.updateAccountPolicy({
        headers,
        params: { connectionId },
        body: { target, policy: "deny" },
      }),
      [200],
    );
    for (let attempt = 0; attempt < 2; attempt += 1) {
      const approved = await accept(
        access.approveAccount({
          headers,
          params: { connectionId },
          body: { target },
        }),
        [200],
      );
      expect(approved.body).toStrictEqual({
        connectionId,
        allowed: true,
        enabled: true,
        expiresAt: "2026-12-10T09:00:00.000Z",
      });
    }
    for (const policy of [
      "allow-24h",
      "allow-24h",
      "allow-always",
      "allow-always",
    ] as const) {
      await accept(
        access.updateAccountPolicy({
          headers,
          params: { connectionId },
          body: { target, policy },
        }),
        [200],
      );
    }
    const permanent = await accept(
      access.approveAccount({
        headers,
        params: { connectionId },
        body: { target },
      }),
      [200],
    );
    expect(permanent.body.expiresAt).toBeNull();
    const result = await accept(
      history().list({ headers, query: { accountId: connectionId } }),
      [200],
    );
    expect(
      result.body.events.map((event) => {
        return {
          action: event.action,
          allowed: event.details.allowed,
          expiresAt: event.details.expiresAt,
        };
      }),
    ).toStrictEqual([
      { action: "account.access_changed", allowed: true, expiresAt: undefined },
      {
        action: "account.access_changed",
        allowed: true,
        expiresAt: "2026-12-11T08:00:00.000Z",
      },
      {
        action: "account.access_changed",
        allowed: true,
        expiresAt: "2026-12-10T09:00:00.000Z",
      },
      { action: "account.connected", allowed: true, expiresAt: undefined },
    ]);
  });
  it("retains one custom-account deletion event with its account identity and display name", async () => {
    const owner = actor();
    await signIn(owner);
    const definition = await accept(
      setupApp({ context, routes: customConnectorsRoutes })(
        customConnectorsContract,
      ).create({
        headers,
        body: {
          displayName: "Audit custom connector",
          prefixTemplates: [`https://${randomUUID()}.example.test/api`],
          authMode: "none",
          fields: [],
          headerInjections: [],
          queryInjections: [],
        },
      }),
      [201],
    );
    const customConnectorId = definition.body.id;
    const connected = await accept(
      setupApp({ context, routes: customConnectorsValuesSetRoutes })(
        customConnectorValuesContract,
      ).set({
        headers,
        params: { id: customConnectorId },
        body: {
          values: [],
          account: { intent: "add", displayName: "Custom account" },
        },
      }),
      [200],
    );
    const connectionId = connected.body.connectionId;
    const target = { kind: "custom", customConnectorId } as const;
    await accept(
      accounts().delete({
        headers,
        params: { connectionId },
        body: { target },
      }),
      [200],
    );
    await accept(
      accounts().delete({
        headers,
        params: { connectionId },
        body: { target },
      }),
      [404],
    );
    const result = await accept(
      history().list({ headers, query: { accountId: connectionId } }),
      [200],
    );
    expect(result.body.events).toStrictEqual([
      expect.objectContaining({
        action: "account.disconnected",
        accountId: connectionId,
        customConnectorId,
        actorType: "user",
        actorUserId: owner.userId,
        details: expect.objectContaining({ displayName: "Custom account" }),
      }),
      expect.objectContaining({
        action: "account.connected",
        accountId: connectionId,
        customConnectorId,
      }),
    ]);
  });
});
