import { Button } from "@okouai/ui";
import { Maximize, Minimize } from "lucide-react";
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
  const label = fullscreen
    ? t(($) => {
        return $.artifacts.actions.exitFullscreen;
      })
    : t(($) => {
        return $.artifacts.actions.enterFullscreen;
      });
  return (
    <Button
      showTooltip
      tooltipSide="bottom"
      type="button"
      onClick={onToggleFullscreen}
      aria-label={label}
      data-testid={testId}
      variant="quiet"
      size="icon-sm"
      className={
        alwaysVisible || fullscreen ? undefined : "hidden xl:inline-flex"
      }
    >
      {fullscreen ? <Minimize size={16} /> : <Maximize size={16} />}
    </Button>
  );
}
