import { randomUUID } from "node:crypto";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import { googleDrivePickerContract } from "@okouai/api-contracts/contracts/google-drive-picker";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { beforeEach, expect, test } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockOptionalEnv } from "../../../lib/env";
import { featureSwitchesRoutes } from "../feature-switches";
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

test("pf-317 clears Picker access when the enabled member loses their organization session", async () => {
  const actor = session();
  await updateFeatureSwitchesForUser(context, actor, {
    [FeatureSwitchKey.GoogleDrivePicker]: true,
  });
  const picker = client();
  const signedIn = await accept(picker.getConfig({ headers }), [200]);
  expect(signedIn.body).toStrictEqual(browserConfig);

  mocks.clerk.session(actor.userId, null);
  const noOrganization = await accept(picker.getConfig({ headers }), [401]);
  const anonymous = await accept(picker.getConfig(), [401]);
  for (const denial of [noOrganization, anonymous]) {
    expect(denial.headers.get("cache-control")).toBe("no-store");
    expect(JSON.stringify(denial.body)).not.toContain(
      browserConfig.developerKey,
    );
  }

  mocks.clerk.session(actor.userId, actor.orgId, "org:member");
  const signedInAgain = await accept(picker.getConfig({ headers }), [200]);
  expect(signedInAgain.body).toStrictEqual(signedIn.body);
});

test("pf-318 keeps the saved Picker preference and the browser configuration in sync", async () => {
  const actor = session();
  const picker = client();
  const preferences = setupApp({ context, routes: featureSwitchesRoutes })(
    featureSwitchesContract,
  );
  const hidden = await accept(picker.getConfig({ headers }), [404]);
  expect(hidden.body).toStrictEqual({
    error: { code: "NOT_FOUND", message: "Not found" },
  });
  expect(hidden.headers.get("cache-control")).toBe("no-store");

  for (const enabled of [true, false]) {
    await updateFeatureSwitchesForUser(context, actor, {
      [FeatureSwitchKey.GoogleDrivePicker]: enabled,
    });
    const saved = await accept(preferences.get({ headers }), [200]);
    expect(saved.body.switches[FeatureSwitchKey.GoogleDrivePicker]).toBe(
      enabled,
    );
    expect(
      saved.body.effectiveSwitches[FeatureSwitchKey.GoogleDrivePicker],
    ).toBe(enabled);
    const config = await accept(picker.getConfig({ headers }), [
      enabled ? 200 : 404,
    ]);
    expect(config.body).toStrictEqual(enabled ? browserConfig : hidden.body);
    expect(config.headers.get("cache-control")).toBe("no-store");
  }

  await accept(preferences.delete({ headers }), [200]);
  const reset = await accept(preferences.get({ headers }), [200]);
  expect(reset.body.switches).not.toHaveProperty(
    FeatureSwitchKey.GoogleDrivePicker,
  );
  expect(reset.body.effectiveSwitches).toMatchObject({
    [FeatureSwitchKey.GoogleDrivePicker]: false,
  });
  expect(
    (await accept(picker.getConfig({ headers }), [404])).body,
  ).toStrictEqual(hidden.body);
});

test("pf-319 keeps independent Picker settings for a peer and for a second organization", async () => {
  const owner = session();
  const peer = { userId: `user_${randomUUID()}`, orgId: owner.orgId };
  const other = { userId: owner.userId, orgId: `org_${randomUUID()}` };
  await updateFeatureSwitchesForUser(context, owner, {
    [FeatureSwitchKey.GoogleDrivePicker]: true,
  });
  const picker = client();
  expect(
    (await accept(picker.getConfig({ headers }), [200])).body,
  ).toStrictEqual(browserConfig);

  for (const actor of [peer, other]) {
    mocks.clerk.session(actor.userId, actor.orgId, "org:member");
    await accept(picker.getConfig({ headers }), [404]);
  }
  await updateFeatureSwitchesForUser(context, other, {
    [FeatureSwitchKey.GoogleDrivePicker]: false,
  });
  await updateFeatureSwitchesForUser(context, peer, {
    [FeatureSwitchKey.GoogleDrivePicker]: true,
  });
  expect(
    (await accept(picker.getConfig({ headers }), [200])).body,
  ).toStrictEqual(browserConfig);

  mocks.clerk.session(owner.userId, owner.orgId, "org:member");
  expect(
    (await accept(picker.getConfig({ headers }), [200])).body,
  ).toStrictEqual(browserConfig);
  mocks.clerk.session(other.userId, other.orgId, "org:member");
  const configInOtherOrganization = await accept(
    picker.getConfig({ headers }),
    [404],
  );
  expect(configInOtherOrganization.body).toStrictEqual({
    error: { code: "NOT_FOUND", message: "Not found" },
  });
});

test.each([
  ["GOOGLE_OAUTH_CLIENT_ID", browserConfig.clientId],
  ["GOOGLE_PICKER_APP_ID", browserConfig.appId],
  ["GOOGLE_PICKER_API_KEY", browserConfig.developerKey],
] as const)(
  "pf-320 recovers Picker config on the same session after %s is restored",
  async (name, value) => {
    const actor = session();
    await updateFeatureSwitchesForUser(context, actor, {
      [FeatureSwitchKey.GoogleDrivePicker]: true,
    });
    const picker = client();
    mockOptionalEnv(name, undefined);

    const missing = await accept(picker.getConfig({ headers }), [503]);
    expect(missing.body).toStrictEqual({
      error: {
        code: "NOT_CONFIGURED",
        message: "Google Drive Picker is not configured",
      },
    });
    expect(missing.headers.get("cache-control")).toBe("no-store");

    mockOptionalEnv(name, value);
    const restored = await accept(picker.getConfig({ headers }), [200]);
    expect(restored.body).toStrictEqual(browserConfig);
    expect(restored.headers.get("cache-control")).toBe("no-store");

    await updateFeatureSwitchesForUser(context, actor, {
      [FeatureSwitchKey.GoogleDrivePicker]: false,
    });
    mockOptionalEnv(name, undefined);
    const hidden = await accept(picker.getConfig({ headers }), [404]);
    expect(hidden.body).toStrictEqual({
      error: { code: "NOT_FOUND", message: "Not found" },
    });
    expect(hidden.headers.get("cache-control")).toBe("no-store");
  },
);
