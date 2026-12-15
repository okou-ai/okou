import { createComputerUseBddApi } from "./helpers/api-bdd-computer-use";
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
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { accept, testContext } from "../../../__tests__/test-context";
import { mockNow, now } from "../../../lib/time";
import { setupApp } from "../../../__tests__/test-helpers";
import { auditEventsRoutes } from "../audit-events";
import { builtinConnectorsRoutes } from "../connectors";
import { connectorAccountRoutes } from "../connector-accounts";
import { connectorPermissionsRoutes } from "../connector-permissions";
import { remoteDevicesRoutes } from "../remote-devices";
import { createBddApi } from "./helpers/api-bdd";
import { publicPlanLifecycle } from "./helpers/public-plan-lifecycle";
import { createRouteMocks } from "./helpers/route-test";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";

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
async function signIn(owner: ReturnType<typeof actor>, tier?: "team" | "pro") {
  if (tier) {
    await publicPlanLifecycle(
      context,
      createBddApi(context).user(owner),
      tier,
    ).update("active");
  }
  await updateFeatureSwitchesForUser(context, owner, {
    [FeatureSwitchKey.AuditEvents]: true,
  });
}

async function addAccount(displayName: string) {
  const connector = setupApp({ context, routes: builtinConnectorsRoutes })(
    builtinConnectorManualGrantContract,
  );

  const response = await accept(
    connector.connect({
      headers,
      params: { connectorSlug: "openai" },
      body: {
        authMethod: "api-token",
        values: { apiKey: randomUUID() },
        account: { intent: "add", displayName },
      },
    }),
    [200],
  );
  return response.body.connectionId;
}

describe("member audit history", () => {
  it.each(["free", "pro"])(
    "limits %s history to the latest three events across filters and cursors",
    async (tier) => {
      const owner = actor();
      await signIn(owner, tier === "pro" ? "pro" : undefined);
      const oldest = await addAccount("Oldest");
      const second = await addAccount("Second");
      const third = await addAccount("Third");
      const newest = await addAccount("Newest");
      const preview = await accept(
        history().list({ headers, query: { limit: 100 } }),
        [200],
      );
      expect(preview.body).toMatchObject({
        events: [
          { accountId: newest },
          { accountId: third },
          { accountId: second },
        ],
        nextCursor: null,
      });
      const small = await accept(
        history().list({ headers, query: { limit: 1 } }),
        [200],
      );
      expect(small.body).toMatchObject({
        events: [{ accountId: newest }],
        nextCursor: null,
      });
      for (const query of [
        { before: small.body.events[0]?.id },
        { accountId: oldest },
      ]) {
        const result = await accept(history().list({ headers, query }), [200]);
        expect(result.body).toStrictEqual({ events: [], nextCursor: null });
      }
    },
  );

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
    await signIn(owner, "team");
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
    await signIn(owner);

    const devices = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );
    const { hostId: deviceId } = await createComputerUseBddApi(
      context,
    ).startComputerUseHost(
      { ...owner, email: "member@example.test", orgRole: "org:member" },
      { hostName: "Build server" },
    );
    await accept(
      devices.rename({
        headers,
        params: { deviceId },
        body: { displayName: "Production server" },
      }),
      [200],
    );
    mockNow(new Date("2026-12-10T08:00:00.000Z"));
    const expiresAt = "2026-12-10T09:00:00.000Z";
    await accept(
      devices.setServiceAccess({
        headers,
        params: { deviceId },
        body: { service: "mac", action: "allow", expiresIn: "1h" },
      }),
      [204],
    );
    await accept(
      devices.setServiceAccess({
        headers,
        params: { deviceId },
        body: { service: "mac", action: "deny" },
      }),
      [204],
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
          permissions: ["desktop", "exec", "forward", "fs", "resources"].map(
            (permission) => {
              return { permission, action: "allow", expiresAt };
            },
          ),
          allowed: true,
          expiresAt,
        },
      }),
    ]);
  });

  it("audits quick service approvals only when granted and binds them to the owning chat", async () => {
    const owner = actor();
    await signIn(owner);
    mockNow(new Date("2026-12-10T08:00:00.000Z"));
    const thread = await accept(
      setupApp({ context, routes: chatThreadCreateRoutes })(
        chatThreadsContract,
      ).create({ headers, body: { model: null } }),
      [201],
    );

    const devices = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );
    const { hostId: deviceId } = await createComputerUseBddApi(
      context,
    ).startComputerUseHost(
      { ...owner, email: "member@example.test", orgRole: "org:member" },
      { hostName: "Approval device" },
    );
    await accept(
      devices.setServiceAccess({
        headers,
        params: { deviceId },
        body: { service: "exec", action: "allow", expiresIn: "always" },
      }),
      [204],
    );
    const approve = () => {
      return devices.setServiceAccess({
        headers,
        params: { deviceId },
        body: { service: "all", action: "approve", threadId: thread.body.id },
      });
    };
    await accept(approve(), [204]);
    await accept(approve(), [404]);
    await accept(
      devices.setServiceAccess({
        headers,
        params: { deviceId },
        body: { service: "all", action: "approve", threadId: randomUUID() },
      }),
      [404],
    );
    const result = await accept(
      history().list({
        headers,
        query: { deviceId, threadId: thread.body.id },
      }),
      [200],
    );
    expect(
      result.body.events[0]?.details.permissions?.map((grant) => {
        return grant.permission;
      }),
    ).toStrictEqual(["desktop", "forward", "fs", "resources"]);
    const directory = await accept(devices.list({ headers }), [200]);
    expect(
      directory.body.devices.find((item) => {
        return item.id === deviceId;
      })?.services,
    ).toContainEqual({ service: "exec", action: "allow", expiresAt: null });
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
        expiresAt: "2026-12-10T09:00:00.000Z",
        threadId: thread.body.id,
      },
    ]);
  });

  it("filters by actorType and time bounds while resolving live device names", async () => {
    const owner = actor();
    await signIn(owner);
    const devices = setupApp({ context, routes: remoteDevicesRoutes })(
      remoteDevicesContract,
    );

    const { hostId: deviceId } = await createComputerUseBddApi(
      context,
    ).startComputerUseHost(
      { ...owner, email: "member@example.test", orgRole: "org:member" },
      { hostName: "Initial Mac" },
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
      { service: "mac", action: "allow", expiresIn: "1h" },
      { service: "mac", action: "allow", expiresIn: "always" },
    ] as const) {
      await accept(
        devices.setServiceAccess({ headers, params: { deviceId }, body }),
        [204],
      );
    }
    const byDevice = await accept(
      history().list({ headers, query: { deviceId } }),
      [200],
    );
    expect(byDevice.body.events).toHaveLength(2);
    for (const event of byDevice.body.events) {
      expect(event.deviceName).toBe("Live Studio Mac");
    }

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
    expect(beforeFuture.body.events).toHaveLength(2);

    // Peer member in the same workspace cannot see the owner's rows.
    const peer = actor(owner.orgId);
    await signIn(peer);
    const peerHistory = await accept(
      history().list({ headers, query: { deviceId } }),
      [200],
    );
    expect(peerHistory.body.events).toStrictEqual([]);
  });
  it("records only actual default switches and keeps a one-hour grant on the selected account", async () => {
    await signIn(actor());
    mockNow(new Date("2026-12-10T08:00:00.000Z"));
    const target = { kind: "builtin", connectorSlug: "openai" } as const;
    const work = await addAccount("Work");
    const personal = await addAccount("Personal");
    const access = setupApp({ context, routes: chatConnectorAccessRoutes })(
      chatConnectorAccessContract,
    );
    await accept(
      access.updateAccountPolicy({
        headers,
        params: { connectionId: personal },
        body: { target, policy: "allow-1h" },
      }),
      [200],
    );
    for (const connectionId of [work, personal, personal, work]) {
      await accept(
        accounts().setDefault({
          headers,
          params: { connectionId },
          body: { target },
        }),
        [200],
      );
    }
    const switches = await accept(
      history().list({ headers, query: { action: "account.default_changed" } }),
      [200],
    );
    expect(switches.body.events).toMatchObject([
      { accountId: work, details: { displayName: "Work", isDefault: true } },
      {
        accountId: personal,
        details: { displayName: "Personal", isDefault: true },
      },
    ]);
    const grants = await accept(
      history().list({ headers, query: { action: "account.access_changed" } }),
      [200],
    );
    expect(grants.body.events).toMatchObject([
      {
        accountId: personal,
        details: { allowed: true, expiresAt: "2026-12-10T09:00:00.000Z" },
      },
    ]);
    mockNow(new Date("2026-12-10T09:00:00.000Z"));
    const policies = await accept(
      access.accountPolicies({ headers, query: target }),
      [200],
    );
    expect(policies.body).toStrictEqual(
      expect.arrayContaining([
        expect.objectContaining({ connectionId: personal, enabled: false }),
        expect.objectContaining({
          connectionId: work,
          enabled: true,
          expiresAt: null,
        }),
      ]),
    );
  });

  it("records account allow transitions and expiry changes once while preserving approval responses", async () => {
    const owner = actor();
    await signIn(owner, "team");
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
