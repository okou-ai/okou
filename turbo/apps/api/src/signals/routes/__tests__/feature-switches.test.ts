import { randomUUID } from "node:crypto";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import {
  CLIENT_TYPE_ANDROID,
  CLIENT_TYPE_APP,
  CLIENT_TYPE_CLI,
  CLIENT_TYPE_HEADER,
  CLIENT_TYPE_IOS,
  CLIENT_VERSION_HEADER,
} from "@okouai/api-contracts/contracts/client-headers";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { describe, expect, it } from "vitest";
import { setupApp, setupRawAppRequest } from "../../../__tests__/test-helpers";
import { accept, testContext } from "../../../__tests__/test-context";
import androidClientCompatibility from "../../../lib/android-client-compatibility.json";
import webClientCompatibility from "../../../lib/web-client-compatibility.json";
import { createUniqueStaffOrgIdFixture } from "../../../test-fixtures/staff-org";
import { featureSwitchesRoutes } from "../feature-switches";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const headers = Object.freeze({ authorization: "Bearer clerk-session" });

function signIn(
  userId: string,
  orgId: string,
  role: "org:admin" | "org:member" = "org:member",
) {
  createRouteMocks(context).clerk.session(userId, orgId, role);
}

const api = () => {
  return setupApp({ context, routes: featureSwitchesRoutes })(
    featureSwitchesContract,
  );
};

async function read(extraHeaders?: Record<string, string>) {
  return (await accept(api().get({ headers, extraHeaders }), [200])).body;
}

async function update(
  switches: Record<string, boolean>,
  extraHeaders?: Record<string, string>,
) {
  return (
    await accept(
      api().update({ headers, body: { switches }, extraHeaders }),
      [200],
    )
  ).body;
}

async function reset() {
  return (await accept(api().delete({ headers }), [200])).body;
}

async function effective(key: string) {
  return (await read()).effectiveSwitches[key];
}

function newUser() {
  return `user_${randomUUID()}`;
}

function newOrg() {
  return `org_${randomUUID()}`;
}

const antigravity = FeatureSwitchKey.GeminiAntigravity;
const lark = FeatureSwitchKey.LarkIntegration;
const realAgent = FeatureSwitchKey.RealAgentInPreview;
const dummy = FeatureSwitchKey.Dummy;
const threePointTiming = FeatureSwitchKey.ArtifactThreePointTiming;

describe("/api/feature-switches", () => {
  it("feature-switches-001 stores the Antigravity opt-out only for the individual member", async () => {
    const orgId = newOrg();
    const memberId = newUser();
    signIn(memberId, orgId);

    await expect(effective(antigravity)).resolves.toBeTruthy();
    expect(
      (await update({ [antigravity]: false })).effectiveSwitches[antigravity],
    ).toBeFalsy();
    signIn(newUser(), orgId);
    await expect(effective(antigravity)).resolves.toBeTruthy();
    signIn(memberId, orgId);
    await update({ [dummy]: true });
    await expect(effective(antigravity)).resolves.toBeFalsy();
    expect(
      (await update({ [antigravity]: true })).effectiveSwitches[antigravity],
    ).toBeTruthy();
  });

  it("feature-switches-010 shares larkIntegration overrides only within the same organization", async () => {
    const orgId = newOrg();
    const memberId = newUser();
    signIn(memberId, orgId);

    await expect(effective(lark)).resolves.toBeFalsy();
    await update({ [lark]: true });
    signIn(newUser(), orgId);
    await expect(effective(lark)).resolves.toBeTruthy();
    signIn(memberId, newOrg());
    await expect(effective(lark)).resolves.toBeFalsy();
  });

  it("feature-switches-013 returns registered switches while merging known overrides for the minimum supported App version", async () => {
    const app = {
      [CLIENT_TYPE_HEADER]: CLIENT_TYPE_APP,
      [CLIENT_VERSION_HEADER]: webClientCompatibility.minimumSupportedVersion,
    };
    signIn(newUser(), newOrg());
    const initial = await update({ [realAgent]: true, [dummy]: false }, app);
    const registered = Object.values(FeatureSwitchKey);
    const enabledKeys = registered.filter((key) => {
      return initial.effectiveSwitches[key];
    });
    expect(enabledKeys).toContain(realAgent);
    expect(enabledKeys).not.toContain(FeatureSwitchKey.WorkflowAsSkills);
    const appEnabled = await accept(
      api().enabled({ headers, extraHeaders: app }),
      [200],
    );
    expect(appEnabled.body.enabled).toStrictEqual([
      ...enabledKeys,
      "artifactLocalSync",
      "remoteDeviceLocalSync",
      "connectorLocalSync",
      "composerWebsiteCategories",
      "developerOnboarding",
      "holidayTemplates",
      "newyear",
      "smoothMailDraftExpansion",
      "terminalColorThemes",
      "composerImageCategories",
      "composerVoiceOnly",
      "presentationColorThemes",
      "markdownHtmlPreview",
    ]);
    await expect(read(app)).resolves.toStrictEqual(initial);
    const registeredOnlyClients: readonly Record<string, string>[] = [
      {
        [CLIENT_TYPE_HEADER]: CLIENT_TYPE_ANDROID,
        [CLIENT_VERSION_HEADER]:
          androidClientCompatibility.minimumSupportedVersion,
      },
    ];
    for (const extraHeaders of registeredOnlyClients) {
      const enabled = await accept(
        api().enabled({ headers, extraHeaders }),
        [200],
      );
      expect(enabled.body.enabled).toStrictEqual([
        ...enabledKeys,
        "artifactLocalSync",
        "remoteDeviceLocalSync",
        "connectorLocalSync",
      ]);
      await expect(read(extraHeaders)).resolves.toStrictEqual(initial);
    }
    const cli = { [CLIENT_TYPE_HEADER]: CLIENT_TYPE_CLI };
    expect(
      (await accept(api().enabled({ headers, extraHeaders: cli }), [200])).body
        .enabled,
    ).toStrictEqual(enabledKeys);
    expect((await read(cli)).effectiveSwitches).not.toHaveProperty(
      "artifactLocalSync",
    );
    const ios = { [CLIENT_TYPE_HEADER]: CLIENT_TYPE_IOS };
    const iosEnabled = await accept(
      api().enabled({ headers, extraHeaders: ios }),
      [200],
    );
    expect(iosEnabled.body.enabled).toStrictEqual([
      ...enabledKeys,
      "artifactLocalSync",
      "remoteDeviceLocalSync",
      "connectorLocalSync",
      "composerImageCategories",
      "composerVoiceOnly",
      "presentationColorThemes",
      "markdownHtmlPreview",
      "mailBatchSend",
      "mailBounceStatus",
      "computers",
      "remoteBatchApproval",
      "iosComputerMentions",
      "iosComposerComputers",
      "remoteDevices",
    ]);
    expect((await read(ios)).effectiveSwitches).toMatchObject({
      remoteDevices: true,
      mailBatchSend: true,
      mailBounceStatus: true,
      markdownHtmlPreview: true,
      computers: true,
      composerImageCategories: true,
      composerVoiceOnly: true,
      presentationColorThemes: true,
      remoteBatchApproval: true,
    });
    const rawRequest = setupRawAppRequest({
      context,
      routes: featureSwitchesRoutes,
    });
    const beforeCutover = await rawRequest("/api/feature-switches/enabled", {
      method: "GET",
      headers: {
        ...headers,
        ...app,
        [CLIENT_VERSION_HEADER]: "0.1266.0",
      },
    });
    expect(beforeCutover.status).toBe(426);
    expect(beforeCutover.body).toStrictEqual({
      error: "Client update required",
    });

    const updated = await update(
      {
        [realAgent]: false,
        unregisteredSwitch: true,
        agentSuggestion: false,
      },
      app,
    );

    expect(updated.switches).toStrictEqual({
      [realAgent]: false,
      [dummy]: false,
    });
    expect(updated.effectiveSwitches).toMatchObject({
      [realAgent]: false,
      [dummy]: false,
    });
    expect(Object.keys(updated.effectiveSwitches).sort()).toStrictEqual(
      [
        ...registered,
        "artifactLocalSync",
        "remoteDeviceLocalSync",
        "connectorLocalSync",
      ].sort(),
    );
    await expect(read(app)).resolves.toStrictEqual(updated);
  });

  it.each([
    [CLIENT_TYPE_APP, webClientCompatibility.minimumSupportedVersion],
    [CLIENT_TYPE_ANDROID, androidClientCompatibility.minimumSupportedVersion],
    [CLIENT_TYPE_IOS, "0.139.0"],
  ] as const)(
    "keeps the installed %s directory enabled for a non-staff member after an opt-out",
    async (type, version) => {
      signIn(newUser(), newOrg());
      const client = {
        [CLIENT_TYPE_HEADER]: type,
        [CLIENT_VERSION_HEADER]: version,
      };
      const keys = [
        "artifactLocalSync",
        "remoteDeviceLocalSync",
        "connectorLocalSync",
      ];
      const startup = await accept(
        api().enabled({ headers, extraHeaders: client }),
        [200],
      );
      expect(startup.headers.get("cache-control")).toBe("private, no-store");
      const changed = await update(
        {
          artifactLocalSync: false,
          remoteDeviceLocalSync: false,
          connectorLocalSync: false,
        },
        client,
      );
      const refreshed = await read(client);
      const enabled = await accept(
        api().enabled({ headers, extraHeaders: client }),
        [200],
      );
      const lab = await accept(
        api().lab({ headers, extraHeaders: client }),
        [200],
      );
      const listed = lab.body.items.map(({ key }) => {
        return key;
      });
      for (const key of keys) {
        expect(startup.body.enabled).toContain(key);
        expect(changed.effectiveSwitches[key]).toBeTruthy();
        expect(refreshed.effectiveSwitches[key]).toBeTruthy();
        expect(enabled.body.enabled).toContain(key);
        expect(listed).not.toContain(key);
      }
    },
  );

  it("feature-switches-015 deletes the caller's overrides and organization keys without deleting a peer's personal override", async () => {
    const orgId = newOrg();
    const callerId = newUser();
    const peerId = newUser();
    signIn(callerId, orgId);
    await update({ [lark]: true, [realAgent]: true });
    signIn(peerId, orgId);
    await update({ [dummy]: true });

    signIn(callerId, orgId);
    await expect(reset()).resolves.toStrictEqual({ deleted: true });
    expect((await read()).switches).toStrictEqual({});
    signIn(peerId, orgId);
    const peer = await read();

    expect(peer.switches).toStrictEqual({ [dummy]: true });
    expect(peer.effectiveSwitches[lark]).toBeFalsy();
  });

  it("feature-switches-016 merges a mixed-scope update without exposing the caller's personal override to a peer", async () => {
    const orgId = newOrg();
    const peerId = newUser();
    signIn(peerId, orgId);
    await update({ [dummy]: true });

    signIn(newUser(), orgId);
    const updated = await update({ [lark]: true, [realAgent]: false });
    signIn(peerId, orgId);
    const peer = await read();

    expect(updated.switches).toStrictEqual({
      [lark]: true,
      [realAgent]: false,
    });
    expect(peer.switches).toStrictEqual({ [dummy]: true, [lark]: true });
  });

  it("pf-081 enables three-point timing for external org:member with personal opt-out and reset", async () => {
    const orgId = newOrg();
    const memberId = newUser();
    signIn(memberId, orgId, "org:member");

    await expect(effective(threePointTiming)).resolves.toBeTruthy();
    const optedOut = await update({ [threePointTiming]: false });
    expect(optedOut.switches[threePointTiming]).toBeFalsy();
    expect(optedOut.effectiveSwitches[threePointTiming]).toBeFalsy();

    signIn(newUser(), orgId, "org:member");
    await expect(effective(threePointTiming)).resolves.toBeTruthy();

    signIn(memberId, orgId, "org:member");
    await reset();
    const afterReset = await read();
    expect(afterReset.switches).not.toHaveProperty(threePointTiming);
    expect(afterReset.effectiveSwitches[threePointTiming]).toBeTruthy();
  });

  it("pf-381 serves lightweight enabled switch keys and Lab metadata", async () => {
    const staffOrgId = createUniqueStaffOrgIdFixture();
    const memberId = newUser();

    signIn(memberId, staffOrgId, "org:member");
    const initial = await accept(api().enabled({ headers }), [200]);
    expect(initial.body.enabled).toContain(antigravity);
    expect(initial.body.enabled).toContain(FeatureSwitchKey.Lab);
    expect(initial.body.enabled).toContain(FeatureSwitchKey.WorkflowAsSkills);
    expect(initial.body.enabled).toContain(dummy);
    expect(initial.body.enabled).not.toContain(FeatureSwitchKey.Banking);
    expect(initial.body.enabled).toContain("markdownHtmlPreview");
    expect(initial.body.enabled).toContain("mailBatchSend");
    expect(initial.body.enabled).toContain("mailBounceStatus");
    expect(initial.body.enabled).toContain("remoteBatchApproval");

    await update({ [FeatureSwitchKey.Banking]: true, [dummy]: false });
    const updated = await accept(api().enabled({ headers }), [200]);
    expect(updated.body.enabled).toContain(FeatureSwitchKey.Banking);
    expect(updated.body.enabled).not.toContain(dummy);

    const staffLab = await accept(api().lab({ headers }), [200]);
    expect(staffLab.body.items).toContainEqual(
      expect.objectContaining({
        key: antigravity,
        enabled: true,
        rolloutStage: "released",
      }),
    );
    expect(staffLab.body.items).toContainEqual(
      expect.objectContaining({
        key: FeatureSwitchKey.WorkflowAsSkills,
        enabled: true,
        rolloutStage: "beta",
      }),
    );
    const bankingItem = staffLab.body.items.find((item) => {
      return item.key === FeatureSwitchKey.Banking;
    });
    expect(bankingItem).toMatchObject({
      key: FeatureSwitchKey.Banking,
      enabled: true,
      rolloutStage: "alpha",
    });
    expect(bankingItem?.description).toMatch(/\S/u);
    expect(bankingItem?.maintainer).toMatch(/@okou\.ai$/u);

    await reset();
    const afterReset = await accept(api().enabled({ headers }), [200]);
    expect(afterReset.body.enabled).not.toContain(FeatureSwitchKey.Banking);
    expect(afterReset.body.enabled).toContain(dummy);
  });
});
