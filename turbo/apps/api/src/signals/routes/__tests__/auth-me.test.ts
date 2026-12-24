import { randomUUID } from "node:crypto";
import { authContract } from "@okouai/api-contracts/contracts/auth";
import { SESSION_TOKEN_EXPIRED_HEADER } from "@okouai/api-contracts/contracts/client-headers";
import { exportSPKI, generateKeyPair, SignJWT } from "jose";
import { expect, test, vi } from "vitest";
import { env } from "../../../lib/env";
import { now } from "../../../lib/time";
import { setupApp, setupRawAppRequest } from "../../../__tests__/test-helpers";
import { accept, testContext } from "../../../__tests__/test-context";
import { authMeRoutes } from "../auth-me";
import { createBddApi } from "./helpers/api-bdd";
import { createAuthOrgBddApi } from "./helpers/api-bdd-auth-org";
import { mockClerkMembership } from "./helpers/api-bdd-clerk";
import { ClerkTransportTestError } from "./helpers/clerk-transport-error";
import { mockClerkUsers } from "./helpers/clerk-users";

const context = testContext();
const bdd = createBddApi(context);
const authOrg = createAuthOrgBddApi(context);
const app = setupApp({ context, routes: authMeRoutes });
const rawAuthMe = setupRawAppRequest({ context, routes: authMeRoutes });
const headers = Object.freeze({ authorization: "Bearer clerk-session" });

function settleRetryDelaysImmediately() {
  context.mocks.signalTimers.delay.mockImplementation((_ms, options) => {
    options?.signal?.throwIfAborted();
    return Promise.resolve();
  });
}

function terminatedTransportError() {
  return new ClerkTransportTestError(undefined, [
    { code: "unexpected_error", message: "terminated" },
  ]);
}

function signIn(userId: string, orgId: string, sessionId?: string) {
  context.mocks.clerk.authenticateRequest.mockResolvedValue({
    isAuthenticated: true,
    toAuth: () => {
      return { userId, orgId, orgRole: "org:admin", sessionId };
    },
  });
}

function profile(userId: string, primary: string, secondary: string) {
  return {
    id: userId,
    emailAddresses: [
      { id: "email_secondary", emailAddress: secondary },
      { id: "email_primary", emailAddress: primary },
    ],
    primaryEmailAddressId: "email_primary",
    firstName: "Ada",
    lastName: "Lovelace",
    imageUrl: null,
  };
}

test("an expired session verified by Clerk reaches the browser as a marked 401", async () => {
  // Exercise the installed SDK's actual reason, including its refresh suffix.
  const { createClerkClient } =
    await vi.importActual<typeof import("@clerk/backend")>("@clerk/backend");
  const { publicKey, privateKey } = await generateKeyPair("RS256");
  const clerk = createClerkClient({
    secretKey: env("CLERK_SECRET_KEY"),
    publishableKey: `pk_test_${Buffer.from("clerk.example.test$").toString("base64")}`,
    jwtKey: await exportSPKI(publicKey),
    telemetry: { disabled: true },
  });
  const issued = Math.floor(now() / 1000) - 73;
  const token = await new SignJWT({
    sid: "sess_local",
    azp: "https://app.okou.ai",
  })
    .setProtectedHeader({ alg: "RS256", kid: "local", typ: "JWT" })
    .setIssuer("https://clerk.example.test")
    .setSubject("user_local")
    .setIssuedAt(issued)
    .setNotBefore(issued)
    .setExpirationTime(issued + 60)
    .sign(privateKey);
  context.mocks.clerk.authenticateRequest.mockImplementationOnce((...args) => {
    return Reflect.apply(clerk.authenticateRequest, clerk, args);
  });
  const response = await rawAuthMe(authContract.me.path, {
    method: "GET",
    headers: {
      origin: "https://app.okou.ai",
      authorization: `Bearer ${token}`,
    },
  });
  expect(response.status).toBe(401);
  expect(response.headers.get(SESSION_TOKEN_EXPIRED_HEADER)).toBe("1");
  expect(response.headers.get("cache-control")).toBe("no-store");
  expect(response.headers.get("access-control-expose-headers")).toContain(
    SESSION_TOKEN_EXPIRED_HEADER,
  );
  expect(response.body).toStrictEqual({
    error: { code: "UNAUTHORIZED", message: "Not authenticated" },
  });
});

test.each([
  ["session-token-expired-refresh-null", true, "1"],
  ["token-expired", true, "1"],
  ["session-token-expired", true, "1"],
  ["session-token-nbf", true, null],
  ["token-invalid-signature", true, null],
  ["session-token-expired-refresh-null", false, null],
] as const)(
  "auth-me exposes only an expired session bearer to the App (%s, bearer %s)",
  async (reason, bearer, expected) => {
    context.mocks.clerk.authenticateRequest.mockResolvedValue({
      isAuthenticated: false,
      reason,
    });
    const response = await rawAuthMe(authContract.me.path, {
      method: "GET",
      headers: {
        origin: "https://app.okou.ai",
        cookie: "__session=test-cookie",
        ...(bearer ? headers : {}),
      },
    });
    expect(response.status).toBe(401);
    expect(response.headers.get(SESSION_TOKEN_EXPIRED_HEADER)).toBe(expected);
    expect(context.mocks.clerk.authenticateRequest).toHaveBeenCalledTimes(1);
    expect(context.mocks.clerk.users.getUser).not.toHaveBeenCalled();
  },
);

test("auth-me-001 returns the user, workspace and primary email", async () => {
  const userId = `user_${randomUUID()}`;
  const orgId = `org_${randomUUID()}`;
  signIn(userId, orgId);
  mockClerkUsers(context, [
    profile(userId, "primary@example.com", "secondary@example.com"),
  ]);

  const response = await accept(app(authContract).me({ headers }), [200]);

  expect(response.body).toStrictEqual({
    userId,
    orgId,
    email: "primary@example.com",
  });
  expect(context.mocks.clerk.users.getUser).toHaveBeenCalledTimes(1);
  expect(context.mocks.clerk.users.getUser.mock.calls[0]?.[0]).toBe(userId);
});

test("auth-me-002 returns the verified session on fresh and repeated reads", async () => {
  const userId = `user_${randomUUID()}`;
  const orgId = `org_${randomUUID()}`;
  const sessionId = `sess_${randomUUID()}`;
  signIn(userId, orgId, sessionId);
  mockClerkUsers(context, [
    profile(userId, "owner@example.com", "other@example.com"),
  ]);
  const expected = { userId, orgId, email: "owner@example.com", sessionId };

  const first = await accept(app(authContract).me({ headers }), [200]);
  const second = await accept(app(authContract).me({ headers }), [200]);

  expect(first.body).toStrictEqual(expected);
  expect(second.body).toStrictEqual(expected);
  expect(context.mocks.clerk.users.getUser).toHaveBeenCalledTimes(1);
});

test.each([
  new SyntaxError("Unexpected end of data"),
  new TypeError("fetch failed"),
  new ClerkTransportTestError(503),
])(
  "keeps unrelated Clerk verification failures visible as server errors ($name)",
  async (error) => {
    context.mocks.clerk.authenticateRequest.mockRejectedValueOnce(error);

    const response = await app(authContract).me({
      extraHeaders: { cookie: "__session=clerk-session" },
    });
    expect(response.status).toBe(500);
  },
);

test("auth-me-003 retries terminated Clerk transport reads and maps exhausted post-auth reads to 503", async () => {
  settleRetryDelaysImmediately();

  const recoveredUserId = `user_${randomUUID()}`;
  const recoveredOrgId = `org_${randomUUID()}`;
  signIn(recoveredUserId, recoveredOrgId);
  mockClerkUsers(context, [
    profile(recoveredUserId, "recovered@example.com", "alt@example.com"),
  ]);
  context.mocks.clerk.users.getUser.mockRejectedValueOnce(
    terminatedTransportError(),
  );

  const recovered = await accept(app(authContract).me({ headers }), [200]);
  expect(recovered.body).toStrictEqual({
    userId: recoveredUserId,
    orgId: recoveredOrgId,
    email: "recovered@example.com",
  });
  expect(context.mocks.clerk.users.getUser).toHaveBeenCalledTimes(2);

  const unavailableUserId = `user_${randomUUID()}`;
  const unavailableOrgId = `org_${randomUUID()}`;
  signIn(unavailableUserId, unavailableOrgId);
  context.mocks.clerk.users.getUser.mockReset();
  context.mocks.clerk.users.getUser.mockRejectedValue(
    terminatedTransportError(),
  );

  const unavailable = await rawAuthMe(authContract.me.path, {
    method: "GET",
    headers,
  });
  expect(unavailable.status).toBe(503);
  expect(unavailable.headers.get("cache-control")).toBe("no-store");
  expect(unavailable.body).toStrictEqual({
    error: {
      code: "PROVIDER_UNAVAILABLE",
      message: "Authentication provider is temporarily unavailable",
    },
  });
  expect(context.mocks.clerk.users.getUser).toHaveBeenCalledTimes(3);
});

test("auth-me-004 retries terminated Clerk membership reads during PAT auth and returns 503 when exhausted", async () => {
  settleRetryDelaysImmediately();

  const recoveredActor = bdd.user();
  const recoveredToken = await authOrg.createCliToken(recoveredActor);
  mockClerkMembership(context, recoveredActor, "org:admin");
  context.mocks.clerk.users.getOrganizationMembershipList.mockRejectedValueOnce(
    terminatedTransportError(),
  );
  mockClerkUsers(context, [
    profile(recoveredActor.userId, recoveredActor.email, "other@example.com"),
  ]);

  const recovered = await accept(
    app(authContract).me({
      headers: { authorization: `Bearer ${recoveredToken.token}` },
    }),
    [200],
  );
  expect(recovered.body).toStrictEqual({
    userId: recoveredActor.userId,
    orgId: recoveredActor.orgId ?? null,
    email: recoveredActor.email,
  });
  expect(
    context.mocks.clerk.users.getOrganizationMembershipList,
  ).toHaveBeenCalledTimes(2);

  const unavailableActor = bdd.user();
  const unavailableToken = await authOrg.createCliToken(unavailableActor);
  context.mocks.clerk.users.getOrganizationMembershipList.mockReset();
  context.mocks.clerk.users.getOrganizationMembershipList.mockRejectedValue(
    terminatedTransportError(),
  );

  const unavailable = await rawAuthMe(authContract.me.path, {
    method: "GET",
    headers: { authorization: `Bearer ${unavailableToken.token}` },
  });
  expect(unavailable.status).toBe(503);
  expect(unavailable.headers.get("cache-control")).toBe("no-store");
  expect(unavailable.body).toStrictEqual({
    error: {
      code: "PROVIDER_UNAVAILABLE",
      message: "Authentication provider is temporarily unavailable",
    },
  });
  expect(
    context.mocks.clerk.users.getOrganizationMembershipList,
  ).toHaveBeenCalledTimes(3);
});
