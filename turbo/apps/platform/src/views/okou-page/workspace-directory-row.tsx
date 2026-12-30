import { SIDEBAR_IDENTITY_CLASS } from "./sidebar-surface.ts";
import type { ReactNode } from "react";
import { Button, cn } from "@okouai/ui";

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
