import { useGet } from "ccstate-react";
import { desktopWorkspaceMode$ } from "../../signals/okou-page/workspace-sidebar-mode.ts";
import { PanelFullscreen, ShortcutTooltipGroup } from "@okouai/ui";
import type { ShortcutHint } from "../../lib/global-keyboard-shortcuts.ts";

import { useTranslation } from "react-i18next";

export function SidebarFullscreenAction({
  alwaysVisible,
  testId,
  fullscreen,
  onToggleFullscreen,
  shortcut,
}: {
  alwaysVisible?: boolean;
  testId?: string;
  fullscreen: boolean;
  onToggleFullscreen: () => void;
  shortcut?: ShortcutHint;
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
  const visibility =
    alwaysVisible || fullscreen
      ? undefined
      : unified
        ? "hidden min-[838px]:inline-flex"
        : "hidden xl:inline-flex";
  if (!shortcut) {
    return (
      <PanelFullscreen
        fullscreen={fullscreen}
        onClick={onToggleFullscreen}
        aria-label={label}
        data-testid={testId}
        className={visibility}
      />
    );
  }
  const control = (
    <ShortcutTooltipGroup
      items={[
        {
          key: "panel-fullscreen",
          shortcut: shortcut.binding,
          trigger: (
            <PanelFullscreen
              showTooltip={false}
              fullscreen={fullscreen}
              onClick={onToggleFullscreen}
              aria-label={label}
              aria-keyshortcuts={shortcut.ariaKeyShortcuts}
              data-testid={testId}
            />
          ),
        },
      ]}
    />
  );
  return <span className={visibility ?? "contents"}>{control}</span>;
}
