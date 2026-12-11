import type { ReactNode } from "react";
import { cn } from "@okouai/ui/lib/utils";

/** Status text swept by a moving highlight while work is in progress. */
export function ShimmerText({
  ariaLabel,
  children,
  className,
}: {
  readonly ariaLabel?: string;
  readonly children: ReactNode;
  readonly className?: string;
}) {
  return (
    <p
      className={cn(
        // The bright band lives in the label's own background gradient, so the
        // only thing that moves is the gradient's paint origin; nothing here
        // moves a box that holds glyphs. `contain: paint` keeps the per-frame
        // repaint inside the label. The `-webkit-` clip stays beside
        // `bg-clip-text` because Tailwind emits only the unprefixed property.
        // Chromium treats the two as aliases, so dropping the prefixed one is
        // a browser-support decision rather than a styling change. With
        // reduced motion the label is plain muted text: no band, no repaint.
        "h-auto min-w-0 flex-1 truncate text-muted-foreground/80 [contain:paint] motion-safe:animate-shimmer motion-safe:bg-shimmer-text motion-safe:bg-clip-text motion-safe:[background-size:200%_100%] motion-safe:[-webkit-background-clip:text] motion-safe:[-webkit-text-fill-color:transparent]",
        className,
      )}
      aria-label={ariaLabel}
    >
      {children}
    </p>
  );
}
