import type { ChatThreadRunEstimate } from "@okouai/api-contracts/contracts/chat-threads";
import { runEstimateMinuteRange } from "@okouai/core/run-estimate";
import { ElapsedTime } from "@okouai/ui";
import { useTranslation } from "react-i18next";

export function RunEstimateChip({
  estimate,
  startTime,
  numberFormat,
}: {
  estimate: ChatThreadRunEstimate;
  startTime: number;
  numberFormat: Intl.NumberFormat;
}) {
  const { t } = useTranslation();
  const { low, high } = runEstimateMinuteRange(estimate);
  const range =
    low === 0
      ? `≤${numberFormat.format(high)}`
      : low === high
        ? numberFormat.format(low)
        : `${numberFormat.format(low)}–${numberFormat.format(high)}`;
  const duration = t(
    ($) => {
      return $.chat.run.estimate.minutes;
    },
    { range },
  );
  const expected = t(
    ($) => {
      return $.chat.run.estimate.duration;
    },
    { duration },
  );
  const credits = t(
    ($) => {
      return $.chat.run.estimate.credits;
    },
    { credits: numberFormat.format(estimate.estimatedCredits) },
  );
  const label = `${expected} · ${credits}`;
  const overrunMs =
    Math.max(
      estimate.estimatedSeconds * 2,
      estimate.estimatedSecondsHigh === undefined ? 0 : high * 60,
    ) * 1000;
  return (
    <ElapsedTime
      startTime={startTime}
      className="rounded-md bg-gray-50 px-2 py-1 text-xs whitespace-normal text-muted-foreground/80 empty:hidden"
    >
      {(elapsed) => {
        return elapsed > overrunMs ? null : label;
      }}
    </ElapsedTime>
  );
}
