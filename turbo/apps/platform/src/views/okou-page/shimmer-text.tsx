import type { ReactNode } from "react";
import { cn } from "@okouai/ui/lib/utils";

/** Status text swept by a moving highlight while work is in progress. */
export function ShimmerText({
  as: Tag = "p",
  ariaLabel,
  children,
  className,
}: {
  readonly as?: "p" | "span";
  readonly ariaLabel?: string;
  readonly children: ReactNode;
  readonly className?: string;
}) {
  return (
    <Tag
      className={cn(
        // The bright band lives in the label's own background gradient, so the
        // only thing that moves is the gradient's paint origin; nothing here
        // moves a box that holds glyphs. `contain: paint` keeps the per-frame
        // repaint inside the label. The `-webkit-` clip stays beside
        // `bg-clip-text` because Tailwind emits only the unprefixed property.
        // Chromium treats the two as aliases, so dropping the prefixed one is
        // a browser-support decision rather than a styling change.
        "h-auto min-w-0 flex-1 animate-shimmer truncate bg-shimmer-text bg-clip-text [background-size:200%_100%] [-webkit-background-clip:text] [-webkit-text-fill-color:transparent] [contain:paint]",
        className,
      )}
      aria-label={ariaLabel}
    >
      {children}
    </Tag>
  );
}
