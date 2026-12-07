import { randomUUID } from "node:crypto";
import { iosLiveActivitiesContract } from "@okouai/api-contracts/contracts/ios-live-activities";
import { iosPushRegistrationsContract } from "@okouai/api-contracts/contracts/ios-push-registrations";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { describe, expect, it } from "vitest";
import { setupApp, setupRawAppRequest } from "../../../__tests__/test-helpers";
import { accept, testContext } from "../../../__tests__/test-context";
import { TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { iosLiveActivitiesRoutes } from "../ios-live-activities";
import { iosPushRegistrationsRoutes } from "../ios-push-registrations";
import { createBddApi } from "./helpers/api-bdd";
import { createAuthDeviceSupportApi } from "./helpers/api-bdd-auth-device-support";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { ClerkTransportTestError } from "./helpers/clerk-transport-error";
import {
  authenticateIosSession,
  createApnsFixture,
  registerIosPush,
} from "./helpers/ios-push";
import { publicRunOwner } from "./helpers/public-run-owner";

const context = testContext();
const bdd = createBddApi(context);
const chat = createChatFilesBddApi(context);
const deviceSupport = createAuthDeviceSupportApi(context);
const runs = createRunsApi(context);
const callbacks = createWebhookCallbackApi(context);
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const push = () => {
  return setupApp({ context, routes: iosPushRegistrationsRoutes })(
    iosPushRegistrationsContract,
  );
};
const liveActivities = () => {
  return setupApp({ context, routes: iosLiveActivitiesRoutes })(
    iosLiveActivitiesContract,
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
    expect(context.mocks.sentry.captureException).not.toHaveBeenCalled();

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
    const apns = await createApnsFixture(context);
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
    await flushWaitUntilForTest();
    expect(apns.requests).toHaveLength(0);
    expect(context.mocks.clerk.sessions.getSession).toHaveBeenCalledTimes(3);

    authenticateIosSession(context, actor.userId, actor.orgId);
    await chat.requestSetThreadArchived(actor, thread.id, false, [204]);
    await flushWaitUntilForTest();
    expect(apns.requests).toHaveLength(1);
    expect(apns.requests[0]?.headers[":path"]).toBe(
      `/3/device/${device.deviceToken}`,
    );
    expect(apns.requests[0]?.payload).toStrictEqual({ aps: { badge: 0 } });
  });

  it(
    "ios-push-registrations-005 releases claimed Live Activity end state without retiring the activity when Clerk session verification is unavailable",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      settleRetryDelaysImmediately();
      bdd.acceptStorageWrites();
      runs.acceptStorageDownloads();
      runs.acceptTelemetryIngest();
      context.mocks.ably.publish.mockResolvedValue(undefined);
      await runs.configureRunnerGroup();

      const apns = await createApnsFixture(context);
      const user = bdd.user();
      if (!user.orgId) {
        throw new Error("Expected a user with an organization");
      }
      const actor = { ...user, orgId: user.orgId };
      const owner = publicRunOwner(context, actor, {
        continueAcceptedOperations: true,
      });
      await owner.run(async () => {
        await runs.grantProEntitlement(actor);
        await runs.ensurePersonalSubscriptionModel(actor);
        await deviceSupport.updateFeatureSwitches(actor, {
          [FeatureSwitchKey.IosLiveActivities]: true,
        });
      });

      const device = await registerIosPush(context, actor);
      const sent = await owner.run(() => {
        return chat.sendAndLaunch(actor, {
          prompt: "Check Live Activity Clerk outage",
        });
      });
      const execution = await owner.run(async () => {
        const input = await runs.executionInput(sent.runId);
        owner.rememberExecution(sent.runId, input.sandboxToken);
        return input;
      });

      const activityBody = {
        installationId: device.installationId,
        activityId: randomUUID(),
        pushToken: "cd".repeat(32),
        environment: "production" as const,
        threadIds: [sent.threadId],
      };
      authenticateIosSession(context, actor.userId, actor.orgId);
      await accept(
        liveActivities().register({ headers, body: activityBody }),
        [200],
      );
      await flushWaitUntilForTest();

      const liveActivityRequests = () => {
        return apns.requests.filter((request) => {
          return request.headers["apns-push-type"] === "liveactivity";
        });
      };
      expect(liveActivityRequests()).toHaveLength(1);
      expect(liveActivityRequests()[0]?.payload).toMatchObject({
        aps: { event: "update" },
      });

      context.mocks.clerk.sessions.getSession.mockReset();
      context.mocks.clerk.sessions.getSession.mockRejectedValue(
        new ClerkTransportTestError(502, []),
      );
      await owner.run(async () => {
        await callbacks.requestAgentComplete(
          {
            runId: sent.runId,
            exitCode: 0,
            completion: {
              cliAgentType: execution.cliAgentType ?? "claude-code",
              cliAgentSessionId: execution.piSessionId ?? sent.threadId,
              cliAgentSessionHistoryDisposition: "native_only",
            },
          },
          { authorization: `Bearer ${execution.sandboxToken}` },
          [200],
        );
        await flushWaitUntilForTest();
      });

      expect(apns.requests).toHaveLength(1);

      authenticateIosSession(context, actor.userId, actor.orgId);
      await accept(
        liveActivities().register({ headers, body: activityBody }),
        [200],
      );
      await flushWaitUntilForTest();

      expect(liveActivityRequests()).toHaveLength(2);
      expect(liveActivityRequests()[1]?.payload).toMatchObject({
        aps: { event: "end" },
      });
    },
  );
});
