import { now } from "../../lib/time";
import type {
  StripeInvoice,
  StripeProductRef,
} from "../external/stripe-client";
import {
  invoiceGrantMetadata,
  invoiceGrantPrices,
} from "@okouai/api-contracts/contracts/billing-invoice-grants";
import { env } from "../../lib/env";

export function invoiceGrantPrice(priceId: string | null) {
  if (!priceId) {
    return null;
  }
  const keys = Object.keys(
    invoiceGrantPrices,
  ) as (keyof typeof invoiceGrantPrices)[];
  const match = keys.find((key) => {
    return env(key) === priceId;
  });
  return match ? invoiceGrantPrices[match] : null;
}

export function scopedTaskRewardKey(
  orgId: string,
  userId: string | null,
  taskKey: string,
  instance: string | null,
) {
  return JSON.stringify([orgId, userId, taskKey, instance]);
}

export function taskInvoiceIdentity(metadata: Record<string, string> | null) {
  const parsed = invoiceGrantMetadata.safeParse(metadata);
  if (!parsed.success || !parsed.data.taskKey) {
    return undefined;
  }
  const { orgId, userId, taskKey, taskInstance } = parsed.data;
  return {
    questKey: taskKey,
    rewardKey: scopedTaskRewardKey(
      orgId,
      userId ?? null,
      taskKey,
      taskInstance ?? null,
    ),
  };
}

export interface InvoiceInput {
  readonly created?: number;
  readonly total?: number;
  readonly amount_due?: number;
  readonly status_transitions?: { readonly paid_at?: number | null } | null;
  readonly billing_reason?: string | null;
  readonly status?: StripeInvoice["status"];
  readonly currency?: string;
  readonly paid_out_of_band?: boolean;
  readonly id: string;
  readonly amount_paid: number;
  readonly customer: string | { readonly id: string } | null;
  readonly metadata: Record<string, string> | null;
  readonly subtotal?: number | null;
  readonly lines: {
    readonly has_more?: boolean;
    readonly data: readonly {
      readonly id?: string;
      readonly amount?: number | null;
      readonly discount_amounts?: readonly { readonly amount: number }[] | null;
      readonly subtotal?: number | null;
      readonly quantity?: number | null;
      readonly metadata?: Record<string, string> | null;
      readonly price?: {
        readonly id: string;
        readonly product?: StripeProductRef | null;
      } | null;
      readonly pricing?: {
        readonly price_details?: {
          readonly price?:
            | string
            | {
                readonly id: string;
                readonly product?: StripeProductRef | null;
              }
            | null;
          readonly product?: StripeProductRef | null;
        } | null;
      } | null;
      readonly proration?: boolean;
      readonly taxes?:
        | readonly {
            readonly amount: number;
            readonly tax_behavior: "exclusive" | "inclusive";
          }[]
        | null;
      readonly period: { readonly start?: number; readonly end: number };
      readonly parent: {
        readonly type: "subscription_item_details" | "invoice_item_details";
        readonly subscription_item_details?: {
          readonly proration: boolean;
          readonly proration_details?: {
            readonly credited_items?: unknown;
          } | null;
        } | null;
        readonly invoice_item_details?: {
          readonly proration: boolean;
          readonly proration_details?: {
            readonly credited_items?: unknown;
          } | null;
        } | null;
      } | null;
    }[];
  };
  readonly parent: {
    readonly subscription_details: {
      readonly metadata?: Record<string, string> | null;
      readonly subscription: string | { readonly id: string };
    } | null;
  } | null;
}

export type InvoiceLineInput = InvoiceInput["lines"]["data"][number];

export type GrantTier = "pro" | "team";

export interface BundledMemberCredits {
  readonly userId: string;
  readonly credits: number;
  readonly expiresAt: Date;
}

export interface PlanGrantInvoiceDetails {
  readonly kind: "plan";
  readonly legacy?: true;
  readonly orgId: string;
  readonly tier: GrantTier;
  readonly grantExpiresAt: Date | null;
  readonly creditExpiresAt: Date;
  readonly customerId: string | null;
  readonly credits: number;
  readonly memberUsagePack: BundledMemberCredits | null;
}

export interface OrgGrantInvoiceDetails {
  readonly kind: "credits";
  readonly orgId: string;
  readonly creditExpiresAt: Date;
  readonly customerId: string | null;
  readonly credits: number;
}

export interface MemberGrantInvoiceDetails {
  readonly kind: "usagePackCredits";
  readonly orgId: string;
  readonly userId: string;
  readonly creditsExpiresAt: Date;
  readonly customerId: string;
  readonly credits: number;
}

export type InvoiceGrantDetails =
  PlanGrantInvoiceDetails | OrgGrantInvoiceDetails | MemberGrantInvoiceDetails;

export const CREDIT_PURCHASE_EXPIRES_AT_METADATA_KEY = "creditsExpiresAt";
export function autoRechargeNeverExpiresAt(): Date {
  return new Date("2999-12-31T00:00:00Z");
}

export function parseMetadataDate(value: string): Date | null {
  const trimmedValue = value.trim();
  if (!trimmedValue) {
    return null;
  }

  const parsedDate = /^\d+$/.test(trimmedValue)
    ? new Date(Number(trimmedValue) * 1000)
    : new Date(trimmedValue);

  return Number.isNaN(parsedDate.getTime()) ? null : parsedDate;
}

export function creditPurchaseExpiresAt(
  metadata: Readonly<Record<string, string>>,
): Date | null {
  const expiresAtValue = metadata[CREDIT_PURCHASE_EXPIRES_AT_METADATA_KEY];
  if (!expiresAtValue) {
    return autoRechargeNeverExpiresAt();
  }

  const expiresAt = parseMetadataDate(expiresAtValue);
  if (!expiresAt || expiresAt.getTime() <= now()) {
    return null;
  }

  return expiresAt;
}

export function customerIdFromInvoice(invoice: InvoiceInput): string | null {
  return typeof invoice.customer === "string"
    ? invoice.customer
    : (invoice.customer?.id ?? null);
}

export function invoiceLinePriceId(line: InvoiceLineInput): string | null {
  const pricingPrice = line.pricing?.price_details?.price;
  if (typeof pricingPrice === "string") {
    return line.price?.id ?? pricingPrice;
  }
  return line.price?.id ?? pricingPrice?.id ?? null;
}

export function subscriptionIdFromInvoice(
  invoice: InvoiceInput,
): string | null {
  const subscription = invoice.parent?.subscription_details?.subscription;
  return typeof subscription === "string"
    ? subscription
    : (subscription?.id ?? null);
}

type GrantMetadata = typeof invoiceGrantMetadata._output;

function isGrantLine(invoice: InvoiceInput, line: InvoiceLineInput) {
  return (
    !invoice.lines.has_more &&
    invoice.lines.data.length === 1 &&
    !subscriptionIdFromInvoice(invoice) &&
    !line.proration &&
    !line.parent?.invoice_item_details?.proration &&
    !line.parent?.subscription_item_details &&
    (line.amount ?? 0) >= 0 &&
    (!invoice.currency || invoice.currency === "usd")
  );
}
function isZeroInvoice(invoice: InvoiceInput) {
  return (
    invoice.amount_paid === 0 &&
    (invoice.total ?? invoice.amount_due) === 0 &&
    (invoice.amount_due ?? invoice.total) === 0
  );
}
function planGrant(
  invoice: InvoiceInput,
  m: GrantMetadata,
  tier: GrantTier,
  customerId: string,
  quantity: number,
): PlanGrantInvoiceDetails | null {
  if (
    m.type ||
    !m.planExpiresAt ||
    m.userId ||
    m.taskKey ||
    m.creditsExpiresAt ||
    quantity !== 1 ||
    !isZeroInvoice(invoice)
  ) {
    return null;
  }
  const end = new Date(m.planExpiresAt);
  if (end.getTime() <= now()) {
    return null;
  }
  return {
    kind: "plan",
    orgId: m.orgId,
    tier,
    grantExpiresAt: end,
    creditExpiresAt: end,
    customerId,
    credits: 0,
    memberUsagePack: null,
  };
}
function creditGrant(
  invoice: InvoiceInput,
  m: GrantMetadata,
  units: number,
  customerId: string,
  quantity: number,
): OrgGrantInvoiceDetails | MemberGrantInvoiceDetails | null {
  if (
    m.type !== "credit_purchase" ||
    m.planExpiresAt ||
    (m.taskKey && !isZeroInvoice(invoice))
  ) {
    return null;
  }
  const credits = quantity * units;
  if (
    !Number.isSafeInteger(quantity) ||
    !Number.isSafeInteger(credits) ||
    credits <= 0
  ) {
    return null;
  }
  const end = creditPurchaseExpiresAt(invoice.metadata ?? {});
  if (!end) {
    return null;
  }
  return m.userId
    ? {
        kind: "usagePackCredits",
        orgId: m.orgId,
        userId: m.userId,
        credits,
        creditsExpiresAt: end,
        customerId,
      }
    : {
        kind: "credits",
        orgId: m.orgId,
        credits,
        creditExpiresAt: end,
        customerId,
      };
}

export function registeredInvoiceGrant(
  invoice: InvoiceInput,
): InvoiceGrantDetails | null {
  const line = invoice.lines.data[0];
  if (!line || !isGrantLine(invoice, line)) {
    return null;
  }
  const role = invoiceGrantPrice(invoiceLinePriceId(line));
  const parsed = invoiceGrantMetadata.safeParse(invoice.metadata);
  const customerId = customerIdFromInvoice(invoice);
  if (
    !role ||
    !parsed.success ||
    !customerId ||
    (parsed.data.taskInstance && !parsed.data.taskKey) ||
    (parsed.data.taskCompletionKey && !parsed.data.taskInstance)
  ) {
    return null;
  }
  const quantity = line.quantity ?? 0;
  return role.kind === "plan"
    ? planGrant(invoice, parsed.data, role.tier, customerId, quantity)
    : creditGrant(invoice, parsed.data, role.units, customerId, quantity);
}
