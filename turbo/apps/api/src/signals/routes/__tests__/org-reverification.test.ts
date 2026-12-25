import { auditEventsContract } from "@okouai/api-contracts/contracts/audit-events";
import { auditEventsRoutes } from "../audit-events";
import { nodeTunnelContract } from "@okouai/api-contracts/contracts/node-tunnel";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { nodeTunnelRoutes } from "../node-tunnel";
import { remoteDevicesRoutes } from "../remote-devices";
import { randomUUID } from "node:crypto";
import { orgContract } from "@okouai/api-contracts/contracts/org-routes";
import { connectorPermissionsContract } from "@okouai/api-contracts/contracts/connector-permissions";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv } from "../../../lib/env";
import { orgReadRoutes } from "../org-read";
import { connectorPermissionsRoutes } from "../connector-permissions";
import { purchaseUsagePacks } from "./helpers/public-usage-pack-checkout";

const context = testContext();
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const org = setupApp({ context, routes: orgReadRoutes })(orgContract);
const permissions = setupApp({ context, routes: connectorPermissionsRoutes })(
  connectorPermissionsContract,
);

async function workspace(tier: "team" | "pro" | "free") {
  mockEnv("ENV", "development");
  const actor = {
    userId: `user_${randomUUID()}`,
    orgId: `org_${randomUUID()}`,
  };
  if (tier !== "free") {
    await purchaseUsagePacks(
      context,
      actor,
      [{ userId: actor.userId, usd: 20 }],
      { tier },
    );
  }
  return (orgRole = "org:admin", verified = false) => {
    context.mocks.clerk.authenticateRequest.mockResolvedValue({
      isAuthenticated: true,
      toAuth: () => {
        return {
          ...actor,
          orgRole,
          has: ({ reverification }: { reverification: string }) => {
            return verified && reverification === "moderate";
          },
        };
      },
    });
  };
}

function change(enabled: boolean) {
  return org.setReverification({ headers, body: { enabled } });
}

function grant(action: "allow" | "deny") {
  return permissions.apply({
    headers,
    body: {
      target: { kind: "builtin", connectorSlug: "slack" },
      mode: "patch",
      grants: [{ permission: "files:read", action }],
    },
  });
}

test.each(["free", "pro"] as const)(
  "%s admins cannot manage either Team security setting",
  async (tier) => {
    const signIn = await workspace(tier);
    signIn();
    const limit = await accept(
      org.setComputerAccessLimit({ headers, body: { limit: "1h" } }),
      [403],
    );
    expect(limit.body.error.code).toBe("TEAM_REQUIRED");
    const denied = await accept(change(true), [403]);
    expect(denied.body.error.code).toBe("TEAM_REQUIRED");
    const policy = await accept(org.reverification({ headers }), [200]);
    expect(policy.body).toStrictEqual({ enabled: false, required: false });
  },
);

test("a Team workspace enforces the administrator policy for direct grants and protects disabling it", async () => {
  const signIn = await workspace("team");
  signIn("org:member", true);
  await accept(change(true), [403]);
  signIn();
  const before = await accept(org.reverification({ headers }), [200]);
  expect(before.body.enabled).toBeFalsy();
  await accept(change(true), [200]);
  signIn("org:member");
  const policy = await accept(org.reverification({ headers }), [200]);
  expect(policy.body).toStrictEqual({ enabled: true, required: true });
  const blocked = await accept(grant("allow"), [403]);
  expect(blocked.body.error.code).toBe("REVERIFICATION_REQUIRED");
  // This workspace has no Slack account. Denials and verified requests
  // still reach the normal account lookup.
  await accept(grant("deny"), [404]);
  signIn("org:member", true);
  await accept(grant("allow"), [404]);
  await accept(change(false), [403]);
  signIn();
  await accept(change(false), [403]);
  signIn("org:admin", true);
  await accept(change(false), [200]);
  signIn("org:member");
  await accept(grant("allow"), [404]);
  const audit = setupApp({ context, routes: auditEventsRoutes })(
    auditEventsContract,
  );
  const log = await accept(
    audit.list({ headers, query: { type: "security" } }),
    [200],
  );
  expect(
    log.body.events.map(({ action, details, outcome }) => {
      return [action, details.operation, outcome];
    }),
  ).toStrictEqual([
    ["verification.checked", "disableVerification", "success"],
    ["verification.checked", "disableVerification", "denied"],
    ["verification.checked", "connectorPermissions", "success"],
    ["verification.checked", "connectorPermissions", "denied"],
  ]);
});

test("hosted consent logs the server identity decision without asserting consent", async () => {
  const signIn = await workspace("team");
  signIn();
  await accept(change(true), [200]);
  await accept(org.verifyConsent({ headers, body: {} }), [403]);
  signIn("org:member", true);
  await accept(org.verifyConsent({ headers, body: {} }), [200]);
  const audit = setupApp({ context, routes: auditEventsRoutes })(
    auditEventsContract,
  );
  const log = await accept(
    audit.list({ headers, query: { action: "verification.checked" } }),
    [200],
  );
  expect(
    log.body.events.map(({ details, outcome }) => {
      return [details, outcome];
    }),
  ).toStrictEqual([
    [{ operation: "oauthConsent" }, "success"],
    [{ operation: "oauthConsent" }, "denied"],
  ]);
});

test("stale Team sessions cannot grant a device service or authorize an interactive stream", async () => {
  const signIn = await workspace("team");
  signIn();
  await accept(change(true), [200]);
  signIn("org:member");
  const devices = setupApp({ context, routes: remoteDevicesRoutes })(
    remoteDevicesContract,
  );
  const tunnel = setupApp({ context, routes: nodeTunnelRoutes })(
    nodeTunnelContract,
  );
  const deviceId = randomUUID();
  const blocked = await accept(
    devices.setServiceAccess({
      headers,
      params: { deviceId },
      body: { service: "exec", action: "allow", expiresIn: "1h" },
    }),
    [403],
  );
  expect(blocked.body.error.code).toBe("REVERIFICATION_REQUIRED");
  const desktop = await accept(
    tunnel.authorizeStream({
      headers,
      body: {
        connectionId: deviceId,
        operation: "desktop",
        sessionId: randomUUID(),
      },
    }),
    [403],
  );
  expect(desktop.body.error.code).toBe("REVERIFICATION_REQUIRED");
  const terminal = await accept(
    tunnel.authorizeStream({
      headers,
      body: {
        connectionId: deviceId,
        operation: "terminal",
        sessionId: randomUUID(),
      },
    }),
    [403],
  );
  expect(terminal.body.error.code).toBe("REVERIFICATION_REQUIRED");
  const audit = setupApp({ context, routes: auditEventsRoutes })(
    auditEventsContract,
  );
  const attempts = await accept(
    audit.list({ headers, query: { connectionId: deviceId } }),
    [200],
  );
  expect(attempts.body.events).toMatchObject([
    {
      action: "connection.accessed",
      outcome: "denied",
      connectionKind: null,
      details: { operation: "terminal", status: 403 },
    },
    {
      action: "connection.accessed",
      outcome: "denied",
      connectionKind: null,
      details: { operation: "remote_desktop", status: 403 },
    },
  ]);
  const log = await accept(
    audit.list({ headers, query: { type: "security" } }),
    [200],
  );
  expect(
    log.body.events.map(({ details, outcome }) => {
      return [details.operation, outcome];
    }),
  ).toStrictEqual([
    ["terminal", "denied"],
    ["remoteDesktop", "denied"],
    ["serviceAccess", "denied"],
  ]);
});

test("changing a computer limit requires and records the Team identity check", async () => {
  const signIn = await workspace("team");
  signIn();
  await accept(change(true), [200]);
  const limit = () => {
    return org.setComputerAccessLimit({ headers, body: { limit: "1h" } });
  };
  const blocked = await accept(limit(), [403]);
  expect(blocked.body.error.code).toBe("REVERIFICATION_REQUIRED");
  expect(
    (await accept(org.get({ headers }), [200])).body.computerAccessLimit,
  ).toBe("always");
  signIn("org:admin", true);
  await accept(limit(), [204]);
  expect(
    (await accept(org.get({ headers }), [200])).body.computerAccessLimit,
  ).toBe("1h");
  const audit = setupApp({ context, routes: auditEventsRoutes })(
    auditEventsContract,
  );
  const log = await accept(
    audit.list({ headers, query: { type: "security" } }),
    [200],
  );
  expect(
    log.body.events.map(({ details, outcome }) => {
      return [details.operation, outcome];
    }),
  ).toStrictEqual([
    ["computerAccessLimit", "success"],
    ["computerAccessLimit", "denied"],
  ]);
});
