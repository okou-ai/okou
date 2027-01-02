import type {
  Ref,
  KeyboardEventHandler,
  MouseEventHandler,
  PointerEventHandler,
} from "react";
import { cn } from "@okouai/ui";

/**
 * A focusable divider on the boundary between two resizable panes, shaped
 * like shadcn's `ResizableHandle`: the element itself has no width, an
 * `::after` layer widens the pointer target to 12px across the boundary, and
 * a `::before` line takes the brand colour for hover (after 150ms, so a
 * pointer passing over the edge does not flash it), drag and keyboard focus.
 * Only the line's colour changes, so the divider never shifts either pane.
 *
 * The caller places it and owns the resting line: either the divider's own
 * border, in flow between the panes, or the pane border it is positioned on.
 * The primitive does not assign a z-index. The owning layout decides whether
 * the target must paint above a later pane to keep both halves reachable.
 */
export function ResizeSeam({
  ref,
  orientation = "vertical",
  onPointerDown,
  onDoubleClick,
  onKeyDown,
  label,
  valueMin,
  valueMax,
  valueNow,
  valueText,
  resizing,
  snapped = false,
  className,
}: {
  readonly orientation?: "horizontal" | "vertical";
  readonly onPointerDown?: PointerEventHandler<HTMLDivElement>;
  readonly onDoubleClick?: MouseEventHandler<HTMLDivElement>;
  readonly onKeyDown?: KeyboardEventHandler<HTMLDivElement>;
  readonly ref?: Ref<HTMLDivElement>;
  readonly label: string;
  readonly valueMin: number;
  readonly valueMax?: number;
  readonly valueNow: number | null;
  readonly valueText?: string;
  readonly resizing: boolean;
  readonly snapped?: boolean;
  readonly className?: string;
}) {
  return (
    <div
      ref={ref}
      role="separator"
      tabIndex={0}
      aria-orientation={orientation}
      onPointerDown={onPointerDown}
      onDoubleClick={onDoubleClick}
      onKeyDown={onKeyDown}
      aria-label={label}
      aria-valuemin={valueMin}
      aria-valuemax={valueMax}
      aria-valuenow={valueNow ?? undefined}
      aria-valuetext={valueText}
      data-resizing={resizing ? "" : undefined}
      data-snapped={resizing && snapped ? "" : undefined}
      className={cn(
        "relative shrink-0 touch-none outline-none before:pointer-events-none before:absolute before:transition-colors before:delay-0 before:duration-150 after:absolute mac-window:after:[app-region:no-drag]",
        orientation === "vertical"
          ? "w-0 cursor-col-resize after:inset-y-0 after:left-1/2 after:w-3 after:-translate-x-1/2 before:inset-y-0 before:left-1/2 before:w-0.5 before:-translate-x-1/2 data-[snapped]:before:w-[3px]"
          : "h-0 cursor-row-resize after:inset-x-0 after:top-1/2 after:h-3 after:-translate-y-1/2 before:inset-x-0 before:top-1/2 before:h-0.5 before:-translate-y-1/2",
        "hover:before:bg-primary hover:before:delay-150",
        "focus-visible:before:bg-primary focus-visible:before:delay-0",
        "data-[resizing]:before:bg-primary data-[resizing]:before:delay-0",
        className,
      )}
    >
      {orientation === "vertical" && resizing && snapped && (
        <span
          aria-hidden="true"
          className="pointer-events-none absolute top-1/2 left-1/2 h-9 w-1.5 -translate-x-1/2 -translate-y-1/2 rounded-full bg-primary shadow-sm"
        />
      )}
    </div>
  );
}
