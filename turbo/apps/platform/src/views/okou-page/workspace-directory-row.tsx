import {
  SIDEBAR_INSET_CLASS,
  SIDEBAR_LINE_CLASS,
  sidebarRowClass,
} from "./sidebar-surface.ts";
import { DirectoryTitle } from "./workspace-directory-text.tsx";
import { useTitleReveal } from "./use-title-reveal.ts";
import { SidebarList } from "./sidebar-list.tsx";
import type { ReactElement, ReactNode } from "react";
import { useTranslation } from "react-i18next";
import type { SidebarSection } from "../../signals/okou-page/workspace-sidebar-mode.ts";
import {
  Button,
  cn,
  Skeleton,
  Tooltip,
  TooltipContent,
  TooltipTrigger,
} from "@okouai/ui";

const groupHeaderClass = cn(
  SIDEBAR_LINE_CLASS,
  "flex gap-1 pointer-coarse:h-11",
);

// A name over one line of detail. Every directory uses this height, so the
// rhythm survives switching between them, and the tile spans both lines.
const directoryRowClass = "h-12 pointer-coarse:h-14";
const directoryRowInsetClass = "gap-2 pl-2";
const directoryTileClass = "size-8 rounded-lg";

// The actions float over the row. Text keeps clear of them while they show, and
// takes their place while they are hidden.
const ROW_TEXT_CLASS = {
  none: "pr-2",
  one: "pr-9 pointer-coarse:pr-12 [@media(hover:hover)_and_(pointer:fine)]:pr-2 group-hover:pr-9 group-has-[[data-row-actions]_:focus-visible]:pr-9 group-has-[[data-row-actions]_[data-popup-open]]:pr-9",
  two: "pr-17 pointer-coarse:pr-12 [@media(hover:hover)_and_(pointer:fine)]:pr-2 group-hover:pr-17 group-has-[[data-row-actions]_:focus-visible]:pr-17 group-has-[[data-row-actions]_[data-popup-open]]:pr-17",
} as const;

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

export function DirectoryRowSkeleton({ width }: { readonly width: string }) {
  return (
    <div
      className={cn(
        "flex shrink-0 items-center pr-2",
        directoryRowClass,
        directoryRowInsetClass,
      )}
    >
      <Skeleton className={directoryTileClass} />
      <div className="flex min-w-0 flex-1 flex-col gap-2">
        <Skeleton className={cn("h-3", width)} />
        <Skeleton className="h-2.5 w-1/3" />
      </div>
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
          return <DirectoryRowSkeleton key={width} width={width} />;
        })}
      </SidebarList>
    </div>
  );
}

// Only layout knows what was cut, so ask it once, when the card would open. A
// name that scrolls on hover shows itself and needs no card.
function hasCutText(row: Element | undefined) {
  const texts =
    row?.querySelectorAll(
      "[data-row-detail] *, [data-slot=hover-scroll-title]:not([data-title-reveal])",
    ) ?? [];
  return [...texts].some((text) => {
    return text.clientWidth > 0 && text.scrollWidth > text.clientWidth + 1;
  });
}

/** One full value on a row's details card. */
export function RowDetail({ children }: { readonly children: ReactNode }) {
  return (
    <div className="flex items-center gap-1.5 text-xs/4 text-muted-foreground wrap-anywhere [&_svg]:size-3.5 [&_svg]:shrink-0">
      {children}
    </div>
  );
}

/** Everything a row knows, for the parts its two lines had to leave out. */
function RowDetailsCard({
  id,
  title,
  details,
  hasMore,
  children,
}: {
  readonly id?: string;
  readonly title: string;
  readonly details: ReactNode;
  readonly hasMore: boolean;
  readonly children: ReactElement;
}) {
  return (
    <Tooltip
      disableHoverablePopup
      onOpenChange={(open, change) => {
        if (open && !hasMore && !hasCutText(change.trigger)) {
          change.cancel();
        }
      }}
    >
      <TooltipTrigger id={id} delay={400} render={children} />
      <TooltipContent
        role="tooltip"
        side="right"
        align="start"
        sideOffset={10}
        className="flex w-72 max-w-(--available-width) flex-col gap-1 rounded-xl border border-[hsl(var(--gray-400))] bg-card p-3 text-card-foreground shadow-[0_10px_15px_-3px_rgba(0,0,0,0.1),0_4px_6px_-2px_rgba(0,0,0,0.05)]"
      >
        <p className="text-sm/5 font-medium wrap-anywhere">{title}</p>
        {details}
      </TooltipContent>
    </Tooltip>
  );
}

interface RowButtonProps {
  readonly title: string;
  readonly description?: string;
  readonly selected?: boolean;
  readonly disabled?: boolean;
  readonly onClick: () => void;
}

function useRowButtonProps({
  title,
  description,
  selected,
  disabled,
  onClick,
}: RowButtonProps) {
  return {
    ...useTitleReveal(),
    type: "button",
    "data-directory-item": "",
    disabled,
    variant: "quiet",
    "aria-label": title,
    "aria-description": description,
    "aria-current": selected ? "true" : undefined,
    onClick,
  } as const;
}

const rowButtonClass =
  "flex h-full w-full min-w-0 items-center justify-start p-0 text-left text-sm font-normal text-nav-copy hover:bg-transparent hover:text-nav-copy active:bg-transparent pointer-coarse:before:inset-0";

function rowClass(selected: boolean | undefined, className: string) {
  return cn(
    sidebarRowClass(!!selected),
    "group relative shrink-0 has-[[data-directory-item]:active]:bg-state-pressed",
    !selected && "focus-within:bg-state-hover",
    className,
  );
}

/** One line: an agent session, whose list is sized in whole lines. */
export function DirectoryLineRow({
  icon,
  actions,
  ...row
}: RowButtonProps & {
  readonly icon: ReactNode;
  readonly actions: ReactNode;
}) {
  return (
    <div className={rowClass(row.selected, "pointer-coarse:h-11")}>
      <Button
        {...useRowButtonProps(row)}
        className={cn(rowButtonClass, "gap-1 pl-1")}
      >
        <span className="flex size-6 shrink-0 items-center justify-center text-nav-copy-muted">
          {icon}
        </span>
        <span
          className={cn(
            "flex min-w-0 flex-1 pr-10 leading-5 pointer-coarse:pr-12",
            row.selected && "font-medium",
          )}
        >
          <DirectoryTitle title={row.title} />
        </span>
      </Button>
      <div className="absolute inset-y-0 right-0 flex items-center">
        {actions}
      </div>
    </div>
  );
}

export function DirectoryRow({
  id,
  icon,
  badge,
  file = false,
  detail,
  detailEnd,
  details,
  hasMore = false,
  actions,
  artifact = false,
  ...row
}: RowButtonProps & {
  readonly id?: string;
  readonly icon: ReactNode;
  /** Sits on the tile's corner, outside its clip. */
  readonly badge?: ReactNode;
  /** The title is a file name, so its version and extension stay visible. */
  readonly file?: boolean;
  /** The second line. Without one the title is centered in the row. */
  readonly detail?: ReactNode;
  /** Closes the second line, and makes way for the actions. */
  readonly detailEnd?: ReactNode;
  /** The full values behind the second line, as RowDetail lines. */
  readonly details: ReactNode;
  /** The second line stands for more than it can show, cut or not. */
  readonly hasMore?: boolean;
  readonly actions?: ReactNode;
  /** Artifact rows put a favorite button beside their menu. */
  readonly artifact?: boolean;
}) {
  const reserve = !actions ? "none" : artifact ? "two" : "one";
  return (
    <div
      className={rowClass(
        row.selected,
        cn(directoryRowClass, artifact && "group/artifact"),
      )}
    >
      <RowDetailsCard
        id={id}
        title={row.title}
        details={details}
        hasMore={hasMore}
      >
        <Button
          {...useRowButtonProps(row)}
          className={cn(rowButtonClass, directoryRowInsetClass)}
        >
          <span className="relative flex shrink-0">
            <span
              className={cn(
                "flex items-center justify-center overflow-hidden bg-nested-fill text-nav-copy-muted [&_svg]:size-4.5",
                directoryTileClass,
              )}
            >
              {icon}
            </span>
            {badge && (
              <span className="absolute -right-px -bottom-px grid">
                {badge}
              </span>
            )}
          </span>
          <span
            className={cn(
              "flex min-w-0 flex-1 flex-col",
              ROW_TEXT_CLASS[reserve],
            )}
          >
            <span
              className={cn(
                "flex h-5 items-center leading-5",
                row.selected && "font-medium",
              )}
            >
              <DirectoryTitle title={row.title} file={file} />
            </span>
            {detail !== undefined && (
              <span
                data-row-detail=""
                className="flex h-4 items-center gap-1 text-xs text-nav-copy-muted"
              >
                <span className="@container min-w-0 flex-1 truncate">
                  {detail}
                </span>
                {detailEnd && (
                  <span
                    className={cn(
                      "shrink-0",
                      actions &&
                        "group-hover:hidden group-has-[[data-row-actions]_:focus-visible]:hidden group-has-[[data-row-actions]_[data-popup-open]]:hidden",
                    )}
                  >
                    {detailEnd}
                  </span>
                )}
              </span>
            )}
          </span>
        </Button>
      </RowDetailsCard>
      {actions && (
        <div
          data-row-actions=""
          className="absolute inset-y-0 right-0 flex items-center [@media(hover:hover)_and_(pointer:fine)]:opacity-0 group-hover:opacity-100 has-focus-visible:opacity-100 has-data-popup-open:opacity-100"
        >
          {actions}
        </div>
      )}
    </div>
  );
}
