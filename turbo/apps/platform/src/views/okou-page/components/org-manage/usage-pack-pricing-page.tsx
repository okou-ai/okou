import { PromotionControl } from "./subscription-purchase-confirm-dialog.tsx";
import { AppliedDiscountRows } from "./billing-discount-rows.tsx";
import { computersEnabled$ } from "../../../../signals/computers.ts";
import { ArrowLeft, CalendarDays, Check, X } from "lucide-react";
import {
  Button,
  Dialog,
  DialogClose,
  DialogContent,
  DialogHeader,
  DialogTitle,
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
  UsagePackMigrationPreviewResponse,
  UsagePackMigrationRevisionPreviewResponse,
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
  previewUsagePackMigrationRevision$,
  previewUsagePackMigration$,
  startUsagePackCheckout$,
  type BillingTier,
  memberUsagePackOptionsAsync$,
  usagePackCatalogResponse$,
  usagePackManagementAsync$,
} from "../../../../signals/okou-page/billing.ts";
import {
  confirmBillingMigration$,
  confirmBillingMigrationRevision$,
} from "../../../../signals/okou-page/settings/billing-plan-actions.ts";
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
  closeUsagePackMigrationRevisionPreview$,
  usagePackMigrationPreview$,
  usagePackMigrationRevisionPreview$,
  type MemberUsageSelection,
  type MemberUsagePackOption,
  type UsagePackPlanTier,
  type UsagePackUsd,
} from "../../../../signals/okou-page/settings/usage-pack-pricing-state.ts";
import { detach, Reason } from "../../../../signals/utils.ts";
import { planProImg, planTeamImg } from "../../platform-assets.ts";
import {
  parseUsagePackOption,
  usagePackOptionLabel,
  type UsagePackFormats,
} from "./usage-pack-options.ts";

interface UsagePackPlan {
  readonly tier: UsagePackPlanTier;
  readonly basePriceUsd: number;
  readonly image: string;
  readonly popular: boolean;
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

function useUsagePackPlans() {
  const catalog = useLoadable(usagePackCatalogResponse$);
  // Older API deployments do not expose the Team fee yet.
  const teamBasePriceUsd =
    catalog.state === "hasData" ? catalog.data.teamBasePriceUsd : undefined;
  return [
    {
      tier: "pro",
      basePriceUsd: 0,
      image: planProImg,
      popular: true,
    },
    {
      tier: "team",
      basePriceUsd: teamBasePriceUsd ?? 160,
      image: planTeamImg,
      popular: false,
    },
  ] as const satisfies readonly UsagePackPlan[];
}

const USAGE_PACK_DOWNGRADE_NOTICE_CLASS =
  "border border-yellow-200/70 bg-yellow-50/70 text-yellow-800 dark:border-yellow-400/20 dark:bg-yellow-400/10 dark:text-yellow-200";

function usagePackPlan(
  plans: ReturnType<typeof useUsagePackPlans>,
  tier: UsagePackPlanTier,
): UsagePackPlan {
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
  if (
    currentTier === targetTier &&
    canCheckoutUsagePackPlan(
      checkoutAllowed,
      grantedPlanCheckoutAllowed,
      currentTier,
      targetTier,
    )
  ) {
    return "manage";
  }
  return canCheckoutUsagePackPlan(
    checkoutAllowed,
    grantedPlanCheckoutAllowed,
    currentTier,
    targetTier,
  )
    ? "select"
    : "disabled";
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

function planConcurrentSlots(tier: UsagePackPlanTier): number {
  return tier === "pro" ? 3 : 10;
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

function memberUsageTotals(
  members: readonly MemberDisplay[],
  selections: Readonly<Record<string, MemberUsageSelection>>,
  catalog: readonly MemberUsagePackOption[],
  defaultUsage: MemberUsageSelection,
): MemberUsageTotals {
  return members.reduce<MemberUsageTotals>(
    (totals, member) => {
      const selection = memberUsageSelection(
        selections,
        member.id,
        defaultUsage,
      );
      const item = usagePackCatalogItem(catalog, selection);
      return {
        bonusCredits: totals.bonusCredits + item.bonusCredits,
        totalCredits: totals.totalCredits + item.totalCredits,
        totalUsd: totals.totalUsd + item.priceUsd,
      };
    },
    { bonusCredits: 0, totalCredits: 0, totalUsd: 0 },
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

function migrationConfigurationTotals(
  configuration: UsagePackMigrationConfiguration,
  catalog: readonly MemberUsagePackOption[],
): MemberUsageTotals {
  return configuration.memberUsagePacks.reduce<MemberUsageTotals>(
    (totals, selection) => {
      const item = usagePackCatalogItem(catalog, selection.usagePackUsd);
      return {
        bonusCredits: totals.bonusCredits + item.bonusCredits,
        totalCredits: totals.totalCredits + item.totalCredits,
        totalUsd: totals.totalUsd + item.priceUsd,
      };
    },
    { bonusCredits: 0, totalCredits: 0, totalUsd: 0 },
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

function managedMemberUsageTotals(
  management: UsagePackManagementResponse,
  members: readonly MemberDisplay[] | undefined,
  catalog: readonly MemberUsagePackOption[],
): MemberUsageTotals {
  const allocations = members
    ? managedAllocationsForMembers(management, members)
    : management.allocations;
  return allocations.reduce<MemberUsageTotals>(
    (totals, allocation) => {
      const item = usagePackCatalogItem(
        catalog,
        managedUsagePackSelection(allocation),
      );
      return {
        bonusCredits: totals.bonusCredits + item.bonusCredits,
        totalCredits: totals.totalCredits + item.totalCredits,
        totalUsd: totals.totalUsd + item.priceUsd,
      };
    },
    { bonusCredits: 0, totalCredits: 0, totalUsd: 0 },
  );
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
  const downgradeSummary = downgrade
    ? downgrade.effectiveAt
      ? i18n.t(
          ($) => {
            return $.billing.plans.usagePacks.management.downgradesToDate;
          },
          {
            package:
              downgrade.targetUsagePackUsd === 0
                ? i18n.t(($) => {
                    return $.billing.plans.usagePacks.noPackage;
                  })
                : usdWholeFormat.format(downgrade.targetUsagePackUsd),
            date: dateFormat.format(new Date(downgrade.effectiveAt)),
          },
        )
      : i18n.t(
          ($) => {
            return $.billing.plans.usagePacks.management.downgradesToPeriod;
          },
          {
            package:
              downgrade.targetUsagePackUsd === 0
                ? i18n.t(($) => {
                    return $.billing.plans.usagePacks.noPackage;
                  })
                : usdWholeFormat.format(downgrade.targetUsagePackUsd),
          },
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

function pendingMemberUsagePack(
  management: UsagePackManagementResponse | null,
  member: MemberDisplay,
): UsagePackUsd | null {
  if (management === null || !member.isPending) {
    return null;
  }
  return member.usagePackUsd ?? null;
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

function MemberUsageConfiguration({
  catalog,
  comparisonRows,
  defaultUsage,
  management,
  members,
  onSelectionChange,
  pendingMembers = [],
  plan,
  totals,
}: {
  readonly catalog: readonly MemberUsagePackOption[];
  readonly comparisonRows?: readonly SubscriptionComparisonRow[];
  readonly defaultUsage: MemberUsageSelection;
  readonly management: UsagePackManagementResponse | null;
  readonly members: readonly MemberDisplay[] | undefined;
  readonly onSelectionChange?: () => void;
  readonly pendingMembers?: readonly MemberDisplay[];
  readonly plan: UsagePackPlan;
  readonly totals: MemberUsageTotals;
}) {
  const selections = useGet(memberUsageSelections$);
  const setSelection = useSet(setMemberUsageSelection$);

  if (!members) {
    return <div className="h-36 animate-pulse rounded-xl bg-muted/40" />;
  }
  const memberUsageLabel = i18n.t(($) => {
    return $.billing.plans.usagePacks.memberUsage;
  });
  const displayedMembers = [...members, ...pendingMembers];

  return (
    <section
      role="group"
      aria-label={memberUsageLabel}
      className="flex flex-col"
    >
      <LedgerPlanRow plan={plan} />

      {displayedMembers.map((member) => {
        const pendingUsagePack = pendingMemberUsagePack(management, member);
        const selection =
          pendingUsagePack ??
          memberUsageSelection(selections, member.id, defaultUsage);
        const allocation = management?.allocations.find((candidate) => {
          return candidate.memberId === member.id;
        });
        const downgrade = memberUsageDowngrade(
          allocation,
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
                if (usage === selection) {
                  return;
                }
                setSelection({ memberId: member.id, usage });
                onSelectionChange?.();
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
    <div className="-mx-6 mt-4 flex flex-col border-y border-[hsl(var(--gray-200))] bg-[hsl(var(--gray-0))] px-6 py-4">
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
  tier: UsagePackPlanTier,
  numberFormat: Intl.NumberFormat,
): readonly string[] {
  const slots = numberFormat.format(planConcurrentSlots(tier));
  if (tier === "team") {
    return [
      i18n.t(
        ($) => {
          return computers
            ? $.computers.plan
            : $.billing.plans.highlights.teamCloudComputers;
        },
        { slots },
      ),
      i18n.t(($) => {
        return computers
          ? $.computers.increase
          : $.billing.plans.highlights.addOnConcurrency;
      }),
      i18n.t(($) => {
        return $.billing.plans.highlights.sharedWorkflows;
      }),
      i18n.t(($) => {
        return $.billing.plans.highlights.memberManagement;
      }),
      i18n.t(($) => {
        return $.billing.plans.highlights.appPermissions;
      }),
      i18n.t(($) => {
        return $.billing.plans.highlights.webhookAutomations;
      }),
      i18n.t(($) => {
        return $.billing.plans.highlights.supportPriority;
      }),
    ];
  }
  return [
    i18n.t(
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

function planDetails(
  tier: UsagePackPlanTier,
  numberFormat: Intl.NumberFormat,
): string {
  const limits = {
    minutes: numberFormat.format(planVoiceMinutes(tier)),
    requests: numberFormat.format(planVoiceRequests(tier)),
  };
  return tier === "pro"
    ? i18n.t(($) => {
        return $.billing.plans.highlights.proDetails;
      }, limits)
    : i18n.t(($) => {
        return $.billing.plans.highlights.voiceInput;
      }, limits);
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

function PlanHighlights({ tier }: { readonly tier: UsagePackPlanTier }) {
  const computers = useLastResolved(computersEnabled$) === true;
  const numberFormat = useGet(numberFormat$);
  return (
    <div className="mt-5">
      <p className="text-xs font-medium text-muted-foreground">
        {planHighlightsLabel(tier)}
      </p>
      <ul className="mt-3 flex flex-col gap-2">
        {planHighlights(computers, tier, numberFormat).map((item) => {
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
      <p className="mt-3 text-xs leading-relaxed text-muted-foreground">
        {planDetails(tier, numberFormat)}
      </p>
      {tier === "team" && (
        <p className="mt-3 text-xs font-medium leading-relaxed text-muted-foreground">
          {i18n.t(($) => {
            return $.billing.plans.highlights.teamCompliance;
          })}
        </p>
      )}
    </div>
  );
}

function PlanSelectionCard({
  action,
  busy,
  catalog,
  divided,
  onAction,
  plan,
}: {
  readonly action: PlanSelectionAction;
  readonly busy: boolean;
  readonly catalog: readonly MemberUsagePackOption[];
  readonly divided: boolean;
  readonly onAction: () => void;
  readonly plan: UsagePackPlan;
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
      className={`flex flex-col p-6 sm:row-span-5 sm:grid sm:grid-rows-subgrid ${
        divided
          ? "border-t border-[hsl(var(--gray-200))] sm:border-l sm:border-t-0"
          : ""
      }`}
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

      <PlanPrice
        tier={plan.tier}
        basePriceUsd={plan.basePriceUsd}
        catalog={catalog}
      />

      <PlanHighlights tier={plan.tier} />

      {/* The action closes the column, under everything it buys. */}
      <div className="mt-auto pt-6">
        <Button
          type="button"
          variant={plan.popular ? "default" : "outline"}
          className="h-10 w-full text-sm font-medium"
          disabled={action === "disabled" || action === "unavailable" || busy}
          onClick={onAction}
        >
          {actionLabel}
        </Button>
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
        maxWidth={860}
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
      readonly total: PricingStepTotal;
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
            <PricingStepIndicator current={step} total={total} />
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
          step === 2 && "pt-0 md:pt-5",
        )}
      >
        {children}
      </DialogBody>
    </>
  );
}

function OrderSummary({
  checkoutDisabled,
  checkoutError,
  checkoutLoading,
  checkoutRequirement,
  configuresGrantedPlan,
  onCheckout,
  plan,
}: {
  readonly checkoutDisabled: boolean;
  readonly checkoutError: string | null;
  readonly checkoutLoading: boolean;
  readonly checkoutRequirement: string | null;
  readonly configuresGrantedPlan: boolean;
  readonly onCheckout: (event: MouseEvent<HTMLButtonElement>) => void;
  readonly plan: UsagePackPlan;
}) {
  return (
    <section
      aria-label={i18n.t(($) => {
        return $.billing.plans.usagePacks.orderSummary;
      })}
      className={STEP_ACTION_BAR}
    >
      {checkoutRequirement && (
        <p className="text-sm text-muted-foreground">{checkoutRequirement}</p>
      )}
      {checkoutError && (
        <p className="text-sm text-destructive">{checkoutError}</p>
      )}
      <Button
        className="h-10 w-full text-sm font-medium"
        disabled={checkoutDisabled || checkoutLoading}
        onClick={onCheckout}
      >
        {checkoutLoading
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
              )}
      </Button>
    </section>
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

  return (
    <OrderSummary
      checkoutDisabled={!members || !hasPaidUsagePack}
      checkoutError={checkoutError}
      checkoutLoading={checkoutLoading}
      checkoutRequirement={
        members && !hasPaidUsagePack
          ? i18n.t(($) => {
              return $.billing.plans.usagePacks.paidPackageRequired;
            })
          : null
      }
      configuresGrantedPlan={configuresGrantedPlan}
      onCheckout={(event) => {
        if (!memberUsagePacks || !hasPaidUsagePack) {
          return;
        }
        detach(
          checkout(
            {
              tier: plan.tier,
              memberUsagePacks,
            },
            event.metaKey || event.ctrlKey,
            pageSignal,
          ),
          Reason.DomCallback,
        );
      }}
      plan={plan}
    />
  );
}

function PlanSelectionStep({
  catalog,
  onAction,
  resolveAction,
}: {
  readonly catalog: readonly MemberUsagePackOption[];
  readonly onAction: (
    plan: UsagePackPlanTier,
    action: PlanSelectionAction,
  ) => void;
  readonly resolveAction: (
    targetTier: UsagePackPlanTier,
  ) => PlanSelectionAction;
}) {
  const plans = useUsagePackPlans();
  return (
    /* No panel border inside the dialog frame -- the only rule between the two
       plans is the hairline the second column carries, and it runs the full
       height of the body so the frame reads as two columns, not two cards.
       Shared rows align the price bands and benefits without placeholder copy. */
    <div className="flex flex-col">
      <div className="grid grid-cols-1 sm:grid-cols-2">
        {plans.map((plan, index) => {
          const action = resolveAction(plan.tier);
          return (
            <PlanSelectionCard
              key={plan.tier}
              action={action}
              busy={false}
              catalog={catalog}
              divided={index > 0}
              plan={plan}
              onAction={() => {
                onAction(plan.tier, action);
              }}
            />
          );
        })}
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

function stepActionBarClass(hasNotice: boolean): string {
  return hasNotice ? STEP_ACTION_BAR_WITH_NOTICE : STEP_ACTION_BAR;
}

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
  const concurrentSlots = planConcurrentSlots(plan.tier);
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
          <PromotionControl planChange preview={change} />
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
  readonly changed: boolean;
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
  const currentMonthlyTotalUsd =
    currentPlan.basePriceUsd + currentTotals.totalUsd;
  const nextMonthlyTotalUsd = plan.basePriceUsd + totals.totalUsd;
  return [
    {
      label: i18n.t(($) => {
        return $.billing.plans.usagePacks.planStep;
      }),
      current: `${planName(currentPlan.tier)} · ${formats.usdWhole.format(currentPlan.basePriceUsd)}`,
      next: `${planName(plan.tier)} · ${formats.usdWhole.format(plan.basePriceUsd)}`,
      changed: currentPlan.tier !== plan.tier,
    },
    {
      label: i18n.t(($) => {
        return $.billing.plans.usagePacks.memberPackages;
      }),
      current: formats.usdWhole.format(currentTotals.totalUsd),
      next: formats.usdWhole.format(totals.totalUsd),
      changed: currentTotals.totalUsd !== totals.totalUsd,
    },
    {
      label: i18n.t(($) => {
        return computers
          ? $.computers.limit
          : $.billing.plans.usagePacks.concurrentSlots;
      }),
      current: formats.number.format(planConcurrentSlots(currentPlan.tier)),
      next: formats.number.format(planConcurrentSlots(plan.tier)),
      changed:
        planConcurrentSlots(currentPlan.tier) !==
        planConcurrentSlots(plan.tier),
    },
    {
      label: i18n.t(($) => {
        return $.billing.plans.usagePacks.purchasedCredits;
      }),
      current: formats.number.format(
        currentTotals.totalCredits - currentTotals.bonusCredits,
      ),
      next: formats.number.format(totals.totalCredits - totals.bonusCredits),
      changed:
        currentTotals.totalCredits - currentTotals.bonusCredits !==
        totals.totalCredits - totals.bonusCredits,
    },
    {
      label: i18n.t(($) => {
        return $.billing.plans.usagePacks.bonusCredits;
      }),
      current: formats.number.format(currentTotals.bonusCredits),
      next: formats.number.format(totals.bonusCredits),
      changed: currentTotals.bonusCredits !== totals.bonusCredits,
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
      changed: currentMonthlyTotalUsd !== nextMonthlyTotalUsd,
    },
  ];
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
          <SubscriptionComparisonTable presentation="tooltip" rows={rows} />
        </TooltipContent>
      </Tooltip>
    </TooltipProvider>
  );
}

function SubscriptionComparisonTable({
  presentation = "contained",
  rows,
}: {
  readonly presentation?: "contained" | "tooltip";
  readonly rows: readonly SubscriptionComparisonRow[];
}) {
  const tooltip = presentation === "tooltip";
  return (
    <div
      className={
        tooltip
          ? "mt-3"
          : "mt-4 overflow-hidden rounded-lg border border-border/70"
      }
    >
      <table
        aria-label={i18n.t(($) => {
          return $.billing.plans.usagePacks.management.comparison;
        })}
        className={
          tooltip
            ? "w-full table-fixed text-[13px]"
            : "w-full table-fixed text-sm"
        }
      >
        {tooltip && (
          <colgroup>
            <col className="w-[48%]" />
            <col className="w-[26%]" />
            <col className="w-[26%]" />
          </colgroup>
        )}
        <thead
          className={
            tooltip
              ? "text-[13px] font-normal leading-5 text-muted-foreground"
              : "bg-muted/40 text-sm font-medium uppercase tracking-wide text-muted-foreground"
          }
        >
          <tr>
            <th
              scope="col"
              className={
                tooltip ? "pb-1 text-left" : "w-[40%] px-3 py-2 text-left"
              }
            />
            <th
              scope="col"
              className={
                tooltip ? "pb-1 text-right" : "w-[30%] px-3 py-2 text-right"
              }
            >
              {i18n.t(($) => {
                return $.billing.plans.usagePacks.management.current;
              })}
            </th>
            <th
              scope="col"
              className={
                tooltip ? "pb-1 text-right" : "w-[30%] px-3 py-2 text-right"
              }
            >
              {i18n.t(($) => {
                return $.billing.plans.usagePacks.management.new;
              })}
            </th>
          </tr>
        </thead>
        <tbody>
          {rows.map((row, index) => {
            const monthlyTotal = index === rows.length - 1;
            return (
              <tr
                key={row.label}
                className={
                  tooltip
                    ? ""
                    : `border-t border-border/60 ${monthlyTotal ? "bg-muted/20" : ""}`
                }
              >
                <th
                  scope="row"
                  className={
                    tooltip
                      ? `${monthlyTotal ? "rounded-l-md bg-gray-50 py-2 font-medium text-foreground" : "py-1.5 font-normal text-muted-foreground"} text-left`
                      : `px-3 py-2.5 text-left ${monthlyTotal ? "font-medium text-foreground" : "font-normal text-muted-foreground"}`
                  }
                >
                  {row.label}
                </th>
                <td
                  className={
                    tooltip
                      ? `${monthlyTotal ? "bg-gray-50 py-2 font-medium text-foreground" : "py-1.5 text-muted-foreground"} text-right tabular-nums`
                      : `px-3 py-2.5 text-right text-muted-foreground ${monthlyTotal ? "font-medium" : ""}`
                  }
                >
                  {row.current}
                </td>
                {/* Contained comparisons use weight to mark a changed value.
                    The tooltip keeps both columns quiet and equivalent. */}
                <td
                  className={
                    tooltip
                      ? `${monthlyTotal ? "rounded-r-md bg-gray-50 py-2 font-medium text-foreground" : "py-1.5 text-muted-foreground"} text-right tabular-nums`
                      : `px-3 py-2.5 text-right text-foreground ${monthlyTotal || row.changed ? "font-semibold" : "font-medium"}`
                  }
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
  const submitChange = async (): Promise<void> => {
    await confirmChange(pageSignal);
  };

  return (
    <div className="flex flex-1 flex-col gap-5">
      <p className="text-[13px] text-muted-foreground">
        {i18n.t(($) => {
          return editing || preview.immediateAmountCents === 0
            ? $.billing.concurrency.reviewDescription
            : $.billing.plans.usagePacks.management.reviewDescription;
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
      <div className={STEP_ACTION_BAR}>
        {error && <p className="text-xs text-destructive">{error}</p>}
        <Button
          type="button"
          className="h-10 w-full text-sm font-medium"
          disabled={confirming || editing || !dataReady}
          onClick={() => {
            detach(submitChange(), Reason.DomCallback);
          }}
        >
          {confirming
            ? i18n.t(($) => {
                return $.billing.common.updating;
              })
            : i18n.t(($) => {
                return $.billing.common.confirm;
              })}
        </Button>
      </div>
    </div>
  );
}

interface ManagedSubscriptionOrderSummaryProps {
  readonly management: UsagePackManagementResponse;
  readonly members: readonly MemberDisplay[] | undefined;
  readonly plan: UsagePackPlan;
  readonly selections: Readonly<Record<string, MemberUsageSelection>>;
}

function managementMembersMatch(
  management: UsagePackManagementResponse,
  members: readonly MemberDisplay[],
): boolean {
  const memberIds = new Set(
    members.map((member) => {
      return member.id;
    }),
  );
  return (
    memberIds.size === members.length &&
    management.allocations.every((allocation) => {
      return (
        memberIds.has(allocation.memberId) ||
        isPendingRemovedMemberAllocation(allocation)
      );
    })
  );
}

type ManagedUsagePackAllocation =
  UsagePackManagementResponse["allocations"][number];

function isPendingRemovedMemberAllocation(
  allocation: ManagedUsagePackAllocation,
): boolean {
  return (
    allocation.pendingChange?.kind === "removal" &&
    allocation.pendingChange.status !== "previewed"
  );
}

function managedAllocationsForMembers(
  management: UsagePackManagementResponse,
  members: readonly MemberDisplay[],
): readonly ManagedUsagePackAllocation[] {
  const memberIds = new Set(
    members.map((member) => {
      return member.id;
    }),
  );
  return management.allocations.filter((allocation) => {
    return memberIds.has(allocation.memberId);
  });
}

function hasPendingUsagePackChange(
  management: UsagePackManagementResponse,
  members: readonly MemberDisplay[] | undefined,
): boolean {
  const allocations = members
    ? managedAllocationsForMembers(management, members)
    : management.allocations;
  return allocations.some((allocation) => {
    return (
      allocation.pendingChange !== null &&
      allocation.pendingChange.status !== "previewed"
    );
  });
}

function hasRestorableUsagePackDowngrade(
  management: UsagePackManagementResponse,
  members: readonly MemberDisplay[] | undefined,
): boolean {
  const allocations = members
    ? managedAllocationsForMembers(management, members)
    : management.allocations;
  const pendingChanges = allocations.flatMap((allocation) => {
    return allocation.pendingChange ? [allocation.pendingChange] : [];
  });
  return (
    pendingChanges.length > 0 &&
    pendingChanges.every((change) => {
      return (
        (change.kind === "downgrade" || change.kind === "removal") &&
        change.status === "scheduled"
      );
    })
  );
}

function hasUsagePackConfigurationChange(
  management: UsagePackManagementResponse,
  members: readonly MemberDisplay[] | undefined,
  plan: UsagePackPlan,
  selections: Readonly<Record<string, MemberUsageSelection>>,
): boolean {
  if (!members) {
    return false;
  }
  return (
    management.tier !== plan.tier ||
    !managementMembersMatch(management, members) ||
    members.some((member) => {
      const allocation = management.allocations.find((candidate) => {
        return candidate.memberId === member.id;
      });
      return (
        memberUsageSelection(selections, member.id, 0) !==
        (allocation ? managedUsagePackSelection(allocation) : 0)
      );
    })
  );
}

function restoresScheduledUsagePackDowngrade(
  management: UsagePackManagementResponse,
  members: readonly MemberDisplay[] | undefined,
  plan: UsagePackPlan,
  selections: Readonly<Record<string, MemberUsageSelection>>,
): boolean {
  const allocations = members
    ? managedAllocationsForMembers(management, members)
    : [];
  return (
    members !== undefined &&
    managementMembersMatch(management, members) &&
    management.tier === plan.tier &&
    hasRestorableUsagePackDowngrade(management, members) &&
    members.every((member) => {
      const allocation = allocations.find((candidate) => {
        return candidate.memberId === member.id;
      });
      return (
        memberUsageSelection(selections, member.id, 0) ===
        (allocation?.usagePackUsd ?? 0)
      );
    })
  );
}

function hasUsagePackDowngrade(
  management: UsagePackManagementResponse,
  members: readonly MemberDisplay[] | undefined,
  plan: UsagePackPlan,
  selections: Readonly<Record<string, MemberUsageSelection>>,
): boolean {
  const allocations = members
    ? managedAllocationsForMembers(management, members)
    : management.allocations;
  return (
    (management.tier === "team" && plan.tier === "pro") ||
    allocations.some((allocation) => {
      return (
        memberUsageSelection(selections, allocation.memberId) <
        allocation.usagePackUsd
      );
    })
  );
}

function managedSubscriptionActionLabel(args: {
  readonly previewing: boolean;
  readonly restoresScheduledDowngrade: boolean;
}): string {
  if (args.previewing) {
    return i18n.t(($) => {
      return $.billing.common.updating;
    });
  }
  if (args.restoresScheduledDowngrade) {
    return i18n.t(($) => {
      return $.billing.common.restore;
    });
  }
  return i18n.t(($) => {
    return $.billing.common.confirm;
  });
}

function managedSubscriptionChangeState({
  management,
  members,
  plan,
  selections,
}: Pick<
  ManagedSubscriptionOrderSummaryProps,
  "management" | "members" | "plan" | "selections"
>) {
  return {
    hasConfigurationChange: hasUsagePackConfigurationChange(
      management,
      members,
      plan,
      selections,
    ),
    hasDowngrade: hasUsagePackDowngrade(management, members, plan, selections),
    hasPendingChange: hasPendingUsagePackChange(management, members),
    hasScheduledDowngrade: hasRestorableUsagePackDowngrade(management, members),
    restoresScheduledDowngrade: restoresScheduledUsagePackDowngrade(
      management,
      members,
      plan,
      selections,
    ),
  };
}

function ManagedSubscriptionActionBar({
  dataReady,
  downgradeNotice,
  error,
  hasPaidUsagePack,
  hasPendingChange,
  hasScheduledDowngrade,
  membersLoaded,
  onPreview,
  previewing,
  restoresScheduledDowngrade,
}: {
  readonly dataReady: boolean;
  readonly downgradeNotice: ReactNode;
  readonly error: string | null;
  readonly hasPaidUsagePack: boolean;
  readonly hasPendingChange: boolean;
  readonly hasScheduledDowngrade: boolean;
  readonly membersLoaded: boolean;
  readonly onPreview: () => Promise<void>;
  readonly previewing: boolean;
  readonly restoresScheduledDowngrade: boolean;
}) {
  return (
    <div className={stepActionBarClass(Boolean(downgradeNotice))}>
      {downgradeNotice}
      {!hasPaidUsagePack && (
        <p className="text-sm text-muted-foreground">
          {i18n.t(($) => {
            return $.billing.plans.usagePacks.paidPackageRequired;
          })}
        </p>
      )}
      {error && <p className="text-sm text-destructive">{error}</p>}
      <Button
        type="button"
        className="h-10 w-full text-sm font-medium"
        disabled={
          !dataReady ||
          !membersLoaded ||
          !hasPaidUsagePack ||
          (hasPendingChange && !hasScheduledDowngrade) ||
          previewing
        }
        onClick={() => {
          detach(onPreview(), Reason.DomCallback);
        }}
      >
        {managedSubscriptionActionLabel({
          previewing,
          restoresScheduledDowngrade,
        })}
      </Button>
    </div>
  );
}

function ManagedSubscriptionOrderSummary({
  dataReady,
  defaultUsage,
  management,
  members,
  plan,
  selections,
}: ManagedSubscriptionOrderSummaryProps & {
  readonly dataReady: boolean;
  readonly defaultUsage: MemberUsageSelection;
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
  } = managedSubscriptionChangeState({ management, members, plan, selections });
  const hasSubscriptionAction =
    (hasConfigurationChange || restoresScheduledDowngrade) &&
    (!hasPendingChange || hasScheduledDowngrade);
  const { hasPaidUsagePack, memberUsagePacks } = checkoutMemberUsagePackState(
    members,
    selections,
    defaultUsage,
  );
  const scheduledDowngradeEffectiveAt =
    hasScheduledDowngrade && !hasConfigurationChange
      ? management.currentPeriodEnd
      : null;
  const downgradeNotice = scheduledDowngradeEffectiveAt ? (
    <UsagePackDowngradeNotice
      effectiveAt={scheduledDowngradeEffectiveAt}
      scheduled
    />
  ) : (
    hasDowngrade &&
    management.currentPeriodEnd && (
      <UsagePackDowngradeNotice
        className={hasSubscriptionAction ? "" : "mb-5 mt-3"}
        effectiveAt={management.currentPeriodEnd}
      />
    )
  );
  const openPreview = async (): Promise<void> => {
    if (!memberUsagePacks || !hasPaidUsagePack) {
      return;
    }
    await previewChange(
      {
        targetTier: plan.tier,
        memberUsagePacks,
      },
      pageSignal,
    );
  };
  return (
    <section
      aria-label={i18n.t(($) => {
        return $.billing.plans.usagePacks.orderSummary;
      })}
      className={scheduledDowngradeEffectiveAt ? "pb-5" : undefined}
    >
      {!hasSubscriptionAction && downgradeNotice}
      {hasPendingChange && !hasScheduledDowngrade && (
        <p className="mt-3 text-sm text-muted-foreground">
          {i18n.t(($) => {
            return $.billing.plans.usagePacks.management.processing;
          })}
        </p>
      )}
      {hasSubscriptionAction && (
        <ManagedSubscriptionActionBar
          dataReady={dataReady}
          downgradeNotice={downgradeNotice}
          error={error}
          hasPaidUsagePack={hasPaidUsagePack}
          hasPendingChange={hasPendingChange}
          hasScheduledDowngrade={hasScheduledDowngrade}
          membersLoaded={Boolean(members)}
          onPreview={openPreview}
          previewing={previewing}
          restoresScheduledDowngrade={restoresScheduledDowngrade}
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
  const comparisonRows =
    management &&
    hasUsagePackConfigurationChange(management, members, plan, selections)
      ? managedSubscriptionComparisonRows({
          computers,
          currentPlan: usagePackPlan(plans, management.tier),
          currentTotals: managedMemberUsageTotals(management, members, catalog),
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
      {/* Desktop keeps step 1's height, with any slack above the action bar.
          Keep the wrapper sticky so short viewports retain the whole action. */}
      <div className="sticky bottom-0 mt-auto">
        {management ? (
          <ManagedSubscriptionOrderSummary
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
  effectiveAt,
  canReview,
  plan,
  requested,
}: {
  readonly effectiveAt: string;
  readonly canReview: boolean;
  readonly plan: UsagePackPlan;
  readonly requested: readonly MemberUsagePack[];
}) {
  const pageSignal = useGet(pageSignal$);
  const [previewLoadable, previewMigration] = useLoadableSet(
    previewUsagePackMigration$,
  );
  const preview = useGet(usagePackMigrationPreview$);
  const previewing = previewLoadable.state === "loading" || preview !== null;
  const previewError = previewLoadable.state === "hasError";
  return (
    <section
      aria-label={i18n.t(($) => {
        return $.billing.plans.usagePacks.orderSummary;
      })}
    >
      <div className={STEP_ACTION_BAR_WITH_NOTICE}>
        <SubscriptionChangeNotice
          className=""
          description={i18n.t(($) => {
            return $.billing.plans.usagePacks.migration.confirmDescription;
          })}
          effectiveAt={effectiveAt}
        />
        {previewError && (
          <p className="text-sm text-destructive">
            {i18n.t(($) => {
              return $.billing.plans.usagePacks.migration.error;
            })}
          </p>
        )}
        <Button
          type="button"
          className="h-10 w-full text-sm font-medium"
          disabled={!canReview || previewing}
          onClick={() => {
            if (!canReview) {
              return;
            }
            detach(
              previewMigration(
                {
                  targetTier: plan.tier,
                  memberUsagePacks: requested,
                },
                pageSignal,
              ),
              Reason.DomCallback,
            );
          }}
        >
          {i18n.t(($) => {
            return $.billing.plans.usagePacks.migration.review;
          })}
        </Button>
      </div>
    </section>
  );
}

function MigrationRevisionOrderSummary({
  effectiveAt,
  hasConfigurationChange,
  canReview,
  migrationId,
  plan,
  requested,
}: {
  readonly effectiveAt: string;
  readonly hasConfigurationChange: boolean;
  readonly canReview: boolean;
  readonly migrationId: string;
  readonly plan: UsagePackPlan;
  readonly requested: readonly MemberUsagePack[];
}) {
  const pageSignal = useGet(pageSignal$);
  const [previewLoadable, previewRevision] = useLoadableSet(
    previewUsagePackMigrationRevision$,
  );
  const preview = useGet(usagePackMigrationRevisionPreview$);
  const previewing = previewLoadable.state === "loading" || preview !== null;
  const previewError = previewLoadable.state === "hasError";
  return (
    <section
      aria-label={i18n.t(($) => {
        return $.billing.plans.usagePacks.orderSummary;
      })}
    >
      {!hasConfigurationChange && (
        <SubscriptionChangeNotice
          description={i18n.t(($) => {
            return $.billing.plans.usagePacks.migration.confirmDescription;
          })}
          effectiveAt={effectiveAt}
        />
      )}
      {hasConfigurationChange && (
        <div className={STEP_ACTION_BAR_WITH_NOTICE}>
          <SubscriptionChangeNotice
            className=""
            description={i18n.t(($) => {
              return $.billing.plans.usagePacks.migration.confirmDescription;
            })}
            effectiveAt={effectiveAt}
          />
          {previewError && (
            <p className="text-sm text-destructive">
              {i18n.t(($) => {
                return $.billing.plans.usagePacks.migration.error;
              })}
            </p>
          )}
          <Button
            type="button"
            className="h-10 w-full text-sm font-medium"
            disabled={!canReview || previewing}
            onClick={() => {
              if (!canReview) {
                return;
              }
              detach(
                previewRevision(
                  {
                    migrationId,
                    targetTier: plan.tier,
                    memberUsagePacks: requested,
                  },
                  pageSignal,
                ),
                Reason.DomCallback,
              );
            }}
          >
            {i18n.t(($) => {
              return $.billing.plans.usagePacks.migration.review;
            })}
          </Button>
        </div>
      )}
    </section>
  );
}

function MigrationReviewDialog({
  totals,
}: {
  readonly totals: MemberUsageTotals;
}) {
  const pageSignal = useGet(pageSignal$);
  const preview = useGet(usagePackMigrationPreview$);
  const [confirmLoadable, confirmMigration] = useLoadableSet(
    confirmBillingMigration$,
  );
  const confirming = confirmLoadable.state === "loading";
  const error = confirmLoadable.state === "hasError";
  const handleConfirm = async (): Promise<void> => {
    if (!preview) {
      return;
    }
    await confirmMigration(preview.migrationId, pageSignal);
  };
  return preview ? (
    <MigrationReviewStepContent
      confirming={confirming}
      error={error}
      onConfirm={handleConfirm}
      preview={preview}
      totals={totals}
    />
  ) : null;
}

function MigrationRevisionReviewDialog({
  memberUsagePacks,
  migrationId,
  totals,
}: {
  readonly memberUsagePacks: readonly MemberUsagePack[] | undefined;
  readonly migrationId: string;
  readonly totals: MemberUsageTotals;
}) {
  const pageSignal = useGet(pageSignal$);
  const preview = useGet(usagePackMigrationRevisionPreview$);
  const [confirmLoadable, confirmRevision] = useLoadableSet(
    confirmBillingMigrationRevision$,
  );
  const confirming = confirmLoadable.state === "loading";
  const error = confirmLoadable.state === "hasError";
  const handleConfirm = async (): Promise<void> => {
    if (!preview || !memberUsagePacks) {
      return;
    }
    await confirmRevision(
      {
        migrationId,
        targetTier: preview.targetTier,
        memberUsagePacks,
      },
      pageSignal,
    );
  };
  return preview && memberUsagePacks ? (
    <MigrationReviewStepContent
      confirming={confirming}
      error={error}
      onConfirm={handleConfirm}
      preview={preview}
      totals={totals}
    />
  ) : null;
}

function MigrationReviewStepContent({
  confirming,
  error,
  onConfirm,
  preview,
  totals,
}: {
  readonly confirming: boolean;
  readonly error: boolean;
  readonly onConfirm: () => Promise<void>;
  readonly preview:
    | UsagePackMigrationPreviewResponse
    | UsagePackMigrationRevisionPreviewResponse;
  readonly totals: MemberUsageTotals;
}) {
  const plans = useUsagePackPlans();
  return (
    <div className="flex flex-1 flex-col gap-5">
      <p className="text-[13px] text-muted-foreground">
        {i18n.t(($) => {
          return $.billing.plans.usagePacks.migration.reviewDescription;
        })}
      </p>
      <ManagedSubscriptionSummaryDetails
        monthlyTotalCents={preview.nextRecurringAmountCents}
        plan={usagePackPlan(plans, preview.targetTier)}
        totals={{
          bonusCredits: preview.bonusCredits,
          totalCredits: preview.totalCredits,
          totalUsd: totals.totalUsd,
        }}
      />
      <div className={STEP_ACTION_BAR_WITH_NOTICE}>
        <SubscriptionChangeNotice
          className=""
          description={i18n.t(($) => {
            return $.billing.plans.usagePacks.migration.confirmDescription;
          })}
          effectiveAt={preview.effectiveAt}
        />
        {error && (
          <p className="text-sm text-destructive">
            {i18n.t(($) => {
              return $.billing.plans.usagePacks.migration.error;
            })}
          </p>
        )}
        <Button
          type="button"
          className="h-10 w-full text-sm font-medium"
          disabled={confirming}
          onClick={() => {
            detach(onConfirm(), Reason.DomCallback);
          }}
        >
          {confirming
            ? i18n.t(($) => {
                return $.billing.common.updating;
              })
            : i18n.t(($) => {
                return $.billing.common.confirm;
              })}
        </Button>
      </div>
    </div>
  );
}

interface MigrationPlanComparisonProps {
  readonly computers: boolean;
  readonly currentAmountCents: number;
  readonly formats: UsagePackFormats;
  readonly nextAmountCents: number;
  readonly nextTotals: MemberUsageTotals;
  readonly sourceTier: UsagePackPlanTier;
  readonly targetTier: UsagePackPlanTier;
}

function migrationPlanComparisonRows({
  computers,
  currentAmountCents,
  formats,
  nextAmountCents,
  nextTotals,
  sourceTier,
  targetTier,
}: MigrationPlanComparisonProps): readonly SubscriptionComparisonRow[] {
  const rows: readonly SubscriptionComparisonRow[] = [
    {
      label: i18n.t(($) => {
        return $.billing.plans.usagePacks.planStep;
      }),
      current: (
        <span className="inline-flex items-center justify-end gap-1.5">
          <span>{planName(sourceTier)}</span>
          <Badge className="text-[10px] font-medium text-muted-foreground">
            {i18n.t(($) => {
              return $.billing.plans.legacy;
            })}
          </Badge>
        </span>
      ),
      next: planName(targetTier),
      changed: true,
    },
    {
      label: i18n.t(($) => {
        return $.billing.plans.usagePacks.memberPackages;
      }),
      current: formats.usdWhole.format(0),
      next: formats.usdWhole.format(nextTotals.totalUsd),
      changed: nextTotals.totalUsd !== 0,
    },
    {
      label: i18n.t(($) => {
        return computers
          ? $.computers.limit
          : $.billing.plans.usagePacks.concurrentSlots;
      }),
      current: formats.number.format(planConcurrentSlots(sourceTier)),
      next: formats.number.format(planConcurrentSlots(targetTier)),
      changed:
        planConcurrentSlots(sourceTier) !== planConcurrentSlots(targetTier),
    },
    {
      label: i18n.t(($) => {
        return $.billing.plans.usagePacks.purchasedCredits;
      }),
      current: formats.number.format(legacyPlanMonthlyCredits(sourceTier)),
      next: formats.number.format(
        nextTotals.totalCredits - nextTotals.bonusCredits,
      ),
      changed:
        legacyPlanMonthlyCredits(sourceTier) !==
        nextTotals.totalCredits - nextTotals.bonusCredits,
    },
    {
      label: i18n.t(($) => {
        return $.billing.plans.usagePacks.bonusCredits;
      }),
      current: formats.number.format(0),
      next: formats.number.format(nextTotals.bonusCredits),
      changed: nextTotals.bonusCredits !== 0,
    },
    {
      label: i18n.t(($) => {
        return $.billing.plans.usagePacks.monthlyTotal;
      }),
      current: i18n.t(
        ($) => {
          return $.billing.plans.pricePerMonth;
        },
        { price: formats.usdWhole.format(currentAmountCents / 100) },
      ),
      next: i18n.t(
        ($) => {
          return $.billing.plans.pricePerMonth;
        },
        { price: formats.usdWhole.format(nextAmountCents / 100) },
      ),
      changed: currentAmountCents !== nextAmountCents,
    },
  ];

  return rows;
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
  if (!catalog) {
    return <div className="m-5 flex-1 animate-pulse rounded-xl bg-muted/40" />;
  }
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
  readonly plans: ReturnType<typeof useUsagePackPlans>;
  readonly catalog: readonly MemberUsagePackOption[] | null;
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
      comparisonRows: migrationPlanComparisonRows({
        computers,
        currentAmountCents: (sourceTier === "pro" ? 20 : 200) * 100,
        formats,
        nextAmountCents: (plan.basePriceUsd + totals.totalUsd) * 100,
        nextTotals: totals,
        sourceTier,
        targetTier: plan.tier,
      }),
      hasConfigurationChange: false,
      requested,
      revising: false,
    };
  }
  const hasConfigurationChange =
    members !== undefined &&
    migrationConfigurationChanged(configuration, plan.tier, requested);
  const revisionRows = catalog
    ? managedSubscriptionComparisonRows({
        computers,
        currentPlan: usagePackPlan(plans, configuration.tier),
        currentTotals: migrationConfigurationTotals(configuration, catalog),
        formats,
        plan,
        totals,
      })
    : [];
  return {
    comparisonRows: hasConfigurationChange ? revisionRows : undefined,
    hasConfigurationChange,
    requested,
    revising: true,
  };
}

function UsagePackMigrationConfigurationStep({
  catalog,
  configuration,
  defaultUsage,
  effectiveAt,
  members,
  migrationId,
  plan,
  totals,
  viewState,
}: {
  readonly catalog: readonly MemberUsagePackOption[] | null;
  readonly configuration: UsagePackMigrationConfiguration | null;
  readonly defaultUsage: MemberUsageSelection;
  readonly effectiveAt: string;
  readonly members: readonly MemberDisplay[] | undefined;
  readonly migrationId: string | null;
  readonly plan: UsagePackPlan;
  readonly totals: MemberUsageTotals;
  readonly viewState: MigrationConfigurationViewState;
}) {
  const usagePackPricingPageRef = useSet(usagePackPricingPageRef$);
  const canReview = hasPaidMemberUsagePack(viewState.requested);
  return (
    <div
      className="flex flex-col gap-5 outline-none flex-1"
      ref={usagePackPricingPageRef}
      role="group"
      tabIndex={-1}
    >
      {!catalog ? (
        <div className="h-80 animate-pulse rounded-xl bg-muted/40" />
      ) : (
        <>
          <MemberUsageConfiguration
            catalog={catalog}
            comparisonRows={viewState.comparisonRows}
            defaultUsage={defaultUsage}
            management={null}
            members={members}
            plan={plan}
            totals={totals}
          />
          <div className="mt-auto">
            {members && !canReview && (
              <p className="text-sm text-muted-foreground">
                {i18n.t(($) => {
                  return $.billing.plans.usagePacks.paidPackageRequired;
                })}
              </p>
            )}
            {configuration && migrationId ? (
              <MigrationRevisionOrderSummary
                effectiveAt={effectiveAt}
                hasConfigurationChange={viewState.hasConfigurationChange}
                canReview={canReview}
                migrationId={migrationId}
                plan={plan}
                requested={viewState.requested}
              />
            ) : (
              <MigrationOrderSummary
                effectiveAt={effectiveAt}
                canReview={canReview}
                plan={plan}
                requested={viewState.requested}
              />
            )}
          </div>
        </>
      )}
    </div>
  );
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
  const migrationRevisionPreview = useGet(usagePackMigrationRevisionPreview$);
  const numberFormat = useGet(numberFormat$);
  const usdWholeFormat = useGet(usdWholeFormat$);
  const catalogLoadable = useLoadable(memberUsagePackOptionsAsync$);
  const catalog =
    catalogLoadable.state === "hasData" ? catalogLoadable.data : null;
  const plans = useUsagePackPlans();
  const plan = plans.find((candidate) => {
    return candidate.tier === targetTier;
  });
  if (!plan) {
    throw new Error(`Usage pack migration plan is missing for ${targetTier}`);
  }
  const totals = catalog
    ? memberUsageTotals(members ?? [], selections, catalog, defaultUsage)
    : { bonusCredits: 0, totalCredits: 0, totalUsd: 0 };
  const viewState = migrationConfigurationViewState({
    computers,
    plans,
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
  if (viewState.revising && migrationId && migrationRevisionPreview) {
    return (
      <MigrationRevisionReviewDialog
        memberUsagePacks={members ? viewState.requested : undefined}
        migrationId={migrationId}
        totals={totals}
      />
    );
  }
  if (!viewState.revising && migrationPreview) {
    return <MigrationReviewDialog totals={totals} />;
  }
  return (
    <UsagePackMigrationConfigurationStep
      catalog={catalog}
      configuration={configuration}
      defaultUsage={defaultUsage}
      effectiveAt={effectiveAt}
      members={members}
      migrationId={migrationId}
      plan={plan}
      totals={totals}
      viewState={viewState}
    />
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
  const migrationRevisionPreview = useGet(usagePackMigrationRevisionPreview$);
  const closeMigrationPreview = useSet(closeUsagePackMigrationPreview$);
  const closeMigrationRevisionPreview = useSet(
    closeUsagePackMigrationRevisionPreview$,
  );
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
  const revising =
    scheduledConfiguration !== null && migration.migrationId !== null;
  const reviewing =
    configuring &&
    (revising ? migrationRevisionPreview !== null : migrationPreview !== null);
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
        reviewing
          ? revising
            ? closeMigrationRevisionPreview
            : closeMigrationPreview
          : configuring
            ? onBack
            : undefined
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

export function UsagePackPricingContent({
  checkoutAllowed,
  currentTier,
  grantedPlanCheckoutAllowed,
  onReplaceCancellationWithPro,
}: {
  readonly checkoutAllowed: boolean;
  readonly currentTier: BillingTier;
  readonly grantedPlanCheckoutAllowed: boolean;
  readonly onReplaceCancellationWithPro?: () => void;
}) {
  const selectedPlanTier = useGet(selectedUsagePackPlan$);
  const setSelectedPlan = useSet(setSelectedUsagePackPlan$);
  const setMemberUsageSelections = useSet(setMemberUsageSelections$);
  const changePreview = useGet(usagePackSubscriptionChangePreview$);
  const closePreview = useSet(closeUsagePackSubscriptionChangePreview$);
  const catalogLoadable = useLoadable(memberUsagePackOptionsAsync$);
  const managementLoadable = useLastLoadable(usagePackManagementAsync$);
  const catalog =
    catalogLoadable.state === "hasData" ? catalogLoadable.data : null;
  const management =
    managementLoadable.state === "hasData" ? managementLoadable.data : null;
  const managementLoaded =
    (currentTier !== "pro" && currentTier !== "team") ||
    managementLoadable.state === "hasData";
  const plans = useUsagePackPlans();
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
  return (
    <PricingStepContent
      flush={!selectedPlan}
      step={reviewing ? 3 : selectedPlan ? 2 : 1}
      total={management === null ? 2 : 3}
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
      {!catalog || !managementLoaded ? (
        <div
          className={`flex-1 animate-pulse rounded-xl bg-muted/40 ${
            selectedPlan ? "mb-5" : "m-5"
          }`}
        />
      ) : selectedPlan ? (
        <PackageConfigurationStep
          catalog={catalog}
          configuresGrantedPlan={
            grantedPlanCheckoutAllowed && currentTier === selectedPlan.tier
          }
          management={management}
          plan={selectedPlan}
          preview={preview}
        />
      ) : (
        <PlanSelectionStep
          catalog={catalog}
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
          resolveAction={(targetTier) => {
            return usagePackPlanAction(
              checkoutAllowed,
              grantedPlanCheckoutAllowed,
              currentTier,
              management?.tier ?? null,
              targetTier,
            );
          }}
        />
      )}
    </PricingStepContent>
  );
}
