import {
  billingCheckoutCompletionContract,
  billingCreditCheckoutContract,
  billingConcurrencyCheckoutContract,
  billingStatusContract,
  billingFeedbackRewardContract,
  billingUsagePackCatalogContract,
  billingUsagePackCheckoutContract,
  billingUsagePackManagementContract,
} from "@okouai/api-contracts/contracts/billing";
import {
  installQueuePageFixture,
  billingStatus,
  queueResponse,
} from "../../queue-page/__tests__/queue-page-test-helpers.ts";
import { BILLING_FEEDBACK_SURVEYS } from "@okouai/core/billing-feedback";
import { initPostHog } from "../../../lib/posthog.ts";
import { openAccountMenu } from "./sidebar-account-test-helpers.ts";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test, vi } from "vitest";
import {
  click,
  fill,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  billingPlanCapabilities,
  defaultBillingStatus,
} from "../../../mocks/handlers/api-billing.ts";

vi.hoisted(() => {
  window.location.href = "https://app.okou.ai/";
});

const context = testContext();

function button(name: string, container: HTMLElement = document.body) {
  const result = queryAllByRoleFast("button", container).find((element) => {
    return (
      element.textContent?.trim() === name ||
      element.getAttribute("aria-label") === name
    );
  });
  if (!result) {
    throw new Error(`Button ${name} is not mounted`);
  }
  return result;
}

function freeBilling() {
  return {
    ...defaultBillingStatus(),
    tier: "limited-free-1",
    ...billingPlanCapabilities("limited-free-1"),
    credits: 0,
    hasSubscription: false,
    onboardingPaymentPending: false,
  };
}

function prepareBilling(paid = false) {
  context.mocks.data.org({ tier: paid ? "pro" : "limited-free-1" });
  context.mocks.api(billingFeedbackRewardContract.get, ({ respond }) => {
    return respond(200, { rewardCredits: 200, token: "signed-offer-from-api" });
  });
  context.mocks.api(billingStatusContract.get, ({ respond }) => {
    return respond(200, {
      ...freeBilling(),
      ...(paid ? { tier: "pro", hasSubscription: true } : {}),
    });
  });
  context.mocks.browser.matchMedia((query) => {
    return query === "(min-width: 48rem)";
  });
  context.mocks.api(billingUsagePackManagementContract.get, ({ respond }) => {
    return respond(404, {
      error: { code: "NOT_FOUND", message: "No usage-pack subscription" },
    });
  });
  context.mocks.api(billingUsagePackCatalogContract.get, ({ respond }) => {
    return respond(200, {
      teamBasePriceUsd: 160,
      usagePacks: [
        {
          usagePackUsd: 20,
          priceUsd: 20,
          purchasedCredits: 20_000,
          bonusCredits: 2000,
          totalCredits: 22_000,
        },
      ],
    });
  });
  return context.mocks.posthog();
}

function surveyImpressions(telemetry: ReturnType<typeof prepareBilling>) {
  return telemetry.events.filter((event) => {
    return event.name === "survey shown";
  });
}

async function openPlans() {
  const card = (await screen.findByText("Get Pro")).closest("button");
  if (!card) {
    throw new Error("Upgrade card is not mounted");
  }
  click(card);
  return await screen.findByRole("dialog", { name: "Choose a plan" });
}

async function closeSettings() {
  const settings = await screen.findByRole("dialog", { name: "Settings" });
  click(button("Close", settings));
  await waitFor(() => {
    expect(settings).not.toBeInTheDocument();
  });
}

test("closing the upgrade dialog asks its independent PostHog question and records the funnel", async () => {
  const telemetry = prepareBilling();
  await setupPage({ context, path: "/", host: "app.okou.ai" });
  const plans = await openPlans();
  click(within(plans).getByLabelText("Close"));
  await waitFor(() => {
    expect(
      surveyImpressions(telemetry).map((display) => {
        return display.properties?.$survey_id;
      }),
    ).toStrictEqual([BILLING_FEEDBACK_SURVEYS.upgrade_dismissed]);
  });
  expect(surveyImpressions(telemetry)[0]?.properties).toMatchObject({
    billing_feedback_kind: "upgrade_dismissed",
    billing_feedback_reward_token: "signed-offer-from-api",
    org_id: expect.any(String),
    billing_attempt_id: expect.any(String),
  });
  expect(
    telemetry.events
      .filter((event) => {
        return event.name.startsWith("billing_upgrade_dialog_");
      })
      .map((event) => {
        return { name: event.name, properties: event.properties };
      }),
  ).toMatchObject([
    {
      name: "billing_upgrade_dialog_opened",
      properties: {
        billing_attempt_id: expect.any(String),
        entry_point: "sidebar_upgrade",
      },
    },
    {
      name: "billing_upgrade_dialog_closed",
      properties: { checkout_started: false },
    },
  ]);
});

test("a Stripe cancellation includes the same signed reward offer", async () => {
  const telemetry = prepareBilling();
  const attemptId = crypto.randomUUID();
  const params = new URLSearchParams({
    billing: "canceled",
    billing_attempt_id: attemptId,
    billing_entry_point: "queue_upgrade",
    billing_checkout_kind: "plan",
    billing_plan_version: "legacy",
  });
  await setupPage({ context, path: `/?${params}`, host: "app.okou.ai" });
  await waitFor(() => {
    expect(
      surveyImpressions(telemetry).map((display) => {
        return display.properties?.$survey_id;
      }),
    ).toStrictEqual([BILLING_FEEDBACK_SURVEYS.checkout_canceled]);
  });
  expect(surveyImpressions(telemetry)[0]?.properties).toMatchObject({
    billing_feedback_kind: "checkout_canceled",
    billing_feedback_reward_token: "signed-offer-from-api",
    org_id: expect.any(String),
  });
  expect(
    telemetry.events.filter((event) => {
      return event.name === "billing_checkout_canceled";
    }),
  ).toHaveLength(1);
  expect(
    telemetry.events.find((event) => {
      return event.name === "billing_checkout_canceled";
    })?.properties,
  ).toMatchObject({
    billing_attempt_id: attemptId,
    entry_point: "queue_upgrade",
    checkout_kind: "plan",
    plan_version: "legacy",
  });
});

test("a restored upgrade dialog defers checkout feedback until closing completes", async () => {
  const telemetry = prepareBilling();
  await setupPage({
    context,
    path: "/?billing=canceled&settings=billing&billingView=plans",
    host: "app.okou.ai",
  });
  const plans = await screen.findByRole("dialog", { name: "Choose a plan" });
  await waitFor(() => {
    expect(
      telemetry.events.some((event) => {
        return event.name === "billing_checkout_canceled";
      }),
    ).toBeTruthy();
  });
  expect(surveyImpressions(telemetry)).toStrictEqual([]);

  click(within(plans).getByLabelText("Close"));
  await waitFor(() => {
    expect(
      surveyImpressions(telemetry).map((display) => {
        return display.properties?.$survey_id;
      }),
    ).toStrictEqual([BILLING_FEEDBACK_SURVEYS.checkout_canceled]);
  });
  expect(plans).not.toBeInTheDocument();
});

test("a completed in-app upgrade closes the funnel without an abandonment question", async () => {
  const telemetry = prepareBilling();
  context.mocks.api(
    billingUsagePackCheckoutContract.create,
    ({ body, respond }) => {
      if (!body.previewToken) {
        return respond(200, {
          status: "preview",
          purchaseType: "usage_pack",
          tier: "pro",
          immediateAmountCents: 2000,
          nextRecurringAmountCents: 2000,
          currency: "usd",
          expiresAt: "2026-12-01T00:00:00.000Z",
          previewToken: "upgrade-preview",
        });
      }
      return respond(200, { status: "completed", hostedInvoiceUrl: null });
    },
  );
  await setupPage({ context, path: "/", host: "app.okou.ai" });
  const plans = await openPlans();
  click(await within(plans).findByText("Start with Pro"));
  const packages = await screen.findByRole("dialog", {
    name: "Configure member packages",
  });
  click(button("Upgrade to Pro", packages));
  const confirmation = await screen.findByRole("dialog", {
    name: "Order summary",
  });
  click(button("Confirm", confirmation));
  await screen.findByText("Subscription change confirmed.");
  expect(
    telemetry.events.find((event) => {
      return event.name === "billing_purchase_completed";
    })?.properties,
  ).toMatchObject({
    checkout_kind: "usage_pack",
    entry_point: "sidebar_upgrade",
    plan_version: "usage_pack",
    target_tier: "pro",
  });
  const entry = telemetry.events.find((event) => {
    return event.name === "billing_entry_clicked";
  });
  for (const name of [
    "billing_checkout_created",
    "billing_checkout_started",
    "billing_purchase_completed",
  ]) {
    const events = telemetry.events.filter((event) => {
      return event.name === name;
    });
    expect(events).toHaveLength(1);
    expect(events[0]?.properties).toMatchObject({
      billing_attempt_id: entry?.properties?.billing_attempt_id,
      entry_point: "sidebar_upgrade",
    });
  }
  const remaining = screen.queryByRole("dialog", {
    name: "Configure member packages",
  });
  if (remaining) {
    click(within(remaining).getByLabelText("Close"));
  }
  await waitFor(() => {
    expect(
      telemetry.events.some((event) => {
        return event.name === "billing_upgrade_dialog_closed";
      }),
    ).toBeTruthy();
  });
  expect(surveyImpressions(telemetry)).toStrictEqual([]);
});

test("a paid user returning from Stripe is excluded from the feedback popover", async () => {
  const telemetry = prepareBilling(true);
  await setupPage({ context, path: "/?billing=canceled", host: "app.okou.ai" });
  await screen.findByTestId("labeled-nav-rail");
  expect(
    telemetry.events.some((event) => {
      return event.name === "billing_checkout_canceled";
    }),
  ).toBeTruthy();
  expect(surveyImpressions(telemetry)).toStrictEqual([]);
});

test("a paused PostHog questionnaire stays hidden after its app trigger", async () => {
  const telemetry = prepareBilling();
  telemetry.setActiveSurveyIds([]);
  await setupPage({ context, path: "/?billing=canceled", host: "app.okou.ai" });
  await waitFor(() => {
    expect(telemetry.surveyQueries).toStrictEqual([true]);
  });
  expect(surveyImpressions(telemetry)).toStrictEqual([]);
});

test("a Stripe return waits for PostHog targeting flags before asking the question", async () => {
  const telemetry = prepareBilling();
  const flags = telemetry.deferFeatureFlags();
  await setupPage({ context, path: "/?billing=canceled", host: "app.okou.ai" });
  await flags.subscribed;
  expect(surveyImpressions(telemetry)).toStrictEqual([]);
  flags.resolve();
  await waitFor(() => {
    expect(
      surveyImpressions(telemetry).map((display) => {
        return display.properties?.$survey_id;
      }),
    ).toStrictEqual([BILLING_FEEDBACK_SURVEYS.checkout_canceled]);
  });
});

test("a cached targeting result is retried when identified-user flags arrive", async () => {
  const telemetry = prepareBilling();
  telemetry.setActiveSurveyIds([]);
  await setupPage({ context, path: "/?billing=canceled", host: "app.okou.ai" });
  await waitFor(() => {
    expect(telemetry.surveyQueries).toStrictEqual([true]);
  });
  expect(surveyImpressions(telemetry)).toStrictEqual([]);
  telemetry.setActiveSurveyIds([BILLING_FEEDBACK_SURVEYS.checkout_canceled]);
  telemetry.refreshFeatureFlags();
  await waitFor(() => {
    expect(
      surveyImpressions(telemetry).map((display) => {
        return display.properties?.$survey_id;
      }),
    ).toStrictEqual([BILLING_FEEDBACK_SURVEYS.checkout_canceled]);
  });
  telemetry.refreshFeatureFlags();
  expect(surveyImpressions(telemetry)).toHaveLength(1);
});

test("seeing checkout feedback prevents a later upgrade prompt even without a response", async () => {
  const telemetry = prepareBilling();
  initPostHog();
  await setupPage({ context, path: "/?billing=canceled", host: "app.okou.ai" });
  await waitFor(() => {
    expect(surveyImpressions(telemetry)).toHaveLength(1);
  });
  const feedback = await screen.findByRole("dialog", {
    name: "What stopped you from completing your purchase?",
  });
  click(within(feedback).getByLabelText("Close"));
  const plans = await openPlans();
  click(within(plans).getByLabelText("Close"));
  await waitFor(() => {
    expect(plans).not.toBeInTheDocument();
  });
  telemetry.refreshFeatureFlags();
  expect(
    surveyImpressions(telemetry).map((display) => {
      return display.properties?.$survey_id;
    }),
  ).toStrictEqual([BILLING_FEEDBACK_SURVEYS.checkout_canceled]);
});

test("an already rewarded workspace is not offered another rewarded survey", async () => {
  const telemetry = prepareBilling();
  context.mocks.api(billingFeedbackRewardContract.get, ({ respond }) => {
    return respond(200, { rewardCredits: 0, token: null });
  });
  await setupPage({ context, path: "/?billing=canceled", host: "app.okou.ai" });
  const plans = await openPlans();
  click(within(plans).getByLabelText("Close"));
  await waitFor(() => {
    expect(plans).not.toBeInTheDocument();
  });
  expect(surveyImpressions(telemetry)).toStrictEqual([]);
});

test.each([
  {
    id: "user_alex",
    first: "I want to try it more first",
    second: "It's too expensive",
  },
  {
    id: "user_chris",
    first: "It's too expensive",
    second: "I want to try it more first",
  },
])(
  "checkout feedback orders choices for $id and submits the displayed answer",
  async ({ id, first, second }) => {
    const telemetry = prepareBilling();
    await setupPage({
      context,
      path: "/?billing=canceled",
      host: "app.okou.ai",
      auth: { user: { id, fullName: "Test User" } },
    });
    const feedback = await screen.findByRole("dialog", {
      name: "What stopped you from completing your purchase?",
    });
    const choices = within(feedback).getAllByRole("radio");
    expect(choices[0]).toHaveAccessibleName(first);
    expect(choices[1]).toHaveAccessibleName(second);
    expect(choices[2]).toHaveAccessibleName("Something else");
    click(choices[0]);
    click(button("Submit feedback", feedback));
    expect(
      telemetry.events.find((event) => {
        return event.name === "survey sent";
      })?.properties,
    ).toMatchObject({
      $survey_response: first,
    });
  },
);

test("a grouped selection submits a completed PostHog response with the signed reward offer only once", async () => {
  const telemetry = prepareBilling();
  initPostHog();
  await setupPage({ context, path: "/?billing=canceled", host: "app.okou.ai" });
  const feedback = await screen.findByRole("dialog", {
    name: "What stopped you from completing your purchase?",
  });
  const submit = button("Submit feedback", feedback);
  expect(submit).toBeDisabled();
  await userEvent.click(
    within(feedback).getByLabelText("It's too expensive", {
      selector: '[role="radio"]',
    }),
  );
  await userEvent.keyboard("{ArrowDown}");
  expect(
    within(feedback).getByLabelText("I want to try it more first", {
      selector: '[role="radio"]',
    }),
  ).toBeChecked();
  expect(submit).toBeEnabled();
  click(submit);
  await screen.findByRole("dialog", { name: "Thank you for your feedback!" });
  const sent = telemetry.events.filter((event) => {
    return event.name === "survey sent";
  });
  expect(sent).toHaveLength(1);
  expect(sent[0]?.properties).toMatchObject({
    $survey_id: BILLING_FEEDBACK_SURVEYS.checkout_canceled,
    $survey_completed: true,
    $survey_submission_id: expect.any(String),
    $survey_response: "I want to try it more first",
    [`$survey_response_${BILLING_FEEDBACK_SURVEYS.checkout_canceled}-question`]:
      "I want to try it more first",
    $survey_questions: [
      {
        id: `${BILLING_FEEDBACK_SURVEYS.checkout_canceled}-question`,
        question: "What stopped you from completing your purchase?",
        response: "I want to try it more first",
      },
    ],
    billing_feedback_reward_token: "signed-offer-from-api",
  });
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    expect(feedback).not.toBeInTheDocument();
  });
});

test("translated other feedback requires text and sends the localized answer", async () => {
  const telemetry = prepareBilling();
  await setupPage({
    context,
    path: "/?billing=canceled",
    host: "app.okou.ai",
    locale: "zh-Hans",
    auth: { user: { id: "user_alex", fullName: "Test User" } },
  });
  const feedback = await screen.findByRole("dialog");
  const choices = within(feedback).getAllByRole("radio");
  click(choices[2]);
  const submit = button("Submit feedback", feedback);
  expect(submit).toBeDisabled();
  await fill(within(feedback).getByRole("textbox"), "需要更多试用时间");
  expect(submit).toBeEnabled();
  click(submit);
  await waitFor(() => {
    expect(
      telemetry.events.find((event) => {
        return event.name === "survey sent";
      })?.properties,
    ).toMatchObject({
      $survey_language: "zh-cn",
      $survey_response: "需要更多试用时间",
      $survey_completed: true,
    });
  });
});

async function openQueueOffers() {
  await setupPage({ context, path: "/?pnl_type=queue", host: "app.okou.ai" });
  const drawer = await screen.findByRole("complementary", {
    name: "All Okou Computers are busy",
  });
  const manage = await waitFor(() => {
    return button("Manage computers", drawer);
  });
  click(manage);
  const settings = await screen.findByRole("dialog", { name: "Settings" });
  await waitFor(() => {
    expect(button("Add cloud computers", settings)).toBeEnabled();
  });
  click(button("Add cloud computers", settings));
  return await screen.findByRole("dialog", { name: "Add cloud computers" });
}

test("the queue upgrade attributes its Team checkout to the queue", async () => {
  const telemetry = prepareBilling();
  context.mocks.data.orgMembers({
    members: [
      {
        userId: "test-user-123",
        email: "owner@example.test",
        firstName: "Owner",
        lastName: null,
        imageUrl: "",
        role: "admin",
        joinedAt: "2026-01-01T00:00:00Z",
      },
    ],
  });
  installQueuePageFixture(context, {
    role: "admin",
    billing: billingStatus({ ...freeBilling(), concurrencyLimit: 2 }),
    queue: queueResponse({
      tier: "limited-free-1",
      limit: 2,
      active: 2,
      available: 0,
      memberUsage: [],
    }),
  });
  context.mocks.api(
    billingUsagePackCheckoutContract.create,
    ({ body, respond }) => {
      const success = new URL(body.successUrl);
      expect(success.searchParams.get("billing_entry_point")).toBe(
        "queue_upgrade",
      );
      expect(success.searchParams.get("billing_plan_version")).toBe(
        "usage_pack",
      );
      expect(
        new URL(body.cancelUrl).searchParams.get("billing_attempt_id"),
      ).toBe(success.searchParams.get("billing_attempt_id"));
      return respond(200, {
        url: "https://checkout.stripe.com/c/pay/queue-test",
      });
    },
  );
  const offers = await openQueueOffers();
  await waitFor(() => {
    return expect(button("Upgrade to Team", offers)).toBeEnabled();
  });
  click(button("Upgrade to Team", offers));
  await waitFor(() => {
    return expect(
      telemetry.events.some((event) => {
        return event.name === "billing_checkout_started";
      }),
    ).toBeTruthy();
  });
  const entry = telemetry.events.find((event) => {
    return event.name === "billing_entry_clicked";
  });
  for (const name of ["billing_checkout_created", "billing_checkout_started"]) {
    const events = telemetry.events.filter((event) => {
      return event.name === name;
    });
    expect(events).toHaveLength(1);
    expect(events[0]?.properties).toMatchObject({
      billing_attempt_id: entry?.properties?.billing_attempt_id,
      entry_point: "queue_upgrade",
      target_tier: "team",
      checkout_kind: "usage_pack",
      plan_version: "usage_pack",
    });
  }
});

test.each(["continue", "navigate", "close"])(
  "a credit-balance purchase retains its source only while that intent continues (leave: %s)",
  async (action) => {
    const telemetry = prepareBilling(true);
    context.mocks.api(billingCreditCheckoutContract.create, ({ respond }) => {
      return respond(200, { url: "https://checkout.stripe.com/c/pay/credits" });
    });
    await setupPage({
      context,
      path: "/?settings=usage",
      host: "app.okou.ai",
      auth: {
        user: {
          id: "test-user-123",
          fullName: "Alex Rivera",
          email: "alex@example.test",
        },
      },
    });
    click(await screen.findByTestId("credit-balance-buy-credits"));
    await screen.findByRole("heading", { name: "Buy credits" });
    if (action === "navigate") {
      click(button("Preference"));
      await screen.findByRole("heading", { name: "Preference" });
      click(button("Billing"));
      await screen.findByRole("heading", { name: "Buy credits" });
    }
    if (action === "close") {
      await closeSettings();
      const menu = await openAccountMenu();
      click(within(menu).getByText("Settings"));
      await screen.findByRole("heading", { name: "Preference" });
      click(button("Billing"));
      await screen.findByRole("heading", { name: "Buy credits" });
    }
    click(button("Quick buy $20.00"));
    await waitFor(() => {
      expect(
        telemetry.events.find((event) => {
          return event.name === "billing_checkout_created";
        })?.properties,
      ).toMatchObject({
        entry_point:
          action === "continue" ? "credit_balance" : "billing_credits",
        checkout_kind: "credits",
      });
    });
  },
);

test.each([false, true])(
  "queue concurrency checkout emits each funnel stage once (preview: %s)",
  async (reviewAvailable) => {
    const telemetry = prepareBilling(true);
    installQueuePageFixture(context, {
      billing: billingStatus({
        concurrencyPurchaseReviewAvailable: reviewAvailable,
        concurrencyUnitAmountCents: 500,
      }),
      queue: queueResponse({
        tier: "team",
        limit: 10,
        active: 10,
        available: 0,
        memberUsage: [],
      }),
    });
    context.mocks.api(
      billingConcurrencyCheckoutContract.preview,
      ({ body, respond }) => {
        return respond(200, {
          currentQuantity: 0,
          targetQuantity: body.quantity,
          immediateAmountCents: 500,
          nextRecurringAmountCents: 500,
          currency: "usd",
        });
      },
    );
    context.mocks.api(
      billingConcurrencyCheckoutContract.create,
      ({ body, respond }) => {
        return respond(200, { url: body.successUrl });
      },
    );
    const offers = await openQueueOffers();
    await fill(
      await within(offers).findByRole("textbox", { name: "Quantity" }),
      "1",
    );
    click(button("Increase active limit · $5/month", offers));
    if (reviewAvailable) {
      const review = await screen.findByRole("dialog", {
        name: "Review cloud computer purchase",
      });
      click(button("Pay and add cloud computers", review));
    }
    await screen.findByText(/^Cloud computers added\./u);
    const entry = telemetry.events.find((event) => {
      return event.name === "billing_entry_clicked";
    });
    for (const name of [
      "billing_checkout_created",
      "billing_checkout_started",
      "billing_purchase_completed",
    ]) {
      const events = telemetry.events.filter((event) => {
        return event.name === name;
      });
      expect(events).toHaveLength(1);
      expect(events[0]?.properties).toMatchObject({
        billing_attempt_id: entry?.properties?.billing_attempt_id,
        entry_point: "queue_concurrency",
        checkout_kind: "concurrency",
      });
    }
  },
);

test.each([
  { entryPoint: "queue_upgrade", kind: "plan", version: "legacy" },
  { entryPoint: "sidebar_upgrade", kind: "usage_pack", version: "usage_pack" },
])(
  "a verified Stripe return retains $entryPoint attribution after a fresh page load",
  async ({ entryPoint, kind, version }) => {
    const telemetry = prepareBilling(true);
    context.mocks.api(
      billingCheckoutCompletionContract.complete,
      ({ respond }) => {
        return respond(200, { completed: true });
      },
    );
    const id = crypto.randomUUID();
    const params = new URLSearchParams({
      billing: "pro",
      billing_session_id: "cs_completed",
      billing_attempt_id: id,
      billing_entry_point: entryPoint,
      billing_checkout_kind: kind,
      billing_plan_version: version,
      billing_target_tier: "pro",
    });
    await setupPage({ context, path: `/?${params}`, host: "app.okou.ai" });
    await screen.findByText(
      "Pro checkout completed. Credits will be added after the invoice is paid.",
    );
    expect(
      telemetry.events
        .filter((event) => {
          return event.name === "billing_purchase_completed";
        })
        .map((event) => {
          return event.properties;
        }),
    ).toMatchObject([
      {
        billing_attempt_id: id,
        entry_point: entryPoint,
        checkout_kind: kind,
        plan_version: version,
        target_tier: "pro",
      },
    ]);
    expect(
      new URLSearchParams(window.location.search).has("billing_entry_point"),
    ).toBeFalsy();
  },
);

test("a credits return records a return instead of claiming verified payment", async () => {
  const telemetry = prepareBilling(true);
  const id = crypto.randomUUID();
  const params = new URLSearchParams({
    credits: "purchased",
    billing_attempt_id: id,
    billing_entry_point: "chat_credits",
    billing_checkout_kind: "credits",
  });
  await setupPage({ context, path: `/?${params}`, host: "app.okou.ai" });
  await screen.findByText(/^Credits added\./u);
  expect(
    telemetry.events
      .filter((event) => {
        return event.name === "billing_checkout_returned";
      })
      .map((event) => {
        return event.properties;
      }),
  ).toMatchObject([
    {
      billing_attempt_id: id,
      entry_point: "chat_credits",
      checkout_kind: "credits",
    },
  ]);
  expect(
    telemetry.events.filter((event) => {
      return event.name === "billing_purchase_completed";
    }),
  ).toHaveLength(0);
});

test.each(["", "&billing_attempt_id=invalid&billing_entry_point=unknown"])(
  "a verified return with optional provenance absent or invalid stays unattributed (%s)",
  async (metadata) => {
    const telemetry = prepareBilling(true);
    context.mocks.api(
      billingCheckoutCompletionContract.complete,
      ({ respond }) => {
        return respond(200, { completed: true });
      },
    );
    await setupPage({
      context,
      path: `/?billing=pro&billing_session_id=cs_unattributed${metadata}`,
      host: "app.okou.ai",
    });
    await screen.findByText(
      "Pro checkout completed. Credits will be added after the invoice is paid.",
    );
    const completed = telemetry.events.filter((event) => {
      return event.name === "billing_purchase_completed";
    });
    expect(completed).toHaveLength(1);
    expect(completed[0]?.properties?.entry_point).toBeUndefined();
    expect(completed[0]?.properties?.checkout_kind).toBeUndefined();
    expect(completed[0]?.properties?.plan_version).toBeUndefined();
    expect(completed[0]?.properties?.billing_attempt_id).toBeUndefined();
  },
);
