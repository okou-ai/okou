import { cn } from "@okouai/ui";
import { useGet } from "ccstate-react";
import type { CSSProperties, ReactNode } from "react";

import { theme$ } from "../../signals/theme.ts";

export function MarkdownFrame({
  children,
  className,
  style,
}: {
  readonly children?: ReactNode;
  readonly className?: string;
  readonly style?: CSSProperties;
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
          "min-w-0 max-w-full bg-transparent! text-foreground!",
          // Apply the frame's default typography where the caller supplies no
          // runtime style.
          style?.fontSize === undefined && "text-[0.875rem]!",
          style?.lineHeight === undefined && "leading-normal!",
          style?.fontFamily === undefined && "font-family-sans!",
          className,
        )}
        style={style}
      >
        {children}
      </div>
    </div>
  );
}
