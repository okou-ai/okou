import { cn } from "@okouai/ui";
import { useGet } from "ccstate-react";
import type { ReactNode } from "react";

import { theme$ } from "../../signals/theme.ts";

export function MarkdownFrame({
  children,
  className,
}: {
  readonly children?: ReactNode;
  readonly className?: string;
}) {
  const theme = useGet(theme$);

  // The vendor's selectors must sit below the scope root. `contents` keeps
  // the Markdown body as the layout box while embedded UI ends that scope.
  return (
    <div data-slot="markdown" className="contents">
      <div
        data-color-mode={theme}
        className={cn(
          "wmde-markdown",
          "min-w-0 max-w-full bg-transparent! text-foreground! text-[0.875rem]! leading-normal! font-family-sans!",
          className,
        )}
      >
        {children}
      </div>
    </div>
  );
}
