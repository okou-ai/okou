/** Read-only compatibility for invoices and subscriptions issued before the registered grant Price cutover. */
import { monthlyCreditsForTier } from "./legacy-plan-invoice";
import { getStartedQuestKeySchema } from "@okouai/api-contracts/contracts/get-started";
import { uuid } from "zod";
import { env } from "../../lib/env";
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
const ATOM_GRANT_EXPIRES_AT_METADATA_KEY = "atomGrantExpiresAt";
const ATOM_GRANT_PURPOSE = "atom_grant";

function isAtomDayGrantSource(source: string | undefined): boolean {
  return source === "atom_entitlement" || source === "atom_redeem_code";
}

export function legacyDayGrantCreditExpiresAt(
  metadata: Readonly<Record<string, string>>,
  cancelAt: Date | null,
): Date | null {
  if (!isAtomDayGrantSource(metadata.source)) {
    return null;
  }

  const duration = metadata.duration;
  if (!duration || !/^\d+d$/.test(duration)) {
    return null;
  }

  if (!cancelAt) {
    return null;
  }

  const metadataExpiresAt = metadata[ATOM_GRANT_EXPIRES_AT_METADATA_KEY];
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

function atomGrantPriceId(): string | null {
  return env("ATOM_GRANT_PRICE") ?? null;
}

export function legacyGrantInvoiceLine(
  invoice: InvoiceInput,
): InvoiceLineInput | null {
  const priceId = atomGrantPriceId();
  if (!priceId) {
    return null;
  }
  return (
    invoice.lines.data.find((line) => {
      return invoiceLinePriceId(line) === priceId;
    }) ?? null
  );
}

export function removeExcludedLegacyGrantMetadata(
  metadata: Record<string, string>,
  lines: readonly InvoiceLineInput[],
) {
  if (
    !lines.some((line) => {
      return invoiceLinePriceId(line) === atomGrantPriceId();
    })
  ) {
    if (metadata.type === ATOM_GRANT_PURPOSE) {
      delete metadata.type;
    }
    if (metadata.purpose === ATOM_GRANT_PURPOSE) {
      delete metadata.purpose;
    }
  }
}

export function isLegacyGrantInvoice(invoice: InvoiceInput): boolean {
  if (
    isArchivedBillingMetadata(invoice.metadata) ||
    isArchivedBillingMetadata(invoice.parent?.subscription_details?.metadata)
  ) {
    return false;
  }

  return (
    invoice.metadata?.purpose === ATOM_GRANT_PURPOSE ||
    invoice.metadata?.type === ATOM_GRANT_PURPOSE ||
    (legacyGrantInvoiceLine(invoice) !== null &&
      !invoice.lines.data.some((line) => {
        const priceId = invoiceLinePriceId(line);
        return (
          priceId !== null && tierForKnownPlanPrice({ id: priceId }) !== null
        );
      }))
  );
}

function atomGrantTier(value: string | undefined): GrantTier | null {
  return value === "pro" || value === "team" ? value : null;
}

function atomGrantExpiresAt(
  metadata: Readonly<Record<string, string>>,
  line: InvoiceLineInput | null,
): Date | null {
  const metadataExpiresAt = metadata[ATOM_GRANT_EXPIRES_AT_METADATA_KEY];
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

function atomGrantCreditExpiresAt(grantExpiresAt: Date | null): Date {
  if (grantExpiresAt) {
    return grantExpiresAt;
  }

  return autoRechargeNeverExpiresAt();
}

function atomUsagePackGrantExpiresAt(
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

function atomUsagePackCreditGrantInvoiceDetails(
  invoice: InvoiceInput,
  metadata: Readonly<Record<string, string>>,
  line: InvoiceLineInput,
): MemberGrantInvoiceDetails | null {
  const orgId = metadata.orgId;
  const customerId = customerIdFromInvoice(invoice);
  const credits = Number(metadata.creditsAmount);
  const creditsExpiresAt = atomUsagePackGrantExpiresAt(metadata, line);
  if (
    metadata.source !== "atom_usage_pack_credits" ||
    !orgId ||
    !metadata.userId ||
    !customerId ||
    !Number.isSafeInteger(credits) ||
    credits <= 0 ||
    !creditsExpiresAt
  ) {
    L.warn("atom usage pack credit grant invoice has invalid metadata", {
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

function atomPlanMemberUsagePackDetails(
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

  const expiresAt = atomUsagePackGrantExpiresAt(metadata, line);
  const credits = Number(metadata.creditsAmount);
  if (
    metadata.planVersion !== "usagePack" ||
    metadata.source !== "atom_redeem_code" ||
    !metadata.userId ||
    !Number.isSafeInteger(credits) ||
    credits <= 0 ||
    !expiresAt
  ) {
    L.warn("atom redeem plan grant has invalid member usage pack metadata", {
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

function atomCreditGrantInvoiceDetails(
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
    L.warn("atom credit grant invoice has invalid metadata", {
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

export function readLegacyInvoiceGrant(
  invoice: InvoiceInput,
): InvoiceGrantDetails | null {
  const metadata = invoice.metadata ?? {};
  const line = legacyGrantInvoiceLine(invoice);
  const configuredPriceId = atomGrantPriceId();
  if (!configuredPriceId) {
    L.warn(
      "atom grant invoice received but ATOM_GRANT_PRICE is not configured",
      {
        invoiceId: invoice.id,
      },
    );
    return null;
  }
  if (!line) {
    L.warn("atom grant invoice missing configured grant price", {
      invoiceId: invoice.id,
      configuredPriceId,
    });
    return null;
  }

  if (metadata.grantType === "usage_pack_credits") {
    return atomUsagePackCreditGrantInvoiceDetails(invoice, metadata, line);
  }
  if (metadata.grantType === "credits") {
    return atomCreditGrantInvoiceDetails(invoice, metadata);
  }
  const orgId = metadata.orgId;
  const customerId = customerIdFromInvoice(invoice);
  const tier = atomGrantTier(metadata.tier ?? metadata.planId);
  const grantExpiresAt = atomGrantExpiresAt(metadata, line);
  if (!orgId || !tier) {
    L.warn("atom grant invoice has invalid metadata", {
      invoiceId: invoice.id,
      hasOrgId: Boolean(orgId),
      tier: metadata.tier ?? metadata.planId ?? null,
    });
    return null;
  }
  if (metadata.duration !== "forever" && !grantExpiresAt) {
    L.warn("atom grant invoice has invalid grant expiration", {
      invoiceId: invoice.id,
      orgId,
      duration: metadata.duration ?? null,
      atomGrantExpiresAt: metadata[ATOM_GRANT_EXPIRES_AT_METADATA_KEY] ?? null,
    });
    return null;
  }
  const memberUsagePack = atomPlanMemberUsagePackDetails(
    invoice,
    metadata,
    line,
  );
  if (!memberUsagePack.valid) {
    return null;
  }

  return {
    kind: "plan",
    legacy: true,
    orgId,
    tier,
    grantExpiresAt,
    creditExpiresAt: atomGrantCreditExpiresAt(grantExpiresAt),
    customerId,
    credits:
      metadata.planVersion === "usagePack" ? 0 : monthlyCreditsForTier(tier),
    memberUsagePack: memberUsagePack.value,
  };
}

export function legacyTaskInvoiceMetadata(
  metadata: Record<string, string> | null,
) {
  if (metadata?.issuedBy !== "marketing" || !metadata.taskRewardKey) {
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

export function legacyWorkspaceCreditInvoice(
  metadata: Record<string, string> | null,
) {
  return metadata?.source === "atom_workspace_reward";
}

export function legacyMemberInvoiceId(
  invoiceId: string,
  userId: string,
  bundled: boolean,
) {
  return `${bundled ? "atom-redeem-usage-pack" : "atom-usage-pack"}:${invoiceId}:${userId}`;
}
