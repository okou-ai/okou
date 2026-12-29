import { randomUUID } from "node:crypto";
import { billingUsagePackCreditsContract } from "@okouai/api-contracts/contracts/billing";
import { getStartedContract } from "@okouai/api-contracts/contracts/get-started";
import { expect, test } from "vitest";
import { setupApp } from "../../../__tests__/test-helpers";
import { accept, testContext } from "../../../__tests__/test-context";
import { mockEnv, mockOptionalEnv } from "../../../lib/env";
import { mockNow } from "../../../lib/time";
import { billingUsagePackCreditsRoutes } from "../billing-usage-pack-credits";
import { getStartedRoutes } from "../get-started";
import { createAuthOrgBddApi } from "./helpers/api-bdd-auth-org";
import { createBddIntegrationApi } from "./helpers/api-bdd-integrations";
import { createPublicSlackOrgApi } from "./helpers/slack-public-install";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { useCreationRewards } from "./helpers/get-started-progress";
import { createRouteMocks } from "./helpers/route-test";
import { postTaskInvoicePaid } from "./helpers/stripe-billing-webhook";

const context = testContext();
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const app = setupApp({
  context,
  routes: [...getStartedRoutes, ...billingUsagePackCreditsRoutes],
});

function signIn(
  userId: string,
  orgId: string,
  role: "org:admin" | "org:member",
) {
  createRouteMocks(context).clerk.session(userId, orgId, role);
}

async function progress() {
  return (await accept(app(getStartedContract).progress({ headers }), [200]))
    .body;
}

async function checkIn() {
  return (await accept(app(getStartedContract).checkin({ headers }), [202]))
    .body;
}

async function credits() {
  return (
    await accept(app(billingUsagePackCreditsContract).get({ headers }), [200])
  ).body;
}

test("get-started-003 shows a personal task bonus without a Usage Pack until it expires", async () => {
  mockEnv("ENV", "development");
  const userId = `user_${randomUUID()}`;
  const orgId = `org_${randomUUID()}`;
  mockNow(new Date("2026-09-15T06:30:00.000Z"));
  await postTaskInvoicePaid(context.signal, { userId, orgId });
  signIn(userId, orgId, "org:member");

  const fresh = await credits();
  expect(fresh).toMatchObject({
    hasUsagePack: false,
    purchasedCredits: 0,
    bonusCredits: 100,
    totalCredits: 100,
  });

  mockNow(new Date("2026-09-22T06:29:59.999Z"));
  const beforeExpiry = await credits();
  expect(beforeExpiry.bonusCredits).toBe(100);

  mockNow(new Date("2026-09-22T06:30:00.000Z"));
  const expired = await credits();
  expect(expired.bonusCredits).toBe(0);
  expect(expired.totalCredits).toBe(0);
  expect(expired.creditGrants).toStrictEqual([]);
});

test("get-started-001 records one check-in request across concurrent calls and workspaces while funding once via webhook replay", async () => {
  mockEnv("ENV", "development");
  const userId = `user_${randomUUID()}`;
  const orgId = `org_${randomUUID()}`;
  signIn(userId, orgId, "org:admin");
  mockNow(new Date("2026-09-15T23:59:59.000Z"));

  expect((await progress()).completed).toBe(0);
  const receipts = await Promise.all([
    checkIn(),
    checkIn(),
    checkIn(),
    checkIn(),
    checkIn(),
  ]);
  const first = receipts[0];
  if (!first) {
    throw new Error("Expected a check-in receipt");
  }
  expect(first).toMatchObject({ status: "pending" });
  for (const other of receipts) {
    expect(other).toStrictEqual(first);
  }
  expect((await credits()).bonusCredits).toBe(0);

  expect((await progress()).completed).toBe(1);
  const invoiceId = `in_task_${randomUUID()}`;
  const operationId = randomUUID();
  await postTaskInvoicePaid(context.signal, {
    userId,
    orgId,
    invoiceId,
    operationId,
  });
  await postTaskInvoicePaid(context.signal, {
    userId,
    orgId,
    invoiceId,
    operationId,
  });

  signIn(userId, orgId, "org:admin");
  const balance = await credits();
  expect(balance.bonusCredits).toBe(100);
  expect(balance.creditGrants).toHaveLength(1);
  expect(balance.creditGrants[0]).toMatchObject({
    grantType: "bonus",
    amount: 100,
    remaining: 100,
    expiresAt: "2026-09-22T23:59:59.000Z",
  });

  signIn(userId, `org_${randomUUID()}`, "org:admin");
  await expect(checkIn()).resolves.toStrictEqual(first);

  mockNow(new Date("2026-09-16T00:00:00Z"));
  expect((await progress()).completed).toBe(0);
  const nextDay = await checkIn();
  expect(nextDay.requestId).not.toBe(first.requestId);
});

test("pf-368 hides the invite quest on Limited Free and restores it on a paid workspace", async () => {
  mockEnv("ENV", "development");
  const authApi = createAuthOrgBddApi(context);
  const runsApi = createRunsApi(context);
  const owner = authApi.user();
  authApi.acceptStorageWrites();
  authApi.mockClerkOrg(owner);
  await authApi.bootstrapLimitedFreeOnboarding(owner);

  const freeStatus = await accept(
    app(getStartedContract).status({ headers: authApi.authenticate(owner) }),
    [200],
  );
  await expect(progress()).resolves.toStrictEqual(freeStatus.body.progress);
  const freeKeys = freeStatus.body.quests.map((quest) => {
    return quest.key;
  });
  expect(freeKeys).toContain("checkin");
  expect(freeKeys).not.toContain("invite");

  await runsApi.grantProEntitlement(owner);
  const paidStatus = await accept(
    app(getStartedContract).status({ headers: authApi.authenticate(owner) }),
    [200],
  );
  await expect(progress()).resolves.toStrictEqual(paidStatus.body.progress);
  const paidKeys = paidStatus.body.quests.map((quest) => {
    return quest.key;
  });
  expect(paidKeys).toContain("checkin");
  expect(paidKeys).toContain("invite");
});

test("get started counts only available steps for a member without a linked phone", async () => {
  mockEnv("ENV", "development");
  mockOptionalEnv("AGENTPHONE_PHONE_NUMBER", undefined);
  signIn(`user_${randomUUID()}`, `org_${randomUUID()}`, "org:member");
  const read = async () => {
    return (await accept(app(getStartedContract).status({ headers }), [200]))
      .body;
  };
  const before = await read();
  expect(
    before.quests.map((q) => {
      return q.key;
    }),
  ).toStrictEqual(["connector", "workflow", "checkin"]);
  await expect(progress()).resolves.toStrictEqual(before.progress);
  expect(before.progress).toStrictEqual({ completed: 0, total: 3 });
  mockOptionalEnv("AGENTPHONE_PHONE_NUMBER", "+12025550163");
  const after = await read();
  expect(after.quests).toContainEqual(
    expect.objectContaining({ key: "imessage", canEarnMore: true }),
  );
  await expect(progress()).resolves.toStrictEqual(after.progress);
  expect(after.progress).toStrictEqual({ completed: 0, total: 4 });
});

test("slack progress belongs to the installed workspace and grants no extra credits", async () => {
  mockEnv("ENV", "development");
  createBddIntegrationApi(context).configureSlackAppMocks();
  const orgId = `org_${randomUUID()}`;
  await createPublicSlackOrgApi(context).installForOrg({ orgId });
  const userId = `user_${randomUUID()}`;
  signIn(userId, orgId, "org:admin");
  const installed = (
    await accept(app(getStartedContract).status({ headers }), [200])
  ).body;
  await expect(progress()).resolves.toStrictEqual(installed.progress);
  expect(installed.progress).toStrictEqual({
    completed: 1,
    total: installed.quests.length,
  });
  expect(installed.quests).toContainEqual(
    expect.objectContaining({
      key: "slack",
      completedCount: 1,
      claimedCount: 0,
      earnedCredits: 0,
      canEarnMore: false,
    }),
  );
  signIn(userId, `org_${randomUUID()}`, "org:admin");
  const other = (
    await accept(app(getStartedContract).status({ headers }), [200])
  ).body;
  await expect(progress()).resolves.toStrictEqual(other.progress);
  expect(other.progress?.completed).toBe(0);
});

test("counts one messaging step and offers only channels available to the member", async () => {
  mockEnv("ENV", "development");
  mockOptionalEnv("AGENTPHONE_PHONE_NUMBER", "+12025550163");
  useCreationRewards(context);
  const orgId = `org_${randomUUID()}`;
  const userId = `user_${randomUUID()}`;
  const channels = async () => {
    const status = (
      await accept(app(getStartedContract).status({ headers }), [200])
    ).body;
    await expect(progress()).resolves.toStrictEqual(status.progress);
    return status.quests.filter((q) => {
      return q.key === "imessage" || q.key === "slack";
    });
  };
  signIn(userId, orgId, "org:admin");
  await expect(channels()).resolves.toStrictEqual([
    expect.objectContaining({
      key: "imessage",
      offersSlackAlternative: true,
      rewardAmount: 50,
    }),
  ]);
  signIn(userId, orgId, "org:member");
  const personal = await channels();
  expect(personal).toHaveLength(1);
  expect(personal[0]?.key).toBe("imessage");
  expect(personal[0]?.offersSlackAlternative).toBeUndefined();
  mockOptionalEnv("AGENTPHONE_PHONE_NUMBER", undefined);
  signIn(userId, orgId, "org:admin");
  await expect(channels()).resolves.toStrictEqual([
    expect.objectContaining({ key: "slack", rewardAmount: 50 }),
  ]);
});

test.each(["same", "different"] as const)(
  "reinstalling a rewarded Slack team in the %s workspace preserves the next admin’s iMessage choice",
  async (workspace) => {
    const integrations = createBddIntegrationApi(context);
    integrations.configureSlackAppMocks();
    integrations.configureAgentPhoneProvider();
    useCreationRewards(context);
    const orgId = `org_${randomUUID()}`;
    const first = integrations.user({ orgId, orgRole: "org:admin" });
    const secondOrg = workspace === "same" ? orgId : `org_${randomUUID()}`;
    const second = integrations.user({
      orgId: secondOrg,
      orgRole: "org:admin",
    });
    const { teamId } = await integrations.installSlackWorkspace(first);
    const messaging = async (userId: string, workspaceId: string) => {
      signIn(userId, workspaceId, "org:admin");
      const { body } = await accept(
        app(getStartedContract).status({ headers }),
        [200],
      );
      await expect(progress()).resolves.toStrictEqual(body.progress);
      return body.quests.filter((quest) => {
        return quest.key === "slack" || quest.key === "imessage";
      });
    };
    await postTaskInvoicePaid(context.signal, {
      orgId,
      userId: first.userId,
      rewardKey: `slack:${teamId}`,
      credits: 50,
      target: "org",
    });
    await createPublicSlackOrgApi(context).uninstallWorkspace(teamId);
    if (workspace === "same") {
      const personal = await messaging(second.userId, secondOrg);
      expect(personal[0]?.offersSlackAlternative).toBeUndefined();
    }
    await integrations.installSlackWorkspace(second, { teamId });
    await expect(messaging(second.userId, secondOrg)).resolves.toStrictEqual([
      expect.objectContaining({
        key: "imessage",
        completedCount: 0,
        canEarnMore: true,
        earnedCredits: 0,
      }),
    ]);
    await postTaskInvoicePaid(context.signal, {
      orgId: secondOrg,
      userId: second.userId,
      rewardKey: `imessage:${second.userId}:agentphone-link`,
      credits: 50,
    });
    await expect(messaging(second.userId, secondOrg)).resolves.toStrictEqual([
      expect.objectContaining({
        key: "imessage",
        claimedCount: 1,
        earnedCredits: 50,
        rewardTarget: "user",
      }),
    ]);
    await expect(messaging(first.userId, orgId)).resolves.toStrictEqual([
      expect.objectContaining({
        key: "slack",
        claimedCount: 1,
        earnedCredits: 50,
        rewardTarget: "org",
      }),
    ]);
  },
);
