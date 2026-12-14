import type {
  AppliedDiscount,
  BillingRenewal,
} from "@okouai/api-contracts/contracts/billing";
import { useTranslation } from "react-i18next";
import { formatPurchaseAmount } from "./purchase-confirm-dialog-shell.tsx";

export function DiscountDuration({
  discount,
}: {
  readonly discount: Pick<AppliedDiscount, "duration" | "percentOff"> & {
    readonly months?: number | null;
  };
}) {
  const { t } = useTranslation();
  if (!discount.duration && !discount.percentOff) {
    return null;
  }
  return (
    <p className="mt-1 text-xs text-muted-foreground">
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
    </p>
  );
}

function AmountRow({
  label,
  amount,
  currency = "usd",
  strong = false,
}: {
  readonly label: string;
  readonly amount: number;
  readonly currency?: string;
  readonly strong?: boolean;
}) {
  return (
    <div
      className={`flex items-center justify-between gap-4 border-t border-border py-2.5 ${strong ? "font-semibold text-foreground" : "text-muted-foreground"}`}
    >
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

export function UpcomingPayment({
  renewal,
  planName,
  date,
}: {
  readonly renewal: BillingRenewal;
  readonly planName: string;
  readonly date?: string;
}) {
  const { t } = useTranslation();
  const labels = {
    plan: t(
      ($) => {
        return $.billing.plans.namedPlan;
      },
      { plan: planName },
    ),
    slots: t(($) => {
      return $.billing.plans.usagePacks.concurrentSlots;
    }),
    packages: t(($) => {
      return $.billing.plans.usagePacks.memberPackages;
    }),
    other: t(($) => {
      return $.billing.plans.usagePacks.promotion.other;
    }),
  };
  return (
    <section className="mx-5 border-t border-border py-3 text-sm">
      <div className="flex flex-wrap items-baseline justify-between gap-1 pb-2">
        <h4 className="font-medium text-foreground">
          {t(($) => {
            return $.billing.plans.usagePacks.promotion.upcoming;
          })}
        </h4>
        {date && <span className="text-xs text-muted-foreground">{date}</span>}
      </div>
      {renewal.lines.map((line) => {
        const units =
          line.quantity &&
          line.quantity > 0 &&
          line.amountCents % line.quantity === 0
            ? `${line.quantity} × ${formatPurchaseAmount(line.amountCents / line.quantity, "usd")}`
            : null;
        return (
          <div
            key={`${line.kind}-${line.quantity}-${line.amountCents}`}
            className="flex items-center justify-between gap-4 border-t border-border py-2.5"
          >
            <div>
              <p className="text-foreground">{labels[line.kind]}</p>
              {units && (
                <p className="mt-0.5 text-xs text-muted-foreground">{units}</p>
              )}
            </div>
            <span className="shrink-0 tabular-nums text-muted-foreground">
              {formatPurchaseAmount(line.amountCents, "usd")}
            </span>
          </div>
        );
      })}
      <AppliedDiscountRows
        discounts={renewal.appliedDiscounts}
        subtotalCents={renewal.subtotalCents}
        totalCents={renewal.totalCents}
      />
      <AmountRow
        label={t(($) => {
          return $.billing.plans.usagePacks.promotion.total;
        })}
        amount={renewal.totalCents}
        strong
      />
      {renewal.amountDueCents !== renewal.totalCents && (
        <AmountRow
          label={t(($) => {
            return $.billing.plans.usagePacks.promotion.amountDue;
          })}
          amount={renewal.amountDueCents}
          strong
        />
      )}
    </section>
  );
}
