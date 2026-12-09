import type { ReactNode } from "react";
import { cn } from "@okouai/ui";

/** The card's reading area scrolls independently of its bottom actions. */
export function ForYouCardBody({
  className,
  children,
}: {
  readonly className?: string;
  readonly children: ReactNode;
}) {
  return (
    <div
      className={cn(
        "-mx-5 -mt-1 min-h-0 flex-1 overflow-y-auto px-5 pt-1 [scrollbar-gutter:stable] [scrollbar-width:thin]",
        className,
      )}
    >
      {children}
    </div>
  );
}
