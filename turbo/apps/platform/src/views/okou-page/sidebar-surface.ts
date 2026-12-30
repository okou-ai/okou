import { cn } from "@okouai/ui";

// As in chat-message-surface, the column owns the inset. Rows share a
// 32px leading slot, so icons, search text and labels stay on the same axes.
export const SIDEBAR_INSET_CLASS = "px-3";
export const SIDEBAR_ICON_SLOT_CLASS =
  "flex w-8 shrink-0 items-center justify-center";

// A 24px identity or preview fills the slot with 4px of space on each side.
export const SIDEBAR_IDENTITY_CLASS = "gap-1 pl-1 pr-2";

// The button opens chat search. The input filters a directory in place.
// Neither the border nor a shortcut should participate in text layout.
export const SIDEBAR_SEARCH_CLASS =
  "border-0 bg-state-hover pl-8 md:pr-14 hover:bg-state-selected pointer-coarse:h-11 md:pointer-coarse:pr-14";

// Narrow desktop sidebars already expose creation in the header menu.
export const SIDEBAR_ADD_CLASS = "max-md:size-11 md:@max-3xs:hidden";

export const SIDEBAR_LINE_CLASS = "h-8 min-w-0 items-center";
export const SIDEBAR_ROW_GAP_CLASS = "gap-1";
export const SIDEBAR_MENU_REVEAL_CLASS =
  "md:[@media(hover:hover)_and_(pointer:fine)]:opacity-0 group-hover:opacity-100 focus-visible:opacity-100 data-popup-open:opacity-100";

// Projects have separate controls inside their fill. Navigation rows paint
// the same surface on the link itself.
export function sidebarRowClass(selected: boolean) {
  return cn(
    SIDEBAR_LINE_CLASS,
    "rounded-lg motion-safe:transition-colors motion-safe:duration-[180ms]",
    selected ? "bg-state-selected" : "hover:bg-state-hover",
  );
}
