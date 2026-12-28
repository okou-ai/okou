import { mockNow } from "../../../lib/time.ts";
import { DetachedBrowserContext } from "happy-dom";
import { billingUsagePackCheckoutContract } from "@okouai/api-contracts/contracts/billing";
import { screen, within, waitFor, fireEvent } from "@testing-library/react";
import { HttpResponse } from "msw";
import { expect, test, vi } from "vitest";
import { click } from "../../../__tests__/page-helper.ts";
import { mockedClerk } from "../../../__tests__/mock-auth.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { installPlatformLifecycle } from "../../../test/platform-lifecycle.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";
import {
  billing,
  setBilling,
  openWorkspace,
  packages,
} from "./workspace-billing-fixtures.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import {
  promptEvent,
  RUN_THREAD_ID,
  RUN_PATH,
} from "./chat-run-test-fixtures.ts";
const context = testContext();
async function paywall() {
  const run = crypto.randomUUID();
  mockChatLifecycle(context, {
    threadId: RUN_THREAD_ID,
    chatEvents: [
      promptEvent({
        id: crypto.randomUUID(),
        seqId: 1,
        runId: run,
        text: "Prepare harbor notes",
      }),
      {
        id: crypto.randomUUID(),
        role: "assistant",
        content: null,
        error: "insufficient_credits",
        seqId: 2,
        createdAt: "2026-08-01T10:00:02Z",
        runId: run,
      },
      {
        id: crypto.randomUUID(),
        role: "assistant",
        content: null,
        failureReason: "insufficient_credits",
        runLifecycleEvent: "failed",
        seqId: 3,
        createdAt: "2026-08-01T10:00:03Z",
        runId: run,
      },
    ],
  });
  setBilling(context, () => {
    return billing("limited-free-1", { credits: 0, canBuyCredits: false });
  });
  packages(context);
  await openWorkspace(context, RUN_PATH);
  click(await findFastControl("button", "Upgrade to Pro"));
  const plans = await screen.findByRole("dialog", { name: "Choose a plan" });
  click(await findFastControl("button", "Start with Pro", plans));
  const configuration = await screen.findByRole("dialog", {
    name: "Configure member packages",
  });
  return await findFastControl("button", "Upgrade to Pro", configuration);
}
test.each([false, true])(
  "acquisition-checkout-001 Ctrl-click opens Stripe while its authenticated acquisition receipt is pending (review: %s)",
  async (reviewRequired) => {
    const stripe = "https://checkout.example.test/stripe/harbor",
      event = context.mocks.deferred<{
        request: Request;
        body: { tag: string; eventId: string };
      }>(),
      gate = context.mocks.deferred<void>();
    context.mocks.http.get(stripe, () => {
      return new HttpResponse("<title>Harbor checkout</title>", {
        headers: { "Content-Type": "text/html" },
      });
    });
    context.mocks.http.post("*/api/events", async ({ request }) => {
      const body = (await request.json()) as { tag: string; eventId: string };
      if (body.tag === "checkout-start") {
        event.resolve({ request, body });
        await gate.promise;
      }
      return HttpResponse.json({ ok: true });
    });
    context.mocks.api(
      billingUsagePackCheckoutContract.create,
      ({ body, respond }) => {
        if (reviewRequired && !body.previewToken) {
          return respond(200, {
            status: "preview",
            tier: "pro",
            purchaseType: "usage_pack",
            immediateAmountCents: 2000,
            nextRecurringAmountCents: 2000,
            currency: "usd",
            previewToken: "reviewed-pro-quote",
            expiresAt: "2026-03-15T12:10:00Z",
          });
        }
        return respond(200, { url: stripe });
      },
    );
    const tabs = vi.spyOn(DetachedBrowserContext.prototype, "newPage"),
      upgrade = await paywall();
    fireEvent.click(upgrade, { ctrlKey: true });
    if (reviewRequired) {
      const review = await screen.findByRole("dialog", {
        name: "Order summary",
      });
      click(await findFastControl("button", "Confirm", review));
    }
    const { request, body } = await event.promise;
    expect(body.eventId).toMatch(
      /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/iu,
    );
    expect(request.credentials).toBe("include");
    expect(request.headers.get("authorization")).toMatch(/^Bearer .+$/u);
    expect(request.headers.get("content-type")).toMatch(/application\/json/u);
    await waitFor(() => {
      expect(
        tabs.mock.results.some((r) => {
          return r.value.url === stripe;
        }),
      ).toBeTruthy();
    });
    expect(request.signal.aborted).toBeFalsy();
    expect(location.pathname).toBe(RUN_PATH);
    gate.resolve();
    for (const entry of tabs.mock.results) {
      await entry.value.close();
    }
  },
);
test("acquisition-checkout-003 confirming an expired Pro quote keeps both quoted amounts and the retry action visible", async () => {
  const expiry = context.mocks.deferred<string>();
  context.mocks.api(
    billingUsagePackCheckoutContract.create,
    ({ body, respond }) => {
      if (body.previewToken) {
        expiry.resolve(body.previewToken);
        return respond(409, {
          error: {
            code: "BILLING_PREVIEW_EXPIRED",
            message: "The plan quote expired",
          },
        });
      }
      return respond(200, {
        status: "preview",
        tier: "pro",
        purchaseType: "usage_pack",
        immediateAmountCents: 2000,
        nextRecurringAmountCents: 2000,
        currency: "usd",
        previewToken: "local-pro-quote",
        expiresAt: "2026-03-15T12:10:00Z",
      });
    },
  );
  click(await paywall());
  const dialog = await screen.findByRole("dialog", { name: "Order summary" });
  await waitFor(() => {
    return expect(within(dialog).getAllByText("$20.00")).toHaveLength(2);
  });
  const confirm = await findFastControl("button", "Confirm", dialog);
  mockNow(new Date("2026-03-15T12:11:00Z"), context.signal);
  click(confirm);
  await expect(expiry.promise).resolves.toBe("local-pro-quote");
  await within(dialog).findByText("Could not prepare the subscription change.");
  expect(within(dialog).getAllByText("$20.00")).toHaveLength(2);
  expect(confirm).toBeEnabled();
});

test("acquisition-checkout-004 Safari releases page work on unload while the checkout receipt keeps sending", async () => {
  context.mocks.browser.userAgent(
    "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/27.2 Safari/605.1.15",
  );
  installPlatformLifecycle(context.signal);
  const stripe = "https://checkout.example.test/stripe/harbor",
    event = context.mocks.deferred<Request>(),
    gate = context.mocks.deferred<void>();
  context.mocks.http.get(stripe, () => {
    return new HttpResponse("<title>Harbor checkout</title>", {
      headers: { "Content-Type": "text/html" },
    });
  });
  context.mocks.http.post("*/api/events", async ({ request }) => {
    const body = (await request.clone().json()) as { tag: string };
    if (body.tag === "checkout-start") {
      event.resolve(request);
      await gate.promise;
    }
    return HttpResponse.json({ ok: true });
  });
  const authenticating = context.mocks.deferred<void>();
  const token = context.mocks.deferred<string>();
  context.mocks.api(billingUsagePackCheckoutContract.create, ({ respond }) => {
    mockedClerk.sessionGetToken.mockImplementationOnce(() => {
      authenticating.resolve();
      return token.promise;
    });
    return respond(200, { url: stripe });
  });
  const tabs = vi.spyOn(DetachedBrowserContext.prototype, "newPage"),
    upgrade = await paywall();
  fireEvent.click(upgrade, { ctrlKey: true });
  await authenticating.promise;
  await waitFor(() => {
    expect(
      tabs.mock.results.some((r) => {
        return r.value.url === stripe;
      }),
    ).toBeTruthy();
  });
  // Leaving the checkout page must not cancel the receipt's token read.
  window.history.pushState(null, "", "/");
  window.dispatchEvent(new PopStateEvent("popstate"));
  await screen.findByRole("textbox", { name: "Message" });
  token.resolve("receipt-token");
  const request = await event.promise;
  expect(request.headers.get("authorization")).toBe("Bearer receipt-token");
  window.dispatchEvent(new Event("unload"));
  expect(window._okou?.rootSignal.aborted).toBeTruthy();
  expect(request.signal.aborted).toBeFalsy();
  gate.resolve();
  for (const entry of tabs.mock.results) {
    await entry.value.close();
  }
});

test("acquisition-checkout-005 confirms only the refreshed saved-card quote and blocks stale prices", async () => {
  const gate = context.mocks.deferred<void>();
  const confirmed = context.mocks.deferred<string>();
  context.mocks.api(
    billingUsagePackCheckoutContract.create,
    async ({ body, respond }) => {
      if (body.previewToken) {
        confirmed.resolve(body.previewToken);
        return respond(409, {
          error: { code: "CONFLICT", message: "Expired preview" },
        });
      }
      if (body.promotionCode === "BAD") {
        return respond(400, {
          error: { code: "BAD_REQUEST", message: "Invalid promotion" },
        });
      }
      if (body.promotionCode) {
        await gate.promise;
      }
      return respond(200, {
        status: "preview",
        tier: "pro",
        purchaseType: "usage_pack",
        promotionCodesEnabled: true,
        immediateAmountCents: body.promotionCode ? 1600 : 2000,
        nextRecurringAmountCents: 2000,
        currency: "usd",
        previewToken: body.promotionCode ? "discounted" : "original",
        expiresAt: "2026-03-15T12:10:00Z",
        ...(body.promotionCode
          ? {
              promotion: {
                code: "SAVE",
                duration: "once" as const,
                months: null,
                subtotalCents: 2000,
                discountCents: 400,
              },
            }
          : {}),
      });
    },
  );
  click(await paywall());
  const button = async (name: string) => {
    return await findFastControl("button", name);
  };
  click(await button("Add promotion code"));
  const input = await screen.findByRole("textbox", { name: "Promotion code" });
  fireEvent.change(input, { target: { value: "BAD" } });
  click(await button("Apply"));
  await screen.findByText(
    "This code is invalid or unavailable for this purchase.",
  );
  await expect(button("Confirm")).resolves.toBeDisabled();
  fireEvent.change(input, { target: { value: " save " } });
  click(await button("Apply"));
  await expect(button("Confirm")).resolves.toBeDisabled();
  expect(input).toBeDisabled();
  gate.resolve();
  await expect(button("Confirm $16.00")).resolves.toBeEnabled();
  expect(screen.getByText("−$4.00")).toBeInTheDocument();
  expect(
    screen.getByText("Your discount applies to your first payment only."),
  ).toBeInTheDocument();
  expect(screen.getByText("SAVE")).toBeInTheDocument();
  click(await button("Remove promotion code"));
  await expect(button("Confirm $20.00")).resolves.toBeEnabled();
  expect(screen.queryByText("SAVE")).not.toBeInTheDocument();
  click(await button("Add promotion code"));
  fireEvent.change(
    await screen.findByRole("textbox", { name: "Promotion code" }),
    { target: { value: "SAVE" } },
  );
  click(await button("Apply"));
  click(await button("Confirm $16.00"));
  await expect(confirmed.promise).resolves.toBe("discounted");
  await screen.findByText(
    "Your quote changed or expired. Apply the code again or remove it.",
  );
  await expect(button("Confirm")).resolves.toBeDisabled();
  click(await button("Remove promotion code"));
  await expect(button("Confirm $20.00")).resolves.toBeEnabled();
  expect(screen.queryByText("−$4.00")).not.toBeInTheDocument();
});
