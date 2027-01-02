import { useGet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { limitingSubscriptionUsageWindow } from "../../lib/subscription-usage-windows.ts";
import { percentFormat$ } from "../../signals/locale-formatters.ts";
import type { AccountMenuSubscriptionUsageRow } from "../../signals/okou-page/account-menu-subscriptions.ts";
import { ProviderIcon } from "./components/settings/provider-icons.tsx";

// Leave a gap at both poles, including the rounded caps. Both halves rise
// from six o'clock, so equal values finish at the same height.
const LEFT_ARC = "M 13.8 27.8 A 12 12 0 0 1 13.8 4.2";
const RIGHT_ARC = "M 18.2 27.8 A 12 12 0 0 0 18.2 4.2";
const FULL_ARC = "M 16 4 A 12 12 0 0 1 16 28 A 12 12 0 0 1 16 4";

// With three or more providers each segment starts nine degrees past
// twelve o'clock and ends nine degrees before the next segment.
function segmentPath(count: number) {
  const end = (2 * Math.PI) / count - Math.PI / 20;
  const x = 16 + 12 * Math.sin(end);
  const y = 16 - 12 * Math.cos(end);
  return `M 17.9 4.2 A 12 12 0 0 1 ${x.toFixed(1)} ${y.toFixed(1)}`;
}

function remainingPercent(row: AccountMenuSubscriptionUsageRow) {
  // ChatGPT's popover exposes only the weekly window. Keep the rail aligned.
  return (
    limitingSubscriptionUsageWindow(
      row.type === "codex-oauth-token"
        ? { fiveHour: null, weekly: row.usage?.weekly ?? null }
        : row.usage,
    )?.remainingPercent ?? null
  );
}

export function SubscriptionUsageRing({
  rows,
  size = "md",
}: {
  readonly rows: readonly AccountMenuSubscriptionUsageRow[];
  readonly size?: "sm" | "md";
}) {
  const { t } = useTranslation();
  const percentFormat = useGet(percentFormat$);
  const single = rows.length === 1 ? rows[0] : undefined;
  const compact = size === "sm";
  const segment = rows.length > 2 ? segmentPath(rows.length) : undefined;
  return (
    <>
      <span
        className={
          compact
            ? "relative flex size-6 shrink-0 items-center justify-center"
            : "relative flex size-8 shrink-0 items-center justify-center"
        }
        aria-hidden="true"
      >
        <svg
          viewBox="0 0 32 32"
          fill="none"
          className={
            compact ? "absolute inset-0 size-6!" : "absolute inset-0 size-8!"
          }
        >
          {rows.map((row, index) => {
            return (
              <UsageArc
                key={row.type}
                rotation={segment ? (index * 360) / rows.length : undefined}
                path={
                  segment ??
                  (single ? FULL_ARC : index === 0 ? LEFT_ARC : RIGHT_ARC)
                }
                remaining={remainingPercent(row)}
              />
            );
          })}
        </svg>
        {single ? (
          <ProviderIcon type={single.type} size={compact ? 12 : 14} />
        ) : (
          <span
            className={
              compact
                ? "size-1.5 rotate-45 rounded-xs bg-muted-foreground/25"
                : "size-1.75 rotate-45 rounded-xs bg-muted-foreground/25"
            }
          />
        )}
      </span>
      <span id="sidebar-subscription-ring-summary" className="sr-only">
        {rows
          .map((row) => {
            const remaining = remainingPercent(row);
            const { label } = row;
            const value =
              remaining === 0
                ? t(($) => {
                    return $.settings.accountMenu.subscriptions.limitReached;
                  })
                : remaining === null
                  ? row.resetPassed
                    ? t(($) => {
                        return $.settings.models.usage.resetTimePassedTitle;
                      })
                    : t(($) => {
                        return $.chat.subscriptionReset.unknown;
                      })
                  : t(
                      ($) => {
                        return $.settings.models.personal.status.left;
                      },
                      {
                        percent: percentFormat.format(remaining / 100),
                      },
                    );
            return `${label}: ${value}`;
          })
          .join("; ")}
      </span>
    </>
  );
}

function UsageArc({
  path,
  rotation,
  remaining,
}: {
  readonly path: string;
  readonly rotation?: number;
  readonly remaining: number | null;
}) {
  return (
    <g
      transform={
        rotation === undefined ? undefined : `rotate(${String(rotation)} 16 16)`
      }
      strokeWidth={2.5}
      strokeLinecap="round"
    >
      <path d={path} className="stroke-muted-foreground/25" />
      {remaining !== null && remaining > 0 && (
        <path
          d={path}
          pathLength={100}
          strokeDasharray={`${String(remaining)} 100`}
          className={
            remaining < 20 ? "stroke-usage-meter-low" : "stroke-chart-blue-400"
          }
        />
      )}
    </g>
  );
}
