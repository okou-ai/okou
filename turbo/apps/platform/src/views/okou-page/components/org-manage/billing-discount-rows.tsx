import { Tag } from "lucide-react";
import type { ReactNode } from "react";
import type { AppliedDiscount } from "@okouai/api-contracts/contracts/billing";
import { useTranslation } from "react-i18next";
import { i18n } from "../../../../i18n/index.ts";
import { formatPurchaseAmount } from "./purchase-confirm-dialog-shell.tsx";

export function PromotionBadge({
  label,
  remove,
}: {
  readonly label: string;
  readonly remove?: ReactNode;
}) {
  return (
    <span className="inline-flex max-w-full min-w-0 items-center gap-1.5 rounded-lg bg-primary-50 py-0.5 pl-2 text-xs text-primary-700 dark:bg-primary-900 dark:text-primary-100">
      <Tag className="size-3.5 shrink-0" />
      <span
        className={
          remove
            ? "min-w-0 break-all"
            : "min-w-0 py-1.5 pr-2 [overflow-wrap:anywhere]"
        }
      >
        {label}
      </span>
      {remove}
    </span>
  );
}

export function formatDiscountDurationText(
  discount: Pick<AppliedDiscount, "duration" | "percentOff"> & {
    readonly months?: number | null;
  },
): string | null {
  if (!discount.duration) {
    return null;
  }
  if (discount.duration === "forever") {
    return discount.percentOff
      ? i18n.t(($) => {
          return $.billing.plans.usagePacks.promotion.permanent;
        })
      : i18n.t(($) => {
          return $.billing.plans.usagePacks.promotion.forever;
        });
  }
  if (discount.duration === "once") {
    return i18n.t(($) => {
      return $.billing.plans.usagePacks.promotion.once;
    });
  }
  return i18n.t(
    ($) => {
      return $.billing.plans.usagePacks.promotion.repeating;
    },
    { months: discount.months },
  );
}

export function DiscountDuration({
  discount,
  oneTime = false,
}: {
  readonly oneTime?: boolean;
  readonly discount: Pick<AppliedDiscount, "duration" | "percentOff"> & {
    readonly months?: number | null;
  };
}) {
  const { t } = useTranslation();
  const durationText = oneTime ? null : formatDiscountDurationText(discount);
  if (!durationText && !discount.percentOff) {
    return null;
  }
  return (
    <span className="mt-1 block text-xs text-muted-foreground">
      {discount.percentOff
        ? t(
            ($) => {
              return $.billing.plans.usagePacks.promotion.percent;
            },
            { percent: discount.percentOff },
          )
        : null}
      {discount.percentOff && durationText ? " · " : null}
      {durationText}
    </span>
  );
}

function AmountRow({
  label,
  amount,
  currency = "usd",
}: {
  readonly label: string;
  readonly amount: number;
  readonly currency?: string;
}) {
  return (
    <div className="flex items-center justify-between gap-4 border-t border-border py-2.5 text-muted-foreground">
      <span>{label}</span>
      <span className="shrink-0 tabular-nums">
        {formatPurchaseAmount(amount, currency)}
      </span>
    </div>
  );
}

export function AppliedDiscountRows({
  discounts,
  subtotalCents,
  totalCents,
  currency = "usd",
  oneTime = false,
}: {
  readonly oneTime?: boolean;
  readonly discounts?: readonly AppliedDiscount[];
  readonly subtotalCents?: number;
  readonly totalCents?: number;
  readonly currency?: string;
}) {
  const { t } = useTranslation();
  if (!discounts?.length) {
    return null;
  }
  const reduction = discounts.reduce((sum, d) => {
    return sum + d.amountCents;
  }, 0);
  const adjustments =
    totalCents !== undefined && subtotalCents !== undefined
      ? totalCents - subtotalCents + reduction
      : 0;
  return (
    <div className="text-sm">
      {subtotalCents !== undefined && (
        <AmountRow
          currency={currency}
          label={t(($) => {
            return $.billing.plans.usagePacks.promotion.subtotal;
          })}
          amount={subtotalCents}
        />
      )}
      {discounts.map((discount) => {
        return (
          <div
            key={`${discount.name}-${discount.duration}-${discount.months}-${discount.amountCents}`}
            className="border-t border-border py-2.5"
          >
            <div className="flex items-center justify-between gap-4">
              <PromotionBadge
                label={
                  discount.name ??
                  t(($) => {
                    return $.billing.plans.usagePacks.promotion.discount;
                  })
                }
              />
              <span className="shrink-0 tabular-nums text-foreground">
                −{formatPurchaseAmount(discount.amountCents, currency)}
              </span>
            </div>
            <DiscountDuration discount={discount} oneTime={oneTime} />
          </div>
        );
      })}
      {adjustments !== 0 && (
        <AmountRow
          currency={currency}
          label={t(($) => {
            return $.billing.plans.usagePacks.promotion.adjustments;
          })}
          amount={adjustments}
        />
      )}
    </div>
  );
}
