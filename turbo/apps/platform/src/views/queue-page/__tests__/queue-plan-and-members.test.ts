import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import type { ConcurrencyInfo } from "@okouai/api-contracts/contracts/runs";
import {
  billingConcurrencyCheckoutContract,
  billingUsagePackCheckoutContract,
  billingUsagePackManagementContract,
  billingUsagePackMigrationContract,
  type MemberUsagePack,
  type UsagePackCheckoutRequest,
} from "@okouai/api-contracts/contracts/billing";
import { screen, within, waitFor } from "@testing-library/react";
import { expect, test } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { billingPlanCapabilities } from "../../../mocks/handlers/api-billing.ts";
import { triggerAblyEvent } from "../../../mocks/ably.ts";
import {
  installQueuePageFixture,
  billingStatus,
  queueResponse,
} from "./queue-page-test-helpers.ts";
import { findFastControl } from "../../okou-page/__tests__/chat-message-experience-test-helpers.ts";
import { packages } from "../../okou-page/__tests__/workspace-billing-fixtures.ts";

const context = testContext();

test("Free admins can review the Team base price from a full queue without adding paid packages", async () => {
  const catalog = context.mocks.deferred<void>();
  packages(context, catalog.promise, 400);
  context.mocks.data.orgMembers({
    members: [
      {
        userId: "test-user-123",
        email: "owner@example.test",
        firstName: "Owner",
        lastName: null,
        imageUrl: "",
        role: "admin",
        joinedAt: "2026-01-01",
      },
    ],
    pendingInvitations: [
      {
        id: "pending-member",
        email: "invite@example.test",
        createdAt: "2026-03-14T12:00:00Z",
        role: "member",
      },
    ],
  });
  let purchase: UsagePackCheckoutRequest | undefined;
  context.mocks.api(
    billingUsagePackCheckoutContract.create,
    ({ body, respond }) => {
      purchase = body;
      return respond(200, {
        status: "preview",
        purchaseType: "usage_pack",
        tier: body.tier,
        immediateAmountCents: 40_000,
        nextRecurringAmountCents: 40_000,
        currency: "usd",
        expiresAt: "2030-01-01T00:00:00.000Z",
        previewToken: "queue-team",
      });
    },
  );
  const { drawer } = await open(plan("limited-free-1", 2), "admin");
  const upgrade = await findFastControl("button", "Upgrade to Team", drawer);
  expect(upgrade).toBeDisabled();
  catalog.resolve();
  await within(drawer).findByText("$400");
  expect(within(drawer).getByText("10 Okou Computers")).toBeInTheDocument();
  expect(upgrade).toBeEnabled();
  click(upgrade);
  const review = await screen.findByRole("dialog", { name: "Order summary" });
  expect(review).toHaveTextContent("Team");
  expect(review).toHaveTextContent("$400");
  expect(purchase).toMatchObject({
    tier: "team",
    memberUsagePacks: [
      { memberId: "test-user-123", usagePackUsd: 0 },
      { memberId: "pending-member", usagePackUsd: 0 },
    ],
    successUrl: expect.stringContaining("billing_entry_point=queue_upgrade"),
  });
});

test("A legacy Pro queue upgrade opens the explicit plan conversion flow", async () => {
  packages(context);
  context.mocks.api(billingUsagePackMigrationContract.get, ({ respond }) => {
    return respond(200, {
      tier: "pro",
      targetTier: null,
      status: "eligible",
      migrationId: null,
      effectiveAt: null,
      hostedInvoiceUrl: null,
    });
  });
  const { drawer } = await open(plan("pro", 3), "admin");
  click(await findFastControl("button", "Upgrade to Team", drawer));
  const chooser = await screen.findByRole("dialog", {
    name: "Choose a plan",
  });
  const team = await within(chooser).findByRole("article", {
    name: "Team plan",
  });
  await expect(
    findFastControl("button", "Convert plan", team),
  ).resolves.toBeEnabled();
});

test.each([50, 100, 200] as const)(
  "A queue Team upgrade preserves the existing $%s package and reviews only the plan",
  async (amount) => {
    packages(context);
    const current = [
      { memberId: "test-user-123", usagePackUsd: amount },
      { memberId: "teammate", usagePackUsd: 20 },
    ] satisfies MemberUsagePack[];
    context.mocks.api(billingUsagePackManagementContract.get, ({ respond }) => {
      return respond(200, {
        tier: "pro",
        currentPeriodEnd: null,
        allocations: current.map((item) => {
          return {
            ...item,
            id: context.resourceId,
            currentPeriodEnd: null,
            pendingChange: null,
          };
        }),
      });
    });
    let selections: readonly MemberUsagePack[] | undefined;
    context.mocks.api(
      billingUsagePackManagementContract.previewSubscriptionChange,
      ({ body, respond }) => {
        expect(body).toMatchObject({
          targetTier: "team",
          returnUrl: expect.stringContaining(
            "billing_entry_point=queue_upgrade",
          ),
        });
        selections = body.memberUsagePacks;
        return respond(200, {
          changeId: context.resourceId,
          sourceTier: "pro",
          targetTier: "team",
          immediateAmountCents: 16_000,
          nextRecurringAmountCents: (160 + amount + 20) * 100,
          currency: "usd",
          effectiveAt: "2026-12-02T00:00:00.000Z",
          prorationDate: "2026-12-02T00:00:00.000Z",
          expiresAt: "2030-01-01T00:00:00.000Z",
        });
      },
    );
    context.mocks.api(
      billingUsagePackManagementContract.confirmSubscriptionChange,
      ({ respond }) => {
        return respond(200, {
          status: "completed",
          effectiveAt: null,
          hostedInvoiceUrl: null,
        });
      },
    );
    const { drawer } = await open(plan("pro", 3), "admin");
    click(await findFastControl("button", "Upgrade to Team", drawer));
    const review = await screen.findByRole("dialog", {
      name: "Upgrade to Team",
    });
    expect(selections).toStrictEqual(current);
    expect(
      within(review).getByText("Keep your current member usage packs"),
    ).toBeInTheDocument();
    expect(within(review).getByText("$160.00")).toBeInTheDocument();
    click(await findFastControl("button", "Upgrade to Team", review));
    await expect(
      screen.findByText("Subscription change confirmed."),
    ).resolves.toBeInTheDocument();
    await waitFor(() => {
      return expect(review).not.toBeInTheDocument();
    });
  },
);
function plan(
  tier: ConcurrencyInfo["tier"],
  limit: number,
  active = limit,
  memberUsage: ConcurrencyInfo["memberUsage"] = [],
): ConcurrencyInfo {
  return { tier, limit, active, available: limit - active, memberUsage };
}
function bill(queue: ConcurrencyInfo) {
  return billingStatus({
    tier: queue.tier,
    ...billingPlanCapabilities(queue.tier),
    concurrencyLimit: queue.limit,
  });
}
async function open(
  queue: ConcurrencyInfo,
  role: "member" | "admin" = "member",
) {
  const api = installQueuePageFixture(context, {
    role,
    billing: {
      ...bill(queue),
      ...(role === "member" ? { canBuyConcurrency: false } : {}),
    },
    queue: queueResponse(queue),
  });
  await setupPage({
    context,
    path: "/?pnl_type=queue",
    featureSwitches: { [FeatureSwitchKey.WorkspaceComputers]: false },
  });
  const drawer = await screen.findByRole("complementary", {
    name:
      queue.available <= 0 ? "All Okou Computers are busy" : "Okou Computers",
  });
  await within(drawer).findByText(
    `${queue.active} / ${queue.limit} active in workspace`,
  );
  return { drawer, api };
}
test("queue-001 Closing the full Team queue dismisses its deep-linked panel", async () => {
  const { drawer } = await open(plan("team", 10));
  expect(new URLSearchParams(location.search).get("pnl_type")).toBe("queue");
  expect(drawer).toHaveAccessibleDescription(
    "Your task is queued and will start automatically when one is available.",
  );
  click(await findFastControl("button", "Close", drawer));
  await waitFor(() => {
    expect(new URLSearchParams(location.search).has("pnl_type")).toBeFalsy();
    expect(drawer).not.toBeInTheDocument();
  });
});
test("queue-003 A Team member sees exhausted capacity without purchase actions", async () => {
  const q = plan("team", 10);
  const { drawer } = await open(q);
  const view = within(drawer);
  expect(view.getByText("Team")).toBeInTheDocument();
  expect(view.getByText("0 Okou Computers")).toBeInTheDocument();
  expect(view.queryByText("Increase active limit")).toBeNull();
  expect(view.queryByText(/^Upgrade to /)).toBeNull();
  expect(view.queryByText(/^Buy\b/)).toBeNull();
});
test("queue-004 A limited-free member sees the Free plan in their queue", async () => {
  const { drawer } = await open(plan("limited-free-1", 2, 1));
  expect(within(drawer).getByText("Free")).toBeInTheDocument();
});
test("queue-007 Named members account for the active slots in the Team drawer", async () => {
  const usage = [
    { displayName: "Bingjie Zang", active: 7 },
    { displayName: "You Liang", active: 5 },
    { displayName: "Ethan Zhang", active: 3 },
    { displayName: "Linghan Hu", active: 2 },
  ];
  const { drawer } = await open(
    plan(
      "team",
      80,
      17,
      usage.map((member) => {
        return { ...member, userId: crypto.randomUUID() };
      }),
    ),
  );
  const view = within(drawer);
  for (const member of usage) {
    const row = view.getByText(member.displayName).closest("li")!;
    expect(
      within(row).getByText(member.active + " Okou Computers"),
    ).toBeInTheDocument();
  }
  expect(view.getByText("63 Okou Computers")).toBeInTheDocument();
});
test("queue-009 A Team offer switches from base pricing to keeping packages when a workspace moves to Pro", async () => {
  packages(context);
  const { drawer, api } = await open(plan("limited-free-1", 2), "admin");
  await within(drawer).findByText("$160");
  await expect(
    findFastControl("button", "Upgrade to Team", drawer),
  ).resolves.toBeEnabled();
  const pro = plan("pro", 2);
  api.setQueueResponse(queueResponse(pro));
  api.setBillingStatus(bill(pro));
  triggerAblyEvent("billing:changed");
  triggerAblyEvent("runQueueChanged");
  const view = within(drawer);
  await view.findByText("2 / 2 active in workspace");
  await view.findByText("Keep your current member usage packs");
  expect(view.getByText("Pro")).toBeInTheDocument();
  await expect(
    findFastControl("button", "Upgrade to Team", drawer),
  ).resolves.toBeEnabled();
});

test("The queue drawer receives the active organization's capacity update on its workspace channel", async () => {
  const { drawer, api } = await open(plan("team", 7, 6));
  const organization = "org:org_default";
  const topic = "runQueueChanged";
  await waitFor(() => {
    expect(
      context.mocks.ably.hasSubscriptionOnChannel(organization, topic),
    ).toBeTruthy();
  });
  expect(
    context.mocks.ably.hasSubscriptionOnChannel("user:test-user-123", topic),
  ).toBeFalsy();
  api.setQueueResponse(queueResponse(plan("team", 7, 4)));
  context.mocks.ably.triggerOnChannel("user:test-user-123", topic);
  const view = within(drawer);
  expect(view.getByText("6 / 7 active in workspace")).toBeVisible();
  context.mocks.ably.triggerOnChannel(organization, topic);
  await expect(
    view.findByText("4 / 7 active in workspace"),
  ).resolves.toBeVisible();
  expect(view.getByText("3 Okou Computers")).toBeVisible();
  api.setQueueResponse(queueResponse(plan("team", 7, 7)));
  context.mocks.ably.triggerOnChannel(organization, topic);
  await view.findByText("All Okou Computers are busy");
  api.setQueueResponse(queueResponse(plan("team", 7, 6)));
  context.mocks.ably.triggerOnChannel(organization, topic);
  await view.findByText("Okou Computers");
  expect(new URLSearchParams(location.search).get("pnl_type")).toBe("queue");
  expect(drawer).toHaveAccessibleDescription(
    "Each active task requires an Okou Computer. Completed tasks don’t count toward the limit.",
  );
});

test("The queue links admins to workspace settings and keeps the queue open when capacity is dismissed", async () => {
  installQueuePageFixture(context, {
    billing: billingStatus({}),
    queue: queueResponse(plan("team", 10)),
  });
  await setupPage({
    context,
    path: "/?pnl_type=queue",
  });
  const drawer = await screen.findByRole("complementary", {
    name: "All Okou Computers are busy",
  });
  click(await findFastControl("button", "Manage computers", drawer));
  const settings = await screen.findByRole("dialog", { name: "Settings" });
  await within(settings).findByText(/New tasks start automatically/);
  click(await findFastControl("button", "Add cloud computers", settings));
  const add = await screen.findByRole("dialog", {
    name: "Add cloud computers",
  });
  click(await findFastControl("button", "Close", add));
  await waitFor(() => {
    expect(add).not.toBeInTheDocument();
  });
  click(await findFastControl("button", "Close", settings));
  await waitFor(() => {
    expect(settings).not.toBeInTheDocument();
  });
  expect(drawer).toBeVisible();
  expect(new URLSearchParams(location.search).get("pnl_type")).toBe("queue");
});

test("Workspace Computers omits the add-on and remaining count for unlimited capacity", async () => {
  installQueuePageFixture(context, {
    billing: billingStatus({}),
    queue: queueResponse({ ...plan("team", 0, 0), available: -1 }),
  });
  await setupPage({
    context,
    path: "/?settings=computers",
  });
  const view = within(await screen.findByRole("dialog", { name: "Settings" }));
  await view.findByText("0 in use · No limit");
  expect(view.queryByText("Available")).toBeNull();
  expect(view.queryByText("Add cloud computers")).toBeNull();
  await view.findByText(/No active chats/);
});

test.each([false, true])(
  "Computers reviews the selected add-on quantity (workspace settings enabled: %s)",
  async (enabled) => {
    installQueuePageFixture(context, {
      billing: billingStatus({
        concurrencyUnitAmountCents: 10_000,
        concurrencyPurchaseReviewAvailable: true,
      }),
      queue: queueResponse(plan("team", 10, 4)),
    });
    context.mocks.api(
      billingConcurrencyCheckoutContract.preview,
      ({ body, respond }) => {
        return respond(200, {
          currentQuantity: 0,
          targetQuantity: body.quantity,
          immediateAmountCents: 5000,
          nextRecurringAmountCents: body.quantity * 10_000,
          currency: "usd",
        });
      },
    );
    await setupPage({
      context,
      path: enabled ? "/?settings=computers" : "/computers",
      featureSwitches: { [FeatureSwitchKey.WorkspaceComputers]: enabled },
    });
    const add = await findFastControl("button", "Add cloud computers");
    click(add);
    const dialog = await screen.findByRole("dialog", {
      name: "Add cloud computers",
    });
    expect(new URLSearchParams(location.search).has("pnl_type")).toBeFalsy();
    expect(dialog).toHaveAccessibleDescription(/automatically freed up/);
    click(
      await findFastControl("button", "Increase cloud computer count", dialog),
    );
    await expect(
      findFastControl("button", "Increase active limit · $200/month", dialog),
    ).resolves.toBeEnabled();
    click(await findFastControl("button", "Close", dialog));
    await waitFor(() => {
      expect(dialog).not.toBeInTheDocument();
    });
    click(add);
    const reopened = await screen.findByRole("dialog", {
      name: "Add cloud computers",
    });
    await expect(
      within(reopened).findByRole("textbox", { name: "Quantity" }),
    ).resolves.toHaveValue("1");
    click(
      await findFastControl(
        "button",
        "Increase cloud computer count",
        reopened,
      ),
    );
    click(
      await findFastControl(
        "button",
        "Increase active limit · $200/month",
        reopened,
      ),
    );
    const review = await screen.findByRole("dialog", {
      name: "Review cloud computer purchase",
    });
    await expect(
      within(review).findByText(/\$200/),
    ).resolves.toBeInTheDocument();
  },
);

test.each([
  ["limited-free-1", 2, false],
  ["limited-free-1", 2, true],
  ["pro", 2, false],
  ["pro", 2, true],
  ["pro", 3, false],
  ["pro", 3, true],
] as const)(
  "Computers offers Team for %s workspaces with %i cloud computers (workspace settings enabled: %s)",
  async (tier, limit, enabled) => {
    packages(context);
    const queue = plan(tier, limit);
    installQueuePageFixture(context, {
      billing: bill(queue),
      queue: queueResponse(queue),
    });
    await setupPage({
      context,
      path: "/computers?settings=computers",
      featureSwitches: { [FeatureSwitchKey.WorkspaceComputers]: enabled },
    });
    if (enabled) {
      await screen.findByRole("dialog", { name: "Settings" });
    }
    await screen.findByText(
      /New tasks start automatically when a computer is free/,
    );
    click(await findFastControl("button", "Add cloud computers"));
    const dialog = await screen.findByRole("dialog", {
      name: "Add cloud computers",
    });
    await expect(
      within(dialog).findByText("10 Okou Computers"),
    ).resolves.toBeInTheDocument();
    if (tier === "limited-free-1") {
      await within(dialog).findByText("$160");
    }
    await expect(
      findFastControl("button", "Upgrade to Team", dialog),
    ).resolves.toBeEnabled();
    expect(
      within(dialog).queryByRole("textbox", { name: "Quantity" }),
    ).toBeNull();
  },
);

test("A workspace member sees available capacity on Computers without billing controls", async () => {
  installQueuePageFixture(context, {
    role: "member",
    billing: billingStatus({}),
    queue: queueResponse({
      tier: "team",
      active: 0,
      limit: 10,
      available: 10,
      memberUsage: [],
    }),
  });
  await setupPage({
    context,
    path: "/computers",
    featureSwitches: { [FeatureSwitchKey.WorkspaceComputers]: false },
  });
  const usageSummary = (await screen.findByText("Available now")).closest(
    '[role="status"]',
  );
  expect(usageSummary).toHaveTextContent(/10\s*Available now/);
  await screen.findByText(
    "No active chats. Start a new chat to give Okou a task.",
  );
  expect(screen.queryByText("Add cloud computers")).toBeNull();
});
