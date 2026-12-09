import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { randomUUID } from "node:crypto";
import { authContract } from "@okouai/api-contracts/contracts/auth";
import { computerUseCommandContract } from "@okouai/api-contracts/contracts/computer-use";
import { orgContract } from "@okouai/api-contracts/contracts/org-routes";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockNow, now } from "../../../lib/time";
import { authMeRoutes } from "../auth-me";
import { computerUseRoutes } from "../computer-use";
import { orgReadRoutes } from "../org-read";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createRunExecutionCredentials } from "./helpers/run-execution-credentials";

const context = testContext();
const bdd = createBddApi(context);
const runs = createRunsApi(context);
const issued = createRunExecutionCredentials(context, {
  plan: "pro",
  preferences: false,
});
const org = setupApp({ context, routes: orgReadRoutes })(orgContract);
const auth = setupApp({ context, routes: authMeRoutes })(authContract);
const computer = setupApp({ context, routes: computerUseRoutes })(
  computerUseCommandContract,
);

async function issueDesktopActor(actor: ApiTestUser) {
  if (!actor.orgId) {
    throw new Error("Expected a workspace for the Remote Devices feature");
  }
  await updateFeatureSwitchesForUser(
    context,
    { ...actor, orgId: actor.orgId },
    {
      [FeatureSwitchKey.RemoteDevices]: true,
    },
  );
  return issued.forActor(actor);
}

function bearer(token: string) {
  return { authorization: `Bearer ${token}` };
}

type DirectoryMember = {
  userId: string;
  orgId: string | null;
  role: "org:admin" | "org:member";
};
function clerkDirectory(current: () => readonly DirectoryMember[]) {
  context.mocks.clerk.authenticateRequest.mockResolvedValue({
    isAuthenticated: false,
  });
  const checked: string[] = [];
  context.mocks.clerk.users.getOrganizationMembershipList.mockImplementation(
    (request: unknown) => {
      if (
        typeof request !== "object" ||
        request === null ||
        !("userId" in request) ||
        typeof request.userId !== "string"
      ) {
        throw new Error("Expected a Clerk member identity");
      }
      const { userId } = request;
      checked.push(userId);
      return Promise.resolve({
        data: current()
          .filter((member) => {
            return member.userId === userId;
          })
          .map((member) => {
            return {
              organization: {
                id: member.orgId,
                name: "Release workspace",
                slug: "release",
              },
              role: member.role,
            };
          }),
      });
    },
  );
  return checked;
}

test(
  "membership-refresh-002 preserves the first membership through cache hits, then honors demotion and departure",
  { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const actor = bdd.user();
    const agent = await issueDesktopActor(actor);
    const pat = await runs.createCliToken(actor);
    context.mocks.clerk.organizations.getOrganization.mockResolvedValue({
      id: actor.orgId,
      name: "Release workspace",
      createdBy: actor.userId,
    });
    const start = now() + 120_000;
    mockNow(start);
    const member: DirectoryMember = {
      userId: actor.userId,
      orgId: actor.orgId,
      role: "org:admin",
    };
    const membership = [member];
    const checked = clerkDirectory(() => {
      return membership;
    });
    const headers = bearer(pat.token);
    const first = await accept(org.get({ headers }), [200]);
    expect(first.body).toMatchObject({ role: "admin" });
    member.role = "org:member";
    mockNow(start + 59_999);
    await expect(org.get({ headers })).resolves.toMatchObject({
      status: 200,
      body: { role: "admin" },
    });
    expect(checked).toStrictEqual([actor.userId]);
    mockNow(start + 60_000);
    await expect(org.get({ headers })).resolves.toMatchObject({
      status: 200,
      body: { role: "member" },
    });
    expect(checked).toStrictEqual([actor.userId, actor.userId]);
    membership.pop();
    mockNow(start + 120_000);
    await accept(
      computer.get({
        headers: bearer(agent.token),
        params: { commandId: randomUUID() },
      }),
      [401],
    );
    expect(checked).toStrictEqual([actor.userId, actor.userId, actor.userId]);
    await expect(auth.me({ headers })).resolves.toMatchObject({
      status: 200,
      body: { userId: actor.userId, orgId: null },
    });
  },
);

test(
  "membership-refresh-006 (1/2) revalidates the same issued user separately for each workspace",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const first = bdd.user();
    const second = bdd.user({ userId: first.userId });
    const firstRun = await issueDesktopActor(first);
    const secondRun = await issueDesktopActor(second);
    mockNow(now() + 120_000);
    const checked = clerkDirectory(() => {
      return [
        { userId: second.userId, orgId: second.orgId, role: "org:member" },
      ];
    });
    const params = { commandId: randomUUID() };
    await accept(
      computer.get({ headers: bearer(firstRun.token), params }),
      [401],
    );
    await accept(
      computer.get({ headers: bearer(secondRun.token), params }),
      [404],
    );
    expect(checked).toStrictEqual([first.userId, first.userId]);
  },
);

test(
  "membership-refresh-006 (2/2) admits the other member only through their own issued membership",
  { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = bdd.user();
    const member = bdd.user({ orgId: owner.orgId, orgRole: "org:member" });
    const run = await issueDesktopActor(member);
    mockNow(now() + 120_000);
    const checked = clerkDirectory(() => {
      return [
        { userId: member.userId, orgId: member.orgId, role: "org:member" },
      ];
    });
    await accept(
      computer.get({
        headers: bearer(run.token),
        params: { commandId: randomUUID() },
      }),
      [404],
    );
    expect(checked).toStrictEqual([member.userId]);
  },
);
