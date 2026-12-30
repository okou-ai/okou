import {
  SIDEBAR_IDENTITY_CLASS,
  SIDEBAR_INSET_CLASS,
} from "./sidebar-surface.ts";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import type { SidebarSection } from "../../signals/okou-page/workspace-sidebar-mode.ts";
import { Button, cn, Skeleton } from "@okouai/ui";

const groupHeaderClass = "flex h-8 items-center gap-1 pointer-coarse:h-11";

export function DirectoryGroupHeader({
  children,
  action,
}: {
  readonly children: ReactNode;
  readonly action?: ReactNode;
}) {
  return (
    <div className={groupHeaderClass}>
      <h3 className="min-w-0 flex-1 truncate px-2 text-xs font-medium text-muted-foreground">
        {children}
      </h3>
      {action}
    </div>
  );
}

export function DirectorySkeleton({
  variant,
}: {
  readonly variant: Exclude<SidebarSection, "chats"> | "picker";
}) {
  const { t } = useTranslation();
  const picker = variant === "picker";
  const label = t(($) => {
    if (variant === "devices") {
      return $.settings.shared.loading;
    }
    return variant === "artifacts"
      ? $.artifacts.catalog.loading
      : $.connectors.catalog.directory.loading;
  });
  return (
    <div
      role="status"
      aria-label={label}
      aria-busy="true"
      className={
        picker
          ? undefined
          : cn(SIDEBAR_INSET_CLASS, "min-h-0 flex-1 overflow-hidden")
      }
    >
      <div aria-hidden="true">
        {!picker && (
          <div className={cn(groupHeaderClass, "px-2")}>
            <Skeleton className="h-2.5 w-16" />
          </div>
        )}
        {["w-1/2", "w-2/3", "w-2/5", "w-3/5"].map((width) => {
          return (
            <div
              key={width}
              className={cn(
                "flex items-center py-2",
                picker ? "gap-3 px-2" : SIDEBAR_IDENTITY_CLASS,
              )}
            >
              <Skeleton className={picker ? "size-5.5" : "size-6"} />
              <div className="flex h-9 min-w-0 flex-1 flex-col justify-center gap-1.5">
                <Skeleton className={cn("h-3", width)} />
                <Skeleton className="h-2.5 w-1/3" />
              </div>
              {picker && <Skeleton className="h-6 w-16 rounded-md" />}
            </div>
          );
        })}
      </div>
    </div>
  );
}

export function DirectoryRow({
  id,
  icon,
  title,
  subtitle,
  selected,
  disabled,
  onClick,
  actions,
  artifact = false,
}: {
  readonly artifact?: boolean;
  readonly id?: string;
  readonly icon: ReactNode;
  readonly title: string;
  readonly subtitle: ReactNode;
  readonly selected?: boolean;
  readonly disabled?: boolean;
  readonly onClick: () => void;
  readonly actions?: ReactNode;
}) {
  return (
    <div
      className={cn(
        "flex min-w-0 shrink-0 items-center rounded-lg transition-colors has-[[data-directory-item]:active]:bg-state-pressed",
        artifact && "group/artifact",
        selected
          ? "bg-state-selected"
          : "hover:bg-state-hover focus-within:bg-state-hover",
      )}
    >
      <Button
        type="button"
        id={id}
        data-directory-item=""
        disabled={disabled}
        variant="quiet"
        aria-label={title}
        aria-current={selected ? "true" : undefined}
        className={cn(
          SIDEBAR_IDENTITY_CLASS,
          "h-auto min-w-0 flex-1 justify-start py-2 text-left font-normal hover:bg-transparent active:bg-transparent",
        )}
        onClick={onClick}
      >
        <span className="relative flex size-6 shrink-0 items-center justify-center overflow-hidden rounded-lg bg-nested-fill text-muted-foreground">
          {icon}
        </span>
        <span className="min-w-0 flex-1">
          <span className="block truncate text-sm font-medium text-foreground">
            {title}
          </span>
          <span className="block truncate text-xs text-muted-foreground">
            {subtitle}
          </span>
        </span>
      </Button>
      {actions}
    </div>
  );
}
