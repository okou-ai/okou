import { pricingManagement$ } from "../../../../signals/okou-page/settings/billing-pricing.ts";
import { PromotionControl } from "./subscription-purchase-confirm-dialog.tsx";
import { AppliedDiscountRows } from "./billing-discount-rows.tsx";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { billingEntryAttribution$ } from "../../../../signals/billing-attribution.ts";
import { featureSwitches$ } from "../../../../signals/external/feature-switch.ts";
import { computersEnabled$ } from "../../../../signals/computers.ts";
import { ArrowLeft, ArrowUpRight, CalendarDays, Check, X } from "lucide-react";
import {
  Button,
  buttonVariants,
  Dialog,
  DialogClose,
  DialogContent,
  DialogHeader,
  DialogTitle,
  Skeleton,
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  Tooltip,
  TooltipContent,
  TooltipProvider,
  TooltipTrigger,
  Badge,
  DialogBody,
  IconButton,
  cn,
} from "@okouai/ui";
import { hasPaidMemberUsagePack } from "@okouai/api-contracts/validators/billing";
import type {
  MemberUsagePack,
  UsagePackManagementResponse,
  UsagePackMigrationConfiguration,
  UsagePackMigrationStateResponse,
  UsagePackSubscriptionChangePreviewResponse,
} from "@okouai/api-contracts/contracts/billing";
import {
  useGet,
  useLastLoadable,
  useLastResolved,
  useLoadable,
  useLoadableState,
  useSet,
} from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import type { MouseEvent, ReactNode } from "react";
import { useTranslation } from "react-i18next";

import { i18n } from "../../../../i18n/index.ts";
import { publicSiteUrl } from "../../../../lib/public-site-url.ts";
import { currentUserInfo$ } from "../../../../signals/auth.ts";
import {
  monthDayYearFormat$,
  numberFormat$,
  usdFormat$,
  usdWholeFormat$,
} from "../../../../signals/locale-formatters.ts";
import { pageSignal$ } from "../../../../signals/page-signal.ts";
import { UserAvatar } from "../../../components/avatar.tsx";
import {
  closeUsagePackSubscriptionChangePreview$,
  confirmUsagePackSubscriptionChange$,
  planChangePromotionEditor$,
  previewUsagePackSubscriptionChange$,
  previewUsagePackMigration$,
  startUsagePackCheckout$,
  type BillingTier,
  billingStatusAsync$,
  memberUsagePackOptionsAsync$,
  usagePackCatalogResponse$,
  usagePackManagementAsync$,
} from "../../../../signals/okou-page/billing.ts";
import { confirmBillingMigration$ } from "../../../../signals/okou-page/settings/billing-plan-actions.ts";
import {
  orgMembers$,
  orgPendingInvitations$,
  type OrgMember,
} from "../../../../signals/external/org-members.ts";
import {
  managedUsagePackSelection,
  memberUsageSelections$,
  MINIMUM_USAGE_PACK_USD,
  selectedUsagePackPlan$,
  setMemberUsageSelection$,
  setMemberUsageSelections$,
  setSelectedUsagePackPlan$,
  usagePackSubscriptionChangePreview$,
  usagePackPricingPageRef$,
  closeUsagePackMigrationPreview$,
  usagePackMigrationPreview$,
  type MemberUsageSelection,
  type MemberUsagePackOption,
  type UsagePackMigrationPreviewState,
  type UsagePackPlanTier,
  type UsagePackUsd,
} from "../../../../signals/okou-page/settings/usage-pack-pricing-state.ts";
import { detach, Reason } from "../../../../signals/utils.ts";
import {
  planEnterpriseImg,
  planProImg,
  planTeamImg,
} from "../../platform-assets.ts";
import {
  parseUsagePackOption,
  usagePackOptionLabel,
  type UsagePackFormats,
} from "./usage-pack-options.ts";

interface UsagePackPlanDisplay {
  readonly slots: number | null;
  readonly tier: UsagePackPlanTier;
  readonly basePriceUsd: number | null;
  readonly image: string;
}

interface UsagePackPlan extends UsagePackPlanDisplay {
  readonly slots: number;
  readonly basePriceUsd: number;
}

function isResolvedUsagePackPlan(
  plan: UsagePackPlanDisplay,
): plan is UsagePackPlan {
  return plan.basePriceUsd !== null && plan.slots !== null;
}

function resolvedUsagePackPlan(
  plan: UsagePackPlanDisplay | undefined,
  catalogReady: boolean,
): UsagePackPlan | null {
  return plan && catalogReady && isResolvedUsagePackPlan(plan) ? plan : null;
}

function resolveUsagePackPlans(
  plans: readonly [UsagePackPlanDisplay, UsagePackPlanDisplay],
): readonly [UsagePackPlan, UsagePackPlan] | null {
  return isResolvedUsagePackPlan(plans[0]) && isResolvedUsagePackPlan(plans[1])
    ? [plans[0], plans[1]]
    : null;
}

interface MemberDisplay {
  readonly id: string;
  readonly email: string | undefined;
  readonly imageUrl: string | undefined;
  readonly isCurrent: boolean;
  readonly isPending: boolean;
  readonly name: string;
  readonly usagePackUsd?: UsagePackUsd;
}

interface MemberUsageDowngrade {
  readonly effectiveAt: string | null;
  readonly targetUsagePackUsd: MemberUsageSelection;
}

type PlanSelectionAction =
  | "convert"
  | "disabled"
  | "downgrade"
  | "manage"
  | "select"
  | "unavailable"
  | "upgrade";

function useUsagePackPlans(): readonly [
  UsagePackPlanDisplay,
  UsagePackPlanDisplay,
] {
  const billing = useLastResolved(billingStatusAsync$);
  const catalog = useLoadable(usagePackCatalogResponse$);
  return [
    {
      tier: "pro",
      slots: billing ? billing.proPlanConcurrencyLimit : null,
      basePriceUsd: 0,
      image: planProImg,
    },
    {
      tier: "team",
      slots: 10,
      basePriceUsd:
        catalog.state === "hasData" ? catalog.data.teamBasePriceUsd : null,
      image: planTeamImg,
    },
  ];
}

const USAGE_PACK_DOWNGRADE_NOTICE_CLASS =
  "border border-yellow-200/70 bg-yellow-50/70 text-yellow-800 dark:border-yellow-400/20 dark:bg-yellow-400/10 dark:text-yellow-200";

function usagePackPlan<T extends UsagePackPlanDisplay>(
  plans: readonly [T, T],
  tier: UsagePackPlanTier,
): T {
  return tier === "pro" ? plans[0] : plans[1];
}

function canCheckoutUsagePackPlan(
  checkoutAllowed: boolean,
  grantedPlanCheckoutAllowed: boolean,
  currentTier: BillingTier,
  targetTier: UsagePackPlanTier,
): boolean {
  if (!checkoutAllowed) {
    return false;
  }
  if (currentTier === targetTier) {
    return grantedPlanCheckoutAllowed;
  }
  return currentTier !== "team";
}

function usagePackPlanAction(
  checkoutAllowed: boolean,
  grantedPlanCheckoutAllowed: boolean,
  currentTier: BillingTier,
  managedTier: UsagePackPlanTier | null,
  targetTier: UsagePackPlanTier,
): PlanSelectionAction {
  if (managedTier === targetTier) {
    return "manage";
  }
  if (managedTier === "pro" && targetTier === "team") {
    return "upgrade";
  }
  if (managedTier === "team" && targetTier === "pro") {
    return "downgrade";
  }
  const canCheckout = canCheckoutUsagePackPlan(
    checkoutAllowed,
    grantedPlanCheckoutAllowed,
    currentTier,
    targetTier,
  );
  if (currentTier === targetTier && canCheckout) {
    return "manage";
  }
  return canCheckout ? "select" : "disabled";
}

function planName(tier: UsagePackPlanTier): string {
  return tier === "pro"
    ? i18n.t(($) => {
        return $.billing.plans.pro.name;
      })
    : i18n.t(($) => {
        return $.billing.plans.team.name;
      });
}

/* Both caps are printed. ORG_PLAN_ENTITLEMENT_TIER_VALUES gives Pro and Team
   exactly five differing fields, and audioDailyDurationSeconds is one of them,
   so a column that hid it would be dropping a fifth of what the upgrade buys. */
function planVoiceRequests(tier: UsagePackPlanTier): number {
  return tier === "pro" ? 300 : 500;
}

function planVoiceMinutes(tier: UsagePackPlanTier): number {
  return tier === "pro" ? 200 : 500;
}

function legacyPlanMonthlyCredits(tier: UsagePackPlanTier): number {
  return tier === "pro" ? 20_000 : 120_000;
}

function planDescription(tier: UsagePackPlanTier): string {
  return tier === "pro"
    ? i18n.t(($) => {
        return $.billing.plans.pro.description;
      })
    : i18n.t(($) => {
        return $.billing.plans.team.description;
      });
}

function usagePackCatalogItem(
  catalog: readonly MemberUsagePackOption[],
  usagePackUsd: MemberUsageSelection,
): MemberUsagePackOption {
  if (usagePackUsd === 0) {
    return {
      usagePackUsd: 0,
      priceUsd: 0,
      purchasedCredits: 0,
      bonusCredits: 0,
      totalCredits: 0,
    };
  }
  const item = catalog.find((candidate) => {
    return candidate.usagePackUsd === usagePackUsd;
  });
  if (!item) {
    throw new Error(`Usage pack catalog is missing $${usagePackUsd}`);
  }
  return item;
}

function defaultMemberUsagePack(
  isNewConfiguration: boolean,
): MemberUsageSelection {
  return isNewConfiguration ? MINIMUM_USAGE_PACK_USD : 0;
}

function memberUsageSelection(
  selections: Readonly<Record<string, MemberUsageSelection>>,
  memberId: string,
  defaultUsage: MemberUsageSelection = MINIMUM_USAGE_PACK_USD,
): MemberUsageSelection {
  return selections[memberId] ?? defaultUsage;
}

interface MemberUsageTotals {
  readonly bonusCredits: number;
  readonly totalCredits: number;
  readonly totalUsd: number;
}

function sumUsagePackTotals(
  usages: readonly MemberUsageSelection[],
  catalog: readonly MemberUsagePackOption[],
): MemberUsageTotals {
  return usages.reduce<MemberUsageTotals>(
    (totals, usage) => {
      const item = usagePackCatalogItem(catalog, usage);
      return {
        bonusCredits: totals.bonusCredits + item.bonusCredits,
        totalCredits: totals.totalCredits + item.totalCredits,
        totalUsd: totals.totalUsd + item.priceUsd,
      };
    },
    { bonusCredits: 0, totalCredits: 0, totalUsd: 0 },
  );
}

function memberUsageTotals(
  members: readonly MemberDisplay[],
  selections: Readonly<Record<string, MemberUsageSelection>>,
  catalog: readonly MemberUsagePackOption[],
  defaultUsage: MemberUsageSelection,
): MemberUsageTotals {
  return sumUsagePackTotals(
    members.map((member) => {
      return memberUsageSelection(selections, member.id, defaultUsage);
    }),
    catalog,
  );
}

function migrationConfigurationSelections(
  configuration: UsagePackMigrationConfiguration,
): Readonly<Record<string, MemberUsageSelection>> {
  return Object.fromEntries(
    configuration.memberUsagePacks.map((selection) => {
      return [selection.memberId, selection.usagePackUsd] as const;
    }),
  );
}

function migrationConfigurationChanged(
  configuration: UsagePackMigrationConfiguration,
  targetTier: UsagePackPlanTier,
  requested: readonly MemberUsagePack[],
): boolean {
  const paidRequested = requested.filter((selection) => {
    return selection.usagePackUsd !== 0;
  });
  if (
    configuration.tier !== targetTier ||
    configuration.memberUsagePacks.length !== paidRequested.length
  ) {
    return true;
  }
  const currentByMember = new Map(
    configuration.memberUsagePacks.map((selection) => {
      return [selection.memberId, selection.usagePackUsd] as const;
    }),
  );
  return paidRequested.some((selection) => {
    return currentByMember.get(selection.memberId) !== selection.usagePackUsd;
  });
}

function checkoutMemberUsagePacks(
  members: readonly MemberDisplay[],
  selections: Readonly<Record<string, MemberUsageSelection>>,
  defaultUsage: MemberUsageSelection,
): readonly MemberUsagePack[] {
  return members.map((member) => {
    return {
      memberId: member.id,
      usagePackUsd: memberUsageSelection(selections, member.id, defaultUsage),
    };
  });
}

function checkoutMemberUsagePackState(
  members: readonly MemberDisplay[] | undefined,
  selections: Readonly<Record<string, MemberUsageSelection>>,
  defaultUsage: MemberUsageSelection,
): {
  readonly hasPaidUsagePack: boolean;
  readonly memberUsagePacks: readonly MemberUsagePack[] | undefined;
} {
  if (!members) {
    return { hasPaidUsagePack: false, memberUsagePacks: undefined };
  }
  const memberUsagePacks = checkoutMemberUsagePacks(
    members,
    selections,
    defaultUsage,
  );
  return {
    hasPaidUsagePack: hasPaidMemberUsagePack(memberUsagePacks),
    memberUsagePacks,
  };
}

function memberName(member: OrgMember): string {
  const name = [member.firstName, member.lastName].filter(Boolean).join(" ");
  return name || member.email;
}

function MemberIdentity({ member }: { readonly member: MemberDisplay }) {
  return (
    <div className="flex min-w-0 items-center gap-3">
      <div className="hidden shrink-0 md:block">
        <UserAvatar
          imageUrl={member.imageUrl}
          initial={member.name.charAt(0).toUpperCase()}
          name={member.name}
        />
      </div>
      <span className="min-w-0 flex-1">
        <span className="flex items-center gap-2">
          <span className="truncate text-sm font-medium text-foreground">
            {member.name}
          </span>
          {member.isCurrent && (
            <Badge className="shrink-0 text-xs text-muted-foreground md:text-sm">
              {i18n.t(($) => {
                return $.settings.workspace.members.you;
              })}
            </Badge>
          )}
          {member.isPending && (
            <Badge className="shrink-0 text-xs text-muted-foreground md:text-sm">
              {i18n.t(($) => {
                return $.settings.workspace.members.pending;
              })}
            </Badge>
          )}
        </span>
        {member.email && member.email !== member.name && (
          <span className="mt-0.5 block truncate text-xs text-muted-foreground md:text-sm">
            {member.email}
          </span>
        )}
      </span>
    </div>
  );
}

/* Desktop ledger rows share three columns: who or what the line is,
   the control, and the money. The money column is wide enough for the total
   row's 24px figure at five digits -- it is the one number that has to fit,
   and a shared width is what keeps every amount on one right edge. Narrow
   screens share one text edge and one price edge, with descriptions,
   controls, and credit totals on full-width second lines. */
const LEDGER_ROW =
  "grid grid-cols-[minmax(0,1fr)_auto] items-baseline gap-x-3 gap-y-2 py-4 md:min-h-16 md:grid-cols-[minmax(0,1fr)_minmax(15rem,17rem)_9.5rem] md:items-center md:gap-3 md:py-2.5";
const LEDGER_RULE = "border-t border-[hsl(var(--gray-100))]";

function LedgerPrice({
  fractionDigits = 0,
  strong = false,
  value,
}: {
  readonly fractionDigits?: 0 | 2;
  readonly strong?: boolean;
  readonly value: number;
}) {
  const usdFormat = useGet(usdFormat$);
  const usdWholeFormat = useGet(usdWholeFormat$);
  return (
    <span
      className={
        strong
          ? "whitespace-nowrap text-right text-xl font-medium tracking-tight tabular-nums text-foreground md:text-2xl"
          : "whitespace-nowrap text-right text-sm font-medium tabular-nums text-foreground"
      }
    >
      {(fractionDigits === 0 ? usdWholeFormat : usdFormat).format(value)}
      <span className="text-sm font-normal tracking-normal text-muted-foreground">
        {i18n.t(($) => {
          return $.billing.plans.perMonth;
        })}
      </span>
    </span>
  );
}

function usagePackCreditsLabel(
  item: MemberUsagePackOption,
  formats: UsagePackFormats,
): string {
  if (item.usagePackUsd === 0) {
    return usagePackOptionLabel(item, formats);
  }
  const discount = Math.round((item.bonusCredits / item.totalCredits) * 100);
  const credits = formats.number.format(item.totalCredits);
  return discount > 0
    ? i18n.t(
        ($) => {
          return $.billing.plans.usagePacks.packCreditsDiscount;
        },
        { credits, discount },
      )
    : i18n.t(
        ($) => {
          return $.billing.plans.usagePacks.packCredits;
        },
        { credits },
      );
}

function LedgerPlanRow({ plan }: { readonly plan: UsagePackPlan }) {
  return (
    <div className={LEDGER_ROW}>
      <div className="contents md:col-span-2 md:flex md:min-w-0 md:items-center md:gap-3">
        <span className="hidden size-10 shrink-0 items-center justify-center md:flex">
          <img
            src={plan.image}
            alt=""
            loading="lazy"
            className="h-10 w-10 max-w-none object-contain"
          />
        </span>
        <span className="contents md:block md:min-w-0">
          <span className="col-start-1 row-start-1 block min-w-0 truncate text-sm font-medium leading-5 text-foreground">
            {i18n.t(
              ($) => {
                return $.billing.plans.namedPlan;
              },
              { plan: planName(plan.tier) },
            )}
          </span>
          <span className="col-span-2 row-start-2 block min-w-0 text-[13px] leading-5 text-muted-foreground md:truncate">
            {i18n.t(($) => {
              return $.billing.plans.usagePacks.memberExclusive;
            })}
          </span>
        </span>
      </div>
      <div className="col-start-2 row-start-1 text-right md:col-auto md:row-auto">
        <LedgerPrice value={plan.basePriceUsd} />
      </div>
    </div>
  );
}

function LedgerTotalRow({
  bonusCredits,
  comparisonRows,
  credits,
  totalUsd,
}: {
  readonly bonusCredits: number;
  readonly comparisonRows?: readonly SubscriptionComparisonRow[];
  readonly credits: number;
  readonly totalUsd: number;
}) {
  const numberFormat = useGet(numberFormat$);
  return (
    <div className={`${LEDGER_ROW} border-t border-border py-4 md:py-4`}>
      <span className="min-w-0 text-sm font-medium text-foreground">
        {i18n.t(($) => {
          return $.billing.plans.usagePacks.monthlyTotal;
        })}
      </span>
      <span className="col-span-2 row-start-2 min-w-0 text-[13px] leading-5 text-muted-foreground md:col-span-1 md:row-auto md:truncate md:px-3 md:text-sm md:text-foreground">
        {bonusCredits > 0
          ? i18n.t(
              ($) => {
                return $.billing.plans.usagePacks.totalCreditsWithBonus;
              },
              {
                bonus: numberFormat.format(bonusCredits),
                credits: numberFormat.format(credits),
              },
            )
          : i18n.t(
              ($) => {
                return $.billing.plans.usagePacks.packCredits;
              },
              { credits: numberFormat.format(credits) },
            )}
      </span>
      <div className="col-start-2 row-start-1 text-right md:col-auto md:row-auto">
        {comparisonRows ? (
          <ManagedSubscriptionComparisonTooltip
            rows={comparisonRows}
            totalUsd={totalUsd}
          />
        ) : (
          <LedgerPrice strong value={totalUsd} />
        )}
      </div>
    </div>
  );
}

function MemberUsageRow({
  catalog,
  disabled = false,
  downgrade,
  member,
  onSelect,
  selection,
}: {
  readonly catalog: readonly MemberUsagePackOption[];
  readonly disabled?: boolean;
  readonly downgrade: MemberUsageDowngrade | null;
  readonly member: MemberDisplay;
  readonly onSelect: (selection: MemberUsageSelection) => void;
  readonly selection: MemberUsageSelection;
}) {
  const dateFormat = useGet(monthDayYearFormat$);
  const numberFormat = useGet(numberFormat$);
  const usdWholeFormat = useGet(usdWholeFormat$);
  const labelFormats = { number: numberFormat, usdWhole: usdWholeFormat };
  const downgradePackage = downgrade
    ? downgrade.targetUsagePackUsd === 0
      ? i18n.t(($) => {
          return $.billing.plans.usagePacks.noPackage;
        })
      : usdWholeFormat.format(downgrade.targetUsagePackUsd)
    : null;
  const downgradeSummary =
    downgrade && downgradePackage
      ? downgrade.effectiveAt
        ? i18n.t(
            ($) => {
              return $.billing.plans.usagePacks.management.downgradesToDate;
            },
            {
              package: downgradePackage,
              date: dateFormat.format(new Date(downgrade.effectiveAt)),
            },
          )
        : i18n.t(
            ($) => {
              return $.billing.plans.usagePacks.management.downgradesToPeriod;
            },
            { package: downgradePackage },
          )
      : null;
  return (
    <div className={LEDGER_ROW}>
      <MemberIdentity member={member} />
      <div className="col-span-2 row-start-2 min-w-0 md:col-span-1 md:row-auto">
        <Select
          disabled={disabled}
          value={String(selection)}
          onValueChange={(value, details) => {
            if (value === null) {
              details.cancel();
              return;
            }
            onSelect(parseUsagePackOption(value, catalog));
          }}
        >
          <SelectTrigger
            className="h-9 w-full text-sm"
            aria-label={i18n.t(
              ($) => {
                return $.billing.plans.usagePacks.selectUsage;
              },
              { name: member.name },
            )}
          >
            {/* The price lives in its own column, so the trigger only carries
                what the package buys. */}
            <span className="min-w-0 flex-1 truncate text-left">
              {usagePackCreditsLabel(
                usagePackCatalogItem(catalog, selection),
                labelFormats,
              )}
            </span>
          </SelectTrigger>
          <SelectContent className="w-max max-w-[calc(100vw-2rem)]">
            {catalog.map((pack) => {
              return (
                <SelectItem
                  key={pack.usagePackUsd}
                  value={String(pack.usagePackUsd)}
                  className="whitespace-nowrap"
                >
                  {usagePackOptionLabel(pack, labelFormats)}
                </SelectItem>
              );
            })}
          </SelectContent>
        </Select>
        {downgradeSummary && (
          <p className="mt-1 truncate text-sm font-medium text-yellow-700 dark:text-yellow-300">
            {downgradeSummary}
          </p>
        )}
      </div>
      <div className="col-start-2 row-start-1 text-right md:col-auto md:row-auto">
        <LedgerPrice
          value={usagePackCatalogItem(catalog, selection).priceUsd}
        />
      </div>
    </div>
  );
}

function memberUsageDowngrade(
  allocation: UsagePackManagementResponse["allocations"][number] | undefined,
  selection: MemberUsageSelection,
  subscriptionPeriodEnd: string | null,
): MemberUsageDowngrade | null {
  if (!allocation) {
    return null;
  }
  const periodEnd = allocation.currentPeriodEnd ?? subscriptionPeriodEnd;
  const pending = allocation.pendingChange;
  if (
    (pending?.kind === "downgrade" || pending?.kind === "removal") &&
    pending.status !== "previewed" &&
    selection === (pending.targetUsagePackUsd ?? 0)
  ) {
    return {
      effectiveAt: pending.effectiveAt ?? periodEnd,
      targetUsagePackUsd: pending.targetUsagePackUsd ?? 0,
    };
  }
  return selection < allocation.usagePackUsd
    ? { effectiveAt: periodEnd, targetUsagePackUsd: selection }
    : null;
}

function MemberLedgerSkeleton({
  plan,
  rows = 1,
}: {
  readonly plan?: UsagePackPlan;
  readonly rows?: number;
}) {
  return (
    <div role="status" aria-busy="true">
      {plan ? (
        <LedgerPlanRow plan={plan} />
      ) : (
        <Skeleton className="my-3 h-10 w-full" />
      )}
      {Array.from({ length: Math.max(1, rows) }, (_, index) => {
        return (
          <div key={index} className={`${LEDGER_ROW} ${LEDGER_RULE}`}>
            <div className="flex items-center gap-3">
              <Skeleton className="size-9 rounded-full" />
              <Skeleton className="h-4 w-28" />
            </div>
            <Skeleton className="col-span-2 row-start-2 h-10 md:col-span-1 md:row-auto" />
            <Skeleton className="h-5 w-16 justify-self-end" />
          </div>
        );
      })}
      <div className={`${LEDGER_ROW} border-t border-border`}>
        <Skeleton className="h-4 w-24" />
        <Skeleton className="col-span-2 row-start-2 h-4 w-32 md:col-span-1 md:row-auto" />
        <Skeleton className="h-7 w-20 justify-self-end" />
      </div>
    </div>
  );
}

function MemberUsageConfiguration({
  catalog,
  comparisonRows,
  defaultUsage,
  management,
  members,
  pendingMembers = [],
  plan,
  totals,
}: {
  readonly catalog: readonly MemberUsagePackOption[];
  readonly comparisonRows?: readonly SubscriptionComparisonRow[];
  readonly defaultUsage: MemberUsageSelection;
  readonly management: UsagePackManagementResponse | null;
  readonly members: readonly MemberDisplay[] | undefined;
  readonly pendingMembers?: readonly MemberDisplay[];
  readonly plan: UsagePackPlan;
  readonly totals: MemberUsageTotals;
}) {
  const selections = useGet(memberUsageSelections$);
  const setSelection = useSet(setMemberUsageSelection$);

  if (!members) {
    return (
      <MemberLedgerSkeleton plan={plan} rows={management?.allocations.length} />
    );
  }
  const allocationByMember = new Map(
    management?.allocations.map((allocation) => {
      return [allocation.memberId, allocation] as const;
    }),
  );
  const displayedMembers = [...members, ...pendingMembers];

  return (
    <section
      role="group"
      aria-label={i18n.t(($) => {
        return $.billing.plans.usagePacks.memberUsage;
      })}
      className="flex flex-col"
    >
      <LedgerPlanRow plan={plan} />

      {displayedMembers.map((member) => {
        const pendingUsagePack =
          management !== null && member.isPending
            ? (member.usagePackUsd ?? null)
            : null;
        const selection =
          pendingUsagePack ??
          memberUsageSelection(selections, member.id, defaultUsage);
        const downgrade = memberUsageDowngrade(
          allocationByMember.get(member.id),
          selection,
          management?.currentPeriodEnd ?? null,
        );
        return (
          <div key={member.id} className={LEDGER_RULE}>
            <MemberUsageRow
              catalog={catalog}
              disabled={pendingUsagePack !== null}
              downgrade={downgrade}
              member={member}
              selection={selection}
              onSelect={(usage) => {
                if (usage !== selection) {
                  setSelection({ memberId: member.id, usage });
                }
              }}
            />
          </div>
        );
      })}

      <LedgerTotalRow
        bonusCredits={totals.bonusCredits}
        comparisonRows={comparisonRows}
        credits={totals.totalCredits}
        totalUsd={plan.basePriceUsd + totals.totalUsd}
      />
    </section>
  );
}

// Illustrative task budgets, rounded conservatively from usage estimates.
// Use purchased credits only; package bonuses do not inflate the examples.
const ESTIMATED_CREDITS_PER_EVERYDAY_TASK = 100;
const ESTIMATED_CREDITS_PER_RESEARCH_TASK = 250;

/* One price, expressed as a floor. A workspace pays the plan plus at least one
   paid package, and paid packages run from $20 to $200. The figure carries the
   credits the lowest package buys; the line under it shows the package range. */
// Reserve two lines for the capacity summary in the shared desktop price row.
const PLAN_PRICE_CLASS =
  "-mx-6 mt-4 flex flex-col sm:min-h-[134px] border-y border-[hsl(var(--gray-200))] bg-[hsl(var(--gray-0))] px-6 py-4";

function PlanPrice({
  tier,
  basePriceUsd,
  catalog,
}: {
  readonly tier: UsagePackPlanTier;
  readonly basePriceUsd: number;
  readonly catalog: readonly MemberUsagePackOption[];
}) {
  const paidPackages = catalog.filter((item) => {
    return item.usagePackUsd !== 0;
  });
  const packagePrices = paidPackages.map((item) => {
    return item.priceUsd;
  });
  const lowestPackageUsd = Math.min(...packagePrices);
  const highestPackageUsd = Math.max(...packagePrices);
  const lowestPackage = paidPackages.find((item) => {
    return item.priceUsd === lowestPackageUsd;
  });
  if (!lowestPackage) {
    throw new Error("Usage pack catalog has no paid packages");
  }
  const usdWholeFormat = useGet(usdWholeFormat$);
  const numberFormat = useGet(numberFormat$);
  return (
    <div className={PLAN_PRICE_CLASS}>
      <p className="text-2xl font-medium leading-tight tabular-nums text-foreground">
        <span className="text-sm font-normal text-muted-foreground">
          {i18n.t(($) => {
            return $.billing.plans.usagePacks.priceFrom;
          })}{" "}
        </span>
        {usdWholeFormat.format(basePriceUsd + lowestPackageUsd)}
        <span className="text-sm font-normal text-muted-foreground">
          {i18n.t(($) => {
            return $.billing.plans.perMonth;
          })}
          {` · ${i18n.t(
            ($) => {
              return $.billing.plans.usagePacks.packCredits;
            },
            { credits: numberFormat.format(lowestPackage.totalCredits) },
          )}`}
        </span>
      </p>
      {tier === "pro" && (
        <p className="mt-2 text-xs leading-snug text-muted-foreground">
          {i18n.t(
            ($) => {
              return $.billing.plans.usagePacks.taskEstimate;
            },
            {
              everyday: numberFormat.format(
                Math.floor(
                  lowestPackage.purchasedCredits /
                    ESTIMATED_CREDITS_PER_EVERYDAY_TASK,
                ),
              ),
              research: numberFormat.format(
                Math.floor(
                  lowestPackage.purchasedCredits /
                    ESTIMATED_CREDITS_PER_RESEARCH_TASK,
                ),
              ),
            },
          )}
        </p>
      )}
      {tier === "team" && (
        <p className="mt-2 text-xs leading-snug text-muted-foreground">
          {i18n.t(
            ($) => {
              return $.billing.plans.usagePacks.teamCapacitySummary;
            },
            { plan: planName("pro") },
          )}
        </p>
      )}
      <p className="mt-auto pt-2 text-sm leading-snug text-muted-foreground">
        {i18n.t(
          ($) => {
            return $.billing.plans.usagePacks.memberPackageRange;
          },
          {
            highest: usdWholeFormat.format(highestPackageUsd),
            lowest: usdWholeFormat.format(lowestPackageUsd),
          },
        )}
      </p>
    </div>
  );
}

/* Team also highlights inherited collaboration capabilities. Its label avoids
   presenting shared workflows, member management, or permissions as exclusive. */
function planHighlights(
  computers: boolean,
  plan: UsagePackPlanDisplay,
  numberFormat: Intl.NumberFormat,
): readonly (string | null)[] {
  const slots = plan.slots === null ? null : numberFormat.format(plan.slots);
  const { tier } = plan;
  if (tier === "team") {
    const addComputers = i18n.t(($) => {
      return computers
        ? $.computers.increase
        : $.billing.plans.highlights.addOnConcurrency;
    });
    const teamComputers =
      slots === null
        ? null
        : `${i18n.t(
            ($) => {
              return computers
                ? $.computers.plan
                : $.billing.plans.highlights.teamCloudComputers;
            },
            { slots },
          )} · ${addComputers}`;
    return [
      teamComputers,
      i18n.t(($) => {
        return $.billing.plans.highlights.sharedWorkflows;
      }),
      i18n.t(($) => {
        return $.billing.plans.highlights.memberManagement;
      }),
      i18n.t(($) => {
        return $.billing.plans.highlights.supportPriority;
      }),
    ];
  }
  return [
    slots === null
      ? null
      : i18n.t(
          ($) => {
            return computers
              ? $.computers.plan
              : $.billing.plans.highlights.cloudComputers;
          },
          { slots },
        ),
    i18n.t(($) => {
      return $.billing.plans.highlights.create;
    }),
    i18n.t(($) => {
      return $.billing.plans.highlights.templates;
    }),
    i18n.t(($) => {
      return $.billing.plans.highlights.research;
    }),
    i18n.t(($) => {
      return $.billing.plans.highlights.exports;
    }),
    i18n.t(($) => {
      return $.billing.plans.highlights.projectContext;
    }),
    i18n.t(($) => {
      return $.billing.plans.highlights.connectedAutomations;
    }),
    i18n.t(($) => {
      return $.billing.plans.highlights.browserAndComputer;
    }),
  ];
}

function teamVoiceDetails(numberFormat: Intl.NumberFormat): string {
  return i18n.t(
    ($) => {
      return $.billing.plans.highlights.voiceInput;
    },
    {
      minutes: numberFormat.format(planVoiceMinutes("team")),
      requests: numberFormat.format(planVoiceRequests("team")),
    },
  );
}

function planHighlightsLabel(tier: UsagePackPlanTier): string {
  return tier === "team"
    ? i18n.t(
        ($) => {
          return $.billing.plans.highlights.everythingInBuiltForTeams;
        },
        { plan: planName("pro") },
      )
    : i18n.t(($) => {
        return $.billing.plans.highlights.advancedTools;
      });
}

const PRO_CONNECTED_COMPUTER_LIMIT = 5;
const TEAM_CONNECTED_COMPUTER_LIMIT = 100;

function PlanHighlights({
  plan,
  entryPoint,
}: {
  readonly plan: UsagePackPlanDisplay;
  readonly entryPoint: string | undefined;
}) {
  const switches = useLoadable(featureSwitches$);
  const computers = useLastResolved(computersEnabled$) === true;
  const numberFormat = useGet(numberFormat$);
  const { tier } = plan;
  const baseHighlights = planHighlights(computers, plan, numberFormat);
  const connectedComputers = i18n.t(
    ($) => {
      return $.billing.plans.highlights.connectedComputers;
    },
    {
      limit: numberFormat.format(
        tier === "team"
          ? TEAM_CONNECTED_COMPUTER_LIMIT
          : PRO_CONNECTED_COMPUTER_LIMIT,
      ),
    },
  );
  let highlights: readonly (string | null)[];
  if (tier === "team") {
    const fullAuditLogs = i18n.t(($) => {
      return $.billing.plans.highlights.fullAuditLogs;
    });
    const verificationTitle = i18n.t(($) => {
      return $.settings.workspace.security.title;
    });
    const securityControl =
      switches.state === "hasData" &&
      switches.data[FeatureSwitchKey.ComputerAccessLimit]
        ? `${verificationTitle} · ${i18n.t(($) => {
            return $.settings.workspace.security.computerLimit;
          })}`
        : verificationTitle;
    const teamTail = [
      teamVoiceDetails(numberFormat),
      i18n.t(($) => {
        return $.billing.plans.highlights.teamCompliance;
      }),
    ];
    if (entryPoint === "workspace_security") {
      highlights = [
        securityControl,
        ...baseHighlights,
        fullAuditLogs,
        connectedComputers,
        ...teamTail,
      ];
    } else if (entryPoint === "audit_upgrade") {
      highlights = [
        fullAuditLogs,
        ...baseHighlights,
        connectedComputers,
        securityControl,
        ...teamTail,
      ];
    } else if (entryPoint === "computer_limit") {
      highlights = [
        connectedComputers,
        ...baseHighlights,
        fullAuditLogs,
        securityControl,
        ...teamTail,
      ];
    } else {
      highlights = [
        ...baseHighlights,
        fullAuditLogs,
        connectedComputers,
        securityControl,
        ...teamTail,
      ];
    }
  } else {
    highlights =
      entryPoint === "computer_limit"
        ? [connectedComputers, ...baseHighlights]
        : [...baseHighlights, connectedComputers];
  }
  return (
    <div className="mt-5">
      <p className="text-xs font-medium text-muted-foreground">
        {planHighlightsLabel(tier)}
      </p>
      <ul className="mt-3 flex flex-col gap-2">
        {highlights.map((item) => {
          return (
            <li
              key={item ?? "pending-slots"}
              className="flex items-start gap-2.5 text-sm leading-snug text-muted-foreground"
            >
              <Check
                size={15}
                aria-hidden
                className="mt-px shrink-0 text-muted-foreground"
              />
              {item === null ? (
                <Skeleton className="mt-0.5 h-4 w-40" />
              ) : (
                <span className="min-w-0">{item}</span>
              )}
            </li>
          );
        })}
      </ul>
    </div>
  );
}

function PlanSelectionCard({
  action,
  catalog,
  enterpriseLayout = false,
  hasDivider,
  primary,
  entryPoint,
  onAction,
  plan,
}: {
  readonly action: PlanSelectionAction | "loading";
  readonly catalog: readonly MemberUsagePackOption[] | null;
  readonly enterpriseLayout?: boolean;
  readonly hasDivider: boolean;
  readonly primary: boolean;
  readonly entryPoint: string | undefined;
  readonly onAction: () => void;
  readonly plan: UsagePackPlanDisplay;
}) {
  const name = planName(plan.tier);
  const actionLabel =
    action === "unavailable"
      ? i18n.t(($) => {
          return $.billing.common.unavailable;
        })
      : action === "convert"
        ? i18n.t(($) => {
            return $.billing.plans.usagePacks.migration.convertPlan;
          })
        : action === "manage"
          ? i18n.t(($) => {
              return $.billing.common.manage;
            })
          : action === "upgrade"
            ? i18n.t(($) => {
                return $.billing.plans.upgrade;
              })
            : action === "downgrade"
              ? i18n.t(($) => {
                  return $.billing.plans.downgrade;
                })
              : i18n.t(
                  ($) => {
                    return $.billing.plans.usagePacks.selectPlan;
                  },
                  { plan: name },
                );
  return (
    <article
      aria-label={i18n.t(
        ($) => {
          return $.billing.plans.namedPlan;
        },
        { plan: name },
      )}
      className={cn(
        "flex flex-col p-6",
        enterpriseLayout
          ? "lg:row-span-5 lg:grid lg:grid-rows-subgrid"
          : "sm:row-span-5 sm:grid sm:grid-rows-subgrid",
        hasDivider &&
          (enterpriseLayout
            ? "border-t border-[hsl(var(--gray-200))] lg:border-l lg:border-t-0"
            : "border-t border-[hsl(var(--gray-200))] sm:border-l sm:border-t-0"),
      )}
    >
      <div className="flex items-center gap-2.5">
        <img
          src={plan.image}
          alt=""
          loading="lazy"
          className="h-9 w-9 shrink-0 object-contain"
        />
        <h3 className="text-2xl font-medium leading-tight text-foreground">
          {name}
        </h3>
      </div>
      <p className="mt-2 min-h-[21px] text-sm leading-normal text-muted-foreground">
        {planDescription(plan.tier)}
      </p>

      {catalog && plan.basePriceUsd !== null ? (
        <PlanPrice
          tier={plan.tier}
          basePriceUsd={plan.basePriceUsd}
          catalog={catalog}
        />
      ) : (
        <div className={PLAN_PRICE_CLASS}>
          <Skeleton className="h-[30px] w-2/3" />
          <Skeleton className="my-2 h-4 w-full" />
          <Skeleton className="mt-auto h-5 w-3/4" />
        </div>
      )}

      <PlanHighlights plan={plan} entryPoint={entryPoint} />

      {/* The action closes the column, under everything it buys. */}
      <div className="mt-auto pt-6">
        {action === "loading" ? (
          <Skeleton className="h-10 w-full" />
        ) : (
          <Button
            type="button"
            variant={primary ? "default" : "outline"}
            className="h-10 w-full text-sm font-medium"
            disabled={action === "disabled" || action === "unavailable"}
            onClick={onAction}
          >
            {actionLabel}
          </Button>
        )}
      </div>
    </article>
  );
}

/* The dialog header pairs back with close, so it draws both at the same 36px
   box and 20px glyph. */
function PricingBackButton({ onBack }: { readonly onBack: () => void }) {
  const { t } = useTranslation();
  return (
    <TooltipProvider delay={200}>
      <Tooltip>
        <TooltipTrigger
          render={
            <Button
              type="button"
              onClick={onBack}
              variant="quiet"
              size="icon"
              iconSize="lg"
              className="-ml-2 md:ml-0"
              aria-label={t(($) => {
                return $.billing.common.back;
              })}
            >
              <ArrowLeft size={20} />
            </Button>
          }
        />
        <TooltipContent side="bottom">
          <p className="text-sm">
            {t(($) => {
              return $.billing.common.back;
            })}
          </p>
        </TooltipContent>
      </Tooltip>
    </TooltipProvider>
  );
}

/* A checkout hands off to Stripe after the packages are configured, so it ends
   at step 2. Changing an existing subscription has one more step: the charges
   this change makes today have to be reviewed before they are confirmed. */
type PricingStep = 1 | 2 | 3;
type PricingStepTotal = 2 | 3;

function PricingStepIndicator({
  current,
  total,
}: {
  readonly current: PricingStep;
  readonly total: PricingStepTotal;
}) {
  return (
    <span className="shrink-0 text-sm text-muted-foreground">
      {i18n.t(
        ($) => {
          return $.billing.plans.usagePacks.stepOfTotal;
        },
        { current, total },
      )}
    </span>
  );
}

function pricingStepTitle(step: PricingStep): string {
  if (step === 1) {
    return i18n.t(($) => {
      return $.billing.plans.usagePacks.choosePlan;
    });
  }
  if (step === 2) {
    return i18n.t(($) => {
      return $.billing.plans.usagePacks.configurePackages;
    });
  }
  return i18n.t(($) => {
    return $.billing.plans.usagePacks.management.reviewTitle;
  });
}

/* The pricing steps are their own modal rather than a page inside Settings:
   picking a plan is a decision the workspace makes in one sitting, and a
   dialog keeps the billing overview it is decided against in place behind it.
   Each step fits its content at the same width. The shared dialog owns any
   scrolling needed in a short viewport; the plan columns never scroll under
   a pinned footer. Mobile titles sit below the navigation and step counter.
   The review stays a step rather than a separate dialog so it does not bury
   the billing overview and the packages it is reviewing.

   The dialog is mounted only while the flow is open, so the plan catalog and
   the subscription it loads stay owned by the flow rather than by every visit
   to the billing tab. */
export function BillingPricingDialog({
  children,
  onClose,
  onOpenChangeComplete,
  open,
}: {
  readonly children: ReactNode;
  readonly onClose: () => void;
  readonly onOpenChangeComplete?: (open: boolean) => void;
  readonly open: boolean;
}) {
  const features = useLastResolved(featureSwitches$);
  const enterpriseEnabled =
    features?.[FeatureSwitchKey.EnterprisePlanCard] === true;
  return (
    <Dialog
      open={open}
      onOpenChange={(next) => {
        if (!next) {
          onClose();
        }
      }}
      onOpenChangeComplete={onOpenChangeComplete}
    >
      <DialogContent
        aria-describedby={undefined}
        showCloseButton={false}
        maxWidth={enterpriseEnabled ? 1120 : 860}
        contentClassName="flex flex-col gap-0 overflow-hidden p-0"
      >
        {children}
      </DialogContent>
    </Dialog>
  );
}

export function PricingStepContent({
  children,
  flush = false,
  onBack,
  step,
  title,
  total,
}: {
  readonly children: ReactNode;
  readonly flush?: boolean;
  readonly onBack?: () => void;
} & (
  | {
      readonly step: PricingStep;
      readonly total: PricingStepTotal | null;
      readonly title?: string;
    }
  | {
      readonly step?: undefined;
      readonly total?: undefined;
      readonly title: string;
    }
)) {
  const { t } = useTranslation();
  return (
    <>
      {/* Mobile titles share the ledger's inset; navigation gets its own row. */}
      <DialogHeader className="grid shrink-0 grid-cols-[auto_minmax(0,1fr)_auto] items-center gap-x-3 gap-y-2 border-b border-[hsl(var(--gray-200))] px-5 py-3 text-left md:h-14 md:flex md:flex-row md:gap-3 md:py-0 md:pl-6 md:pr-4">
        {onBack && <PricingBackButton onBack={onBack} />}
        <DialogTitle
          className={cn(
            "min-w-0 text-base font-medium leading-snug md:flex-1 md:leading-none",
            step !== undefined
              ? "col-span-3 row-start-2"
              : onBack
                ? "col-start-2 row-start-1"
                : "col-span-2 row-start-1",
          )}
        >
          {title ?? (step !== undefined && pricingStepTitle(step))}
        </DialogTitle>
        {step !== undefined && (
          <div className={cn("min-w-0", !onBack && "col-span-2")}>
            {total === null ? (
              <Skeleton className="h-5 w-20" />
            ) : (
              <PricingStepIndicator current={step} total={total} />
            )}
          </div>
        )}
        <DialogClose
          render={
            <IconButton
              className="col-start-3 row-start-1 -mr-2 shrink-0 justify-self-end text-muted-foreground hover:text-foreground md:-ml-1 md:mr-0"
              aria-label={t(($) => {
                return $.settings.shared.close;
              })}
            />
          }
        >
          <X size={20} />
        </DialogClose>
      </DialogHeader>
      {/* No bottom inset: a step's action bar sits on the frame's edge. */}
      <DialogBody
        scrollable={false}
        className={cn(
          "flex flex-none flex-col",
          !flush && "px-5 pt-5",
          step === 2 && "min-h-96 pt-0 md:pt-5",
        )}
      >
        {children}
      </DialogBody>
    </>
  );
}

function StepActionBar({
  buttonLabel,
  disabled,
  error,
  notice,
  onAction,
  requirement,
}: {
  readonly buttonLabel: string;
  readonly disabled: boolean;
  readonly error?: string | null;
  readonly notice?: ReactNode;
  readonly onAction: (event: MouseEvent<HTMLButtonElement>) => void;
  readonly requirement?: string | null;
}) {
  return (
    <div className={notice ? STEP_ACTION_BAR_WITH_NOTICE : STEP_ACTION_BAR}>
      {notice}
      {requirement && (
        <p className="text-sm text-muted-foreground">{requirement}</p>
      )}
      {error && <p className="text-sm text-destructive">{error}</p>}
      <Button
        type="button"
        className="h-10 w-full text-sm font-medium"
        disabled={disabled}
        onClick={onAction}
      >
        {buttonLabel}
      </Button>
    </div>
  );
}

function CheckoutOrderSummary({
  configuresGrantedPlan,
  defaultUsage,
  members,
  plan,
  selections,
}: {
  readonly configuresGrantedPlan: boolean;
  readonly defaultUsage: MemberUsageSelection;
  readonly members: readonly MemberDisplay[] | undefined;
  readonly plan: UsagePackPlan;
  readonly selections: Readonly<Record<string, MemberUsageSelection>>;
}) {
  const pageSignal = useGet(pageSignal$);
  const [checkoutLoadable, checkout] = useLoadableSet(startUsagePackCheckout$);
  const checkoutLoading = checkoutLoadable.state === "loading";
  const checkoutError =
    checkoutLoadable.state === "hasError"
      ? String(checkoutLoadable.error)
      : null;
  const { hasPaidUsagePack, memberUsagePacks } = checkoutMemberUsagePackState(
    members,
    selections,
    defaultUsage,
  );
  const buttonLabel = checkoutLoading
    ? i18n.t(($) => {
        return $.billing.common.redirecting;
      })
    : configuresGrantedPlan
      ? i18n.t(($) => {
          return $.billing.plans.usagePacks.configurePackages;
        })
      : i18n.t(
          ($) => {
            return $.billing.plans.upgradeTo;
          },
          { plan: planName(plan.tier) },
        );

  return (
    <section
      aria-label={i18n.t(($) => {
        return $.billing.plans.usagePacks.orderSummary;
      })}
    >
      <StepActionBar
        buttonLabel={buttonLabel}
        disabled={!members || !hasPaidUsagePack || checkoutLoading}
        error={checkoutError}
        requirement={
          members && !hasPaidUsagePack
            ? i18n.t(($) => {
                return $.billing.plans.usagePacks.paidPackageRequired;
              })
            : null
        }
        onAction={(event) => {
          if (!memberUsagePacks || !hasPaidUsagePack) {
            return;
          }
          detach(
            checkout(
              { tier: plan.tier, memberUsagePacks },
              event.metaKey || event.ctrlKey,
              pageSignal,
            ),
            Reason.DomCallback,
          );
        }}
      />
    </section>
  );
}

function EnterprisePlanCard() {
  const { t, i18n } = useTranslation();
  const name = t(($) => {
    return $.billing.plans.enterprise.name;
  });
  const highlights = [
    t(($) => {
      return $.billing.plans.enterprise.highlights.customScale;
    }),
    t(($) => {
      return $.billing.plans.enterprise.highlights.ssoRbacMfa;
    }),
    t(($) => {
      return $.billing.plans.enterprise.highlights.granularAccessControl;
    }),
    t(($) => {
      return $.billing.plans.enterprise.highlights.auditLogsZdr;
    }),
    t(($) => {
      return $.billing.plans.enterprise.highlights.privateHosting;
    }),
    t(($) => {
      return $.billing.plans.enterprise.highlights.frontierModelManagement;
    }),
    t(($) => {
      return $.billing.plans.enterprise.highlights.bringOwnLlm;
    }),
    t(($) => {
      return $.billing.plans.enterprise.highlights.dedicatedSupport;
    }),
    t(($) => {
      return $.billing.plans.enterprise.compliance;
    }),
  ];
  return (
    <article
      aria-label={t(
        ($) => {
          return $.billing.plans.namedPlan;
        },
        { plan: name },
      )}
      className="flex flex-col border-t border-[hsl(var(--gray-200))] p-6 lg:row-span-5 lg:grid lg:grid-rows-subgrid lg:border-l lg:border-t-0"
    >
      <div className="flex items-center gap-2.5">
        <img
          src={planEnterpriseImg}
          alt=""
          loading="lazy"
          className="h-9 w-9 shrink-0 object-contain"
        />
        <h3 className="text-2xl font-medium leading-tight text-foreground">
          {name}
        </h3>
      </div>
      <p className="mt-2 min-h-[21px] text-sm leading-normal text-muted-foreground">
        {t(($) => {
          return $.billing.plans.enterprise.description;
        })}
      </p>

      <div className={PLAN_PRICE_CLASS}>
        <p className="text-2xl font-medium leading-tight text-foreground">
          {t(($) => {
            return $.billing.plans.enterprise.price;
          })}
        </p>
        <p className="mt-2 text-xs leading-snug text-muted-foreground">
          {t(($) => {
            return $.billing.plans.enterprise.priceSummary;
          })}
        </p>
        <p className="mt-auto pt-2 text-sm leading-snug text-muted-foreground">
          {t(($) => {
            return $.billing.plans.enterprise.billingSummary;
          })}
        </p>
      </div>

      <div className="mt-5">
        <p className="text-xs font-medium text-muted-foreground">
          {t(
            ($) => {
              return $.billing.plans.enterprise.everythingInTeam;
            },
            { plan: planName("team") },
          )}
        </p>
        <ul className="mt-3 flex flex-col gap-2">
          {highlights.map((item) => {
            return (
              <li
                key={item}
                className="flex items-start gap-2.5 text-sm leading-snug text-muted-foreground"
              >
                <Check
                  size={15}
                  aria-hidden
                  className="mt-px shrink-0 text-muted-foreground"
                />
                <span className="min-w-0">{item}</span>
              </li>
            );
          })}
        </ul>
      </div>

      <div className="mt-auto pt-6">
        <a
          href={publicSiteUrl(
            i18n.resolvedLanguage ?? i18n.language,
            "support",
          )}
          target="_blank"
          rel="noopener noreferrer"
          className={cn(
            buttonVariants({ variant: "outline" }),
            "h-10 w-full text-sm font-medium",
          )}
        >
          {t(($) => {
            return $.billing.plans.enterprise.contactSales;
          })}
          <ArrowUpRight aria-hidden className="size-4" />
        </a>
      </div>
    </article>
  );
}

function PlanSelectionStep({
  catalog,
  currentTier,
  onAction,
  resolveAction,
  showEnterprise = false,
}: {
  readonly showEnterprise?: boolean;
  readonly catalog: readonly MemberUsagePackOption[] | null;
  readonly currentTier?: BillingTier;
  readonly onAction?: (
    plan: UsagePackPlanTier,
    action: PlanSelectionAction,
  ) => void;
  readonly resolveAction?: (
    targetTier: UsagePackPlanTier,
  ) => PlanSelectionAction;
}) {
  const entryPoint = useGet(billingEntryAttribution$)?.entry_point;
  const highlightTeam =
    entryPoint === "workspace_security" ||
    entryPoint === "audit_upgrade" ||
    (entryPoint === "computer_limit" && currentTier === "pro");
  const [pro, team] = useUsagePackPlans();
  const plans = [pro, team];
  const features = useLastResolved(featureSwitches$);
  const enterpriseVisible =
    showEnterprise && features?.[FeatureSwitchKey.EnterprisePlanCard] === true;
  return (
    /* No panel border inside the dialog frame -- the only rule between the
       plans is the hairline each following column carries, and it runs the full
       height of the body so the frame reads as columns, not nested cards.
       Shared rows align the price bands and benefits without placeholder copy. */
    <div className="flex flex-col" aria-busy={!catalog || !resolveAction}>
      <div
        className={cn(
          "grid grid-cols-1",
          enterpriseVisible ? "lg:grid-cols-3" : "sm:grid-cols-2",
        )}
      >
        {plans.map((plan, index) => {
          const action =
            catalog &&
            resolveAction &&
            onAction &&
            isResolvedUsagePackPlan(plan)
              ? resolveAction(plan.tier)
              : "loading";
          return (
            <PlanSelectionCard
              key={plan.tier}
              action={action}
              catalog={catalog}
              enterpriseLayout={enterpriseVisible}
              hasDivider={index > 0}
              primary={
                highlightTeam ? plan.tier === "team" : plan.tier === "pro"
              }
              entryPoint={entryPoint}
              plan={plan}
              onAction={() => {
                if (action !== "loading") {
                  onAction?.(plan.tier, action);
                }
              }}
            />
          );
        })}
        {enterpriseVisible && <EnterprisePlanCard />}
      </div>
      <p className="shrink-0 border-t border-[hsl(var(--gray-200))] bg-[hsl(var(--gray-0))] px-6 py-5 text-sm leading-snug text-muted-foreground">
        {i18n.t(($) => {
          return $.billing.plans.usagePacks.packagePerMemberNote;
        })}
      </p>
    </div>
  );
}

function useUsagePackMembers(): readonly MemberDisplay[] | undefined {
  const userLoadable = useLastLoadable(currentUserInfo$);
  const membersLoadable = useLastLoadable(orgMembers$);
  const pendingInvitationsLoadable = useLastLoadable(orgPendingInvitations$);
  const user = userLoadable.state === "hasData" ? userLoadable.data : undefined;
  const orgMembers =
    membersLoadable.state === "hasData" ? membersLoadable.data : undefined;
  const pendingInvitations =
    pendingInvitationsLoadable.state === "hasData"
      ? pendingInvitationsLoadable.data
      : undefined;
  if (!user || !orgMembers || !pendingInvitations) {
    return undefined;
  }
  return [
    {
      id: user.id,
      email: user.primaryEmailAddress?.emailAddress,
      imageUrl: user.imageUrl,
      isCurrent: true,
      isPending: false,
      name:
        user.fullName ??
        user.primaryEmailAddress?.emailAddress ??
        i18n.t(($) => {
          return $.billing.plans.usagePacks.currentMember;
        }),
    },
    ...orgMembers
      .filter((member) => {
        return member.userId !== user.id;
      })
      .map((member): MemberDisplay => {
        return {
          id: member.userId,
          email: member.email,
          imageUrl: member.imageUrl,
          isCurrent: false,
          isPending: false,
          name: memberName(member),
        };
      }),
    ...pendingInvitations.map((invitation): MemberDisplay => {
      return {
        id: invitation.id,
        email: invitation.email,
        imageUrl: undefined,
        isCurrent: false,
        isPending: true,
        name: invitation.email,
        ...(invitation.usagePackUsd === undefined
          ? {}
          : { usagePackUsd: invitation.usagePackUsd }),
      };
    }),
  ];
}

/* A review dialog is too narrow for the page ledger's control column, so its
   rows keep only the two rails that matter on a confirmation screen: what the
   line is, and the money. Every amount ends on the same right edge.

   Exactly three type levels, so a reader can tell a heading from a row without
   reading it: block name at 12px medium muted, row label at 14px medium ink,
   qualifier at 11px muted on its own line. A qualifier never shares the label's
   line -- one middot cannot mean "expires", "includes" and "consists of" at
   once. Rule weight carries the structure: gray-200 opens a block, gray-100
   separates rows inside it. */
const REVIEW_ROW = "grid grid-cols-[minmax(0,1fr)_auto] items-center gap-3";
const REVIEW_HAIRLINE = "border-t border-[hsl(var(--gray-100))]";
const REVIEW_RULE = "border-t border-border";

/* A step's notice and action stay together on the frame's foot instead of
   scrolling away with the body they belong to: a long member list must never
   put the decision out of reach or leave its consequence detached above it.
   The bar spans the full frame width, so it cancels the body's inset and
   restores it inside, and its gap keeps the notice-to-button spacing stable.
   A notice already provides its own visual boundary, so only a bare action bar
   needs the rule that separates it from the scrolling content. */
const STEP_ACTION_BAR_BASE =
  "sticky bottom-0 -mx-5 mt-auto flex flex-col gap-3 bg-card px-5 py-4";
const STEP_ACTION_BAR = `${STEP_ACTION_BAR_BASE} ${REVIEW_RULE}`;
const STEP_ACTION_BAR_WITH_NOTICE = STEP_ACTION_BAR_BASE;

function ReviewSectionLabel({ label }: { readonly label: string }) {
  return (
    <p className="pb-0.5 pt-1 text-xs font-medium text-muted-foreground">
      {label}
    </p>
  );
}

function ReviewRowLabel({
  label,
  meta,
}: {
  readonly label: string;
  readonly meta?: string;
}) {
  return (
    <span className="min-w-0">
      <span className="block text-sm font-medium text-foreground">{label}</span>
      {meta !== undefined && (
        <span className="mt-0.5 block text-[11px] text-muted-foreground">
          {meta}
        </span>
      )}
    </span>
  );
}

function ReviewRow({
  amount,
  label,
  meta,
  rule = "hairline",
  strong = false,
}: {
  readonly amount: string;
  readonly label: string;
  readonly meta?: string;
  readonly rule?: "hairline" | "strong";
  readonly strong?: boolean;
}) {
  return (
    <div
      className={`${REVIEW_ROW} ${strong ? "py-3.5" : "py-2.5"} ${
        rule === "strong" ? REVIEW_RULE : REVIEW_HAIRLINE
      }`}
    >
      <ReviewRowLabel label={label} {...(meta === undefined ? {} : { meta })} />
      <span
        className={
          strong
            ? "text-right text-3xl font-light tracking-tight tabular-nums text-foreground"
            : "text-right text-sm font-medium tabular-nums text-foreground"
        }
      >
        {amount}
      </span>
    </div>
  );
}

/* The one line the workspace is agreeing to pay every month. It carries the
   same weight as the page ledger's total so the two screens read as one. */
function ReviewTotalRow({
  editing,
  fractionDigits,
  value,
}: {
  readonly editing?: boolean;
  readonly fractionDigits: 0 | 2;
  readonly value: number;
}) {
  return (
    <div className={`${REVIEW_ROW} py-4 ${REVIEW_RULE}`}>
      <ReviewRowLabel
        label={i18n.t(($) => {
          return $.billing.plans.usagePacks.monthlyTotal;
        })}
      />
      {editing ? (
        <span className="text-right text-3xl">—</span>
      ) : (
        <LedgerPrice strong fractionDigits={fractionDigits} value={value} />
      )}
    </div>
  );
}

function ManagedSubscriptionSummaryDetails({
  confirming,
  change,
  editing,
  concurrencySubtotalCents,
  subtotalCents,
  appliedDiscounts,
  monthlyTotalCents,
  plan,
  totals,
}: {
  readonly confirming?: boolean;
  readonly change?: UsagePackSubscriptionChangePreviewResponse;
  readonly editing?: boolean;
  readonly appliedDiscounts?: UsagePackSubscriptionChangePreviewResponse["appliedDiscounts"];
  readonly subtotalCents?: number;
  readonly concurrencySubtotalCents?: number;
  readonly monthlyTotalCents?: number;
  readonly plan: UsagePackPlan;
  readonly totals: MemberUsageTotals;
}) {
  const usdFormat = useGet(usdFormat$);
  const dateFormat = useGet(monthDayYearFormat$);
  const computers = useLastResolved(computersEnabled$) === true;
  const monthlyTotalUsd =
    monthlyTotalCents === undefined
      ? plan.basePriceUsd + totals.totalUsd
      : monthlyTotalCents / 100;
  const concurrentSlots = plan.slots;
  const numberFormat = useGet(numberFormat$);
  const usdWholeFormat = useGet(usdWholeFormat$);
  return (
    <div>
      <ReviewSectionLabel
        label={
          change?.nextBillingDate
            ? i18n.t(
                ($) => {
                  return $.billing.plans.renews;
                },
                { date: dateFormat.format(new Date(change.nextBillingDate)) },
              )
            : i18n.t(($) => {
                return $.billing.plans.usagePacks.management.everyMonth;
              })
        }
      />
      <ReviewRow
        rule="strong"
        label={i18n.t(
          ($) => {
            return $.billing.plans.namedPlan;
          },
          { plan: planName(plan.tier) },
        )}
        meta={i18n.t(
          ($) => {
            return computers
              ? $.computers.quantity
              : $.billing.concurrency.concurrentRun;
          },
          {
            count: concurrentSlots,
            value: numberFormat.format(concurrentSlots),
          },
        )}
        amount={usdWholeFormat.format(plan.basePriceUsd)}
      />
      <ReviewRow
        label={i18n.t(($) => {
          return $.billing.plans.usagePacks.memberPackages;
        })}
        amount={usdWholeFormat.format(totals.totalUsd)}
      />
      {concurrencySubtotalCents !== undefined && (
        <ReviewRow
          label={i18n.t(($) => {
            return $.billing.plans.usagePacks.concurrentSlots;
          })}
          amount={usdFormat.format(concurrencySubtotalCents / 100)}
        />
      )}
      <ReviewRow
        label={i18n.t(($) => {
          return $.billing.plans.usagePacks.credits;
        })}
        {...(totals.bonusCredits > 0
          ? {
              meta: i18n.t(
                ($) => {
                  return $.billing.plans.usagePacks.bonusIncluded;
                },
                { credits: numberFormat.format(totals.bonusCredits) },
              ),
            }
          : {})}
        amount={numberFormat.format(totals.totalCredits)}
      />
      {change?.promotionCodesEnabled && (
        <fieldset
          disabled={confirming}
          className={
            editing ? "text-sm" : "border-t border-border py-2 text-sm"
          }
        >
          <PromotionControl target="planChange" preview={change} />
        </fieldset>
      )}
      <AppliedDiscountRows
        discounts={appliedDiscounts}
        subtotalCents={subtotalCents}
        totalCents={monthlyTotalCents}
      />
      <ReviewTotalRow
        editing={editing}
        fractionDigits={Number.isInteger(monthlyTotalUsd) ? 0 : 2}
        value={monthlyTotalUsd}
      />
    </div>
  );
}

interface SubscriptionComparisonRow {
  readonly label: string;
  readonly current: ReactNode;
  readonly next: ReactNode;
}

function buildSubscriptionComparisonRows({
  computers,
  currentBonusCredits,
  currentMemberPackagesUsd,
  currentMonthlyTotalUsd,
  currentPlanLabel,
  currentPurchasedCredits,
  currentSlots,
  formats,
  nextMonthlyTotalUsd,
  nextPlanLabel,
  nextSlots,
  nextTotals,
}: {
  readonly computers: boolean;
  readonly currentBonusCredits: number;
  readonly currentMemberPackagesUsd: number;
  readonly currentMonthlyTotalUsd: number;
  readonly currentPlanLabel: ReactNode;
  readonly currentPurchasedCredits: number;
  readonly currentSlots: number;
  readonly formats: UsagePackFormats;
  readonly nextMonthlyTotalUsd: number;
  readonly nextPlanLabel: ReactNode;
  readonly nextSlots: number;
  readonly nextTotals: MemberUsageTotals;
}): readonly SubscriptionComparisonRow[] {
  return [
    {
      label: i18n.t(($) => {
        return $.billing.plans.usagePacks.planStep;
      }),
      current: currentPlanLabel,
      next: nextPlanLabel,
    },
    {
      label: i18n.t(($) => {
        return $.billing.plans.usagePacks.memberPackages;
      }),
      current: formats.usdWhole.format(currentMemberPackagesUsd),
      next: formats.usdWhole.format(nextTotals.totalUsd),
    },
    {
      label: i18n.t(($) => {
        return computers
          ? $.computers.limit
          : $.billing.plans.usagePacks.concurrentSlots;
      }),
      current: formats.number.format(currentSlots),
      next: formats.number.format(nextSlots),
    },
    {
      label: i18n.t(($) => {
        return $.billing.plans.usagePacks.purchasedCredits;
      }),
      current: formats.number.format(currentPurchasedCredits),
      next: formats.number.format(
        nextTotals.totalCredits - nextTotals.bonusCredits,
      ),
    },
    {
      label: i18n.t(($) => {
        return $.billing.plans.usagePacks.bonusCredits;
      }),
      current: formats.number.format(currentBonusCredits),
      next: formats.number.format(nextTotals.bonusCredits),
    },
    {
      label: i18n.t(($) => {
        return $.billing.plans.usagePacks.monthlyTotal;
      }),
      current: i18n.t(
        ($) => {
          return $.billing.plans.pricePerMonth;
        },
        { price: formats.usdWhole.format(currentMonthlyTotalUsd) },
      ),
      next: i18n.t(
        ($) => {
          return $.billing.plans.pricePerMonth;
        },
        { price: formats.usdWhole.format(nextMonthlyTotalUsd) },
      ),
    },
  ];
}

function managedSubscriptionComparisonRows({
  computers,
  currentPlan,
  currentTotals,
  formats,
  plan,
  totals,
}: {
  readonly computers: boolean;
  readonly currentPlan: UsagePackPlan;
  readonly currentTotals: MemberUsageTotals;
  readonly formats: UsagePackFormats;
  readonly plan: UsagePackPlan;
  readonly totals: MemberUsageTotals;
}): readonly SubscriptionComparisonRow[] {
  return buildSubscriptionComparisonRows({
    computers,
    currentBonusCredits: currentTotals.bonusCredits,
    currentMemberPackagesUsd: currentTotals.totalUsd,
    currentMonthlyTotalUsd: currentPlan.basePriceUsd + currentTotals.totalUsd,
    currentPlanLabel: `${planName(currentPlan.tier)} · ${formats.usdWhole.format(currentPlan.basePriceUsd)}`,
    currentPurchasedCredits:
      currentTotals.totalCredits - currentTotals.bonusCredits,
    currentSlots: currentPlan.slots,
    formats,
    nextMonthlyTotalUsd: plan.basePriceUsd + totals.totalUsd,
    nextPlanLabel: `${planName(plan.tier)} · ${formats.usdWhole.format(plan.basePriceUsd)}`,
    nextSlots: plan.slots,
    nextTotals: totals,
  });
}

function ManagedSubscriptionComparisonTooltip({
  rows,
  totalUsd,
}: {
  readonly rows: readonly SubscriptionComparisonRow[];
  readonly totalUsd: number;
}) {
  const usdWholeFormat = useGet(usdWholeFormat$);
  const comparisonTitle = i18n.t(($) => {
    return $.billing.plans.usagePacks.management.comparisonTitle;
  });
  const totalLabel = i18n.t(
    ($) => {
      return $.billing.plans.pricePerMonth;
    },
    { price: usdWholeFormat.format(totalUsd) },
  );
  return (
    <TooltipProvider delay={200}>
      <Tooltip>
        <TooltipTrigger
          type="button"
          aria-label={`${comparisonTitle}: ${totalLabel}`}
          className="justify-self-end cursor-help appearance-none rounded-sm border-0 bg-transparent p-0 underline decoration-dotted decoration-foreground/40 decoration-[1px] underline-offset-4 transition-colors hover:decoration-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring focus-visible:ring-offset-2"
        >
          <LedgerPrice strong value={totalUsd} />
        </TooltipTrigger>
        <TooltipContent
          role="tooltip"
          align="end"
          collisionPadding={16}
          side="bottom"
          sideOffset={8}
          className="w-[27.5rem] max-w-[calc(100vw-2rem)] rounded-[12px] border border-[hsl(var(--gray-400))] p-4 text-left font-normal bg-popover! text-popover-foreground! shadow-[0_2px_12px_hsl(30_6%_45%/0.05),0_0_0_0.5px_hsl(30_6%_45%/0.025)]"
        >
          <p className="text-sm font-medium text-foreground">
            {comparisonTitle}
          </p>
          <p className="mt-0.5 text-[13px] leading-5 text-muted-foreground">
            {i18n.t(($) => {
              return $.billing.plans.usagePacks.management
                .comparisonDescription;
            })}
          </p>
          <SubscriptionComparisonTable rows={rows} />
        </TooltipContent>
      </Tooltip>
    </TooltipProvider>
  );
}

function SubscriptionComparisonTable({
  rows,
}: {
  readonly rows: readonly SubscriptionComparisonRow[];
}) {
  return (
    <div className="mt-3">
      <table
        aria-label={i18n.t(($) => {
          return $.billing.plans.usagePacks.management.comparison;
        })}
        className="w-full table-fixed text-[13px]"
      >
        <colgroup>
          <col className="w-[48%]" />
          <col className="w-[26%]" />
          <col className="w-[26%]" />
        </colgroup>
        <thead className="text-[13px] font-normal leading-5 text-muted-foreground">
          <tr>
            <th scope="col" className="pb-1 text-left" />
            <th scope="col" className="pb-1 text-right">
              {i18n.t(($) => {
                return $.billing.plans.usagePacks.management.current;
              })}
            </th>
            <th scope="col" className="pb-1 text-right">
              {i18n.t(($) => {
                return $.billing.plans.usagePacks.management.new;
              })}
            </th>
          </tr>
        </thead>
        <tbody>
          {rows.map((row, index) => {
            const monthlyTotal = index === rows.length - 1;
            const cellClass = monthlyTotal
              ? "bg-gray-50 py-2 font-medium text-foreground"
              : "py-1.5 text-muted-foreground";
            return (
              <tr key={row.label}>
                <th
                  scope="row"
                  className={`${monthlyTotal ? "rounded-l-md " : "font-normal "}${cellClass} text-left`}
                >
                  {row.label}
                </th>
                <td className={`${cellClass} text-right tabular-nums`}>
                  {row.current}
                </td>
                <td
                  className={`${monthlyTotal ? "rounded-r-md " : ""}${cellClass} text-right tabular-nums`}
                >
                  {row.next}
                </td>
              </tr>
            );
          })}
        </tbody>
      </table>
    </div>
  );
}

function ScheduledBillingChangeNotice({
  className = "",
  description,
  title,
}: {
  readonly className?: string;
  readonly description: ReactNode;
  readonly title: string;
}) {
  return (
    <div
      role="status"
      aria-label={title}
      className={`flex items-center gap-3 rounded-xl p-3 ${USAGE_PACK_DOWNGRADE_NOTICE_CLASS} ${className}`}
    >
      <span className="flex size-9 shrink-0 items-center justify-center rounded-lg bg-yellow-100/80 text-yellow-700 dark:bg-yellow-400/15 dark:text-yellow-300">
        <CalendarDays aria-hidden="true" className="size-4" />
      </span>
      <div className="min-w-0">
        <p className="text-sm font-semibold text-yellow-900 dark:text-yellow-100">
          {title}
        </p>
        <div className="mt-0.5 text-sm leading-snug text-yellow-800 dark:text-yellow-200">
          {description}
        </div>
      </div>
    </div>
  );
}

function SubscriptionChangeNotice({
  className = "mt-3",
  description,
  effectiveAt,
}: {
  readonly className?: string;
  readonly description: string;
  readonly effectiveAt: string;
}) {
  const dateFormat = useGet(monthDayYearFormat$);
  return (
    <ScheduledBillingChangeNotice
      className={className}
      title={i18n.t(($) => {
        return $.billing.plans.usagePacks.migration.convertPlan;
      })}
      description={
        <>
          <span>{description}</span>{" "}
          <span className="font-medium">
            {i18n.t(
              ($) => {
                return $.billing.plans.usagePacks.management.scheduledFor;
              },
              { date: dateFormat.format(new Date(effectiveAt)) },
            )}
          </span>
        </>
      }
    />
  );
}

function UsagePackDowngradeNotice({
  className = "",
  effectiveAt,
  scheduled = false,
}: {
  readonly className?: string;
  readonly effectiveAt: string;
  readonly scheduled?: boolean;
}) {
  const dateFormat = useGet(monthDayYearFormat$);
  const title = scheduled
    ? i18n.t(($) => {
        return $.billing.plans.usagePacks.management.scheduledDowngradeTitle;
      })
    : i18n.t(($) => {
        return $.billing.plans.downgrade;
      });
  return (
    <ScheduledBillingChangeNotice
      className={className}
      title={title}
      description={i18n.t(
        ($) => {
          return $.billing.plans.usagePacks.management
            .scheduledDowngradeDescription;
        },
        { date: dateFormat.format(new Date(effectiveAt)) },
      )}
    />
  );
}

interface UsagePackPaymentPreview {
  readonly appliedDiscounts?: UsagePackSubscriptionChangePreviewResponse["appliedDiscounts"];
  readonly immediateAmountCents: number;
  readonly immediateCreditGrant?: {
    readonly purchasedCredits: number;
    readonly bonusCredits: number;
    readonly totalCredits: number;
    readonly expiresAt?: string;
  };
}

/* What confirming does right now: the charge, and the credits it buys. The
   recurring subscription is a separate, separately named block below, so the
   two large numerals answer two questions instead of competing. */
function UsagePackChangeCharges({
  preview,
  editing = false,
  showZero = false,
}: {
  readonly editing?: boolean;
  readonly showZero?: boolean;
  readonly preview: UsagePackPaymentPreview;
}) {
  const dateFormat = useGet(monthDayYearFormat$);
  const numberFormat = useGet(numberFormat$);
  const usdFormat = useGet(usdFormat$);
  const grant =
    preview.immediateCreditGrant &&
    preview.immediateCreditGrant.totalCredits > 0
      ? preview.immediateCreditGrant
      : null;
  const hasImmediateAmount =
    showZero ||
    preview.immediateAmountCents > 0 ||
    !!preview.appliedDiscounts?.length;
  if (!hasImmediateAmount && !grant) {
    return null;
  }
  return (
    <div>
      <ReviewSectionLabel
        label={i18n.t(($) => {
          return $.billing.plans.usagePacks.management.today;
        })}
      />
      {hasImmediateAmount && (
        <ReviewRow
          strong
          rule="strong"
          label={i18n.t(($) => {
            return $.billing.plans.usagePacks.management.immediateAmount;
          })}
          meta={i18n.t(($) => {
            return $.billing.plans.usagePacks.management.immediateAmountNote;
          })}
          amount={
            editing ? "—" : usdFormat.format(preview.immediateAmountCents / 100)
          }
        />
      )}
      {grant && (
        <ReviewRow
          rule={hasImmediateAmount ? "hairline" : "strong"}
          label={i18n.t(($) => {
            return $.billing.plans.usagePacks.management.immediateCredits;
          })}
          {...(grant.expiresAt === undefined
            ? {}
            : {
                meta: i18n.t(
                  ($) => {
                    return $.billing.usage.expires;
                  },
                  { date: dateFormat.format(new Date(grant.expiresAt)) },
                ),
              })}
          amount={`+${numberFormat.format(grant.totalCredits)}`}
        />
      )}
    </div>
  );
}

function useUsagePackDataReady(): boolean {
  const managementState = useLoadableState(usagePackManagementAsync$);
  const membersState = useLoadableState(orgMembers$);
  const invitationsState = useLoadableState(orgPendingInvitations$);
  return (
    managementState === "hasData" &&
    membersState === "hasData" &&
    invitationsState === "hasData"
  );
}

/* The last step of a subscription change. It repeats the monthly ledger the
   configuration step already showed and adds what the change costs today, so
   it reads as that step's conclusion rather than a separate decision. The
   frame's back arrow discards the preview, which is what this screen's Cancel
   button used to do, and the confirm keeps the configuration step's place and
   shape at the foot of the dialog. */
function PackageReviewStep({
  dataReady,
  plan,
  preview,
  totals,
}: {
  readonly dataReady: boolean;
  readonly plan: UsagePackPlan;
  readonly preview: UsagePackSubscriptionChangePreviewResponse;
  readonly totals: MemberUsageTotals;
}) {
  const editing = !!useGet(planChangePromotionEditor$);
  const pageSignal = useGet(pageSignal$);
  const [confirmationLoadable, confirmChange] = useLoadableSet(
    confirmUsagePackSubscriptionChange$,
  );
  const confirming = confirmationLoadable.state === "loading";
  const error =
    confirmationLoadable.state === "hasError"
      ? i18n.t(($) => {
          return $.billing.plans.usagePacks.planChangeError;
        })
      : null;

  return (
    <div className="flex flex-1 flex-col gap-5">
      <p className="text-[13px] text-muted-foreground">
        {editing || preview.immediateAmountCents === 0
          ? i18n.t(($) => {
              return $.billing.concurrency.reviewDescription;
            })
          : i18n.t(($) => {
              return $.billing.plans.usagePacks.management.reviewDescription;
            })}
      </p>
      <UsagePackChangeCharges
        preview={preview}
        editing={editing}
        showZero={!!preview.promotionCodesEnabled}
      />
      <ManagedSubscriptionSummaryDetails
        change={preview}
        confirming={confirming}
        editing={editing}
        plan={plan}
        totals={totals}
        monthlyTotalCents={preview.nextRecurringAmountCents}
        appliedDiscounts={preview.appliedDiscounts}
        concurrencySubtotalCents={preview.concurrencySubtotalCents}
        subtotalCents={preview.subtotalCents}
      />
      <StepActionBar
        buttonLabel={
          confirming
            ? i18n.t(($) => {
                return $.billing.common.updating;
              })
            : i18n.t(($) => {
                return $.billing.common.confirm;
              })
        }
        disabled={confirming || editing || !dataReady}
        error={error}
        onAction={() => {
          detach(confirmChange(pageSignal), Reason.DomCallback);
        }}
      />
    </div>
  );
}

interface ManagedSubscriptionAnalysis {
  readonly allocations: readonly UsagePackManagementResponse["allocations"][number][];
  readonly hasConfigurationChange: boolean;
  readonly hasDowngrade: boolean;
  readonly hasPendingChange: boolean;
  readonly hasScheduledDowngrade: boolean;
  readonly restoresScheduledDowngrade: boolean;
}

function analyzeManagedSubscription(
  management: UsagePackManagementResponse,
  members: readonly MemberDisplay[] | undefined,
  plan: UsagePackPlan,
  selections: Readonly<Record<string, MemberUsageSelection>>,
): ManagedSubscriptionAnalysis {
  const memberIds = members
    ? new Set(
        members.map((member) => {
          return member.id;
        }),
      )
    : null;
  const allocations = memberIds
    ? management.allocations.filter((allocation) => {
        return memberIds.has(allocation.memberId);
      })
    : management.allocations;
  const allocationByMember = new Map(
    allocations.map((allocation) => {
      return [allocation.memberId, allocation] as const;
    }),
  );
  const membersMatch =
    members !== undefined &&
    memberIds !== null &&
    memberIds.size === members.length &&
    management.allocations.every((allocation) => {
      return (
        memberIds.has(allocation.memberId) ||
        (allocation.pendingChange?.kind === "removal" &&
          allocation.pendingChange.status !== "previewed")
      );
    });
  const pendingChanges = allocations.flatMap((allocation) => {
    return allocation.pendingChange ? [allocation.pendingChange] : [];
  });
  const hasPendingChange = pendingChanges.some((change) => {
    return change.status !== "previewed";
  });
  const hasScheduledDowngrade =
    pendingChanges.length > 0 &&
    pendingChanges.every((change) => {
      return (
        (change.kind === "downgrade" || change.kind === "removal") &&
        change.status === "scheduled"
      );
    });
  const hasConfigurationChange =
    members !== undefined &&
    (management.tier !== plan.tier ||
      !membersMatch ||
      members.some((member) => {
        const allocation = allocationByMember.get(member.id);
        return (
          memberUsageSelection(selections, member.id, 0) !==
          (allocation ? managedUsagePackSelection(allocation) : 0)
        );
      }));
  const restoresScheduledDowngrade =
    members !== undefined &&
    membersMatch &&
    management.tier === plan.tier &&
    hasScheduledDowngrade &&
    members.every((member) => {
      return (
        memberUsageSelection(selections, member.id, 0) ===
        (allocationByMember.get(member.id)?.usagePackUsd ?? 0)
      );
    });
  const hasDowngrade =
    (management.tier === "team" && plan.tier === "pro") ||
    allocations.some((allocation) => {
      return (
        memberUsageSelection(selections, allocation.memberId) <
        allocation.usagePackUsd
      );
    });
  return {
    allocations,
    hasConfigurationChange,
    hasDowngrade,
    hasPendingChange,
    hasScheduledDowngrade,
    restoresScheduledDowngrade,
  };
}

function renderManagedDowngradeNotice({
  hasDowngrade,
  hasSubscriptionAction,
  periodEnd,
  scheduledDowngradeEffectiveAt,
}: {
  readonly hasDowngrade: boolean;
  readonly hasSubscriptionAction: boolean;
  readonly periodEnd: string | null;
  readonly scheduledDowngradeEffectiveAt: string | null;
}) {
  if (scheduledDowngradeEffectiveAt) {
    return (
      <UsagePackDowngradeNotice
        effectiveAt={scheduledDowngradeEffectiveAt}
        scheduled
      />
    );
  }
  if (!hasDowngrade || !periodEnd) {
    return null;
  }
  return (
    <UsagePackDowngradeNotice
      className={hasSubscriptionAction ? "" : "mb-5 mt-3"}
      effectiveAt={periodEnd}
    />
  );
}

function ManagedSubscriptionOrderSummary({
  analysis,
  dataReady,
  defaultUsage,
  management,
  members,
  plan,
  selections,
}: {
  readonly analysis: ManagedSubscriptionAnalysis;
  readonly dataReady: boolean;
  readonly defaultUsage: MemberUsageSelection;
  readonly management: UsagePackManagementResponse;
  readonly members: readonly MemberDisplay[] | undefined;
  readonly plan: UsagePackPlan;
  readonly selections: Readonly<Record<string, MemberUsageSelection>>;
}) {
  const pageSignal = useGet(pageSignal$);
  const [previewLoadable, previewChange] = useLoadableSet(
    previewUsagePackSubscriptionChange$,
  );
  const previewing = previewLoadable.state === "loading";
  const error =
    previewLoadable.state === "hasError"
      ? i18n.t(($) => {
          return $.billing.plans.usagePacks.planChangeError;
        })
      : null;
  const {
    hasConfigurationChange,
    hasDowngrade,
    hasPendingChange,
    hasScheduledDowngrade,
    restoresScheduledDowngrade,
  } = analysis;
  const pendingNonDowngrade = hasPendingChange && !hasScheduledDowngrade;
  const hasSubscriptionAction =
    (hasConfigurationChange || restoresScheduledDowngrade) &&
    !pendingNonDowngrade;
  const { hasPaidUsagePack, memberUsagePacks } = checkoutMemberUsagePackState(
    members,
    selections,
    defaultUsage,
  );
  const scheduledDowngradeEffectiveAt =
    hasScheduledDowngrade && !hasConfigurationChange
      ? management.currentPeriodEnd
      : null;
  const downgradeNotice = renderManagedDowngradeNotice({
    hasDowngrade,
    hasSubscriptionAction,
    periodEnd: management.currentPeriodEnd,
    scheduledDowngradeEffectiveAt,
  });
  const buttonLabel = previewing
    ? i18n.t(($) => {
        return $.billing.common.updating;
      })
    : restoresScheduledDowngrade
      ? i18n.t(($) => {
          return $.billing.common.restore;
        })
      : i18n.t(($) => {
          return $.billing.common.confirm;
        });

  return (
    <section
      aria-label={i18n.t(($) => {
        return $.billing.plans.usagePacks.orderSummary;
      })}
      className={scheduledDowngradeEffectiveAt ? "pb-5" : undefined}
    >
      {!hasSubscriptionAction && downgradeNotice}
      {pendingNonDowngrade && (
        <p className="mt-3 text-sm text-muted-foreground">
          {i18n.t(($) => {
            return $.billing.plans.usagePacks.management.processing;
          })}
        </p>
      )}
      {hasSubscriptionAction && (
        <StepActionBar
          buttonLabel={buttonLabel}
          disabled={
            !dataReady || !memberUsagePacks || !hasPaidUsagePack || previewing
          }
          error={error}
          notice={downgradeNotice}
          requirement={
            !hasPaidUsagePack
              ? i18n.t(($) => {
                  return $.billing.plans.usagePacks.paidPackageRequired;
                })
              : null
          }
          onAction={() => {
            if (!memberUsagePacks || !hasPaidUsagePack) {
              return;
            }
            detach(
              previewChange(
                { targetTier: plan.tier, memberUsagePacks },
                pageSignal,
              ),
              Reason.DomCallback,
            );
          }}
        />
      )}
    </section>
  );
}

function PackageConfigurationStep({
  catalog,
  configuresGrantedPlan,
  management,
  plan,
  preview,
}: {
  readonly catalog: readonly MemberUsagePackOption[];
  readonly configuresGrantedPlan: boolean;
  readonly management: UsagePackManagementResponse | null;
  readonly plan: UsagePackPlan;
  readonly preview: UsagePackSubscriptionChangePreviewResponse | null;
}) {
  const computers = useLastResolved(computersEnabled$) === true;
  const selections = useGet(memberUsageSelections$);
  const allMembers = useUsagePackMembers();
  const dataReady = useUsagePackDataReady();
  const numberFormat = useGet(numberFormat$);
  const usdWholeFormat = useGet(usdWholeFormat$);
  const activeMembers = allMembers?.filter((member) => {
    return !member.isPending;
  });
  const paidPendingMembers = management
    ? allMembers?.filter((member) => {
        return member.isPending && member.usagePackUsd !== undefined;
      })
    : undefined;
  const members = management
    ? management.supportsMemberAdditions
      ? activeMembers
      : allMembers
        ? management.allocations.flatMap(
            (allocation): readonly MemberDisplay[] => {
              const member = allMembers.find((candidate) => {
                return candidate.id === allocation.memberId;
              });
              return member ? [member] : [];
            },
          )
        : undefined
    : allMembers;
  const defaultUsage = defaultMemberUsagePack(management === null);
  const totals = memberUsageTotals(
    members ?? [],
    selections,
    catalog,
    defaultUsage,
  );
  const plans = useUsagePackPlans();
  const managementAnalysis = management
    ? analyzeManagedSubscription(management, members, plan, selections)
    : null;
  const currentPlan = management ? usagePackPlan(plans, management.tier) : null;
  const comparisonRows =
    management &&
    currentPlan &&
    isResolvedUsagePackPlan(currentPlan) &&
    managementAnalysis?.hasConfigurationChange
      ? managedSubscriptionComparisonRows({
          computers,
          currentPlan,
          currentTotals: sumUsagePackTotals(
            managementAnalysis.allocations.map(managedUsagePackSelection),
            catalog,
          ),
          formats: { number: numberFormat, usdWhole: usdWholeFormat },
          plan,
          totals,
        })
      : undefined;

  /* The review reads the packages configured here, so it stays in this step's
     component and reuses the totals rather than resolving the member list a
     second time. */
  if (preview) {
    return (
      <PackageReviewStep
        dataReady={dataReady}
        plan={plan}
        preview={preview}
        totals={totals}
      />
    );
  }

  return (
    <div className="flex flex-1 flex-col md:gap-5">
      <MemberUsageConfiguration
        catalog={catalog}
        comparisonRows={comparisonRows}
        defaultUsage={defaultUsage}
        management={management}
        members={members}
        pendingMembers={paidPendingMembers}
        plan={plan}
        totals={totals}
      />
      {/* Keep unused space above the action bar while the ledger fills in.
          Keep the wrapper sticky so short viewports retain the whole action. */}
      <div className="sticky bottom-0 mt-auto">
        {management && managementAnalysis ? (
          <ManagedSubscriptionOrderSummary
            analysis={managementAnalysis}
            dataReady={dataReady}
            defaultUsage={defaultUsage}
            management={management}
            members={members}
            plan={plan}
            selections={selections}
          />
        ) : (
          <CheckoutOrderSummary
            configuresGrantedPlan={configuresGrantedPlan}
            defaultUsage={defaultUsage}
            members={members}
            plan={plan}
            selections={selections}
          />
        )}
      </div>
    </div>
  );
}

function MigrationOrderSummary({
  canReview,
  effectiveAt,
  hasConfigurationChange = true,
  migrationId,
  plan,
  requested,
}: {
  readonly canReview: boolean;
  readonly effectiveAt: string;
  readonly hasConfigurationChange?: boolean;
  readonly migrationId: string | null;
  readonly plan: UsagePackPlan;
  readonly requested: readonly MemberUsagePack[];
}) {
  const pageSignal = useGet(pageSignal$);
  const [previewLoadable, previewMigration] = useLoadableSet(
    previewUsagePackMigration$,
  );
  const preview = useGet(usagePackMigrationPreview$);
  const previewing = previewLoadable.state === "loading" || preview !== null;
  const noticeDescription = i18n.t(($) => {
    return $.billing.plans.usagePacks.migration.confirmDescription;
  });

  return (
    <section
      aria-label={i18n.t(($) => {
        return $.billing.plans.usagePacks.orderSummary;
      })}
    >
      {!hasConfigurationChange ? (
        <SubscriptionChangeNotice
          description={noticeDescription}
          effectiveAt={effectiveAt}
        />
      ) : (
        <StepActionBar
          buttonLabel={i18n.t(($) => {
            return $.billing.plans.usagePacks.migration.review;
          })}
          disabled={!canReview || previewing}
          error={
            previewLoadable.state === "hasError"
              ? i18n.t(($) => {
                  return $.billing.plans.usagePacks.migration.error;
                })
              : null
          }
          notice={
            <SubscriptionChangeNotice
              className=""
              description={noticeDescription}
              effectiveAt={effectiveAt}
            />
          }
          onAction={() => {
            if (!canReview) {
              return;
            }
            detach(
              previewMigration(
                {
                  ...(migrationId ? { migrationId } : {}),
                  targetTier: plan.tier,
                  memberUsagePacks: requested,
                },
                pageSignal,
              ),
              Reason.DomCallback,
            );
          }}
        />
      )}
    </section>
  );
}

function MigrationReviewStep({
  memberUsagePacks,
  previewState,
  totals,
}: {
  readonly memberUsagePacks: readonly MemberUsagePack[] | undefined;
  readonly previewState: UsagePackMigrationPreviewState;
  readonly totals: MemberUsageTotals | null;
}) {
  const pageSignal = useGet(pageSignal$);
  const plans = useUsagePackPlans();
  const [confirmLoadable, confirmMigration] = useLoadableSet(
    confirmBillingMigration$,
  );
  const confirming = confirmLoadable.state === "loading";
  const { preview } = previewState;
  const plan = usagePackPlan(plans, preview.targetTier);
  if (!isResolvedUsagePackPlan(plan) || !memberUsagePacks || !totals) {
    return <MemberLedgerSkeleton />;
  }

  return (
    <div className="flex flex-1 flex-col gap-5">
      <p className="text-[13px] text-muted-foreground">
        {i18n.t(($) => {
          return $.billing.plans.usagePacks.migration.reviewDescription;
        })}
      </p>
      <ManagedSubscriptionSummaryDetails
        monthlyTotalCents={preview.nextRecurringAmountCents}
        plan={plan}
        totals={{
          bonusCredits: preview.bonusCredits,
          totalCredits: preview.totalCredits,
          totalUsd: totals.totalUsd,
        }}
      />
      <StepActionBar
        buttonLabel={
          confirming
            ? i18n.t(($) => {
                return $.billing.common.updating;
              })
            : i18n.t(($) => {
                return $.billing.common.confirm;
              })
        }
        disabled={confirming}
        error={
          confirmLoadable.state === "hasError"
            ? i18n.t(($) => {
                return $.billing.plans.usagePacks.migration.error;
              })
            : null
        }
        notice={
          <SubscriptionChangeNotice
            className=""
            description={i18n.t(($) => {
              return $.billing.plans.usagePacks.migration.confirmDescription;
            })}
            effectiveAt={preview.effectiveAt}
          />
        }
        onAction={() => {
          const args =
            previewState.kind === "revision"
              ? ({
                  kind: "revision",
                  migrationId: preview.migrationId,
                  targetTier: preview.targetTier,
                  memberUsagePacks,
                } as const)
              : ({
                  kind: "initial",
                  migrationId: preview.migrationId,
                } as const);
          detach(confirmMigration(args, pageSignal), Reason.DomCallback);
        }}
      />
    </div>
  );
}

function UsagePackMigrationPlanSelectionPage({
  migration,
  onSelect,
}: {
  readonly migration: UsagePackMigrationStateResponse;
  readonly onSelect: (tier: UsagePackPlanTier) => void;
}) {
  const { configuration } = migration;
  const setMemberUsageSelections = useSet(setMemberUsageSelections$);
  const catalogLoadable = useLoadable(memberUsagePackOptionsAsync$);
  const catalog =
    catalogLoadable.state === "hasData" ? catalogLoadable.data : null;
  const resolveAction = (
    targetTier: UsagePackPlanTier,
  ): PlanSelectionAction => {
    return migration.status === "scheduled" && configuration
      ? usagePackPlanAction(
          false,
          false,
          configuration.tier,
          configuration.tier,
          targetTier,
        )
      : "convert";
  };
  const selectPlan = (targetTier: UsagePackPlanTier): void => {
    setMemberUsageSelections(
      configuration ? migrationConfigurationSelections(configuration) : {},
    );
    onSelect(targetTier);
  };

  return (
    <PlanSelectionStep
      catalog={catalog}
      onAction={selectPlan}
      resolveAction={resolveAction}
    />
  );
}

interface MigrationConfigurationViewState {
  readonly comparisonRows: readonly SubscriptionComparisonRow[] | undefined;
  readonly hasConfigurationChange: boolean;
  readonly requested: readonly MemberUsagePack[];
  readonly revising: boolean;
}

function migrationConfigurationViewState({
  computers,
  plans,
  catalog,
  configuration,
  defaultUsage,
  formats,
  members,
  migrationId,
  plan,
  selections,
  sourceTier,
  totals,
}: {
  readonly computers: boolean;
  readonly plans: readonly [UsagePackPlan, UsagePackPlan];
  readonly catalog: readonly MemberUsagePackOption[];
  readonly configuration: UsagePackMigrationConfiguration | null;
  readonly defaultUsage: MemberUsageSelection;
  readonly formats: UsagePackFormats;
  readonly members: readonly MemberDisplay[] | undefined;
  readonly migrationId: string | null;
  readonly plan: UsagePackPlan;
  readonly selections: Readonly<Record<string, MemberUsageSelection>>;
  readonly sourceTier: UsagePackPlanTier;
  readonly totals: MemberUsageTotals;
}): MigrationConfigurationViewState {
  const requested = members
    ? checkoutMemberUsagePacks(members, selections, defaultUsage)
    : [];
  if (!configuration || !migrationId) {
    return {
      comparisonRows: buildSubscriptionComparisonRows({
        computers,
        currentBonusCredits: 0,
        currentMemberPackagesUsd: 0,
        currentMonthlyTotalUsd: sourceTier === "pro" ? 20 : 200,
        currentPlanLabel: (
          <span className="inline-flex items-center justify-end gap-1.5">
            <span>{planName(sourceTier)}</span>
            <Badge className="text-[10px] font-medium text-muted-foreground">
              {i18n.t(($) => {
                return $.billing.plans.legacy;
              })}
            </Badge>
          </span>
        ),
        currentPurchasedCredits: legacyPlanMonthlyCredits(sourceTier),
        currentSlots: usagePackPlan(plans, sourceTier).slots,
        formats,
        nextMonthlyTotalUsd: plan.basePriceUsd + totals.totalUsd,
        nextPlanLabel: planName(plan.tier),
        nextSlots: plan.slots,
        nextTotals: totals,
      }),
      hasConfigurationChange: true,
      requested,
      revising: false,
    };
  }
  const hasConfigurationChange =
    members !== undefined &&
    migrationConfigurationChanged(configuration, plan.tier, requested);
  const revisionRows = managedSubscriptionComparisonRows({
    computers,
    currentPlan: usagePackPlan(plans, configuration.tier),
    currentTotals: sumUsagePackTotals(
      configuration.memberUsagePacks.map((selection) => {
        return selection.usagePackUsd;
      }),
      catalog,
    ),
    formats,
    plan,
    totals,
  });
  return {
    comparisonRows: hasConfigurationChange ? revisionRows : undefined,
    hasConfigurationChange,
    requested,
    revising: true,
  };
}

function UsagePackMigrationPage({
  configuration,
  defaultUsage,
  effectiveAt,
  migrationId,
  sourceTier,
  targetTier,
}: {
  readonly configuration: UsagePackMigrationConfiguration | null;
  readonly defaultUsage: MemberUsageSelection;
  readonly effectiveAt: string;
  readonly migrationId: string | null;
  readonly sourceTier: UsagePackPlanTier;
  readonly targetTier: UsagePackPlanTier;
}) {
  const computers = useLastResolved(computersEnabled$) === true;
  const selections = useGet(memberUsageSelections$);
  const members = useUsagePackMembers();
  const migrationPreview = useGet(usagePackMigrationPreview$);
  const numberFormat = useGet(numberFormat$);
  const usdWholeFormat = useGet(usdWholeFormat$);
  const usagePackPricingPageRef = useSet(usagePackPricingPageRef$);
  const catalogLoadable = useLoadable(memberUsagePackOptionsAsync$);
  const catalog =
    catalogLoadable.state === "hasData" ? catalogLoadable.data : null;
  const plans = useUsagePackPlans();
  const resolvedPlans = resolveUsagePackPlans(plans);
  const totals = catalog
    ? memberUsageTotals(members ?? [], selections, catalog, defaultUsage)
    : null;
  const expectedPreviewKind =
    configuration !== null && migrationId !== null ? "revision" : "initial";
  if (migrationPreview?.kind === expectedPreviewKind) {
    if (catalogLoadable.state === "hasError") {
      return (
        <p role="status" className="text-sm text-muted-foreground">
          {i18n.t(($) => {
            return $.billing.plans.loadError;
          })}
        </p>
      );
    }
    return (
      <MigrationReviewStep
        memberUsagePacks={
          members
            ? checkoutMemberUsagePacks(members, selections, defaultUsage)
            : undefined
        }
        previewState={migrationPreview}
        totals={totals}
      />
    );
  }
  const ready =
    catalog && resolvedPlans && totals
      ? (() => {
          const plan = usagePackPlan(resolvedPlans, targetTier);
          const viewState = migrationConfigurationViewState({
            computers,
            plans: resolvedPlans,
            catalog,
            configuration,
            defaultUsage,
            formats: { number: numberFormat, usdWhole: usdWholeFormat },
            members,
            migrationId,
            plan,
            selections,
            sourceTier,
            totals,
          });
          return {
            catalog,
            plan,
            totals,
            viewState,
            canReview: hasPaidMemberUsagePack(viewState.requested),
          };
        })()
      : null;
  return (
    <div
      className="flex flex-col gap-5 outline-none flex-1"
      ref={usagePackPricingPageRef}
      role="group"
      tabIndex={-1}
    >
      {!ready ? (
        <div className="h-80 animate-pulse rounded-xl bg-muted/40" />
      ) : (
        <>
          <MemberUsageConfiguration
            catalog={ready.catalog}
            comparisonRows={ready.viewState.comparisonRows}
            defaultUsage={defaultUsage}
            management={null}
            members={members}
            plan={ready.plan}
            totals={ready.totals}
          />
          <div className="mt-auto">
            {members && !ready.canReview && (
              <p className="text-sm text-muted-foreground">
                {i18n.t(($) => {
                  return $.billing.plans.usagePacks.paidPackageRequired;
                })}
              </p>
            )}
            <MigrationOrderSummary
              canReview={ready.canReview}
              effectiveAt={effectiveAt}
              hasConfigurationChange={ready.viewState.hasConfigurationChange}
              migrationId={ready.viewState.revising ? migrationId : null}
              plan={ready.plan}
              requested={ready.viewState.requested}
            />
          </div>
        </>
      )}
    </div>
  );
}

export function UsagePackMigrationContent({
  migration,
  migrationOpen,
  migrationTargetTier,
  onBack,
  onSelect,
}: {
  readonly migration: UsagePackMigrationStateResponse;
  readonly migrationOpen: boolean;
  readonly migrationTargetTier: UsagePackPlanTier | null;
  readonly onBack: () => void;
  readonly onSelect: (tier: UsagePackPlanTier) => void;
}) {
  const migrationPreview = useGet(usagePackMigrationPreview$);
  const closeMigrationPreview = useSet(closeUsagePackMigrationPreview$);
  const configurationStep =
    migrationOpen &&
    migrationTargetTier !== null &&
    migration.effectiveAt !== null
      ? {
          effectiveAt: migration.effectiveAt,
          targetTier: migrationTargetTier,
        }
      : null;
  const configuring = configurationStep !== null;
  const scheduledConfiguration =
    migration.status === "scheduled" ? (migration.configuration ?? null) : null;
  const expectedPreviewKind =
    scheduledConfiguration !== null && migration.migrationId !== null
      ? "revision"
      : "initial";
  const reviewing =
    configuring && migrationPreview?.kind === expectedPreviewKind;
  return (
    <PricingStepContent
      flush={!configuring}
      step={reviewing ? 3 : configuring ? 2 : 1}
      title={
        reviewing
          ? i18n.t(($) => {
              return $.billing.plans.usagePacks.migration.reviewTitle;
            })
          : undefined
      }
      total={3}
      onBack={
        reviewing ? closeMigrationPreview : configuring ? onBack : undefined
      }
    >
      {configurationStep ? (
        <UsagePackMigrationPage
          configuration={scheduledConfiguration}
          defaultUsage={defaultMemberUsagePack(migration.status === "eligible")}
          effectiveAt={configurationStep.effectiveAt}
          migrationId={migration.migrationId}
          sourceTier={migration.tier}
          targetTier={configurationStep.targetTier}
        />
      ) : (
        <UsagePackMigrationPlanSelectionPage
          migration={migration}
          onSelect={onSelect}
        />
      )}
    </PricingStepContent>
  );
}

function usePricingData(currentTier: BillingTier | undefined) {
  const catalogLoadable = useLoadable(memberUsagePackOptionsAsync$);
  const managementLoadable = useLastLoadable(pricingManagement$);
  const catalog =
    catalogLoadable.state === "hasData" ? catalogLoadable.data : null;
  const management =
    managementLoadable.state === "hasData" ? managementLoadable.data : null;
  const managementLoaded =
    (currentTier !== "pro" && currentTier !== "team") ||
    managementLoadable.state === "hasData";
  return { catalog, management, managementLoaded };
}

export function UsagePackPricingContent({
  eligibility,
  onReplaceCancellationWithPro,
}: {
  readonly eligibility: {
    readonly currentTier: BillingTier;
    readonly checkoutAllowed: boolean;
    readonly grantedPlanCheckoutAllowed: boolean;
  } | null;
  readonly onReplaceCancellationWithPro?: () => void;
}) {
  const selectedPlanTier = useGet(selectedUsagePackPlan$);
  const setSelectedPlan = useSet(setSelectedUsagePackPlan$);
  const setMemberUsageSelections = useSet(setMemberUsageSelections$);
  const changePreview = useGet(usagePackSubscriptionChangePreview$);
  const closePreview = useSet(closeUsagePackSubscriptionChangePreview$);
  const { catalog, management, managementLoaded } = usePricingData(
    eligibility?.currentTier,
  );
  const plans = useUsagePackPlans();
  if (!eligibility) {
    return (
      <PricingStepContent flush step={1} total={null}>
        <PlanSelectionStep showEnterprise catalog={null} />
      </PricingStepContent>
    );
  }
  const { currentTier, checkoutAllowed, grantedPlanCheckoutAllowed } =
    eligibility;
  const selectedPlan = plans.find((plan) => {
    return (
      plan.tier === selectedPlanTier &&
      (management !== null ||
        canCheckoutUsagePackPlan(
          checkoutAllowed,
          grantedPlanCheckoutAllowed,
          currentTier,
          plan.tier,
        ))
    );
  });
  /* Only a managed subscription reviews its change here; a checkout leaves for
     Stripe from the configuration step, so it has no third step to count. */
  const preview = management === null ? null : changePreview;
  const reviewing = selectedPlan !== undefined && preview !== null;
  const resolvedSelectedPlan = resolvedUsagePackPlan(
    selectedPlan,
    catalog !== null,
  );
  const stepBody = !selectedPlan ? (
    <PlanSelectionStep
      showEnterprise
      catalog={catalog}
      currentTier={currentTier}
      onAction={(plan, action) => {
        if (action === "disabled" || action === "unavailable") {
          return;
        }
        if (
          plan === "pro" &&
          action === "downgrade" &&
          onReplaceCancellationWithPro
        ) {
          onReplaceCancellationWithPro();
          return;
        }
        setMemberUsageSelections(
          management
            ? Object.fromEntries(
                management.allocations.map((allocation) => {
                  return [
                    allocation.memberId,
                    managedUsagePackSelection(allocation),
                  ] as const;
                }),
              )
            : {},
        );
        setSelectedPlan(plan);
      }}
      resolveAction={
        !managementLoaded
          ? undefined
          : (targetTier) => {
              return usagePackPlanAction(
                checkoutAllowed,
                grantedPlanCheckoutAllowed,
                currentTier,
                management?.tier ?? null,
                targetTier,
              );
            }
      }
    />
  ) : resolvedSelectedPlan && catalog && managementLoaded ? (
    <PackageConfigurationStep
      catalog={catalog}
      configuresGrantedPlan={
        grantedPlanCheckoutAllowed && currentTier === resolvedSelectedPlan.tier
      }
      management={management}
      plan={resolvedSelectedPlan}
      preview={preview}
    />
  ) : (
    <MemberLedgerSkeleton
      plan={resolvedSelectedPlan ?? undefined}
      rows={management?.allocations.length}
    />
  );
  return (
    <PricingStepContent
      flush={!selectedPlan}
      step={reviewing ? 3 : selectedPlan ? 2 : 1}
      total={!managementLoaded ? null : management === null ? 2 : 3}
      onBack={
        reviewing
          ? closePreview
          : selectedPlan
            ? () => {
                setSelectedPlan(null);
              }
            : undefined
      }
    >
      {stepBody}
    </PricingStepContent>
  );
}
