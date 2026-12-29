import type { ReactNode } from "react";

/** The card's reading area above its bottom actions. */
export function ForYouCardBody({ children }: { readonly children: ReactNode }) {
  return (
    <div className="flex min-w-0 flex-1 flex-col mac-window:select-text">
      {children}
    </div>
  );
}
