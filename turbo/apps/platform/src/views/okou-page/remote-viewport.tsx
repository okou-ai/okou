import { cn, panelSurfaceClassName } from "@okouai/ui";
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
  const fullscreen = useGet(viewport.active$);
  const mount = useSet(viewport.mount$);
  return (
    <section
      ref={embedded ? undefined : mount}
      aria-label={label}
      className={cn(
        panelSurfaceClassName,
        "@container",
        !sidebar && "flex-1",
        !embedded && fullscreen && "fixed inset-0 z-40 h-viewport p-safe",
      )}
    >
      {children}
    </section>
  );
}
