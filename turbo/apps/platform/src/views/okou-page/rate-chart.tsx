import { useTranslation } from "react-i18next";

// One point per second. Align partial histories to Now without inventing zeros.
export function RateChart({
  points,
  label,
  formatRate,
  color = "text-primary",
  compact = false,
  sparkline = false,
}: {
  readonly points: readonly number[];
  readonly label: string;
  readonly formatRate: (rate: number) => string;
  readonly color?: string;
  readonly compact?: boolean;
  readonly sparkline?: boolean;
}) {
  const { t } = useTranslation();
  const current = points.at(-1);
  if (current === undefined) {
    throw new Error("Missing live speed samples");
  }
  const peak = sparkline ? 100 : Math.max(...points);
  const start = (30 - points.length) * 8;
  const height = compact ? 40 : 60;
  const baseline = height - 5;
  const y = (value: number) => {
    return peak === 0 ? baseline : baseline - (value / peak) * (height - 10);
  };
  const line = points
    .map((value, index) => {
      return `${start + index * 8},${y(value)}`;
    })
    .join(" ");
  return (
    <div className="space-y-1">
      {!sparkline && (
        <div className="flex items-baseline justify-between gap-2 text-xs">
          <span className="text-muted-foreground">{label}</span>
          <span>{formatRate(current)}</span>
        </div>
      )}
      <svg
        role="img"
        aria-label={label}
        viewBox={`-4 0 240 ${height}`}
        className={`w-full ${color}`}
      >
        <path
          d={`M0 5H232 M0 ${height / 2}H232 M0 ${baseline}H232`}
          className="stroke-border"
          strokeDasharray="3 3"
        />
        <polygon
          points={`${start},${baseline} ${line} 232,${baseline}`}
          fill="currentColor"
          fillOpacity="0.09"
        />
        <polyline
          points={line}
          fill="none"
          stroke="currentColor"
          strokeWidth="1.75"
          strokeLinejoin="round"
          strokeLinecap="round"
        />
        <circle cx="232" cy={y(current)} r="3" fill="currentColor" />
      </svg>
      {!sparkline && (
        <div className="flex justify-between text-xs text-muted-foreground">
          {!compact && (
            <span>
              {t(($) => {
                return $.agentContext.secondsAgo;
              })}
            </span>
          )}
          <span>
            {t(
              ($) => {
                return $.agentContext.peak;
              },
              { rate: formatRate(peak) },
            )}
          </span>
          <span>
            {t(($) => {
              return $.agentContext.now;
            })}
          </span>
        </div>
      )}
    </div>
  );
}
