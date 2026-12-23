import type { ModelProviderResponse } from "@okouai/api-contracts/contracts/model-providers";
import {
  Button,
  cn,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuRadioGroup,
  DropdownMenuRadioItem,
  DropdownMenuRadioItemIndicator,
  DropdownMenuTrigger,
  IconButton,
} from "@okouai/ui";
import { ArrowDown, ArrowUp, ArrowDownWideNarrow } from "lucide-react";
import { i18n } from "../../../../i18n/index.ts";
import { useTranslation } from "react-i18next";
import {
  fallbackSubscriptionUsage,
  subscriptionUsageDisplayWindows,
  subscriptionUsageWindowRemainingPercent,
  type SubscriptionUsageDisplayWindow,
} from "../../../../lib/subscription-usage-windows.ts";
import type { PersonalAccountSort } from "../../../../signals/okou-page/settings/personal-model-providers.ts";

export interface AccountQuotaColumn {
  readonly key: string;
  readonly label: string;
  readonly heading: string;
}

export interface PersonalAccountRow {
  readonly account: ModelProviderResponse;
  readonly fallbackIndex: number;
  readonly windows: ReadonlyMap<string, SubscriptionUsageDisplayWindow>;
}

function quotaValue(row: PersonalAccountRow, key: string) {
  if (key === "credits") {
    const credits = row.account.subscriptionCredits;
    if (row.account.needsReconnect || !credits) {
      return null;
    }
    return credits.unlimited ? Infinity : credits.balance;
  }
  const item = row.windows.get(key);
  return item ? subscriptionUsageWindowRemainingPercent(item.window) : null;
}

// Collect columns before sorting. Two accounts may have disjoint sets of
// model windows, and a window's display name is not its stable identifier.
export function personalAccountTable(
  accounts: readonly ModelProviderResponse[],
  sort: PersonalAccountSort | undefined,
) {
  const columns = new Map<string, AccountQuotaColumn>();
  const rows = accounts.map((account, index) => {
    const windows = new Map<string, SubscriptionUsageDisplayWindow>();
    const usage = account.needsReconnect
      ? null
      : fallbackSubscriptionUsage(account);
    for (const item of subscriptionUsageDisplayWindows(usage)) {
      const key = item.kind === "model" ? `model:${item.key}` : item.kind;
      windows.set(key, item);
      if (!columns.has(key)) {
        const label =
          item.kind === "model"
            ? i18n.t(
                ($) => {
                  return $.settings.models.personal.modelRemaining;
                },
                { model: item.label },
              )
            : item.kind === "week"
              ? i18n.t(($) => {
                  return $.settings.models.personal.weekRemaining;
                })
              : i18n.t(($) => {
                  return $.settings.models.personal.fiveHourRemaining;
                });
        columns.set(key, {
          key,
          label,
          heading: item.kind === "model" ? item.label : label,
        });
      }
    }
    return { account, fallbackIndex: index + 1, windows };
  });
  const order = (column: AccountQuotaColumn) => {
    return column.key === "fiveHour" ? 0 : column.key === "week" ? 1 : 2;
  };
  const quotas = [...columns.values()].sort((a, b) => {
    return order(a) - order(b);
  });
  const choices = quotas.map(({ key, label }) => {
    return { key, label };
  });
  if (
    rows.some((row) => {
      return quotaValue(row, "credits") !== null;
    })
  ) {
    choices.push({
      key: "credits",
      label: i18n.t(($) => {
        return $.settings.accountMenu.subscriptions.credits;
      }),
    });
  }
  const selected = choices.some(({ key }) => {
    return key === sort?.key;
  })
    ? sort
    : undefined;
  if (selected) {
    rows.sort((a, b) => {
      const left = quotaValue(a, selected.key);
      const right = quotaValue(b, selected.key);
      if (left === right) {
        return 0;
      }
      if (left === null || right === null) {
        return left === null ? 1 : -1;
      }
      return selected.direction === "descending" ? right - left : left - right;
    });
  }
  return { rows, quotas, choices, selected };
}

type SortProps = {
  readonly selected: PersonalAccountSort | undefined;
  readonly onSort: (sort: PersonalAccountSort | undefined) => void;
};

export function AccountSortMenu({
  choices,
  selected,
  onSort,
}: SortProps & {
  readonly choices: readonly { readonly key: string; readonly label: string }[];
}) {
  const { t } = useTranslation();
  const label = t(($) => {
    return $.settings.models.personal.sortAccounts;
  });
  return (
    <DropdownMenu>
      <DropdownMenuTrigger
        render={
          <IconButton
            aria-label={label}
            showTooltip
            className={
              selected
                ? "bg-state-selected text-foreground"
                : "text-muted-foreground"
            }
          />
        }
      >
        <ArrowDownWideNarrow size={16} />
      </DropdownMenuTrigger>
      <DropdownMenuContent
        align="end"
        className="w-56 max-w-[var(--available-width)]"
      >
        <DropdownMenuRadioGroup
          aria-label={label}
          value={selected?.key ?? "active"}
          onValueChange={(key: string) => {
            onSort(
              key === "active" ? undefined : { key, direction: "descending" },
            );
          }}
        >
          <DropdownMenuRadioItem value="active" closeOnClick>
            {t(($) => {
              return $.settings.models.personal.activeFirst;
            })}
            <DropdownMenuRadioItemIndicator />
          </DropdownMenuRadioItem>
          {choices.map((choice) => {
            return (
              <DropdownMenuRadioItem
                key={choice.key}
                value={choice.key}
                aria-description={
                  selected?.key === choice.key &&
                  selected.direction === "ascending"
                    ? t(($) => {
                        return $.artifacts.library.sortAscending;
                      })
                    : t(($) => {
                        return $.artifacts.library.sortDescending;
                      })
                }
                closeOnClick
                className="h-auto min-h-8 py-1.5"
              >
                <span className="min-w-0 whitespace-normal wrap-anywhere">
                  {choice.label}
                </span>
                {selected?.key === choice.key &&
                selected.direction === "ascending" ? (
                  <ArrowUp size={14} />
                ) : (
                  <ArrowDown size={14} />
                )}
                <DropdownMenuRadioItemIndicator />
              </DropdownMenuRadioItem>
            );
          })}
        </DropdownMenuRadioGroup>
      </DropdownMenuContent>
    </DropdownMenu>
  );
}

export function quotaGrid(count: number) {
  return cn(
    "grid min-w-0 items-end gap-x-4 gap-y-3",
    count === 1 ? "grid-cols-1" : "grid-cols-2",
    count === 3 && "@xs:grid-cols-3",
    count > 4 && "@sm:grid-cols-3",
    count <= 5 && "@3xl:grid-flow-col @3xl:grid-cols-none @3xl:auto-cols-fr",
  );
}

export function AccountQuotaHeadings({
  quotas,
  selected,
  onSort,
  sortable,
}: SortProps & {
  readonly quotas: readonly AccountQuotaColumn[];
  readonly sortable: boolean;
}) {
  return (
    <span className={quotaGrid(quotas.length)}>
      {quotas.map(({ key, heading, label }) => {
        const direction =
          selected?.key === key ? selected.direction : undefined;
        return sortable ? (
          <Button
            key={key}
            size="xs"
            variant="quiet"
            aria-label={label}
            aria-pressed={direction !== undefined}
            className="-mx-1 h-auto min-h-7 min-w-0 justify-start gap-1 rounded-md px-1 text-left text-xs font-normal whitespace-normal wrap-anywhere [&_svg]:size-3"
            onClick={() => {
              onSort(
                direction === "ascending"
                  ? undefined
                  : {
                      key,
                      direction:
                        direction === "descending" ? "ascending" : "descending",
                    },
              );
            }}
          >
            {heading}
            {direction === "ascending" ? (
              <ArrowUp />
            ) : direction === "descending" ? (
              <ArrowDown />
            ) : null}
          </Button>
        ) : (
          <span key={key}>{heading}</span>
        );
      })}
    </span>
  );
}
