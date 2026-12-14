import type { ChatThreadRunEstimate } from "@okouai/api-contracts/contracts/chat-threads";
import {
  Button,
  ElapsedTime,
  Popover,
  PopoverContent,
  PopoverTrigger,
} from "@okouai/ui";
import { useTranslation } from "react-i18next";

function elapsedClock(milliseconds: number): string {
  const seconds = Math.floor(milliseconds / 1000);
  const minutes = Math.floor(seconds / 60);
  return `${String(minutes).padStart(2, "0")}:${String(seconds % 60).padStart(2, "0")}`;
}

export function RunEstimateChip({
  estimate,
  startTime,
  showCredits,
  numberFormat,
}: {
  estimate: ChatThreadRunEstimate;
  startTime: number;
  showCredits: boolean;
  numberFormat: Intl.NumberFormat;
}) {
  const { t } = useTranslation();
  // Keep half minutes for images. The display band does not change the stored
  // prediction or the threshold for a long-running task.
  const minutes = estimate.estimatedSeconds / 60;
  const center = estimate.kind === "image" ? minutes : Math.ceil(minutes);
  const range =
    center === 1
      ? `≤${numberFormat.format(2)}`
      : `${numberFormat.format(center - 1)}–${numberFormat.format(center + 1)}`;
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
  const credits = numberFormat.format(estimate.estimatedCredits);
  const label = showCredits
    ? `${expected} · ${t(
        ($) => {
          return $.chat.run.estimate.credits;
        },
        { credits },
      )}`
    : expected;
  const details = t(($) => {
    return $.chat.run.estimate.details;
  });
  const overrunMs = estimate.estimatedSeconds * 2 * 1000;
  return (
    <Popover>
      <PopoverTrigger
        render={
          <Button
            type="button"
            variant="quiet"
            size="xs"
            highlightWhenOpen
            className="h-auto min-h-7 whitespace-normal bg-gray-50 px-2 py-1 text-xs text-muted-foreground/80"
          />
        }
      >
        <ElapsedTime startTime={startTime}>
          {(elapsed) => {
            return elapsed > overrunMs ? details : label;
          }}
        </ElapsedTime>
      </PopoverTrigger>
      <PopoverContent
        side="bottom"
        align="start"
        className="w-72 max-w-[calc(100vw-2rem)] p-3"
        aria-label={details}
      >
        <ElapsedTime
          startTime={startTime}
          className="flex flex-col gap-2 text-xs text-muted-foreground"
        >
          {(elapsed) => {
            return (
              <>
                {elapsed > overrunMs ? (
                  <span>
                    {t(($) => {
                      return $.chat.run.estimate.takingLonger;
                    })}
                  </span>
                ) : (
                  <>
                    <span className="text-sm font-medium text-foreground">
                      {t(($) => {
                        return $.chat.run.estimate.title;
                      })}
                    </span>
                    <span className="flex justify-between gap-3">
                      {t(($) => {
                        return $.chat.run.estimate.totalTime;
                      })}
                      <span className="shrink-0 text-foreground">
                        {duration}
                      </span>
                    </span>
                    {showCredits && (
                      <span className="flex justify-between gap-3">
                        {t(($) => {
                          return $.chat.run.estimate.totalCredits;
                        })}
                        <span className="text-foreground">{credits}</span>
                      </span>
                    )}
                  </>
                )}
                <span className="flex justify-between gap-3 border-t border-border pt-2">
                  {t(($) => {
                    return $.chat.run.estimate.elapsed;
                  })}
                  <span className="text-foreground tabular-nums">
                    {elapsedClock(elapsed)}
                  </span>
                </span>
              </>
            );
          }}
        </ElapsedTime>
      </PopoverContent>
    </Popover>
  );
}
