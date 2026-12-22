import { useGet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import type { CreditPurchasePreviewResponse } from "@okouai/api-contracts/contracts/billing";

import {
  closeCreditPurchasePreview$,
  confirmCreditPurchase$,
  creditPurchasePreview$,
} from "../../../../signals/okou-page/billing.ts";
import { numberFormat$ } from "../../../../signals/locale-formatters.ts";
import { AppliedDiscountRows } from "./billing-discount-rows.tsx";
import { PromotionControl } from "./subscription-purchase-confirm-dialog.tsx";
import {
  formatPurchaseAmount,
  PurchaseConfirmDialogShell,
} from "./purchase-confirm-dialog-shell.tsx";

function CreditPurchaseConfirmDialogContent({
  preview,
  editing,
}: {
  readonly preview: CreditPurchasePreviewResponse;
  readonly editing: boolean;
}) {
  const { t } = useTranslation();
  const numberFormat = useGet(numberFormat$);

  return (
    <PurchaseConfirmDialogShell
      close$={closeCreditPurchasePreview$}
      confirm$={confirmCreditPurchase$}
      confirmDisabled={editing}
      title={t(($) => {
        return $.billing.credits.reviewTitle;
      })}
      description={t(($) => {
        return $.billing.credits.reviewDescription;
      })}
      errorMessage={t(($) => {
        return $.billing.credits.reviewError;
      })}
      confirmLabel={t(($) => {
        return $.billing.credits.payAndAddCredits;
      })}
    >
      <div className="mt-1 min-w-0 text-sm font-medium">
        <p className="pb-0.5 pt-1 text-xs font-medium text-muted-foreground">
          {t(($) => {
            return $.billing.credits.today;
          })}
        </p>
        <div className="flex items-center justify-between gap-3 border-t border-border py-2.5">
          <p>
            {t(($) => {
              return $.billing.credits.creditsAdded;
            })}
          </p>
          <p className="tabular-nums">
            +{numberFormat.format(preview.credits)}
          </p>
        </div>
        {preview.promotionCodesEnabled && (
          <div
            className={
              preview.promotion && !editing
                ? "border-t border-border pb-2.5"
                : undefined
            }
          >
            <PromotionControl target="credits" preview={preview} />
          </div>
        )}
        <AppliedDiscountRows
          oneTime
          discounts={preview.appliedDiscounts}
          subtotalCents={preview.subtotalCents}
          totalCents={preview.amountCents}
          currency={preview.currency}
        />
        <div
          aria-live="polite"
          className="grid min-w-0 grid-cols-1 gap-1 border-t border-border py-3.5 sm:grid-cols-[minmax(0,1fr)_auto] sm:items-center sm:gap-3"
        >
          <p>
            {t(($) => {
              return $.billing.credits.dueNow;
            })}
          </p>
          <p className="min-w-0 break-words text-left text-2xl font-light tracking-tight tabular-nums text-foreground sm:text-right sm:text-3xl">
            {editing
              ? "—"
              : formatPurchaseAmount(preview.amountCents, preview.currency)}
          </p>
        </div>
      </div>
    </PurchaseConfirmDialogShell>
  );
}

export function CreditPurchaseConfirmDialog() {
  const state = useGet(creditPurchasePreview$);

  if (!state) {
    return null;
  }

  return (
    <CreditPurchaseConfirmDialogContent
      key={state.attribution.billing_attempt_id}
      preview={state.preview}
      editing={!!state.editor}
    />
  );
}
