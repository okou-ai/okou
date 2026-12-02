import { randomUUID } from "node:crypto";

import { AUTH_REJECTION_HEADER } from "@okouai/api-contracts/contracts/client-headers";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import { platformRealtimeTokenContract } from "@okouai/api-contracts/contracts/realtime";

import { testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { featureSwitchesRoutes } from "../feature-switches";
import { realtimeTokenRoutes } from "../realtime-token";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const APP_ORIGIN = "https://app.okou.ai";

function client() {
  return setupApp({
    context,
    routes: [...realtimeTokenRoutes, ...featureSwitchesRoutes],
  });
}

test("a realtime token request with a Clerk-rejected session names Clerk's reason to the App", async () => {
  context.mocks.clerk.authenticateRequest.mockResolvedValue({
    isAuthenticated: false,
    reason: "token-expired",
  });

  const response = await client()(platformRealtimeTokenContract).create({
    headers: { authorization: "Bearer clerk-session" },
    extraHeaders: { origin: APP_ORIGIN },
    body: {},
  });

  expect(response.status).toBe(401);
  expect(response.headers.get(AUTH_REJECTION_HEADER)).toBe("token-expired");
  expect(
    response.headers.get("access-control-expose-headers")?.split(","),
  ).toContain(AUTH_REJECTION_HEADER);
});

test("a realtime token request without any credential is reported as missing credentials", async () => {
  const response = await client()(platformRealtimeTokenContract).create({
    headers: {},
    body: {},
  });

  expect(response.status).toBe(401);
  expect(response.headers.get(AUTH_REJECTION_HEADER)).toBe(
    "credentials-missing",
  );
});

test("a valid session without an active organization is distinguished from a rejected credential", async () => {
  createRouteMocks(context).clerk.session(`user_${randomUUID()}`, null);

  const response = await client()(featureSwitchesContract).get({
    headers: { authorization: "Bearer clerk-session" },
  });

  expect(response.status).toBe(401);
  expect(response.headers.get(AUTH_REJECTION_HEADER)).toBe(
    "organization-missing",
  );
});
