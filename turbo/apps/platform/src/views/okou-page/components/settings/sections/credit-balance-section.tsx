import { recordBillingEntry$ } from "../../../../../signals/billing-attribution.ts";
import type { ReactNode } from "react";
import { useGet, useLastResolved, useLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import type { OrgMember } from "@okouai/api-contracts/contracts/org-members";
import type { UsagePackCreditsResponse } from "@okouai/api-contracts/contracts/billing";
import { ArrowRight, ChevronRight, Loader2, Users } from "lucide-react";
import {
  Button,
  Dialog,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
} from "@okouai/ui";
import {
  Tooltip,
  TooltipContent,
  TooltipProvider,
  TooltipTrigger,
} from "@okouai/ui/components/ui/tooltip";
import {
  CreditAdditionTable,
  CreditBalanceCard,
  CreditSegmentBar,
  type CreditAddition,
  type CreditBarSegment,
} from "../../org-manage/org-usage-tab.tsx";
import { UserAvatar } from "../../../../components/avatar.tsx";
import { isOrgAdmin$ } from "../../../../../signals/org.ts";
import {
  monthDayYearFormat$,
  numberFormat$,
} from "../../../../../signals/locale-formatters.ts";
import { pageSignal$ } from "../../../../../signals/page-signal.ts";
import { orgMembers$ } from "../../../../../signals/external/org-members.ts";
import { usagePackCreditsAsync$ } from "../../../../../signals/okou-page/billing.ts";
import { orgPlanCapabilities$ } from "../../../../../signals/okou-page/org-plan-capabilities.ts";
import {
  openSettingsUsagePackConfiguration$,
  settingsDialogSignal$,
  setSettingsActiveSection$,
} from "../../../../../signals/okou-page/settings/settings-dialog.ts";
import {
  requestBuyCreditsScroll$,
  setBillingSubPage$,
} from "../../../../../signals/okou-page/settings/workspace-settings-state.ts";
import {
  closeUsagePackMembersDialog$,
  completeUsagePackMembersDialogClose$,
  openUsagePackMembersDialog$,
  toggleUsagePackMemberAdditions$,
  usagePackMemberAdditionsExpandedMemberId$,
  usagePackMembersDialogOpen$,
} from "../../../../../signals/okou-page/settings/personal-usage-record.ts";
import { detach, Reason } from "../../../../../signals/utils.ts";

type UsagePackMemberCredit = NonNullable<
  UsagePackCreditsResponse["memberCredits"]
>[number];

function earliestExpiry(
  data: UsagePackCreditsResponse,
  grantType: "purchased" | "bonus",
): string | undefined {
  return data.creditGrants
    .filter((grant) => {
      return grant.grantType === grantType;
    })
    .map((grant) => {
      return grant.expiresAt;
    })
    .sort()[0];
}

function useUsagePackBreakdown(
  data: UsagePackCreditsResponse,
  testIdPrefix: string,
): {
  readonly segments: readonly CreditBarSegment[];
  readonly additions: readonly CreditAddition[];
} {
  const { t } = useTranslation();
  const dateFormat = useGet(monthDayYearFormat$);
  const numberFormat = useGet(numberFormat$);
  const purchasedLabel = t(($) => {
    return $.billing.usage.usagePack.purchased;
  });
  const bonusLabel = t(($) => {
    return $.billing.usage.usagePack.bonus;
  });
  const rawSegments = [
    {
      key: "purchased" as const,
      credits: data.purchasedCredits,
      label: purchasedLabel,
      color: "bg-credit-plan-pro",
    },
    {
      key: "bonus" as const,
      credits: data.bonusCredits,
      label: bonusLabel,
      color: "bg-credit-promotional",
    },
  ];
  const segments: readonly CreditBarSegment[] = rawSegments
    .filter((segment) => {
      return segment.credits > 0;
    })
    .map((segment) => {
      const expiresAt = earliestExpiry(data, segment.key);
      const description = expiresAt
        ? t(
            ($) => {
              return $.billing.usage.expires;
            },
            { date: dateFormat.format(new Date(expiresAt)) },
          )
        : undefined;
      const formattedCredits = numberFormat.format(segment.credits);
      return {
        key: segment.key,
        credits: segment.credits,
        label: segment.label,
        color: segment.color,
        description,
        testId: `${testIdPrefix}-${segment.key}`,
        ariaLabel: description
          ? `${segment.label} — ${formattedCredits}. ${description}`
          : `${segment.label} — ${formattedCredits}`,
      };
    });
  const additions: readonly CreditAddition[] = data.creditGrants.map(
    (grant) => {
      return {
        ...grant,
        label: grant.grantType === "purchased" ? purchasedLabel : bonusLabel,
      };
    },
  );
  return { segments, additions };
}

function UsagePackCreditDetails({ data }: { data: UsagePackCreditsResponse }) {
  const { segments, additions } = useUsagePackBreakdown(
    data,
    "usage-pack-credit",
  );
  return (
    <>
      <CreditSegmentBar
        barTestId="usage-pack-credit-bar"
        segments={segments}
        total={data.totalCredits}
      />
      <CreditAdditionTable
        grants={additions}
        testIdPrefix="usage-pack-credit-grants"
      />
    </>
  );
}

function UsagePackCreditHeader({
  action,
  totalCredits,
}: {
  action?: ReactNode;
  totalCredits: number;
}) {
  const { t } = useTranslation();
  const numberFormat = useGet(numberFormat$);
  return (
    <div className="flex items-baseline justify-between gap-3">
      <div className="flex items-center gap-1">
        <p className="text-sm font-semibold text-foreground">
          {t(($) => {
            return $.billing.usage.usagePack.title;
          })}
        </p>
        {action}
      </div>
      <p className="text-xl font-medium tabular-nums text-foreground">
        {numberFormat.format(totalCredits)}
      </p>
    </div>
  );
}

function usagePackMemberName(member: OrgMember): string {
  const fullName = [member.firstName, member.lastName]
    .filter((part): part is string => {
      return Boolean(part);
    })
    .join(" ");
  return fullName || member.email;
}

interface UsagePackMemberRow {
  readonly member: OrgMember;
  readonly credits: UsagePackMemberCredit;
}

function UsagePackMemberHeader({
  credits,
  member,
}: {
  credits: UsagePackMemberCredit;
  member: OrgMember;
}) {
  const numberFormat = useGet(numberFormat$);
  const name = usagePackMemberName(member);
  const initial = name.charAt(0).toUpperCase();
  return (
    <div className="flex items-center justify-between gap-4">
      <div className="flex min-w-0 items-center gap-3">
        <UserAvatar imageUrl={member.imageUrl} name={name} initial={initial} />
        <div className="min-w-0">
          <p className="truncate text-sm font-medium text-foreground">{name}</p>
          {name !== member.email ? (
            <p className="truncate text-xs text-muted-foreground">
              {member.email}
            </p>
          ) : null}
        </div>
      </div>
      <p className="shrink-0 text-xl font-medium tabular-nums text-foreground">
        {numberFormat.format(credits.totalCredits)}
      </p>
    </div>
  );
}

function UsagePackMemberCreditAdditions({
  expanded,
  grants,
  memberId,
  testIdPrefix,
}: {
  expanded: boolean;
  grants: readonly CreditAddition[];
  memberId: string;
  testIdPrefix: string;
}) {
  const { t } = useTranslation();
  const toggleExpanded = useSet(toggleUsagePackMemberAdditions$);
  const creditAdditionsLabel = t(($) => {
    return $.billing.usage.creditAdditions;
  });
  if (grants.length === 0) {
    return null;
  }
  return (
    <div className="mt-4">
      <Button
        type="button"
        variant="ghost"
        size="sm"
        data-testid={`${testIdPrefix}-grants-toggle`}
        className="-mx-2 h-8 w-[calc(100%+1rem)] justify-between px-2"
        aria-expanded={expanded}
        aria-label={`${creditAdditionsLabel}: ${grants.length}`}
        onClick={() => {
          toggleExpanded(memberId);
        }}
      >
        <span className="text-sm font-semibold text-foreground">
          {creditAdditionsLabel}
        </span>
        <ChevronRight
          size={13}
          className={`shrink-0 text-muted-foreground transition-transform ${expanded ? "rotate-90" : ""}`}
        />
      </Button>
      {expanded ? (
        <div data-testid={`${testIdPrefix}-grants-expanded-row`}>
          <CreditAdditionTable
            grants={grants}
            showHeading={false}
            testIdPrefix={`${testIdPrefix}-grants`}
          />
        </div>
      ) : null}
    </div>
  );
}

function UsagePackMemberCard({ row }: { row: UsagePackMemberRow }) {
  const expandedMemberId = useGet(usagePackMemberAdditionsExpandedMemberId$);
  const { member, credits } = row;
  const testIdPrefix = `usage-pack-member-${member.userId}`;
  const { segments, additions } = useUsagePackBreakdown(credits, testIdPrefix);
  return (
    <div
      role="listitem"
      data-testid={`usage-pack-member-credit-${member.userId}`}
      className="overflow-hidden rounded-xl bg-card border border-surface-border"
    >
      <div className="px-5 py-4">
        <UsagePackMemberHeader credits={credits} member={member} />
        <CreditSegmentBar
          barTestId={`${testIdPrefix}-bar`}
          segments={segments}
          total={credits.totalCredits}
        />
        <UsagePackMemberCreditAdditions
          expanded={expandedMemberId === member.userId}
          grants={additions}
          memberId={member.userId}
          testIdPrefix={testIdPrefix}
        />
      </div>
    </div>
  );
}

function UsagePackMemberBalancesDialog({
  memberCredits,
}: {
  memberCredits: NonNullable<UsagePackCreditsResponse["memberCredits"]>;
}) {
  const { t } = useTranslation();
  const membersLoadable = useLoadable(orgMembers$);
  const settingsDialogSignal = useGet(settingsDialogSignal$);
  const open = useGet(usagePackMembersDialogOpen$);
  const openDialog = useSet(openUsagePackMembersDialog$);
  const closeDialog = useSet(closeUsagePackMembersDialog$);
  const completeClose = useSet(completeUsagePackMembersDialogClose$);
  if (
    !settingsDialogSignal ||
    membersLoadable.state !== "hasData" ||
    membersLoadable.data.length <= 1
  ) {
    return null;
  }
  const creditsByMember = new Map(
    memberCredits.map((credits) => {
      return [credits.memberId, credits] as const;
    }),
  );
  return (
    <Dialog
      open={open}
      onOpenChange={(nextOpen) => {
        if (!nextOpen) {
          closeDialog();
        }
      }}
      onOpenChangeComplete={(nextOpen) => {
        if (!nextOpen) {
          completeClose();
        }
      }}
    >
      <TooltipProvider delay={100}>
        <Tooltip>
          <TooltipTrigger
            render={
              <Button
                type="button"
                variant="ghost"
                size="icon"
                className="h-7 w-7 text-muted-foreground"
                aria-label={t(($) => {
                  return $.billing.usage.usagePack.viewMembers;
                })}
                onClick={() => {
                  openDialog(settingsDialogSignal);
                }}
              >
                <Users size={15} />
              </Button>
            }
          />
          <TooltipContent>
            {t(($) => {
              return $.billing.usage.usagePack.viewMembers;
            })}
          </TooltipContent>
        </Tooltip>
      </TooltipProvider>
      <DialogContent
        closeLabel={t(($) => {
          return $.settings.shared.close;
        })}
        maxWidth="3xl"
        contentClassName="flex flex-col gap-0 overflow-hidden p-0"
      >
        <DialogHeader className="shrink-0 border-b border-border/70 px-6 pb-4 pt-6">
          <DialogTitle>
            {t(($) => {
              return $.billing.usage.usagePack.membersTitle;
            })}
          </DialogTitle>
          <DialogDescription>
            {t(($) => {
              return $.billing.usage.usagePack.membersDescription;
            })}
          </DialogDescription>
        </DialogHeader>
        <div
          data-testid="usage-pack-members-dialog-scroll-area"
          className="min-h-0 overflow-y-auto px-6 py-5"
        >
          <div
            role="list"
            aria-label={t(($) => {
              return $.billing.usage.usagePack.members;
            })}
            className="space-y-3"
          >
            {membersLoadable.data.map((member) => {
              const credits = creditsByMember.get(member.userId) ?? {
                memberId: member.userId,
                totalCredits: 0,
                purchasedCredits: 0,
                bonusCredits: 0,
                creditGrants: [],
              };
              return (
                <UsagePackMemberCard
                  key={member.userId}
                  row={{ member, credits }}
                />
              );
            })}
          </div>
        </div>
      </DialogContent>
    </Dialog>
  );
}

function UsagePackCreditCard({ isAdmin }: { isAdmin: boolean }) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const capabilities = useLastResolved(orgPlanCapabilities$);
  const [configureLoadable, openConfiguration] = useLoadableSet(
    openSettingsUsagePackConfiguration$,
  );
  const creditsLoadable = useLoadable(usagePackCreditsAsync$);
  if (creditsLoadable.state === "hasError") {
    return null;
  }
  const data =
    creditsLoadable.state === "hasData" ? creditsLoadable.data : null;
  const configuring = configureLoadable.state === "loading";

  return (
    <div
      data-testid="usage-pack-credit-card"
      className="overflow-hidden rounded-xl bg-card px-5 py-4 border border-surface-border"
    >
      {creditsLoadable.state === "loading" && !data ? (
        <div className="space-y-2">
          <div className="h-4 w-48 animate-pulse rounded bg-muted/50" />
          <div className="h-2 w-full animate-pulse rounded-full bg-muted/40" />
        </div>
      ) : data ? (
        <>
          <UsagePackCreditHeader
            action={
              isAdmin && data.memberCredits !== undefined ? (
                <UsagePackMemberBalancesDialog
                  memberCredits={data.memberCredits}
                />
              ) : undefined
            }
            totalCredits={data.totalCredits}
          />
          <UsagePackCreditDetails data={data} />
          {isAdmin && capabilities?.showUsagePack ? (
            <div className="-mx-5 -mb-4 mt-4 flex items-center justify-end gap-3 border-t border-border px-5 py-[18px]">
              <Button
                type="button"
                variant="default"
                size="sm"
                data-testid="usage-pack-credit-configure"
                disabled={configuring}
                onClick={() => {
                  detach(
                    openConfiguration("member_packages", pageSignal),
                    Reason.DomCallback,
                  );
                }}
              >
                {configuring ? <Loader2 className="animate-spin" /> : null}
                {t(($) => {
                  return $.billing.plans.usagePacks.configurePackages;
                })}
              </Button>
            </div>
          ) : null}
        </>
      ) : null}
    </div>
  );
}

export function CreditBalanceSection() {
  const { t } = useTranslation();
  const setActiveSection = useSet(setSettingsActiveSection$);
  const signal = useGet(pageSignal$);
  const setBillingSubPage = useSet(setBillingSubPage$);
  const requestBuyCredits = useSet(requestBuyCreditsScroll$);
  const isAdmin = useLastResolved(isOrgAdmin$) ?? false;
  const goToComparePlans = () => {
    setActiveSection("billing", signal);
    // eslint-disable-next-line ccstate/no-multi-command-in-handler -- Legacy 20261218: existing multi-command handler; consolidate into a single semantic command and do not add new usages.
    setBillingSubPage(true, "credit_balance");
  };

  const recordEntry = useSet(recordBillingEntry$);
  const goToBuyCredits = () => {
    recordEntry("credit_balance");
    // eslint-disable-next-line ccstate/no-multi-command-in-handler -- Legacy 20261218: existing multi-command handler; consolidate into a single semantic command and do not add new usages.
    requestBuyCredits();
    setActiveSection("billing", signal);
  };

  const usagePackCreditCard = <UsagePackCreditCard isAdmin={isAdmin} />;

  const creditCard = (
    <CreditBalanceCard
      onBuyCredits={goToBuyCredits}
      onComparePlans={goToComparePlans}
    />
  );

  // Members see their own purchased and bonus credits. Organization
  // balances remain available to organization admins.
  if (!isAdmin) {
    return <div>{usagePackCreditCard}</div>;
  }

  return (
    <div className="flex flex-col gap-4">
      {usagePackCreditCard}
      {creditCard}
      <button
        type="button"
        data-testid="credit-balance-see-usage"
        className="flex w-fit items-center gap-1.5 rounded-md px-1 py-0.5 text-[13px] text-muted-foreground transition-colors hover:text-foreground"
        onClick={() => {
          setActiveSection("usage-records", signal);
        }}
      >
        {t(($) => {
          return $.billing.usage.seeUsageRecords;
        })}
        <ArrowRight size={13} className="shrink-0" />
      </button>
    </div>
  );
}
