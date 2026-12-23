import { randomUUID } from "node:crypto";
import { iosPushRegistrationsContract } from "@okouai/api-contracts/contracts/ios-push-registrations";
import { describe, expect, it } from "vitest";
import { setupApp, setupRawAppRequest } from "../../../__tests__/test-helpers";
import { accept, testContext } from "../../../__tests__/test-context";
import { flushApiTasksForTest } from "../../../__tests__/api-task-host";
import { mockNow, now } from "../../../lib/time";
import { iosPushRegistrationsRoutes } from "../ios-push-registrations";
import { captureAblyPublications } from "./helpers/ably-publications";
import { createBddApi } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { ClerkTransportTestError } from "./helpers/clerk-transport-error";
import {
  authenticateIosSession,
  createApnsFixture,
  registerIosPush,
} from "./helpers/ios-push";

const context = testContext();
const bdd = createBddApi(context);
const chat = createChatFilesBddApi(context);
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const push = () => {
  return setupApp({ context, routes: iosPushRegistrationsRoutes })(
    iosPushRegistrationsContract,
  );
};
const rawPush = setupRawAppRequest({
  context,
  routes: iosPushRegistrationsRoutes,
});

function settleRetryDelaysImmediately() {
  context.mocks.signalTimers.delay.mockImplementation((_ms, options) => {
    options?.signal?.throwIfAborted();
    return Promise.resolve();
  });
}

function binding(installationId: string, revision: number, token = "ab") {
  return {
    installationId,
    revision,
    deviceToken: token.repeat(32),
    environment: "production" as const,
  };
}

describe("native iOS push registration", () => {
  it("ios-push-registrations-001 requires an app session and fences a late registration after unregister", async () => {
    const userId = `user_${randomUUID()}`;
    const orgId = `org_${randomUUID()}`;
    const installationId = randomUUID();
    context.mocks.clerk.authenticateRequest.mockResolvedValue({
      isAuthenticated: true,
      toAuth: () => {
        return { userId, orgId, orgRole: "org:admin" };
      },
    });

    const sessionless = await accept(
      push().register({ headers, body: binding(installationId, 1) }),
      [403],
    );
    expect(sessionless.body.error.code).toBe("FORBIDDEN");

    authenticateIosSession(context, userId, orgId);
    await accept(
      push().register({ headers, body: binding(installationId, 1) }),
      [200],
    );
    await accept(
      push().unregister({ headers, body: { installationId, revision: 3 } }),
      [200],
    );
    await accept(
      push().register({ headers, body: binding(installationId, 2) }),
      [409],
    );
    await accept(
      push().register({ headers, body: binding(installationId, 4) }),
      [200],
    );
  });

  it("ios-push-registrations-002 rebinds the installation and rejects stale requests from prior sessions", async () => {
    const orgId = `org_${randomUUID()}`;
    const first = `user_${randomUUID()}`;
    const second = `user_${randomUUID()}`;
    const installationId = randomUUID();
    const secondSession = `sess_${randomUUID()}`;

    authenticateIosSession(context, first, orgId);
    await accept(
      push().register({ headers, body: binding(installationId, 1) }),
      [200],
    );
    authenticateIosSession(context, second, orgId, secondSession);
    await accept(
      push().register({ headers, body: binding(installationId, 2, "cd") }),
      [200],
    );

    authenticateIosSession(context, first, orgId);
    await accept(
      push().unregister({ headers, body: { installationId, revision: 3 } }),
      [409],
    );
    await accept(
      push().register({ headers, body: binding(installationId, 1) }),
      [409],
    );

    authenticateIosSession(context, second, orgId, secondSession);
    const current = await accept(
      push().register({ headers, body: binding(installationId, 3, "cd") }),
      [200],
    );
    expect(current.body).toStrictEqual({ success: true });

    authenticateIosSession(context, second, orgId, `sess_${randomUUID()}`);
    await accept(
      push().register({ headers, body: binding(installationId, 4, "cd") }),
      [200],
    );

    authenticateIosSession(context, second, orgId, secondSession);
    await accept(
      push().unregister({ headers, body: { installationId, revision: 5 } }),
      [409],
    );
  });

  it("ios-push-registrations-003 returns 503 instead of 401 when Clerk session verification is unavailable", async () => {
    settleRetryDelaysImmediately();
    const userId = `user_${randomUUID()}`;
    const orgId = `org_${randomUUID()}`;
    const installationId = randomUUID();
    authenticateIosSession(context, userId, orgId);
    context.mocks.clerk.sessions.getSession.mockRejectedValue(
      new ClerkTransportTestError(502, []),
    );

    const unavailable = await rawPush(
      iosPushRegistrationsContract.register.path,
      {
        method: "POST",
        headers: { ...headers, "content-type": "application/json" },
        body: JSON.stringify(binding(installationId, 1)),
      },
    );
    expect(unavailable.status).toBe(503);
    expect(unavailable.headers.get("cache-control")).toBe("no-store");
    expect(unavailable.body).toStrictEqual({
      error: {
        code: "PROVIDER_UNAVAILABLE",
        message: "Authentication provider is temporarily unavailable",
      },
    });
    expect(context.mocks.clerk.sessions.getSession).toHaveBeenCalledTimes(3);

    context.mocks.clerk.sessions.getSession.mockReset();
    context.mocks.clerk.sessions.getSession.mockRejectedValue(
      new ClerkTransportTestError(404, []),
    );
    const missing = await accept(
      push().register({ headers, body: binding(installationId, 1) }),
      [401],
    );
    expect(missing.body.error.code).toBe("UNAUTHORIZED");
  });

  it("ios-push-registrations-004 skips background badge sync without detached failure or disabling registration when Clerk is unavailable", async () => {
    settleRetryDelaysImmediately();
    const apns = createApnsFixture(context);
    context.mocks.ably.publish.mockResolvedValue(undefined);
    const user = bdd.user();
    if (!user.orgId) {
      throw new Error("Expected a user with an organization");
    }
    const actor = { ...user, orgId: user.orgId };
    const thread = await chat.createThread(actor, {
      title: "Badge sync outage check",
      model: null,
    });
    const device = await registerIosPush(context, actor);

    context.mocks.clerk.sessions.getSession.mockReset();
    context.mocks.clerk.sessions.getSession.mockRejectedValue(
      new ClerkTransportTestError(502, []),
    );

    await chat.requestSetThreadArchived(actor, thread.id, true, [204]);
    await flushApiTasksForTest();
    expect(apns.requests).toHaveLength(0);
    expect(context.mocks.clerk.sessions.getSession).toHaveBeenCalledTimes(3);

    authenticateIosSession(context, actor.userId, actor.orgId);
    await chat.requestSetThreadArchived(actor, thread.id, false, [204]);
    await flushApiTasksForTest();
    expect(apns.requests).toHaveLength(1);
    expect(apns.requests[0]?.path).toBe(`/3/device/${device.deviceToken}`);
    expect(apns.requests[0]?.payload).toStrictEqual({ aps: { badge: 0 } });
  });

  it("ios-push-registrations-005 keeps sending badges after transport, provider and unverified failures until Apple rejects the device", async () => {
    const apns = createApnsFixture(context, "sandbox");
    const publications = captureAblyPublications(context);
    const user = bdd.user();
    if (!user.orgId) {
      throw new Error("Expected a user with an organization");
    }
    const actor = { ...user, orgId: user.orgId };
    const thread = await chat.createThread(actor, {
      title: "APNs registration recovery",
      model: null,
    });
    const device = await registerIosPush(context, actor, {
      environment: "sandbox",
    });
    apns.responses.push(
      { status: 0 },
      { status: 403, reason: "InvalidProviderToken" },
      { status: 410, reason: "Unregistered", responseId: randomUUID() },
      { status: 410, reason: "Unknown" },
      { status: 200 },
      { status: 400, reason: "BadDeviceToken" },
    );

    for (const archived of [true, false, true, false, true, false]) {
      await chat.requestSetThreadArchived(actor, thread.id, archived, [204]);
      await flushApiTasksForTest();
    }
    expect(apns.requests).toHaveLength(6);
    for (const request of apns.requests) {
      expect(request.origin).toBe("https://api.sandbox.push.apple.com");
      expect(request.path).toBe(`/3/device/${device.deviceToken}`);
      expect(request.payload).toStrictEqual({ aps: { badge: 0 } });
    }

    const beforeArchive = publications.length;
    await chat.requestSetThreadArchived(actor, thread.id, true, [204]);
    await flushApiTasksForTest();
    expect(apns.requests).toHaveLength(6);
    expect(publications.slice(beforeArchive)).toContainEqual({
      channel: `user-org:${actor.userId}:${actor.orgId}`,
      name: "threadListChanged",
    });
  });

  it("ios-push-registrations-006 shares one Apple authorization across concurrent badge deliveries and rotates it after expiry", async () => {
    const apns = createApnsFixture(context);
    context.mocks.ably.publish.mockResolvedValue(undefined);
    const user = bdd.user();
    if (!user.orgId) {
      throw new Error("Expected a user with an organization");
    }
    const actor = { ...user, orgId: user.orgId };
    const first = await chat.createThread(actor, {
      title: "First",
      model: null,
    });
    const second = await chat.createThread(actor, {
      title: "Second",
      model: null,
    });
    await registerIosPush(context, actor);

    const archiveBoth = async (archived: boolean) => {
      await Promise.all([
        chat.requestSetThreadArchived(actor, first.id, archived, [204]),
        chat.requestSetThreadArchived(actor, second.id, archived, [204]),
      ]);
      await flushApiTasksForTest();
    };

    const start = now();
    mockNow(start);
    await archiveBoth(true);
    mockNow(start + 10 * 60_000);
    apns.responses.push({ status: 429, reason: "TooManyProviderTokenUpdates" });
    await archiveBoth(false);
    mockNow(start + 51 * 60_000);
    await archiveBoth(true);

    const authorizations = apns.requests.map(({ headers }) => {
      return headers.authorization;
    });
    expect(authorizations).toHaveLength(6);
    for (const authorization of authorizations) {
      expect(authorization).toMatch(/^bearer .+/u);
    }
    expect(new Set(authorizations.slice(0, 4)).size).toBe(1);
    expect(new Set(authorizations.slice(4)).size).toBe(1);
    expect(new Set(authorizations).size).toBe(2);
  });
});
