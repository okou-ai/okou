/** Read-only compatibility for invoices and subscriptions issued before the registered grant Price cutover. */
import { monthlyCreditsForTier } from "./legacy-plan-invoice";
import { getStartedQuestKeySchema } from "@okouai/api-contracts/contracts/get-started";
import { uuid } from "zod";
import { now } from "../../lib/time";
import { logger } from "../../lib/log";
import { tierForKnownPlanPrice } from "./billing-checkout.service";
import { isArchivedBillingMetadata } from "./archived-billing-components";
import {
  autoRechargeNeverExpiresAt,
  creditPurchaseExpiresAt,
  CREDIT_PURCHASE_EXPIRES_AT_METADATA_KEY,
  customerIdFromInvoice,
  invoiceLinePriceId,
  parseMetadataDate,
  type InvoiceInput,
  type InvoiceLineInput,
  type GrantTier,
  type BundledMemberCredits,
  type MemberGrantInvoiceDetails,
  type OrgGrantInvoiceDetails,
  type InvoiceGrantDetails,
} from "./stripe-invoice-contract";

const L = logger("LegacyStripeGrant");
interface LegacyInvoiceFormat {
  readonly priceId: () => string | null;
  readonly purpose: string;
  readonly expiryKey: string;
  readonly entitlementSource: string;
  readonly redemptionSource: string;
  readonly memberCreditSource: string;
  readonly workspaceCreditSource: string;
  readonly taskIssuer: string;
  readonly bundledCreditKey: string;
  readonly memberCreditKey: string;
}

function isDayGrantSource(
  format: LegacyInvoiceFormat,
  source: string | undefined,
): boolean {
  return (
    source === format.entitlementSource || source === format.redemptionSource
  );
}

function legacyDayGrantCreditExpiresAt(
  format: LegacyInvoiceFormat,
  metadata: Readonly<Record<string, string>>,
  cancelAt: Date | null,
): Date | null {
  if (!isDayGrantSource(format, metadata.source)) {
    return null;
  }

  const duration = metadata.duration;
  if (!duration || !/^\d+d$/.test(duration)) {
    return null;
  }

  if (!cancelAt) {
    return null;
  }

  const metadataExpiresAt = metadata[format.expiryKey];
  if (metadataExpiresAt) {
    const date = new Date(metadataExpiresAt);
    if (
      !Number.isNaN(date.getTime()) &&
      Math.floor(date.getTime() / 1000) ===
        Math.floor(cancelAt.getTime() / 1000)
    ) {
      return date;
    }
  }

  return cancelAt;
}

function legacyGrantInvoiceLine(
  format: LegacyInvoiceFormat,
  invoice: InvoiceInput,
): InvoiceLineInput | null {
  const priceId = format.priceId();
  if (!priceId) {
    return null;
  }
  return (
    invoice.lines.data.find((line) => {
      return invoiceLinePriceId(line) === priceId;
    }) ?? null
  );
}

function removeExcludedLegacyGrantMetadata(
  format: LegacyInvoiceFormat,
  metadata: Record<string, string>,
  lines: readonly InvoiceLineInput[],
) {
  if (
    !lines.some((line) => {
      return invoiceLinePriceId(line) === format.priceId();
    })
  ) {
    if (metadata.type === format.purpose) {
      delete metadata.type;
    }
    if (metadata.purpose === format.purpose) {
      delete metadata.purpose;
    }
  }
}

function isLegacyGrantInvoice(
  format: LegacyInvoiceFormat,
  invoice: InvoiceInput,
): boolean {
  if (
    isArchivedBillingMetadata(invoice.metadata) ||
    isArchivedBillingMetadata(invoice.parent?.subscription_details?.metadata)
  ) {
    return false;
  }

  return (
    invoice.metadata?.purpose === format.purpose ||
    invoice.metadata?.type === format.purpose ||
    (legacyGrantInvoiceLine(format, invoice) !== null &&
      !invoice.lines.data.some((line) => {
        const priceId = invoiceLinePriceId(line);
        return (
          priceId !== null && tierForKnownPlanPrice({ id: priceId }) !== null
        );
      }))
  );
}

function grantTier(value: string | undefined): GrantTier | null {
  return value === "pro" || value === "team" ? value : null;
}

function planExpiry(
  format: LegacyInvoiceFormat,
  metadata: Readonly<Record<string, string>>,
  line: InvoiceLineInput | null,
): Date | null {
  const metadataExpiresAt = metadata[format.expiryKey];
  if (metadataExpiresAt) {
    const expiresAt = parseMetadataDate(metadataExpiresAt);
    if (expiresAt && expiresAt.getTime() > now()) {
      return expiresAt;
    }
    return null;
  }

  if (metadata.duration === "forever") {
    return null;
  }

  const periodEnd = line?.period.end;
  if (!periodEnd) {
    return null;
  }

  const expiresAt = new Date(periodEnd * 1000);
  return expiresAt.getTime() > now() ? expiresAt : null;
}

function grantCreditExpiresAt(grantExpiresAt: Date | null): Date {
  if (grantExpiresAt) {
    return grantExpiresAt;
  }

  return autoRechargeNeverExpiresAt();
}

function memberCreditsExpireAt(
  metadata: Readonly<Record<string, string>>,
  line: InvoiceLineInput,
): Date | null {
  const creditsExpiresAt = metadata.creditsExpiresAt
    ? parseMetadataDate(metadata.creditsExpiresAt)
    : null;
  if (
    !creditsExpiresAt ||
    creditsExpiresAt.getTime() <= now() ||
    typeof line.period.start !== "number" ||
    typeof line.period.end !== "number" ||
    line.period.end <= line.period.start ||
    line.period.end * 1000 !== creditsExpiresAt.getTime()
  ) {
    return null;
  }

  return creditsExpiresAt;
}

function memberCreditGrant(
  format: LegacyInvoiceFormat,
  invoice: InvoiceInput,
  metadata: Readonly<Record<string, string>>,
  line: InvoiceLineInput,
): MemberGrantInvoiceDetails | null {
  const orgId = metadata.orgId;
  const customerId = customerIdFromInvoice(invoice);
  const credits = Number(metadata.creditsAmount);
  const creditsExpiresAt = memberCreditsExpireAt(metadata, line);
  if (
    metadata.source !== format.memberCreditSource ||
    !orgId ||
    !metadata.userId ||
    !customerId ||
    !Number.isSafeInteger(credits) ||
    credits <= 0 ||
    !creditsExpiresAt
  ) {
    L.warn("legacy usage pack credit grant invoice has invalid metadata", {
      invoiceId: invoice.id,
      hasOrgId: Boolean(orgId),
      hasUserId: Boolean(metadata.userId),
      creditsAmount: metadata.creditsAmount ?? null,
      creditsExpiresAt: metadata.creditsExpiresAt ?? null,
    });
    return null;
  }

  return {
    kind: "usagePackCredits",
    orgId,
    userId: metadata.userId,
    creditsExpiresAt,
    customerId,
    credits,
  };
}

function bundledMemberCredits(
  format: LegacyInvoiceFormat,
  invoice: InvoiceInput,
  metadata: Readonly<Record<string, string>>,
  line: InvoiceLineInput,
):
  | { readonly valid: true; readonly value: BundledMemberCredits | null }
  | { readonly valid: false } {
  const hasMetadata =
    metadata.userId !== undefined ||
    metadata.creditsAmount !== undefined ||
    metadata.creditsExpiresAt !== undefined;
  if (!hasMetadata) {
    return { valid: true, value: null };
  }

  const expiresAt = memberCreditsExpireAt(metadata, line);
  const credits = Number(metadata.creditsAmount);
  if (
    metadata.planVersion !== "usagePack" ||
    metadata.source !== format.redemptionSource ||
    !metadata.userId ||
    !Number.isSafeInteger(credits) ||
    credits <= 0 ||
    !expiresAt
  ) {
    L.warn("legacy redeem plan grant has invalid member usage pack metadata", {
      invoiceId: invoice.id,
      orgId: metadata.orgId ?? null,
      hasUserId: Boolean(metadata.userId),
      creditsAmount: metadata.creditsAmount ?? null,
      creditsExpiresAt: metadata.creditsExpiresAt ?? null,
    });
    return { valid: false };
  }

  return {
    valid: true,
    value: { userId: metadata.userId, credits, expiresAt },
  };
}

function orgCreditGrant(
  invoice: InvoiceInput,
  metadata: Readonly<Record<string, string>>,
): OrgGrantInvoiceDetails | null {
  const orgId = metadata.orgId;
  const credits = Number(metadata.creditsAmount);
  const creditExpiresAt = creditPurchaseExpiresAt(metadata);
  if (
    !orgId ||
    !Number.isSafeInteger(credits) ||
    credits <= 0 ||
    !creditExpiresAt
  ) {
    L.warn("legacy credit grant invoice has invalid metadata", {
      invoiceId: invoice.id,
      hasOrgId: Boolean(orgId),
      creditsAmount: metadata.creditsAmount ?? null,
      creditsExpiresAt:
        metadata[CREDIT_PURCHASE_EXPIRES_AT_METADATA_KEY] ?? null,
    });
    return null;
  }

  return {
    kind: "credits",
    orgId,
    creditExpiresAt,
    customerId: customerIdFromInvoice(invoice),
    credits,
  };
}

function readLegacyInvoiceGrant(
  format: LegacyInvoiceFormat,
  invoice: InvoiceInput,
): InvoiceGrantDetails | null {
  const metadata = invoice.metadata ?? {};
  const line = legacyGrantInvoiceLine(format, invoice);
  const configuredPriceId = format.priceId();
  if (!configuredPriceId) {
    L.warn("legacy grant invoice received without a configured legacy Price", {
      invoiceId: invoice.id,
    });
    return null;
  }
  if (!line) {
    L.warn("legacy grant invoice missing configured grant price", {
      invoiceId: invoice.id,
      configuredPriceId,
    });
    return null;
  }

  if (metadata.grantType === "usage_pack_credits") {
    return memberCreditGrant(format, invoice, metadata, line);
  }
  if (metadata.grantType === "credits") {
    return orgCreditGrant(invoice, metadata);
  }
  const orgId = metadata.orgId;
  const customerId = customerIdFromInvoice(invoice);
  const tier = grantTier(metadata.tier ?? metadata.planId);
  const grantExpiresAt = planExpiry(format, metadata, line);
  if (!orgId || !tier) {
    L.warn("legacy grant invoice has invalid metadata", {
      invoiceId: invoice.id,
      hasOrgId: Boolean(orgId),
      tier: metadata.tier ?? metadata.planId ?? null,
    });
    return null;
  }
  if (metadata.duration !== "forever" && !grantExpiresAt) {
    L.warn("legacy grant invoice has invalid grant expiration", {
      invoiceId: invoice.id,
      orgId,
      duration: metadata.duration ?? null,
      planExpiry: metadata[format.expiryKey] ?? null,
    });
    return null;
  }
  const memberUsagePack = bundledMemberCredits(format, invoice, metadata, line);
  if (!memberUsagePack.valid) {
    return null;
  }

  return {
    kind: "plan",
    legacy: true,
    orgId,
    tier,
    grantExpiresAt,
    creditExpiresAt: grantCreditExpiresAt(grantExpiresAt),
    customerId,
    credits:
      metadata.planVersion === "usagePack" ? 0 : monthlyCreditsForTier(tier),
    memberUsagePack: memberUsagePack.value,
  };
}

function legacyTaskInvoiceMetadata(
  format: LegacyInvoiceFormat,
  metadata: Record<string, string> | null,
) {
  if (metadata?.issuedBy !== format.taskIssuer || !metadata.taskRewardKey) {
    return undefined;
  }
  const key = getStartedQuestKeySchema.safeParse(
    metadata.taskRewardKey.split(":")[0],
  );
  if (!key.success) {
    return undefined;
  }
  return {
    id: uuid().parse(metadata.operationId),
    rewardKey: metadata.taskRewardKey,
    questKey: key.data,
  };
}

function legacyWorkspaceCreditInvoice(
  format: LegacyInvoiceFormat,
  metadata: Record<string, string> | null,
) {
  return metadata?.source === format.workspaceCreditSource;
}

function legacyMemberInvoiceId(
  format: LegacyInvoiceFormat,
  invoiceId: string,
  userId: string,
  bundled: boolean,
) {
  return `${bundled ? format.bundledCreditKey : format.memberCreditKey}:${invoiceId}:${userId}`;
}

export function createLegacyInvoiceReader(format: LegacyInvoiceFormat) {
  return {
    legacyDayGrantCreditExpiresAt: legacyDayGrantCreditExpiresAt.bind(
      null,
      format,
    ),
    readLegacyInvoiceGrant: readLegacyInvoiceGrant.bind(null, format),
    isLegacyGrantInvoice: isLegacyGrantInvoice.bind(null, format),
    legacyGrantInvoiceLine: legacyGrantInvoiceLine.bind(null, format),
    removeExcludedLegacyGrantMetadata: removeExcludedLegacyGrantMetadata.bind(
      null,
      format,
    ),
    legacyTaskInvoiceMetadata: legacyTaskInvoiceMetadata.bind(null, format),
    legacyWorkspaceCreditInvoice: legacyWorkspaceCreditInvoice.bind(
      null,
      format,
    ),
    legacyMemberInvoiceId: legacyMemberInvoiceId.bind(null, format),
  };
}
