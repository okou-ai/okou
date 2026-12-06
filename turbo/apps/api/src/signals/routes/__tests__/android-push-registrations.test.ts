import { randomUUID } from "node:crypto";
import { androidPushRegistrationsContract } from "@okouai/api-contracts/contracts/android-push-registrations";
import { describe, expect, it } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp, setupRawAppRequest } from "../../../__tests__/test-helpers";
import { now } from "../../../lib/time";
import { androidPushRegistrationsRoutes } from "../android-push-registrations";

const context = testContext();
const headers = Object.freeze({ authorization: "Bearer clerk-session" });

function push() {
  return setupApp({ context, routes: androidPushRegistrationsRoutes })(
    androidPushRegistrationsContract,
  );
}

function authenticateSession(
  userId: string,
  orgId: string,
  sessionId = `sess_${userId}`,
  status: "active" | "revoked" = "active",
) {
  context.mocks.clerk.authenticateRequest.mockResolvedValue({
    isAuthenticated: true,
    toAuth: () => {
      return { userId, orgId, orgRole: "org:admin", sessionId };
    },
  });
  context.mocks.clerk.sessions.getSession.mockResolvedValue({
    id: sessionId,
    userId,
    status,
    expireAt: now() + 86_400_000,
  });
}

function binding(
  installationId: string,
  revision: number,
  options: {
    fcmToken?: string;
    applicationId?: "ai.okou.android" | "ai.okou.android.debug";
  } = {},
) {
  return {
    installationId,
    revision,
    fcmToken: options.fcmToken ?? `fcm-token-${installationId}-rev-${revision}`,
    applicationId: options.applicationId ?? ("ai.okou.android" as const),
  };
}

describe("native Android push registration", () => {
  it("android-push-registrations-001 enforces session auth, validates payloads, and fences stale registrations", async () => {
    const userId = `user_${randomUUID()}`;
    const orgId = `org_${randomUUID()}`;
    const installationId = randomUUID();

    context.mocks.clerk.authenticateRequest.mockResolvedValue({
      isAuthenticated: true,
      toAuth: () => {
        return { userId, orgId, orgRole: "org:admin" };
      },
    });
    const sessionlessRegister = await accept(
      push().register({ headers, body: binding(installationId, 1) }),
      [403],
    );
    expect(sessionlessRegister.body.error.code).toBe("FORBIDDEN");
    const sessionlessUnregister = await accept(
      push().unregister({ headers, body: { installationId, revision: 1 } }),
      [403],
    );
    expect(sessionlessUnregister.body.error.code).toBe("FORBIDDEN");

    authenticateSession(userId, orgId, `sess_${userId}`, "revoked");
    const revokedRegister = await accept(
      push().register({ headers, body: binding(installationId, 1) }),
      [401],
    );
    expect(revokedRegister.body.error.code).toBe("UNAUTHORIZED");

    authenticateSession(userId, orgId);
    const raw = setupRawAppRequest({
      context,
      routes: androidPushRegistrationsRoutes,
    });
    const invalidAppId = await raw("/api/android-push-registrations", {
      method: "POST",
      headers: { ...headers, "content-type": "application/json" },
      body: JSON.stringify({
        installationId,
        revision: 1,
        fcmToken: "valid-token",
        applicationId: "com.example.untrusted",
      }),
    });
    expect(invalidAppId.status).toBe(400);

    const invalidToken = await raw("/api/android-push-registrations", {
      method: "POST",
      headers: { ...headers, "content-type": "application/json" },
      body: JSON.stringify({
        installationId,
        revision: 1,
        fcmToken: "token with whitespace",
        applicationId: "ai.okou.android",
      }),
    });
    expect(invalidToken.status).toBe(400);

    const first = binding(installationId, 1, {
      fcmToken: "fcm-release-token-1",
      applicationId: "ai.okou.android",
    });
    await accept(push().register({ headers, body: first }), [204]);
    await accept(push().register({ headers, body: first }), [204]);
    await accept(
      push().register({
        headers,
        body: { ...first, fcmToken: "fcm-conflicting-token-1" },
      }),
      [409],
    );
    await accept(
      push().register({
        headers,
        body: binding(installationId, 2, {
          fcmToken: "fcm-debug-token-2",
          applicationId: "ai.okou.android.debug",
        }),
      }),
      [204],
    );

    // Sign-out fencing must succeed even while Clerk marks the session revoked.
    authenticateSession(userId, orgId, `sess_${userId}`, "revoked");
    await accept(
      push().unregister({ headers, body: { installationId, revision: 3 } }),
      [204],
    );
    await accept(
      push().unregister({ headers, body: { installationId, revision: 3 } }),
      [204],
    );

    authenticateSession(userId, orgId);
    await accept(
      push().register({ headers, body: binding(installationId, 2) }),
      [409],
    );
    await accept(
      push().register({ headers, body: binding(installationId, 4) }),
      [204],
    );
  });

  it("android-push-registrations-002 fences via initial unregister tombstones and isolates rebound accounts/sessions", async () => {
    const orgId = `org_${randomUUID()}`;
    const first = `user_${randomUUID()}`;
    const second = `user_${randomUUID()}`;
    const tombstoneInstallationId = randomUUID();
    const sharedInstallationId = randomUUID();
    const secondSession = `sess_${randomUUID()}`;

    authenticateSession(first, orgId);
    await accept(
      push().unregister({
        headers,
        body: { installationId: tombstoneInstallationId, revision: 2 },
      }),
      [204],
    );
    const tombstoneStale = await accept(
      push().register({
        headers,
        body: binding(tombstoneInstallationId, 1),
      }),
      [409],
    );
    expect(tombstoneStale.body.error.code).toBe("CONFLICT");
    const tombstoneSameRev = await accept(
      push().register({
        headers,
        body: binding(tombstoneInstallationId, 2),
      }),
      [409],
    );
    expect(tombstoneSameRev.body.error.code).toBe("CONFLICT");
    await accept(
      push().register({
        headers,
        body: binding(tombstoneInstallationId, 3, {
          applicationId: "ai.okou.android.debug",
        }),
      }),
      [204],
    );

    await accept(
      push().register({
        headers,
        body: binding(sharedInstallationId, 1, { fcmToken: "token-first-1" }),
      }),
      [204],
    );

    authenticateSession(second, orgId, secondSession);
    await accept(
      push().register({
        headers,
        body: binding(sharedInstallationId, 2, { fcmToken: "token-second-2" }),
      }),
      [204],
    );

    authenticateSession(first, orgId);
    const oldAccountUnregister = await accept(
      push().unregister({
        headers,
        body: { installationId: sharedInstallationId, revision: 3 },
      }),
      [409],
    );
    expect(oldAccountUnregister.body.error.code).toBe("CONFLICT");
    const oldAccountRegister = await accept(
      push().register({
        headers,
        body: binding(sharedInstallationId, 1, { fcmToken: "token-first-1" }),
      }),
      [409],
    );
    expect(oldAccountRegister.body.error.code).toBe("CONFLICT");

    authenticateSession(second, orgId, secondSession);
    await accept(
      push().register({
        headers,
        body: binding(sharedInstallationId, 3, { fcmToken: "token-second-3" }),
      }),
      [204],
    );

    authenticateSession(second, orgId, `sess_${randomUUID()}`);
    await accept(
      push().register({
        headers,
        body: binding(sharedInstallationId, 4, { fcmToken: "token-second-4" }),
      }),
      [204],
    );

    authenticateSession(second, orgId, secondSession);
    const oldSessionUnregister = await accept(
      push().unregister({
        headers,
        body: { installationId: sharedInstallationId, revision: 5 },
      }),
      [409],
    );
    expect(oldSessionUnregister.body.error.code).toBe("CONFLICT");
  });
});
