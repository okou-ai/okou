import { randomUUID } from "node:crypto";

import {
  USER_PREFERENCES_UNINITIALIZED,
  userPreferencesContract,
} from "@okouai/api-contracts/contracts/user-preferences";
import { DEFAULT_USER_TIMEZONE } from "@okouai/core/timezone";
import { expect, test } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { userPreferencesRoutes } from "../user-preferences";
import { createBddApi } from "./helpers/api-bdd";
import { createAuthDeviceApiActions } from "./helpers/api-bdd-auth-device";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const mocks = createRouteMocks(context);

function headers() {
  return { authorization: "Bearer clerk-session" };
}

function client() {
  return setupApp({ context, routes: userPreferencesRoutes })(
    userPreferencesContract,
  );
}

function newMember() {
  const member = {
    userId: `user_${randomUUID()}`,
    orgId: `org_${randomUUID()}`,
  };
  mocks.clerk.session(member.userId, member.orgId);
  return member;
}

test("get requires initialization and post returns the saved preferences", async () => {
  newMember();

  const before = await accept(client().get({ headers: headers() }), [409]);
  expect(before.body.error.code).toBe(USER_PREFERENCES_UNINITIALIZED);

  const initialized = await accept(
    client().initialize({
      headers: headers(),
      body: { timezone: "Asia/Tokyo", locale: "ja-JP" },
    }),
    [200],
  );
  expect(initialized.body.timezone).toBe("Asia/Tokyo");
  expect(initialized.body.locale).toBe("ja-JP");

  const after = await accept(client().get({ headers: headers() }), [200]);
  expect(after.body).toStrictEqual(initialized.body);

  const repeated = await accept(
    client().initialize({
      headers: headers(),
      body: { timezone: "America/Los_Angeles", locale: "en-US" },
    }),
    [200],
  );
  expect(repeated.body.timezone).toBe("Asia/Tokyo");
  expect(repeated.body.locale).toBe("ja-JP");
});

test("initialization fills only a missing locale", async () => {
  newMember();
  await accept(
    client().update({
      headers: headers(),
      body: { timezone: "Asia/Tokyo" },
    }),
    [200],
  );
  await accept(client().get({ headers: headers() }), [409]);

  const initialized = await accept(
    client().initialize({
      headers: headers(),
      body: { timezone: "America/Los_Angeles", locale: "fr-FR" },
    }),
    [200],
  );
  expect(initialized.body.timezone).toBe("Asia/Tokyo");
  expect(initialized.body.locale).toBe("fr-FR");
});

test("initialization fills only a missing timezone", async () => {
  newMember();
  await accept(
    client().update({ headers: headers(), body: { locale: "de-DE" } }),
    [200],
  );
  await accept(client().get({ headers: headers() }), [409]);

  const initialized = await accept(
    client().initialize({
      headers: headers(),
      body: { timezone: "Asia/Tokyo", locale: "fr-FR" },
    }),
    [200],
  );
  expect(initialized.body.timezone).toBe("Asia/Tokyo");
  expect(initialized.body.locale).toBe("de-DE");
});

test("initialization uses Pacific Time and English when no hints are provided", async () => {
  newMember();

  const initialized = await accept(
    client().initialize({ headers: headers(), body: { locale: "en-US" } }),
    [200],
  );
  expect(initialized.body.timezone).toBe(DEFAULT_USER_TIMEZONE);
  expect(initialized.body.locale).toBe("en-US");
  const persisted = await accept(client().get({ headers: headers() }), [200]);
  expect(persisted.body).toStrictEqual(initialized.body);
});

test("for you covers persist per workspace member and can be reset", async () => {
  const userId = `user_${randomUUID()}`;
  const orgId = `org_${randomUUID()}`;
  mocks.clerk.session(userId, orgId);
  const initialized = await accept(
    client().initialize({
      headers: headers(),
      body: { timezone: "Asia/Shanghai", locale: "en-US" },
    }),
    [200],
  );
  expect(initialized.body.forYouCoverId).toBeNull();

  const saved = await accept(
    client().update({
      headers: headers(),
      body: { forYouCoverId: "cover-08" },
    }),
    [200],
  );
  expect(saved.body.forYouCoverId).toBe("cover-08");
  const persisted = await accept(client().get({ headers: headers() }), [200]);
  expect(persisted.body.forYouCoverId).toBe("cover-08");

  mocks.clerk.session(`user_${randomUUID()}`, orgId);
  const otherMember = await accept(
    client().initialize({
      headers: headers(),
      body: { locale: "en-US" },
    }),
    [200],
  );
  expect(otherMember.body.forYouCoverId).toBeNull();

  mocks.clerk.session(userId, `org_${randomUUID()}`);
  const otherWorkspace = await accept(
    client().initialize({
      headers: headers(),
      body: { locale: "en-US" },
    }),
    [200],
  );
  expect(otherWorkspace.body.forYouCoverId).toBeNull();

  mocks.clerk.session(userId, orgId);
  await accept(
    client().update({ headers: headers(), body: { theme: "dark" } }),
    [200],
  );
  const afterThemeChange = await accept(
    client().get({ headers: headers() }),
    [200],
  );
  expect(afterThemeChange.body.forYouCoverId).toBe("cover-08");

  await accept(
    client().update({ headers: headers(), body: { forYouCoverId: null } }),
    [200],
  );
  const reset = await accept(client().get({ headers: headers() }), [200]);
  expect(reset.body.forYouCoverId).toBeNull();
  expect(reset.body.theme).toBe("dark");
});

test("presentation preferences stay null until chosen and survive unrelated updates and initialization", async () => {
  newMember();
  const initialized = await accept(
    client().initialize({ headers: headers(), body: { locale: "en-US" } }),
    [200],
  );
  expect(initialized.body.presentationFormat).toBeNull();
  const html = await accept(
    client().update({
      headers: headers(),
      body: { presentationFormat: "html" },
    }),
    [200],
  );
  expect(html.body.presentationFormat).toBe("html");
  const pptx = await accept(
    client().update({
      headers: headers(),
      body: { presentationFormat: "pptx" },
    }),
    [200],
  );
  expect(pptx.body.presentationFormat).toBe("pptx");
  const theme = await accept(
    client().update({ headers: headers(), body: { theme: "dark" } }),
    [200],
  );
  expect(theme.body.presentationFormat).toBe("pptx");
  const repeated = await accept(
    client().initialize({ headers: headers(), body: { locale: "ja-JP" } }),
    [200],
  );
  expect(repeated.body.presentationFormat).toBe("pptx");
  expect(repeated.body.locale).toBe("en-US");
  const persisted = await accept(client().get({ headers: headers() }), [200]);
  expect(persisted.body.presentationFormat).toBe("pptx");
});

test("presentation preferences stay isolated between members and workspaces", async () => {
  const member = newMember();
  await accept(
    client().initialize({ headers: headers(), body: { locale: "en-US" } }),
    [200],
  );
  await accept(
    client().update({
      headers: headers(),
      body: { presentationFormat: "pptx" },
    }),
    [200],
  );

  mocks.clerk.session(`user_${randomUUID()}`, member.orgId);
  const otherMember = await accept(
    client().initialize({ headers: headers(), body: { locale: "en-US" } }),
    [200],
  );
  expect(otherMember.body.presentationFormat).toBeNull();
  await accept(
    client().update({
      headers: headers(),
      body: { presentationFormat: "html" },
    }),
    [200],
  );

  mocks.clerk.session(member.userId, `org_${randomUUID()}`);
  const otherWorkspace = await accept(
    client().initialize({ headers: headers(), body: { locale: "en-US" } }),
    [200],
  );
  expect(otherWorkspace.body.presentationFormat).toBeNull();
  await accept(
    client().update({
      headers: headers(),
      body: { presentationFormat: "html" },
    }),
    [200],
  );

  mocks.clerk.session(member.userId, member.orgId);
  const saved = await accept(client().get({ headers: headers() }), [200]);
  expect(saved.body.presentationFormat).toBe("pptx");
});

test("saving a presentation preference does not initialize timezone, locale, or memory", async () => {
  newMember();
  const saved = await accept(
    client().update({
      headers: headers(),
      body: { presentationFormat: "pptx" },
    }),
    [200],
  );
  expect(saved.body.presentationFormat).toBe("pptx");
  expect(saved.body.timezone).toBeNull();
  expect(saved.body.locale).toBeNull();
  expect(saved.body).toHaveProperty("memoryInitialized", false);
  const uninitialized = await accept(
    client().get({ headers: headers() }),
    [409],
  );
  expect(uninitialized.body.error.code).toBe(USER_PREFERENCES_UNINITIALIZED);
  const initialized = await accept(
    client().initialize({ headers: headers(), body: { locale: "en-US" } }),
    [200],
  );
  expect(initialized.body.presentationFormat).toBe("pptx");
});

test("ordinary members can use and save HTML and PPTX presentation preferences by default", async () => {
  mocks.clerk.session(
    `user_${randomUUID()}`,
    `org_${randomUUID()}`,
    "org:member",
  );
  const initialized = await accept(
    client().initialize({ headers: headers(), body: { locale: "en-US" } }),
    [200],
  );
  expect(initialized.body.presentationFormat).toBeNull();

  const unchosen = await accept(client().get({ headers: headers() }), [200]);
  expect(unchosen.body.presentationFormat).toBeNull();

  const html = await accept(
    client().update({
      headers: headers(),
      body: { presentationFormat: "html" },
    }),
    [200],
  );
  expect(html.body.presentationFormat).toBe("html");
  const savedHtml = await accept(client().get({ headers: headers() }), [200]);
  expect(savedHtml.body.presentationFormat).toBe("html");
  const pptx = await accept(
    client().update({
      headers: headers(),
      body: { presentationFormat: "pptx" },
    }),
    [200],
  );
  expect(pptx.body.presentationFormat).toBe("pptx");
  const savedPptx = await accept(client().get({ headers: headers() }), [200]);
  expect(savedPptx.body.presentationFormat).toBe("pptx");
});

test("cli PATs retain legacy preference access but cannot save a presentation preference", async () => {
  const identity = newMember();
  const actor = createBddApi(context).user(identity);
  const devices = createAuthDeviceApiActions(context);
  const device = await devices.startCliDevice();
  await devices.requestCliApproval(
    actor,
    { device_code: device.device_code },
    [200],
  );
  const issued = await devices.requestCliToken(device.device_code, [200]);
  if (issued.status !== 200) {
    throw new Error("Expected the approved device to issue a CLI PAT");
  }
  const patHeaders = { authorization: `Bearer ${issued.body.access_token}` };
  const legacy = await accept(
    client().update({ headers: patHeaders, body: { theme: "dark" } }),
    [200],
  );
  expect(legacy.body.theme).toBe("dark");
  expect(legacy.body.presentationFormat).toBeNull();
  const denied = await accept(
    client().update({
      headers: patHeaders,
      body: { presentationFormat: "pptx", theme: "light" },
    }),
    [400],
  );
  expect(denied.body.error.message).toBe(
    "Presentation format preferences require a human session",
  );
  const afterDenial = await accept(
    client().update({ headers: patHeaders, body: { locale: "en-US" } }),
    [200],
  );
  expect(afterDenial.body.theme).toBe("dark");
  expect(afterDenial.body.presentationFormat).toBeNull();
});
