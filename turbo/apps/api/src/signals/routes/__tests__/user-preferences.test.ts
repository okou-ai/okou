import { randomUUID } from "node:crypto";
import {
  cliAuthApproveContract,
  cliAuthDeviceContract,
  cliAuthTokenContract,
} from "@okouai/api-contracts/contracts/cli-auth";
import {
  SUPPORTED_USER_LOCALES,
  type UpdateUserPreferencesRequest,
  USER_PREFERENCES_UNINITIALIZED,
  userPreferencesContract,
} from "@okouai/api-contracts/contracts/user-preferences";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { now, withMockNowForTest } from "../../../lib/time";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { setupApp, setupRawAppRequest } from "../../../__tests__/test-helpers";
import {
  accept,
  androidClientCompatibility,
  testContext,
} from "../../../__tests__/test-context";
import { cliAuthRoutes } from "../cli-auth";
import { userPreferencesRoutes } from "../user-preferences";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
interface AuthHeaders {
  readonly authorization: string;
}

const session: AuthHeaders = Object.freeze({
  authorization: "Bearer clerk-session",
});

const app = setupApp({
  context,
  routes: [...userPreferencesRoutes, ...cliAuthRoutes],
});
const prefs = () => {
  return app(userPreferencesContract);
};

function newUser() {
  return `user_${randomUUID()}`;
}

function newOrg() {
  return `org_${randomUUID()}`;
}

function signIn(
  userId: string,
  orgId: string,
  role: "org:admin" | "org:member" = "org:admin",
) {
  createRouteMocks(context).clerk.session(userId, orgId, role);
}

async function initialize(
  body: { timezone?: string; locale: "en-US" | "ja-JP" },
  headers: AuthHeaders = session,
) {
  return (await accept(prefs().initialize({ headers, body }), [200])).body;
}

async function read() {
  return (await accept(prefs().get({ headers: session }), [200])).body;
}

async function save(
  body: UpdateUserPreferencesRequest,
  headers: AuthHeaders = session,
) {
  return (await accept(prefs().update({ headers, body }), [200])).body;
}

async function rejectSave(
  body: UpdateUserPreferencesRequest,
  headers: AuthHeaders = session,
) {
  const response = await accept(prefs().update({ headers, body }), [400]);
  return JSON.stringify(response.body);
}

async function issueCliToken(userId: string, orgId: string) {
  const device = await accept(
    app(cliAuthDeviceContract).create({ body: {} }),
    [200],
  );
  signIn(userId, orgId);
  await accept(
    app(cliAuthApproveContract).approve({
      headers: session,
      body: { device_code: device.body.device_code },
    }),
    [200],
  );
  const issued = await accept(
    app(cliAuthTokenContract).exchange({
      body: { device_code: device.body.device_code },
    }),
    [200],
  );
  if (issued.status !== 200) {
    throw new Error("Expected an issued CLI token");
  }
  context.mocks.clerk.users.getOrganizationMembershipList.mockResolvedValue({
    data: [
      {
        role: "org:admin",
        organization: { id: orgId, slug: orgId.toLowerCase(), name: "Org" },
        publicUserData: { userId },
        createdAt: Date.parse("2026-01-01T00:00:00.000Z"),
      },
    ],
  });
  return { authorization: `Bearer ${issued.body.access_token}` };
}

describe("/api/user-preferences", () => {
  it("requires an update before serving preferences to incompatible Android clients", async () => {
    const request = setupRawAppRequest({
      context,
      routes: userPreferencesRoutes,
    });
    const response = await request(userPreferencesContract.get.path, {
      headers: { "X-Client-Type": "Android", "X-Client-Version": "0.205.0" },
    });

    expect(response.status).toBe(426);
    expect(response.headers.get("cache-control")).toBe("no-store");
    expect(response.body).toMatchObject({
      error: { code: "ANDROID_UPDATE_REQUIRED" },
      minimumSupportedVersion:
        androidClientCompatibility.minimumSupportedVersion,
    });
  });

  it("sets a member’s debug deadline from the latest click and preserves it across other edits", async () => {
    const actor = { userId: newUser(), orgId: newOrg() };
    signIn(actor.userId, actor.orgId);
    await initialize({ timezone: "UTC", locale: "en-US" });
    await updateFeatureSwitchesForUser(context, actor, {
      [FeatureSwitchKey.OkouDebug]: true,
    });
    const start = now();
    const first = await withMockNowForTest(start, () => {
      return save({ debugRunDuration: "7d" });
    });
    expect(first.debugRunUntil).toBe(
      new Date(start + 7 * 86_400_000).toISOString(),
    );
    const renewed = await withMockNowForTest(start + 30_000, () => {
      return save({ debugRunDuration: "1h" });
    });
    expect(renewed.debugRunUntil).toBe(
      new Date(start + 30_000 + 3_600_000).toISOString(),
    );
    await save({ theme: "dark" });
    expect((await read()).debugRunUntil).toBe(renewed.debugRunUntil);
    signIn(actor.userId, newOrg());
    expect((await initialize({ locale: "en-US" })).debugRunUntil).toBeNull();
  });

  it("rejects a CLI attempt to enable logging even when Debug is visible", async () => {
    const userId = newUser();
    const orgId = newOrg();
    signIn(userId, orgId);
    await initialize({ locale: "en-US" });
    const cli = await issueCliToken(userId, orgId);
    await updateFeatureSwitchesForUser(
      context,
      { userId, orgId },
      {
        [FeatureSwitchKey.OkouDebug]: true,
      },
    );
    await expect(
      rejectSave({ debugRunDuration: "24h" }, cli),
    ).resolves.toContain("human session");
    expect((await read()).debugRunUntil).toBeNull();
  });

  it("user-preferences-001 requires initialization and keeps the first saved timezone and locale", async () => {
    signIn(newUser(), newOrg());

    const uninitialized = await accept(
      prefs().get({ headers: session }),
      [409],
    );
    expect(uninitialized.body).toMatchObject({
      error: { code: USER_PREFERENCES_UNINITIALIZED },
    });

    const initialized = await initialize({
      timezone: "Asia/Tokyo",
      locale: "ja-JP",
    });
    expect(initialized).toStrictEqual({
      shortcuts: {},
      timezone: "Asia/Tokyo",
      locale: "ja-JP",
      supportedLocales: SUPPORTED_USER_LOCALES,
      sendMode: "enter",
      imagePreviewMode: "sidebar",
      cloudBrowserEnabledByDefault: true,
      theme: null,
      colorTheme: null,
      presentationFormat: null,
      forYouCoverId: null,
      threadRecentsCollapsed: true,
      threadRecentsExpandedRows: 3,
      debugRunUntil: null,
      memoryInitialized: true,
    });
    await expect(read()).resolves.toStrictEqual(initialized);

    const repeated = await initialize({
      timezone: "America/Los_Angeles",
      locale: "en-US",
    });
    expect(repeated).toMatchObject({
      timezone: "Asia/Tokyo",
      locale: "ja-JP",
    });
  });

  it("user-preferences-004 defaults the timezone to Pacific Time when none is provided", async () => {
    signIn(newUser(), newOrg());

    const initialized = await initialize({ locale: "en-US" });
    expect(initialized).toMatchObject({
      timezone: "America/Los_Angeles",
      locale: "en-US",
    });
    await expect(read()).resolves.toStrictEqual(initialized);
  });

  it("user-preferences-005 keeps the For You cover per workspace member until it is reset", async () => {
    const orgId = newOrg();
    const memberId = newUser();
    signIn(memberId, orgId);
    expect(
      (await initialize({ timezone: "UTC", locale: "en-US" })).forYouCoverId,
    ).toBeNull();

    expect((await save({ forYouCoverId: "cover-08" })).forYouCoverId).toBe(
      "cover-08",
    );
    expect((await read()).forYouCoverId).toBe("cover-08");

    signIn(newUser(), orgId);
    expect(
      (await initialize({ timezone: "UTC", locale: "en-US" })).forYouCoverId,
    ).toBeNull();
    signIn(memberId, newOrg());
    expect(
      (await initialize({ timezone: "UTC", locale: "en-US" })).forYouCoverId,
    ).toBeNull();

    signIn(memberId, orgId);
    expect((await save({ theme: "dark" })).forYouCoverId).toBe("cover-08");
    expect((await read()).forYouCoverId).toBe("cover-08");
    const reset = await save({ forYouCoverId: null });
    expect(reset).toMatchObject({ forYouCoverId: null, theme: "dark" });
    await expect(read()).resolves.toMatchObject({
      forYouCoverId: null,
      theme: "dark",
    });
  });

  it("remembers the image preview mode only for this workspace member", async () => {
    const member = { orgId: newOrg(), userId: newUser() };
    signIn(member.userId, member.orgId, "org:member");
    await initialize({ locale: "en-US" });
    expect((await save({ imagePreviewMode: "dialog" })).imagePreviewMode).toBe(
      "dialog",
    );
    await save({ theme: "dark" });
    expect((await read()).imagePreviewMode).toBe("dialog");

    signIn(newUser(), member.orgId);
    expect((await initialize({ locale: "en-US" })).imagePreviewMode).toBe(
      "sidebar",
    );
    signIn(member.userId, newOrg());
    expect((await initialize({ locale: "en-US" })).imagePreviewMode).toBe(
      "sidebar",
    );

    signIn(member.userId, member.orgId, "org:member");
    expect((await read()).imagePreviewMode).toBe("dialog");
    await save({ imagePreviewMode: "sidebar" });
    await expect(read()).resolves.toMatchObject({
      imagePreviewMode: "sidebar",
      theme: "dark",
    });
  });

  it("keeps the saved image mode when the preview switch is disabled", async () => {
    const member = { orgId: newOrg(), userId: newUser() };
    signIn(member.userId, member.orgId);
    await initialize({ locale: "en-US" });
    await save({ imagePreviewMode: "dialog" });
    await updateFeatureSwitchesForUser(context, member, {
      [FeatureSwitchKey.ImagePreviewMode]: false,
    });
    await expect(
      rejectSave({ imagePreviewMode: "sidebar" }),
    ).resolves.toContain("Image preview mode");
    expect((await read()).imagePreviewMode).toBe("dialog");
  });

  it("keeps the Recents height when a workspace member folds the panel", async () => {
    const actor = { orgId: newOrg(), userId: newUser() };
    signIn(actor.userId, actor.orgId);
    await initialize({ locale: "en-US" });
    await expect(
      rejectSave({ threadRecentsCollapsed: false }),
    ).resolves.toContain("Thread Recents");
    await updateFeatureSwitchesForUser(context, actor, {
      [FeatureSwitchKey.ThreadRecents]: true,
    });
    const expanded = {
      threadRecentsCollapsed: false,
      threadRecentsExpandedRows: 6,
    };
    await expect(save(expanded)).resolves.toMatchObject(expanded);
    await expect(read()).resolves.toMatchObject(expanded);
    await save({ threadRecentsCollapsed: true });
    await save({ theme: "dark" });
    await expect(read()).resolves.toMatchObject({
      threadRecentsCollapsed: true,
      threadRecentsExpandedRows: 6,
    });

    signIn(actor.userId, newOrg());
    await expect(initialize({ locale: "en-US" })).resolves.toMatchObject({
      threadRecentsCollapsed: true,
      threadRecentsExpandedRows: 3,
    });
    signIn(newUser(), actor.orgId);
    await expect(initialize({ locale: "en-US" })).resolves.toMatchObject({
      threadRecentsCollapsed: true,
      threadRecentsExpandedRows: 3,
    });
    signIn(actor.userId, actor.orgId);
    await save({ threadRecentsCollapsed: false });
    await expect(read()).resolves.toMatchObject(expanded);
  });

  it("user-preferences-011 lets an ordinary member save HTML then PPTX presentations by default", async () => {
    signIn(newUser(), newOrg(), "org:member");

    await expect(
      initialize({ timezone: "UTC", locale: "en-US" }),
    ).resolves.toMatchObject({ presentationFormat: null });
    expect((await read()).presentationFormat).toBeNull();

    expect(
      (await save({ presentationFormat: "html" })).presentationFormat,
    ).toBe("html");
    expect((await read()).presentationFormat).toBe("html");
    expect(
      (await save({ presentationFormat: "pptx" })).presentationFormat,
    ).toBe("pptx");
    expect((await read()).presentationFormat).toBe("pptx");
  });

  it("user-preferences-012 lets a CLI token save legacy preferences but not the presentation format", async () => {
    const userId = newUser();
    const orgId = newOrg();
    signIn(userId, orgId);
    const cli = await issueCliToken(userId, orgId);

    await expect(save({ theme: "dark" }, cli)).resolves.toMatchObject({
      theme: "dark",
      presentationFormat: null,
    });
    await expect(
      rejectSave({ presentationFormat: "pptx", theme: "light" }, cli),
    ).resolves.toContain(
      "Presentation format preferences require a human session",
    );
    await expect(save({ locale: "en-US" }, cli)).resolves.toMatchObject({
      theme: "dark",
      presentationFormat: null,
    });
  });
});

describe("installed keyboard shortcuts", () => {
  it("keeps per-platform overrides, including unassigned actions, when another platform resets", async () => {
    signIn(newUser(), newOrg());
    await initialize({ locale: "en-US" });
    await save({
      shortcuts: {
        platform: "mac",
        overrides: { toggleChatList: "mod+j", rename: null },
      },
    });
    await save({
      shortcuts: { platform: "windows", overrides: { newChat: "mod+alt+n" } },
    });
    await save({
      shortcuts: { platform: "linux", overrides: { copyLink: null } },
    });
    await save({ shortcuts: { platform: "windows", overrides: {} } });
    expect((await read()).shortcuts).toStrictEqual({
      mac: { toggleChatList: "mod+j", rename: null },
      linux: { copyLink: null },
    });
  });
  it("rejects disabled shortcut writes and preserves the member's overrides", async () => {
    const actor = { orgId: newOrg(), userId: newUser() };
    signIn(actor.userId, actor.orgId);
    await initialize({ locale: "en-US" });
    await save({
      shortcuts: { platform: "linux", overrides: { rename: null } },
    });
    await updateFeatureSwitchesForUser(context, actor, {
      [FeatureSwitchKey.CustomShortcuts]: false,
    });
    await expect(
      rejectSave({ shortcuts: { platform: "linux", overrides: {} } }),
    ).resolves.toContain("Keyboard shortcuts");
    expect((await read()).shortcuts).toStrictEqual({ linux: { rename: null } });
  });

  it("rejects a shortcut update from a CLI token", async () => {
    const userId = newUser();
    const orgId = newOrg();
    const headers = await issueCliToken(userId, orgId);
    await expect(
      rejectSave(
        { shortcuts: { platform: "linux", overrides: { rename: null } } },
        headers,
      ),
    ).resolves.toContain("human session");
  });
});
