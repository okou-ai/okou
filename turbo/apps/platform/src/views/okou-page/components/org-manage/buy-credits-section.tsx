import { useGet, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import { Button, Input } from "@okouai/ui";
import { toast } from "@okouai/ui/components/ui/sonner";
import { i18n } from "../../../../i18n/index.ts";
import { pageSignal$ } from "../../../../signals/page-signal.ts";
import { detach, Reason } from "../../../../signals/utils.ts";
import {
  buyCreditsCustomDollars$,
  buyCreditsSelection$,
  creditPurchaseOrigin$,
  setBuyCreditsCustomDollars$,
  setBuyCreditsSelection$,
  startCreditCheckout$,
  type BuyCreditsSelection,
  type CreditCheckoutSelection,
} from "../../../../signals/okou-page/billing.ts";
import { SettingsGroup, SettingsRow } from "../settings/settings-list.tsx";
import {
  numberFormat$,
  usdFormat$,
  usdWholeFormat$,
} from "../../../../signals/locale-formatters.ts";

const CREDITS_PER_DOLLAR = 1000;
const PRESETS = [10, 20, 50] as const;
const MIN_CUSTOM_USD = 1;
const MAX_CUSTOM_USD = 10_000;

// A text tile keeps the shared hairline in both states and only recolours it.
// Selection is the border alone: the ring belongs to the focus indicator, and
// a selected tile that also draws one gives a keyboard user two rings on the
// same element.
function tileClassName(selected: boolean): string {
  return `flex min-w-0 flex-col rounded-surface-compact border bg-background px-3.5 py-2.5 text-left wrap-anywhere outline-none transition-colors duration-150 focus-visible:ring-2 focus-visible:ring-ring ${
    selected
      ? "border-primary"
      : "border-surface-border [&:hover]:bg-state-hover-overlay"
  }`;
}

function CreditTileButton({
  title,
  subtitle,
  selected,
  onSelect,
}: {
  title: string;
  subtitle: string;
  selected: boolean;
  onSelect: () => void;
}) {
  return (
    <button
      type="button"
      onClick={onSelect}
      aria-pressed={selected}
      className={tileClassName(selected)}
    >
      <span className="text-sm font-medium text-foreground tabular-nums">
        {title}
      </span>
      <span className="mt-0.5 text-[13px] text-muted-foreground tabular-nums">
        {subtitle}
      </span>
    </button>
  );
}

function CustomCreditTileInput({
  value,
  subtitle,
  onChange,
}: {
  value: string;
  subtitle: string;
  onChange: (next: string) => void;
}) {
  const { t } = useTranslation();
  return (
    <div className={tileClassName(true)}>
      <div className="flex items-baseline gap-1">
        <span className="text-sm font-medium text-foreground">$</span>
        <Input
          type="text"
          inputMode="numeric"
          value={value}
          autoFocus
          onChange={(e) => {
            const next = e.target.value;
            if (next === "" || /^\d+$/.test(next)) {
              onChange(next);
            }
          }}
          placeholder="100"
          className="h-5 w-full border-0 bg-transparent p-0 text-sm font-medium shadow-none focus-visible:ring-0"
          aria-label={t(($) => {
            return $.billing.credits.customAmountAria;
          })}
        />
      </div>
      <span className="mt-0.5 text-[13px] text-muted-foreground tabular-nums">
        {subtitle}
      </span>
    </div>
  );
}

function resolveBuyDollars(
  selection: BuyCreditsSelection,
  customDollars: string,
): number | null {
  if (selection !== "custom") {
    return selection;
  }
  const value = Number(customDollars);
  const valid =
    customDollars !== "" &&
    Number.isInteger(value) &&
    value >= MIN_CUSTOM_USD &&
    value <= MAX_CUSTOM_USD;
  return valid ? value : null;
}

function formatCreditCount(
  dollars: number,
  numberFormat: Intl.NumberFormat,
): string {
  const credits = dollars * CREDITS_PER_DOLLAR;
  return i18n.t(
    ($) => {
      return $.usage.units.credit;
    },
    { count: credits, value: numberFormat.format(credits) },
  );
}

function buyCreditsButtonLabel(
  preparing: boolean,
  buyDollars: number | null,
  usdFormat: Intl.NumberFormat,
): string {
  if (preparing) {
    return i18n.t(($) => {
      return $.billing.common.preparing;
    });
  }
  if (buyDollars === null) {
    return i18n.t(($) => {
      return $.billing.credits.quickBuy;
    });
  }
  return i18n.t(
    ($) => {
      return $.billing.credits.quickBuyAmount;
    },
    { amount: usdFormat.format(buyDollars) },
  );
}

export function BuyCreditsSection() {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const [checkoutLoadable, checkout] = useLoadableSet(startCreditCheckout$);
  const purchaseOrigin = useGet(creditPurchaseOrigin$);
  const selection = useGet(buyCreditsSelection$);
  const customDollars = useGet(buyCreditsCustomDollars$);
  const setSelection = useSet(setBuyCreditsSelection$);
  const setCustomDollars = useSet(setBuyCreditsCustomDollars$);
  const numberFormat = useGet(numberFormat$);
  const usdFormat = useGet(usdFormat$);
  const usdWholeFormat = useGet(usdWholeFormat$);

  const preparing =
    checkoutLoadable.state === "loading" || purchaseOrigin === "billing";
  const buyDollars = resolveBuyDollars(selection, customDollars);
  const buyInvalid = buyDollars === null;
  const anyAmountLabel = t(($) => {
    return $.billing.credits.anyAmount;
  });

  const handleBuy = (e: React.MouseEvent<HTMLButtonElement>) => {
    if (buyDollars === null) {
      toast.error(
        t(
          ($) => {
            return $.billing.credits.amountRangeError;
          },
          {
            minimum: usdWholeFormat.format(MIN_CUSTOM_USD),
            maximum: usdWholeFormat.format(MAX_CUSTOM_USD),
          },
        ),
      );
      return;
    }
    const credits = buyDollars * CREDITS_PER_DOLLAR;
    const payload: CreditCheckoutSelection =
      selection === "custom" ? { credits, customAmount: true } : { credits };
    detach(
      checkout(payload, e.metaKey || e.ctrlKey, "billing", pageSignal),
      Reason.DomCallback,
    );
  };

  return (
    <SettingsGroup
      setting="buy-credits"
      title={t(($) => {
        return $.billing.credits.title;
      })}
    >
      <SettingsRow
        title={t(($) => {
          return $.billing.credits.amount;
        })}
        description={t(
          ($) => {
            return $.billing.credits.exchangeRate;
          },
          { credits: numberFormat.format(CREDITS_PER_DOLLAR) },
        )}
        className="pb-5"
        extra={
          <>
            <div className="mt-3 grid grid-cols-2 gap-2.5 @lg/list-group:grid-cols-4">
              {PRESETS.map((dollars) => {
                return (
                  <CreditTileButton
                    key={dollars}
                    title={usdWholeFormat.format(dollars)}
                    subtitle={formatCreditCount(dollars, numberFormat)}
                    selected={selection === dollars}
                    onSelect={() => {
                      setSelection(dollars);
                    }}
                  />
                );
              })}
              {selection === "custom" ? (
                <CustomCreditTileInput
                  value={customDollars}
                  subtitle={
                    customDollars === ""
                      ? anyAmountLabel
                      : formatCreditCount(Number(customDollars), numberFormat)
                  }
                  onChange={setCustomDollars}
                />
              ) : (
                <CreditTileButton
                  title={t(($) => {
                    return $.billing.credits.custom;
                  })}
                  subtitle={anyAmountLabel}
                  selected={false}
                  onSelect={() => {
                    setSelection("custom");
                  }}
                />
              )}
            </div>
            <div className="mt-4 flex justify-end">
              <Button
                type="button"
                variant="neutral"
                size="sm"
                className={buyInvalid ? "opacity-60" : undefined}
                disabled={preparing}
                aria-disabled={buyInvalid}
                onClick={handleBuy}
              >
                {buyCreditsButtonLabel(preparing, buyDollars, usdFormat)}
              </Button>
            </div>
          </>
        }
      />
    </SettingsGroup>
  );
}
