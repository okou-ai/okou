import type { MouseEvent } from "react";
import { useGet, useLastLoadable, useLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { ChevronDown, MessageCircle } from "lucide-react";
import type { OrgMember } from "@okouai/api-contracts/contracts/org-members";
import type {
  UsageRecordKind,
  UsageRecordRange,
  UsageRecordResponse,
  UsageRecordRow,
} from "@okouai/api-contracts/contracts/usage-record";
import type { UsageMembersResponse } from "@okouai/api-contracts/contracts/usage";
import {
  Button,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
} from "@okouai/ui";
import { TooltipProvider } from "@okouai/ui/components/ui/tooltip";
import {
  loadMoreUsageRecord$,
  mountPersonalUsage$,
  myUsageRecordAsync$,
  teamMemberUsageAsync$,
} from "../../../../signals/okou-page/settings/personal-usage-record.ts";
import {
  compactNumberFormat$,
  monthDayFormat$,
  monthDayYearFormat$,
  numberFormat$,
} from "../../../../signals/locale-formatters.ts";
import { pageSignal$ } from "../../../../signals/page-signal.ts";
import { detach, Reason } from "../../../../signals/utils.ts";
import { orgMembers$ } from "../../../../signals/external/org-members.ts";
import { closeSettingsModal$ } from "../../../../signals/okou-page/settings/settings-dialog.ts";
import { nowDate } from "../../../../lib/time.ts";
import { Link } from "../../../router/link.tsx";
import { shouldHandleLinkClick } from "../../../router/link-click.ts";
import { MemberUsageTable } from "../org-manage/org-usage-tab.tsx";
import { emptyUsageImg } from "../../platform-assets.ts";
import { useTranslation } from "react-i18next";
import { i18n } from "../../../../i18n/index.ts";
import {
  UsageBreakdownBar,
  USAGE_KIND_META,
  usageKindLabel,
} from "../usage-breakdown-bar.tsx";

const RANGE_OPTIONS = [
  "today",
  "yesterday",
  "24h",
  "7d",
  "billingPeriod",
] as const satisfies readonly UsageRecordRange[];

// Row divider is an inset hairline (pseudo-element with horizontal margin) so
// it doesn't run edge-to-edge into the card border. The row itself is no longer
// clickable — only the title text is — so there's no row-wide hover fill.
const ROW_CLASS =
  "relative px-5 py-3.5 [&:not(:first-child)]:before:absolute [&:not(:first-child)]:before:inset-x-5 [&:not(:first-child)]:before:top-0 [&:not(:first-child)]:before:border-t [&:not(:first-child)]:before:border-border/50 [&:not(:first-child)]:before:content-['']";

// Dotted-underline link affordance for navigable titles. leading-6 keeps the line box
// tall enough that the offset-4 underline isn't clipped by `truncate`'s
// overflow-hidden. inline-block + max-w-full keeps the hover fill hugging the
// title text (not the whole row), truncating long titles; the chip padding /
// negative margin are right-only (-mr-1.5/pr-1.5) so the hover chip's left edge
// stays flush with the title text and the breakdown bar below. The keyboard
// focus ring is inset so the list card's overflow-hidden cannot clip it.
const TITLE_LINK_CLASS =
  "inline-block max-w-full -mr-1.5 truncate rounded-md pr-1.5 py-1 text-sm leading-6 font-medium text-foreground decoration-dotted underline decoration-foreground/40 decoration-[1px] underline-offset-4 transition-colors hover:bg-state-hover hover:decoration-foreground focus-visible:bg-state-hover focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-ring";

type UsageRecordLoadable =
  | { readonly state: "loading" }
  | { readonly state: "hasError" }
  | { readonly state: "hasData"; readonly data: UsageRecordResponse };

type UsageMembersLoadable =
  | { readonly state: "loading" }
  | { readonly state: "hasError" }
  | { readonly state: "hasData"; readonly data: UsageMembersResponse };

function formatDate(
  iso: string,
  monthDayFormat: Intl.DateTimeFormat,
  monthDayYearFormat: Intl.DateTimeFormat,
): string {
  const date = new Date(iso);
  const sameYear = date.getFullYear() === nowDate().getFullYear();
  return (sameYear ? monthDayFormat : monthDayYearFormat).format(date);
}

function rangeLabel(range: UsageRecordRange): string {
  switch (range) {
    case "today": {
      return i18n.t(($) => {
        return $.usage.range.today;
      });
    }
    case "yesterday": {
      return i18n.t(($) => {
        return $.usage.range.yesterday;
      });
    }
    case "24h": {
      return i18n.t(($) => {
        return $.usage.range.last24Hours;
      });
    }
    case "7d": {
      return i18n.t(($) => {
        return $.usage.range.last7Days;
      });
    }
    case "billingPeriod": {
      return i18n.t(($) => {
        return $.usage.range.billingPeriod;
      });
    }
  }
}

function usageRowKey(row: UsageRecordRow): string {
  return `${row.threadId ?? row.lastActivityAt}:${row.member?.userId ?? "mine"}`;
}

export function UsageRangeSelect({
  value,
  onChange,
}: {
  value: UsageRecordRange;
  onChange: (range: UsageRecordRange) => void;
}) {
  useTranslation();
  return (
    <DropdownMenu>
      <DropdownMenuTrigger
        render={
          <Button
            variant="neutral"
            size="sm"
            className="h-9 shrink-0 rounded-lg"
          />
        }
      >
        {rangeLabel(value)}
        <ChevronDown size={14} className="ml-1.5 text-muted-foreground" />
      </DropdownMenuTrigger>
      <DropdownMenuContent align="end" className="w-44">
        {RANGE_OPTIONS.map((option) => {
          return (
            <DropdownMenuItem
              key={option}
              onClick={() => {
                onChange(option);
              }}
            >
              {rangeLabel(option)}
            </DropdownMenuItem>
          );
        })}
      </DropdownMenuContent>
    </DropdownMenu>
  );
}

function UsageRow({ row, max }: { row: UsageRecordRow; max: number }) {
  const { t } = useTranslation();
  const closeSettings = useSet(closeSettingsModal$);
  const monthDayFormat = useGet(monthDayFormat$);
  const monthDayYearFormat = useGet(monthDayYearFormat$);
  const compactNumberFormat = useGet(compactNumberFormat$);
  const label = row.threadId
    ? t(($) => {
        return $.usage.records.thread;
      })
    : t(($) => {
        return $.usage.records.unavailableThread;
      });
  const title = row.threadId
    ? row.title && row.title.length > 0
      ? row.title
      : t(($) => {
          return $.usage.records.untitled;
        })
    : t(($) => {
        return $.usage.records.unavailableThread;
      });

  const closeOnNavigate = (e: MouseEvent<HTMLAnchorElement>) => {
    if (!shouldHandleLinkClick(e)) {
      return;
    }
    closeSettings();
  };
  const credits = compactNumberFormat.format(row.credits);

  // Only a recoverable thread title is a navigation target. Historical usage
  // without a thread stays visible but cannot fabricate a destination.
  const titleLink = row.threadId
    ? {
        pathname: "/chats/:threadId" as const,
        options: { pathParams: { threadId: row.threadId } },
      }
    : null;

  const titleNode = titleLink ? (
    // Wrapper reserves the flex space so date/credits stay right-aligned, while
    // the inner link only grows to the text width — keeping the hover fill tight.
    // flex (not block) so the inline-block link doesn't add a line-box descender
    // strut, which would make this column taller than the square icon and leave
    // the bar's bottom edge unaligned with the icon.
    <span className="flex min-w-0 flex-1 items-center">
      <Link
        pathname={titleLink.pathname}
        options={titleLink.options}
        className={TITLE_LINK_CLASS}
        onClick={closeOnNavigate}
      >
        {title}
      </Link>
    </span>
  ) : (
    <span className="min-w-0 flex-1 truncate text-sm font-medium text-foreground">
      {title}
    </span>
  );

  return (
    <div className={ROW_CLASS}>
      <div className="flex min-w-0 items-center gap-3">
        <span
          aria-label={label}
          className="flex h-12 w-12 shrink-0 items-center justify-center rounded-lg bg-muted/50 text-muted-foreground"
        >
          <MessageCircle size={20} />
        </span>
        <span className="min-w-0 flex-1">
          <span className="flex min-h-8 min-w-0 items-center gap-3">
            {titleNode}
            <span className="shrink-0 text-right text-xs text-muted-foreground tabular-nums">
              {formatDate(
                row.lastActivityAt,
                monthDayFormat,
                monthDayYearFormat,
              )}
            </span>
            <span className="shrink-0 whitespace-nowrap text-right text-sm font-medium text-foreground tabular-nums">
              {credits}
            </span>
          </span>
          {row.member ? (
            <span className="mt-0.5 block truncate text-xs text-muted-foreground">
              {row.member.email}
            </span>
          ) : null}
          <UsageBreakdownBar
            credits={row.credits}
            breakdown={row.breakdown}
            max={max}
          />
        </span>
      </div>
    </div>
  );
}

function UsageRecordSkeleton() {
  return (
    <div className="overflow-hidden rounded-xl bg-card border border-surface-border">
      {[0, 1, 2].map((i) => {
        return (
          <div
            key={i}
            className="flex animate-pulse items-center gap-3 px-5 py-3.5 [&:not(:first-child)]:border-t [&:not(:first-child)]:border-border/50"
          >
            <span className="h-8 w-8 rounded-lg bg-muted/40" />
            <span className="min-w-0 flex-1">
              <span className="block h-4 w-40 rounded bg-muted/50" />
              <span className="mt-2 block h-2 w-full rounded bg-muted/30" />
            </span>
            <span className="h-4 w-12 rounded bg-muted/40" />
          </div>
        );
      })}
    </div>
  );
}

function emptyTitle(range: UsageRecordRange): string {
  if (range === "billingPeriod") {
    return i18n.t(($) => {
      return $.usage.records.empty.billingPeriodTitle;
    });
  }
  return i18n.t(($) => {
    return $.usage.records.empty.rangeTitle;
  });
}

// The list, the skeleton, and this share the same card so switching ranges does
// not change the shape of the section.
function UsageRecordEmpty({
  title,
  description,
}: {
  title: string;
  description: string;
}) {
  return (
    <div
      className="flex flex-col items-center rounded-xl bg-card px-6 py-12 text-center border border-surface-border"
      data-testid="usage-records-empty"
    >
      <img
        src={emptyUsageImg}
        alt=""
        role="presentation"
        loading="lazy"
        className="h-24 w-36 object-contain"
      />
      <p className="mt-3 text-sm font-medium text-foreground">{title}</p>
      <p className="mt-1 max-w-sm text-sm text-muted-foreground">
        {description}
      </p>
    </div>
  );
}

// Summary + type legend above the list. The credit total is range-wide (from
// the server), so it stays correct as more pages load in.
function UsageRecordSummary({
  count,
  totalCredits,
}: {
  count: number;
  totalCredits: number;
}) {
  const { t } = useTranslation();
  const numberFormat = useGet(numberFormat$);
  const compactNumberFormat = useGet(compactNumberFormat$);
  const kinds = Object.keys(USAGE_KIND_META) as UsageRecordKind[];
  const threads = t(
    ($) => {
      return $.usage.units.thread;
    },
    {
      count,
      value: numberFormat.format(count),
    },
  );
  const credits = t(
    ($) => {
      return $.usage.units.credit;
    },
    {
      count: totalCredits,
      value: compactNumberFormat.format(totalCredits),
    },
  );
  return (
    <div className="flex flex-wrap items-center justify-between gap-x-4 gap-y-2 px-5 py-3.5">
      <p className="text-sm text-muted-foreground">
        <span className="font-medium text-foreground tabular-nums">
          {threads}
        </span>{" "}
        · {credits}
      </p>
      <div className="flex flex-wrap items-center gap-x-3.5 gap-y-1.5">
        {kinds.map((kind) => {
          return (
            <span
              key={kind}
              className="flex items-center gap-1.5 text-xs text-muted-foreground"
            >
              <span
                className={`${USAGE_KIND_META[kind].color} h-2 w-2 shrink-0 rounded-full`}
              />
              {usageKindLabel(kind)}
            </span>
          );
        })}
      </div>
    </div>
  );
}

function UsageRecordList({ data }: { data: UsageRecordResponse }) {
  const { t } = useTranslation();
  const [paging, loadMore] = useLoadableSet(loadMoreUsageRecord$);
  const pageSignal = useGet(pageSignal$);
  const maxCredits = Math.max(
    1,
    ...data.rows.map((row) => {
      return row.credits;
    }),
  );

  return (
    <div className="flex flex-col gap-3">
      <TooltipProvider delay={100}>
        <div className="overflow-hidden rounded-xl bg-card border border-surface-border">
          <UsageRecordSummary
            count={data.pagination.total}
            totalCredits={data.totalCredits}
          />
          {data.rows.map((row) => {
            return (
              <UsageRow key={usageRowKey(row)} row={row} max={maxCredits} />
            );
          })}
        </div>
      </TooltipProvider>
      {data.rows.length < data.pagination.total && (
        <div className="flex justify-center">
          <Button
            type="button"
            variant="ghost"
            disabled={paging.state === "loading"}
            size="sm"
            className="h-9 rounded-lg text-muted-foreground hover:bg-state-hover hover:text-foreground"
            onClick={() => {
              detach(
                loadMore(pageSignal),
                Reason.DomCallback,
                "personal usage record paging",
              );
            }}
          >
            {t(($) => {
              return $.usage.records.loadMore;
            })}
          </Button>
        </div>
      )}
    </div>
  );
}

function UsageRecordContent({
  loadable,
  range,
}: {
  loadable: UsageRecordLoadable;
  range: UsageRecordRange;
}) {
  const { t } = useTranslation();
  const mount = useSet(mountPersonalUsage$);
  return (
    <section ref={mount} className="flex flex-col gap-4">
      {loadable.state === "loading" && <UsageRecordSkeleton />}
      {loadable.state === "hasError" && (
        <p className="text-sm text-muted-foreground" role="alert">
          {t(($) => {
            return $.usage.records.loadError;
          })}
        </p>
      )}
      {loadable.state === "hasData" &&
        (loadable.data.rows.length === 0 ? (
          <UsageRecordEmpty
            title={emptyTitle(range)}
            description={t(($) => {
              return $.usage.records.empty.description;
            })}
          />
        ) : (
          <UsageRecordList data={loadable.data} />
        ))}
    </section>
  );
}

function TeamMemberUsageContent({
  loadable,
  range,
}: {
  loadable: UsageMembersLoadable;
  range: UsageRecordRange;
}) {
  const { t } = useTranslation();
  const membersLoadable = useLoadable(orgMembers$);
  const orgMembersList =
    membersLoadable.state === "hasData" ? membersLoadable.data : [];
  const memberMap = new Map<string, OrgMember>(
    orgMembersList.map((member) => {
      return [member.userId, member];
    }),
  );

  return (
    <section className="flex flex-col gap-4">
      {loadable.state === "loading" && <UsageRecordSkeleton />}
      {loadable.state === "hasError" && (
        <p className="text-sm text-muted-foreground" role="alert">
          {t(($) => {
            return $.usage.records.teamLoadError;
          })}
        </p>
      )}
      {loadable.state === "hasData" &&
        (!loadable.data.period ? (
          <UsageRecordEmpty
            title={t(($) => {
              return $.usage.records.empty.noBillingPeriodTitle;
            })}
            description={t(($) => {
              return $.usage.records.empty.noBillingPeriodDescription;
            })}
          />
        ) : loadable.data.members.length === 0 ? (
          <UsageRecordEmpty
            title={emptyTitle(range)}
            description={t(($) => {
              return $.usage.records.empty.teamDescription;
            })}
          />
        ) : (
          <MemberUsageTable
            members={loadable.data.members}
            memberMap={memberMap}
          />
        ))}
    </section>
  );
}

export function PersonalUsageRecord({ range }: { range: UsageRecordRange }) {
  const loadable = useLastLoadable(myUsageRecordAsync$);
  return <UsageRecordContent loadable={loadable} range={range} />;
}

export function TeamUsageRecord({ range }: { range: UsageRecordRange }) {
  const loadable = useLastLoadable(teamMemberUsageAsync$);
  return <TeamMemberUsageContent loadable={loadable} range={range} />;
}
