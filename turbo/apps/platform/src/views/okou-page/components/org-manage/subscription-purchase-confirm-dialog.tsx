import {
  AppliedDiscountRows,
  DiscountDuration,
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

import {
  closeSubscriptionPurchasePreview$,
  editPlanChangePromotion$,
  refreshPlanChangePromotion$,
  planChangePromotionEditor$,
  editConcurrencyPromotion$,
  refreshConcurrencyPromotion$,
  concurrencyConfirmDialog$,
  editSubscriptionPromotion$,
  refreshSubscriptionPromotion$,
  confirmSubscriptionPurchase$,
  subscriptionPurchasePreview$,
} from "../../../../signals/okou-page/billing.ts";
import {
  formatPurchaseAmount,
  PurchaseConfirmDialogShell,
} from "./purchase-confirm-dialog-shell.tsx";

type SubscriptionPurchasePreview = UsagePackPurchasePreviewResponse;

export function SubscriptionPurchaseSummary({
  preview,
  planName,
}: {
  readonly preview: Pick<
    UsagePackPurchasePreviewResponse,
    "immediateAmountCents" | "nextRecurringAmountCents" | "currency"
  >;
  readonly planName: string;
}) {
  const { t } = useTranslation();
  return (
    <div className="mt-1">
      <p className="pb-0.5 pt-1 text-xs font-medium text-muted-foreground">
        {t(($) => {
          return $.billing.credits.today;
        })}
      </p>
      <div className="grid grid-cols-[minmax(0,1fr)_auto] items-center gap-3 border-t border-border py-3.5">
        <p className="text-sm font-medium text-foreground">
          {t(($) => {
            return $.billing.concurrency.dueNow;
          })}
        </p>
        <p className="text-right text-3xl font-light tracking-tight tabular-nums text-foreground">
          {formatPurchaseAmount(preview.immediateAmountCents, preview.currency)}
        </p>
      </div>
      <div className="grid grid-cols-[minmax(0,1fr)_auto] items-center gap-3 border-t border-[hsl(var(--gray-100))] py-2.5">
        <p className="text-sm font-medium text-foreground">
          {t(($) => {
            return $.billing.plans.usagePacks.planStep;
          })}
        </p>
        <p className="text-right text-sm font-medium text-foreground">
          {planName}
        </p>
      </div>
      <p className="pb-0.5 pt-4 text-xs font-medium text-muted-foreground">
        {t(($) => {
          return $.billing.plans.usagePacks.management.everyMonth;
        })}
      </p>
      <div className="grid grid-cols-[minmax(0,1fr)_auto] items-center gap-3 border-t border-border py-3.5">
        <p className="text-sm font-medium text-foreground">
          {t(($) => {
            return $.billing.concurrency.monthlyTotal;
          })}
        </p>
        <p className="text-right text-3xl font-light tracking-tight tabular-nums text-foreground">
          {formatPurchaseAmount(
            preview.nextRecurringAmountCents,
            preview.currency,
          )}
        </p>
      </div>
    </div>
  );
}

function RemovePromotionButton({
  editing,
  checking,
  onRemove,
}: {
  readonly editing: boolean;
  readonly checking: boolean;
  readonly onRemove: () => void;
}) {
  const { t } = useTranslation();
  return (
    <IconButton
      type="button"
      showTooltip
      aria-label={t(($) => {
        return $.billing.plans.usagePacks.promotion.remove;
      })}
      className={
        editing
          ? "shrink-0 text-muted-foreground hover:text-foreground"
          : "size-7 shrink-0 hover:bg-primary-700/10 dark:hover:bg-primary-100/15"
      }
      disabled={checking}
      onClick={onRemove}
    >
      <X className={editing ? "size-4" : "size-3.5"} />
    </IconButton>
  );
}

function usePromotionEditor(concurrency: boolean, planChange: boolean) {
  const planEditor = useGet(planChangePromotionEditor$);
  const subscription = useGet(subscriptionPurchasePreview$);
  const dialog = useGet(concurrencyConfirmDialog$);
  const editor = planChange
    ? planEditor
    : concurrency
      ? dialog?.action === "purchase"
        ? dialog.editor
        : undefined
      : subscription?.editor;
  const edit = useSet(
    planChange
      ? editPlanChangePromotion$
      : concurrency
        ? editConcurrencyPromotion$
        : editSubscriptionPromotion$,
  );
  const [loadable, refresh] = useLoadableSet(
    planChange
      ? refreshPlanChangePromotion$
      : concurrency
        ? refreshConcurrencyPromotion$
        : refreshSubscriptionPromotion$,
  );
  const signal = useGet(pageSignal$);
  const checking = loadable.state === "loading";
  return { editor, edit, loadable, refresh, signal, checking };
}
export function PromotionControl({
  preview,
  concurrency = false,
  planChange = false,
}: {
  readonly preview: Pick<SubscriptionPurchasePreview, "promotion" | "currency">;
  readonly concurrency?: boolean;
  readonly planChange?: boolean;
}) {
  const { t } = useTranslation();
  const { editor, edit, loadable, refresh, signal, checking } =
    usePromotionEditor(concurrency, planChange);
  const promotion = preview.promotion;
  const format = (amount: number) => {
    return formatPurchaseAmount(amount, preview.currency);
  };
  const label = t(($) => {
    return $.billing.plans.usagePacks.promotion.code;
  });
  const remove = (
    <RemovePromotionButton
      editing={!!editor}
      checking={checking}
      onRemove={() => {
        detach(refresh(true, signal), Reason.DomCallback);
      }}
    />
  );
  return (
    <>
      {editor ? (
        <div className="border-t border-border py-2">
          <form
            className="flex flex-wrap items-center gap-2"
            onSubmit={(event) => {
              // Reprice in this dialog without navigating away from the purchase.
              event.preventDefault();
              detach(refresh(false, signal), Reason.DomCallback);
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
                edit(event.target.value);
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
          {editor.status === "invalid" && (
            <p role="alert" className="mt-2 text-destructive">
              {t(($) => {
                return $.billing.plans.usagePacks.promotion.invalid;
              })}
            </p>
          )}
          {(editor.status === "failed" || loadable.state === "hasError") && (
            <p role="alert" className="mt-2 text-destructive">
              {t(($) => {
                return $.billing.plans.usagePacks.promotion.failed;
              })}
            </p>
          )}
          {editor.status === "expired" && (
            <p role="alert" className="mt-2 text-destructive">
              {t(($) => {
                return $.billing.plans.usagePacks.promotion.expired;
              })}
            </p>
          )}
        </div>
      ) : promotion ? (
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
          {(concurrency || planChange) && (
            <DiscountDuration discount={promotion} />
          )}
        </>
      ) : (
        <Button
          variant="ghost"
          className="mb-2 px-0"
          onClick={() => {
            edit("");
          }}
        >
          <Tag />
          {t(($) => {
            return $.billing.plans.usagePacks.promotion.add;
          })}
        </Button>
      )}
    </>
  );
}

function SubscriptionPromotionSummary({
  preview,
  planName,
}: {
  readonly preview: SubscriptionPurchasePreview;
  readonly planName: string;
}) {
  const { t } = useTranslation();
  const editor = useGet(subscriptionPurchasePreview$)?.editor;
  const format = (amount: number) => {
    return formatPurchaseAmount(amount, preview.currency);
  };
  return (
    <div className="mt-1 text-sm font-medium">
      <p className="pb-0.5 pt-1 text-xs text-muted-foreground">
        {t(($) => {
          return $.billing.credits.today;
        })}
      </p>
      <div className="flex justify-between border-t border-border py-2.5">
        <span>
          {t(($) => {
            return $.billing.plans.usagePacks.planStep;
          })}
        </span>
        <span>{planName}</span>
      </div>
      {preview.promotionCodesEnabled && <PromotionControl preview={preview} />}
      <AppliedDiscountRows
        discounts={preview.appliedDiscounts}
        subtotalCents={preview.subtotalCents}
        totalCents={preview.immediateAmountCents}
        currency={preview.currency}
      />
      <div aria-live="polite" className="tabular-nums">
        <div className="flex items-center justify-between gap-3 border-t border-border py-3.5">
          <span>
            {t(($) => {
              return $.billing.concurrency.dueNow;
            })}
          </span>
          <span className="text-3xl font-light tracking-tight">
            {editor ? "—" : format(preview.immediateAmountCents)}
          </span>
        </div>
        <p className="pb-0.5 pt-4 text-xs text-muted-foreground">
          {t(($) => {
            return $.billing.plans.usagePacks.promotion.estimate;
          })}
        </p>
        <div className="flex items-center justify-between gap-3 border-t border-border py-3.5">
          <span>
            {t(($) => {
              return $.billing.concurrency.monthlyTotal;
            })}
          </span>
          <span className="text-3xl font-light tracking-tight">
            {editor ? "—" : format(preview.nextRecurringAmountCents)}
          </span>
        </div>
      </div>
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
  return (
    <PurchaseConfirmDialogShell
      close$={closeSubscriptionPurchasePreview$}
      confirm$={confirmSubscriptionPurchase$}
      title={t(($) => {
        return $.billing.plans.usagePacks.orderSummary;
      })}
      confirmDisabled={editing}
      description={
        promotion?.duration === "once"
          ? t(($) => {
              return $.billing.plans.usagePacks.promotion.once;
            })
          : promotion?.duration === "forever"
            ? t(($) => {
                return $.billing.plans.usagePacks.promotion.forever;
              })
            : promotion?.duration === "repeating"
              ? t(
                  ($) => {
                    return $.billing.plans.usagePacks.promotion.repeating;
                  },
                  { months: promotion.months },
                )
              : t(($) => {
                  return $.billing.concurrency.reviewDescription;
                })
      }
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
      {preview.promotionCodesEnabled || preview.appliedDiscounts?.length ? (
        <SubscriptionPromotionSummary preview={preview} planName={planName} />
      ) : (
        <SubscriptionPurchaseSummary preview={preview} planName={planName} />
      )}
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
