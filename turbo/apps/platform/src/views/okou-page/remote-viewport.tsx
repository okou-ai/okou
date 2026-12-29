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
        fullscreen && "fixed inset-0 z-40 h-viewport p-safe",
        // The expanded panel covers the Mac navigation rail. Below md, p-safe
        // already places the header under the window controls.
        fullscreen &&
          sidebar &&
          "mac-window:md:[&>[data-slot=panel-header]]:ml-[env(titlebar-area-x,0px)]",
      )}
    >
      {children}
    </Panel>
  );
}
