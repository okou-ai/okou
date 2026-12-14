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
  // Keep half minutes for images. The display band does not change the stored
  // prediction or the threshold for a long-running task.
  const { low, high } = runEstimateMinuteRange(estimate);
  const range =
    low === 0
      ? `≤${numberFormat.format(high)}`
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
  const overrunMs = estimate.estimatedSeconds * 2 * 1000;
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
