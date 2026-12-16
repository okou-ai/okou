import { useGet, useLoadable } from "ccstate-react";
import { Button } from "@okouai/ui";
import { useTranslation } from "react-i18next";
import type { OrgMember } from "@okouai/api-contracts/contracts/org-members";
import type { BillingStatusResponse } from "@okouai/api-contracts/contracts/billing";
import type { MemberUsage } from "@okouai/api-contracts/contracts/usage";
import {
  Tooltip,
  TooltipContent,
  TooltipProvider,
  TooltipTrigger,
} from "@okouai/ui/components/ui/tooltip";
import { billingStatusAsync$ } from "../../../../signals/okou-page/billing.ts";
import { orgPlanCapabilitiesFromBilling } from "../../../../signals/okou-page/org-plan-capabilities.ts";
import {
  monthDayYearFormat$,
  numberFormat$,
} from "../../../../signals/locale-formatters.ts";
import { currentLocale, i18n } from "../../../../i18n/index.ts";
import { now } from "../../../../lib/time.ts";
import { UserAvatar } from "../../../components/avatar.tsx";
import { UsageBreakdownBar } from "../usage-breakdown-bar.tsx";

// ---------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------

function displayName(m: OrgMember): string {
  const parts = [m.firstName, m.lastName].filter(Boolean);
  return parts.length > 0 ? parts.join(" ") : "";
}

// ---------------------------------------------------------------------------
// Credit breakdown bar chart
// ---------------------------------------------------------------------------

type CreditSegment = BillingStatusResponse["creditBreakdown"][number];

// Segment swatches map to theme tokens defined in
// `turbo/apps/platform/src/views/css/index.css` under `@theme`. Keep the
// mapping here purely symbolic so branding/dark-mode tweaks happen in CSS.
// Pay as you go shares Usage's "other" yellow so the charts stay consistent.
const CATEGORY_COLORS: Readonly<
  Record<Exclude<CreditSegment["category"], "plan">, string>
> = {
  free: "bg-credit-free",
  promotional: "bg-credit-promotional",
  payAsYouGo: "bg-usage-kind-other",
};

const PLAN_COLORS: Readonly<
  Record<NonNullable<CreditSegment["tier"]>, string>
> = {
  pro: "bg-credit-plan-pro",
  team: "bg-credit-plan-team",
};

function colorForSegment(seg: CreditSegment): string {
  if (seg.category === "plan") {
    return seg.tier ? PLAN_COLORS[seg.tier] : "bg-credit-plan-pro";
  }
  return CATEGORY_COLORS[seg.category];
}

function segmentKey(seg: CreditSegment): string {
  // `buildCreditBreakdown` keys segments by `category:tier`, so the same
  // composite is stable and unique across the array.
  return seg.tier ? `${seg.category}:${seg.tier}` : seg.category;
}

type CreditGrant = BillingStatusResponse["creditGrants"][number];

export interface CreditAddition {
  readonly id: string;
  readonly label: string;
  readonly amount: number;
  readonly remaining: number;
  readonly createdAt: string;
  readonly expiresAt: string;
  readonly neverExpires?: boolean;
}

function descriptionForSegment(
  seg: CreditSegment,
  currentTier: string,
): string {
  if (seg.category === "free") {
    return i18n.t(($) => {
      return $.billing.usage.breakdown.freeDescription;
    });
  }
  if (seg.category === "promotional") {
    return i18n.t(($) => {
      return $.billing.usage.breakdown.promotionalDescription;
    });
  }
  if (seg.category === "payAsYouGo") {
    return i18n.t(($) => {
      return $.billing.usage.breakdown.payAsYouGoDescription;
    });
  }
  if (seg.tier === currentTier) {
    return i18n.t(($) => {
      return $.billing.usage.breakdown.currentPlanDescription;
    });
  }
  return i18n.t(($) => {
    return $.billing.usage.breakdown.previousPlanDescription;
  });
}

function labelForSegment(seg: CreditSegment): string {
  if (currentLocale() === "en-US") {
    return seg.label;
  }
  if (seg.category === "plan") {
    return seg.tier === "team"
      ? i18n.t(($) => {
          return $.billing.usage.breakdown.teamPlan;
        })
      : i18n.t(($) => {
          return $.billing.usage.breakdown.proPlan;
        });
  }
  if (seg.category === "free") {
    return i18n.t(($) => {
      return $.billing.usage.breakdown.freePlan;
    });
  }
  if (seg.category === "promotional") {
    return i18n.t(($) => {
      return $.billing.usage.breakdown.promotional;
    });
  }
  return i18n.t(($) => {
    return $.billing.usage.breakdown.payAsYouGo;
  });
}

// Grants that never expire are stored with a sentinel far-future date, and not
// every source flags them. Anything a century out is a sentinel, not a date a
// reader needs.
const NEVER_EXPIRES_AFTER_MS = 100 * 365 * 24 * 60 * 60 * 1000;

function neverExpires(grant: CreditAddition): boolean {
  if (grant.neverExpires) {
    return true;
  }
  const expiresAt = new Date(grant.expiresAt).getTime();
  return !Number.isNaN(expiresAt) && expiresAt - now() > NEVER_EXPIRES_AFTER_MS;
}

function CreditAdjustmentFooter({ adjustment }: { adjustment: number }) {
  const { t } = useTranslation();
  const numberFormat = useGet(numberFormat$);
  return (
    <tfoot>
      <tr className="border-t border-border/50 text-muted-foreground">
        <th scope="row" colSpan={3} className="py-2.5 font-normal">
          {t(($) => {
            return $.billing.usage.grantsTable.balanceAdjustment;
          })}
        </th>
        <td className="whitespace-nowrap text-right tabular-nums">
          {numberFormat.format(adjustment)}
        </td>
      </tr>
    </tfoot>
  );
}

export function CreditAdditionTable({
  grants,
  adjustment = 0,
  showHeading = true,
  testIdPrefix = "credit-grants",
}: {
  grants: readonly CreditAddition[];
  adjustment?: number;
  showHeading?: boolean;
  testIdPrefix?: string;
}) {
  const { t } = useTranslation();
  const dateFormat = useGet(monthDayYearFormat$);
  const numberFormat = useGet(numberFormat$);
  if (grants.length === 0) {
    return null;
  }

  const title = t(($) => {
    return $.billing.usage.creditAdditions;
  });

  return (
    <div
      data-testid={`${testIdPrefix}-section`}
      className={showHeading ? "mt-4 pt-3" : undefined}
    >
      {showHeading ? (
        <p className="text-sm font-semibold text-foreground">{title}</p>
      ) : null}
      <div className="overflow-x-auto">
        <table
          aria-label={title}
          className="w-full text-left text-[13px] [&_tr>:not(:first-child)]:pl-2 sm:[&_tr>:not(:first-child)]:pl-4"
        >
          <thead className="text-muted-foreground [&_th]:pb-2 [&_th]:pt-2.5 [&_th]:font-normal">
            <tr>
              <th scope="col" className="sm:w-1/3">
                {t(($) => {
                  return $.billing.usage.grantsTable.date;
                })}
              </th>
              <th scope="col">
                {t(($) => {
                  return $.billing.usage.grantsTable.expires;
                })}
              </th>
              <th scope="col" className="text-right sm:w-28">
                {t(($) => {
                  return $.billing.usage.grantsTable.credits;
                })}
              </th>
              <th scope="col" className="text-right sm:w-28">
                {t(($) => {
                  return $.billing.usage.grantsTable.left;
                })}
              </th>
            </tr>
          </thead>
          <TooltipProvider delay={100}>
            <tbody className="[&_td]:py-2.5">
              {grants.map((grant) => {
                const expiryDate = neverExpires(grant)
                  ? null
                  : dateFormat.format(new Date(grant.expiresAt));
                const expiryText =
                  expiryDate ??
                  t(($) => {
                    return $.billing.usage.neverExpires;
                  });
                return (
                  <Tooltip key={grant.id}>
                    <TooltipTrigger
                      render={
                        <tr
                          tabIndex={0}
                          data-testid={`${testIdPrefix}-${grant.id}`}
                          className="cursor-default border-t border-border/50 outline-none transition-colors hover:bg-state-hover focus-visible:bg-state-hover focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-ring"
                        >
                          <td className="text-foreground">
                            {dateFormat.format(new Date(grant.createdAt))}
                          </td>
                          <td className="text-muted-foreground">
                            {expiryText}
                          </td>
                          <td className="whitespace-nowrap text-right font-semibold tabular-nums text-foreground">
                            {`+${numberFormat.format(grant.amount)}`}
                          </td>
                          <td className="whitespace-nowrap text-right tabular-nums text-muted-foreground">
                            {numberFormat.format(grant.remaining)}
                          </td>
                        </tr>
                      }
                    />
                    <TooltipContent
                      side="top"
                      sideOffset={8}
                      className="border shadow-md bg-popover! text-popover-foreground!"
                    >
                      <div className="font-medium text-foreground">
                        {grant.label}
                      </div>
                      <div className="mt-0.5 text-muted-foreground">
                        {expiryDate
                          ? t(
                              ($) => {
                                return $.billing.usage.expires;
                              },
                              { date: expiryDate },
                            )
                          : expiryText}
                      </div>
                    </TooltipContent>
                  </Tooltip>
                );
              })}
            </tbody>
          </TooltipProvider>
          {adjustment < 0 ? (
            <CreditAdjustmentFooter adjustment={adjustment} />
          ) : null}
        </table>
      </div>
    </div>
  );
}

function OrgCreditHeader({ total }: { total: number }) {
  const { t } = useTranslation();
  const numberFormat = useGet(numberFormat$);
  return (
    <div className="flex justify-between gap-3 items-baseline">
      <p className="text-sm font-semibold text-foreground">
        {t(($) => {
          return $.billing.usage.orgCredits;
        })}
      </p>
      <p className="text-xl font-medium tabular-nums text-foreground">
        {numberFormat.format(total)}
      </p>
    </div>
  );
}

export interface CreditBarSegment {
  readonly key: string;
  readonly credits: number;
  readonly label: string;
  readonly color: string;
  readonly description?: string;
  readonly testId: string;
  readonly ariaLabel?: string;
}

/** Proportional segmented balance bar with per-segment tooltips. */
export function CreditSegmentBar({
  barTestId,
  segments,
  total,
}: {
  barTestId?: string;
  segments: readonly CreditBarSegment[];
  total: number;
}) {
  const numberFormat = useGet(numberFormat$);
  if (total <= 0 || segments.length === 0) {
    return null;
  }
  return (
    <TooltipProvider delay={100}>
      <div data-testid={barTestId} className="mt-4 flex h-2 w-full gap-[3px]">
        {segments.map((segment) => {
          const formattedCredits = numberFormat.format(segment.credits);
          const sharedClass = `h-2 ${segment.color} cursor-default first:rounded-l-full last:rounded-r-full ring-0 outline-none transition-shadow hover:z-10 hover:ring-2 hover:ring-foreground/30 focus-visible:z-10 focus-visible:ring-2 focus-visible:ring-foreground/30`;
          const style = { width: `${(segment.credits / total) * 100}%` };
          return (
            <Tooltip key={segment.key}>
              <TooltipTrigger
                render={
                  segment.ariaLabel !== undefined ? (
                    <button
                      type="button"
                      data-testid={segment.testId}
                      aria-label={segment.ariaLabel}
                      className={sharedClass}
                      style={style}
                    />
                  ) : (
                    <div
                      data-testid={segment.testId}
                      className={sharedClass}
                      style={style}
                    />
                  )
                }
              />
              <TooltipContent
                side="top"
                sideOffset={8}
                className="border shadow-md bg-popover! text-popover-foreground!"
              >
                <div className="font-medium text-foreground">
                  {segment.label} — {formattedCredits}
                </div>
                {segment.description ? (
                  <div className="mt-0.5 text-muted-foreground">
                    {segment.description}
                  </div>
                ) : null}
              </TooltipContent>
            </Tooltip>
          );
        })}
      </div>
    </TooltipProvider>
  );
}

function CreditBalanceChart({
  billing,
  onBuyCredits,
  onComparePlans,
}: {
  billing: BillingStatusResponse;
  onBuyCredits: () => void;
  onComparePlans: () => void;
}) {
  const { t } = useTranslation();
  const segments: readonly CreditBarSegment[] = billing.creditBreakdown
    .filter((s) => {
      return s.credits > 0;
    })
    .map((s) => {
      const key = segmentKey(s);
      return {
        key,
        credits: s.credits,
        label: labelForSegment(s),
        color: colorForSegment(s),
        description: descriptionForSegment(s, billing.tier),
        testId: `credit-balance-segment-${key}`,
      };
    });
  const total = billing.credits;
  // Prior overdrafts can reduce the org balance without reducing a specific grant.
  const adjustment =
    total -
    billing.creditGrants.reduce((sum, grant) => {
      return sum + grant.remaining;
    }, 0);
  const showFreeEmptyPrompt = billing.tier === "limited-free-1" && total <= 0;
  const grants = billing.creditGrants.map((grant: CreditGrant) => {
    return {
      ...grant,
      neverExpires: grant.source === "auto_recharge",
    };
  });
  return (
    <div className="px-5 py-4" data-testid="credit-balance-info">
      <OrgCreditHeader total={total} />

      {showFreeEmptyPrompt ? (
        <div
          className="mt-3 rounded-lg border border-border/60 bg-muted/30 px-3 py-3"
          data-testid="free-empty-credit-prompt"
        >
          <p className="text-sm font-medium text-foreground">
            {t(($) => {
              return $.billing.usage.upgradeTitle;
            })}
          </p>
          <p className="mt-1 text-xs text-muted-foreground">
            {t(($) => {
              return $.billing.usage.upgradeDescription;
            })}
          </p>
          <Button
            type="button"
            variant="default"
            size="sm"
            className="mt-3 text-xs"
            onClick={() => {
              onComparePlans();
            }}
          >
            {t(($) => {
              return $.billing.plans.compare;
            })}
          </Button>
        </div>
      ) : null}

      <CreditSegmentBar segments={segments} total={total} />
      <CreditAdditionTable grants={grants} adjustment={adjustment} />
      <CreditBalanceActions billing={billing} onBuyCredits={onBuyCredits} />
    </div>
  );
}

/**
 * The single action row of the org credit card: what keeps the balance topped
 * up on the left, what tops it up manually on the right.
 */
function CreditBalanceActions({
  billing,
  onBuyCredits,
}: {
  billing: BillingStatusResponse;
  onBuyCredits: () => void;
}) {
  const { t } = useTranslation();
  const canBuyCredits = orgPlanCapabilitiesFromBilling(billing).canBuyCredits;
  if (!canBuyCredits) {
    return null;
  }
  return (
    <div className="-mx-5 -mb-4 mt-4 flex items-center justify-between gap-3 border-t border-border px-5 py-[18px]">
      <p className="text-[13px] text-muted-foreground">
        {billing.autoRecharge.enabled
          ? t(($) => {
              return $.billing.usage.autoRechargeOn;
            })
          : ""}
      </p>
      <Button
        type="button"
        variant="default"
        size="sm"
        data-testid="credit-balance-buy-credits"
        onClick={() => {
          onBuyCredits();
        }}
      >
        {t(($) => {
          return $.billing.credits.title;
        })}
      </Button>
    </div>
  );
}

// ---------------------------------------------------------------------------
// Credit balance card
// ---------------------------------------------------------------------------

/** The org credit wallet, its additions, and the action that tops it up. */
export function CreditBalanceCard({
  onBuyCredits,
  onComparePlans,
}: {
  onBuyCredits: () => void;
  onComparePlans: () => void;
}) {
  const { t } = useTranslation();
  const billingLoadable = useLoadable(billingStatusAsync$);
  const billing =
    billingLoadable.state === "hasData" ? billingLoadable.data : null;
  const billingLoading = billingLoadable.state === "loading";

  return (
    <div className="overflow-hidden rounded-xl bg-card border border-surface-border">
      {billingLoading && !billing ? (
        <div className="px-5 py-4 space-y-2">
          <div className="h-4 w-48 rounded bg-muted/50 animate-pulse" />
          <div className="h-1.5 w-full rounded-full bg-muted/40 animate-pulse" />
        </div>
      ) : billing ? (
        <CreditBalanceChart
          billing={billing}
          onBuyCredits={onBuyCredits}
          onComparePlans={onComparePlans}
        />
      ) : (
        <div className="px-5 py-4">
          <p className="text-sm text-muted-foreground">
            {t(($) => {
              return $.billing.usage.unavailable;
            })}
          </p>
        </div>
      )}
    </div>
  );
}

// ---------------------------------------------------------------------------
// Sub-components
// ---------------------------------------------------------------------------

export function MemberUsageTable({
  members,
  memberMap,
}: {
  members: MemberUsage[];
  memberMap: Map<string, OrgMember>;
}) {
  const { t } = useTranslation();
  const numberFormat = useGet(numberFormat$);
  const maxCredits = Math.max(
    1,
    ...members.map((member) => {
      return member.creditsCharged;
    }),
  );

  return (
    <TooltipProvider delay={100}>
      <div className="overflow-hidden rounded-xl bg-card border border-surface-border">
        {/* Header */}
        <div className="grid grid-cols-[1fr_7rem] gap-x-4 items-center px-5 py-2.5 text-[13px] font-medium text-foreground">
          <span>
            {t(($) => {
              return $.billing.usage.member;
            })}
          </span>
          <span className="text-right">
            {t(($) => {
              return $.billing.usage.used;
            })}
          </span>
        </div>
        {members.map((member) => {
          const orgMember = memberMap.get(member.userId);
          const name = orgMember ? displayName(orgMember) : "";
          const label = name || member.email;
          const initial = label.charAt(0).toUpperCase();

          return (
            <div
              key={member.userId}
              data-testid={`member-usage-${member.userId}`}
            >
              <div className="h-0 border-t border-t-gray-400 mx-5" />
              <div className="flex items-center gap-3 px-5 py-3">
                <UserAvatar
                  imageUrl={orgMember?.imageUrl ?? ""}
                  initial={initial}
                  name={label}
                />
                <div className="min-w-0 flex-1">
                  <div className="grid grid-cols-[minmax(0,1fr)_7rem] items-center gap-x-4">
                    <div className="min-w-0">
                      {name ? (
                        <>
                          <p className="truncate text-sm font-medium text-foreground">
                            {name}
                          </p>
                          <p className="truncate text-[13px] text-muted-foreground">
                            {member.email}
                          </p>
                        </>
                      ) : (
                        <p className="truncate text-sm font-medium text-foreground">
                          {member.email}
                        </p>
                      )}
                    </div>
                    <span className="whitespace-nowrap text-right text-[13px] tabular-nums text-foreground">
                      {numberFormat.format(member.creditsCharged)}
                    </span>
                  </div>
                  <UsageBreakdownBar
                    credits={member.creditsCharged}
                    breakdown={member.breakdown}
                    max={maxCredits}
                    testIdPrefix={`member-usage-kind-${member.userId}`}
                  />
                </div>
              </div>
            </div>
          );
        })}
      </div>
    </TooltipProvider>
  );
}
