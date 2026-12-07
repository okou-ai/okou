import { cn } from "@okouai/ui/lib/utils";
import type { VoiceLevelSample } from "../../signals/voice-io/voice-draft-capture.ts";

/** Silence draws as a short pill on the strip's centre line. */
const BASELINE_BAR_HEIGHT = 3;
/** Matches the strip's `h-6`. */
const STRIP_HEIGHT = 24;

function barHeight(level: number, previous: number): number {
  // A little of the previous sample keeps the contour soft between bars.
  const smoothed = level * 0.7 + previous * 0.3;
  return (
    BASELINE_BAR_HEIGHT +
    Math.pow(smoothed, 0.8) * 0.9 * (STRIP_HEIGHT - BASELINE_BAR_HEIGHT)
  );
}

/**
 * One continuous strip from the moment the microphone opens until the
 * recording is handled: thin bars in one ink, baseline pills before speech,
 * both edges fading. Each sample keys its own bar, so a new sample adds one
 * bar and drops the oldest instead of redrawing the strip.
 */
export function VoiceLevelWaveform({
  samples,
  live,
  frozen,
}: {
  samples: readonly VoiceLevelSample[];
  /** Samples are arriving: the strip glides and the newest bar grows in. */
  live: boolean;
  /** The recording is being handled: the strip holds still and dims. */
  frozen: boolean;
}) {
  const newestId = samples.at(-1)?.id ?? 0;
  return (
    <div
      className={cn(
        "flex h-6 min-w-0 flex-1 justify-end overflow-hidden text-muted-foreground transition-opacity duration-300",
        "[mask-image:linear-gradient(to_right,transparent,#000_40px,#000_calc(100%-20px),transparent)]",
        frozen && "opacity-40",
      )}
      data-voice-level-waveform
      aria-hidden="true"
    >
      <div
        className={cn(
          "flex h-full shrink-0 items-center gap-[3px]",
          // Alternating between two identical animations restarts the glide
          // on every sample without remounting the bars.
          live &&
            (newestId % 2 === 0
              ? "motion-safe:animate-voice-level-glide"
              : "motion-safe:animate-voice-level-glide-alt"),
        )}
      >
        {samples.map((sample, index) => {
          return (
            <span
              key={sample.id}
              className={cn(
                "w-0.5 shrink-0 rounded-full bg-current",
                live &&
                  index === samples.length - 1 &&
                  "motion-safe:animate-voice-level-bar-in",
              )}
              style={{
                height: `${barHeight(sample.level, samples[index - 1]?.level ?? 0)}px`,
              }}
            />
          );
        })}
      </div>
    </div>
  );
}
