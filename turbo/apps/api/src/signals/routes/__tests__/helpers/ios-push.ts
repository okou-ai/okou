import { generateKeyPairSync, randomUUID } from "node:crypto";
import { EventEmitter, once } from "node:events";
import { http, HttpResponse } from "msw";
import { onTestFinished } from "vitest";
import { iosPushRegistrationsContract } from "@okouai/api-contracts/contracts/ios-push-registrations";
import { iosNotificationsContract } from "@okouai/api-contracts/contracts/ios-notifications";
import { setupApp } from "../../../../__tests__/test-helpers";
import { accept, type TestContext } from "../../../../__tests__/test-context";
import { mockEnv } from "../../../../lib/env";
import { now } from "../../../../lib/time";
import { server as providerServer } from "../../../../mocks/server";
import { createDeferredPromise } from "../../../utils";
import { iosPushRegistrationsRoutes } from "../../ios-push-registrations";
import { iosNotificationsRoutes } from "../../ios-notifications";

export function authenticateIosSession(
  context: TestContext,
  userId: string,
  orgId: string,
  sessionId = `sess_${userId}`,
) {
  context.mocks.clerk.authenticateRequest.mockResolvedValue({
    isAuthenticated: true,
    toAuth: () => {
      return { userId, orgId, orgRole: "org:admin", sessionId };
    },
  });
  context.mocks.clerk.organizations.getOrganizationMembershipList.mockResolvedValue(
    { data: [{ publicUserData: { userId } }] },
  );
  context.mocks.clerk.sessions.getSession.mockResolvedValue({
    id: sessionId,
    userId,
    status: "active",
    expireAt: now() + 86_400_000,
  });
}

export async function registerIosPush(
  context: TestContext,
  actor: { userId: string; orgId: string },
  options: {
    installationId?: string;
    revision?: number;
    deviceToken?: string;
    environment?: "production" | "sandbox";
    supportsNotificationState?: boolean;
  } = {},
) {
  authenticateIosSession(context, actor.userId, actor.orgId);
  const binding = {
    installationId: options.installationId ?? randomUUID(),
    revision: options.revision ?? 1,
    deviceToken: options.deviceToken ?? "ab".repeat(32),
    environment: options.environment ?? "production",
  };
  await accept(
    setupApp({ context, routes: iosPushRegistrationsRoutes })(
      iosPushRegistrationsContract,
    ).register({
      headers: { authorization: "Bearer clerk-session" },
      body: binding,
    }),
    [200],
  );
  if (options.supportsNotificationState !== false) {
    await reconcileIosNotifications(context, actor, binding);
  }
  return binding;
}

export async function reconcileIosNotifications(
  context: TestContext,
  actor: { userId: string; orgId: string },
  binding: { installationId: string; revision: number },
  options: { badgeClearSequence?: number } = {},
) {
  authenticateIosSession(context, actor.userId, actor.orgId);
  return await accept(
    setupApp({ context, routes: iosNotificationsRoutes })(
      iosNotificationsContract,
    ).reconcile({
      headers: { authorization: "Bearer clerk-session" },
      body: {
        installationId: binding.installationId,
        registrationRevision: binding.revision,
        ...options,
        notifications: [],
      },
    }),
    [200],
  );
}

export function createApnsFixture(
  context: TestContext,
  environment: "production" | "sandbox" = "production",
) {
  const provider = createApnsProvider(context, environment);
  providerServer.use(provider.handler);
  return provider;
}

export function createApnsProvider(
  context: TestContext,
  environment: "production" | "sandbox" = "production",
) {
  const { privateKey, publicKey } = generateKeyPairSync("ec", {
    namedCurve: "prime256v1",
  });
  mockEnv(
    "APNS_PRIVATE_KEY_BASE64",
    Buffer.from(privateKey.export({ type: "pkcs8", format: "pem" })).toString(
      "base64",
    ),
  );
  mockEnv("APNS_SANDBOX_PRIVATE_KEY_BASE64", undefined);
  mockEnv("APNS_SANDBOX_KEY_ID", undefined);
  mockEnv("APNS_SANDBOX_TEAM_ID", undefined);
  // The stored provider token is keyed by key id, so each signing key has its own.
  const keyId = randomUUID().replaceAll("-", "").slice(0, 10).toUpperCase();
  mockEnv("APNS_KEY_ID", keyId);
  mockEnv("APNS_TEAM_ID", "TESTTEAM01");
  if (environment === "sandbox") {
    mockEnv("APNS_PRIVATE_KEY_BASE64", undefined);
    mockEnv("APNS_KEY_ID", undefined);
    mockEnv("APNS_TEAM_ID", undefined);
    mockEnv(
      "APNS_SANDBOX_PRIVATE_KEY_BASE64",
      Buffer.from(privateKey.export({ type: "pkcs8", format: "pem" })).toString(
        "base64",
      ),
    );
    mockEnv("APNS_SANDBOX_KEY_ID", keyId);
    mockEnv("APNS_SANDBOX_TEAM_ID", "TESTTEAM01");
  }
  const requests: {
    origin: string;
    path: string;
    headers: Record<string, string>;
    payload: unknown;
  }[] = [];
  const responses: {
    status: number;
    reason?: string;
    body?: string;
    location?: string;
    pause?: boolean;
    responseId?: string;
  }[] = [];
  const arrivals = new EventEmitter();
  const pendingReplies: (() => void)[] = [];
  const origin =
    environment === "production"
      ? "https://api.push.apple.com"
      : "https://api.sandbox.push.apple.com";
  const handler = http.post(
    `${origin}/3/device/:deviceToken`,
    async ({ request }) => {
      const url = new URL(request.url);
      requests.push({
        origin: url.origin,
        path: url.pathname,
        headers: Object.fromEntries(request.headers),
        payload: await request.json(),
      });
      const response = responses.shift() ?? { status: 200 };
      const released = response.pause
        ? createDeferredPromise<void>(context.signal)
        : undefined;
      if (released) {
        pendingReplies.push(() => {
          released.resolve();
        });
      }
      arrivals.emit("request");
      if (released) {
        await released.promise;
      }
      if (response.status === 0) {
        return HttpResponse.error();
      }
      return new HttpResponse(
        response.body ??
          (response.reason
            ? JSON.stringify({ reason: response.reason })
            : null),
        {
          status: response.status,
          headers: {
            ...(response.location ? { location: response.location } : {}),
            "apns-id":
              response.responseId ??
              request.headers.get("apns-id")?.toUpperCase() ??
              "",
          },
        },
      );
    },
  );
  onTestFinished(() => {
    for (const reply of pendingReplies.splice(0)) {
      reply();
    }
  });
  return {
    handler,
    requests,
    responses,
    keyId,
    publicKey,
    nextRequest: () => {
      return once(arrivals, "request");
    },
    reply: () => {
      const reply = pendingReplies.shift();
      if (!reply) {
        throw new Error("No paused APNs response");
      }
      reply();
    },
  };
}
