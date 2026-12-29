/** The host owns the split width and divider. The panel fills its slot. */
export const panelSurfaceClassName =
  "flex h-full w-full min-h-0 min-w-0 flex-col bg-background";

/** Keep custom toolbars aligned with regular titles as the panel resizes. */
export const panelHeaderClassName =
  "flex min-h-14 min-w-0 shrink-0 items-center gap-2 border-b border-border/60 px-4 py-2 mac-window:[app-region:drag] mac-control:[app-region:no-drag]";
