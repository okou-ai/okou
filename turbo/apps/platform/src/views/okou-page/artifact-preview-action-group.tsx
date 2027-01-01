import type { ComponentProps, ReactNode } from "react";
import { PanelActions, PanelControls, PanelSeparator } from "@okouai/ui";

export function ArtifactPreviewActionGroup({
  children,
  ...controls
}: ComponentProps<typeof PanelControls> & { readonly children: ReactNode }) {
  return (
    <>
      <PanelActions>
        {children}
        <PanelSeparator
          className={
            controls.openWindow
              ? undefined
              : "group-has-[[data-panel-tab-row]]/panel-frame:hidden"
          }
        />
      </PanelActions>
      <PanelControls {...controls} />
    </>
  );
}
