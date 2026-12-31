import {
  SIDEBAR_IDENTITY_CLASS,
  SIDEBAR_INSET_CLASS,
  SIDEBAR_LINE_CLASS,
  SIDEBAR_ROW_GAP_CLASS,
  sidebarRowClass,
} from "./sidebar-surface.ts";
import { HoverScrollTitle } from "./hover-scroll-title.tsx";
import { useTitleReveal } from "./use-title-reveal.ts";
import { SidebarList } from "./sidebar-list.tsx";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import type { SidebarSection } from "../../signals/okou-page/workspace-sidebar-mode.ts";
import { Button, cn, Skeleton } from "@okouai/ui";

const directoryLineClass = cn(SIDEBAR_LINE_CLASS, "flex pointer-coarse:h-11");
const groupHeaderClass = cn(directoryLineClass, "gap-1");

export function DirectoryGroupHeader({
  children,
  action,
}: {
  readonly children: ReactNode;
  readonly action?: ReactNode;
}) {
  return (
    <div className={groupHeaderClass}>
      <h3 className="min-w-0 flex-1 truncate px-2 text-xs font-medium text-nav-copy-muted">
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
  const singleLine = variant === "devices";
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
          : cn(SIDEBAR_INSET_CLASS, "min-h-0 flex-1 overflow-hidden pt-1")
      }
    >
      <SidebarList aria-hidden="true" className={picker ? "gap-0" : undefined}>
        {!picker && (
          <div className={cn(groupHeaderClass, "px-2")}>
            <Skeleton className="h-2.5 w-16" />
          </div>
        )}
        {["w-1/2", "w-2/3", "w-2/5", "w-3/5"].map((width) => {
          if (picker) {
            return (
              <div key={width} className="flex items-center gap-3 p-2">
                <Skeleton className="size-5.5" />
                <div className="flex h-9 min-w-0 flex-1 flex-col justify-center gap-1.5">
                  <Skeleton className={cn("h-3", width)} />
                  <Skeleton className="h-2.5 w-1/3" />
                </div>
                <Skeleton className="h-6 w-16 rounded-md" />
              </div>
            );
          }
          return (
            <SidebarList key={width}>
              <div className={cn(directoryLineClass, SIDEBAR_IDENTITY_CLASS)}>
                <Skeleton className="size-6" />
                <Skeleton className={cn("h-3", width)} />
              </div>
              {!singleLine && (
                <div className={cn(directoryLineClass, "pl-8")}>
                  <Skeleton className="h-2.5 w-1/3" />
                </div>
              )}
            </SidebarList>
          );
        })}
      </SidebarList>
    </div>
  );
}

export function DirectoryRow({
  id,
  icon,
  title,
  titlePrefix,
  label,
  description,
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
  readonly titlePrefix?: ReactNode;
  readonly label?: string;
  readonly description?: string;
  readonly subtitle?: ReactNode;
  readonly selected?: boolean;
  readonly disabled?: boolean;
  readonly onClick: (() => void) | undefined;
  readonly actions?: ReactNode;
}) {
  const titleReveal = useTitleReveal();
  const lines = (
    <>
      <span
        className={cn(
          directoryLineClass,
          SIDEBAR_IDENTITY_CLASS,
          selected && "font-medium",
        )}
      >
        <span
          className={cn(
            "relative flex size-6 shrink-0 items-center justify-center text-nav-copy-muted",
            subtitle !== undefined &&
              "overflow-hidden rounded-lg bg-nested-fill",
          )}
        >
          {icon}
        </span>
        {titlePrefix}
        <HoverScrollTitle title={title} />
      </span>
      {subtitle !== undefined && (
        <span
          className={cn(
            directoryLineClass,
            "col-span-2 pl-8 pr-2 text-nav-copy-muted",
          )}
        >
          <span className="min-w-0 truncate">{subtitle}</span>
        </span>
      )}
    </>
  );
  if (!onClick) {
    return (
      <div
        {...titleReveal}
        role="status"
        className={cn(
          "grid min-w-0 shrink-0 grid-cols-[minmax(0,1fr)_auto] text-sm leading-5 text-nav-copy",
          SIDEBAR_ROW_GAP_CLASS,
          "gap-x-0",
        )}
      >
        {lines}
      </div>
    );
  }
  // A local Project stacks its name and Git summary on the same row grid.
  // Directory metadata shares the item's action, including below the menu.
  return (
    <div
      className={cn(
        sidebarRowClass(!!selected),
        "group grid h-auto shrink-0 grid-cols-[minmax(0,1fr)_auto] items-start has-[[data-directory-item]:active]:bg-state-pressed",
        artifact && "group/artifact",
        !selected && "focus-within:bg-state-hover",
      )}
    >
      <Button
        {...titleReveal}
        type="button"
        id={id}
        data-directory-item=""
        disabled={disabled}
        variant="quiet"
        aria-label={label ?? title}
        aria-description={description}
        aria-current={selected ? "true" : undefined}
        className={cn(
          "col-span-2 col-start-1 row-start-1 grid h-auto min-w-0 grid-cols-subgrid p-0 text-left text-sm font-normal leading-5 text-nav-copy hover:bg-transparent hover:text-nav-copy active:bg-transparent pointer-coarse:before:inset-0",
          SIDEBAR_ROW_GAP_CLASS,
          "gap-x-0",
        )}
        onClick={onClick}
      >
        {lines}
      </Button>
      {actions && (
        <div
          className={cn(directoryLineClass, "relative col-start-2 row-start-1")}
        >
          {actions}
        </div>
      )}
    </div>
  );
}
