import { randomUUID } from "node:crypto";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import {
  CLIENT_TYPE_APP,
  CLIENT_TYPE_HEADER,
  CLIENT_VERSION_HEADER,
} from "@okouai/api-contracts/contracts/client-headers";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { describe, expect, it } from "vitest";
import { setupApp } from "../../../__tests__/test-helpers";
import { accept, testContext } from "../../../__tests__/test-context";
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
const mailBatchSend = FeatureSwitchKey.MailBatchSend;
const mailBatchSendOwnerId = "user_3EWY21Oe3f15kfs3yYmbGgDb3NV";

describe("/api/feature-switches", () => {
  it("feature-switches-001 stores the Antigravity opt-in only for the individual staff member", async () => {
    const orgId = createUniqueStaffOrgIdFixture();
    const memberId = newUser();
    signIn(memberId, orgId);

    await expect(effective(antigravity)).resolves.toBeFalsy();
    expect(
      (await update({ [antigravity]: true })).effectiveSwitches[antigravity],
    ).toBeTruthy();
    signIn(newUser(), orgId);
    await expect(effective(antigravity)).resolves.toBeFalsy();
    signIn(memberId, orgId);
    await expect(effective(antigravity)).resolves.toBeTruthy();
    expect(
      (await update({ [antigravity]: false })).effectiveSwitches[antigravity],
    ).toBeFalsy();
  });

  it("feature-switches-002 rejects a direct external Antigravity opt-in before writing any overrides", async () => {
    signIn(newUser(), newOrg(), "org:admin");

    await accept(
      api().update({
        headers,
        body: { switches: { [antigravity]: true, [dummy]: true } },
      }),
      [403],
    );
    const body = await read();

    expect(body.switches).not.toHaveProperty(antigravity);
    expect(body.switches).not.toHaveProperty(dummy);
    expect(body.effectiveSwitches[antigravity]).toBeFalsy();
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
    await update({ [realAgent]: true, [dummy]: false }, app);

    const updated = await update(
      {
        [realAgent]: false,
        unregisteredSwitch: true,
        batchConnectorPermissions: false,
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
      batchConnectorPermissions: true,
      memberConnectorAccountAccess: true,
      hostedSiteCustomDomains: true,
      presentationOutputFormat: true,
      giftRedemptionPage: true,
      emailIntegration: true,
    });
    expect(Object.keys(updated.effectiveSwitches).sort()).toStrictEqual(
      [
        ...Object.values(FeatureSwitchKey),
        "batchConnectorPermissions",
        "memberConnectorAccountAccess",
        "hostedSiteCustomDomains",
        "presentationOutputFormat",
        "giftRedemptionPage",
        "emailIntegration",
      ].sort(),
    );
    await expect(read(app)).resolves.toStrictEqual(updated);
  });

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

  it("pf-357 allows lab overrides for mailBatchSend while rejecting external overrides on audience-gated switches", async () => {
    const staffOrgId = createUniqueStaffOrgIdFixture();
    signIn(mailBatchSendOwnerId, staffOrgId, "org:member");

    await expect(effective(mailBatchSend)).resolves.toBeTruthy();
    const optedOut = await update({ [mailBatchSend]: false });
    expect(optedOut.switches[mailBatchSend]).toBeFalsy();
    expect(optedOut.effectiveSwitches[mailBatchSend]).toBeFalsy();
    expect(
      (await update({ [mailBatchSend]: true })).effectiveSwitches[
        mailBatchSend
      ],
    ).toBeTruthy();
    await reset();
    await expect(effective(mailBatchSend)).resolves.toBeTruthy();

    signIn(newUser(), staffOrgId, "org:member");
    await expect(effective(mailBatchSend)).resolves.toBeTruthy();
    expect(
      (await update({ [mailBatchSend]: false })).effectiveSwitches[
        mailBatchSend
      ],
    ).toBeFalsy();

    signIn(newUser(), newOrg(), "org:admin");
    await expect(effective(mailBatchSend)).resolves.toBeFalsy();
    const optedIn = await update({ [mailBatchSend]: true });
    expect(optedIn.effectiveSwitches[mailBatchSend]).toBeTruthy();

    const staffOnly = FeatureSwitchKey.GeminiAntigravity;
    const denied = await accept(
      api().update({
        headers,
        body: { switches: { [staffOnly]: true, [dummy]: true } },
      }),
      [403],
    );
    expect(denied.body.error.code).toBe("FORBIDDEN");

    const afterDenied = await read();
    expect(afterDenied.switches).not.toHaveProperty(staffOnly);
    expect(afterDenied.switches).not.toHaveProperty(dummy);
    expect(afterDenied.effectiveSwitches[staffOnly]).toBeFalsy();
  });

  it("pf-381 serves lightweight enabled switch keys and audience-filtered Lab metadata", async () => {
    const staffOrgId = createUniqueStaffOrgIdFixture();
    const externalOrgId = newOrg();
    const memberId = newUser();

    signIn(memberId, staffOrgId, "org:member");
    const initial = await accept(api().enabled({ headers }), [200]);
    expect(initial.body.enabled).toContain(FeatureSwitchKey.Lab);
    expect(initial.body.enabled).toContain(dummy);
    expect(initial.body.enabled).not.toContain(FeatureSwitchKey.Banking);
    expect(initial.body.enabled).not.toContain("giftRedemptionPage");
    expect(initial.body.enabled).not.toContain("emailIntegration");

    await update({ [FeatureSwitchKey.Banking]: true, [dummy]: false });
    const updated = await accept(api().enabled({ headers }), [200]);
    expect(updated.body.enabled).toContain(FeatureSwitchKey.Banking);
    expect(updated.body.enabled).not.toContain(dummy);

    const staffLab = await accept(api().lab({ headers }), [200]);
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
    expect(
      staffLab.body.items.some((item) => {
        return item.key === FeatureSwitchKey.ChatListAllFilter;
      }),
    ).toBeTruthy();

    await reset();
    const afterReset = await accept(api().enabled({ headers }), [200]);
    expect(afterReset.body.enabled).not.toContain(FeatureSwitchKey.Banking);
    expect(afterReset.body.enabled).toContain(dummy);

    signIn(memberId, externalOrgId, "org:member");
    const externalLab = await accept(api().lab({ headers }), [200]);
    const externalKeys = externalLab.body.items.map((item) => {
      return item.key;
    });
    expect(externalKeys).toContain(FeatureSwitchKey.Banking);
    expect(externalKeys).not.toContain(antigravity);
    expect(externalKeys).not.toContain(FeatureSwitchKey.ChatListAllFilter);
  });
});
