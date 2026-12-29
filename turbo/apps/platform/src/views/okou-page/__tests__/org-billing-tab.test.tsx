import userEvent from "@testing-library/user-event";
import { orgMembersContract } from "@okouai/api-contracts/contracts/org-member-routes";
import { createDeferredPromise } from "../../../signals/utils.ts";
import {
  billingStatusContract,
  billingAutoRechargeContract,
  billingUsagePackManagementContract,
  billingConcurrencySubscriptionContract,
  billingDowngradeContract,
  billingRestoreContract,
  billingCreditCheckoutContract,
  billingConcurrencyCheckoutContract,
  billingUsagePackCheckoutContract,
} from "@okouai/api-contracts/contracts/billing";
import { screen, within, waitFor } from "@testing-library/react";
import { expect, test } from "vitest";
import { click, fill } from "../../../__tests__/page-helper.ts";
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
import {
  allocation,
  checkDefaultPackages,
  chooseCard,
  compare,
  defaultWorkspacePackages,
  ending,
  pick,
} from "./org-billing-tab-test-helpers.ts";

const context = testContext();
const restored = "Plan restored. Your subscription will renew normally.";
const checkout = "https://checkout.stripe.com/c/pay/local-finance";

function workspaceCheckout() {
  setBilling(context, () => {
    return billing("limited-free-1");
  });
  packages(context, Promise.resolve(), 400);
  addParticipants(context);
}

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
  const chooser = await compare(context);
  const pro = await within(chooser).findByRole("article", { name: "Pro plan" });
  await action("Start with Pro", chooser);
  const team = within(chooser).getByRole("article", { name: "Team plan" });
  expect(pro).toHaveTextContent("Up to 2 active Okou Computers");
  expect(pro).toHaveTextContent(
    "Slides, docs, images, sites & charts · Download & export",
  );
  expect(pro).toHaveTextContent("≈ 200 everyday tasks or ≈ 80 research tasks");
  expect(team).toHaveTextContent("Up to 10 active Okou Computers");
  expect(team).toHaveTextContent("Full audit logs");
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
  const chooser = await compare(context);
  await action("Start with Pro", chooser);
  await expect(action("Start with Team", chooser)).resolves.toBeEnabled();
  const enterprise = await within(chooser).findByRole("article", {
    name: "Enterprise plan",
  });
  click(within(enterprise).getByText("Contact sales"));
  expect(mail).toStrictEqual(["mailto:contact@okou.ai"]);
});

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
  const chooser = await compare(context);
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
  const config = await chooseCard(context, "Team", "Start with Team");
  await expect(
    within(config).findByRole("combobox", { name: "Usage for Alex" }),
  ).resolves.toHaveTextContent("No package");
  click(await action("Upgrade to Team", config));
  const review = await screen.findByRole("dialog", { name: "Order summary" });
  expect(review).toHaveTextContent("$400");
});

test("org-billing-tab-006 Editing Alex and the invited Team member updates both the bill and bonus", async () => {
  workspaceCheckout();
  const chooser = await compare(context);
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

test("a quote for a dismissed purchase cannot replace a newly opened dialog", async () => {
  const requested = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  setBilling(context, () => {
    return billing("team", {
      concurrencyPurchaseReviewAvailable: true,
      concurrencyUnitAmountCents: 4200,
    });
  });
  context.mocks.api(
    billingConcurrencyCheckoutContract.preview,
    async ({ respond, body, withSignal }) => {
      requested.resolve();
      await withSignal(release.promise);
      return respond(200, {
        currentQuantity: 0,
        targetQuantity: body.quantity,
        immediateAmountCents: 2100,
        nextRecurringAmountCents: 4200,
        currency: "usd",
      });
    },
  );
  await openWorkspace(context);
  click(await action("Increase active limit"));
  const name = "Increase active limit";
  const buy = await screen.findByRole("dialog", { name });
  click(await action("Review purchase", buy));
  await requested.promise;
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    expect(screen.queryByRole("dialog", { name })).toBeNull();
  });
  click(await action("Increase active limit"));
  const next = await screen.findByRole("dialog", { name });
  release.resolve();
  await waitFor(() => {
    expect(findAction("Review purchase", next)).toBeEnabled();
  });
  expect(next).toBeInTheDocument();
  expect(
    screen.queryByRole("dialog", { name: "Review cloud computer purchase" }),
  ).toBeNull();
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
  const chooser = await compare(context);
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
