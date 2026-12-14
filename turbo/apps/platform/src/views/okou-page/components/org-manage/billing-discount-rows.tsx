import type { AppliedDiscount } from "@okouai/api-contracts/contracts/billing";
import { useTranslation } from "react-i18next";
import { formatPurchaseAmount } from "./purchase-confirm-dialog-shell.tsx";

export function DiscountDuration({
  discount,
  inline = false,
}: {
  readonly inline?: boolean;
  readonly discount: Pick<AppliedDiscount, "duration" | "percentOff"> & {
    readonly months?: number | null;
  };
}) {
  const { t } = useTranslation();
  if (!discount.duration && !discount.percentOff) {
    return null;
  }
  return (
    <span
      className={
        inline ? undefined : "mt-1 block text-xs text-muted-foreground"
      }
    >
      {discount.percentOff
        ? t(
            ($) => {
              return $.billing.plans.usagePacks.promotion.percent;
            },
            { percent: discount.percentOff },
          )
        : null}
      {discount.percentOff && discount.duration ? " · " : null}
      {!discount.duration
        ? null
        : discount.duration === "forever"
          ? t(($) => {
              return discount.percentOff
                ? $.billing.plans.usagePacks.promotion.permanent
                : $.billing.plans.usagePacks.promotion.forever;
            })
          : discount.duration === "once"
            ? t(($) => {
                return $.billing.plans.usagePacks.promotion.once;
              })
            : t(
                ($) => {
                  return $.billing.plans.usagePacks.promotion.repeating;
                },
                { months: discount.months },
              )}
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
}: {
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
            className="flex items-center justify-between gap-4 border-t border-border py-2.5"
          >
            <div className="min-w-0">
              <div className="break-words font-medium text-foreground">
                {discount.name ??
                  t(($) => {
                    return $.billing.plans.usagePacks.promotion.discount;
                  })}
              </div>
              <DiscountDuration discount={discount} />
            </div>
            <span className="shrink-0 tabular-nums text-foreground">
              −{formatPurchaseAmount(discount.amountCents, currency)}
            </span>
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

export function DiscountNote({
  discounts,
  subtotalCents,
  totalCents,
  amountDueCents,
  monthly = false,
}: {
  readonly discounts: readonly AppliedDiscount[];
  readonly subtotalCents?: number;
  readonly totalCents: number;
  readonly amountDueCents?: number;
  readonly monthly?: boolean;
}) {
  const { t } = useTranslation();
  if (!discounts.length) {
    return null;
  }
  const amount = (cents: number) => {
    return formatPurchaseAmount(cents, "usd");
  };
  const total = monthly
    ? t(
        ($) => {
          return $.billing.plans.pricePerMonth;
        },
        { price: amount(totalCents) },
      )
    : amount(totalCents);
  return (
    <div className="mt-1 text-xs leading-relaxed text-muted-foreground tabular-nums break-words">
      {discounts.map((discount) => {
        return (
          <div
            key={`${discount.name}-${discount.amountCents}-${discount.duration}`}
          >
            <span>
              {discount.name ??
                t(($) => {
                  return $.billing.plans.usagePacks.promotion.discount;
                })}
            </span>
            {(discount.percentOff || discount.duration) && (
              <>
                {" "}
                · <DiscountDuration inline discount={discount} />
              </>
            )}{" "}
            · −{amount(discount.amountCents)}
          </div>
        );
      })}
      {subtotalCents !== undefined && (
        <>
          {t(($) => {
            return $.billing.plans.usagePacks.promotion.subtotal;
          })}{" "}
          {amount(subtotalCents)} ·{" "}
        </>
      )}
      <span className="text-foreground">
        {t(($) => {
          return monthly
            ? $.billing.plans.usagePacks.monthlyTotal
            : $.billing.plans.usagePacks.promotion.total;
        })}{" "}
        {total}
      </span>
      {amountDueCents !== undefined && amountDueCents !== totalCents && (
        <>
          {" "}
          ·{" "}
          {t(($) => {
            return $.billing.plans.usagePacks.promotion.amountDue;
          })}{" "}
          {amount(amountDueCents)}
        </>
      )}
    </div>
  );
}
