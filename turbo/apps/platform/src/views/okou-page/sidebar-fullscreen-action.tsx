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
  onToggleFullscreen?: () => void;
}) {
  const { t } = useTranslation();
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
      disabled={!onToggleFullscreen}
      onClick={onToggleFullscreen}
      aria-label={label}
      data-testid={testId}
      className={
        alwaysVisible || fullscreen ? undefined : "hidden xl:inline-flex"
      }
    />
  );
}
