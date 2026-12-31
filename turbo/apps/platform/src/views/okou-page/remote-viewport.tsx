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
      data-panel-fullscreen={fullscreen ? "" : undefined}
      className={cn(
        "@container",
        !sidebar && "flex-1",
        embedded && "bg-transparent",
        fullscreen &&
          "fixed inset-0 z-40 h-viewport p-safe mac-window:pt-0 mac-window:[app-region:no-drag] mac-window:[&_[data-slot=panel-header]]:pl-[max(1rem,env(titlebar-area-x,0px))]",
      )}
    >
      {children}
    </Panel>
  );
}
