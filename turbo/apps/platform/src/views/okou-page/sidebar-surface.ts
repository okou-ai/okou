import { cn } from "@okouai/ui";

// As in chat-message-surface, the column owns the inset. Rows share a
// 32px leading slot, so icons, search text and labels stay on the same axes.
// A surface with another rhythm sets the variable once for everything in it.
export const SIDEBAR_INSET_CLASS = "px-(--sidebar-inset,0.75rem)";

// The desktop workspace is two sheets on one ground. A single 8px step
// separates the list from the window, the conversation and its own rows.
export const WORKSPACE_SIDEBAR_CLASS =
  "md:bg-workspace-ground md:pr-2 md:[--sidebar-inset:0.5rem]";
export const SIDEBAR_ICON_SLOT_CLASS =
  "flex w-8 shrink-0 items-center justify-center";

// A 24px identity or preview fills the slot with 4px of space on each side.
export const SIDEBAR_IDENTITY_CLASS = "gap-1 pl-1 pr-2";

// The button opens chat search. The input filters a directory in place.
// Neither the border nor a shortcut should participate in text layout.
// On desktop it sits inside the sheet it searches, so it needs no fill to be
// found and the open chat keeps the only one. It drops the shortcut before
// the label when the section's own actions leave too little room for both.
export const SIDEBAR_SEARCH_CLASS =
  "border-0 bg-state-hover pl-8 text-ellipsis hover:bg-state-selected md:bg-transparent md:hover:bg-state-hover md:@min-[13rem]/search:pr-14 pointer-coarse:h-11";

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
