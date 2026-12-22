import { settle } from "../utils";
import { randomUUID } from "node:crypto";
import { stripeObjectId } from "./stripe-billing-helpers";
import { and, eq, isNull, or } from "drizzle-orm";
import { christmasOrders as orders } from "@okouai/db/schema/christmas-2026";
import { optionalEnv } from "../../lib/env";
import { nowDate } from "../../lib/time";
import type { Db } from "../external/db";
import {
  getStripeClient,
  type StripeClient,
  type StripePrice,
  type StripeCheckoutSessionCreateParams,
} from "../external/stripe-client";

const minimumSubtotalUsd = 20;
const opens = Date.parse("2026-12-25T08:00Z");
const ends = Date.parse("2027-01-11T08:00Z");
export function offerActive(at: Date) {
  return (
    optionalEnv("CHRISTMAS_2026_ENABLED") === "true" &&
    !!optionalEnv("CHRISTMAS_2026_COUPON_ID") &&
    at.getTime() >= opens &&
    at.getTime() < ends
  );
}

type Category = "topup" | "pro";
export interface ChristmasOffer {
  readonly userId: string;
  readonly orgId: string;
  readonly category: Category;
  readonly previousAttempt: string | null;
  readonly previousSession: string | null;
}

export class HolidayCheckoutConflict extends Error {
  constructor() {
    super(
      "Another holiday checkout is processing. Check its payment status before retrying.",
    );
  }
}

async function currentOffer(db: Db, userId: string, orgId: string) {
  const [row] = await db
    .select()
    .from(orders)
    .where(or(eq(orders.userId, userId), eq(orders.orgId, orgId)));
  if (!row) {
    return { state: "ready" as const, row };
  }
  if (row.orgId !== orgId || row.userId !== userId) {
    return { state: "assigned" as const, row };
  }
  if (row.paidAt) {
    return { state: "used" as const, row };
  }
  if (!row.sessionId) {
    const state = row.reservedUntil > nowDate() ? "pending" : "ready";
    return { state, row } as const;
  }
  const session = await getStripeClient().checkout.sessions.retrieve(
    row.sessionId,
  );
  if (
    session.id !== row.sessionId ||
    session.metadata?.christmasAttempt !== row.attempt
  ) {
    throw new HolidayCheckoutConflict();
  }
  if (session.payment_status === "paid") {
    await db
      .update(orders)
      .set({ paidAt: nowDate() })
      .where(
        and(
          eq(orders.userId, userId),
          eq(orders.attempt, row.attempt),
          isNull(orders.paidAt),
        ),
      );
    return { state: "used" as const, row };
  }
  if (session.status === "open" || session.status === "expired") {
    return { state: "ready" as const, row };
  }
  // Asynchronous payments can be complete but still unpaid. Never issue a second discount.
  return { state: "pending" as const, row };
}

export async function christmasOfferState(
  db: Db,
  userId: string,
  orgId: string,
) {
  const offer = await settle(currentOffer(db, userId, orgId));
  return offer.ok ? offer.value.state : ("unavailable" as const);
}

export async function eligibleOffer(
  db: Db,
  userId: string,
  orgId: string,
  category: Category,
  credits = 0,
): Promise<ChristmasOffer | undefined> {
  if (
    !offerActive(nowDate()) ||
    (category === "topup" && Math.ceil(credits / 1000) < minimumSubtotalUsd)
  ) {
    return undefined;
  }
  const { state, row } = await currentOffer(db, userId, orgId);
  if (state === "used" || state === "assigned") {
    return undefined;
  }
  if (state !== "ready") {
    throw new HolidayCheckoutConflict();
  }
  return {
    userId,
    orgId,
    category,
    previousAttempt: row?.attempt ?? null,
    previousSession: row?.sessionId ?? null,
  };
}

// One Stripe promotion per issuance. Reconcile a lost response by the original,
// unguessable code before using the same Stripe idempotency key.
async function bindPromotion(
  db: Db,
  stripe: StripeClient,
  order: typeof orders.$inferSelect,
  couponId: string,
  recovering: boolean,
) {
  if (order.promotionCodeId) {
    return order.promotionCodeId;
  }
  const code = "OKOU" + order.issuanceId.replaceAll("-", "");
  const customer = order.customerId;
  const existing = recovering
    ? (
        await stripe.promotionCodes.list({
          code,
          customer,
          limit: 2,
          expand: [],
        })
      ).data
    : [];
  if (existing.length > 1) {
    throw new HolidayCheckoutConflict();
  }
  const prior = existing[0];
  if (prior && (prior.code !== code || prior.promotion.coupon !== couponId)) {
    throw new HolidayCheckoutConflict();
  }
  const promotion =
    prior ??
    (await stripe.promotionCodes.create(
      {
        promotion: { type: "coupon", coupon: couponId },
        code,
        customer,
        max_redemptions: 1,
        // Also enforce the subtotal at Stripe if someone enters the code manually.
        restrictions: {
          minimum_amount: minimumSubtotalUsd * 100,
          minimum_amount_currency: "usd",
        },
        expires_at: Math.floor(ends / 1000),
      },
      { idempotencyKey: order.issuanceId },
    ));
  if (!promotion.id || stripeObjectId(promotion.customer) !== customer) {
    throw new HolidayCheckoutConflict();
  }
  const [saved] = await db
    .update(orders)
    .set({ promotionCodeId: promotion.id, issuedAt: nowDate() })
    .where(
      and(
        eq(orders.issuanceId, order.issuanceId),
        eq(orders.attempt, order.attempt),
        isNull(orders.promotionCodeId),
      ),
    )
    .returning({ id: orders.id });
  if (!saved) {
    throw new HolidayCheckoutConflict();
  }
  return promotion.id;
}

function isEligiblePrice(
  category: Category,
  params: StripeCheckoutSessionCreateParams,
  price: StripePrice,
) {
  const first = params.line_items?.[0];
  if (
    !first ||
    !price.active ||
    price.id !== first.price ||
    price.currency !== "usd" ||
    !price.unit_amount
  ) {
    return false;
  }
  return category === "topup"
    ? params.mode === "payment" &&
        price.type === "one_time" &&
        price.unit_amount === 100 &&
        (first.quantity ?? 0) >= minimumSubtotalUsd
    : params.mode === "subscription" &&
        price.type === "recurring" &&
        first.quantity === 1;
}

function discountProducts(
  coupon: Awaited<ReturnType<StripeClient["coupons"]["retrieve"]>>,
  couponId: string,
) {
  if (
    coupon.id !== couponId ||
    !coupon.valid ||
    coupon.duration !== "once" ||
    coupon.percent_off !== 30 ||
    coupon.max_redemptions === 1 ||
    (coupon.redeem_by ?? Infinity) < ends / 1000 ||
    !coupon.applies_to?.products.length
  ) {
    throw new Error("Invalid Christmas coupon configuration");
  }
  return coupon.applies_to.products;
}

async function validateDiscount(
  stripe: StripeClient,
  category: Category,
  params: StripeCheckoutSessionCreateParams,
  couponId: string,
) {
  const first = params.line_items?.[0];
  if (!first?.price) {
    throw new HolidayCheckoutConflict();
  }
  const [price, coupon] = await Promise.all([
    stripe.prices.retrieve(first.price),
    stripe.coupons.retrieve(couponId),
  ]);
  const products = discountProducts(coupon, couponId);
  const product =
    typeof price.product === "string" ? price.product : price.product.id;
  if (
    !product ||
    !products.includes(product) ||
    !isEligiblePrice(category, params, price)
  ) {
    throw new Error("Invalid holiday price configuration");
  }
  for (const extra of params.line_items?.slice(1) ?? []) {
    if (!extra.price) {
      throw new Error("Missing add-on price");
    }
    const item = await stripe.prices.retrieve(extra.price);
    if (
      products.includes(
        typeof item.product === "string" ? item.product : item.product.id,
      )
    ) {
      throw new Error("Pro discount requires a separate plan product");
    }
  }
}

async function retirePreviousCheckout(
  stripe: StripeClient,
  { previousSession, previousAttempt }: ChristmasOffer,
) {
  if (previousSession) {
    const existing = await stripe.checkout.sessions.retrieve(previousSession);
    if (
      existing.id !== previousSession ||
      existing.metadata?.christmasAttempt !== previousAttempt ||
      existing.payment_status === "paid"
    ) {
      throw new HolidayCheckoutConflict();
    }
    const prior =
      existing.status === "open"
        ? await stripe.checkout.sessions.expire(previousSession)
        : existing;
    if (prior.status !== "expired") {
      throw new HolidayCheckoutConflict();
    }
  }
}

// Both purchase paths share one workspace promotion and one live URL.
// Retire an open URL before replacing it. A lost expiration race never admits a second order.
export async function discountedCheckout(
  db: Db,
  stripe: StripeClient,
  offer: ChristmasOffer,
  params: StripeCheckoutSessionCreateParams,
) {
  const { userId, orgId, category, previousAttempt } = offer;
  const customerId = params.customer;
  const couponId = optionalEnv("CHRISTMAS_2026_COUPON_ID");
  if (!customerId || !couponId || !offerActive(nowDate())) {
    throw new HolidayCheckoutConflict();
  }
  await validateDiscount(stripe, category, params, couponId);
  await retirePreviousCheckout(stripe, offer);
  const at = nowDate();
  if (!offerActive(at)) {
    throw new HolidayCheckoutConflict();
  }
  const attempt = randomUUID();
  // Checkout enforces a 30-minute minimum lifetime. Coupon redemption is capped separately.
  const expiry = Math.floor((at.getTime() + 32 * 60 * 1000) / 1000);
  const lease = new Date((expiry + 60) * 1000);
  // A new checkout can only replace the session. It cannot move an issued
  // promotion to a new customer, switch the recipient, or allocate a new code.
  const reservation = {
    attempt,
    category,
    sessionId: null,
    reservedUntil: lease,
  };
  const [order] = previousAttempt
    ? await db
        .update(orders)
        .set(reservation)
        .where(
          and(
            eq(orders.userId, userId),
            eq(orders.orgId, orgId),
            eq(orders.customerId, customerId),
            eq(orders.attempt, previousAttempt),
            isNull(orders.paidAt),
          ),
        )
        .returning()
    : await db
        .insert(orders)
        .values({
          userId,
          orgId,
          customerId,
          issuanceId: randomUUID(),
          ...reservation,
        })
        .onConflictDoNothing()
        .returning();
  if (!order) {
    throw new HolidayCheckoutConflict();
  }
  const promotionCodeId = await bindPromotion(
    db,
    stripe,
    order,
    couponId,
    previousAttempt !== null,
  );
  const request = { ...params };
  delete request.allow_promotion_codes;
  if (!offerActive(nowDate())) {
    throw new HolidayCheckoutConflict();
  }
  const session = await stripe.checkout.sessions.create(
    {
      ...request,
      discounts: [{ promotion_code: promotionCodeId }],
      expires_at: expiry,
      metadata: {
        ...params.metadata,
        christmasOffer: "2026",
        christmasAttempt: attempt,
      },
    },
    { idempotencyKey: attempt },
  );
  const stored = await db
    .update(orders)
    .set({ sessionId: session.id })
    .where(
      and(
        eq(orders.userId, userId),
        eq(orders.attempt, attempt),
        isNull(orders.sessionId),
      ),
    );
  if (stored.rowCount !== 1) {
    await stripe.checkout.sessions.expire(session.id);
    throw new HolidayCheckoutConflict();
  }
  return session;
}

// Only a verified terminal event can release a completed, unpaid session.
// Matching both identifiers keeps stale deliveries away from a newer order.
export async function settleChristmasCheckout(
  db: Db,
  session: {
    readonly id: string;
    readonly metadata?: Readonly<Record<string, string>> | null;
  },
  paidAt: Date | null,
) {
  const attempt = session.metadata?.christmasAttempt;
  if (session.metadata?.christmasOffer !== "2026" || !attempt) {
    return;
  }
  await db
    .update(orders)
    .set(paidAt ? { paidAt } : { sessionId: null, reservedUntil: nowDate() })
    .where(
      and(
        eq(orders.sessionId, session.id),
        eq(orders.attempt, attempt),
        isNull(orders.paidAt),
      ),
    );
}
