import { Panel, cn } from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import type { ReactNode } from "react";
import {
  sidebarViewport,
  standaloneViewport,
} from "../../signals/remote-viewport.ts";

export function RemoteViewport({
  children,
  label,
  sidebar,
  embedded,
}: {
  readonly children: ReactNode;
  readonly label: string;
  readonly sidebar?: boolean;
  readonly embedded?: boolean;
}) {
  const viewport = sidebar ? sidebarViewport : standaloneViewport;
  const fullscreen = useGet(viewport.active$) && !embedded;
  const mount = useSet(viewport.mount$);
  return (
    <Panel
      render={<section />}
      ref={embedded ? undefined : mount}
      aria-label={label}
      className={cn(
        "@container",
        !sidebar && "flex-1",
        embedded && "bg-transparent",
        fullscreen && "fixed inset-0 z-40 h-viewport p-safe",
        // The panel covers the rail that normally clears the window controls.
        // Restore the title bar inset for p-safe without adding it twice.
        fullscreen &&
          sidebar &&
          "mac-window:[--sat:env(titlebar-area-height,0px)]",
      )}
    >
      {children}
    </Panel>
  );
}
