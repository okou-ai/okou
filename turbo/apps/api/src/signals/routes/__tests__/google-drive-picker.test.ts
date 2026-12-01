import { randomUUID } from "node:crypto";
import { googleDrivePickerContract } from "@okouai/api-contracts/contracts/google-drive-picker";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { beforeEach, expect, test } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockOptionalEnv } from "../../../lib/env";
import { googleDrivePickerRoutes } from "../google-drive-picker";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const mocks = createRouteMocks(context);
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const browserConfig = Object.freeze({
  clientId: "picker-test-client",
  appId: "123456789012",
  developerKey: "picker-test-browser-key",
});

function client() {
  return setupApp({ context, routes: googleDrivePickerRoutes })(
    googleDrivePickerContract,
  );
}

function session() {
  const actor = {
    userId: `user_${randomUUID()}`,
    orgId: `org_${randomUUID()}`,
  };
  mocks.clerk.session(actor.userId, actor.orgId, "org:member");
  return actor;
}

beforeEach(() => {
  mockOptionalEnv("GOOGLE_OAUTH_CLIENT_ID", browserConfig.clientId);
  mockOptionalEnv("GOOGLE_PICKER_APP_ID", browserConfig.appId);
  mockOptionalEnv("GOOGLE_PICKER_API_KEY", browserConfig.developerKey);
  mockOptionalEnv("GOOGLE_OAUTH_CLIENT_SECRET", "test-confidential-secret");
});

test("requires an authenticated organization session without caching denials", async () => {
  const anonymous = await accept(client().getConfig(), [401]);
  expect(anonymous.headers.get("cache-control")).toBe("no-store");
  mocks.clerk.session(`user_${randomUUID()}`, null);
  const noOrganization = await accept(client().getConfig({ headers }), [401]);
  expect(noOrganization.headers.get("cache-control")).toBe("no-store");
});

test("hides the default-off demo and honors saved enable and disable overrides", async () => {
  const actor = session();
  const hidden = await accept(client().getConfig({ headers }), [404]);
  expect(hidden.body).toStrictEqual({
    error: { code: "NOT_FOUND", message: "Not found" },
  });
  expect(hidden.headers.get("cache-control")).toBe("no-store");

  await updateFeatureSwitchesForUser(context, actor, {
    [FeatureSwitchKey.GoogleDrivePicker]: true,
  });
  const enabled = await accept(client().getConfig({ headers }), [200]);
  expect(enabled.body).toStrictEqual(browserConfig);
  expect(enabled.headers.get("cache-control")).toBe("no-store");

  await updateFeatureSwitchesForUser(context, actor, {
    [FeatureSwitchKey.GoogleDrivePicker]: false,
  });
  const disabled = await accept(client().getConfig({ headers }), [404]);
  expect(disabled.body).toStrictEqual(hidden.body);
});

test("keeps demo opt-in scoped to the session's user and organization", async () => {
  const actor = session();
  await updateFeatureSwitchesForUser(context, actor, {
    [FeatureSwitchKey.GoogleDrivePicker]: true,
  });
  await accept(client().getConfig({ headers }), [200]);

  mocks.clerk.session(`user_${randomUUID()}`, actor.orgId, "org:member");
  const peer = await accept(client().getConfig({ headers }), [404]);
  mocks.clerk.session(actor.userId, `org_${randomUUID()}`, "org:member");
  const otherOrganization = await accept(
    client().getConfig({ headers }),
    [404],
  );
  expect([peer.status, otherOrganization.status]).toStrictEqual([404, 404]);
});

test.each([
  "GOOGLE_OAUTH_CLIENT_ID",
  "GOOGLE_PICKER_APP_ID",
  "GOOGLE_PICKER_API_KEY",
])("reports unavailable configuration when %s is missing", async (name) => {
  const actor = session();
  await updateFeatureSwitchesForUser(context, actor, {
    [FeatureSwitchKey.GoogleDrivePicker]: true,
  });
  mockOptionalEnv(name, undefined);

  const missing = await accept(client().getConfig({ headers }), [503]);
  expect(missing.body).toStrictEqual({
    error: {
      code: "NOT_CONFIGURED",
      message: "Google Drive Picker is not configured",
    },
  });
  expect(missing.headers.get("cache-control")).toBe("no-store");

  await updateFeatureSwitchesForUser(context, actor, {
    [FeatureSwitchKey.GoogleDrivePicker]: false,
  });
  const hidden = await accept(client().getConfig({ headers }), [404]);
  expect(hidden.body).toStrictEqual({
    error: { code: "NOT_FOUND", message: "Not found" },
  });
});
