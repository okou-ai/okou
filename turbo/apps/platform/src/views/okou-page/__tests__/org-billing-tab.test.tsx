import { orgMembersContract } from "@okouai/api-contracts/contracts/org-member-routes";
import { createDeferredPromise } from "../../../signals/utils.ts";
import userEvent from "@testing-library/user-event";
import {
  billingStatusContract,
  billingAutoRechargeContract,
  billingUsagePackManagementContract,
  billingUsagePackMigrationContract,
  billingConcurrencySubscriptionContract,
  type UsagePackUsd,
  type UsagePackManagementResponse,
  type UsagePackMigrationStateResponse,
  billingDowngradeContract,
  billingRestoreContract,
  billingCreditCheckoutContract,
  billingConcurrencyCheckoutContract,
  billingUsagePackCheckoutContract,
} from "@okouai/api-contracts/contracts/billing";
import { screen, within, waitFor } from "@testing-library/react";
import { expect, test } from "vitest";
import {
  click,
  fill,
  queryAllByRoleFast,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { externalProtocolHandler } from "../../../test/mocks/external-protocol-handler.ts";
import {
  action,
  addParticipants,
  april,
  billing,
  findAction,
  openWorkspace,
  packages,
  setBilling,
} from "./workspace-billing-fixtures.ts";

const context = testContext();
const ending = billing("pro", {
  cancelAtPeriodEnd: true,
  currentPeriodEnd: april,
});
const restored = "Plan restored. Your subscription will renew normally.";
const checkout = "https://checkout.stripe.com/c/pay/local-finance";
async function compare() {
  await openWorkspace(context);
  click(await action("Compare all plans"));
  return screen.findByRole("dialog", { name: "Choose a plan" });
}
async function pick(name: string, value: RegExp | string) {
  click(await screen.findByRole("combobox", { name: "Usage for " + name }));
  click(await screen.findByRole("option", { name: value }));
}
test("saving an auto-recharge amount preserves edits made during the request", async () => {
  const saving = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  const current = { enabled: true, threshold: 10_000, amount: 100_000 };
  setBilling(context, () => {
    return billing("pro", {
      autoRechargeAllowed: true,
      autoRecharge: { ...current },
    });
  });
  context.mocks.api(
    billingAutoRechargeContract.update,
    async ({ body, respond, withSignal }) => {
      saving.resolve();
      await withSignal(release.promise);
      current.amount = body.amount ?? current.amount;
      return respond(200, current);
    },
  );
  await openWorkspace(context);
  const input = await screen.findByLabelText(
    "Auto-recharge credit amount in credits",
  );
  await fill(input, "200000");
  const bar = await screen.findByTestId("auto-recharge-unsaved-bar");
  click(within(bar).getByTestId("save-button"));
  await saving.promise;
  await fill(input, "300000");
  release.resolve();
  await screen.findByText("Auto-recharge updated");
  expect(input).toHaveValue("300000");
  expect(bar).toBeInTheDocument();
  click(within(bar).getByTestId("discard-button"));
  await waitFor(() => {
    expect(input).toHaveValue("200000");
  });
});

test("org-billing-tab-002 An iPhone billing link opens the Billing section of Settings", async () => {
  context.mocks.browser.userAgent(
    "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 Mobile/15E148",
  );
  await openWorkspace(context, "/settings/billing");
  const settings = await screen.findByRole("dialog", { name: "Settings" });
  await expect(
    within(settings).findByRole("heading", { name: "Billing" }),
  ).resolves.toBeInTheDocument();
});
test("org-billing-tab-003 Pro and Team show their starting prices before member configuration", async () => {
  setBilling(context, () => {
    return { ...billing("limited-free-1"), proPlanConcurrencyLimit: 2 };
  });
  packages(context, Promise.resolve(), 400);
  const chooser = await compare();
  const pro = await within(chooser).findByRole("article", { name: "Pro plan" });
  await action("Start with Pro", chooser);
  const team = within(chooser).getByRole("article", { name: "Team plan" });
  expect(pro).toHaveTextContent("Up to 2 active Okou Computers");
  expect(pro).toHaveTextContent(
    "Slides, docs, images, sites & charts · Download & export",
  );
  expect(pro).toHaveTextContent("≈ 200 everyday tasks or ≈ 80 research tasks");
  expect(pro).toHaveTextContent("Up to 5 connected computers per member");
  expect(team).toHaveTextContent("Up to 10 active Okou Computers");
  expect(team).toHaveTextContent("Full audit logs");
  expect(team).toHaveTextContent("Up to 100 connected computers per member");
  expect(team).toHaveTextContent("Require verification for sensitive actions");
  expect(pro).toHaveTextContent("Scheduled & app automations");
  expect(pro).toHaveTextContent("from $20/month · 21,234 credits");
  expect(pro).toHaveTextContent("Member packages $20–$200 each");
  expect(team).toHaveTextContent("from $400/month");
  expect(team).not.toHaveTextContent("21,234 credits");
  expect(team).toHaveTextContent("Member packages $20–$200 each");
  expect(chooser).toHaveTextContent(
    "Choose a paid package for each member in the next step, or select No package.",
  );
  expect(within(chooser).queryByRole("combobox")).not.toBeInTheDocument();
});
test("Plan chooser hides fallback prices and Pro slot counts until billing and catalog resolve", async () => {
  const billingReady = createDeferredPromise<void>(context.signal);
  const catalogReady = createDeferredPromise<void>(context.signal);
  context.mocks.api(billingStatusContract.get, async ({ respond }) => {
    await billingReady.promise;
    return respond(200, {
      ...billing("limited-free-1"),
      proPlanConcurrencyLimit: 2,
    });
  });
  packages(context, catalogReady.promise, 400);
  await openWorkspace(context, "/?settings=billing&billingView=plans");
  const chooser = await screen.findByRole("dialog", { name: "Choose a plan" });
  const pro = await within(chooser).findByRole("article", { name: "Pro plan" });
  const team = within(chooser).getByRole("article", { name: "Team plan" });
  expect(pro).not.toHaveTextContent(/active Okou Computers/);
  expect(team).not.toHaveTextContent(/\$160|\$180/);
  expect(findAction("Start with Pro", chooser)).toBeUndefined();
  expect(findAction("Start with Team", chooser)).toBeUndefined();

  billingReady.resolve();
  catalogReady.resolve();
  await action("Start with Pro", chooser);
  expect(pro).toHaveTextContent("Up to 2 active Okou Computers");
  expect(team).toHaveTextContent("from $400/month");
});
test("Contact sales on the Enterprise plan opens an email to Okou", async () => {
  const mail = externalProtocolHandler("mailto:");
  setBilling(context, () => {
    return billing("limited-free-1");
  });
  packages(context);
  const chooser = await compare();
  await action("Start with Pro", chooser);
  await expect(action("Start with Team", chooser)).resolves.toBeEnabled();
  const enterprise = await within(chooser).findByRole("article", {
    name: "Enterprise plan",
  });
  click(within(enterprise).getByText("Contact sales"));
  expect(mail).toStrictEqual(["mailto:contact@okou.ai"]);
});
const defaultWorkspacePackages = [
  { memberId: "alex", usagePackUsd: 20 },
  { memberId: "beck", usagePackUsd: 20 },
  { memberId: "pending-finance", usagePackUsd: 20 },
] as const;
function workspaceCheckout() {
  setBilling(context, () => {
    return billing("limited-free-1");
  });
  packages(context, Promise.resolve(), 400);
  addParticipants(context);
}
async function checkDefaultPackages() {
  for (const name of ["Alex", "Beck", "invite@example.org"]) {
    const select = await screen.findByRole("combobox", {
      name: "Usage for " + name,
    });
    expect(select).toBeEnabled();
    expect(select).toHaveTextContent("21,234 credits · 6% off");
    click(select);
    await expect(
      screen.findByRole("option", {
        name: "$20 · 21,234 credits · 6% off",
        selected: true,
      }),
    ).resolves.toBeInTheDocument();
    await userEvent.keyboard("{Escape}");
  }
}
test("org-billing-tab-004 A Pro review includes both members and the pending invitation and can be cancelled", async () => {
  workspaceCheckout();
  context.mocks.api(
    billingUsagePackCheckoutContract.create,
    ({ body, respond }) => {
      expect(body.memberUsagePacks).toStrictEqual(defaultWorkspacePackages);
      return respond(200, {
        status: "preview",
        purchaseType: "usage_pack",
        tier: body.tier,
        immediateAmountCents: 6000,
        nextRecurringAmountCents: 6000,
        currency: "usd",
        expiresAt: "2031-01-01T00:00:00.000Z",
        previewToken: "finance-review",
      });
    },
  );
  const chooser = await compare();
  click(await action("Start with Pro", chooser));
  await checkDefaultPackages();
  click(await action("Upgrade to Pro"));
  const review = await screen.findByRole("dialog", { name: "Order summary" });
  expect(review).toHaveTextContent("$60");
  click(await action("Cancel", review));
  await waitFor(() => {
    return expect(review).not.toBeInTheDocument();
  });
  await expect(action("Upgrade to Pro")).resolves.toBeEnabled();
});
test("Team can review just the base fee for members and pending invitations", async () => {
  workspaceCheckout();
  context.mocks.api(
    billingUsagePackCheckoutContract.create,
    ({ body, respond }) => {
      expect(body.tier).toBe("team");
      expect(body.memberUsagePacks).toStrictEqual([
        { memberId: "alex", usagePackUsd: 0 },
        { memberId: "beck", usagePackUsd: 0 },
        { memberId: "pending-finance", usagePackUsd: 0 },
      ]);
      return respond(200, {
        status: "preview",
        purchaseType: "usage_pack",
        tier: body.tier,
        immediateAmountCents: 40_000,
        nextRecurringAmountCents: 40_000,
        currency: "usd",
        expiresAt: "2031-01-01T00:00:00.000Z",
        previewToken: "team-base-review",
      });
    },
  );
  const config = await chooseCard("Team", "Start with Team");
  await expect(
    within(config).findByRole("combobox", { name: "Usage for Alex" }),
  ).resolves.toHaveTextContent("No package");
  click(await action("Upgrade to Team", config));
  const review = await screen.findByRole("dialog", { name: "Order summary" });
  expect(review).toHaveTextContent("$400");
});

test("org-billing-tab-006 Editing Alex and the invited Team member updates both the bill and bonus", async () => {
  workspaceCheckout();
  const chooser = await compare();
  click(await action("Start with Team", chooser));
  expect(
    screen.getByText(
      "Member packages are optional. Any overage uses pay-as-you-go credits.",
    ),
  ).toBeInTheDocument();
  await pick("Alex", /^\$50 ·/);
  await expect(screen.findByText("$450")).resolves.toBeInTheDocument();
  await pick("invite@example.org", /^\$100 ·/);
  await expect(screen.findByText("$550")).resolves.toBeInTheDocument();
  expect(
    screen.getByText("164,320 credits · 14,320 bonus"),
  ).toBeInTheDocument();
  for (const select of screen.getAllByRole("combobox")) {
    expect(select).toBeEnabled();
  }
  await expect(action("Upgrade to Team")).resolves.toBeEnabled();
});
test("org-billing-tab-010 Ending Atom Pro can configure its own package", async () => {
  setBilling(context, () => {
    return {
      ...ending,
      hasSubscription: false,
      subscriptionStatus: "atom_grant",
    };
  });
  packages(context);
  const members = createDeferredPromise<void>(context.signal);
  context.mocks.api(orgMembersContract.members, async ({ respond }) => {
    await members.promise;
    return respond(200, {
      name: "Workspace",
      role: "admin",
      createdAt: april,
      members: [],
    });
  });
  const chooser = await compare();
  const pro = await within(chooser).findByRole("article", { name: "Pro plan" });
  click(await action("Manage", pro));
  const configuration = await screen.findByRole("dialog", {
    name: "Configure member packages",
  });
  expect(
    within(configuration).getByRole("status", { busy: true }),
  ).toHaveTextContent("Pro plan");
  expect(within(configuration).queryByRole("combobox")).not.toBeInTheDocument();
  members.resolve();
  await expect(
    screen.findByRole("combobox", { name: "Usage for Alex" }),
  ).resolves.toHaveTextContent("21,234 credits");
  expect(screen.getByRole("group", { name: "Member usage" })).toHaveTextContent(
    "$20/month",
  );
  await expect(action("Configure member packages")).resolves.toBeEnabled();
  expect(findAction("Upgrade to Pro")).toBeUndefined();
});
async function reviewSlots(mode: "existing" | "manual") {
  setBilling(context, () => {
    return billing("team", {
      concurrencyPurchaseReviewAvailable: true,
      concurrencyUnitAmountCents: 4200,
    });
  });
  context.mocks.api(
    billingConcurrencyCheckoutContract.preview,
    ({ respond, body }) => {
      const free = mode === "existing" || body.promotionCode === "SLOTS";
      return respond(200, {
        currentQuantity: 0,
        targetQuantity: body.quantity,
        immediateAmountCents: free ? 0 : 2100,
        nextRecurringAmountCents: free ? 0 : 4200,
        currency: "usd",
        paymentMethodPreviewToken: free ? "free" : "original",
        ...(mode === "existing"
          ? {
              subtotalCents: 4200,
              appliedDiscounts: [
                {
                  name: "Team benefit",
                  duration: "forever" as const,
                  amountCents: 4200,
                },
              ],
            }
          : { promotionCodesEnabled: true as const }),
        ...(body.promotionCode
          ? {
              promotion: {
                code: body.promotionCode,
                subtotalCents: 4200,
                discountCents: 4200,
                duration: "forever" as const,
                months: null,
              },
            }
          : {}),
      });
    },
  );
  await openWorkspace(context);
  click(await action("Increase active limit"));
  const buy = await screen.findByRole("dialog", {
    name: "Increase active limit",
  });
  click(await action("Review purchase", buy));
  const review = await screen.findByRole("dialog", {
    name: "Review cloud computer purchase",
  });
  return review;
}
function expectFreeSlots(review: HTMLElement) {
  expect(review).toHaveTextContent("−$42.00");
  expect(review).toHaveTextContent("Your discount applies every month.");
  expect(review).toHaveTextContent("$0.00/month");
  expect(review).toHaveTextContent("Due today$0.00");
}
test("org-billing-tab-051 An inherited slot discount is read only", async () => {
  const review = await reviewSlots("existing");
  expect(review).toHaveTextContent("Subtotal$42.00");
  expect(review).toHaveTextContent("Team benefit");
  expect(findAction("Remove promotion code", review)).toBeUndefined();
  expectFreeSlots(review);
});
test("org-billing-tab-053 Adding and removing a slot promotion refreshes both amounts", async () => {
  const review = await reviewSlots("manual");
  click(await action("Add promotion code", review));
  await fill(
    await within(review).findByRole("textbox", { name: "Promotion code" }),
    "SLOTS",
  );
  await expect(
    action("Pay and add cloud computers", review),
  ).resolves.toBeDisabled();
  click(await action("Apply", review));
  await within(review).findByText("SLOTS");
  expectFreeSlots(review);
  click(await action("Remove promotion code", review));
  await within(review).findByText("$42.00/month");
  expect(review).toHaveTextContent("Due today$21.00");
});
test("org-billing-tab-054 The billing overview omits invoice details", async () => {
  setBilling(context, () => {
    return billing("team", { currentPeriodEnd: april });
  });
  context.mocks.api(billingUsagePackManagementContract.get, ({ respond }) => {
    return respond(200, {
      tier: "team",
      allocations: [allocation("alex", 200)],
      currentPeriodEnd: april,
      currentPricing: {
        currency: "usd",
        monthlyAmountCents: 0,
        appliedDiscounts: [],
        renewal: {
          lines: [
            { kind: "plan", quantity: 1, amountCents: 16_000 },
            { kind: "slots", quantity: 90, amountCents: 900_000 },
            { kind: "packages", quantity: 11, amountCents: 220_000 },
          ],
          subtotalCents: 1_136_000,
          appliedDiscounts: [
            {
              name: "100% Free Forever",
              percentOff: 100,
              duration: "forever",
              amountCents: 1_136_000,
            },
          ],
          totalCents: 0,
          amountDueCents: 0,
        },
      },
    });
  });
  await openWorkspace(context);
  await action("Compare all plans");
  const summary = screen.getByText("Team plan").closest("section");
  expect(summary).not.toHaveTextContent("100% Free Forever");
  expect(summary).not.toHaveTextContent("Subtotal");
  expect(summary).not.toHaveTextContent("$11,360.00");
});
test("org-billing-tab-052 Keep catalog totals until the discounted confirmation", async () => {
  packages(context);
  setBilling(context, () => {
    return billing("pro");
  });
  context.mocks.api(billingUsagePackManagementContract.get, ({ respond }) => {
    return respond(200, {
      tier: "pro",
      currentPeriodEnd: april,
      allocations: [allocation("alex", 20)],
      currentPricing: {
        monthlyAmountCents: 0,
        currency: "usd",
        appliedDiscounts: [
          { name: "Team benefit", amountCents: 2000, duration: "forever" },
        ],
      },
    });
  });
  const dialog = await compare();
  const card = await within(dialog).findByRole("article", { name: "Pro plan" });
  expect(card).not.toHaveTextContent("Team benefit");
  expect(card).toHaveTextContent("from $20/month");
  expect(card).not.toHaveTextContent("Monthly total");
  click(await action("Manage", card));
  const config = await screen.findByRole("dialog", {
    name: "Configure member packages",
  });
  const total = await within(config).findByText("Monthly total");
  expect(total.parentElement).toHaveTextContent("$20/month");
  expect(config).not.toHaveTextContent("Team benefit");
  expect(config).not.toHaveTextContent("−$20.00");
  context.mocks.api(
    billingUsagePackManagementContract.previewSubscriptionChange,
    ({ respond }) => {
      return respond(200, {
        changeId,
        sourceTier: "pro",
        targetTier: "pro",
        immediateAmountCents: 0,
        nextRecurringAmountCents: 0,
        currency: "usd",
        effectiveAt: april,
        prorationDate: april,
        expiresAt: april,
        nextBillingDate: april,
        subtotalCents: 5000,
        appliedDiscounts: [
          {
            name: "Team benefit",
            percentOff: 100,
            amountCents: 5000,
            duration: "forever",
          },
        ],
      });
    },
  );
  await pick("Alex", /^\$50 ·/);
  click(await action("Confirm", config));
  const review = await screen.findByRole("dialog", {
    name: "Review package change",
  });
  await within(review).findByText("Team benefit");
  expect(review).toHaveTextContent("Subtotal");
  expect(review).toHaveTextContent("−$50.00");
  expect(review).toHaveTextContent("100% off · Forever");
  expect(findAction("Remove promotion code", review)).toBeUndefined();
});
test("org-billing-tab-031 Five slots have distinct quoted and payable amounts", async () => {
  setBilling(context, () => {
    return billing("team", {
      concurrencyPurchaseReviewAvailable: true,
      concurrencyUnitAmountCents: 4200,
    });
  });
  let purchased: number | undefined;
  context.mocks.api(
    billingConcurrencyCheckoutContract.preview,
    ({ respond, body }) => {
      return respond(200, {
        currentQuantity: 0,
        targetQuantity: body.quantity,
        immediateAmountCents: 12_000,
        nextRecurringAmountCents: 36_000,
        currency: "usd",
      });
    },
  );
  context.mocks.api(
    billingConcurrencyCheckoutContract.create,
    ({ respond, body }) => {
      purchased = body.quantity;
      return respond(200, { url: body.successUrl });
    },
  );
  await openWorkspace(context);
  click(await action("Increase active limit"));
  const buy = await screen.findByRole("dialog", {
    name: "Increase active limit",
  });
  const slots = within(buy).getByRole("textbox", { name: "Cloud computers" });
  await fill(slots, "");
  await expect(action("Review purchase", buy)).resolves.toBeDisabled();
  await fill(slots, "5");
  expect(buy).toHaveTextContent("$210/month");
  click(await action("Review purchase", buy));
  const review = await screen.findByRole("dialog", {
    name: "Review cloud computer purchase",
  });
  expect(review).toHaveTextContent("Due today$120.00");
  expect(review).toHaveTextContent("$360.00/month");
  click(await action("Pay and add cloud computers", review));
  await expect(
    screen.findByText(
      "Cloud computers added. Your new cloud computers will become available after Stripe confirms the subscription.",
    ),
  ).resolves.toBeInTheDocument();
  expect(purchased).toBe(5);
  await waitFor(() => {
    return expect(review).not.toBeInTheDocument();
  });
});
test("org-billing-tab-035 Confirming cancellation hands the browser a checkout with the Pro cancellation return marker", async () => {
  const navigation = context.mocks.browser.locationAssign();
  let back: string | undefined;
  setBilling(context, () => {
    return billing("pro");
  });
  context.mocks.api(billingDowngradeContract.create, ({ body, respond }) => {
    back = body.returnUrl;
    return respond(200, {
      status: "payment_method_required",
      checkoutUrl: checkout,
    });
  });
  await openWorkspace(context);
  click(await action("Downgrade"));
  const cancel = await screen.findByRole("dialog", { name: "Downgrade plan" });
  click(await action("Cancel subscription", cancel));
  await waitFor(() => {
    return expect(navigation.calls).toContain(checkout);
  });
  expect(new URL(back ?? "").searchParams.get("billing_pending")).toBe(
    "downgrade-limited-free-1",
  );
  await waitFor(() => {
    return expect(cancel).not.toBeInTheDocument();
  });
});
test.each([
  [
    "org-billing-tab-036",
    "downgrade-limited-free-1",
    ending,
    "Cancellation scheduled. Your current plan stays active until Apr 1, 2026.",
  ],
  ["org-billing-tab-038", "restore", billing("pro"), restored],
] as const)(
  "%s Billing reconciles the %s return",
  async (_id, marker, status, notice) => {
    setBilling(context, () => {
      return status;
    });
    await openWorkspace(
      context,
      "/?settings=billing&billing_pending=" + marker,
    );
    await expect(screen.findByText(notice)).resolves.toBeInTheDocument();
    await expect(
      screen.findByRole("heading", { name: "Billing" }),
    ).resolves.toBeInTheDocument();
    const params = new URL(window.location.href).searchParams;
    expect(params.get("settings")).toBe("billing");
    expect(params.has("billing_pending")).toBeFalsy();
  },
);
test("org-billing-tab-037 Payment handoff precedes the restored-plan notification", async () => {
  let status = { ...ending, canRestorePlan: true };
  let back: string | undefined;
  setBilling(context, () => {
    return status;
  });
  const navigation = context.mocks.browser.locationAssign();
  context.mocks.api(billingRestoreContract.create, ({ body, respond }) => {
    back = body.returnUrl;
    return respond(200, {
      status: "payment_method_required",
      checkoutUrl: checkout,
    });
  });
  await openWorkspace(context);
  click(await action("Restore plan"));
  const confirm = await screen.findByRole("dialog", {
    name: "Restore Pro plan?",
  });
  click(await action("Restore plan", confirm));
  await waitFor(() => {
    return expect(navigation.calls).toContain(checkout);
  });
  expect(new URL(back ?? "").searchParams.get("billing_pending")).toBe(
    "restore",
  );
  await waitFor(() => {
    return expect(confirm).not.toBeInTheDocument();
  });
  expect(screen.queryByText(restored)).not.toBeInTheDocument();
  status = billing("pro");
  context.mocks.ably.trigger("billing:changed", {});
  await expect(screen.findByText(restored)).resolves.toBeInTheDocument();
});
test("org-billing-tab-039 A nonrestorable cancellation identifies the expiring Pro plan", async () => {
  setBilling(context, () => {
    return ending;
  });
  await openWorkspace(context);
  await expect(
    screen.findByText(
      "Your Pro plan has been cancelled and will end on Apr 1, 2026.",
    ),
  ).resolves.toBeInTheDocument();
  expect(findAction("Restore plan")).toBeUndefined();
});

const changeId = "31f83f9d-d073-4f45-8de3-7b8ee0d63eb0";
function allocation(
  memberId: string,
  usagePackUsd: UsagePackUsd,
  pendingChange: UsagePackManagementResponse["allocations"][number]["pendingChange"] = null,
) {
  return {
    id:
      memberId === "alex"
        ? "ff83eae2-2408-49a7-b703-83f8abaff731"
        : "afc32d4d-cbe6-403c-acb5-49071c362ec9",
    memberId,
    usagePackUsd,
    currentPeriodEnd: april,
    pendingChange,
  };
}
function managedPackages(
  tier: "team" | "pro",
  read: () => UsagePackManagementResponse["allocations"],
  currentPeriodEnd: string,
) {
  context.mocks.api(billingUsagePackManagementContract.get, ({ respond }) => {
    return respond(200, {
      tier,
      currentPeriodEnd,
      allocations: read(),
    });
  });
}
function changes(
  tier: "pro" | "team",
  allocations: UsagePackManagementResponse["allocations"],
  status = billing(tier),
) {
  packages(context, Promise.resolve(), 400);
  setBilling(context, () => {
    return status;
  });
  let rows = allocations;
  let requested: UsagePackUsd | 0 | undefined;
  managedPackages(
    tier,
    () => {
      return rows;
    },
    april,
  );
  context.mocks.api(
    billingUsagePackManagementContract.previewSubscriptionChange,
    ({ body, respond }) => {
      requested = body.memberUsagePacks.find((p) => {
        return p.memberId === "alex";
      })?.usagePackUsd;
      return respond(200, {
        changeId,
        sourceTier: tier,
        targetTier: body.targetTier,
        immediateAmountCents: 0,
        nextRecurringAmountCents:
          ((body.targetTier === "team" ? 400 : 0) + (requested ?? 0)) * 100,
        currency: "usd",
        effectiveAt: april,
        prorationDate: april,
        expiresAt: april,
      });
    },
  );
  context.mocks.api(
    billingUsagePackManagementContract.confirmSubscriptionChange,
    ({ body, respond }) => {
      const current = rows.find((p) => {
        return p.memberId === "alex";
      });
      if (body.changeId !== changeId || !requested || !current) {
        throw new Error("Missing reviewed package");
      }
      rows = [
        allocation(
          "alex",
          current.usagePackUsd,
          requested === current.usagePackUsd
            ? null
            : {
                id: changeId,
                kind: "downgrade",
                status: "scheduled",
                targetUsagePackUsd: requested,
                effectiveAt: april,
              },
        ),
      ];
      return respond(200, {
        status: "scheduled",
        effectiveAt: april,
        hostedInvoiceUrl: null,
      });
    },
  );
}
async function chooseCard(plan: string, choice: string) {
  const dialog = await compare();
  const card = await within(dialog).findByRole("article", {
    name: plan + " plan",
  });
  click(await action(choice, card));
  return screen.findByRole("dialog", { name: "Configure member packages" });
}
test("org-billing-tab-015 A retained removal for a departed member does not block Alex's package change", async () => {
  changes("pro", [
    allocation("alex", 20),
    allocation("former", 50, {
      id: changeId,
      kind: "removal",
      status: "scheduled",
      targetUsagePackUsd: null,
      effectiveAt: april,
    }),
  ]);
  const dialog = await chooseCard("Pro", "Manage");
  const alex = await within(dialog).findByRole("combobox", {
    name: "Usage for Alex",
  });
  expect(alex).toBeEnabled();
  expect(within(dialog).getAllByRole("combobox")).toHaveLength(1);
  expect(within(dialog).queryByText("former")).not.toBeInTheDocument();
  await pick("Alex", /^\$50 ·/);
  await expect(action("Confirm", dialog)).resolves.toBeEnabled();
});
function pendingPrice(current: UsagePackUsd) {
  changes("pro", [
    allocation("alex", current, {
      id: changeId,
      kind: "downgrade",
      status: "scheduled",
      targetUsagePackUsd: 50,
      effectiveAt: april,
    }),
  ]);
}
async function comparison(price: number) {
  const trigger = await action("Subscription comparison: $" + price + "/month");
  await userEvent.hover(trigger);
  return screen.findByRole("table", {
    name: "Current and new subscription comparison",
  });
}
function amounts(table: HTMLElement, label: string, from: string, to: string) {
  const row = within(table).getByText(label, { selector: "th" }).closest("tr")!;
  const values = queryAllByRoleFast("cell", row);
  expect(
    values.map((cell) => {
      return cell.textContent;
    }),
  ).toStrictEqual([from, to]);
}
test("org-billing-tab-016 Restoring Alex's original package clears the April downgrade", async () => {
  pendingPrice(100);
  const config = await chooseCard("Pro", "Manage");
  await expect(
    within(config).findByText("Downgrades to $50 on Apr 1, 2026."),
  ).resolves.toBeInTheDocument();
  expect(within(config).getByText("Downgrade scheduled")).toBeInTheDocument();
  expect(findAction("Restore", config)).toBeUndefined();
  expect(findAction("Confirm", config)).toBeUndefined();
  await pick("Alex", /^\$100 ·/);
  const table = await comparison(100);
  amounts(table, "Member packages", "$50", "$100");
  click(await action("Restore", config));
  const review = await screen.findByRole("dialog", {
    name: "Review package change",
  });
  click(await action("Confirm", review));
  await expect(
    screen.findByText("Subscription change confirmed."),
  ).resolves.toBeInTheDocument();
  const select = await screen.findByRole("combobox", {
    name: "Usage for Alex",
  });
  await waitFor(() => {
    return expect(select).toHaveTextContent("109,999 credits");
  });
  await waitFor(() => {
    return expect(
      screen.queryByText("Downgrade scheduled"),
    ).not.toBeInTheDocument();
  });
  expect(findAction("Restore")).toBeUndefined();
  expect(findAction("Confirm")).toBeUndefined();
});
test("org-billing-tab-017 A second selection replaces the scheduled amount for the same member", async () => {
  pendingPrice(200);
  const dialog = await chooseCard("Pro", "Manage");
  await expect(
    within(dialog).findByText("Downgrades to $50 on Apr 1, 2026."),
  ).resolves.toBeInTheDocument();
  await pick("Alex", /^\$20 ·/);
  await expect(
    within(dialog).findByText("Downgrades to $20 on Apr 1, 2026."),
  ).resolves.toBeInTheDocument();
  await pick("Alex", /^\$100 ·/);
  await expect(
    within(dialog).findByText("Downgrades to $100 on Apr 1, 2026."),
  ).resolves.toBeInTheDocument();
  expect(
    within(dialog).queryByText("Downgrades to $50 on Apr 1, 2026."),
  ).not.toBeInTheDocument();
  click(await action("Confirm", dialog));
  const review = await screen.findByRole("dialog", {
    name: "Review package change",
  });
  click(await action("Confirm", review));
  await expect(
    screen.findByText("Subscription change confirmed."),
  ).resolves.toBeInTheDocument();
  await expect(
    screen.findByText("Downgrade scheduled"),
  ).resolves.toBeInTheDocument();
  expect(
    screen.getByText("Downgrades to $100 on Apr 1, 2026."),
  ).toBeInTheDocument();
});
test("Team can review removing its last package without changing plans", async () => {
  changes("team", [allocation("alex", 20)]);
  const dialog = await chooseCard("Team", "Manage");
  await pick("Alex", "No package");
  amounts(await comparison(400), "Monthly total", "$420/month", "$400/month");
  click(await action("Confirm", dialog));
  const review = await screen.findByRole("dialog", {
    name: "Review package change",
  });
  expect(review).toHaveTextContent("$400");
});

test("org-billing-tab-022 A sole member needs a paid package before Team can downgrade", async () => {
  changes("team", [allocation("alex", 20)]);
  const dialog = await chooseCard("Pro", "Downgrade");
  await pick("Alex", "No package");
  const requirement =
    "Select a paid package for at least one member to continue.";
  await expect(
    within(dialog).findByText(requirement),
  ).resolves.toBeInTheDocument();
  await expect(action("Confirm", dialog)).resolves.toBeDisabled();
  await pick("Alex", /^\$20 ·/);
  expect(within(dialog).queryByText(requirement)).not.toBeInTheDocument();
  click(await action("Confirm", dialog));
  await expect(
    screen.findByRole("dialog", { name: "Review package change" }),
  ).resolves.toBeInTheDocument();
});
test("org-billing-tab-023 Reviewing the April Team downgrade preserves the billing address on confirmation", async () => {
  changes(
    "team",
    [allocation("alex", 20)],
    billing("team", {
      currentPeriodEnd: april,
      scheduledChange: {
        type: "downgrade",
        targetTier: "pro",
        effectiveDate: april,
      },
    }),
  );
  const dialog = await chooseCard("Pro", "Downgrade");
  const url = window.location.href;
  const table = await comparison(20);
  amounts(table, "Monthly total", "$420/month", "$20/month");
  expect(
    within(dialog).getByText(
      "Lower package starts Apr 1, 2026 · Existing credits remain available until they expire",
    ),
  ).toBeInTheDocument();
  click(await action("Confirm", dialog));
  const review = await screen.findByRole("dialog", {
    name: "Review package change",
  });
  expect(within(review).queryByText("Due now")).not.toBeInTheDocument();
  expect(review).toHaveTextContent("$20/month");
  click(await action("Confirm", review));
  await expect(
    screen.findByText("Subscription change confirmed."),
  ).resolves.toBeInTheDocument();
  expect(window.location.href).toBe(url);
});
test("org-billing-tab-024 An ending Team plan can switch to Pro directly from plan selection", async () => {
  const may = "2026-05-01T12:00:00.000Z";
  setBilling(context, () => {
    return billing("team", { cancelAtPeriodEnd: true, currentPeriodEnd: may });
  });
  packages(context);
  managedPackages(
    "team",
    () => {
      return [allocation("alex", 20)];
    },
    may,
  );
  let target: string | undefined;
  context.mocks.api(billingDowngradeContract.create, ({ body, respond }) => {
    target = body.targetTier;
    return respond(200, { success: true, effectiveDate: may });
  });
  const chooser = await compare();
  const pro = await within(chooser).findByRole("article", { name: "Pro plan" });
  click(await action("Downgrade", pro));
  const confirm = await screen.findByRole("dialog", { name: "Downgrade plan" });
  expect(confirm).toHaveTextContent("Downgrade to Pro?");
  expect(
    screen.queryByRole("combobox", { name: "Usage for Alex" }),
  ).not.toBeInTheDocument();
  click(await action("Downgrade to Pro", confirm));
  await expect(
    screen.findByText(
      "Downgrade scheduled. Your current plan stays active until May 1, 2026.",
    ),
  ).resolves.toBeInTheDocument();
  expect(target).toBe("pro");
});

const september = "2026-09-01T12:00:00.000Z";
function conversion(
  status: "eligible" | "previewed" | "scheduled" = "eligible",
  catalogReady?: () => Promise<void>,
) {
  packages(context, catalogReady);
  setBilling(context, () => {
    return billing("team", { currentPeriodEnd: september });
  });
  context.mocks.data.orgMembers({
    members: [
      {
        userId: "beck",
        firstName: "Beck",
        lastName: null,
        email: "beck@example.org",
        imageUrl: "",
        role: "member",
        joinedAt: "2025-10-01T12:00:00Z",
      },
    ],
  });
  let state: UsagePackMigrationStateResponse = {
    tier: "team",
    targetTier: status === "eligible" ? null : "team",
    status,
    migrationId: status === "eligible" ? null : changeId,
    effectiveAt: september,
    hostedInvoiceUrl: null,
    ...(status !== "eligible"
      ? {
          configuration: {
            tier: "team",
            memberUsagePacks:
              status === "previewed"
                ? []
                : [
                    { memberId: "alex", usagePackUsd: 20 },
                    { memberId: "beck", usagePackUsd: 50 },
                  ],
            currency: "usd",
            recurringAmountCents: status === "previewed" ? 16_000 : 22_950,
          },
        }
      : {}),
  };
  const terms = (tier: "pro" | "team") => {
    return {
      migrationId: changeId,
      tier: "team" as const,
      targetTier: tier,
      currentRecurringAmountCents: 20_000,
      nextRecurringAmountCents: tier === "team" ? 22_950 : 7000,
      recurringDifferenceCents: tier === "team" ? 2950 : -13_000,
      currency: "usd",
      purchasedCredits: 70_000,
      bonusCredits: 5555,
      totalCredits: 75_555,
      effectiveAt: september,
      expiresAt: september,
    };
  };
  context.mocks.api(billingUsagePackMigrationContract.get, ({ respond }) => {
    return respond(200, state);
  });
  context.mocks.api(
    billingUsagePackMigrationContract.preview,
    ({ respond, body }) => {
      return respond(200, terms(body.targetTier));
    },
  );
  context.mocks.api(
    billingUsagePackMigrationContract.confirm,
    ({ respond, params }) => {
      if (params.migrationId !== changeId) {
        throw new Error("Unknown conversion");
      }
      state = {
        ...state,
        targetTier: "team",
        status: "scheduled",
        migrationId: changeId,
      };
      return respond(200, {
        status: "scheduled",
        effectiveAt: september,
        hostedInvoiceUrl: null,
      });
    },
  );
  context.mocks.api(
    billingUsagePackMigrationContract.previewRevision,
    ({ respond, body }) => {
      return respond(200, {
        ...terms(body.targetTier),
        previewToken: "revision-finance",
      });
    },
  );
  context.mocks.api(
    billingUsagePackMigrationContract.confirmRevision,
    ({ respond, body }) => {
      if (body.previewToken !== "revision-finance") {
        throw new Error("Missing revision preview");
      }
      state = {
        ...state,
        targetTier: body.targetTier,
        configuration: {
          tier: body.targetTier,
          memberUsagePacks: body.memberUsagePacks,
          recurringAmountCents: 7000,
          currency: "usd",
        },
      };
      return respond(200, {
        status: "scheduled",
        effectiveAt: september,
        hostedInvoiceUrl: null,
      });
    },
  );
}
test.each(["Team", "Pro"] as const)(
  "A %s conversion waits for refreshed package prices before confirmation",
  async (tier) => {
    const refreshed = createDeferredPromise<void>(context.signal);
    let refreshing = false;
    conversion("eligible", () => {
      return refreshing ? refreshed.promise : Promise.resolve();
    });
    const config = await chooseCard(tier, "Convert plan");
    if (tier === "Team") {
      await pick("Alex", /^\$20 ·/);
    }
    await pick("Beck", /^\$50 ·/);
    click(await action("Review conversion", config));
    const review = await screen.findByRole("dialog", {
      name: "Review plan conversion",
    });
    await expect(action("Confirm", review)).resolves.toBeEnabled();
    expect(review).toHaveTextContent("Member packages$70");

    refreshing = true;
    context.mocks.ably.trigger("billing:changed", {});
    await expect(
      within(review).findByRole("status", { busy: true }),
    ).resolves.toBeInTheDocument();
    expect(findAction("Confirm", review)).toBeUndefined();

    refreshed.resolve();
    await expect(action("Confirm", review)).resolves.toBeEnabled();
    expect(review).toHaveTextContent("Member packages$70");
    expect(review).toHaveTextContent(
      tier === "Team" ? "$229.50/month" : "$70/month",
    );
  },
);
test("org-billing-tab-011 / org-billing-tab-012 Reviewing and confirming the new Team bill keeps Legacy active until September", async () => {
  conversion();
  const config = await chooseCard("Team", "Convert plan");
  for (const member of ["Alex", "Beck"]) {
    await expect(
      within(config).findByRole("combobox", { name: `Usage for ${member}` }),
    ).resolves.toHaveTextContent("No package");
  }
  await expect(action("Review conversion", config)).resolves.toBeEnabled();
  await pick("Alex", /^\$20 ·/);
  await expect(action("Review conversion", config)).resolves.toBeEnabled();
  await pick("Beck", /^\$50 ·/);
  const table = await comparison(230);
  for (const [label, from, to] of [
    ["Plan", "TeamLegacy", "Team"],
    ["Member packages", "$0", "$70"],
    ["Active Okou Computer limit", "10", "10"],
    ["Purchased credits", "120,000", "70,000"],
    ["Bonus credits", "0", "5,555"],
    ["Monthly total", "$200/month", "$230/month"],
  ]) {
    amounts(table, label, from, to);
  }
  click(await action("Review conversion", config));
  const review = await screen.findByRole("dialog", {
    name: "Review plan conversion",
  });
  for (const value of [
    "Team plan",
    "$160",
    "$70",
    "75,555",
    "5,555 bonus included",
    "10 Okou Computers",
    "$229.50",
    "Sep 1, 2026",
  ]) {
    expect(review).toHaveTextContent(value);
  }
  const confirm = await action("Confirm", review);
  expect(confirm).toBeEnabled();
  click(confirm);
  await expect(
    screen.findByText("Subscription change confirmed."),
  ).resolves.toBeInTheDocument();
  await expect(
    screen.findByText("Switches to Team on Sep 1, 2026"),
  ).resolves.toBeInTheDocument();
  expect(screen.getByText("Legacy")).toBeInTheDocument();
  expect(
    screen.queryByText(/^Conversion scheduled for/),
  ).not.toBeInTheDocument();
});
test("A single-member workspace can review an untouched $20 Pro conversion", async () => {
  conversion();
  context.mocks.data.orgMembers({ members: [] });
  const config = await chooseCard("Pro", "Convert plan");
  amounts(await comparison(20), "Monthly total", "$200/month", "$20/month");
  await expect(action("Review conversion", config)).resolves.toBeEnabled();
});
test("An untouched Pro conversion includes both members and the pending invitation at the normal checkout price", async () => {
  conversion();
  addParticipants(context);
  const previewId = "78389c42-3de0-4fa6-96fe-8cee9863ce93";
  context.mocks.api(
    billingUsagePackMigrationContract.preview,
    ({ body, respond }) => {
      expect(body).toStrictEqual({
        targetTier: "pro",
        memberUsagePacks: defaultWorkspacePackages,
      });
      return respond(200, {
        migrationId: previewId,
        tier: "team",
        targetTier: "pro",
        currentRecurringAmountCents: 20_000,
        nextRecurringAmountCents: 6000,
        recurringDifferenceCents: -14_000,
        currency: "usd",
        purchasedCredits: 60_000,
        bonusCredits: 3702,
        totalCredits: 63_702,
        effectiveAt: september,
        expiresAt: september,
      });
    },
  );
  context.mocks.api(
    billingUsagePackMigrationContract.confirm,
    ({ params, respond }) => {
      expect(params.migrationId).toBe(previewId);
      return respond(200, {
        status: "scheduled",
        effectiveAt: september,
        hostedInvoiceUrl: null,
      });
    },
  );
  const config = await chooseCard("Pro", "Convert plan");
  await checkDefaultPackages();
  amounts(await comparison(60), "Monthly total", "$200/month", "$60/month");
  click(await action("Review conversion", config));
  const review = await screen.findByRole("dialog", {
    name: "Review plan conversion",
  });
  expect(review).toHaveTextContent("$60");
  click(await action("Confirm", review));
  await expect(
    screen.findByText("Subscription change confirmed."),
  ).resolves.toBeInTheDocument();
});
test("A legacy all-free preview can be replaced with a paid conversion after reopening billing", async () => {
  conversion("previewed");
  const config = await chooseCard("Pro", "Convert plan");
  await expect(action("Review conversion", config)).resolves.toBeDisabled();
  await pick("Alex", /^\$20 ·/);
  click(await action("Review conversion", config));
  await expect(
    screen.findByRole("dialog", { name: "Review plan conversion" }),
  ).resolves.toBeInTheDocument();
});
test("org-billing-tab-013 A scheduled Team conversion can be revised to Pro after leaving unchanged settings", async () => {
  conversion("scheduled");
  addParticipants(context);
  const config = await chooseCard("Team", "Manage");
  await expect(
    within(config).findByRole("combobox", { name: "Usage for Beck" }),
  ).resolves.toHaveTextContent("54,321");
  await expect(
    within(config).findByRole("combobox", {
      name: "Usage for invite@example.org",
    }),
  ).resolves.toHaveTextContent("No package");
  expect(findAction("Review conversion", config)).toBeUndefined();
  click(await action("Back", config));
  const pro = await screen.findByRole("article", { name: "Pro plan" });
  click(await action("Downgrade", pro));
  const revision = await screen.findByRole("dialog", {
    name: "Configure member packages",
  });
  await pick("Alex", "No package");
  await pick("Beck", "No package");
  await expect(action("Review conversion", revision)).resolves.toBeDisabled();
  await pick("Alex", /^\$20 ·/);
  await expect(action("Review conversion", revision)).resolves.toBeEnabled();
  await pick("Beck", /^\$50 ·/);
  click(await action("Review conversion", revision));
  const review = await screen.findByRole("dialog", {
    name: "Review plan conversion",
  });
  expect(review).toHaveTextContent("Pro plan");
  click(await action("Confirm", review));
  await expect(
    screen.findByText("Switches to Pro on Sep 1, 2026"),
  ).resolves.toBeInTheDocument();
});
test("org-billing-tab-028 Restoring a scheduled slot reduction leaves the ending Team plan alone", async () => {
  const june = "2026-06-01T12:00:00.000Z";
  let scheduled: number | null = null;
  setBilling(context, () => {
    return billing("team", {
      cancelAtPeriodEnd: true,
      canRestorePlan: true,
      currentPeriodEnd: june,
      concurrencyUnitAmountCents: 4200,
      concurrencySubscriptions: [
        {
          id: "sub_capacity",
          quantity: 5,
          canReduce: false,
          canChangeInApp: true,
          cancelAtPeriodEnd: false,
          currentPeriodEnd: june,
          scheduledQuantity: scheduled,
          scheduledChangeAt: scheduled ? june : null,
        },
      ],
    });
  });
  context.mocks.api(
    billingConcurrencySubscriptionContract.previewChange,
    ({ respond, body }) => {
      return respond(200, {
        currentQuantity: 5,
        targetQuantity: body.quantity,
        immediateAmountCents: 4200,
        nextRecurringAmountCents: 25_200,
        currency: "usd",
      });
    },
  );
  context.mocks.api(
    billingConcurrencySubscriptionContract.restore,
    ({ respond }) => {
      scheduled = null;
      return respond(200, { success: true });
    },
  );
  await openWorkspace(context);
  click(await action("Change"));
  const edit = await screen.findByRole("dialog", {
    name: "Manage active limit",
  });
  await expect(
    action("Decrease cloud computer count", edit),
  ).resolves.toBeDisabled();
  expect(findAction("Cancel entire subscription", edit)).toBeUndefined();
  click(await action("Increase cloud computer count", edit));
  expect(
    within(edit).getByRole("textbox", { name: "Cloud computers" }),
  ).toHaveValue("6");
  click(await action("Review change", edit));
  const review = await screen.findByRole("dialog", {
    name: "Review cloud computer change",
  });
  expect(review).toHaveTextContent("$252");
  click(await action("Cancel", review));
  click(await action("Restore Team plan"));
  const plan = await screen.findByRole("dialog", {
    name: "Restore Team plan?",
  });
  expect(plan).toHaveTextContent(
    "Your cloud computer subscription (5 Okou Computers) will remain active and continue renewing with your plan.",
  );
  click(await action("Cancel", plan));
  await expect(action("Change")).resolves.toBeEnabled();
  scheduled = 3;
  context.mocks.ably.trigger("billing:changed", {});
  await expect(
    screen.findByText("Changes to 3 Okou Computers on Jun 1, 2026"),
  ).resolves.toBeInTheDocument();
  click(await action("Restore cloud computers"));
  const confirm = await screen.findByRole("dialog", {
    name: "Restore cloud computer subscription?",
  });
  click(await action("Restore cloud computers", confirm));
  await expect(
    screen.findByText("Cloud computer subscription restored."),
  ).resolves.toBeInTheDocument();
  await expect(action("Change")).resolves.toBeEnabled();
  expect(
    screen.getByText(
      "Your Team plan has been cancelled and will end on Jun 1, 2026.",
    ),
  ).toBeInTheDocument();
});

test("The free workspace can buy a one-time credit pack", async () => {
  setBilling(context, () => {
    return billing("limited-free-1");
  });
  let receivedCredits: number | undefined;
  context.mocks.api(
    billingCreditCheckoutContract.create,
    ({ body, respond }) => {
      expect(body).not.toHaveProperty("autoRecharge");
      receivedCredits = body.credits;
      return respond(200, { url: checkout });
    },
  );
  await openWorkspace(context);
  await screen.findByRole("heading", { name: "Buy credits" });
  expect(screen.queryByLabelText("Enable auto-recharge")).toBeNull();
  expect(screen.queryByRole("heading", { name: "Cloud computers" })).toBeNull();
  const quickBuy = await action("Quick buy $20.00");
  await waitFor(() => {
    expect(quickBuy).toBeEnabled();
  });
  click(quickBuy);
  await waitFor(() => {
    expect(window.location.href).toBe(checkout);
  });
  expect(receivedCredits).toBe(20_000);
});
test.each(["Upgrade", "Downgrade", "Manage"] as const)(
  "org-billing-tab-055 %s requotes the selected configuration before confirming",
  async (choice) => {
    const tier = choice === "Downgrade" ? "team" : "pro";
    const target = choice === "Upgrade" ? "team" : "pro";
    const price =
      choice === "Upgrade" ? 18_000 : choice === "Manage" ? 5000 : 2000;
    const due = choice === "Upgrade" ? 8000 : choice === "Manage" ? 1500 : 0;
    changes(tier, [allocation("alex", 20)]);
    const discountedId = "fbf1e04e-bb97-491c-901d-2bc11de5d473";
    let confirmed = "";
    let stale = true;
    context.mocks.api(
      billingUsagePackManagementContract.previewSubscriptionChange,
      ({ body, respond }) => {
        if (body.promotionCode === "INVALID") {
          return respond(400, {
            error: { message: "Invalid code", code: "BAD_REQUEST" },
          });
        }
        const applied = body.promotionCode === "HALF";
        return respond(200, {
          changeId: applied ? discountedId : changeId,
          sourceTier: tier,
          targetTier: target,
          currency: "usd",
          effectiveAt: april,
          prorationDate: april,
          expiresAt: april,
          nextBillingDate: april,
          immediateAmountCents: applied ? due / 2 : due,
          nextRecurringAmountCents: applied ? price / 2 : price,
          promotionCodesEnabled: true,
          paymentMethodPreviewToken: applied ? "updated" : "original",
          ...(applied
            ? {
                promotion: {
                  code: "HALF",
                  duration: "forever" as const,
                  months: null,
                  percentOff: 50,
                  subtotalCents: price,
                  discountCents: price / 2,
                },
              }
            : {}),
        });
      },
    );
    context.mocks.api(
      billingUsagePackManagementContract.confirmSubscriptionChange,
      ({ body, respond }) => {
        if (stale) {
          stale = false;
          return respond(409, {
            error: { code: "CONFLICT", message: "Quote expired" },
          });
        }
        confirmed = body.changeId + "/" + body.paymentMethodPreviewToken;
        return respond(200, {
          status: "processing",
          effectiveAt: april,
          hostedInvoiceUrl: null,
        });
      },
    );
    const config = await chooseCard(target === "pro" ? "Pro" : "Team", choice);
    if (choice === "Manage") {
      await pick("Alex", /^\$50 ·/);
    }
    click(await action("Confirm", config));
    const review = await screen.findByRole("dialog", {
      name: "Review package change",
    });
    expect(review).toHaveTextContent("$" + price / 100 + "/month");
    click(await action("Add promotion code", review));
    const input = await within(review).findByRole("textbox", {
      name: "Promotion code",
    });
    await fill(input, "INVALID");
    await expect(action("Confirm", review)).resolves.toBeDisabled();
    expect(review).not.toHaveTextContent("$" + price / 100 + "/month");
    click(await action("Apply", review));
    await within(review).findByRole("alert");
    await fill(input, "HALF");
    click(await action("Apply", review));
    await within(review).findByText("HALF");
    expect(review).toHaveTextContent("$" + price / 200 + "/month");
    expect(review).toHaveTextContent("$" + (due / 200).toFixed(2));
    click(await action("Remove promotion code", review));
    await action("Add promotion code", review);
    expect(review).toHaveTextContent("$" + price / 100 + "/month");
    click(await action("Add promotion code", review));
    await fill(
      await within(review).findByRole("textbox", { name: "Promotion code" }),
      "HALF",
    );
    click(await action("Apply", review));
    await within(review).findByText("HALF");
    click(await action("Confirm", review));
    await within(review).findByRole("alert");
    await expect(action("Confirm", review)).resolves.toBeDisabled();
    expect(confirmed).toBe("");
    click(await action("Apply", review));
    await within(review).findByText("HALF");
    click(await action("Confirm", review));
    await waitFor(() => {
      expect(confirmed).toBe(discountedId + "/updated");
    });
  },
);
