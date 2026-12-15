import {
  AppliedDiscountRows,
  DiscountDuration,
  formatDiscountDurationText,
  PromotionBadge,
} from "./billing-discount-rows.tsx";
import { useLoadableSet } from "ccstate-react/experimental";
import type { UsagePackPurchasePreviewResponse } from "@okouai/api-contracts/contracts/billing";
import { Button, IconButton, Input } from "@okouai/ui";
import { Tag, X } from "lucide-react";
import { pageSignal$ } from "../../../../signals/page-signal.ts";
import { detach, Reason } from "../../../../signals/utils.ts";
import { useGet, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { i18n } from "../../../../i18n/index.ts";

import {
  closeSubscriptionPurchasePreview$,
  concurrencyConfirmDialog$,
  confirmSubscriptionPurchase$,
  editBillingPromotion$,
  planChangePromotionEditor$,
  refreshBillingPromotion$,
  subscriptionPurchasePreview$,
  type BillingPromotionTarget,
  type PromotionEditorState,
} from "../../../../signals/okou-page/billing.ts";
import {
  formatPurchaseAmount,
  PurchaseConfirmDialogShell,
} from "./purchase-confirm-dialog-shell.tsx";

type SubscriptionPurchasePreview = UsagePackPurchasePreviewResponse;

function promotionEditorErrorMessage(
  status: PromotionEditorState["status"],
  hasLoadError: boolean,
): string | null {
  if (status === "invalid") {
    return i18n.t(($) => {
      return $.billing.plans.usagePacks.promotion.invalid;
    });
  }
  if (status === "failed" || hasLoadError) {
    return i18n.t(($) => {
      return $.billing.plans.usagePacks.promotion.failed;
    });
  }
  if (status === "expired") {
    return i18n.t(($) => {
      return $.billing.plans.usagePacks.promotion.expired;
    });
  }
  return null;
}

function usePromotionEditorState(
  target: BillingPromotionTarget,
): PromotionEditorState | undefined {
  const planEditor = useGet(planChangePromotionEditor$);
  const subscription = useGet(subscriptionPurchasePreview$);
  const dialog = useGet(concurrencyConfirmDialog$);
  if (target === "planChange") {
    return planEditor;
  }
  if (target === "concurrency") {
    return dialog?.action === "purchase" ? dialog.editor : undefined;
  }
  return subscription?.editor;
}

export function PromotionControl({
  preview,
  target = "subscription",
}: {
  readonly preview: Pick<SubscriptionPurchasePreview, "promotion" | "currency">;
  readonly target?: BillingPromotionTarget;
}) {
  const { t } = useTranslation();
  const editor = usePromotionEditorState(target);
  const edit = useSet(editBillingPromotion$);
  const [loadable, refresh] = useLoadableSet(refreshBillingPromotion$);
  const signal = useGet(pageSignal$);
  const checking = loadable.state === "loading";
  const promotion = preview.promotion;
  const format = (amount: number) => {
    return formatPurchaseAmount(amount, preview.currency);
  };
  const label = t(($) => {
    return $.billing.plans.usagePacks.promotion.code;
  });
  const remove = (
    <IconButton
      type="button"
      showTooltip
      aria-label={t(($) => {
        return $.billing.plans.usagePacks.promotion.remove;
      })}
      className={
        editor
          ? "shrink-0 text-muted-foreground hover:text-foreground"
          : "size-7 shrink-0 hover:bg-primary-700/10 dark:hover:bg-primary-100/15"
      }
      disabled={checking}
      onClick={() => {
        detach(refresh(target, true, signal), Reason.DomCallback);
      }}
    >
      <X className={editor ? "size-4" : "size-3.5"} />
    </IconButton>
  );
  if (editor) {
    const errorMessage = promotionEditorErrorMessage(
      editor.status,
      loadable.state === "hasError",
    );
    return (
      <div className="border-t border-border py-2">
        <form
          className="flex flex-wrap items-center gap-2"
          onSubmit={(event) => {
            // Reprice in this dialog without navigating away from the purchase.
            event.preventDefault();
            detach(refresh(target, false, signal), Reason.DomCallback);
          }}
        >
          <Input
            className="min-w-24 flex-1"
            disabled={checking}
            aria-label={label}
            placeholder={label}
            maxLength={100}
            value={editor.code}
            onChange={(event) => {
              edit(target, event.target.value);
            }}
          />
          <Button
            type="submit"
            variant="outline"
            disabled={checking || !editor.code.trim()}
          >
            {checking
              ? t(($) => {
                  return $.billing.common.updating;
                })
              : t(($) => {
                  return $.billing.plans.usagePacks.promotion.apply;
                })}
          </Button>
          {remove}
        </form>
        {errorMessage && (
          <p role="alert" className="mt-2 text-destructive">
            {errorMessage}
          </p>
        )}
      </div>
    );
  }
  if (promotion) {
    return (
      <>
        <div className="flex justify-between py-2.5">
          <span>
            {t(($) => {
              return $.billing.plans.usagePacks.promotion.subtotal;
            })}
          </span>
          <span>{format(promotion.subtotalCents)}</span>
        </div>
        <div className="flex items-center gap-3 border-t border-border py-2">
          <PromotionBadge label={promotion.code} remove={remove} />
          <span className="ml-auto shrink-0">
            −{format(promotion.discountCents)}
          </span>
        </div>
        {target !== "subscription" && <DiscountDuration discount={promotion} />}
      </>
    );
  }
  return (
    <Button
      variant="ghost"
      className="mb-2 px-0"
      onClick={() => {
        edit(target, "");
      }}
    >
      <Tag />
      {t(($) => {
        return $.billing.plans.usagePacks.promotion.add;
      })}
    </Button>
  );
}

export function SubscriptionPurchaseSummary({
  preview,
  planName,
  editing = false,
}: {
  readonly preview: Pick<
    UsagePackPurchasePreviewResponse,
    | "immediateAmountCents"
    | "nextRecurringAmountCents"
    | "currency"
    | "appliedDiscounts"
    | "subtotalCents"
    | "promotion"
    | "promotionCodesEnabled"
  >;
  readonly planName: string;
  readonly editing?: boolean;
}) {
  const { t } = useTranslation();
  const withPromotionLayout = Boolean(
    preview.promotionCodesEnabled || preview.appliedDiscounts?.length,
  );
  const format = (amount: number) => {
    return formatPurchaseAmount(amount, preview.currency);
  };
  const planRow = (
    <div
      className={
        withPromotionLayout
          ? "flex justify-between border-t border-border py-2.5"
          : "grid grid-cols-[minmax(0,1fr)_auto] items-center gap-3 border-t border-[hsl(var(--gray-100))] py-2.5"
      }
    >
      <span className="text-sm font-medium text-foreground">
        {t(($) => {
          return $.billing.plans.usagePacks.planStep;
        })}
      </span>
      <span className="text-right text-sm font-medium text-foreground">
        {planName}
      </span>
    </div>
  );
  const dueNowRow = (
    <div className="grid grid-cols-[minmax(0,1fr)_auto] items-center gap-3 border-t border-border py-3.5">
      <span className="text-sm font-medium text-foreground">
        {t(($) => {
          return $.billing.concurrency.dueNow;
        })}
      </span>
      <span className="text-right text-3xl font-light tracking-tight tabular-nums text-foreground">
        {editing ? "—" : format(preview.immediateAmountCents)}
      </span>
    </div>
  );
  const monthlySection = (
    <>
      <p className="pb-0.5 pt-4 text-xs font-medium text-muted-foreground">
        {withPromotionLayout
          ? t(($) => {
              return $.billing.plans.usagePacks.promotion.estimate;
            })
          : t(($) => {
              return $.billing.plans.usagePacks.management.everyMonth;
            })}
      </p>
      <div className="grid grid-cols-[minmax(0,1fr)_auto] items-center gap-3 border-t border-border py-3.5">
        <span className="text-sm font-medium text-foreground">
          {t(($) => {
            return $.billing.concurrency.monthlyTotal;
          })}
        </span>
        <span className="text-right text-3xl font-light tracking-tight tabular-nums text-foreground">
          {editing ? "—" : format(preview.nextRecurringAmountCents)}
        </span>
      </div>
    </>
  );
  return (
    <div className={withPromotionLayout ? "mt-1 text-sm font-medium" : "mt-1"}>
      <p className="pb-0.5 pt-1 text-xs font-medium text-muted-foreground">
        {t(($) => {
          return $.billing.credits.today;
        })}
      </p>
      {withPromotionLayout ? (
        <>
          {planRow}
          {preview.promotionCodesEnabled && (
            <PromotionControl preview={preview} />
          )}
          <AppliedDiscountRows
            discounts={preview.appliedDiscounts}
            subtotalCents={preview.subtotalCents}
            totalCents={preview.immediateAmountCents}
            currency={preview.currency}
          />
          <div aria-live="polite" className="tabular-nums">
            {dueNowRow}
            {monthlySection}
          </div>
        </>
      ) : (
        <>
          {dueNowRow}
          {planRow}
          {monthlySection}
        </>
      )}
    </div>
  );
}

function SubscriptionPurchaseConfirmDialogContent({
  preview,
}: {
  readonly preview: SubscriptionPurchasePreview;
}) {
  const { t } = useTranslation();
  const editing = !!useGet(subscriptionPurchasePreview$)?.editor;
  const promotion = editing ? undefined : preview.promotion;
  const planName =
    preview.tier === "pro"
      ? t(($) => {
          return $.billing.plans.pro.name;
        })
      : t(($) => {
          return $.billing.plans.team.name;
        });
  const description =
    (promotion
      ? formatDiscountDurationText({
          duration: promotion.duration,
          months: promotion.months,
        })
      : null) ??
    t(($) => {
      return $.billing.concurrency.reviewDescription;
    });
  return (
    <PurchaseConfirmDialogShell
      close$={closeSubscriptionPurchasePreview$}
      confirm$={confirmSubscriptionPurchase$}
      title={t(($) => {
        return $.billing.plans.usagePacks.orderSummary;
      })}
      confirmDisabled={editing}
      description={description}
      errorMessage={t(($) => {
        return $.billing.plans.usagePacks.planChangeError;
      })}
      confirmLabel={
        preview.promotionCodesEnabled && !editing
          ? t(
              ($) => {
                return $.billing.plans.usagePacks.promotion.confirm;
              },
              {
                amount: formatPurchaseAmount(
                  preview.immediateAmountCents,
                  preview.currency,
                ),
              },
            )
          : t(($) => {
              return $.billing.common.confirm;
            })
      }
    >
      <SubscriptionPurchaseSummary
        preview={preview}
        planName={planName}
        editing={editing}
      />
    </PurchaseConfirmDialogShell>
  );
}

export function SubscriptionPurchaseConfirmDialog() {
  const state = useGet(subscriptionPurchasePreview$);

  if (!state) {
    return null;
  }

  return (
    <SubscriptionPurchaseConfirmDialogContent
      key={state.preview.previewToken}
      preview={state.preview}
    />
  );
}
