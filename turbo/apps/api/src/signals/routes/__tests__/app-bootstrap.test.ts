import { randomUUID } from "node:crypto";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitchesRoutes } from "../feature-switches";
import { appBootstrapContract } from "@okouai/api-contracts/contracts/app-bootstrap";
import { onboardingCompleteContract } from "@okouai/api-contracts/contracts/onboarding";
import { orgContract } from "@okouai/api-contracts/contracts/org-routes";
import { userPreferencesContract } from "@okouai/api-contracts/contracts/user-preferences";
import { createStore } from "ccstate";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { appBootstrapRoutes } from "../app-bootstrap";
import { onboardingCompleteRoutes } from "../onboarding-complete";
import { orgReadRoutes } from "../org-read";
import { userPreferencesRoutes } from "../user-preferences";
import { purchaseUsagePacks } from "./helpers/public-usage-pack-checkout";
import { seedOrgMembership$ } from "./helpers/org-membership";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const app = setupApp({
  context,
  routes: [
    ...featureSwitchesRoutes,
    ...appBootstrapRoutes,
    ...onboardingCompleteRoutes,
    ...orgReadRoutes,
    ...userPreferencesRoutes,
  ],
});
const headers = Object.freeze({ authorization: "Bearer clerk-session" });

test("requires a signed-in workspace for private bootstrap data", async () => {
  const response = await app(appBootstrapContract).get({ headers: {} });
  expect(response.status).toBe(401);
});

test("delivers onboarding before the org cache fills and keeps uninitialized preferences local to the member", async () => {
  const userId = `user_${randomUUID()}`;
  const orgId = `org_${randomUUID()}`;
  await createStore().set(
    seedOrgMembership$,
    { orgId, userId, name: "First workspace", role: "admin" },
    context.signal,
  );
  const mocks = createRouteMocks(context);
  mocks.clerk.session(userId, orgId, "org:admin");
  const first = await accept(app(appBootstrapContract).get({ headers }), [200]);
  expect(first.headers.get("cache-control")).toBe("private, no-store");
  expect(first.body).toMatchObject({
    org: null,
    onboarding: {
      hasOrg: true,
      isAdmin: true,
      onboardingComplete: false,
      needsOnboarding: true,
    },
    preferences: {
      status: 409,
      body: { error: { code: "USER_PREFERENCES_UNINITIALIZED" } },
    },
    featureGuide: { edition: null },
  });
  const org = await accept(app(orgContract).get({ headers }), [200]);
  const initialized = await accept(
    app(userPreferencesContract).initialize({
      headers,
      body: { timezone: "Asia/Tokyo", locale: "ja-JP" },
    }),
    [200],
  );
  const next = await accept(app(appBootstrapContract).get({ headers }), [200]);
  expect(next.body.org).toStrictEqual(org.body);
  expect(next.body.preferences).toStrictEqual({
    status: 200,
    body: initialized.body,
  });

  mocks.clerk.session(`user_${randomUUID()}`, orgId, "org:member");
  const member = await accept(
    app(appBootstrapContract).get({ headers }),
    [200],
  );
  expect(member.body).toMatchObject({
    org: { id: orgId, role: "member" },
    onboarding: { isAdmin: false, needsOnboarding: true },
    preferences: { status: 409 },
  });
});

test("an admin stays onboarded when computer access has no time limit", async () => {
  createRouteMocks(context).clerk.session(
    `user_${randomUUID()}`,
    `org_${randomUUID()}`,
    "org:admin",
  );
  await accept(
    app(onboardingCompleteContract).complete({ headers, body: {} }),
    [200],
  );
  const next = await accept(app(appBootstrapContract).get({ headers }), [200]);
  expect(next.body.onboarding).toMatchObject({
    isAdmin: true,
    onboardingComplete: true,
    needsOnboarding: false,
  });
});

test("bootstrap reflects the Team security settings saved by an admin", async () => {
  const actor = {
    userId: `user_${randomUUID()}`,
    orgId: `org_${randomUUID()}`,
  };
  await purchaseUsagePacks(
    context,
    actor,
    [{ userId: actor.userId, usd: 20 }],
    { tier: "team" },
  );
  const org = app(orgContract);
  const before = await accept(org.get({ headers }), [200]);
  expect(before.body).toMatchObject({
    tier: "team",
    requireReverification: false,
    computerAccessLimit: "always",
  });
  await accept(
    org.setComputerAccessLimit({ headers, body: { limit: "30d" } }),
    [204],
  );
  await accept(
    app(featureSwitchesContract).update({
      headers,
      body: { switches: { [FeatureSwitchKey.ComputerAccessLimit]: false } },
    }),
    [200],
  );
  await accept(
    org.setComputerAccessLimit({ headers, body: { limit: "always" } }),
    [403],
  );
  await accept(
    org.setReverification({ headers, body: { enabled: true } }),
    [200],
  );
  const response = await accept(
    app(appBootstrapContract).get({ headers }),
    [200],
  );
  expect(response.body.org).toStrictEqual({
    ...before.body,
    computerAccessLimit: "30d",
    requireReverification: true,
  });
});
