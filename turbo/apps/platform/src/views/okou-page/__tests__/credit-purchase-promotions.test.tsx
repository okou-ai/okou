import { billingCreditCheckoutContract } from "@okouai/api-contracts/contracts/billing";
import { screen, waitFor, within } from "@testing-library/react";
import { expect, test } from "vitest";
import { click, fill } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  action,
  billing,
  findAction,
  openWorkspace,
  setBilling,
} from "./workspace-billing-fixtures.ts";

const context = testContext();
const preview = Object.freeze({
  status: "preview" as const,
  credits: 20_000,
  currency: "usd",
  amountCents: 2000,
  expiresAt: "2026-03-15T12:15:00.000Z",
  previewToken: "original",
});
const pay = "Pay and add credits";

async function openCreditReview() {
  setBilling(context, () => {
    return billing("limited-free-1");
  });
  await openWorkspace(context);
  const buy = await action("Quick buy $20.00");
  await waitFor(() => {
    expect(buy).toBeEnabled();
  });
  click(buy);
  return screen.findByRole("dialog", { name: "Review credit purchase" });
}

test("shows why a fully discounted credit purchase costs zero without offering a second discount", async () => {
  context.mocks.api(billingCreditCheckoutContract.create, ({ respond }) => {
    return respond(200, {
      ...preview,
      subtotalCents: 2000,
      amountCents: 0,
      appliedDiscounts: [
        {
          name: "Welcome",
          amountCents: 2000,
          percentOff: 100,
          duration: "forever",
        },
      ],
    });
  });
  const review = await openCreditReview();
  for (const label of [
    "+20,000",
    "$20.00",
    "Welcome",
    "100% off",
    "−$20.00",
    "$0.00",
  ]) {
    expect(within(review).getByText(label)).toBeInTheDocument();
  }
  expect(findAction("Add promotion code", review)).toBeUndefined();
  expect(findAction(pay, review)).toBeEnabled();
});

function mockCreditPrices(pending?: Promise<void>) {
  context.mocks.api(
    billingCreditCheckoutContract.create,
    async ({ body, respond }) => {
      expect(body.credits).toBe(20_000);
      if (body.promotionCode === "BAD") {
        return respond(400, {
          error: { code: "BAD_REQUEST", message: "Invalid code" },
        });
      }
      if (body.promotionCode === "OLD") {
        // An older API can ignore the code and return a full-price preview.
        return respond(200, preview);
      }
      if (!body.promotionCode) {
        return respond(200, { ...preview, promotionCodesEnabled: true });
      }
      await pending;
      return respond(200, {
        ...preview,
        promotionCodesEnabled: true,
        amountCents: 1500,
        previewToken: "discounted",
        promotion: {
          code: "SAVE",
          percentOff: 25,
          subtotalCents: 2000,
          discountCents: 500,
          duration: "once",
          months: null,
        },
      });
    },
  );
}

async function editPromotion(review: HTMLElement) {
  click(await action("Add promotion code", review));
  return within(review).findByRole("textbox", {
    name: "Promotion code",
  });
}

test("keeps payment disabled when the API rejects or ignores the code", async () => {
  mockCreditPrices();
  const review = await openCreditReview();
  const input = await editPromotion(review);
  await fill(input, "BAD");
  click(await action("Apply", review));
  await within(review).findByText(
    "This code is invalid or unavailable for this purchase.",
  );
  expect(findAction(pay, review)).toBeDisabled();
  await fill(input, "OLD");
  click(await action("Apply", review));
  await within(review).findByText("Couldn’t update the price. Try again.");
  expect(findAction(pay, review)).toBeDisabled();
});

test("applies, removes and confirms the latest credit price with the original credit amount", async () => {
  const gate = context.mocks.deferred<void>();
  mockCreditPrices(gate.promise);
  context.mocks.api(
    billingCreditCheckoutContract.confirm,
    ({ body, respond }) => {
      expect(body.previewToken).toBe("discounted");
      return respond(200, { status: "completed", hostedInvoiceUrl: null });
    },
  );
  const review = await openCreditReview();
  const input = await editPromotion(review);
  await fill(input, " save ");
  click(await action("Apply", review));
  expect(input).toBeDisabled();
  expect(findAction(pay, review)).toBeDisabled();
  gate.resolve();
  await within(review).findByText("SAVE");
  for (const label of ["+20,000", "$20.00", "−$5.00", "$15.00", "25% off"]) {
    expect(within(review).getByText(label)).toBeInTheDocument();
  }
  click(await action("Remove promotion code", review));
  await action("Add promotion code", review);
  expect(within(review).getByText("$20.00")).toBeInTheDocument();
  expect(findAction(pay, review)).toBeEnabled();
  await fill(await editPromotion(review), "SAVE");
  click(await action("Apply"));
  await screen.findByText("SAVE");
  click(await action(pay));
  await expect(
    screen.findByText(
      "Payment confirmed. Credits will appear after Stripe processes the invoice.",
    ),
  ).resolves.toBeInTheDocument();
});

test("returns an expired credit quote to the editor before accepting another payment", async () => {
  mockCreditPrices();
  context.mocks.api(billingCreditCheckoutContract.confirm, ({ respond }) => {
    return respond(400, {
      error: { code: "BAD_REQUEST", message: "Expired quote" },
    });
  });
  const review = await openCreditReview();
  await fill(await editPromotion(review), "SAVE");
  click(await action("Apply", review));
  await within(review).findByText("$15.00");
  click(await action(pay, review));
  await within(review).findByText(
    "Your quote changed or expired. Apply the code again or remove it.",
  );
  expect(within(review).getByRole("textbox")).toHaveValue("SAVE");
  expect(findAction(pay, review)).toBeDisabled();
  click(await action("Apply", review));
  await within(review).findByText("$15.00");
  expect(findAction(pay, review)).toBeEnabled();
});
