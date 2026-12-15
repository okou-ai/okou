import { Button } from "@okouai/ui";
import { Maximize2, Minimize2 } from "lucide-react";
import { useTranslation } from "react-i18next";

export function SidebarFullscreenAction({
  testId,
  fullscreen,
  onToggleFullscreen,
}: {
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
      className="hidden xl:inline-flex"
    >
      {fullscreen ? <Minimize2 size={16} /> : <Maximize2 size={16} />}
    </Button>
  );
}
