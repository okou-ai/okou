import { WorkspacePanelClose } from "./workspace-panel-toggle.tsx";
import type { ReactNode } from "react";
import { PanelHeader, PanelBack, PanelTitle, PanelControls } from "@okouai/ui";

import { useTranslation } from "react-i18next";
import { SidebarFullscreenAction } from "./sidebar-fullscreen-action.tsx";

export function ThreadPanelHeader({
  title,
  fullscreen,
  onToggleFullscreen,
  onBack,
  onClose,
  closeLabel,
  image,
  count,
  icon,
}: {
  readonly title: string;
  readonly count?: string | number;
  readonly icon?: ReactNode;
  readonly fullscreen?: boolean;
  readonly onToggleFullscreen?: () => void;
  readonly onBack?: () => void;
  readonly onClose: () => void;
  readonly closeLabel?: string;
  readonly image?: boolean;
}) {
  const { t, i18n } = useTranslation();
  return (
    <PanelHeader>
      {onBack && (
        <PanelBack
          onClick={onBack}
          aria-label={t(($) => {
            return $.artifacts.actions.backToArtifacts;
          })}
        />
      )}
      {icon}
      <PanelTitle className="flex-1">
        {title}
        {count !== undefined && (
          <span className="ml-1 text-xs font-normal tabular-nums text-muted-foreground">
            {" "}
            {count}
          </span>
        )}
      </PanelTitle>
      <PanelControls
        fullscreen={
          onToggleFullscreen && (
            <SidebarFullscreenAction
              fullscreen={fullscreen ?? false}
              onToggleFullscreen={onToggleFullscreen}
              testId="thread-sidebar-fullscreen-toggle"
            />
          )
        }
        close={
          <WorkspacePanelClose
            image={image}
            onClick={onClose}
            aria-label={
              closeLabel ??
              t(
                ($) => {
                  return $.artifacts.actions.closeNamed;
                },
                {
                  title: title.toLocaleLowerCase(
                    i18n.resolvedLanguage ?? i18n.language,
                  ),
                },
              )
            }
          />
        }
      />
    </PanelHeader>
  );
}
