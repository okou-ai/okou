import { billingInvoicesContract } from "@okouai/api-contracts/contracts/billing";
import { screen, within } from "@testing-library/react";
import { expect, test } from "vitest";

import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";

const context = testContext();

test("Open an individual invoice from invoice history", async () => {
  const hostedInvoice = "https://invoice.stripe.test/i/acct_1/inv_march";
  context.mocks.data.org({ id: "org_invoices", name: "Acme", role: "admin" });
  context.mocks.api(billingInvoicesContract.get, ({ respond }) => {
    return respond(200, {
      invoices: [
        {
          id: "in_march_2026",
          number: "OKOU-0326",
          date: Date.parse("2026-03-15T12:00:00.000Z") / 1000,
          amount: 4900,
          status: "paid",
          hostedInvoiceUrl: hostedInvoice,
        },
        {
          id: "in_april_2026",
          number: "OKOU-0426",
          date: Date.parse("2026-04-15T12:00:00.000Z") / 1000,
          amount: 4900,
          status: "past_due",
          hostedInvoiceUrl: null,
        },
      ],
    });
  });

  await setupPage({ context, path: "/?settings=invoices" });

  const invoice = await screen.findByLabelText(
    "Open March 2026 invoice, OKOU-0326",
  );
  expect(invoice).toHaveAttribute("href", hostedInvoice);
  expect(invoice).toHaveAttribute("target", "_blank");
  expect(invoice).toHaveAttribute("rel", "noopener noreferrer");
  expect(invoice).toContainElement(screen.getByText("OKOU-0326"));

  const paid = invoice.closest("tr");
  expect(paid).toHaveTextContent("Paid");
  expect(paid).toHaveTextContent("$49.00");

  const opened: string[] = [];
  invoice.addEventListener("click", (event) => {
    event.preventDefault();
    opened.push(hostedInvoice);
  });
  click(within(paid!).getByText("$49.00"));
  expect(opened).toStrictEqual([hostedInvoice]);

  const unavailable = screen.getByText("OKOU-0426");
  expect(unavailable.closest("a")).toBeNull();
  expect(unavailable.closest("tr")).toHaveTextContent("Past due");
});

test("A failed invoice read is not reported as an empty history", async () => {
  context.mocks.data.org({ id: "org_invoices", name: "Acme", role: "admin" });
  context.mocks.api(billingInvoicesContract.get, ({ respond }) => {
    return respond(403, {
      error: {
        code: "FORBIDDEN",
        message: "Only org admins can view invoices",
      },
    });
  });

  await setupPage({ context, path: "/?settings=invoices" });

  await expect(
    screen.findByText("Couldn’t load your invoices."),
  ).resolves.toBeInTheDocument();
  expect(screen.queryByText("No invoices yet.")).toBeNull();
});
