import { randomUUID } from "node:crypto";
import Stripe from "stripe";

import {
  isObject,
  previewHeaders,
  requestApi,
  RunnerApiError,
} from "./api-response";
import { stripeTestSessionId } from "./stripe-checkout-url";

// The preview webhook rejects usage-pack snapshots with malformed UUIDs.
const SNAPSHOT_ID =
  /^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;

interface PreviewBilling {
  readonly jobRef: string;
  readonly apiUrl: string;
  readonly vercelAutomationBypassSecret?: string;
  readonly webhookSecret: string;
  readonly stripeSecretKey: string;
}

function checkoutItems(session: Stripe.Checkout.Session, planPrice: string) {
  const lines = session.line_items;
  if (!lines || lines.has_more !== false || lines.data.length !== 2) {
    throw new RunnerApiError("Expected a base plan and one usage pack");
  }
  const items = lines.data.map(({ price, quantity }) => {
    if (
      !price ||
      !/^price_[a-zA-Z0-9_]+$/.test(price.id) ||
      price.livemode !== false ||
      price.active !== true ||
      price.currency !== "usd" ||
      price.recurring?.interval !== "month" ||
      price.recurring.interval_count !== 1 ||
      quantity !== 1
    ) {
      throw new RunnerApiError("Unexpected runner Checkout price or quantity");
    }
    return { price: price.id, quantity };
  });
  if (
    !items.some((item) => item.price === planPrice) ||
    items[0].price === items[1].price
  ) {
    throw new RunnerApiError("Runner Checkout plan does not match its prices");
  }
  return items;
}

function matchesPreview(
  metadata: Stripe.Metadata | null,
  jobRef: string,
  organizationId: string,
) {
  return (
    metadata?.vm0_environment === "preview" &&
    metadata.job_ref === jobRef &&
    metadata.orgId === organizationId
  );
}

function paidInvoice(
  subscription: Stripe.Subscription,
  customer: string,
  metadata: Stripe.Metadata,
  items: readonly { price: string; quantity: number }[],
) {
  const invoice = subscription.latest_invoice;
  const fields = Object.entries(metadata);
  if (
    subscription.livemode !== false ||
    subscription.status !== "active" ||
    !subscription.id.startsWith("sub_") ||
    subscription.customer !== customer ||
    !fields.every(([key, value]) => subscription.metadata[key] === value) ||
    subscription.items.has_more !== false ||
    subscription.items.data.length !== items.length ||
    !items.every(({ price, quantity }) =>
      subscription.items.data.some(
        (item) => item.price.id === price && item.quantity === quantity,
      ),
    ) ||
    !invoice ||
    typeof invoice === "string"
  ) {
    throw new RunnerApiError(
      "Stripe did not return the matching active test subscription with an invoice",
    );
  }

  const details = invoice.parent?.subscription_details;
  const pack = items.find((item) => item.price !== metadata.priceId);
  if (
    invoice.livemode !== false ||
    !invoice.id?.startsWith("in_") ||
    invoice.customer !== customer ||
    invoice.status !== "paid" ||
    invoice.billing_reason !== "subscription_create" ||
    invoice.currency !== "usd" ||
    !(invoice.amount_paid > 0) ||
    !details ||
    details.subscription !== subscription.id ||
    !fields.every(([key, value]) => details.metadata?.[key] === value) ||
    invoice.lines.has_more !== false ||
    !pack ||
    !invoice.lines.data.some(
      (line) =>
        line.pricing?.price_details?.price === pack.price &&
        line.quantity === pack.quantity &&
        line.amount > 0,
    )
  ) {
    throw new RunnerApiError(
      "Stripe did not return a matching paid usage pack invoice",
    );
  }
  return invoice;
}

async function deliver(
  preview: PreviewBilling,
  type: "checkout.session.completed" | "invoice.paid",
  object: { id: string },
) {
  const payload = JSON.stringify({
    id: `evt_runner_${object.id}`,
    object: "event",
    type,
    created: Math.floor(Date.now() / 1000),
    livemode: false,
    data: { object },
  });
  const headers = previewHeaders(preview.vercelAutomationBypassSecret);
  headers.set("x-client-request-id", randomUUID());
  headers.set(
    "stripe-signature",
    Stripe.webhooks.generateTestHeaderString({
      payload,
      secret: preview.webhookSecret,
    }),
  );
  const response = await requestApi(
    `deliver ${type}`,
    new URL("/api/webhooks/stripe", preview.apiUrl),
    // Redeliver only the identical signed event. Never restart the purchase.
    { method: "POST", headers, body: payload, retryPreview404: true },
  );
  if (response.status !== 200 || (await response.text()) !== "OK") {
    throw new RunnerApiError(`Preview did not acknowledge ${type}`);
  }
}

// The SDK may wrap a network or non-JSON response without an HTTP status.
// Preserve the operation and error class, never a provider message or URL.
async function stripeRequest<T>(
  operation: string,
  request: Promise<T>,
): Promise<T> {
  try {
    return await request;
  } catch (error) {
    if (!(error instanceof Stripe.errors.StripeError)) throw error;
    const requestId =
      error.requestId && /^req_[a-zA-Z0-9]+$/.test(error.requestId)
        ? error.requestId
        : "unavailable";
    const detail = isObject(error.raw) ? error.raw.detail : undefined;
    const cause =
      isObject(detail) && isObject(detail.cause) ? detail.cause : detail;
    const reason =
      isObject(cause) &&
      typeof cause.code === "string" &&
      /^(?:E(?:TIMEDOUT|CONNRESET|CONNREFUSED|NOTFOUND|AI_AGAIN|NETUNREACH|PIPE)|UND_ERR_[A-Z_]+)$/.test(
        cause.code,
      )
        ? ` ${cause.code}`
        : "";
    throw new RunnerApiError(
      `Stripe ${operation} failed: ${error.type}${reason} (HTTP ${error.statusCode ?? "unavailable"}, request_id=${requestId})`,
    );
  }
}

export function createRunnerCheckoutProvisioner(preview: PreviewBilling) {
  if (
    !/^(sk|rk)_test_[a-zA-Z0-9_]+$/.test(preview.stripeSecretKey) ||
    !/^whsec_[a-zA-Z0-9_-]+$/.test(preview.webhookSecret)
  ) {
    throw new RunnerApiError(
      "Runner billing requires a Stripe test key and preview webhook secret",
    );
  }
  const stripe = new Stripe(preview.stripeSecretKey, {
    timeout: 15_000,
    maxNetworkRetries: 1,
    httpClient: Stripe.createFetchHttpClient((input, init) => {
      // Node 22 fetch computes the encoded body length. The undici dispatcher
      // loaded by Clerk rejects duplicate lengths on Stripe POSTs.
      const request = new Request(input, { ...init, redirect: "error" });
      request.headers.delete("content-length");
      return fetch(request);
    }),
  });
  // This event precedes SDK decoding, even when the response is not JSON.
  stripe.on("response", ({ status }: Stripe.ResponseEvent) => {
    if (status >= 400) console.error(`Stripe API returned HTTP ${status}`);
  });

  return async (checkoutUrl: string, organizationId: string) => {
    const sessionId = stripeTestSessionId(checkoutUrl);
    const session = await stripeRequest(
      "retrieve Checkout",
      stripe.checkout.sessions.retrieve(sessionId, {
        expand: ["customer", "line_items"],
      }),
    );
    const { customer, metadata } = session;
    if (
      session.id !== sessionId ||
      session.livemode !== false ||
      session.mode !== "subscription" ||
      session.status !== "open" ||
      session.subscription !== null ||
      !customer ||
      typeof customer === "string" ||
      customer.deleted ||
      !/^cus_[a-zA-Z0-9_]+$/.test(customer.id) ||
      customer.livemode !== false ||
      !matchesPreview(customer.metadata, preview.jobRef, organizationId) ||
      !metadata ||
      !matchesPreview(metadata, preview.jobRef, organizationId) ||
      metadata.tier !== "pro" ||
      metadata.purpose !== "usage_pack_subscription" ||
      !SNAPSHOT_ID.test(metadata.usagePackSubscriptionId)
    ) {
      throw new RunnerApiError(
        "Stripe Checkout does not belong to this runner preview",
      );
    }
    const items = checkoutItems(session, metadata.priceId);

    // The preview retains an open Checkout on retry. Use the same purchase
    // identity for both Stripe writes, including after a lost response.
    const key = `runner:${metadata.usagePackSubscriptionId}`;
    const method = await stripeRequest(
      "attach test card",
      stripe.paymentMethods.attach(
        "pm_card_visa",
        { customer: customer.id },
        { idempotencyKey: `${key}:card` },
      ),
    );
    if (
      method.livemode !== false ||
      method.customer !== customer.id ||
      !method.id.startsWith("pm_")
    ) {
      throw new RunnerApiError("Stripe did not attach the runner test card");
    }
    const subscription = await stripeRequest(
      "create subscription",
      stripe.subscriptions.create(
        {
          customer: customer.id,
          items,
          metadata,
          default_payment_method: method.id,
          payment_behavior: "error_if_incomplete",
          // Ephemeral CI customers should not accumulate monthly test invoices.
          cancel_at_period_end: true,
          expand: ["latest_invoice"],
        },
        { idempotencyKey: `${key}:subscription` },
      ),
    );
    const invoice = paidInvoice(subscription, customer.id, metadata, items);

    // The hosted session stays open. Only the signed completion event links
    // it to the real subscription that the Worker retrieves from Stripe.
    const completed = {
      id: session.id,
      object: session.object,
      mode: session.mode,
      livemode: session.livemode,
      status: "complete",
      payment_status: "paid",
      customer: customer.id,
      subscription: subscription.id,
      invoice: invoice.id,
      metadata,
    };
    // The preview listener can forward the same paid invoice concurrently.
    // Invoice delivery serializes on the subscription and deduplicates by
    // invoice ID. Wait for that receipt before Checkout checks the snapshot.
    await deliver(preview, "invoice.paid", invoice);
    await deliver(preview, "checkout.session.completed", completed);
  };
}
