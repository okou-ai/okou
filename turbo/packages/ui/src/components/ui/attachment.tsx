import * as React from "react";
import { Play, RotateCw, X } from "lucide-react";

import { cn } from "../../lib/utils";
import { ButtonBase } from "./button-base";
import { ProgressRing } from "./progress-ring";
import { ScrollArea, ScrollBar } from "./scroll-area";

// A tile sits 8px inside the composer card, so its radius is the card's less 8:
// 24 - 8 = 16, or 12 - 8 = 4 in the compact card.
const tileClassName =
  "h-20 rounded-2xl group-data-compact/attachments:rounded-sm";
const surfaceClassName = "border border-border/80 bg-muted/40";
const errorClassName =
  "border border-destructive/30 bg-destructive/5 text-destructive";
const fileClassName =
  "flex w-40 flex-col items-start justify-between p-2.5 text-left text-xs/4 font-medium";

interface AttachmentRowProps extends React.ComponentPropsWithoutRef<"div"> {
  /** Inside a surface with the 12px `rounded-surface-compact` radius. */
  readonly compact?: boolean;
}

/**
 * What a message carries, along the top of the composer card. It stays one row
 * at every count, so a tenth picture never makes the composer taller than the
 * first did. Rows of different kinds stack 8px apart.
 */
function AttachmentRow({
  compact = false,
  className,
  children,
  ...props
}: AttachmentRowProps) {
  const viewport = React.useRef<HTMLDivElement>(null);
  const count = React.Children.count(children);
  const previousCount = React.useRef(count);
  // An item added to a full row would otherwise land out of sight.
  React.useLayoutEffect(() => {
    if (viewport.current && count > previousCount.current) {
      viewport.current.scrollLeft = viewport.current.scrollWidth;
    }
    previousCount.current = count;
  }, [count]);
  return (
    // The scrollbar's 10px hang below the row, over the gap to the message, so
    // it covers no tile and adds no height. The message paints later and would
    // take its pointer events, so the bar sits above it within the card.
    <ScrollArea.Root className="-mb-2.5 pb-2.5">
      <ScrollArea.Viewport
        ref={viewport}
        focusable={false}
        className="motion-safe:scroll-smooth data-has-overflow-x:overscroll-x-contain"
      >
        <ScrollArea.Content
          data-slot="attachment-row"
          data-compact={compact ? "" : undefined}
          {...props}
          className={cn(
            "group/attachments flex gap-2 px-2 pt-2 empty:hidden",
            className,
          )}
        >
          {children}
        </ScrollArea.Content>
      </ScrollArea.Viewport>
      <ScrollBar orientation="horizontal" className="z-10" />
    </ScrollArea.Root>
  );
}

/** Holds one tile and its remove button, and fades in as it is added. */
function AttachmentTile({
  className,
  ...props
}: React.ComponentPropsWithRef<"div">) {
  return (
    <div
      data-slot="attachment-tile"
      {...props}
      className={cn(
        "relative shrink-0 motion-safe:transition-[opacity,scale] motion-safe:duration-200 motion-safe:ease-[cubic-bezier(0.32,0.72,0,1)] motion-safe:starting:scale-90 motion-safe:starting:opacity-0",
        className,
      )}
    />
  );
}

interface AttachmentProgress {
  readonly label: string;
  /** Null while the total is unknown. */
  readonly percent: number | null;
}

interface AttachmentMediaProps extends React.ComponentPropsWithRef<"button"> {
  readonly "aria-label": string;
  /** Marks a video, whose first frame looks like a picture. */
  readonly video?: boolean;
  /** Present while the file uploads. */
  readonly progress?: AttachmentProgress;
}

/** An 80px picture or video that opens its preview. Children fill the square. */
function AttachmentMedia({
  video = false,
  progress,
  className,
  children,
  ...props
}: AttachmentMediaProps) {
  return (
    <button
      type="button"
      data-slot="attachment-media"
      {...props}
      aria-busy={progress !== undefined}
      className={cn(
        "group/attachment-media relative block w-20 overflow-hidden bg-muted outline-none",
        tileClassName,
        className,
      )}
    >
      {children}
      {/* The hairline keeps a white screenshot from dissolving into the card. */}
      <span
        className={cn(
          "absolute inset-0 flex items-center justify-center rounded-[inherit] border border-foreground/10 transition-colors group-focus-visible/attachment-media:ring-2 group-focus-visible/attachment-media:ring-ring group-focus-visible/attachment-media:ring-inset",
          progress
            ? "bg-overlay/45"
            : "group-enabled/attachment-media:group-hover/attachment-media:bg-overlay/10",
        )}
      >
        {progress && (
          <ProgressRing
            label={progress.label}
            percent={progress.percent}
            className="size-7 [&_circle]:stroke-on-filled/35 [&_[data-slot=progress-ring-indicator]]:stroke-on-filled"
          />
        )}
      </span>
      {video && !progress && (
        <span className="absolute bottom-1.5 left-1.5 flex size-5 items-center justify-center rounded-full bg-overlay/55 text-on-filled">
          <Play className="ml-px size-2.5 fill-current" aria-hidden />
        </span>
      )}
    </button>
  );
}

interface AttachmentFileProps {
  readonly name: string;
  /** A 20px file icon. */
  readonly icon: React.ReactNode;
  /** The file's type. */
  readonly detail: string;
  /** Present while the file uploads. */
  readonly progress?: AttachmentProgress;
}

/** A file, which only its name can identify. */
function AttachmentFile({ name, icon, detail, progress }: AttachmentFileProps) {
  return (
    <div
      data-slot="attachment-file"
      className={cn(tileClassName, fileClassName, surfaceClassName)}
    >
      <span className="line-clamp-2 w-full pr-4 wrap-anywhere">{name}</span>
      <span className="flex items-center gap-1.5 font-normal text-muted-foreground tabular-nums">
        {progress ? (
          <ProgressRing
            label={progress.label}
            percent={progress.percent}
            className="size-5"
          />
        ) : (
          icon
        )}
        {progress && progress.percent !== null
          ? `${Math.round(progress.percent)}%`
          : detail}
      </span>
    </div>
  );
}

interface AttachmentRetryProps extends Omit<
  React.ComponentPropsWithRef<"button">,
  "children"
> {
  readonly name: string;
  readonly label: string;
  /** Takes the square of the picture or video that failed. */
  readonly media?: boolean;
}

/** An upload that failed and can run again. The whole tile is the button. */
function AttachmentRetry({
  name,
  label,
  media = false,
  className,
  ...props
}: AttachmentRetryProps) {
  return (
    <button
      type="button"
      data-slot="attachment-retry"
      aria-label={`${label} ${name}`}
      {...props}
      className={cn(
        tileClassName,
        media
          ? "flex w-20 flex-col items-center justify-center gap-1 pt-2 text-xs/4 font-medium"
          : fileClassName,
        errorClassName,
        "transition-colors outline-none hover:bg-destructive/10 focus-visible:ring-2 focus-visible:ring-ring focus-visible:ring-inset disabled:opacity-50",
        className,
      )}
    >
      {media ? (
        <>
          <RotateCw className="size-4" aria-hidden />
          {label}
        </>
      ) : (
        <>
          <span className="line-clamp-2 w-full pr-4 wrap-anywhere">{name}</span>
          <span className="flex h-5 items-center gap-1.5">
            <RotateCw className="size-3.5" aria-hidden />
            {label}
          </span>
        </>
      )}
    </button>
  );
}

/** An attachment that cannot be sent or retried, and why. */
function AttachmentError({ children }: { readonly children: string }) {
  return (
    <div
      data-slot="attachment-error"
      className={cn(
        "w-60 p-2.5 text-xs/4 font-medium",
        tileClassName,
        errorClassName,
      )}
    >
      <span className="line-clamp-3 pr-4 wrap-anywhere">{children}</span>
    </div>
  );
}

/** A 32px line for what has no picture of its own: a voice draft or a quote. */
function AttachmentPill({
  className,
  ...props
}: React.ComponentPropsWithRef<"div">) {
  return (
    <div
      data-slot="attachment-pill"
      {...props}
      className={cn(
        "inline-flex h-8 max-w-60 shrink-0 items-center gap-1 rounded-full px-1 text-foreground motion-safe:transition-[opacity,scale] motion-safe:duration-150 motion-safe:ease-out motion-safe:starting:scale-95 motion-safe:starting:opacity-0",
        surfaceClassName,
        className,
      )}
    />
  );
}

interface AttachmentRemoveProps {
  readonly "aria-label": string;
  readonly onClick: () => void;
  /**
   * `media` stays legible over any picture, `file` sits in the corner of a
   * card, and `pill` ends a line.
   */
  readonly on: "media" | "file" | "pill";
}

const removeClassNames = {
  // Concentric with the tile: 6px in, a 10px radius. The hit area is 32px.
  media:
    "absolute top-1.5 right-1.5 size-5 before:absolute before:-inset-1.5 bg-overlay/55 text-on-filled hover:bg-overlay/80 [&_svg]:size-3",
  file: "absolute top-1.5 right-1.5 size-5 before:absolute before:-inset-1.5 text-muted-foreground hover:bg-state-hover hover:text-foreground [&_svg]:size-3",
  pill: "size-6 text-muted-foreground hover:bg-state-hover hover:text-foreground [&_svg]:size-3.5",
};

/** Takes an attachment off the message, or cancels its upload. */
function AttachmentRemove({ on, ...props }: AttachmentRemoveProps) {
  return (
    <ButtonBase
      {...props}
      showTooltip
      tooltipSide="top"
      className={cn(
        "flex shrink-0 items-center justify-center rounded-full transition-colors focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none",
        removeClassNames[on],
      )}
    >
      <X aria-hidden />
    </ButtonBase>
  );
}

export {
  AttachmentError,
  AttachmentFile,
  AttachmentMedia,
  AttachmentPill,
  AttachmentRemove,
  AttachmentRetry,
  AttachmentRow,
  AttachmentTile,
  type AttachmentProgress,
};
