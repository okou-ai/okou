import { useGet } from "ccstate-react";
import { desktopWorkspaceMode$ } from "../../signals/okou-page/workspace-sidebar-mode.ts";
import { PanelFullscreen } from "@okouai/ui";

import { useTranslation } from "react-i18next";

export function SidebarFullscreenAction({
  alwaysVisible,
  testId,
  fullscreen,
  onToggleFullscreen,
}: {
  alwaysVisible?: boolean;
  testId?: string;
  fullscreen: boolean;
  onToggleFullscreen: () => void;
}) {
  const { t } = useTranslation();
  const unified = useGet(desktopWorkspaceMode$);
  const label = fullscreen
    ? t(($) => {
        return $.artifacts.actions.exitFullscreen;
      })
    : t(($) => {
        return $.artifacts.actions.enterFullscreen;
      });
  return (
    <PanelFullscreen
      fullscreen={fullscreen}
      onClick={onToggleFullscreen}
      aria-label={label}
      data-testid={testId}
      className={
        alwaysVisible || fullscreen
          ? undefined
          : unified
            ? "hidden min-[838px]:inline-flex"
            : "hidden xl:inline-flex"
      }
    />
  );
}
