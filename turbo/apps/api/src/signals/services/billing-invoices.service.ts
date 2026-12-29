import { computed, type Computed } from "ccstate";
import type { BillingInvoicesResponse } from "@okouai/api-contracts/contracts/billing";
import { orgMetadata } from "@okouai/db/schema/org-metadata";
import { eq } from "drizzle-orm";

import { db$ } from "../external/db";
import {
  listStripeInvoices,
  type StripeListedInvoice,
} from "../external/stripe-client";
import { now } from "../../lib/time";

/**
 * Stripe keeps an unpaid invoice `open` before and after payment goes wrong.
 * An invoice with a due date is late once that date passes. One that charges
 * automatically has no due date, so a payment attempt that left it open is the
 * signal, as it is for a `past_due` subscription.
 */
function invoiceStatus(invoice: StripeListedInvoice): string | null {
  if (invoice.status !== "open") {
    return invoice.status;
  }
  const late =
    invoice.due_date === null
      ? invoice.attempted
      : invoice.due_date * 1000 < now();
  return late ? "past_due" : "open";
}

export function orgInvoices(
  orgId: string,
): Computed<Promise<BillingInvoicesResponse>> {
  return computed(async (get): Promise<BillingInvoicesResponse> => {
    const db = get(db$);

    const [row] = await db
      .select({ stripeCustomerId: orgMetadata.stripeCustomerId })
      .from(orgMetadata)
      .where(eq(orgMetadata.orgId, orgId))
      .limit(1);

    if (!row?.stripeCustomerId) {
      return { invoices: [] };
    }

    const result = await listStripeInvoices(row.stripeCustomerId);

    return {
      invoices: result.map((inv) => {
        return {
          id: inv.id,
          number: inv.number,
          date: inv.created,
          // Nothing is paid on an unsettled invoice, so it shows what is owed.
          amount: inv.status === "paid" ? inv.amount_paid : inv.amount_due,
          status: invoiceStatus(inv),
          hostedInvoiceUrl: inv.hosted_invoice_url,
        };
      }),
    };
  });
}
