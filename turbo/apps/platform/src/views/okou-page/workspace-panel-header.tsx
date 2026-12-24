import type { ReactNode } from "react";
import { panelHeaderClassName, Button } from "@okouai/ui";
import { ArrowLeft, X } from "lucide-react";
import { useTranslation } from "react-i18next";
import { SidebarFullscreenAction } from "./sidebar-fullscreen-action.tsx";

export function ThreadPanelHeader({
  title,
  fullscreen,
  onToggleFullscreen,
  onBack,
  onClose,
  closeLabel,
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
}) {
  const { t, i18n } = useTranslation();
  return (
    <header className={panelHeaderClassName}>
      {onBack ? (
        <Button
          showTooltip
          type="button"
          onClick={onBack}
          aria-label={t(($) => {
            return $.artifacts.actions.backToArtifacts;
          })}
          variant="quiet"
          size="icon-sm"
        >
          <ArrowLeft size={16} />
        </Button>
      ) : null}
      {icon}
      <h2 className="min-w-0 flex-1 truncate text-sm font-medium">
        {title}
        {count !== undefined && (
          <span className="ml-1 text-xs font-normal tabular-nums text-muted-foreground">
            {" "}
            {count}
          </span>
        )}
      </h2>
      {onToggleFullscreen && (
        <SidebarFullscreenAction
          fullscreen={fullscreen ?? false}
          onToggleFullscreen={onToggleFullscreen}
          testId="thread-sidebar-fullscreen-toggle"
        />
      )}
      <Button
        showTooltip
        type="button"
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
        variant="quiet"
        size="icon-sm"
      >
        <X size={16} />
      </Button>
    </header>
  );
}
