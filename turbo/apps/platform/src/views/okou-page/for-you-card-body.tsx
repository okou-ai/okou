import type { ReactNode } from "react";

/** The card's reading area scrolls independently of its bottom actions. */
export function ForYouCardBody({ children }: { readonly children: ReactNode }) {
  return (
    <div className="-mx-5 -mt-1 min-h-0 flex-1 overflow-y-auto px-5 pt-1 [scrollbar-gutter:stable] [scrollbar-width:thin]">
      {children}
    </div>
  );
}
