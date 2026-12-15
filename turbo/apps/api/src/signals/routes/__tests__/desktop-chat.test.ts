import { randomUUID } from "node:crypto";
import {
  CLIENT_TYPE_DESKTOP,
  CLIENT_TYPE_HEADER,
} from "@okouai/api-contracts/contracts/client-headers";
import { desktopChatContract } from "@okouai/api-contracts/contracts/desktop-chat";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { expect, test } from "vitest";
import { setupApp } from "../../../__tests__/test-helpers";
import { accept, testContext } from "../../../__tests__/test-context";
import { now } from "../../../lib/time";
import { desktopChatRoutes } from "../desktop-chat";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";

const context = testContext();

async function signIn(enabled: boolean, azp?: string) {
  const userId = `user_${randomUUID()}`;
  const orgId = `org_${randomUUID()}`;
  const sessionId = `sess_${randomUUID()}`;
  await updateFeatureSwitchesForUser(
    context,
    { userId, orgId },
    {
      [FeatureSwitchKey.DesktopWebChat]: enabled,
    },
  );
  const clerk = context.mocks.clerk;
  clerk.authenticateRequest.mockResolvedValue({
    isAuthenticated: true,
    toAuth: () => {
      return {
        userId,
        orgId,
        orgRole: "org:member",
        sessionId,
        sessionClaims: { azp },
      };
    },
  });
  clerk.sessions.getSession.mockResolvedValue({
    id: sessionId,
    userId,
    status: "active",
    expireAt: now() + 60_000,
    lastActiveOrganizationId: orgId,
  });
  clerk.organizations.getOrganizationMembershipList.mockResolvedValue({
    data: [{ publicUserData: { userId } }],
  });
  clerk.signInTokens.createSignInToken.mockImplementation((input) => {
    if (
      input &&
      typeof input === "object" &&
      "userId" in input &&
      input.userId === userId &&
      "orgId" in input &&
      input.orgId === orgId &&
      "expiresInSeconds" in input &&
      input.expiresInSeconds === 60
    ) {
      return Promise.resolve({ token: "single-use" });
    }
    throw new Error("Unexpected scope");
  });
}
function requestTicket() {
  const client = setupApp({ context, routes: desktopChatRoutes })(
    desktopChatContract,
  );
  return client.ticket({
    headers: { authorization: "Bearer clerk-session" },
    extraHeaders: { [CLIENT_TYPE_HEADER]: CLIENT_TYPE_DESKTOP },
  });
}

test("issues a short-lived workspace ticket once and throttles an immediate retry", async () => {
  await signIn(true);
  const response = await accept(requestTicket(), [200]);
  expect(response.body).toStrictEqual({ ticket: "single-use" });
  expect(response.headers.get("cache-control")).toContain("no-store");
  await accept(requestTicket(), [429]);
});
test("keeps the original Desktop experience when disabled", async () => {
  await signIn(false);
  expect((await accept(requestTicket(), [403])).body.error.code).toBe(
    "FORBIDDEN",
  );
});
test("rejects a browser session even if it sends Desktop headers", async () => {
  await signIn(true, "https://app.okou.ai");
  expect((await accept(requestTicket(), [403])).body.error.code).toBe(
    "FORBIDDEN",
  );
});
test("rejects a session that lost its workspace membership", async () => {
  await signIn(true);
  context.mocks.clerk.organizations.getOrganizationMembershipList.mockResolvedValue(
    { data: [] },
  );
  expect((await accept(requestTicket(), [403])).body.error.code).toBe(
    "FORBIDDEN",
  );
});
