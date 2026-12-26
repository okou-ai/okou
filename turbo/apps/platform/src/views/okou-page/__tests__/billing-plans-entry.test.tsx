import {
  billingCreditCheckoutContract,
  billingStatusContract,
  billingUsagePackMigrationContract,
} from "@okouai/api-contracts/contracts/billing";
import { screen, waitFor, within } from "@testing-library/react";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import { expect, test } from "vitest";
import { click, queryAllByRoleFast } from "../../../__tests__/page-helper.ts";
import { mockNow } from "../../../lib/time.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { createDeferredPromise } from "../../../signals/utils.ts";
import {
  action,
  billing,
  findAction,
  openWorkspace,
  packages,
  setBilling,
} from "./workspace-billing-fixtures.ts";
const context = testContext();
const plans = "/?settings=billing&billingView=plans";
const free = billing("limited-free-1");
test("billing-plans-entry-001 Closing the sidebar upgrade returns to chat without opening Settings", async () => {
  context.mocks.data.org({ tier: "limited-free-1" });
  setBilling(context, () => {
    return free;
  });
  packages(context);
  const threadId = context.resourceId;
  const prompt = "Review my team's billing.";
  mockChatLifecycle(context, {
    threadId,
    historyEvents: [
      { role: "user", content: prompt, createdAt: "2026-03-10T12:00:00Z" },
    ],
  });
  await openWorkspace(context, "/chats/" + threadId);
  await expect(screen.findByText(prompt)).resolves.toBeInTheDocument();
  click(await screen.findByText("Get Pro"));
  const chooser = await screen.findByRole("dialog", { name: "Choose a plan" });
  click(await action("Close", chooser));
  await waitFor(() => {
    return expect(chooser).not.toBeInTheDocument();
  });
  expect(
    screen.queryByRole("dialog", { name: "Settings" }),
  ).not.toBeInTheDocument();
  expect(
    new URL(window.location.href).searchParams.has("settings"),
  ).toBeFalsy();
});
test("billing-plans-entry-002 A mobile admin opens the chooser from Me", async () => {
  context.mocks.data.org({ tier: "limited-free-1" });
  setBilling(context, () => {
    return free;
  });
  packages(context);
  context.mocks.browser.matchMedia(false);
  await openWorkspace(context, "/me");
  await expect(
    screen.findByRole("heading", { name: "Me" }),
  ).resolves.toBeInTheDocument();
  click(await screen.findByText("Get Pro"));
  await expect(
    screen.findByRole("dialog", { name: "Choose a plan" }),
  ).resolves.toBeInTheDocument();
});
test("billing-plans-entry-003 Plan selection precedes catalog availability and survives a round trip from packages", async () => {
  const eligibility = createDeferredPromise<void>(context.signal);
  const catalog = createDeferredPromise<void>(context.signal);
  context.mocks.data.org({ tier: "limited-free-1" });
  setBilling(context, () => {
    return free;
  });
  packages(context, catalog.promise);
  context.mocks.api(
    billingUsagePackMigrationContract.get,
    async ({ respond }) => {
      await eligibility.promise;
      return respond(404, {
        error: { code: "NOT_FOUND", message: "No migration" },
      });
    },
  );
  await openWorkspace(context, "/");
  click(await screen.findByText("Get Pro"));
  const chooser = await screen.findByRole("dialog", { name: "Choose a plan" });
  const [pro, team] = within(chooser).getAllByRole("article");
  expect(pro).toHaveAccessibleName("Pro plan");
  expect(team).toHaveAccessibleName("Team plan");
  expect(findAction("Start with Pro", chooser)).toBeUndefined();
  const close = await action("Close", chooser);
  close.focus();
  eligibility.resolve();
  await within(chooser).findByText("Step 1 of 2");
  expect(close).toHaveFocus();
  expect(chooser).not.toHaveTextContent("$20/month");
  expect(findAction("Start with Pro", chooser)).toBeUndefined();
  catalog.resolve();
  click(await action("Start with Pro", chooser));
  await expect(screen.findByText("Step 2 of 2")).resolves.toBeInTheDocument();
  click(await action("Back"));
  await expect(screen.findByText("Step 1 of 2")).resolves.toBeInTheDocument();
  await expect(action("Start with Pro")).resolves.toBeEnabled();
  click(await action("Close", chooser));
  await waitFor(() => {
    return expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  });
});
test("billing-plans-entry-005 Closing during eligibility leaves chat available for a fresh upgrade", async () => {
  const eligibility = createDeferredPromise<void>(context.signal);
  context.mocks.data.org({ tier: "limited-free-1" });
  packages(context);
  context.mocks.api(billingStatusContract.get, async ({ respond }) => {
    await eligibility.promise;
    return respond(200, free);
  });
  await openWorkspace(context, plans);
  const pending = await screen.findByRole("dialog", { name: "Choose a plan" });
  expect(
    within(pending).getByRole("article", { name: "Pro plan" }),
  ).toBeInTheDocument();
  expect(
    within(pending).getByRole("article", { name: "Team plan" }),
  ).toBeInTheDocument();
  expect(findAction("Start with Pro", pending)).toBeUndefined();
  click(await action("Close", pending));
  await waitFor(() => {
    return expect(pending).not.toBeInTheDocument();
  });
  eligibility.resolve();
  const upgrade = await screen.findByText("Get Pro");
  expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  click(upgrade);
  const chooser = await screen.findByRole("dialog", { name: "Choose a plan" });
  await expect(action("Start with Pro", chooser)).resolves.toBeEnabled();
  expect(within(chooser).getByText("Step 1 of 2")).toBeInTheDocument();
  expect(screen.getAllByRole("dialog")).toHaveLength(1);
});
test("billing-plans-entry-009 Focus stays on Close while the workspace's plan eligibility refreshes", async () => {
  const refresh = createDeferredPromise<void>(context.signal);
  const started = createDeferredPromise<void>(context.signal);
  let refreshing = false;
  packages(context);
  context.mocks.api(billingStatusContract.get, async ({ respond }) => {
    if (!refreshing) {
      return respond(200, free);
    }
    if (!started.settled()) {
      started.resolve();
    }
    await refresh.promise;
    return respond(
      200,
      billing("pro", {
        hasSubscription: false,
        subscriptionStatus: "atom_grant",
      }),
    );
  });
  await openWorkspace(context, plans);
  click(await action("Start with Pro"));
  const config = await screen.findByRole("dialog", {
    name: "Configure member packages",
  });
  await expect(action("Upgrade to Pro", config)).resolves.toBeEnabled();
  const close = await action("Close", config);
  close.focus();
  expect(close).toHaveFocus();
  refreshing = true;
  context.mocks.ably.trigger("billing:changed", {});
  await started.promise;
  expect(config).toHaveTextContent("Step 2 of 2");
  expect(close).toHaveFocus();
  refresh.resolve();
  await expect(
    action("Configure member packages", config),
  ).resolves.toBeEnabled();
  expect(config).toHaveTextContent("Step 2 of 2");
  expect(close).toHaveFocus();
});
test("billing-plans-entry-010 Sidebar upgrade card renders from org tier without billing status and updates on billing change", async () => {
  const pendingBilling = createDeferredPromise<void>(context.signal);
  context.mocks.data.org({ tier: "limited-free-1" });
  context.mocks.api(billingStatusContract.get, async ({ respond }) => {
    await pendingBilling.promise;
    return respond(200, free);
  });
  await openWorkspace(context, "/");
  await expect(screen.findByText("Get Pro")).resolves.toBeInTheDocument();
  expect(screen.getByText("More credits every month")).toBeInTheDocument();
  context.mocks.data.org({ tier: "pro" });
  context.mocks.ably.trigger("billing:changed", {});
  await expect(screen.findByText("Get Team")).resolves.toBeInTheDocument();
  expect(
    screen.getByText("More capacity and team controls."),
  ).toBeInTheDocument();
});
test("billing-plans-entry-011 Free admin can open the $5 pay-as-you-go dialog and start checkout from the sidebar tray", async () => {
  const requests: { credits: number }[] = [];
  context.mocks.data.org({ tier: "limited-free-1" });
  setBilling(context, () => {
    return billing("limited-free-1", { canBuyCredits: true });
  });
  packages(context);
  context.mocks.api(
    billingCreditCheckoutContract.create,
    ({ body, respond }) => {
      requests.push({ credits: body.credits });
      return respond(200, { url: "https://checkout.stripe.com/payg-5" });
    },
  );
  await openWorkspace(context, "/");
  click(await screen.findByText("Top up from $5"));
  const dialog = await screen.findByRole("dialog", { name: "Pay as you go" });
  expect(within(dialog).getByText("5,000 credits")).toBeInTheDocument();
  expect(within(dialog).getByText("$5")).toBeInTheDocument();
  click(await action("Compare plans", dialog));
  await expect(
    screen.findByRole("dialog", { name: "Choose a plan" }),
  ).resolves.toBeInTheDocument();
  click(await action("Close"));
  await waitFor(() => {
    return expect(
      screen.queryByRole("dialog", { name: "Choose a plan" }),
    ).not.toBeInTheDocument();
  });
  click(await screen.findByText("Top up from $5"));
  const payg = await screen.findByRole("dialog", { name: "Pay as you go" });
  click(await action("Continue with $5", payg));
  await waitFor(() => {
    return expect(requests).toStrictEqual([{ credits: 5000 }]);
  });
});
test("billing-plans-entry-012 Sidebar top-up entry is hidden when credits cannot be purchased or on Pro", async () => {
  context.mocks.data.org({ tier: "limited-free-1" });
  setBilling(context, () => {
    return billing("limited-free-1", { canBuyCredits: false });
  });
  await openWorkspace(context, "/");
  await expect(screen.findByText("Get Pro")).resolves.toBeInTheDocument();
  expect(screen.queryByText("Top up from $5")).not.toBeInTheDocument();
  context.mocks.data.org({ tier: "pro" });
  setBilling(context, () => {
    return billing("pro", { canBuyCredits: true });
  });
  context.mocks.ably.trigger("billing:changed", {});
  await expect(screen.findByText("Get Team")).resolves.toBeInTheDocument();
  expect(screen.queryByText("Top up from $5")).not.toBeInTheDocument();
});
test("billing-plans-entry-013 Christmas 20% off opens the promo code dialog from the Free Pro card and home header, and hides the sidebar badge on Pro", async () => {
  mockNow(new Date("2026-12-26T00:00:00Z"), context.signal);
  context.mocks.data.org({ tier: "limited-free-1" });
  setBilling(context, () => {
    return free;
  });
  await openWorkspace(context, "/");
  await expect(screen.findByText("Get Pro")).resolves.toBeInTheDocument();
  const sidebarBadge = await action("20% off");
  const findHeaderOffer = () => {
    return queryAllByRoleFast("button").find((button) => {
      return (
        button.textContent?.includes("20% off") &&
        button.textContent?.includes("Holiday")
      );
    });
  };
  expect(findHeaderOffer()).toBeDefined();
  click(sidebarBadge);
  const dialog = await screen.findByRole("dialog", {
    name: "20% off at checkout",
  });
  expect(within(dialog).getByText("CHRISTMAS20")).toBeInTheDocument();
  const musicBoxLink = queryAllByRoleFast("link", dialog).find((link) => {
    return link.textContent?.includes("Explore Christmas Music Box");
  });
  expect(musicBoxLink).toHaveAttribute(
    "href",
    "https://www.okou.ai/en/christmas",
  );
  click(await action("Close", dialog));
  await waitFor(() => {
    return expect(dialog).not.toBeInTheDocument();
  });
  context.mocks.data.org({ tier: "pro" });
  setBilling(context, () => {
    return billing("pro");
  });
  context.mocks.ably.trigger("billing:changed", {});
  await expect(screen.findByText("Get Team")).resolves.toBeInTheDocument();
  expect(findAction("20% off")).toBeUndefined();
  expect(findHeaderOffer()).toBeDefined();
});
test("billing-plans-entry-014 Opening the upgrade dialog shows the CHRISTMAS20 promo pill next to Choose a plan", async () => {
  mockNow(new Date("2026-12-26T00:00:00Z"), context.signal);
  context.mocks.data.org({ tier: "limited-free-1" });
  setBilling(context, () => {
    return free;
  });
  packages(context);
  await openWorkspace(context, "/");
  click(await screen.findByText("Get Pro"));
  const chooser = await screen.findByRole("dialog", { name: "Choose a plan" });
  const banner = await within(chooser).findByTestId(
    "christmas-offer-pricing-banner",
  );
  expect(within(banner).getByText("CHRISTMAS20")).toBeInTheDocument();
  expect(findAction("Copy", banner)).toBeDefined();
  expect(
    within(chooser).getByRole("article", { name: "Pro plan" }),
  ).toBeInTheDocument();
});
