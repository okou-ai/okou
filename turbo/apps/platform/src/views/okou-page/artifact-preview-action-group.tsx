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
        <PanelSeparator />
      </PanelActions>
      <PanelControls {...controls} />
    </>
  );
}
