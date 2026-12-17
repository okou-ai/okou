import { computersEnabled$ } from "../../signals/computers.ts";
import { Link } from "../router/link.tsx";
import {
  useGet,
  useSet,
  useLastLoadable,
  useLastResolved,
} from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import { i18n } from "../../i18n/index.ts";
import type { ConcurrencyInfo } from "@okouai/api-contracts/contracts/runs";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
  DialogTrigger,
  Skeleton,
  Sheet,
  SheetContent,
  SheetDescription,
  SheetHeader,
  SheetTitle,
  Button,
  Input,
  Badge,
} from "@okouai/ui";
import { Crown, Minus, Plus } from "lucide-react";
import {
  CONCURRENCY_QUANTITY_MAX,
  CONCURRENCY_QUANTITY_MIN,
  concurrencyQuantity$,
  queueDrawerOpen$,
  setConcurrencyQuantity$,
  closeQueuePanel$,
  computerCapacityDialogOpen$,
  openComputerCapacityDialog$,
} from "../../signals/queue-page/queue-drawer-state.ts";
import { queueData$ } from "../../signals/queue-page/queue-signals.ts";
import { isOrgAdmin$ } from "../../signals/org.ts";
import {
  billingStatusAsync$,
  concurrencyConfirmDialog$,
  type ConcurrencyConfirmDialogState,
  openConcurrencyChangeReview$,
  openConcurrencyPurchaseReview$,
  memberUsagePackOptionsAsync$,
  startConcurrencyCheckout$,
} from "../../signals/okou-page/billing.ts";
import { startQueuePlanUpgrade$ } from "../../signals/queue-page/queue-plan-upgrade.ts";
import { QueuePlanUpgradeDialog } from "./queue-plan-upgrade-dialog.tsx";
import { pageSignal$ } from "../../signals/page-signal.ts";
import {
  numberFormat$,
  usdFormat$,
  usdWholeFormat$,
} from "../../signals/locale-formatters.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { orgPlanCapabilitiesFromBilling } from "../../signals/okou-page/org-plan-capabilities.ts";

// ---------------------------------------------------------------------------
// Upgrade path config: free → pro, pro → team
// ---------------------------------------------------------------------------

interface UpgradePath {
  targetTier: "pro" | "team";
  targetLabel: string;
  concurrentRuns: number;
  monthlyPriceUsd: number | null;
  available: boolean;
  description: string;
  features: readonly string[];
}

const UPGRADE_PATHS = {
  "limited-free-1": {
    targetTier: "pro",
    targetLabel: "Pro",
    concurrentRuns: 2,
  },
  pro: {
    targetTier: "team",
    targetLabel: "Team",
    concurrentRuns: 10,
  },
} as const;

function concurrencyMonthlyTotalCents(
  quantity: number,
  unitAmountCents: number | undefined,
): number | null {
  return unitAmountCents === undefined ? null : quantity * unitAmountCents;
}

function formatConcurrencyMonthlyTotal(
  quantity: number,
  unitAmountCents: number | undefined,
  usdFormat: Intl.NumberFormat,
  usdWholeFormat: Intl.NumberFormat,
): string | null {
  const monthlyTotalCents = concurrencyMonthlyTotalCents(
    quantity,
    unitAmountCents,
  );
  if (monthlyTotalCents === null) {
    return null;
  }
  const format = monthlyTotalCents % 100 === 0 ? usdWholeFormat : usdFormat;
  return format.format(monthlyTotalCents / 100);
}

function proUpgradeFeatures(
  numberFormat: Intl.NumberFormat,
  starterCredits: number | undefined,
): readonly string[] {
  return [
    ...(starterCredits !== undefined
      ? [
          i18n.t(
            ($) => {
              return $.queue.upgrade.features.creditsPerMonth;
            },
            {
              credits: numberFormat.format(starterCredits),
            },
          ),
        ]
      : []),
    i18n.t(($) => {
      return $.billing.plans.highlights.proExtraCloudComputers;
    }),
    i18n.t(($) => {
      return $.billing.plans.highlights.create;
    }),
    i18n.t(($) => {
      return $.billing.plans.highlights.connectedAutomations;
    }),
    i18n.t(($) => {
      return $.queue.upgrade.features.emailSupport;
    }),
  ];
}

function teamUpgradeFeatures(slots: string): readonly string[] {
  return [
    i18n.t(
      ($) => {
        return $.billing.plans.highlights.teamCloudComputers;
      },
      { slots },
    ),
    i18n.t(($) => {
      return $.billing.plans.highlights.addOnConcurrency;
    }),
    i18n.t(($) => {
      return $.billing.plans.highlights.sharedWorkflows;
    }),
    i18n.t(($) => {
      return $.billing.plans.highlights.memberManagement;
    }),
    i18n.t(($) => {
      return $.queue.upgrade.features.keepUsagePacks;
    }),
    i18n.t(($) => {
      return $.queue.upgrade.features.prioritySupport;
    }),
  ];
}

function useUpgradePath(tier: string): UpgradePath | undefined {
  const { t } = useTranslation();
  const catalog = useLastLoadable(memberUsagePackOptionsAsync$);
  const starterPack =
    catalog.state === "hasData"
      ? catalog.data.find((item) => {
          return item.usagePackUsd === 20;
        })
      : undefined;
  const numberFormat = useGet(numberFormat$);
  const usdWholeFormat = useGet(usdWholeFormat$);
  const base =
    tier in UPGRADE_PATHS
      ? UPGRADE_PATHS[tier as keyof typeof UPGRADE_PATHS]
      : undefined;
  if (!base) {
    return undefined;
  }
  const startsPro = base.targetTier === "pro";
  const price = starterPack ? usdWholeFormat.format(starterPack.priceUsd) : "";
  const slots = numberFormat.format(base.concurrentRuns);
  return {
    ...base,
    monthlyPriceUsd: startsPro ? (starterPack?.priceUsd ?? null) : null,
    available: !startsPro || starterPack !== undefined,
    description:
      base.targetTier === "pro" && starterPack
        ? t(
            ($) => {
              return $.queue.upgrade.proDescription;
            },
            { price },
          )
        : startsPro
          ? ""
          : t(($) => {
              return $.queue.upgrade.teamDescription;
            }),
    features: startsPro
      ? proUpgradeFeatures(numberFormat, starterPack?.totalCredits)
      : teamUpgradeFeatures(slots),
  };
}

// ---------------------------------------------------------------------------
// Check icon matching plan comparison page
// ---------------------------------------------------------------------------

function CheckCircleIcon() {
  return (
    <svg
      width="14"
      height="14"
      viewBox="0 0 24 24"
      fill="none"
      stroke="currentColor"
      strokeWidth="2"
      strokeLinecap="round"
      strokeLinejoin="round"
      className="stroke-icon shrink-0 text-muted-foreground/40"
    >
      <circle cx="12" cy="12" r="10" />
      <polyline points="16 9 10.5 15 8 12.5" />
    </svg>
  );
}

// ---------------------------------------------------------------------------
// Drawer content
// ---------------------------------------------------------------------------

function CurrentPlanStatus({
  concurrency,
  tierColor,
  tierLabel,
}: {
  readonly concurrency: ConcurrencyInfo;
  readonly tierColor: string;
  readonly tierLabel: string;
}) {
  const computers = useLastResolved(computersEnabled$);
  const { t } = useTranslation();
  const { memberUsage } = concurrency;
  const hasUsageDetails = memberUsage.length > 0;
  const numberFormat = useGet(numberFormat$);
  const slotCountLabel = (count: number): string => {
    return t(
      ($) => {
        return computers ? $.computers.quantity : $.billing.concurrency.slot;
      },
      { count, value: numberFormat.format(count) },
    );
  };

  return (
    <div className="shrink-0 rounded-[var(--okou-card-radius)] border border-surface-border p-5">
      <p className={`mb-3 text-sm font-mono font-semibold ${tierColor}`}>
        {tierLabel}
      </p>
      <div className="flex items-center gap-2 mb-2">
        {Array.from({ length: concurrency.limit }, (_, i) => {
          const active = i < concurrency.active;
          return (
            <div
              key={i}
              className={`h-1.5 flex-1 rounded-full ${active ? "bg-destructive" : "bg-muted"}`}
            />
          );
        })}
      </div>
      <p className="text-lg font-medium text-foreground">
        {computers
          ? t(
              ($) => {
                return $.computers.usage;
              },
              {
                active: concurrency.active,
                limit: concurrency.limit || "∞",
              },
            )
          : t(
              ($) => {
                return $.queue.status.inUse;
              },
              {
                active: concurrency.active,
                count: concurrency.limit,
                limit: concurrency.limit,
              },
            )}
      </p>
      <div className="mt-3">
        {hasUsageDetails && (
          <ul className="flex flex-col gap-2.5">
            {memberUsage.map((member) => {
              return (
                <li
                  key={member.userId}
                  className="flex min-w-0 items-center justify-between gap-4 text-sm"
                >
                  <span className="flex min-w-0 items-center gap-3 text-foreground">
                    <span
                      aria-hidden="true"
                      className="size-1.5 shrink-0 rounded-full bg-muted-foreground/65"
                    />
                    <span className="truncate font-light">
                      {member.displayName}
                    </span>
                  </span>
                  <span className="shrink-0 font-medium tabular-nums text-foreground">
                    {slotCountLabel(member.active)}
                  </span>
                </li>
              );
            })}
          </ul>
        )}
        <div
          className={`flex items-center justify-between gap-4 text-sm ${
            hasUsageDetails ? "mt-4 border-t border-border/60 pt-3" : "mt-3"
          }`}
        >
          <span className="font-light text-muted-foreground">
            {t(($) => {
              return $.queue.status.availableNow;
            })}
          </span>
          <span className="shrink-0 font-medium tabular-nums text-foreground">
            {slotCountLabel(Math.max(0, concurrency.available))}
          </span>
        </div>
      </div>
    </div>
  );
}

function UpgradeCard({
  loading,
  onCheckout,
  tierColor,
  upgrade,
}: {
  readonly loading: boolean;
  readonly onCheckout: (newTab: boolean) => void;
  readonly tierColor: string;
  readonly upgrade: UpgradePath;
}) {
  const computers = useLastResolved(computersEnabled$);
  const { t } = useTranslation();
  const currencyFormat = useGet(usdWholeFormat$);
  return (
    <div className="flex-1 flex flex-col rounded-[var(--okou-card-radius)] border border-surface-border p-5">
      <div className="mb-2 flex flex-wrap items-start justify-between gap-1">
        <h3 className={`text-sm font-mono font-semibold ${tierColor}`}>
          {upgrade.targetLabel}
        </h3>
        <Badge className="text-xs font-medium text-muted-foreground">
          <Crown className="text-amber-500" />
          {t(($) => {
            return $.queue.upgrade.recommended;
          })}
        </Badge>
      </div>

      <p className="text-lg font-medium text-foreground mb-1">
        {t(
          ($) => {
            return computers ? $.computers.quantity : $.queue.concurrentRuns;
          },
          { count: upgrade.concurrentRuns },
        )}
      </p>
      {upgrade.available ? (
        <p className="text-[13px] font-light text-muted-foreground leading-relaxed mb-4">
          {upgrade.description}
        </p>
      ) : (
        <div className="mb-4 h-10 animate-pulse rounded bg-muted/20" />
      )}

      {upgrade.monthlyPriceUsd !== null && (
        <div className="flex items-baseline gap-1.5 mb-4">
          <span className="text-2xl font-light tracking-tight text-foreground">
            {currencyFormat.format(upgrade.monthlyPriceUsd)}
          </span>
          <span className="text-sm font-light text-muted-foreground">
            {t(($) => {
              return $.queue.perMonth;
            })}
          </span>
        </div>
      )}

      <ul className="flex flex-col gap-2">
        {upgrade.features.map((feature: string) => {
          return (
            <li key={feature} className="flex items-center gap-2">
              <CheckCircleIcon />
              <span className="text-[13px] font-light text-muted-foreground">
                {feature}
              </span>
            </li>
          );
        })}
      </ul>

      <div className="mt-auto pt-5">
        <Button
          className="h-auto min-h-11 w-full py-2 text-sm font-medium whitespace-normal"
          disabled={loading || !upgrade.available}
          onClick={(e) => {
            onCheckout(e.metaKey || e.ctrlKey);
          }}
        >
          {loading
            ? t(($) => {
                return $.queue.redirecting;
              })
            : t(
                ($) => {
                  return $.queue.upgrade.action;
                },
                { plan: upgrade.targetLabel },
              )}
        </Button>
      </div>
    </div>
  );
}

function ConcurrencyQuantityControl({
  loading,
  onQuantityChange,
  quantity,
}: {
  readonly loading: boolean;
  readonly onQuantityChange: (quantity: number | null) => void;
  readonly quantity: number | null;
}) {
  const { t } = useTranslation();
  return (
    <div className="rounded-lg border border-border/60 bg-muted/20 p-3">
      <div className="flex flex-wrap items-center justify-between gap-3">
        <span className="text-sm font-medium text-foreground">
          {t(($) => {
            return $.queue.purchase.quantity;
          })}
        </span>
        <div className="flex h-9 items-center rounded-lg border border-border/70 bg-background">
          <Button
            showTooltip
            type="button"
            aria-label={t(($) => {
              return $.queue.purchase.decreaseQuantity;
            })}
            disabled={
              quantity === null ||
              quantity <= CONCURRENCY_QUANTITY_MIN ||
              loading
            }
            variant="quiet"
            size="icon"
            className="rounded-l-lg disabled:opacity-40"
            onClick={() => {
              if (quantity !== null) {
                onQuantityChange(quantity - 1);
              }
            }}
          >
            <Minus size={14} />
          </Button>
          <Input
            type="text"
            inputMode="numeric"
            pattern="[1-9][0-9]*"
            value={quantity ?? ""}
            disabled={loading}
            aria-label={t(($) => {
              return $.queue.purchase.quantity;
            })}
            className="h-9 w-14 rounded-none border-y-0 border-x border-border/70 bg-transparent px-1 text-center text-sm font-medium tabular-nums shadow-none focus:border-border focus:ring-0"
            onChange={(event) => {
              const nextValue = event.currentTarget.value;
              if (nextValue === "") {
                onQuantityChange(null);
                return;
              }
              if (!/^[1-9]\d*$/.test(nextValue)) {
                return;
              }
              const nextQuantity = Number(nextValue);
              if (
                Number.isInteger(nextQuantity) &&
                nextQuantity >= CONCURRENCY_QUANTITY_MIN &&
                nextQuantity <= CONCURRENCY_QUANTITY_MAX
              ) {
                onQuantityChange(nextQuantity);
              }
            }}
          />
          <Button
            showTooltip
            type="button"
            aria-label={t(($) => {
              return $.queue.purchase.increaseQuantity;
            })}
            disabled={
              (quantity !== null && quantity >= CONCURRENCY_QUANTITY_MAX) ||
              loading
            }
            variant="quiet"
            size="icon"
            className="rounded-r-lg disabled:opacity-40"
            onClick={() => {
              onQuantityChange(
                quantity === null ? CONCURRENCY_QUANTITY_MIN : quantity + 1,
              );
            }}
          >
            <Plus size={14} />
          </Button>
        </div>
      </div>
    </div>
  );
}

interface ConcurrencyPurchaseCardProps {
  readonly loading: boolean;
  readonly onCheckout: (newTab: boolean) => void;
  readonly onQuantityChange: (quantity: number | null) => void;
  readonly quantity: number | null;
  readonly reviewingInApp: boolean;
  readonly tierColor: string;
  readonly unitAmountCents: number | undefined;
}

function ConcurrencyPurchaseCard({
  loading,
  onCheckout,
  onQuantityChange,
  quantity,
  reviewingInApp,
  tierColor,
  unitAmountCents,
}: ConcurrencyPurchaseCardProps) {
  const computers = useLastResolved(computersEnabled$);
  const { t } = useTranslation();
  const usdFormat = useGet(usdFormat$);
  const usdWholeFormat = useGet(usdWholeFormat$);
  const effectiveQuantity = quantity ?? 0;
  const monthlyTotal = formatConcurrencyMonthlyTotal(
    effectiveQuantity,
    unitAmountCents,
    usdFormat,
    usdWholeFormat,
  );
  return (
    <div className="flex-1 flex flex-col rounded-[var(--okou-card-radius)] border border-surface-border p-5">
      <div className="mb-2 flex flex-wrap items-start justify-between gap-1">
        <h3 className={`text-sm font-mono font-semibold ${tierColor}`}>
          {t(($) => {
            return computers ? $.computers.increase : $.queue.purchase.title;
          })}
        </h3>
        <Badge className="text-xs font-medium text-muted-foreground">
          <Crown className="text-amber-500" />
          {t(($) => {
            return $.queue.purchase.addOn;
          })}
        </Badge>
      </div>

      <p className="text-lg font-medium text-foreground mb-1">
        {t(
          ($) => {
            return computers
              ? $.computers.quantity
              : $.queue.purchase.subscription;
          },
          { count: effectiveQuantity },
        )}
      </p>
      <p className="text-[13px] font-light text-muted-foreground leading-relaxed mb-4">
        {t(($) => {
          return computers
            ? $.computers.purchase
            : $.queue.purchase.description;
        })}
      </p>

      <ConcurrencyQuantityControl
        loading={loading}
        onQuantityChange={onQuantityChange}
        quantity={quantity}
      />

      <p className="mt-4 text-sm font-medium text-foreground">
        {monthlyTotal
          ? t(
              ($) => {
                return $.queue.pricePerMonth;
              },
              { price: monthlyTotal },
            )
          : "—"}
      </p>

      <ul className="flex flex-col gap-2 mt-4">
        <li className="flex items-center gap-2">
          <CheckCircleIcon />
          <span className="text-[13px] font-light text-muted-foreground">
            {t(($) => {
              return $.queue.purchase.addsToLimit;
            })}
          </span>
        </li>
        <li className="flex items-center gap-2">
          <CheckCircleIcon />
          <span className="text-[13px] font-light text-muted-foreground">
            {reviewingInApp
              ? t(($) => {
                  return $.billing.concurrency.reviewDescription;
                })
              : t(($) => {
                  return $.queue.purchase.appliedAfterCheckout;
                })}
          </span>
        </li>
      </ul>

      <div className="mt-auto pt-5">
        <Button
          className="h-auto min-h-11 w-full py-2 text-sm font-medium whitespace-normal"
          disabled={loading || quantity === null}
          onClick={(e) => {
            onCheckout(e.metaKey || e.ctrlKey);
          }}
        >
          {loading
            ? reviewingInApp
              ? t(($) => {
                  return $.billing.common.updating;
                })
              : t(($) => {
                  return $.queue.redirecting;
                })
            : monthlyTotal
              ? t(
                  ($) => {
                    return computers ? $.computers.buy : $.queue.purchase.buy;
                  },
                  { price: monthlyTotal },
                )
              : t(($) => {
                  return computers
                    ? $.computers.increase
                    : $.billing.concurrency.buyButton;
                })}
        </Button>
      </div>
    </div>
  );
}

function isQueueConcurrencyReviewOpen({
  activeChangeReviewAvailable,
  activeSubscriptionId,
  confirmDialog,
  purchaseReviewAvailable,
}: {
  readonly activeChangeReviewAvailable: boolean;
  readonly activeSubscriptionId: string | undefined;
  readonly confirmDialog: ConcurrencyConfirmDialogState | null;
  readonly purchaseReviewAvailable: boolean;
}): boolean {
  if (confirmDialog?.action === "purchase") {
    return purchaseReviewAvailable && confirmDialog.origin === "queue";
  }
  return (
    activeChangeReviewAvailable &&
    confirmDialog?.action === "change" &&
    confirmDialog.subscriptionId === activeSubscriptionId
  );
}

function ConcurrencyPurchaseCardMount({
  showStatus,
}: {
  readonly showStatus: boolean;
}) {
  const pageSignal = useGet(pageSignal$);
  const [checkoutLoadable, checkout] = useLoadableSet(
    startConcurrencyCheckout$,
  );
  const [reviewLoadable, openReview] = useLoadableSet(
    openConcurrencyChangeReview$,
  );
  const [purchaseReviewLoadable, openPurchaseReview] = useLoadableSet(
    openConcurrencyPurchaseReview$,
  );
  const quantity = useGet(concurrencyQuantity$);
  const confirmDialog = useGet(concurrencyConfirmDialog$);
  const setQuantity = useSet(setConcurrencyQuantity$);
  const billing = useLastLoadable(billingStatusAsync$);
  const billingStatus = billing.state === "hasData" ? billing.data : undefined;
  const { t } = useTranslation();

  const capabilities = billingStatus
    ? orgPlanCapabilitiesFromBilling(billingStatus)
    : undefined;
  const activeSubscription = billingStatus?.concurrencySubscriptions.find(
    (subscription) => {
      return !subscription.cancelAtPeriodEnd;
    },
  );
  const activeChangeReviewAvailable = activeSubscription !== undefined;
  const purchaseReviewAvailable =
    !activeSubscription &&
    billingStatus?.concurrencyPurchaseReviewAvailable === true;
  const reviewingInApp = activeChangeReviewAvailable || purchaseReviewAvailable;
  const reviewDialogOpen = isQueueConcurrencyReviewOpen({
    activeChangeReviewAvailable,
    activeSubscriptionId: activeSubscription?.id,
    confirmDialog,
    purchaseReviewAvailable,
  });
  const loading =
    checkoutLoadable.state === "loading" ||
    reviewLoadable.state === "loading" ||
    purchaseReviewLoadable.state === "loading" ||
    reviewDialogOpen;

  if (showStatus && billing.state === "loading") {
    return <Skeleton className="h-48" aria-busy="true" />;
  }
  if (!capabilities?.canBuyConcurrency) {
    return showStatus ? (
      <p role="alert" className="text-sm text-destructive">
        {t(($) => {
          return $.billing.plans.usagePacks.planChangeError;
        })}
      </p>
    ) : null;
  }

  return (
    <ConcurrencyPurchaseCard
      loading={loading}
      onCheckout={(newTab) => {
        if (quantity === null) {
          return;
        }
        if (activeChangeReviewAvailable && activeSubscription) {
          detach(
            openReview(
              {
                subscriptionId: activeSubscription.id,
                currentQuantity: activeSubscription.quantity,
                targetQuantity: activeSubscription.quantity + quantity,
                canReduce: activeSubscription.canReduce === true,
              },
              pageSignal,
            ),
            Reason.DomCallback,
          );
          return;
        }
        if (purchaseReviewAvailable) {
          detach(
            openPurchaseReview(quantity, newTab, "queue", pageSignal),
            Reason.DomCallback,
          );
          return;
        }
        detach(
          checkout(quantity, newTab, "queue", pageSignal),
          Reason.DomCallback,
        );
      }}
      onQuantityChange={setQuantity}
      quantity={quantity}
      reviewingInApp={reviewingInApp}
      tierColor={tierColor}
      unitAmountCents={billingStatus?.concurrencyUnitAmountCents}
    />
  );
}

const tierColor = "text-[#D27939]";

function QueueOffers({ tier }: { readonly tier: ConcurrencyInfo["tier"] }) {
  const inDialog = useGet(computerCapacityDialogOpen$);
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const [planCheckoutLoadable, checkout] = useLoadableSet(
    startQueuePlanUpgrade$,
  );
  const planCheckoutLoading = planCheckoutLoadable.state === "loading";
  const upgrade = useUpgradePath(tier);

  return (
    <>
      {upgrade && (
        <UpgradeCard
          loading={planCheckoutLoading}
          onCheckout={(newTab) => {
            detach(checkout(newTab, pageSignal), Reason.DomCallback);
          }}
          tierColor={tierColor}
          upgrade={upgrade}
        />
      )}

      {planCheckoutLoadable.state === "hasError" && (
        <p className="text-sm text-destructive">
          {t(($) => {
            return $.billing.plans.usagePacks.planChangeError;
          })}
        </p>
      )}
      <ConcurrencyPurchaseCardMount showStatus={inDialog && !upgrade} />
    </>
  );
}

export function ComputerCapacityDialog({
  usage,
}: {
  readonly usage: ConcurrencyInfo | undefined;
}) {
  const { t } = useTranslation();
  const open = useGet(computerCapacityDialogOpen$);
  const show = useSet(openComputerCapacityDialog$);
  const close = useSet(closeQueuePanel$);
  const title = t(($) => {
    return $.queue.purchase.title;
  });
  return (
    <Dialog
      open={open}
      onOpenChange={(next) => {
        if (next) {
          show();
        } else {
          close();
        }
      }}
    >
      <DialogTrigger
        render={
          <Button
            variant="neutral"
            disabled={!usage}
            className={!usage ? "invisible" : undefined}
          />
        }
      >
        <Plus />
        {title}
      </DialogTrigger>
      <DialogContent
        smMaxWidth={440}
        contentClassName="grid-cols-1 p-4 sm:p-6"
        closeLabel={t(($) => {
          return $.actions.close;
        })}
      >
        <DialogHeader className="text-left">
          <DialogTitle className="pr-8 leading-snug">{title}</DialogTitle>
          <DialogDescription>
            {t(($) => {
              return $.computers.capacityDescription;
            })}
          </DialogDescription>
        </DialogHeader>
        {usage && <QueueOffers tier={usage.tier} />}
      </DialogContent>
    </Dialog>
  );
}

function QueueDrawerContent() {
  const close = useSet(closeQueuePanel$);
  const computers = useLastResolved(computersEnabled$);
  const { t } = useTranslation();
  const dataLoadable = useLastLoadable(queueData$);
  const data = dataLoadable.state === "hasData" ? dataLoadable.data : null;
  const admin = useLastLoadable(isOrgAdmin$);
  if (!data) {
    return (
      <div className="flex flex-col gap-4">
        <div className="h-24 animate-pulse rounded-[var(--okou-card-radius)] bg-muted/20" />
        <div className="h-48 animate-pulse rounded-[var(--okou-card-radius)] bg-muted/20" />
      </div>
    );
  }

  const { concurrency } = data;
  const tierLabel =
    concurrency.tier === "limited-free-1"
      ? t(($) => {
          return $.queue.tiers.free;
        })
      : concurrency.tier === "pro"
        ? t(($) => {
            return $.queue.tiers.pro;
          })
        : t(($) => {
            return $.queue.tiers.team;
          });
  return (
    <div className="flex flex-col gap-4 h-full">
      <CurrentPlanStatus
        concurrency={concurrency}
        tierColor={tierColor}
        tierLabel={tierLabel}
      />

      {computers && (
        <Link
          pathname="/computers"
          onClick={() => {
            close();
          }}
          className="self-start rounded-lg px-2 py-1 text-sm font-medium hover:bg-state-hover"
        >
          {t(($) => {
            return $.computers.view;
          })}
        </Link>
      )}
      {admin.state === "hasData" && admin.data && (
        <QueueOffers tier={concurrency.tier} />
      )}
    </div>
  );
}

function QueueDrawerHeader() {
  const computers = useLastResolved(computersEnabled$);
  const { t } = useTranslation();
  const queue = useLastLoadable(queueData$);
  const busy =
    queue.state === "hasData" &&
    (computers
      ? queue.data.concurrency.available === 0
      : queue.data.concurrency.available <= 0);
  return (
    <SheetHeader className="shrink-0">
      <SheetTitle>
        {t(($) => {
          return computers
            ? busy
              ? $.computers.busy
              : $.computers.okou
            : busy
              ? $.queue.title
              : $.queue.usageTitle;
        })}
      </SheetTitle>
      <SheetDescription>
        {t(($) => {
          return computers
            ? busy
              ? $.computers.queued
              : $.computers.one
            : busy
              ? $.queue.description
              : $.queue.usageDescription;
        })}
      </SheetDescription>
    </SheetHeader>
  );
}

export function QueueDrawer() {
  const open = useGet(queueDrawerOpen$);
  const close = useSet(closeQueuePanel$);

  return (
    <>
      <Sheet
        open={open}
        onOpenChange={(v) => {
          if (!v) {
            close();
          }
        }}
      >
        <SheetContent
          side="right"
          className="w-[400px] max-w-full sm:max-w-[400px] flex flex-col"
          initialFocus={false}
        >
          <QueueDrawerHeader />

          {/* The list scrolls to the sheet's own padding edges so its scrollbar
            sits at the edge, then re-applies that padding inside itself. The
            bottom pair carries the sheet's safe-area inset for the same
            reason the sheet does. */}
          <div className="flex-1 min-h-0 overflow-y-auto -mx-6 px-6 -mb-safe-offset-6 pb-safe-offset-6">
            <QueueDrawerContent />
          </div>
        </SheetContent>
      </Sheet>
      <QueuePlanUpgradeDialog />
    </>
  );
}
