import * as React from "react";
import { cn } from "../../lib/utils";

/** Byte progress when known; a rotating arc while the total is unavailable. */
export function ProgressRing({
  label,
  percent,
  className,
}: {
  readonly label: string;
  readonly percent: number | null;
  readonly className?: string;
}): React.ReactElement {
  return (
    <span
      role="progressbar"
      aria-label={label}
      aria-valuemin={0}
      aria-valuemax={100}
      aria-valuenow={percent ?? undefined}
      className={cn(
        "inline-flex size-4 items-center justify-center",
        className,
      )}
    >
      <svg
        viewBox="0 0 12 12"
        className={cn(
          "size-full -rotate-90 motion-reduce:animate-none",
          percent === null && "animate-spin",
        )}
        fill="none"
        aria-hidden="true"
      >
        <circle
          cx="6"
          cy="6"
          r="4"
          strokeWidth="2"
          className="stroke-muted-foreground/20"
        />
        <circle
          data-slot="progress-ring-indicator"
          cx="6"
          cy="6"
          r="4"
          pathLength="100"
          strokeWidth="2"
          strokeDasharray="100"
          strokeDashoffset={percent === null ? 75 : 100 - percent}
          className="stroke-primary motion-safe:transition-[stroke-dashoffset] motion-safe:duration-200 motion-safe:ease-out"
        />
      </svg>
    </span>
  );
}
